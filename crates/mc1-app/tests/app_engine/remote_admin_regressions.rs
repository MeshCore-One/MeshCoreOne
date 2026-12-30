use crate::common;
use crate::common::{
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
use mc1_store::backup::dto::{BroadcastDeliveryStatus, RoomMessageStatus};
use mc1_store::db::StoragePaths;
use mc1_store::db::pool::SqliteStore;
use mc1_store::store::rooms::{
    REMOTE_NODE_ROLE_REPEATER, REMOTE_NODE_ROLE_ROOM_SERVER, REMOTE_NODE_ROLE_SENSOR,
    ROOM_PERMISSION_ADMIN, RemoteAdminTargetPresentation,
};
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
            }) if *id == RemoteOpId(op_id) => Some(o.id),
            _ => None,
        })
        .expect("record id")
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
                room_membership_id: session_id,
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
    let persisted_post_a_before = store.fetch_room_message(post_a).unwrap().unwrap();
    assert_eq!(persisted_post_a_before.timestamp, BASE_UNIX + 10);
    let assert_post_a_persisted_unchanged = || {
        let row = store.fetch_room_message(post_a).unwrap().unwrap();
        assert_eq!(row.timestamp, persisted_post_a_before.timestamp);
        assert_eq!(row.created_at_ms, persisted_post_a_before.created_at_ms);
        assert_eq!(
            row.deduplication_key,
            persisted_post_a_before.deduplication_key
        );
    };

    let fx_b = engine
        .step(
            EngineInput::SendRoomMessage {
                op_id: RemoteOpId(3),
                room_membership_id: session_id,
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
    let saved_post_b = store.fetch_room_message(post_b).unwrap().unwrap();
    assert_eq!(
        saved_post_b.status,
        RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent)
    );
    assert_eq!(saved_post_b.ack_code, Some(u32::from_le_bytes([2; 4])));

    let _ = engine
        .step(
            EngineInput::TransportDisconnected {
                generation: g1,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clk(3_500, 20),
        )
        .unwrap();
    let mut engine = AppEngine::new(Arc::clone(&store));
    let g2 = ready(&mut engine, 4_000, 25);

    let retry_frame = |e: &mut AppEngine, op_id: u64, t: u64, u: u32, fail: bool| -> (u32, u8) {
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
        } else {
            let _ = write_completed(e, g2, wid, WriteOutcome::Acked, clk(t + 5, u));
        }
        (
            u32::from_le_bytes(frame[3..7].try_into().unwrap()),
            frame[2],
        )
    };

    let (ts_after_reconnect, attempt_after_reconnect) =
        retry_frame(&mut engine, 4, 5_000, 25, true);
    assert!(ts_after_reconnect > BASE_UNIX + 20);
    assert_eq!(attempt_after_reconnect, 0);
    assert_post_a_persisted_unchanged();

    let fx_relogin = engine
        .step(
            EngineInput::ReconnectRoom {
                op_id: RemoteOpId(5),
                room_membership_id: session_id,
                use_flood_override: false,
            },
            clk(6_000, 60),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_relogin, clk(6_005, 60));
    let _ = rx(&mut engine, g2, sent_frame(0, [3; 4], 500), clk(6_010, 60));
    let _ = rx(&mut engine, g2, login_ok_frame(room_p6), clk(6_020, 60));
    let (ts_after_relogin, attempt_after_relogin) = retry_frame(&mut engine, 6, 6_100, 60, true);
    assert!(ts_after_relogin > BASE_UNIX + 60);
    assert_eq!(attempt_after_relogin, 0);
    assert_post_a_persisted_unchanged();

    let room_admin_target = store
        .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
            radio_id: rid.0,
            public_key: room_pk.to_vec(),
            name: "TownSquare".into(),
            role: REMOTE_NODE_ROLE_ROOM_SERVER,
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    store
        .update_remote_admin_target_login(
            room_admin_target.id,
            ROOM_PERMISSION_ADMIN,
            Some(i64::from(BASE_UNIX + 60) * 1_000),
        )
        .unwrap();

    let fx_cli = engine
        .step(
            EngineInput::SendRemoteCliCommand {
                op_id: RemoteOpId(7),
                target_id: room_admin_target.id,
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
    let (ts_after_cli, attempt_after_cli) = retry_frame(&mut engine, 8, 7_100, 90, false);
    assert!(ts_after_cli > BASE_UNIX + 90);
    assert_eq!(attempt_after_cli, 0);
    let _ = rx(&mut engine, g2, sent_frame(0, [5; 4], 500), clk(7_110, 90));
    let _ = rx(
        &mut engine,
        g2,
        send_confirmed_frame([5; 4], 60),
        clk(7_120, 90),
    );
    let delivered_post_a = store.fetch_room_message(post_a).unwrap().unwrap();
    assert_eq!(
        delivered_post_a.status,
        RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent)
    );
    assert_eq!(delivered_post_a.ack_code, Some(u32::from_le_bytes([5; 4])));
    assert_post_a_persisted_unchanged();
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
                target_id: session_id,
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
                target_id: session_id,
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
                target_id: session_id,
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
                target_id: session_id,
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
    assert!(
        send_frames(&fx_err)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::UpdateContact.as_byte())),
        "witness: failed FloodAttempt enqueues fire-and-forget UpdateContact rollback"
    );
    assert!(fx_err.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::RemoteCliCompleted {
            op_id: RemoteOpId(904),
            result: Err(OpError::DeviceError { code }),
            ..
        }) if *code == ErrorCode::TableFull.as_byte()
    )));
    let _ = rx(&mut engine, g, ok_frame(), clk(dl.0 + 15, 25));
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
                    target_id: sid,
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
                target_id: sid,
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

