use crate::common::persistence_seeds::{
    make_contact_frame, make_device, make_msg, open_temp_store, seed_date, seed_pubkey, seed_uuid,
};
use mc1_codecs::direct_message_dedup_key;
use mc1_codecs::media::{MessageTransport, decode_base91, encode_base91};
use mc1_codecs::reactions::{
    channel_reaction_target_for_transport, generate_message_hash, parse_channel_reaction,
};
use mc1_store::backup::dto::{
    BlockedChannelSenderDto, DmDeliveryStatus, MessageStatus, NeighborSnapshotEntryDto,
    ReactionDto, ReactionStatus, RoomMessageStatus, TelemetrySnapshotEntryDto,
};
use mc1_store::channel_slots::{ChannelBatchSyncPlan, ChannelSlotUpsert};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::store::contacts::ContactLocalFieldsPatch;
use mc1_store::store::diagnostics::SNAPSHOT_RETENTION_MS;
use mc1_store::store::messages::{
    ChannelMessageSaveOutcome, MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING,
};
use mc1_store::store::{ContactNicknameUpdate, OutgoingReactionInput};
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
        created_at_ms: seed_date(400),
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
                &format!("MECP/0/W01 alert-{i}"),
                1_700_001_000 + i,
                seed_date(200 + i64::from(i)),
                MESSAGE_DIRECTION_INCOMING,
                MessageStatus::Received,
            ))
            .unwrap();
    }

    let cancel = AtomicBool::new(false);
    let dm_target =
        mc1_store::store::message_search::SearchConversationTarget::Direct { contact_id: cid };
    let q = |raw: &str| mc1_store::store::message_search::MessageSearchFilter {
        raw_query: raw.to_owned(),
        ..Default::default()
    };

    let short_page = store
        .search_conversation_page(rid, dm_target, &q("ok"), None, 5, &cancel)
        .unwrap();
    assert_eq!(short_page.hits.len(), 5);
    assert!(short_page.has_more);
    assert!(
        short_page
            .hits
            .iter()
            .all(|h| h.text.starts_with("ok beacon"))
    );

    let mecp_page = store
        .search_conversation_page(rid, dm_target, &q("storm"), None, 5, &cancel)
        .unwrap();
    assert_eq!(mecp_page.hits.len(), 5);
    assert!(mecp_page.has_more);
    assert!(
        mecp_page
            .hits
            .iter()
            .all(|h| h.text.starts_with("MECP/0/W01"))
    );

    let fts_page = store
        .search_conversation_page(rid, dm_target, &q("beacon"), None, 7, &cancel)
        .unwrap();
    assert_eq!(fts_page.hits.len(), 7);
    assert!(fts_page.has_more);
    assert!(
        fts_page
            .hits
            .iter()
            .all(|h| h.text.starts_with("ok beacon"))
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
        .search_conversation_page(rid, dm_target, &q("weather"), None, 200, &cancel)
        .unwrap()
        .hits;
    assert_eq!(weather_dm.len(), 5);
    assert_eq!(
        weather_dm
            .iter()
            .filter(|h| h.text.starts_with("ancient weather dispatch"))
            .count(),
        5
    );
    let weather_global = store
        .search_global_messages_page(Some(rid), &q("weather"), None, 200, &cancel)
        .unwrap()
        .hits;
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
    let (cid, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(seed_pubkey(0x41, 0), "Peer", ContactType::Chat, 0, 100),
        )
        .unwrap();
    let (other_cid, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(seed_pubkey(0x42, 0), "OtherPeer", ContactType::Chat, 0, 100),
        )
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

    let mk_rx = |n: u32, r_id, c_id, sender: &str, emoji: &str, at_ms: i64| ReactionDto {
        id: seed_uuid(10_000 + n),
        message_id: msg_id,
        emoji: emoji.to_owned(),
        sender_name: sender.to_owned(),
        message_hash: "h1".to_owned(),
        raw_text: emoji.to_owned(),
        received_at_ms: at_ms,
        contact_id: c_id,
        radio_id: r_id,
        status: ReactionStatus::Incoming,
        failure_seen: false,
        updated_at_ms: 0,
    };

    assert!(
        store
            .admit_reaction(&mk_rx(1, other_rid, Some(cid), "S1", "👍", 1_000))
            .unwrap()
            .is_none()
    );
    assert!(
        store
            .admit_reaction(&mk_rx(2, rid, Some(other_cid), "S1", "👍", 1_000))
            .unwrap()
            .is_none()
    );
    assert!(
        store
            .admit_reaction(&mk_rx(3, rid, None, "S1", "👍", 1_000))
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
                (10 + i64::from(i)) * 1_000,
            ))
            .unwrap()
            .unwrap();
        assert!(adm.inserted);
    }
    let msg = store.fetch_message(msg_id).unwrap().unwrap();
    assert_eq!(msg.reaction_summary.as_deref(), Some("👍:115"));

    let dup = store
        .admit_reaction(&mk_rx(999, rid, Some(cid), "User0", "👍", 999_000))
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
    let now_ms: i64 = 1_800_000_000_000;
    let p_expired = vec![0x01; 6];
    let p_valid = vec![0x02; 6];
    let p_recent = vec![0x03; 6];
    let p_future = vec![0x04; 6];

    let mk_nb = |prefix: &Vec<u8>| NeighborSnapshotEntryDto {
        public_key_prefix: prefix.clone(),
        seconds_ago: 10,
        snr: 5.0,
    };

    for (ts_ms, nbs) in [
        (
            now_ms - SNAPSHOT_RETENTION_MS - 100_000,
            vec![mk_nb(&p_expired)],
        ),
        (now_ms - 3_600_000, vec![mk_nb(&p_valid)]),
        (now_ms - 60_000, vec![mk_nb(&p_recent)]),
        (now_ms + 3_600_000, vec![mk_nb(&p_future)]),
    ] {
        store
            .record_node_status_snapshot(&pk, None, None, Some(&nbs), None, ts_ms)
            .unwrap();
    }

    let (prev, seen) = store.fetch_neighbor_baseline(&pk, now_ms).unwrap();
    assert_eq!(prev.unwrap().timestamp_ms, now_ms - 3_600_000);
    assert_eq!(seen, BTreeSet::from([p_valid]));

    let volt = vec![TelemetrySnapshotEntryDto {
        channel: 1,
        is_mcu_temperature: false,
        sensor_type: mc1_store::backup::dto::LppSensorType::Voltage,
        value: 3.92,
    }];
    let temp = vec![TelemetrySnapshotEntryDto {
        channel: 1,
        is_mcu_temperature: false,
        sensor_type: mc1_store::backup::dto::LppSensorType::Temperature,
        value: 22.5,
    }];
    let good_id = store
        .record_node_status_snapshot(&pk, None, Some(&volt), None, None, now_ms - 1_200_000)
        .unwrap()[0];
    store
        .record_node_status_snapshot(&pk, None, Some(&temp), None, None, now_ms - 30_000)
        .unwrap();
    seed_radio(&store, 501, rid, 0x55);
    let self_snap_id = store
        .record_self_telemetry_snapshot(rid, &pk, Some(&volt), None, now_ms - 10_000)
        .unwrap();
    assert!(self_snap_id.is_some());
    store
        .with_write_tx(|tx| {
            let changed = tx.execute(
                "UPDATE local_node_status_snapshots SET neighbor_snapshots_json = '{not-json' WHERE timestamp_ms = ?1 AND self_radio_id IS NULL;",
                [now_ms - 30_000],
            )?;
            assert_eq!(changed, 1);
            Ok(())
        })
        .unwrap();

    let found = store
        .fetch_latest_telemetry_battery_snapshots(std::slice::from_ref(&pk))
        .unwrap();
    assert_eq!(found.get(&pk).map(|s| s.id), Some(good_id));
    assert_eq!(found[&pk].battery_millivolts, Some(3_920));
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
    assert_eq!(alice.last_message_date_ms, Some(seed_date(500)));

    let sess = store
        .reuse_or_create_room_membership(&mc1_store::store::rooms::RoomMembershipPresentation {
            radio_id: rid,
            public_key: seed_pubkey(0x63, 0).to_vec(),
            name: "OpsRoom".to_owned(),
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    let room_membership_id = sess.id;
    store
        .update_room_sync_cursor(room_membership_id, 1_700_000_999)
        .unwrap();
    let loaded = store
        .fetch_room_membership_by_id(room_membership_id)
        .unwrap()
        .unwrap();
    assert_eq!(loaded.last_sync_timestamp, 1_700_000_999);
    assert_eq!(loaded.last_message_date_ms, None);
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
    let dm_target =
        mc1_store::store::message_search::SearchConversationTarget::Direct { contact_id: cid };
    let q = |raw: &str| mc1_store::store::message_search::MessageSearchFilter {
        raw_query: raw.to_owned(),
        ..Default::default()
    };
    let cjk_dm = store
        .search_conversation_page(rid, dm_target, &q("你好"), None, 10, &cancel)
        .unwrap()
        .hits;
    assert_eq!(
        cjk_dm.iter().map(|h| h.id).collect::<Vec<_>>(),
        vec![cjk_id]
    );
    let emoji_dm = store
        .search_conversation_page(rid, dm_target, &q("👍"), None, 10, &cancel)
        .unwrap()
        .hits;
    assert_eq!(
        emoji_dm.iter().map(|h| h.id).collect::<Vec<_>>(),
        vec![emoji_id]
    );
    let cjk_global = store
        .search_global_messages_page(Some(rid), &q("你好"), None, 10, &cancel)
        .unwrap()
        .hits;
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
        .search_global_messages_page(
            Some(rid),
            &mc1_store::store::message_search::MessageSearchFilter {
                raw_query: "BeaconBot".to_owned(),
                include_direct: true,
                include_channels: true,
                include_rooms: false,
                ..Default::default()
            },
            None,
            1,
            &cancel,
        )
        .unwrap()
        .hits;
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
        store.save_received_channel_message(&ch_msg, false).unwrap(),
        ChannelMessageSaveOutcome::Saved
    );
    ch_msg.id = seed_uuid(955);
    assert_eq!(
        store.save_received_channel_message(&ch_msg, false).unwrap(),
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
    store.clear_contact_unread(cid).unwrap();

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
    assert_eq!(after_newer.last_message_date_ms, Some(seed_date(800)));
    assert_eq!(after_newer.unread_count, contact_dto.unread_count + 1);

    let (older_adm, older_blocked) = store
        .admit_direct_message_with_rules(&older_dm, 0, Some(&after_newer), None, true)
        .unwrap();
    assert!(!older_blocked);
    let after_older = match older_adm {
        DirectMessageAdmission::Saved(Some(c)) => *c,
        other => panic!("expected Saved(Some(contact)), got {other:?}"),
    };
    assert_eq!(after_older.last_message_date_ms, Some(seed_date(800)));
    assert_eq!(after_older.unread_count, after_newer.unread_count);
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_id(cid)
            .unwrap()
            .unwrap()
            .last_message_date_ms,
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
    vis.sort_date_ms = seed_date(950);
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
    top.sort_date_ms = seed_date(999);
    store.save_message(&top).unwrap();

    let (deleted, _, _) = store.delete_message_with_parent_recompute(m_top).unwrap();
    assert_eq!(deleted.len(), 1);
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_id(cid)
            .unwrap()
            .unwrap()
            .last_message_date_ms,
        Some(seed_date(950))
    );
}

