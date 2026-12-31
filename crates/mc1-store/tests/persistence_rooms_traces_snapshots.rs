#![forbid(unsafe_code)]

mod common;

use crate::common::persistence_seeds::{
    make_contact_frame, make_device, open_temp_store, seed_date, seed_pubkey, seed_uuid,
};
use mc1_codecs::room_message_dedup_key;
use mc1_store::backup::dto::{
    BroadcastDeliveryStatus, NeighborSnapshotEntryDto, RoomMessageDto, RoomMessageStatus,
    RoomPostAuthor,
};
use mc1_store::store::rooms::{
    REMOTE_NODE_ROLE_REPEATER, RemoteAdminTargetPresentation, RoomMembershipPresentation,
};
use mc1_store::store::{NodeStatusMetrics, OrphanedSecret, SecretScope};
use meshcore::ContactType;
use std::collections::BTreeSet;

#[test]
fn store_seams_refcounts_baselines_and_avatar_free_queries() {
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

    let mk_room = |radio_id, pk: &Vec<u8>, name: &str| {
        store
            .reuse_or_create_room_membership(&RoomMembershipPresentation {
                radio_id,
                public_key: pk.clone(),
                name: name.into(),
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap()
    };
    let mk_admin = |radio_id, pk: &Vec<u8>, name: &str, role| {
        store
            .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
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
    let rep_r1 = mk_admin(r1, &rep_pk, "RepPrefix", REMOTE_NODE_ROLE_REPEATER);
    let room_r1 = mk_room(r1, &shared_pk, "OpsRoom");
    let room_r2 = mk_room(r2, &shared_pk, "OpsRoom");

    let found = store
        .fetch_room_membership_by_prefix(r1, &shared_pk[..6])
        .unwrap()
        .unwrap();
    assert_eq!(found.id, room_r1.id);

    let post = RoomMessageDto {
        admitted_seq: 0,
        id: seed_uuid(91_090),
        room_membership_id: room_r1.id,
        author: RoomPostAuthor::Remote {
            prefix: Some([0xAA, 0xBB, 0xCC, 0xDD]),
        },
        author_name: None,
        text: "ViewingNow".into(),
        timestamp: 1_700_000_050,
        created_at_ms: seed_date(50),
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
        updated_at_ms: 0,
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
            .fetch_room_membership_by_id(room_r1.id)
            .unwrap()
            .unwrap()
            .unread_count,
        0
    );
    assert_eq!(store.delete_room_membership(room_r1.id).unwrap(), None);
    assert_eq!(
        store.delete_room_membership(room_r2.id).unwrap(),
        Some(OrphanedSecret {
            scope: SecretScope::RoomMember,
            public_key: shared_pk.clone(),
        })
    );
    assert_eq!(store.delete_room_membership(room_r2.id).unwrap(), None);

    let (r1_only, r1_shared) = (seed_pubkey(0xB2, 0).to_vec(), seed_pubkey(0xB3, 0).to_vec());
    let _ = mk_admin(r1, &r1_only, "OnlyR1", REMOTE_NODE_ROLE_REPEATER);
    let _ = mk_admin(r1, &r1_shared, "Shared", REMOTE_NODE_ROLE_REPEATER);
    let _ = mk_admin(r2, &r1_shared, "Shared", REMOTE_NODE_ROLE_REPEATER);
    let _ = store.begin_radio_erase(r1, false).unwrap();
    let mut expected_orphaned = vec![
        OrphanedSecret {
            scope: SecretScope::RemoteAdmin,
            public_key: rep_pk,
        },
        OrphanedSecret {
            scope: SecretScope::RemoteAdmin,
            public_key: r1_only,
        },
    ];
    expected_orphaned.sort();
    assert_eq!(store.complete_radio_erase(r1).unwrap(), expected_orphaned);
    assert!(
        store
            .fetch_remote_admin_target_by_id(rep_r1.id)
            .unwrap()
            .is_none()
    );

    let (node_pk, now_ms) = (seed_pubkey(0xC4, 0), 1_700_010_000_000_i64);
    let (p1, p2, p3) = (vec![1, 2, 3, 4], vec![5, 6, 7, 8], vec![9, 10, 11, 12]);
    let rec = |up: Option<u32>, nb: Option<&[u8]>, ts_ms: i64| {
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
            .record_node_status_snapshot(&node_pk, m.as_ref(), None, nbs.as_deref(), None, ts_ms)
            .unwrap()
    };
    let ids_old = rec(Some(1000), Some(&p1), now_ms - 3_600_000);
    let _ = rec(Some(2200), None, now_ms - 2_400_000);
    let ids_nb = rec(None, Some(&p2), now_ms - 1_800_000);
    let ids_rec = rec(Some(4540), Some(&p3), now_ms - 60_000);
    let id_nb = ids_nb[0];
    let id_rec_status = ids_rec[0];
    let id_rec_nb = ids_rec[1];
    assert_ne!(ids_old[0], id_nb);
    assert_eq!(
        store
            .fetch_status_baseline(&node_pk, now_ms)
            .unwrap()
            .unwrap()
            .uptime_seconds,
        Some(2200)
    );
    assert_eq!(
        store
            .fetch_status_baseline(&node_pk, (now_ms - 60_000) + 900_000)
            .unwrap()
            .unwrap()
            .id,
        id_rec_status
    );
    let (prev_nb, seen) = store.fetch_neighbor_baseline(&node_pk, now_ms).unwrap();
    assert_eq!(
        (prev_nb.unwrap().id, seen),
        (id_nb, BTreeSet::from([p1.clone(), p2.clone()]))
    );
    let (prev_b, seen_b) = store
        .fetch_neighbor_baseline(&node_pk, (now_ms - 60_000) + 900_000)
        .unwrap();
    assert_eq!(
        (prev_b.unwrap().id, seen_b),
        (id_rec_nb, BTreeSet::from([p1, p2, p3]))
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
        .update_contact_avatar(rep_id, Some(&[0xFF, 0xD8, 0xFF, 0xE0]), now_ms)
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
        .reuse_or_create_room_membership(&RoomMembershipPresentation {
            radio_id: r1,
            public_key: room_pk.clone(),
            name: "AlphaRoom".into(),
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();

    let dup_sess_id = seed_uuid(95_050);
    let dup_insert = store.with_write_tx(|tx| {
        tx.execute(
            "INSERT INTO room_memberships (id, radio_id, public_key, name, latitude, longitude, permission_level_raw_value, last_connected_ms, unread_count, notification_level, is_pinned) VALUES (?1, ?2, ?3, 'ZetaDupRoom', 0.0, 0.0, 1, NULL, 0, 2, 0);",
            params![&dup_sess_id[..], &r1[..], &room_pk],
        )?;
        Ok(())
    });
    assert!(
        dup_insert.is_err(),
        "UNIQUE(radio_id, public_key) must reject duplicate room membership"
    );

    let mk_post = |id: u32, room_membership_id, dedup: &str, text: &str, ts: u32| RoomMessageDto {
        admitted_seq: 0,
        id: seed_uuid(id),
        room_membership_id,
        author: RoomPostAuthor::SelfLocal,
        author_name: None,
        text: text.into(),
        timestamp: ts,
        created_at_ms: seed_date(i64::from(ts)),
        deduplication_key: dedup.into(),
        status: RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent),
        ack_code: None,
        round_trip_time: None,
        retry_attempt: 0,
        max_retry_attempts: 0,
        failure_seen: false,
        has_inline_media: false,
        updated_at_ms: 0,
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
        .reuse_or_create_room_membership(&RoomMembershipPresentation {
            radio_id: r1,
            public_key: room_pk.clone(),
            name: "AlphaRoomUpdated".into(),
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
                room_membership_id: keep_sess.id,
                author: RoomPostAuthor::Remote {
                    prefix: Some(pk_r1[..4].try_into().unwrap()),
                },
                author_name: None,
                text: "from-r1".into(),
                timestamp: 1_700_000_100,
                created_at_ms: seed_date(100),
                deduplication_key: "room-r1-author".into(),
                status: RoomMessageStatus::Received,
                ack_code: None,
                round_trip_time: None,
                retry_attempt: 0,
                max_retry_attempts: 0,
                failure_seen: false,
                has_inline_media: false,
                updated_at_ms: 0,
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
                room_membership_id: keep_sess.id,
                author: RoomPostAuthor::Remote {
                    prefix: Some(pk_r2[..4].try_into().unwrap()),
                },
                author_name: None,
                text: "from-r2-prefix".into(),
                timestamp: 1_700_000_101,
                created_at_ms: seed_date(101),
                deduplication_key: "room-r2-author".into(),
                status: RoomMessageStatus::Received,
                ack_code: None,
                round_trip_time: None,
                retry_attempt: 0,
                max_retry_attempts: 0,
                failure_seen: false,
                has_inline_media: false,
                updated_at_ms: 0,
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
        .reuse_or_create_room_membership(&RoomMembershipPresentation {
            radio_id: rid,
            public_key: room_pk.to_vec(),
            name: "CollisionRoom".into(),
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();

    assert!(
        store
            .fetch_room_membership_by_prefix(rid, &[])
            .unwrap()
            .is_none()
    );
    assert_eq!(
        store
            .fetch_room_membership_by_prefix(rid, &[0x4A, 0x5B])
            .unwrap()
            .map(|s| s.id),
        Some(sess.id)
    );

    let mk_post = |n: u32, text: &str, created_at_ms: i64| RoomMessageDto {
        admitted_seq: 0,
        id: seed_uuid(n),
        room_membership_id: sess.id,
        author: RoomPostAuthor::SelfLocal,
        author_name: None,
        text: text.into(),
        timestamp: 1_700_000_100,
        created_at_ms,
        deduplication_key: "same-4b-hash".into(),
        status: RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent),
        ack_code: Some(0x1122_3344),
        round_trip_time: Some(250),
        retry_attempt: 0,
        max_retry_attempts: 3,
        failure_seen: false,
        has_inline_media: false,
        updated_at_ms: 0,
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
    let loaded_sess = store.fetch_room_membership_by_id(sess.id).unwrap().unwrap();
    assert_eq!(loaded_sess.last_message_date_ms, Some(seed_date(900)));
    assert_eq!(loaded_sess.last_sync_timestamp, 1_700_000_900);
    let mut inbound = mk_post(96_102, "inbound skewed clock", seed_date(950));
    inbound.author = RoomPostAuthor::Remote {
        prefix: Some([9, 8, 7, 6]),
    };
    inbound.status = RoomMessageStatus::Received;
    inbound.ack_code = None;
    inbound.round_trip_time = None;
    inbound.timestamp = 1_700_000_999;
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
        .create_saved_trace_path_with_id(
            tp_id,
            rid,
            "PrunePath",
            &[0x01, 0x02],
            mc1_store::TraceHashWidth::OneByte,
            false,
            100_000,
            None,
        )
        .unwrap();
    for i in 0u32..(MAX_TRACE_PATH_RUNS_PER_PATH as u32 + 5) {
        let end_snr = if i % 2 == 0 { Some(-4.25) } else { None };
        store
            .append_trace_path_run(
                tp_id,
                &TracePathRunDto {
                    id: seed_uuid(97_000 + i),
                    run_at_ms: (1_000 + i64::from(i)) * 1_000,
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
    assert_eq!(tp.runs[0].run_at_ms, 1_005_000);
    assert_eq!(tp.runs[0].end_snr, None);
    assert_eq!(tp.runs[1].end_snr, Some(-4.25));
    assert_eq!(
        tp.runs.last().unwrap().run_at_ms,
        (1_000 + i64::from(MAX_TRACE_PATH_RUNS_PER_PATH as u32 + 4)) * 1_000
    );
    assert_eq!(tp.runs.last().unwrap().end_snr, Some(-4.25));
    assert!(
        store
            .append_trace_path_run(
                tp_id,
                &TracePathRunDto {
                    id: seed_uuid(98_999),
                    run_at_ms: 2_000_000,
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
            0,
        )
        .unwrap()[0];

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
            1_000_000,
        )
        .unwrap()[0];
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
            1_120_000,
        )
        .unwrap()[0];
    assert_eq!(interactive_id, poll_id);

    let latest = store
        .fetch_latest_node_status_snapshot(&node_pk)
        .unwrap()
        .unwrap();
    assert_eq!(latest.id, poll_id);
    assert_eq!(latest.timestamp_ms, 1_000_000);
    assert_eq!(latest.battery_millivolts, Some(4_050));
    assert_eq!(latest.uptime_seconds, Some(180));

    let baseline = store
        .fetch_status_baseline(&node_pk, 1_120_000)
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
            1_180_000,
        )
        .unwrap()[0];
    assert_eq!(partial_id, poll_id);
    let after_partial = store
        .fetch_latest_node_status_snapshot(&node_pk)
        .unwrap()
        .unwrap();
    assert_eq!(after_partial.battery_millivolts, Some(4_100));
    assert_eq!(after_partial.uptime_seconds, Some(180));
    assert_eq!(after_partial.timestamp_ms, 1_000_000);

    let rec = |pk: &[u8; 32], mv: u16, up: Option<u32>, loc, ts_ms: i64| {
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
                ts_ms,
            )
            .unwrap()
    };

    let keepalive_pk = seed_pubkey(0xE8, 0);
    let ka_prior = rec(&keepalive_pk, 3_600, Some(10), None, 0)[0];
    let ka_anchor = rec(&keepalive_pk, 3_700, Some(100), None, 1_000_000)[0];
    for step in 1u8..=9 {
        let ts_ms = 1_000_000 + i64::from(step) * 90_000;
        assert_eq!(
            rec(
                &keepalive_pk,
                3_700 + u16::from(step) * 10,
                Some(100 + u32::from(step) * 90),
                None,
                ts_ms,
            )[0],
            ka_anchor
        );
        assert_eq!(
            store
                .fetch_latest_node_status_snapshot(&keepalive_pk)
                .unwrap()
                .unwrap()
                .timestamp_ms,
            1_000_000
        );
        assert_eq!(
            store
                .fetch_status_baseline(&keepalive_pk, ts_ms)
                .unwrap()
                .unwrap()
                .id,
            ka_prior
        );
    }
    let ka_rolled = rec(&keepalive_pk, 3_900, Some(1_000), None, 1_900_000)[0];
    assert_ne!(ka_rolled, ka_anchor);
    let ka_latest = store
        .fetch_latest_node_status_snapshot(&keepalive_pk)
        .unwrap()
        .unwrap();
    assert_eq!(
        (ka_latest.id, ka_latest.timestamp_ms),
        (ka_rolled, 1_900_000)
    );
    let ka_baseline = store
        .fetch_status_baseline(&keepalive_pk, 1_900_000)
        .unwrap()
        .unwrap();
    assert_eq!(
        (ka_baseline.id, ka_baseline.timestamp_ms),
        (ka_anchor, 1_000_000)
    );

    let gps_pk = seed_pubkey(0xE9, 0);
    let gps1 = rec(
        &gps_pk,
        3_800,
        None,
        Some((37.7749, -122.4194, Some(15.0))),
        2_000_000,
    );
    let gps2 = rec(
        &gps_pk,
        3_850,
        None,
        Some((37.7800, -122.4100, Some(22.5))),
        2_120_000,
    );
    assert_eq!(gps1.len(), 2);
    assert_eq!(gps2.len(), 2);
    assert_eq!(gps2[0], gps1[0]);
    assert_ne!(gps2[1], gps1[1]);
    let gps_rows = store.fetch_node_status_snapshots(&gps_pk, None).unwrap();
    assert_eq!(gps_rows.len(), 3);
    let loc_rows: Vec<_> = gps_rows
        .iter()
        .filter(|r| r.sample_kind == mc1_store::backup::dto::SnapshotSampleKind::LocationFix)
        .collect();
    assert_eq!(loc_rows.len(), 2);
    assert_eq!(
        (
            loc_rows[0].id,
            loc_rows[0].timestamp_ms,
            loc_rows[0].latitude,
            loc_rows[0].longitude,
            loc_rows[0].altitude
        ),
        (
            gps1[1],
            2_000_000,
            Some(37.7749),
            Some(-122.4194),
            Some(15.0)
        )
    );
    assert_eq!(
        (
            loc_rows[1].id,
            loc_rows[1].timestamp_ms,
            loc_rows[1].latitude,
            loc_rows[1].longitude,
            loc_rows[1].altitude
        ),
        (
            gps2[1],
            2_120_000,
            Some(37.7800),
            Some(-122.4100),
            Some(22.5)
        )
    );
    assert_eq!(rec(&gps_pk, 3_900, None, None, 2_200_000), vec![gps1[0]]);
    let status_latest = store
        .fetch_latest_node_status_snapshot_by_kind(
            &gps_pk,
            mc1_store::backup::dto::SnapshotSampleKind::Status,
        )
        .unwrap()
        .unwrap();
    assert_eq!(
        (
            status_latest.timestamp_ms,
            status_latest.battery_millivolts,
            status_latest.latitude
        ),
        (2_000_000, Some(3_900), None)
    );
}

#[test]
fn modality_isolated_bucketing_append_only_location_and_single_tx_history() {
    use mc1_store::backup::dto::{LppSensorType, SnapshotSampleKind, TelemetrySnapshotEntryDto};
    use mc1_store::error::StorageError;

    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(99_100);
    let pk = seed_pubkey(0xF1, 0);
    let self_only_pk = seed_pubkey(0xF2, 0);
    let empty_pk = seed_pubkey(0xF3, 0);

    store
        .save_device(&make_device(
            rid,
            self_only_pk.to_vec(),
            "SelfRadio",
            mc1_store::backup::dto::PairingState::Paired,
            vec![],
            vec![],
        ))
        .unwrap();

    let s1 = store
        .record_node_status_snapshot(
            &pk,
            Some(&NodeStatusMetrics {
                battery_millivolts: Some(3_800),
                uptime_seconds: Some(100),
                ..Default::default()
            }),
            None,
            None,
            None,
            1_000_000,
        )
        .unwrap()[0];
    let t1 = store
        .record_node_status_snapshot(
            &pk,
            None,
            Some(&[
                TelemetrySnapshotEntryDto {
                    channel: 1,
                    is_mcu_temperature: false,
                    sensor_type: LppSensorType::Voltage,
                    value: 3.91,
                },
                TelemetrySnapshotEntryDto {
                    channel: 2,
                    is_mcu_temperature: false,
                    sensor_type: LppSensorType::Voltage,
                    value: 5.0,
                },
            ]),
            None,
            None,
            1_050_000,
        )
        .unwrap()[0];
    let n1 = store
        .record_node_status_snapshot(
            &pk,
            None,
            None,
            Some(&[NeighborSnapshotEntryDto {
                public_key_prefix: vec![0xAA, 0xBB],
                seconds_ago: 5,
                snr: 4.0,
            }]),
            None,
            1_100_000,
        )
        .unwrap()[0];
    let l1 = store
        .record_node_status_snapshot(
            &pk,
            None,
            None,
            None,
            Some((37.1, -122.1, Some(10.0))),
            1_110_000,
        )
        .unwrap()[0];
    let l2 = store
        .record_node_status_snapshot(
            &pk,
            None,
            None,
            None,
            Some((37.2, -122.2, Some(20.0))),
            1_120_000,
        )
        .unwrap()[0];

    assert_ne!(s1, t1);
    assert_ne!(t1, n1);
    assert_ne!(n1, l1);
    assert_ne!(l1, l2);

    let s1_upd = store
        .record_node_status_snapshot(
            &pk,
            Some(&NodeStatusMetrics {
                battery_millivolts: Some(3_850),
                ..Default::default()
            }),
            None,
            None,
            None,
            1_200_000,
        )
        .unwrap()[0];
    assert_eq!(s1_upd, s1);

    let t1_upd = store
        .record_node_status_snapshot(
            &pk,
            None,
            Some(&[TelemetrySnapshotEntryDto {
                channel: 2,
                is_mcu_temperature: false,
                sensor_type: LppSensorType::Voltage,
                value: 4.9,
            }]),
            None,
            None,
            1_250_000,
        )
        .unwrap()[0];
    assert_eq!(t1_upd, t1);

    let n1_upd = store
        .record_node_status_snapshot(
            &pk,
            None,
            None,
            Some(&[NeighborSnapshotEntryDto {
                public_key_prefix: vec![0xCC, 0xDD],
                seconds_ago: 2,
                snr: 6.0,
            }]),
            None,
            1_300_000,
        )
        .unwrap()[0];
    assert_eq!(n1_upd, n1);

    let latest_status = store
        .fetch_latest_node_status_snapshot_by_kind(&pk, SnapshotSampleKind::Status)
        .unwrap()
        .unwrap();
    assert_eq!(
        (
            latest_status.id,
            latest_status.timestamp_ms,
            latest_status.battery_millivolts,
            latest_status.uptime_seconds
        ),
        (s1, 1_000_000, Some(3_850), Some(100))
    );
    let latest_tel = store
        .fetch_latest_node_status_snapshot_by_kind(&pk, SnapshotSampleKind::Telemetry)
        .unwrap()
        .unwrap();
    assert_eq!(
        (
            latest_tel.id,
            latest_tel.timestamp_ms,
            latest_tel.battery_millivolts
        ),
        (t1, 1_050_000, None)
    );
    let latest_nb = store
        .fetch_latest_node_status_snapshot_by_kind(&pk, SnapshotSampleKind::Neighbors)
        .unwrap()
        .unwrap();
    assert_eq!(
        (
            latest_nb.id,
            latest_nb.timestamp_ms,
            latest_nb.neighbor_snapshots.as_ref().unwrap()[0]
                .public_key_prefix
                .as_slice()
        ),
        (n1, 1_100_000, &[0xCC, 0xDD][..])
    );

    let t2 = store
        .record_node_status_snapshot(
            &pk,
            None,
            Some(&[TelemetrySnapshotEntryDto {
                channel: 1,
                is_mcu_temperature: false,
                sensor_type: LppSensorType::Voltage,
                value: 4.02,
            }]),
            None,
            None,
            1_950_000,
        )
        .unwrap()[0];
    assert_ne!(t2, t1);
    assert_eq!(
        store
            .fetch_latest_telemetry_battery_snapshots(&[pk.to_vec()])
            .unwrap()[&pk.to_vec()]
            .battery_millivolts,
        Some(4_020)
    );

    let self_ids = store
        .record_self_telemetry_snapshot(
            rid,
            &self_only_pk,
            Some(&[TelemetrySnapshotEntryDto {
                channel: 1,
                is_mcu_temperature: false,
                sensor_type: LppSensorType::Voltage,
                value: 4.10,
            }]),
            Some((40.0, -105.0, None)),
            1_000_000,
        )
        .unwrap()
        .unwrap();
    assert_eq!(self_ids.len(), 2);
    let self_ids_2 = store
        .record_self_telemetry_snapshot(
            rid,
            &self_only_pk,
            Some(&[TelemetrySnapshotEntryDto {
                channel: 1,
                is_mcu_temperature: false,
                sensor_type: LppSensorType::Voltage,
                value: 4.08,
            }]),
            Some((40.1, -105.1, None)),
            1_100_000,
        )
        .unwrap()
        .unwrap();
    assert_eq!(self_ids_2[0], self_ids[0]);
    assert_ne!(self_ids_2[1], self_ids[1]);

    let empty_hist = store
        .fetch_node_status_snapshot_history(&empty_pk, None)
        .unwrap();
    assert!(!empty_hist.has_any_history && empty_hist.snapshots.is_empty());
    let empty_since = store
        .fetch_node_status_snapshot_history(&empty_pk, Some(500_000))
        .unwrap();
    assert!(!empty_since.has_any_history && empty_since.snapshots.is_empty());

    let self_only_remote = store
        .fetch_node_status_snapshot_history(&self_only_pk, Some(500_000))
        .unwrap();
    assert!(!self_only_remote.has_any_history && self_only_remote.snapshots.is_empty());

    let full_hist = store.fetch_node_status_snapshot_history(&pk, None).unwrap();
    assert!(full_hist.has_any_history);
    assert_eq!(full_hist.snapshots.len(), 6);

    let window_hist = store
        .fetch_node_status_snapshot_history(&pk, Some(1_115_000))
        .unwrap();
    assert!(window_hist.has_any_history);
    assert_eq!(
        window_hist
            .snapshots
            .iter()
            .map(|s| s.id)
            .collect::<Vec<_>>(),
        vec![l2, t2]
    );

    let older_only_hist = store
        .fetch_node_status_snapshot_history(&pk, Some(5_000_000))
        .unwrap();
    assert!(older_only_hist.has_any_history);
    assert!(older_only_hist.snapshots.is_empty());

    assert!(matches!(
        store.record_node_status_snapshot(
            &pk,
            None,
            None,
            None,
            Some((f64::NAN, -122.0, None)),
            1_000_000,
        ),
        Err(StorageError::NonFiniteFloat { field: "latitude" })
    ));
}

#[test]
fn room_memberships_sync_cursors_remote_admin_targets_and_room_post_author_readbacks() {
    use mc1_store::backup::dto::NOTIFICATION_LEVEL_MUTED;
    use mc1_store::store::rooms::{
        REMOTE_NODE_ROLE_ROOM_SERVER, REMOTE_NODE_ROLE_SENSOR, ROOM_PERMISSION_ADMIN,
        ROOM_PERMISSION_READ_WRITE,
    };

    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(97_001);
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(0x91, 0).to_vec(),
            "Radio",
            mc1_store::backup::dto::PairingState::Paired,
            Vec::new(),
            Vec::new(),
        ))
        .unwrap();

    let dual_pk = seed_pubkey(0x92, 0).to_vec();
    let rep_pk = seed_pubkey(0x93, 0).to_vec();
    let sensor_pk = seed_pubkey(0x94, 0).to_vec();

    let room = store
        .reuse_or_create_room_membership(&RoomMembershipPresentation {
            radio_id: rid,
            public_key: dual_pk.clone(),
            name: "SummitRoom".into(),
            latitude: 37.77,
            longitude: -122.41,
        })
        .unwrap();
    store
        .update_room_membership_login(room.id, ROOM_PERMISSION_READ_WRITE, Some(1_700_000_010_000))
        .unwrap();
    store
        .set_room_notification_level(room.id, NOTIFICATION_LEVEL_MUTED)
        .unwrap();
    store.set_room_pinned(room.id, true).unwrap();
    store
        .update_room_sync_cursor(room.id, 1_700_000_400)
        .unwrap();
    store
        .update_room_sync_cursor(room.id, 1_700_000_200)
        .unwrap();
    assert_eq!(
        store.fetch_room_sync_cursor(room.id).unwrap(),
        1_700_000_400
    );

    let room_loaded = store.fetch_room_membership_by_id(room.id).unwrap().unwrap();
    assert_eq!(room_loaded.permission_level, ROOM_PERMISSION_READ_WRITE);
    assert_eq!(room_loaded.last_connected_ms, Some(1_700_000_010_000));
    assert_eq!(room_loaded.notification_level, NOTIFICATION_LEVEL_MUTED);
    assert!(room_loaded.is_pinned);
    assert_eq!(room_loaded.last_sync_timestamp, 1_700_000_400);

    let room_admin = store
        .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
            radio_id: rid,
            public_key: dual_pk.clone(),
            name: "SummitRoom".into(),
            role: REMOTE_NODE_ROLE_ROOM_SERVER,
            latitude: 37.77,
            longitude: -122.41,
        })
        .unwrap();
    store
        .update_remote_admin_target_login(
            room_admin.id,
            ROOM_PERMISSION_ADMIN,
            Some(1_700_000_050_000),
        )
        .unwrap();
    let rep_target = store
        .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
            radio_id: rid,
            public_key: rep_pk.clone(),
            name: "RidgeRepeater".into(),
            role: REMOTE_NODE_ROLE_REPEATER,
            latitude: 38.0,
            longitude: -122.0,
        })
        .unwrap();
    let sensor_target = store
        .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
            radio_id: rid,
            public_key: sensor_pk.clone(),
            name: "WeatherSensor".into(),
            role: REMOTE_NODE_ROLE_SENSOR,
            latitude: 38.5,
            longitude: -122.5,
        })
        .unwrap();
    assert_eq!(store.fetch_remote_admin_targets(rid).unwrap().len(), 3);
    assert_eq!(
        store
            .fetch_remote_admin_target_by_prefix(rid, &rep_pk[..6])
            .unwrap()
            .map(|t| (t.id, t.role)),
        Some((rep_target.id, REMOTE_NODE_ROLE_REPEATER))
    );
    assert_eq!(
        store
            .fetch_remote_admin_targets_by_ids(rid, &[room_admin.id, sensor_target.id])
            .unwrap()
            .into_iter()
            .map(|t| (t.id, t.role, t.permission_level, t.last_connected_ms))
            .collect::<Vec<_>>(),
        vec![
            (
                room_admin.id,
                REMOTE_NODE_ROLE_ROOM_SERVER,
                ROOM_PERMISSION_ADMIN,
                Some(1_700_000_050_000),
            ),
            (sensor_target.id, REMOTE_NODE_ROLE_SENSOR, 0, None),
        ]
    );

    let bob_pk = seed_pubkey(0x95, 0);
    let bob_prefix: [u8; 4] = bob_pk[..4].try_into().unwrap();
    store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(bob_pk, "Bob", ContactType::Chat, 0, 100),
        )
        .unwrap();

    let self_bad = RoomMessageDto {
        admitted_seq: 0,
        id: seed_uuid(97_100),
        room_membership_id: room.id,
        author: RoomPostAuthor::SelfLocal,
        author_name: Some("Me".into()),
        text: "bad self".into(),
        timestamp: 1_700_000_500,
        created_at_ms: 1_700_000_500_000,
        deduplication_key: "dk-bad-self".into(),
        status: RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent),
        ack_code: None,
        round_trip_time: None,
        retry_attempt: 0,
        max_retry_attempts: 0,
        failure_seen: false,
        has_inline_media: false,
        updated_at_ms: 0,
    };
    assert!(store.insert_outgoing_room_message(&self_bad).is_err());

    let zero_prefix_bad = RoomMessageDto {
        admitted_seq: 0,
        id: seed_uuid(97_101),
        room_membership_id: room.id,
        author: RoomPostAuthor::Remote {
            prefix: Some([0; 4]),
        },
        author_name: None,
        text: "bad zero prefix".into(),
        timestamp: 1_700_000_501,
        created_at_ms: 1_700_000_501_000,
        deduplication_key: "dk-bad-zero".into(),
        status: RoomMessageStatus::Received,
        ack_code: None,
        round_trip_time: None,
        retry_attempt: 0,
        max_retry_attempts: 0,
        failure_seen: false,
        has_inline_media: false,
        updated_at_ms: 0,
    };
    assert!(
        store
            .insert_received_room_post_with_rules(&zero_prefix_bad, rid, false, None)
            .is_err()
    );

    let self_id = seed_uuid(97_110);
    store
        .insert_outgoing_room_message(&RoomMessageDto {
            admitted_seq: 0,
            id: self_id,
            room_membership_id: room.id,
            author: RoomPostAuthor::SelfLocal,
            author_name: None,
            text: "local post".into(),
            timestamp: 1_700_000_510,
            created_at_ms: 1_700_000_510_000,
            deduplication_key: "dk-self".into(),
            status: RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent),
            ack_code: Some(0xABCD_1234),
            round_trip_time: Some(90),
            retry_attempt: 0,
            max_retry_attempts: 3,
            failure_seen: false,
            has_inline_media: false,
            updated_at_ms: 0,
        })
        .unwrap();
    let signed_id = seed_uuid(97_111);
    store
        .insert_received_room_post_with_rules(
            &RoomMessageDto {
                admitted_seq: 0,
                id: signed_id,
                room_membership_id: room.id,
                author: RoomPostAuthor::Remote {
                    prefix: Some(bob_prefix),
                },
                author_name: None,
                text: "signed remote".into(),
                timestamp: 1_700_000_520,
                created_at_ms: 1_700_000_520_000,
                deduplication_key: "dk-signed".into(),
                status: RoomMessageStatus::Received,
                ack_code: None,
                round_trip_time: None,
                retry_attempt: 0,
                max_retry_attempts: 0,
                failure_seen: false,
                has_inline_media: false,
                updated_at_ms: 0,
            },
            rid,
            true,
            None,
        )
        .unwrap();
    let unsigned_id = seed_uuid(97_112);
    store
        .insert_received_room_post_with_rules(
            &RoomMessageDto {
                admitted_seq: 0,
                id: unsigned_id,
                room_membership_id: room.id,
                author: RoomPostAuthor::Remote { prefix: None },
                author_name: None,
                text: "unsigned remote".into(),
                timestamp: 1_700_000_530,
                created_at_ms: 1_700_000_530_000,
                deduplication_key: "dk-unsigned".into(),
                status: RoomMessageStatus::Received,
                ack_code: None,
                round_trip_time: None,
                retry_attempt: 0,
                max_retry_attempts: 0,
                failure_seen: false,
                has_inline_media: false,
                updated_at_ms: 0,
            },
            rid,
            true,
            None,
        )
        .unwrap();

    let got_self = store.fetch_room_message(self_id).unwrap().unwrap();
    assert_eq!(got_self.author, RoomPostAuthor::SelfLocal);
    assert_eq!(got_self.author_name, None);
    let got_signed = store.fetch_room_message(signed_id).unwrap().unwrap();
    assert_eq!(
        got_signed.author,
        RoomPostAuthor::Remote {
            prefix: Some(bob_prefix),
        }
    );
    assert_eq!(got_signed.author_name.as_deref(), Some("Bob"));
    let got_unsigned = store.fetch_room_message(unsigned_id).unwrap().unwrap();
    assert_eq!(got_unsigned.author, RoomPostAuthor::Remote { prefix: None });
    assert_eq!(got_unsigned.author_name, None);

    assert_eq!(
        store.fetch_room_sync_cursor(room.id).unwrap(),
        1_700_000_530
    );
    store.clear_room_conversation(room.id).unwrap();
    assert!(
        store
            .fetch_room_messages_for_radio(rid, room.id, None, None)
            .unwrap()
            .is_empty()
    );
    assert_eq!(
        store.fetch_room_sync_cursor(room.id).unwrap(),
        1_700_000_530
    );

    assert!(
        store
            .fetch_remote_admin_target_by_public_key(rid, &dual_pk)
            .unwrap()
            .is_some()
    );
    assert_eq!(
        store.delete_room_membership(room.id).unwrap(),
        Some(OrphanedSecret {
            scope: SecretScope::RoomMember,
            public_key: dual_pk.clone(),
        })
    );
    assert_eq!(store.fetch_room_sync_cursor(room.id).unwrap(), 0);
    assert!(
        store
            .fetch_remote_admin_target_by_id(room_admin.id)
            .unwrap()
            .is_some()
    );
    assert_eq!(
        store.delete_remote_admin_target(room_admin.id).unwrap(),
        Some(OrphanedSecret {
            scope: SecretScope::RemoteAdmin,
            public_key: dual_pk,
        })
    );
}

