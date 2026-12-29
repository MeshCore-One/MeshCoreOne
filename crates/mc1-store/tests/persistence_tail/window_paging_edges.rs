use crate::common::persistence_seeds::{
    make_device, make_msg, open_temp_store, seed_pubkey, seed_uuid,
};
use mc1_codecs::reactions::generate_message_hash;
use mc1_store::backup::dto::{DmDeliveryStatus, MessageStatus};
use mc1_store::channel_slots::{ChannelBatchSyncPlan, ChannelSlotUpsert};
use mc1_store::store::message_window::{MessagePageCursor, is_hidden_outgoing_reaction};
use mc1_store::store::messages::{MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING};
use std::collections::BTreeSet;

#[test]
fn cursor_walk_across_ties_cluster_reorders_and_hidden_reactions_has_zero_gaps_or_dups() {
    let (_dir, store) = open_temp_store();
    let (rid, cid) = (seed_uuid(1), seed_uuid(2));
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
    let mut visible = Vec::new();
    let mut save = |id, text: &str, ts, created, dir, status, is_vis| {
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
                created,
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
            1000.0,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
            true,
        );
    }
    for (id, txt, ts, ca) in [
        (20, "burst-a", 2000, 2005.0),
        (21, "burst-b", 2001, 2001.0),
        (22, "burst-c", 2001, 2002.0),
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
        3000.0,
        MESSAGE_DIRECTION_OUTGOING,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered),
        false,
    );
    save(
        hidden_b,
        &format!("🔥\n{hash_b}"),
        3001,
        3001.0,
        MESSAGE_DIRECTION_OUTGOING,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered),
        false,
    );
    save(
        failed_react,
        &format!("🎉\n{hash_a}"),
        3002,
        3002.0,
        MESSAGE_DIRECTION_OUTGOING,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Failed),
        true,
    );
    save(
        tail_id,
        "tail",
        4000,
        4000.0,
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
    let (r_a, r_b, c_a, c_b) = (seed_uuid(1), seed_uuid(2), seed_uuid(3), seed_uuid(4));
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
    for ts in 1..=10u32 {
        store
            .save_message(&make_msg(
                seed_uuid(100 + ts),
                r_a,
                Some(c_a),
                None,
                &format!("m{ts}"),
                ts,
                f64::from(ts),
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
            5.0,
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
            5.0,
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

    store
        .save_message(&make_msg(
            seed_uuid(203),
            r_a,
            Some(c_a),
            Some(ra_ch0),
            "channel-with-contact-id",
            11,
            11.0,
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
        .fetch_dm_message_window(r_a, c_a, Some(4.0), 3)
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
                f64::from(ts * 10),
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
            25.0,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();
    let ch_win = store
        .fetch_channel_message_window(r_a, ra_ch2, Some(30.0), 2)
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
        10.0,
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
        20.0,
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
        30.0,
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    for msg in [&dm_valid, &dm_wrong_radio, &ch_with_contact] {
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
    let (rid, cid) = (seed_uuid(1), seed_uuid(2));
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
    let rows = [
        (10u32, "early-ts-arrived-late", 100u32, 1003.0f64),
        (11, "mid-ts-arrived-mid", 101, 1002.0),
        (12, "late-ts-arrived-early", 102, 1001.0),
        (13, "anchor-tail", 200, 2000.0),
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
    let (rid, cid) = (seed_uuid(601), seed_uuid(602));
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
                f64::from(i),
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
                f64::from(i),
                MESSAGE_DIRECTION_INCOMING,
                MessageStatus::Received,
            ))
            .unwrap();
    }

    let dm_anchor = store
        .fetch_dm_message_window(rid, cid, Some(1.0), 50)
        .unwrap();
    assert_eq!(dm_anchor.messages.len(), MAX_INITIAL_PAGE_SIZE);
    assert!(dm_anchor.has_more);
    assert_eq!(dm_anchor.messages.first().unwrap().timestamp, 51);
    assert_eq!(dm_anchor.messages.last().unwrap().timestamp, 250);

    let dm_floor = store.fetch_dm_message_window(rid, cid, None, 500).unwrap();
    assert_eq!(dm_floor.messages.len(), MAX_INITIAL_PAGE_SIZE);
    assert!(dm_floor.has_more);

    let ch_anchor = store
        .fetch_channel_message_window(rid, ch_id, Some(1.0), 50)
        .unwrap();
    assert_eq!(ch_anchor.messages.len(), MAX_INITIAL_PAGE_SIZE);
    assert!(ch_anchor.has_more);
    assert_eq!(ch_anchor.messages.first().unwrap().timestamp, 51);
    assert_eq!(ch_anchor.messages.last().unwrap().timestamp, 250);
}
