use crate::common;
use crate::common::{
    BASE_UNIX, ReadySpec, ack_all_writes, channel_info_frame, chat_contact, clk, connect_bt,
    contact_id_for, contacts_end_frame, contacts_start_frame, device_info_frame, disabled_frame,
    drive_to_ready, enqueue_dm, has_remove_pairing, no_more_messages_frame, ok_frame,
    open_ready_engine, pk, rx, self_info_frame, send_frames, sent_frame, uuid,
};
use mc1_app::{
    AppEngine, BinaryQueryRequest, EngineEffect, EngineInput, LoginPasswordPersistence,
    LoginPasswordSource, MeshRequestPriority, OpCompletion, OpError, PushEvent,
    RADIO_ERASE_REBOOT_GRACE_MS, RemoteOpId, SecretString, SettingsCommand, SyncPhaseStatus,
    is_channel_configured,
};
use mc1_codecs::PublicKey;
use mc1_store::backup::dto::{BroadcastDeliveryStatus, DmDeliveryStatus, MessageStatus};
use mc1_store::db::StoragePaths;
use mc1_store::db::pool::SqliteStore;
use mc1_store::store::rooms::REMOTE_NODE_ROLE_REPEATER;
use meshcore::{ChannelInfo, CommandCode, ContactType, ErrorCode, ResponseCode, Secret};
use std::sync::Arc;

#[test]
fn sync_clock_is_forward_only_and_skips_get_message_when_erase_pending() {
    let dir = tempfile::tempdir().unwrap();
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
    let mut engine = AppEngine::new(Arc::clone(&store));

    let fx0 = connect_bt(&mut engine, "Me", clk(0, 0));
    let g = send_frames(&fx0)[0].0;
    let _ = rx(
        &mut engine,
        g,
        device_info_frame(14, 100, 1, "v1.19.0"),
        clk(5, 0),
    );
    let fx_s = rx(&mut engine, g, self_info_frame(pk(0x11), "Me"), clk(10, 0));
    assert_eq!(
        send_frames(&fx_s)[0].2,
        vec![CommandCode::SetFloodScope.as_byte(), 0]
    );
    let fx_fs = rx(&mut engine, g, ok_frame(), clk(12, 0));
    let cmds = send_frames(&fx_fs);
    assert_eq!(cmds[0].2[0], CommandCode::GetTime.as_byte());
    let rid = engine.active().unwrap().radio_id().unwrap();

    let after_time = send_frames(&rx(
        &mut engine,
        g,
        common::current_time_frame(BASE_UNIX + 60),
        clk(16, 0),
    ));
    assert!(
        !after_time
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::SetTime.as_byte()))
    );
    assert_eq!(after_time[0].2[0], CommandCode::GetAutoAddConfig.as_byte());
    let fx_aa = rx(
        &mut engine,
        g,
        vec![ResponseCode::AutoAddConfig.as_byte(), 0, 0],
        clk(18, 0),
    );
    assert_eq!(
        send_frames(&fx_aa)[0].2[0],
        CommandCode::ExportPrivateKey.as_byte()
    );
    let fx_ek = rx(&mut engine, g, disabled_frame(), clk(19, 0));
    assert_eq!(
        send_frames(&fx_ek)[0].2[0],
        CommandCode::GetContacts.as_byte()
    );
    let _ = rx(&mut engine, g, contacts_start_frame(0), clk(20, 0));
    let fx_ce = rx(&mut engine, g, contacts_end_frame(Some(0)), clk(21, 0));
    assert_eq!(
        send_frames(&fx_ce)[0].2[0],
        CommandCode::GetChannel.as_byte()
    );
    let fx_ch = rx(
        &mut engine,
        g,
        channel_info_frame(0, "", [0; 16]),
        clk(22, 0),
    );
    assert_eq!(
        send_frames(&fx_ch)[0].2[0],
        CommandCode::GetMessage.as_byte()
    );
    let _ = rx(&mut engine, g, no_more_messages_frame(), clk(23, 0));

    let mw = vec![ResponseCode::MessagesWaiting.as_byte()];
    let fx_mw_before = rx(&mut engine, g, mw.clone(), clk(24, 0));
    assert!(
        send_frames(&fx_mw_before)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::GetMessage.as_byte()))
    );
    let _ = rx(&mut engine, g, no_more_messages_frame(), clk(25, 0));

    let fx_erase = engine
        .step(
            EngineInput::BeginRadioErase {
                radio_id: rid,
                is_factory_reset: false,
            },
            clk(26, 0),
        )
        .unwrap();
    assert!(store.is_radio_erase_pending(rid.0).unwrap());
    assert!(has_remove_pairing(&fx_erase, Some(rid)));

    let fx_mw_after = rx(&mut engine, g, mw, clk(27, 0));
    assert!(
        !send_frames(&fx_mw_after)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::GetMessage.as_byte()))
    );
}