#[test]
fn room_post_wire_timestamp_exceeds_companion_rtc_same_second_login_cli_and_positive_drift() {
    let room = typed_contact(0xA2, ContactType::Room, "DriftRoom", 0xAA);
    let room_pk = room.public_key;
    let room_p6: [u8; 6] = room_pk[..6].try_into().unwrap();

    for (case_name, rtc_drift_secs, post_id_seed, op_mono, op_unix, phase_wrap_bump, run_cli) in [
        (
            "same_second_login_cli_post",
            0u32,
            0xB1u8,
            10_000u64,
            10u32,
            0u32,
            true,
        ),
        (
            "positive_300s_companion_rtc_drift",
            300u32,
            0xB2u8,
            10_000u64,
            10u32,
            0u32,
            true,
        ),
        (
            "sub_second_phase_wrap_after_join_room",
            300u32,
            0xB3u8,
            515u64,
            0u32,
            1u32,
            false,
        ),
    ] {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
        let mut engine = AppEngine::new(Arc::clone(&store));

        let fx0 = common::connect_bt(&mut engine, "Me", clk(0, 0));
        let g = send_frames(&fx0)[0].0;
        let _ = rx(
            &mut engine,
            g,
            common::device_info_frame(14, 100, 1, "v1.19.0"),
            clk(5, 0),
        );
        let _ = rx(
            &mut engine,
            g,
            common::self_info_frame(pk(0xA1), "Me"),
            clk(10, 0),
        );
        let _ = rx(&mut engine, g, ok_frame(), clk(12, 0));
        let _ = rx(
            &mut engine,
            g,
            common::current_time_frame(BASE_UNIX + rtc_drift_secs),
            clk(15, 0),
        );
        let _ = rx(
            &mut engine,
            g,
            vec![ResponseCode::AutoAddConfig.as_byte(), 0, 0],
            clk(18, 0),
        );
        let _ = rx(&mut engine, g, common::disabled_frame(), clk(20, 0));
        let _ = rx(&mut engine, g, common::contacts_start_frame(1), clk(22, 0));
        let _ = rx(&mut engine, g, contact_frame(&room), clk(23, 0));
        let _ = rx(
            &mut engine,
            g,
            common::contacts_end_frame(Some(BASE_UNIX)),
            clk(24, 0),
        );
        let _ = rx(
            &mut engine,
            g,
            common::channel_info_frame(0, "Public", [0x11; 16]),
            clk(26, 0),
        );
        let _ = rx(&mut engine, g, common::no_more_messages_frame(), clk(28, 0));

        let rid = engine.active().unwrap().radio_id().unwrap();
        let room_cid = contact_id_for(&store, rid, &room_pk);

        let companion_rtc_at_op = BASE_UNIX + rtc_drift_secs + op_unix + phase_wrap_bump;
        let mut companion_last_unique = 0u32;
        let mut companion_next_unique = |rtc: u32| -> u32 {
            if rtc <= companion_last_unique {
                companion_last_unique += 1;
            } else {
                companion_last_unique = rtc;
            }
            companion_last_unique
        };

        let login_ts = companion_next_unique(companion_rtc_at_op);
        let session_id = login_session(
            &mut engine,
            g,
            1001,
            EngineInput::JoinRoom {
                op_id: RemoteOpId(1001),
                contact_id: room_cid,
                password: LoginPasswordSource::Explicit(SecretString::new("admin")),
                password_persistence: LoginPasswordPersistence::PreserveStored,
                use_flood_override: false,
            },
            room_p6,
            op_mono,
            op_unix,
        );

        let mut min_prior_ts = login_ts;
        if run_cli {
            let admin_target = store
                .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
                    radio_id: rid.0,
                    public_key: room_pk.to_vec(),
                    name: "DriftRoom".into(),
                    role: REMOTE_NODE_ROLE_ROOM_SERVER,
                    latitude: 0.0,
                    longitude: 0.0,
                })
                .unwrap();
            store
                .update_remote_admin_target_login(
                    admin_target.id,
                    ROOM_PERMISSION_ADMIN,
                    Some(i64::from(BASE_UNIX) * 1_000),
                )
                .unwrap();
            let cli_ts = companion_next_unique(companion_rtc_at_op);
            min_prior_ts = min_prior_ts.max(cli_ts);
            let fx_cli = engine
                .step(
                    EngineInput::SendRemoteCliCommand {
                        op_id: RemoteOpId(1002),
                        target_id: admin_target.id,
                        command: SecretString::new("get name"),
                        timeout_ms: Some(2_000),
                        accepts_any_response: false,
                    },
                    clk(op_mono + 100, op_unix),
                )
                .unwrap();
            let cli_frame = send_frames(&fx_cli).into_iter().next().unwrap().2;
            let cli_prefix = std::str::from_utf8(&cli_frame[13..16]).unwrap().to_owned();
            let _ = ack_all_writes(&mut engine, &fx_cli, clk(op_mono + 105, op_unix));
            let _ = rx(
                &mut engine,
                g,
                sent_frame(0, [0; 4], 500),
                clk(op_mono + 110, op_unix),
            );
            let _ = rx(
                &mut engine,
                g,
                contact_msg_frame_typed(
                    room_p6,
                    TextType::CliData,
                    cli_ts,
                    &format!("{cli_prefix}> DriftRoom"),
                ),
                clk(op_mono + 120, op_unix),
            );
        }

        let post_mono = if run_cli { op_mono + 200 } else { op_mono + 45 };
        let post_id = uuid(post_id_seed);
        let fx_post = engine
            .step(
                EngineInput::SendRoomMessage {
                    op_id: RemoteOpId(1003),
                    room_membership_id: session_id,
                    message_id: post_id,
                    text: "hello after login and cli".into(),
                },
                clk(post_mono, op_unix),
            )
            .unwrap();
        let post_frame = send_frames(&fx_post).into_iter().next().unwrap().2;
        assert_eq!(post_frame[0], CommandCode::SendMessage.as_byte());
        assert_eq!(post_frame[1], TextType::PlainText.as_byte());
        let wire_ts = u32::from_le_bytes(post_frame[3..7].try_into().unwrap());
        assert!(
            wire_ts > login_ts && wire_ts > min_prior_ts,
            "{case_name}: wire_ts {wire_ts} must strictly exceed login_ts {login_ts} and prior {min_prior_ts}"
        );

        let _ = ack_all_writes(&mut engine, &fx_post, clk(post_mono + 5, op_unix));
        let _ = rx(
            &mut engine,
            g,
            sent_frame(0, [0xD1; 4], 500),
            clk(post_mono + 10, op_unix),
        );
        let _ = rx(
            &mut engine,
            g,
            send_confirmed_frame([0xD1; 4], 80),
            clk(post_mono + 20, op_unix),
        );
        let persisted = store.fetch_room_message(post_id).unwrap().unwrap();
        assert_eq!(
            persisted.status,
            RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent)
        );
        assert_eq!(persisted.ack_code, Some(u32::from_le_bytes([0xD1; 4])));
        assert_eq!(persisted.timestamp, BASE_UNIX + op_unix);
    }
}

