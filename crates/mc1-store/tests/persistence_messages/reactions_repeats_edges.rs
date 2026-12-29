use crate::common::persistence_seeds::{
    make_contact_frame, make_device, make_msg as seed_msg, open_temp_store, seed_date, seed_pubkey,
    seed_uuid,
};
use mc1_store::backup::dto::{
    BroadcastDeliveryStatus, DmDeliveryStatus, MessageDto, MessageStatus,
};
use mc1_store::channel_slots::{ChannelBatchSyncPlan, ChannelSlotUpsert};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::store::diagnostics::{ChannelMessageRegionUpdate, DmMessageRegionUpdate};
use mc1_store::store::messages::{
    IncomingCanonicalContext, IncomingPathAdmission, MESSAGE_DIRECTION_INCOMING,
    MESSAGE_DIRECTION_OUTGOING,
};
use mc1_store::store::{PendingSendDestination, PendingSendDto, PendingSendTarget};
use meshcore::{ContactType, FLOOD_PATH_LEN_SENTINEL, RouteType};
use std::collections::BTreeSet;

fn seed_channel(
    store: &mc1_store::db::SqliteStore,
    rid: UuidBytes,
    slot: u8,
    secret_byte: u8,
) -> UuidBytes {
    store
        .apply_channel_batch_sync_plan(
            rid,
            &ChannelBatchSyncPlan {
                upserts: vec![ChannelSlotUpsert::InsertNew {
                    slot: mc1_codecs::ChannelSlotIndex(slot),
                    name: format!("Ch{slot}"),
                    secret: meshcore::Secret::new([secret_byte; 16]),
                }],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap()[0]
        .id
        .0
}

fn make_msg(
    id: UuidBytes,
    radio_id: UuidBytes,
    channel_id: Option<UuidBytes>,
    text: &str,
    ts: u32,
    epoch: f64,
) -> MessageDto {
    let mut m = seed_msg(
        id,
        radio_id,
        None,
        channel_id,
        text,
        ts,
        epoch,
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    m.path_length = 0xFF;
    m.sender_node_name = None;
    m
}

#[test]
fn admit_incoming_path_canonical_context_and_region_route_backfill() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(701);
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(1, 0).to_vec(),
            "Radio",
            mc1_store::backup::dto::PairingState::Paired,
            Vec::new(),
            Vec::new(),
        ))
        .unwrap();
    let ch0 = seed_channel(&store, rid, 0, 0x11);

    let (unscoped, ambig, keep_ambig, keep_route) = (
        seed_uuid(702),
        seed_uuid(703),
        seed_uuid(704),
        seed_uuid(705),
    );
    let mut m_keep_ambig = make_msg(
        keep_ambig,
        rid,
        Some(ch0),
        "ka",
        1_703_700_003,
        seed_date(5),
    );
    m_keep_ambig.region_scope_matches = vec!["North".into(), "South".into()];
    let mut m_keep_route = make_msg(
        keep_route,
        rid,
        Some(ch0),
        "kr",
        1_703_700_004,
        seed_date(7),
    );
    m_keep_route.route_type = Some(RouteType::TcFlood.as_byte());
    for m in [
        make_msg(unscoped, rid, Some(ch0), "u", 1_703_700_001, seed_date(1)),
        make_msg(ambig, rid, Some(ch0), "a", 1_703_700_002, seed_date(3)),
        m_keep_ambig,
        m_keep_route,
    ] {
        store.save_message(&m).unwrap();
    }

    let admit = |id, path: &[u8], dt, route: RouteType, scope: Option<&str>, matches: &[&str]| {
        store.admit_incoming_path(
            id,
            path,
            1,
            Some(5.0),
            Some(-80),
            seed_date(dt),
            None,
            Some(&IncomingCanonicalContext {
                route_type: Some(i64::from(route.as_byte())),
                region_scope: scope.map(ToOwned::to_owned),
                region_scope_matches: matches.iter().map(|s| (*s).to_owned()).collect(),
            }),
        )
    };
    assert_eq!(
        admit(unscoped, &[0x11], 2, RouteType::Flood, None, &[]).unwrap(),
        IncomingPathAdmission::AdoptedCanonical
    );
    let _ = admit(
        ambig,
        &[0x22],
        4,
        RouteType::TcFlood,
        None,
        &["North", "South"],
    )
    .unwrap();
    let _ = admit(
        keep_ambig,
        &[0x33],
        6,
        RouteType::TcFlood,
        Some("Other"),
        &["Other"],
    )
    .unwrap();
    let _ = admit(
        keep_route,
        &[0x44],
        8,
        RouteType::Flood,
        Some("Cascade"),
        &["Cascade"],
    )
    .unwrap();

    let (su, sa, ska, skr) = (
        store.fetch_message(unscoped).unwrap().unwrap(),
        store.fetch_message(ambig).unwrap().unwrap(),
        store.fetch_message(keep_ambig).unwrap().unwrap(),
        store.fetch_message(keep_route).unwrap().unwrap(),
    );
    assert_eq!(
        (
            su.route_type,
            su.region_scope,
            su.region_scope_matches.is_empty()
        ),
        (Some(RouteType::Flood.as_byte()), None, true)
    );
    assert_eq!(
        (sa.route_type, sa.region_scope, sa.region_scope_matches),
        (
            Some(RouteType::TcFlood.as_byte()),
            None,
            vec!["North".to_owned(), "South".to_owned()]
        )
    );
    assert_eq!(
        (ska.route_type, ska.region_scope, ska.region_scope_matches),
        (
            Some(RouteType::TcFlood.as_byte()),
            None,
            vec!["North".to_owned(), "South".to_owned()]
        )
    );
    assert_eq!(
        (
            skr.route_type,
            skr.region_scope.as_deref(),
            skr.region_scope_matches
        ),
        (
            Some(RouteType::TcFlood.as_byte()),
            Some("Cascade"),
            vec!["Cascade".into()]
        )
    );

    let (inc_unk, out_id, dm_unk) = (seed_uuid(706), seed_uuid(707), seed_uuid(708));
    let mut m_out = make_msg(out_id, rid, Some(ch0), "out", 1_703_800_002, seed_date(10));
    m_out.direction = MESSAGE_DIRECTION_OUTGOING;
    m_out.status = MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent);
    let mut m_dm = make_msg(dm_unk, rid, None, "dm", 1_703_800_003, seed_date(11));
    m_dm.contact_id = Some(seed_uuid(709));
    m_dm.sender_key_prefix = Some(vec![0xAB, 0xCD]);
    for m in [
        make_msg(inc_unk, rid, Some(ch0), "inc", 1_703_800_001, seed_date(9)),
        m_out,
        m_dm,
    ] {
        store.save_message(&m).unwrap();
    }
    store
        .batch_update_message_regions(&[
            (inc_unk, None, vec![]),
            (out_id, Some("Cascade".into()), vec!["Cascade".into()]),
        ])
        .unwrap();
    store
        .batch_update_channel_message_region(
            rid,
            &[ChannelMessageRegionUpdate {
                channel_id: ch0,
                sender_timestamp: 1_703_800_001,
                region_scope: Some("Cascade".into()),
                region_scope_matches: vec!["Cascade".into()],
            }],
        )
        .unwrap();
    store
        .batch_update_dm_message_region(
            rid,
            &[DmMessageRegionUpdate {
                sender_prefix_byte: 0xAB,
                sender_timestamp: 1_703_800_003,
                region_scope: Some("Germany".into()),
                region_scope_matches: vec!["Germany".into()],
            }],
        )
        .unwrap();
    assert_eq!(
        store.fetch_message(inc_unk).unwrap().unwrap().route_type,
        Some(RouteType::TcFlood.as_byte())
    );
    assert_eq!(
        store.fetch_message(out_id).unwrap().unwrap().route_type,
        None
    );
    assert_eq!(
        store.fetch_message(dm_unk).unwrap().unwrap().route_type,
        Some(RouteType::TcFlood.as_byte())
    );
}

