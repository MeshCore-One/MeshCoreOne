use crate::common::raw::{
    FIXED_EPOCH, ack_writes, channel_message_frame, clock, complete_handshake,
    contact_message_frame, ed25519_public_key_from_expanded, err_frame, login_success_frame,
    make_clamped_key64, mesh_contact_for, message_sent_frame, no_more_messages_frame, ok_frame,
    open_engine_with_secrets, rx, seed_device, seed_pubkey, seed_session_dto, seed_uuid,
};
use mc1_app::MeshRequestPriority;
use mc1_app::{
    AppEngine, ClockSyncOutcome, ConnectionPhase, ContactLocalFieldsUpdate, ContactMutationAction,
    ContactOcvConfig, EngineClock, EngineEffect, EngineInput, FieldPatch, LoginPasswordPersistence,
    LoginPasswordSource, MAX_SENSOR_SETTINGS_PAGES, OpCompletion, OpError, PairingOutcome,
    ParsedDefaultScope, PrivateKeyBytes, PushEvent, RegionMutationOutcome, RegionRemoveOutcome,
    RemoteAdvertOutcome, RemoteCliOperation, RemoteCliOutput, RemoteOpId, RepeaterRegionEntry,
    SENSOR_TRUNCATED_BODY_PREFIX_BYTES, SecretScope, SecretString, SensorSetting,
    validate_remote_password_length,
};
use mc1_codecs::{LinkGeneration, PublicKey, RadioId};
use mc1_store::backup::dto::{BluetoothAddress, RadioEndpoint};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::db::SqliteStore;
use mc1_store::store::rooms::{
    REMOTE_NODE_ROLE_REPEATER, REMOTE_NODE_ROLE_ROOM_SERVER, REMOTE_NODE_ROLE_SENSOR,
    ROOM_PERMISSION_ADMIN, ROOM_PERMISSION_GUEST, ROOM_PERMISSION_READ_WRITE,
    RemoteAdminTargetPresentation, RoomMembershipPresentation,
};
use meshcore::{CommandCode, ContactType, FLOOD_PATH_LEN_SENTINEL, ResponseCode};

fn seed_c(
    s: &SqliteStore,
    rid: RadioId,
    pk: [u8; 32],
    name: &str,
    plen: u8,
    path: Vec<u8>,
) -> UuidBytes {
    s.save_contact_from_frame(
        rid.0,
        &mesh_contact_for(pk, name, ContactType::Repeater, plen, path, 0),
    )
    .expect("contact")
    .0
}

fn seed_s(s: &SqliteStore, id: UuidBytes, rid: RadioId, pk: [u8; 32], name: &str, conn: bool) {
    let perm = if conn {
        ROOM_PERMISSION_ADMIN
    } else {
        ROOM_PERMISSION_GUEST
    };
    seed_session_dto(
        s,
        id,
        rid,
        pk,
        name,
        REMOTE_NODE_ROLE_REPEATER,
        conn,
        perm,
        0,
        0,
    );
}

fn connect_ready(
    e: &mut AppEngine,
    pk: [u8; 32],
    name: &str,
    clk: EngineClock,
) -> (LinkGeneration, RadioId) {
    let (g, _, _) = complete_handshake(e, pk, name, 8, None, clk);
    let a = e.active().expect("active");
    assert_eq!(a.phase(), ConnectionPhase::Ready);
    (g, a.radio_id().expect("radio_id"))
}

fn login_in(op_id: RemoteOpId, pk: [u8; 32], name: &str, pw: &str, remember: bool) -> EngineInput {
    EngineInput::LoginRemoteNode {
        op_id,
        public_key: PublicKey(pk),
        role: REMOTE_NODE_ROLE_REPEATER,
        name: name.into(),
        password: LoginPasswordSource::Explicit(SecretString::new(pw)),
        password_persistence: LoginPasswordPersistence::StoreOrDelete { remember },
        require_admin: false,
        priority: MeshRequestPriority::Interactive,
        use_flood_override: false,
    }
}

fn send_cli(
    e: &mut AppEngine,
    op_id: RemoteOpId,
    target_id: UuidBytes,
    cmd: &str,
    accepts_any_response: bool,
    ms: u64,
    unix: u32,
) -> Vec<EngineEffect> {
    e.step(
        EngineInput::SendRemoteCliCommand {
            op_id,
            target_id,
            command: cmd.into(),
            timeout_ms: Some(1_000),
            accepts_any_response,
        },
        clock(ms, unix),
    )
    .expect("cli send")
}

#[allow(clippy::too_many_arguments)]
fn cli_rt(
    e: &mut AppEngine,
    g: LinkGeneration,
    op: RemoteOpId,
    sid: UuidBytes,
    p6: [u8; 6],
    cmd: &str,
    reply: &str,
    ms: u64,
    unix: u32,
) -> Vec<EngineEffect> {
    let e0 = send_cli(e, op, sid, cmd, false, ms, unix);
    let _ = ack_writes(e, &e0, clock(ms, unix));
    let ea = rx(
        e,
        g,
        message_sent_frame(1, [0; 4], 1_000),
        clock(ms + 50, unix),
    );
    let _ = ack_writes(e, &ea, clock(ms + 50, unix));
    rx(
        e,
        g,
        contact_message_frame(p6, 1, 0x01, FIXED_EPOCH + unix + 2, None, reply),
        clock(ms + 100, unix),
    )
}

#[test]
fn remote_login_permissions_and_cross_radio_secret_lifecycle() {
    assert!(validate_remote_password_length("").is_ok());
    assert!(validate_remote_password_length("123456789012345").is_ok());
    assert!(validate_remote_password_length("1234567890123456").is_err());

    let (_d, store, secrets, mut e) = open_engine_with_secrets();
    let (g, radio_a) = connect_ready(&mut e, seed_pubkey(0x11), "Radio-A", clock(1_000, 10));
    let (rep_pk, rep_sid) = (seed_pubkey(0x44), seed_uuid(11));
    let rep_p6: [u8; 6] = rep_pk[..6].try_into().unwrap();
    let rep_cid = seed_c(&store, radio_a, rep_pk, "Hilltop-Rep", 2, vec![0xAA, 0xBB]);
    seed_s(&store, rep_sid, radio_a, rep_pk, "Hilltop-Rep", false);

    let op_id = RemoteOpId(20);
    let e0 = e
        .step(
            login_in(op_id, rep_pk, "Hilltop-Rep", "adminpass", true),
            clock(2_000, 20),
        )
        .unwrap();
    assert_eq!(ack_writes(&mut e, &e0, clock(2_000, 20)).len(), 1);
    for (frame, ms, chk_flood) in [(err_frame(0x02), 2_100, true), (ok_frame(), 2_200, false)] {
        let ev = rx(&mut e, g, frame, clock(ms, 20));
        let s = ack_writes(&mut e, &ev, clock(ms, 20));
        assert!(s.len() == 1 && (!chk_flood || s[0].2[35] == FLOOD_PATH_LEN_SENTINEL));
    }
    let _ = rx(
        &mut e,
        g,
        message_sent_frame(0, [1, 2, 3, 4], 4_000),
        clock(2_400, 20),
    );
    let effs = rx(
        &mut e,
        g,
        login_success_frame(rep_p6, true, ROOM_PERMISSION_ADMIN, 1),
        clock(2_500, 20),
    );
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_id(rep_cid)
            .unwrap()
            .unwrap()
            .out_path_length,
        2
    );
    assert!(effs.iter().any(|x| matches!(x, EngineEffect::Op(mc1_app::OpCompletion::RemoteLoginCompleted { op_id: o, result: Ok(out), .. }) if *o == op_id && out.is_admin)));
    assert_eq!(
        secrets
            .get(mc1_app::SecretScope::RemoteAdmin, &PublicKey(rep_pk))
            .as_deref(),
        Some("adminpass")
    );
    assert!(e.is_remote_admin_target_connected(radio_a, rep_sid));

    let (rep2_pk, rep2_sid, op2) = (seed_pubkey(0x45), seed_uuid(13), RemoteOpId(21));
    let rep2_cid = seed_c(
        &store,
        radio_a,
        rep2_pk,
        "Full-Rep",
        FLOOD_PATH_LEN_SENTINEL,
        vec![],
    );
    seed_s(&store, rep2_sid, radio_a, rep2_pk, "Full-Rep", false);
    let ev = e
        .step(
            login_in(op2, rep2_pk, "Full-Rep", "pw", false),
            clock(3_000, 30),
        )
        .unwrap();
    let _ = ack_writes(&mut e, &ev, clock(3_000, 30));
    let ev = rx(&mut e, g, err_frame(0x02), clock(3_100, 30));
    let _ = ack_writes(&mut e, &ev, clock(3_100, 30));
    let e_full = rx(&mut e, g, err_frame(0x03), clock(3_200, 30));
    assert!(e_full.iter().any(|x| matches!(x, EngineEffect::Op(mc1_app::OpCompletion::RemoteLoginCompleted { op_id: o, result: Err(OpError::RadioContactsFull), .. }) if *o == op2)));

    let radio_b = RadioId(seed_uuid(99));
    store
        .save_device(&seed_device(radio_b.0, seed_pubkey(0x22), "Radio-B"))
        .unwrap();
    seed_s(
        &store,
        seed_uuid(14),
        radio_b,
        rep_pk,
        "Hilltop-Rep-B",
        false,
    );
    let _ = secrets.take_deleted();
    let _e_rma = e
        .step(
            EngineInput::RemoveRemoteAdminTarget { target_id: rep_sid },
            clock(4_000, 40),
        )
        .unwrap();
    assert!(
        !secrets
            .take_deleted()
            .contains(&(mc1_app::SecretScope::RemoteAdmin, PublicKey(rep_pk)))
    );
    let _ = e
        .step(
            EngineInput::BeginRadioErase {
                radio_id: radio_b,
                is_factory_reset: false,
            },
            clock(4_100, 41),
        )
        .unwrap();
    let _e_erb = e
        .step(
            EngineInput::PairingRemoved {
                radio_id: radio_b,
                outcome: PairingOutcome::Removed,
            },
            clock(4_200, 42),
        )
        .unwrap();
    assert!(
        secrets
            .take_deleted()
            .contains(&(mc1_app::SecretScope::RemoteAdmin, PublicKey(rep_pk)))
    );

    let e_rmc = e
        .step(
            EngineInput::ContactMutation {
                op_id: RemoteOpId(23),
                contact_id: rep2_cid,
                action: ContactMutationAction::RemoveContact,
            },
            clock(5_000, 50),
        )
        .unwrap();
    assert_eq!(ack_writes(&mut e, &e_rmc, clock(5_000, 50))[0].2[0], 0x0F);
    let ed = rx(&mut e, g, ok_frame(), clock(5_100, 50));
    assert!(
        secrets
            .take_deleted()
            .contains(&(mc1_app::SecretScope::RemoteAdmin, PublicKey(rep2_pk)))
    );
    assert!(ed.iter().any(|x| matches!(x, EngineEffect::Push(mc1_app::PushEvent::ContactsDeleted { radio_id: r, contact_ids, clear_storage_full: true }) if *r == radio_a && contact_ids == &vec![rep2_cid])));
    assert!(ed.iter().any(|x| matches!(x, EngineEffect::Push(mc1_app::PushEvent::NodeStorageFullChanged { radio_id: r, is_full: false }) if *r == radio_a)));
    assert!(
        store
            .fetch_contact_without_avatar_by_id(rep2_cid)
            .unwrap()
            .is_none()
            && store
                .fetch_remote_admin_target_by_id(rep2_sid)
                .unwrap()
                .is_none()
    );
}