#[test]
fn non_channel_rf_sends_reset_flood_scope_and_cancelled_then_send_skips_second_frame() {
    let mut peer = chat_contact(0x61, "Bob", 1, vec![0xAA]);
    peer.contact_type = ContactType::Repeater;
    let (_dir, store, mut engine, g, rid) =
        open_ready_engine(14, "v1.19.0", pk(0x11), "Me", std::slice::from_ref(&peer));
    let ch = store.fetch_channel_by_index(rid.0, 0).unwrap().unwrap();
    store
        .set_channel_flood_scope(ch.id, mc1_store::FloodScope::Named("us-west".into()))
        .unwrap();

    let fx_ch = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: [0xC1; 16],
                channel_id: ch.id,
                text: "scoped hello".into(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clk(1_000, 1),
        )
        .unwrap();
    let ch_frames = send_frames(&fx_ch);
    assert_eq!(ch_frames[0].2[0], CommandCode::SetFloodScope.as_byte());
    assert!(ch_frames[0].2.len() > 2);
    let _ = ack_all_writes(&mut engine, &fx_ch, clk(1_001, 1));
    let fx_ch2 = rx(&mut engine, g, ok_frame(), clk(1_005, 1));
    assert_eq!(
        send_frames(&fx_ch2)[0].2[0],
        CommandCode::SendChannelMessage.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_ch2, clk(1_006, 1));
    let _ = rx(&mut engine, g, ok_frame(), clk(1_010, 1));

    let fx_st = engine
        .step(
            EngineInput::BinaryQuery {
                op_id: RemoteOpId(501),
                public_key: PublicKey(peer.public_key),
                request: BinaryQueryRequest::Status {
                    contact_type: Some(ContactType::Repeater),
                    priority: MeshRequestPriority::Interactive,
                },
                allow_flood_fallback: false,
            },
            clk(1_020, 1),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_st)[0].2,
        vec![CommandCode::SetFloodScope.as_byte(), 0]
    );
    let _ = ack_all_writes(&mut engine, &fx_st, clk(1_021, 1));

    let fx_cancel = engine
        .step(
            EngineInput::CancelEngineOp {
                op_id: RemoteOpId(501),
            },
            clk(1_025, 1),
        )
        .unwrap();
    assert!(fx_cancel.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::RemoteAdminCompleted {
            op_id: RemoteOpId(501),
            result: Err(OpError::Cancelled),
            ..
        })
    )));
    let fx_after_ok = rx(&mut engine, g, ok_frame(), clk(1_030, 1));
    assert!(send_frames(&fx_after_ok).is_empty());
}

#[test]
fn invalid_default_flood_scope_rejected_and_im4_force_group_text_works_below_fw11() {
    let (_dir, store, mut engine, _g, rid) = open_ready_engine(10, "v1.10.0", pk(0x11), "Me", &[]);
    let pub_ch_id = store.fetch_channel_by_index(rid.0, 0).unwrap().unwrap().id;

    let fx_bad_scope = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(701),
                command: SettingsCommand::SetDefaultFloodScope {
                    name: Some("   ".into()),
                },
            },
            clk(3_000, 3),
        )
        .unwrap();
    assert!(send_frames(&fx_bad_scope).is_empty());
    assert!(fx_bad_scope.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(701),
            result: Err(OpError::InvalidInput),
        })
    )));

    let valid_im4 = format!("im4:{}", mc1_codecs::media::encode_base91(&[0u8; 4]));
    let fx_im4 = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: [0xD1; 16],
                channel_id: pub_ch_id,
                text: valid_im4,
                text_type: 0,
                is_resend: false,
                force_group_text: true,
            },
            clk(3_010, 3),
        )
        .unwrap();
    let im4_frames = send_frames(&fx_im4);
    assert_eq!(im4_frames.len(), 1);
    assert_eq!(
        im4_frames[0].2[0],
        CommandCode::SendChannelMessage.as_byte()
    );
}

