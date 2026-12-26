mod common;

use common::{
    BASE_UNIX, TEST_CLIENT_PRV, TEST_CLIENT_PUB, ack_all_writes, begin_factory_reset, chat_contact,
    clk, contact_id_for, contact_msg_frame, current_time_frame, device_info_frame,
    drive_sync_to_ready, enqueue_dm, has_remove_pairing, no_more_messages_frame, ok_frame,
    open_ready_engine, pk, rx, self_info_frame, send_frames, uuid, write_completed,
};
use mc1_app::{
    AppEngine, ConfigSections, ConnectionPhase, EngineEffect, EngineInput, IdentityReceiptFailure,
    NodeConfig, NodeConfigOtherSettings, OpCompletion, OpError, OtherParamsIntent, PairingOutcome,
    PrivateKeyBytes, PushEvent, RemoteOpId, SecretString, SettingsCommand, SettingsOutput,
    SimpleRadioOp, WriteOutcome,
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

#[test]
fn wifi_identity_import_persists_receipt_clears_on_rejection_and_recovers_after_link_drop() {
    let dir = tempfile::tempdir().unwrap();
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
    let mut engine = AppEngine::new(Arc::clone(&store));
    let ble_id = uuid(0xA1);
    let wifi_ep = ConnectionMethodDto::Wifi {
        display_name: Some("DualWiFi".into()),
        host: "192.168.10.5".into(),
        port: 5000,
    };
    let peer = chat_contact(0x77, "Peer", 0xFF, vec![]);

    let connect_and_ready = |engine: &mut AppEngine,
                             transport_id: [u8; 16],
                             method: ConnectionMethodDto,
                             self_pk: [u8; 32],
                             t0: u64,
                             u0: u32| {
        let fx_c = engine
            .step(
                EngineInput::TransportConnected {
                    transport_id: DeviceId(transport_id),
                    connection_method: Some(method),
                    utc_offset_secs: None,
                    force_full_sync: false,
                },
                clk(t0, u0),
            )
            .unwrap();
        let g = send_frames(&fx_c)[0].0;
        let _ = ack_all_writes(engine, &fx_c, clk(t0 + 1, u0));
        let _ = rx(
            engine,
            g,
            device_info_frame(14, 100, 4, "v1.19.0"),
            clk(t0 + 5, u0),
        );
        let mut fx_hs = rx(
            engine,
            g,
            self_info_frame(self_pk, "Dual"),
            clk(t0 + 10, u0),
        );
        if send_frames(&fx_hs)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::SetFloodScope.as_byte()))
        {
            fx_hs = rx(engine, g, ok_frame(), clk(t0 + 12, u0));
        }
        let _ = drive_sync_to_ready(
            engine,
            g,
            fx_hs,
            std::slice::from_ref(&peer),
            &[(0, "Public", [0x11; 16])],
            t0 + 15,
            u0,
        );
        g
    };

    let g_ble = connect_and_ready(
        &mut engine,
        ble_id,
        ConnectionMethodDto::Bluetooth {
            display_name: Some("DualBLE".into()),
            peripheral_uuid: ble_id,
        },
        pk(0x11),
        1_000,
        1,
    );
    let rid = engine.active().unwrap().radio_id().unwrap();
    let cid = contact_id_for(&store, rid, &pk(0x77));
    let fx_dm = enqueue_dm(&mut engine, uuid(0xB1), cid, "history-msg", clk(1_200, 2)).unwrap();
    let _ = ack_all_writes(&mut engine, &fx_dm, clk(1_201, 2));
    let _ = rx(
        &mut engine,
        g_ble,
        common::sent_frame(0, [1, 2, 3, 4], 500),
        clk(1_205, 2),
    );
    let _ = rx(
        &mut engine,
        g_ble,
        common::send_confirmed_frame([1, 2, 3, 4], 50),
        clk(1_210, 2),
    );
    let _ = engine
        .step(
            EngineInput::TransportDisconnected { generation: g_ble },
            clk(1_300, 2),
        )
        .unwrap();

    let g_w1 = connect_and_ready(&mut engine, uuid(0xA2), wifi_ep.clone(), pk(0x11), 2_000, 3);
    let fx_imp1 = engine
        .step(
            EngineInput::ImportIdentityKey {
                private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
            },
            clk(2_200, 4),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_imp1)[0].2[0],
        CommandCode::ImportPrivateKey.as_byte()
    );
    assert_eq!(
        store.pending_identity_import().unwrap(),
        Some((rid.0, TEST_CLIENT_PUB))
    );
    let _ = ack_all_writes(&mut engine, &fx_imp1, clk(2_205, 4));
    let fx_rej = rx(
        &mut engine,
        g_w1,
        vec![
            ResponseCode::Error.as_byte(),
            ErrorCode::UnsupportedCommand.as_byte(),
        ],
        clk(2_210, 4),
    );
    assert!(
        fx_rej.contains(&EngineEffect::Push(PushEvent::IdentityImportFailed(
            IdentityReceiptFailure::DeviceError {
                code: ErrorCode::UnsupportedCommand.as_byte(),
            }
        )))
    );
    assert_eq!(store.pending_identity_import().unwrap(), None);

    let g_w2 = connect_and_ready(&mut engine, uuid(0xA3), wifi_ep.clone(), pk(0x11), 3_000, 5);
    let fx_imp2 = engine
        .step(
            EngineInput::ImportIdentityKey {
                private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
            },
            clk(3_200, 6),
        )
        .unwrap();
    assert_eq!(
        store.pending_identity_import().unwrap(),
        Some((rid.0, TEST_CLIENT_PUB))
    );
    let _ = ack_all_writes(&mut engine, &fx_imp2, clk(3_205, 6));
    let fx_dis = rx(
        &mut engine,
        g_w2,
        vec![ResponseCode::Disabled.as_byte()],
        clk(3_210, 6),
    );
    assert!(
        fx_dis.contains(&EngineEffect::Push(PushEvent::IdentityImportFailed(
            IdentityReceiptFailure::FeatureDisabled
        )))
    );
    assert_eq!(store.pending_identity_import().unwrap(), None);

    let g_w3 = connect_and_ready(&mut engine, uuid(0xA4), wifi_ep.clone(), pk(0x11), 4_000, 7);
    let fx_imp3 = engine
        .step(
            EngineInput::ImportIdentityKey {
                private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
            },
            clk(4_200, 8),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_imp3, clk(4_205, 8));
    let _ = engine
        .step(
            EngineInput::TransportDisconnected { generation: g_w3 },
            clk(4_210, 8),
        )
        .unwrap();
    assert_eq!(
        store.pending_identity_import().unwrap(),
        Some((rid.0, TEST_CLIENT_PUB))
    );

    let _ = connect_and_ready(&mut engine, uuid(0xA5), wifi_ep, TEST_CLIENT_PUB, 5_000, 9);
    assert_eq!(store.pending_identity_import().unwrap(), None);
    let active = engine.active().unwrap();
    assert_eq!(active.radio_id(), Some(rid));
    assert_eq!(active.device_id(), Some(DeviceId(ble_id)));
    let dev = store.fetch_device_by_radio_id(rid.0).unwrap().unwrap();
    assert_eq!(dev.id, ble_id);
    assert_eq!(dev.public_key, TEST_CLIENT_PUB);
    assert_eq!(
        store.fetch_message(uuid(0xB1)).unwrap().unwrap().text,
        "history-msg"
    );
}

