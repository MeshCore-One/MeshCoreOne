mod common;

use common::{
    BASE_UNIX, TEST_CLIENT_PRV, TEST_CLIENT_PUB, ack_all_writes, begin_factory_reset, chat_contact,
    clk, contact_id_for, contact_msg_frame, current_time_frame, device_info_frame,
    drive_sync_to_ready, enqueue_dm, has_remove_pairing, no_more_messages_frame, ok_frame,
    open_ready_engine, pk, rx, self_info_frame, send_frames, uuid, write_completed,
};
use mc1_app::{
    AppEngine, ConnectionPhase, EngineEffect, EngineInput, OpCompletion, OpError, PairingOutcome,
    PrivateKeyBytes, PushEvent, RemoteOpId, SettingsCommand, SettingsOutput, SimpleRadioOp,
    WriteOutcome,
};
use mc1_codecs::DeviceId;
use mc1_store::backup::dto::ConnectionMethodDto;
use mc1_store::db::StoragePaths;
use mc1_store::db::pool::SqliteStore;
use meshcore::{CommandCode, ErrorCode, ResponseCode};
use std::sync::Arc;

#[test]
fn identity_switchover_drains_offline_queue_without_double_handshake_and_caps_at_16() {
    let old_peer = chat_contact(0x55, "OldPeer", 0, vec![]);
    let (_dir, store, mut engine, g, old_rid) =
        open_ready_engine(14, "v1.19.0", pk(0x11), "Old", &[old_peer]);

    let fx1 = engine
        .step(
            EngineInput::ImportIdentityKey {
                private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
            },
            clk(1_000, 1),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx1, clk(1_005, 1));
    let fx2 = rx(&mut engine, g, ok_frame(), clk(1_020, 1));
    assert_eq!(send_frames(&fx2)[0].2[0], CommandCode::AppStart.as_byte());

    let fx3 = rx(
        &mut engine,
        g,
        self_info_frame(TEST_CLIENT_PUB, "New"),
        clk(1_030, 1),
    );
    assert_eq!(
        send_frames(&fx3).first().map(|(_, _, b)| b[0]),
        Some(CommandCode::GetMessage.as_byte())
    );

    let stale_prefix: [u8; 6] = pk(0x55)[..6].try_into().unwrap();
    let mut last_fx = Vec::new();
    for i in 0..16u32 {
        let fx_stale = rx(
            &mut engine,
            g,
            contact_msg_frame(stale_prefix, BASE_UNIX + 1 + i, "stale-old-identity-msg"),
            clk(1_040 + u64::from(i) * 5, 1),
        );
        assert!(!fx_stale.iter().any(|e| matches!(
            e,
            EngineEffect::Push(PushEvent::InboundMessageCommitted { .. })
        )));
        if i < 15 {
            assert_eq!(
                send_frames(&fx_stale)[0].2[0],
                CommandCode::GetMessage.as_byte()
            );
        }
        last_fx = fx_stale;
    }

    let new_rid = last_fx
        .iter()
        .find_map(|e| match e {
            EngineEffect::Push(PushEvent::IdentityImportSucceeded {
                radio_id,
                public_key,
                ..
            }) => {
                assert_eq!(public_key.0, TEST_CLIENT_PUB);
                Some(*radio_id)
            }
            _ => None,
        })
        .expect("IdentityImportSucceeded must commit at OFFLINE_QUEUE_SIZE = 16 cap");
    let old_peer_id = contact_id_for(&store, old_rid, &pk(0x55));
    assert!(
        store
            .fetch_messages_for_contact(old_peer_id, 10, 0)
            .unwrap()
            .is_empty()
    );
    assert!(
        store
            .fetch_last_messages_for_radio_no_preview(new_rid.0, &[], 10)
            .unwrap()
            .is_empty()
    );
}

