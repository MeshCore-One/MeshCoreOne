use crate::common::raw::{
    FIXED_EPOCH, channel_data_frame, channel_message_frame, clock, complete_handshake,
    contact_message_frame, mesh_contact_for, open_engine, rx, seed_pubkey, seed_session_dto,
    seed_uuid,
};
use mc1_app::{AppEngine, EngineEffect, EngineInput};
use mc1_codecs::LinkGeneration;
use mc1_codecs::media::{MCO_IMAGE_APP_DATA_TYPE, encode_channel_app_data_envelope};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::db::SqliteStore;
use mc1_store::store::contacts::ContactLocalFieldsPatch;
use mc1_store::store::rooms::REMOTE_NODE_ROLE_ROOM_SERVER;
use mc1_store::store::{
    ContactNicknameUpdate, TextRule, TextRuleLookIn, TextRuleMatchKind, TextRulesKind,
    TextRulesPreference, TextRulesSelection,
};
use meshcore::ContactType;
use std::collections::{BTreeMap, BTreeSet};
use std::sync::Arc;
use tempfile::TempDir;

struct Fx {
    _dir: TempDir,
    store: Arc<SqliteStore>,
    engine: AppEngine,
    g: LinkGeneration,
    alice_id: UuidBytes,
    alice_p: [u8; 6],
    mallory_p: [u8; 6],
    bad_p: [u8; 6],
    room_id: UuidBytes,
    room_pk: [u8; 32],
}