#[test]
fn flood_attempt_path_update_skips_rollback_while_no_path_update_restores_before_next_mesh() {
    let rep_a = typed_contact(0xB1, ContactType::Repeater, "RepA", 0xAA);
    let rep_b = typed_contact(0xB2, ContactType::Repeater, "RepB", 0xBB);
    let (pk_a, pk_b) = (rep_a.public_key, rep_b.public_key);
    let (_dir, _store, mut engine, g, _) = open_ready_engine(
        14,
        "v1.19.0",
        pk(0xB0),
        "Me",
        &[rep_a.clone(), rep_b.clone()],
    );

    let drive_status_to_flood = |engine: &mut AppEngine,
                                 op_id: u64,
                                 contact: &meshcore::MeshContact,
                                 priority: MeshRequestPriority,
                                 t0: u64|
     -> u64 {
        let mut fx = engine
            .step(
                EngineInput::BinaryQuery {
                    op_id: RemoteOpId(op_id),
                    public_key: PublicKey(contact.public_key),
                    request: BinaryQueryRequest::Status {
                        contact_type: Some(ContactType::Repeater),
                        priority,
                    },
                    allow_flood_fallback: true,
                },
                clk(t0, 10),
            )
            .unwrap();
        let _ = ack_all_writes(engine, &fx, clk(t0 + 1, 10));
        if send_frames(&fx)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::SetFloodScope.as_byte()))
        {
            fx = rx(engine, g, ok_frame(), clk(t0 + 2, 10));
            let _ = ack_all_writes(engine, &fx, clk(t0 + 3, 10));
        }
        assert_eq!(
            send_frames(&fx)[0].2[0],
            CommandCode::SendStatusRequest.as_byte()
        );
        let _ = rx(
            engine,
            g,
            sent_frame(0, [op_id as u8; 4], 500),
            clk(t0 + 5, 10),
        );
        let mut tag_n = 1u8;
        let mut t;
        loop {
            t = engine.next_deadline().unwrap().0 + 1;
            let fx_tick = engine.step(EngineInput::Tick, clk(t, 15)).unwrap();
            let _ = ack_all_writes(engine, &fx_tick, clk(t + 1, 15));
            let sent = send_frames(&fx_tick);
            if sent.is_empty() {
                continue;
            }
            if sent[0].2[0] == CommandCode::SendStatusRequest.as_byte() {
                let _ = rx(
                    engine,
                    g,
                    sent_frame(0, [op_id as u8, tag_n, 0, 0], 500),
                    clk(t + 2, 15),
                );
                tag_n = tag_n.wrapping_add(1);
            } else {
                assert_eq!(sent[0].2[0], CommandCode::GetContactByKey.as_byte());
                break;
            }
        }
        let fx_rst = rx(engine, g, contact_frame(contact), clk(t + 2, 20));
        assert_eq!(
            send_frames(&fx_rst)[0].2[0],
            CommandCode::ResetPath.as_byte()
        );
        let fx_fl = rx(engine, g, ok_frame(), clk(t + 4, 20));
        assert_eq!(
            send_frames(&fx_fl)[0].2[0],
            CommandCode::SendStatusRequest.as_byte()
        );
        let _ = rx(
            engine,
            g,
            sent_frame(1, [op_id as u8 + 2; 4], 500),
            clk(t + 6, 20),
        );
        t + 6
    };

    let mut rep_a_learned = rep_a.clone();
    rep_a_learned.out_path = meshcore::MeshPath::direct(1, vec![0xCC]).unwrap();
    let t1 = drive_status_to_flood(
        &mut engine,
        1101,
        &rep_a,
        MeshRequestPriority::Interactive,
        1_000,
    );
    let mut path_upd = vec![ResponseCode::PathUpdate.as_byte()];
    path_upd.extend_from_slice(&pk_a);
    let fx_pu1 = rx(&mut engine, g, path_upd.clone(), clk(t1 + 5, 21));
    if send_frames(&fx_pu1)
        .iter()
        .any(|(_, _, b)| b.first() == Some(&CommandCode::GetContactByKey.as_byte()))
    {
        let _ = rx(
            &mut engine,
            g,
            contact_frame(&rep_a_learned),
            clk(t1 + 6, 21),
        );
    }
    let dl1a = engine.next_deadline().unwrap().0 + 1;
    let fx_fl_retry1 = engine.step(EngineInput::Tick, clk(dl1a, 25)).unwrap();
    assert_eq!(
        send_frames(&fx_fl_retry1)[0].2[0],
        CommandCode::SendStatusRequest.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_fl_retry1, clk(dl1a + 1, 25));
    let _ = rx(
        &mut engine,
        g,
        sent_frame(1, [0x77; 4], 500),
        clk(dl1a + 2, 25),
    );
    let dl1 = engine.next_deadline().unwrap().0 + 1;
    let fx_to1 = engine.step(EngineInput::Tick, clk(dl1, 30)).unwrap();
    assert!(
        !send_frames(&fx_to1)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::UpdateContact.as_byte())),
        "saw_path_update during FloodAttempt must suppress UpdateContact rollback on timeout"
    );
    assert!(fx_to1.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::RemoteAdminCompleted {
            op_id: RemoteOpId(1101),
            result: Err(OpError::Timeout),
            ..
        })
    )));

    let t2 = drive_status_to_flood(
        &mut engine,
        1102,
        &rep_a,
        MeshRequestPriority::Background,
        dl1 + 1_000,
    );
    let fx_pu2 = rx(&mut engine, g, path_upd, clk(t2 + 5, 35));
    if send_frames(&fx_pu2)
        .iter()
        .any(|(_, _, b)| b.first() == Some(&CommandCode::GetContactByKey.as_byte()))
    {
        let _ = rx(
            &mut engine,
            g,
            contact_frame(&rep_a_learned),
            clk(t2 + 6, 35),
        );
    }
    let fx_preempt = engine
        .step(
            EngineInput::BinaryQuery {
                op_id: RemoteOpId(1103),
                public_key: PublicKey(pk_b),
                request: BinaryQueryRequest::Status {
                    contact_type: Some(ContactType::Repeater),
                    priority: MeshRequestPriority::Interactive,
                },
                allow_flood_fallback: false,
            },
            clk(t2 + 10, 35),
        )
        .unwrap();
    assert!(
        !send_frames(&fx_preempt)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::UpdateContact.as_byte())),
        "saw_path_update during FloodAttempt must suppress UpdateContact rollback on preemption"
    );
    assert_eq!(
        send_frames(&fx_preempt)[0].2[0],
        CommandCode::SendStatusRequest.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_preempt, clk(t2 + 11, 35));
    let _ = rx(
        &mut engine,
        g,
        sent_frame(0, [0x33; 4], 500),
        clk(t2 + 15, 35),
    );
    let mut dl_b2;
    loop {
        dl_b2 = engine.next_deadline().unwrap().0 + 1;
        let fx_b = engine.step(EngineInput::Tick, clk(dl_b2, 40)).unwrap();
        let _ = ack_all_writes(&mut engine, &fx_b, clk(dl_b2 + 1, 40));
        if fx_b.iter().any(|e| {
            matches!(
                e,
                EngineEffect::Op(OpCompletion::RemoteAdminCompleted {
                    op_id: RemoteOpId(1103),
                    ..
                })
            )
        }) {
            break;
        }
        if !send_frames(&fx_b).is_empty() {
            let _ = rx(
                &mut engine,
                g,
                sent_frame(0, [0x34, (dl_b2 & 0xFF) as u8, 0, 0], 500),
                clk(dl_b2 + 2, 40),
            );
        }
    }

    let t3 = drive_status_to_flood(
        &mut engine,
        1104,
        &rep_a,
        MeshRequestPriority::Interactive,
        dl_b2 + 1_000,
    );
    let fx_q = engine
        .step(
            EngineInput::BinaryQuery {
                op_id: RemoteOpId(1105),
                public_key: PublicKey(pk_b),
                request: BinaryQueryRequest::Status {
                    contact_type: Some(ContactType::Repeater),
                    priority: MeshRequestPriority::Interactive,
                },
                allow_flood_fallback: false,
            },
            clk(t3 + 5, 50),
        )
        .unwrap();
    assert!(
        send_frames(&fx_q).is_empty(),
        "queued behind active FloodAttempt"
    );

    let dl3a = engine.next_deadline().unwrap().0 + 1;
    let fx_fl_retry3 = engine.step(EngineInput::Tick, clk(dl3a, 55)).unwrap();
    assert_eq!(
        send_frames(&fx_fl_retry3)[0].2[0],
        CommandCode::SendStatusRequest.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_fl_retry3, clk(dl3a + 1, 55));
    let _ = rx(
        &mut engine,
        g,
        sent_frame(1, [0x88; 4], 500),
        clk(dl3a + 2, 55),
    );
    let dl3 = engine.next_deadline().unwrap().0 + 1;
    let fx_to3 = engine.step(EngineInput::Tick, clk(dl3, 60)).unwrap();
    let frames_to3 = send_frames(&fx_to3);
    assert_eq!(
        frames_to3.len(),
        1,
        "UpdateContact rollback must run before queued next Mesh request"
    );
    assert_eq!(
        (frames_to3[0].2[0], frames_to3[0].2[35], frames_to3[0].2[36]),
        (CommandCode::UpdateContact.as_byte(), 1, 0xAA)
    );
    assert!(fx_to3.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::RemoteAdminCompleted {
            op_id: RemoteOpId(1104),
            result: Err(OpError::Timeout),
            ..
        })
    )));
    let _ = ack_all_writes(&mut engine, &fx_to3, clk(dl3 + 1, 60));
    let fx_next_mesh = rx(&mut engine, g, ok_frame(), clk(dl3 + 5, 60));
    assert_eq!(
        send_frames(&fx_next_mesh)[0].2[0],
        CommandCode::SendStatusRequest.as_byte()
    );
}