#[test]
fn remote_cli_serial_queue_password_invalidation_and_unsolicited_passthrough() {
    let (_d, store, secrets, mut e) = open_engine_with_secrets();
    let (g, rid) = connect_ready(&mut e, seed_pubkey(0x11), "Radio-CLI", clock(1_000, 10));
    let (rep_pk, rep_sid) = (seed_pubkey(0x55), seed_uuid(31));
    let rep_p6: [u8; 6] = rep_pk[..6].try_into().unwrap();
    seed_c(&store, rid, rep_pk, "CLI-Rep", 1, vec![0xAB]);
    seed_s(&store, rep_sid, rid, rep_pk, "CLI-Rep", true);
    e.mark_remote_admin_target_connected(rid, rep_sid);

    let (op1, op2) = (RemoteOpId(40), RemoteOpId(41));
    let e1 = send_cli(&mut e, op1, rep_sid, "get name", false, 2_000, 20);
    assert!(
        std::str::from_utf8(&ack_writes(&mut e, &e1, clock(2_000, 20))[0].2[13..])
            .unwrap()
            .starts_with("00|get name")
    );
    let e2 = send_cli(&mut e, op2, rep_sid, "password newpass", false, 2_010, 20);
    assert!(ack_writes(&mut e, &e2, clock(2_010, 20)).is_empty());
    let ea1 = rx(
        &mut e,
        g,
        message_sent_frame(1, [0; 4], 1_000),
        clock(2_050, 20),
    );
    assert!(ack_writes(&mut e, &ea1, clock(2_050, 20)).is_empty());
    let emw = rx(&mut e, g, vec![0x83], clock(2_060, 20));
    assert_eq!(ack_writes(&mut e, &emw, clock(2_060, 20))[0].2[0], 0x0A);
    let ech = rx(
        &mut e,
        g,
        channel_message_frame(0, 1, 0x00, 1_700_000_019, "Alice: hello during cli poll"),
        clock(2_070, 20),
    );
    assert_eq!(ack_writes(&mut e, &ech, clock(2_070, 20))[0].2[0], 0x0A);
    let enom = rx(&mut e, g, no_more_messages_frame(), clock(2_075, 20));
    assert!(ack_writes(&mut e, &enom, clock(2_075, 20)).is_empty());

    let m = |ts, s| contact_message_frame(rep_p6, 1, 0x01, ts, None, s);
    let er1 = rx(&mut e, g, m(1_700_000_020, "> CLI-Rep"), clock(2_100, 20));
    assert!(er1.iter().any(|x| matches!(x, EngineEffect::Op(mc1_app::OpCompletion::RemoteCliCompleted { op_id, result: Ok(b), .. }) if *op_id == op1 && b == "> CLI-Rep")));
    assert!(
        std::str::from_utf8(&ack_writes(&mut e, &er1, clock(2_100, 20))[0].2[13..])
            .unwrap()
            .starts_with("01|password newpass")
    );
    let ea2 = rx(
        &mut e,
        g,
        message_sent_frame(1, [0; 4], 1_000),
        clock(2_150, 20),
    );
    let _ = ack_writes(&mut e, &ea2, clock(2_150, 20));
    let _er2 = rx(
        &mut e,
        g,
        m(1_700_000_021, "ERR: password too long"),
        clock(2_200, 20),
    );
    assert!(secrets.take_deleted().is_empty());

    let _er3 = cli_rt(
        &mut e,
        g,
        RemoteOpId(42),
        rep_sid,
        rep_p6,
        "password goodpw",
        "OK",
        2_300,
        20,
    );
    assert!(
        secrets
            .take_deleted()
            .contains(&(mc1_app::SecretScope::RemoteAdmin, PublicKey(rep_pk)))
    );
    let _erg = cli_rt(
        &mut e,
        g,
        RemoteOpId(43),
        rep_sid,
        rep_p6,
        "set guest.password foo",
        "OK",
        2_500,
        20,
    );
    assert!(secrets.take_deleted().is_empty());
    let e_un = rx(&mut e, g, m(1_700_000_024, "unsolicited"), clock(2_700, 20));
    assert!(e_un.iter().any(|x| matches!(x, EngineEffect::Push(mc1_app::PushEvent::InboundCliResponse { sender_prefix, text, .. }) if *sender_prefix == rep_p6 && text == "unsolicited")));

    for (idx, (op, cmd, accepts_any, pfx)) in [
        (RemoteOpId(910), "neighbors", true, "04|"),
        (RemoteOpId(911), "get owner.info", false, "05|"),
    ]
    .into_iter()
    .enumerate()
    {
        let (base_ms, base_unix) = (3_000 + (idx as u64) * 500, 30 + (idx as u32) * 5);
        let fx_send = send_cli(&mut e, op, rep_sid, cmd, accepts_any, base_ms, base_unix);
        let writes = ack_writes(&mut e, &fx_send, clock(base_ms, base_unix));
        assert_eq!(
            std::str::from_utf8(&writes[0].2[13..]).unwrap(),
            format!("{pfx}{cmd}")
        );
        let fx_ack = rx(
            &mut e,
            g,
            message_sent_frame(1, [0; 4], 1_000),
            clock(base_ms + 50, base_unix),
        );
        let _ = ack_writes(&mut e, &fx_ack, clock(base_ms + 50, base_unix));
        assert!(e.next_deadline().is_some());

        let fx_stale = rx(
            &mut e,
            g,
            m(FIXED_EPOCH + base_unix + 1, "99|"),
            clock(base_ms + 80, base_unix + 1),
        );
        assert!(fx_stale.iter().any(|x| matches!(x, EngineEffect::Push(mc1_app::PushEvent::InboundCliResponse { radio_id, sender_prefix, text }) if *radio_id == rid && *sender_prefix == rep_p6 && text == "99|")));
        assert!(!fx_stale.iter().any(|x| matches!(
            x,
            EngineEffect::Op(mc1_app::OpCompletion::RemoteCliCompleted { .. })
        )));
        assert!(e.next_deadline().is_some());

        let fx_match = rx(
            &mut e,
            g,
            m(FIXED_EPOCH + base_unix + 2, pfx),
            clock(base_ms + 100, base_unix + 2),
        );
        assert!(fx_match.iter().any(|x| matches!(x, EngineEffect::Op(mc1_app::OpCompletion::RemoteCliCompleted { op_id, result: Ok(body), .. }) if *op_id == op && body.is_empty())));
        assert!(!fx_match.iter().any(|x| matches!(
            x,
            EngineEffect::Push(mc1_app::PushEvent::InboundCliResponse { .. })
        )));
        assert!(e.next_deadline().is_none());
    }
}

#[allow(clippy::too_many_arguments)]
fn drive_login_complete(
    e: &mut AppEngine,
    g: LinkGeneration,
    op_id: RemoteOpId,
    input: EngineInput,
    p6: [u8; 6],
    is_admin: bool,
    perm: u8,
    ms: u64,
    unix: u32,
) -> mc1_app::RemoteLoginOutcome {
    let fx0 = e.step(input, clock(ms, unix)).unwrap();
    let writes = ack_writes(e, &fx0, clock(ms + 2, unix));
    if writes
        .iter()
        .any(|(_, _, b)| b.first() == Some(&CommandCode::SetFloodScope.as_byte()))
    {
        let fx_ok = rx(e, g, ok_frame(), clock(ms + 4, unix));
        let _ = ack_writes(e, &fx_ok, clock(ms + 6, unix));
    }
    let _ = rx(
        e,
        g,
        message_sent_frame(0, [op_id.0 as u8; 4], 2_000),
        clock(ms + 10, unix),
    );
    let done = rx(
        e,
        g,
        login_success_frame(p6, is_admin, perm, 2),
        clock(ms + 20, unix),
    );
    done.into_iter()
        .find_map(|x| match x {
            EngineEffect::Op(OpCompletion::RemoteLoginCompleted {
                op_id: id,
                result: Ok(out),
                ..
            }) if id == op_id => Some(out),
            _ => None,
        })
        .expect("login outcome")
}

