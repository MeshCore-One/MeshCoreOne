use crate::common::persistence_seeds::{
    make_device, make_msg, open_temp_store, seed_pubkey, seed_uuid,
};
use mc1_codecs::reactions::generate_message_hash;
use mc1_store::store::message_window::{MessagePageCursor, is_hidden_outgoing_reaction};
use mc1_store::store::messages::{
    MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING, MESSAGE_STATUS_DELIVERED,
    MESSAGE_STATUS_FAILED,
};
use std::collections::BTreeSet;

#[test]
fn cursor_walk_across_ties_cluster_reorders_and_hidden_reactions_has_zero_gaps_or_dups() {
    let (_dir, store) = open_temp_store();
    let (rid, cid) = (seed_uuid(1), seed_uuid(2));
    store
        .save_device(&make_device(
            seed_uuid(9001),
            rid,
            seed_pubkey(0x01, 0).to_vec(),
            "R",
            true,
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
            MESSAGE_STATUS_DELIVERED,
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
            MESSAGE_STATUS_DELIVERED,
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
        MESSAGE_STATUS_DELIVERED,
        false,
    );
    save(
        hidden_b,
        &format!("🔥\n{hash_b}"),
        3001,
        3001.0,
        MESSAGE_DIRECTION_OUTGOING,
        MESSAGE_STATUS_DELIVERED,
        false,
    );
    save(
        failed_react,
        &format!("🎉\n{hash_a}"),
        3002,
        3002.0,
        MESSAGE_DIRECTION_OUTGOING,
        MESSAGE_STATUS_FAILED,
        true,
    );
    save(
        tail_id,
        "tail",
        4000,
        4000.0,
        MESSAGE_DIRECTION_INCOMING,
        MESSAGE_STATUS_DELIVERED,
        true,
    );

    assert!(
        store
            .fetch_centered_dm_message_window_no_preview(hidden_a, rid, cid, 5, 5)
            .unwrap()
            .is_none()
    );
    assert!(
        store
            .fetch_centered_dm_message_window_no_preview(failed_react, rid, cid, 1, 1)
            .unwrap()
            .is_some()
    );

    let expected: BTreeSet<_> = visible.into_iter().collect();
    for (seed_id, older) in [(tail_id, true), (seed_uuid(10), false)] {
        let win = store
            .fetch_centered_dm_message_window_no_preview(seed_id, rid, cid, 0, 0)
            .unwrap()
            .unwrap();
        let mut got: Vec<_> = win
            .messages
            .iter()
            .filter(|m| !is_hidden_outgoing_reaction(&m.message, true))
            .map(|m| m.message.id)
            .collect();
        let (mut cur, mut more) = if older {
            (win.oldest_cursor, win.has_more_older)
        } else {
            (win.newest_cursor, win.has_more_newer)
        };
        while more {
            let page = if older {
                store
                    .fetch_dm_messages_older_than_no_preview(cur.unwrap(), rid, cid, 2)
                    .unwrap()
            } else {
                store
                    .fetch_dm_messages_newer_than_no_preview(cur.unwrap(), rid, cid, 2)
                    .unwrap()
            };
            got.extend(
                page.messages
                    .iter()
                    .filter(|m| !is_hidden_outgoing_reaction(&m.message, true))
                    .map(|m| m.message.id),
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
            seed_uuid(9002),
            r_a,
            seed_pubkey(0x02, 0).to_vec(),
            "RA",
            true,
            vec![],
            vec![],
        ))
        .unwrap();
    store
        .save_device(&make_device(
            seed_uuid(9003),
            r_b,
            seed_pubkey(0x03, 0).to_vec(),
            "RB",
            false,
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
                MESSAGE_STATUS_DELIVERED,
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
            MESSAGE_STATUS_DELIVERED,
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
            MESSAGE_STATUS_DELIVERED,
        ))
        .unwrap();

    store
        .save_message(&make_msg(
            seed_uuid(203),
            r_a,
            Some(c_a),
            Some(0),
            "channel-with-contact-id",
            11,
            11.0,
            MESSAGE_DIRECTION_INCOMING,
            MESSAGE_STATUS_DELIVERED,
        ))
        .unwrap();

    let w_floor = store
        .fetch_dm_message_window_no_preview(r_a, c_a, None, 3)
        .unwrap();
    assert_eq!(
        w_floor
            .messages
            .iter()
            .map(|m| m.message.timestamp)
            .collect::<Vec<_>>(),
        vec![8, 9, 10]
    );
    assert!(w_floor.has_more);
    let w_anchor = store
        .fetch_dm_message_window_no_preview(r_a, c_a, Some(4.0), 3)
        .unwrap();
    assert!(w_anchor.has_more && w_anchor.messages.len() == 7);
    let w_all = store
        .fetch_dm_message_window_no_preview(r_a, c_a, None, 11)
        .unwrap();
    assert!(!w_all.has_more && w_all.messages.len() == 10);
    assert!(
        w_all
            .messages
            .iter()
            .all(|m| m.message.radio_id == r_a && m.message.channel_index.is_none())
    );
    let w_rb = store
        .fetch_dm_message_window_no_preview(r_b, c_a, None, 10)
        .unwrap();
    assert_eq!(w_rb.messages.len(), 1);
    assert_eq!(w_rb.messages[0].message.text, "wrong-radio");

    assert!(
        store
            .fetch_centered_dm_message_window_no_preview(seed_uuid(105), r_b, c_a, 5, 5)
            .unwrap()
            .is_none()
    );
    let dmc = store
        .fetch_centered_dm_message_window_no_preview(seed_uuid(105), r_a, c_a, 2, 2)
        .unwrap()
        .unwrap();
    assert_eq!(
        dmc.messages
            .iter()
            .map(|m| m.message.id)
            .collect::<Vec<_>>(),
        (103..=107).map(seed_uuid).collect::<Vec<_>>()
    );
    let dmc_dtos: Vec<_> = dmc.messages.iter().map(|m| m.message.clone()).collect();
    let (b_old, b_new) = MessagePageCursor::boundaries(&dmc_dtos);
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
                Some(2),
                &format!("c{ts}"),
                ts * 10,
                f64::from(ts * 10),
                MESSAGE_DIRECTION_INCOMING,
                MESSAGE_STATUS_DELIVERED,
            ))
            .unwrap();
    }
    store
        .save_message(&make_msg(
            seed_uuid(399),
            r_b,
            None,
            Some(2),
            "other",
            25,
            25.0,
            MESSAGE_DIRECTION_INCOMING,
            MESSAGE_STATUS_DELIVERED,
        ))
        .unwrap();
    let ch_win = store
        .fetch_channel_message_window_no_preview(r_a, 2, Some(30.0), 2)
        .unwrap();
    assert_eq!(
        ch_win
            .messages
            .iter()
            .map(|m| m.message.timestamp)
            .collect::<Vec<_>>(),
        vec![30, 40, 50]
    );
    assert!(ch_win.has_more);
    let chc = store
        .fetch_centered_channel_message_window_no_preview(seed_uuid(303), r_a, 2, 1, 1)
        .unwrap()
        .unwrap();
    assert_eq!(
        chc.messages
            .iter()
            .map(|m| m.message.id)
            .collect::<Vec<_>>(),
        (302..=304).map(seed_uuid).collect::<Vec<_>>()
    );
    assert!(chc.has_more_older && chc.has_more_newer);
    let ch_old = store
        .fetch_channel_messages_older_than_no_preview(chc.oldest_cursor.unwrap(), r_a, 2, 5)
        .unwrap();
    let ch_new = store
        .fetch_channel_messages_newer_than_no_preview(chc.newest_cursor.unwrap(), r_a, 2, 5)
        .unwrap();
    assert_eq!(
        ch_old
            .messages
            .iter()
            .map(|m| m.message.id)
            .collect::<Vec<_>>(),
        vec![seed_uuid(301)]
    );
    assert_eq!(
        ch_new
            .messages
            .iter()
            .map(|m| m.message.id)
            .collect::<Vec<_>>(),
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
    let mut dm_valid = make_msg(
        seed_uuid(401),
        r_a,
        Some(contact_id),
        None,
        "dm-ok",
        10,
        10.0,
        MESSAGE_DIRECTION_INCOMING,
        MESSAGE_STATUS_DELIVERED,
    );
    dm_valid.is_read = false;
    let mut dm_wrong_radio = make_msg(
        seed_uuid(402),
        r_b,
        Some(contact_id),
        None,
        "dm-wrong-radio",
        20,
        20.0,
        MESSAGE_DIRECTION_INCOMING,
        MESSAGE_STATUS_DELIVERED,
    );
    dm_wrong_radio.is_read = false;
    let mut ch_with_contact = make_msg(
        seed_uuid(403),
        r_a,
        Some(contact_id),
        Some(0),
        "ch-with-contact",
        30,
        30.0,
        MESSAGE_DIRECTION_INCOMING,
        MESSAGE_STATUS_DELIVERED,
    );
    ch_with_contact.is_read = false;
    for msg in [&dm_valid, &dm_wrong_radio, &ch_with_contact] {
        store.save_message(msg).unwrap();
    }

    let rb_witness = store
        .fetch_dm_message_window_no_preview(r_b, contact_id, None, 10)
        .unwrap();
    assert_eq!(rb_witness.messages.len(), 1);
    assert_eq!(rb_witness.messages[0].message.id, dm_wrong_radio.id);

    let for_contact = store.fetch_messages_for_contact(contact_id, 10, 0).unwrap();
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
            seed_uuid(9004),
            rid,
            seed_pubkey(0x04, 0).to_vec(),
            "R",
            true,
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
                MESSAGE_STATUS_DELIVERED,
            ))
            .unwrap();
    }

    let assembled = store
        .fetch_dm_message_window_no_preview(rid, cid, None, 10)
        .unwrap();
    assert_eq!(
        assembled
            .messages
            .iter()
            .map(|m| m.message.text.as_str())
            .collect::<Vec<_>>(),
        vec![
            "late-ts-arrived-early",
            "mid-ts-arrived-mid",
            "early-ts-arrived-late",
            "anchor-tail",
        ]
    );

    let seed = store
        .fetch_centered_dm_message_window_no_preview(seed_uuid(13), rid, cid, 0, 0)
        .unwrap()
        .unwrap();
    let page1 = store
        .fetch_dm_messages_older_than_no_preview(seed.oldest_cursor.unwrap(), rid, cid, 2)
        .unwrap();
    assert_eq!(
        page1
            .messages
            .iter()
            .map(|m| m.message.text.as_str())
            .collect::<Vec<_>>(),
        vec!["mid-ts-arrived-mid", "early-ts-arrived-late"]
    );
    let page2 = store
        .fetch_dm_messages_older_than_no_preview(page1.boundary_cursor.unwrap(), rid, cid, 2)
        .unwrap();
    assert_eq!(
        page2
            .messages
            .iter()
            .map(|m| m.message.text.as_str())
            .collect::<Vec<_>>(),
        vec!["late-ts-arrived-early"]
    );

    let mut merged = page2.messages;
    merged.extend(page1.messages);
    merged.extend(seed.messages);
    assert_eq!(merged, assembled.messages);
}