#[test]
fn same_second_status_request_advances_room_login_and_post_wire_timestamp() {
    let rep = typed_contact(0xC1, ContactType::Repeater, "HillRep", 0xAA);
    let room = typed_contact(0xC2, ContactType::Room, "TownRoom", 0xBB);
    let (rep_pk, room_pk) = (rep.public_key, room.public_key);
    let room_p6: [u8; 6] = room_pk[..6].try_into().unwrap();
    let (_dir, store, mut engine, g, _) =
        open_ready_engine(14, "v1.19.0", pk(0xC0), "Me", &[rep, room]);
    let rid = engine.active().unwrap().radio_id().unwrap();
    let room_cid = contact_id_for(&store, rid, &room_pk);

    let elapsed_secs = 10u32;
    let t_now = BASE_UNIX + elapsed_secs;
    let t0 = u64::from(elapsed_secs) * 1_000;

    let mut fx_status = engine
        .step(
            EngineInput::BinaryQuery {
                op_id: RemoteOpId(1201),
                public_key: PublicKey(rep_pk),
                request: BinaryQueryRequest::Status {
                    contact_type: Some(ContactType::Repeater),
                    priority: MeshRequestPriority::Interactive,
                },
                allow_flood_fallback: false,
            },
            clk(t0, elapsed_secs),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_status, clk(t0 + 1, elapsed_secs));
    if send_frames(&fx_status)
        .iter()
        .any(|(_, _, b)| b.first() == Some(&CommandCode::SetFloodScope.as_byte()))
    {
        fx_status = rx(&mut engine, g, ok_frame(), clk(t0 + 2, elapsed_secs));
        let _ = ack_all_writes(&mut engine, &fx_status, clk(t0 + 3, elapsed_secs));
    }
    assert_eq!(
        send_frames(&fx_status)[0].2[0],
        CommandCode::SendStatusRequest.as_byte()
    );

    // Firmware getCurrentTimeUnique() returns T on RequestStatus, advancing last_unique = T.
    let _ = rx(
        &mut engine,
        g,
        sent_frame(0, t_now.to_le_bytes(), 500),
        clk(t0 + 5, elapsed_secs),
    );
    let mut status_resp = vec![ResponseCode::StatusResponse.as_byte(), 0];
    status_resp.extend_from_slice(&rep_pk[..6]);
    status_resp.extend_from_slice(&3900u16.to_le_bytes());
    status_resp.extend_from_slice(&0u16.to_le_bytes());
    status_resp.extend_from_slice(&(-110i16).to_le_bytes());
    status_resp.extend_from_slice(&(-70i16).to_le_bytes());
    status_resp.extend_from_slice(&1u32.to_le_bytes());
    status_resp.extend_from_slice(&1u32.to_le_bytes());
    status_resp.extend_from_slice(&1u32.to_le_bytes());
    status_resp.extend_from_slice(&60u32.to_le_bytes());
    status_resp.extend_from_slice(&1u32.to_le_bytes());
    status_resp.extend_from_slice(&1u32.to_le_bytes());
    status_resp.extend_from_slice(&1u32.to_le_bytes());
    status_resp.extend_from_slice(&1u32.to_le_bytes());
    status_resp.extend_from_slice(&0u16.to_le_bytes());
    status_resp.extend_from_slice(&20i16.to_le_bytes());
    status_resp.extend_from_slice(&0u16.to_le_bytes());
    status_resp.extend_from_slice(&0u16.to_le_bytes());
    status_resp.extend_from_slice(&[0u8; 12]);
    let fx_status_done = rx(&mut engine, g, status_resp, clk(t0 + 10, elapsed_secs));
    assert!(fx_status_done.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::RemoteAdminCompleted {
            op_id: RemoteOpId(1201),
            result: Ok(_),
            ..
        })
    )));

    // Same-second JoinRoom calls getCurrentTimeUnique() -> T + 1 on companion firmware.
    let login_ts = t_now + 1;
    let session_id = login_session(
        &mut engine,
        g,
        1202,
        EngineInput::JoinRoom {
            op_id: RemoteOpId(1202),
            contact_id: room_cid,
            password: LoginPasswordSource::Explicit(SecretString::new("admin")),
            password_persistence: LoginPasswordPersistence::PreserveStored,
            use_flood_override: false,
        },
        room_p6,
        t0 + 20,
        elapsed_secs,
    );

    let post_id = uuid(0xC3);
    let fx_post = engine
        .step(
            EngineInput::SendRoomMessage {
                op_id: RemoteOpId(1203),
                room_membership_id: session_id,
                message_id: post_id,
                text: "same second after status and login".into(),
            },
            clk(t0 + 50, elapsed_secs),
        )
        .unwrap();
    let post_frame = send_frames(&fx_post).into_iter().next().unwrap().2;
    assert_eq!(post_frame[0], CommandCode::SendMessage.as_byte());
    assert_eq!(post_frame[1], TextType::PlainText.as_byte());
    let wire_ts = u32::from_le_bytes(post_frame[3..7].try_into().unwrap());
    assert!(
        wire_ts > login_ts,
        "room post wire_ts {wire_ts} must strictly exceed same-second room login_ts {login_ts} (T + 2 > T + 1)"
    );
    assert_eq!(wire_ts, t_now + 2);

    let _ = ack_all_writes(&mut engine, &fx_post, clk(t0 + 55, elapsed_secs));
    let _ = rx(
        &mut engine,
        g,
        sent_frame(0, [0xC4; 4], 500),
        clk(t0 + 60, elapsed_secs),
    );
    let _ = rx(
        &mut engine,
        g,
        send_confirmed_frame([0xC4; 4], 80),
        clk(t0 + 70, elapsed_secs),
    );
    let persisted = store.fetch_room_message(post_id).unwrap().unwrap();
    assert_eq!(
        persisted.status,
        RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent)
    );
    assert_eq!(persisted.ack_code, Some(u32::from_le_bytes([0xC4; 4])));
    assert_eq!(persisted.timestamp, t_now);
}