#[test]
fn config_import_switchover_replans_other_params_from_post_switchover_self_info_and_queries_auto_add()
 {
    let (_dir, store, mut engine, g, old_rid) =
        open_ready_engine(14, "v1.19.0", pk(0x11), "Radio-A", &[]);

    let fx_set = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(1),
                command: SettingsCommand::ApplyOtherParams {
                    intent: OtherParamsIntent {
                        telemetry_mode_base: Some(2),
                        ..Default::default()
                    },
                },
            },
            clk(1_000, 1),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_set, clk(1_001, 1));
    let _ = rx(&mut engine, g, ok_frame(), clk(1_005, 1));
    assert_eq!(
        store
            .fetch_device_by_radio_id(old_rid.0)
            .unwrap()
            .unwrap()
            .telemetry_mode_base,
        2
    );

    let key_hex: String = TEST_CLIENT_PRV.iter().map(|b| format!("{b:02x}")).collect();
    let fx_imp = engine
        .step(
            EngineInput::ImportNodeConfig {
                op_id: RemoteOpId(2),
                config: Box::new(NodeConfig {
                    private_key: Some(SecretString::new(key_hex)),
                    other_settings: Some(NodeConfigOtherSettings {
                        multi_acks: Some(1),
                        ..Default::default()
                    }),
                    ..Default::default()
                }),
                sections: ConfigSections {
                    node_identity: true,
                    other_settings: true,
                    ..Default::default()
                },
            },
            clk(1_100, 2),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_imp)[0].2[0],
        CommandCode::ImportPrivateKey.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_imp, clk(1_101, 2));
    let fx_app = rx(&mut engine, g, ok_frame(), clk(1_105, 2));
    let _ = ack_all_writes(&mut engine, &fx_app, clk(1_106, 2));
    let fx_drain = rx(
        &mut engine,
        g,
        self_info_frame(TEST_CLIENT_PUB, "Radio-B"),
        clk(1_110, 2),
    );
    let _ = ack_all_writes(&mut engine, &fx_drain, clk(1_111, 2));
    let fx_tail = rx(&mut engine, g, no_more_messages_frame(), clk(1_115, 2));

    let tail_frames = send_frames(&fx_tail);
    let other_frame = &tail_frames
        .iter()
        .find(|(_, _, b)| b.first() == Some(&CommandCode::SetOtherParams.as_byte()))
        .expect("post-switchover SetOtherParams must be sent")
        .2;
    let expected = meshcore::Command::SetOtherParams {
        config: meshcore::OtherParamsConfig {
            manual_add_contacts: false,
            telemetry_mode_environment: 0,
            telemetry_mode_location: 0,
            telemetry_mode_base: 0,
            advertisement_location_policy: 0,
            multi_acks: 1,
        },
    };
    assert_eq!(
        other_frame.as_slice(),
        meshcore::encode_command(&expected).unwrap().0.as_slice()
    );

    let _ = ack_all_writes(&mut engine, &fx_tail, clk(1_116, 2));
    let fx_sync = rx(&mut engine, g, ok_frame(), clk(1_120, 2));
    let _ = drive_sync_to_ready(&mut engine, g, fx_sync, &[], &[], 1_125, 2);

    let new_rid = engine.active().unwrap().radio_id().unwrap();
    let saved = store.fetch_device_by_radio_id(new_rid.0).unwrap().unwrap();
    assert_eq!(saved.public_key, TEST_CLIENT_PUB);
    assert_eq!(saved.telemetry_mode_base, 0);
    assert_eq!(saved.multi_acks, 1);

    let fx_auto = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(3),
                command: SettingsCommand::GetAutoAddConfig,
            },
            clk(1_200, 3),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_auto)[0].2,
        vec![CommandCode::GetAutoAddConfig.as_byte()]
    );
    let _ = ack_all_writes(&mut engine, &fx_auto, clk(1_201, 3));
    let fx_auto_done = rx(
        &mut engine,
        g,
        vec![ResponseCode::AutoAddConfig.as_byte(), 0x05, 0x07],
        clk(1_205, 3),
    );
    assert!(
        fx_auto_done.contains(&EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(3),
            result: Ok(SettingsOutput::AutoAddConfig(meshcore::AutoAddConfig {
                bitmask: 0x05,
                max_hops: 0x07,
            })),
        }))
    );
    let updated = store.fetch_device_by_radio_id(new_rid.0).unwrap().unwrap();
    assert_eq!(updated.auto_add_config, 0x05);
    assert_eq!(updated.auto_add_max_hops, 0x07);
}