#[test]
fn interrupted_identity_import_then_connecting_radio2_preserves_radio1_row() {
    let (_dir, store, mut engine, g1, rid1) =
        open_ready_engine(14, "v1.19.0", pk(0x11), "Radio-1", &[]);
    let (dev1, dev2) = (uuid(1), uuid(2));

    let fx1 = engine
        .step(
            EngineInput::ImportIdentityKey {
                private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
            },
            clk(1_000, 1),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx1, clk(1_005, 1));
    let _ = rx(&mut engine, g1, ok_frame(), clk(1_010, 1));
    let _ = engine
        .step(
            EngineInput::TransportDisconnected { generation: g1 },
            clk(1_020, 1),
        )
        .unwrap();

    let fx_c2 = engine
        .step(
            EngineInput::TransportConnected {
                transport_id: DeviceId(dev2),
                connection_method: Some(ConnectionMethodDto::Bluetooth {
                    display_name: Some("Radio-2".into()),
                    peripheral_uuid: dev2,
                }),
                utc_offset_secs: None,
                force_full_sync: false,
            },
            clk(2_000, 2),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_c2, clk(2_005, 2));
    let g2 = send_frames(&fx_c2)[0].0;
    let _ = rx(
        &mut engine,
        g2,
        device_info_frame(14, 2, 1, "v1.19.0"),
        clk(2_010, 2),
    );
    let fx_start = rx(
        &mut engine,
        g2,
        self_info_frame(TEST_CLIENT_PUB, "Radio-2"),
        clk(2_020, 2),
    );
    if send_frames(&fx_start)
        .iter()
        .any(|(_, _, b)| b.first() == Some(&CommandCode::SetFloodScope.as_byte()))
    {
        let _ = rx(&mut engine, g2, ok_frame(), clk(2_025, 2));
    }

    let row1 = store
        .fetch_device_by_id(dev1)
        .unwrap()
        .expect("Radio-1 row must still exist");
    let row2 = store
        .fetch_device_by_id(dev2)
        .unwrap()
        .expect("Radio-2 row must be registered");
    assert_eq!(row1.radio_id, rid1.0);
    assert_eq!(row1.public_key.as_slice(), &pk(0x11));
    assert_eq!(row1.node_name, "Radio-1");
    assert_eq!(row2.public_key.as_slice(), &TEST_CLIENT_PUB);
    assert_eq!(row2.node_name, "Radio-2");
    assert_ne!(row2.radio_id, rid1.0);
    assert_eq!(store.fetch_devices().unwrap().len(), 2);
}

#[test]
fn factory_reset_error_and_pre_tx_disconnect_never_wipe_while_post_tx_disconnect_does() {
    {
        let (_dir, store, mut engine, g, rid) =
            open_ready_engine(14, "v1.19.0", pk(0x11), "Me", &[]);
        let fx1 = begin_factory_reset(&mut engine, rid, clk(1_000, 1));
        let _ = ack_all_writes(&mut engine, &fx1, clk(1_005, 1));
        let fx_err = rx(
            &mut engine,
            g,
            vec![
                ResponseCode::Error.as_byte(),
                ErrorCode::UnsupportedCommand.as_byte(),
            ],
            clk(1_200, 1),
        );
        assert!(
            fx_err.contains(&EngineEffect::Push(PushEvent::RadioEraseDeferred {
                radio_id: rid
            }))
        );
        assert!(!has_remove_pairing(&fx_err, None));
        assert!(store.fetch_pending_radio_erases().unwrap().is_empty());
        let fx_after = engine.step(EngineInput::Tick, clk(10_000, 10)).unwrap();
        assert!(!has_remove_pairing(&fx_after, None));
    }

    {
        let (_dir, store, mut engine, g, rid) =
            open_ready_engine(14, "v1.19.0", pk(0x11), "Me", &[]);
        let fx_bat = engine
            .step(
                EngineInput::SimpleRadioCommand {
                    op_id: RemoteOpId(1),
                    op: SimpleRadioOp::GetBattery,
                },
                clk(1_000, 1),
            )
            .unwrap();
        assert_eq!(
            send_frames(&fx_bat)[0].2[0],
            CommandCode::GetBattery.as_byte()
        );
        let fx_erase = begin_factory_reset(&mut engine, rid, clk(1_005, 1));
        assert!(send_frames(&fx_erase).is_empty());
        let fx_disc = engine
            .step(
                EngineInput::TransportDisconnected { generation: g },
                clk(1_010, 1),
            )
            .unwrap();
        assert!(!has_remove_pairing(&fx_disc, None));
        assert!(store.fetch_pending_radio_erases().unwrap().is_empty());
    }

    {
        let (_dir, _store, mut engine, g, rid) =
            open_ready_engine(14, "v1.19.0", pk(0x11), "Me", &[]);
        let fx_erase = begin_factory_reset(&mut engine, rid, clk(1_000, 1));
        assert_eq!(
            send_frames(&fx_erase)[0].2[0],
            CommandCode::FactoryReset.as_byte()
        );
        let fx_disc = engine
            .step(
                EngineInput::TransportDisconnected { generation: g },
                clk(1_010, 1),
            )
            .unwrap();
        assert!(has_remove_pairing(&fx_disc, Some(rid)));
    }
}

