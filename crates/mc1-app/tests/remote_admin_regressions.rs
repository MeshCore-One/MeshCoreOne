mod common;

use common::{
    BASE_UNIX, ReadySpec, StaticSecretStore, ack_all_writes, clk, contact_frame, contact_id_for,
    contact_msg_frame_typed, drive_to_ready, login_ok_frame, ok_frame, open_ready_engine, pk, rx,
    send_confirmed_frame, send_frames, sent_frame, typed_contact, uuid, write_completed,
};
use mc1_app::{
    AppEngine, BinaryQueryRequest, EngineEffect, EngineInput, LoginPasswordPersistence,
    LoginPasswordSource, MeshRequestPriority, OpCompletion, OpError, RemoteOpId, SecretString,
    TransportDirective, WriteOutcome,
};
use mc1_codecs::{LinkGeneration, PublicKey};
use mc1_store::db::StoragePaths;
use mc1_store::db::pool::SqliteStore;
use mc1_store::store::messages::MESSAGE_STATUS_DELIVERED;
use mc1_store::store::rooms::{REMOTE_NODE_ROLE_REPEATER, REMOTE_NODE_ROLE_SENSOR};
use meshcore::{CommandCode, ContactType, ErrorCode, ResponseCode, TextType};
use std::sync::Arc;

fn login_session(
    engine: &mut AppEngine,
    g: LinkGeneration,
    op_id: u64,
    input: EngineInput,
    p6: [u8; 6],
    t: u64,
    u: u32,
) -> mc1_store::codec::uuid_v4::UuidBytes {
    let mut fx = engine.step(input, clk(t, u)).unwrap();
    let _ = ack_all_writes(engine, &fx, clk(t + 2, u));
    if send_frames(&fx)
        .iter()
        .any(|(_, _, b)| b.first() == Some(&CommandCode::SetFloodScope.as_byte()))
    {
        fx = rx(engine, g, ok_frame(), clk(t + 4, u));
        let _ = ack_all_writes(engine, &fx, clk(t + 6, u));
    }
    let _ = rx(
        engine,
        g,
        sent_frame(0, [op_id as u8; 4], 500),
        clk(t + 10, u),
    );
    rx(engine, g, login_ok_frame(p6), clk(t + 20, u))
        .iter()
        .find_map(|e| match e {
            EngineEffect::Op(OpCompletion::RemoteLoginCompleted {
                op_id: id,
                result: Ok(o),
                ..
            }) if *id == RemoteOpId(op_id) => Some(o.session_id),
            _ => None,
        })
        .expect("session_id")
}