#[test]
fn outgoing_admit_sent_echo_deduplicates_identical_path_repeats_without_rx_log() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(801);
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(2, 0).to_vec(),
            "Radio",
            mc1_store::backup::dto::PairingState::Paired,
            Vec::new(),
            Vec::new(),
        ))
        .unwrap();

    let ch0 = seed_channel(&store, rid, 0, 0x22);

    let out_id = seed_uuid(802);
    let mut m_out = make_msg(
        out_id,
        rid,
        Some(ch0),
        "echo-out",
        1_703_900_001,
        seed_date(1),
    );
    m_out.direction = MESSAGE_DIRECTION_OUTGOING;
    m_out.status = MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent);
    store.save_message(&m_out).unwrap();

    let c1 = store
        .admit_sent_echo(
            out_id,
            1_703_900_001,
            seed_date(2),
            &[0xAA, 0xBB],
            2,
            Some(4.5),
            Some(-75),
            None,
        )
        .unwrap();
    let c2 = store
        .admit_sent_echo(
            out_id,
            1_703_900_001,
            seed_date(3),
            &[0xAA, 0xBB],
            2,
            Some(5.0),
            Some(-72),
            None,
        )
        .unwrap();
    let c3 = store
        .admit_sent_echo(
            out_id,
            1_703_900_001,
            seed_date(4),
            &[0xCC, 0xDD],
            2,
            Some(5.5),
            Some(-70),
            None,
        )
        .unwrap();
    assert_eq!((c1, c2, c3), (Some(1), None, Some(2)));
    assert_eq!(store.fetch_message_repeats(out_id).unwrap().len(), 2);
    assert_eq!(
        store.fetch_message(out_id).unwrap().unwrap().heard_repeats,
        2
    );

    let inc_id = seed_uuid(803);
    store
        .save_message(&make_msg(
            inc_id,
            rid,
            Some(ch0),
            "inc",
            1_703_900_002,
            seed_date(4),
        ))
        .unwrap();
    assert_eq!(
        store
            .admit_incoming_path(
                inc_id,
                &[0x11],
                1,
                Some(3.0),
                Some(-80),
                seed_date(5),
                None,
                None,
            )
            .unwrap(),
        IncomingPathAdmission::AdoptedCanonical
    );
    assert_eq!(
        store
            .admit_incoming_path(
                inc_id,
                &[0xAA, 0xBB],
                2,
                Some(4.0),
                Some(-78),
                seed_date(6),
                None,
                None,
            )
            .unwrap(),
        IncomingPathAdmission::RecordedExtra(1)
    );
    assert_eq!(
        store
            .admit_incoming_path(
                inc_id,
                &[0xAA, 0xBB],
                2,
                Some(4.2),
                Some(-77),
                seed_date(7),
                None,
                None,
            )
            .unwrap(),
        IncomingPathAdmission::Unchanged
    );
    assert_eq!(store.fetch_message_repeats(inc_id).unwrap().len(), 1);
    assert_eq!(
        store.fetch_message(inc_id).unwrap().unwrap().heard_repeats,
        1
    );
}

