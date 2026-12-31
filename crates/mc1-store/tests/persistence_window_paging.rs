#![forbid(unsafe_code)]

mod common;

use crate::common::persistence_seeds::{
    make_contact_frame, make_device, make_msg, open_temp_store, seed_date, seed_pubkey, seed_uuid,
};
use mc1_codecs::reactions::generate_message_hash;
use mc1_store::backup::dto::{DmDeliveryStatus, MessageStatus};
use mc1_store::channel_slots::{ChannelBatchSyncPlan, ChannelSlotUpsert};
use mc1_store::store::message_window::{MessagePageCursor, is_hidden_outgoing_reaction};
use mc1_store::store::messages::{
    ChannelMessageSaveOutcome, DirectMessageAdmission, MESSAGE_DIRECTION_INCOMING,
    MESSAGE_DIRECTION_OUTGOING,
};
use meshcore::ContactType;
use std::collections::BTreeSet;

#[test]
fn cursor_walk_across_ties_cluster_reorders_and_hidden_reactions_has_zero_gaps_or_dups() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(1);
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(0x01, 0).to_vec(),
            "R",
            mc1_store::backup::dto::PairingState::Paired,
            vec![],
            vec![],
        ))
        .unwrap();
    let (cid, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(seed_pubkey(0x11, 0), "Peer", ContactType::Chat, 0, 100),
        )
        .unwrap();
    let mut visible = Vec::new();
    let mut save = |id, text: &str, ts, created_ms, dir, status, is_vis| {
        if is_vis {
            visible.push(id);
        }
        store
            .save_message(&make_msg(
                id,
                rid,
                Some(cid),
                None,
                text,
                ts,
                created_ms,
                dir,
                status,
            ))
            .unwrap();
    };
    for i in 0..5u32 {
        save(
            seed_uuid(10 + i),
            &format!("tie-{i}"),
            1000,
            1_000_000,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
            true,
        );
    }
    for (id, txt, ts, ca) in [
        (20, "burst-a", 2000, 2_005_000),
        (21, "burst-b", 2001, 2_001_000),
        (22, "burst-c", 2001, 2_002_000),
    ] {
        save(
            seed_uuid(id),
            txt,
            ts,
            ca,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
            true,
        );
    }
    let (hidden_a, hidden_b, failed_react, tail_id) =
        (seed_uuid(30), seed_uuid(31), seed_uuid(32), seed_uuid(40));
    let (hash_a, hash_b) = (
        generate_message_hash("burst-a", 2000),
        generate_message_hash("burst-b", 2001),
    );
    save(
        hidden_a,
        &format!("👍\n{hash_a}"),
        3000,
        3_000_000,
        MESSAGE_DIRECTION_OUTGOING,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered),
        false,
    );
    save(
        hidden_b,
        &format!("🔥\n{hash_b}"),
        3001,
        3_001_000,
        MESSAGE_DIRECTION_OUTGOING,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered),
        false,
    );
    save(
        failed_react,
        &format!("🎉\n{hash_a}"),
        3002,
        3_002_000,
        MESSAGE_DIRECTION_OUTGOING,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Failed),
        true,
    );
    save(
        tail_id,
        "tail",
        4000,
        4_000_000,
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
        true,
    );

    assert!(
        store
            .fetch_centered_dm_message_window(hidden_a, rid, cid, 5, 5)
            .unwrap()
            .is_none()
    );
    assert!(
        store
            .fetch_centered_dm_message_window(failed_react, rid, cid, 1, 1)
            .unwrap()
            .is_some()
    );

    let expected: BTreeSet<_> = visible.into_iter().collect();
    for (seed_id, older) in [(tail_id, true), (seed_uuid(10), false)] {
        let win = store
            .fetch_centered_dm_message_window(seed_id, rid, cid, 0, 0)
            .unwrap()
            .unwrap();
        let mut got: Vec<_> = win
            .messages
            .iter()
            .filter(|m| !is_hidden_outgoing_reaction(m, true))
            .map(|m| m.id)
            .collect();
        let (mut cur, mut more) = if older {
            (win.oldest_cursor, win.has_more_older)
        } else {
            (win.newest_cursor, win.has_more_newer)
        };
        while more {
            let page = if older {
                store
                    .fetch_dm_messages_older_than(cur.unwrap(), rid, cid, 2)
                    .unwrap()
            } else {
                store
                    .fetch_dm_messages_newer_than(cur.unwrap(), rid, cid, 2)
                    .unwrap()
            };
            got.extend(
                page.messages
                    .iter()
                    .filter(|m| !is_hidden_outgoing_reaction(m, true))
                    .map(|m| m.id),
            );
            cur = page.boundary_cursor;
            more = page.has_more;
        }
        assert_eq!(got.len(), expected.len());
        assert_eq!(got.into_iter().collect::<BTreeSet<_>>(), expected);
    }
}