#[test]
fn retry_room_message_advances_wire_ts_after_reconnect_relogin_and_room_cli() {
    let room = typed_contact(0x62, ContactType::Room, "TownSquare", 0xAA);
    let room_pk = room.public_key;
    let room_p6: [u8; 6] = room_pk[..6].try_into().unwrap();
    let ready = |e: &mut AppEngine, t0: u64, u0: u32| {
        drive_to_ready(
            e,
            ReadySpec {
                t0_ms: t0,
                unix_delta: u0,
                ..ReadySpec::standard(pk(0x61), "Me", std::slice::from_ref(&room))
            },
        )
        .0
    };

    let dir = tempfile::tempdir().unwrap();
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
    let mut engine = AppEngine::new(Arc::clone(&store));
    let g1 = ready(&mut engine, 0, 0);
    let rid = engine.active().unwrap().radio_id().unwrap();
    let room_cid = contact_id_for(&store, rid, &room_pk);

    let session_id = login_session(
        &mut engine,
        g1,
        1,
        EngineInput::JoinRoom {
            op_id: RemoteOpId(1),
            contact_id: room_cid,
            password: LoginPasswordSource::Explicit(SecretString::new("admin")),
            password_persistence: LoginPasswordPersistence::PreserveStored,
            use_flood_override: false,
        },
        room_p6,
        1_000,
        5,
    );

    let (post_a, post_b) = (uuid(0xA1), uuid(0xA2));
    let fx_a = engine
        .step(
            EngineInput::SendRoomMessage {
                op_id: RemoteOpId(2),
                session_id,
                message_id: post_a,
                text: "post A".into(),
            },
            clk(2_000, 10),
        )
        .unwrap();
    let (_, wid_a, frame_a) = send_frames(&fx_a).into_iter().next().unwrap();
    assert_eq!(
        u32::from_le_bytes(frame_a[3..7].try_into().unwrap()),
        BASE_UNIX + 10
    );
    let _ = write_completed(
        &mut engine,
        g1,
        wid_a,
        WriteOutcome::LinkRejectedBeforeSubmit,
        clk(2_005, 10),
    );

    let fx_b = engine
        .step(
            EngineInput::SendRoomMessage {
                op_id: RemoteOpId(3),
                session_id,
                message_id: post_b,
                text: "post B".into(),
            },
            clk(3_000, 20),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_b, clk(3_005, 20));
    let _ = rx(&mut engine, g1, sent_frame(0, [2; 4], 500), clk(3_010, 20));
    let _ = rx(
        &mut engine,
        g1,
        send_confirmed_frame([2; 4], 50),
        clk(3_020, 20),
    );
    assert_eq!(
        store
            .fetch_room_message(post_b)
            .unwrap()
            .unwrap()
            .status_raw_value,
        MESSAGE_STATUS_DELIVERED
    );

    let _ = engine
        .step(
            EngineInput::TransportDisconnected { generation: g1 },
            clk(3_500, 20),
        )
        .unwrap();
    let mut engine = AppEngine::new(Arc::clone(&store));
    let g2 = ready(&mut engine, 4_000, 25);

    let retry_ts = |e: &mut AppEngine, op_id: u64, t: u64, u: u32, fail: bool| -> u32 {
        let mut fx = e
            .step(
                EngineInput::RetryRoomMessage {
                    op_id: RemoteOpId(op_id),
                    message_id: post_a,
                },
                clk(t, u),
            )
            .unwrap();
        if send_frames(&fx)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::SetFloodScope.as_byte()))
        {
            let _ = ack_all_writes(e, &fx, clk(t + 1, u));
            fx = e
                .step(
                    EngineInput::InboundFrame {
                        generation: g2,
                        bytes: ok_frame(),
                    },
                    clk(t + 2, u),
                )
                .unwrap();
        }
        let (_, wid, frame) = send_frames(&fx).into_iter().next().unwrap();
        if fail {
            let _ = write_completed(
                e,
                g2,
                wid,
                WriteOutcome::LinkRejectedBeforeSubmit,
                clk(t + 5, u),
            );
        }
        u32::from_le_bytes(frame[3..7].try_into().unwrap())
    };

    assert!(retry_ts(&mut engine, 4, 5_000, 25, true) > BASE_UNIX + 20);

    let fx_relogin = engine
        .step(
            EngineInput::ReconnectRoom {
                op_id: RemoteOpId(5),
                session_id,
                use_flood_override: false,
            },
            clk(6_000, 60),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_relogin, clk(6_005, 60));
    let _ = rx(&mut engine, g2, sent_frame(0, [3; 4], 500), clk(6_010, 60));
    let _ = rx(&mut engine, g2, login_ok_frame(room_p6), clk(6_020, 60));
    assert!(retry_ts(&mut engine, 6, 6_100, 60, true) > BASE_UNIX + 60);

    let fx_cli = engine
        .step(
            EngineInput::SendRemoteCliCommand {
                op_id: RemoteOpId(7),
                session_id,
                command: SecretString::new("get name"),
                timeout_ms: Some(2_000),
                accepts_any_response: false,
            },
            clk(7_000, 90),
        )
        .unwrap();
    let cli_frame = send_frames(&fx_cli).into_iter().next().unwrap().2;
    let cli_prefix = std::str::from_utf8(&cli_frame[13..16]).unwrap().to_owned();
    let _ = ack_all_writes(&mut engine, &fx_cli, clk(7_005, 90));
    let _ = rx(&mut engine, g2, sent_frame(0, [4; 4], 500), clk(7_010, 90));
    let _ = rx(
        &mut engine,
        g2,
        contact_msg_frame_typed(
            room_p6,
            TextType::CliData,
            BASE_UNIX + 90,
            &format!("{cli_prefix}> TownSquare"),
        ),
        clk(7_020, 90),
    );
    assert!(retry_ts(&mut engine, 8, 7_100, 90, false) > BASE_UNIX + 90);
}