#[test]
fn find_active_outgoing_dm_matches_active_statuses_newest_and_isolates_radio() {
    let (_dir, store) = open_temp_store();
    let (rid1, rid2) = (seed_uuid(810), seed_uuid(811));
    store
        .save_device(&make_device(
            rid1,
            seed_pubkey(0x10, 0).to_vec(),
            "Radio1",
            mc1_store::backup::dto::PairingState::Paired,
            Vec::new(),
            Vec::new(),
        ))
        .unwrap();
    store
        .save_device(&make_device(
            rid2,
            seed_pubkey(0x20, 0).to_vec(),
            "Radio2",
            mc1_store::backup::dto::PairingState::Paired,
            Vec::new(),
            Vec::new(),
        ))
        .unwrap();

    let alice_r1 = store
        .save_contact_from_frame(
            rid1,
            &make_contact_frame(seed_pubkey(0xAA, 1), "Alice", ContactType::Chat, 0, 100),
        )
        .unwrap()
        .0;
    let bob_r1 = store
        .save_contact_from_frame(
            rid1,
            &make_contact_frame(seed_pubkey(0xBB, 2), "Bob", ContactType::Chat, 0, 100),
        )
        .unwrap()
        .0;
    let alice_r2 = store
        .save_contact_from_frame(
            rid2,
            &make_contact_frame(seed_pubkey(0xAA, 3), "Alice2", ContactType::Chat, 0, 100),
        )
        .unwrap()
        .0;

    let save_dm = |id, rid, cid, ts, dt, dir, status| {
        store
            .save_message(&seed_msg(
                id,
                rid,
                Some(cid),
                None,
                "dm",
                ts,
                seed_date(dt),
                dir,
                status,
            ))
            .unwrap();
    };

    save_dm(
        seed_uuid(820),
        rid1,
        alice_r1,
        1001,
        10,
        MESSAGE_DIRECTION_OUTGOING,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered),
    );
    save_dm(
        seed_uuid(821),
        rid1,
        alice_r1,
        1002,
        20,
        MESSAGE_DIRECTION_OUTGOING,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Failed),
    );
    save_dm(
        seed_uuid(822),
        rid1,
        alice_r1,
        1003,
        30,
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    save_dm(
        seed_uuid(823),
        rid1,
        bob_r1,
        1004,
        40,
        MESSAGE_DIRECTION_OUTGOING,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Sent),
    );
    save_dm(
        seed_uuid(824),
        rid2,
        alice_r2,
        1005,
        50,
        MESSAGE_DIRECTION_OUTGOING,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Sent),
    );

    assert_eq!(store.find_active_outgoing_dm(rid1, 0xAA).unwrap(), None);
    assert_eq!(
        store.find_active_outgoing_dm(rid1, 0xBB).unwrap(),
        Some((seed_uuid(823), 1004))
    );
    assert_eq!(
        store.find_active_outgoing_dm(rid2, 0xAA).unwrap(),
        Some((seed_uuid(824), 1005))
    );

    for (idx, status) in [
        MessageStatus::DmOutgoing(DmDeliveryStatus::Pending),
        MessageStatus::DmOutgoing(DmDeliveryStatus::Sent),
    ]
    .into_iter()
    .enumerate()
    {
        let mid = seed_uuid(830 + idx as u32);
        let ts = 2000 + idx as u32;
        save_dm(
            mid,
            rid1,
            alice_r1,
            ts,
            60 + idx as i64,
            MESSAGE_DIRECTION_OUTGOING,
            status,
        );
        assert_eq!(
            store.find_active_outgoing_dm(rid1, 0xAA).unwrap(),
            Some((mid, ts))
        );
    }
}