#[test]
fn room_server_dual_secret_scopes_stay_isolated_across_login_cli_flood_and_leave() {
    let (_d, store, secrets, mut e) = open_engine_with_secrets();
    let (g, radio_a) = connect_ready(&mut e, seed_pubkey(0x11), "Radio-A", clock(1_000, 10));
    let room_pk = seed_pubkey(0x77);
    let room_p6: [u8; 6] = room_pk[..6].try_into().unwrap();
    let room_contact = mesh_contact_for(room_pk, "TownRoom", ContactType::Room, 1, vec![0xAB], 0);
    let (room_cid, _) = store
        .save_contact_from_frame(radio_a.0, &room_contact)
        .unwrap();

    let join_out = drive_login_complete(
        &mut e,
        g,
        RemoteOpId(101),
        EngineInput::JoinRoom {
            op_id: RemoteOpId(101),
            contact_id: room_cid,
            password: LoginPasswordSource::Explicit(SecretString::new("guest-pw")),
            password_persistence: LoginPasswordPersistence::StoreOrDelete { remember: true },
            use_flood_override: false,
        },
        room_p6,
        false,
        ROOM_PERMISSION_READ_WRITE,
        2_000,
        20,
    );
    assert_eq!(join_out.scope, SecretScope::RoomMember);
    let room_mid = join_out.id;
    assert_eq!(
        secrets
            .get(SecretScope::RoomMember, &PublicKey(room_pk))
            .as_deref(),
        Some("guest-pw")
    );
    assert_eq!(
        secrets.get(SecretScope::RemoteAdmin, &PublicKey(room_pk)),
        None
    );

    let admin_out = drive_login_complete(
        &mut e,
        g,
        RemoteOpId(102),
        EngineInput::LoginRemoteNode {
            op_id: RemoteOpId(102),
            public_key: PublicKey(room_pk),
            role: REMOTE_NODE_ROLE_ROOM_SERVER,
            name: "TownRoom".into(),
            password: LoginPasswordSource::Explicit(SecretString::new("admin-pw")),
            password_persistence: LoginPasswordPersistence::StoreOrDelete { remember: true },
            require_admin: true,
            priority: MeshRequestPriority::Interactive,
            use_flood_override: false,
        },
        room_p6,
        true,
        ROOM_PERMISSION_ADMIN,
        3_000,
        30,
    );
    assert_eq!(admin_out.scope, SecretScope::RemoteAdmin);
    let admin_tid = admin_out.id;
    assert_ne!(admin_tid, room_mid);
    assert_eq!(
        secrets
            .get(SecretScope::RoomMember, &PublicKey(room_pk))
            .as_deref(),
        Some("guest-pw")
    );
    assert_eq!(
        secrets
            .get(SecretScope::RemoteAdmin, &PublicKey(room_pk))
            .as_deref(),
        Some("admin-pw")
    );

    let _ = secrets.take_deleted();
    let _ = drive_login_complete(
        &mut e,
        g,
        RemoteOpId(103),
        EngineInput::JoinRoom {
            op_id: RemoteOpId(103),
            contact_id: room_cid,
            password: LoginPasswordSource::Explicit(SecretString::new("guest-once")),
            password_persistence: LoginPasswordPersistence::StoreOrDelete { remember: false },
            use_flood_override: false,
        },
        room_p6,
        false,
        ROOM_PERMISSION_READ_WRITE,
        4_000,
        40,
    );
    assert_eq!(
        secrets.take_deleted(),
        vec![(SecretScope::RoomMember, PublicKey(room_pk))]
    );
    assert_eq!(
        secrets.get(SecretScope::RoomMember, &PublicKey(room_pk)),
        None
    );
    assert_eq!(
        secrets
            .get(SecretScope::RemoteAdmin, &PublicKey(room_pk))
            .as_deref(),
        Some("admin-pw")
    );

    let _ = drive_login_complete(
        &mut e,
        g,
        RemoteOpId(104),
        EngineInput::JoinRoom {
            op_id: RemoteOpId(104),
            contact_id: room_cid,
            password: LoginPasswordSource::Explicit(SecretString::new("guest-pw")),
            password_persistence: LoginPasswordPersistence::StoreOrDelete { remember: true },
            use_flood_override: false,
        },
        room_p6,
        false,
        ROOM_PERMISSION_READ_WRITE,
        5_000,
        50,
    );
    assert_eq!(
        secrets
            .get(SecretScope::RoomMember, &PublicKey(room_pk))
            .as_deref(),
        Some("guest-pw")
    );
    assert_eq!(
        secrets
            .get(SecretScope::RemoteAdmin, &PublicKey(room_pk))
            .as_deref(),
        Some("admin-pw")
    );

    let _ = secrets.take_deleted();
    let _ = drive_login_complete(
        &mut e,
        g,
        RemoteOpId(105),
        EngineInput::LoginRemoteNode {
            op_id: RemoteOpId(105),
            public_key: PublicKey(room_pk),
            role: REMOTE_NODE_ROLE_ROOM_SERVER,
            name: "TownRoom".into(),
            password: LoginPasswordSource::Explicit(SecretString::new("admin-once")),
            password_persistence: LoginPasswordPersistence::StoreOrDelete { remember: false },
            require_admin: true,
            priority: MeshRequestPriority::Interactive,
            use_flood_override: false,
        },
        room_p6,
        true,
        ROOM_PERMISSION_ADMIN,
        6_000,
        60,
    );
    assert_eq!(
        secrets.take_deleted(),
        vec![(SecretScope::RemoteAdmin, PublicKey(room_pk))]
    );
    assert_eq!(
        secrets.get(SecretScope::RemoteAdmin, &PublicKey(room_pk)),
        None
    );
    assert_eq!(
        secrets
            .get(SecretScope::RoomMember, &PublicKey(room_pk))
            .as_deref(),
        Some("guest-pw")
    );

    let fx_cli_no_admin = send_cli(
        &mut e,
        RemoteOpId(106),
        admin_tid,
        "get name",
        false,
        7_000,
        70,
    );
    let _ = ack_writes(&mut e, &fx_cli_no_admin, clock(7_005, 70));
    let _ = rx(
        &mut e,
        g,
        message_sent_frame(0, [0x11; 4], 500),
        clock(7_010, 70),
    );
    let dl_no_admin = e.next_deadline().expect("cli timeout");
    let fx_to_no_admin = e
        .step(EngineInput::Tick, clock(dl_no_admin.0 + 1, 75))
        .unwrap();
    assert!(
        ack_writes(&mut e, &fx_to_no_admin, clock(dl_no_admin.0 + 2, 75)).is_empty(),
        "missing RemoteAdmin secret must never fall back to RoomMember secret for CLI flood recovery"
    );
    assert!(fx_to_no_admin.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::RemoteCliCompleted {
            op_id: RemoteOpId(106),
            result: Err(OpError::Timeout),
            ..
        })
    )));

    secrets.insert(SecretScope::RemoteAdmin, PublicKey(room_pk), "admin-pw2");
    assert_eq!(
        secrets
            .get(SecretScope::RoomMember, &PublicKey(room_pk))
            .as_deref(),
        Some("guest-pw")
    );
    assert_eq!(
        secrets
            .get(SecretScope::RemoteAdmin, &PublicKey(room_pk))
            .as_deref(),
        Some("admin-pw2")
    );
    let t_flood = dl_no_admin.0 + 1_000;
    let fx_cli_flood = send_cli(
        &mut e,
        RemoteOpId(107),
        admin_tid,
        "get name",
        false,
        t_flood,
        80,
    );
    let _ = ack_writes(&mut e, &fx_cli_flood, clock(t_flood + 5, 80));
    let _ = rx(
        &mut e,
        g,
        message_sent_frame(0, [0x12; 4], 500),
        clock(t_flood + 10, 80),
    );
    let dl_flood = e.next_deadline().expect("cli flood timeout");
    let fx_get_c = e
        .step(EngineInput::Tick, clock(dl_flood.0 + 1, 85))
        .unwrap();
    let get_c_writes = ack_writes(&mut e, &fx_get_c, clock(dl_flood.0 + 2, 85));
    assert_eq!(get_c_writes[0].2[0], CommandCode::GetContactByKey.as_byte());
    let mut cframe = vec![ResponseCode::Contact.as_byte()];
    cframe.extend_from_slice(&room_pk);
    cframe.push(ContactType::Room.as_byte());
    cframe.push(0);
    cframe.push(1);
    let mut path_buf = [0u8; 64];
    path_buf[0] = 0xAB;
    cframe.extend_from_slice(&path_buf);
    let mut name_buf = [0u8; 32];
    name_buf[..8].copy_from_slice(b"TownRoom");
    cframe.extend_from_slice(&name_buf);
    cframe.extend_from_slice(&FIXED_EPOCH.to_le_bytes());
    cframe.extend_from_slice(&0i32.to_le_bytes());
    cframe.extend_from_slice(&0i32.to_le_bytes());
    cframe.extend_from_slice(&FIXED_EPOCH.to_le_bytes());
    let fx_reset = rx(&mut e, g, cframe, clock(dl_flood.0 + 5, 85));
    let reset_writes = ack_writes(&mut e, &fx_reset, clock(dl_flood.0 + 6, 85));
    assert_eq!(reset_writes[0].2[0], CommandCode::ResetPath.as_byte());
    let fx_login = rx(&mut e, g, ok_frame(), clock(dl_flood.0 + 10, 85));
    let login_writes = ack_writes(&mut e, &fx_login, clock(dl_flood.0 + 12, 85));
    let login_frame = login_writes
        .iter()
        .find(|(_, _, b)| b[0] == CommandCode::SendLogin.as_byte())
        .expect("flood recovery login frame");
    assert_eq!(&login_frame.2[33..], b"admin-pw2");
    let _ = rx(
        &mut e,
        g,
        message_sent_frame(1, [0x13; 4], 500),
        clock(dl_flood.0 + 15, 85),
    );
    let _ = rx(
        &mut e,
        g,
        login_success_frame(room_p6, true, ROOM_PERMISSION_ADMIN, 2),
        clock(dl_flood.0 + 20, 85),
    );
    let settle_dl = e.next_deadline().expect("flood recovery settle deadline");
    let fx_retry = e
        .step(EngineInput::Tick, clock(settle_dl.0 + 1, 88))
        .unwrap();
    let retry_writes = ack_writes(&mut e, &fx_retry, clock(settle_dl.0 + 5, 88));
    assert_eq!(retry_writes[0].2[0], CommandCode::SendMessage.as_byte());
    let _ = rx(
        &mut e,
        g,
        message_sent_frame(0, [0x14; 4], 500),
        clock(settle_dl.0 + 10, 88),
    );
    let fx_recovered = rx(
        &mut e,
        g,
        contact_message_frame(room_p6, 1, 0x01, FIXED_EPOCH + 89, None, "> TownRoom"),
        clock(settle_dl.0 + 20, 89),
    );
    assert!(fx_recovered.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::RemoteCliCompleted {
            op_id: RemoteOpId(107),
            result: Ok(body),
            ..
        }) if body == "> TownRoom"
    )));

    let _ = secrets.take_deleted();
    let t_rot = settle_dl.0 + 500;
    let fx_rot = cli_rt(
        &mut e,
        g,
        RemoteOpId(108),
        admin_tid,
        room_p6,
        "password rotated-admin",
        "OK",
        t_rot,
        90,
    );
    assert!(fx_rot.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::RemoteCliCompleted {
            op_id: RemoteOpId(108),
            result: Ok(body),
            ..
        }) if body == "OK"
    )));
    assert_eq!(
        secrets.take_deleted(),
        vec![(SecretScope::RemoteAdmin, PublicKey(room_pk))]
    );
    assert_eq!(
        secrets.get(SecretScope::RemoteAdmin, &PublicKey(room_pk)),
        None
    );
    assert_eq!(
        secrets
            .get(SecretScope::RoomMember, &PublicKey(room_pk))
            .as_deref(),
        Some("guest-pw")
    );

    secrets.insert(SecretScope::RemoteAdmin, PublicKey(room_pk), "admin-pw3");
    let _ = secrets.take_deleted();
    let fx_leave = e
        .step(
            EngineInput::LeaveRoom {
                op_id: RemoteOpId(109),
                room_membership_id: room_mid,
            },
            clock(t_rot + 1_000, 95),
        )
        .unwrap();
    assert!(fx_leave.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::RoomLeft {
            op_id: RemoteOpId(109),
            room_membership_id,
            result: Ok(()),
        }) if *room_membership_id == room_mid
    )));
    assert_eq!(
        secrets.take_deleted(),
        vec![(SecretScope::RoomMember, PublicKey(room_pk))]
    );
    assert!(
        store
            .fetch_room_membership_by_id(room_mid)
            .unwrap()
            .is_none()
    );
    assert!(
        store
            .fetch_remote_admin_target_by_id(admin_tid)
            .unwrap()
            .is_some()
    );
    assert_eq!(
        secrets
            .get(SecretScope::RemoteAdmin, &PublicKey(room_pk))
            .as_deref(),
        Some("admin-pw3")
    );

    let _ = e
        .step(
            EngineInput::RemoveRemoteAdminTarget {
                target_id: admin_tid,
            },
            clock(t_rot + 2_000, 96),
        )
        .unwrap();
    assert_eq!(
        secrets.take_deleted(),
        vec![(SecretScope::RemoteAdmin, PublicKey(room_pk))]
    );
    assert!(
        store
            .fetch_remote_admin_target_by_id(admin_tid)
            .unwrap()
            .is_none()
    );
}