#[test]
fn identity_switchover_preflight_rejects_colliding_paired_radio_without_eeprom_mutation() {
    let dir = tempfile::tempdir().unwrap();
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
    let mut engine = AppEngine::new(Arc::clone(&store));

    let connect_and_ready = |engine: &mut AppEngine,
                             transport_id: [u8; 16],
                             method: ConnectionMethodDto,
                             self_pk: [u8; 32],
                             name: &str,
                             t0: u64,
                             u0: u32| {
        let fx_c = engine
            .step(
                EngineInput::TransportConnected {
                    transport_id: DeviceId(transport_id),
                    connection_method: Some(method),
                    utc_offset_secs: None,
                    force_full_sync: false,
                },
                clk(t0, u0),
            )
            .unwrap();
        let g = send_frames(&fx_c)[0].0;
        let _ = ack_all_writes(engine, &fx_c, clk(t0 + 1, u0));
        let _ = rx(
            engine,
            g,
            device_info_frame(14, 100, 4, "v1.19.0"),
            clk(t0 + 5, u0),
        );
        let mut fx_hs = rx(engine, g, self_info_frame(self_pk, name), clk(t0 + 10, u0));
        if send_frames(&fx_hs)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::SetFloodScope.as_byte()))
        {
            let _ = ack_all_writes(engine, &fx_hs, clk(t0 + 11, u0));
            fx_hs = rx(engine, g, ok_frame(), clk(t0 + 12, u0));
        }
        let _ = drive_sync_to_ready(
            engine,
            g,
            fx_hs,
            &[],
            &[(0, "Public", [0x11; 16])],
            t0 + 15,
            u0,
        );
        g
    };

    let ble_a = uuid(0x61);
    let g_a = connect_and_ready(
        &mut engine,
        ble_a,
        ConnectionMethodDto::Bluetooth {
            display_name: Some("RadioA".into()),
            peripheral_uuid: ble_a,
        },
        TEST_CLIENT_PUB,
        "RadioA",
        1_000,
        1,
    );
    let _ = engine
        .step(
            EngineInput::TransportDisconnected { generation: g_a },
            clk(1_200, 1),
        )
        .unwrap();

    let ble_b = uuid(0x62);
    let _g_b = connect_and_ready(
        &mut engine,
        ble_b,
        ConnectionMethodDto::Bluetooth {
            display_name: Some("RadioB".into()),
            peripheral_uuid: ble_b,
        },
        pk(0x22),
        "RadioB",
        2_000,
        2,
    );
    let rid_b = engine.active().unwrap().radio_id().unwrap();

    let err_direct = engine
        .step(
            EngineInput::ImportIdentityKey {
                private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
            },
            clk(2_200, 3),
        )
        .unwrap_err();
    assert!(matches!(
        err_direct.error,
        mc1_app::AppEngineError::Storage(mc1_store::StorageError::InvalidData(_))
    ));
    assert!(
        !send_frames(&err_direct.effects)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::ImportPrivateKey.as_byte())),
        "preflight rejection must not send Command::ImportPrivateKey"
    );
    assert_eq!(store.pending_identity_import().unwrap(), None);
    assert_eq!(engine.active().unwrap().phase(), ConnectionPhase::Ready);

    let key_hex: String = TEST_CLIENT_PRV.iter().map(|b| format!("{b:02x}")).collect();
    let err_cfg = engine
        .step(
            EngineInput::ImportNodeConfig {
                op_id: RemoteOpId(90),
                config: Box::new(NodeConfig {
                    private_key: Some(SecretString::new(key_hex)),
                    ..Default::default()
                }),
                sections: ConfigSections {
                    node_identity: true,
                    ..Default::default()
                },
            },
            clk(2_300, 4),
        )
        .unwrap_err();
    assert!(
        !send_frames(&err_cfg.effects)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::ImportPrivateKey.as_byte()))
    );
    assert_eq!(store.pending_identity_import().unwrap(), None);
    assert!(err_cfg.effects.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::NodeConfigImported {
            op_id: RemoteOpId(90),
            result: Err(OpError::StorageError(_)),
        })
    )));
    assert_eq!(engine.active().unwrap().phase(), ConnectionPhase::Ready);

    assert!(store.demote_device_to_ghost(ble_a).unwrap().is_some());

    let g_wifi_a = connect_and_ready(
        &mut engine,
        uuid(0x63),
        ConnectionMethodDto::Wifi {
            display_name: Some("WifiA".into()),
            host: "10.0.9.10".into(),
            port: 5000,
        },
        TEST_CLIENT_PUB,
        "WifiA",
        2_350,
        5,
    );
    let _ = engine
        .step(
            EngineInput::TransportDisconnected {
                generation: g_wifi_a,
            },
            clk(2_360, 5),
        )
        .unwrap();
    let _g_b2 = connect_and_ready(
        &mut engine,
        ble_b,
        ConnectionMethodDto::Bluetooth {
            display_name: Some("RadioB".into()),
            peripheral_uuid: ble_b,
        },
        pk(0x22),
        "RadioB",
        2_370,
        5,
    );
    let err_wifi_paired = engine
        .step(
            EngineInput::ImportIdentityKey {
                private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
            },
            clk(2_385, 5),
        )
        .unwrap_err();
    assert!(matches!(
        err_wifi_paired.error,
        mc1_app::AppEngineError::Storage(mc1_store::StorageError::InvalidData(_))
    ));
    assert_eq!(store.pending_identity_import().unwrap(), None);

    let wifi_dev_id = store
        .fetch_devices()
        .unwrap()
        .into_iter()
        .find(|d| d.public_key.as_slice() == TEST_CLIENT_PUB.as_slice())
        .unwrap()
        .id;
    assert!(store.demote_device_to_ghost(wifi_dev_id).unwrap().is_some());
    let fx_ok = engine
        .step(
            EngineInput::ImportIdentityKey {
                private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
            },
            clk(2_400, 6),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_ok)[0].2[0],
        CommandCode::ImportPrivateKey.as_byte(),
        "positive witness: demoted ghost target passes preflight and dispatches ImportPrivateKey"
    );
    assert_eq!(
        store.pending_identity_import().unwrap(),
        Some((rid_b.0, TEST_CLIENT_PUB))
    );
}

