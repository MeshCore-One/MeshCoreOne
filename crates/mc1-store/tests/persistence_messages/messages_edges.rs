use crate::common::persistence_seeds::{
    make_contact_frame, make_device, make_msg, open_temp_store, seed_date, seed_pubkey, seed_uuid,
};
use mc1_codecs::direct_message_dedup_key;
use mc1_codecs::media::{MessageTransport, decode_base91, encode_base91};
use mc1_codecs::reactions::{
    channel_reaction_target_for_transport, generate_message_hash, parse_channel_reaction,
};
use mc1_store::backup::dto::{
    DmDeliveryStatus, MessageStatus, NeighborSnapshotEntryDto, ReactionDto, ReactionStatus,
    RoomMessageStatus, TelemetrySnapshotEntryDto,
};
use mc1_store::channel_slots::{ChannelBatchSyncPlan, ChannelSlotUpsert};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::store::OutgoingReactionInput;
use mc1_store::store::diagnostics::SNAPSHOT_RETENTION_SECS;
use mc1_store::store::messages::{MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING};
use mc1_store::store::rooms::REMOTE_NODE_ROLE_ROOM_SERVER;
use meshcore::ContactType;
use std::collections::BTreeSet;
use std::sync::atomic::AtomicBool;

fn seed_radio(store: &mc1_store::db::SqliteStore, _dev_n: u32, rid: UuidBytes, pk_b: u8) {
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(pk_b, 0).to_vec(),
            "Radio",
            mc1_store::backup::dto::PairingState::Paired,
            Vec::new(),
            Vec::new(),
        ))
        .unwrap();
}