#[test]
fn disconnect_clears_active_connection_and_preserves_device_in_store() {
    let (_dir, store, mut engine, _g, rid) =
        open_ready_engine(11, "v1.11.0", pk(0x41), "ActiveRadio", &[]);
    assert_eq!(engine.active().unwrap().radio_id(), Some(rid));
    let stored_before = store.fetch_device_by_radio_id(rid.0).unwrap().unwrap();
    assert_eq!(stored_before.radio_id, rid.0);
    assert_eq!(
        stored_before.pairing_state,
        mc1_store::backup::dto::PairingState::Paired
    );

    let _ = engine
        .step(
            EngineInput::DisconnectRequested {
                fail_pending_acks: false,
            },
            clk(3_100, 4),
        )
        .unwrap();
    assert!(engine.active().is_none());
    let stored_after = store.fetch_device_by_radio_id(rid.0).unwrap().unwrap();
    assert_eq!(stored_after.radio_id, rid.0);
    assert_eq!(
        stored_after.pairing_state,
        mc1_store::backup::dto::PairingState::Paired
    );
}

#[test]
fn handshake_survives_flood_scope_disabled_reconciles_channels_and_allows_tx() {
    assert!(!is_channel_configured(&ChannelInfo {
        index: 1,
        name: String::new(),
        secret: Secret::new([0xFF; 16]),
    }));
    assert!(is_channel_configured(&ChannelInfo {
        index: 0,
        name: "Public".into(),
        secret: Secret::new([0; 16]),
    }));

    let peer = chat_contact(0x22, "Alice", 0, vec![]);
    let (_dir, store, mut engine, g1, rid) = open_ready_engine(14, "v1.19.0", pk(0x21), "Me", &[]);
    assert_eq!(store.fetch_channels(rid.0).unwrap().len(), 1);

    let _ = engine
        .step(
            EngineInput::TransportDisconnected {
                generation: g1,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clk(60_000, 60),
        )
        .unwrap();

    let (g2, fx_done) = drive_to_ready(
        &mut engine,
        ReadySpec {
            contacts: std::slice::from_ref(&peer),
            channels: &[(0, "Public", [0x11; 16]), (1, "OutOfBand", [0x22; 16])],
            flood_scope_disabled: true,
            t0_ms: 61_000,
            unix_delta: 61,
            ..ReadySpec::standard(pk(0x21), "Me", &[])
        },
    );
    assert!(fx_done.iter().any(|e| matches!(
        e,
        EngineEffect::Push(PushEvent::SyncCompleted { result, .. })
            if result.channels == SyncPhaseStatus::Clean
    )));
    assert_eq!(store.fetch_channels(rid.0).unwrap().len(), 2);

    let dm_id = uuid(0x31);
    let peer_id = contact_id_for(&store, rid, &pk(0x22));
    let fx_dm = enqueue_dm(&mut engine, dm_id, peer_id, "hi-dm", clk(62_000, 62)).unwrap();
    assert_eq!(
        send_frames(&fx_dm)[0].2[0],
        CommandCode::SendMessage.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_dm, clk(62_001, 62));
    let _ = rx(
        &mut engine,
        g2,
        sent_frame(0, [1, 2, 3, 4], 500),
        clk(62_005, 62),
    );
    assert_eq!(
        store.fetch_message(dm_id).unwrap().unwrap().status,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Sent)
    );

    let ch_id = uuid(0x32);
    let pub_ch_id = store.fetch_channel_by_index(rid.0, 0).unwrap().unwrap().id;
    let fx_ch = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: ch_id,
                channel_id: pub_ch_id,
                text: "hi-ch".into(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clk(62_100, 62),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_ch)[0].2[0],
        CommandCode::SendChannelMessage.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_ch, clk(62_101, 62));
    let _ = rx(&mut engine, g2, ok_frame(), clk(62_105, 62));
    assert_eq!(
        store.fetch_message(ch_id).unwrap().unwrap().status,
        MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent)
    );
}