#[test]
fn switchover_commit_error_and_stale_source_both_clear_pending_identity_import() {
    {
        let (_dir, store, mut engine, g, old_rid) =
            open_ready_engine(14, "v1.19.0", pk(0x11), "Radio-Stale", &[]);
        let dev_id = engine.active().unwrap().device_id().unwrap();
        let fx1 = engine
            .step(
                EngineInput::ImportIdentityKey {
                    private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
                },
                clk(1_000, 1),
            )
            .unwrap();
        assert_eq!(
            store.pending_identity_import().unwrap(),
            Some((old_rid.0, TEST_CLIENT_PUB)),
            "positive witness: pending_identity_import persisted before commit"
        );
        let _ = ack_all_writes(&mut engine, &fx1, clk(1_001, 1));
        let fx2 = rx(&mut engine, g, ok_frame(), clk(1_005, 1));
        let _ = ack_all_writes(&mut engine, &fx2, clk(1_006, 1));
        let fx3 = rx(
            &mut engine,
            g,
            self_info_frame(TEST_CLIENT_PUB, "Radio-Stale"),
            clk(1_010, 1),
        );
        let _ = ack_all_writes(&mut engine, &fx3, clk(1_011, 1));

        store
            .with_write_tx(|tx| {
                tx.execute(
                    "DELETE FROM radio_endpoints WHERE radio_id = ?1;",
                    [&old_rid.0[..]],
                )?;
                Ok(())
            })
            .unwrap();
        assert_eq!(
            store.pending_identity_import().unwrap(),
            Some((old_rid.0, TEST_CLIENT_PUB))
        );
        let _ = dev_id;
        let fx4 = rx(&mut engine, g, no_more_messages_frame(), clk(1_020, 1));
        assert!(
            fx4.contains(&EngineEffect::Push(PushEvent::IdentityImportFailed(
                IdentityReceiptFailure::StaleSource
            )))
        );
        assert_eq!(store.pending_identity_import().unwrap(), None);
    }

    {
        let (_dir, store, mut engine, g, old_rid) =
            open_ready_engine(14, "v1.19.0", pk(0x11), "Radio-Err", &[]);
        let fx1 = engine
            .step(
                EngineInput::ImportIdentityKey {
                    private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
                },
                clk(1_000, 1),
            )
            .unwrap();
        assert_eq!(
            store.pending_identity_import().unwrap(),
            Some((old_rid.0, TEST_CLIENT_PUB))
        );
        let _ = ack_all_writes(&mut engine, &fx1, clk(1_001, 1));
        let fx2 = rx(&mut engine, g, ok_frame(), clk(1_005, 1));
        let _ = ack_all_writes(&mut engine, &fx2, clk(1_006, 1));
        let fx3 = rx(
            &mut engine,
            g,
            self_info_frame(TEST_CLIENT_PUB, "Radio-Err"),
            clk(1_010, 1),
        );
        let _ = ack_all_writes(&mut engine, &fx3, clk(1_011, 1));

        let colliding_ble = uuid(0x79);
        let mut colliding = store.fetch_device_by_radio_id(old_rid.0).unwrap().unwrap();
        colliding.id = colliding_ble;
        colliding.radio_id = uuid(0x7A);
        colliding.public_key = TEST_CLIENT_PUB.to_vec();
        colliding.is_active = false;
        colliding.connection_methods = vec![ConnectionMethodDto::Bluetooth {
            display_name: Some("LateCollision".into()),
            peripheral_uuid: colliding_ble,
        }];
        store.save_device(&colliding).unwrap();

        let err = engine
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: no_more_messages_frame(),
                },
                clk(1_020, 1),
            )
            .unwrap_err();
        assert!(matches!(
            err.error,
            mc1_app::AppEngineError::Storage(mc1_store::StorageError::InvalidData(_))
        ));
        assert_eq!(store.pending_identity_import().unwrap(), None);
    }
}

