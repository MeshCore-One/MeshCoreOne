mod common;

use common::*;
use mc1_app::{
    OpError, ParsedDefaultScope, RadioField, TraceExecutionMode, TraceExecutionOutput,
    WiFiCredentialsError, WriteOutcome,
};
use mc1_codecs::{ChannelId, ChannelSecret16};
use mc1_ffi::error::FfiError;
use mc1_ffi::events::*;
use mc1_ffi::mutations::{
    DirectOrChannelTarget, EngineStoreMutation, FfiConversationMutationKey, PureStoreMutation,
};
use mc1_ffi::ops::*;
use mc1_ffi::queries::*;
use mc1_ffi::runtime::{FfiCancelToken, Mc1Runtime};
use mc1_ffi::{decode_message_packet_path, decode_outbound_route, validate_radio_params};
use mc1_store::backup::dto::{
    BluetoothAddress, ContactNodeType, PairingState, RadioEndpoint, WifiEndpoint,
};
use mc1_store::db::{SqliteStore, StoragePaths};
use mc1_store::store::{MeshNodePrefixMatch, MeshNodeSource};
use mc1_store::{ChannelKind, FloodScope};
use meshcore::{
    CommandCode, ContactFlags, ContactType, MeshContact, MeshPath, OutboundRoute, PacketPath,
    RoutingHashWidth, TraceHashWidth, TraceHopEntry,
};
use std::sync::Arc;

#[test]
fn ffi_radio_write_validation_apply_preset_and_drop_cancel() {
    validate_radio_params(910_525, 62_500, 7, 5, Some(20), 22).unwrap();
    assert!(matches!(
        validate_radio_params(100, 62_500, 7, 5, Some(20), 22),
        Err(FfiError::Op {
            error: OpError::InvalidRadioSettings {
                field: RadioField::Frequency
            }
        })
    ));

    let env = TestEnv::open();
    let r = env.connect([5; 16], [0x55; 32], "Delta", 4);
    env.clear();

    assert!(matches!(
        block_on(
            env.rt.apply_radio_write(
                FfiRadioWrite::AddContact {
                    contact: MeshContact {
                        public_key: pk(0x98),
                        contact_type: ContactType::Unknown(0xFF),
                        flags: ContactFlags(0),
                        out_path: MeshPath::flood(),
                        advertised_name: "BadType".into(),
                        last_advertisement_secs: 0,
                        latitude_e6: 0,
                        longitude_e6: 0,
                        last_modified_secs: 0,
                    }
                    .into(),
                },
                clk(5_010, UNIX + 1004),
            )
        ),
        Err(FfiError::InvalidArgument { .. })
    ));
    assert!(matches!(
        block_on(env.rt.request_remote_status(
            FfiRemoteTarget {
                public_key: pubkey(0x99),
                is_background: false,
                allow_flood_fallback: false,
            },
            Some(0xFF),
            clk(5_011, UNIX + 1004),
            None,
        )),
        Err(FfiError::InvalidArgument { .. })
    ));
    assert!(matches!(
        block_on(env.rt.apply_radio_write(
            FfiRadioWrite::ApplyRadioPreset {
                preset_id: "unknown-preset".into(),
            },
            clk(5_012, UNIX + 1004),
        )),
        Err(FfiError::Op {
            error: OpError::InvalidInput
        })
    ));

    let apply_h = env.spawn_op(|rt| async move {
        rt.apply_radio_write(
            FfiRadioWrite::ApplyRadioPreset {
                preset_id: "ca".into(),
            },
            clk(5_020, UNIX + 1005),
        )
        .await
    });
    env.reply(
        Some(CommandCode::SetRadio),
        vec![ok_frame()],
        5_025,
        UNIX + 1005,
    );
    let (_, _, hash_frame) = env.reply(
        Some(CommandCode::SetPathHashMode),
        vec![ok_frame()],
        5_035,
        UNIX + 1005,
    );
    assert_eq!(
        hash_frame,
        vec![CommandCode::SetPathHashMode.as_byte(), 0, 2]
    );
    apply_h.join().unwrap().expect("apply preset");
    let dev = env
        .rt
        .fetch_device(FfiDeviceQuery::ByRadioId {
            radio_id: r.radio_id,
        })
        .unwrap()
        .unwrap();
    assert_eq!(dev.applied_radio_preset_id.as_deref(), Some("ca"));
    assert_eq!(dev.path_hash_mode, 2);

    {
        let mut fut =
            Box::pin(
                env.rt
                    .discover_regions(vec!["us".into()], 77, clk(5_080, UNIX + 1007), None),
            );
        let waker = std::task::Waker::noop();
        let mut cx = std::task::Context::from_waker(waker);
        assert!(fut.as_mut().poll(&mut cx).is_pending());
        let (dg, dw, _) = env.wait_send(None);
        drop(fut);
        let cancel = env.obs.wait_transport(
            |e| matches!(e, TransportDirective::CancelWrite { generation, write_id } if generation.0 == dg && write_id.0 == dw),
        );
        assert!(cancel.is_some());
        env.rt
            .write_completed(
                dg,
                dw,
                WriteOutcome::CancelledBeforeSubmit,
                clk(5_082, UNIX + 1007),
            )
            .unwrap();
    }
    let follow_time = env
        .run_async(
            |rt| async move { rt.get_time(clk(5_085, UNIX + 1007)).await },
            vec![[&[9u8][..], &(UNIX + 2000).to_le_bytes()].concat()],
            5_088,
            UNIX + 1007,
        )
        .expect("follow-up time after drop cancel");
    assert_eq!(follow_time, UNIX + 2000);
    env.rt.shutdown();
}

#[test]
fn remove_bluetooth_method_keeps_active_wifi_and_ignores_ble_only_devices() {
    let (_tmp, db, st) = temp_paths();
    let (dual_radio, dual_ble, ble_radio, ble_addr) = (
        rid(0xD2),
        BluetoothAddress::CoreBluetoothUuid(id(0xD4)),
        rid(0xE2),
        BluetoothAddress::BleMac([0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0xFF]),
    );
    let wifi = RadioEndpoint::Wifi(WifiEndpoint {
        display_name: Some("Dual-WiFi".into()),
        host: "192.168.1.40".into(),
        port: 5000,
    });
    let mk = |r, p, n: &str, m| {
        let mut x = device_dto(r, pk(p), n);
        x.firmware_version_string = "1.14.0".into();
        x.max_contacts = 50;
        x.ble_pin = 0;
        x.pairing_state = PairingState::Paired;
        x.endpoints = m;
        x
    };
    let store = SqliteStore::open(StoragePaths::new(db.clone(), st.clone())).unwrap();
    store
        .save_device(&mk(
            dual_radio,
            0xD3,
            "DualEsp32",
            vec![
                RadioEndpoint::Bluetooth {
                    address: dual_ble,
                    display_name: Some("Dual-BLE".into()),
                },
                wifi.clone(),
            ],
        ))
        .unwrap();
    store
        .save_device(&mk(
            ble_radio,
            0xE3,
            "BleOnly",
            vec![RadioEndpoint::Bluetooth {
                address: ble_addr,
                display_name: Some("Only-BLE".into()),
            }],
        ))
        .unwrap();
    drop(store);

    let obs = TestObserver::new();
    let rt =
        Mc1Runtime::open(db, st, Arc::clone(&obs) as _, TestSecretStore::new(), false).unwrap();
    assert_eq!(
        rt.fetch_device(FfiDeviceQuery::ByBluetoothAddress { address: ble_addr })
            .unwrap()
            .expect("device by BLE MAC")
            .radio_id,
        ble_radio.0
    );
    assert!(
        rt.transport_connected(Some(wifi), None, 1_000, UNIX + 10)
            .unwrap()
            > 0
    );
    assert!(
        obs.wait_for(|e| matches!(
            e,
            PushEvent::ConnectionStateChanged(EngineConnectionState::Handshaking { .. })
        ))
        .is_some()
    );
    let _ = obs.drain();
    let _ = obs.batches();

    let upd = rt.remove_bluetooth_method(dual_ble).unwrap().unwrap();
    assert!(upd.radio_id == dual_radio.0 && upd.endpoints.len() == 1);
    assert!(matches!(
        &upd.endpoints[0],
        RadioEndpoint::Wifi(WifiEndpoint {
            host,
            port: 5000,
            ..
        }) if host == "192.168.1.40"
    ));
    assert!(
        obs.wait_dirty_scopes(|bits| bits & (DIRTY_DEV | DIRTY_SET) == (DIRTY_DEV | DIRTY_SET))
            .is_some()
    );
    assert!(!obs.drain().iter().any(|e| matches!(
        e,
        PushEvent::ConnectionStateChanged(EngineConnectionState::Disconnected { .. })
    )));
    assert!(
        !obs.drain_transport()
            .iter()
            .any(|e| matches!(e, TransportDirective::TransportClose { .. }))
    );
    assert!(
        obs.batches()
            .iter()
            .any(|b| b.dirty_scopes_bits & (DIRTY_DEV | DIRTY_SET) == (DIRTY_DEV | DIRTY_SET))
    );
    assert_eq!(rt.remove_bluetooth_method(ble_addr).unwrap(), None);
    assert_eq!(
        rt.fetch_devices()
            .unwrap()
            .into_iter()
            .find(|d| d.radio_id == ble_radio.0)
            .unwrap()
            .endpoints
            .len(),
        1
    );
    rt.shutdown();
}

#[test]
fn prepare_channel_message_ffi_enforces_fw_capability_and_byte_limits() {
    let (_tmp, db, st) = temp_paths();
    let (ra, rb) = (rid(0x11), rid(0x22));
    let paths = StoragePaths::new(db, st);
    let store = Arc::new(SqliteStore::open(paths.clone()).unwrap());
    let mut old_dev = device_dto(ra, pk(0xAA), "OldRadio");
    old_dev.firmware_version = 10;
    let mut new_dev = device_dto(rb, pk(0xBB), "NewRadio");
    new_dev.firmware_version = 11;
    store.save_device(&old_dev).unwrap();
    store.save_device(&new_dev).unwrap();
    let rt = mc1_ffi::runtime::open_runtime_with_store(
        store,
        paths,
        TestObserver::new(),
        TestSecretStore::new(),
    );

    assert!(matches!(
        rt.prepare_channel_message(ra, "im4:AB".into(), false, None),
        Err(FfiError::ChannelDataUnsupported)
    ));
    let exact_old = rt
        .prepare_channel_message(ra, "x".repeat(129), false, None)
        .unwrap();
    assert_eq!(exact_old.wire_byte_count, 129);
    assert_eq!(exact_old.max_wire_bytes, 129);
    assert!(exact_old.force_group_text);
    assert!(matches!(
        rt.prepare_channel_message(ra, "x".repeat(130), false, None),
        Err(FfiError::MessageTooLong {
            max: 129,
            actual: 130
        })
    ));

    let valid_v4 = format!("im4:{}", mc1_codecs::media::encode_base91(&[0u8; 4]));
    let ok_new = rt
        .prepare_channel_message(rb, valid_v4.clone(), false, None)
        .unwrap();
    assert!(!ok_new.force_group_text);
    assert_eq!(ok_new.sender_node_name.as_deref(), Some("NewRadio"));
    assert_eq!(ok_new.max_wire_bytes, 165);

    let ok_override = rt
        .prepare_channel_message(rb, valid_v4, false, Some("OldStoredName".into()))
        .unwrap();
    assert!(!ok_override.force_group_text);
    assert_eq!(
        ok_override.sender_node_name.as_deref(),
        Some("OldStoredName")
    );

    let mut big_v4_body = vec![0u8, 0, 0, 0, 1, 0x9C, 0x01];
    big_v4_body.extend(std::iter::repeat_n(b't', 156));
    let big_new = format!("im4:{}", mc1_codecs::media::encode_base91(&big_v4_body));
    assert!(matches!(
        rt.prepare_channel_message(rb, big_new, false, None),
        Err(FfiError::MessageTooLong { max: 165, actual }) if actual > 165
    ));
    rt.shutdown();
}

