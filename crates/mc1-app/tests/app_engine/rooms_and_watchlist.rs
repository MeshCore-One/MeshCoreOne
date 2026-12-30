use crate::common::raw::{
    FIXED_EPOCH, ack_writes, ack_writes_collect, assert_engine_invariants, clock,
    contact_message_frame, drive_to_ready_with, login_success_frame, mesh_contact_for,
    message_sent_frame, open_engine, open_engine_with_secrets, rx, rx_ack, seed_pubkey,
    seed_session_dto, seed_uuid, status_payload_bytes,
};
use mc1_app::MeshRequestPriority;
use mc1_app::{
    AppEngine, BinaryQueryRequest, EngineClock, EngineEffect, EngineInput,
    LoginPasswordPersistence, LoginPasswordSource, OpError, PairingOutcome, ROOM_MAX_POST_TEXT_LEN,
    RemoteLoginOutcome, RemoteOpId, SecretString, WatchlistFailureKind, WatchlistRefreshScope,
    WatchlistTargetOutcome, prepare_room_post_text, select_watchlist_targets,
};
use mc1_codecs::{LinkGeneration, PublicKey, RadioId, room_message_dedup_key};
use mc1_store::backup::dto::ContactDto;
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::db::SqliteStore;
use mc1_store::store::NodeStatusMetrics;
use mc1_store::store::rooms::{
    REMOTE_NODE_ROLE_ROOM_SERVER, ROOM_PERMISSION_ADMIN, ROOM_PERMISSION_READ_WRITE,
};
use mc1_store::store::watchlist::zc_vcontact_public_key;
use meshcore::{ContactType, MeshContact};

fn status_push(p6: [u8; 6], mv: u16, up: u32, rx_air: u32) -> Vec<u8> {
    [
        &[0x87, 0x00][..],
        &p6,
        &status_payload_bytes(mv, up, rx_air),
    ]
    .concat()
}
fn telem_push(p6: [u8; 6], lpp: &[u8]) -> Vec<u8> {
    [&[0x8B, 0x00][..], &p6, lpp].concat()
}
fn p6(pk: [u8; 32]) -> [u8; 6] {
    pk[..6].try_into().unwrap()
}
fn p4(pk: [u8; 32]) -> [u8; 4] {
    pk[..4].try_into().unwrap()
}
fn connect_ready(
    e: &mut AppEngine,
    pk: [u8; 32],
    cs: &[MeshContact],
    clk: EngineClock,
) -> (LinkGeneration, RadioId) {
    let chs = vec![(0u8, "Public".to_owned(), [0u8; 16])];
    let (g, _, _, _) = drive_to_ready_with(e, pk, "MyRadio", 12, "SimModel", None, cs, &chs, clk);
    (g, e.active().unwrap().radio_id().unwrap())
}
fn sent_frame(e: &mut AppEngine, g: LinkGeneration, ack: [u8; 4], clk: EngineClock) {
    let _ = rx_ack(e, g, message_sent_frame(0, ack, 4_000), clk);
}
fn sent_op(e: &mut AppEngine, effs: &[EngineEffect], clk: EngineClock) -> u8 {
    ack_writes_collect(e, effs, clk, &mut Vec::new())[0].2[0]
}
fn start_wl(
    e: &mut AppEngine,
    scope: WatchlistRefreshScope,
    clk: EngineClock,
) -> Vec<EngineEffect> {
    e.step(EngineInput::StartWatchlistRefresh { scope }, clk)
        .unwrap()
}
fn unread(s: &SqliteStore, sid: UuidBytes) -> i64 {
    s.fetch_room_membership_by_id(sid)
        .unwrap()
        .unwrap()
        .unread_count
}
fn room_conn(e: &AppEngine, rid: RadioId, sid: UuidBytes) -> bool {
    e.is_room_membership_connected(rid, sid)
}
fn contact_dto(
    id: UuidBytes,
    radio_id: UuidBytes,
    pk: [u8; 32],
    name: &str,
    nickname: Option<String>,
    type_raw_value: u8,
    is_my: bool,
) -> ContactDto {
    ContactDto {
        id,
        radio_id,
        public_key: pk.to_vec(),
        name: name.into(),
        nickname,
        node_type: mc1_store::ContactNodeType::from_byte(type_raw_value),
        flags: 0,
        out_path_length: 0,
        out_path: Vec::new(),
        last_advert_timestamp: FIXED_EPOCH,
        latitude: 0.0,
        longitude: 0.0,
        rf_last_modified_secs: FIXED_EPOCH,
        is_blocked: false,
        is_muted: false,
        is_favorite: is_my,
        is_my_node: is_my,
        is_pinned: false,
        is_virtual_local_cli: false,
        last_heard_timestamp: None,
        my_node_firmware_version: None,
        last_message_date_ms: None,
        unread_count: 0,
        unread_mention_count: 0,
        ocv_preset: None,
        custom_ocv_array_string: None,
        avatar_image_data: None,
        avatar_sha256: None,
        avatar_updated_at_ms: None,
        has_avatar: false,
        has_unread_reminder: false,
        last_read_message_id: None,
        last_read_sort_date_ms: None,
        user_updated_at_ms: 0,
    }
}