#[test]
fn saved_trace_path_persists_hash_width_and_is_auto_return_and_rejects_width_three() {
    use mc1_store::{TraceHashWidth, backup::dto::PairingState};

    let (_tmp, store) = open_temp_store();
    let rid = seed_uuid(99_100);
    store
        .save_device(&make_device(
            rid,
            [0x91; 32].to_vec(),
            "Radio",
            PairingState::Paired,
            vec![],
            vec![],
        ))
        .unwrap();

    assert_eq!(
        TraceHashWidth::from_byte_len(1),
        Some(TraceHashWidth::OneByte)
    );
    assert_eq!(
        TraceHashWidth::from_byte_len(2),
        Some(TraceHashWidth::TwoByte)
    );
    assert_eq!(TraceHashWidth::from_byte_len(3), None);
    assert_eq!(
        TraceHashWidth::from_byte_len(4),
        Some(TraceHashWidth::FourByte)
    );
    assert_eq!(
        TraceHashWidth::from_byte_len(8),
        Some(TraceHashWidth::EightByte)
    );
    assert_eq!(TraceHashWidth::from_byte_len(16), None);
    assert_eq!(TraceHashWidth::from_i64(3), None);
    assert_eq!(TraceHashWidth::from_i64(8), Some(TraceHashWidth::EightByte));
    assert_eq!(
        TraceHashWidth::from_wire_flags(3),
        Some(TraceHashWidth::EightByte)
    );
    assert_eq!(TraceHashWidth::from_wire_flags(4), None);

    let palindrome_manual = store
        .create_saved_trace_path(
            rid,
            "ManualPalindrome",
            &[0xAA, 0xBB, 0xAA],
            TraceHashWidth::OneByte,
            false,
            100_000,
            None,
        )
        .unwrap();
    let auto_two_byte = store
        .create_saved_trace_path(
            rid,
            "AutoTwoByte",
            &[0x11, 0x22, 0x33, 0x44, 0x11, 0x22],
            TraceHashWidth::TwoByte,
            true,
            200_000,
            None,
        )
        .unwrap();
    let four_byte = store
        .create_saved_trace_path(
            rid,
            "FourByte",
            &[0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08],
            TraceHashWidth::FourByte,
            true,
            300_000,
            None,
        )
        .unwrap();
    let eight_byte = store
        .create_saved_trace_path(
            rid,
            "EightByte",
            &[
                0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16,
                0x17, 0x18,
            ],
            TraceHashWidth::EightByte,
            false,
            350_000,
            None,
        )
        .unwrap();

    let fetched_manual = store
        .fetch_saved_trace_path(palindrome_manual.id)
        .unwrap()
        .unwrap();
    assert_eq!(fetched_manual.hash_width, TraceHashWidth::OneByte);
    assert!(!fetched_manual.is_auto_return);

    let fetched_two = store
        .fetch_saved_trace_path(auto_two_byte.id)
        .unwrap()
        .unwrap();
    assert_eq!(fetched_two.hash_width, TraceHashWidth::TwoByte);
    assert!(fetched_two.is_auto_return);

    let fetched_four = store.fetch_saved_trace_path(four_byte.id).unwrap().unwrap();
    assert_eq!(fetched_four.hash_width, TraceHashWidth::FourByte);
    assert!(fetched_four.is_auto_return);

    let fetched_eight = store
        .fetch_saved_trace_path(eight_byte.id)
        .unwrap()
        .unwrap();
    assert_eq!(fetched_eight.hash_width, TraceHashWidth::EightByte);
    assert!(!fetched_eight.is_auto_return);

    let invalid_insert = store.with_write_tx(|tx| {
        tx.execute(
            "INSERT INTO saved_trace_paths (id, radio_id, name, path_bytes, hash_width, is_auto_return, created_at_ms)
             VALUES (?1, ?2, 'InvalidWidth', X'010203', 3, 0, 400000);",
            rusqlite::params![&seed_uuid(99_101)[..], &rid[..]],
        )?;
        Ok(())
    });
    assert!(invalid_insert.is_err());
}