#[test]
fn device_lock_cancels_active_remote_cli_flood_recovery_login() {
    let rep = typed_contact(0x72, ContactType::Repeater, "RidgeRepeater", 0xAA);
    let rep_pk = rep.public_key;
    let rep_p6: [u8; 6] = rep_pk[..6].try_into().unwrap();
    let dir = tempfile::tempdir().unwrap();
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
    let mut engine = AppEngine::with_secret_store(
        Arc::clone(&store),
        Arc::new(StaticSecretStore(rep_pk, "secret-admin-pw")),
    );
    let (g, _) = drive_to_ready(
        &mut engine,
        ReadySpec::standard(pk(0x71), "Me", std::slice::from_ref(&rep)),
    );
    let session_id = login_session(
        &mut engine,
        g,
        1,
        EngineInput::LoginRemoteNode {
            op_id: RemoteOpId(1),
            public_key: PublicKey(rep_pk),
            role: REMOTE_NODE_ROLE_REPEATER,
            name: "RidgeRepeater".into(),
            password: LoginPasswordSource::Explicit(SecretString::new("secret-admin-pw")),
            password_persistence: LoginPasswordPersistence::PreserveStored,
            require_admin: true,
            priority: MeshRequestPriority::Interactive,
            use_flood_override: false,
        },
        rep_p6,
        1_000,
        5,
    );

    let fx_cli = engine
        .step(
            EngineInput::SendRemoteCliCommand {
                op_id: RemoteOpId(2),
                session_id,
                command: SecretString::new("get name"),
                timeout_ms: Some(1_000),
                accepts_any_response: false,
            },
            clk(2_000, 10),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_cli, clk(2_005, 10));
    let _ = rx(&mut engine, g, sent_frame(0, [2; 4], 200), clk(2_010, 10));

    let dl = engine.next_deadline().expect("cli reply deadline");
    let fx_timeout = engine.step(EngineInput::Tick, clk(dl.0 + 1, 15)).unwrap();
    assert_eq!(
        send_frames(&fx_timeout)[0].2[0],
        CommandCode::GetContactByKey.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_timeout, clk(dl.0 + 2, 15));
    let fx_reset = rx(&mut engine, g, contact_frame(&rep), clk(dl.0 + 3, 15));
    assert_eq!(
        send_frames(&fx_reset)[0].2[0],
        CommandCode::ResetPath.as_byte()
    );

    let fx_flood_login = engine
        .step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: ok_frame(),
            },
            clk(dl.0 + 4, 15),
        )
        .unwrap();
    let (_, login_wid, login_bytes) = send_frames(&fx_flood_login).into_iter().next().unwrap();
    assert_eq!(login_bytes[0], CommandCode::SendLogin.as_byte());
    assert!(
        login_bytes
            .windows(b"secret-admin-pw".len())
            .any(|w| w == b"secret-admin-pw")
    );

    let fx_lock = engine
        .step(
            EngineInput::ProtectedDataWillBecomeUnavailable,
            clk(dl.0 + 10, 15),
        )
        .unwrap();
    assert!(fx_lock.iter().any(|e| matches!(
        e,
        EngineEffect::Transport(TransportDirective::CancelWrite {
            generation,
            write_id,
        }) if *generation == g && *write_id == login_wid
    )));
    assert!(fx_lock.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::RemoteCliCompleted {
            op_id: RemoteOpId(2),
            result: Err(OpError::DeviceLocked),
            ..
        })
    )));
}