#[test]
fn contact_mutation_quiet_window_defers_live_advert_delta_sync_for_5500ms() {
    let peer = chat_contact(0x55, "Peer", 0xFF, vec![]);
    let (_dir, store, mut engine, g, rid) = open_ready_engine(
        14,
        "v1.19.0",
        pk(0x11),
        "Radio",
        std::slice::from_ref(&peer),
    );
    let cid = contact_id_for(&store, rid, &peer.public_key);
    store
        .update_device_last_contact_sync(rid.0, BASE_UNIX)
        .unwrap();

    let mut advert_frame = Vec::with_capacity(33);
    advert_frame.push(ResponseCode::Advertisement.as_byte());
    advert_frame.extend_from_slice(&pk(0x99));

    let _ = rx(&mut engine, g, advert_frame, clk(10_000, 10));
    assert_eq!(
        engine.next_deadline(),
        Some(mc1_codecs::MonotonicMillis(22_000)),
        "positive witness: advert arms standard 12s debounce deadline"
    );

    let fx_mut = engine
        .step(
            EngineInput::ContactMutation {
                op_id: RemoteOpId(50),
                contact_id: cid,
                action: mc1_app::ContactMutationAction::SetFavorite { is_favorite: true },
            },
            clk(21_000, 21),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_mut, clk(21_001, 21));

    let fx_tick_during_op = engine.step(EngineInput::Tick, clk(22_000, 22)).unwrap();
    assert!(
        !send_frames(&fx_tick_during_op)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::GetContacts.as_byte())),
        "live advert delta sync must defer while ContactMutation is active"
    );

    let fx_write = rx(
        &mut engine,
        g,
        common::contact_frame(&peer),
        clk(22_100, 22),
    );
    let _ = ack_all_writes(&mut engine, &fx_write, clk(22_101, 22));
    let fx_done = rx(&mut engine, g, ok_frame(), clk(22_200, 22));
    assert!(
        fx_done.contains(&EngineEffect::Op(OpCompletion::ContactMutationCompleted {
            op_id: RemoteOpId(50),
            contact_id: cid,
            result: Ok(()),
        }))
    );
    assert_eq!(
        engine.next_deadline(),
        Some(mc1_codecs::MonotonicMillis(27_700)),
        "pending advert sync re-arms to contact_quiet_until (write completion + 5500ms)"
    );

    let fx_early = engine.step(EngineInput::Tick, clk(27_699, 27)).unwrap();
    assert!(
        !send_frames(&fx_early)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::GetContacts.as_byte())),
        "delta sync must remain suppressed before 5500ms quiet window elapses"
    );

    let fx_due = engine.step(EngineInput::Tick, clk(27_700, 27)).unwrap();
    assert!(
        send_frames(&fx_due)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::GetContacts.as_byte())),
        "delta sync fires once the 5500ms quiet window expires"
    );
}

