#![forbid(unsafe_code)]

mod common;

use common::persistence_seeds::{make_device, open_temp_store, seed_pubkey, seed_uuid};
use mc1_store::backup::dto::BlockedChannelSenderDto;
use mc1_store::channel_slots::{ChannelBatchSyncPlan, ChannelSlotUpsert, PUBLIC_CHANNEL_SECRET};
use mc1_store::store::text_rules::{ChannelIdTextRulesInput, RECENTLY_BLOCKED_RETENTION_LIMIT};
use mc1_store::store::{
    TextRule, TextRuleLookIn, TextRuleMatchKind, TextRulesKind, TextRulesPreference,
    TextRulesSelection,
};
use rusqlite::params;
use std::collections::BTreeMap;

#[test]
fn blocked_senders_cascade_and_recently_blocked_tie_break_cap() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(2);
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(0x10, 0).to_vec(),
            "R",
            mc1_store::backup::dto::PairingState::Paired,
            vec![],
            vec![],
        ))
        .unwrap();

    let sender = BlockedChannelSenderDto {
        id: seed_uuid(90),
        name: "Bad".into(),
        radio_id: rid,
        blocked_at_ms: 10_000,
    };
    store.save_blocked_channel_sender(&sender).unwrap();
    let saved_senders = store.fetch_blocked_channel_senders(rid).unwrap();
    assert_eq!(saved_senders.len(), 1);
    assert_eq!(
        saved_senders[0].id,
        mc1_store::codec::uuid_v5::derive_blocked_channel_sender_id(&rid, "Bad")
    );
    assert_eq!(saved_senders[0].blocked_at_ms, 10_000);
    store.delete_blocked_channel_sender(rid, "Bad").unwrap();
    assert!(store.fetch_blocked_channel_senders(rid).unwrap().is_empty());

    store
        .apply_channel_batch_sync_plan(
            rid,
            &ChannelBatchSyncPlan {
                upserts: vec![ChannelSlotUpsert::InsertNew {
                    slot: mc1_codecs::ChannelSlotIndex(0),
                    name: "Public".to_owned(),
                    secret: meshcore::Secret::new(PUBLIC_CHANNEL_SECRET),
                }],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: std::collections::BTreeSet::new(),
            },
        )
        .unwrap();
    let ch_id = store.fetch_channel_by_index(rid, 0).unwrap().unwrap().id;

    store.with_write_tx(|tx| {
        let (m1, r1, r2, dm) = (seed_uuid(91), seed_uuid(92), seed_uuid(93), seed_uuid(94));
        tx.execute(
            "INSERT INTO messages (admitted_seq,id,radio_id,channel_id,text,timestamp,created_at_ms,sort_date_ms,direction_raw_value,status,text_type_raw_value,path_length,deduplication_key,sender_node_name)
             VALUES (1,?1,?2,?4,'spam',1,1000,1000,0,'received',0,0,'dk-spam-ch','SpamSender'),
                    (2,?3,?2,NULL,'keepdm',4,4000,4000,0,'received',0,0,'dk-keep-dm','SpamSender');",
            params![&m1[..], &rid[..], &dm[..], &ch_id[..]],
        )?;
        tx.execute(
            "INSERT INTO reactions (id,message_id,emoji,sender_name,message_hash,raw_text,received_at_ms,radio_id,status_raw_value,failure_seen)
             VALUES (?1,?3,'👍','Me','h1','r1',2000,?4,2,0),
                    (?2,?3,'🔥','Me2','h1','r2',3000,?4,0,0);",
            params![&r1[..], &r2[..], &m1[..], &rid[..]],
        )?;
        Ok(())
    }).unwrap();
    assert_eq!(
        store
            .delete_channel_messages_from_sender(rid, "SpamSender")
            .unwrap(),
        1
    );
    let (rem_msgs, rem_rxs): (i64, i64) = store
        .with_read(|c| {
            Ok((
                c.query_row("SELECT COUNT(*) FROM messages;", [], |r| r.get(0))?,
                c.query_row("SELECT COUNT(*) FROM reactions;", [], |r| r.get(0))?,
            ))
        })
        .unwrap();
    assert_eq!((rem_msgs, rem_rxs), (1, 0));

    let pref = TextRulesPreference::new(
        BTreeMap::from([(TextRulesKind::PublicChannel, TextRulesSelection::All)]),
        vec![TextRule {
            id: seed_uuid(99),
            phrase: "blocked".to_owned(),
            look_in: TextRuleLookIn::Message,
            match_kind: TextRuleMatchKind::Contains,
        }],
    );
    for i in 0..=(RECENTLY_BLOCKED_RETENTION_LIMIT as u32 + 4) {
        let text = format!("blocked-{i}");
        let _ = store
            .admit_channel_text_rules_by_id(
                &ChannelIdTextRulesInput {
                    radio_id: rid,
                    channel_id: ch_id,
                    sender_timestamp: i,
                    wire_text_type: 0,
                    wire_text: text.as_bytes(),
                    field_sender: Some("Spam"),
                    field_body: &text,
                    arrived_at_ms: 500_000 + i64::from(i) * 1_000,
                    is_reaction: false,
                },
                Some(&pref),
            )
            .unwrap();
    }
    let kept = store.recently_blocked_messages().unwrap();
    assert_eq!(kept.len(), RECENTLY_BLOCKED_RETENTION_LIMIT);
    assert_eq!(
        kept[0].sender_timestamp,
        RECENTLY_BLOCKED_RETENTION_LIMIT as u32 + 4
    );
}