#[test]
fn message_window_anchor_widening_boundaries_and_channel_isolation() {
    let (_dir, store) = open_temp_store();
    let (r_a, r_b) = (seed_uuid(1), seed_uuid(2));
    store
        .save_device(&make_device(
            r_a,
            seed_pubkey(0x02, 0).to_vec(),
            "RA",
            mc1_store::backup::dto::PairingState::Paired,
            vec![],
            vec![],
        ))
        .unwrap();
    store
        .save_device(&make_device(
            r_b,
            seed_pubkey(0x03, 0).to_vec(),
            "RB",
            mc1_store::backup::dto::PairingState::Paired,
            vec![],
            vec![],
        ))
        .unwrap();
    let (c_a, _) = store
        .save_contact_from_frame(
            r_a,
            &make_contact_frame(seed_pubkey(0x12, 0), "CA", ContactType::Chat, 0, 10),
        )
        .unwrap();
    let (c_b, _) = store
        .save_contact_from_frame(
            r_a,
            &make_contact_frame(seed_pubkey(0x13, 0), "CB", ContactType::Chat, 0, 10),
        )
        .unwrap();
    for ts in 1..=10u32 {
        store
            .save_message(&make_msg(
                seed_uuid(100 + ts),
                r_a,
                Some(c_a),
                None,
                &format!("m{ts}"),
                ts,
                i64::from(ts) * 1_000,
                MESSAGE_DIRECTION_INCOMING,
                MessageStatus::Received,
            ))
            .unwrap();
    }
    store
        .save_message(&make_msg(
            seed_uuid(201),
            r_b,
            Some(c_a),
            None,
            "wrong-radio",
            5,
            5_000,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();
    store
        .save_message(&make_msg(
            seed_uuid(202),
            r_a,
            Some(c_b),
            None,
            "wrong-contact",
            5,
            5_000,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();

    let ra_slots = store
        .apply_channel_batch_sync_plan(
            r_a,
            &ChannelBatchSyncPlan {
                upserts: vec![
                    ChannelSlotUpsert::InsertNew {
                        slot: mc1_codecs::ChannelSlotIndex(0),
                        name: "Public".to_owned(),
                        secret: meshcore::Secret::new([0x10; 16]),
                    },
                    ChannelSlotUpsert::InsertNew {
                        slot: mc1_codecs::ChannelSlotIndex(2),
                        name: "Ops".to_owned(),
                        secret: meshcore::Secret::new([0x20; 16]),
                    },
                ],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap();
    let (ra_ch0, ra_ch2) = (ra_slots[0].id.0, ra_slots[1].id.0);
    let rb_ch2 = store
        .apply_channel_batch_sync_plan(
            r_b,
            &ChannelBatchSyncPlan {
                upserts: vec![ChannelSlotUpsert::InsertNew {
                    slot: mc1_codecs::ChannelSlotIndex(2),
                    name: "OpsB".to_owned(),
                    secret: meshcore::Secret::new([0x21; 16]),
                }],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap()[0]
        .id
        .0;

    assert!(
        store
            .save_message(&make_msg(
                seed_uuid(203),
                r_a,
                Some(c_a),
                Some(ra_ch0),
                "channel-with-contact-id",
                11,
                11_000,
                MESSAGE_DIRECTION_INCOMING,
                MessageStatus::Received,
            ))
            .is_err()
    );
    store
        .save_message(&make_msg(
            seed_uuid(203),
            r_a,
            None,
            Some(ra_ch0),
            "channel-only",
            11,
            11_000,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();

    let w_floor = store.fetch_dm_message_window(r_a, c_a, None, 3).unwrap();
    assert_eq!(
        w_floor
            .messages
            .iter()
            .map(|m| m.timestamp)
            .collect::<Vec<_>>(),
        vec![8, 9, 10]
    );
    assert!(w_floor.has_more);
    let w_anchor = store
        .fetch_dm_message_window(r_a, c_a, Some(4_000), 3)
        .unwrap();
    assert!(w_anchor.has_more && w_anchor.messages.len() == 7);
    let w_all = store.fetch_dm_message_window(r_a, c_a, None, 11).unwrap();
    assert!(!w_all.has_more && w_all.messages.len() == 10);
    assert!(
        w_all
            .messages
            .iter()
            .all(|m| m.radio_id == r_a && m.channel_id.is_none())
    );
    let w_rb = store.fetch_dm_message_window(r_b, c_a, None, 10).unwrap();
    assert_eq!(w_rb.messages.len(), 1);
    assert_eq!(w_rb.messages[0].text, "wrong-radio");

    assert!(
        store
            .fetch_centered_dm_message_window(seed_uuid(105), r_b, c_a, 5, 5)
            .unwrap()
            .is_none()
    );
    let dmc = store
        .fetch_centered_dm_message_window(seed_uuid(105), r_a, c_a, 2, 2)
        .unwrap()
        .unwrap();
    assert_eq!(
        dmc.messages.iter().map(|m| m.id).collect::<Vec<_>>(),
        (103..=107).map(seed_uuid).collect::<Vec<_>>()
    );
    let (b_old, b_new) = MessagePageCursor::boundaries(&dmc.messages);
    assert_eq!((b_old, b_new), (dmc.oldest_cursor, dmc.newest_cursor));
    assert!(
        b_old.unwrap().is_older_than(&b_new.unwrap())
            && b_new.unwrap().is_newer_than(&b_old.unwrap())
    );

    for ts in 1..=5u32 {
        store
            .save_message(&make_msg(
                seed_uuid(300 + ts),
                r_a,
                None,
                Some(ra_ch2),
                &format!("c{ts}"),
                ts * 10,
                i64::from(ts * 10) * 1_000,
                MESSAGE_DIRECTION_INCOMING,
                MessageStatus::Received,
            ))
            .unwrap();
    }
    store
        .save_message(&make_msg(
            seed_uuid(399),
            r_b,
            None,
            Some(rb_ch2),
            "other",
            25,
            25_000,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();
    let ch_win = store
        .fetch_channel_message_window(r_a, ra_ch2, Some(30_000), 2)
        .unwrap();
    assert_eq!(
        ch_win
            .messages
            .iter()
            .map(|m| m.timestamp)
            .collect::<Vec<_>>(),
        vec![30, 40, 50]
    );
    assert!(ch_win.has_more);
    let chc = store
        .fetch_centered_channel_message_window(seed_uuid(303), r_a, ra_ch2, 1, 1)
        .unwrap()
        .unwrap();
    assert_eq!(
        chc.messages.iter().map(|m| m.id).collect::<Vec<_>>(),
        (302..=304).map(seed_uuid).collect::<Vec<_>>()
    );
    assert!(chc.has_more_older && chc.has_more_newer);
    let ch_old = store
        .fetch_channel_messages_older_than(chc.oldest_cursor.unwrap(), r_a, ra_ch2, 5)
        .unwrap();
    let ch_new = store
        .fetch_channel_messages_newer_than(chc.newest_cursor.unwrap(), r_a, ra_ch2, 5)
        .unwrap();
    assert_eq!(
        ch_old.messages.iter().map(|m| m.id).collect::<Vec<_>>(),
        vec![seed_uuid(301)]
    );
    assert_eq!(
        ch_new.messages.iter().map(|m| m.id).collect::<Vec<_>>(),
        vec![seed_uuid(305)]
    );
    assert!(!ch_old.has_more && !ch_new.has_more);

    let (contact_id, _) = store
        .save_contact_from_frame(
            r_a,
            &crate::common::persistence_seeds::make_contact_frame(
                crate::common::persistence_seeds::seed_pubkey(0x5A, 0),
                "ScopedPeer",
                meshcore::ContactType::Chat,
                0,
                10,
            ),
        )
        .unwrap();
    let dm_valid = make_msg(
        seed_uuid(401),
        r_a,
        Some(contact_id),
        None,
        "dm-ok",
        10,
        10_000,
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    let dm_wrong_radio = make_msg(
        seed_uuid(402),
        r_b,
        Some(contact_id),
        None,
        "dm-wrong-radio",
        20,
        20_000,
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    let ch_with_contact = make_msg(
        seed_uuid(403),
        r_a,
        Some(contact_id),
        Some(ra_ch0),
        "ch-with-contact",
        30,
        30_000,
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    assert!(store.save_message(&ch_with_contact).is_err());
    let ch_clean = make_msg(
        seed_uuid(403),
        r_a,
        None,
        Some(ra_ch0),
        "ch-clean",
        30,
        30_000,
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    for msg in [&dm_valid, &dm_wrong_radio, &ch_clean] {
        store.save_message(msg).unwrap();
    }

    let rb_witness = store
        .fetch_dm_message_window(r_b, contact_id, None, 10)
        .unwrap();
    assert_eq!(rb_witness.messages.len(), 1);
    assert_eq!(rb_witness.messages[0].id, dm_wrong_radio.id);

    let for_contact = store
        .fetch_dm_message_window(r_a, contact_id, None, 10)
        .unwrap()
        .messages;
    assert_eq!(for_contact.len(), 1);
    assert_eq!(for_contact[0].id, dm_valid.id);

    let last_map = store.fetch_last_messages(r_a, &[contact_id], 10).unwrap();
    assert_eq!(last_map[&contact_id].len(), 1);
    assert_eq!(last_map[&contact_id][0].id, dm_valid.id);

    let newest_unread = store
        .newest_unread_incoming_message(contact_id)
        .unwrap()
        .unwrap();
    assert_eq!(newest_unread.id, dm_valid.id);
}

#[test]
fn cursor_pages_stay_canonical_and_post_merge_reorder_matches_assembled_window() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(1);
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(0x04, 0).to_vec(),
            "R",
            mc1_store::backup::dto::PairingState::Paired,
            vec![],
            vec![],
        ))
        .unwrap();
    let (cid, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(seed_pubkey(0x14, 0), "Peer", ContactType::Chat, 0, 100),
        )
        .unwrap();
    let rows = [
        (10u32, "early-ts-arrived-late", 100u32, 1_003_000_i64),
        (11, "mid-ts-arrived-mid", 101, 1_002_000),
        (12, "late-ts-arrived-early", 102, 1_001_000),
        (13, "anchor-tail", 200, 2_000_000),
    ];
    for (id, text, ts, sort) in rows {
        store
            .save_message(&make_msg(
                seed_uuid(id),
                rid,
                Some(cid),
                None,
                text,
                ts,
                sort,
                MESSAGE_DIRECTION_INCOMING,
                MessageStatus::Received,
            ))
            .unwrap();
    }

    let assembled = store.fetch_dm_message_window(rid, cid, None, 10).unwrap();
    assert_eq!(
        assembled
            .messages
            .iter()
            .map(|m| m.text.as_str())
            .collect::<Vec<_>>(),
        vec![
            "late-ts-arrived-early",
            "mid-ts-arrived-mid",
            "early-ts-arrived-late",
            "anchor-tail",
        ]
    );

    let seed = store
        .fetch_centered_dm_message_window(seed_uuid(13), rid, cid, 0, 0)
        .unwrap()
        .unwrap();
    let page1 = store
        .fetch_dm_messages_older_than(seed.oldest_cursor.unwrap(), rid, cid, 2)
        .unwrap();
    assert_eq!(
        page1
            .messages
            .iter()
            .map(|m| m.text.as_str())
            .collect::<Vec<_>>(),
        vec!["mid-ts-arrived-mid", "early-ts-arrived-late"]
    );
    let page2 = store
        .fetch_dm_messages_older_than(page1.boundary_cursor.unwrap(), rid, cid, 2)
        .unwrap();
    assert_eq!(
        page2
            .messages
            .iter()
            .map(|m| m.text.as_str())
            .collect::<Vec<_>>(),
        vec!["late-ts-arrived-early"]
    );

    let mut merged = page2.messages;
    merged.extend(page1.messages);
    merged.extend(seed.messages);
    assert_eq!(merged, assembled.messages);
}

#[test]
fn initial_window_load_caps_at_200_rows_when_more_than_200_unread_exist() {
    use mc1_store::store::message_window::MAX_INITIAL_PAGE_SIZE;

    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(601);
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(0x60, 0).to_vec(),
            "R",
            mc1_store::backup::dto::PairingState::Paired,
            vec![],
            vec![],
        ))
        .unwrap();
    let (cid, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(seed_pubkey(0x62, 0), "Peer", ContactType::Chat, 0, 100),
        )
        .unwrap();
    let ch_id = store
        .apply_channel_batch_sync_plan(
            rid,
            &ChannelBatchSyncPlan {
                upserts: vec![ChannelSlotUpsert::InsertNew {
                    slot: mc1_codecs::ChannelSlotIndex(0),
                    name: "Public".to_owned(),
                    secret: meshcore::Secret::new([0x61; 16]),
                }],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap()[0]
        .id
        .0;

    for i in 1..=250u32 {
        store
            .save_message(&make_msg(
                seed_uuid(700 + i),
                rid,
                Some(cid),
                None,
                &format!("dm-{i}"),
                i,
                i64::from(i) * 1_000,
                MESSAGE_DIRECTION_INCOMING,
                MessageStatus::Received,
            ))
            .unwrap();
        store
            .save_message(&make_msg(
                seed_uuid(1_000 + i),
                rid,
                None,
                Some(ch_id),
                &format!("ch-{i}"),
                i,
                i64::from(i) * 1_000,
                MESSAGE_DIRECTION_INCOMING,
                MessageStatus::Received,
            ))
            .unwrap();
    }

    let dm_anchor = store
        .fetch_dm_message_window(rid, cid, Some(1_000), 50)
        .unwrap();
    assert_eq!(dm_anchor.messages.len(), MAX_INITIAL_PAGE_SIZE);
    assert!(dm_anchor.has_more);
    assert_eq!(dm_anchor.messages.first().unwrap().timestamp, 51);
    assert_eq!(dm_anchor.messages.last().unwrap().timestamp, 250);

    let dm_floor = store.fetch_dm_message_window(rid, cid, None, 500).unwrap();
    assert_eq!(dm_floor.messages.len(), MAX_INITIAL_PAGE_SIZE);
    assert!(dm_floor.has_more);

    let ch_anchor = store
        .fetch_channel_message_window(rid, ch_id, Some(1_000), 50)
        .unwrap();
    assert_eq!(ch_anchor.messages.len(), MAX_INITIAL_PAGE_SIZE);
    assert!(ch_anchor.has_more);
    assert_eq!(ch_anchor.messages.first().unwrap().timestamp, 51);
    assert_eq!(ch_anchor.messages.last().unwrap().timestamp, 250);
}

#[test]
fn window_anchor_and_paging_eqp_stay_aligned_with_unified_conversation_recompute() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(1_500);
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(0x70, 0).to_vec(),
            "R",
            mc1_store::backup::dto::PairingState::Paired,
            vec![],
            vec![],
        ))
        .unwrap();
    let alice_pk = seed_pubkey(0x71, 0);
    let (cid, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(alice_pk, "Alice", ContactType::Chat, 0, 100),
        )
        .unwrap();
    let ch_id = store
        .apply_channel_batch_sync_plan(
            rid,
            &ChannelBatchSyncPlan {
                upserts: vec![ChannelSlotUpsert::InsertNew {
                    slot: mc1_codecs::ChannelSlotIndex(0),
                    name: "Ops".to_owned(),
                    secret: meshcore::Secret::new([0x72; 16]),
                }],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap()[0]
        .id
        .0;

    let eqp_details = |sql: &str, params: &[&dyn rusqlite::ToSql]| -> Vec<String> {
        store
            .with_read(|conn| {
                let mut stmt = conn.prepare(&format!("EXPLAIN QUERY PLAN {sql}"))?;
                let rows = stmt.query_map(params, |r| r.get::<_, String>(3))?;
                rows.collect::<Result<Vec<_>, _>>().map_err(Into::into)
            })
            .unwrap()
    };
    let dm_eqp = eqp_details(
        "SELECT id FROM messages WHERE contact_id = ?1 AND +radio_id = ?2 AND +channel_id IS NULL ORDER BY sort_date_ms DESC, timestamp DESC, created_at_ms DESC, id DESC LIMIT ?3;",
        &[&&cid[..], &&rid[..], &50_i64],
    );
    assert!(
        dm_eqp
            .iter()
            .any(|d| d.contains("idx_messages_contact_sort"))
            && dm_eqp.iter().all(|d| !d.contains("TEMP B-TREE")),
        "unexpected DM window EQP: {dm_eqp:?}"
    );
    let ch_eqp = eqp_details(
        "SELECT id FROM messages WHERE channel_id = ?1 AND +radio_id = ?2 ORDER BY sort_date_ms DESC, timestamp DESC, created_at_ms DESC, id DESC LIMIT ?3;",
        &[&&ch_id[..], &&rid[..], &50_i64],
    );
    assert!(
        ch_eqp
            .iter()
            .any(|d| d.contains("idx_messages_channel_sort"))
            && ch_eqp.iter().all(|d| !d.contains("TEMP B-TREE")),
        "unexpected channel window EQP: {ch_eqp:?}"
    );

    let mut contact = store
        .fetch_contact_without_avatar_by_id(cid)
        .unwrap()
        .unwrap();
    for i in 1..=6u32 {
        let mut dm = make_msg(
            seed_uuid(1_600 + i),
            rid,
            Some(cid),
            None,
            &format!("dm-{i}"),
            1_700_000_000 + i,
            seed_date(i64::from(i) * 10),
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        );
        dm.sender_key_prefix = Some(alice_pk[..6].to_vec());
        dm.sender_timestamp = Some(1_700_000_000 + i);
        dm.contains_self_mention = i >= 4;
        let is_viewing = i <= 2;
        let (adm, _) = store
            .admit_direct_message_with_rules(&dm, 0, Some(&contact), None, is_viewing)
            .unwrap();
        if let DirectMessageAdmission::Saved(Some(updated)) = adm {
            contact = *updated;
        }
    }
    assert_eq!(contact.last_read_sort_date_ms, Some(seed_date(20)));
    assert_eq!(contact.last_read_message_id, Some(seed_uuid(1_602)));
    assert_eq!(
        (
            contact.unread_count,
            contact.unread_mention_count,
            contact.last_message_date_ms
        ),
        (4, 3, Some(seed_date(60)))
    );

    store.mark_mention_seen(seed_uuid(1_604)).unwrap();
    store
        .delete_message_with_parent_recompute(seed_uuid(1_606))
        .unwrap();
    let dm_after_del = store
        .fetch_contact_without_avatar_by_id(cid)
        .unwrap()
        .unwrap();
    assert_eq!(
        (
            dm_after_del.unread_count,
            dm_after_del.unread_mention_count,
            dm_after_del.last_message_date_ms
        ),
        (3, 1, Some(seed_date(50)))
    );
    let dm_win = store
        .fetch_dm_message_window(rid, cid, dm_after_del.last_read_sort_date_ms, 2)
        .unwrap();
    assert_eq!(
        dm_win.messages.iter().map(|m| m.id).collect::<Vec<_>>(),
        vec![
            seed_uuid(1_602),
            seed_uuid(1_603),
            seed_uuid(1_604),
            seed_uuid(1_605),
        ]
    );
    assert_eq!(
        store.mark_direct_mentions_seen_returning_ids(cid).unwrap(),
        vec![seed_uuid(1_605)]
    );
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_id(cid)
            .unwrap()
            .unwrap()
            .unread_mention_count,
        0
    );

    for (i, sender, mention) in [
        (1u32, "Alice", false),
        (2, "Alice", false),
        (3, "Bob", true),
        (4, "SpamBot", true),
        (5, "Alice", true),
        (6, "SpamBot", false),
    ] {
        let mut ch_msg = make_msg(
            seed_uuid(1_700 + i),
            rid,
            None,
            Some(ch_id),
            &format!("ch-{i}"),
            1_700_000_100 + i,
            seed_date(i64::from(i) * 10),
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        );
        ch_msg.sender_node_name = Some(sender.to_owned());
        ch_msg.contains_self_mention = mention;
        assert_eq!(
            store
                .save_received_channel_message(&ch_msg, i <= 2)
                .unwrap(),
            ChannelMessageSaveOutcome::Saved
        );
    }
    assert_eq!(
        store
            .delete_channel_messages_from_sender(rid, "SpamBot")
            .unwrap(),
        2
    );
    let ch_after_spam_del = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert_eq!(
        (
            ch_after_spam_del.unread_count,
            ch_after_spam_del.unread_mention_count,
            ch_after_spam_del.last_message_date_ms,
        ),
        (2, 2, Some(seed_date(50)))
    );
    let ch_win = store
        .fetch_channel_message_window(rid, ch_id, ch_after_spam_del.last_read_sort_date_ms, 1)
        .unwrap();
    assert_eq!(
        ch_win.messages.iter().map(|m| m.id).collect::<Vec<_>>(),
        vec![seed_uuid(1_702), seed_uuid(1_703), seed_uuid(1_705)]
    );
    assert_eq!(
        store
            .mark_channel_mentions_seen_returning_ids(rid, ch_id)
            .unwrap(),
        vec![seed_uuid(1_703), seed_uuid(1_705)]
    );
    assert_eq!(
        store
            .fetch_channel_by_id(ch_id)
            .unwrap()
            .unwrap()
            .unread_mention_count,
        0
    );
}