#[test]
fn scoped_secret_orphan_cleanup_on_radio_erase_and_identity_adopt_ghost() {
    let (_d, store, secrets, mut e) = open_engine_with_secrets();
    let ble_addr = BluetoothAddress::CoreBluetoothUuid(seed_uuid(700));
    let pk1 = seed_pubkey(0x15);
    let key2 = make_clamped_key64(0x26);
    let pk2 = ed25519_public_key_from_expanded(&key2);

    let (g, _, _) = complete_handshake(
        &mut e,
        pk1,
        "Radio-Src",
        14,
        Some(RadioEndpoint::Bluetooth {
            address: ble_addr,
            display_name: Some("Radio-Src".into()),
        }),
        clock(0, 0),
    );
    let rid_src = e.active().unwrap().radio_id().unwrap();
    let rid_ghost = RadioId(seed_uuid(701));
    store
        .save_device(&seed_device(rid_ghost.0, pk2, "Ghost-Radio"))
        .unwrap();

    let shared_room_pk = seed_pubkey(0x88);
    let src_only_room_pk = seed_pubkey(0x89);
    let _ = store
        .reuse_or_create_room_membership(&RoomMembershipPresentation {
            radio_id: rid_src.0,
            public_key: shared_room_pk.to_vec(),
            name: "SharedRoom".into(),
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    let _ = store
        .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
            radio_id: rid_src.0,
            public_key: shared_room_pk.to_vec(),
            name: "SharedRoom".into(),
            role: REMOTE_NODE_ROLE_ROOM_SERVER,
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    let _ = store
        .reuse_or_create_room_membership(&RoomMembershipPresentation {
            radio_id: rid_src.0,
            public_key: src_only_room_pk.to_vec(),
            name: "SrcOnlyRoom".into(),
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    let _ = store
        .reuse_or_create_room_membership(&RoomMembershipPresentation {
            radio_id: rid_ghost.0,
            public_key: shared_room_pk.to_vec(),
            name: "SharedRoom".into(),
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();

    secrets.insert(
        SecretScope::RoomMember,
        PublicKey(shared_room_pk),
        "shared-guest",
    );
    secrets.insert(
        SecretScope::RemoteAdmin,
        PublicKey(shared_room_pk),
        "shared-admin",
    );
    secrets.insert(
        SecretScope::RoomMember,
        PublicKey(src_only_room_pk),
        "src-only-guest",
    );

    let fx_imp = e
        .step(
            EngineInput::ImportIdentityKey {
                private_key: PrivateKeyBytes(key2),
            },
            clock(1_000, 10),
        )
        .unwrap();
    let _ = ack_writes(&mut e, &fx_imp, clock(1_005, 10));
    let fx_nom = rx(&mut e, g, no_more_messages_frame(), clock(1_010, 10));
    let _ = ack_writes(&mut e, &fx_nom, clock(1_015, 10));
    let fx_ok = rx(&mut e, g, ok_frame(), clock(1_020, 10));
    let _ = ack_writes(&mut e, &fx_ok, clock(1_025, 10));
    let fx_si = rx(
        &mut e,
        g,
        crate::common::raw::self_info_frame(pk2, "Radio-Adopted"),
        clock(1_030, 10),
    );
    assert!(fx_si.iter().any(|x| matches!(
        x,
        EngineEffect::Push(PushEvent::IdentityImportSucceeded { radio_id, public_key })
            if *radio_id == rid_ghost && *public_key == PublicKey(pk2)
    )));
    let adopted_deleted = secrets.take_deleted();
    assert!(adopted_deleted.contains(&(SecretScope::RemoteAdmin, PublicKey(shared_room_pk))));
    assert!(adopted_deleted.contains(&(SecretScope::RoomMember, PublicKey(src_only_room_pk))));
    assert!(!adopted_deleted.contains(&(SecretScope::RoomMember, PublicKey(shared_room_pk))));
    assert_eq!(
        secrets
            .get(SecretScope::RoomMember, &PublicKey(shared_room_pk))
            .as_deref(),
        Some("shared-guest")
    );
    assert_eq!(
        secrets.get(SecretScope::RemoteAdmin, &PublicKey(shared_room_pk)),
        None
    );
    assert_eq!(
        secrets.get(SecretScope::RoomMember, &PublicKey(src_only_room_pk)),
        None
    );

    let rid_other = RadioId(seed_uuid(702));
    store
        .save_device(&seed_device(rid_other.0, seed_pubkey(0x33), "Radio-Other"))
        .unwrap();
    let _ = store
        .reuse_or_create_room_membership(&RoomMembershipPresentation {
            radio_id: rid_other.0,
            public_key: shared_room_pk.to_vec(),
            name: "SharedRoom".into(),
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    let _ = store
        .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
            radio_id: rid_ghost.0,
            public_key: shared_room_pk.to_vec(),
            name: "SharedRoom".into(),
            role: REMOTE_NODE_ROLE_ROOM_SERVER,
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    secrets.insert(
        SecretScope::RemoteAdmin,
        PublicKey(shared_room_pk),
        "ghost-admin",
    );

    let _ = e
        .step(
            EngineInput::BeginRadioErase {
                radio_id: rid_ghost,
                is_factory_reset: false,
            },
            clock(2_000, 20),
        )
        .unwrap();
    let _ = e
        .step(
            EngineInput::PairingRemoved {
                radio_id: rid_ghost,
                outcome: PairingOutcome::Removed,
            },
            clock(2_100, 21),
        )
        .unwrap();
    let erase_deleted = secrets.take_deleted();
    assert_eq!(
        erase_deleted,
        vec![(SecretScope::RemoteAdmin, PublicKey(shared_room_pk))]
    );
    assert_eq!(
        secrets
            .get(SecretScope::RoomMember, &PublicKey(shared_room_pk))
            .as_deref(),
        Some("shared-guest")
    );

    let _ = e
        .step(
            EngineInput::BeginRadioErase {
                radio_id: rid_other,
                is_factory_reset: false,
            },
            clock(3_000, 30),
        )
        .unwrap();
    let _ = e
        .step(
            EngineInput::PairingRemoved {
                radio_id: rid_other,
                outcome: PairingOutcome::Removed,
            },
            clock(3_100, 31),
        )
        .unwrap();
    assert_eq!(
        secrets.take_deleted(),
        vec![(SecretScope::RoomMember, PublicKey(shared_room_pk))]
    );
    assert_eq!(
        secrets.get(SecretScope::RoomMember, &PublicKey(shared_room_pk)),
        None
    );
}

#[test]
fn contact_local_fields_update_field_patch_roundtrips_unchanged_set_and_clear() {
    let (_d, store, mut e) = crate::common::raw::open_engine();
    let (_, rid) = connect_ready(&mut e, seed_pubkey(0x19), "Radio-Patch", clock(1_000, 10));
    let cid = seed_c(&store, rid, seed_pubkey(0x66), "PatchNode", 0, vec![]);

    let set_update = ContactLocalFieldsUpdate {
        nickname: FieldPatch::Set("Ridge".into()),
        ocv: FieldPatch::Set(ContactOcvConfig {
            preset: Some("liIon".into()),
            custom_array: Some("4200,4100".into()),
        }),
        ..Default::default()
    };
    let after_set = store
        .update_contact_local_fields(cid, set_update.as_store_patch())
        .unwrap()
        .contact;
    assert_eq!(after_set.nickname.as_deref(), Some("Ridge"));
    assert_eq!(after_set.ocv_preset.as_deref(), Some("liIon"));
    assert_eq!(
        after_set.custom_ocv_array_string.as_deref(),
        Some("4200,4100")
    );

    let unchanged_update = ContactLocalFieldsUpdate {
        is_pinned: Some(true),
        ..Default::default()
    };
    let after_unchanged = store
        .update_contact_local_fields(cid, unchanged_update.as_store_patch())
        .unwrap()
        .contact;
    assert!(after_unchanged.is_pinned);
    assert_eq!(after_unchanged.nickname.as_deref(), Some("Ridge"));
    assert_eq!(after_unchanged.ocv_preset.as_deref(), Some("liIon"));

    let clear_update = ContactLocalFieldsUpdate {
        nickname: FieldPatch::Clear,
        ocv: FieldPatch::Clear,
        ..Default::default()
    };
    let after_clear = store
        .update_contact_local_fields(cid, clear_update.as_store_patch())
        .unwrap()
        .contact;
    assert_eq!(after_clear.nickname, None);
    assert_eq!(after_clear.ocv_preset, None);
    assert_eq!(after_clear.custom_ocv_array_string, None);
}

#[test]
fn logout_remote_node_disconnects_room_membership_without_deleting_row_or_secret() {
    let (_d, store, secrets, mut e) = open_engine_with_secrets();
    let (g, rid) = connect_ready(
        &mut e,
        seed_pubkey(0x1A),
        "Radio-RoomDisc",
        clock(1_000, 10),
    );
    let room_pk = seed_pubkey(0xA4);
    let room_p6: [u8; 6] = room_pk[..6].try_into().unwrap();
    let room_cid = seed_c(&store, rid, room_pk, "Lounge", 0, vec![]);

    let join_out = drive_login_complete(
        &mut e,
        g,
        RemoteOpId(301),
        EngineInput::JoinRoom {
            op_id: RemoteOpId(301),
            contact_id: room_cid,
            password: LoginPasswordSource::Explicit(SecretString::new("room-pw")),
            password_persistence: LoginPasswordPersistence::StoreOrDelete { remember: true },
            use_flood_override: false,
        },
        room_p6,
        true,
        ROOM_PERMISSION_ADMIN,
        2_000,
        20,
    );
    let room_mid = join_out.id;
    let rid = e.session().unwrap().radio_id();
    assert!(e.is_room_membership_connected(rid, room_mid));
    assert_eq!(
        secrets
            .get(SecretScope::RoomMember, &PublicKey(room_pk))
            .as_deref(),
        Some("room-pw")
    );

    let fx_disc = e
        .step(
            EngineInput::LogoutRemoteNode {
                target_id: room_mid,
            },
            clock(3_000, 30),
        )
        .unwrap();
    let disc_writes = ack_writes(&mut e, &fx_disc, clock(3_005, 30));
    assert!(
        disc_writes.iter().any(
            |(_, _, b)| b.first() == Some(&CommandCode::SendLogout.as_byte()) && b[1..] == room_pk
        ),
        "expected SendLogout wire frame for room membership"
    );
    assert!(fx_disc.iter().any(|x| matches!(
        x,
        EngineEffect::Push(PushEvent::RoomMembershipUpdated {
            room_membership_id,
            is_connected: false,
            permission_level: ROOM_PERMISSION_ADMIN,
        }) if *room_membership_id == room_mid
    )));
    assert!(!e.is_room_membership_connected(rid, room_mid));
    assert!(
        store
            .fetch_room_membership_by_id(room_mid)
            .unwrap()
            .is_some(),
        "disconnect must not delete the room_memberships row"
    );
    assert_eq!(
        secrets
            .get(SecretScope::RoomMember, &PublicKey(room_pk))
            .as_deref(),
        Some("room-pw"),
        "disconnect must preserve the stored RoomMember secret"
    );
}

#[test]
fn room_membership_admin_cli_and_flood_recovery_respect_secret_scope() {
    let (_d, store, secrets, mut e) = open_engine_with_secrets();
    let (g, rid) = connect_ready(&mut e, seed_pubkey(0x1B), "Radio-RoomCli", clock(1_000, 10));

    let guest_pk = seed_pubkey(0xA5);
    let guest_p6: [u8; 6] = guest_pk[..6].try_into().unwrap();
    let guest_cid = seed_c(&store, rid, guest_pk, "GuestRoom", 0, vec![]);
    let guest_join = drive_login_complete(
        &mut e,
        g,
        RemoteOpId(401),
        EngineInput::JoinRoom {
            op_id: RemoteOpId(401),
            contact_id: guest_cid,
            password: LoginPasswordSource::Explicit(SecretString::new("guest-pw")),
            password_persistence: LoginPasswordPersistence::StoreOrDelete { remember: true },
            use_flood_override: false,
        },
        guest_p6,
        false,
        ROOM_PERMISSION_READ_WRITE,
        2_000,
        20,
    );
    let fx_denied = send_cli(
        &mut e,
        RemoteOpId(402),
        guest_join.id,
        "get name",
        false,
        2_500,
        25,
    );
    assert!(fx_denied.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::RemoteCliCompleted {
            op_id: RemoteOpId(402),
            result: Err(OpError::PermissionDenied),
            ..
        })
    )));

    let admin_pk = seed_pubkey(0xA6);
    let admin_p6: [u8; 6] = admin_pk[..6].try_into().unwrap();
    let admin_cid = seed_c(&store, rid, admin_pk, "AdminRoom", 0, vec![]);
    let admin_join = drive_login_complete(
        &mut e,
        g,
        RemoteOpId(403),
        EngineInput::JoinRoom {
            op_id: RemoteOpId(403),
            contact_id: admin_cid,
            password: LoginPasswordSource::Explicit(SecretString::new("room-admin-pw")),
            password_persistence: LoginPasswordPersistence::StoreOrDelete { remember: true },
            use_flood_override: false,
        },
        admin_p6,
        true,
        ROOM_PERMISSION_ADMIN,
        3_000,
        30,
    );
    let room_mid = admin_join.id;

    let fx_ok = cli_rt(
        &mut e,
        g,
        RemoteOpId(404),
        room_mid,
        admin_p6,
        "get name",
        "> AdminRoom",
        4_000,
        40,
    );
    assert!(fx_ok.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::RemoteCliCompleted {
            op_id: RemoteOpId(404),
            result: Ok(body),
            ..
        }) if body == "> AdminRoom"
    )));

    secrets.insert(
        SecretScope::RemoteAdmin,
        PublicKey(admin_pk),
        "stale-admin-pw",
    );
    let fx_cli_start = send_cli(
        &mut e,
        RemoteOpId(405),
        room_mid,
        "get name",
        false,
        5_000,
        50,
    );
    let _ = ack_writes(&mut e, &fx_cli_start, clock(5_005, 50));
    let _ = rx(
        &mut e,
        g,
        message_sent_frame(0, [1, 2, 3, 4], 500),
        clock(5_010, 50),
    );
    let dl_flood = e.next_deadline().expect("cli flood timeout");
    let fx_get_c = e
        .step(EngineInput::Tick, clock(dl_flood.0 + 1, 54))
        .unwrap();
    let get_c_writes = ack_writes(&mut e, &fx_get_c, clock(dl_flood.0 + 2, 54));
    assert_eq!(get_c_writes[0].2[0], CommandCode::GetContactByKey.as_byte());
    let mut cframe = vec![ResponseCode::Contact.as_byte()];
    cframe.extend_from_slice(&admin_pk);
    cframe.push(ContactType::Room.as_byte());
    cframe.push(0);
    cframe.push(1);
    let mut path_buf = [0u8; 64];
    path_buf[0] = 0xAA;
    cframe.extend_from_slice(&path_buf);
    let mut name_buf = [0u8; 32];
    name_buf[..9].copy_from_slice(b"AdminRoom");
    cframe.extend_from_slice(&name_buf);
    cframe.extend_from_slice(&FIXED_EPOCH.to_le_bytes());
    cframe.extend_from_slice(&0i32.to_le_bytes());
    cframe.extend_from_slice(&0i32.to_le_bytes());
    cframe.extend_from_slice(&FIXED_EPOCH.to_le_bytes());
    let fx_reset = rx(&mut e, g, cframe, clock(dl_flood.0 + 5, 54));
    let reset_writes = ack_writes(&mut e, &fx_reset, clock(dl_flood.0 + 6, 54));
    assert_eq!(reset_writes[0].2[0], CommandCode::ResetPath.as_byte());
    let fx_login = rx(&mut e, g, ok_frame(), clock(dl_flood.0 + 10, 54));
    let login_writes = ack_writes(&mut e, &fx_login, clock(dl_flood.0 + 12, 54));
    let login_frame = login_writes
        .iter()
        .find(|(_, _, b)| b.first() == Some(&CommandCode::SendLogin.as_byte()))
        .expect("room membership CLI flood recovery must send login");
    assert_eq!(
        &login_frame.2[33..],
        b"room-admin-pw",
        "room membership CLI flood recovery must load SecretScope::RoomMember, not RemoteAdmin"
    );
    let _ = rx(
        &mut e,
        g,
        message_sent_frame(1, [2, 3, 4, 5], 500),
        clock(dl_flood.0 + 15, 54),
    );
    let _ = rx(
        &mut e,
        g,
        login_success_frame(admin_p6, true, ROOM_PERMISSION_ADMIN, 2),
        clock(dl_flood.0 + 20, 54),
    );
    let settle_dl = e.next_deadline().expect("CLI settle deadline");
    let fx_retry = e
        .step(EngineInput::Tick, clock(settle_dl.0 + 1, 58))
        .unwrap();
    let retry_writes = ack_writes(&mut e, &fx_retry, clock(settle_dl.0 + 5, 58));
    assert_eq!(retry_writes[0].2[0], CommandCode::SendMessage.as_byte());
    let _ = rx(
        &mut e,
        g,
        message_sent_frame(1, [3, 4, 5, 6], 500),
        clock(settle_dl.0 + 10, 58),
    );
    let fx_recovered = rx(
        &mut e,
        g,
        contact_message_frame(admin_p6, 1, 0x01, FIXED_EPOCH + 59, None, "> AdminRoom"),
        clock(settle_dl.0 + 20, 59),
    );
    assert!(fx_recovered.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::RemoteCliCompleted {
            op_id: RemoteOpId(405),
            result: Ok(body),
            ..
        }) if body == "> AdminRoom"
    )));

    let _ = secrets.take_deleted();
    let fx_rot = cli_rt(
        &mut e,
        g,
        RemoteOpId(406),
        room_mid,
        admin_p6,
        "password rotated-room-admin",
        "OK",
        settle_dl.0 + 500,
        70,
    );
    assert!(fx_rot.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::RemoteCliCompleted {
            op_id: RemoteOpId(406),
            result: Ok(body),
            ..
        }) if body == "OK"
    )));
    assert_eq!(
        secrets.take_deleted(),
        vec![(SecretScope::RoomMember, PublicKey(admin_pk))]
    );
    assert_eq!(
        secrets.get(SecretScope::RoomMember, &PublicKey(admin_pk)),
        None
    );
    assert_eq!(
        secrets
            .get(SecretScope::RemoteAdmin, &PublicKey(admin_pk))
            .as_deref(),
        Some("stale-admin-pw")
    );
}