#[test]
fn room_server_inbound_posts_dedup_and_unread_accounting() {
    assert_eq!(
        room_message_dedup_key(FIXED_EPOCH, &[0xAA, 0xBB, 0xCC, 0xDD], "hello"),
        room_message_dedup_key(FIXED_EPOCH, &[0xAA, 0xBB, 0xCC, 0xDD], "hello")
    );
    assert_ne!(
        room_message_dedup_key(FIXED_EPOCH, &[0xAA, 0xBB, 0xCC, 0xDD], "hello"),
        room_message_dedup_key(FIXED_EPOCH + 1, &[0xAA, 0xBB, 0xCC, 0xDD], "hello")
    );
    assert_eq!(
        prepare_room_post_text("hello room"),
        Ok(String::from("hello room"))
    );
    let exact_utf8 = format!("{}{}", "a".repeat(ROOM_MAX_POST_TEXT_LEN - 4), "🚒");
    assert_eq!(exact_utf8.len(), ROOM_MAX_POST_TEXT_LEN);
    assert_eq!(prepare_room_post_text(&exact_utf8), Ok(exact_utf8));
    let over_utf8 = format!("{}{}", "a".repeat(ROOM_MAX_POST_TEXT_LEN - 3), "🚒");
    assert_eq!(
        prepare_room_post_text(&over_utf8),
        Err(OpError::MessageTooLong)
    );

    let (_d, store, mut e) = open_engine();
    let (self_pk, room_pk, alice_pk, sid) = (
        seed_pubkey(0x11),
        seed_pubkey(0x33),
        seed_pubkey(0xAA),
        seed_uuid(3102),
    );
    let cs = [
        mesh_contact_for(room_pk, "TownRoom", ContactType::Room, 1, vec![0x44], 0),
        mesh_contact_for(alice_pk, "Alice", ContactType::Chat, 0, vec![], 0),
    ];
    let (g, rid) = connect_ready(&mut e, self_pk, &cs, clock(1_000, 0));
    seed_session_dto(
        &store,
        sid,
        rid,
        room_pk,
        "TownRoom",
        REMOTE_NODE_ROLE_ROOM_SERVER,
        false,
        ROOM_PERMISSION_READ_WRITE,
        0,
        2,
    );
    let (rp, aa, sa) = (p6(room_pk), p4(alice_pk), p4(self_pk));

    let e1 = rx(
        &mut e,
        g,
        contact_message_frame(rp, 1, 0x02, FIXED_EPOCH + 10, Some(aa), "hello from alice"),
        clock(2_000, 10),
    );
    assert!(e1.iter().any(
        |x| matches!(x, EngineEffect::Push(mc1_app::PushEvent::RoomConnectionRecovered { room_membership_id }) if *room_membership_id == sid)
    ));
    let m1 = e1
        .iter()
        .find_map(|x| match x {
            EngineEffect::Push(mc1_app::PushEvent::RoomMessageCommitted { message_id, .. }) => {
                Some(*message_id)
            }
            _ => None,
        })
        .expect("saved room row");
    let row1 = store.fetch_room_message(m1).unwrap().unwrap();
    assert_eq!(row1.text, "hello from alice");
    assert_eq!(
        row1.author,
        mc1_store::backup::dto::RoomPostAuthor::Remote { prefix: Some(aa) }
    );
    assert_eq!(row1.author_name.as_deref(), Some("Alice"));
    assert!(!row1.is_from_self());
    assert_eq!(unread(&store, sid), 1);

    let e2 = rx(
        &mut e,
        g,
        contact_message_frame(rp, 1, 0x02, FIXED_EPOCH + 20, Some(sa), "my echo"),
        clock(3_000, 20),
    );
    let m2 = e2
        .iter()
        .find_map(|x| match x {
            EngineEffect::Push(mc1_app::PushEvent::RoomMessageCommitted {
                message_id,
                is_from_self: true,
                ..
            }) => Some(*message_id),
            _ => None,
        })
        .expect("saved self room echo");
    let row2 = store.fetch_room_message(m2).unwrap().unwrap();
    assert_eq!(
        row2.author,
        mc1_store::backup::dto::RoomPostAuthor::SelfLocal
    );
    assert_eq!(row2.author_name, None);
    assert_eq!(unread(&store, sid), 1);

    e.mark_room_membership_disconnected(rid, sid);
    assert!(!room_conn(&e, rid, sid));
    let e3 = rx(
        &mut e,
        g,
        contact_message_frame(rp, 1, 0x02, FIXED_EPOCH + 10, Some(aa), "hello from alice"),
        clock(4_000, 21),
    );
    assert!(e3.iter().any(
        |x| matches!(x, EngineEffect::Push(mc1_app::PushEvent::RoomConnectionRecovered { room_membership_id }) if *room_membership_id == sid)
    ));
    assert_eq!(
        store
            .fetch_room_messages_for_radio(rid.0, sid, Some(10), None)
            .unwrap()
            .len(),
        2,
        "duplicate room post must not insert a second row"
    );

    let _ = rx(
        &mut e,
        g,
        contact_message_frame(rp, 1, 0x02, FIXED_EPOCH + 15, Some(aa), "older note"),
        clock(5_000, 22),
    );
    let ss = store.fetch_room_membership_by_id(sid).unwrap().unwrap();
    assert_eq!(ss.last_sync_timestamp, FIXED_EPOCH + 20);
    assert_eq!(ss.unread_count, 2);

    let _ = e
        .step(
            EngineInput::SetActiveRoomMembership {
                room_membership_id: Some(sid),
            },
            clock(6_000, 25),
        )
        .unwrap();
    store.reset_room_unread_count(sid).unwrap();
    let u0 = unread(&store, sid);
    let _ = rx(
        &mut e,
        g,
        contact_message_frame(
            rp,
            1,
            0x02,
            FIXED_EPOCH + 18,
            Some(aa),
            "fg active room post",
        ),
        clock(6_200, 25),
    );
    assert_eq!(unread(&store, sid), u0);
    let _ = e
        .step(EngineInput::AppDidEnterBackground, clock(6_300, 25))
        .unwrap();
    let _ = rx(
        &mut e,
        g,
        contact_message_frame(
            rp,
            1,
            0x02,
            FIXED_EPOCH + 19,
            Some(aa),
            "bg active room post",
        ),
        clock(6_400, 25),
    );
    assert_eq!(unread(&store, sid), u0 + 1);
    assert_engine_invariants(&e, &store, None, "room lifecycle end");
}