#[test]
fn reboot_radio_link_drop_write_outcomes_and_grace_error_semantics() {
    let (_dir, _store, mut engine, g, _rid) =
        open_ready_engine(14, "v1.19.0", pk(0x61), "RebootOk", &[]);
    let fx_rb = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(1),
                command: SettingsCommand::RebootRadio,
            },
            clk(1_000, 1),
        )
        .unwrap();
    let rb_frames = send_frames(&fx_rb);
    assert_eq!(rb_frames.len(), 1);
    assert_eq!(rb_frames[0].2[0], CommandCode::Reboot.as_byte());
    let _ = write_completed(
        &mut engine,
        g,
        rb_frames[0].1,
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
        open_ready_engine(14, "v1.19.0", pk(0x62), "RebootPreDispatch", &[]);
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
    let fx_rb2 = engine2
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(3),
                command: SettingsCommand::RebootRadio,
            },
            clk(1_005, 1),
        )
        .unwrap();
    assert!(send_frames(&fx_rb2).is_empty());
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

    let (_dir3, _store3, mut engine3, g3, _rid3) =
        open_ready_engine(14, "v1.19.0", pk(0x63), "RebootWriteFailed", &[]);
    let fx_rb3 = engine3
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(4),
                command: SettingsCommand::RebootRadio,
            },
            clk(1_000, 1),
        )
        .unwrap();
    let rb3_frames = send_frames(&fx_rb3);
    assert_eq!(rb3_frames.len(), 1);
    assert_eq!(rb3_frames[0].2[0], CommandCode::Reboot.as_byte());
    let fx_failed_write = write_completed(
        &mut engine3,
        g3,
        rb3_frames[0].1,
        WriteOutcome::FailedAfterPossibleSubmit,
        clk(1_005, 1),
    );
    assert!(fx_failed_write.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(4),
            result: Ok(SettingsOutput::Unit),
        })
    )));

    let (_dir4, _store4, mut engine4, g4, _rid4) =
        open_ready_engine(14, "v1.19.0", pk(0x64), "RebootWriteRejected", &[]);
    let fx_rb4 = engine4
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(5),
                command: SettingsCommand::RebootRadio,
            },
            clk(1_000, 1),
        )
        .unwrap();
    let rb4_frames = send_frames(&fx_rb4);
    assert_eq!(rb4_frames.len(), 1);
    let fx_rejected_write = write_completed(
        &mut engine4,
        g4,
        rb4_frames[0].1,
        WriteOutcome::LinkRejectedBeforeSubmit,
        clk(1_005, 1),
    );
    assert!(fx_rejected_write.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(5),
            result: Err(OpError::WriteRejected),
        })
    )));

    let (_dir5, _store5, mut engine5, g5, _rid5) =
        open_ready_engine(14, "v1.19.0", pk(0x65), "RebootGraceErr", &[]);
    let fx_rb5 = engine5
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(6),
                command: SettingsCommand::RebootRadio,
            },
            clk(1_000, 1),
        )
        .unwrap();
    let rb5_frames = send_frames(&fx_rb5);
    assert_eq!(rb5_frames.len(), 1);
    let _ = write_completed(
        &mut engine5,
        g5,
        rb5_frames[0].1,
        WriteOutcome::Acked,
        clk(1_005, 1),
    );
    let err_code = ErrorCode::IllegalArgument.as_byte();
    let fx_grace_err = rx(
        &mut engine5,
        g5,
        vec![ResponseCode::Error.as_byte(), err_code],
        clk(1_020, 1),
    );
    assert!(fx_grace_err.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(6),
            result: Err(OpError::DeviceError { code }),
        }) if *code == err_code
    )));
}