fn extract_writes(fx: &[EngineEffect]) -> Vec<(LinkGeneration, mc1_app::WriteId, Vec<u8>)> {
    fx.iter()
        .filter_map(|x| match x {
            EngineEffect::Transport(mc1_app::TransportDirective::SendFrame {
                generation,
                write_id,
                bytes,
            }) => Some((*generation, *write_id, bytes.to_vec())),
            _ => None,
        })
        .collect()
}

fn typed_cli_step_reply(
    e: &mut AppEngine,
    g: LinkGeneration,
    prefix6: [u8; 6],
    writes: &[(LinkGeneration, mc1_app::WriteId, Vec<u8>)],
    reply: &str,
    t_ms: u64,
    u_off: u32,
) -> (String, Vec<EngineEffect>) {
    let send_frame = writes
        .iter()
        .find(|(_, _, b)| b.first() == Some(&CommandCode::SendMessage.as_byte()))
        .expect("expected SendMessage frame");
    let text = std::str::from_utf8(&send_frame.2[13..])
        .expect("utf8 cli payload")
        .to_owned();
    let echoed = if text.len() >= 3 && text.as_bytes()[2] == b'|' {
        format!("{}{reply}", &text[..3])
    } else {
        reply.to_owned()
    };
    let _ = rx(
        e,
        g,
        message_sent_frame(0, [1, 2, 3, 4], 500),
        clock(t_ms + 10, u_off),
    );
    let fx = rx(
        e,
        g,
        contact_message_frame(prefix6, 0, 0x01, FIXED_EPOCH + u_off, None, &echoed),
        clock(t_ms + 20, u_off),
    );
    let _ = ack_writes(e, &fx, clock(t_ms + 25, u_off));
    (text, fx)
}