#[test]
fn handshake_flood_scope_reset_runs_on_fw8_skips_below_fw8_and_tolerates_error_or_timeout() {
    let dir = tempfile::tempdir().unwrap();
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
    let mut engine = AppEngine::new(Arc::clone(&store));

    let fx0 = connect_bt(&mut engine, "Fw7", clk(0, 0));
    let g7 = send_frames(&fx0)[0].0;
    let _ = rx(
        &mut engine,
        g7,
        device_info_frame(7, 100, 1, "v1.7.0"),
        clk(5, 0),
    );
    let fx_si7 = rx(
        &mut engine,
        g7,
        self_info_frame(pk(0x71), "Fw7"),
        clk(10, 0),
    );
    assert_eq!(send_frames(&fx_si7)[0].2[0], CommandCode::GetTime.as_byte());
    assert!(engine.active().unwrap().radio_id().is_some());
    let _ = engine
        .step(
            EngineInput::TransportDisconnected {
                generation: g7,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clk(20, 0),
        )
        .unwrap();

    for (idx, mode) in ["ok", "device_error", "timeout"].into_iter().enumerate() {
        let (t, u) = (1_000 + (idx as u64) * 20_000, 10 + (idx as u32) * 20);
        let g = send_frames(&connect_bt(&mut engine, "Fw8", clk(t, u)))[0].0;
        let _ = rx(
            &mut engine,
            g,
            device_info_frame(8, 100, 1, "v1.8.0"),
            clk(t + 5, u),
        );
        let fx_si = rx(
            &mut engine,
            g,
            self_info_frame(pk(0x80 + idx as u8), "Fw8"),
            clk(t + 10, u),
        );
        assert_eq!(
            send_frames(&fx_si)[0].2,
            vec![CommandCode::SetFloodScope.as_byte(), 0]
        );
        assert!(engine.active().unwrap().radio_id().is_none());
        let fx_reg = match mode {
            "ok" => rx(&mut engine, g, ok_frame(), clk(t + 15, u)),
            "device_error" => rx(
                &mut engine,
                g,
                common::err_frame(meshcore::ErrorCode::IllegalArgument),
                clk(t + 15, u),
            ),
            _ => engine
                .step(
                    EngineInput::Tick,
                    clk(engine.next_deadline().unwrap().0 + 1, u + 10),
                )
                .unwrap(),
        };
        assert_eq!(send_frames(&fx_reg)[0].2[0], CommandCode::GetTime.as_byte());
        assert!(engine.active().unwrap().radio_id().is_some());
        let _ = engine
            .step(
                EngineInput::TransportDisconnected {
                    generation: g,
                    reason: mc1_app::LinkDropReason::ConnectionLost,
                },
                clk(t + 15_000, u + 15),
            )
            .unwrap();
    }
}

#[test]
fn radio_cli_reboot_shutdown_and_prefixed_reboot_complete_without_8s_timeout() {
    let (_dir, _store, mut engine, _g, _rid) =
        open_ready_engine(14, "v1.19.0", pk(0x51), "CliRadio", &[]);
    let mut t = 1_000u64;
    for (idx, (input, expected_wire)) in [
        ("reboot", b"\x42reboot".as_slice()),
        ("  shutdown", b"\x42shutdown".as_slice()),
        ("01|reboot", b"\x4201|reboot".as_slice()),
    ]
    .into_iter()
    .enumerate()
    {
        let op_id = RemoteOpId(800 + idx as u64);
        let fx = engine
            .step(
                EngineInput::Settings {
                    op_id,
                    command: SettingsCommand::RunRadioCli {
                        command: SecretString::new(input),
                    },
                },
                clk(t, 1),
            )
            .unwrap();
        let frames = send_frames(&fx);
        assert_eq!(frames.len(), 1);
        assert_eq!(frames[0].2, expected_wire, "wire frame for {input}");
        let _ = ack_all_writes(&mut engine, &fx, clk(t + 5, 1));

        let dl = engine.next_deadline().expect("reboot grace deadline");
        assert_eq!(
            dl.0,
            t + 5 + RADIO_ERASE_REBOOT_GRACE_MS,
            "{input} must use reboot grace window rather than 8s CLI timeout"
        );
        let fx_done = engine.step(EngineInput::Tick, clk(dl.0, 2)).unwrap();
        assert!(fx_done.iter().any(|e| matches!(
            e,
            EngineEffect::Op(OpCompletion::SettingsOpCompleted {
                op_id: id,
                result: Ok(mc1_app::SettingsOutput::CliReply(reply)),
            }) if *id == op_id && reply.is_empty()
        )));
        t = dl.0 + 1_000;
    }

    for (idx, (cmd, expected_wire, expect_ok)) in [
        ("01|reboot", b"\x4201|reboot".as_slice(), true),
        ("01|ver", b"\x4201|ver".as_slice(), false),
    ]
    .into_iter()
    .enumerate()
    {
        let (_d, _s, mut eng, g, _r) =
            open_ready_engine(14, "v1.19.0", pk(0x52 + idx as u8), "CliDrop", &[]);
        let op_id = RemoteOpId(810 + idx as u64);
        let fx = eng
            .step(
                EngineInput::Settings {
                    op_id,
                    command: SettingsCommand::RunRadioCli {
                        command: SecretString::new(cmd),
                    },
                },
                clk(1_000, 1),
            )
            .unwrap();
        let frames = send_frames(&fx);
        assert_eq!(frames.len(), 1);
        assert_eq!(frames[0].2, expected_wire);
        let _ = ack_all_writes(&mut eng, &fx, clk(1_005, 1));
        let fx_drop = eng
            .step(
                EngineInput::TransportDisconnected {
                    generation: g,
                    reason: mc1_app::LinkDropReason::ConnectionLost,
                },
                clk(1_050, 1),
            )
            .unwrap();
        assert!(fx_drop.iter().any(|e| match e {
            EngineEffect::Op(OpCompletion::SettingsOpCompleted { op_id: id, result })
                if *id == op_id =>
                if expect_ok {
                    matches!(result, Ok(mc1_app::SettingsOutput::CliReply(r)) if r.is_empty())
                } else {
                    matches!(result, Err(OpError::NotConnected))
                },
            _ => false,
        }));
    }
}

#[test]
fn unsupported_set_flood_scope_rejects_region_channel_send_and_device_lock_drops_then_send_secret()
{
    let peer = chat_contact(0x63, "Rep", 1, vec![0xAA]);
    let (_dir, store, mut engine, g, rid) =
        open_ready_engine(14, "v1.19.0", pk(0x62), "Me", std::slice::from_ref(&peer));
    let ch = store.fetch_channel_by_index(rid.0, 0).unwrap().unwrap();
    store
        .set_channel_flood_scope(ch.id, mc1_store::FloodScope::Named("us-east".into()))
        .unwrap();

    let msg_id = uuid(0xE1);
    let fx_ch = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: msg_id,
                channel_id: ch.id,
                text: "must-stay-regional".into(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clk(1_000, 1),
        )
        .unwrap();
    let scope_frames = send_frames(&fx_ch);
    assert_eq!(
        scope_frames[0].2[0],
        CommandCode::SetFloodScope.as_byte(),
        "witness: SetFloodScope was transmitted for Region-scoped channel"
    );
    let _ = ack_all_writes(&mut engine, &fx_ch, clk(1_005, 1));

    let fx_err = rx(
        &mut engine,
        g,
        common::err_frame(ErrorCode::UnsupportedCommand),
        clk(1_010, 1),
    );
    assert!(
        !send_frames(&fx_err)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::SendChannelMessage.as_byte())),
        "UnsupportedCommand on SetFloodScope must fail closed without transmitting unscoped"
    );

    let msg_ok = uuid(0xE2);
    let fx_ch2 = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: msg_ok,
                channel_id: ch.id,
                text: "prime-region".into(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clk(2_000, 2),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_ch2, clk(2_002, 2));
    let fx_send = rx(&mut engine, g, ok_frame(), clk(2_005, 2));
    assert_eq!(
        send_frames(&fx_send)[0].2[0],
        CommandCode::SendChannelMessage.as_byte()
    );
    let _ = rx(&mut engine, g, ok_frame(), clk(2_010, 2));

    let fx_login = engine
        .step(
            EngineInput::LoginRemoteNode {
                op_id: RemoteOpId(850),
                public_key: PublicKey(peer.public_key),
                role: REMOTE_NODE_ROLE_REPEATER,
                name: "Rep".into(),
                password: LoginPasswordSource::Explicit(SecretString::new("lock-secret-pw")),
                password_persistence: LoginPasswordPersistence::PreserveStored,
                require_admin: true,
                priority: MeshRequestPriority::Interactive,
                use_flood_override: false,
            },
            clk(3_000, 3),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_login)[0].2,
        vec![CommandCode::SetFloodScope.as_byte(), 0],
        "witness: SendLogin waits behind SetFloodScope reset in Expect::ThenSend"
    );
    let _ = ack_all_writes(&mut engine, &fx_login, clk(3_002, 3));

    let fx_lock = engine
        .step(
            EngineInput::ProtectedDataWillBecomeUnavailable,
            clk(3_005, 3),
        )
        .unwrap();
    assert!(fx_lock.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::RemoteLoginCompleted {
            op_id: RemoteOpId(850),
            result: Err(OpError::DeviceLocked),
            ..
        })
    )));
    let fx_after_ok = rx(&mut engine, g, ok_frame(), clk(3_010, 3));
    assert!(
        send_frames(&fx_after_ok).is_empty(),
        "detached ThenSend after device lock must never emit secret SendLogin frame"
    );
}