#[test]
fn typed_message_transport_persists_and_prevents_sender_timestamp_zero_misclassification() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(1);
    seed_radio(&store, 10, rid, 0x11);
    let slots = store
        .apply_channel_batch_sync_plan(
            rid,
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
    let ch0 = slots[0].id.0;

    let img_text = format!("im0:{}", encode_base91(&[1u8, 2, 3, 4]));
    let sq1_payload = decode_base91("#fKAyc7W0pXd1Em&+\"uJPY\"").unwrap();
    let sq1_text = format!("sq1:{}", encode_base91(&sq1_payload));

    let text_id = seed_uuid(20);
    let mut text_msg = make_msg(
        text_id,
        rid,
        None,
        Some(ch0),
        &img_text,
        1_700_000_100,
        seed_date(100),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    text_msg.sender_node_name = Some("Alice".to_owned());
    text_msg.sender_timestamp = Some(0);
    text_msg.deduplication_key = Some("custom-text-key".to_owned());
    text_msg.transport_raw_value = Some(MessageTransport::Text.as_i64() as u8);
    store.save_message(&text_msg).unwrap();

    let img_id = seed_uuid(21);
    let mut img_msg = make_msg(
        img_id,
        rid,
        None,
        Some(ch0),
        &img_text,
        1_700_000_200,
        seed_date(200),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    img_msg.sender_node_name = Some("Bob".to_owned());
    img_msg.sender_timestamp = Some(0);
    img_msg.deduplication_key = Some("ch-0-im0-bob".to_owned());
    store.save_message(&img_msg).unwrap();

    let sq_id = seed_uuid(22);
    let mut sq_msg = make_msg(
        sq_id,
        rid,
        None,
        Some(ch0),
        &sq1_text,
        1_700_000_300,
        seed_date(300),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    sq_msg.sender_node_name = Some("Carol".to_owned());
    sq_msg.sender_timestamp = Some(1_700_000_300);
    sq_msg.deduplication_key = Some("ch-0-sq1-carol".to_owned());
    store.save_message(&sq_msg).unwrap();

    let msg_transport = |id| {
        store
            .fetch_message(id)
            .unwrap()
            .and_then(|m| m.transport_raw_value)
            .map(|v| MessageTransport::from_i64(i64::from(v)))
    };
    assert_eq!(msg_transport(text_id), Some(MessageTransport::Text));
    assert_eq!(
        msg_transport(img_id),
        Some(MessageTransport::ChannelDataMcoImage)
    );
    assert_eq!(
        msg_transport(sq_id),
        Some(MessageTransport::ChannelDataMeshSeq)
    );

    let text_hash = generate_message_hash(&img_text, 0);
    let parsed_text = parse_channel_reaction(&format!("👍@[Alice]\n{text_hash}")).unwrap();
    assert_eq!(
        store
            .find_channel_message_for_reaction(rid, ch0, &parsed_text, Some("Local"), 20)
            .unwrap()
            .map(|m| m.id),
        Some(text_id)
    );

    let img_target = channel_reaction_target_for_transport(
        MessageTransport::ChannelDataMcoImage,
        Some(0),
        false,
        &img_text,
        1_700_000_200,
        Some(0),
        Some("Bob"),
        Some("Local"),
    )
    .unwrap();
    let parsed_img =
        parse_channel_reaction(&format!("🔥@[Bob]\n{}", img_target.message_hash)).unwrap();
    assert_eq!(
        store
            .find_channel_message_for_reaction(rid, ch0, &parsed_img, Some("Local"), 20)
            .unwrap()
            .map(|m| m.id),
        Some(img_id)
    );

    let out_rx_id = seed_uuid(25);
    let out_rx = OutgoingReactionInput {
        id: out_rx_id,
        radio_id: rid,
        target_message_id: text_id,
        contact_id: None,
        channel_id: Some(ch0),
        sender_name: "Local".to_owned(),
        raw_text: format!("👍@[Alice]\n{text_hash}"),
        timestamp: 1_700_000_400,
        created_at: seed_date(400),
    };
    let admitted = store
        .admit_outgoing_reaction(&out_rx)
        .unwrap()
        .expect("outgoing reaction admitted");
    assert_eq!(admitted.reaction.status, ReactionStatus::OutgoingPending);
    assert!(store.fetch_message(out_rx_id).unwrap().is_none());
    assert!(store.has_pending_reaction_send(out_rx_id).unwrap());
    let cands = store
        .fetch_channel_message_candidates(rid, ch0, 50)
        .unwrap();
    assert!(cands.iter().all(|m| m.id != out_rx_id));
    assert_eq!(cands.len(), 3);
    assert_eq!(
        store
            .fetch_message(text_id)
            .unwrap()
            .unwrap()
            .reaction_summary,
        None
    );

    let sent_update = store
        .update_reaction_status(out_rx_id, ReactionStatus::OutgoingSent)
        .unwrap()
        .expect("sent status update");
    assert!(sent_update.updated);
    assert_eq!(sent_update.message_id, text_id);
    assert_eq!(sent_update.summary.as_deref(), Some("👍:1"));
    assert_eq!(
        store
            .fetch_message(text_id)
            .unwrap()
            .unwrap()
            .reaction_summary
            .as_deref(),
        Some("👍:1")
    );
    let delivered_update = store
        .update_reaction_status(out_rx_id, ReactionStatus::OutgoingDelivered)
        .unwrap()
        .expect("delivered status update");
    assert!(delivered_update.updated);
    assert_eq!(delivered_update.summary.as_deref(), Some("👍:1"));
    let regress_attempt = store
        .update_reaction_status(out_rx_id, ReactionStatus::OutgoingFailed)
        .unwrap()
        .expect("delivered cannot regress");
    assert!(!regress_attempt.updated);
    assert_eq!(regress_attempt.summary.as_deref(), Some("👍:1"));
}

#[test]
fn search_enforces_limit_on_short_fts_and_mecp_candidates() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(100);
    seed_radio(&store, 101, rid, 0x22);
    let (cid, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(seed_pubkey(0x23, 0), "Alice", ContactType::Chat, 0, 100),
        )
        .unwrap();

    for i in 0u32..30 {
        store
            .save_message(&make_msg(
                seed_uuid(200 + i),
                rid,
                Some(cid),
                None,
                &format!("ok beacon item {i}"),
                1_700_000_000 + i,
                seed_date(100 + i64::from(i)),
                MESSAGE_DIRECTION_INCOMING,
                MessageStatus::Received,
            ))
            .unwrap();
        store
            .save_message(&make_msg(
                seed_uuid(300 + i),
                rid,
                Some(cid),
                None,
                &format!("MECP/1/ALERT/{i}"),
                1_700_001_000 + i,
                seed_date(200 + i64::from(i)),
                MESSAGE_DIRECTION_INCOMING,
                MessageStatus::Received,
            ))
            .unwrap();
    }

    let cancel = AtomicBool::new(false);
    let short_hits = store
        .search_direct_messages(rid, cid, "ok", true, 5, &cancel)
        .unwrap();
    assert_eq!(short_hits.len(), 10);
    assert_eq!(
        short_hits
            .iter()
            .filter(|h| h.text.starts_with("ok beacon"))
            .count(),
        5
    );
    assert_eq!(
        short_hits
            .iter()
            .filter(|h| h.text.starts_with("MECP/1/ALERT/"))
            .count(),
        5
    );

    let short_no_mecp = store
        .search_direct_messages(rid, cid, "ok", false, 5, &cancel)
        .unwrap();
    assert_eq!(short_no_mecp.len(), 5);
    assert!(
        short_no_mecp
            .iter()
            .all(|h| h.text.starts_with("ok beacon"))
    );

    let fts_hits = store
        .search_direct_messages(rid, cid, "beacon", true, 7, &cancel)
        .unwrap();
    assert_eq!(fts_hits.len(), 14);
    assert_eq!(
        fts_hits
            .iter()
            .filter(|h| h.text.starts_with("ok beacon"))
            .count(),
        7
    );
    assert_eq!(
        fts_hits
            .iter()
            .filter(|h| h.text.starts_with("MECP/1/ALERT/"))
            .count(),
        7
    );

    for i in 0u32..5 {
        store
            .save_message(&make_msg(
                seed_uuid(1_000 + i),
                rid,
                Some(cid),
                None,
                &format!("ancient weather dispatch {i}"),
                1_699_000_000 + i,
                seed_date(10 + i64::from(i)),
                MESSAGE_DIRECTION_INCOMING,
                MessageStatus::Received,
            ))
            .unwrap();
    }
    for i in 0u32..250 {
        store
            .save_message(&make_msg(
                seed_uuid(2_000 + i),
                rid,
                Some(cid),
                None,
                &format!("MECP/1/PING/{i}"),
                1_700_100_000 + i,
                seed_date(1_000 + i64::from(i)),
                MESSAGE_DIRECTION_INCOMING,
                MessageStatus::Received,
            ))
            .unwrap();
    }
    let weather_dm = store
        .search_direct_messages(rid, cid, "weather", true, 200, &cancel)
        .unwrap();
    assert_eq!(weather_dm.len(), 205);
    assert_eq!(
        weather_dm
            .iter()
            .filter(|h| h.text.starts_with("ancient weather dispatch"))
            .count(),
        5
    );
    let weather_global = store
        .search_global_messages(rid, "weather", true, true, true, true, 200, &cancel)
        .unwrap();
    assert_eq!(
        weather_global
            .iter()
            .filter(|h| h.text.starts_with("ancient weather dispatch"))
            .count(),
        5
    );
}

#[test]
fn reaction_admission_verifies_ownership_skips_duplicate_rewrite_and_counts_above_100() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(400);
    let other_rid = seed_uuid(401);
    let cid = seed_uuid(402);
    let other_cid = seed_uuid(403);
    let msg_id = seed_uuid(404);
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(0x40, 0).to_vec(),
            "R",
            mc1_store::backup::dto::PairingState::Paired,
            vec![],
            vec![],
        ))
        .unwrap();
    store
        .save_message(&make_msg(
            msg_id,
            rid,
            Some(cid),
            None,
            "hello",
            1_700_000_000,
            seed_date(10),
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();

    let mk_rx = |n: u32, r_id, c_id, sender: &str, emoji: &str, at: f64| ReactionDto {
        id: seed_uuid(10_000 + n),
        message_id: msg_id,
        emoji: emoji.to_owned(),
        sender_name: sender.to_owned(),
        message_hash: "h1".to_owned(),
        raw_text: emoji.to_owned(),
        received_at: at,
        contact_id: c_id,
        radio_id: r_id,
        status: ReactionStatus::Incoming,
        failure_seen: false,
    };

    assert!(
        store
            .admit_reaction(&mk_rx(1, other_rid, Some(cid), "S1", "👍", 1.0))
            .unwrap()
            .is_none()
    );
    assert!(
        store
            .admit_reaction(&mk_rx(2, rid, Some(other_cid), "S1", "👍", 1.0))
            .unwrap()
            .is_none()
    );
    assert!(
        store
            .admit_reaction(&mk_rx(3, rid, None, "S1", "👍", 1.0))
            .unwrap()
            .is_none()
    );

    for i in 0u32..115 {
        let adm = store
            .admit_reaction(&mk_rx(
                100 + i,
                rid,
                Some(cid),
                &format!("User{i}"),
                "👍",
                10.0 + f64::from(i),
            ))
            .unwrap()
            .unwrap();
        assert!(adm.inserted);
    }
    let msg = store.fetch_message(msg_id).unwrap().unwrap();
    assert_eq!(msg.reaction_summary.as_deref(), Some("👍:115"));

    let dup = store
        .admit_reaction(&mk_rx(999, rid, Some(cid), "User0", "👍", 999.0))
        .unwrap()
        .unwrap();
    assert!(!dup.inserted);
    assert_eq!(dup.summary, "👍:115");
}

#[test]
fn snapshot_cutoffs_reject_future_and_expired_neighbors_and_bound_telemetry_battery() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(500);
    let pk = seed_pubkey(0x55, 0).to_vec();
    let now = 1_800_000_000.0;
    let p_expired = vec![0x01; 6];
    let p_valid = vec![0x02; 6];
    let p_recent = vec![0x03; 6];
    let p_future = vec![0x04; 6];

    let mk_nb = |prefix: &Vec<u8>| NeighborSnapshotEntryDto {
        public_key_prefix: prefix.clone(),
        seconds_ago: 10,
        snr: 5.0,
    };

    for (ts, nbs) in [
        (
            now - SNAPSHOT_RETENTION_SECS - 100.0,
            vec![mk_nb(&p_expired)],
        ),
        (now - 3_600.0, vec![mk_nb(&p_valid)]),
        (now - 60.0, vec![mk_nb(&p_recent)]),
        (now + 3_600.0, vec![mk_nb(&p_future)]),
    ] {
        store
            .record_node_status_snapshot(&pk, None, None, Some(&nbs), None, ts)
            .unwrap();
    }

    let (prev, seen) = store.fetch_neighbor_baseline(&pk, now).unwrap();
    assert_eq!(prev.unwrap().timestamp, now - 3_600.0);
    assert_eq!(seen, BTreeSet::from([p_valid]));

    let volt = vec![TelemetrySnapshotEntryDto {
        channel: 1,
        entry_type: "Voltage".to_owned(),
        value: 3.92,
    }];
    let temp = vec![TelemetrySnapshotEntryDto {
        channel: 1,
        entry_type: "Temperature".to_owned(),
        value: 22.5,
    }];
    let good_id = store
        .record_node_status_snapshot(&pk, None, Some(&volt), None, None, now - 120.0)
        .unwrap();
    store
        .record_node_status_snapshot(&pk, None, Some(&temp), None, None, now - 30.0)
        .unwrap();
    seed_radio(&store, 501, rid, 0x55);
    let self_snap_id = store
        .record_self_telemetry_snapshot(rid, &pk, Some(&volt), None, now - 10.0)
        .unwrap();
    assert!(self_snap_id.is_some());
    store
        .with_write_tx(|tx| {
            tx.execute(
                "UPDATE node_status_snapshots SET neighbor_snapshots_json = '{not-json' WHERE timestamp = ?1 AND self_radio_id IS NULL;",
                [now - 30.0],
            )?;
            Ok(())
        })
        .unwrap();

    let found = store
        .fetch_latest_telemetry_battery_snapshots(std::slice::from_ref(&pk))
        .unwrap();
    assert_eq!(found.get(&pk).map(|s| s.id), Some(good_id));
}

