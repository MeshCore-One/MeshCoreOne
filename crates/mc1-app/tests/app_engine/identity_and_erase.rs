use crate::common;
use crate::common::{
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
use mc1_store::backup::dto::{BluetoothAddress, PairingState, RadioEndpoint, WifiEndpoint};
use mc1_store::db::StoragePaths;
use mc1_store::db::pool::SqliteStore;
use meshcore::{CommandCode, ErrorCode, ResponseCode};
use std::sync::Arc;

#[test]
fn identity_switchover_flushes_pre_import_queue_to_source_radio_and_isolates_target_radio() {
    let channel_msg_frame = |channel_idx: u8, sender_ts: u32, text: &str| {
        let mut frame = vec![
            ResponseCode::ChannelMessageReceivedV3.as_byte(),
            20,
            0,
            0,
            channel_idx,
            0,
            0,
        ];
        frame.extend_from_slice(&sender_ts.to_le_bytes());
        frame.extend_from_slice(text.as_bytes());
        frame
    };

    {
        let old_peer = chat_contact(0x55, "OldPeer", 0, vec![]);
        let (_dir, store, mut engine, g, old_rid) =
            open_ready_engine(14, "v1.19.0", pk(0x11), "Old", &[old_peer]);

        let fx_start = engine
            .step(
                EngineInput::ImportIdentityKey {
                    private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
                },
                clk(1_000, 1),
            )
            .unwrap();
        assert_eq!(
            send_frames(&fx_start).first().map(|(_, _, b)| b[0]),
            Some(CommandCode::GetMessage.as_byte()),
            "switchover must flush offline_queue to source_radio_id before ImportPrivateKey"
        );
        assert_eq!(store.pending_identity_import().unwrap(), None);
        let _ = ack_all_writes(&mut engine, &fx_start, clk(1_005, 1));

        let peer_prefix: [u8; 6] = pk(0x55)[..6].try_into().unwrap();
        for i in 0..8u32 {
            let fx_dm = rx(
                &mut engine,
                g,
                contact_msg_frame(peer_prefix, BASE_UNIX + 1 + i, &format!("pre-dm-{i}")),
                clk(1_010 + u64::from(i) * 10, 1),
            );
            assert!(fx_dm.iter().any(|e| matches!(
                e,
                EngineEffect::Push(PushEvent::InboundMessageCommitted { radio_id, .. })
                    if *radio_id == old_rid
            )));
            assert_eq!(
                send_frames(&fx_dm).first().map(|(_, _, b)| b[0]),
                Some(CommandCode::GetMessage.as_byte())
            );
            let _ = ack_all_writes(&mut engine, &fx_dm, clk(1_015 + u64::from(i) * 10, 1));
        }
        for i in 0..8u32 {
            let fx_ch = rx(
                &mut engine,
                g,
                channel_msg_frame(0, BASE_UNIX + 100 + i, &format!("Alice: pre-ch-{i}")),
                clk(1_100 + u64::from(i) * 10, 1),
            );
            assert!(fx_ch.iter().any(|e| matches!(
                e,
                EngineEffect::Push(PushEvent::InboundMessageCommitted { radio_id, .. })
                    if *radio_id == old_rid
            )));
            assert_eq!(
                send_frames(&fx_ch).first().map(|(_, _, b)| b[0]),
                Some(CommandCode::GetMessage.as_byte())
            );
            let _ = ack_all_writes(&mut engine, &fx_ch, clk(1_105 + u64::from(i) * 10, 1));
        }

        let fx_import = rx(&mut engine, g, no_more_messages_frame(), clk(1_300, 1));
        assert_eq!(
            send_frames(&fx_import).first().map(|(_, _, b)| b[0]),
            Some(CommandCode::ImportPrivateKey.as_byte())
        );
        assert_eq!(
            store.pending_identity_import().unwrap(),
            Some((old_rid.0, TEST_CLIENT_PUB))
        );
        let _ = ack_all_writes(&mut engine, &fx_import, clk(1_305, 1));

        let fx_ok = rx(&mut engine, g, ok_frame(), clk(1_310, 1));
        assert_eq!(send_frames(&fx_ok)[0].2[0], CommandCode::AppStart.as_byte());
        let _ = ack_all_writes(&mut engine, &fx_ok, clk(1_315, 1));

        let fx_done = rx(
            &mut engine,
            g,
            self_info_frame(TEST_CLIENT_PUB, "New"),
            clk(1_320, 1),
        );
        assert!(fx_done.iter().any(|e| matches!(
            e,
            EngineEffect::Push(PushEvent::IdentityImportSucceeded {
                radio_id,
                public_key,
                ..
            }) if *radio_id == old_rid && public_key.0 == TEST_CLIENT_PUB
        )));

        let old_peer_id = contact_id_for(&store, old_rid, &pk(0x55));
        let dm_texts: Vec<String> = store
            .fetch_dm_message_window(old_rid.0, old_peer_id, None, 20)
            .unwrap()
            .messages
            .into_iter()
            .map(|m| m.text)
            .collect();
        assert_eq!(dm_texts.len(), 8);
        let old_ch_id = store
            .fetch_channel_by_index(old_rid.0, 0)
            .unwrap()
            .unwrap()
            .id;
        assert_eq!(
            store
                .fetch_channel_message_window(old_rid.0, old_ch_id, None, 20)
                .unwrap()
                .messages
                .len(),
            8
        );
    }

    {
        let old_peer = chat_contact(0x55, "OldPeer", 0, vec![]);
        let (_dir, store, mut engine, g, old_rid) =
            open_ready_engine(14, "v1.19.0", pk(0x11), "Source", &[old_peer]);
        let ghost_rid = uuid(0xE2);
        let ghost_dev = mc1_store::backup::dto::DeviceDto {
            radio_id: ghost_rid,
            public_key: TEST_CLIENT_PUB.to_vec(),
            node_name: "TargetGhost".into(),
            firmware_version: 14,
            firmware_version_string: "v1.19.0".into(),
            manufacturer_name: "Sim".into(),
            build_date: "2026".into(),
            max_contacts: 100,
            max_channels: 8,
            frequency: 915_000,
            bandwidth: 250_000,
            spreading_factor: 10,
            coding_rate: 5,
            tx_power: 20,
            max_tx_power: 22,
            latitude: 0.0,
            longitude: 0.0,
            ble_pin: 0,
            client_repeat: false,
            path_hash_mode: 0,
            default_flood_scope_name: None,
            pre_repeat_frequency: None,
            pre_repeat_bandwidth: None,
            pre_repeat_spreading_factor: None,
            pre_repeat_coding_rate: None,
            manual_add_contacts: false,
            auto_add_config: 0,
            auto_add_max_hops: 0,
            multi_acks: 0,
            telemetry_mode_base: 0,
            telemetry_mode_loc: 0,
            telemetry_mode_env: 0,
            advert_location_policy: 0,
            last_connected_ms: 0,
            last_contact_sync: 0,
            ocv_preset: None,
            applied_radio_preset_id: None,
            custom_ocv_array_string: None,
            endpoints: Vec::new(),
            pairing_state: PairingState::Ghost,
            known_regions: Vec::new(),
            config_updated_at_ms: 0,
            user_updated_at_ms: 0,
        };
        store.save_device(&ghost_dev).unwrap();

        let fx_start = engine
            .step(
                EngineInput::ImportIdentityKey {
                    private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
                },
                clk(2_000, 2),
            )
            .unwrap();
        assert_eq!(
            send_frames(&fx_start)[0].2[0],
            CommandCode::GetMessage.as_byte()
        );
        let _ = ack_all_writes(&mut engine, &fx_start, clk(2_005, 2));

        let peer_prefix: [u8; 6] = pk(0x55)[..6].try_into().unwrap();
        let fx_msg = rx(
            &mut engine,
            g,
            contact_msg_frame(peer_prefix, BASE_UNIX + 50, "source-only-dm"),
            clk(2_010, 2),
        );
        let _ = ack_all_writes(&mut engine, &fx_msg, clk(2_015, 2));

        let old_peer_id = contact_id_for(&store, old_rid, &pk(0x55));
        assert_eq!(
            store
                .fetch_dm_message_window(old_rid.0, old_peer_id, None, 10)
                .unwrap()
                .messages
                .iter()
                .map(|m| m.text.as_str())
                .collect::<Vec<_>>(),
            vec!["source-only-dm"]
        );

        let fx_import = rx(&mut engine, g, no_more_messages_frame(), clk(2_020, 2));
        assert_eq!(
            send_frames(&fx_import)[0].2[0],
            CommandCode::ImportPrivateKey.as_byte()
        );
        let _ = ack_all_writes(&mut engine, &fx_import, clk(2_025, 2));
        let fx_ok = rx(&mut engine, g, ok_frame(), clk(2_030, 2));
        let _ = ack_all_writes(&mut engine, &fx_ok, clk(2_035, 2));
        let fx_done = rx(
            &mut engine,
            g,
            self_info_frame(TEST_CLIENT_PUB, "TargetGhost"),
            clk(2_040, 2),
        );
        let new_rid = fx_done
            .iter()
            .find_map(|e| match e {
                EngineEffect::Push(PushEvent::IdentityImportSucceeded { radio_id, .. }) => {
                    Some(*radio_id)
                }
                _ => None,
            })
            .expect("ghost adoption must commit");
        assert_eq!(new_rid.0, ghost_rid);
        assert!(
            store
                .fetch_last_messages(new_rid.0, &[], 10)
                .unwrap()
                .is_empty(),
            "pre-import source_radio_id frames must never leak into target radio partition"
        );
    }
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
                EngineInput::TransportDisconnected {
                    generation: g,
                    reason: mc1_app::LinkDropReason::ConnectionLost,
                },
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
                EngineInput::TransportDisconnected {
                    generation: g,
                    reason: mc1_app::LinkDropReason::ConnectionLost,
                },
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
            EngineInput::TransportDisconnected {
                generation: g,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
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
            EngineInput::TransportDisconnected {
                generation: g2,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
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
                endpoint: None,
                utc_offset_secs: None,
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
    let fx_si = rx(
        &mut engine,
        g,
        self_info_frame(pk(0x31), "SyncNode"),
        clk(10, 0),
    );
    assert_eq!(
        send_frames(&fx_si)[0].2,
        vec![CommandCode::SetFloodScope.as_byte(), 0]
    );
    let fx_sync = rx(&mut engine, g, ok_frame(), clk(12, 0));
    assert_eq!(
        send_frames(&fx_sync)[0].2[0],
        CommandCode::GetTime.as_byte()
    );
    assert_eq!(engine.active().unwrap().phase(), ConnectionPhase::Syncing);
    let rid = engine.active().unwrap().radio_id().unwrap();

    let fx_begin = engine
        .step(
            EngineInput::BeginRadioErase {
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
                radio_id: rid,
                is_factory_reset: false,
            },
            clk(2_000, 5),
        )
        .unwrap();
    assert!(has_remove_pairing(&fx_begin_ready, Some(rid)));

    let pub_ch_id = store.fetch_channel_by_index(rid.0, 0).unwrap().unwrap().id;
    let fx_enq = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: uuid(0xE9),
                channel_id: pub_ch_id,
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
            .any(
                |(_, _, b)| b.first() == Some(&CommandCode::SetFloodScope.as_byte())
                    || b.first() == Some(&CommandCode::SendChannelMessage.as_byte())
            )
    );
}

#[test]
fn wifi_identity_import_recovers_same_radio_after_link_drop_and_clears_on_rejection() {
    let dir = tempfile::tempdir().unwrap();
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
    let mut engine = AppEngine::new(Arc::clone(&store));
    let ble_addr = BluetoothAddress::CoreBluetoothUuid(uuid(0xA1));
    let wifi_ep = RadioEndpoint::Wifi(WifiEndpoint {
        display_name: Some("DualWiFi".into()),
        host: "192.168.10.5".into(),
        port: 5000,
    });
    let peer = chat_contact(0x77, "Peer", 0xFF, vec![]);

    let connect_and_ready =
        |engine: &mut AppEngine, endpoint: RadioEndpoint, self_pk: [u8; 32], t0: u64, u0: u32| {
            let fx_c = engine
                .step(
                    EngineInput::TransportConnected {
                        endpoint: Some(endpoint),
                        utc_offset_secs: None,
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
            let fx_si = rx(
                engine,
                g,
                self_info_frame(self_pk, "Dual"),
                clk(t0 + 10, u0),
            );
            let fx_hs = if send_frames(&fx_si)
                .iter()
                .any(|(_, _, b)| b.first() == Some(&CommandCode::SetFloodScope.as_byte()))
            {
                rx(engine, g, ok_frame(), clk(t0 + 12, u0))
            } else {
                fx_si
            };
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
        RadioEndpoint::Bluetooth {
            address: ble_addr,
            display_name: Some("DualBLE".into()),
        },
        pk(0x11),
        1_000,
        1,
    );
    let rid = engine.active().unwrap().radio_id().unwrap();
    let cid = contact_id_for(&store, rid, &pk(0x77));
    let fx_dm = enqueue_dm(&mut engine, uuid(0xB1), cid, "history-msg", clk(1_200, 2)).unwrap();
    let _ = ack_all_writes(&mut engine, &fx_dm, clk(1_201, 2));
    let fx_dm2 = rx(&mut engine, g_ble, ok_frame(), clk(1_203, 2));
    let _ = ack_all_writes(&mut engine, &fx_dm2, clk(1_204, 2));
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
            EngineInput::TransportDisconnected {
                generation: g_ble,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clk(1_300, 2),
        )
        .unwrap();

    let g_w1 = connect_and_ready(&mut engine, wifi_ep.clone(), pk(0x11), 2_000, 3);
    let fx_flush1 = engine
        .step(
            EngineInput::ImportIdentityKey {
                private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
            },
            clk(2_200, 4),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_flush1, clk(2_202, 4));
    let fx_imp1 = rx(&mut engine, g_w1, no_more_messages_frame(), clk(2_204, 4));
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

    let g_w2 = connect_and_ready(&mut engine, wifi_ep.clone(), pk(0x11), 4_000, 7);
    let fx_flush2 = engine
        .step(
            EngineInput::ImportIdentityKey {
                private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
            },
            clk(4_200, 8),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_flush2, clk(4_202, 8));
    let fx_imp2 = rx(&mut engine, g_w2, no_more_messages_frame(), clk(4_204, 8));
    let _ = ack_all_writes(&mut engine, &fx_imp2, clk(4_205, 8));
    let _ = engine
        .step(
            EngineInput::TransportDisconnected {
                generation: g_w2,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clk(4_210, 8),
        )
        .unwrap();
    assert_eq!(
        store.pending_identity_import().unwrap(),
        Some((rid.0, TEST_CLIENT_PUB))
    );

    let _ = connect_and_ready(&mut engine, wifi_ep, TEST_CLIENT_PUB, 5_000, 9);
    assert_eq!(store.pending_identity_import().unwrap(), None);
    let active = engine.active().unwrap();
    assert_eq!(active.radio_id(), Some(rid));
    let dev = store.fetch_device_by_radio_id(rid.0).unwrap().unwrap();
    assert_eq!(dev.bluetooth_address(), Some(ble_addr));
    assert_eq!(dev.public_key, TEST_CLIENT_PUB);
    assert_eq!(
        store.fetch_message(uuid(0xB1)).unwrap().unwrap().text,
        "history-msg"
    );
}

#[test]
fn identity_switchover_preflight_rejects_paired_collision_and_allows_ghost_adoption() {
    let dir = tempfile::tempdir().unwrap();
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
    let mut engine = AppEngine::new(Arc::clone(&store));

    let connect_ble =
        |engine: &mut AppEngine, id: [u8; 16], self_pk: [u8; 32], name: &str, t0: u64, u0: u32| {
            let fx_c = engine
                .step(
                    EngineInput::TransportConnected {
                        endpoint: Some(RadioEndpoint::Bluetooth {
                            address: BluetoothAddress::CoreBluetoothUuid(id),
                            display_name: Some(name.into()),
                        }),
                        utc_offset_secs: None,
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
            let fx_si = rx(engine, g, self_info_frame(self_pk, name), clk(t0 + 10, u0));
            let fx_hs = if send_frames(&fx_si)
                .iter()
                .any(|(_, _, b)| b.first() == Some(&CommandCode::SetFloodScope.as_byte()))
            {
                rx(engine, g, ok_frame(), clk(t0 + 12, u0))
            } else {
                fx_si
            };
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
    let g_a = connect_ble(&mut engine, ble_a, TEST_CLIENT_PUB, "RadioA", 1_000, 1);
    let rid_a = engine.active().unwrap().radio_id().unwrap();
    let _ = engine
        .step(
            EngineInput::TransportDisconnected {
                generation: g_a,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clk(1_200, 1),
        )
        .unwrap();

    let ble_b = uuid(0x62);
    let g_b = connect_ble(&mut engine, ble_b, pk(0x22), "RadioB", 2_000, 2);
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
            .any(|(_, _, b)| b.first() == Some(&CommandCode::ImportPrivateKey.as_byte()))
    );
    assert_eq!(store.pending_identity_import().unwrap(), None);
    assert_eq!(engine.active().unwrap().phase(), ConnectionPhase::Ready);

    assert!(store.demote_device_to_ghost(rid_a.0).unwrap());
    let fx_flush = engine
        .step(
            EngineInput::ImportIdentityKey {
                private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
            },
            clk(2_400, 6),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_flush)[0].2[0],
        CommandCode::GetMessage.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_flush, clk(2_402, 6));
    let fx_ok = rx(&mut engine, g_b, no_more_messages_frame(), clk(2_405, 6));
    assert_eq!(
        send_frames(&fx_ok)[0].2[0],
        CommandCode::ImportPrivateKey.as_byte()
    );
    assert_eq!(
        store.pending_identity_import().unwrap(),
        Some((rid_b.0, TEST_CLIENT_PUB))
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
            EngineInput::TransportDisconnected {
                generation: g,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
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
            EngineInput::TransportDisconnected {
                generation: g2,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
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
fn key_bearing_node_config_import_plans_other_params_against_pre_switchover_self_info() {
    let key_hex: String = TEST_CLIENT_PRV.iter().map(|b| format!("{b:02x}")).collect();

    {
        let (_dir, _store, mut engine, g, _rid) =
            open_ready_engine(14, "v1.19.0", pk(0x11), "PreIdentity", &[]);
        let fx_pre = engine
            .step(
                EngineInput::Settings {
                    op_id: RemoteOpId(90),
                    command: SettingsCommand::ApplyOtherParams {
                        intent: OtherParamsIntent {
                            telemetry_mode_base: Some(2),
                            multi_acks: Some(1),
                            ..Default::default()
                        },
                    },
                },
                clk(1_000, 1),
            )
            .unwrap();
        let _ = ack_all_writes(&mut engine, &fx_pre, clk(1_005, 1));
        let _ = rx(&mut engine, g, ok_frame(), clk(1_010, 1));

        let fx_flush = engine
            .step(
                EngineInput::ImportNodeConfig {
                    op_id: RemoteOpId(91),
                    config: Box::new(NodeConfig {
                        private_key: Some(SecretString::new(key_hex.clone())),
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
                clk(2_000, 2),
            )
            .unwrap();
        assert_eq!(
            send_frames(&fx_flush)[0].2[0],
            CommandCode::GetMessage.as_byte()
        );
        let _ = ack_all_writes(&mut engine, &fx_flush, clk(2_002, 2));
        let fx_imp = rx(&mut engine, g, no_more_messages_frame(), clk(2_004, 2));
        assert_eq!(
            send_frames(&fx_imp)[0].2[0],
            CommandCode::ImportPrivateKey.as_byte()
        );
        let _ = ack_all_writes(&mut engine, &fx_imp, clk(2_005, 2));
        let fx_ok = rx(&mut engine, g, ok_frame(), clk(2_010, 2));
        assert_eq!(send_frames(&fx_ok)[0].2[0], CommandCode::AppStart.as_byte());

        let mut post_self = self_info_frame(TEST_CLIENT_PUB, "PostIdentity");
        post_self[44] = 1;
        let fx_tail = rx(&mut engine, g, post_self, clk(2_020, 2));
        assert!(
            !send_frames(&fx_tail)
                .iter()
                .any(|(_, _, b)| b.first() == Some(&CommandCode::SetOtherParams.as_byte())),
            "SetOtherParams must be skipped when pre-switchover prefs already match"
        );
    }

    {
        let (_dir, _store, mut engine, g, _rid) =
            open_ready_engine(14, "v1.19.0", pk(0x12), "PreDiff", &[]);
        let fx_flush = engine
            .step(
                EngineInput::ImportNodeConfig {
                    op_id: RemoteOpId(92),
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
                clk(3_000, 3),
            )
            .unwrap();
        let _ = ack_all_writes(&mut engine, &fx_flush, clk(3_002, 3));
        let fx_imp = rx(&mut engine, g, no_more_messages_frame(), clk(3_004, 3));
        let _ = ack_all_writes(&mut engine, &fx_imp, clk(3_005, 3));
        let _ = rx(&mut engine, g, ok_frame(), clk(3_010, 3));
        let fx_tail = rx(
            &mut engine,
            g,
            self_info_frame(TEST_CLIENT_PUB, "PostDiff"),
            clk(3_020, 3),
        );
        let set_other = send_frames(&fx_tail)
            .into_iter()
            .find(|(_, _, b)| b.first() == Some(&CommandCode::SetOtherParams.as_byte()))
            .expect("SetOtherParams must run after switchover when pre-switchover prefs differ")
            .2;
        assert_eq!(
            set_other,
            vec![CommandCode::SetOtherParams.as_byte(), 0, 0, 0, 1]
        );
    }
}

#[test]
fn private_key_single_owner_background_clear_and_disconnect_retains_sent_dm() {
    use crate::common::raw::{
        FIXED_EPOCH, ack_writes, clock, drive_to_ready_with, ed25519_public_key_from_expanded,
        make_clamped_key64, mesh_contact_for, message_sent_frame, open_engine, rx as raw_rx,
        rx_log_frame, seed_device, seed_uuid, test_encrypt_dm_with_shared_secret, tick,
    };
    use mc1_app::{EngineClock, EngineEffect, EngineInput};
    use mc1_codecs::{LinkGeneration, MonotonicMillis};
    use mc1_store::backup::dto::{DmDeliveryStatus, MessageStatus};
    use mc1_store::store::diagnostics::{
        DECRYPT_STATUS_DM_NO_MATCHING_KEY, DECRYPT_STATUS_SUCCESS,
    };
    use meshcore::{
        ContactType, ExpandedPrivateKey, MeshContact, PayloadType, RouteType,
        ed25519_public_to_x25519, x25519_diffie_hellman,
    };

    fn dm_pkt(self_priv: &ExpandedPrivateKey, sender_pk: [u8; 32], ts: u32, text: &str) -> Vec<u8> {
        let sx = ed25519_public_to_x25519(&sender_pk).unwrap();
        let shared = x25519_diffie_hellman(&self_priv.x25519_secret(), &sx).unwrap();
        let payload = test_encrypt_dm_with_shared_secret(
            ed25519_public_key_from_expanded(self_priv.as_bytes())[0],
            sender_pk[0],
            ts,
            0,
            None,
            text,
            &shared,
        );
        let hdr = (RouteType::Direct.as_byte() & 0x03)
            | ((PayloadType::TextMessage.as_byte() & 0x0F) << 2);
        [&[hdr, 0][..], &payload].concat()
    }

    fn connect(
        e: &mut AppEngine,
        pk: [u8; 32],
        priv_k: Option<[u8; 64]>,
        cs: &[MeshContact],
        clk: EngineClock,
    ) -> (LinkGeneration, EngineClock) {
        let chs = [(0u8, "Public".into(), [0x11; 16])];
        let (g, cur, _, _) =
            drive_to_ready_with(e, pk, "EdgeRadio", 12, "RAK 4631", priv_k, cs, &chs, clk);
        (g, cur)
    }

    let (_d, store, mut e) = open_engine();
    let (rid, raw) = (seed_uuid(7102), make_clamped_key64(0x5A));
    let pk_exp = ExpandedPrivateKey::from_slice(&raw).unwrap();
    let (self_pk, sender_pk) = (
        ed25519_public_key_from_expanded(pk_exp.as_bytes()),
        ed25519_public_key_from_expanded(&make_clamped_key64(0x6B)),
    );
    store
        .save_device(&seed_device(rid, self_pk, "EdgeRadio"))
        .unwrap();
    let contact = mesh_contact_for(sender_pk, "Sender", ContactType::Chat, 0xFF, Vec::new(), 0);

    let (g, mut clk) = connect(&mut e, self_pk, Some(raw), &[contact], clock(1_000, 100));
    let dm_fg = dm_pkt(&pk_exp, sender_pk, FIXED_EPOCH + 101, "fg dm");
    let _ = raw_rx(&mut e, g, rx_log_frame(14, -75, &dm_fg), clk);

    assert!(
        e.step(EngineInput::AppDidEnterBackground, clk)
            .unwrap()
            .contains(&EngineEffect::Transport(
                mc1_app::TransportDirective::PrepareForBackground
            ))
    );
    assert_eq!(e.next_deadline(), None);
    clk.monotonic = MonotonicMillis(clk.monotonic.0 + 200);
    let _ = e
        .step(
            EngineInput::AppWillEnterForeground {
                utc_offset_secs: None,
            },
            clk,
        )
        .unwrap();
    assert_eq!(e.next_deadline(), None);
    let _ = tick(&mut e, clk);
    assert_eq!(
        store
            .fetch_rx_log_entries(rid, 10)
            .unwrap()
            .iter()
            .find(|x| x.raw_payload == dm_fg)
            .unwrap()
            .decrypt_status,
        DECRYPT_STATUS_SUCCESS
    );

    let (cid, dm_id) = (
        store.fetch_contacts_without_avatars(rid).unwrap()[0].id,
        seed_uuid(7120),
    );
    let inp = EngineInput::EnqueueDirectMessage {
        message_id: dm_id,
        contact_id: cid,
        text: "retain on disc".into(),
        text_type: 0,
        reply_to_id: None,
        is_resend: false,
        is_single_attempt: true,
    };
    let out = e.step(inp, clk).unwrap();
    let _ = ack_writes(&mut e, &out, clk);
    let _ = raw_rx(
        &mut e,
        g,
        message_sent_frame(0, [0x11, 0x22, 0x33, 0x44], 1_000),
        clk,
    );
    assert_eq!(
        store.fetch_message(dm_id).unwrap().unwrap().status,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Sent)
    );

    let _ = raw_rx(
        &mut e,
        g,
        rx_log_frame(10, -88, &[0x15, 0x00, 0xAA, 0xBB]),
        clk,
    );
    let disk_rx = || store.fetch_rx_log_entries(rid, 100).unwrap().len();
    assert_eq!(disk_rx(), 2);
    let _ = e
        .step(
            EngineInput::TransportDisconnected {
                generation: g,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clk,
        )
        .unwrap();
    assert!(
        e.active().is_none()
            && store.fetch_message(dm_id).unwrap().unwrap().status
                == MessageStatus::DmOutgoing(DmDeliveryStatus::Sent)
            && store.fetch_pending_sends_for_message(dm_id).unwrap().len() == 1
            && disk_rx() == 2
    );

    let (g2, clk2) = connect(
        &mut e,
        self_pk,
        None,
        &[],
        clock(clk.monotonic.0 + 1_000, 105),
    );
    let dm_nk = dm_pkt(&pk_exp, sender_pk, FIXED_EPOCH + 106, "no key");
    let _ = raw_rx(&mut e, g2, rx_log_frame(14, -75, &dm_nk), clk2);
    let _ = tick(&mut e, clk2);
    assert_eq!(
        store
            .fetch_rx_log_entries(rid, 10)
            .unwrap()
            .into_iter()
            .find(|x| x.raw_payload == dm_nk)
            .unwrap()
            .decrypt_status,
        DECRYPT_STATUS_DM_NO_MATCHING_KEY
    );
}