#[test]
fn admit_sent_echo_allows_multiple_unknown_path_direct_echoes_without_colliding_zero_hop_flood() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(840);
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(3, 0).to_vec(),
            "Radio",
            mc1_store::backup::dto::PairingState::Paired,
            Vec::new(),
            Vec::new(),
        ))
        .unwrap();

    let msg_id = seed_uuid(842);
    store
        .save_message(&seed_msg(
            msg_id,
            rid,
            Some(seed_uuid(843)),
            None,
            "direct dm",
            1_703_950_001,
            seed_date(1),
            MESSAGE_DIRECTION_OUTGOING,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Sent),
        ))
        .unwrap();

    let rx1 = seed_uuid(844);
    let rx2 = seed_uuid(845);
    let rx3 = seed_uuid(846);
    let rx4 = seed_uuid(847);

    assert_eq!(
        store
            .admit_sent_echo(
                msg_id,
                1_703_950_001,
                seed_date(2),
                &[],
                FLOOD_PATH_LEN_SENTINEL,
                Some(5.0),
                Some(-70),
                Some(rx1),
            )
            .unwrap(),
        Some(1)
    );
    assert_eq!(
        store
            .admit_sent_echo(
                msg_id,
                1_703_950_001,
                seed_date(2),
                &[],
                FLOOD_PATH_LEN_SENTINEL,
                Some(5.0),
                Some(-70),
                Some(rx1),
            )
            .unwrap(),
        None
    );
    assert_eq!(
        store
            .admit_sent_echo(
                msg_id,
                1_703_950_001,
                seed_date(3),
                &[],
                FLOOD_PATH_LEN_SENTINEL,
                Some(4.5),
                Some(-72),
                Some(rx2),
            )
            .unwrap(),
        Some(2)
    );

    assert_eq!(
        store
            .admit_sent_echo(
                msg_id,
                1_703_950_001,
                seed_date(4),
                &[],
                0,
                Some(6.0),
                Some(-65),
                Some(rx3),
            )
            .unwrap(),
        Some(3)
    );
    assert_eq!(
        store
            .admit_sent_echo(
                msg_id,
                1_703_950_001,
                seed_date(5),
                &[],
                0,
                Some(6.0),
                Some(-65),
                Some(rx4),
            )
            .unwrap(),
        None
    );
    assert_eq!(store.fetch_message_repeats(msg_id).unwrap().len(), 3);
    assert_eq!(
        store.fetch_message(msg_id).unwrap().unwrap().heard_repeats,
        3
    );
}