#[test]
fn orphan_dm_adoption_uses_sender_timestamp_adopts_reactions_and_room_session_does_not_fallback() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(600);
    seed_radio(&store, 601, rid, 0x61);
    let alice_pk = seed_pubkey(0x62, 0);
    let (alice_id, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(alice_pk, "Alice", ContactType::Chat, 0, 100),
        )
        .unwrap();

    let dm_id = seed_uuid(610);
    let mut dm = make_msg(
        dm_id,
        rid,
        None,
        None,
        "Hello Alice",
        1_700_005_000,
        seed_date(500),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    dm.sender_timestamp = Some(1_700_000_123);
    dm.sender_key_prefix = Some(alice_pk[..6].to_vec());
    store.save_message(&dm).unwrap();

    let rx_id = seed_uuid(611);
    let dm_hash = generate_message_hash("Hello Alice", 1_700_000_123);
    let mut rx = make_msg(
        rx_id,
        rid,
        None,
        None,
        &format!("👍\n{dm_hash}"),
        1_700_005_001,
        seed_date(600),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    rx.sender_timestamp = Some(1_700_000_124);
    rx.sender_key_prefix = Some(alice_pk[..6].to_vec());
    store.save_message(&rx).unwrap();

    let adopted = store
        .adopt_orphaned_direct_messages(rid, &[(alice_id, alice_pk.to_vec())])
        .unwrap();
    assert_eq!(adopted.get(&alice_id), Some(&2));

    let adopted_dm = store.fetch_message(dm_id).unwrap().unwrap();
    assert_eq!(adopted_dm.contact_id, Some(alice_id));
    let expected_dm_dk = direct_message_dedup_key(
        &alice_pk[..6].try_into().unwrap(),
        1_700_000_123,
        0,
        "Hello Alice",
    );
    assert_eq!(
        adopted_dm.deduplication_key.as_deref(),
        Some(expected_dm_dk.as_str())
    );
    let adopted_rx = store.fetch_message(rx_id).unwrap().unwrap();
    assert_eq!(adopted_rx.contact_id, Some(alice_id));
    let alice = store
        .fetch_contact_without_avatar_by_id(alice_id)
        .unwrap()
        .unwrap();
    assert_eq!(alice.unread_count, 1);
    assert_eq!(alice.last_message_date, Some(seed_date(500)));

    let sess = store
        .reuse_or_create_remote_node_session(&mc1_store::store::rooms::RoomSessionPresentation {
            radio_id: rid,
            public_key: seed_pubkey(0x63, 0).to_vec(),
            name: "OpsRoom".to_owned(),
            role: REMOTE_NODE_ROLE_ROOM_SERVER,
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    let session_id = sess.id;
    store
        .with_write_tx(|tx| {
            tx.execute(
                "UPDATE remote_node_sessions SET last_sync_timestamp = ?2 WHERE id = ?1;",
                rusqlite::params![&session_id[..], 1_700_000_999u32],
            )?;
            Ok(())
        })
        .unwrap();
    let loaded = store
        .fetch_remote_node_session_by_id(session_id)
        .unwrap()
        .unwrap();
    assert_eq!(loaded.last_sync_timestamp, 1_700_000_999);
    assert_eq!(loaded.last_message_date, None);
}

#[test]
fn search_finds_short_cjk_and_emoji_beyond_row_80_and_separates_dm_and_channel_sender_fts() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(700);
    seed_radio(&store, 701, rid, 0x71);
    let (cid, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(seed_pubkey(0x72, 0), "Alice", ContactType::Chat, 0, 100),
        )
        .unwrap();
    let ch0 = store
        .apply_channel_batch_sync_plan(
            rid,
            &ChannelBatchSyncPlan {
                upserts: vec![ChannelSlotUpsert::InsertNew {
                    slot: mc1_codecs::ChannelSlotIndex(0),
                    name: "Public".to_owned(),
                    secret: meshcore::Secret::new([0x77; 16]),
                }],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap()[0]
        .id
        .0;

    let cjk_id = seed_uuid(710);
    let emoji_id = seed_uuid(711);
    store
        .save_message(&make_msg(
            cjk_id,
            rid,
            Some(cid),
            None,
            "你好",
            1_700_000_001,
            seed_date(1),
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();
    store
        .save_message(&make_msg(
            emoji_id,
            rid,
            Some(cid),
            None,
            "👍",
            1_700_000_002,
            seed_date(2),
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();
    for i in 0u32..100 {
        store
            .save_message(&make_msg(
                seed_uuid(720 + i),
                rid,
                Some(cid),
                None,
                &format!("noise entry {i}"),
                1_700_000_100 + i,
                seed_date(100 + i64::from(i)),
                MESSAGE_DIRECTION_INCOMING,
                MessageStatus::Received,
            ))
            .unwrap();
    }

    let cancel = AtomicBool::new(false);
    let cjk_dm = store
        .search_direct_messages(rid, cid, "你好", false, 10, &cancel)
        .unwrap();
    assert_eq!(
        cjk_dm.iter().map(|h| h.id).collect::<Vec<_>>(),
        vec![cjk_id]
    );
    let emoji_dm = store
        .search_direct_messages(rid, cid, "👍", false, 10, &cancel)
        .unwrap();
    assert_eq!(
        emoji_dm.iter().map(|h| h.id).collect::<Vec<_>>(),
        vec![emoji_id]
    );
    let cjk_global = store
        .search_global_messages(rid, "你好", true, true, true, false, 10, &cancel)
        .unwrap();
    assert_eq!(
        cjk_global.iter().map(|h| h.id).collect::<Vec<_>>(),
        vec![cjk_id]
    );

    let dm_sender_noise = seed_uuid(900);
    let mut dm_noise = make_msg(
        dm_sender_noise,
        rid,
        Some(cid),
        None,
        "unrelated body",
        1_700_001_000,
        seed_date(1000),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    dm_noise.sender_node_name = Some("BeaconBot".to_owned());
    store.save_message(&dm_noise).unwrap();

    let ch_sender_hit = seed_uuid(901);
    let mut ch_hit = make_msg(
        ch_sender_hit,
        rid,
        None,
        Some(ch0),
        "channel update",
        1_700_000_999,
        seed_date(999),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    ch_hit.sender_node_name = Some("BeaconBot".to_owned());
    store.save_message(&ch_hit).unwrap();

    let sender_hits = store
        .search_global_messages(rid, "BeaconBot", true, true, false, false, 1, &cancel)
        .unwrap();
    assert_eq!(
        sender_hits.iter().map(|h| h.id).collect::<Vec<_>>(),
        vec![ch_sender_hit]
    );
}

#[test]
fn delivered_guard_atomic_channel_dedup_orphan_dup_delete_and_sort_date_recompute() {
    use mc1_store::store::messages::ChannelMessageSaveOutcome;

    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(950);
    seed_radio(&store, 951, rid, 0x91);
    let alice_pk = seed_pubkey(0x92, 0);
    let (cid, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(alice_pk, "Alice", ContactType::Chat, 0, 100),
        )
        .unwrap();

    let dm_out_id = seed_uuid(952);
    store
        .save_message(&make_msg(
            dm_out_id,
            rid,
            Some(cid),
            None,
            "delivered-dm",
            1_700_000_010,
            seed_date(10),
            MESSAGE_DIRECTION_OUTGOING,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered),
        ))
        .unwrap();
    assert!(
        !store
            .commit_outgoing_direct_message_timestamp(dm_out_id, 1_700_000_099)
            .unwrap()
    );
    let unchanged = store.fetch_message(dm_out_id).unwrap().unwrap();
    assert_eq!(
        (unchanged.status, unchanged.timestamp),
        (
            MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered),
            1_700_000_010
        )
    );

    let dm_sent_id = seed_uuid(953);
    store
        .save_message(&make_msg(
            dm_sent_id,
            rid,
            Some(cid),
            None,
            "sent-dm",
            1_700_000_020,
            seed_date(20),
            MESSAGE_DIRECTION_OUTGOING,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Sent),
        ))
        .unwrap();
    assert!(
        store
            .commit_outgoing_direct_message_timestamp(dm_sent_id, 1_700_000_025)
            .unwrap()
    );
    assert_eq!(
        store.fetch_message(dm_sent_id).unwrap().unwrap().timestamp,
        1_700_000_025
    );

    let ch0_950 = store
        .apply_channel_batch_sync_plan(
            rid,
            &ChannelBatchSyncPlan {
                upserts: vec![ChannelSlotUpsert::InsertNew {
                    slot: mc1_codecs::ChannelSlotIndex(0),
                    name: "Public".to_owned(),
                    secret: meshcore::Secret::new([0x95; 16]),
                }],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap()[0]
        .id
        .0;

    let ch_first_id = seed_uuid(954);
    let mut ch_msg = make_msg(
        ch_first_id,
        rid,
        None,
        Some(ch0_950),
        "hello channel",
        1_700_000_030,
        seed_date(30),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    ch_msg.deduplication_key = Some("ch-atomic-dk".to_owned());
    assert_eq!(
        store.save_received_channel_message(&ch_msg).unwrap(),
        ChannelMessageSaveOutcome::Saved
    );
    ch_msg.id = seed_uuid(955);
    assert_eq!(
        store.save_received_channel_message(&ch_msg).unwrap(),
        ChannelMessageSaveOutcome::Duplicate(ch_first_id)
    );

    let existing_dk = direct_message_dedup_key(
        &alice_pk[..6].try_into().unwrap(),
        1_700_000_500,
        0,
        "dup-orphan",
    );
    let mut owned = make_msg(
        seed_uuid(956),
        rid,
        Some(cid),
        None,
        "dup-orphan",
        1_700_000_500,
        seed_date(500),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    owned.deduplication_key = Some(existing_dk);
    store.save_message(&owned).unwrap();
    let mut orphan_dup = make_msg(
        seed_uuid(957),
        rid,
        None,
        None,
        "dup-orphan",
        1_700_000_500,
        seed_date(501),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    orphan_dup.sender_timestamp = Some(1_700_000_500);
    orphan_dup.sender_key_prefix = Some(alice_pk[..6].to_vec());
    store.save_message(&orphan_dup).unwrap();
    let adopted = store
        .adopt_orphaned_direct_messages(rid, &[(cid, alice_pk.to_vec())])
        .unwrap();
    assert!(adopted.is_empty());
    assert!(store.fetch_message(seed_uuid(957)).unwrap().is_none());

    let contact_dto = store
        .fetch_contact_without_avatar_by_id(cid)
        .unwrap()
        .unwrap();
    let newer_dm = make_msg(
        seed_uuid(958),
        rid,
        Some(cid),
        None,
        "newer",
        1_700_000_800,
        seed_date(800),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    let older_dm = make_msg(
        seed_uuid(959),
        rid,
        Some(cid),
        None,
        "older",
        1_700_000_600,
        seed_date(600),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    use mc1_store::store::messages::DirectMessageAdmission;

    let (newer_adm, newer_blocked) = store
        .admit_direct_message_with_rules(&newer_dm, 0, Some(&contact_dto), None, false)
        .unwrap();
    assert!(!newer_blocked);
    let after_newer = match newer_adm {
        DirectMessageAdmission::Saved(Some(c)) => *c,
        other => panic!("expected Saved(Some(contact)), got {other:?}"),
    };
    assert_eq!(after_newer.last_message_date, Some(seed_date(800)));
    assert_eq!(after_newer.unread_count, contact_dto.unread_count + 1);

    let (older_adm, older_blocked) = store
        .admit_direct_message_with_rules(&older_dm, 0, Some(&after_newer), None, true)
        .unwrap();
    assert!(!older_blocked);
    let after_older = match older_adm {
        DirectMessageAdmission::Saved(Some(c)) => *c,
        other => panic!("expected Saved(Some(contact)), got {other:?}"),
    };
    assert_eq!(after_older.last_message_date, Some(seed_date(800)));
    assert_eq!(after_older.unread_count, after_newer.unread_count);
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_id(cid)
            .unwrap()
            .unwrap()
            .last_message_date,
        Some(seed_date(800))
    );

    let m_vis = seed_uuid(960);
    let mut vis = make_msg(
        m_vis,
        rid,
        Some(cid),
        None,
        "visible",
        1_700_000_900,
        seed_date(900),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    vis.sort_date = seed_date(950);
    store.save_message(&vis).unwrap();
    let m_top = seed_uuid(961);
    let mut top = make_msg(
        m_top,
        rid,
        Some(cid),
        None,
        "to-delete",
        1_700_000_999,
        seed_date(999),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    top.sort_date = seed_date(999);
    store.save_message(&top).unwrap();
    let m_rx = seed_uuid(962);
    let mut hidden_rx = make_msg(
        m_rx,
        rid,
        Some(cid),
        None,
        "👍",
        1_700_001_200,
        seed_date(1200),
        MESSAGE_DIRECTION_OUTGOING,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered),
    );
    hidden_rx.sort_date = seed_date(1200);
    hidden_rx.reaction_target_message_id = Some(m_vis);
    store.save_message(&hidden_rx).unwrap();

    let (deleted, _, _) = store.delete_message_with_parent_recompute(m_top).unwrap();
    assert_eq!(deleted.len(), 1);
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_id(cid)
            .unwrap()
            .unwrap()
            .last_message_date,
        Some(seed_date(950))
    );
}

#[test]
fn mixed_short_and_trigram_search_finds_older_matches_past_scan_limit() {
    use mc1_codecs::ChannelSlotIndex;
    use mc1_store::backup::dto::RoomMessageDto;
    use mc1_store::channel_slots::{ChannelBatchSyncPlan, ChannelSlotUpsert};
    use mc1_store::store::rooms::{REMOTE_NODE_ROLE_ROOM_SERVER, RoomSessionPresentation};
    use std::collections::BTreeSet;
    use std::sync::atomic::AtomicBool;

    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(970);
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(0x97, 0).to_vec(),
            "SearchNode",
            mc1_store::backup::dto::PairingState::Paired,
            vec![],
            vec![],
        ))
        .unwrap();
    let (cid, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(seed_pubkey(0x98, 0), "Peer", ContactType::Chat, 0, 100),
        )
        .unwrap();
    let ops_ch_id = store
        .apply_channel_batch_sync_plan(
            rid,
            &ChannelBatchSyncPlan {
                upserts: vec![ChannelSlotUpsert::InsertNew {
                    slot: ChannelSlotIndex(1),
                    name: "#ops".into(),
                    secret: meshcore::Secret::new([0x42; 16]),
                }],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap()[0]
        .id
        .0;
    let room = store
        .reuse_or_create_remote_node_session(&RoomSessionPresentation {
            radio_id: rid,
            public_key: seed_pubkey(0x99, 0).to_vec(),
            name: "Room".into(),
            role: REMOTE_NODE_ROLE_ROOM_SERVER,
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();

    let dm_old_id = seed_uuid(980);
    let ch_old_id = seed_uuid(981);
    let rm_old_id = seed_uuid(982);
    store
        .save_message(&make_msg(
            dm_old_id,
            rid,
            Some(cid),
            None,
            "hi beacon dm",
            1_000,
            1_000.0,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();
    store
        .save_message(&make_msg(
            ch_old_id,
            rid,
            None,
            Some(ops_ch_id),
            "hi beacon ch",
            1_000,
            1_000.0,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();
    assert!(
        store
            .insert_received_room_post_with_rules(
                &RoomMessageDto {
                    admitted_seq: 0,
                    id: rm_old_id,
                    session_id: room.id,
                    author_key_prefix: vec![1, 2, 3, 4],
                    author_name: Some("Alice".into()),
                    text: "hi beacon room".into(),
                    timestamp: 1_000,
                    created_at: 1_000.0,
                    is_from_self: false,
                    deduplication_key: "rm-old".into(),
                    status: RoomMessageStatus::Received,
                    ack_code: None,
                    round_trip_time: None,
                    retry_attempt: 0,
                    max_retry_attempts: 4,
                    failure_seen: false,
                    has_inline_media: false,
                },
                rid,
                false,
                None,
            )
            .unwrap()
            .saved
            .is_some()
    );

    store
        .with_write_tx(|tx| {
            let mut m_stmt = tx.prepare(
                "INSERT INTO messages (admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp, created_at, sort_date, direction_raw_value, status, text_type_raw_value, path_length, heard_repeats, send_count, retry_attempt, max_retry_attempts, contains_self_mention, mention_seen, failure_seen, timestamp_corrected, region_scope_matches_json, transport_raw_value)
                 VALUES (?8, ?1, ?2, ?3, ?4, ?5, ?6, ?7, ?7, 0, 'received', 0, 0, 0, 1, 0, 4, 0, 0, 0, 0, '[]', 0);",
            )?;
            let mut r_stmt = tx.prepare(
                "INSERT INTO room_messages (admitted_seq, id, session_id, author_key_prefix, author_name, text, timestamp, created_at, is_from_self, deduplication_key, status, retry_attempt, max_retry_attempts, failure_seen)
                 VALUES (?6, ?1, ?2, X'01020304', 'Bob', 'only beacon distractor', ?3, ?4, 0, ?5, 'received', 0, 4, 0);",
            )?;
            for i in 0..2_050u32 {
                let ts = 2_000 + i;
                let dt = f64::from(ts);
                let dm_id = seed_uuid(10_000 + i);
                let ch_id = seed_uuid(20_000 + i);
                let rm_id = seed_uuid(30_000 + i);
                let base_seq = 100 + i64::from(i) * 3;
                m_stmt.execute(rusqlite::params![
                    &dm_id[..],
                    &rid[..],
                    Some(&cid[..]),
                    Option::<&[u8]>::None,
                    "only beacon distractor",
                    ts,
                    dt,
                    base_seq,
                ])?;
                m_stmt.execute(rusqlite::params![
                    &ch_id[..],
                    &rid[..],
                    Option::<&[u8]>::None,
                    Some(&ops_ch_id[..]),
                    "only beacon distractor",
                    ts,
                    dt,
                    base_seq + 1,
                ])?;
                r_stmt.execute(rusqlite::params![
                    &rm_id[..],
                    &room.id[..],
                    ts,
                    dt,
                    format!("rm-d-{i}"),
                    base_seq + 2,
                ])?;
            }
            Ok(())
        })
        .unwrap();

    let cancel = AtomicBool::new(false);
    let beacon_only = store
        .search_direct_messages(rid, cid, "beacon", false, 10, &cancel)
        .unwrap();
    assert_eq!(beacon_only.len(), 10);
    assert!(beacon_only.iter().all(|h| h.id != dm_old_id));

    let dm_hits = store
        .search_direct_messages(rid, cid, "hi beacon", false, 10, &cancel)
        .unwrap();
    assert_eq!(dm_hits.len(), 1);
    assert_eq!(dm_hits[0].id, dm_old_id);
    assert_eq!(dm_hits[0].text, "hi beacon dm");

    let ch_hits = store
        .search_channel_messages(rid, ops_ch_id, "hi beacon", false, 10, &cancel)
        .unwrap();
    assert_eq!(ch_hits.len(), 1);
    assert_eq!(ch_hits[0].id, ch_old_id);
    assert_eq!(ch_hits[0].text, "hi beacon ch");

    let rm_hits = store
        .search_room_messages(rid, room.id, "hi beacon", false, 10, &cancel)
        .unwrap();
    assert_eq!(rm_hits.len(), 1);
    assert_eq!(rm_hits[0].id, rm_old_id);
    assert_eq!(rm_hits[0].text, "hi beacon room");

    let global_hits = store
        .search_global_messages(rid, "hi beacon", true, true, true, false, 10, &cancel)
        .unwrap();
    let global_ids: BTreeSet<_> = global_hits.iter().map(|h| h.id).collect();
    assert_eq!(
        global_ids,
        BTreeSet::from([dm_old_id, ch_old_id, rm_old_id])
    );
}

#[test]
fn dm_blocked_by_text_rule_stays_suppressed_on_replay_after_rule_removed() {
    use mc1_store::store::messages::DirectMessageAdmission;
    use mc1_store::store::{
        TextRule, TextRuleLookIn, TextRuleMatchKind, TextRulesKey, TextRulesKind,
        TextRulesPreference, TextRulesSelection,
    };
    use std::collections::BTreeMap;

    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(1200);
    seed_radio(&store, 1201, rid, 0x71);
    let sender_pk = seed_pubkey(0x72, 0);
    let (cid, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(sender_pk, "Alice", ContactType::Chat, 0, 100),
        )
        .unwrap();
    let contact = store
        .fetch_contact_without_avatar_by_id(cid)
        .unwrap()
        .unwrap();

    let mut selections = BTreeMap::new();
    selections.insert(
        TextRulesKind::DirectMessage,
        TextRulesSelection::Fixed(BTreeSet::from([TextRulesKey {
            radio_id: rid,
            conversation_id: cid,
        }])),
    );
    let pref = TextRulesPreference::new(
        selections,
        vec![TextRule {
            id: seed_uuid(1202),
            phrase: "spam".into(),
            look_in: TextRuleLookIn::Message,
            match_kind: TextRuleMatchKind::Contains,
        }],
    );

    let mut incoming = make_msg(
        seed_uuid(1203),
        rid,
        Some(cid),
        None,
        "buy spam now",
        1_700_005_000,
        seed_date(5_000),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    incoming.sender_timestamp = Some(1_700_005_000);
    incoming.sender_key_prefix = Some(sender_pk[..6].to_vec());

    let (first_admission, first_recorded) = store
        .admit_direct_message_with_rules(&incoming, 0, Some(&contact), Some(&pref), false)
        .unwrap();
    assert!(matches!(first_admission, DirectMessageAdmission::Discarded));
    assert!(
        first_recorded,
        "positive witness: first blocked DM must record a recently_blocked_messages row"
    );

    let blocked = store.recently_blocked_messages().unwrap();
    assert_eq!(blocked.len(), 1);
    assert_eq!(blocked[0].conversation_id, None);
    assert_eq!(blocked[0].contact_id, Some(cid));

    let mut replay = incoming.clone();
    replay.id = seed_uuid(1204);
    let (replay_admission, replay_recorded) = store
        .admit_direct_message_with_rules(&replay, 0, Some(&contact), None, false)
        .unwrap();
    assert!(matches!(
        replay_admission,
        DirectMessageAdmission::Discarded
    ));
    assert!(!replay_recorded);
    assert!(
        store
            .fetch_dm_message_window(rid, cid, None, 10)
            .unwrap()
            .messages
            .is_empty()
    );
}

#[test]
fn admitted_seq_monotonicity_watermarks_and_unread_reminders_across_dm_channel_and_room() {
    use mc1_store::backup::dto::{NOTIFICATION_LEVEL_MENTIONS_ONLY, RoomMessageDto};
    use mc1_store::store::UnreadCounts;
    use mc1_store::store::messages::DirectMessageAdmission;
    use mc1_store::store::rooms::RoomSessionPresentation;

    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(1300);
    seed_radio(&store, 1301, rid, 0xA1);
    let alice_pk = seed_pubkey(0xA2, 0);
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
                    name: "Public".to_owned(),
                    secret: meshcore::Secret::new([0xA3; 16]),
                }],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap()[0]
        .id
        .0;
    let room = store
        .reuse_or_create_remote_node_session(&RoomSessionPresentation {
            radio_id: rid,
            public_key: seed_pubkey(0xA4, 0).to_vec(),
            name: "OpsRoom".to_owned(),
            role: REMOTE_NODE_ROLE_ROOM_SERVER,
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();

    let contact = store
        .fetch_contact_without_avatar_by_id(cid)
        .unwrap()
        .unwrap();
    let m1_id = seed_uuid(1310);
    let mut m1 = make_msg(
        m1_id,
        rid,
        Some(cid),
        None,
        "dm-1",
        1_700_010_001,
        seed_date(100),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    m1.sender_key_prefix = Some(alice_pk[..6].to_vec());
    m1.sender_timestamp = Some(1_700_010_001);
    let (adm1, _) = store
        .admit_direct_message_with_rules(&m1, 0, Some(&contact), None, false)
        .unwrap();
    assert!(matches!(adm1, DirectMessageAdmission::Saved(Some(_))));
    let seq1 = store.fetch_message(m1_id).unwrap().unwrap().admitted_seq;
    assert!(seq1 > 0);

    store.clear_contact_unread(cid).unwrap();
    let after_read = store
        .fetch_contact_without_avatar_by_id(cid)
        .unwrap()
        .unwrap();
    assert_eq!(after_read.last_read_watermark, Some(seq1));
    assert_eq!(after_read.unread_count, 0);
    assert!(!after_read.has_unread_reminder);
    assert!(store.newest_unread_incoming_message(cid).unwrap().is_none());

    store.delete_message_with_parent_recompute(m1_id).unwrap();
    store.clear_contact_unread(cid).unwrap();
    let after_delete = store
        .fetch_contact_without_avatar_by_id(cid)
        .unwrap()
        .unwrap();
    assert_eq!(
        after_delete.last_read_watermark,
        Some(seq1),
        "watermark must not regress when message at watermark is deleted"
    );

    let m2_id = seed_uuid(1311);
    let mut m2 = make_msg(
        m2_id,
        rid,
        Some(cid),
        None,
        "dm-2-after-delete",
        1_700_010_002,
        seed_date(101),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    m2.sender_key_prefix = Some(alice_pk[..6].to_vec());
    m2.sender_timestamp = Some(1_700_010_002);
    store
        .admit_direct_message_with_rules(&m2, 0, Some(&after_delete), None, false)
        .unwrap();
    let seq2 = store.fetch_message(m2_id).unwrap().unwrap().admitted_seq;
    assert!(seq2 > seq1);
    assert_eq!(
        store
            .newest_unread_incoming_message(cid)
            .unwrap()
            .map(|m| m.id),
        Some(m2_id)
    );
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_id(cid)
            .unwrap()
            .unwrap()
            .unread_count,
        1
    );

    store.set_contact_read_state(cid, true).unwrap();
    store.set_contact_read_state(cid, false).unwrap();
    let dm_rem = store
        .fetch_contact_without_avatar_by_id(cid)
        .unwrap()
        .unwrap();
    assert_eq!(dm_rem.unread_count, 0);
    assert_eq!(dm_rem.last_read_watermark, Some(seq2));
    assert!(dm_rem.has_unread_reminder);

    let ch_m1_id = seed_uuid(1320);
    store
        .save_message(&make_msg(
            ch_m1_id,
            rid,
            None,
            Some(ch_id),
            "ch-1",
            1_700_010_010,
            seed_date(110),
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();
    let ch_seq1 = store.fetch_message(ch_m1_id).unwrap().unwrap().admitted_seq;
    assert!(ch_seq1 > seq2);
    store.increment_channel_unread_count(ch_id).unwrap();
    store.clear_channel_unread(ch_id).unwrap();
    let ch_read = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert_eq!(ch_read.last_read_watermark, Some(ch_seq1));
    assert_eq!(ch_read.unread_count, 0);
    assert!(!ch_read.has_unread_reminder);

    store.set_channel_read_state(ch_id, false).unwrap();
    let ch_rem = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert_eq!(ch_rem.unread_count, 0);
    assert_eq!(ch_rem.last_read_watermark, Some(ch_seq1));
    assert!(ch_rem.has_unread_reminder);

    let rm1_id = seed_uuid(1330);
    let rm1_adm = store
        .insert_received_room_post_with_rules(
            &RoomMessageDto {
                ack_code: None,
                admitted_seq: 0,
                author_key_prefix: vec![0x11, 0x22, 0x33, 0x44],
                author_name: None,
                created_at: seed_date(120),
                deduplication_key: "rm-1".to_owned(),
                failure_seen: false,
                has_inline_media: false,
                id: rm1_id,
                is_from_self: false,
                max_retry_attempts: 0,
                retry_attempt: 0,
                round_trip_time: None,
                session_id: room.id,
                status: RoomMessageStatus::Received,
                text: "room-1".to_owned(),
                timestamp: 1_700_010_020,
            },
            rid,
            true,
            None,
        )
        .unwrap();
    let rm_seq1 = rm1_adm.saved.unwrap().admitted_seq;
    assert!(rm_seq1 > ch_seq1);
    store.reset_room_unread_count(room.id).unwrap();
    let rm_read = store
        .fetch_remote_node_session_by_id(room.id)
        .unwrap()
        .unwrap();
    assert_eq!(rm_read.last_read_watermark, Some(rm_seq1));
    assert_eq!(rm_read.unread_count, 0);
    assert!(!rm_read.has_unread_reminder);

    store.set_room_read_state(room.id, false).unwrap();
    let rm_rem = store
        .fetch_remote_node_session_by_id(room.id)
        .unwrap()
        .unwrap();
    assert_eq!(rm_rem.unread_count, 0);
    assert_eq!(rm_rem.last_read_watermark, Some(rm_seq1));
    assert!(rm_rem.has_unread_reminder);

    assert_eq!(
        store.get_total_unread_counts(rid).unwrap(),
        UnreadCounts {
            contacts: 1,
            channels: 1,
            rooms: 1,
        }
    );

    store
        .set_channel_notification_level(ch_id, NOTIFICATION_LEVEL_MENTIONS_ONLY)
        .unwrap();
    assert_eq!(
        store.get_total_unread_counts(rid).unwrap(),
        UnreadCounts {
            contacts: 1,
            channels: 0,
            rooms: 1,
        }
    );

    store.clear_direct_conversation(cid).unwrap();
    store.clear_channel_conversation(rid, ch_id).unwrap();
    store.clear_room_conversation(room.id).unwrap();

    let dm_cleared = store
        .fetch_contact_without_avatar_by_id(cid)
        .unwrap()
        .unwrap();
    assert_eq!(
        (
            dm_cleared.unread_count,
            dm_cleared.unread_mention_count,
            dm_cleared.last_read_watermark,
            dm_cleared.has_unread_reminder,
        ),
        (0, 0, None, false)
    );
    let ch_cleared = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert_eq!(
        (
            ch_cleared.unread_count,
            ch_cleared.unread_mention_count,
            ch_cleared.last_read_watermark,
            ch_cleared.has_unread_reminder,
        ),
        (0, 0, None, false)
    );
    let rm_cleared = store
        .fetch_remote_node_session_by_id(room.id)
        .unwrap()
        .unwrap();
    assert_eq!(
        (
            rm_cleared.unread_count,
            rm_cleared.last_read_watermark,
            rm_cleared.has_unread_reminder,
        ),
        (0, None, false)
    );
    assert_eq!(
        store.get_total_unread_counts(rid).unwrap(),
        UnreadCounts::default()
    );

    let m3_id = seed_uuid(1340);
    let mut m3 = make_msg(
        m3_id,
        rid,
        Some(cid),
        None,
        "dm-after-clear",
        1_700_010_030,
        seed_date(130),
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    m3.sender_key_prefix = Some(alice_pk[..6].to_vec());
    m3.sender_timestamp = Some(1_700_010_030);
    store
        .admit_direct_message_with_rules(&m3, 0, Some(&dm_cleared), None, false)
        .unwrap();
    let seq3 = store.fetch_message(m3_id).unwrap().unwrap().admitted_seq;
    assert!(
        seq3 > rm_seq1,
        "admitted_seq must stay monotonic across conversation clears"
    );
    assert_eq!(
        store
            .newest_unread_incoming_message(cid)
            .unwrap()
            .map(|m| m.id),
        Some(m3_id)
    );

    let ch_m2_id = seed_uuid(1341);
    store
        .save_message(&make_msg(
            ch_m2_id,
            rid,
            None,
            Some(ch_id),
            "ch-after-clear",
            1_700_010_031,
            seed_date(131),
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();
    store.increment_channel_unread_count(ch_id).unwrap();
    let ch_seq2 = store.fetch_message(ch_m2_id).unwrap().unwrap().admitted_seq;
    assert!(ch_seq2 > seq3);
    assert_eq!(
        store
            .fetch_channel_by_id(ch_id)
            .unwrap()
            .unwrap()
            .unread_count,
        1
    );

    store.clear_channel_unread(ch_id).unwrap();
    assert_eq!(
        store
            .fetch_channel_by_id(ch_id)
            .unwrap()
            .unwrap()
            .last_read_watermark,
        Some(ch_seq2)
    );
    store
        .delete_message_with_parent_recompute(ch_m2_id)
        .unwrap();
    store.clear_channel_unread(ch_id).unwrap();
    assert_eq!(
        store
            .fetch_channel_by_id(ch_id)
            .unwrap()
            .unwrap()
            .last_read_watermark,
        Some(ch_seq2),
        "channel watermark must not regress when message at watermark is deleted"
    );
    let ch_m3_id = seed_uuid(1342);
    store
        .save_message(&make_msg(
            ch_m3_id,
            rid,
            None,
            Some(ch_id),
            "ch-after-delete-at-wm",
            1_700_010_032,
            seed_date(132),
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();
    store.increment_channel_unread_count(ch_id).unwrap();
    let ch_seq3 = store.fetch_message(ch_m3_id).unwrap().unwrap().admitted_seq;
    assert!(ch_seq3 > ch_seq2);
    assert_eq!(
        store
            .fetch_channel_by_id(ch_id)
            .unwrap()
            .unwrap()
            .unread_count,
        1
    );

    let rm2_id = seed_uuid(1343);
    let rm2_adm = store
        .insert_received_room_post_with_rules(
            &RoomMessageDto {
                ack_code: None,
                admitted_seq: 0,
                author_key_prefix: vec![0x11, 0x22, 0x33, 0x44],
                author_name: None,
                created_at: seed_date(133),
                deduplication_key: "rm-after-clear".to_owned(),
                failure_seen: false,
                has_inline_media: false,
                id: rm2_id,
                is_from_self: false,
                max_retry_attempts: 0,
                retry_attempt: 0,
                round_trip_time: None,
                session_id: room.id,
                status: RoomMessageStatus::Received,
                text: "room-after-clear".to_owned(),
                timestamp: 1_700_010_033,
            },
            rid,
            true,
            None,
        )
        .unwrap();
    let rm_seq2 = rm2_adm.saved.unwrap().admitted_seq;
    assert!(rm_seq2 > ch_seq3);
    let rm_after_clear = store
        .fetch_remote_node_session_by_id(room.id)
        .unwrap()
        .unwrap();
    assert_eq!(rm_after_clear.unread_count, 1);
    assert_eq!(rm_after_clear.last_read_watermark, None);
}