#[test]
fn typed_sensor_pagination_143b_truncation_cycle_guard_and_validated_writes() {
    let (_d, store, secrets, mut e) = open_engine_with_secrets();
    let (g, rid) = connect_ready(&mut e, seed_pubkey(110), "Me", clock(1_000, 1));
    let sensor_pk = seed_pubkey(111);
    let sensor_p6: [u8; 6] = sensor_pk[..6].try_into().unwrap();
    let target = store
        .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
            radio_id: rid.0,
            public_key: sensor_pk.to_vec(),
            name: "EnvSensor".into(),
            role: REMOTE_NODE_ROLE_SENSOR,
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    store
        .update_remote_admin_target_login(target.id, ROOM_PERMISSION_ADMIN, Some(1_000))
        .unwrap();

    let fx_disconnected = e
        .step(
            EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(900),
                target_id: target.id,
                operation: RemoteCliOperation::FetchSensorSettings,
            },
            clock(2_000, 2),
        )
        .unwrap();
    assert!(fx_disconnected.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::TypedRemoteCliCompleted {
            op_id: RemoteOpId(900),
            result: Err(OpError::NotConnected),
            ..
        })
    )));

    e.mark_remote_admin_target_connected(rid, target.id);
    let fx0 = e
        .step(
            EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(901),
                target_id: target.id,
                operation: RemoteCliOperation::FetchSensorSettings,
            },
            clock(3_000, 3),
        )
        .unwrap();
    let w0 = ack_writes(&mut e, &fx0, clock(3_005, 3));
    let header = "3 vars";
    let key_len = SENSOR_TRUNCATED_BODY_PREFIX_BYTES - (header.len() + 1);
    let oversized_key = "k".repeat(key_len);
    let page0 = format!("{header}\n{oversized_key}... next:1");
    let (cmd0, fx1) = typed_cli_step_reply(&mut e, g, sensor_p6, &w0, &page0, 3_010, 3);
    assert!(cmd0.ends_with("sensor list"));
    let w1 = extract_writes(&fx1);
    let (cmd1, fx2) = typed_cli_step_reply(
        &mut e,
        g,
        sensor_p6,
        &w1,
        "3 vars\ngps=1\n... next:2",
        3_100,
        4,
    );
    assert!(cmd1.ends_with("sensor list 1"));
    let w2 = extract_writes(&fx2);
    let (cmd2, fx_done) =
        typed_cli_step_reply(&mut e, g, sensor_p6, &w2, "3 vars\ninterval=60", 3_200, 5);
    assert!(cmd2.ends_with("sensor list 2"));
    assert!(fx_done.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::TypedRemoteCliCompleted {
            op_id: RemoteOpId(901),
            result: Ok(RemoteCliOutput::SensorSettings(items)),
            ..
        }) if items == &[
            SensorSetting { key: oversized_key.clone(), value: String::new() },
            SensorSetting { key: "gps".into(), value: "1".into() },
            SensorSetting { key: "interval".into(), value: "60".into() },
        ]
    )));

    let total_excess = MAX_SENSOR_SETTINGS_PAGES + 2;
    let fx_cap = e
        .step(
            EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(902),
                target_id: target.id,
                operation: RemoteCliOperation::FetchSensorSettings,
            },
            clock(4_000, 6),
        )
        .unwrap();
    let mut cur_writes = ack_writes(&mut e, &fx_cap, clock(4_005, 6));
    let mut cap_failed = false;
    for page_idx in 0..=MAX_SENSOR_SETTINGS_PAGES {
        let reply = format!(
            "{total_excess} vars\nv{page_idx}=1\n... next:{}",
            page_idx + 1
        );
        let (_, fx_next) = typed_cli_step_reply(
            &mut e,
            g,
            sensor_p6,
            &cur_writes,
            &reply,
            4_020 + u64::from(page_idx) * 30,
            6 + page_idx,
        );
        if fx_next.iter().any(|x| {
            matches!(
                x,
                EngineEffect::Op(OpCompletion::TypedRemoteCliCompleted {
                    op_id: RemoteOpId(902),
                    result: Err(OpError::InvalidResponse),
                    ..
                })
            )
        }) {
            cap_failed = true;
            assert_eq!(page_idx + 1, MAX_SENSOR_SETTINGS_PAGES);
            break;
        }
        cur_writes = extract_writes(&fx_next);
    }
    assert!(cap_failed, "max-page guard must terminate pagination");

    let fx_set_err = e
        .step(
            EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(903),
                target_id: target.id,
                operation: RemoteCliOperation::SetSensorSetting {
                    key: "gps".into(),
                    value: "9".into(),
                    verify_readback: true,
                },
            },
            clock(10_000, 80),
        )
        .unwrap();
    let w_err = ack_writes(&mut e, &fx_set_err, clock(10_005, 80));
    let (_, fx_err_done) = typed_cli_step_reply(
        &mut e,
        g,
        sensor_p6,
        &w_err,
        "ERR: invalid value",
        10_010,
        80,
    );
    assert!(fx_err_done.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::TypedRemoteCliCompleted {
            op_id: RemoteOpId(903),
            result: Err(OpError::SensorSettingRejected),
            ..
        })
    )));

    let fx_set_ok = e
        .step(
            EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(904),
                target_id: target.id,
                operation: RemoteCliOperation::SetSensorSetting {
                    key: "gps".into(),
                    value: "1".into(),
                    verify_readback: true,
                },
            },
            clock(11_000, 81),
        )
        .unwrap();
    let w_set = ack_writes(&mut e, &fx_set_ok, clock(11_005, 81));
    let (set_cmd, fx_get) = typed_cli_step_reply(&mut e, g, sensor_p6, &w_set, "ok", 11_010, 81);
    assert!(set_cmd.ends_with("sensor set gps 1"));
    let w_get = extract_writes(&fx_get);
    let (get_cmd, fx_verified) =
        typed_cli_step_reply(&mut e, g, sensor_p6, &w_get, "> 1", 11_100, 82);
    assert!(get_cmd.ends_with("sensor get gps"));
    assert!(fx_verified.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::TypedRemoteCliCompleted {
            op_id: RemoteOpId(904),
            result: Ok(RemoteCliOutput::SensorSetting(s)),
            ..
        }) if s == &SensorSetting { key: "gps".into(), value: "1".into() }
    )));
    let _ = secrets;
}