#[test]
fn poweroff_completes_ok_on_disconnect_and_superseding_connect_preserves_factory_reset() {
    let (_dir, _store, mut engine, g, _rid) = open_ready_engine(14, "v1.19.0", pk(0x51), "Me", &[]);
    let fx_po = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(1),
                command: SettingsCommand::PowerOffRadio,
            },
            clk(1_000, 1),
        )
        .unwrap();
    let po_frames = send_frames(&fx_po);
    assert_eq!(po_frames.len(), 1);
    assert_eq!(po_frames[0].2[0], CommandCode::RunCliCommand.as_byte());
    let _ = write_completed(
        &mut engine,
        g,
        po_frames[0].1,
        WriteOutcome::Acked,
        clk(1_005, 1),
    );
    let fx_disc = engine
        .step(
            EngineInput::TransportDisconnected { generation: g },
            clk(1_020, 1),
        )
        .unwrap();
    assert!(fx_disc.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(1),
            result: Ok(SettingsOutput::Unit),
        })
    )));

    let (_dir2, _store2, mut engine2, g2, _rid2) =
        open_ready_engine(14, "v1.19.0", pk(0x52), "Me2", &[]);
    let fx_bat = engine2
        .step(
            EngineInput::SimpleRadioCommand {
                op_id: RemoteOpId(2),
                op: SimpleRadioOp::GetBattery,
            },
            clk(1_000, 1),
        )
        .unwrap();
    assert_eq!(send_frames(&fx_bat).len(), 1);
    let fx_po2 = engine2
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(3),
                command: SettingsCommand::PowerOffRadio,
            },
            clk(1_005, 1),
        )
        .unwrap();
    assert!(send_frames(&fx_po2).is_empty());
    let fx_disc2 = engine2
        .step(
            EngineInput::TransportDisconnected { generation: g2 },
            clk(1_020, 1),
        )
        .unwrap();
    assert!(fx_disc2.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(3),
            result: Err(OpError::NotConnected),
        })
    )));

    let (_dir3, _store3, mut engine3, _g3, rid3) =
        open_ready_engine(14, "v1.19.0", pk(0x53), "Me3", &[]);
    let fx_reset = begin_factory_reset(&mut engine3, rid3, clk(1_000, 1));
    assert!(
        send_frames(&fx_reset)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::FactoryReset.as_byte()))
    );
    let _ = ack_all_writes(&mut engine3, &fx_reset, clk(1_005, 1));
    let fx_sup = engine3
        .step(
            EngineInput::TransportConnected {
                transport_id: DeviceId(uuid(2)),
                connection_method: None,
                utc_offset_secs: None,
                force_full_sync: false,
            },
            clk(1_020, 1),
        )
        .unwrap();
    assert!(has_remove_pairing(&fx_sup, Some(rid3)));
    assert!(
        !fx_sup
            .iter()
            .any(|e| matches!(e, EngineEffect::Push(PushEvent::RadioEraseDeferred { .. })))
    );
}