#[test]
fn mixed_short_and_trigram_search_finds_older_matches_past_scan_limit() {
    use mc1_codecs::ChannelSlotIndex;
    use mc1_store::backup::dto::{RoomMessageDto, RoomPostAuthor};
    use mc1_store::channel_slots::{ChannelBatchSyncPlan, ChannelSlotUpsert};
    use mc1_store::store::rooms::RoomMembershipPresentation;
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
        .reuse_or_create_room_membership(&RoomMembershipPresentation {
            radio_id: rid,
            public_key: seed_pubkey(0x99, 0).to_vec(),
            name: "Room".into(),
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
            1_000_000,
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
            1_000_000,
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
                    room_membership_id: room.id,
                    author: RoomPostAuthor::Remote {
                        prefix: Some([1, 2, 3, 4]),
                    },
                    author_name: Some("Alice".into()),
                    text: "hi beacon room".into(),
                    timestamp: 1_000,
                    created_at_ms: 1_000_000,
                    deduplication_key: "rm-old".into(),
                    status: RoomMessageStatus::Received,
                    ack_code: None,
                    round_trip_time: None,
                    retry_attempt: 0,
                    max_retry_attempts: 4,
                    failure_seen: false,
                    has_inline_media: false,
                    updated_at_ms: 0,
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
                "INSERT INTO messages (admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp, created_at_ms, sort_date_ms, direction_raw_value, status, text_type_raw_value, path_length, heard_repeats, send_count, retry_attempt, max_retry_attempts, deduplication_key, contains_self_mention, mention_seen, failure_seen, timestamp_corrected, region_scope_matches_json, transport_raw_value)
                 VALUES (?8, ?1, ?2, ?3, ?4, ?5, ?6, ?7, ?7, 0, 'received', 0, 0, 0, 1, 0, 4, ?9, 0, 0, 0, 0, '[]', 0);",
            )?;
            let mut r_stmt = tx.prepare(
                "INSERT INTO room_messages (admitted_seq, id, room_membership_id, author_kind, author_key_prefix, author_name, text, timestamp, created_at_ms, deduplication_key, status, retry_attempt, max_retry_attempts, failure_seen)
                 VALUES (?6, ?1, ?2, 'remote', X'01020304', 'Bob', 'only beacon distractor', ?3, ?4, ?5, 'received', 0, 4, 0);",
            )?;
            for i in 0..2_050u32 {
                let ts = 2_000 + i;
                let dt_ms = i64::from(ts) * 1_000;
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
                    dt_ms,
                    base_seq,
                    format!("dm-d-{i}"),
                ])?;
                m_stmt.execute(rusqlite::params![
                    &ch_id[..],
                    &rid[..],
                    Option::<&[u8]>::None,
                    Some(&ops_ch_id[..]),
                    "only beacon distractor",
                    ts,
                    dt_ms,
                    base_seq + 1,
                    format!("ch-d-{i}"),
                ])?;
                r_stmt.execute(rusqlite::params![
                    &rm_id[..],
                    &room.id[..],
                    ts,
                    dt_ms,
                    format!("rm-d-{i}"),
                    base_seq + 2,
                ])?;
            }
            Ok(())
        })
        .unwrap();

    let cancel = AtomicBool::new(false);
    let dm_target =
        mc1_store::store::message_search::SearchConversationTarget::Direct { contact_id: cid };
    let ch_target = mc1_store::store::message_search::SearchConversationTarget::Channel {
        channel_id: ops_ch_id,
    };
    let rm_target = mc1_store::store::message_search::SearchConversationTarget::Room {
        room_membership_id: room.id,
    };
    let q = |raw: &str| mc1_store::store::message_search::MessageSearchFilter {
        raw_query: raw.to_owned(),
        ..Default::default()
    };
    let beacon_only = store
        .search_conversation_page(rid, dm_target, &q("beacon"), None, 10, &cancel)
        .unwrap()
        .hits;
    assert_eq!(beacon_only.len(), 10);
    assert!(beacon_only.iter().all(|h| h.id != dm_old_id));

    let dm_hits = store
        .search_conversation_page(rid, dm_target, &q("hi beacon"), None, 10, &cancel)
        .unwrap()
        .hits;
    assert_eq!(dm_hits.len(), 1);
    assert_eq!(dm_hits[0].id, dm_old_id);
    assert_eq!(dm_hits[0].text, "hi beacon dm");

    let ch_hits = store
        .search_conversation_page(rid, ch_target, &q("hi beacon"), None, 10, &cancel)
        .unwrap()
        .hits;
    assert_eq!(ch_hits.len(), 1);
    assert_eq!(ch_hits[0].id, ch_old_id);
    assert_eq!(ch_hits[0].text, "hi beacon ch");

    let rm_hits = store
        .search_conversation_page(rid, rm_target, &q("hi beacon"), None, 10, &cancel)
        .unwrap()
        .hits;
    assert_eq!(rm_hits.len(), 1);
    assert_eq!(rm_hits[0].id, rm_old_id);
    assert_eq!(rm_hits[0].text, "hi beacon room");

    let global_hits = store
        .search_global_messages_page(Some(rid), &q("hi beacon"), None, 10, &cancel)
        .unwrap()
        .hits;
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
    use mc1_store::backup::dto::RoomPostAuthor;
    use mc1_store::backup::dto::{NOTIFICATION_LEVEL_MENTIONS_ONLY, RoomMessageDto};
    use mc1_store::store::UnreadCounts;
    use mc1_store::store::messages::DirectMessageAdmission;
    use mc1_store::store::rooms::RoomMembershipPresentation;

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
        .reuse_or_create_room_membership(&RoomMembershipPresentation {
            radio_id: rid,
            public_key: seed_pubkey(0xA4, 0).to_vec(),
            name: "OpsRoom".to_owned(),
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
    assert_eq!(after_read.last_read_sort_date_ms, Some(seed_date(100)));
    assert_eq!(after_read.last_read_message_id, Some(m1_id));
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
        (
            after_delete.last_read_sort_date_ms,
            after_delete.last_read_message_id
        ),
        (Some(seed_date(100)), Some(m1_id)),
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
    assert_eq!(dm_rem.last_read_sort_date_ms, Some(seed_date(101)));
    assert_eq!(dm_rem.last_read_message_id, Some(m2_id));
    assert!(dm_rem.has_unread_reminder);

    let ch_m1_id = seed_uuid(1320);
    assert_eq!(
        store
            .save_received_channel_message(
                &make_msg(
                    ch_m1_id,
                    rid,
                    None,
                    Some(ch_id),
                    "ch-1",
                    1_700_010_010,
                    seed_date(110),
                    MESSAGE_DIRECTION_INCOMING,
                    MessageStatus::Received,
                ),
                false,
            )
            .unwrap(),
        ChannelMessageSaveOutcome::Saved
    );
    let ch_seq1 = store.fetch_message(ch_m1_id).unwrap().unwrap().admitted_seq;
    assert!(ch_seq1 > seq2);
    store.clear_channel_unread(ch_id).unwrap();
    let ch_read = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert_eq!(ch_read.last_read_sort_date_ms, Some(seed_date(110)));
    assert_eq!(ch_read.last_read_message_id, Some(ch_m1_id));
    assert_eq!(ch_read.unread_count, 0);
    assert!(!ch_read.has_unread_reminder);

    store.set_channel_read_state(ch_id, false).unwrap();
    let ch_rem = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert_eq!(ch_rem.unread_count, 0);
    assert_eq!(ch_rem.last_read_sort_date_ms, Some(seed_date(110)));
    assert_eq!(ch_rem.last_read_message_id, Some(ch_m1_id));
    assert!(ch_rem.has_unread_reminder);

    let rm1_id = seed_uuid(1330);
    let rm1_adm = store
        .insert_received_room_post_with_rules(
            &RoomMessageDto {
                ack_code: None,
                admitted_seq: 0,
                author: RoomPostAuthor::Remote {
                    prefix: Some([0x11, 0x22, 0x33, 0x44]),
                },
                author_name: None,
                created_at_ms: seed_date(120),
                deduplication_key: "rm-1".to_owned(),
                failure_seen: false,
                has_inline_media: false,
                id: rm1_id,
                max_retry_attempts: 0,
                retry_attempt: 0,
                room_membership_id: room.id,
                round_trip_time: None,
                status: RoomMessageStatus::Received,
                text: "room-1".to_owned(),
                timestamp: 1_700_010_020,
                updated_at_ms: 0,
            },
            rid,
            true,
            None,
        )
        .unwrap();
    let rm1_saved = rm1_adm.saved.unwrap();
    let rm_seq1 = rm1_saved.admitted_seq;
    assert!(rm_seq1 > ch_seq1);
    store.reset_room_unread_count(room.id).unwrap();
    let rm_read = store.fetch_room_membership_by_id(room.id).unwrap().unwrap();
    assert_eq!(rm_read.last_read_sort_date_ms, Some(1_700_010_020_000));
    assert_eq!(rm_read.last_read_message_id, Some(rm1_saved.id));
    assert_eq!(rm_read.unread_count, 0);
    assert!(!rm_read.has_unread_reminder);

    store.set_room_read_state(room.id, false).unwrap();
    let rm_rem = store.fetch_room_membership_by_id(room.id).unwrap().unwrap();
    assert_eq!(rm_rem.unread_count, 0);
    assert_eq!(rm_rem.last_read_sort_date_ms, Some(1_700_010_020_000));
    assert_eq!(rm_rem.last_read_message_id, Some(rm1_saved.id));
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
            dm_cleared.last_read_sort_date_ms,
            dm_cleared.last_read_message_id,
            dm_cleared.has_unread_reminder,
        ),
        (0, 0, None, None, false)
    );
    let ch_cleared = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert_eq!(
        (
            ch_cleared.unread_count,
            ch_cleared.unread_mention_count,
            ch_cleared.last_read_sort_date_ms,
            ch_cleared.last_read_message_id,
            ch_cleared.has_unread_reminder,
        ),
        (0, 0, None, None, false)
    );
    let rm_cleared = store.fetch_room_membership_by_id(room.id).unwrap().unwrap();
    assert_eq!(
        (
            rm_cleared.unread_count,
            rm_cleared.last_read_sort_date_ms,
            rm_cleared.last_read_message_id,
            rm_cleared.has_unread_reminder,
        ),
        (0, None, None, false)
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
    assert_eq!(
        store
            .save_received_channel_message(
                &make_msg(
                    ch_m2_id,
                    rid,
                    None,
                    Some(ch_id),
                    "ch-after-clear",
                    1_700_010_031,
                    seed_date(131),
                    MESSAGE_DIRECTION_INCOMING,
                    MessageStatus::Received,
                ),
                false,
            )
            .unwrap(),
        ChannelMessageSaveOutcome::Saved
    );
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
    let ch_wm_before = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert_eq!(
        (
            ch_wm_before.last_read_sort_date_ms,
            ch_wm_before.last_read_message_id
        ),
        (Some(seed_date(131)), Some(ch_m2_id))
    );
    store
        .delete_message_with_parent_recompute(ch_m2_id)
        .unwrap();
    store.clear_channel_unread(ch_id).unwrap();
    let ch_wm_after = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert_eq!(
        (
            ch_wm_after.last_read_sort_date_ms,
            ch_wm_after.last_read_message_id
        ),
        (Some(seed_date(131)), Some(ch_m2_id)),
        "channel watermark must not regress when message at watermark is deleted"
    );
    let ch_m3_id = seed_uuid(1342);
    assert_eq!(
        store
            .save_received_channel_message(
                &make_msg(
                    ch_m3_id,
                    rid,
                    None,
                    Some(ch_id),
                    "ch-after-delete-at-wm",
                    1_700_010_032,
                    seed_date(132),
                    MESSAGE_DIRECTION_INCOMING,
                    MessageStatus::Received,
                ),
                false,
            )
            .unwrap(),
        ChannelMessageSaveOutcome::Saved
    );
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
                author: RoomPostAuthor::Remote {
                    prefix: Some([0x11, 0x22, 0x33, 0x44]),
                },
                author_name: None,
                created_at_ms: seed_date(133),
                deduplication_key: "rm-after-clear".to_owned(),
                failure_seen: false,
                has_inline_media: false,
                id: rm2_id,
                max_retry_attempts: 0,
                retry_attempt: 0,
                room_membership_id: room.id,
                round_trip_time: None,
                status: RoomMessageStatus::Received,
                text: "room-after-clear".to_owned(),
                timestamp: 1_700_010_033,
                updated_at_ms: 0,
            },
            rid,
            true,
            None,
        )
        .unwrap();
    let rm_seq2 = rm2_adm.saved.unwrap().admitted_seq;
    assert!(rm_seq2 > ch_seq3);
    let rm_after_clear = store.fetch_room_membership_by_id(room.id).unwrap().unwrap();
    assert_eq!(rm_after_clear.unread_count, 1);
    assert_eq!(rm_after_clear.last_read_sort_date_ms, None);
    assert_eq!(rm_after_clear.last_read_message_id, None);
}