#[test]
fn typed_region_tree_default_scope_flash_save_and_clock_advert_cli_ops() {
    let (_d, store, _secrets, mut e) = open_engine_with_secrets();
    let (g, rid) = connect_ready(&mut e, seed_pubkey(112), "Me", clock(1_000, 1));
    let rep_pk = seed_pubkey(113);
    let rep_p6: [u8; 6] = rep_pk[..6].try_into().unwrap();
    let target = store
        .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
            radio_id: rid.0,
            public_key: rep_pk.to_vec(),
            name: "RegionRep".into(),
            role: REMOTE_NODE_ROLE_REPEATER,
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    store
        .update_remote_admin_target_login(target.id, ROOM_PERMISSION_ADMIN, Some(1_000))
        .unwrap();

    let fx_tree = e
        .step(
            EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(910),
                target_id: target.id,
                operation: RemoteCliOperation::FetchRegions,
            },
            clock(2_000, 2),
        )
        .unwrap();
    let w_tree = ack_writes(&mut e, &fx_tree, clock(2_005, 2));
    let (_, fx_tree_done) =
        typed_cli_step_reply(&mut e, g, rep_p6, &w_tree, "* F\n on^ F\n  gta\n", 2_010, 2);
    assert!(fx_tree_done.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::TypedRemoteCliCompleted {
            op_id: RemoteOpId(910),
            result: Ok(RemoteCliOutput::Regions(entries)),
            ..
        }) if entries == &[
            RepeaterRegionEntry { name: "*".into(), parent_name: None, depth: 0, flood_allowed: true, is_home: false },
            RepeaterRegionEntry { name: "on".into(), parent_name: Some("*".into()), depth: 1, flood_allowed: true, is_home: true },
            RepeaterRegionEntry { name: "gta".into(), parent_name: Some("on".into()), depth: 2, flood_allowed: false, is_home: false },
        ]
    )));

    let fx_put = e
        .step(
            EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(911),
                target_id: target.id,
                operation: RemoteCliOperation::PutRegion {
                    name: "ottawa".into(),
                    parent_name: Some("on".into()),
                    save_to_flash: true,
                },
            },
            clock(3_000, 3),
        )
        .unwrap();
    let w_put = ack_writes(&mut e, &fx_put, clock(3_005, 3));
    let (put_cmd, fx_save) =
        typed_cli_step_reply(&mut e, g, rep_p6, &w_put, "OK - (flood allowed)", 3_010, 3);
    assert!(put_cmd.ends_with("region put ottawa on"));
    let w_save = extract_writes(&fx_save);
    let (save_cmd, fx_put_done) = typed_cli_step_reply(&mut e, g, rep_p6, &w_save, "OK", 3_100, 4);
    assert!(save_cmd.ends_with("region save"));
    assert!(fx_put_done.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::TypedRemoteCliCompleted {
            op_id: RemoteOpId(911),
            result: Ok(RemoteCliOutput::RegionMutated(RegionMutationOutcome {
                saved_to_flash: true,
            })),
            ..
        })
    )));

    let fx_def = e
        .step(
            EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(912),
                target_id: target.id,
                operation: RemoteCliOperation::SetRegionDefaultScope {
                    name: Some("on".into()),
                },
            },
            clock(4_000, 5),
        )
        .unwrap();
    let w_def = ack_writes(&mut e, &fx_def, clock(4_005, 5));
    let (def_cmd, fx_def_done) = typed_cli_step_reply(
        &mut e,
        g,
        rep_p6,
        &w_def,
        " default scope is now on",
        4_010,
        5,
    );
    assert!(def_cmd.ends_with("region default on"));
    assert!(fx_def_done.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::TypedRemoteCliCompleted {
            op_id: RemoteOpId(912),
            result: Ok(RemoteCliOutput::DefaultScope(ParsedDefaultScope::Named { name })),
            ..
        }) if name == "on"
    )));

    let fx_rm = e
        .step(
            EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(913),
                target_id: target.id,
                operation: RemoteCliOperation::RemoveRegion {
                    name: "on".into(),
                    clear_default_scope: true,
                    save_to_flash: false,
                },
            },
            clock(5_000, 6),
        )
        .unwrap();
    let w_rm = ack_writes(&mut e, &fx_rm, clock(5_005, 6));
    let (_, fx_clr) = typed_cli_step_reply(&mut e, g, rep_p6, &w_rm, "OK", 5_010, 6);
    let w_clr = extract_writes(&fx_clr);
    let (clr_cmd, fx_rm_done) = typed_cli_step_reply(
        &mut e,
        g,
        rep_p6,
        &w_clr,
        " default scope is now <null>",
        5_100,
        7,
    );
    assert!(clr_cmd.ends_with("region default <null>"));
    assert!(fx_rm_done.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::TypedRemoteCliCompleted {
            op_id: RemoteOpId(913),
            result: Ok(RemoteCliOutput::RegionRemoved(
                RegionRemoveOutcome::Removed {
                    saved_to_flash: true
                }
            )),
            ..
        })
    )));

    let fx_sync = e
        .step(
            EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(914),
                target_id: target.id,
                operation: RemoteCliOperation::SyncRemoteClock,
            },
            clock(6_000, 8),
        )
        .unwrap();
    let w_sync = ack_writes(&mut e, &fx_sync, clock(6_005, 8));
    let (sync_cmd, fx_sync_done) = typed_cli_step_reply(
        &mut e,
        g,
        rep_p6,
        &w_sync,
        "OK - clock set: 06:40 - 18/4/2025 UTC",
        6_010,
        8,
    );
    assert!(sync_cmd.contains("time "));
    assert!(fx_sync_done.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::TypedRemoteCliCompleted {
            op_id: RemoteOpId(914),
            result: Ok(RemoteCliOutput::ClockSync(ClockSyncOutcome::Synced {
                clock: Some(reading),
            })),
            ..
        }) if reading.utc_epoch_seconds == 1_744_958_400
    )));

    let fx_adv = e
        .step(
            EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(915),
                target_id: target.id,
                operation: RemoteCliOperation::ForceRemoteAdvert,
            },
            clock(7_000, 9),
        )
        .unwrap();
    let w_adv = ack_writes(&mut e, &fx_adv, clock(7_005, 9));
    let (_, fx_adv_done) = typed_cli_step_reply(&mut e, g, rep_p6, &w_adv, "OK", 7_010, 9);
    assert!(fx_adv_done.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::TypedRemoteCliCompleted {
            op_id: RemoteOpId(915),
            result: Ok(RemoteCliOutput::Advert(RemoteAdvertOutcome::Sent)),
            ..
        })
    )));
}