fn setup() -> Fx {
    let (dir, store, mut e) = open_engine();
    let (g, _, _) =
        complete_handshake(&mut e, seed_pubkey(0x79), "RulesHost", 4, None, clock(0, 0));
    let rid = e.active().unwrap().radio_id().unwrap();
    let (a_pk, m_pk, b_pk, r_pk) = (
        seed_pubkey(0xA8),
        seed_pubkey(0xA9),
        seed_pubkey(0xB9),
        seed_pubkey(0xB8),
    );
    for (pk, name, ct) in [
        (a_pk, "Alice", ContactType::Chat),
        (m_pk, "Mallory", ContactType::Chat),
        (b_pk, "BadBot", ContactType::Chat),
        (r_pk, "FieldRoom", ContactType::Room),
    ] {
        let _ = store
            .save_contact_from_frame(rid.0, &mesh_contact_for(pk, name, ct, 0xFF, Vec::new(), 0))
            .unwrap();
    }
    let cid = |pk: &[u8; 32]| {
        store
            .fetch_contact_without_avatar_by_public_key(rid.0, pk)
            .unwrap()
            .unwrap()
            .id
    };
    let (alice_id, mallory_id) = (cid(&a_pk), cid(&m_pk));
    let patch = ContactLocalFieldsPatch {
        nickname: ContactNicknameUpdate::Unchanged,
        is_blocked: Some(true),
        is_favorite: None,
        clear_remote_cli: false,
        is_pinned: None,
        is_muted: None,
        ocv: None,
    };
    store
        .update_contact_local_fields(mallory_id, patch)
        .unwrap();
    store
        .apply_channel_batch_sync_plan(
            rid.0,
            &mc1_store::channel_slots::ChannelBatchSyncPlan {
                upserts: vec![mc1_store::channel_slots::ChannelSlotUpsert::InsertNew {
                    slot: mc1_codecs::ChannelSlotIndex(1),
                    name: "#alerts".into(),
                    secret: meshcore::Secret::new([0x42; 16]),
                }],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap();
    let room_id = seed_uuid(6091);
    seed_session_dto(
        &store,
        room_id,
        rid,
        r_pk,
        "FieldRoom",
        REMOTE_NODE_ROLE_ROOM_SERVER,
        false,
        1,
        0,
        0,
    );
    let sels: BTreeMap<_, _> = [
        TextRulesKind::PublicChannel,
        TextRulesKind::HashtagChannel,
        TextRulesKind::PrivateChannel,
        TextRulesKind::DirectMessage,
        TextRulesKind::Room,
    ]
    .into_iter()
    .map(|k| (k, TextRulesSelection::All))
    .collect();
    let rules = vec![
        TextRule {
            id: seed_uuid(6092),
            phrase: "spam".into(),
            look_in: TextRuleLookIn::Message,
            match_kind: TextRuleMatchKind::Contains,
        },
        TextRule {
            id: seed_uuid(6093),
            phrase: "badbot".into(),
            look_in: TextRuleLookIn::Sender,
            match_kind: TextRuleMatchKind::WholeField,
        },
    ];
    let _ = e
        .step(
            EngineInput::SetTextRulesPreference(Some(TextRulesPreference::new(sels, rules))),
            clock(90, 1),
        )
        .unwrap();
    Fx {
        _dir: dir,
        store,
        engine: e,
        g,
        alice_id,
        alice_p: a_pk[..6].try_into().unwrap(),
        mallory_p: m_pk[..6].try_into().unwrap(),
        bad_p: b_pk[..6].try_into().unwrap(),
        room_id,
        room_pk: r_pk,
    }
}

fn committed(effs: &[EngineEffect]) -> bool {
    effs.iter().any(|x| {
        matches!(
            x,
            EngineEffect::Push(mc1_app::PushEvent::InboundMessageCommitted { .. })
        )
    })
}

#[test]
fn inbound_text_rules_suppress_dm_and_channel_reactions_without_leaking() {
    let mut fx = setup();
    let (mp, ap) = (fx.mallory_p, fx.alice_p);
    let m = rx(
        &mut fx.engine,
        fx.g,
        contact_message_frame(mp, 1, 0, FIXED_EPOCH + 10, None, "spam"),
        clock(100, 10),
    );
    assert!(
        !m.contains(&EngineEffect::Dirty(mc1_app::DirtyScopes::SETTINGS))
            && fx.store.recently_blocked_messages().unwrap().is_empty()
    );
    let dm = rx(
        &mut fx.engine,
        fx.g,
        contact_message_frame(ap, 1, 0, FIXED_EPOCH + 11, None, "buy SPAM now"),
        clock(110, 11),
    );
    assert!(dm.contains(&EngineEffect::Dirty(mc1_app::DirtyScopes::SETTINGS)) && !committed(&dm));
    assert!(
        fx.store.recently_blocked_messages().unwrap().len() == 1
            && fx
                .store
                .fetch_dm_message_window(
                    fx.engine.active().unwrap().radio_id().unwrap().0,
                    fx.alice_id,
                    None,
                    10
                )
                .unwrap()
                .messages
                .is_empty()
    );
    let rxn = rx(
        &mut fx.engine,
        fx.g,
        channel_message_frame(1, 0, 0, FIXED_EPOCH + 12, "BadBot: r:abcd:00"),
        clock(120, 12),
    );
    assert!(
        !rxn.contains(&EngineEffect::Dirty(mc1_app::DirtyScopes::SETTINGS))
            && !rxn.iter().any(|x| matches!(
                x,
                EngineEffect::Push(mc1_app::PushEvent::ReactionCommitted { .. })
            ))
    );
    assert_eq!(fx.store.recently_blocked_messages().unwrap().len(), 1);
}

#[test]
fn inbound_text_rules_suppress_channel_datagram_and_room_without_leaking() {
    let mut fx = setup();
    assert!(committed(&rx(
        &mut fx.engine,
        fx.g,
        channel_message_frame(1, 0, 0, FIXED_EPOCH + 13, "Alice: im4:abcspam"),
        clock(130, 13)
    )));
    let spam = rx(
        &mut fx.engine,
        fx.g,
        channel_message_frame(1, 0, 0, FIXED_EPOCH + 14, "Alice: plain spam text"),
        clock(140, 14),
    );
    assert!(
        spam.contains(&EngineEffect::Dirty(mc1_app::DirtyScopes::SETTINGS))
            && !committed(&spam)
            && fx.store.recently_blocked_messages().unwrap().len() == 1
    );
    let ok_dg = encode_channel_app_data_envelope(&[0x14, 1, 2, 3, 4], "Alice");
    assert!(committed(&rx(
        &mut fx.engine,
        fx.g,
        channel_data_frame(12, 1, 0, MCO_IMAGE_APP_DATA_TYPE, &ok_dg),
        clock(145, 14)
    )));
    let bad_dg = encode_channel_app_data_envelope(&[0x14, 5, 6, 7, 8], "BadBot");
    let bd = rx(
        &mut fx.engine,
        fx.g,
        channel_data_frame(12, 1, 0, MCO_IMAGE_APP_DATA_TYPE, &bad_dg),
        clock(148, 14),
    );
    assert!(
        bd.contains(&EngineEffect::Dirty(mc1_app::DirtyScopes::SETTINGS))
            && !committed(&bd)
            && fx.store.recently_blocked_messages().unwrap().len() == 2
    );
    let (rp, bp): ([u8; 6], [u8; 4]) = (
        fx.room_pk[..6].try_into().unwrap(),
        fx.bad_p[..4].try_into().unwrap(),
    );
    let rm = rx(
        &mut fx.engine,
        fx.g,
        contact_message_frame(rp, 0, 0x02, FIXED_EPOCH + 15, Some(bp), "normal room post"),
        clock(150, 15),
    );
    assert!(
        rm.contains(&EngineEffect::Push(
            mc1_app::PushEvent::RoomConnectionRecovered {
                room_membership_id: fx.room_id
            }
        )) && rm.contains(&EngineEffect::Dirty(mc1_app::DirtyScopes::SETTINGS))
    );
    assert!(
        fx.store.recently_blocked_messages().unwrap().len() == 3
            && fx
                .store
                .fetch_room_messages_for_radio(
                    fx.engine.active().unwrap().radio_id().unwrap().0,
                    fx.room_id,
                    Some(10),
                    None
                )
                .unwrap()
                .is_empty()
    );
    let r = fx
        .store
        .fetch_room_membership_by_id(fx.room_id)
        .unwrap()
        .unwrap();
    let rid = fx.engine.session().unwrap().radio_id();
    assert!(fx.engine.is_room_membership_connected(rid, fx.room_id) && r.unread_count == 0);
}

#[test]
fn repeated_channel_datagram_within_dedup_window_still_harvests_paths() {
    use crate::common::raw::{complete_handshake_with_state, test_encrypt_group_data};
    use mc1_store::store::RxLogEntryDto;
    use mc1_store::store::diagnostics::DECRYPT_STATUS_SUCCESS;
    use meshcore::{PayloadType, RouteType, calculate_packet_hash, encode_hex_lower};

    let (_dir, store, mut engine) = open_engine();
    let secret = [0x42u8; 16];
    let (g, _, _) = complete_handshake_with_state(
        &mut engine,
        seed_pubkey(0x7A),
        "DgHost",
        14,
        None,
        &[],
        &[(0, "Public".into(), secret)],
        clock(0, 0),
    );
    let rid = engine.active().unwrap().radio_id().unwrap().0;
    let dg = encode_channel_app_data_envelope(&[0x14, 9, 8, 7, 6], "Alice");
    let frame = channel_data_frame(10, 0, 0, MCO_IMAGE_APP_DATA_TYPE, &dg);
    let fx1 = rx(&mut engine, g, frame.clone(), clock(1_000, 10));
    let msg_id = fx1
        .iter()
        .find_map(|e| match e {
            EngineEffect::Push(mc1_app::PushEvent::InboundMessageCommitted {
                message_id, ..
            }) => Some(*message_id),
            _ => None,
        })
        .expect("first channel datagram must commit");

    let pub_ch_id = store.fetch_channel_by_index(rid, 0).unwrap().unwrap().id;
    let pkt = test_encrypt_group_data(&secret, MCO_IMAGE_APP_DATA_TYPE, &dg);
    let pt = i64::from(PayloadType::GroupData.as_byte());
    let save_rx = |id: UuidBytes, path: Vec<u8>, ts_ms: i64| {
        store
            .save_rx_log_entry(RxLogEntryDto {
                id,
                radio_id: rid,
                received_at_ms: ts_ms,
                snr: Some(5.0),
                rssi: Some(-80),
                route_type: i64::from(RouteType::Flood as u8),
                payload_type: pt,
                payload_version: 0,
                transport_code: None,
                path_length: i64::try_from(path.len()).unwrap(),
                path_nodes: path,
                packet_hash: encode_hex_lower(&calculate_packet_hash(
                    PayloadType::GroupData.as_byte(),
                    1,
                    &pkt,
                )),
                raw_payload: pkt.clone(),
                packet_payload: pkt.clone(),
                channel_id: Some(pub_ch_id),
                channel_name: Some("Public".into()),
                decrypt_status: DECRYPT_STATUS_SUCCESS,
                from_contact_name: None,
                to_contact_name: None,
                sender_timestamp: None,
                region_scope: None,
                region_scope_matches: Vec::new(),
                payload_type_bits: pt,
                decoded_text: None,
                datagram_data_type: Some(MCO_IMAGE_APP_DATA_TYPE),
                datagram_data: Some(dg.clone()),
                summary: Default::default(),
            })
            .unwrap();
    };
    save_rx(
        seed_uuid(6101),
        vec![0xAA],
        i64::from(FIXED_EPOCH + 11) * 1_000,
    );
    let fx2 = rx(&mut engine, g, frame.clone(), clock(3_000, 12));
    assert!(!committed(&fx2));
    assert_eq!(
        store.fetch_message(msg_id).unwrap().unwrap().path_nodes,
        Some(vec![0xAA])
    );

    save_rx(
        seed_uuid(6102),
        vec![0xBB, 0xCC],
        i64::from(FIXED_EPOCH + 13) * 1_000,
    );
    let fx3 = rx(&mut engine, g, frame, clock(5_000, 14));
    assert!(!committed(&fx3));
    assert!(fx3.iter().any(|e| matches!(
        e,
        EngineEffect::Push(mc1_app::PushEvent::HeardRepeatRecorded { message_id, count }) if *message_id == msg_id && *count == 1
    )));
    assert_eq!(
        store
            .fetch_channel_message_window(rid, pub_ch_id, None, 10)
            .unwrap()
            .messages
            .len(),
        1
    );
}

#[test]
fn duplicate_mco_image_and_clockless_mesh_seq_return_duplicate_harvest_paths_and_backfill_tc_flood_region()
 {
    use crate::common::raw::{
        complete_handshake_with_state, rx_log_frame, test_encrypt_group_data,
    };
    use mc1_codecs::channel_datagram_dedup_key;
    use mc1_codecs::media::{MESH_SEQ_APP_DATA_TYPE, decode_base91};
    use mc1_store::backup::dto::MessagePayloadKind;
    use mc1_store::store::messages::ChannelMessageSaveOutcome;
    use meshcore::{PayloadType, RouteType, calc_transport_code, derive_scope_key};

    let (_dir, store, mut engine) = open_engine();
    let secret = [0x53u8; 16];
    let (g, _, _) = complete_handshake_with_state(
        &mut engine,
        seed_pubkey(0x7B),
        "DgRegionHost",
        14,
        None,
        &[],
        &[(0, "Public".into(), secret)],
        clock(0, 0),
    );
    let img_dg = encode_channel_app_data_envelope(&[0x14, 0x11, 0, 0, 0, 1, 0x8F], "Alice");
    let mut seq_app = vec![0x44];
    seq_app.extend_from_slice(&0u32.to_le_bytes());
    seq_app.extend_from_slice(&decode_base91("#fKAyc7W0pXd1Em&+\"uJPY\"").unwrap());
    let seq_dg = encode_channel_app_data_envelope(&seq_app, "Bob");

    let region_name = "#Cascadia";
    let scope_key = derive_scope_key(region_name).unwrap();
    let make_tc_flood_log = |data_type: u16, dg: &[u8], path: &[u8]| {
        let pkt = test_encrypt_group_data(&secret, data_type, dg);
        let code0 = calc_transport_code(&scope_key, PayloadType::GroupData.as_byte(), &pkt);
        let hdr = (RouteType::TcFlood.as_byte() & 0x03)
            | ((PayloadType::GroupData.as_byte() & 0x0F) << 2);
        let mut raw = Vec::new();
        raw.push(hdr);
        raw.extend_from_slice(&code0.to_le_bytes());
        raw.extend_from_slice(&[0u8, 0u8]);
        raw.push(path.len() as u8);
        raw.extend_from_slice(path);
        raw.extend_from_slice(&pkt);
        rx_log_frame(20, -75, &raw)
    };

    let img_frame = channel_data_frame(12, 0, 0, MCO_IMAGE_APP_DATA_TYPE, &img_dg);
    let seq_frame = channel_data_frame(10, 0, 0, MESH_SEQ_APP_DATA_TYPE, &seq_dg);

    let fx_img1 = rx(&mut engine, g, img_frame.clone(), clock(1_000, 10));
    let img_id = fx_img1
        .iter()
        .find_map(|e| match e {
            EngineEffect::Push(mc1_app::PushEvent::InboundMessageCommitted {
                message_id, ..
            }) => Some(*message_id),
            _ => None,
        })
        .expect("McoImage datagram must commit");
    let fx_seq1 = rx(&mut engine, g, seq_frame.clone(), clock(1_100, 11));
    let seq_id = fx_seq1
        .iter()
        .find_map(|e| match e {
            EngineEffect::Push(mc1_app::PushEvent::InboundMessageCommitted {
                message_id, ..
            }) => Some(*message_id),
            _ => None,
        })
        .expect("clockless MeshSeq datagram must commit");

    let img_msg = store.fetch_message(img_id).unwrap().unwrap();
    assert_eq!(img_msg.payload_kind, MessagePayloadKind::McoImage);
    assert!(img_msg.text.is_empty());
    assert_eq!(img_msg.media_blob.as_deref(), Some(img_dg.as_slice()));
    assert!(!img_msg.has_wire_send_time);
    assert_eq!(
        img_msg.deduplication_key.as_deref(),
        Some(channel_datagram_dedup_key(&secret, MCO_IMAGE_APP_DATA_TYPE, &img_dg).as_str())
    );

    let seq_msg = store.fetch_message(seq_id).unwrap().unwrap();
    assert_eq!(seq_msg.payload_kind, MessagePayloadKind::MeshSeq);
    assert!(seq_msg.text.is_empty());
    assert_eq!(seq_msg.media_blob.as_deref(), Some(seq_dg.as_slice()));
    assert!(!seq_msg.has_wire_send_time);
    assert_eq!(
        seq_msg.deduplication_key.as_deref(),
        Some(channel_datagram_dedup_key(&secret, MESH_SEQ_APP_DATA_TYPE, &seq_dg).as_str())
    );

    // Positive store duplicate witness for both binary payloads.
    let mut dup_img = img_msg.clone();
    dup_img.id = seed_uuid(6201);
    assert_eq!(
        store
            .save_received_channel_message(&dup_img, false)
            .unwrap(),
        ChannelMessageSaveOutcome::Duplicate(img_id)
    );
    let mut dup_seq = seq_msg.clone();
    dup_seq.id = seed_uuid(6202);
    assert_eq!(
        store
            .save_received_channel_message(&dup_seq, false)
            .unwrap(),
        ChannelMessageSaveOutcome::Duplicate(seq_id)
    );

    // Deliver TcFlood RX logs (before #Cascadia is known) + extra paths, then duplicate flood arrivals.
    let _ = rx(
        &mut engine,
        g,
        make_tc_flood_log(MCO_IMAGE_APP_DATA_TYPE, &img_dg, &[0xA1]),
        clock(1_200, 12),
    );
    let _ = rx(
        &mut engine,
        g,
        make_tc_flood_log(MCO_IMAGE_APP_DATA_TYPE, &img_dg, &[0xA2, 0xA3]),
        clock(1_300, 13),
    );
    let fx_img_dup = rx(&mut engine, g, img_frame, clock(1_400, 14));
    assert!(!committed(&fx_img_dup));
    assert_eq!(
        store.fetch_message(img_id).unwrap().unwrap().path_nodes,
        Some(vec![0xA1])
    );
    assert_eq!(store.fetch_message_repeats(img_id).unwrap().len(), 1);
    assert_eq!(
        store.fetch_message_repeats(img_id).unwrap()[0].path_nodes,
        vec![0xA2, 0xA3]
    );

    let _ = rx(
        &mut engine,
        g,
        make_tc_flood_log(MESH_SEQ_APP_DATA_TYPE, &seq_dg, &[0xB1]),
        clock(1_500, 15),
    );
    let _ = rx(
        &mut engine,
        g,
        make_tc_flood_log(MESH_SEQ_APP_DATA_TYPE, &seq_dg, &[0xB2, 0xB3]),
        clock(1_600, 16),
    );
    let fx_seq_dup = rx(&mut engine, g, seq_frame, clock(1_700, 17));
    assert!(!committed(&fx_seq_dup));
    assert_eq!(
        store.fetch_message(seq_id).unwrap().unwrap().path_nodes,
        Some(vec![0xB1])
    );
    assert_eq!(store.fetch_message_repeats(seq_id).unwrap().len(), 1);
    assert_eq!(
        store.fetch_message_repeats(seq_id).unwrap()[0].path_nodes,
        vec![0xB2, 0xB3]
    );

    assert_eq!(
        store.fetch_message(img_id).unwrap().unwrap().region_scope,
        None,
        "positive witness: region_scope starts unset before UpdateKnownRegions"
    );
    assert_eq!(
        store.fetch_message(seq_id).unwrap().unwrap().region_scope,
        None
    );

    let fx_regions = engine
        .step(
            EngineInput::UpdateKnownRegions {
                regions: vec![region_name.to_owned()],
            },
            clock(2_000, 20),
        )
        .unwrap();
    let updated_ids: Vec<UuidBytes> = fx_regions
        .iter()
        .find_map(|e| match e {
            EngineEffect::Push(mc1_app::PushEvent::MessagesRegionUpdated(ids)) => Some(ids.clone()),
            _ => None,
        })
        .expect("TcFlood region backfill must emit MessagesRegionUpdated");
    assert!(updated_ids.contains(&img_id));
    assert!(updated_ids.contains(&seq_id));

    for id in [img_id, seq_id] {
        let m = store.fetch_message(id).unwrap().unwrap();
        assert_eq!(m.region_scope.as_deref(), Some(region_name));
        assert_eq!(m.region_scope_matches, vec![region_name.to_owned()]);
        assert_eq!(m.route_type, Some(RouteType::TcFlood.as_byte()));
    }
}

#[test]
fn inbound_messages_use_received_status_and_normalized_channel_sender_matching() {
    use mc1_codecs::reactions::compute_mco_reaction_hash;
    use mc1_store::backup::dto::{BlockedChannelSenderDto, MessageStatus, RoomMessageStatus};
    use mc1_store::codec::uuid_v5::{
        derive_message_id, derive_reaction_id, derive_room_message_id,
    };

    let mut fx = setup();
    let radio_id = fx.engine.active().unwrap().radio_id().unwrap().0;
    let ch_id = fx
        .store
        .fetch_channel_by_index(radio_id, 1)
        .unwrap()
        .unwrap()
        .id;

    let alice_pfx: [u8; 6] = fx
        .store
        .fetch_contact_without_avatar_by_id(fx.alice_id)
        .unwrap()
        .unwrap()
        .public_key[..6]
        .try_into()
        .unwrap();
    let fx_dm = rx(
        &mut fx.engine,
        fx.g,
        contact_message_frame(alice_pfx, 0, 0x00, FIXED_EPOCH + 100, None, "hello dm"),
        clock(200, 100),
    );
    let dm_event_id = fx_dm
        .iter()
        .find_map(|e| match e {
            EngineEffect::Push(mc1_app::PushEvent::InboundMessageCommitted {
                message_id, ..
            }) => Some(*message_id),
            _ => None,
        })
        .unwrap();
    let dm = fx
        .store
        .fetch_dm_message_window(radio_id, fx.alice_id, None, 10)
        .unwrap()
        .messages
        .pop()
        .unwrap();
    assert_eq!(dm.status, MessageStatus::Received);
    assert!(dm.admitted_seq > 0);
    assert_eq!(dm_event_id, dm.id);
    assert_eq!(
        dm.id,
        derive_message_id(&radio_id, dm.deduplication_key.as_deref().unwrap())
    );

    let fx_own = rx(
        &mut fx.engine,
        fx.g,
        channel_message_frame(1, 0, 0, FIXED_EPOCH + 101, "  RADIO : ping @[Radio]"),
        clock(210, 101),
    );
    let ch_event_id = fx_own
        .iter()
        .find_map(|e| match e {
            EngineEffect::Push(mc1_app::PushEvent::InboundMessageCommitted {
                message_id, ..
            }) => Some(*message_id),
            _ => None,
        })
        .unwrap();
    let ch_msg = fx
        .store
        .fetch_channel_message_window(radio_id, ch_id, None, 10)
        .unwrap()
        .messages
        .pop()
        .unwrap();
    assert_eq!(ch_msg.status, MessageStatus::Received);
    assert!(ch_msg.admitted_seq > dm.admitted_seq);
    assert!(!ch_msg.contains_self_mention);
    assert_eq!(ch_event_id, ch_msg.id);
    assert_eq!(
        ch_msg.id,
        derive_message_id(&radio_id, ch_msg.deduplication_key.as_deref().unwrap())
    );

    fx.store
        .save_blocked_channel_sender(&BlockedChannelSenderDto {
            id: seed_uuid(9191),
            radio_id,
            name: "SpamBot".into(),
            blocked_at_ms: i64::from(FIXED_EPOCH) * 1_000,
        })
        .unwrap();
    let _ = fx
        .engine
        .step(EngineInput::RefreshBlockedNames, clock(215, 102))
        .unwrap();
    let fx_blocked = rx(
        &mut fx.engine,
        fx.g,
        channel_message_frame(1, 0, 0, FIXED_EPOCH + 103, " spambot : dropped"),
        clock(220, 103),
    );
    assert!(!committed(&fx_blocked));

    let room_pfx: [u8; 6] = fx.room_pk[..6].try_into().unwrap();
    let other_author: [u8; 4] = [0xAA, 0xBB, 0xCC, 0xDD];
    let fx_room = rx(
        &mut fx.engine,
        fx.g,
        contact_message_frame(
            room_pfx,
            0,
            0x02,
            FIXED_EPOCH + 104,
            Some(other_author),
            "room hi",
        ),
        clock(230, 104),
    );
    let room_event_id = fx_room
        .iter()
        .find_map(|e| match e {
            EngineEffect::Push(mc1_app::PushEvent::RoomMessageCommitted { message_id, .. }) => {
                Some(*message_id)
            }
            _ => None,
        })
        .unwrap();
    let room_msg = fx
        .store
        .fetch_room_messages_for_radio(radio_id, fx.room_id, Some(10), None)
        .unwrap()
        .pop()
        .unwrap();
    assert_eq!(room_msg.status, RoomMessageStatus::Received);
    assert!(room_msg.admitted_seq > ch_msg.admitted_seq);
    assert_eq!(room_event_id, room_msg.id);
    assert_eq!(
        room_msg.id,
        derive_room_message_id(&fx.room_id, &room_msg.deduplication_key)
    );

    let delayed_ts = FIXED_EPOCH + 106;
    let mco_wire = format!(
        "r:{}:00",
        compute_mco_reaction_hash(delayed_ts, None, "delayed mco")
    );
    let fx_early_mco = rx(
        &mut fx.engine,
        fx.g,
        contact_message_frame(alice_pfx, 0, 0x00, FIXED_EPOCH + 105, None, &mco_wire),
        clock(240, 105),
    );
    assert!(!fx_early_mco.iter().any(|e| matches!(
        e,
        EngineEffect::Push(mc1_app::PushEvent::ReactionCommitted { .. })
    )));
    let fx_delayed_dm = rx(
        &mut fx.engine,
        fx.g,
        contact_message_frame(alice_pfx, 0, 0x00, delayed_ts, None, "delayed mco"),
        clock(250, 106),
    );
    let delayed_dm_id = fx_delayed_dm
        .iter()
        .find_map(|e| match e {
            EngineEffect::Push(mc1_app::PushEvent::InboundMessageCommitted {
                message_id, ..
            }) => Some(*message_id),
            _ => None,
        })
        .unwrap();
    assert!(fx_delayed_dm.iter().any(|e| matches!(
        e,
        EngineEffect::Push(mc1_app::PushEvent::ReactionCommitted {
            message_id,
            ..
        }) if *message_id == delayed_dm_id
    )));
    let rxns = fx.store.fetch_reactions(delayed_dm_id, 10).unwrap();
    assert_eq!(rxns.len(), 1);
    assert_eq!(
        rxns[0].id,
        derive_reaction_id(&delayed_dm_id, "Alice", &rxns[0].emoji)
    );
}

#[test]
fn live_channel_receive_while_viewing_advances_watermark_clears_reminder_and_survives_backup_merge()
{
    use crate::common::raw::complete_handshake_with_state;
    use mc1_codecs::ChannelSlotIndex;
    use mc1_store::backup::commit::commit_staged_backup;
    use mc1_store::backup::dto::{MessageDto, MessageStatus};
    use mc1_store::backup::export::{ExportMetadata, export_backup_to_path};
    use mc1_store::backup::stage::{BackupSource, stage_backup};
    use mc1_store::channel_slots::{ChannelBatchSyncPlan, ChannelSlotUpsert};
    use mc1_store::db::StoragePaths;
    use mc1_store::store::messages::MESSAGE_DIRECTION_INCOMING;
    use std::sync::atomic::AtomicBool;

    let (dir, store, mut engine) = open_engine();
    let radio_pk = seed_pubkey(0x7D);
    let ch_secret = [0x61u8; 16];
    let (g, _, _) = complete_handshake_with_state(
        &mut engine,
        radio_pk,
        "ViewerHost",
        14,
        None,
        &[],
        &[(0, "Public".into(), ch_secret)],
        clock(0, 0),
    );
    let radio_id = engine.active().unwrap().radio_id().unwrap().0;
    let ch_id = store
        .fetch_channel_by_index(radio_id, 0)
        .unwrap()
        .unwrap()
        .id;

    store.set_channel_read_state(ch_id, false).unwrap();
    let before = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert!(before.has_unread_reminder);
    assert_eq!(
        store
            .resolve_legacy_channel_read_watermark(&before)
            .unwrap(),
        None
    );
    assert_eq!(before.last_read_message_id, None);
    assert_eq!(before.unread_count, 0);

    let _ = engine
        .step(
            EngineInput::SetActiveConversation {
                contact_id: None,
                channel_id: Some(ch_id),
            },
            clock(100, 1),
        )
        .unwrap();

    let fx_txt = rx(
        &mut engine,
        g,
        channel_message_frame(0, 0, 0, FIXED_EPOCH + 10, "Alice: ping @[ViewerHost]"),
        clock(200, 10),
    );
    assert!(committed(&fx_txt));
    let txt_msg = store
        .fetch_channel_message_window(radio_id, ch_id, None, 10)
        .unwrap()
        .messages
        .pop()
        .unwrap();
    assert!(txt_msg.contains_self_mention);
    let after_txt = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert_eq!(
        store
            .resolve_legacy_channel_read_watermark(&after_txt)
            .unwrap(),
        Some(txt_msg.admitted_seq)
    );
    assert_eq!(after_txt.last_read_message_id, Some(txt_msg.id));
    assert!(!after_txt.has_unread_reminder);
    assert_eq!(after_txt.unread_count, 0);
    assert_eq!(after_txt.unread_mention_count, 0);

    store.set_channel_read_state(ch_id, false).unwrap();
    assert!(
        store
            .fetch_channel_by_id(ch_id)
            .unwrap()
            .unwrap()
            .has_unread_reminder
    );

    let img_dg = encode_channel_app_data_envelope(&[0x14, 0x11, 0, 0, 0, 1, 0x8F], "Alice");
    let fx_dg = rx(
        &mut engine,
        g,
        channel_data_frame(12, 0, 0, MCO_IMAGE_APP_DATA_TYPE, &img_dg),
        clock(300, 20),
    );
    assert!(committed(&fx_dg));
    let dg_id = fx_dg
        .iter()
        .find_map(|e| match e {
            EngineEffect::Push(mc1_app::PushEvent::InboundMessageCommitted {
                message_id, ..
            }) => Some(*message_id),
            _ => None,
        })
        .unwrap();
    let dg_msg = store.fetch_message(dg_id).unwrap().unwrap();
    assert!(dg_msg.admitted_seq > txt_msg.admitted_seq);
    let after_dg = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert_eq!(
        store
            .resolve_legacy_channel_read_watermark(&after_dg)
            .unwrap(),
        Some(dg_msg.admitted_seq)
    );
    assert_eq!(after_dg.last_read_message_id, Some(dg_msg.id));
    assert!(!after_dg.has_unread_reminder);
    assert_eq!(after_dg.unread_count, 0);
    assert_eq!(after_dg.unread_mention_count, 0);

    let _ = engine
        .step(
            EngineInput::SetActiveConversation {
                contact_id: None,
                channel_id: None,
            },
            clock(350, 25),
        )
        .unwrap();

    let fx_unread = rx(
        &mut engine,
        g,
        channel_message_frame(0, 0, 0, FIXED_EPOCH + 30, "Bob: later @[ViewerHost]"),
        clock(400, 30),
    );
    assert!(committed(&fx_unread));
    let unread_id = fx_unread
        .iter()
        .find_map(|e| match e {
            EngineEffect::Push(mc1_app::PushEvent::InboundMessageCommitted {
                message_id, ..
            }) => Some(*message_id),
            _ => None,
        })
        .unwrap();
    let unread_msg = store.fetch_message(unread_id).unwrap().unwrap();
    assert!(unread_msg.admitted_seq > dg_msg.admitted_seq);
    let after_unread = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert_eq!(
        store
            .resolve_legacy_channel_read_watermark(&after_unread)
            .unwrap(),
        Some(dg_msg.admitted_seq)
    );
    assert_eq!(after_unread.last_read_message_id, Some(dg_msg.id));
    assert_eq!(after_unread.unread_count, 1);
    assert_eq!(after_unread.unread_mention_count, 1);

    let peer_dir = dir.path().join("peer");
    let peer_store = SqliteStore::open(StoragePaths::with_single_dir(&peer_dir)).unwrap();
    let mut peer_dev = store.fetch_device_by_radio_id(radio_id).unwrap().unwrap();
    let peer_rid = seed_uuid(9770);
    peer_dev.radio_id = peer_rid;
    peer_store.save_device(&peer_dev).unwrap();
    let peer_ch_id = peer_store
        .apply_channel_batch_sync_plan(
            peer_rid,
            &ChannelBatchSyncPlan {
                upserts: vec![ChannelSlotUpsert::InsertNew {
                    slot: ChannelSlotIndex(0),
                    name: "Public".into(),
                    secret: meshcore::Secret::new(ch_secret),
                }],
                deletions: vec![],
                message_wipes: vec![],
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap()[0]
        .id
        .0;
    let foreign_msg = MessageDto {
        admitted_seq: 0,
        id: seed_uuid(9771),
        radio_id: peer_rid,
        contact_id: None,
        channel_id: Some(peer_ch_id),
        text: "Carol: from backup".into(),
        timestamp: FIXED_EPOCH + 40,
        created_at_ms: i64::from(FIXED_EPOCH + 40) * 1_000,
        sort_date_ms: i64::from(FIXED_EPOCH + 40) * 1_000,
        direction: MESSAGE_DIRECTION_INCOMING,
        status: MessageStatus::Received,
        text_type: 0,
        ack_code: None,
        path_length: 0,
        snr: None,
        rssi: None,
        path_nodes: None,
        sender_key_prefix: None,
        sender_node_name: Some("Carol".into()),
        reply_to_id: None,
        round_trip_time: None,
        heard_repeats: 0,
        send_count: 0,
        retry_attempt: 0,
        max_retry_attempts: 0,
        deduplication_key: None,
        link_preview_url: None,
        link_preview_title: None,
        link_preview_image_data: None,
        link_preview_icon_data: None,
        link_preview_fetched: false,
        contains_self_mention: false,
        mention_seen: false,
        failure_seen: false,
        timestamp_corrected: false,
        sender_timestamp: None,
        reaction_summary: None,
        route_type: None,
        region_scope: None,
        region_scope_matches: vec![],
        transport_raw_value: Some(0),
        payload_kind: mc1_store::backup::dto::MessagePayloadKind::Text,
        media_blob: None,
        media_sha256: None,
        has_wire_send_time: true,
        has_inline_media: false,
        updated_at_ms: 0,
    };
    assert_eq!(
        peer_store
            .save_received_channel_message(&foreign_msg, false)
            .unwrap(),
        mc1_store::store::messages::ChannelMessageSaveOutcome::Saved
    );

    let backup_path = dir.path().join("peer.mc1backup");
    let cancel = AtomicBool::new(false);
    export_backup_to_path(
        &peer_store,
        &backup_path,
        &ExportMetadata {
            export_date: f64::from(FIXED_EPOCH + 50),
            app_version: "2.0.0".into(),
            app_build: "1".into(),
            user_defaults: None,
        },
        &cancel,
    )
    .unwrap();
    let staged = stage_backup(BackupSource::Path(backup_path), dir.path(), &cancel).unwrap();
    commit_staged_backup(&store, staged, FIXED_EPOCH + 50, None, &cancel).unwrap();

    let after_merge = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    let dg_after_merge = store.fetch_message(dg_id).unwrap().unwrap();
    assert_eq!(
        store
            .resolve_legacy_channel_read_watermark(&after_merge)
            .unwrap(),
        Some(dg_after_merge.admitted_seq)
    );
    assert_eq!(after_merge.unread_count, 2);
    assert_eq!(after_merge.unread_mention_count, 1);
}