#[test]
fn add_contact_completion_extends_quiet_window_and_defers_identity_switchover() {
    let (_dir, store, mut engine, g, rid) = open_ready_engine(14, "v1.19.0", pk(0x11), "Old", &[]);
    let added = chat_contact(0x5A, "AddedPeer", 0xFF, vec![]);

    let fx_add = engine
        .step(
            EngineInput::AddContact {
                op_id: RemoteOpId(70),
                contact: Box::new(added),
            },
            clk(10_000, 10),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_add, clk(10_005, 10));
    let fx_add_done = rx(&mut engine, g, ok_frame(), clk(12_000, 12));
    assert!(fx_add_done.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::RadioCommandCompleted {
            op_id: RemoteOpId(70),
            result: Ok(_),
        })
    )));

    let fx_sw = engine
        .step(
            EngineInput::ImportIdentityKey {
                private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
            },
            clk(16_000, 16),
        )
        .unwrap();
    assert!(
        !send_frames(&fx_sw)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::ImportPrivateKey.as_byte())),
        "switchover must wait for AddContact completion + 5500ms quiet window"
    );
    assert_eq!(store.pending_identity_import().unwrap(), None);
    assert_eq!(
        engine.next_deadline(),
        Some(mc1_codecs::MonotonicMillis(17_500))
    );

    let fx_early = engine.step(EngineInput::Tick, clk(17_499, 17)).unwrap();
    assert!(send_frames(&fx_early).is_empty());
    assert_eq!(store.pending_identity_import().unwrap(), None);

    let fx_due = engine.step(EngineInput::Tick, clk(17_500, 17)).unwrap();
    assert!(
        send_frames(&fx_due)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::ImportPrivateKey.as_byte())),
        "ImportPrivateKey dispatches once quiet deadline elapses"
    );
    assert_eq!(
        store.pending_identity_import().unwrap(),
        Some((rid.0, TEST_CLIENT_PUB))
    );

    let _ = ack_all_writes(&mut engine, &fx_due, clk(17_505, 17));
    let fx_ok = rx(&mut engine, g, ok_frame(), clk(17_510, 17));
    let _ = ack_all_writes(&mut engine, &fx_ok, clk(17_515, 17));
    let fx_info = rx(
        &mut engine,
        g,
        self_info_frame(TEST_CLIENT_PUB, "New"),
        clk(17_520, 17),
    );
    let _ = ack_all_writes(&mut engine, &fx_info, clk(17_525, 17));
    let fx_done = rx(&mut engine, g, no_more_messages_frame(), clk(17_530, 17));
    assert!(fx_done.iter().any(|e| matches!(
        e,
        EngineEffect::Push(PushEvent::IdentityImportSucceeded { public_key, .. })
            if public_key.0 == TEST_CLIENT_PUB
    )));
    assert_eq!(store.pending_identity_import().unwrap(), None);
}

