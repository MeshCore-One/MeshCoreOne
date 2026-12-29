#![forbid(unsafe_code)]

mod common;

use common::persistence_seeds::{make_device, open_temp_store, seed_pubkey, seed_uuid};
use mc1_store::backup::dto::BlockedChannelSenderDto;
use mc1_store::store::text_rules::{ChannelTextRulesInput, RECENTLY_BLOCKED_RETENTION_LIMIT};
use mc1_store::store::{
    TextRule, TextRuleLookIn, TextRuleMatchKind, TextRulesKind, TextRulesPreference,
    TextRulesSelection,
};
use rusqlite::params;
use std::collections::BTreeMap;

#[test]
fn blocked_senders_cascade_and_recently_blocked_tie_break_cap() {
    let (_dir, store) = open_temp_store();
    let (dev_id, rid) = (seed_uuid(1), seed_uuid(2));
    store
        .save_device(&make_device(
            dev_id,
            rid,
            seed_pubkey(0x10, 0).to_vec(),
            "R",
            true,
            vec![],
            vec![],
        ))
        .unwrap();

    let sender = BlockedChannelSenderDto {
        id: seed_uuid(90),
        name: "Bad".into(),
        radio_id: rid,
        date_blocked: 10.0,
    };
    store.save_blocked_channel_sender(&sender).unwrap();
    assert_eq!(store.fetch_blocked_channel_senders(rid).unwrap().len(), 1);
    store.delete_blocked_channel_sender(rid, "Bad").unwrap();
    assert!(store.fetch_blocked_channel_senders(rid).unwrap().is_empty());

    store.with_write_tx(|tx| {
        let (m1, m2, m3, dm) = (seed_uuid(91), seed_uuid(92), seed_uuid(93), seed_uuid(94));
        tx.execute(
            "INSERT INTO messages (id,radio_id,channel_index,text,timestamp,created_at,sort_date,direction_raw_value,status_raw_value,text_type_raw_value,path_length,sender_node_name,is_read,reaction_target_message_id)
             VALUES (?1,?2,0,'spam',1,1,1,0,3,0,0,'SpamSender',1,NULL),
                    (?3,?2,0,'react1',2,2,2,1,3,0,0,'Me',1,?1),
                    (?4,?2,0,'react2',3,3,3,1,3,0,0,'Me2',1,?3),
                    (?5,?2,NULL,'keepdm',4,4,4,0,3,0,0,'SpamSender',1,NULL);",
            params![&m1[..], &rid[..], &m2[..], &m3[..], &dm[..]],
        )?;
        Ok(())
    }).unwrap();
    assert_eq!(
        store
            .delete_channel_messages_from_sender(rid, "SpamSender")
            .unwrap(),
        1
    );
    let rem: i64 = store
        .with_read(|c| Ok(c.query_row("SELECT COUNT(*) FROM messages;", [], |r| r.get(0))?))
        .unwrap();
    assert_eq!(rem, 1);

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
            .admit_channel_text_rules(
                &ChannelTextRulesInput {
                    radio_id: rid,
                    channel_index: 0,
                    sender_timestamp: i,
                    wire_text_type: 0,
                    wire_text: text.as_bytes(),
                    field_sender: Some("Spam"),
                    field_body: &text,
                    arrived_at: 500.0 + f64::from(i),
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
