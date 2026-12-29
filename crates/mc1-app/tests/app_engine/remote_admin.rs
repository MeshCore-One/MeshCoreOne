use crate::common::raw::{
    FIXED_EPOCH, ack_writes, channel_message_frame, clock, complete_handshake,
    contact_message_frame, err_frame, login_success_frame, mesh_contact_for, message_sent_frame,
    no_more_messages_frame, ok_frame, open_engine_with_secrets, rx, seed_device, seed_pubkey,
    seed_session_dto, seed_uuid,
};
use mc1_app::MeshRequestPriority;
use mc1_app::{
    AppEngine, ConnectionPhase, ContactMutationAction, EngineClock, EngineEffect, EngineInput,
    LoginPasswordPersistence, LoginPasswordSource, OpError, PairingOutcome, RemoteOpId,
    SecretString, validate_remote_password_length,
};
use mc1_codecs::{DeviceId, LinkGeneration, PublicKey, RadioId};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::db::SqliteStore;
use mc1_store::store::rooms::{
    REMOTE_NODE_ROLE_REPEATER, ROOM_PERMISSION_ADMIN, ROOM_PERMISSION_GUEST,
};
use meshcore::{ContactType, FLOOD_PATH_LEN_SENTINEL};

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
    dev: DeviceId,
    pk: [u8; 32],
    name: &str,
    clk: EngineClock,
) -> (LinkGeneration, RadioId) {
    let (g, _, _) = complete_handshake(e, dev, pk, name, 8, None, clk);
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
    session_id: UuidBytes,
    cmd: &str,
    accepts_any_response: bool,
    ms: u64,
    unix: u32,
) -> Vec<EngineEffect> {
    e.step(
        EngineInput::SendRemoteCliCommand {
            op_id,
            session_id,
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
    let (g, radio_a) = connect_ready(
        &mut e,
        DeviceId(seed_uuid(1)),
        seed_pubkey(0x11),
        "Radio-A",
        clock(1_000, 10),
    );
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
        secrets.get(&PublicKey(rep_pk)).as_deref(),
        Some("adminpass")
    );
    assert!(e.is_session_connected(rep_sid));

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

    let (dev_b, radio_b) = (DeviceId(seed_uuid(98)), RadioId(seed_uuid(99)));
    store
        .save_device(&seed_device(
            dev_b.0,
            radio_b.0,
            seed_pubkey(0x22),
            "Radio-B",
            false,
        ))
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
            EngineInput::RemoveRemoteNodeSession {
                session_id: rep_sid,
            },
            clock(4_000, 40),
        )
        .unwrap();
    assert!(!secrets.take_deleted().contains(&PublicKey(rep_pk)));
    let _ = e
        .step(
            EngineInput::BeginRadioErase {
                device_id: dev_b,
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
    assert!(secrets.take_deleted().contains(&PublicKey(rep_pk)));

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
    assert!(secrets.take_deleted().contains(&PublicKey(rep2_pk)));
    assert!(ed.iter().any(|x| matches!(x, EngineEffect::Push(mc1_app::PushEvent::ContactsDeleted { radio_id: r, contact_ids, clear_storage_full: true }) if *r == radio_a && contact_ids == &vec![rep2_cid])));
    assert!(ed.iter().any(|x| matches!(x, EngineEffect::Push(mc1_app::PushEvent::NodeStorageFullChanged { radio_id: r, is_full: false }) if *r == radio_a)));
    assert!(
        store
            .fetch_contact_without_avatar_by_id(rep2_cid)
            .unwrap()
            .is_none()
            && store
                .fetch_remote_node_session_by_id(rep2_sid)
                .unwrap()
                .is_none()
    );
}

#[test]
fn remote_cli_serial_queue_password_invalidation_and_unsolicited_passthrough() {
    let (_d, store, secrets, mut e) = open_engine_with_secrets();
    let (g, rid) = connect_ready(
        &mut e,
        DeviceId(seed_uuid(1)),
        seed_pubkey(0x11),
        "Radio-CLI",
        clock(1_000, 10),
    );
    let (rep_pk, rep_sid) = (seed_pubkey(0x55), seed_uuid(31));
    let rep_p6: [u8; 6] = rep_pk[..6].try_into().unwrap();
    seed_c(&store, rid, rep_pk, "CLI-Rep", 1, vec![0xAB]);
    seed_s(&store, rep_sid, rid, rep_pk, "CLI-Rep", true);
    e.mark_session_connected(rep_sid);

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
    assert!(secrets.take_deleted().contains(&PublicKey(rep_pk)));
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