#[test]
fn all_neighbours_mid_pagination_timeout_errors_without_persisting_partial_snapshot() {
    let rep = typed_contact(0xD1, ContactType::Repeater, "BusyRep", 0xAA);
    let rep_pk = rep.public_key;
    let dir = tempfile::tempdir().unwrap();
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
    let mut engine = AppEngine::new(Arc::clone(&store));
    let (g, _) = drive_to_ready(
        &mut engine,
        ReadySpec::standard(pk(0x11), "Me", std::slice::from_ref(&rep)),
    );

    let fx_start = engine
        .step(
            EngineInput::FetchAllRemoteNeighbours {
                op_id: RemoteOpId(1301),
                public_key: PublicKey(rep_pk),
                order_by: 0,
                pubkey_prefix_length: 6,
                priority: MeshRequestPriority::Background,
                allow_flood_fallback: false,
            },
            clk(1_000, 10),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_start, clk(1_002, 10));
    let fx_p1_send = rx(&mut engine, g, ok_frame(), clk(1_004, 10));
    let _ = ack_all_writes(&mut engine, &fx_p1_send, clk(1_005, 10));
    let tag1 = [0x11, 0x22, 0x33, 0x44];
    let _ = rx(&mut engine, g, sent_frame(0, tag1, 500), clk(1_010, 10));

    let page_cap = mc1_app::max_neighbours_per_page(6);
    assert_eq!(page_cap, 11);
    let mut bin1 = vec![ResponseCode::BinaryResponse.as_byte(), 0];
    bin1.extend_from_slice(&tag1);
    bin1.extend_from_slice(&25i16.to_le_bytes());
    bin1.extend_from_slice(&(page_cap as i16).to_le_bytes());
    for i in 0..page_cap {
        bin1.extend_from_slice(&[0xA0 + i as u8, 1, 2, 3, 4, 5]);
        bin1.extend_from_slice(&(10i32 + i as i32).to_le_bytes());
        bin1.push(20);
    }
    let fx_p2 = rx(&mut engine, g, bin1, clk(1_020, 10));
    assert_eq!(
        send_frames(&fx_p2)[0].2[0],
        CommandCode::BinaryRequest.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_p2, clk(1_022, 10));
    let _ = rx(
        &mut engine,
        g,
        sent_frame(0, [0x55; 4], 500),
        clk(1_025, 10),
    );

    let dl1 = engine.next_deadline().unwrap().0 + 1;
    let fx_r2 = engine.step(EngineInput::Tick, clk(dl1, 15)).unwrap();
    let _ = ack_all_writes(&mut engine, &fx_r2, clk(dl1 + 1, 15));
    let _ = rx(
        &mut engine,
        g,
        sent_frame(0, [0x66; 4], 500),
        clk(dl1 + 2, 15),
    );
    let dl2 = engine.next_deadline().unwrap().0 + 1;
    let fx_to = engine.step(EngineInput::Tick, clk(dl2, 20)).unwrap();

    assert!(fx_to.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::RemoteAdminCompleted {
            op_id: RemoteOpId(1301),
            result: Err(OpError::Timeout),
            ..
        })
    )));
    assert!(
        store
            .fetch_latest_node_status_snapshot(&rep_pk)
            .unwrap()
            .is_none(),
        "mid-pagination AllNeighbours timeout must not persist truncated neighbour snapshot"
    );
}