#[test]
fn stage_pending_send_for_retry_clears_repeats_across_statuses_and_reports_flag() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(850);
    let cid = seed_uuid(851);
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(4, 0).to_vec(),
            "Radio",
            mc1_store::backup::dto::PairingState::Paired,
            Vec::new(),
            Vec::new(),
        ))
        .unwrap();

    let make_pending = |pid, mid| PendingSendDto {
        id: pid,
        radio_id: rid,
        target: PendingSendTarget::TextSend {
            message_id: mid,
            destination: PendingSendDestination::Direct(cid),
        },
        is_resend: true,
        is_single_attempt: false,
        message_text: String::new(),
        message_timestamp: 0,
        local_node_name: None,
        sequence: 0,
        enqueued_at: seed_date(10),
        attempt_count: Some(0),
        next_wire_attempt: 0,
        ack_codes: None,
        ack_sent_at: None,
        ack_deadline: None,
    };

    for (idx, status) in [
        MessageStatus::DmOutgoing(DmDeliveryStatus::Failed),
        MessageStatus::DmOutgoing(DmDeliveryStatus::Sent),
        MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered),
    ]
    .into_iter()
    .enumerate()
    {
        let mid = seed_uuid(860 + idx as u32);
        let ts = 1_703_960_000 + idx as u32;
        store
            .save_message(&seed_msg(
                mid,
                rid,
                Some(cid),
                None,
                "retry me",
                ts,
                seed_date(idx as i64),
                MESSAGE_DIRECTION_OUTGOING,
                status,
            ))
            .unwrap();
        assert_eq!(
            store
                .admit_sent_echo(
                    mid,
                    ts,
                    seed_date(5),
                    &[0xAA],
                    1,
                    Some(3.0),
                    Some(-80),
                    None
                )
                .unwrap(),
            Some(1)
        );
        assert_eq!(store.fetch_message_repeats(mid).unwrap().len(), 1);

        let (_seq, cleared) = store
            .stage_pending_send_for_retry(
                mid,
                None,
                &make_pending(seed_uuid(870 + idx as u32), mid),
            )
            .unwrap();
        assert!(cleared);
        assert!(store.fetch_message_repeats(mid).unwrap().is_empty());
        assert_eq!(store.fetch_message(mid).unwrap().unwrap().heard_repeats, 0);

        let (_seq2, cleared_again) = store
            .stage_pending_send_for_retry(
                mid,
                None,
                &make_pending(seed_uuid(880 + idx as u32), mid),
            )
            .unwrap();
        assert!(!cleared_again);
    }
}