#[test]
fn sensor_160b_cli_and_flood_login_error_surfacing() {
    let sensor = typed_contact(0x88, ContactType::Sensor, "FieldSensor", 0xBB);
    let sensor_pk = sensor.public_key;
    let sensor_p6: [u8; 6] = sensor_pk[..6].try_into().unwrap();
    let dir = tempfile::tempdir().unwrap();
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
    let mut engine = AppEngine::with_secret_store(
        Arc::clone(&store),
        Arc::new(StaticSecretStore(sensor_pk, "sensor-pw")),
    );
    let (g, _) = drive_to_ready(
        &mut engine,
        ReadySpec::standard(pk(0x81), "Me", std::slice::from_ref(&sensor)),
    );
    let session_id = login_session(
        &mut engine,
        g,
        901,
        EngineInput::LoginRemoteNode {
            op_id: RemoteOpId(901),
            public_key: PublicKey(sensor_pk),
            role: REMOTE_NODE_ROLE_SENSOR,
            name: "FieldSensor".into(),
            password: LoginPasswordSource::Explicit(SecretString::new("sensor-pw")),
            password_persistence: LoginPasswordPersistence::PreserveStored,
            require_admin: true,
            priority: MeshRequestPriority::Interactive,
            use_flood_override: false,
        },
        sensor_p6,
        1_000,
        5,
    );

    let cmd_160 = format!("set note {}", "x".repeat(151));
    assert_eq!(
        cmd_160.len(),
        meshcore::protocol_limits::MAX_DIRECT_MESSAGE_LENGTH
    );
    let fx_160 = engine
        .step(
            EngineInput::SendRemoteCliCommand {
                op_id: RemoteOpId(902),
                session_id,
                command: SecretString::new(&cmd_160),
                timeout_ms: Some(1_000),
                accepts_any_response: false,
            },
            clk(2_000, 10),
        )
        .unwrap();
    let sent_160 = send_frames(&fx_160);
    assert_eq!(sent_160[0].2[0], CommandCode::SendMessage.as_byte());
    assert!(sent_160[0].2.ends_with(cmd_160.as_bytes()));
    let _ = ack_all_writes(&mut engine, &fx_160, clk(2_005, 10));
    let _ = rx(&mut engine, g, sent_frame(0, [2; 4], 200), clk(2_010, 10));
    let fx_reply = rx(
        &mut engine,
        g,
        contact_msg_frame_typed(sensor_p6, TextType::CliData, BASE_UNIX + 11, "OK"),
        clk(2_020, 11),
    );
    assert!(fx_reply.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::RemoteCliCompleted {
            op_id: RemoteOpId(902),
            result: Ok(text),
            ..
        }) if text == "OK"
    )));

    let fx_161 = engine
        .step(
            EngineInput::SendRemoteCliCommand {
                op_id: RemoteOpId(903),
                session_id,
                command: SecretString::new("a".repeat(161)),
                timeout_ms: Some(1_000),
                accepts_any_response: false,
            },
            clk(2_100, 12),
        )
        .unwrap();
    assert!(fx_161.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::RemoteCliCompleted {
            op_id: RemoteOpId(903),
            result: Err(OpError::InvalidSensorSetting),
            ..
        })
    )));

    let fx_cli = engine
        .step(
            EngineInput::SendRemoteCliCommand {
                op_id: RemoteOpId(904),
                session_id,
                command: SecretString::new("get name"),
                timeout_ms: Some(1_000),
                accepts_any_response: false,
            },
            clk(3_000, 20),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_cli, clk(3_005, 20));
    let _ = rx(&mut engine, g, sent_frame(0, [3; 4], 200), clk(3_010, 20));
    let dl = engine.next_deadline().expect("cli timeout deadline");
    let fx_to = engine.step(EngineInput::Tick, clk(dl.0 + 1, 25)).unwrap();
    assert_eq!(
        send_frames(&fx_to)[0].2[0],
        CommandCode::GetContactByKey.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_to, clk(dl.0 + 2, 25));
    let fx_reset = rx(&mut engine, g, contact_frame(&sensor), clk(dl.0 + 3, 25));
    assert_eq!(
        send_frames(&fx_reset)[0].2[0],
        CommandCode::ResetPath.as_byte()
    );
    let fx_flood_login = rx(&mut engine, g, ok_frame(), clk(dl.0 + 4, 25));
    assert_eq!(
        send_frames(&fx_flood_login)[0].2[0],
        CommandCode::SendLogin.as_byte()
    );

    let fx_err = rx(
        &mut engine,
        g,
        vec![
            ResponseCode::Error.as_byte(),
            ErrorCode::TableFull.as_byte(),
        ],
        clk(dl.0 + 10, 25),
    );
    let fx_done = if send_frames(&fx_err)
        .iter()
        .any(|(_, _, b)| b.first() == Some(&CommandCode::UpdateContact.as_byte()))
    {
        rx(&mut engine, g, ok_frame(), clk(dl.0 + 15, 25))
    } else {
        fx_err
    };
    assert!(fx_done.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::RemoteCliCompleted {
            op_id: RemoteOpId(904),
            result: Err(OpError::DeviceError { code }),
            ..
        }) if *code == ErrorCode::TableFull.as_byte()
    )));
}