#[test]
fn set_default_flood_scope_wildcard_normalizes_to_unscoped() {
    let (_dir, store, mut engine, g, rid) =
        open_ready_engine(11, "v1.11.0", pk(0x51), "ScopeNode", &[]);

    let fx_set = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(910),
                command: SettingsCommand::SetDefaultFloodScope {
                    name: Some("#north".into()),
                },
            },
            clk(2_000, 2),
        )
        .unwrap();
    let set_frames = send_frames(&fx_set);
    assert_eq!(set_frames.len(), 1);
    assert_eq!(
        set_frames[0].2[0],
        CommandCode::SetDefaultFloodScope.as_byte()
    );
    assert_eq!(set_frames[0].2.len(), 1 + 31 + 16);
    let _ = ack_all_writes(&mut engine, &fx_set, clk(2_005, 2));
    let _ = rx(&mut engine, g, ok_frame(), clk(2_010, 2));
    assert_eq!(
        store
            .fetch_device_by_radio_id(rid.0)
            .unwrap()
            .unwrap()
            .default_flood_scope_name
            .as_deref(),
        Some("#north")
    );

    let (expected_unscoped_wire, _) =
        meshcore::encode_command(&meshcore::Command::SetDefaultFloodScope {
            name: String::new(),
            scope_key: None,
        })
        .unwrap();

    for (idx, wildcard) in ["*", " * "].into_iter().enumerate() {
        let base_t = 3_000 + (idx as u64) * 100;
        let op_id = RemoteOpId(911 + idx as u64);
        let fx_clear = engine
            .step(
                EngineInput::Settings {
                    op_id,
                    command: SettingsCommand::SetDefaultFloodScope {
                        name: Some(wildcard.into()),
                    },
                },
                clk(base_t, 3 + idx as u32),
            )
            .unwrap();
        let clear_frames = send_frames(&fx_clear);
        assert_eq!(clear_frames.len(), 1);
        assert_eq!(clear_frames[0].2, expected_unscoped_wire);
        let _ = ack_all_writes(&mut engine, &fx_clear, clk(base_t + 5, 3 + idx as u32));
        let fx_done = rx(&mut engine, g, ok_frame(), clk(base_t + 10, 3 + idx as u32));
        assert!(fx_done.iter().any(|e| matches!(
            e,
            EngineEffect::Op(OpCompletion::SettingsOpCompleted {
                op_id: done_id,
                result: Ok(mc1_app::SettingsOutput::DefaultFloodScope(None)),
            }) if *done_id == op_id
        )));
        assert_eq!(
            store
                .fetch_device_by_radio_id(rid.0)
                .unwrap()
                .unwrap()
                .default_flood_scope_name,
            None
        );
    }
}