#[test]
fn unified_recompute_keeps_unread_mentions_and_last_message_date_exact_across_deletes_and_mention_marks()
 {
    use mc1_store::store::messages::DirectMessageAdmission;

    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(1400);
    seed_radio(&store, 1401, rid, 0xB1);
    let alice_pk = seed_pubkey(0xB2, 0);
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
                    secret: meshcore::Secret::new([0xB3; 16]),
                }],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap()[0]
        .id
        .0;

    let mut contact = store
        .fetch_contact_without_avatar_by_id(cid)
        .unwrap()
        .unwrap();
    let admit_dm = |contact: &mut mc1_store::backup::dto::ContactDto,
                    id_n: u32,
                    offset_s: i64,
                    mention: bool,
                    viewing: bool|
     -> UuidBytes {
        let mid = seed_uuid(id_n);
        let ts = 1_700_020_000 + u32::try_from(offset_s).unwrap();
        let mut dm = make_msg(
            mid,
            rid,
            Some(cid),
            None,
            &format!("dm-{id_n}"),
            ts,
            seed_date(offset_s),
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        );
        dm.sender_key_prefix = Some(alice_pk[..6].to_vec());
        dm.sender_timestamp = Some(ts);
        dm.contains_self_mention = mention;
        let (adm, _) = store
            .admit_direct_message_with_rules(&dm, 0, Some(contact), None, viewing)
            .unwrap();
        if let DirectMessageAdmission::Saved(Some(updated)) = adm {
            *contact = *updated;
        }
        mid
    };

    let _dm1 = admit_dm(&mut contact, 1410, 100, false, true);
    let dm2 = admit_dm(&mut contact, 1411, 200, true, false);
    let _dm3 = admit_dm(&mut contact, 1412, 300, false, false);
    let dm4 = admit_dm(&mut contact, 1413, 400, true, false);
    assert_eq!(
        (
            contact.unread_count,
            contact.unread_mention_count,
            contact.last_message_date_ms
        ),
        (3, 2, Some(seed_date(400)))
    );

    store.mark_mention_seen(dm2).unwrap();
    let c_after_one_mention = store
        .fetch_contact_without_avatar_by_id(cid)
        .unwrap()
        .unwrap();
    assert_eq!(
        (
            c_after_one_mention.unread_count,
            c_after_one_mention.unread_mention_count,
            c_after_one_mention.last_message_date_ms,
        ),
        (3, 1, Some(seed_date(400)))
    );

    let (del_ids, touched_c, touched_ch) = store.delete_message_with_parent_recompute(dm4).unwrap();
    assert_eq!((del_ids, touched_c, touched_ch), (vec![dm4], true, false));
    contact = store
        .fetch_contact_without_avatar_by_id(cid)
        .unwrap()
        .unwrap();
    assert_eq!(
        (
            contact.unread_count,
            contact.unread_mention_count,
            contact.last_message_date_ms
        ),
        (2, 0, Some(seed_date(300)))
    );

    let dm5 = admit_dm(&mut contact, 1414, 500, true, false);
    let dm6 = admit_dm(&mut contact, 1415, 600, true, false);
    assert_eq!(
        (
            contact.unread_count,
            contact.unread_mention_count,
            contact.last_message_date_ms
        ),
        (4, 2, Some(seed_date(600)))
    );
    assert_eq!(
        store.mark_direct_mentions_seen_returning_ids(cid).unwrap(),
        vec![dm5, dm6]
    );
    let c_all_seen = store
        .fetch_contact_without_avatar_by_id(cid)
        .unwrap()
        .unwrap();
    assert_eq!(
        (
            c_all_seen.unread_count,
            c_all_seen.unread_mention_count,
            c_all_seen.last_message_date_ms
        ),
        (4, 0, Some(seed_date(600)))
    );

    let save_ch = |id_n: u32, offset_s: i64, sender: &str, mention: bool, viewing: bool| {
        let mid = seed_uuid(id_n);
        let ts = 1_700_030_000 + u32::try_from(offset_s).unwrap();
        let mut msg = make_msg(
            mid,
            rid,
            None,
            Some(ch_id),
            &format!("ch-{id_n}"),
            ts,
            seed_date(offset_s),
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        );
        msg.sender_node_name = Some(sender.to_owned());
        msg.contains_self_mention = mention;
        assert_eq!(
            store.save_received_channel_message(&msg, viewing).unwrap(),
            ChannelMessageSaveOutcome::Saved
        );
        mid
    };

    let ch1 = save_ch(1420, 100, "Alice", false, true);
    let ch2 = save_ch(1421, 200, "Bob", true, false);
    let _ch3 = save_ch(1422, 300, "Spammer", true, false);
    let ch4 = save_ch(1423, 400, "Alice", true, false);
    let _ch5 = save_ch(1424, 500, "Spammer", false, false);

    let ch_initial = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert_eq!(
        (
            ch_initial.unread_count,
            ch_initial.unread_mention_count,
            ch_initial.last_message_date_ms
        ),
        (4, 3, Some(seed_date(500)))
    );

    store.mark_mention_seen(ch2).unwrap();
    let ch_one_seen = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert_eq!(
        (
            ch_one_seen.unread_count,
            ch_one_seen.unread_mention_count,
            ch_one_seen.last_message_date_ms
        ),
        (4, 2, Some(seed_date(500)))
    );

    assert_eq!(
        store
            .delete_channel_messages_from_sender(rid, "Spammer")
            .unwrap(),
        2
    );
    let ch_after_sender_del = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert_eq!(
        (
            ch_after_sender_del.unread_count,
            ch_after_sender_del.unread_mention_count,
            ch_after_sender_del.last_message_date_ms,
        ),
        (2, 1, Some(seed_date(400)))
    );

    assert_eq!(
        store
            .mark_channel_mentions_seen_returning_ids(rid, ch_id)
            .unwrap(),
        vec![ch4]
    );
    let ch_mentions_cleared = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert_eq!(
        (
            ch_mentions_cleared.unread_count,
            ch_mentions_cleared.unread_mention_count,
            ch_mentions_cleared.last_message_date_ms,
        ),
        (2, 0, Some(seed_date(400)))
    );

    store.delete_message_with_parent_recompute(ch4).unwrap();
    let ch_after_ch4 = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert_eq!(
        (
            ch_after_ch4.unread_count,
            ch_after_ch4.unread_mention_count,
            ch_after_ch4.last_message_date_ms,
        ),
        (1, 0, Some(seed_date(200)))
    );

    store.delete_message_with_parent_recompute(ch2).unwrap();
    store.delete_message_with_parent_recompute(ch1).unwrap();
    let ch_empty = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert_eq!(
        (
            ch_empty.unread_count,
            ch_empty.unread_mention_count,
            ch_empty.last_message_date_ms
        ),
        (0, 0, None)
    );
}