#[test]
fn identity_switchover_preserves_flood_scope_and_emits_reset_before_baseline_send() {
    let peer = chat_contact(0x55, "Bob", 1, vec![0xAA]);
    let (_dir, store, mut engine, g, old_rid) =
        open_ready_engine(14, "v1.19.0", pk(0x11), "Old", std::slice::from_ref(&peer));
    let ch = store.fetch_channel_by_index(old_rid.0, 0).unwrap().unwrap();
    store
        .set_channel_flood_scope(
            ch.id,
            mc1_store::store::ChannelFloodScope::Region("us-west".into()),
        )
        .unwrap();

    let fx_ch = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: uuid(0xD1),
                channel_index: 0,
                text: "scoped before switchover".into(),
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

    let fx_imp = engine
        .step(
            EngineInput::ImportIdentityKey {
                private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
            },
            clk(2_000, 2),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_imp, clk(2_005, 2));
    let fx_app_start = rx(&mut engine, g, ok_frame(), clk(2_010, 2));
    assert_eq!(
        send_frames(&fx_app_start)[0].2[0],
        CommandCode::AppStart.as_byte()
    );
    let fx_drain = rx(
        &mut engine,
        g,
        self_info_frame(TEST_CLIENT_PUB, "New"),
        clk(2_020, 2),
    );
    assert_eq!(
        send_frames(&fx_drain)[0].2[0],
        CommandCode::GetMessage.as_byte()
    );
    let fx_post = rx(&mut engine, g, no_more_messages_frame(), clk(2_030, 2));
    let _ = drive_sync_to_ready(
        &mut engine,
        g,
        fx_post,
        std::slice::from_ref(&peer),
        &[(0, "Public", [0x11; 16])],
        2_040,
        2,
    );
    let new_rid = engine.active().unwrap().radio_id().unwrap();
    let bob_cid = contact_id_for(&store, new_rid, &peer.public_key);

    let fx_dm = enqueue_dm(
        &mut engine,
        uuid(0xD2),
        bob_cid,
        "baseline dm",
        clk(3_000, 3),
    )
    .unwrap();
    assert_eq!(
        send_frames(&fx_dm)[0].2,
        vec![CommandCode::SetFloodScope.as_byte(), 0]
    );
    let _ = ack_all_writes(&mut engine, &fx_dm, clk(3_005, 3));
    let fx_tx = rx(&mut engine, g, ok_frame(), clk(3_010, 3));
    assert_eq!(
        send_frames(&fx_tx)[0].2[0],
        CommandCode::SendMessage.as_byte()
    );
}

#[test]
fn cancelled_radio_erase_restarts_sync_and_drains_queued_channel_send() {
    let dir = tempfile::tempdir().unwrap();
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
    let mut engine = AppEngine::new(Arc::clone(&store));

    let fx0 = common::connect_bt(&mut engine, "SyncNode", clk(0, 0));
    let g = send_frames(&fx0)[0].0;
    let _ = rx(
        &mut engine,
        g,
        device_info_frame(14, 100, 1, "v1.19.0"),
        clk(5, 0),
    );
    let _ = rx(
        &mut engine,
        g,
        self_info_frame(pk(0x31), "SyncNode"),
        clk(10, 0),
    );
    let fx_sync = rx(&mut engine, g, ok_frame(), clk(15, 0));
    assert_eq!(
        send_frames(&fx_sync)[0].2[0],
        CommandCode::GetTime.as_byte()
    );
    assert_eq!(engine.active().unwrap().phase(), ConnectionPhase::Syncing);
    let rid = engine.active().unwrap().radio_id().unwrap();
    let dev_id = engine.active().unwrap().device_id().unwrap();

    let fx_begin = engine
        .step(
            EngineInput::BeginRadioErase {
                device_id: dev_id,
                radio_id: rid,
                is_factory_reset: false,
            },
            clk(20, 0),
        )
        .unwrap();
    assert!(has_remove_pairing(&fx_begin, Some(rid)));
    assert_eq!(engine.active().unwrap().phase(), ConnectionPhase::Syncing);
    let _ = rx(&mut engine, g, current_time_frame(BASE_UNIX), clk(25, 0));

    let fx_cancel = engine
        .step(
            EngineInput::PairingRemoved {
                radio_id: rid,
                outcome: PairingOutcome::Cancelled,
            },
            clk(30, 0),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_cancel)[0].2[0],
        CommandCode::GetTime.as_byte()
    );
    let _ = drive_sync_to_ready(
        &mut engine,
        g,
        fx_cancel,
        &[],
        &[(0, "Public", [0x11; 16])],
        40,
        1,
    );
    assert_eq!(engine.active().unwrap().phase(), ConnectionPhase::Ready);

    let fx_begin_ready = engine
        .step(
            EngineInput::BeginRadioErase {
                device_id: dev_id,
                radio_id: rid,
                is_factory_reset: false,
            },
            clk(2_000, 5),
        )
        .unwrap();
    assert!(has_remove_pairing(&fx_begin_ready, Some(rid)));

    let fx_enq = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: uuid(0xE9),
                channel_index: 0,
                text: "queued during erase".into(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clk(2_010, 5),
        )
        .unwrap();
    assert!(send_frames(&fx_enq).is_empty());

    let fx_cancel_ready = engine
        .step(
            EngineInput::PairingRemoved {
                radio_id: rid,
                outcome: PairingOutcome::Cancelled,
            },
            clk(2_020, 5),
        )
        .unwrap();
    assert!(
        send_frames(&fx_cancel_ready)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::SendChannelMessage.as_byte()))
    );
}