#[test]
fn stateless_codec_dedup_envelope_and_sensor_exports_round_trip() {
    assert_eq!(
        mc1_ffi::room_message_dedup_key(100, vec![0xAA, 0xBB], "hi".into()),
        mc1_codecs::dedup::room_message_dedup_key(100, &[0xAA, 0xBB], "hi")
    );
    let target = mc1_ffi::channel_reaction_target_for_transport(
        mc1_codecs::media::MessageTransport::Text,
        Some(cid(0x01)),
        true,
        "hello".into(),
        100,
        None,
        Some("Alice".into()),
        None,
        None,
    )
    .expect("reaction target");
    assert_eq!(target.sender_name, "Alice");
    let parsed_summary = mc1_ffi::parse_reaction_summary("👍:2,❤️:1".into());
    assert_eq!(
        parsed_summary,
        vec![
            FfiReactionSummary {
                emoji: "👍".into(),
                count: 2
            },
            FfiReactionSummary {
                emoji: "❤️".into(),
                count: 1
            },
        ]
    );

    assert_eq!(
        mc1_ffi::display_owner_info("Alice|Ops\r\nTeam".into()),
        "Alice\nOps\nTeam"
    );
    assert_eq!(
        mc1_ffi::wire_owner_info("Alice\nOps\r\nTeam".into()),
        "Alice|Ops|Team"
    );
    assert!(matches!(
        mc1_ffi::encode_outbound_frame(vec![0x01; 177]),
        Err(FfiError::FrameTooLarge {
            max: 176,
            actual: 177
        })
    ));
    let limits = mc1_ffi::remote_node_settings_limits();
    assert_eq!(limits.owner_info_max_length, 119);
    assert_eq!(limits.firmware_region_dump_max_payload_bytes, 159);
    assert!(mc1_ffi::validate_remote_behavior_fields(Some(59), None, None).advert_interval_invalid);
    assert!(
        mc1_ffi::validate_remote_identity_fields(Some("a".repeat(32)), None, None).name_too_long
    );
    assert_eq!(
        mc1_ffi::validate_wifi_credentials("MeshNet".into(), "secret".into()),
        None
    );
    assert_eq!(
        mc1_ffi::validate_wifi_credentials("".into(), "secret".into()),
        Some(WiFiCredentialsError::EmptySsid)
    );
}

#[test]
fn delete_message_and_conversation_purge_active_send_queue_and_block_active_ble_removal() {
    let env = TestEnv::open();
    let tid = id(0x41);
    let r = env.connect(tid, pk(0x41), "EchoRadio", 4);
    env.add_contact(
        pk(0x42),
        ContactType::Chat,
        "Bob",
        vec![0x11],
        2_000,
        UNIX + 20,
    );
    let contact = env
        .rt
        .fetch_contact(FfiContactQuery::ByPublicKey {
            radio_id: r.radio_id,
            public_key: pk(0x42).to_vec(),
        })
        .unwrap()
        .expect("seeded contact");
    env.clear();

    let msg_id = id(0x43);
    env.rt
        .dispatch_session_action(
            FfiSessionAction::EnqueueDirectMessage {
                message_id: msg_id,
                contact_id: contact.id,
                text: "do not retransmit".into(),
                text_type: 0,
                reply_to_id: None,
                is_resend: false,
                is_single_attempt: false,
            },
            clk(3_000, UNIX + 30),
        )
        .unwrap();
    let (_, _, first_tx) = env.reply(
        Some(CommandCode::SendMessage),
        vec![[&[6u8, 0][..], &[1, 2, 3, 4], &2_000u32.to_le_bytes()].concat()],
        3_010,
        UNIX + 30,
    );
    assert_eq!(first_tx[0], CommandCode::SendMessage.as_byte());
    env.clear();

    env.rt
        .apply_engine_mutation(
            EngineStoreMutation::DeleteMessage { message_id: msg_id },
            3_050,
            UNIX + 31,
        )
        .unwrap();
    env.rt.tick(clk(20_000, UNIX + 50)).unwrap();
    assert!(
        !env.obs
            .drain_transport()
            .iter()
            .any(|d| matches!(d, TransportDirective::SendFrame { bytes, .. } if bytes.first() == Some(&CommandCode::SendMessage.as_byte()))),
        "deleted DM must not retransmit over LoRa RF after ack timer expires"
    );

    let msg_id2 = id(0x44);
    env.rt
        .dispatch_session_action(
            FfiSessionAction::EnqueueDirectMessage {
                message_id: msg_id2,
                contact_id: contact.id,
                text: "clear conversation".into(),
                text_type: 0,
                reply_to_id: None,
                is_resend: false,
                is_single_attempt: false,
            },
            clk(21_000, UNIX + 51),
        )
        .unwrap();
    env.reply(
        Some(CommandCode::SendMessage),
        vec![[&[6u8, 0][..], &[5, 6, 7, 8], &2_000u32.to_le_bytes()].concat()],
        21_010,
        UNIX + 51,
    );
    env.clear();
    env.rt
        .apply_engine_mutation(
            EngineStoreMutation::DeleteConversationMessages {
                target: DirectOrChannelTarget::Direct {
                    contact_id: contact.id,
                },
            },
            21_050,
            UNIX + 52,
        )
        .unwrap();
    env.rt.tick(clk(40_000, UNIX + 72)).unwrap();
    assert!(
        !env.obs
            .drain_transport()
            .iter()
            .any(|d| matches!(d, TransportDirective::SendFrame { bytes, .. } if bytes.first() == Some(&CommandCode::SendMessage.as_byte()))),
        "cleared DM conversation must not retransmit over LoRa RF"
    );

    assert!(matches!(
        env.rt
            .remove_bluetooth_method(BluetoothAddress::CoreBluetoothUuid(tid)),
        Err(FfiError::InvalidState { .. })
    ));
    assert_eq!(env.rt.count_recently_blocked_messages().unwrap(), 0);
    env.rt.shutdown();
}

#[test]
fn execute_trace_scopes_to_radio_id_and_correlates_trace_data() {
    let env = TestEnv::open();
    let r = env.connect(id(0x51), pk(0x51), "TraceRadio", 4);
    env.clear();

    assert!(matches!(
        block_on(env.rt.execute_trace(
            rid(0xFF),
            0x1122_3344,
            TraceHashWidth::OneByte,
            vec![0xAB],
            TraceExecutionMode::PathTrace,
            clk(3_000, UNIX + 30),
            0,
            None,
        )),
        Err(FfiError::NotConnected)
    ));

    let radio_id = r.radio_id;
    let trace_h = env.spawn_op(move |rt| async move {
        rt.execute_trace(
            radio_id,
            0xAABB_CCDD,
            TraceHashWidth::OneByte,
            vec![0x77],
            TraceExecutionMode::PathTrace,
            clk(4_000, UNIX + 40),
            0,
            None,
        )
        .await
    });
    let (g, w, frame) = env.wait_send(Some(CommandCode::SendTrace));
    assert_eq!(frame[0], CommandCode::SendTrace.as_byte());
    ack_and_reply(
        &env.rt,
        g,
        w,
        vec![[&[6u8, 0][..], &[0, 0, 0, 0], &1_500u32.to_le_bytes()].concat()],
        4_010,
        UNIX + 40,
    );
    let mut trace_frame = vec![0x89u8, 0, 1, 0];
    trace_frame.extend_from_slice(&0xAABB_CCDDu32.to_le_bytes());
    trace_frame.extend_from_slice(&0u32.to_le_bytes());
    trace_frame.push(0x77);
    trace_frame.push(20u8);
    trace_frame.push(16u8);
    env.rt
        .inbound_frame(g, trace_frame, clk(4_250, UNIX + 41))
        .unwrap();

    let out = trace_h.join().unwrap().expect("trace reply");
    assert!(matches!(
        out,
        TraceExecutionOutput::TraceData {
            ref trace,
            round_trip_ms: 250,
        } if trace.tag == 0xAABB_CCDD && trace.path.len() == 2
    ));
    env.rt.shutdown();
}

