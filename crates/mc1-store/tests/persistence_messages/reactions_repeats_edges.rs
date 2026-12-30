use crate::common::persistence_seeds::{
    make_contact_frame, make_device, make_msg as seed_msg, open_temp_store, seed_date, seed_pubkey,
    seed_uuid,
};
use mc1_codecs::reactions::{channel_reaction_target_for_transport, generate_message_hash};
use mc1_store::backup::dto::{
    BroadcastDeliveryStatus, DmDeliveryStatus, MessageDto, MessageStatus, ReactionDto,
    ReactionStatus, RoomMessageDto, RoomMessageStatus, RoomPostAuthor,
};
use mc1_store::channel_slots::{ChannelBatchSyncPlan, ChannelSlotUpsert};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::store::diagnostics::{
    ChannelMessageRegionUpdate, DECRYPT_STATUS_SUCCESS, DmMessageRegionUpdate,
};
use mc1_store::store::messages::{
    ChannelMessageSaveOutcome, IncomingCanonicalContext, IncomingPathAdmission,
    MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING,
};
use mc1_store::store::rooms::RoomMembershipPresentation;
use mc1_store::store::{
    OutgoingReactionInput, PendingSendDestination, PendingSendDto, PendingSendTarget, RxLogEntryDto,
};
use meshcore::{
    ContactType, FLOOD_PATH_LEN_SENTINEL, PayloadType, RouteType, calculate_packet_hash,
    encode_hex_lower,
};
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
    created_at_ms: i64,
) -> MessageDto {
    let mut m = seed_msg(
        id,
        radio_id,
        None,
        channel_id,
        text,
        ts,
        created_at_ms,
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

    let (dm_cid, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(seed_pubkey(0xAB, 7), "DmPeer", ContactType::Chat, 0, 100),
        )
        .unwrap();
    let (inc_unk, out_id, dm_unk) = (seed_uuid(706), seed_uuid(707), seed_uuid(708));
    let mut m_out = make_msg(out_id, rid, Some(ch0), "out", 1_703_800_002, seed_date(10));
    m_out.direction = MESSAGE_DIRECTION_OUTGOING;
    m_out.status = MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent);
    let mut m_dm = make_msg(dm_unk, rid, None, "dm", 1_703_800_003, seed_date(11));
    m_dm.contact_id = Some(dm_cid);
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

    let eqp: Vec<String> = store
        .with_read(|conn| {
            let mut stmt = conn.prepare(
                "EXPLAIN QUERY PLAN SELECT m.id, m.timestamp FROM messages m \
                 JOIN contacts c ON c.id = m.contact_id AND c.radio_id = m.radio_id \
                 WHERE m.radio_id = ?1 \
                   AND m.contact_id IS NOT NULL \
                   AND m.channel_id IS NULL \
                   AND m.direction_raw_value = ?2 \
                   AND m.status IN ('pending', 'sent') \
                   AND substr(c.public_key, 1, 1) = ?3 \
                 ORDER BY m.created_at_ms DESC LIMIT 1;",
            )?;
            let rows = stmt.query_map(
                rusqlite::params![&rid1[..], MESSAGE_DIRECTION_OUTGOING, &[0xAA_u8][..]],
                |r| r.get::<_, String>(3),
            )?;
            rows.collect::<Result<Vec<_>, _>>().map_err(Into::into)
        })
        .unwrap();
    assert!(
        eqp.iter()
            .any(|d| d.contains("idx_messages_active_outgoing_dm"))
            && eqp.iter().all(|d| !d.contains("TEMP B-TREE")),
        "expected idx_messages_active_outgoing_dm without temp B-tree, got {eqp:?}"
    );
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
    let (dm_cid, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(seed_pubkey(0x31, 0), "Peer", ContactType::Chat, 0, 100),
        )
        .unwrap();

    let msg_id = seed_uuid(842);
    store
        .save_message(&seed_msg(
            msg_id,
            rid,
            Some(dm_cid),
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
    for (idx, rx_id) in [rx1, rx2, rx3, rx4].into_iter().enumerate() {
        let payload = vec![0x00, 0x31, idx as u8];
        store
            .save_rx_log_entry(RxLogEntryDto {
                id: rx_id,
                radio_id: rid,
                received_at_ms: seed_date(2 + idx as i64),
                snr: Some(5.0),
                rssi: Some(-70),
                route_type: i64::from(RouteType::Flood as u8),
                payload_type: i64::from(PayloadType::TextMessage.as_byte()),
                payload_version: 0,
                transport_code: None,
                path_length: 0,
                path_nodes: Vec::new(),
                packet_hash: encode_hex_lower(&calculate_packet_hash(
                    PayloadType::TextMessage.as_byte(),
                    0,
                    &payload,
                )),
                raw_payload: payload.clone(),
                packet_payload: payload,
                channel_id: None,
                channel_name: None,
                decrypt_status: DECRYPT_STATUS_SUCCESS,
                from_contact_name: None,
                to_contact_name: None,
                sender_timestamp: Some(1_703_950_001),
                region_scope: None,
                region_scope_matches: Vec::new(),
                payload_type_bits: i64::from(PayloadType::TextMessage.as_byte()),
                decoded_text: None,
                datagram_data_type: None,
                datagram_data: None,
                summary: Default::default(),
            })
            .unwrap();
    }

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

    let missing_rx = seed_uuid(848);
    assert_eq!(
        store
            .admit_sent_echo(
                msg_id,
                1_703_950_001,
                seed_date(6),
                &[0x55],
                1,
                Some(4.0),
                Some(-75),
                Some(missing_rx),
            )
            .unwrap(),
        Some(4)
    );
    let repeats = store.fetch_message_repeats(msg_id).unwrap();
    assert_eq!(repeats.len(), 4);
    assert_eq!(repeats[0].rx_log_entry_id, Some(rx1));
    assert_eq!(repeats[3].rx_log_entry_id, None);
}

#[test]
fn stage_pending_send_for_retry_clears_repeats_across_statuses_and_reports_flag() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(850);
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
    let (cid, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(seed_pubkey(0x41, 0), "Alice", ContactType::Chat, 0, 100),
        )
        .unwrap();
    let ch_id = seed_channel(&store, rid, 0, 0x42);
    let room = store
        .reuse_or_create_room_membership(&RoomMembershipPresentation {
            radio_id: rid,
            public_key: seed_pubkey(0x43, 0).to_vec(),
            name: "RetryRoom".to_owned(),
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();

    let make_pending = |pid, target| PendingSendDto {
        id: pid,
        radio_id: rid,
        target,
        is_resend: true,
        is_single_attempt: false,
        is_transmitted: false,
        message_text: String::new(),
        message_timestamp: 0,
        local_node_name: None,
        sequence: 0,
        enqueued_at_ms: seed_date(10),
        attempt_count: Some(0),
        next_wire_attempt: 0,
        ack_codes: None,
        ack_sent_at_ms: None,
        ack_deadline_ms: None,
    };

    for (idx, status) in [
        MessageStatus::DmOutgoing(DmDeliveryStatus::Failed),
        MessageStatus::DmOutgoing(DmDeliveryStatus::Sent),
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
                    None,
                )
                .unwrap(),
            Some(1)
        );
        assert_eq!(store.fetch_message_repeats(mid).unwrap().len(), 1);

        let target = PendingSendTarget::TextSend {
            message_id: mid,
            destination: PendingSendDestination::Direct(cid),
        };
        let (seq, cleared) = store
            .stage_pending_send_for_retry(
                mid,
                None,
                &make_pending(seed_uuid(870 + idx as u32), target),
            )
            .unwrap()
            .expect("retryable DM status must stage");
        assert!(seq > 0 && cleared);
        assert!(store.fetch_message_repeats(mid).unwrap().is_empty());
        let after_retry = store.fetch_message(mid).unwrap().unwrap();
        assert_eq!(after_retry.heard_repeats, 0);
        assert_eq!(
            after_retry.status,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Pending)
        );
        assert_eq!(store.fetch_pending_sends_for_message(mid).unwrap().len(), 1);

        let (seq2, cleared_again) = store
            .stage_pending_send_for_retry(
                mid,
                None,
                &make_pending(seed_uuid(880 + idx as u32), target),
            )
            .unwrap()
            .expect("pending DM status must re-stage");
        assert!(seq2 > seq && !cleared_again);
        assert_eq!(store.fetch_pending_sends_for_message(mid).unwrap().len(), 1);
    }

    let dm_target_msg = seed_uuid(862);
    store
        .save_message(&seed_msg(
            dm_target_msg,
            rid,
            Some(cid),
            None,
            "target for reaction",
            1_703_960_010,
            seed_date(11),
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();
    let dm_target_hash = generate_message_hash("target for reaction", 1_703_960_010);
    let out_rx_id = seed_uuid(863);
    let admitted_rx = store
        .admit_outgoing_reaction(&OutgoingReactionInput {
            id: out_rx_id,
            radio_id: rid,
            target_message_id: dm_target_msg,
            contact_id: Some(cid),
            channel_id: None,
            sender_name: "Radio".to_owned(),
            raw_text: format!("👍\n{dm_target_hash}"),
            timestamp: 1_703_960_011,
            created_at_ms: seed_date(12),
        })
        .unwrap()
        .unwrap();
    store
        .delete_pending_send(admitted_rx.pending_send.id)
        .unwrap();
    store
        .update_reaction_status(out_rx_id, ReactionStatus::OutgoingFailed)
        .unwrap();
    assert!(
        store
            .fetch_pending_sends_for_reaction(out_rx_id)
            .unwrap()
            .is_empty()
    );
    let rx_retry_seq = store
        .stage_pending_reaction_send_for_retry(
            out_rx_id,
            &make_pending(
                seed_uuid(864),
                PendingSendTarget::ReactionSend {
                    reaction_id: out_rx_id,
                    destination: PendingSendDestination::Direct(cid),
                },
            ),
        )
        .unwrap()
        .expect("failed outgoing reaction must stage for retry");
    assert!(rx_retry_seq > 0);
    assert_eq!(
        store.fetch_reaction(out_rx_id).unwrap().unwrap().status,
        ReactionStatus::OutgoingPending
    );
    assert_eq!(
        store
            .fetch_pending_sends_for_reaction(out_rx_id)
            .unwrap()
            .len(),
        1
    );

    let rm_fail_id = seed_uuid(865);
    store
        .insert_outgoing_room_message(&RoomMessageDto {
            ack_code: None,
            admitted_seq: 0,
            author: RoomPostAuthor::SelfLocal,
            author_name: None,
            created_at_ms: seed_date(13),
            deduplication_key: "rm-retry-fail".to_owned(),
            failure_seen: false,
            has_inline_media: false,
            id: rm_fail_id,
            max_retry_attempts: 3,
            retry_attempt: 3,
            room_membership_id: room.id,
            round_trip_time: None,
            status: RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Failed),
            text: "retry room fail".to_owned(),
            timestamp: 1_703_960_012,
            updated_at_ms: 0,
        })
        .unwrap();
    let rm_unacked_id = seed_uuid(866);
    store
        .insert_outgoing_room_message(&RoomMessageDto {
            ack_code: None,
            admitted_seq: 0,
            author: RoomPostAuthor::SelfLocal,
            author_name: None,
            created_at_ms: seed_date(14),
            deduplication_key: "rm-retry-unacked".to_owned(),
            failure_seen: false,
            has_inline_media: false,
            id: rm_unacked_id,
            max_retry_attempts: 3,
            retry_attempt: 1,
            room_membership_id: room.id,
            round_trip_time: None,
            status: RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent),
            text: "retry room unacked".to_owned(),
            timestamp: 1_703_960_013,
            updated_at_ms: 0,
        })
        .unwrap();
    for (idx, rmid) in [rm_fail_id, rm_unacked_id].into_iter().enumerate() {
        let rm_seq = store
            .stage_pending_room_post_for_retry(
                rmid,
                &make_pending(
                    seed_uuid(867 + idx as u32),
                    PendingSendTarget::RoomPostSend {
                        room_message_id: rmid,
                    },
                ),
            )
            .unwrap()
            .expect("failed or unacked room post must stage");
        assert!(rm_seq > 0);
        assert_eq!(
            store.fetch_room_message(rmid).unwrap().unwrap().status,
            RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Pending)
        );
        assert_eq!(
            store
                .fetch_pending_sends_for_room_message(rmid)
                .unwrap()
                .len(),
            1
        );
    }

    let positive_queued = store.fetch_pending_sends(rid).unwrap();
    assert_eq!(
        positive_queued.len(),
        5,
        "positive witness: retryable messages, reaction, and room posts must insert into local_pending_sends"
    );
    for ps in positive_queued {
        store.delete_pending_send(ps.id).unwrap();
    }
    assert!(store.fetch_pending_sends(rid).unwrap().is_empty());

    let dm_delivered_id = seed_uuid(910);
    store
        .save_message(&seed_msg(
            dm_delivered_id,
            rid,
            Some(cid),
            None,
            "delivered dm",
            1_703_960_100,
            seed_date(20),
            MESSAGE_DIRECTION_OUTGOING,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered),
        ))
        .unwrap();
    assert_eq!(
        store
            .admit_sent_echo(
                dm_delivered_id,
                1_703_960_100,
                seed_date(21),
                &[0xB1],
                1,
                Some(4.0),
                Some(-75),
                None,
            )
            .unwrap(),
        Some(1)
    );

    let inc_received_id = seed_uuid(911);
    let mut inc_msg = seed_msg(
        inc_received_id,
        rid,
        Some(cid),
        None,
        "incoming dm",
        1_703_960_101,
        seed_date(22),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    inc_msg.path_nodes = Some(vec![0x01]);
    inc_msg.path_length = 1;
    store.save_message(&inc_msg).unwrap();
    assert_eq!(
        store
            .admit_incoming_path(
                inc_received_id,
                &[0x02],
                1,
                Some(4.0),
                Some(-76),
                seed_date(23),
                None,
                None,
            )
            .unwrap(),
        IncomingPathAdmission::RecordedExtra(1)
    );

    let ch_sent_id = seed_uuid(912);
    store
        .save_message(&seed_msg(
            ch_sent_id,
            rid,
            None,
            Some(ch_id),
            "sent channel",
            1_703_960_102,
            seed_date(24),
            MESSAGE_DIRECTION_OUTGOING,
            MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent),
        ))
        .unwrap();
    assert_eq!(
        store
            .admit_sent_echo(
                ch_sent_id,
                1_703_960_102,
                seed_date(25),
                &[0xC1],
                1,
                Some(4.0),
                Some(-77),
                None,
            )
            .unwrap(),
        Some(1)
    );

    for (idx, (mid, dest, expected_status)) in [
        (
            dm_delivered_id,
            PendingSendDestination::Direct(cid),
            MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered),
        ),
        (
            inc_received_id,
            PendingSendDestination::Direct(cid),
            MessageStatus::Received,
        ),
        (
            ch_sent_id,
            PendingSendDestination::Channel(ch_id),
            MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent),
        ),
    ]
    .into_iter()
    .enumerate()
    {
        assert_eq!(
            store
                .stage_pending_send_for_retry(
                    mid,
                    Some("mutated text should not apply"),
                    &make_pending(
                        seed_uuid(920 + idx as u32),
                        PendingSendTarget::TextSend {
                            message_id: mid,
                            destination: dest,
                        },
                    ),
                )
                .unwrap(),
            None
        );
        assert_eq!(store.fetch_message_repeats(mid).unwrap().len(), 1);
        let preserved = store.fetch_message(mid).unwrap().unwrap();
        assert_eq!(preserved.heard_repeats, 1);
        assert_eq!(preserved.status, expected_status);
        assert_ne!(preserved.text, "mutated text should not apply");
    }

    store
        .update_reaction_status(out_rx_id, ReactionStatus::OutgoingDelivered)
        .unwrap();
    let inc_rx_id = seed_uuid(913);
    store
        .admit_reaction(&ReactionDto {
            contact_id: Some(cid),
            emoji: "🔥".to_owned(),
            failure_seen: false,
            id: inc_rx_id,
            message_hash: dm_target_hash,
            message_id: dm_target_msg,
            radio_id: rid,
            raw_text: "🔥".to_owned(),
            received_at_ms: seed_date(26),
            sender_name: "Alice".to_owned(),
            status: ReactionStatus::Incoming,
            updated_at_ms: 0,
        })
        .unwrap()
        .unwrap();

    let ch_sent_target = mc1_store::store::reactions::channel_reaction_target(
        &store.fetch_message(ch_sent_id).unwrap().unwrap(),
        Some("Radio"),
    )
    .unwrap();
    let ch_rx_id = seed_uuid(914);
    let ch_admitted_rx = store
        .admit_outgoing_reaction(&OutgoingReactionInput {
            id: ch_rx_id,
            radio_id: rid,
            target_message_id: ch_sent_id,
            contact_id: None,
            channel_id: Some(ch_id),
            sender_name: "Radio".to_owned(),
            raw_text: format!(
                "🎉@[{}]\n{}",
                ch_sent_target.sender_name, ch_sent_target.message_hash
            ),
            timestamp: 1_703_960_103,
            created_at_ms: seed_date(27),
        })
        .unwrap()
        .unwrap();
    store
        .delete_pending_send(ch_admitted_rx.pending_send.id)
        .unwrap();
    store
        .update_reaction_status(ch_rx_id, ReactionStatus::OutgoingSent)
        .unwrap();

    for (idx, (rx_id, dest, expected_rx_status)) in [
        (
            out_rx_id,
            PendingSendDestination::Direct(cid),
            ReactionStatus::OutgoingDelivered,
        ),
        (
            inc_rx_id,
            PendingSendDestination::Direct(cid),
            ReactionStatus::Incoming,
        ),
        (
            ch_rx_id,
            PendingSendDestination::Channel(ch_id),
            ReactionStatus::OutgoingSent,
        ),
    ]
    .into_iter()
    .enumerate()
    {
        assert_eq!(
            store
                .stage_pending_reaction_send_for_retry(
                    rx_id,
                    &make_pending(
                        seed_uuid(930 + idx as u32),
                        PendingSendTarget::ReactionSend {
                            reaction_id: rx_id,
                            destination: dest,
                        },
                    ),
                )
                .unwrap(),
            None
        );
        assert_eq!(
            store.fetch_reaction(rx_id).unwrap().unwrap().status,
            expected_rx_status
        );
    }

    let rm_acked_id = seed_uuid(915);
    store
        .insert_outgoing_room_message(&RoomMessageDto {
            ack_code: Some(0xCAFE_BABE),
            admitted_seq: 0,
            author: RoomPostAuthor::SelfLocal,
            author_name: None,
            created_at_ms: seed_date(28),
            deduplication_key: "rm-acked-sent".to_owned(),
            failure_seen: false,
            has_inline_media: false,
            id: rm_acked_id,
            max_retry_attempts: 3,
            retry_attempt: 1,
            room_membership_id: room.id,
            round_trip_time: Some(120),
            status: RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent),
            text: "acked room post".to_owned(),
            timestamp: 1_703_960_104,
            updated_at_ms: 0,
        })
        .unwrap();
    let rm_incoming_id = seed_uuid(916);
    store
        .insert_received_room_post_with_rules(
            &RoomMessageDto {
                ack_code: None,
                admitted_seq: 0,
                author: RoomPostAuthor::Remote {
                    prefix: Some([0x11, 0x22, 0x33, 0x44]),
                },
                author_name: Some("Peer".to_owned()),
                created_at_ms: seed_date(29),
                deduplication_key: "rm-incoming".to_owned(),
                failure_seen: false,
                has_inline_media: false,
                id: rm_incoming_id,
                max_retry_attempts: 0,
                retry_attempt: 0,
                room_membership_id: room.id,
                round_trip_time: None,
                status: RoomMessageStatus::Received,
                text: "incoming room post".to_owned(),
                timestamp: 1_703_960_105,
                updated_at_ms: 0,
            },
            rid,
            false,
            None,
        )
        .unwrap();

    for (idx, rmid) in [rm_acked_id, rm_incoming_id].into_iter().enumerate() {
        assert_eq!(
            store
                .stage_pending_room_post_for_retry(
                    rmid,
                    &make_pending(
                        seed_uuid(940 + idx as u32),
                        PendingSendTarget::RoomPostSend {
                            room_message_id: rmid,
                        },
                    ),
                )
                .unwrap(),
            None
        );
    }
    assert_eq!(
        store
            .fetch_room_message(rm_acked_id)
            .unwrap()
            .unwrap()
            .ack_code,
        Some(0xCAFE_BABE)
    );
    assert!(store.fetch_pending_sends(rid).unwrap().is_empty());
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

    let (c_old, _) = store
        .save_contact_from_frame(
            rid1,
            &make_contact_frame(seed_pubkey(0x51, 0), "OldPeer", ContactType::Chat, 0, 100),
        )
        .unwrap();
    let (c_new, _) = store
        .save_contact_from_frame(
            rid1,
            &make_contact_frame(seed_pubkey(0x52, 0), "NewPeer", ContactType::Chat, 0, 100),
        )
        .unwrap();
    let (c_other, _) = store
        .save_contact_from_frame(
            rid2,
            &make_contact_frame(seed_pubkey(0x53, 0), "OtherPeer", ContactType::Chat, 0, 100),
        )
        .unwrap();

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