#[test]
fn watchlist_contact_telemetry_uses_flood_fallback_on_direct_timeout() {
    let contact = typed_contact(0xD2, ContactType::Chat, "WatchedPeer", 0xBB);
    let contact_pk = contact.public_key;
    let dir = tempfile::tempdir().unwrap();
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
    let mut engine = AppEngine::new(Arc::clone(&store));
    let (g, _) = drive_to_ready(
        &mut engine,
        ReadySpec::standard(pk(0x11), "Me", std::slice::from_ref(&contact)),
    );
    let rid = engine.active().unwrap().radio_id().unwrap();
    let cid = contact_id_for(&store, rid, &contact_pk);
    store.update_watchlist_membership(cid, rid.0, true).unwrap();

    let mut fx_tel = engine
        .step(
            EngineInput::StartWatchlistRefresh {
                scope: mc1_app::WatchlistRefreshScope::All,
            },
            clk(1_000, 10),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_tel, clk(1_002, 10));
    if send_frames(&fx_tel)
        .first()
        .is_some_and(|(_, _, b)| b.first() == Some(&CommandCode::SetFloodScope.as_byte()))
    {
        fx_tel = rx(&mut engine, g, ok_frame(), clk(1_004, 10));
        let _ = ack_all_writes(&mut engine, &fx_tel, clk(1_005, 10));
    }
    assert_eq!(
        send_frames(&fx_tel)[0].2[0],
        CommandCode::SendTelemetryReq.as_byte()
    );
    let _ = rx(
        &mut engine,
        g,
        sent_frame(0, [0x71; 4], 500),
        clk(1_010, 10),
    );

    let dl1 = engine.next_deadline().unwrap().0 + 1;
    let fx_r2 = engine.step(EngineInput::Tick, clk(dl1, 15)).unwrap();
    assert_eq!(
        send_frames(&fx_r2)[0].2[0],
        CommandCode::SendTelemetryReq.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_r2, clk(dl1 + 1, 15));
    let _ = rx(
        &mut engine,
        g,
        sent_frame(0, [0x72; 4], 500),
        clk(dl1 + 2, 15),
    );

    let dl2 = engine.next_deadline().unwrap().0 + 1;
    let fx_lkp = engine.step(EngineInput::Tick, clk(dl2, 20)).unwrap();
    assert_eq!(
        send_frames(&fx_lkp)[0].2[0],
        CommandCode::GetContactByKey.as_byte(),
        "watchlist FetchingTelemetry timeout must trigger FallbackOnTimeout route repair"
    );
    let _ = ack_all_writes(&mut engine, &fx_lkp, clk(dl2 + 1, 20));
    let fx_rst = rx(&mut engine, g, contact_frame(&contact), clk(dl2 + 2, 20));
    assert_eq!(
        send_frames(&fx_rst)[0].2[0],
        CommandCode::ResetPath.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_rst, clk(dl2 + 3, 20));
    let fx_fl = rx(&mut engine, g, ok_frame(), clk(dl2 + 4, 20));
    assert_eq!(
        send_frames(&fx_fl)[0].2[0],
        CommandCode::SendTelemetryReq.as_byte()
    );
}

