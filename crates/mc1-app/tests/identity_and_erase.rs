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
fn identity_switchover_drains_200_frames_and_caps_at_512() {
    let run_drain = |frame_count: u32, expect_cap: bool| {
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
        for i in 0..frame_count {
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
            if !expect_cap || i + 1 < frame_count {
                assert_eq!(
                    send_frames(&fx_stale).first().map(|(_, _, b)| b[0]),
                    Some(CommandCode::GetMessage.as_byte())
                );
            }
            last_fx = fx_stale;
        }
        if !expect_cap {
            last_fx = rx(
                &mut engine,
                g,
                no_more_messages_frame(),
                clk(1_040 + u64::from(frame_count) * 5, 1),
            );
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
            .expect("IdentityImportSucceeded must commit after draining offline queue");
        let old_peer_id = contact_id_for(&store, old_rid, &pk(0x55));
        assert!(
            store
                .fetch_messages_for_contact(old_peer_id, 10, 0)
                .unwrap()
                .is_empty()
        );
        assert!(
            store
                .fetch_last_messages(new_rid.0, &[], 10)
                .unwrap()
                .is_empty()
        );
    };

    run_drain(200, false);
    run_drain(512, true);
}

#[test]
fn waiting_contact_quiet_disables_auto_fetch_and_preserves_offline_queue_on_disabled_import() {
    let arm_quiet_switchover = |seed: u8| {
        let (_dir, store, mut engine, g, rid) =
            open_ready_engine(14, "v1.19.0", pk(seed), "QuietRadio", &[]);
        let fx_add = engine
            .step(
                EngineInput::AddContact {
                    op_id: RemoteOpId(300),
                    contact: Box::new(chat_contact(0x5E, "PeerE", 0xFF, vec![])),
                },
                clk(10_000, 10),
            )
            .unwrap();
        let _ = ack_all_writes(&mut engine, &fx_add, clk(10_005, 10));
        let _ = rx(&mut engine, g, ok_frame(), clk(12_000, 12));

        let fx_sw = engine
            .step(
                EngineInput::ImportIdentityKey {
                    private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
                },
                clk(13_000, 13),
            )
            .unwrap();
        assert!(send_frames(&fx_sw).is_empty());
        assert_eq!(engine.active().unwrap().phase(), ConnectionPhase::Retiring);
        assert_eq!(
            engine.next_deadline(),
            Some(mc1_codecs::MonotonicMillis(17_500))
        );

        let fx_push = rx(
            &mut engine,
            g,
            vec![ResponseCode::MessagesWaiting.as_byte()],
            clk(14_000, 14),
        );
        assert!(
            !send_frames(&fx_push)
                .iter()
                .any(|(_, _, b)| b.first() == Some(&CommandCode::GetMessage.as_byte())),
            "WaitingContactQuiet must disable auto_fetch so 0x83 emits zero GetMessage frames"
        );
        (_dir, store, engine, g, rid)
    };

    {
        let (_dir, store, mut engine, g, _rid) = arm_quiet_switchover(0x71);
        let fx_due = engine.step(EngineInput::Tick, clk(17_500, 17)).unwrap();
        let due_frames = send_frames(&fx_due);
        assert_eq!(due_frames.len(), 1);
        assert_eq!(due_frames[0].2[0], CommandCode::ImportPrivateKey.as_byte());
        let _ = ack_all_writes(&mut engine, &fx_due, clk(17_505, 17));

        let fx_disabled = rx(
            &mut engine,
            g,
            vec![ResponseCode::Disabled.as_byte()],
            clk(17_510, 17),
        );
        assert!(fx_disabled.iter().any(|e| matches!(
            e,
            EngineEffect::Push(PushEvent::IdentityImportFailed(
                IdentityReceiptFailure::FeatureDisabled
            ))
        )));
        assert!(
            !send_frames(&fx_disabled)
                .iter()
                .any(|(_, _, b)| b.first() == Some(&CommandCode::GetMessage.as_byte())),
            "rejected import must leave offline_queue untouched on the radio"
        );
        assert!(engine.active().is_none());
        assert_eq!(store.pending_identity_import().unwrap(), None);
    }

    {
        let (_dir, _store, mut engine, g, _rid) = arm_quiet_switchover(0x72);
        let fx_due = engine.step(EngineInput::Tick, clk(17_500, 17)).unwrap();
        assert_eq!(
            send_frames(&fx_due)[0].2[0],
            CommandCode::ImportPrivateKey.as_byte()
        );
        let _ = ack_all_writes(&mut engine, &fx_due, clk(17_505, 17));

        let fx_ok = rx(&mut engine, g, ok_frame(), clk(17_510, 17));
        assert_eq!(send_frames(&fx_ok)[0].2[0], CommandCode::AppStart.as_byte());
        let _ = ack_all_writes(&mut engine, &fx_ok, clk(17_515, 17));

        let fx_info = rx(
            &mut engine,
            g,
            self_info_frame(TEST_CLIENT_PUB, "NewQuiet"),
            clk(17_520, 17),
        );
        assert_eq!(
            send_frames(&fx_info).first().map(|(_, _, b)| b[0]),
            Some(CommandCode::GetMessage.as_byte()),
            "DrainingOfflineQueue must issue GetMessage only after SelfInfo confirms switchover"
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

    let g_w2 = connect_and_ready(&mut engine, uuid(0xA4), wifi_ep.clone(), pk(0x11), 4_000, 7);
    let fx_imp2 = engine
        .step(
            EngineInput::ImportIdentityKey {
                private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
            },
            clk(4_200, 8),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_imp2, clk(4_205, 8));
    let _ = engine
        .step(
            EngineInput::TransportDisconnected { generation: g_w2 },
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
fn identity_switchover_preflight_rejects_paired_collision_and_allows_ghost_adoption() {
    let dir = tempfile::tempdir().unwrap();
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
    let mut engine = AppEngine::new(Arc::clone(&store));

    let connect_ble =
        |engine: &mut AppEngine, id: [u8; 16], self_pk: [u8; 32], name: &str, t0: u64, u0: u32| {
            let fx_c = engine
                .step(
                    EngineInput::TransportConnected {
                        transport_id: DeviceId(id),
                        connection_method: Some(ConnectionMethodDto::Bluetooth {
                            display_name: Some(name.into()),
                            peripheral_uuid: id,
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
    let _ = engine
        .step(
            EngineInput::TransportDisconnected { generation: g_a },
            clk(1_200, 1),
        )
        .unwrap();

    let ble_b = uuid(0x62);
    let _ = connect_ble(&mut engine, ble_b, pk(0x22), "RadioB", 2_000, 2);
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

    assert!(store.demote_device_to_ghost(ble_a).unwrap().is_some());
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
fn waiting_contact_quiet_cancel_resumes_ready_and_elapsed_window_dispatches_import() {
    let (_dir, store, mut engine, g, rid) =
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
    assert!(send_frames(&fx_cfg).is_empty());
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
    assert!(
        !fx_cancel.iter().any(|e| matches!(
            e,
            EngineEffect::Transport(mc1_app::TransportDirective::TransportClose { .. })
        )),
        "cancelling during WaitingContactQuiet must not tear down BLE/WiFi"
    );
    assert_eq!(engine.active().unwrap().phase(), ConnectionPhase::Syncing);
    assert_eq!(store.pending_identity_import().unwrap(), None);
    let _ = drive_sync_to_ready(
        &mut engine,
        g,
        fx_cancel,
        &[],
        &[(0, "Public", [0x11; 16])],
        14_010,
        14,
    );
    assert_eq!(engine.active().unwrap().phase(), ConnectionPhase::Ready);

    let fx_bat = engine
        .step(
            EngineInput::SimpleRadioCommand {
                op_id: RemoteOpId(82),
                op: SimpleRadioOp::GetBattery,
            },
            clk(14_100, 14),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_bat)[0].2[0],
        CommandCode::GetBattery.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_bat, clk(14_105, 14));
    let _ = rx(
        &mut engine,
        g,
        vec![ResponseCode::Battery.as_byte(), 0x88, 0x13],
        clk(14_110, 14),
    );

    let fx_sw = engine
        .step(
            EngineInput::ImportIdentityKey {
                private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
            },
            clk(16_000, 16),
        )
        .unwrap();
    assert!(send_frames(&fx_sw).is_empty());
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
            .any(|(_, _, b)| b.first() == Some(&CommandCode::ImportPrivateKey.as_byte()))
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

        let fx_imp = engine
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
            send_frames(&fx_imp)[0].2[0],
            CommandCode::ImportPrivateKey.as_byte()
        );
        let _ = ack_all_writes(&mut engine, &fx_imp, clk(2_005, 2));
        let fx_ok = rx(&mut engine, g, ok_frame(), clk(2_010, 2));
        assert_eq!(send_frames(&fx_ok)[0].2[0], CommandCode::AppStart.as_byte());

        let mut post_self = self_info_frame(TEST_CLIENT_PUB, "PostIdentity");
        post_self[44] = 1;
        let _ = rx(&mut engine, g, post_self, clk(2_020, 2));
        let fx_tail = rx(&mut engine, g, no_more_messages_frame(), clk(2_030, 2));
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
        let fx_imp = engine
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
        let _ = ack_all_writes(&mut engine, &fx_imp, clk(3_005, 3));
        let _ = rx(&mut engine, g, ok_frame(), clk(3_010, 3));
        let _ = rx(
            &mut engine,
            g,
            self_info_frame(TEST_CLIENT_PUB, "PostDiff"),
            clk(3_020, 3),
        );
        let fx_tail = rx(&mut engine, g, no_more_messages_frame(), clk(3_030, 3));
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
fn waiting_contact_quiet_cancels_on_erase_and_pumps_queued_sends_on_cancel_or_lock() {
    let key_hex: String = TEST_CLIENT_PRV.iter().map(|b| format!("{b:02x}")).collect();
    let start_quiet = |engine: &mut AppEngine, op_id: u64, node_cfg: bool| {
        let inp = if node_cfg {
            EngineInput::ImportNodeConfig {
                op_id: RemoteOpId(op_id),
                config: Box::new(NodeConfig {
                    private_key: Some(SecretString::new(key_hex.clone())),
                    ..Default::default()
                }),
                sections: ConfigSections {
                    node_identity: true,
                    ..Default::default()
                },
            }
        } else {
            EngineInput::ImportIdentityKey {
                private_key: PrivateKeyBytes(TEST_CLIENT_PRV),
            }
        };
        engine.step(inp, clk(13_000, 13)).unwrap()
    };
    let arm_contact = |engine: &mut AppEngine, g, op_id: u64, seed: u8| {
        let fx = engine
            .step(
                EngineInput::AddContact {
                    op_id: RemoteOpId(op_id),
                    contact: Box::new(chat_contact(seed, "Peer", 0xFF, vec![])),
                },
                clk(10_000, 10),
            )
            .unwrap();
        let _ = ack_all_writes(engine, &fx, clk(10_005, 10));
        let _ = rx(engine, g, ok_frame(), clk(12_000, 12));
    };

    for owned in [true, false] {
        let (_dir, store, mut engine, g, rid) =
            open_ready_engine(14, "v1.19.0", pk(0x11), "EraseQuiet", &[]);
        let dev_id = engine.active().unwrap().device_id().unwrap();
        arm_contact(&mut engine, g, 200, 0x5C);
        assert!(send_frames(&start_quiet(&mut engine, 201, owned)).is_empty());
        assert_eq!(engine.active().unwrap().phase(), ConnectionPhase::Retiring);
        assert_eq!(
            engine.next_deadline(),
            Some(mc1_codecs::MonotonicMillis(17_500))
        );

        let fx_erase = engine
            .step(
                EngineInput::BeginRadioErase {
                    device_id: dev_id,
                    radio_id: rid,
                    is_factory_reset: false,
                },
                clk(14_000, 14),
            )
            .unwrap();
        assert_eq!(engine.active().unwrap().phase(), ConnectionPhase::Syncing);
        assert_eq!(
            fx_erase
                .iter()
                .filter(|e| matches!(e, EngineEffect::Push(PushEvent::IdentityImportFailed(_))))
                .count(),
            usize::from(!owned)
        );
        assert_eq!(
            fx_erase.iter().any(|e| matches!(
                e,
                EngineEffect::Op(OpCompletion::NodeConfigImported {
                    op_id: RemoteOpId(201),
                    result: Err(OpError::Cancelled)
                })
            )),
            owned
        );

        let fx_erase_cancel = engine
            .step(
                EngineInput::PairingRemoved {
                    radio_id: rid,
                    outcome: PairingOutcome::Cancelled,
                },
                clk(14_500, 14),
            )
            .unwrap();
        let _ = drive_sync_to_ready(
            &mut engine,
            g,
            fx_erase_cancel,
            &[],
            &[(0, "Public", [0x11; 16])],
            14_510,
            14,
        );
        let fx_tick = engine.step(EngineInput::Tick, clk(18_000, 18)).unwrap();
        assert!(
            !send_frames(&fx_tick)
                .iter()
                .any(|(_, _, b)| b.first() == Some(&CommandCode::ImportPrivateKey.as_byte()))
        );
        assert_eq!(store.pending_identity_import().unwrap(), None);
    }

    for via_lock in [false, true] {
        let (_dir, _store, mut engine, g, _rid) =
            open_ready_engine(14, "v1.19.0", pk(0x13), "PumpQuiet", &[]);
        arm_contact(&mut engine, g, 210, 0x5D);
        let enq_ch = |e: &mut AppEngine, id: u8, text: &str, t: u64| {
            e.step(
                EngineInput::EnqueueChannelMessage {
                    message_id: uuid(id),
                    channel_index: 0,
                    text: text.into(),
                    text_type: 0,
                    is_resend: false,
                    force_group_text: false,
                },
                clk(t, 12),
            )
            .unwrap()
        };
        let fx_ch1 = enq_ch(&mut engine, 0xB1, "first", 12_500);
        assert_eq!(
            send_frames(&fx_ch1)[0].2[0],
            CommandCode::SendChannelMessage.as_byte()
        );
        let _ = ack_all_writes(&mut engine, &fx_ch1, clk(12_505, 12));
        assert!(send_frames(&enq_ch(&mut engine, 0xB2, "queued", 12_600)).is_empty());

        let _ = start_quiet(&mut engine, 211, !via_lock);
        assert_eq!(engine.active().unwrap().phase(), ConnectionPhase::Retiring);
        assert!(send_frames(&rx(&mut engine, g, ok_frame(), clk(13_100, 13))).is_empty());

        let resume = if via_lock {
            EngineInput::ProtectedDataWillBecomeUnavailable
        } else {
            EngineInput::CancelEngineOp {
                op_id: RemoteOpId(211),
            }
        };
        let fx_resume = engine.step(resume, clk(13_200, 13)).unwrap();
        if via_lock {
            assert!(fx_resume.iter().any(|e| matches!(
                e,
                EngineEffect::Push(PushEvent::IdentityImportFailed(
                    IdentityReceiptFailure::IdentityImportFailed
                ))
            )));
            assert!(fx_resume.iter().any(|e| matches!(
                e,
                EngineEffect::Transport(mc1_app::TransportDirective::TransportClose { .. })
            )));
            assert!(engine.active().is_none());
        } else {
            assert_eq!(engine.active().unwrap().phase(), ConnectionPhase::Syncing);
            let fx_ready = drive_sync_to_ready(
                &mut engine,
                g,
                fx_resume,
                &[],
                &[(0, "Public", [0x11; 16])],
                13_210,
                13,
            );
            assert_eq!(engine.active().unwrap().phase(), ConnectionPhase::Ready);
            assert!(
                send_frames(&fx_ready)
                    .iter()
                    .any(|(_, _, b)| b.first() == Some(&CommandCode::SendChannelMessage.as_byte()))
            );
        }
    }
}
