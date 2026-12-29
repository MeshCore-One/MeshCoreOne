use crate::common::persistence_seeds::{
    make_contact_frame, make_device, open_temp_store, seed_date, seed_pubkey, seed_uuid,
};
use mc1_codecs::room_message_dedup_key;
use mc1_store::backup::dto::{
    BroadcastDeliveryStatus, NeighborSnapshotEntryDto, RoomMessageDto, RoomMessageStatus,
};
use mc1_store::store::NodeStatusMetrics;
use mc1_store::store::rooms::{
    REMOTE_NODE_ROLE_REPEATER, REMOTE_NODE_ROLE_ROOM_SERVER, RoomSessionPresentation,
};
use meshcore::ContactType;
use std::collections::BTreeSet;

#[test]
fn phase3b3_store_seams_refcounts_baselines_and_avatar_free_queries() {
    let (_dir, store) = open_temp_store();
    let (r1, r2) = (seed_uuid(91_001), seed_uuid(91_002));
    let d1 = make_device(
        r1,
        seed_pubkey(0x11, 0).to_vec(),
        "R1",
        mc1_store::backup::dto::PairingState::Paired,
        Vec::new(),
        Vec::new(),
    );
    let d2 = make_device(
        r2,
        seed_pubkey(0x12, 0).to_vec(),
        "R2",
        mc1_store::backup::dto::PairingState::Paired,
        Vec::new(),
        Vec::new(),
    );
    store.save_device(&d1).unwrap();
    store.save_device(&d2).unwrap();

    let mk_sess = |radio_id, pk: &Vec<u8>, name: &str, role| {
        store
            .reuse_or_create_remote_node_session(&RoomSessionPresentation {
                radio_id,
                public_key: pk.clone(),
                name: name.into(),
                role,
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap()
    };
    let shared_pk = seed_pubkey(0xA1, 0).to_vec();
    let mut rep_pk = shared_pk.clone();
    rep_pk[31] ^= 0xFF;
    let rep_r1 = mk_sess(r1, &rep_pk, "RepPrefix", REMOTE_NODE_ROLE_REPEATER);
    let room_r1 = mk_sess(r1, &shared_pk, "OpsRoom", REMOTE_NODE_ROLE_ROOM_SERVER);
    let room_r2 = mk_sess(r2, &shared_pk, "OpsRoom", REMOTE_NODE_ROLE_ROOM_SERVER);

    let found = store
        .fetch_room_session_for_radio_by_prefix(r1, &shared_pk[..6])
        .unwrap()
        .unwrap();
    assert_eq!(
        (found.id, found.role),
        (room_r1.id, REMOTE_NODE_ROLE_ROOM_SERVER)
    );

    let post = RoomMessageDto {
        admitted_seq: 0,
        id: seed_uuid(91_090),
        session_id: room_r1.id,
        author_key_prefix: vec![0xAA, 0xBB, 0xCC, 0xDD],
        author_name: None,
        text: "ViewingNow".into(),
        timestamp: 1_700_000_050,
        created_at: seed_date(50),
        is_from_self: false,
        deduplication_key: room_message_dedup_key(
            1_700_000_050,
            &[0xAA, 0xBB, 0xCC, 0xDD],
            "ViewingNow",
        ),
        status: RoomMessageStatus::Received,
        ack_code: None,
        round_trip_time: None,
        retry_attempt: 0,
        max_retry_attempts: 0,
        failure_seen: false,
        has_inline_media: false,
    };
    assert!(
        store
            .insert_received_room_post_with_rules(&post, r1, false, None)
            .unwrap()
            .saved
            .is_some()
    );
    assert_eq!(
        store
            .fetch_remote_node_session_by_id(room_r1.id)
            .unwrap()
            .unwrap()
            .unread_count,
        0
    );
    assert_eq!(store.delete_remote_node_session(room_r1.id).unwrap(), None);
    assert_eq!(
        store.delete_remote_node_session(room_r2.id).unwrap(),
        Some(shared_pk.clone())
    );
    assert_eq!(store.delete_remote_node_session(room_r2.id).unwrap(), None);

    let (r1_only, r1_shared) = (seed_pubkey(0xB2, 0).to_vec(), seed_pubkey(0xB3, 0).to_vec());
    let _ = mk_sess(r1, &r1_only, "OnlyR1", REMOTE_NODE_ROLE_REPEATER);
    let _ = mk_sess(r1, &r1_shared, "Shared", REMOTE_NODE_ROLE_REPEATER);
    let _ = mk_sess(r2, &r1_shared, "Shared", REMOTE_NODE_ROLE_REPEATER);
    let _ = store.begin_radio_erase(r1, false).unwrap();
    let mut expected_orphaned = vec![rep_pk, r1_only];
    expected_orphaned.sort();
    assert_eq!(store.complete_radio_erase(r1).unwrap(), expected_orphaned);
    assert!(
        store
            .fetch_remote_node_session_by_id(rep_r1.id)
            .unwrap()
            .is_none()
    );

    let (node_pk, now) = (seed_pubkey(0xC4, 0), 1_700_010_000.0);
    let (p1, p2, p3) = (vec![1, 2, 3, 4], vec![5, 6, 7, 8], vec![9, 10, 11, 12]);
    let rec = |up: Option<u32>, nb: Option<&[u8]>, ts| {
        let m = up.map(|u| NodeStatusMetrics {
            uptime_seconds: Some(u),
            ..NodeStatusMetrics::default()
        });
        let nbs = nb.map(|p| {
            vec![NeighborSnapshotEntryDto {
                public_key_prefix: p.to_vec(),
                snr: 5.5,
                seconds_ago: 10,
            }]
        });
        store
            .record_node_status_snapshot(&node_pk, m.as_ref(), None, nbs.as_deref(), None, ts)
            .unwrap()
    };
    let id_old = rec(Some(1000), Some(&p1), now - 3600.0);
    let _ = rec(Some(2200), None, now - 2400.0);
    let id_nb = rec(None, Some(&p2), now - 1800.0);
    let id_rec = rec(Some(4540), Some(&p3), now - 60.0);
    assert_ne!(id_old, id_nb);
    assert_eq!(
        store
            .fetch_status_baseline(&node_pk, now)
            .unwrap()
            .unwrap()
            .uptime_seconds,
        Some(2200)
    );
    assert_eq!(
        store
            .fetch_status_baseline(&node_pk, (now - 60.0) + 900.0)
            .unwrap()
            .unwrap()
            .id,
        id_rec
    );
    let (prev_nb, seen) = store.fetch_neighbor_baseline(&node_pk, now).unwrap();
    assert_eq!(
        (prev_nb.unwrap().id, seen),
        (id_nb, BTreeSet::from([p1.clone(), p2.clone()]))
    );
    let (prev_b, seen_b) = store
        .fetch_neighbor_baseline(&node_pk, (now - 60.0) + 900.0)
        .unwrap();
    assert_eq!(
        (prev_b.unwrap().id, seen_b),
        (id_rec, BTreeSet::from([p1, p2, p3]))
    );

    let (rep_id, _) = store
        .save_contact_from_frame(
            r2,
            &make_contact_frame(
                seed_pubkey(0xD1, 0),
                "WatchRep",
                ContactType::Repeater,
                0,
                100,
            ),
        )
        .unwrap();
    let (chat_id, _) = store
        .save_contact_from_frame(
            r2,
            &make_contact_frame(seed_pubkey(0xD2, 0), "PeerChat", ContactType::Chat, 0, 100),
        )
        .unwrap();
    store.update_watchlist_membership(rep_id, r2, true).unwrap();
    store
        .update_contact_avatar(rep_id, Some(&[0xFF, 0xD8, 0xFF, 0xE0]), now)
        .unwrap();
    assert!(
        store
            .fetch_contact_avatars(&[seed_pubkey(0xD1, 0).to_vec()])
            .unwrap()
            .iter()
            .any(|row| row.public_key == seed_pubkey(0xD1, 0))
    );
    assert!(
        store
            .fetch_contact_without_avatar_by_id(rep_id)
            .unwrap()
            .unwrap()
            .avatar_image_data
            .is_none()
    );
    let wl = store.fetch_watchlist_contacts(r2).unwrap();
    let reps = store.fetch_repeater_contacts_without_avatars(r2).unwrap();
    assert!(wl.len() == 1 && wl[0].id == rep_id && wl[0].avatar_image_data.is_none());
    assert!(
        reps.len() == 1
            && reps[0].id == rep_id
            && reps[0].avatar_image_data.is_none()
            && chat_id != rep_id
    );
}

#[test]
fn duplicate_room_sessions_reparent_messages_and_author_lookup_stays_radio_scoped() {
    use rusqlite::params;

    let (_dir, store) = open_temp_store();
    let (r1, r2) = (seed_uuid(95_001), seed_uuid(95_002));
    store
        .save_device(&make_device(
            r1,
            seed_pubkey(0x41, 0).to_vec(),
            "R1",
            mc1_store::backup::dto::PairingState::Paired,
            Vec::new(),
            Vec::new(),
        ))
        .unwrap();
    store
        .save_device(&make_device(
            r2,
            seed_pubkey(0x42, 0).to_vec(),
            "R2",
            mc1_store::backup::dto::PairingState::Paired,
            Vec::new(),
            Vec::new(),
        ))
        .unwrap();

    let room_pk = seed_pubkey(0xE1, 0).to_vec();
    let keep_sess = store
        .reuse_or_create_remote_node_session(&RoomSessionPresentation {
            radio_id: r1,
            public_key: room_pk.clone(),
            name: "AlphaRoom".into(),
            role: REMOTE_NODE_ROLE_ROOM_SERVER,
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();

    let dup_sess_id = seed_uuid(95_050);
    let dup_insert = store.with_write_tx(|tx| {
        tx.execute(
            "INSERT INTO remote_node_sessions (id, radio_id, public_key, name, role_raw_value, latitude, longitude, permission_level_raw_value, last_connected_date, unread_count, notification_level, is_pinned, neighbor_count, last_sync_timestamp) VALUES (?1, ?2, ?3, 'ZetaDupRoom', 3, 0.0, 0.0, 1, NULL, 0, 2, 0, 0, 0);",
            params![&dup_sess_id[..], &r1[..], &room_pk],
        )?;
        Ok(())
    });
    assert!(
        dup_insert.is_err(),
        "UNIQUE(radio_id, public_key) must reject duplicate session"
    );

    let mk_post = |id: u32, session_id, dedup: &str, text: &str, ts: u32| RoomMessageDto {
        admitted_seq: 0,
        id: seed_uuid(id),
        session_id,
        author_key_prefix: vec![0x10, 0x20, 0x30, 0x40],
        author_name: Some("Peer".into()),
        text: text.into(),
        timestamp: ts,
        created_at: seed_date(ts as i64),
        is_from_self: true,
        deduplication_key: dedup.into(),
        status: RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent),
        ack_code: None,
        round_trip_time: None,
        retry_attempt: 0,
        max_retry_attempts: 0,
        failure_seen: false,
        has_inline_media: false,
    };

    store
        .insert_outgoing_room_message(&mk_post(95_101, keep_sess.id, "k-keep", "keep-only", 10))
        .unwrap();
    store
        .insert_outgoing_room_message(&mk_post(
            95_102,
            keep_sess.id,
            "k-shared",
            "shared-keep",
            20,
        ))
        .unwrap();

    let kept = store
        .reuse_or_create_remote_node_session(&RoomSessionPresentation {
            radio_id: r1,
            public_key: room_pk.clone(),
            name: "AlphaRoomUpdated".into(),
            role: REMOTE_NODE_ROLE_ROOM_SERVER,
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    assert_eq!(kept.id, keep_sess.id);
    assert_eq!(kept.name, "AlphaRoomUpdated");
    assert_eq!(
        store
            .fetch_room_messages_for_radio(r1, keep_sess.id, Some(10), Some(0))
            .unwrap()
            .len(),
        2
    );

    let pk_r1 = seed_pubkey(0xA7, 0);
    let pk_r2 = seed_pubkey(0xB8, 0);
    store
        .save_contact_from_frame(
            r1,
            &make_contact_frame(pk_r1, "RadioOneAuthor", ContactType::Chat, 0, 100),
        )
        .unwrap();
    store
        .save_contact_from_frame(
            r2,
            &make_contact_frame(pk_r2, "RadioTwoSecret", ContactType::Chat, 0, 100),
        )
        .unwrap();

    let saved_r1 = store
        .insert_received_room_post_with_rules(
            &RoomMessageDto {
                admitted_seq: 0,
                id: seed_uuid(95_201),
                session_id: keep_sess.id,
                author_key_prefix: pk_r1[..4].to_vec(),
                author_name: None,
                text: "from-r1".into(),
                timestamp: 1_700_000_100,
                created_at: seed_date(100),
                is_from_self: false,
                deduplication_key: "room-r1-author".into(),
                status: RoomMessageStatus::Received,
                ack_code: None,
                round_trip_time: None,
                retry_attempt: 0,
                max_retry_attempts: 0,
                failure_seen: false,
                has_inline_media: false,
            },
            r1,
            false,
            None,
        )
        .unwrap()
        .saved;
    assert_eq!(
        saved_r1.unwrap().author_name.as_deref(),
        Some("RadioOneAuthor")
    );

    let saved_r2 = store
        .insert_received_room_post_with_rules(
            &RoomMessageDto {
                admitted_seq: 0,
                id: seed_uuid(95_202),
                session_id: keep_sess.id,
                author_key_prefix: pk_r2[..4].to_vec(),
                author_name: None,
                text: "from-r2-prefix".into(),
                timestamp: 1_700_000_101,
                created_at: seed_date(101),
                is_from_self: false,
                deduplication_key: "room-r2-author".into(),
                status: RoomMessageStatus::Received,
                ack_code: None,
                round_trip_time: None,
                retry_attempt: 0,
                max_retry_attempts: 0,
                failure_seen: false,
                has_inline_media: false,
            },
            r1,
            false,
            None,
        )
        .unwrap()
        .saved;
    assert_eq!(
        saved_r2.unwrap().author_name,
        None,
        "room post must not resolve contact names from a different radio_id"
    );
}

#[test]
fn room_dedup_collision_delivered_guard_prefix_and_trace_run_pruning() {
    use mc1_store::backup::dto::TracePathRunDto;
    use mc1_store::store::diagnostics::MAX_TRACE_PATH_RUNS_PER_PATH;

    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(96_001);
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(0x81, 0).to_vec(),
            "R",
            mc1_store::backup::dto::PairingState::Paired,
            Vec::new(),
            Vec::new(),
        ))
        .unwrap();

    let mut room_pk = seed_pubkey(0x82, 0);
    room_pk[0..4].copy_from_slice(&[0x4A, 0x5B, 0x6C, 0x7D]);
    let sess = store
        .reuse_or_create_remote_node_session(&RoomSessionPresentation {
            radio_id: rid,
            public_key: room_pk.to_vec(),
            name: "CollisionRoom".into(),
            role: REMOTE_NODE_ROLE_ROOM_SERVER,
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();

    assert!(
        store
            .fetch_room_session_for_radio_by_prefix(rid, &[])
            .unwrap()
            .is_none()
    );
    assert_eq!(
        store
            .fetch_room_session_for_radio_by_prefix(rid, &[0x4A, 0x5B])
            .unwrap()
            .map(|s| s.id),
        Some(sess.id)
    );

    let mk_post = |n: u32, text: &str, created_at: f64| RoomMessageDto {
        admitted_seq: 0,
        id: seed_uuid(n),
        session_id: sess.id,
        author_key_prefix: vec![1, 2, 3, 4],
        author_name: Some("Alice".into()),
        text: text.into(),
        timestamp: 1_700_000_100,
        created_at,
        is_from_self: true,
        deduplication_key: "same-4b-hash".into(),
        status: RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent),
        ack_code: Some(0x1122_3344),
        round_trip_time: Some(250),
        retry_attempt: 0,
        max_retry_attempts: 3,
        failure_seen: false,
        has_inline_media: false,
    };
    let p1 = mk_post(96_100, "first post", seed_date(500));
    let p2 = mk_post(96_101, "colliding post", seed_date(400));
    store.insert_outgoing_room_message(&p1).unwrap();
    store.insert_outgoing_room_message(&p2).unwrap();
    assert_eq!(
        store
            .fetch_room_messages_for_radio(rid, sess.id, Some(10), Some(0))
            .unwrap()
            .len(),
        2
    );

    store
        .update_room_message_status(p1.id, BroadcastDeliveryStatus::Failed, None, None)
        .unwrap();
    store
        .update_room_message_retry_status(p1.id, BroadcastDeliveryStatus::Pending, 1, 3)
        .unwrap();
    assert_eq!(
        store.fetch_room_message(p1.id).unwrap().unwrap().status,
        RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent)
    );

    store
        .update_room_activity(sess.id, Some(1_700_000_900), seed_date(900))
        .unwrap();
    store
        .update_room_activity(sess.id, Some(1_700_000_700), seed_date(700))
        .unwrap();
    assert_eq!(
        store
            .fetch_remote_node_session_by_id(sess.id)
            .unwrap()
            .unwrap()
            .last_message_date,
        Some(seed_date(900))
    );
    let mut inbound = mk_post(96_102, "inbound skewed clock", seed_date(950));
    inbound.is_from_self = false;
    inbound.status = RoomMessageStatus::Received;
    inbound.ack_code = None;
    inbound.round_trip_time = None;
    inbound.timestamp = 1_700_000_999;
    inbound.author_key_prefix = vec![9, 8, 7, 6];
    inbound.deduplication_key = "inbound-skewed".into();
    let admission = store
        .insert_received_room_post_with_rules(&inbound, rid, false, None)
        .unwrap();
    assert!(admission.saved.is_some());
    assert_eq!(
        store
            .fetch_room_max_wire_timestamp(rid, &sess.public_key)
            .unwrap(),
        Some(1_700_000_100)
    );
    let mut newer_self = mk_post(96_103, "newer self post", seed_date(960));
    newer_self.timestamp = 1_700_000_250;
    newer_self.deduplication_key = "newer-self".into();
    store.insert_outgoing_room_message(&newer_self).unwrap();
    assert_eq!(
        store
            .fetch_room_max_wire_timestamp(rid, &sess.public_key)
            .unwrap(),
        Some(1_700_000_250)
    );
    assert_eq!(
        store
            .fetch_room_max_wire_timestamp(rid, &seed_pubkey(0xFE, 0))
            .unwrap(),
        None
    );

    let tp_id = seed_uuid(96_200);
    store
        .create_saved_trace_path_with_id(tp_id, rid, "PrunePath", &[0x01, 0x02], 1, 100.0, None)
        .unwrap();
    for i in 0u32..(MAX_TRACE_PATH_RUNS_PER_PATH as u32 + 5) {
        let end_snr = if i % 2 == 0 { Some(-4.25) } else { None };
        store
            .append_trace_path_run(
                tp_id,
                &TracePathRunDto {
                    id: seed_uuid(97_000 + i),
                    date: 1_000.0 + f64::from(i),
                    success: true,
                    round_trip_ms: 50 + i64::from(i),
                    hops_snr: vec![5.0],
                    end_snr,
                },
            )
            .unwrap();
    }
    let tp = store.fetch_saved_trace_path(tp_id).unwrap().unwrap();
    assert_eq!(tp.runs.len(), MAX_TRACE_PATH_RUNS_PER_PATH);
    assert_eq!(tp.runs[0].date, 1_005.0);
    assert_eq!(tp.runs[0].end_snr, None);
    assert_eq!(tp.runs[1].end_snr, Some(-4.25));
    assert_eq!(
        tp.runs.last().unwrap().date,
        1_000.0 + f64::from(MAX_TRACE_PATH_RUNS_PER_PATH as u32 + 4)
    );
    assert_eq!(tp.runs.last().unwrap().end_snr, Some(-4.25));
    assert!(
        store
            .append_trace_path_run(
                tp_id,
                &TracePathRunDto {
                    id: seed_uuid(98_999),
                    date: 2_000.0,
                    success: true,
                    round_trip_ms: 50,
                    hops_snr: vec![5.0],
                    end_snr: Some(f64::NAN),
                },
            )
            .is_err()
    );
}

#[test]
fn active_snapshot_bucket_overwrites_status_metrics_leaving_prior_baseline_untouched() {
    let (_dir, store) = open_temp_store();
    let node_pk = seed_pubkey(0xE7, 0);

    let prior_id = store
        .record_node_status_snapshot(
            &node_pk,
            Some(&NodeStatusMetrics {
                battery_millivolts: Some(3_700),
                uptime_seconds: Some(10),
                ..Default::default()
            }),
            None,
            None,
            None,
            0.0,
        )
        .unwrap();

    let poll_id = store
        .record_node_status_snapshot(
            &node_pk,
            Some(&NodeStatusMetrics {
                battery_millivolts: Some(3_800),
                uptime_seconds: Some(60),
                ..Default::default()
            }),
            None,
            None,
            None,
            1_000.0,
        )
        .unwrap();
    assert_ne!(prior_id, poll_id);

    let interactive_id = store
        .record_node_status_snapshot(
            &node_pk,
            Some(&NodeStatusMetrics {
                battery_millivolts: Some(4_050),
                uptime_seconds: Some(180),
                ..Default::default()
            }),
            None,
            None,
            None,
            1_120.0,
        )
        .unwrap();
    assert_eq!(interactive_id, poll_id);

    let latest = store
        .fetch_latest_node_status_snapshot(&node_pk)
        .unwrap()
        .unwrap();
    assert_eq!(latest.id, poll_id);
    assert_eq!(latest.timestamp, 1_000.0);
    assert_eq!(latest.battery_millivolts, Some(4_050));
    assert_eq!(latest.uptime_seconds, Some(180));

    let baseline = store
        .fetch_status_baseline(&node_pk, 1_120.0)
        .unwrap()
        .unwrap();
    assert_eq!(baseline.id, prior_id);
    assert_eq!(baseline.battery_millivolts, Some(3_700));
    assert_eq!(baseline.uptime_seconds, Some(10));

    let partial_id = store
        .record_node_status_snapshot(
            &node_pk,
            Some(&NodeStatusMetrics {
                battery_millivolts: Some(4_100),
                uptime_seconds: None,
                ..Default::default()
            }),
            None,
            None,
            None,
            1_180.0,
        )
        .unwrap();
    assert_eq!(partial_id, poll_id);
    let after_partial = store
        .fetch_latest_node_status_snapshot(&node_pk)
        .unwrap()
        .unwrap();
    assert_eq!(after_partial.battery_millivolts, Some(4_100));
    assert_eq!(after_partial.uptime_seconds, Some(180));
    assert_eq!(after_partial.timestamp, 1_000.0);

    let rec = |pk: &[u8; 32], mv: u16, up: Option<u32>, loc, ts: f64| {
        store
            .record_node_status_snapshot(
                pk,
                Some(&NodeStatusMetrics {
                    battery_millivolts: Some(mv),
                    uptime_seconds: up,
                    ..Default::default()
                }),
                None,
                None,
                loc,
                ts,
            )
            .unwrap()
    };

    let keepalive_pk = seed_pubkey(0xE8, 0);
    let ka_prior = rec(&keepalive_pk, 3_600, Some(10), None, 0.0);
    let ka_anchor = rec(&keepalive_pk, 3_700, Some(100), None, 1_000.0);
    for step in 1u8..=9 {
        let ts = 1_000.0 + f64::from(step) * 90.0;
        assert_eq!(
            rec(
                &keepalive_pk,
                3_700 + u16::from(step) * 10,
                Some(100 + u32::from(step) * 90),
                None,
                ts,
            ),
            ka_anchor
        );
        assert_eq!(
            store
                .fetch_latest_node_status_snapshot(&keepalive_pk)
                .unwrap()
                .unwrap()
                .timestamp,
            1_000.0
        );
        assert_eq!(
            store
                .fetch_status_baseline(&keepalive_pk, ts)
                .unwrap()
                .unwrap()
                .id,
            ka_prior
        );
    }
    let ka_rolled = rec(&keepalive_pk, 3_900, Some(1_000), None, 1_900.0);
    assert_ne!(ka_rolled, ka_anchor);
    let ka_latest = store
        .fetch_latest_node_status_snapshot(&keepalive_pk)
        .unwrap()
        .unwrap();
    assert_eq!((ka_latest.id, ka_latest.timestamp), (ka_rolled, 1_900.0));
    let ka_baseline = store
        .fetch_status_baseline(&keepalive_pk, 1_900.0)
        .unwrap()
        .unwrap();
    assert_eq!(
        (ka_baseline.id, ka_baseline.timestamp),
        (ka_anchor, 1_000.0)
    );

    let gps_pk = seed_pubkey(0xE9, 0);
    let gps1 = rec(
        &gps_pk,
        3_800,
        None,
        Some((37.7749, -122.4194, Some(15.0))),
        2_000.0,
    );
    let gps2 = rec(
        &gps_pk,
        3_850,
        None,
        Some((37.7800, -122.4100, Some(22.5))),
        2_120.0,
    );
    assert_ne!(gps2, gps1);
    let gps_rows = store.fetch_node_status_snapshots(&gps_pk, None).unwrap();
    assert_eq!(gps_rows.len(), 2);
    assert_eq!(
        (
            gps_rows[0].id,
            gps_rows[0].timestamp,
            gps_rows[0].latitude,
            gps_rows[0].longitude,
            gps_rows[0].altitude
        ),
        (gps1, 2_000.0, Some(37.7749), Some(-122.4194), Some(15.0))
    );
    assert_eq!(
        (
            gps_rows[1].id,
            gps_rows[1].timestamp,
            gps_rows[1].latitude,
            gps_rows[1].longitude,
            gps_rows[1].altitude
        ),
        (gps2, 2_120.0, Some(37.7800), Some(-122.4100), Some(22.5))
    );
    assert_eq!(rec(&gps_pk, 3_900, None, None, 2_200.0), gps2);
    let gps_latest = store
        .fetch_latest_node_status_snapshot(&gps_pk)
        .unwrap()
        .unwrap();
    assert_eq!(
        (
            gps_latest.timestamp,
            gps_latest.battery_millivolts,
            gps_latest.latitude,
            gps_latest.longitude,
            gps_latest.altitude
        ),
        (
            2_120.0,
            Some(3_900),
            Some(37.7800),
            Some(-122.4100),
            Some(22.5)
        )
    );
}