#[test]
fn watchlist_refresh_preemption_device_locked_and_erase() {
    let (sort_rid, sort_self) = (seed_uuid(4001), seed_pubkey(0x71));
    let vpk = zc_vcontact_public_key(&sort_self).unwrap();
    let (id_rep_b, id_rep_a, id_comp, id_vc, id_non_my) = (
        seed_uuid(4011),
        seed_uuid(4012),
        seed_uuid(4013),
        seed_uuid(4014),
        seed_uuid(4015),
    );
    let cs = vec![
        contact_dto(id_rep_b, sort_rid, seed_pubkey(0x80), "Zulu", None, 2, true),
        contact_dto(
            id_rep_a,
            sort_rid,
            seed_pubkey(0x81),
            "Alpha",
            Some("A-Nick".into()),
            2,
            true,
        ),
        contact_dto(id_comp, sort_rid, seed_pubkey(0x82), "Buddy", None, 1, true),
        contact_dto(id_vc, sort_rid, vpk, "VContact", None, 1, true),
        contact_dto(
            id_non_my,
            sort_rid,
            seed_pubkey(0x83),
            "Ignored",
            None,
            2,
            false,
        ),
    ];
    let act: Vec<UuidBytes> = select_watchlist_targets(
        cs,
        sort_rid,
        Some(&sort_self),
        WatchlistRefreshScope::All,
        &[],
    )
    .iter()
    .map(|c| c.id)
    .collect();
    assert_eq!(act, vec![id_rep_a, id_rep_b, id_comp]);

    let (_d, store, secrets, mut e) = open_engine_with_secrets();
    let (self_pk, r1, r2, cp) = (
        seed_pubkey(0x31),
        seed_pubkey(0x61),
        seed_pubkey(0x62),
        seed_pubkey(0x63),
    );
    let mcs = [
        mesh_contact_for(r1, "AlphaRep", ContactType::Repeater, 1, vec![0x12], 1),
        mesh_contact_for(r2, "BetaRep", ContactType::Repeater, 1, vec![0x13], 1),
        mesh_contact_for(cp, "CompOne", ContactType::Chat, 0, vec![], 1),
    ];
    let (g, rid) = connect_ready(&mut e, self_pk, &mcs, clock(1_000, 0));
    let cid = |pk: &[u8; 32]| {
        store
            .fetch_contact_without_avatar_by_public_key(rid.0, pk)
            .unwrap()
            .unwrap()
            .id
    };
    let (c1, c2, cc) = (cid(&r1), cid(&r2), cid(&cp));
    for c in [c1, c2, cc] {
        store.update_watchlist_membership(c, rid.0, true).unwrap();
    }

    secrets.set_locked(true);
    let el = start_wl(&mut e, WatchlistRefreshScope::All, clock(2_000, 10));
    assert_eq!(sent_op(&mut e, &el, clock(2_100, 10)), 0x27);
    for c in [c1, c2] {
        assert!(el.iter().any(|x| matches!(x, EngineEffect::Push(mc1_app::PushEvent::WatchlistTargetCompleted { contact_id, outcome: WatchlistTargetOutcome::Failed(WatchlistFailureKind::DeviceLocked), .. }) if *contact_id == c)));
    }
    sent_frame(&mut e, g, [0x10, 0x20, 0x30, 0x40], clock(2_150, 10));
    let ec = rx(
        &mut e,
        g,
        telem_push(p6(cp), &[0x01, 0x74, 0x01, 0x81]),
        clock(2_200, 10),
    );
    assert!(ec.iter().any(|x| matches!(x, EngineEffect::Push(mc1_app::PushEvent::WatchlistTargetCompleted { contact_id, outcome: WatchlistTargetOutcome::Succeeded, completed: 3, total: 3, .. }) if *contact_id == cc)));
    assert!(ec.iter().any(|x| matches!(
        x,
        EngineEffect::Push(mc1_app::PushEvent::WatchlistRefreshFinished {
            cancelled: false,
            completed: 3,
            total: 3,
            ..
        })
    )));
    let cp_snap = store
        .fetch_latest_node_status_snapshot(&cp)
        .unwrap()
        .expect("companion snapshot");
    let cp_entries = cp_snap
        .telemetry_entries
        .expect("companion telemetry entries");
    assert!(
        !cp_entries.is_empty(),
        "companion telemetry snapshot must contain decoded LPP entries"
    );

    secrets.set_locked(false);
    secrets.insert(
        mc1_app::SecretScope::RemoteAdmin,
        PublicKey(r1),
        "repsecret",
    );
    store.update_watchlist_membership(c2, rid.0, false).unwrap();
    let esl = start_wl(&mut e, WatchlistRefreshScope::FailedOnly, clock(3_000, 20));
    ack_writes(&mut e, &esl, clock(3_050, 20));
    sent_frame(&mut e, g, [1, 2, 3, 4], clock(3_100, 20));
    let elg = rx(
        &mut e,
        g,
        login_success_frame(p6(r1), true, ROOM_PERMISSION_ADMIN, 1),
        clock(3_150, 20),
    );
    assert_eq!(sent_op(&mut e, &elg, clock(3_150, 20)), 0x1B);

    let epre = e
        .step(
            EngineInput::BinaryQuery {
                op_id: RemoteOpId(950),
                public_key: PublicKey(r2),
                request: BinaryQueryRequest::Status {
                    contact_type: Some(ContactType::Repeater),
                    priority: MeshRequestPriority::Interactive,
                },
                allow_flood_fallback: false,
            },
            clock(3_180, 20),
        )
        .unwrap();
    assert!(epre.iter().any(|x| matches!(
        x,
        EngineEffect::Push(mc1_app::PushEvent::WatchlistTargetCompleted {
            contact_id,
            outcome: WatchlistTargetOutcome::Cancelled,
            ..
        }) if *contact_id == c1
    )));
    assert!(epre.iter().any(|x| matches!(
        x,
        EngineEffect::Push(mc1_app::PushEvent::WatchlistRefreshFinished {
            cancelled: false,
            completed: 1,
            total: 1,
            ..
        })
    )));
    let promoted = rx(
        &mut e,
        g,
        message_sent_frame(0, [0xBB, 1, 2, 3], 4_000),
        clock(3_200, 20),
    );
    assert_eq!(
        ack_writes(&mut e, &promoted, clock(3_200, 20))[0].2[0],
        0x1B
    );
    sent_frame(&mut e, g, [0xAA, 1, 2, 3], clock(3_300, 20));
    let eint = rx(
        &mut e,
        g,
        status_push(p6(r2), 4000, 100, 5),
        clock(3_350, 20),
    );
    assert!(eint.iter().any(|x| matches!(
        x,
        EngineEffect::Op(mc1_app::OpCompletion::RemoteAdminCompleted {
            op_id: RemoteOpId(950),
            result: Ok(mc1_app::RemoteAdminOutput::Status(st)),
            ..
        }) if st.battery_mv == 4000 && st.uptime == 100 && st.rx_airtime() == 5
    )));
    ack_writes(&mut e, &eint, clock(3_350, 20));

    store.update_watchlist_membership(c1, rid.0, false).unwrap();
    store.update_watchlist_membership(c2, rid.0, true).unwrap();
    store.update_watchlist_membership(cc, rid.0, false).unwrap();
    secrets.insert(
        mc1_app::SecretScope::RemoteAdmin,
        PublicKey(r2),
        "topsecret",
    );
    let login_fx = start_wl(&mut e, WatchlistRefreshScope::All, clock(5_000, 40));
    assert!(
        login_fx.iter().any(|x| matches!(
            x,
            EngineEffect::Transport(mc1_app::TransportDirective::SendFrame { .. })
        )),
        "witness: watchlist login frame emitted after secret load"
    );
    let epu = e
        .step(
            EngineInput::ProtectedDataWillBecomeUnavailable,
            clock(5_060, 40),
        )
        .unwrap();
    assert!(
        epu.iter().any(|x| matches!(
            x,
            EngineEffect::Transport(mc1_app::TransportDirective::CancelWrite { .. })
        )) && store
            .fetch_watchlist_failures(rid.0)
            .unwrap()
            .iter()
            .any(|f| f.contact_id == c2)
    );

    assert!(
        !store
            .fetch_contacts_without_avatars(rid.0)
            .unwrap()
            .is_empty(),
        "contacts pre-condition before radio erase"
    );
    let _ = e
        .step(
            EngineInput::BeginRadioErase {
                radio_id: rid,
                is_factory_reset: false,
            },
            clock(6_000, 50),
        )
        .unwrap();
    let _ = e
        .step(
            EngineInput::PairingRemoved {
                radio_id: rid,
                outcome: PairingOutcome::Removed,
            },
            clock(6_100, 50),
        )
        .unwrap();
    assert!(store.fetch_watchlist_failures(rid.0).unwrap().is_empty());
    assert!(
        store
            .fetch_contacts_without_avatars(rid.0)
            .unwrap()
            .is_empty()
            && store.fetch_room_memberships(rid.0).unwrap().is_empty()
            && store.fetch_remote_admin_targets(rid.0).unwrap().is_empty()
            && store
                .fetch_devices()
                .unwrap()
                .iter()
                .all(|d| d.radio_id != rid.0),
        "radio erase must purge SQLite partition rows"
    );
    assert_engine_invariants(&e, &store, None, "fixture 4 end");
}