#[test]
fn room_server_status_persists_none_for_repeater_only_metrics() {
    let room = typed_contact(0x91, ContactType::Room, "TownRoom", 0xAA);
    let rep = typed_contact(0x92, ContactType::Repeater, "HillRepeater", 0xAA);
    let (room_pk, rep_pk) = (room.public_key, rep.public_key);
    let (_dir, store, mut engine, g, _) =
        open_ready_engine(14, "v1.19.0", pk(0x90), "Me", &[room, rep]);

    let status_frame = |pk32: [u8; 32], tail8: [u8; 8]| -> Vec<u8> {
        let mut f = vec![ResponseCode::StatusResponse.as_byte(), 0];
        f.extend_from_slice(&pk32[..6]);
        f.extend_from_slice(&3900u16.to_le_bytes());
        f.extend_from_slice(&0u16.to_le_bytes());
        f.extend_from_slice(&(-110i16).to_le_bytes());
        f.extend_from_slice(&(-70i16).to_le_bytes());
        f.extend_from_slice(&42u32.to_le_bytes());
        f.extend_from_slice(&17u32.to_le_bytes());
        f.extend_from_slice(&12u32.to_le_bytes());
        f.extend_from_slice(&3600u32.to_le_bytes());
        f.extend_from_slice(&5u32.to_le_bytes());
        f.extend_from_slice(&12u32.to_le_bytes());
        f.extend_from_slice(&20u32.to_le_bytes());
        f.extend_from_slice(&22u32.to_le_bytes());
        f.extend_from_slice(&0u16.to_le_bytes());
        f.extend_from_slice(&28i16.to_le_bytes());
        f.extend_from_slice(&1u16.to_le_bytes());
        f.extend_from_slice(&2u16.to_le_bytes());
        f.extend_from_slice(&tail8);
        f.extend_from_slice(&[0u8; 4]);
        f
    };

    let mut room_tail = [0u8; 8];
    room_tail[0..2].copy_from_slice(&14u16.to_le_bytes());
    room_tail[2..4].copy_from_slice(&9u16.to_le_bytes());
    let mut rep_tail = [0u8; 8];
    rep_tail[0..4].copy_from_slice(&777u32.to_le_bytes());
    rep_tail[4..8].copy_from_slice(&3u32.to_le_bytes());

    for (op_id, pk32, ct, tail, t, u) in [
        (
            950u64,
            room_pk,
            ContactType::Room,
            room_tail,
            1_000u64,
            10u32,
        ),
        (951, rep_pk, ContactType::Repeater, rep_tail, 2_000, 20),
    ] {
        let mut fx = engine
            .step(
                EngineInput::BinaryQuery {
                    op_id: RemoteOpId(op_id),
                    public_key: PublicKey(pk32),
                    request: BinaryQueryRequest::Status {
                        contact_type: Some(ct),
                        priority: MeshRequestPriority::Interactive,
                    },
                    allow_flood_fallback: false,
                },
                clk(t, u),
            )
            .unwrap();
        let _ = ack_all_writes(&mut engine, &fx, clk(t + 2, u));
        if send_frames(&fx)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::SetFloodScope.as_byte()))
        {
            fx = rx(&mut engine, g, ok_frame(), clk(t + 4, u));
            let _ = ack_all_writes(&mut engine, &fx, clk(t + 6, u));
        }
        let _ = rx(
            &mut engine,
            g,
            sent_frame(0, [op_id as u8; 4], 500),
            clk(t + 10, u),
        );
        let _ = rx(&mut engine, g, status_frame(pk32, tail), clk(t + 20, u));
    }

    let room_snap = store
        .fetch_latest_node_status_snapshot(&room_pk)
        .unwrap()
        .unwrap();
    assert_eq!(
        (
            room_snap.posted_count,
            room_snap.post_push_count,
            room_snap.rx_airtime_seconds,
            room_snap.receive_errors
        ),
        (Some(14), Some(9), None, None)
    );
    let rep_snap = store
        .fetch_latest_node_status_snapshot(&rep_pk)
        .unwrap()
        .unwrap();
    assert_eq!(
        (
            rep_snap.rx_airtime_seconds,
            rep_snap.receive_errors,
            rep_snap.posted_count,
            rep_snap.post_push_count
        ),
        (Some(777), Some(3), None, None)
    );
}

