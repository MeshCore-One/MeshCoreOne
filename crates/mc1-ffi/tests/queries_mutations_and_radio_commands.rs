mod common;

use common::*;
use mc1_app::{OpError, RadioField, WriteOutcome};
use mc1_ffi::error::FfiError;
use mc1_ffi::events::*;
use mc1_ffi::ops::*;
use mc1_ffi::queries::*;
use mc1_ffi::runtime::Mc1Runtime;
use mc1_ffi::validate_radio_params;
use mc1_store::backup::dto::ConnectionMethodDto;
use mc1_store::db::{SqliteStore, StoragePaths};
use meshcore::{CommandCode, ContactFlags, ContactType, MeshContact, MeshPath};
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
        block_on(env.rt.apply_radio_write(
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
                },
            },
            clk(5_010, UNIX + 1004),
        )),
        Err(FfiError::InvalidArgument { .. })
    ));
    assert!(matches!(
        block_on(env.rt.request_remote_status(
            FfiRemoteTarget {
                public_key: pk(0x99),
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
    let (dual_id, dual_ble, ble_id, ble_uuid) = (id(0xD1), id(0xD4), id(0xE1), id(0xE4));
    let wifi = ConnectionMethodDto::Wifi {
        display_name: Some("Dual-WiFi".into()),
        host: "192.168.1.40".into(),
        port: 5000,
    };
    let mk = |d, r, p, n: &str, m| {
        let mut x = device_dto(d, id(r), pk(p), n);
        x.firmware_version_string = "1.14.0".into();
        x.max_contacts = 50;
        x.ble_pin = 0;
        x.is_active = false;
        x.connection_methods = m;
        x
    };
    let store = SqliteStore::open(StoragePaths::new(db.clone(), st.clone())).unwrap();
    store
        .save_device(&mk(
            dual_id,
            0xD2,
            0xD3,
            "DualEsp32",
            vec![
                ConnectionMethodDto::Bluetooth {
                    display_name: Some("Dual-BLE".into()),
                    peripheral_uuid: dual_ble,
                },
                wifi.clone(),
            ],
        ))
        .unwrap();
    store
        .save_device(&mk(
            ble_id,
            0xE2,
            0xE3,
            "BleOnly",
            vec![ConnectionMethodDto::Bluetooth {
                display_name: Some("Only-BLE".into()),
                peripheral_uuid: ble_uuid,
            }],
        ))
        .unwrap();
    drop(store);

    let obs = TestObserver::new();
    let rt =
        Mc1Runtime::open(db, st, Arc::clone(&obs) as _, TestSecretStore::new(), false).unwrap();
    assert!(
        rt.transport_connected(dual_id, Some(wifi), None, false, 1_000, UNIX + 10)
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
    assert!(upd.id == dual_id && upd.connection_methods.len() == 1);
    assert!(
        matches!(&upd.connection_methods[0], ConnectionMethodDto::Wifi { host, port: 5000, .. } if host == "192.168.1.40")
    );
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
    assert_eq!(rt.remove_bluetooth_method(ble_uuid).unwrap(), None);
    assert_eq!(
        rt.fetch_devices()
            .unwrap()
            .into_iter()
            .find(|d| d.id == ble_id)
            .unwrap()
            .connection_methods
            .len(),
        1
    );
    rt.shutdown();
}

#[test]
fn prepare_channel_message_ffi_enforces_fw_capability_and_byte_limits() {
    let (_tmp, db, st) = temp_paths();
    let (ra, rb) = (id(0x11), id(0x22));
    let paths = StoragePaths::new(db, st);
    let store = Arc::new(SqliteStore::open(paths.clone()).unwrap());
    let mut old_dev = device_dto(id(1), ra, pk(0xAA), "OldRadio");
    old_dev.firmware_version = 10;
    let mut new_dev = device_dto(id(2), rb, pk(0xBB), "NewRadio");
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
        .prepare_channel_message(ra, "x".repeat(150), false, None)
        .unwrap();
    assert_eq!(exact_old.wire_byte_count, 150);
    assert_eq!(exact_old.max_wire_bytes, 150);
    assert!(exact_old.force_group_text);
    assert!(matches!(
        rt.prepare_channel_message(ra, "x".repeat(151), false, None),
        Err(FfiError::MessageTooLong {
            max: 150,
            actual: 151
        })
    ));

    let ok_new = rt
        .prepare_channel_message(
            rb,
            format!("im4:{}", mc1_codecs::media::encode_base91(&[1u8; 8])),
            false,
            None,
        )
        .unwrap();
    assert!(!ok_new.force_group_text);
    assert_eq!(ok_new.sender_node_name.as_deref(), Some("NewRadio"));
    assert_eq!(ok_new.max_wire_bytes, 165);

    let ok_override = rt
        .prepare_channel_message(
            rb,
            format!("im4:{}", mc1_codecs::media::encode_base91(&[1u8; 8])),
            false,
            Some("OldStoredName".into()),
        )
        .unwrap();
    assert!(!ok_override.force_group_text);
    assert_eq!(
        ok_override.sender_node_name.as_deref(),
        Some("OldStoredName")
    );

    let big_new = format!("im4:{}", mc1_codecs::media::encode_base91(&[2u8; 160]));
    assert!(matches!(
        rt.prepare_channel_message(rb, big_new, false, None),
        Err(FfiError::MessageTooLong { max: 165, actual }) if actual > 165
    ));
    rt.shutdown();
}

#[test]
fn stateless_codec_dedup_envelope_and_sensor_exports_round_trip() {
    let encoded = mc1_ffi::encode_channel_app_data_envelope(vec![0x14, 0x01, 0x02], "Alice".into());
    assert_eq!(
        mc1_ffi::channel_app_data_envelope_framed_len(3, 5) as usize,
        encoded.len()
    );
    let decoded = mc1_ffi::decode_channel_app_data_envelope(encoded).expect("valid envelope");
    assert_eq!(decoded.sender_name, "Alice");
    assert_eq!(decoded.app_payload, vec![0x14, 0x01, 0x02]);
    assert!(mc1_ffi::decode_channel_app_data_envelope(vec![0x80, 0x00, 0x01]).is_none());
    assert!(
        mc1_ffi::decode_channel_app_data_envelope(vec![0x81, 0x81, 0x81, 0x81, 0x01, 0x41])
            .is_none()
    );

    assert_eq!(
        mc1_ffi::room_message_dedup_key(100, vec![0xAA, 0xBB], "hi".into()),
        mc1_codecs::dedup::room_message_dedup_key(100, &[0xAA, 0xBB], "hi")
    );
    let transport = mc1_ffi::infer_message_transport(
        Some(0),
        true,
        "hello".into(),
        Some(100),
        Some("Alice".into()),
        None,
    );
    assert_eq!(transport, mc1_codecs::media::MessageTransport::Text);
    let target = mc1_ffi::channel_reaction_target_for_transport(
        transport,
        Some(0),
        true,
        "hello".into(),
        100,
        None,
        Some("Alice".into()),
        None,
    )
    .expect("reaction target");
    assert_eq!(target.sender_name, "Alice");

    let page = mc1_ffi::parse_sensor_settings_page("1 vars\na=1".into(), 0).unwrap();
    assert_eq!(page.total, 1);
    assert_eq!(page.settings.len(), 1);
    assert!(mc1_ffi::validate_sensor_setting_reply("ok".into()).is_ok());
    assert!(matches!(
        mc1_ffi::validate_sensor_setting_reply("can't find custom var".into()),
        Err(FfiError::Op {
            error: OpError::SensorSettingRejected
        })
    ));
}