#[test]
fn repeater_and_sensor_cli_do_not_advance_room_wire_clock_while_room_cli_does() {
    let room = typed_contact(0xE1, ContactType::Room, "ClockRoom", 0xAA);
    let rep = typed_contact(0xE2, ContactType::Repeater, "ClockRep", 0xBB);
    let sensor = typed_contact(0xE3, ContactType::Sensor, "ClockSensor", 0xCC);
    let (room_pk, rep_pk, sensor_pk) = (room.public_key, rep.public_key, sensor.public_key);
    let room_p6: [u8; 6] = room_pk[..6].try_into().unwrap();
    let rep_p6: [u8; 6] = rep_pk[..6].try_into().unwrap();
    let sensor_p6: [u8; 6] = sensor_pk[..6].try_into().unwrap();

    let (_dir, store, mut engine, g, _) =
        open_ready_engine(14, "v1.19.0", pk(0xE0), "Me", &[room, rep, sensor]);
    let rid = engine.active().unwrap().radio_id().unwrap();
    let room_cid = contact_id_for(&store, rid, &room_pk);

    let room_sid = login_session(
        &mut engine,
        g,
        2001,
        EngineInput::JoinRoom {
            op_id: RemoteOpId(2001),
            contact_id: room_cid,
            password: LoginPasswordSource::Explicit(SecretString::new("admin")),
            password_persistence: LoginPasswordPersistence::PreserveStored,
            use_flood_override: false,
        },
        room_p6,
        1_000,
        5,
    );

    let post_id = uuid(0xE4);
    let fx_post = engine
        .step(
            EngineInput::SendRoomMessage {
                op_id: RemoteOpId(2002),
                room_membership_id: room_sid,
                message_id: post_id,
                text: "stable timestamp post".into(),
            },
            clk(10_000, 10),
        )
        .unwrap();
    let (_, wid_post, post_frame) = send_frames(&fx_post).into_iter().next().unwrap();
    let initial_wire_ts = u32::from_le_bytes(post_frame[3..7].try_into().unwrap());
    assert_eq!(initial_wire_ts, BASE_UNIX + 10);
    let _ = write_completed(
        &mut engine,
        g,
        wid_post,
        WriteOutcome::LinkRejectedBeforeSubmit,
        clk(10_005, 10),
    );
    let original_row = store.fetch_room_message(post_id).unwrap().unwrap();
    assert_eq!(original_row.timestamp, BASE_UNIX + 10);

    let create_admin_target = |target_pk: &[u8; 32], name: &str, role: u8| {
        let target = store
            .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
                radio_id: rid.0,
                public_key: target_pk.to_vec(),
                name: name.into(),
                role,
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        store
            .update_remote_admin_target_login(
                target.id,
                ROOM_PERMISSION_ADMIN,
                Some(i64::from(BASE_UNIX + 5) * 1_000),
            )
            .unwrap();
        target.id
    };
    let rep_target = create_admin_target(&rep_pk, "ClockRep", REMOTE_NODE_ROLE_REPEATER);
    let sensor_target = create_admin_target(&sensor_pk, "ClockSensor", REMOTE_NODE_ROLE_SENSOR);
    let room_admin_target =
        create_admin_target(&room_pk, "ClockRoom", REMOTE_NODE_ROLE_ROOM_SERVER);

    let run_cli = |e: &mut AppEngine,
                   op_id: u64,
                   target_id: [u8; 16],
                   peer_p6: [u8; 6],
                   t: u64,
                   u: u32,
                   reply: &str| {
        let fx = e
            .step(
                EngineInput::SendRemoteCliCommand {
                    op_id: RemoteOpId(op_id),
                    target_id,
                    command: SecretString::new("get name"),
                    timeout_ms: Some(2_000),
                    accepts_any_response: false,
                },
                clk(t, u),
            )
            .unwrap();
        let cli_frame = send_frames(&fx).into_iter().next().unwrap().2;
        let cli_prefix = std::str::from_utf8(&cli_frame[13..16]).unwrap().to_owned();
        let _ = ack_all_writes(e, &fx, clk(t + 5, u));
        let _ = rx(e, g, sent_frame(0, [0; 4], 500), clk(t + 10, u));
        let fx_done = rx(
            e,
            g,
            contact_msg_frame_typed(
                peer_p6,
                TextType::CliData,
                BASE_UNIX + u,
                &format!("{cli_prefix}> {reply}"),
            ),
            clk(t + 20, u),
        );
        assert!(fx_done.iter().any(|ev| matches!(
            ev,
            EngineEffect::Op(OpCompletion::RemoteCliCompleted {
                op_id: id,
                result: Ok(_),
                ..
            }) if *id == RemoteOpId(op_id)
        )));
    };

    run_cli(
        &mut engine,
        2003,
        rep_target,
        rep_p6,
        40_000,
        40,
        "ClockRep",
    );
    run_cli(
        &mut engine,
        2004,
        sensor_target,
        sensor_p6,
        41_000,
        41,
        "ClockSensor",
    );

    let fx_retry_1 = engine
        .step(
            EngineInput::RetryRoomMessage {
                op_id: RemoteOpId(2005),
                message_id: post_id,
            },
            clk(45_000, 45),
        )
        .unwrap();
    let (_, wid_retry_1, frame_retry_1) = send_frames(&fx_retry_1).into_iter().next().unwrap();
    let retry_1_ts = u32::from_le_bytes(frame_retry_1[3..7].try_into().unwrap());
    assert_eq!(retry_1_ts, initial_wire_ts);
    assert!(frame_retry_1[2] > 0);
    let _ = write_completed(
        &mut engine,
        g,
        wid_retry_1,
        WriteOutcome::LinkRejectedBeforeSubmit,
        clk(45_005, 45),
    );

    run_cli(
        &mut engine,
        2006,
        room_admin_target,
        room_p6,
        50_000,
        50,
        "ClockRoom",
    );

    let fx_retry_2 = engine
        .step(
            EngineInput::RetryRoomMessage {
                op_id: RemoteOpId(2007),
                message_id: post_id,
            },
            clk(50_100, 50),
        )
        .unwrap();
    let (_, wid_retry_2, frame_retry_2) = send_frames(&fx_retry_2).into_iter().next().unwrap();
    let retry_2_ts = u32::from_le_bytes(frame_retry_2[3..7].try_into().unwrap());
    assert!(retry_2_ts > BASE_UNIX + 50);
    assert_eq!(frame_retry_2[2], 0);
    let _ = write_completed(
        &mut engine,
        g,
        wid_retry_2,
        WriteOutcome::Acked,
        clk(50_105, 50),
    );
    let _ = rx(
        &mut engine,
        g,
        sent_frame(0, [0xE5; 4], 500),
        clk(50_110, 50),
    );
    let _ = rx(
        &mut engine,
        g,
        send_confirmed_frame([0xE5; 4], 55),
        clk(50_120, 50),
    );

    let final_row = store.fetch_room_message(post_id).unwrap().unwrap();
    assert_eq!(
        final_row.status,
        RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent)
    );
    assert_eq!(final_row.ack_code, Some(u32::from_le_bytes([0xE5; 4])));
    assert_eq!(final_row.timestamp, original_row.timestamp);
    assert_eq!(final_row.created_at_ms, original_row.created_at_ms);
    assert_eq!(final_row.deduplication_key, original_row.deduplication_key);
}