#[test]
fn cancel_and_disconnect_during_waiting_contact_quiet_leave_no_pending_import() {
    let (_dir, store, mut engine, g, _rid) =
        open_ready_engine(14, "v1.19.0", pk(0x11), "CancelQuiet", &[]);
    let added = chat_contact(0x5B, "PeerB", 0xFF, vec![]);
    let fx_add = engine
        .step(
            EngineInput::AddContact {
                op_id: RemoteOpId(80),
                contact: Box::new(added),
            },
            clk(10_000, 10),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_add, clk(10_005, 10));
    let _ = rx(&mut engine, g, ok_frame(), clk(12_000, 12));

    let key_hex: String = TEST_CLIENT_PRV.iter().map(|b| format!("{b:02x}")).collect();
    let fx_cfg = engine
        .step(
            EngineInput::ImportNodeConfig {
                op_id: RemoteOpId(81),
                config: Box::new(NodeConfig {
                    private_key: Some(SecretString::new(key_hex)),
                    ..Default::default()
                }),
                sections: ConfigSections {
                    node_identity: true,
                    ..Default::default()
                },
            },
            clk(13_000, 13),
        )
        .unwrap();
    assert!(
        !send_frames(&fx_cfg)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::ImportPrivateKey.as_byte()))
    );
    assert_eq!(store.pending_identity_import().unwrap(), None);
    assert_eq!(
        engine.next_deadline(),
        Some(mc1_codecs::MonotonicMillis(17_500))
    );

    let fx_cancel = engine
        .step(
            EngineInput::CancelEngineOp {
                op_id: RemoteOpId(81),
            },
            clk(14_000, 14),
        )
        .unwrap();
    assert_eq!(
        fx_cancel
            .iter()
            .filter(|e| matches!(
                e,
                EngineEffect::Op(OpCompletion::NodeConfigImported {
                    op_id: RemoteOpId(81),
                    result: Err(OpError::Cancelled),
                })
            ))
            .count(),
        1
    );
    assert!(fx_cancel.iter().any(|e| matches!(
        e,
        EngineEffect::Transport(mc1_app::TransportDirective::TransportClose { generation })
            if *generation == g
    )));
    assert!(engine.active().is_none());
    assert_eq!(store.pending_identity_import().unwrap(), None);

    let (_dir2, store2, mut engine2, g2, _rid2) =
        open_ready_engine(14, "v1.19.0", pk(0x12), "DisconnectQuiet", &[]);
    let added2 = chat_contact(0x5C, "PeerC", 0xFF, vec![]);
    let fx_add2 = engine2
        .step(
            EngineInput::AddContact {
                op_id: RemoteOpId(82),
                contact: Box::new(added2),
            },
            clk(10_000, 10),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine2, &fx_add2, clk(10_005, 10));
    let _ = rx(&mut engine2, g2, ok_frame(), clk(12_000, 12));

    let fx_sw2 = engine2
        .step(
            EngineInput::ImportIdentityKey {
                private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
            },
            clk(13_000, 13),
        )
        .unwrap();
    assert!(send_frames(&fx_sw2).is_empty());
    assert_eq!(store2.pending_identity_import().unwrap(), None);
    assert_eq!(
        engine2.next_deadline(),
        Some(mc1_codecs::MonotonicMillis(17_500))
    );

    let fx_disc2 = engine2
        .step(
            EngineInput::TransportDisconnected { generation: g2 },
            clk(14_000, 14),
        )
        .unwrap();
    assert!(send_frames(&fx_disc2).is_empty());
    assert!(engine2.active().is_none());
    assert_eq!(store2.pending_identity_import().unwrap(), None);
}