#[test]
fn watchlist_failures_persist_across_reopen_and_reconcile_on_newer_snapshot_and_login() {
    use crate::common::raw::{complete_handshake, complete_handshake_with_contacts};
    use mc1_store::db::StoragePaths;
    use mc1_store::store::rooms::REMOTE_NODE_ROLE_REPEATER;
    use meshcore::FLOOD_PATH_LEN_SENTINEL;
    use std::sync::Arc;

    let dir = tempfile::tempdir().unwrap();
    let paths = StoragePaths::with_single_dir(dir.path());
    let store1 = Arc::new(SqliteStore::open(paths.clone()).unwrap());
    let mut e1 = AppEngine::new(Arc::clone(&store1));
    let self_pk = seed_pubkey(0x91);
    let _ = complete_handshake(&mut e1, self_pk, "WL-Persist", 11, None, clock(0, 0));
    let rid = e1.active().unwrap().radio_id().unwrap();

    let (rep_a_pk, rep_b_pk) = (seed_pubkey(0x92), seed_pubkey(0x93));
    let add_rep = |pk: [u8; 32], name: &str, kind: WatchlistFailureKind| {
        let mc = mesh_contact_for(
            pk,
            name,
            ContactType::Repeater,
            FLOOD_PATH_LEN_SENTINEL,
            vec![],
            0,
        );
        let (id, _) = store1.save_contact_from_frame(rid.0, &mc).unwrap();
        store1.update_watchlist_membership(id, rid.0, true).unwrap();
        let _ = store1.save_watchlist_failure(rid.0, id, kind, 100).unwrap();
        id
    };
    let rep_a_id = add_rep(rep_a_pk, "Rep-A", WatchlistFailureKind::NoReply);
    let rep_b_id = add_rep(rep_b_pk, "Rep-B", WatchlistFailureKind::Other);
    assert_eq!(store1.fetch_watchlist_failures(rid.0).unwrap().len(), 2);

    drop((e1, store1));
    let store2 = Arc::new(SqliteStore::open(paths).unwrap());
    let mut e2 = AppEngine::new(Arc::clone(&store2));
    let persisted = store2.fetch_watchlist_failures(rid.0).unwrap();
    let persisted_a = persisted.iter().find(|f| f.contact_id == rep_a_id).unwrap();
    let persisted_b = persisted.iter().find(|f| f.contact_id == rep_b_id).unwrap();
    assert_eq!(
        (persisted_a.kind, persisted_a.failed_at_unix),
        (WatchlistFailureKind::NoReply, 100)
    );
    assert_eq!(persisted_b.kind, WatchlistFailureKind::Other);

    let _ = store2
        .record_node_status_snapshot(
            &rep_a_pk,
            Some(&NodeStatusMetrics {
                battery_millivolts: Some(4100),
                ..NodeStatusMetrics::default()
            }),
            None,
            None,
            None,
            150_000,
        )
        .unwrap();
    let after_snap = store2.fetch_watchlist_failures(rid.0).unwrap();
    assert!(
        !after_snap.iter().any(|f| f.contact_id == rep_a_id)
            && after_snap.iter().any(|f| f.contact_id == rep_b_id)
    );

    store2
        .update_device_last_contact_sync(rid.0, FIXED_EPOCH)
        .unwrap();
    let (g2, _, _) = complete_handshake_with_contacts(
        &mut e2,
        self_pk,
        "WL-Persist",
        11,
        None,
        &[
            mesh_contact_for(
                rep_a_pk,
                "Rep-A",
                ContactType::Repeater,
                FLOOD_PATH_LEN_SENTINEL,
                vec![],
                0,
            ),
            mesh_contact_for(
                rep_b_pk,
                "Rep-B",
                ContactType::Repeater,
                FLOOD_PATH_LEN_SENTINEL,
                vec![],
                0,
            ),
        ],
        clock(1_000, 200),
    );
    assert_eq!(e2.active().unwrap().radio_id(), Some(rid));
    assert!(
        store2
            .fetch_watchlist_failures(rid.0)
            .unwrap()
            .iter()
            .any(|f| f.contact_id == rep_b_id)
    );

    let op_id = RemoteOpId(9250);
    let fx_login = e2
        .step(
            EngineInput::LoginRemoteNode {
                op_id,
                public_key: PublicKey(rep_b_pk),
                role: REMOTE_NODE_ROLE_REPEATER,
                name: "Rep-B".into(),
                password: LoginPasswordSource::Explicit(SecretString::new("pw")),
                password_persistence: LoginPasswordPersistence::PreserveStored,
                require_admin: false,
                priority: MeshRequestPriority::Interactive,
                use_flood_override: false,
            },
            clock(2_000, 210),
        )
        .unwrap();
    let _ = ack_writes(&mut e2, &fx_login, clock(2_000, 210));
    let _ = rx(
        &mut e2,
        g2,
        message_sent_frame(0, [9; 4], 2_000),
        clock(2_050, 210),
    );
    let done = rx(
        &mut e2,
        g2,
        login_success_frame(p6(rep_b_pk), true, ROOM_PERMISSION_ADMIN, 2),
        clock(2_100, 210),
    );
    assert!(done.iter().any(|x| matches!(x, EngineEffect::Op(mc1_app::OpCompletion::RemoteLoginCompleted { op_id: o, result: Ok(RemoteLoginOutcome { is_admin: true, .. }), .. }) if *o == op_id)));
    assert!(done.iter().any(|x| matches!(x, EngineEffect::Push(mc1_app::PushEvent::WatchlistFailuresUpdated { radio_id, failures }) if *radio_id == rid && failures.is_empty())));
    assert!(store2.fetch_watchlist_failures(rid.0).unwrap().is_empty());
}