#[test]
fn partial_index_eqp_and_short_cjk_search_zero_temp_btree_without_blocked_spam_starvation() {
    use mc1_store::backup::dto::{BroadcastDeliveryStatus, RoomMessageDto, RoomPostAuthor};
    use mc1_store::store::rooms::RoomMembershipPresentation;

    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(1500);
    seed_radio(&store, 1501, rid, 0xC1);

    let (alice_id, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(seed_pubkey(0xC2, 0), "Alice", ContactType::Chat, 0, 100),
        )
        .unwrap();
    let spam_contact_pk = seed_pubkey(0xC3, 0);
    let spam_prefix: [u8; 4] = spam_contact_pk[..4].try_into().unwrap();
    let (spam_contact_id, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(
                spam_contact_pk,
                "BlockedContactSpammer",
                ContactType::Chat,
                0,
                100,
            ),
        )
        .unwrap();
    let ch_id = store
        .apply_channel_batch_sync_plan(
            rid,
            &ChannelBatchSyncPlan {
                upserts: vec![ChannelSlotUpsert::InsertNew {
                    slot: mc1_codecs::ChannelSlotIndex(0),
                    name: "Public".to_owned(),
                    secret: meshcore::Secret::new([0xC4; 16]),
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
        .reuse_or_create_room_membership(&RoomMembershipPresentation {
            radio_id: rid,
            public_key: seed_pubkey(0xC5, 0).to_vec(),
            name: "CityRoom".to_owned(),
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();

    let eqp_details = |sql: &str, params: &[&dyn rusqlite::ToSql]| -> Vec<String> {
        store
            .with_read(|conn| {
                let mut stmt = conn.prepare(&format!("EXPLAIN QUERY PLAN {sql}"))?;
                let rows = stmt.query_map(params, |r| r.get::<_, String>(3))?;
                rows.collect::<Result<Vec<_>, _>>().map_err(Into::into)
            })
            .unwrap()
    };

    let orphan_eqp = eqp_details(
        "SELECT id, sender_key_prefix, deduplication_key FROM messages WHERE radio_id = ?1 AND contact_id IS NULL AND channel_id IS NULL AND direction_raw_value = ?2;",
        &[&&rid[..], &MESSAGE_DIRECTION_INCOMING],
    );
    assert!(
        orphan_eqp
            .iter()
            .any(|d| d.contains("idx_messages_orphan_dms"))
            && orphan_eqp.iter().all(|d| !d.contains("TEMP B-TREE")),
        "expected idx_messages_orphan_dms in EQP, got {orphan_eqp:?}"
    );

    let active_dm_eqp = eqp_details(
        "SELECT m.id, m.timestamp FROM messages m JOIN contacts c ON c.id = m.contact_id AND c.radio_id = m.radio_id WHERE m.radio_id = ?1 AND m.contact_id IS NOT NULL AND m.channel_id IS NULL AND m.direction_raw_value = ?2 AND m.status IN ('pending', 'sent') AND substr(c.public_key, 1, 1) = ?3 ORDER BY m.created_at_ms DESC LIMIT 1;",
        &[&&rid[..], &MESSAGE_DIRECTION_OUTGOING, &&[0xC2_u8][..]],
    );
    assert!(
        active_dm_eqp
            .iter()
            .any(|d| d.contains("idx_messages_active_outgoing_dm"))
            && active_dm_eqp.iter().all(|d| !d.contains("TEMP B-TREE")),
        "expected idx_messages_active_outgoing_dm without temp B-tree, got {active_dm_eqp:?}"
    );

    for needle in ["你好", "東京", "서울"] {
        let dm_search_eqp = eqp_details(
            "SELECT m.id FROM messages m WHERE m.contact_id = ?1 AND +m.radio_id = ?2 AND +m.channel_id IS NULL AND instr(m.searchable_text, ?3) > 0 ORDER BY m.sort_date_ms DESC, m.timestamp DESC, m.created_at_ms DESC, m.id DESC LIMIT 500;",
            &[&&alice_id[..], &&rid[..], &needle],
        );
        assert!(
            dm_search_eqp.iter().all(|d| !d.contains("TEMP B-TREE")),
            "DM short search EQP used temp B-tree for {needle}: {dm_search_eqp:?}"
        );
        let ch_search_eqp = eqp_details(
            "SELECT m.id FROM messages m WHERE m.channel_id = ?1 AND +m.radio_id = ?2 AND (m.direction_raw_value = 1 OR m.sender_node_name IS NULL OR (m.sender_node_name NOT IN (SELECT name FROM blocked_channel_senders WHERE radio_id = ?3) AND m.sender_node_name NOT IN (SELECT name FROM contacts WHERE radio_id = ?4 AND is_blocked != 0))) AND (instr(m.searchable_text, ?5) > 0 OR instr(m.sender_node_name, ?6) > 0) ORDER BY m.sort_date_ms DESC, m.timestamp DESC, m.created_at_ms DESC, m.id DESC LIMIT 500;",
            &[
                &&ch_id[..],
                &&rid[..],
                &&rid[..],
                &&rid[..],
                &needle,
                &needle,
            ],
        );
        assert!(
            ch_search_eqp.iter().all(|d| !d.contains("TEMP B-TREE")),
            "channel short search EQP used temp B-tree for {needle}: {ch_search_eqp:?}"
        );
        let rm_search_eqp = eqp_details(
            "SELECT rm.id FROM room_messages rm WHERE rm.room_membership_id IN (?1) AND (rm.author_kind = 'self_local' OR rm.author_key_prefix IS NULL OR rm.author_key_prefix NOT IN (SELECT substr(c.public_key, 1, 4) FROM contacts c WHERE c.radio_id = ?2 AND c.is_blocked != 0)) AND (instr(rm.searchable_text, ?3) > 0 OR instr(rm.author_name, ?4) > 0 OR instr(rm.author_hex, ?5) > 0) ORDER BY rm.timestamp DESC, rm.created_at_ms DESC, rm.id DESC LIMIT 500;",
            &[&&room.id[..], &&rid[..], &needle, &needle, &needle],
        );
        assert!(
            rm_search_eqp.iter().all(|d| !d.contains("TEMP B-TREE")),
            "room short search EQP used temp B-tree for {needle}: {rm_search_eqp:?}"
        );
    }
    let ok_ch_eqp = eqp_details(
        "SELECT m.id FROM messages m WHERE m.channel_id = ?1 AND +m.radio_id = ?2 AND (m.direction_raw_value = 1 OR m.sender_node_name IS NULL OR (m.sender_node_name NOT IN (SELECT name FROM blocked_channel_senders WHERE radio_id = ?3) AND m.sender_node_name NOT IN (SELECT name FROM contacts WHERE radio_id = ?4 AND is_blocked != 0))) AND (instr(unicode_lower(m.searchable_text), ?5) > 0 OR instr(unicode_lower(m.sender_node_name), ?6) > 0) ORDER BY m.sort_date_ms DESC, m.timestamp DESC, m.created_at_ms DESC, m.id DESC LIMIT 500;",
        &[&&ch_id[..], &&rid[..], &&rid[..], &&rid[..], &"ok", &"ok"],
    );
    assert!(
        ok_ch_eqp.iter().all(|d| !d.contains("TEMP B-TREE")),
        "channel 'ok' search EQP used temp B-tree: {ok_ch_eqp:?}"
    );

    let terms = ["你好", "東京", "서울", "ok"];
    let mut expected_dm = Vec::new();
    let mut expected_ch = Vec::new();
    let mut expected_rm_remote = Vec::new();
    let mut expected_rm_self = Vec::new();
    for (idx, term) in terms.iter().enumerate() {
        let off = idx as u32;
        let dm_id = seed_uuid(1510 + off);
        store
            .save_message(&make_msg(
                dm_id,
                rid,
                Some(alice_id),
                None,
                &format!("legit {term} dm"),
                1_000 + off,
                (1_000 + i64::from(off)) * 1_000,
                MESSAGE_DIRECTION_INCOMING,
                MessageStatus::Received,
            ))
            .unwrap();
        expected_dm.push(dm_id);

        let ch_legit_id = seed_uuid(1520 + off);
        let mut ch_msg = make_msg(
            ch_legit_id,
            rid,
            None,
            Some(ch_id),
            &format!("legit {term} channel"),
            1_010 + off,
            (1_010 + i64::from(off)) * 1_000,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        );
        ch_msg.sender_node_name = Some("Alice".to_owned());
        store.save_message(&ch_msg).unwrap();
        expected_ch.push(ch_legit_id);

        let rm_remote_id = seed_uuid(1530 + off);
        let saved_rm = store
            .insert_received_room_post_with_rules(
                &RoomMessageDto {
                    ack_code: None,
                    admitted_seq: 0,
                    author: RoomPostAuthor::Remote {
                        prefix: Some([0xAA, 0xBB, 0xCC, 0xDD]),
                    },
                    author_name: Some("Alice".to_owned()),
                    created_at_ms: (1_020 + i64::from(off)) * 1_000,
                    deduplication_key: format!("rm-legit-{idx}"),
                    failure_seen: false,
                    has_inline_media: false,
                    id: rm_remote_id,
                    max_retry_attempts: 0,
                    retry_attempt: 0,
                    room_membership_id: room.id,
                    round_trip_time: None,
                    status: RoomMessageStatus::Received,
                    text: format!("legit {term} room"),
                    timestamp: 1_020 + off,
                    updated_at_ms: 0,
                },
                rid,
                false,
                None,
            )
            .unwrap()
            .saved
            .unwrap();
        expected_rm_remote.push(saved_rm.id);

        let rm_self_id = seed_uuid(1540 + off);
        store
            .insert_outgoing_room_message(&RoomMessageDto {
                ack_code: Some(1),
                admitted_seq: 0,
                author: RoomPostAuthor::SelfLocal,
                author_name: None,
                created_at_ms: (1_030 + i64::from(off)) * 1_000,
                deduplication_key: format!("rm-self-{idx}"),
                failure_seen: false,
                has_inline_media: false,
                id: rm_self_id,
                max_retry_attempts: 0,
                retry_attempt: 0,
                room_membership_id: room.id,
                round_trip_time: None,
                status: RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent),
                text: format!("self {term} room"),
                timestamp: 1_030 + off,
                updated_at_ms: 0,
            })
            .unwrap();
        expected_rm_self.push(rm_self_id);
    }

    store
        .with_write_tx(|tx| {
            let mut ch_stmt = tx.prepare(
                "INSERT INTO messages (admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp, created_at_ms, sort_date_ms, direction_raw_value, status, text_type_raw_value, path_length, deduplication_key, sender_node_name)
                 VALUES (?1, ?2, ?3, NULL, ?4, '你好 東京 서울 ok spam flood', ?5, ?6, ?6, 0, 'received', 0, 0, ?7, ?8);",
            )?;
            let mut rm_stmt = tx.prepare(
                "INSERT INTO room_messages (admitted_seq, id, room_membership_id, author_kind, author_key_prefix, author_name, text, timestamp, created_at_ms, deduplication_key, status)
                 VALUES (?1, ?2, ?3, 'remote', ?4, 'BlockedContactSpammer', '你好 東京 서울 ok room spam', ?5, ?6, ?7, 'received');",
            )?;
            for i in 0..2_100u32 {
                let ts = 5_000 + i;
                let dt_ms = i64::from(ts) * 1_000;
                let seq_base = 1_000 + i64::from(i) * 2;
                let ch_spam_id = seed_uuid(40_000 + i);
                let sender = if i % 2 == 0 {
                    "SpamChannelBot"
                } else {
                    "BlockedContactSpammer"
                };
                ch_stmt.execute(rusqlite::params![
                    seq_base,
                    &ch_spam_id[..],
                    &rid[..],
                    &ch_id[..],
                    ts,
                    dt_ms,
                    format!("ch-spam-{i}"),
                    sender,
                ])?;
                let rm_spam_id = seed_uuid(50_000 + i);
                rm_stmt.execute(rusqlite::params![
                    seq_base + 1,
                    &rm_spam_id[..],
                    &room.id[..],
                    &spam_prefix[..],
                    ts,
                    dt_ms,
                    format!("rm-spam-{i}"),
                ])?;
            }
            Ok(())
        })
        .unwrap();

    let cancel = AtomicBool::new(false);
    let dm_target = mc1_store::store::message_search::SearchConversationTarget::Direct {
        contact_id: alice_id,
    };
    let ch_target =
        mc1_store::store::message_search::SearchConversationTarget::Channel { channel_id: ch_id };
    let rm_target = mc1_store::store::message_search::SearchConversationTarget::Room {
        room_membership_id: room.id,
    };
    let q = |raw: &str| mc1_store::store::message_search::MessageSearchFilter {
        raw_query: raw.to_owned(),
        ..Default::default()
    };
    let pre_block_ch = store
        .search_conversation_page(rid, ch_target, &q("你好"), None, 5, &cancel)
        .unwrap()
        .hits;
    assert_eq!(pre_block_ch.len(), 5);
    assert!(
        pre_block_ch.iter().all(|h| h.text.contains("spam flood")),
        "positive witness: unblocked spam rows must dominate top hits before sender block"
    );
    let pre_block_rm = store
        .search_conversation_page(rid, rm_target, &q("東京"), None, 5, &cancel)
        .unwrap()
        .hits;
    assert_eq!(pre_block_rm.len(), 5);
    assert!(
        pre_block_rm.iter().all(|h| h.text.contains("room spam")),
        "positive witness: unblocked contact room spam must dominate top hits before contact block"
    );

    store
        .save_blocked_channel_sender(&BlockedChannelSenderDto {
            blocked_at_ms: seed_date(500),
            id: seed_uuid(1590),
            name: "SpamChannelBot".to_owned(),
            radio_id: rid,
        })
        .unwrap();
    store
        .update_contact_local_fields(
            spam_contact_id,
            ContactLocalFieldsPatch {
                nickname: ContactNicknameUpdate::Unchanged,
                is_blocked: Some(true),
                is_favorite: None,
                clear_remote_cli: false,
                is_pinned: None,
                is_muted: None,
                ocv: None,
            },
        )
        .unwrap();

    for (idx, term) in terms.iter().enumerate() {
        let dm_hits = store
            .search_conversation_page(rid, dm_target, &q(term), None, 10, &cancel)
            .unwrap()
            .hits;
        assert_eq!(
            dm_hits.iter().map(|h| h.id).collect::<Vec<_>>(),
            vec![expected_dm[idx]],
            "DM search failed for {term}"
        );

        let ch_hits = store
            .search_conversation_page(rid, ch_target, &q(term), None, 10, &cancel)
            .unwrap()
            .hits;
        assert_eq!(
            ch_hits.iter().map(|h| h.id).collect::<Vec<_>>(),
            vec![expected_ch[idx]],
            "channel search starved or leaked blocked spam for {term}"
        );

        let rm_hits = store
            .search_conversation_page(rid, rm_target, &q(term), None, 10, &cancel)
            .unwrap()
            .hits;
        assert_eq!(
            rm_hits.iter().map(|h| h.id).collect::<Vec<_>>(),
            vec![expected_rm_self[idx], expected_rm_remote[idx]],
            "room search starved or leaked blocked contact for {term}"
        );

        let global_hits = store
            .search_global_messages_page(Some(rid), &q(term), None, 10, &cancel)
            .unwrap()
            .hits;
        assert_eq!(
            global_hits.iter().map(|h| h.id).collect::<BTreeSet<_>>(),
            BTreeSet::from([
                expected_dm[idx],
                expected_ch[idx],
                expected_rm_remote[idx],
                expected_rm_self[idx],
            ]),
            "global search starved or leaked blocked spam for {term}"
        );
    }
}