#[test]
fn channel_id_queries_unslotted_rejection_and_delete_channel() {
    let env = TestEnv::open();
    let r = env.connect(id(0x61), pk(0x61), "ChanRadio", 4);
    env.clear();

    let public_ch = env
        .rt
        .fetch_channel(FfiChannelQuery::ByIndex {
            radio_id: r.radio_id,
            index: 0,
        })
        .unwrap()
        .expect("public channel");
    assert_eq!(public_ch.kind, ChannelKind::Public);
    assert_eq!(public_ch.slot_index, Some(0));
    let public_by_secret = env
        .rt
        .fetch_channel(FfiChannelQuery::BySecret {
            radio_id: r.radio_id,
            secret: ChannelSecret16::new(PUB_SECRET),
        })
        .unwrap()
        .expect("public channel by secret");
    assert_eq!(public_by_secret.id, public_ch.id);

    let ops_secret = meshcore::hashtag_channel_secret("#ops");
    env.run_async(
        move |rt| async move {
            rt.apply_radio_write(
                FfiRadioWrite::SetChannel {
                    channel_index: 1,
                    name: "#ops".into(),
                    secret_16: ChannelSecret16::new(ops_secret),
                },
                clk(2_000, UNIX + 20),
            )
            .await
        },
        vec![ok_frame()],
        2_005,
        UNIX + 20,
    )
    .expect("set #ops channel");

    let ops = env
        .rt
        .fetch_channel(FfiChannelQuery::BySecret {
            radio_id: r.radio_id,
            secret: ChannelSecret16::new(ops_secret),
        })
        .unwrap()
        .expect("#ops channel");
    let ops_id = ChannelId(ops.id);
    assert_eq!(ops.kind, ChannelKind::Hashtag);
    assert_eq!(ops.slot_index, Some(1));
    assert_eq!(
        env.rt
            .fetch_channel(FfiChannelQuery::ById { channel_id: ops_id })
            .unwrap()
            .expect("by id")
            .id,
        ops.id
    );
    let slots = env.rt.fetch_radio_channel_slots(r.radio_id).unwrap();
    assert_eq!(slots.len(), 2);
    assert_eq!(slots[1].slot_index, 1);
    assert_eq!(slots[1].channel_id, ops.id);

    let ops_msg_id = id(0x62);
    env.rt
        .dispatch_session_action(
            FfiSessionAction::SetActiveConversation {
                contact_id: None,
                channel_id: Some(ops_id),
            },
            clk(2_100, UNIX + 21),
        )
        .unwrap();
    env.rt
        .dispatch_session_action(
            FfiSessionAction::EnqueueChannelMessage {
                message_id: ops_msg_id,
                channel_id: ops_id,
                text: "ops check-in".into(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clk(2_110, UNIX + 21),
        )
        .unwrap();
    env.reply(
        Some(CommandCode::SendChannelMessage),
        vec![ok_frame()],
        2_115,
        UNIX + 21,
    );
    env.clear();

    let priv_secret = [0x42u8; 16];
    env.run_async(
        move |rt| async move {
            rt.apply_radio_write(
                FfiRadioWrite::SetChannel {
                    channel_index: 1,
                    name: "PrivateTeam".into(),
                    secret_16: ChannelSecret16::new(priv_secret),
                },
                clk(2_200, UNIX + 22),
            )
            .await
        },
        vec![ok_frame()],
        2_205,
        UNIX + 22,
    )
    .expect("overwrite slot 1 with private channel");

    let priv_ch = env
        .rt
        .fetch_channel(FfiChannelQuery::ByIndex {
            radio_id: r.radio_id,
            index: 1,
        })
        .unwrap()
        .expect("private channel in slot 1");
    let priv_id = ChannelId(priv_ch.id);
    assert_eq!(priv_ch.kind, ChannelKind::Private);
    assert_eq!(priv_ch.slot_index, Some(1));

    let displaced_ops = env
        .rt
        .fetch_channel(FfiChannelQuery::ById { channel_id: ops_id })
        .unwrap()
        .expect("displaced #ops remains persisted");
    assert_eq!(displaced_ops.slot_index, None);

    let ops_window = env
        .rt
        .fetch_message_window(conv_ch(r.radio_id, ops_id), None, 20)
        .unwrap();
    assert_eq!(ops_window.messages.len(), 1);
    assert_eq!(ops_window.messages[0].message.id, ops_msg_id);
    assert_eq!(ops_window.messages[0].message.channel_id, Some(ops.id));
    assert_eq!(
        ops_window.messages[0].content,
        FfiMessageContent::Text {
            text: "ops check-in".into(),
            has_inline_media: false,
        }
    );
    let last_entries = env
        .rt
        .fetch_last_messages(r.radio_id, vec![], vec![ops_id], 5)
        .unwrap();
    assert_eq!(last_entries.len(), 1);
    assert_eq!(last_entries[0].conversation_id, ops.id);
    assert_eq!(last_entries[0].messages.len(), 1);
    let hits = env
        .rt
        .search_conversation_messages(
            conv_ch(r.radio_id, ops_id),
            "check-in".into(),
            20,
            FfiCancelToken::new(),
        )
        .unwrap();
    assert_eq!(hits.len(), 1);

    assert!(matches!(
        env.rt.dispatch_session_action(
            FfiSessionAction::EnqueueChannelMessage {
                message_id: id(0x63),
                channel_id: ops_id,
                text: "blocked unslotted".into(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clk(2_300, UNIX + 23),
        ),
        Err(FfiError::Op {
            error: OpError::ChannelNotSlotted
        })
    ));
    assert!(matches!(
        env.rt.dispatch_session_action(
            FfiSessionAction::EnqueueReaction {
                reaction_id: None,
                target_message_id: ops_msg_id,
                emoji: "👍".into(),
                contact_id: None,
                channel_id: Some(ops_id),
                sender_name: "ChanRadio".into(),
            },
            clk(2_310, UNIX + 23),
        ),
        Err(FfiError::Op {
            error: OpError::ChannelNotSlotted
        })
    ));

    env.rt
        .apply_pure_store_mutation(PureStoreMutation::MarkFailedSendsSeen {
            target: FfiConversationMutationKey::Channel {
                radio_id: r.radio_id,
                channel_id: ops_id,
            },
        })
        .unwrap();
    assert!(
        env.rt
            .mark_mentions_seen(DirectOrChannelTarget::Channel {
                radio_id: r.radio_id,
                channel_id: ops_id,
            })
            .unwrap()
            .is_empty()
    );

    env.clear();
    let radio_id = r.radio_id;
    let del_slotted_h = env.spawn_op(move |rt| async move {
        rt.apply_radio_write(
            FfiRadioWrite::DeleteChannel {
                radio_id,
                channel_id: priv_id,
            },
            clk(2_400, UNIX + 24),
        )
        .await
    });
    let (_, _, clear_frame) = env.reply(
        Some(CommandCode::SetChannel),
        vec![ok_frame()],
        2_405,
        UNIX + 24,
    );
    assert_eq!(clear_frame[1], 1);
    del_slotted_h
        .join()
        .unwrap()
        .expect("delete slotted channel");
    assert_eq!(
        env.rt
            .fetch_channel(FfiChannelQuery::ById {
                channel_id: priv_id
            })
            .unwrap(),
        None
    );
    assert_eq!(
        env.rt.fetch_radio_channel_slots(r.radio_id).unwrap().len(),
        1
    );
    assert!(env.has_ev(|e| matches!(
        e,
        PushEvent::ChannelSlotOccupantsChanged { changed_slots, .. }
            if changed_slots.contains(&mc1_codecs::ChannelSlotIndex(1))
    )));

    env.rt
        .transport_disconnected(
            r.generation,
            mc1_ffi::events::LinkDropReason::LocalDisconnect,
            clk(2_500, UNIX + 25),
        )
        .unwrap();
    env.clear();
    block_on(env.rt.apply_radio_write(
        FfiRadioWrite::DeleteChannel {
            radio_id: r.radio_id,
            channel_id: ops_id,
        },
        clk(2_510, UNIX + 25),
    ))
    .expect("offline delete of unslotted channel succeeds locally");
    assert!(env.obs.drain_transport().is_empty());
    assert_eq!(
        env.rt
            .fetch_channel(FfiChannelQuery::ById { channel_id: ops_id })
            .unwrap(),
        None
    );
    assert!(
        env.rt
            .fetch_message_window(conv_ch(r.radio_id, ops_id), None, 20)
            .unwrap()
            .messages
            .is_empty()
    );
    env.rt.shutdown();
}

#[test]
fn raw_byte_channel_datagrams_decoders_reactions_text_rules_and_single_pass_mecp_search() {
    use mc1_codecs::mcoimg::{McoImageContent, McoImageRaster, McoRasterTransport};
    use mc1_store::backup::dto::{MessagePayloadKind, ReactionStatus};
    use mc1_store::store::{
        TextRule, TextRuleLookIn, TextRuleMatchKind, TextRulesKey, TextRulesKind,
        TextRulesSelection,
    };

    let env = TestEnv::open();
    let r = env.connect_with_fw(id(0x71), pk(0x71), "Wave3Radio", 4, 11);
    let pub_ch = env
        .rt
        .fetch_channel(FfiChannelQuery::ByIndex {
            radio_id: r.radio_id,
            index: 0,
        })
        .unwrap()
        .expect("public channel");
    let pub_ch_id = ChannelId(pub_ch.id);
    env.clear();

    // 1. Raw-byte MCOimg & MeshSeq channel datagrams + *_bytes decoders.
    let mut pixels_le = vec![0u8; 16 * 16 * 2];
    pixels_le[0] = 2;
    let raster = McoImageRaster {
        width: 16,
        height: 16,
        profile: 2,
        pixels_le,
        transparent_color: None,
    };
    let encoded_img =
        mc1_ffi::mco_image_encode_raster(raster, McoRasterTransport::ChannelData, 10, 42).unwrap();
    let img_blob =
        mc1_ffi::mco_image_data_field(encoded_img.text, "Wave3Radio".into()).expect("img blob");
    let img_msg_id = id(0x72);
    env.rt
        .dispatch_session_action(
            FfiSessionAction::EnqueueChannelDatagram {
                message_id: img_msg_id,
                channel_id: pub_ch_id,
                payload_kind: MessagePayloadKind::McoImage,
                media_blob: img_blob.clone(),
                is_resend: false,
            },
            clk(3_000, UNIX + 30),
        )
        .unwrap();
    env.reply(
        Some(CommandCode::SendChannelData),
        vec![ok_frame()],
        3_010,
        UNIX + 30,
    );
    let img_view = env
        .rt
        .fetch_message_by_id(img_msg_id)
        .unwrap()
        .expect("stored img datagram");
    assert_eq!(img_view.message.payload_kind, MessagePayloadKind::McoImage);
    assert!(img_view.message.text.is_empty());
    let FfiMessageContent::McoImageBytes(img_app_bytes) = img_view.content else {
        panic!("expected McoImageBytes content");
    };
    assert!(matches!(
        mc1_ffi::mco_image_decode_bytes(img_app_bytes),
        McoImageContent::Document { document } if document.width == 16 && document.height == 16
    ));
    assert_eq!(
        mc1_ffi::mco_image_decode_bytes(Vec::new()),
        McoImageContent::Damaged
    );

    let ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\"";
    let seq_blob =
        mc1_ffi::meshseq::mesh_seq_data_field(ringtone.into(), "Wave3Radio".into(), UNIX + 31)
            .unwrap();
    let seq_msg_id = id(0x73);
    env.rt
        .dispatch_session_action(
            FfiSessionAction::EnqueueChannelDatagram {
                message_id: seq_msg_id,
                channel_id: pub_ch_id,
                payload_kind: MessagePayloadKind::MeshSeq,
                media_blob: seq_blob,
                is_resend: false,
            },
            clk(3_020, UNIX + 31),
        )
        .unwrap();
    env.reply(
        Some(CommandCode::SendChannelData),
        vec![ok_frame()],
        3_030,
        UNIX + 31,
    );
    let seq_view = env
        .rt
        .fetch_message_by_id(seq_msg_id)
        .unwrap()
        .expect("stored meshseq datagram");
    assert_eq!(seq_view.message.payload_kind, MessagePayloadKind::MeshSeq);
    assert!(seq_view.message.text.is_empty());
    let FfiMessageContent::MeshSeqBytes(seq_raw_bytes) = seq_view.content else {
        panic!("expected MeshSeqBytes content");
    };
    let seq_summary = mc1_ffi::meshseq::parse_mesh_seq_bytes(seq_raw_bytes.clone()).unwrap();
    assert!(seq_summary.is_playable);
    assert_eq!(seq_summary.canonical_text, ringtone);
    assert_eq!(
        mc1_ffi::meshseq::fast_mesh_seq_summary_bytes(
            seq_raw_bytes.clone(),
            "Music sequence".into()
        ),
        Some("Music sequence".into())
    );
    let seq_plan = mc1_ffi::meshseq::prepare_mesh_seq_plan_bytes(seq_raw_bytes, None).unwrap();
    assert!(seq_plan.is_playable());

    let datagram_target = mc1_ffi::channel_reaction_target_for_transport(
        mc1_codecs::media::MessageTransport::ChannelDataMcoImage,
        Some(pub_ch_id),
        true,
        String::new(),
        UNIX + 30,
        None,
        Some("Wave3Radio".into()),
        None,
        Some(img_blob),
    )
    .expect("datagram reaction target");
    assert_eq!(datagram_target.sender_name, "Wave3Radio");

    // 2. Structured reactions, active outgoing reactions, RetryReaction, DeleteReaction, and PushEvents.
    env.add_contact(
        pk(0x74),
        ContactType::Chat,
        "Peer",
        vec![0x11],
        3_100,
        UNIX + 35,
    );
    let peer = env
        .rt
        .fetch_contact(FfiContactQuery::ByPublicKey {
            radio_id: r.radio_id,
            public_key: pk(0x74).to_vec(),
        })
        .unwrap()
        .expect("peer contact");
    let dm_msg_id = id(0x75);
    env.rt
        .dispatch_session_action(
            FfiSessionAction::EnqueueDirectMessage {
                message_id: dm_msg_id,
                contact_id: peer.id,
                text: "MECP/0/M01 T01 ridge".into(),
                text_type: 0,
                reply_to_id: None,
                is_resend: false,
                is_single_attempt: true,
            },
            clk(3_120, UNIX + 36),
        )
        .unwrap();
    env.reply(
        Some(CommandCode::SendMessage),
        vec![msg_sent([1, 2, 3, 4], 5_000)],
        3_125,
        UNIX + 36,
    );
    env.rt
        .inbound_frame(r.generation, vec![0x82, 1, 2, 3, 4], clk(3_130, UNIX + 36))
        .unwrap();
    env.clear();

    let rxn_id = id(0x76);
    env.rt
        .dispatch_session_action(
            FfiSessionAction::EnqueueReaction {
                reaction_id: Some(rxn_id),
                target_message_id: dm_msg_id,
                emoji: "🔥".into(),
                contact_id: Some(peer.id),
                channel_id: None,
                sender_name: "Wave3Radio".into(),
            },
            clk(3_200, UNIX + 40),
        )
        .unwrap();
    let active_pending = env.rt.fetch_active_outgoing_reactions(r.radio_id).unwrap();
    assert_eq!(active_pending.len(), 1);
    assert_eq!(active_pending[0].id, rxn_id);
    assert_eq!(active_pending[0].status, ReactionStatus::OutgoingPending);

    // Fail the reaction on radio error, then retry and succeed, then delete.
    env.reply(
        Some(CommandCode::SendMessage),
        vec![frames::err_frame(4)],
        3_205,
        UNIX + 40,
    );
    assert!(env.has_ev(|e| matches!(
        e,
        PushEvent::ReactionStatusResolved {
            reaction_id,
            status: ReactionStatus::OutgoingFailed,
            ..
        } if *reaction_id == rxn_id
    )));
    let active_failed = env.rt.fetch_active_outgoing_reactions(r.radio_id).unwrap();
    assert_eq!(active_failed.len(), 1);
    assert_eq!(active_failed[0].status, ReactionStatus::OutgoingFailed);
    env.clear();

    env.rt
        .dispatch_session_action(
            FfiSessionAction::RetryReaction {
                reaction_id: rxn_id,
            },
            clk(20_100, UNIX + 61),
        )
        .unwrap();
    env.reply(
        Some(CommandCode::SendMessage),
        vec![msg_sent([0xAA, 0xBB, 0xCC, 0xDD], 5_000)],
        20_105,
        UNIX + 61,
    );
    assert!(env.has_ev(|e| matches!(
        e,
        PushEvent::ReactionStatusResolved {
            reaction_id,
            status: ReactionStatus::OutgoingSent,
            summary: Some(s),
            ..
        } if *reaction_id == rxn_id && s == "🔥:1"
    )));
    assert_eq!(
        env.rt.fetch_reaction_summary(dm_msg_id).unwrap(),
        vec![FfiReactionSummary {
            emoji: "🔥".into(),
            count: 1,
        }]
    );
    assert_eq!(
        env.rt
            .fetch_message_by_id(dm_msg_id)
            .unwrap()
            .unwrap()
            .reaction_summary,
        vec![FfiReactionSummary {
            emoji: "🔥".into(),
            count: 1,
        }]
    );
    env.clear();

    env.rt
        .dispatch_session_action(
            FfiSessionAction::DeleteReaction {
                reaction_id: rxn_id,
            },
            clk(20_200, UNIX + 62),
        )
        .unwrap();
    assert!(env.has_ev(|e| matches!(
        e,
        PushEvent::ReactionDeleted {
            reaction_id,
            summary: None,
            ..
        } if *reaction_id == rxn_id
    )));
    assert!(env.rt.fetch_reaction_summary(dm_msg_id).unwrap().is_empty());

    // 3. Single-pass MECP searchable_text FTS5 search without include_mecp_candidates.
    let conv_hits = env
        .rt
        .search_conversation_messages(
            conv_dm(r.radio_id, peer.id),
            "injury".into(),
            20,
            FfiCancelToken::new(),
        )
        .unwrap();
    assert_eq!(conv_hits.len(), 1);
    assert_eq!(conv_hits[0].id, dm_msg_id);
    let global_hits = env
        .rt
        .search_global_messages(
            r.radio_id,
            "injury".into(),
            FfiGlobalSearchScope {
                include_direct: true,
                include_channels: true,
                include_rooms: true,
            },
            20,
            FfiCancelToken::new(),
        )
        .unwrap();
    assert_eq!(global_hits.len(), 1);
    assert_eq!(global_hits[0].id, dm_msg_id);

    // 4. SQLite TextRules CRUD + engine synchronization.
    let rule1 = TextRule {
        id: id(0x81),
        phrase: "spamword".into(),
        look_in: TextRuleLookIn::Message,
        match_kind: TextRuleMatchKind::Contains,
    };
    let rule2 = TextRule {
        id: id(0x82),
        phrase: "blocked-sender".into(),
        look_in: TextRuleLookIn::Sender,
        match_kind: TextRuleMatchKind::WholeField,
    };
    assert!(env.rt.upsert_text_rule(rule1.clone()).unwrap());
    assert_eq!(env.rt.fetch_text_rules().unwrap(), vec![rule1.clone()]);
    env.rt
        .replace_text_rules(vec![rule1.clone(), rule2.clone()])
        .unwrap();
    assert_eq!(env.rt.fetch_text_rules().unwrap().len(), 2);
    assert!(env.rt.delete_text_rule(rule2.id).unwrap());
    assert_eq!(env.rt.fetch_text_rules().unwrap(), vec![rule1.clone()]);

    let key = TextRulesKey {
        radio_id: r.radio_id.0,
        conversation_id: peer.id,
    };
    env.rt
        .set_text_rules_selection(
            TextRulesKind::DirectMessage,
            TextRulesSelection::Fixed(std::collections::BTreeSet::from([key])),
        )
        .unwrap();
    assert!(
        env.rt
            .fetch_text_rules_preference()
            .unwrap()
            .effective(TextRulesKind::DirectMessage, Some(key))
    );
    assert!(
        env.rt
            .set_conversation_text_rules_override(TextRulesKind::DirectMessage, key, None)
            .unwrap()
    );
    assert!(
        !env.rt
            .fetch_text_rules_preference()
            .unwrap()
            .effective(TextRulesKind::DirectMessage, Some(key))
    );

    let mut pref = env.rt.fetch_text_rules_preference().unwrap();
    env.rt.save_text_rules_preference(pref.clone()).unwrap();
    pref = env.rt.fetch_text_rules_preference().unwrap();
    assert_eq!(pref.rules(), &[rule1]);

    // 5. Watermarks, has_unread_reminder, split delivery statuses, ClearRoomConversation,
    //    and single-rule ChannelSenderDisplayName FFI helpers.
    use mc1_app::{LoginPasswordPersistence, LoginPasswordSource, SecretString};
    use mc1_store::store::message_search::SearchConversationKind;

    let dm_view = env.rt.fetch_message_by_id(dm_msg_id).unwrap().unwrap();
    assert!(dm_view.message.admitted_seq > 0);
    assert_eq!(
        dm_view.message.status,
        mc1_store::backup::dto::MessageStatus::DmOutgoing(
            mc1_store::backup::dto::DmDeliveryStatus::Delivered
        )
    );
    let img_view = env.rt.fetch_message_by_id(img_msg_id).unwrap().unwrap();
    assert_eq!(
        img_view.message.status,
        mc1_store::backup::dto::MessageStatus::ChannelOutgoing(
            mc1_store::backup::dto::BroadcastDeliveryStatus::Sent
        )
    );

    env.rt
        .apply_pure_store_mutation(PureStoreMutation::SetConversationReadState {
            kind: SearchConversationKind::Direct,
            id: peer.id,
            is_read: false,
        })
        .unwrap();
    let reminded = env
        .rt
        .fetch_contact(FfiContactQuery::ById {
            radio_id: Some(r.radio_id),
            contact_id: peer.id,
        })
        .unwrap()
        .unwrap();
    assert!(reminded.has_unread_reminder);
    env.rt
        .apply_pure_store_mutation(PureStoreMutation::SetConversationReadState {
            kind: SearchConversationKind::Direct,
            id: peer.id,
            is_read: true,
        })
        .unwrap();
    let cleared = env
        .rt
        .fetch_contact(FfiContactQuery::ById {
            radio_id: Some(r.radio_id),
            contact_id: peer.id,
        })
        .unwrap()
        .unwrap();
    assert!(!cleared.has_unread_reminder);
    assert_eq!(
        cleared.last_read_watermark,
        Some(dm_view.message.admitted_seq)
    );

    let norm = mc1_ffi::normalize_channel_sender_display_name("  Älice \n".into(), false).unwrap();
    assert_eq!(norm.display, "Älice");
    assert_eq!(norm.match_key, "älice");
    assert!(mc1_ffi::channel_sender_display_names_match(
        " Alice ".into(),
        "ALICE".into()
    ));
    assert_eq!(
        mc1_ffi::normalize_channel_sender_display_name("\u{202E}Ada\u{00A0}".into(), true)
            .unwrap()
            .display,
        "Ada"
    );

    // ClearRoomConversation purges room messages and resets room unread/watermark state.
    let room_pk = [0x99u8; 32];
    env.add_contact(
        room_pk,
        ContactType::Room,
        "ClearRoom",
        vec![],
        20_900,
        UNIX + 69,
    );
    let room_contact = env
        .rt
        .fetch_contact(FfiContactQuery::ByPublicKey {
            radio_id: r.radio_id,
            public_key: room_pk.to_vec(),
        })
        .unwrap()
        .unwrap();
    assert!(
        env.rt
            .fetch_room_memberships(FfiRoomMembershipQuery::ByRadio {
                radio_id: r.radio_id,
                connected_only: false,
            })
            .unwrap()
            .is_empty()
    );
    let room_contact_id = room_contact.id;
    let login_h = env.spawn_op(move |rt| async move {
        rt.login_remote(
            FfiRemoteLoginTarget::JoinRoom {
                contact_id: room_contact_id,
                password: LoginPasswordSource::Explicit(SecretString::new("room-pw")),
                password_persistence: LoginPasswordPersistence::StoreOrDelete { remember: true },
                use_flood_override: false,
            },
            None,
            clk(21_000, UNIX + 70),
            Some(FfiCancelToken::new()),
        )
        .await
    });
    env.reply(
        Some(CommandCode::SendLogin),
        vec![msg_sent([0x11; 4], 5_000)],
        21_005,
        UNIX + 70,
    );
    let login_ok = frames::login_success_frame(room_pk[..6].try_into().unwrap(), false, 1, 2);
    env.rt
        .inbound_frame(r.generation, login_ok, clk(21_010, UNIX + 70))
        .unwrap();
    let outcome = login_h.join().unwrap().unwrap();
    assert_eq!(outcome.scope, mc1_app::SecretScope::RoomMember);
    assert_eq!(
        env.secrets.get(mc1_app::SecretScope::RoomMember, room_pk),
        Some("room-pw".to_owned())
    );
    assert_eq!(
        env.secrets.get(mc1_app::SecretScope::RemoteAdmin, room_pk),
        None
    );
    let room_mid = outcome.id;
    let room_post = frames::contact_message_frame(
        room_pk[..6].try_into().unwrap(),
        0,
        0x02,
        UNIX + 71,
        Some([0xDE, 0xAD, 0xBE, 0xEF]),
        "before clear",
    );
    env.rt
        .inbound_frame(r.generation, room_post, clk(21_020, UNIX + 71))
        .unwrap();
    let before = env
        .rt
        .fetch_room_messages(r.radio_id, room_mid, None, None)
        .unwrap();
    assert_eq!(before.len(), 1);
    assert_eq!(
        before[0].author,
        mc1_store::backup::dto::RoomPostAuthor::Remote {
            prefix: Some([0xDE, 0xAD, 0xBE, 0xEF]),
        }
    );
    assert_eq!(
        before[0].status,
        mc1_store::backup::dto::RoomMessageStatus::Received
    );
    assert!(before[0].admitted_seq > 0);
    env.rt
        .apply_engine_mutation(
            EngineStoreMutation::ClearRoomConversation {
                room_membership_id: room_mid,
            },
            21_030,
            UNIX + 72,
        )
        .unwrap();
    assert!(
        env.rt
            .fetch_room_messages(r.radio_id, room_mid, None, None)
            .unwrap()
            .is_empty()
    );
    let room_after = env
        .rt
        .fetch_room_memberships(FfiRoomMembershipQuery::ById {
            room_membership_id: room_mid,
        })
        .unwrap();
    assert_eq!(room_after[0].membership.unread_count, 0);
    assert_eq!(room_after[0].membership.last_read_watermark, None);
    assert!(!room_after[0].membership.has_unread_reminder);
    assert!(room_after[0].is_connected);
    env.rt.shutdown();
}

#[test]
fn scoped_secrets_delete_device_orphan_cleanup_prefix_match_snapshots_and_field_patch() {
    use mc1_app::{LoginPasswordPersistence, LoginPasswordSource, SecretScope, SecretString};
    use mc1_codecs::PublicKey;
    use mc1_ffi::mutations::{FfiOcvPatch, FfiStringPatch};
    use mc1_store::backup::dto::{LppSensorType, SnapshotSampleKind, TelemetrySnapshotEntryDto};
    use mc1_store::uniffi_legacy::PrefixMatch;

    let env = TestEnv::open();
    let r1 = env.connect([0xB1; 16], [0xB2; 32], "PrimaryRadio", 4);
    env.clear();

    // PrefixMatch: None, Unique, and Ambiguous.
    let mut pk_a = [0x42u8; 32];
    pk_a[31] = 0x01;
    let mut pk_b = [0x42u8; 32];
    pk_b[31] = 0x02;
    let mut pk_c = [0x77u8; 32];
    pk_c[31] = 0x03;
    env.add_contact(pk_a, ContactType::Chat, "Alpha", vec![], 2_100, UNIX + 1);
    env.add_contact(pk_b, ContactType::Chat, "Beta", vec![], 2_200, UNIX + 2);
    env.add_contact(
        pk_c,
        ContactType::Room,
        "SharedRoom",
        vec![],
        2_300,
        UNIX + 3,
    );

    assert_eq!(
        env.rt
            .fetch_contact_by_prefix(r1.radio_id, vec![0x99, 0x88])
            .unwrap(),
        PrefixMatch::None
    );
    assert!(matches!(
        env.rt
            .fetch_contact_by_prefix(r1.radio_id, vec![0x77, 0x77])
            .unwrap(),
        PrefixMatch::Unique(ref c) if c.public_key == pk_c.to_vec()
    ));
    assert_eq!(
        env.rt
            .fetch_contact_by_prefix(r1.radio_id, vec![0x42, 0x42])
            .unwrap(),
        PrefixMatch::Ambiguous
    );

    // FieldPatch (FfiStringPatch & FfiOcvPatch): Set -> Unchanged -> Clear.
    let alpha = env
        .rt
        .fetch_contact(FfiContactQuery::ByPublicKey {
            radio_id: r1.radio_id,
            public_key: pk_a.to_vec(),
        })
        .unwrap()
        .unwrap();
    env.rt
        .apply_engine_mutation(
            EngineStoreMutation::UpdateContactLocalFields {
                contact_id: alpha.id,
                nickname: FfiStringPatch::Set {
                    value: "AlphaNick".into(),
                },
                is_blocked: None,
                is_favorite: None,
                clear_remote_cli: false,
                is_pinned: Some(true),
                is_muted: None,
                ocv: FfiOcvPatch::Set {
                    preset: Some("liIon".into()),
                    custom_array: Some("[4200,3700]".into()),
                },
            },
            2_400,
            UNIX + 4,
        )
        .unwrap();
    let after_set = env
        .rt
        .fetch_contact(FfiContactQuery::ById {
            radio_id: Some(r1.radio_id),
            contact_id: alpha.id,
        })
        .unwrap()
        .unwrap();
    assert_eq!(after_set.nickname.as_deref(), Some("AlphaNick"));
    assert_eq!(after_set.ocv_preset.as_deref(), Some("liIon"));
    assert_eq!(
        after_set.custom_ocv_array_string.as_deref(),
        Some("[4200,3700]")
    );
    assert!(after_set.is_pinned);

    env.rt
        .apply_engine_mutation(
            EngineStoreMutation::UpdateContactLocalFields {
                contact_id: alpha.id,
                nickname: FfiStringPatch::Unchanged,
                is_blocked: None,
                is_favorite: None,
                clear_remote_cli: false,
                is_pinned: None,
                is_muted: Some(true),
                ocv: FfiOcvPatch::Unchanged,
            },
            2_410,
            UNIX + 5,
        )
        .unwrap();
    let after_unchanged = env
        .rt
        .fetch_contact(FfiContactQuery::ById {
            radio_id: Some(r1.radio_id),
            contact_id: alpha.id,
        })
        .unwrap()
        .unwrap();
    assert_eq!(after_unchanged.nickname.as_deref(), Some("AlphaNick"));
    assert_eq!(after_unchanged.ocv_preset.as_deref(), Some("liIon"));
    assert!(after_unchanged.is_muted);

    env.rt
        .apply_engine_mutation(
            EngineStoreMutation::UpdateContactLocalFields {
                contact_id: alpha.id,
                nickname: FfiStringPatch::Clear,
                is_blocked: None,
                is_favorite: None,
                clear_remote_cli: false,
                is_pinned: None,
                is_muted: None,
                ocv: FfiOcvPatch::Clear,
            },
            2_420,
            UNIX + 6,
        )
        .unwrap();
    let after_clear = env
        .rt
        .fetch_contact(FfiContactQuery::ById {
            radio_id: Some(r1.radio_id),
            contact_id: alpha.id,
        })
        .unwrap()
        .unwrap();
    assert_eq!(after_clear.nickname, None);
    assert_eq!(after_clear.ocv_preset, None);
    assert_eq!(after_clear.custom_ocv_array_string, None);

    // Modality-isolated snapshots, LppSensorType, has_any_history, and latest_by_kind.
    let self_pk = r1.public_key.0;
    assert!(
        !env.rt
            .fetch_node_status_snapshot_history(pk_c.to_vec(), None)
            .unwrap()
            .has_any_history
    );
    env.rt
        .apply_pure_store_mutation(PureStoreMutation::RecordSelfTelemetrySnapshot {
            radio_id: r1.radio_id,
            node_public_key: r1.public_key,
            telemetry: Some(vec![
                TelemetrySnapshotEntryDto {
                    channel: 1,
                    is_mcu_temperature: false,
                    sensor_type: LppSensorType::Voltage,
                    value: 4.12,
                },
                TelemetrySnapshotEntryDto {
                    channel: 2,
                    is_mcu_temperature: true,
                    sensor_type: LppSensorType::Temperature,
                    value: 28.5,
                },
            ]),
            latitude: Some(37.7749),
            longitude: Some(-122.4194),
            altitude: Some(15.0),
            captured_at: f64::from(UNIX + 10),
        })
        .unwrap();
    let self_snaps = env
        .rt
        .fetch_node_status_snapshots(FfiNodeSnapshotQuery::SelfTelemetry {
            radio_id: r1.radio_id,
            public_key: self_pk.to_vec(),
        })
        .unwrap();
    assert_eq!(self_snaps.len(), 2);
    let tel_snap = self_snaps
        .iter()
        .find(|s| s.sample_kind == SnapshotSampleKind::Telemetry)
        .expect("telemetry snapshot");
    assert_eq!(tel_snap.battery_millivolts, Some(4120));
    let entries = tel_snap.telemetry_entries.as_ref().expect("entries");
    assert_eq!(entries.len(), 2);
    assert_eq!(entries[0].sensor_type, LppSensorType::Voltage);
    assert!(!entries[0].is_mcu_temperature);
    assert_eq!(entries[1].sensor_type, LppSensorType::Temperature);
    assert!(entries[1].is_mcu_temperature);
    let loc_snap = self_snaps
        .iter()
        .find(|s| s.sample_kind == SnapshotSampleKind::LocationFix)
        .expect("location fix snapshot");
    assert_eq!(loc_snap.latitude, Some(37.7749));

    // Scoped FfiSecretStore: same room PK holds independent RoomMember and RemoteAdmin secrets.
    let room_contact = env
        .rt
        .fetch_contact(FfiContactQuery::ByPublicKey {
            radio_id: r1.radio_id,
            public_key: pk_c.to_vec(),
        })
        .unwrap()
        .unwrap();
    let join_h = env.spawn_op(move |rt| async move {
        rt.login_remote(
            FfiRemoteLoginTarget::JoinRoom {
                contact_id: room_contact.id,
                password: LoginPasswordSource::Explicit(SecretString::new("member-pw")),
                password_persistence: LoginPasswordPersistence::StoreOrDelete { remember: true },
                use_flood_override: false,
            },
            None,
            clk(3_000, UNIX + 20),
            Some(FfiCancelToken::new()),
        )
        .await
    });
    env.reply(
        Some(CommandCode::SendLogin),
        vec![msg_sent([0x21; 4], 5_000)],
        3_005,
        UNIX + 20,
    );
    env.rt
        .inbound_frame(
            r1.generation,
            frames::login_success_frame(pk_c[..6].try_into().unwrap(), false, 1, 2),
            clk(3_010, UNIX + 20),
        )
        .unwrap();
    let room_outcome = join_h.join().unwrap().unwrap();
    assert_eq!(room_outcome.scope, SecretScope::RoomMember);

    let admin_h = env.spawn_op(move |rt| async move {
        rt.login_remote(
            FfiRemoteLoginTarget::Node {
                public_key: PublicKey(pk_c),
                role: mc1_store::store::rooms::REMOTE_NODE_ROLE_ROOM_SERVER,
                name: "SharedRoom".into(),
                password: LoginPasswordSource::Explicit(SecretString::new("admin-pw")),
                password_persistence: LoginPasswordPersistence::StoreOrDelete { remember: true },
                require_admin: true,
                is_background: false,
                use_flood_override: false,
            },
            None,
            clk(3_100, UNIX + 21),
            Some(FfiCancelToken::new()),
        )
        .await
    });
    env.reply(
        Some(CommandCode::SendLogin),
        vec![msg_sent([0x22; 4], 5_000)],
        3_105,
        UNIX + 21,
    );
    env.rt
        .inbound_frame(
            r1.generation,
            frames::login_success_frame(pk_c[..6].try_into().unwrap(), true, 1, 2),
            clk(3_110, UNIX + 21),
        )
        .unwrap();
    let admin_outcome = admin_h.join().unwrap().unwrap();
    assert_eq!(admin_outcome.scope, SecretScope::RemoteAdmin);
    assert_ne!(room_outcome.id, admin_outcome.id);
    assert_eq!(
        env.secrets.get(SecretScope::RoomMember, pk_c).as_deref(),
        Some("member-pw")
    );
    assert_eq!(
        env.secrets.get(SecretScope::RemoteAdmin, pk_c).as_deref(),
        Some("admin-pw")
    );

    // Request remote status to populate a remote status snapshot and exercise StatusTail + snapshot history/by_kind.
    let status_h = env.spawn_op(move |rt| async move {
        rt.request_remote_status(
            FfiRemoteTarget {
                public_key: PublicKey(pk_c),
                is_background: false,
                allow_flood_fallback: false,
            },
            Some(ContactType::Room.as_byte()),
            clk(3_200, UNIX + 30),
            Some(FfiCancelToken::new()),
        )
        .await
    });
    let _ = env.reply(
        Some(CommandCode::SendStatusRequest),
        vec![msg_sent([0x33, 0x44, 0x55, 0x66], 5_000)],
        3_205,
        UNIX + 30,
    );
    let mut payload = vec![0u8; 52];
    payload[0..2].copy_from_slice(&3950u16.to_le_bytes()); // battery_mv
    payload[20..24].copy_from_slice(&3600u32.to_le_bytes()); // uptime
    payload[48..50].copy_from_slice(&7u16.to_le_bytes()); // posted_count
    payload[50..52].copy_from_slice(&5u16.to_le_bytes()); // post_push_count
    let mut status_resp = vec![meshcore::ResponseCode::StatusResponse.as_byte(), 0];
    status_resp.extend_from_slice(&pk_c[..6]);
    status_resp.extend_from_slice(&payload);
    env.rt
        .inbound_frame(r1.generation, status_resp, clk(3_210, UNIX + 30))
        .unwrap();
    let status = status_h.join().unwrap().unwrap();
    assert_eq!(
        status.tail,
        meshcore::StatusTail::Room52 {
            posted_count: 7,
            post_push_count: 5,
        }
    );

    let full_hist = env
        .rt
        .fetch_node_status_snapshot_history(pk_c.to_vec(), None)
        .unwrap();
    assert!(full_hist.has_any_history);
    assert_eq!(full_hist.snapshots.len(), 1);
    assert_eq!(
        full_hist.snapshots[0].sample_kind,
        SnapshotSampleKind::Status
    );
    assert_eq!(full_hist.snapshots[0].posted_count, Some(7));
    assert_eq!(full_hist.snapshots[0].post_push_count, Some(5));

    let filtered_hist = env
        .rt
        .fetch_node_status_snapshot_history(pk_c.to_vec(), Some(f64::from(UNIX + 10_000)))
        .unwrap();
    assert!(filtered_hist.snapshots.is_empty());
    assert!(filtered_hist.has_any_history);

    let latest_status = env
        .rt
        .fetch_latest_node_status_snapshot_by_kind(pk_c.to_vec(), SnapshotSampleKind::Status)
        .unwrap()
        .expect("latest status snapshot");
    assert_eq!(latest_status.battery_millivolts, Some(3950));
    assert!(
        env.rt
            .fetch_latest_node_status_snapshot_by_kind(pk_c.to_vec(), SnapshotSampleKind::Telemetry)
            .unwrap()
            .is_none()
    );
    let bat_snaps = env
        .rt
        .fetch_latest_battery_snapshots(vec![pk_c.to_vec()], false)
        .unwrap();
    assert_eq!(bat_snaps.len(), 1);
    assert_eq!(bat_snaps[0].battery_millivolts, Some(3950));
    assert!(
        env.rt
            .fetch_latest_battery_snapshots(vec![pk_c.to_vec()], true)
            .unwrap()
            .is_empty()
    );

    // Disconnect r1 and delete it: both RoomMember and RemoteAdmin orphaned secrets must be deleted from FfiSecretStore.
    env.rt
        .transport_disconnected(
            r1.generation,
            mc1_ffi::events::LinkDropReason::BondLost,
            clk(4_000, UNIX + 40),
        )
        .unwrap();
    assert!(env.has_ev(|e| matches!(
        e,
        PushEvent::ConnectionStateChanged(EngineConnectionState::Disconnected {
            generation,
            reason: Some(mc1_ffi::events::LinkDropReason::BondLost),
        }) if generation.map(|g| g.0) == Some(r1.generation)
    )));
    env.rt
        .apply_engine_mutation(
            EngineStoreMutation::DeleteDevice {
                radio_id: r1.radio_id,
            },
            4_100,
            UNIX + 41,
        )
        .unwrap();
    assert_eq!(env.secrets.get(SecretScope::RoomMember, pk_c), None);
    assert_eq!(env.secrets.get(SecretScope::RemoteAdmin, pk_c), None);
    assert!(env.rt.fetch_devices().unwrap().is_empty());
    env.rt.shutdown();
}

#[test]
fn node_directory_packet_path_trace_width_flood_scope_and_room_admin_ffi_contract() {
    let env = TestEnv::open();
    let r = env.connect(id(0x71), pk(0x71), "Wave4BRadio", 4);
    env.clear();

    // 1. Typed PacketPath and OutboundRoute helpers distinguish 0xFF outbound flood vs inbound direct.
    assert_eq!(decode_outbound_route(0xFF, vec![]), OutboundRoute::Flood);
    assert_eq!(
        decode_outbound_route(0x42, vec![0xAA, 0xBB, 0xCC, 0xDD]),
        OutboundRoute::Direct {
            hash_width: RoutingHashWidth::TwoByte,
            hops: vec![vec![0xAA, 0xBB], vec![0xCC, 0xDD]],
        }
    );
    assert_eq!(
        decode_message_packet_path(0xFF, vec![], None),
        Some(PacketPath::RemainingDirectHops {
            hash_width: RoutingHashWidth::OneByte,
            hop_count: 0,
            hops: vec![],
        })
    );
    assert_eq!(
        decode_message_packet_path(0x02, vec![0x11, 0x22], Some(1)),
        Some(PacketPath::TraversedFloodHops {
            hash_width: RoutingHashWidth::OneByte,
            hop_count: 2,
            hops: vec![vec![0x11], vec![0x22]],
        })
    );

    // 2. MeshNodeDirectory merges saved contacts + discovered nodes and preserves ContactNodeType::Unknown.
    let pk_saved = pk(0x81);
    let pk_merged = pk(0x82);
    let mut pk_disc_unknown = pk(0x82);
    pk_disc_unknown[1] = 0x99;

    let add_contact = |public_key: [u8; 32], contact_type: ContactType, name: &str, mono: u64| {
        let c = MeshContact {
            public_key,
            contact_type,
            flags: ContactFlags(0),
            out_path: MeshPath::flood(),
            advertised_name: name.into(),
            last_advertisement_secs: UNIX,
            latitude_e6: 37_770_000,
            longitude_e6: -122_410_000,
            last_modified_secs: UNIX,
        };
        env.run_async(
            move |rt| async move {
                rt.apply_radio_write(
                    FfiRadioWrite::AddContact { contact: c.into() },
                    clk(mono, UNIX + 5),
                )
                .await
            },
            vec![ok_frame()],
            mono + 5,
            UNIX + 5,
        )
        .unwrap();
    };
    add_contact(pk_saved, ContactType::Repeater, "SavedOnly", 1_500);
    add_contact(pk_merged, ContactType::Room, "MergedNode", 1_550);

    let new_advert_frame = |public_key: [u8; 32], type_byte: u8, name: &str, advert_secs: u32| {
        let mut f = vec![meshcore::ResponseCode::NewAdvertisement.as_byte()];
        f.extend_from_slice(&public_key);
        f.push(type_byte);
        f.push(0);
        f.push(0xFF);
        f.extend_from_slice(&[0u8; 64]);
        let mut name_buf = [0u8; 32];
        let nb = name.as_bytes();
        name_buf[..nb.len()].copy_from_slice(nb);
        f.extend_from_slice(&name_buf);
        f.extend_from_slice(&advert_secs.to_le_bytes());
        f.extend_from_slice(&37_780_000i32.to_le_bytes());
        f.extend_from_slice(&(-122_420_000i32).to_le_bytes());
        f.extend_from_slice(&advert_secs.to_le_bytes());
        f
    };
    env.rt
        .inbound_frame(
            r.generation,
            new_advert_frame(
                pk_merged,
                ContactType::Room.as_byte(),
                "MergedNode",
                UNIX + 10,
            ),
            clk(1_600, UNIX + 10),
        )
        .unwrap();
    env.rt
        .inbound_frame(
            r.generation,
            new_advert_frame(pk_disc_unknown, 0x7F, "MysteryNode", UNIX + 12),
            clk(1_610, UNIX + 12),
        )
        .unwrap();
    env.rt
        .prepare_for_background(500, 1_620, UNIX + 12)
        .unwrap();

    let dir = env.rt.fetch_mesh_node_directory(r.radio_id).unwrap();
    assert_eq!(dir.entries.len(), 3);
    let merged_entry = env
        .rt
        .fetch_mesh_node_by_public_key(r.radio_id, pk_merged.to_vec())
        .unwrap()
        .expect("merged node");
    assert_eq!(merged_entry.source, MeshNodeSource::Merged);
    assert_eq!(merged_entry.node_type, ContactNodeType::Room);
    let merged_contact_id = merged_entry.contact_id.expect("merged contact id");
    let unknown_entry = env
        .rt
        .fetch_mesh_node_by_public_key(r.radio_id, pk_disc_unknown.to_vec())
        .unwrap()
        .expect("discovered unknown node");
    assert_eq!(unknown_entry.source, MeshNodeSource::DiscoveredOnly);
    assert_eq!(unknown_entry.node_type, ContactNodeType::Unknown(0x7F));
    assert!(matches!(
        env.rt
            .fetch_mesh_node_by_prefix(r.radio_id, vec![0x82])
            .unwrap(),
        MeshNodePrefixMatch::Ambiguous(entries) if entries.len() == 2
    ));
    assert!(matches!(
        env.rt
            .fetch_mesh_node_by_prefix(r.radio_id, vec![0x81])
            .unwrap(),
        MeshNodePrefixMatch::Unique(entry) if entry.source == MeshNodeSource::SavedContact
    ));

    // 3. RoutingHashWidth on set_path_hash_mode & TraceHashWidth / is_auto_return on SavedTracePathDto + execute_trace.
    let hash_mode = env
        .run_async(
            |rt| async move {
                rt.set_path_hash_mode(RoutingHashWidth::ThreeByte, clk(2_000, UNIX + 20), None)
                    .await
            },
            vec![ok_frame()],
            2_005,
            UNIX + 20,
        )
        .unwrap();
    assert_eq!(hash_mode, RoutingHashWidth::ThreeByte);

    let saved_trace_id = id(0x88);
    env.rt
        .apply_pure_store_mutation(PureStoreMutation::CreateSavedTracePath {
            id: Some(saved_trace_id),
            radio_id: r.radio_id,
            name: "FourByteLoop".into(),
            path_bytes: vec![0x11, 0x22, 0x33, 0x44],
            hash_width: TraceHashWidth::FourByte,
            is_auto_return: true,
            created_date: f64::from(UNIX + 21),
            initial_run: None,
        })
        .unwrap();
    let traces = env
        .rt
        .fetch_saved_trace_paths(FfiSavedTracePathQuery::ById { id: saved_trace_id })
        .unwrap();
    assert_eq!(traces.len(), 1);
    assert_eq!(traces[0].hash_width, TraceHashWidth::FourByte);
    assert!(traces[0].is_auto_return);

    let saved_eight_trace_id = id(0x89);
    env.rt
        .apply_pure_store_mutation(PureStoreMutation::CreateSavedTracePath {
            id: Some(saved_eight_trace_id),
            radio_id: r.radio_id,
            name: "EightByteLoop".into(),
            path_bytes: vec![0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88],
            hash_width: TraceHashWidth::EightByte,
            is_auto_return: false,
            created_date: f64::from(UNIX + 22),
            initial_run: None,
        })
        .unwrap();
    let eight_traces = env
        .rt
        .fetch_saved_trace_paths(FfiSavedTracePathQuery::ById {
            id: saved_eight_trace_id,
        })
        .unwrap();
    assert_eq!(eight_traces.len(), 1);
    assert_eq!(eight_traces[0].hash_width, TraceHashWidth::EightByte);
    assert!(!eight_traces[0].is_auto_return);

    let radio_id = r.radio_id;
    let trace_h = env.spawn_op(move |rt| async move {
        rt.execute_trace(
            radio_id,
            0x5566_7788,
            TraceHashWidth::FourByte,
            vec![0x11, 0x22, 0x33, 0x44],
            TraceExecutionMode::PathTrace,
            clk(2_500, UNIX + 25),
            0,
            None,
        )
        .await
    });
    let (g, w, frame) = env.wait_send(Some(CommandCode::SendTrace));
    assert_eq!(frame[9], TraceHashWidth::FourByte.wire_flags());
    ack_and_reply(
        &env.rt,
        g,
        w,
        vec![msg_sent([0, 0, 0, 0], 1_500)],
        2_510,
        UNIX + 25,
    );
    let mut trace_frame = vec![0x89u8, 0, 4, TraceHashWidth::FourByte.wire_flags()];
    trace_frame.extend_from_slice(&0x5566_7788u32.to_le_bytes());
    trace_frame.extend_from_slice(&0u32.to_le_bytes());
    trace_frame.extend_from_slice(&[0x11, 0x22, 0x33, 0x44]);
    trace_frame.push(24u8);
    trace_frame.push(12u8);
    env.rt
        .inbound_frame(g, trace_frame, clk(2_600, UNIX + 25))
        .unwrap();
    let trace_out = trace_h.join().unwrap().unwrap();
    assert!(matches!(
        trace_out,
        TraceExecutionOutput::TraceData { ref trace, .. }
            if trace.path == vec![
                TraceHopEntry::Intermediate {
                    hop_hash: Some(vec![0x11, 0x22, 0x33, 0x44]),
                    snr_quarter_db: 24,
                },
                TraceHopEntry::LocalReceiverSnr { snr_quarter_db: 12 },
            ]
    ));

    // 4. Typed FloodScope on ChannelDto + SetChannelFloodScope mutation.
    let public_ch = env
        .rt
        .fetch_channel(FfiChannelQuery::ByIndex {
            radio_id: r.radio_id,
            index: 0,
        })
        .unwrap()
        .expect("public channel");
    assert_eq!(public_ch.flood_scope, FloodScope::Inherit);
    env.rt
        .apply_pure_store_mutation(PureStoreMutation::SetChannelFloodScope {
            channel_id: ChannelId(public_ch.id),
            scope: FloodScope::Named("bay-area".into()),
        })
        .unwrap();
    let updated_ch = env
        .rt
        .fetch_channel(FfiChannelQuery::ById {
            channel_id: ChannelId(public_ch.id),
        })
        .unwrap()
        .expect("updated channel");
    assert_eq!(updated_ch.flood_scope, FloodScope::Named("bay-area".into()));
    env.rt
        .apply_engine_mutation(
            EngineStoreMutation::AddKnownRegion {
                radio_id: r.radio_id,
                region: "bay-area".into(),
            },
            2_700,
            UNIX + 26,
        )
        .unwrap();
    let _ = env.obs.batches();
    env.rt
        .apply_engine_mutation(
            EngineStoreMutation::RemoveKnownRegion {
                radio_id: r.radio_id,
                region: "bay-area".into(),
            },
            2_710,
            UNIX + 27,
        )
        .unwrap();
    assert!(
        env.obs
            .wait_dirty_scopes(|bits| (bits & (DIRTY_DEV | DIRTY_RX | DIRTY_CHAN))
                == (DIRTY_DEV | DIRTY_RX | DIRTY_CHAN))
            .is_some()
    );
    let reset_ch = env
        .rt
        .fetch_channel(FfiChannelQuery::ById {
            channel_id: ChannelId(public_ch.id),
        })
        .unwrap()
        .expect("reset channel");
    assert_eq!(reset_ch.flood_scope, FloodScope::Inherit);

    // 5. Admin RoomMembership supports remote CLI and non-deleting disconnect via FFI.
    let join_h = env.spawn_op(move |rt| async move {
        rt.login_remote(
            FfiRemoteLoginTarget::JoinRoom {
                contact_id: merged_contact_id,
                password: mc1_app::LoginPasswordSource::Explicit(mc1_app::SecretString::new(
                    "room-adm",
                )),
                password_persistence: mc1_app::LoginPasswordPersistence::StoreOrDelete {
                    remember: true,
                },
                use_flood_override: false,
            },
            None,
            clk(3_000, UNIX + 30),
            None,
        )
        .await
    });
    env.reply(
        Some(CommandCode::SendLogin),
        vec![msg_sent([1, 2, 3, 4], 1_000)],
        3_005,
        UNIX + 30,
    );
    let mut login_ok = vec![0x85, 0x01];
    login_ok.extend_from_slice(&pk_merged[..6]);
    login_ok.extend_from_slice(&[0x02, 0x01]);
    env.rt
        .inbound_frame(r.generation, login_ok, clk(3_010, UNIX + 30))
        .unwrap();
    let room_login = join_h.join().unwrap().unwrap();
    assert!(room_login.is_admin);
    let room_mid = room_login.id;

    let cli_h = env.spawn_op(move |rt| async move {
        rt.send_remote_cli(
            FfiCliTarget::RemoteAdminTarget {
                target_id: room_mid,
                accepts_any_response: false,
            },
            "get name".into(),
            Some(1_000),
            clk(3_100, UNIX + 31),
            None,
        )
        .await
    });
    let (_, _, cli_frame) = env.reply(
        Some(CommandCode::SendMessage),
        vec![msg_sent([5, 6, 7, 8], 1_000)],
        3_105,
        UNIX + 31,
    );
    let wire_prefix = std::str::from_utf8(&cli_frame[13..])
        .ok()
        .and_then(|txt| meshcore::split_echoed_prefix(txt).map(|(p, _)| p.to_owned()))
        .unwrap_or_default();
    let mut reply_frame = vec![
        meshcore::ResponseCode::ContactMessageReceivedV3.as_byte(),
        12,
        0,
        0,
    ];
    reply_frame.extend_from_slice(&pk_merged[..6]);
    reply_frame.push(0x01);
    reply_frame.push(meshcore::TextType::CliData.as_byte());
    reply_frame.extend_from_slice(&(UNIX + 32).to_le_bytes());
    reply_frame.extend_from_slice(format!("{wire_prefix}> MergedNode").as_bytes());
    env.rt
        .inbound_frame(r.generation, reply_frame, clk(3_110, UNIX + 31))
        .unwrap();
    assert_eq!(cli_h.join().unwrap().unwrap(), "> MergedNode");

    env.rt
        .dispatch_session_action(
            FfiSessionAction::LogoutRemoteNode {
                target_id: room_mid,
            },
            clk(3_200, UNIX + 32),
        )
        .unwrap();
    let _ = env.wait_send(Some(CommandCode::SendLogout));
    assert!(env.has_ev(|e| matches!(
        e,
        PushEvent::RoomMembershipUpdated {
            room_membership_id,
            is_connected: false,
            ..
        } if *room_membership_id == room_mid
    )));
    let rooms = env
        .rt
        .fetch_room_memberships(FfiRoomMembershipQuery::ById {
            room_membership_id: room_mid,
        })
        .unwrap();
    assert_eq!(rooms.len(), 1);
    assert!(!rooms[0].is_connected);
    env.rt.shutdown();
}

#[test]
fn typed_remote_cli_gps_telemetry_repair_and_radio_partitioned_sessions() {
    use mc1_app::{
        ClockSyncOutcome, DeviceGpsState, LoginPasswordPersistence, LoginPasswordSource,
        RegionMutationOutcome, RegionRemoveOutcome, RemoteAdvertOutcome, SecretString,
        SensorSetting,
    };

    let env = TestEnv::open();
    let r1 = env.connect([0xD1; 16], [0xD2; 32], "RadioOne", 4);
    env.clear();

    // 1. GetDeviceGpsState (custom vars reply "gps:1").
    let gps_h = env
        .spawn_op(|rt| async move { rt.get_device_gps_state(clk(2_500, UNIX + 10), None).await });
    let mut cv_reply = vec![meshcore::ResponseCode::CustomVars.as_byte()];
    cv_reply.extend_from_slice(b"gps:1");
    env.reply(
        Some(CommandCode::GetCustomVars),
        vec![cv_reply],
        2_505,
        UNIX + 10,
    );
    assert_eq!(
        gps_h.join().unwrap().unwrap(),
        DeviceGpsState {
            is_supported: true,
            is_enabled: true,
        }
    );

    // 2. RepairTelemetryBaseGrants returns empty when no contacts need repair.
    let repair_h = env.spawn_op(|rt| async move {
        rt.repair_telemetry_base_grants(clk(2_520, UNIX + 11), None)
            .await
    });
    assert!(repair_h.join().unwrap().unwrap().is_empty());

    // 3. Connect to a Repeater on RadioOne and verify RadioId-partitioned connected targets + typed CLI ops.
    let rep_pk = pk(0xD3);
    env.add_contact(
        rep_pk,
        ContactType::Repeater,
        "SummitRep",
        vec![],
        2_600,
        UNIX + 12,
    );
    let login_h = env.spawn_op(move |rt| async move {
        rt.login_remote(
            FfiRemoteLoginTarget::Node {
                public_key: pubkey(0xD3),
                role: 2,
                name: "SummitRep".into(),
                password: LoginPasswordSource::Explicit(SecretString::new("adm")),
                password_persistence: LoginPasswordPersistence::PreserveStored,
                require_admin: true,
                is_background: false,
                use_flood_override: false,
            },
            None,
            clk(2_650, UNIX + 13),
            None,
        )
        .await
    });
    env.reply(
        Some(CommandCode::SendLogin),
        vec![msg_sent([1, 2, 3, 4], 1_000)],
        2_655,
        UNIX + 13,
    );
    let mut login_ok = vec![0x85, 0x01];
    login_ok.extend_from_slice(&rep_pk[..6]);
    login_ok.extend_from_slice(&[0x02, 0x01]);
    env.rt
        .inbound_frame(r1.generation, login_ok, clk(2_660, UNIX + 13))
        .unwrap();
    let target_id = login_h.join().unwrap().unwrap().id;

    let r1_connected = env
        .rt
        .fetch_remote_admin_targets(FfiRemoteAdminTargetQuery::ByRadio {
            radio_id: r1.radio_id,
            connected_only: true,
        })
        .unwrap();
    assert_eq!(r1_connected.len(), 1);
    assert_eq!(r1_connected[0].target.id, target_id);
    assert!(r1_connected[0].is_connected);

    let other_radio = mc1_codecs::RadioId([0xEE; 16]);
    assert!(
        env.rt
            .fetch_remote_admin_targets(FfiRemoteAdminTargetQuery::ByRadio {
                radio_id: other_radio,
                connected_only: true,
            })
            .unwrap()
            .is_empty()
    );

    let answer_cli = |reply: &str, mono: u64, unix: u32| {
        let (_, _, cli_frame) = env.reply(
            Some(CommandCode::SendMessage),
            vec![msg_sent([2, 3, 4, 5], 1_000)],
            mono,
            unix,
        );
        let wire_prefix = std::str::from_utf8(&cli_frame[13..])
            .ok()
            .and_then(|txt| meshcore::split_echoed_prefix(txt).map(|(p, _)| p.to_owned()))
            .unwrap_or_default();
        let mut frame = vec![
            meshcore::ResponseCode::ContactMessageReceivedV3.as_byte(),
            12,
            0,
            0,
        ];
        frame.extend_from_slice(&rep_pk[..6]);
        frame.push(0x01);
        frame.push(meshcore::TextType::CliData.as_byte());
        frame.extend_from_slice(&(unix + 1).to_le_bytes());
        frame.extend_from_slice(format!("{wire_prefix}{reply}").as_bytes());
        env.rt
            .inbound_frame(r1.generation, frame, clk(mono + 5, unix))
            .unwrap();
    };

    // FetchRegions + FetchRegionDefaultScope + SetRegionFlood + PutRegion + RemoveRegion + SaveRegions.
    let reg_h = env.spawn_op(move |rt| async move {
        rt.fetch_remote_regions(target_id, clk(2_700, UNIX + 20), None)
            .await
    });
    answer_cli("* F\n on^ F\n", 2_705, UNIX + 20);
    assert_eq!(reg_h.join().unwrap().unwrap().len(), 2);

    let scope_h = env.spawn_op(move |rt| async move {
        rt.fetch_remote_region_default_scope(target_id, clk(2_720, UNIX + 21), None)
            .await
    });
    answer_cli("> default scope is <null>", 2_725, UNIX + 21);
    assert_eq!(
        scope_h.join().unwrap().unwrap(),
        ParsedDefaultScope::Cleared
    );

    let flood_h = env.spawn_op(move |rt| async move {
        rt.set_remote_region_flood(
            target_id,
            "on".into(),
            false,
            false,
            clk(2_740, UNIX + 22),
            None,
        )
        .await
    });
    answer_cli("OK", 2_745, UNIX + 22);
    assert_eq!(
        flood_h.join().unwrap().unwrap(),
        RegionMutationOutcome {
            saved_to_flash: false
        }
    );

    let put_h = env.spawn_op(move |rt| async move {
        rt.put_remote_region(
            target_id,
            "gta".into(),
            Some("on".into()),
            false,
            clk(2_760, UNIX + 23),
            None,
        )
        .await
    });
    answer_cli("OK", 2_765, UNIX + 23);
    assert_eq!(
        put_h.join().unwrap().unwrap(),
        RegionMutationOutcome {
            saved_to_flash: false
        }
    );

    let rm_h = env.spawn_op(move |rt| async move {
        rt.remove_remote_region(
            target_id,
            "gta".into(),
            false,
            false,
            clk(2_780, UNIX + 24),
            None,
        )
        .await
    });
    answer_cli("OK", 2_785, UNIX + 24);
    assert_eq!(
        rm_h.join().unwrap().unwrap(),
        RegionRemoveOutcome::Removed {
            saved_to_flash: false
        }
    );

    let save_h = env.spawn_op(move |rt| async move {
        rt.save_remote_regions(target_id, clk(2_800, UNIX + 25), None)
            .await
    });
    answer_cli("OK", 2_805, UNIX + 25);
    assert_eq!(
        save_h.join().unwrap().unwrap(),
        RegionMutationOutcome {
            saved_to_flash: true
        }
    );

    // FetchRemoteClock + SyncRemoteClock + ForceRemoteAdvert.
    let clk_h = env.spawn_op(move |rt| async move {
        rt.fetch_remote_clock(target_id, clk(2_820, UNIX + 26), None)
            .await
    });
    answer_cli("06:40 - 18/4/2025 UTC", 2_825, UNIX + 26);
    assert_eq!(
        clk_h.join().unwrap().unwrap().formatted_utc,
        "06:40 - 18/4/2025 UTC"
    );

    let sync_h = env.spawn_op(move |rt| async move {
        rt.sync_remote_clock(target_id, clk(2_840, UNIX + 27), None)
            .await
    });
    answer_cli("ERR: clock cannot go backwards", 2_845, UNIX + 27);
    assert_eq!(
        sync_h.join().unwrap().unwrap(),
        ClockSyncOutcome::ClockAhead
    );

    let adv_h = env.spawn_op(move |rt| async move {
        rt.force_remote_advert(target_id, clk(2_860, UNIX + 28), None)
            .await
    });
    answer_cli("OK", 2_865, UNIX + 28);
    assert_eq!(adv_h.join().unwrap().unwrap(), RemoteAdvertOutcome::Sent);

    // Sensor settings fetch & set on a Sensor target (repeater target rejected).
    let sensor_pk = pk(0xD5);
    env.add_contact(
        sensor_pk,
        ContactType::Sensor,
        "WeatherSensor",
        vec![],
        2_870,
        UNIX + 29,
    );
    let sensor_contact = env
        .rt
        .fetch_contact(FfiContactQuery::ByPublicKey {
            radio_id: r1.radio_id,
            public_key: sensor_pk.to_vec(),
        })
        .unwrap()
        .unwrap();
    let sensor_login_h = env.spawn_op(move |rt| async move {
        rt.login_remote(
            FfiRemoteLoginTarget::Sensor {
                contact_id: sensor_contact.id,
                password: LoginPasswordSource::Explicit(SecretString::new("sens-adm")),
                password_persistence: LoginPasswordPersistence::PreserveStored,
                require_admin: true,
                use_flood_override: false,
            },
            None,
            clk(2_875, UNIX + 29),
            None,
        )
        .await
    });
    env.reply(
        Some(CommandCode::SendLogin),
        vec![msg_sent([6, 7, 8, 9], 1_000)],
        2_876,
        UNIX + 29,
    );
    let mut s_ok = vec![0x85, 0x01];
    s_ok.extend_from_slice(&sensor_pk[..6]);
    s_ok.extend_from_slice(&[0x02, 0x01]);
    env.rt
        .inbound_frame(r1.generation, s_ok, clk(2_878, UNIX + 29))
        .unwrap();
    let sensor_target_id = sensor_login_h.join().unwrap().unwrap().id;

    let answer_sensor_cli = |reply: &str, mono: u64, unix: u32| {
        let (_, _, cli_frame) = env.reply(
            Some(CommandCode::SendMessage),
            vec![msg_sent([7, 8, 9, 10], 1_000)],
            mono,
            unix,
        );
        let wire_prefix = std::str::from_utf8(&cli_frame[13..])
            .ok()
            .and_then(|txt| meshcore::split_echoed_prefix(txt).map(|(p, _)| p.to_owned()))
            .unwrap_or_default();
        let mut frame = vec![
            meshcore::ResponseCode::ContactMessageReceivedV3.as_byte(),
            12,
            0,
            0,
        ];
        frame.extend_from_slice(&sensor_pk[..6]);
        frame.push(0x01);
        frame.push(meshcore::TextType::CliData.as_byte());
        frame.extend_from_slice(&(unix + 1).to_le_bytes());
        frame.extend_from_slice(format!("{wire_prefix}{reply}").as_bytes());
        env.rt
            .inbound_frame(r1.generation, frame, clk(mono + 5, unix))
            .unwrap();
    };

    let sensor_h = env.spawn_op(move |rt| async move {
        rt.fetch_sensor_settings(sensor_target_id, clk(2_880, UNIX + 29), None)
            .await
    });
    answer_sensor_cli("1 vars\ntemp=22", 2_885, UNIX + 29);
    assert_eq!(
        sensor_h.join().unwrap().unwrap(),
        vec![SensorSetting {
            key: "temp".into(),
            value: "22".into(),
        }]
    );

    let set_sensor_h = env.spawn_op(move |rt| async move {
        rt.set_sensor_setting(
            sensor_target_id,
            "temp".into(),
            "25".into(),
            false,
            clk(2_900, UNIX + 30),
            None,
        )
        .await
    });
    answer_sensor_cli("ok", 2_905, UNIX + 30);
    assert_eq!(
        set_sensor_h.join().unwrap().unwrap(),
        SensorSetting {
            key: "temp".into(),
            value: "25".into(),
        }
    );

    // Room allow_read_only + guest password on a room admin session.
    let room_pk = pk(0xD4);
    env.add_contact(
        room_pk,
        ContactType::Room,
        "RoomAdmin",
        vec![],
        2_950,
        UNIX + 31,
    );
    let room_contact = env
        .rt
        .fetch_contact(FfiContactQuery::ByPublicKey {
            radio_id: r1.radio_id,
            public_key: room_pk.to_vec(),
        })
        .unwrap()
        .unwrap();
    let room_login_h = env.spawn_op(move |rt| async move {
        rt.login_remote(
            FfiRemoteLoginTarget::JoinRoom {
                contact_id: room_contact.id,
                password: LoginPasswordSource::Explicit(SecretString::new("rm-adm")),
                password_persistence: LoginPasswordPersistence::PreserveStored,
                use_flood_override: false,
            },
            None,
            clk(3_000, UNIX + 32),
            None,
        )
        .await
    });
    env.reply(
        Some(CommandCode::SendLogin),
        vec![msg_sent([3, 4, 5, 6], 1_000)],
        3_005,
        UNIX + 32,
    );
    let mut r_ok = vec![0x85, 0x01];
    r_ok.extend_from_slice(&room_pk[..6]);
    r_ok.extend_from_slice(&[0x02, 0x01]);
    env.rt
        .inbound_frame(r1.generation, r_ok, clk(3_010, UNIX + 32))
        .unwrap();
    let room_id = room_login_h.join().unwrap().unwrap().id;

    let answer_room_cli = |reply: &str, mono: u64, unix: u32| {
        let (_, _, cli_frame) = env.reply(
            Some(CommandCode::SendMessage),
            vec![msg_sent([4, 5, 6, 7], 1_000)],
            mono,
            unix,
        );
        let wire_prefix = std::str::from_utf8(&cli_frame[13..])
            .ok()
            .and_then(|txt| meshcore::split_echoed_prefix(txt).map(|(p, _)| p.to_owned()))
            .unwrap_or_default();
        let mut frame = vec![
            meshcore::ResponseCode::ContactMessageReceivedV3.as_byte(),
            12,
            0,
            0,
        ];
        frame.extend_from_slice(&room_pk[..6]);
        frame.push(0x01);
        frame.push(meshcore::TextType::CliData.as_byte());
        frame.extend_from_slice(&(unix + 1).to_le_bytes());
        frame.extend_from_slice(format!("{wire_prefix}{reply}").as_bytes());
        env.rt
            .inbound_frame(r1.generation, frame, clk(mono + 5, unix))
            .unwrap();
    };

    let ro_get_h = env.spawn_op(move |rt| async move {
        rt.get_room_allow_read_only(room_id, clk(3_050, UNIX + 33), None)
            .await
    });
    answer_room_cli("> on", 3_055, UNIX + 33);
    assert!(ro_get_h.join().unwrap().unwrap());

    let ro_set_h = env.spawn_op(move |rt| async move {
        rt.set_room_allow_read_only(room_id, false, clk(3_070, UNIX + 34), None)
            .await
    });
    answer_room_cli("OK", 3_075, UNIX + 34);
    ro_set_h.join().unwrap().unwrap();

    let gp_set_h = env.spawn_op(move |rt| async move {
        rt.set_room_guest_password(
            room_id,
            SecretString::new("guest42"),
            clk(3_090, UNIX + 35),
            None,
        )
        .await
    });
    answer_room_cli("OK", 3_095, UNIX + 35);
    gp_set_h.join().unwrap().unwrap();

    env.rt.shutdown();
}

#[test]
fn ffi_repair_telemetry_base_grants_cancels_mid_loop_via_cancel_token() {
    let env = TestEnv::open();
    let r = env.connect_with_fw([0xE0; 16], pk(0xE0), "TelemCancel", 4, 11);
    env.clear();

    let contact_frame_with_flags = |public_key: [u8; 32], name: &str, flags: u8| {
        let mut frame = vec![meshcore::ResponseCode::Contact.as_byte()];
        frame.extend_from_slice(&public_key);
        frame.push(ContactType::Chat.as_byte());
        frame.push(flags);
        frame.push(0xFF);
        frame.extend_from_slice(&[0u8; 64]);
        let mut name_buf = [0u8; 32];
        let nb = name.as_bytes();
        name_buf[..nb.len()].copy_from_slice(nb);
        frame.extend_from_slice(&name_buf);
        frame.extend_from_slice(&UNIX.to_le_bytes());
        frame.extend_from_slice(&0i32.to_le_bytes());
        frame.extend_from_slice(&0i32.to_le_bytes());
        frame.extend_from_slice(&UNIX.to_le_bytes());
        frame
    };
    let (pk1, pk2) = (pk(0xE1), pk(0xE2));
    for (i, (key, name)) in [(pk1, "OrphanA"), (pk2, "OrphanB")].into_iter().enumerate() {
        let mut contact = common::mesh_contact(key, ContactType::Chat, name, vec![]);
        contact.flags = meshcore::ContactFlags::TELEMETRY_LOCATION;
        let mono = 3_010 + (i as u64) * 20;
        let contact = contact.into();
        env.run_async(
            move |rt| async move {
                rt.apply_radio_write(FfiRadioWrite::AddContact { contact }, clk(mono, UNIX + 39))
                    .await
            },
            vec![ok_frame()],
            mono + 5,
            UNIX + 39,
        )
        .expect("add orphan contact");
    }

    let id1 = env
        .rt
        .fetch_contact(FfiContactQuery::ByPublicKey {
            radio_id: r.radio_id,
            public_key: pk1.to_vec(),
        })
        .unwrap()
        .unwrap()
        .id;
    let id2 = env
        .rt
        .fetch_contact(FfiContactQuery::ByPublicKey {
            radio_id: r.radio_id,
            public_key: pk2.to_vec(),
        })
        .unwrap()
        .unwrap()
        .id;
    let (first_id, first_pk, first_name, second_id, second_pk, second_name) = if id1 < id2 {
        (id1, pk1, "OrphanA", id2, pk2, "OrphanB")
    } else {
        (id2, pk2, "OrphanB", id1, pk1, "OrphanA")
    };

    // Enable contacts-only telemetry mode (mode = 1).
    let params_h = env.spawn_op(|rt| async move {
        rt.apply_radio_write(
            FfiRadioWrite::ApplyOtherParams {
                intent: mc1_app::OtherParamsIntent {
                    telemetry_mode_base: Some(1),
                    telemetry_mode_location: Some(1),
                    ..mc1_app::OtherParamsIntent::default()
                },
            },
            clk(3_100, UNIX + 40),
        )
        .await
    });
    env.reply(
        Some(CommandCode::SetOtherParams),
        vec![ok_frame()],
        3_105,
        UNIX + 40,
    );
    params_h.join().unwrap().unwrap();

    let cancel = mc1_ffi::runtime::FfiCancelToken::new();
    let cancel_op = Arc::clone(&cancel);
    let repair_h = env.spawn_op(move |rt| async move {
        rt.repair_telemetry_base_grants(clk(3_200, UNIX + 41), Some(cancel_op))
            .await
    });

    // Contact 1: GetContactByKey -> Contact -> UpdateContact -> Ok.
    let (_, _, read1) = env.reply(
        Some(CommandCode::GetContactByKey),
        vec![contact_frame_with_flags(
            first_pk,
            first_name,
            meshcore::ContactFlags::TELEMETRY_LOCATION.0,
        )],
        3_205,
        UNIX + 41,
    );
    assert_eq!(&read1[1..33], &first_pk);

    let (_, _, upd1) = env.reply(
        Some(CommandCode::UpdateContact),
        vec![ok_frame()],
        3_210,
        UNIX + 41,
    );
    assert_eq!(&upd1[1..33], &first_pk);

    // Contact 2's GetContactByKey is now sent. Ack the write, then cancel via FfiCancelToken.
    let (gen2, wid2, read2) = env.wait_send(Some(CommandCode::GetContactByKey));
    assert_eq!(&read2[1..33], &second_pk);
    env.rt
        .write_completed(gen2, wid2, WriteOutcome::Acked, clk(3_215, UNIX + 41))
        .unwrap();

    cancel.cancel();
    assert!(matches!(repair_h.join().unwrap(), Err(FfiError::Cancelled)));

    // Synchronize the worker by delivering the late Contact reply for contact 2;
    // it must NOT transmit UpdateContact for contact 2.
    env.rt
        .inbound_frame(
            r.generation,
            contact_frame_with_flags(
                second_pk,
                second_name,
                meshcore::ContactFlags::TELEMETRY_LOCATION.0,
            ),
            clk(3_220, UNIX + 41),
        )
        .unwrap();
    env.rt.tick(clk(3_225, UNIX + 41)).unwrap();
    let drained_dirs = env.obs.drain_transport();
    assert!(
        !drained_dirs.iter().any(|d| matches!(
            d,
            TransportDirective::SendFrame { bytes, .. }
                if bytes.first() == Some(&CommandCode::UpdateContact.as_byte())
        )),
        "cancelled repair loop must not transmit UpdateContact for contact 2"
    );

    let first_row = env
        .rt
        .fetch_contact(FfiContactQuery::ById {
            radio_id: Some(r.radio_id),
            contact_id: first_id,
        })
        .unwrap()
        .unwrap();
    assert_ne!(
        first_row.flags & meshcore::ContactFlags::TELEMETRY_BASE.0,
        0
    );

    let second_row = env
        .rt
        .fetch_contact(FfiContactQuery::ById {
            radio_id: Some(r.radio_id),
            contact_id: second_id,
        })
        .unwrap()
        .unwrap();
    assert_eq!(
        second_row.flags & meshcore::ContactFlags::TELEMETRY_BASE.0,
        0
    );

    env.rt.shutdown();
}