#[test]
fn out_of_order_pending_reactions_reconcile_on_message_insert_and_status_upgrades_refresh_summary()
{
    use mc1_codecs::media::MessageTransport;

    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(950);
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(0x61, 0).to_vec(),
            "LocalNode",
            mc1_store::backup::dto::PairingState::Paired,
            Vec::new(),
            Vec::new(),
        ))
        .unwrap();
    let (cid, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(seed_pubkey(0x62, 0), "Alice", ContactType::Chat, 0, 100),
        )
        .unwrap();
    let ch_id = seed_channel(&store, rid, 0, 0x63);

    let future_dm_id = seed_uuid(951);
    let dm_ts = 1_704_000_100;
    let dm_hash = generate_message_hash("hello out of order", dm_ts);
    store
        .buffer_unmatched_wire_reaction(
            rid,
            Some(cid),
            None,
            "Alice",
            "🔥",
            &dm_hash,
            &format!("🔥\n{dm_hash}"),
            seed_date(10),
        )
        .unwrap();

    assert_eq!(
        store
            .admit_reaction(&ReactionDto {
                contact_id: Some(cid),
                emoji: "👍".to_owned(),
                failure_seen: false,
                id: seed_uuid(952),
                message_hash: dm_hash.clone(),
                message_id: future_dm_id,
                radio_id: rid,
                raw_text: format!("👍\n{dm_hash}"),
                received_at_ms: seed_date(11),
                sender_name: "LocalNode".to_owned(),
                status: ReactionStatus::OutgoingFailed,
                updated_at_ms: 0,
            })
            .unwrap(),
        None
    );
    assert_eq!(
        store
            .admit_reaction(&ReactionDto {
                contact_id: Some(cid),
                emoji: "👍".to_owned(),
                failure_seen: false,
                id: seed_uuid(952),
                message_hash: dm_hash.clone(),
                message_id: future_dm_id,
                radio_id: rid,
                raw_text: format!("👍\n{dm_hash}"),
                received_at_ms: seed_date(12),
                sender_name: "LocalNode".to_owned(),
                status: ReactionStatus::OutgoingSent,
                updated_at_ms: 0,
            })
            .unwrap(),
        None
    );

    let ch_ts = 1_704_000_200;
    let ch_target = channel_reaction_target_for_transport(
        MessageTransport::Text,
        Some(0),
        false,
        "channel announcement",
        ch_ts,
        Some(ch_ts),
        Some("Alice"),
        Some("LocalNode"),
    )
    .unwrap();
    store
        .buffer_unmatched_wire_reaction(
            rid,
            None,
            Some(ch_id),
            "Bob",
            "🎉",
            &ch_target.message_hash,
            &format!("🎉@[Alice]\n{}", ch_target.message_hash),
            seed_date(13),
        )
        .unwrap();
    store
        .buffer_unmatched_wire_reaction(
            rid,
            None,
            Some(ch_id),
            "Carol",
            "💀",
            &ch_target.message_hash,
            &format!("💀@[WrongSender]\n{}", ch_target.message_hash),
            seed_date(14),
        )
        .unwrap();

    let count_pending_reactions = || -> i64 {
        store
            .with_read(|conn| {
                conn.query_row(
                    "SELECT COUNT(*) FROM local_pending_reactions WHERE radio_id = ?1;",
                    [&rid[..]],
                    |r| r.get(0),
                )
                .map_err(Into::into)
            })
            .unwrap()
    };
    assert_eq!(count_pending_reactions(), 4);
    assert!(store.fetch_reactions(future_dm_id, 10).unwrap().is_empty());

    let mut dm_msg = seed_msg(
        future_dm_id,
        rid,
        Some(cid),
        None,
        "hello out of order",
        dm_ts,
        seed_date(20),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    dm_msg.sender_timestamp = Some(dm_ts);
    store.save_message(&dm_msg).unwrap();

    assert_eq!(count_pending_reactions(), 2);
    let reconciled_dm = store.fetch_message(future_dm_id).unwrap().unwrap();
    assert_eq!(reconciled_dm.reaction_summary.as_deref(), Some("🔥:1,👍:1"));
    assert_eq!(store.fetch_reactions(future_dm_id, 10).unwrap().len(), 2);

    let future_ch_id = seed_uuid(953);
    let mut ch_msg = seed_msg(
        future_ch_id,
        rid,
        None,
        Some(ch_id),
        "channel announcement",
        ch_ts,
        seed_date(21),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    ch_msg.sender_node_name = Some("Alice".to_owned());
    ch_msg.sender_timestamp = Some(ch_ts);
    assert_eq!(
        store.save_received_channel_message(&ch_msg, false).unwrap(),
        ChannelMessageSaveOutcome::Saved
    );
    let stored_ch_id = store
        .fetch_channel_message_window(rid, ch_id, None, 10)
        .unwrap()
        .messages[0]
        .id;
    assert_eq!(
        store
            .fetch_message(stored_ch_id)
            .unwrap()
            .unwrap()
            .reaction_summary
            .as_deref(),
        Some("🎉:1")
    );
    assert_eq!(count_pending_reactions(), 1);

    let upgrade_msg_id = seed_uuid(960);
    let up_ts = 1_704_000_300;
    store
        .save_message(&seed_msg(
            upgrade_msg_id,
            rid,
            Some(cid),
            None,
            "status upgrade target",
            up_ts,
            seed_date(30),
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();
    let up_hash = generate_message_hash("status upgrade target", up_ts);

    let rx_a = seed_uuid(961);
    store
        .admit_outgoing_reaction(&OutgoingReactionInput {
            id: rx_a,
            radio_id: rid,
            target_message_id: upgrade_msg_id,
            contact_id: Some(cid),
            channel_id: None,
            sender_name: "LocalNode".to_owned(),
            raw_text: format!("❤️\n{up_hash}"),
            timestamp: up_ts + 1,
            created_at_ms: seed_date(31),
        })
        .unwrap()
        .unwrap();
    assert!(store.has_pending_reaction_send(rx_a).unwrap());
    assert_eq!(
        store
            .fetch_message(upgrade_msg_id)
            .unwrap()
            .unwrap()
            .reaction_summary,
        None
    );

    let upgraded_incoming = store
        .admit_reaction(&ReactionDto {
            contact_id: Some(cid),
            emoji: "❤️".to_owned(),
            failure_seen: false,
            id: rx_a,
            message_hash: up_hash.clone(),
            message_id: upgrade_msg_id,
            radio_id: rid,
            raw_text: format!("❤️\n{up_hash}"),
            received_at_ms: seed_date(32),
            sender_name: "LocalNode".to_owned(),
            status: ReactionStatus::Incoming,
            updated_at_ms: seed_date(32),
        })
        .unwrap()
        .unwrap();
    assert!(upgraded_incoming.inserted);
    assert_eq!(upgraded_incoming.summary, "❤️:1");
    assert!(!store.has_pending_reaction_send(rx_a).unwrap());

    let rx_b = seed_uuid(962);
    store
        .admit_outgoing_reaction(&OutgoingReactionInput {
            id: rx_b,
            radio_id: rid,
            target_message_id: upgrade_msg_id,
            contact_id: Some(cid),
            channel_id: None,
            sender_name: "LocalNode".to_owned(),
            raw_text: format!("🚀\n{up_hash}"),
            timestamp: up_ts + 2,
            created_at_ms: seed_date(33),
        })
        .unwrap()
        .unwrap();
    let failed_upd = store
        .update_reaction_status(rx_b, ReactionStatus::OutgoingFailed)
        .unwrap()
        .unwrap();
    assert!(failed_upd.updated);
    assert_eq!(failed_upd.summary.as_deref(), Some("❤️:1"));

    let sent_adm = store
        .admit_reaction(&ReactionDto {
            contact_id: Some(cid),
            emoji: "🚀".to_owned(),
            failure_seen: false,
            id: rx_b,
            message_hash: up_hash.clone(),
            message_id: upgrade_msg_id,
            radio_id: rid,
            raw_text: format!("🚀\n{up_hash}"),
            received_at_ms: seed_date(34),
            sender_name: "LocalNode".to_owned(),
            status: ReactionStatus::OutgoingSent,
            updated_at_ms: seed_date(34),
        })
        .unwrap()
        .unwrap();
    assert!(sent_adm.inserted);
    assert_eq!(sent_adm.summary, "❤️:1,🚀:1");
    assert!(store.has_pending_reaction_send(rx_b).unwrap());

    let deliv_adm = store
        .admit_reaction(&ReactionDto {
            contact_id: Some(cid),
            emoji: "🚀".to_owned(),
            failure_seen: false,
            id: rx_b,
            message_hash: up_hash,
            message_id: upgrade_msg_id,
            radio_id: rid,
            raw_text: "🚀".to_owned(),
            received_at_ms: seed_date(35),
            sender_name: "LocalNode".to_owned(),
            status: ReactionStatus::OutgoingDelivered,
            updated_at_ms: seed_date(35),
        })
        .unwrap()
        .unwrap();
    assert!(deliv_adm.inserted);
    assert_eq!(deliv_adm.summary, "❤️:1,🚀:1");
    assert!(!store.has_pending_reaction_send(rx_b).unwrap());
    assert_eq!(
        store
            .fetch_message(upgrade_msg_id)
            .unwrap()
            .unwrap()
            .reaction_summary
            .as_deref(),
        Some("❤️:1,🚀:1")
    );
}