#[test]
fn handshake_flood_scope_gating_ble_update_and_startup_hydration_ordering() {
    use crate::common::raw::{
        ack_writes, clock, complete_handshake, device_info_frame as raw_device_info_frame,
        err_frame, is_remote_session_connected, open_engine, rx as raw_rx,
        seed_connected_remote_session, seed_device, seed_pubkey, seed_uuid, seed_vcontact,
        self_info_frame as raw_self_info_frame, tick,
    };
    use mc1_app::EngineConnectionState;
    use mc1_codecs::RadioId;
    use mc1_store::backup::dto::{BluetoothAddress, RadioEndpoint, WifiEndpoint};

    fn has_ble(dev: &mc1_store::backup::dto::DeviceDto, periph: [u8; 16]) -> bool {
        dev.bluetooth_address() == Some(BluetoothAddress::CoreBluetoothUuid(periph))
    }

    let (_d, store, mut e) = open_engine();
    let (p1, p2, p3, pk) = (
        seed_uuid(101),
        seed_uuid(102),
        seed_uuid(103),
        seed_pubkey(0x11),
    );
    let ble = |n: &str, u| {
        Some(RadioEndpoint::Bluetooth {
            address: BluetoothAddress::CoreBluetoothUuid(u),
            display_name: Some(n.into()),
        })
    };
    let (g1, eff1, op1) =
        complete_handshake(&mut e, pk, "Radio-1", 11, ble("Radio-1", p1), clock(0, 0));
    assert!(op1.contains(&0x01) && op1.contains(&0x16) && op1.contains(&0x36));
    assert!(eff1.iter().any(|x| matches!(
        x,
        EngineEffect::Push(mc1_app::PushEvent::ConnectionStateChanged(
            EngineConnectionState::Syncing {
                generation,
                public_key,
                endpoint,
                capabilities,
                ..
            }
        )) if *generation == g1
            && public_key.0 == pk
            && *endpoint == ble("Radio-1", p1)
            && capabilities.firmware_version == 11
            && capabilities.max_contacts == 100
            && capabilities.max_channels == 8
    )));
    assert!(eff1.iter().any(|x| matches!(
        x,
        EngineEffect::Push(mc1_app::PushEvent::ConnectionStateChanged(
            EngineConnectionState::Ready {
                generation,
                public_key,
                endpoint,
                capabilities,
                ..
            }
        )) if *generation == g1
            && public_key.0 == pk
            && *endpoint == ble("Radio-1", p1)
            && capabilities.firmware_version == 11
            && capabilities.max_contacts == 100
            && capabilities.max_channels == 8
    )));
    let a1 = e.active().unwrap();
    let rid = a1.radio_id().unwrap();
    let st = store.fetch_device_by_radio_id(rid.0).unwrap().unwrap();
    assert!(has_ble(&st, p1) && st.radio_id == rid.0);

    let disc = e
        .step(
            EngineInput::TransportDisconnected {
                generation: g1,
                reason: mc1_app::LinkDropReason::BondLost,
            },
            clock(500, 1),
        )
        .unwrap();
    assert!(disc.contains(&EngineEffect::Push(
        mc1_app::PushEvent::ConnectionStateChanged(EngineConnectionState::Disconnected {
            generation: Some(g1),
            reason: Some(mc1_app::LinkDropReason::BondLost),
        })
    )));

    let (_, _, op2) = complete_handshake(
        &mut e,
        pk,
        "Radio-1",
        7,
        ble("Radio-1", p2),
        clock(1_000, 10),
    );
    assert!(!op2.contains(&0x36));
    let a2 = e.active().unwrap();
    assert_eq!(a2.radio_id(), Some(rid));
    assert!(has_ble(
        &store.fetch_device_by_radio_id(rid.0).unwrap().unwrap(),
        p2
    ));

    let wifi = Some(RadioEndpoint::Wifi(WifiEndpoint {
        display_name: Some("WiFi".into()),
        host: "10.0.0.5".into(),
        port: 5000,
    }));
    let _ = complete_handshake(&mut e, pk, "Radio-1", 7, wifi, clock(1_500, 11));
    let after_wifi = store.fetch_device_by_radio_id(rid.0).unwrap().unwrap();
    assert!(
        store.fetch_devices().unwrap().len() == 1
            && has_ble(&after_wifi, p2)
            && after_wifi.endpoints.iter().any(
                |ep| matches!(ep, RadioEndpoint::Wifi(w) if w.host == "10.0.0.5" && w.port == 5000)
            )
    );

    let mut fresh = mc1_app::AppEngine::new(Arc::clone(&store));
    let sid = seed_uuid(300);
    seed_connected_remote_session(&store, &mut fresh, sid, rid, seed_pubkey(0x88));
    let vk_src = seed_vcontact(&store, rid, pk);
    let _ = complete_handshake(&mut fresh, pk, "Radio-1", 7, None, clock(1_600, 11));
    assert!(
        is_remote_session_connected(&fresh, sid)
            && store
                .fetch_contact_without_avatar_by_public_key(rid.0, &vk_src)
                .unwrap()
                .is_some()
    );

    let (rot_pk, g_rid, g_sid) = (seed_pubkey(0x99), RadioId(seed_uuid(302)), seed_uuid(303));
    store
        .save_device(&seed_device(g_rid.0, rot_pk, "Ghost-Rotated"))
        .unwrap();
    seed_connected_remote_session(&store, &mut fresh, g_sid, g_rid, seed_pubkey(0x89));
    let vk_ghost = seed_vcontact(&store, g_rid, pk);
    let _ = complete_handshake(
        &mut fresh,
        rot_pk,
        "Radio-1-Rotated",
        7,
        ble("Radio-1-Rotated", p2),
        clock(1_700, 11),
    );
    assert!(
        !is_remote_session_connected(&fresh, sid) && !is_remote_session_connected(&fresh, g_sid)
    );
    assert!(
        store
            .fetch_contact_without_avatar_by_public_key(rid.0, &vk_src)
            .unwrap()
            .is_some()
            && store
                .fetch_contact_without_avatar_by_public_key(g_rid.0, &vk_ghost)
                .unwrap()
                .is_none()
    );

    let _ = complete_handshake(
        &mut e,
        pk,
        "Radio-1",
        7,
        ble("Radio-1", p2),
        clock(1_800, 11),
    );
    assert_eq!(e.active().unwrap().radio_id(), Some(rid));
    let _ = e
        .step(
            EngineInput::DisconnectRequested {
                fail_pending_acks: true,
            },
            clock(2_000, 12),
        )
        .unwrap();
    assert!(e.active().is_none());

    let eff_t = e
        .step(
            EngineInput::TransportConnected {
                endpoint: None,
                utc_offset_secs: None,
            },
            clock(5_000, 20),
        )
        .unwrap();
    let t_gen = e.active().unwrap().generation();
    let _ = ack_writes(&mut e, &eff_t, clock(5_000, 20));
    let dl = e.next_deadline().expect("start deadline");
    assert!(tick(&mut e, clock(dl.0 - 1, 20)).is_empty() && e.active().is_some());
    assert!(
        tick(&mut e, clock(dl.0, 28)).contains(&EngineEffect::Push(
            mc1_app::PushEvent::ConnectionStateChanged(EngineConnectionState::Disconnected {
                generation: Some(t_gen),
                reason: None,
            })
        )) && e.active().is_none()
    );

    let eff_fs = e
        .step(
            EngineInput::TransportConnected {
                endpoint: None,
                utc_offset_secs: None,
            },
            clock(20_000, 30),
        )
        .unwrap();
    let fg = e.active().unwrap().generation();
    let _ = ack_writes(&mut e, &eff_fs, clock(20_000, 30));
    let e_di = raw_rx(
        &mut e,
        fg,
        raw_device_info_frame(11, 100, 8),
        clock(20_010, 30),
    );
    let _ = ack_writes(&mut e, &e_di, clock(20_010, 30));
    let e_si = raw_rx(
        &mut e,
        fg,
        raw_self_info_frame(pk, "Radio-1"),
        clock(20_020, 30),
    );
    assert!(e_si.iter().any(
        |x| matches!(x, EngineEffect::Transport(mc1_app::TransportDirective::SendFrame { bytes, .. }) if bytes.first() == Some(&0x36))
    ));
    let _ = ack_writes(&mut e, &e_si, clock(20_020, 30));
    let e_err = raw_rx(&mut e, fg, err_frame(0x04), clock(20_030, 30));
    assert!(
        !e_err.iter().any(|x| matches!(
            x,
            EngineEffect::Push(mc1_app::PushEvent::ConnectionStateChanged(
                EngineConnectionState::Disconnected { .. }
            ))
        )) && e.active().is_some()
    );
    let _ = e
        .step(
            EngineInput::TransportDisconnected {
                generation: fg,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clock(20_040, 30),
        )
        .unwrap();
    assert!(e.active().is_none());

    let blocked_pk = seed_pubkey(0x98);
    let blocked_rid = seed_uuid(191);
    store
        .save_device(&seed_device(blocked_rid, blocked_pk, "Ghost-Blocked"))
        .unwrap();
    let _ = store.begin_radio_erase(blocked_rid, false).unwrap();
    let eff_r = e
        .step(
            EngineInput::TransportConnected {
                endpoint: ble("Radio-1-Rotated", p3),
                utc_offset_secs: None,
            },
            clock(21_000, 31),
        )
        .unwrap();
    let rg = e.active().unwrap().generation();
    let _ = ack_writes(&mut e, &eff_r, clock(21_000, 31));
    let e_di = raw_rx(
        &mut e,
        rg,
        raw_device_info_frame(7, 100, 8),
        clock(21_010, 31),
    );
    let _ = ack_writes(&mut e, &e_di, clock(21_010, 31));
    assert!(
        e.step(
            EngineInput::InboundFrame {
                generation: rg,
                bytes: raw_self_info_frame(blocked_pk, "Radio-1")
            },
            clock(21_020, 31)
        )
        .is_err()
    );
    assert!(
        e.active().is_none()
            && has_ble(&store.fetch_device_by_radio_id(rid.0).unwrap().unwrap(), p2)
    );
}