#[test]
fn typed_secret_cli_ops_abort_on_lock_zeroize_guest_password_and_rotate_admin_secret() {
    let (_d, store, secrets, mut e) = open_engine_with_secrets();
    let (g, rid) = connect_ready(&mut e, seed_pubkey(114), "Me", clock(1_000, 1));
    let room_pk = seed_pubkey(115);
    let room_p6: [u8; 6] = room_pk[..6].try_into().unwrap();
    let membership = store
        .reuse_or_create_room_membership(&RoomMembershipPresentation {
            radio_id: rid.0,
            public_key: room_pk.to_vec(),
            name: "SecretRoom".into(),
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    store
        .update_room_membership_login(membership.id, ROOM_PERMISSION_ADMIN, Some(1_000))
        .unwrap();
    e.mark_room_membership_connected(rid, membership.id);
    secrets.insert(SecretScope::RemoteAdmin, PublicKey(room_pk), "old-admin");
    secrets.insert(
        SecretScope::RoomMember,
        PublicKey(room_pk),
        "room-member-pw",
    );

    let fx_get = e
        .step(
            EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(920),
                target_id: membership.id,
                operation: RemoteCliOperation::GetRoomGuestPassword,
            },
            clock(2_000, 2),
        )
        .unwrap();
    let w_get = ack_writes(&mut e, &fx_get, clock(2_005, 2));
    let (_, fx_get_done) =
        typed_cli_step_reply(&mut e, g, room_p6, &w_get, "> secret-guest", 2_010, 2);
    let mut guest_out = fx_get_done
        .into_iter()
        .find_map(|x| match x {
            EngineEffect::Op(OpCompletion::TypedRemoteCliCompleted {
                op_id: RemoteOpId(920),
                result: Ok(out),
                ..
            }) => Some(out),
            _ => None,
        })
        .expect("guest password output");
    assert!(
        matches!(&guest_out, RemoteCliOutput::GuestPassword(s) if s.as_str() == "secret-guest")
    );
    guest_out.zeroize_secrets();
    assert!(matches!(&guest_out, RemoteCliOutput::GuestPassword(s) if s.is_empty()));

    let fx_active = e
        .step(
            EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(921),
                target_id: membership.id,
                operation: RemoteCliOperation::GetRoomGuestPassword,
            },
            clock(3_000, 3),
        )
        .unwrap();
    let _ = ack_writes(&mut e, &fx_active, clock(3_005, 3));
    let _ = e
        .step(
            EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(922),
                target_id: membership.id,
                operation: RemoteCliOperation::SetRoomGuestPassword {
                    password: SecretString::new("queued-guest"),
                },
            },
            clock(3_010, 3),
        )
        .unwrap();
    let _ = e
        .step(
            EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(923),
                target_id: membership.id,
                operation: RemoteCliOperation::ChangeAdminPassword {
                    new_password: SecretString::new("queued-admin"),
                },
            },
            clock(3_015, 3),
        )
        .unwrap();
    let fx_lock = e
        .step(
            EngineInput::ProtectedDataWillBecomeUnavailable,
            clock(3_020, 3),
        )
        .unwrap();
    for expected_id in [RemoteOpId(921), RemoteOpId(922), RemoteOpId(923)] {
        assert!(
            fx_lock.iter().any(|x| matches!(
                x,
                EngineEffect::Op(OpCompletion::TypedRemoteCliCompleted {
                    op_id,
                    result: Err(OpError::DeviceLocked),
                    ..
                }) if *op_id == expected_id
            )),
            "expected DeviceLocked abort for {expected_id:?}"
        );
    }
    let _ = rx(
        &mut e,
        g,
        message_sent_frame(0, [4, 5, 6, 7], 500),
        clock(3_030, 3),
    );

    let _ = secrets.take_deleted();
    let fx_rot_fail = e
        .step(
            EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(924),
                target_id: membership.id,
                operation: RemoteCliOperation::ChangeAdminPassword {
                    new_password: SecretString::new("guest-dup"),
                },
            },
            clock(4_000, 4),
        )
        .unwrap();
    let w_rot_fail = ack_writes(&mut e, &fx_rot_fail, clock(4_005, 4));
    let (_, fx_rot_fail_done) = typed_cli_step_reply(
        &mut e,
        g,
        room_p6,
        &w_rot_fail,
        "Error, must differ from guest and ro passwords",
        4_010,
        4,
    );
    assert!(fx_rot_fail_done.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::TypedRemoteCliCompleted {
            op_id: RemoteOpId(924),
            result: Err(OpError::RadioCliRejected(_)),
            ..
        })
    )));
    assert!(
        secrets.take_deleted().is_empty(),
        "rejected admin password rotation must not delete stored secret"
    );

    secrets.insert(
        SecretScope::RemoteAdmin,
        PublicKey(room_pk),
        "sentinel-remote-admin-pw",
    );
    let fx_rot_ok = e
        .step(
            EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(925),
                target_id: membership.id,
                operation: RemoteCliOperation::ChangeAdminPassword {
                    new_password: SecretString::new("new-admin-pw"),
                },
            },
            clock(5_000, 5),
        )
        .unwrap();
    let w_rot_ok = ack_writes(&mut e, &fx_rot_ok, clock(5_005, 5));
    let (_, fx_rot_ok_done) = typed_cli_step_reply(
        &mut e,
        g,
        room_p6,
        &w_rot_ok,
        "password now: new-admin-pw",
        5_010,
        5,
    );
    assert!(fx_rot_ok_done.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::TypedRemoteCliCompleted {
            op_id: RemoteOpId(925),
            result: Ok(RemoteCliOutput::Unit),
            ..
        })
    )));
    assert_eq!(
        secrets.take_deleted(),
        vec![(SecretScope::RoomMember, PublicKey(room_pk))]
    );
    assert_eq!(
        secrets.get(SecretScope::RoomMember, &PublicKey(room_pk)),
        None
    );
    assert_eq!(
        secrets
            .get(SecretScope::RemoteAdmin, &PublicKey(room_pk))
            .as_deref(),
        Some("sentinel-remote-admin-pw")
    );
}

#[test]
fn typed_reboot_and_poweroff_complete_without_reply_and_disconnect_target_session() {
    let (_d, store, _secrets, mut e) = open_engine_with_secrets();
    let (g, rid) = connect_ready(&mut e, seed_pubkey(116), "Me", clock(1_000, 1));
    let rep_pk = seed_pubkey(117);
    let sensor_pk = seed_pubkey(118);

    let rep = store
        .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
            radio_id: rid.0,
            public_key: rep_pk.to_vec(),
            name: "RebootRep".into(),
            role: REMOTE_NODE_ROLE_REPEATER,
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    store
        .update_remote_admin_target_login(rep.id, ROOM_PERMISSION_ADMIN, Some(1_000))
        .unwrap();
    e.mark_remote_admin_target_connected(rid, rep.id);
    assert!(e.is_remote_admin_target_connected(rid, rep.id));

    let fx_reb = e
        .step(
            EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(930),
                target_id: rep.id,
                operation: RemoteCliOperation::RebootRemoteNode,
            },
            clock(2_000, 2),
        )
        .unwrap();
    let _ = ack_writes(&mut e, &fx_reb, clock(2_005, 2));
    let _ = rx(
        &mut e,
        g,
        message_sent_frame(0, [9, 8, 7, 6], 10_000),
        clock(2_010, 2),
    );
    let dl = e.next_deadline().expect("fire-and-forget deadline");
    assert_eq!(dl.0, 2_010 + mc1_app::FIRE_AND_FORGET_CLI_MS);
    let fx_done = e.step(EngineInput::Tick, clock(dl.0, 4)).unwrap();
    assert!(fx_done.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::TypedRemoteCliCompleted {
            op_id: RemoteOpId(930),
            result: Ok(RemoteCliOutput::Unit),
            ..
        })
    )));
    assert!(fx_done.iter().any(|x| matches!(
        x,
        EngineEffect::Push(PushEvent::RemoteAdminTargetUpdated {
            target_id,
            is_connected: false,
            ..
        }) if *target_id == rep.id
    )));
    assert!(!e.is_remote_admin_target_connected(rid, rep.id));

    let sensor = store
        .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
            radio_id: rid.0,
            public_key: sensor_pk.to_vec(),
            name: "PowerSensor".into(),
            role: REMOTE_NODE_ROLE_SENSOR,
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    store
        .update_remote_admin_target_login(sensor.id, ROOM_PERMISSION_ADMIN, Some(1_000))
        .unwrap();
    e.mark_remote_admin_target_connected(rid, sensor.id);
    assert!(e.is_remote_admin_target_connected(rid, sensor.id));

    let fx_off = e
        .step(
            EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(931),
                target_id: sensor.id,
                operation: RemoteCliOperation::PowerOffRemoteNode,
            },
            clock(6_000, 6),
        )
        .unwrap();
    let _ = ack_writes(&mut e, &fx_off, clock(6_005, 6));
    let _ = rx(
        &mut e,
        g,
        message_sent_frame(0, [5, 4, 3, 2], 10_000),
        clock(6_010, 6),
    );
    let dl_off = e.next_deadline().expect("poweroff deadline");
    assert_eq!(dl_off.0, 6_010 + mc1_app::FIRE_AND_FORGET_CLI_MS);
    let fx_off_done = e.step(EngineInput::Tick, clock(dl_off.0, 8)).unwrap();
    assert!(fx_off_done.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::TypedRemoteCliCompleted {
            op_id: RemoteOpId(931),
            result: Ok(RemoteCliOutput::Unit),
            ..
        })
    )));
    assert!(!e.is_remote_admin_target_connected(rid, sensor.id));
}
