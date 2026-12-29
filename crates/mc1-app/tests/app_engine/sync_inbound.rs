use crate::common::raw::{
    FIXED_EPOCH, channel_data_frame, channel_message_frame, clock, complete_handshake,
    contact_message_frame, mesh_contact_for, open_engine, rx, seed_pubkey, seed_session_dto,
    seed_uuid,
};
use mc1_app::{AppEngine, EngineEffect, EngineInput};
use mc1_codecs::media::{MCO_IMAGE_APP_DATA_TYPE, encode_channel_app_data_envelope};
use mc1_codecs::{DeviceId, LinkGeneration};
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
    let (g, _, _) = complete_handshake(
        &mut e,
        DeviceId(seed_uuid(6090)),
        seed_pubkey(0x79),
        "RulesHost",
        4,
        None,
        clock(0, 0),
    );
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
                session_id: fx.room_id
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
        .fetch_remote_node_session_by_id(fx.room_id)
        .unwrap()
        .unwrap();
    assert!(fx.engine.is_session_connected(fx.room_id) && r.unread_count == 0);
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
        DeviceId(seed_uuid(6099)),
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

    let pkt = test_encrypt_group_data(&secret, MCO_IMAGE_APP_DATA_TYPE, &dg);
    let pt = i64::from(PayloadType::GroupData.as_byte());
    let save_rx = |id: UuidBytes, path: Vec<u8>, ts: f64| {
        store
            .save_rx_log_entry(RxLogEntryDto {
                id,
                radio_id: rid,
                received_at: ts,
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
                channel_index: Some(0),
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
    save_rx(seed_uuid(6101), vec![0xAA], f64::from(FIXED_EPOCH + 11));
    let fx2 = rx(&mut engine, g, frame.clone(), clock(3_000, 12));
    assert!(!committed(&fx2));
    assert_eq!(
        store.fetch_message(msg_id).unwrap().unwrap().path_nodes,
        Some(vec![0xAA])
    );

    save_rx(
        seed_uuid(6102),
        vec![0xBB, 0xCC],
        f64::from(FIXED_EPOCH + 13),
    );
    let fx3 = rx(&mut engine, g, frame, clock(5_000, 14));
    assert!(!committed(&fx3));
    assert!(fx3.iter().any(|e| matches!(
        e,
        EngineEffect::Push(mc1_app::PushEvent::HeardRepeatRecorded { message_id, count }) if *message_id == msg_id && *count == 1
    )));
    assert_eq!(
        store
            .fetch_channel_message_window(rid, 0, None, 10)
            .unwrap()
            .messages
            .len(),
        1
    );
}