#[test]
fn watchlist_status_timeout_empty_lpp_and_companion_telemetry_timeout() {
    use crate::common::raw::{complete_handshake_with_contacts, tick};
    use meshcore::{CommandCode, ResponseCode};

    let (_d, store, secrets, mut e) = open_engine_with_secrets();
    let self_pk = seed_pubkey(0x51);
    let (rep_pk, comp_empty_pk, comp_to_pk) =
        (seed_pubkey(0x61), seed_pubkey(0x62), seed_pubkey(0x63));
    secrets.insert(
        mc1_app::SecretScope::RemoteAdmin,
        PublicKey(rep_pk),
        "adminpw",
    );
    let contacts = [
        mesh_contact_for(rep_pk, "SilentRep", ContactType::Repeater, 1, vec![0x11], 1),
        mesh_contact_for(
            comp_empty_pk,
            "EmptyComp",
            ContactType::Chat,
            1,
            vec![0x22],
            1,
        ),
        mesh_contact_for(comp_to_pk, "QuietComp", ContactType::Chat, 1, vec![0x33], 1),
    ];
    let (g, _, _) = complete_handshake_with_contacts(
        &mut e,
        self_pk,
        "TestRadio",
        14,
        None,
        &contacts,
        clock(1_000, 0),
    );
    let rid = e.active().unwrap().radio_id().unwrap();
    let cid = |pk: &[u8; 32]| {
        store
            .fetch_contact_without_avatar_by_public_key(rid.0, pk)
            .unwrap()
            .unwrap()
            .id
    };
    let (rep_id, empty_id, to_id) = (cid(&rep_pk), cid(&comp_empty_pk), cid(&comp_to_pk));
    for id in [rep_id, empty_id, to_id] {
        store.update_watchlist_membership(id, rid.0, true).unwrap();
    }
    let _ = store
        .save_watchlist_failure(rid.0, empty_id, WatchlistFailureKind::NoReply, 50)
        .unwrap();

    let fx1 = e
        .step(
            EngineInput::StartWatchlistRefresh {
                scope: WatchlistRefreshScope::All,
            },
            clock(2_000, 10),
        )
        .unwrap();
    let login_writes = ack_writes(&mut e, &fx1, clock(2_010, 10));
    assert!(
        login_writes
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::SendLogin.as_byte())),
        "witness: SendLogin emitted"
    );
    let _ = rx(
        &mut e,
        g,
        message_sent_frame(0, [1, 2, 3, 4], 4_000),
        clock(2_020, 10),
    );
    let fx_lg = rx(
        &mut e,
        g,
        login_success_frame(p6(rep_pk), true, ROOM_PERMISSION_ADMIN, 2),
        clock(2_050, 10),
    );
    let status_writes = ack_writes(&mut e, &fx_lg, clock(2_050, 10));
    assert!(
        status_writes
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::SendStatusRequest.as_byte())),
        "witness: FetchingStatus SendStatusRequest emitted"
    );
    let _ = rx(
        &mut e,
        g,
        message_sent_frame(0, [5, 6, 7, 8], 2_000),
        clock(2_060, 10),
    );

    let mut all_fx = Vec::new();
    let mut sent_ops = Vec::new();
    let mut t = 2_060u64;
    for _ in 0..8 {
        let Some(dl) = e.next_deadline() else { break };
        t = dl.0;
        let fx = tick(&mut e, clock(t, 10 + (t / 1_000) as u32));
        for (_, _, b) in ack_writes(&mut e, &fx, clock(t, 10 + (t / 1_000) as u32)) {
            if let Some(&op) = b.first() {
                sent_ops.push(op);
            }
        }
        let rep_done = fx.iter().any(|x| {
            matches!(
                x,
                EngineEffect::Push(mc1_app::PushEvent::WatchlistTargetCompleted { contact_id, .. }) if *contact_id == rep_id
            )
        });
        all_fx.extend(fx);
        if rep_done {
            break;
        }
    }
    assert!(
        all_fx.iter().any(|x| matches!(
            x,
            EngineEffect::Push(mc1_app::PushEvent::WatchlistTargetCompleted {
                contact_id,
                outcome: WatchlistTargetOutcome::Failed(WatchlistFailureKind::NoReply),
                ..
            }) if *contact_id == rep_id
        )),
        "FetchingStatus timeout must finish with Failed(NoReply)"
    );
    assert!(
        !sent_ops.contains(&CommandCode::BinaryRequest.as_byte()),
        "FetchingStatus timeout must NOT send RequestOwnerInfo (0x32)"
    );
    assert!(
        !sent_ops.contains(&CommandCode::ResetPath.as_byte()),
        "Watchlist repeater timeout must NOT ResetPath/flood-storm"
    );
    assert!(
        sent_ops.contains(&CommandCode::SendTelemetryReq.as_byte()),
        "witness: companion SendTelemetryReq emitted after repeater failed"
    );

    let _ = rx(
        &mut e,
        g,
        message_sent_frame(0, [9, 10, 11, 12], 2_000),
        clock(t + 10, 30),
    );
    let mut empty_telem = vec![ResponseCode::TelemetryResponse.as_byte(), 0];
    empty_telem.extend_from_slice(&p6(comp_empty_pk));
    let fx_empty = rx(&mut e, g, empty_telem, clock(t + 20, 30));
    assert!(
        fx_empty.iter().any(|x| matches!(
            x,
            EngineEffect::Push(mc1_app::PushEvent::WatchlistTargetCompleted {
                contact_id,
                outcome: WatchlistTargetOutcome::Failed(WatchlistFailureKind::Other),
                ..
            }) if *contact_id == empty_id
        )),
        "empty LPP response must be Failed(Other), never Partial(Battery)"
    );
    assert!(
        store
            .fetch_watchlist_failures(rid.0)
            .unwrap()
            .iter()
            .any(|f| f.contact_id == empty_id && f.kind == WatchlistFailureKind::Other),
        "empty LPP response must preserve/record failure rather than clearing it"
    );

    let to_writes = ack_writes(&mut e, &fx_empty, clock(t + 20, 30));
    assert!(
        to_writes
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::SendTelemetryReq.as_byte())),
        "witness: second companion SendTelemetryReq emitted"
    );
    let _ = rx(
        &mut e,
        g,
        message_sent_frame(0, [13, 14, 15, 16], 2_000),
        clock(t + 30, 30),
    );
    let mut to_ops = Vec::new();
    let mut to_fx = Vec::new();
    for _ in 0..8 {
        let Some(dl) = e.next_deadline() else { break };
        t = dl.0;
        let fx = tick(&mut e, clock(t, 40 + (t / 1_000) as u32));
        for (_, _, b) in ack_writes(&mut e, &fx, clock(t, 40 + (t / 1_000) as u32)) {
            if let Some(&op) = b.first() {
                to_ops.push(op);
            }
        }
        let done = fx.iter().any(|x| {
            matches!(
                x,
                EngineEffect::Push(mc1_app::PushEvent::WatchlistRefreshFinished { .. })
            )
        });
        to_fx.extend(fx);
        if done {
            break;
        }
    }
    assert!(
        to_fx.iter().any(|x| matches!(
            x,
            EngineEffect::Push(mc1_app::PushEvent::WatchlistTargetCompleted {
                contact_id,
                outcome: WatchlistTargetOutcome::Failed(WatchlistFailureKind::NoReply),
                ..
            }) if *contact_id == to_id
        )),
        "companion telemetry timeout must finish Failed(NoReply)"
    );
    assert!(
        !to_ops.contains(&CommandCode::ResetPath.as_byte()),
        "telemetry-disabled companion timeout must NOT ResetPath/flood-storm"
    );
}