#[test]
fn fetch_failed_send_conversation_keys_tracks_unseen_failed_dm_summary() {
    let (_dir, store) = open_temp_store();
    let (rid1, rid2) = (seed_uuid(890), seed_uuid(891));
    store
        .save_device(&make_device(
            rid1,
            seed_pubkey(5, 0).to_vec(),
            "Radio1",
            mc1_store::backup::dto::PairingState::Paired,
            Vec::new(),
            Vec::new(),
        ))
        .unwrap();
    store
        .save_device(&make_device(
            rid2,
            seed_pubkey(6, 0).to_vec(),
            "Radio2",
            mc1_store::backup::dto::PairingState::Paired,
            Vec::new(),
            Vec::new(),
        ))
        .unwrap();
    store
        .apply_channel_batch_sync_plan(
            rid1,
            &ChannelBatchSyncPlan {
                upserts: vec![ChannelSlotUpsert::InsertNew {
                    slot: mc1_codecs::ChannelSlotIndex(0),
                    name: "Public".to_owned(),
                    secret: meshcore::Secret::new([0x11; 16]),
                }],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap();
    let ch_id = store.fetch_channel_by_index(rid1, 0).unwrap().unwrap().id;

    let (c_old, c_new, c_other) = (seed_uuid(895), seed_uuid(896), seed_uuid(897));

    let mut older_dm = seed_msg(
        seed_uuid(900),
        rid1,
        Some(c_old),
        None,
        "older fail",
        100,
        seed_date(10),
        MESSAGE_DIRECTION_OUTGOING,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Failed),
    );
    older_dm.heard_repeats = 1;
    let mut newer_dm = seed_msg(
        seed_uuid(901),
        rid1,
        Some(c_new),
        None,
        "newer fail",
        101,
        seed_date(20),
        MESSAGE_DIRECTION_OUTGOING,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Failed),
    );
    newer_dm.heard_repeats = 3;
    let mut failed_channel = seed_msg(
        seed_uuid(902),
        rid1,
        None,
        Some(ch_id),
        "ch fail",
        102,
        seed_date(30),
        MESSAGE_DIRECTION_OUTGOING,
        MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Failed),
    );
    failed_channel.heard_repeats = 9;
    let mut incoming_msg = seed_msg(
        seed_uuid(903),
        rid1,
        Some(c_old),
        None,
        "inc msg",
        103,
        seed_date(40),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    incoming_msg.heard_repeats = 7;
    let mut other_radio_dm = seed_msg(
        seed_uuid(904),
        rid2,
        Some(c_other),
        None,
        "other radio fail",
        104,
        seed_date(50),
        MESSAGE_DIRECTION_OUTGOING,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Failed),
    );
    other_radio_dm.heard_repeats = 5;

    for m in [
        older_dm,
        newer_dm,
        failed_channel,
        incoming_msg,
        other_radio_dm,
    ] {
        store.save_message(&m).unwrap();
    }

    let keys = store.fetch_failed_send_conversation_keys(rid1).unwrap();
    assert_eq!(keys.unseen_failed_dm_count, 2);
    assert_eq!(keys.newest_failed_dm_repeats_heard, 3);
    assert_eq!(keys.newest_failed_dm_contact_id, Some(c_new));
    assert!(keys.contact_ids.contains(&c_old));
    assert!(keys.contact_ids.contains(&c_new));
    assert!(keys.channel_ids.contains(&ch_id));

    store.mark_failed_sends_seen_for_contact(c_new).unwrap();
    let after_one = store.fetch_failed_send_conversation_keys(rid1).unwrap();
    assert_eq!(after_one.unseen_failed_dm_count, 1);
    assert_eq!(after_one.newest_failed_dm_repeats_heard, 1);
    assert_eq!(after_one.newest_failed_dm_contact_id, Some(c_old));

    store.mark_failed_sends_seen_for_contact(c_old).unwrap();
    let after_all = store.fetch_failed_send_conversation_keys(rid1).unwrap();
    assert_eq!(after_all.unseen_failed_dm_count, 0);
    assert_eq!(after_all.newest_failed_dm_repeats_heard, 0);
    assert_eq!(after_all.newest_failed_dm_contact_id, None);
    assert!(after_all.channel_ids.contains(&ch_id));
}