#[test]
fn remote_cli_rejects_region_load_upfront_and_allows_space_only_terminator_on_sensor() {
    let sensor = typed_contact(0x95, ContactType::Sensor, "FieldSensor", 0xAA);
    let chat = typed_contact(0x96, ContactType::Chat, "PeerNode", 0xBB);
    let sensor_pk = sensor.public_key;
    let (_dir, store, mut engine, g, rid) =
        open_ready_engine(14, "v1.19.0", pk(0x94), "Me", &[sensor, chat]);
    let chat_cid = contact_id_for(&store, rid, &pk(0x96));
    let sid = login_session(
        &mut engine,
        g,
        960,
        EngineInput::LoginRemoteNode {
            op_id: RemoteOpId(960),
            public_key: PublicKey(sensor_pk),
            role: REMOTE_NODE_ROLE_SENSOR,
            name: "FieldSensor".into(),
            password: LoginPasswordSource::Explicit(SecretString::new("admin")),
            password_persistence: LoginPasswordPersistence::PreserveStored,
            require_admin: true,
            priority: MeshRequestPriority::Interactive,
            use_flood_override: false,
        },
        sensor_pk[..6].try_into().unwrap(),
        1_000,
        10,
    );

    for (idx, cmd) in ["region load", "01|region load", "  REGION LOAD "]
        .into_iter()
        .enumerate()
    {
        for (op_id, inp) in [
            (
                RemoteOpId(961 + idx as u64),
                EngineInput::SendRemoteCliCommand {
                    op_id: RemoteOpId(961 + idx as u64),
                    session_id: sid,
                    command: SecretString::new(cmd),
                    timeout_ms: None,
                    accepts_any_response: false,
                },
            ),
            (
                RemoteOpId(970 + idx as u64),
                EngineInput::SendContactCliCommand {
                    op_id: RemoteOpId(970 + idx as u64),
                    contact_id: chat_cid,
                    command: SecretString::new(cmd),
                    timeout_ms: None,
                },
            ),
        ] {
            let fx = engine
                .step(inp, clk(2_000 + (idx as u64) * 10, 20))
                .unwrap();
            assert!(send_frames(&fx).is_empty());
            assert!(fx.iter().any(|e| matches!(e, EngineEffect::Op(OpCompletion::RemoteCliCompleted { op_id: id, result: Err(OpError::InvalidInput), .. }) if *id == op_id)));
        }
    }

    let fx_blank = engine
        .step(
            EngineInput::SendRemoteCliCommand {
                op_id: RemoteOpId(980),
                session_id: sid,
                command: SecretString::new(" "),
                timeout_ms: None,
                accepts_any_response: false,
            },
            clk(3_000, 30),
        )
        .unwrap();
    let f = send_frames(&fx_blank);
    assert!(
        f.len() == 1
            && f[0].2[0] == CommandCode::SendMessage.as_byte()
            && f[0].2.last() == Some(&b' ')
    );
}
