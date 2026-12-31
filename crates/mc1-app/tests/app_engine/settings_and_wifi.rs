use crate::common;
use crate::common::{
    BASE_UNIX, ack_all_writes, clk, contact_frame, contact_id_for, contacts_end_frame,
    contacts_start_frame, device_info_frame, enqueue_dm, ok_frame, open_ready_engine, pk, rx,
    self_info_frame, send_frames, typed_contact, uuid,
};
use mc1_app::{
    AppEngine, AppEngineError, ConfigSections, ContactMutationAction, DirtyScopes, EngineEffect,
    EngineInput, NodeConfig, NodeConfigOtherSettings, NodeConfigRadioSettings, OpCompletion,
    OpError, OtherParamsIntent, PushEvent, RadioWiFiStatus, RemoteOpId, SecretString,
    SettingsCommand, SettingsOutput, SimpleRadioOp, StepError, WriteOutcome, build_other_settings,
    scaled_coordinate_e6, scaled_latitude_e6, scaled_longitude_e6,
};
use mc1_codecs::{LinkGeneration, RadioId};
use mc1_store::db::pool::SqliteStore;
use meshcore::{CommandCode, ContactFlags, ContactType, MeshContact, ResponseCode};

fn apply_settings_ok(
    engine: &mut AppEngine,
    g: LinkGeneration,
    op_id: u64,
    command: SettingsCommand,
    t: u64,
    u: u32,
) -> Vec<u8> {
    let mut fx = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(op_id),
                command,
            },
            clk(t, u),
        )
        .unwrap();
    let mut frame = send_frames(&fx).into_iter().next().expect("1 frame").2;
    let _ = ack_all_writes(engine, &fx, clk(t + 10, u));
    if frame.first() == Some(&CommandCode::GetAllowedRepeatFreq.as_byte()) {
        let mut resp = vec![ResponseCode::AllowedRepeatFreq.as_byte()];
        for freq in [433_000u32, 869_495, 918_000] {
            resp.extend_from_slice(&freq.to_le_bytes());
            resp.extend_from_slice(&freq.to_le_bytes());
        }
        fx = rx(engine, g, resp, clk(t + 15, u));
        frame = send_frames(&fx).into_iter().next().expect("1 frame").2;
        let _ = ack_all_writes(engine, &fx, clk(t + 18, u));
    }
    let rx_followup = rx(engine, g, ok_frame(), clk(t + 20, u));
    if let Some((_, _, next_bytes)) = send_frames(&rx_followup).into_iter().next()
        && next_bytes.first() == Some(&CommandCode::GetAllowedRepeatFreq.as_byte())
    {
        let _ = ack_all_writes(engine, &rx_followup, clk(t + 25, u));
        let mut resp = vec![ResponseCode::AllowedRepeatFreq.as_byte()];
        for freq in [433_000u32, 869_495, 918_000] {
            resp.extend_from_slice(&freq.to_le_bytes());
            resp.extend_from_slice(&freq.to_le_bytes());
        }
        let _ = rx(engine, g, resp, clk(t + 30, u));
    }
    frame
}

fn assert_repeat_state(store: &SqliteStore, rid: RadioId, expected: bool, freq: u32) {
    let dev = store.fetch_device_by_radio_id(rid.0).unwrap().unwrap();
    assert_eq!(dev.client_repeat, expected);
    assert_eq!(dev.frequency, freq);
}

#[test]
fn radio_params_pass_explicit_client_repeat_on_v9_and_keep_sqlite_consistent() {
    let (_dir, store, mut engine, gen_v11, rid) =
        open_ready_engine(11, "v1.11.0", pk(0xE1), "RepeatNode", &[]);

    let rep = apply_settings_ok(
        &mut engine,
        gen_v11,
        800,
        SettingsCommand::ApplyRadioPreset {
            preset_id: "repeat-918".into(),
        },
        4_000,
        4,
    );
    assert_eq!(
        (rep[0], rep.len(), rep[11]),
        (CommandCode::SetRadio.as_byte(), 12, 1)
    );
    assert_repeat_state(&store, rid, true, 918_000);

    let std_f = apply_settings_ok(
        &mut engine,
        gen_v11,
        801,
        SettingsCommand::ApplyRadioPreset {
            preset_id: "us-ca".into(),
        },
        5_000,
        5,
    );
    assert_eq!(
        (std_f[0], std_f.len(), std_f[11]),
        (CommandCode::SetRadio.as_byte(), 12, 0)
    );
    assert_repeat_state(&store, rid, false, 910_525);

    let _ = apply_settings_ok(
        &mut engine,
        gen_v11,
        805,
        SettingsCommand::ApplyRadioPreset {
            preset_id: "repeat-918".into(),
        },
        5_500,
        5,
    );
    assert_repeat_state(&store, rid, true, 918_000);

    let fx_imp = engine
        .step(
            EngineInput::ImportNodeConfig {
                op_id: RemoteOpId(802),
                config: Box::new(NodeConfig {
                    name: None,
                    public_key: None,
                    private_key: None,
                    radio_settings: Some(NodeConfigRadioSettings {
                        frequency: 915_000,
                        bandwidth: 250_000,
                        spreading_factor: 11,
                        coding_rate: 5,
                        tx_power: 20,
                    }),
                    position_settings: None,
                    other_settings: None,
                    channels: None,
                    contacts: None,
                    ..NodeConfig::default()
                }),
                sections: ConfigSections {
                    radio_settings: true,
                    ..ConfigSections::default()
                },
            },
            clk(6_000, 6),
        )
        .unwrap();
    let mut set_radio_frames = Vec::new();
    let mut pending = send_frames(&fx_imp);
    let mut t = 6_010;
    while !pending.is_empty() {
        for (g, w, bytes) in std::mem::take(&mut pending) {
            let cmd_code = bytes[0];
            if cmd_code == CommandCode::SetRadio.as_byte() {
                set_radio_frames.push(bytes.clone());
            }
            let _ = engine
                .step(
                    EngineInput::WriteCompleted {
                        generation: g,
                        write_id: w,
                        outcome: WriteOutcome::Acked,
                    },
                    clk(t, 6),
                )
                .unwrap();
            t += 10;
            let reply = if cmd_code == CommandCode::DeviceQuery.as_byte() {
                let mut di = device_info_frame(11, 100, 1, "v1.11.0");
                di[80] = 1;
                di
            } else if cmd_code == CommandCode::AppStart.as_byte() {
                let mut si = self_info_frame(pk(0xE1), "RepeatNode");
                si[48..52].copy_from_slice(&918_000u32.to_le_bytes());
                si
            } else {
                ok_frame()
            };
            pending.extend(send_frames(&rx(&mut engine, gen_v11, reply, clk(t, 6))));
            t += 10;
        }
    }
    assert_eq!(set_radio_frames.len(), 1);
    assert_eq!(
        (set_radio_frames[0].len(), set_radio_frames[0][11]),
        (12, 0)
    );
    assert_repeat_state(&store, rid, false, 915_000);

    for (i, (preset, freq, bw, sf, cr, preserve)) in [
        (
            "repeat-433",
            910_525u32,
            Some(62_500u32),
            Some(7u8),
            Some(5u8),
            true,
        ),
        ("repeat-869", 906_875, None, None, None, false),
    ]
    .into_iter()
    .enumerate()
    {
        let base = 6_400 + (i as u64) * 200;
        let _ = apply_settings_ok(
            &mut engine,
            gen_v11,
            806 + (i as u64) * 2,
            SettingsCommand::ApplyRadioPreset {
                preset_id: preset.into(),
            },
            base,
            6,
        );
        assert!(
            store
                .fetch_device_by_radio_id(rid.0)
                .unwrap()
                .unwrap()
                .client_repeat
        );
        let frame = apply_settings_ok(
            &mut engine,
            gen_v11,
            807 + (i as u64) * 2,
            SettingsCommand::SetRadioParams {
                frequency_khz: freq,
                bandwidth_hz: bw,
                spreading_factor: sf,
                coding_rate: cr,
                client_repeat: None,
                applied_radio_preset_id: None,
                preserve_live_repeat: preserve,
            },
            base + 100,
            6,
        );
        assert_eq!((frame.len(), frame[11]), (12, 0));
        assert_repeat_state(&store, rid, false, freq);
    }

    let (_dir8, _store8, mut engine8, g8, _rid8) =
        open_ready_engine(8, "v1.8.0", pk(0xE2), "LegacyV8", &[]);
    let v8 = apply_settings_ok(
        &mut engine8,
        g8,
        803,
        SettingsCommand::ApplyRadioPreset {
            preset_id: "us-ca".into(),
        },
        7_000,
        7,
    );
    assert_eq!((v8[0], v8.len()), (CommandCode::SetRadio.as_byte(), 11));

    let fx_unknown = engine8
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(804),
                command: SettingsCommand::ApplyRadioPreset {
                    preset_id: "unknown-preset".into(),
                },
            },
            clk(7_100, 7),
        )
        .unwrap();
    assert!(send_frames(&fx_unknown).is_empty());
    assert!(fx_unknown.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(804),
            result: Err(OpError::InvalidInput),
        })
    )));
}

#[test]
fn other_settings_export_all_seven_fields_and_reject_non_finite_coords_and_repeater_dm() {
    let self_info = meshcore::SelfInfo {
        advertisement_type: ContactType::Repeater,
        tx_power: 17,
        max_tx_power: 22,
        public_key: pk(0xF1),
        latitude_e6: 37_500_000,
        longitude_e6: -122_250_000,
        other_params: meshcore::OtherParamsConfig {
            manual_add_contacts: true,
            telemetry_mode_base: 1,
            telemetry_mode_location: 2,
            telemetry_mode_environment: 3,
            advertisement_location_policy: 2,
            multi_acks: 1,
        },
        radio_frequency_khz: 915_000,
        radio_bandwidth_hz: 250_000,
        radio_spreading_factor: 11,
        radio_coding_rate: 5,
        name: "FullExport".into(),
    };
    assert_eq!(
        build_other_settings(&self_info),
        NodeConfigOtherSettings {
            manual_add_contacts: Some(1),
            advert_location_policy: Some(2),
            telemetry_mode_base: Some(1),
            telemetry_mode_location: Some(2),
            telemetry_mode_environment: Some(3),
            multi_acks: Some(1),
            advertisement_type: Some(2),
        }
    );
    assert_eq!(scaled_latitude_e6(37.5), Some(37_500_000));
    assert_eq!(scaled_longitude_e6(-122.25), Some(-122_250_000));
    assert_eq!(scaled_coordinate_e6(f64::NAN, -90.0, 90.0), None);
    assert_eq!(scaled_latitude_e6(f64::INFINITY), None);
    assert_eq!(scaled_longitude_e6(f64::NEG_INFINITY), None);

    let peer = |key: [u8; 32], name: &str, contact_type: ContactType| MeshContact {
        public_key: key,
        contact_type,
        flags: ContactFlags(0),
        out_path: meshcore::MeshPath::flood(),
        advertised_name: name.into(),
        last_advertisement_secs: BASE_UNIX,
        latitude_e6: 0,
        longitude_e6: 0,
        last_modified_secs: BASE_UNIX,
    };
    let (_dir, store, mut engine, _g, rid) = open_ready_engine(
        11,
        "v1.11.0",
        pk(0xF2),
        "Me",
        &[
            peer(pk(0xF3), "ChatPeer", ContactType::Chat),
            peer(pk(0xF4), "RepeaterPeer", ContactType::Repeater),
            peer(pk(0xF5), "SensorPeer", ContactType::Sensor),
        ],
    );

    let fx_nan = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(901),
                command: SettingsCommand::SetLocation {
                    latitude: Some(f64::NAN),
                    longitude: Some(-122.0),
                    disable_gps: false,
                },
            },
            clk(4_000, 4),
        )
        .unwrap();
    assert!(send_frames(&fx_nan).is_empty());
    assert!(fx_nan.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(901),
            result: Err(OpError::InvalidInput),
        })
    )));

    for (msg_id, key, text) in [(0xA1, 0xF4, "hi repeater"), (0xA2, 0xF5, "hi sensor")] {
        let cid = contact_id_for(&store, rid, &pk(key));
        assert!(matches!(
            enqueue_dm(&mut engine, uuid(msg_id), cid, text, clk(4_010, 4)),
            Err(StepError {
                error: AppEngineError::InvalidState(_),
                ..
            })
        ));
        assert!(store.fetch_message(uuid(msg_id)).unwrap().is_none());
    }

    let chat_id = contact_id_for(&store, rid, &pk(0xF3));
    let fx_chat = enqueue_dm(&mut engine, uuid(0xA3), chat_id, "hi chat", clk(4_030, 4)).unwrap();
    assert!(!send_frames(&fx_chat).is_empty());
    assert!(store.fetch_message(uuid(0xA3)).unwrap().is_some());
}

#[test]
fn radio_wifi_fixes_invalid_input_unavailable_and_reconnect_clears_reboot_pending() {
    let (_dir, _store, mut engine, g1, rid) =
        open_ready_engine(14, "v1.19.0", pk(0xB1), "WifiNode", &[]);
    let cli_reply = |sent: &[u8], s: &str| {
        let prefix = if sent.len() >= 4 && sent[3] == b'|' {
            &sent[1..4]
        } else {
            &[][..]
        };
        [
            &[ResponseCode::CliReply.as_byte()][..],
            prefix,
            s.as_bytes(),
        ]
        .concat()
    };

    for (op_id, ssid, pwd) in [
        (9001, Some(String::new()), None),
        (9002, Some("a".repeat(33)), None),
        (9003, Some("bad\0ssid".into()), None),
        (9004, Some("bad\nssid".into()), None),
        (9005, None, Some(SecretString::new("p".repeat(64)))),
        (9006, None, Some(SecretString::new("bad\rpw"))),
    ] {
        let fx = engine
            .step(
                EngineInput::Settings {
                    op_id: RemoteOpId(op_id),
                    command: SettingsCommand::SaveWiFiCredentials {
                        ssid,
                        password: pwd,
                    },
                },
                clk(4_000, 4),
            )
            .unwrap();
        assert!(send_frames(&fx).is_empty());
        assert!(fx.iter().any(|e| matches!(
            e,
            EngineEffect::Op(OpCompletion::SettingsOpCompleted {
                op_id: id,
                result: Err(OpError::InvalidInput),
            }) if *id == RemoteOpId(op_id)
        )));
    }

    for (op_id, t, is_raw_err) in [(9010u64, 4_100u64, true), (9011, 4_200, false)] {
        let fx_u = engine
            .step(
                EngineInput::Settings {
                    op_id: RemoteOpId(op_id),
                    command: SettingsCommand::ReadWiFiStatus,
                },
                clk(t, 4),
            )
            .unwrap();
        let sent = send_frames(&fx_u)[0].2.clone();
        let _ = ack_all_writes(&mut engine, &fx_u, clk(t + 5, 4));
        let reply = if is_raw_err {
            vec![ResponseCode::Error.as_byte(), 1]
        } else {
            cli_reply(&sent, "Unknown command")
        };
        let fx_done = rx(&mut engine, g1, reply, clk(t + 10, 4));
        assert!(fx_done.iter().any(|e| matches!(
            e,
            EngineEffect::Op(OpCompletion::SettingsOpCompleted {
                op_id: id,
                result: Ok(SettingsOutput::WiFiStatus(RadioWiFiStatus::Unavailable)),
            }) if *id == RemoteOpId(op_id)
        )));
    }

    let fx_ok = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(9012),
                command: SettingsCommand::ReadWiFiStatus,
            },
            clk(4_300, 4),
        )
        .unwrap();
    let mut last_sent = send_frames(&fx_ok)[0].2.clone();
    let _ = ack_all_writes(&mut engine, &fx_ok, clk(4_305, 4));
    let mut last_fx = Vec::new();
    for (i, reply) in ["> 1", "> MeshNet", "> connected", "> 192.168.1.42"]
        .into_iter()
        .enumerate()
    {
        let t = 4_310 + (i as u64) * 20;
        let step_fx = rx(&mut engine, g1, cli_reply(&last_sent, reply), clk(t, 4));
        if let Some((_, _, next_bytes)) = send_frames(&step_fx).into_iter().next() {
            last_sent = next_bytes;
        }
        let _ = ack_all_writes(&mut engine, &step_fx, clk(t + 5, 4));
        last_fx = step_fx;
    }
    assert!(last_fx.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(9012),
            result: Ok(SettingsOutput::WiFiStatus(RadioWiFiStatus::Supported {
                enabled: true,
                network_name: Some(ssid),
                associated: true,
                ip_address: Some(ip),
            })),
        }) if ssid == "MeshNet" && ip == "192.168.1.42"
    )));

    let fx_clr = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(9020),
                command: SettingsCommand::ClearWiFi,
            },
            clk(4_500, 5),
        )
        .unwrap();
    assert_eq!(send_frames(&fx_clr).len(), 1);
    let sent_clr = send_frames(&fx_clr)[0].2.clone();
    let _ = ack_all_writes(&mut engine, &fx_clr, clk(4_505, 5));
    let fx_clr_done = rx(
        &mut engine,
        g1,
        cli_reply(&sent_clr, "> wifi config cleared (reboot to apply)"),
        clk(4_510, 5),
    );
    assert!(send_frames(&fx_clr_done).is_empty());
    assert!(fx_clr_done.iter().any(|e| matches!(
        e,
        EngineEffect::Push(PushEvent::RadioWiFiChanged {
            radio_id,
            reboot_pending: true,
        }) if *radio_id == rid
    )));
    assert!(fx_clr_done.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(9020),
            result: Ok(SettingsOutput::Unit),
        })
    )));

    let _ = engine
        .step(
            EngineInput::TransportDisconnected {
                generation: g1,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clk(4_600, 6),
        )
        .unwrap();
    let (g2, fx_ready2) = common::drive_to_ready(
        &mut engine,
        common::ReadySpec {
            t0_ms: 5_000,
            unix_delta: 7,
            ..common::ReadySpec::standard(pk(0xB1), "WifiNode", &[])
        },
    );
    assert_ne!(g2, g1);
    assert!(fx_ready2.iter().any(|e| matches!(
        e,
        EngineEffect::Push(PushEvent::RadioWiFiChanged {
            radio_id,
            reboot_pending: false,
        }) if *radio_id == rid
    )));
}

#[test]
fn settings_and_other_params_serialize_without_mid_session_app_start() {
    let (_dir, store, mut engine, g, rid) =
        open_ready_engine(14, "v1.19.0", pk(0xB2), "SerialNode", &[]);
    let mut sent_codes = Vec::new();
    let record = |e: &mut AppEngine, fx: &[EngineEffect], t: u64, codes: &mut Vec<u8>| {
        for (_, _, bytes) in send_frames(fx) {
            codes.push(bytes[0]);
        }
        let _ = ack_all_writes(e, fx, clk(t, 5));
    };

    let fx1 = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(9101),
                command: SettingsCommand::ApplyOtherParams {
                    intent: OtherParamsIntent {
                        manual_add_contacts: Some(true),
                        ..OtherParamsIntent::default()
                    },
                },
            },
            clk(4_000, 4),
        )
        .unwrap();
    let fx2 = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(9102),
                command: SettingsCommand::ApplyOtherParams {
                    intent: OtherParamsIntent {
                        multi_acks: Some(2),
                        ..OtherParamsIntent::default()
                    },
                },
            },
            clk(4_005, 4),
        )
        .unwrap();
    assert_eq!(send_frames(&fx1).len(), 1);
    assert!(send_frames(&fx2).is_empty());
    record(&mut engine, &fx1, 4_010, &mut sent_codes);
    let fx_ack1 = rx(&mut engine, g, ok_frame(), clk(4_020, 4));
    assert_eq!(send_frames(&fx_ack1).len(), 1);
    record(&mut engine, &fx_ack1, 4_025, &mut sent_codes);
    let fx_ack2 = rx(&mut engine, g, ok_frame(), clk(4_030, 4));
    assert!(fx_ack2.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(9102),
            result: Ok(SettingsOutput::Unit),
        })
    )));
    let dev = store.fetch_device_by_radio_id(rid.0).unwrap().unwrap();
    assert!(dev.manual_add_contacts && dev.multi_acks == 2);

    let fx_ref = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(9103),
                command: SettingsCommand::RefreshDeviceInfo,
            },
            clk(4_040, 4),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_ref)[0].2[0],
        CommandCode::AppStart.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_ref, clk(4_042, 4));
    let mut updated_si = self_info_frame(pk(0xB2), "RefreshedNode");
    updated_si[44] = 2;
    updated_si[47] = 1;
    let fx_ref_done = rx(&mut engine, g, updated_si, clk(4_045, 4));
    assert!(fx_ref_done.iter().any(|e| matches!(
        e,
        EngineEffect::Dirty(s)
            if s.contains(DirtyScopes::DEVICES | DirtyScopes::SETTINGS)
    )));
    assert!(fx_ref_done.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(9103),
            result: Ok(SettingsOutput::SelfInfo(info)),
        }) if info.name == "RefreshedNode"
            && info.other_params.manual_add_contacts
            && info.other_params.multi_acks == 2
    )));
    assert_eq!(
        store
            .fetch_device_by_radio_id(rid.0)
            .unwrap()
            .unwrap()
            .node_name,
        "RefreshedNode"
    );

    let fx_noop = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(9105),
                command: SettingsCommand::ApplyOtherParams {
                    intent: OtherParamsIntent {
                        multi_acks: Some(2),
                        ..OtherParamsIntent::default()
                    },
                },
            },
            clk(4_048, 4),
        )
        .unwrap();
    assert!(send_frames(&fx_noop).is_empty());
    assert!(!fx_noop.iter().any(|e| matches!(e, EngineEffect::Dirty(_))));
    assert!(fx_noop.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(9105),
            result: Ok(SettingsOutput::Unit),
        })
    )));

    let fx_gps = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(9104),
                command: SettingsCommand::SetDeviceGpsEnabled { enabled: true },
            },
            clk(4_050, 4),
        )
        .unwrap();
    record(&mut engine, &fx_gps, 4_055, &mut sent_codes);
    let fx_gps_done = rx(&mut engine, g, ok_frame(), clk(4_060, 4));
    assert!(fx_gps_done.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(9104),
            result: Ok(SettingsOutput::DeviceGpsState(s)),
        }) if s.is_supported && s.is_enabled
    )));
    assert!(!sent_codes.is_empty());
    assert!(!sent_codes.contains(&CommandCode::AppStart.as_byte()));
}

#[test]
fn local_ops_cancel_emits_typed_completions_and_poweroff_handles_cli_reply_and_silence() {
    let peer = typed_contact(0x61, ContactType::Chat, "CancelPeer", 0xAA);
    let (_dir, store, mut engine, _g, rid) =
        open_ready_engine(14, "v1.19.0", pk(0x60), "LocalOps", &[peer]);
    let peer_cid = contact_id_for(&store, rid, &pk(0x61));

    let mut step_and_cancel = |id: u64, input: EngineInput, ms: u64| {
        let _ = engine.step(input, clk(ms, 10)).unwrap();
        engine
            .step(
                EngineInput::CancelEngineOp {
                    op_id: RemoteOpId(id),
                },
                clk(ms + 10, 10),
            )
            .unwrap()
    };
    assert!(
        step_and_cancel(
            1001,
            EngineInput::Settings {
                op_id: RemoteOpId(1001),
                command: SettingsCommand::SetNodeName {
                    name: "Renamed".into(),
                },
            },
            1_000,
        )
        .iter()
        .any(|e| matches!(
            e,
            EngineEffect::Op(OpCompletion::SettingsOpCompleted {
                op_id: RemoteOpId(1001),
                result: Err(OpError::Cancelled),
            })
        ))
    );
    assert!(
        step_and_cancel(
            1002,
            EngineInput::Settings {
                op_id: RemoteOpId(1002),
                command: SettingsCommand::RunRadioCli {
                    command: SecretString::new("get name"),
                },
            },
            1_020,
        )
        .iter()
        .any(|e| matches!(
            e,
            EngineEffect::Op(OpCompletion::SettingsOpCompleted {
                op_id: RemoteOpId(1002),
                result: Err(OpError::Cancelled),
            })
        ))
    );
    assert!(
        step_and_cancel(
            1003,
            EngineInput::ContactMutation {
                op_id: RemoteOpId(1003),
                contact_id: peer_cid,
                action: ContactMutationAction::SetFavorite { is_favorite: true },
            },
            1_040,
        )
        .iter()
        .any(|e| matches!(
            e,
            EngineEffect::Op(OpCompletion::ContactMutationCompleted {
                op_id: RemoteOpId(1003),
                contact_id,
                result: Err(OpError::Cancelled),
            }) if *contact_id == peer_cid
        ))
    );
    assert!(
        step_and_cancel(
            1004,
            EngineInput::SimpleRadioCommand {
                op_id: RemoteOpId(1004),
                op: SimpleRadioOp::GetBattery,
            },
            1_060,
        )
        .iter()
        .any(|e| matches!(
            e,
            EngineEffect::Op(OpCompletion::RadioCommandCompleted {
                op_id: RemoteOpId(1004),
                result: Err(OpError::Cancelled),
            })
        ))
    );

    let _ = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(1005),
                command: SettingsCommand::RunRadioCli {
                    command: SecretString::new("get wifi.pwd"),
                },
            },
            clk(1_080, 10),
        )
        .unwrap();
    let fx_lock = engine
        .step(
            EngineInput::ProtectedDataWillBecomeUnavailable,
            clk(1_090, 10),
        )
        .unwrap();
    assert!(fx_lock.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(1005),
            result: Err(OpError::DeviceLocked),
        })
    )));

    let (_dir2, _store2, mut engine2, g2, _rid2) =
        open_ready_engine(14, "v1.19.0", pk(0x62), "PowerOffNode", &[]);
    for (id, ms, sec, reply) in [
        (1006u64, 2_000u64, 20u32, Some(&b"Unknown command"[..])),
        (1007, 2_500, 25, Some(&b""[..])),
        (1008, 3_000, 30, None),
    ] {
        let fx = engine2
            .step(
                EngineInput::Settings {
                    op_id: RemoteOpId(id),
                    command: SettingsCommand::PowerOffRadio,
                },
                clk(ms, sec),
            )
            .unwrap();
        assert_eq!(send_frames(&fx).len(), 1);
        let _ = ack_all_writes(&mut engine2, &fx, clk(ms + 5, sec));
        let done = if let Some(body) = reply {
            rx(
                &mut engine2,
                g2,
                [&[ResponseCode::CliReply.as_byte()][..], body].concat(),
                clk(ms + 10, sec),
            )
        } else {
            let dl = engine2.next_deadline().expect("poweroff grace deadline");
            engine2.step(EngineInput::Tick, clk(dl.0, sec + 1)).unwrap()
        };
        assert!(done.iter().any(|e| matches!(
            e,
            EngineEffect::Op(OpCompletion::SettingsOpCompleted {
                op_id,
                result,
            }) if *op_id == RemoteOpId(id)
                && matches!(
                    (reply.is_some(), result),
                    (true, Err(OpError::PowerOffUnsupported)) | (false, Ok(SettingsOutput::Unit))
                )
        )));
    }
}

#[test]
fn single_shot_settings_commands_serialize_strictly_behind_multi_step_preset() {
    let (_dir, _store, mut engine, g, _rid) =
        open_ready_engine(14, "v1.19.0", pk(0x63), "LaneOrder", &[]);
    let preset_id = mc1_app::RADIO_PRESETS
        .iter()
        .find(|p| p.path_hash_size.is_some())
        .unwrap()
        .id
        .to_owned();
    let step_s = |e: &mut AppEngine, id: u64, command: SettingsCommand, t: u64| {
        e.step(
            EngineInput::Settings {
                op_id: RemoteOpId(id),
                command,
            },
            clk(t, 10),
        )
        .unwrap()
    };

    let fx0 = step_s(
        &mut engine,
        1101,
        SettingsCommand::ApplyRadioPreset { preset_id },
        1_000,
    );
    assert_eq!(send_frames(&fx0)[0].2[0], CommandCode::SetRadio.as_byte());
    let _ = ack_all_writes(&mut engine, &fx0, clk(1_005, 10));
    assert!(
        send_frames(&step_s(
            &mut engine,
            1102,
            SettingsCommand::SetPathHashMode {
                width: meshcore::RoutingHashWidth::ThreeByte,
            },
            1_010
        ))
        .is_empty()
    );
    assert!(
        send_frames(&step_s(
            &mut engine,
            1103,
            SettingsCommand::RebootRadio,
            1_015
        ))
        .is_empty()
    );

    let fx1 = rx(&mut engine, g, ok_frame(), clk(1_020, 10));
    let f1 = send_frames(&fx1);
    assert!(
        f1.len() == 1
            && f1[0].2[0] == CommandCode::SetPathHashMode.as_byte()
            && f1[0].2.last() != Some(&2)
    );
    let _ = ack_all_writes(&mut engine, &fx1, clk(1_025, 10));

    let fx2 = rx(&mut engine, g, ok_frame(), clk(1_030, 10));
    assert!(fx2.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(1101),
            result: Ok(SettingsOutput::Unit)
        })
    )));
    assert_eq!(
        send_frames(&fx2)[0].2,
        vec![CommandCode::SetPathHashMode.as_byte(), 0, 2]
    );
    let _ = ack_all_writes(&mut engine, &fx2, clk(1_035, 10));

    let fx3 = rx(&mut engine, g, ok_frame(), clk(1_040, 10));
    assert!(fx3.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(1102),
            result: Ok(SettingsOutput::PathHashMode(
                meshcore::RoutingHashWidth::ThreeByte
            ))
        })
    )));
    assert_eq!(send_frames(&fx3)[0].2[0], CommandCode::Reboot.as_byte());
    let _ = ack_all_writes(&mut engine, &fx3, clk(1_045, 10));

    let fx_drop = engine
        .step(
            EngineInput::TransportDisconnected {
                generation: g,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clk(1_050, 10),
        )
        .unwrap();
    assert!(fx_drop.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(1103),
            result: Ok(SettingsOutput::Unit)
        })
    )));
}

#[test]
fn watchlist_removal_and_unfavorite_succeed_after_contact_role_changes_to_sensor() {
    let mut rep = typed_contact(0x77, ContactType::Repeater, "ReflashedNode", 0);
    let (_dir, store, mut engine, g, rid) =
        open_ready_engine(14, "v1.19.0", pk(0x11), "Me", std::slice::from_ref(&rep));
    let cid = contact_id_for(&store, rid, &pk(0x77));

    let fx_add = engine
        .step(
            EngineInput::ContactMutation {
                op_id: RemoteOpId(1201),
                contact_id: cid,
                action: ContactMutationAction::SetWatchlistWrite { is_member: true },
            },
            clk(1_000, 10),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_add)[0].2[0],
        CommandCode::GetContactByKey.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_add, clk(1_005, 10));
    let fx_upd = rx(&mut engine, g, contact_frame(&rep), clk(1_010, 10));
    assert_eq!(
        send_frames(&fx_upd)[0].2[0],
        CommandCode::UpdateContact.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_upd, clk(1_015, 10));
    let fx_added = rx(&mut engine, g, ok_frame(), clk(1_020, 10));
    assert!(fx_added.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::ContactMutationCompleted {
            op_id: RemoteOpId(1201),
            contact_id,
            result: Ok(()),
        }) if *contact_id == cid
    )));

    rep.contact_type = ContactType::Sensor;
    rep.flags = ContactFlags::FAVORITE;
    rep.last_modified_secs = BASE_UNIX + 100;
    let mut adv_frame = vec![ResponseCode::Advertisement.as_byte()];
    adv_frame.extend_from_slice(&pk(0xFE));
    let _ = rx(&mut engine, g, adv_frame, clk(1_500, 15));
    let adv_dl = engine.next_deadline().unwrap().0;
    let fx_adv = engine.step(EngineInput::Tick, clk(adv_dl, 20)).unwrap();
    assert_eq!(
        send_frames(&fx_adv)[0].2[0],
        CommandCode::GetContacts.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_adv, clk(adv_dl + 5, 20));
    let _ = rx(
        &mut engine,
        g,
        contacts_start_frame(1),
        clk(adv_dl + 10, 20),
    );
    let _ = rx(&mut engine, g, contact_frame(&rep), clk(adv_dl + 15, 20));
    let _ = rx(
        &mut engine,
        g,
        contacts_end_frame(Some(BASE_UNIX + 100)),
        clk(adv_dl + 20, 20),
    );
    let updated = store
        .fetch_contact_without_avatar_by_id(cid)
        .unwrap()
        .unwrap();
    assert_eq!(updated.node_type, mc1_store::ContactNodeType::Sensor);
    assert!(updated.is_my_node && updated.is_favorite);

    let fx_blocked_unfav = engine
        .step(
            EngineInput::ContactMutation {
                op_id: RemoteOpId(1202),
                contact_id: cid,
                action: ContactMutationAction::SetFavorite { is_favorite: false },
            },
            clk(2_100, 21),
        )
        .unwrap();
    assert!(fx_blocked_unfav.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::ContactMutationCompleted {
            op_id: RemoteOpId(1202),
            contact_id,
            result: Err(OpError::RemoveFromWatchlistBeforeUnfavorite),
        }) if *contact_id == cid
    )));

    let fx_rm = engine
        .step(
            EngineInput::ContactMutation {
                op_id: RemoteOpId(1203),
                contact_id: cid,
                action: ContactMutationAction::SetWatchlistWrite { is_member: false },
            },
            clk(2_200, 22),
        )
        .unwrap();
    assert!(fx_rm.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::ContactMutationCompleted {
            op_id: RemoteOpId(1203),
            contact_id,
            result: Ok(()),
        }) if *contact_id == cid
    )));
    assert!(
        !store
            .fetch_contact_without_avatar_by_id(cid)
            .unwrap()
            .unwrap()
            .is_my_node
    );

    let fx_unfav = engine
        .step(
            EngineInput::ContactMutation {
                op_id: RemoteOpId(1204),
                contact_id: cid,
                action: ContactMutationAction::SetFavorite { is_favorite: false },
            },
            clk(2_300, 23),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_unfav)[0].2[0],
        CommandCode::GetContactByKey.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_unfav, clk(2_305, 23));
    let fx_unfav_w = rx(&mut engine, g, contact_frame(&rep), clk(2_310, 23));
    assert_eq!(
        send_frames(&fx_unfav_w)[0].2[0],
        CommandCode::UpdateContact.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_unfav_w, clk(2_315, 23));
    let fx_unfav_done = rx(&mut engine, g, ok_frame(), clk(2_320, 23));
    assert!(fx_unfav_done.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::ContactMutationCompleted {
            op_id: RemoteOpId(1204),
            contact_id,
            result: Ok(()),
        }) if *contact_id == cid
    )));
    assert!(
        !store
            .fetch_contact_without_avatar_by_id(cid)
            .unwrap()
            .unwrap()
            .is_favorite
    );
}

#[test]
fn apply_radio_preset_below_fw10_clears_preset_id_on_path_hash_mismatch_and_preserves_when_compatible()
 {
    let (_dir, store, mut engine, g, rid) =
        open_ready_engine(9, "v1.9.0", pk(0xE9), "LegacyV9", &[]);

    let apply_and_check = |engine: &mut AppEngine, op_id: u64, preset_id: &str, t: u64, u: u32| {
        let fx = engine
            .step(
                EngineInput::Settings {
                    op_id: RemoteOpId(op_id),
                    command: SettingsCommand::ApplyRadioPreset {
                        preset_id: preset_id.into(),
                    },
                },
                clk(t, u),
            )
            .unwrap();
        let frames = send_frames(&fx);
        assert_eq!(frames.len(), 1);
        assert_eq!(frames[0].2[0], CommandCode::SetRadio.as_byte());
        let _ = ack_all_writes(engine, &fx, clk(t + 5, u));
        let fx_done = rx(engine, g, ok_frame(), clk(t + 10, u));
        assert!(
            send_frames(&fx_done).is_empty(),
            "FW<10 must not emit SetPathHashMode"
        );
        assert!(fx_done.iter().any(|e| matches!(
            e,
            EngineEffect::Op(OpCompletion::SettingsOpCompleted {
                op_id: id,
                result: Ok(SettingsOutput::Unit),
            }) if *id == RemoteOpId(op_id)
        )));
    };

    apply_and_check(&mut engine, 1301, "us-ca", 2_000, 2);
    assert_eq!(
        store
            .fetch_device_by_radio_id(rid.0)
            .unwrap()
            .unwrap()
            .applied_radio_preset_id
            .as_deref(),
        Some("us-ca")
    );

    apply_and_check(&mut engine, 1302, "ca", 2_100, 2);
    assert_eq!(
        store
            .fetch_device_by_radio_id(rid.0)
            .unwrap()
            .unwrap()
            .applied_radio_preset_id,
        None
    );

    apply_and_check(&mut engine, 1303, "nz-lr", 2_200, 2);
    assert_eq!(
        store
            .fetch_device_by_radio_id(rid.0)
            .unwrap()
            .unwrap()
            .applied_radio_preset_id
            .as_deref(),
        Some("nz-lr")
    );

    apply_and_check(&mut engine, 1304, "nz-narrow", 2_300, 2);
    assert_eq!(
        store
            .fetch_device_by_radio_id(rid.0)
            .unwrap()
            .unwrap()
            .applied_radio_preset_id,
        None
    );
}

#[test]
fn contact_mutations_reject_remove_and_block_on_virtual_local_cli_while_allowing_peer_and_unblock()
{
    let self_pk = pk(0x41);
    let v_pk = mc1_codecs::zc_vcontact_public_key(&self_pk).unwrap();
    let v_contact = crate::common::chat_contact(0x00, "Radio CLI", 0xFF, vec![]);
    let v_contact = meshcore::MeshContact {
        public_key: v_pk,
        ..v_contact
    };
    let mut peer = crate::common::chat_contact(0x42, "NormalPeer", 0xFF, vec![]);
    peer.flags = meshcore::ContactFlags::REMOTE_CLI_ALLOWED;

    let (_dir, store, mut engine, g, rid) = open_ready_engine(
        14,
        "v1.19.0",
        self_pk,
        "SelfRadio",
        &[v_contact.clone(), peer.clone()],
    );

    let v_dto = store
        .fetch_contact_without_avatar_by_public_key(rid.0, &v_pk)
        .unwrap()
        .unwrap();
    assert!(v_dto.is_virtual_local_cli);
    let peer_dto = store
        .fetch_contact_without_avatar_by_public_key(rid.0, &peer.public_key)
        .unwrap()
        .unwrap();
    assert!(!peer_dto.is_virtual_local_cli);

    let fx_rm_v = engine
        .step(
            EngineInput::ContactMutation {
                op_id: RemoteOpId(1401),
                contact_id: v_dto.id,
                action: ContactMutationAction::RemoveContact,
            },
            clk(2_000, 20),
        )
        .unwrap();
    assert!(send_frames(&fx_rm_v).is_empty());
    assert!(fx_rm_v.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::ContactMutationCompleted {
            op_id: RemoteOpId(1401),
            contact_id,
            result: Err(OpError::VirtualLocalCliNotAllowed),
        }) if *contact_id == v_dto.id
    )));
    assert!(
        store
            .fetch_contact_without_avatar_by_id(v_dto.id)
            .unwrap()
            .is_some()
    );

    let fx_blk_v = engine
        .step(
            EngineInput::ContactMutation {
                op_id: RemoteOpId(1402),
                contact_id: v_dto.id,
                action: ContactMutationAction::SetBlocked { is_blocked: true },
            },
            clk(2_050, 20),
        )
        .unwrap();
    assert!(send_frames(&fx_blk_v).is_empty());
    assert!(fx_blk_v.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::ContactMutationCompleted {
            op_id: RemoteOpId(1402),
            contact_id,
            result: Err(OpError::VirtualLocalCliNotAllowed),
        }) if *contact_id == v_dto.id
    )));
    assert!(
        !store
            .fetch_contact_without_avatar_by_id(v_dto.id)
            .unwrap()
            .unwrap()
            .is_blocked
    );

    let fx_unblk_v = engine
        .step(
            EngineInput::ContactMutation {
                op_id: RemoteOpId(1403),
                contact_id: v_dto.id,
                action: ContactMutationAction::SetBlocked { is_blocked: false },
            },
            clk(2_075, 20),
        )
        .unwrap();
    assert!(send_frames(&fx_unblk_v).is_empty());
    assert!(fx_unblk_v.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::ContactMutationCompleted {
            op_id: RemoteOpId(1403),
            contact_id,
            result: Ok(()),
        }) if *contact_id == v_dto.id
    )));

    let fx_blk_peer = engine
        .step(
            EngineInput::ContactMutation {
                op_id: RemoteOpId(1404),
                contact_id: peer_dto.id,
                action: ContactMutationAction::SetBlocked { is_blocked: true },
            },
            clk(2_100, 21),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_blk_peer)[0].2[0],
        CommandCode::GetContactByKey.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_blk_peer, clk(2_105, 21));
    let fx_blk_peer_w = rx(&mut engine, g, contact_frame(&peer), clk(2_110, 21));
    assert_eq!(
        send_frames(&fx_blk_peer_w)[0].2[0],
        CommandCode::UpdateContact.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_blk_peer_w, clk(2_115, 21));
    let fx_blk_peer_done = rx(&mut engine, g, ok_frame(), clk(2_120, 21));
    assert!(fx_blk_peer_done.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::ContactMutationCompleted {
            op_id: RemoteOpId(1404),
            contact_id,
            result: Ok(()),
        }) if *contact_id == peer_dto.id
    )));
    let blocked_peer = store
        .fetch_contact_without_avatar_by_id(peer_dto.id)
        .unwrap()
        .unwrap();
    assert!(blocked_peer.is_blocked);
    assert_eq!(
        blocked_peer.flags & meshcore::ContactFlags::REMOTE_CLI_ALLOWED.0,
        0
    );

    let fx_unblk_peer = engine
        .step(
            EngineInput::ContactMutation {
                op_id: RemoteOpId(1405),
                contact_id: peer_dto.id,
                action: ContactMutationAction::SetBlocked { is_blocked: false },
            },
            clk(2_150, 21),
        )
        .unwrap();
    assert!(fx_unblk_peer.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::ContactMutationCompleted {
            op_id: RemoteOpId(1405),
            contact_id,
            result: Ok(()),
        }) if *contact_id == peer_dto.id
    )));
    assert!(
        !store
            .fetch_contact_without_avatar_by_id(peer_dto.id)
            .unwrap()
            .unwrap()
            .is_blocked
    );

    let fx_rm_peer = engine
        .step(
            EngineInput::ContactMutation {
                op_id: RemoteOpId(1406),
                contact_id: peer_dto.id,
                action: ContactMutationAction::RemoveContact,
            },
            clk(2_200, 22),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_rm_peer)[0].2[0],
        CommandCode::RemoveContact.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_rm_peer, clk(2_205, 22));
    let fx_rm_peer_done = rx(&mut engine, g, ok_frame(), clk(2_210, 22));
    assert!(fx_rm_peer_done.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::ContactMutationCompleted {
            op_id: RemoteOpId(1406),
            contact_id,
            result: Ok(()),
        }) if *contact_id == peer_dto.id
    )));
    assert!(
        store
            .fetch_contact_without_avatar_by_id(peer_dto.id)
            .unwrap()
            .is_none()
    );
}

#[test]
fn live_session_client_repeat_and_self_info_take_precedence_over_drifted_sqlite() {
    let (_dir, store, mut engine, g, rid) =
        open_ready_engine(11, "v1.11.0", pk(0xE9), "LiveFirst", &[]);

    let _ = apply_settings_ok(
        &mut engine,
        g,
        2_001,
        SettingsCommand::ApplyRadioPreset {
            preset_id: "repeat-918".into(),
        },
        4_000,
        4,
    );
    let _ = apply_settings_ok(
        &mut engine,
        g,
        2_002,
        SettingsCommand::SetLocation {
            latitude: Some(37.5),
            longitude: Some(-122.25),
            disable_gps: false,
        },
        4_100,
        4,
    );
    let _ = apply_settings_ok(
        &mut engine,
        g,
        2_003,
        SettingsCommand::ApplyOtherParams {
            intent: OtherParamsIntent {
                manual_add_contacts: Some(true),
                multi_acks: Some(1),
                ..OtherParamsIntent::default()
            },
        },
        4_200,
        4,
    );

    let live_si = engine.session().unwrap().self_info().unwrap().clone();
    assert_eq!(live_si.radio_bandwidth_hz, 62_500);
    assert_eq!(live_si.radio_spreading_factor, 7);
    assert_eq!(live_si.radio_coding_rate, 8);
    assert_eq!(live_si.longitude_e6, -122_250_000);
    assert!(live_si.other_params.manual_add_contacts);
    assert_eq!(live_si.other_params.multi_acks, 1);

    store
        .update_connection_device(rid.0, |mut d| {
            d.client_repeat = false;
            d.bandwidth = 250_000;
            d.spreading_factor = 12;
            d.coding_rate = 5;
            d.manual_add_contacts = false;
            d.multi_acks = 0;
            d.latitude = 10.0;
            d.longitude = 20.0;
            Some(d)
        })
        .unwrap();
    let drifted = store.fetch_device_by_radio_id(rid.0).unwrap().unwrap();
    assert!(!drifted.client_repeat);
    assert_eq!(drifted.bandwidth, 250_000);

    let radio_frame = apply_settings_ok(
        &mut engine,
        g,
        2_004,
        SettingsCommand::SetRadioParams {
            frequency_khz: 918_000,
            bandwidth_hz: None,
            spreading_factor: None,
            coding_rate: None,
            client_repeat: None,
            applied_radio_preset_id: None,
            preserve_live_repeat: true,
        },
        4_300,
        4,
    );
    assert_eq!(radio_frame[0], CommandCode::SetRadio.as_byte());
    assert_eq!(
        u32::from_le_bytes(radio_frame[5..9].try_into().unwrap()),
        62_500
    );
    assert_eq!(radio_frame[9], 7);
    assert_eq!(radio_frame[10], 8);
    assert_eq!(radio_frame.get(11).copied(), Some(1));

    let other_frame = apply_settings_ok(
        &mut engine,
        g,
        2_005,
        SettingsCommand::ApplyOtherParams {
            intent: OtherParamsIntent {
                telemetry_mode_base: Some(2),
                ..OtherParamsIntent::default()
            },
        },
        4_400,
        4,
    );
    assert_eq!(other_frame[0], CommandCode::SetOtherParams.as_byte());
    assert_eq!(other_frame[1], 1);
    assert_eq!(other_frame[2] & 0x03, 2);
    assert_eq!(other_frame[4], 1);

    let coord_frame = apply_settings_ok(
        &mut engine,
        g,
        2_006,
        SettingsCommand::SetLocation {
            latitude: Some(38.0),
            longitude: None,
            disable_gps: false,
        },
        4_500,
        4,
    );
    assert_eq!(coord_frame[0], CommandCode::SetCoordinates.as_byte());
    assert_eq!(
        i32::from_le_bytes(coord_frame[1..5].try_into().unwrap()),
        38_000_000
    );
    assert_eq!(
        i32::from_le_bytes(coord_frame[5..9].try_into().unwrap()),
        -122_250_000
    );
}

#[test]
fn get_device_gps_state_and_repair_telemetry_base_grants() {
    let mut chat_orphan = typed_contact(0x91, ContactType::Chat, "OrphanChat", 0x00);
    chat_orphan.flags = ContactFlags::TELEMETRY_LOCATION;
    let mut chat_already = typed_contact(0x92, ContactType::Chat, "AlreadyGranted", 0x00);
    chat_already.flags =
        ContactFlags(ContactFlags::TELEMETRY_BASE.0 | ContactFlags::TELEMETRY_LOCATION.0);
    let mut rep_ignored = typed_contact(0x93, ContactType::Repeater, "RepNode", 0x00);
    rep_ignored.flags = ContactFlags::TELEMETRY_LOCATION;

    let (_dir, store, mut engine, g, rid) = open_ready_engine(
        11,
        "v1.11.0",
        pk(0x90),
        "TelemNode",
        &[chat_orphan.clone(), chat_already, rep_ignored],
    );
    let orphan_id = contact_id_for(&store, rid, &pk(0x91));

    let fx_gps = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(2_100),
                command: SettingsCommand::GetDeviceGpsState,
            },
            clk(4_000, 4),
        )
        .unwrap();
    let gps_frames = send_frames(&fx_gps);
    assert_eq!(gps_frames.len(), 1);
    assert_eq!(gps_frames[0].2[0], CommandCode::GetCustomVars.as_byte());
    let _ = ack_all_writes(&mut engine, &fx_gps, clk(4_005, 4));
    let mut cv = vec![ResponseCode::CustomVars.as_byte()];
    cv.extend_from_slice(b"gps: 1 ,foo:bar");
    let fx_gps_done = rx(&mut engine, g, cv, clk(4_010, 4));
    assert!(fx_gps_done.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(2_100),
            result: Ok(SettingsOutput::DeviceGpsState(mc1_app::DeviceGpsState {
                is_supported: true,
                is_enabled: true,
            })),
        })
    )));

    let fx_noop = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(2_101),
                command: SettingsCommand::RepairTelemetryBaseGrants,
            },
            clk(4_100, 4),
        )
        .unwrap();
    assert!(send_frames(&fx_noop).is_empty());
    assert!(fx_noop.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(2_101),
            result: Ok(SettingsOutput::TelemetryBaseGrantsRepaired(ids)),
        }) if ids.is_empty()
    )));

    // Mode 2 (TELEM_MODE_ALLOW_ALL / everyone) must NOT repair per-contact base grants.
    let _ = apply_settings_ok(
        &mut engine,
        g,
        2_102,
        SettingsCommand::ApplyOtherParams {
            intent: OtherParamsIntent {
                telemetry_mode_base: Some(2),
                telemetry_mode_location: Some(2),
                ..OtherParamsIntent::default()
            },
        },
        4_150,
        4,
    );
    let fx_everyone_noop = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(2_104),
                command: SettingsCommand::RepairTelemetryBaseGrants,
            },
            clk(4_180, 4),
        )
        .unwrap();
    assert!(send_frames(&fx_everyone_noop).is_empty());
    assert!(fx_everyone_noop.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(2_104),
            result: Ok(SettingsOutput::TelemetryBaseGrantsRepaired(ids)),
        }) if ids.is_empty()
    )));

    // Mode 1 (TELEM_MODE_ALLOW_FLAGS / contacts) repairs missing base grants.
    let _ = apply_settings_ok(
        &mut engine,
        g,
        2_105,
        SettingsCommand::ApplyOtherParams {
            intent: OtherParamsIntent {
                telemetry_mode_base: Some(1),
                telemetry_mode_location: Some(1),
                ..OtherParamsIntent::default()
            },
        },
        4_200,
        4,
    );

    let fx_rep = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(2_103),
                command: SettingsCommand::RepairTelemetryBaseGrants,
            },
            clk(4_300, 5),
        )
        .unwrap();
    let read_frames = send_frames(&fx_rep);
    assert_eq!(read_frames.len(), 1);
    assert_eq!(read_frames[0].2[0], CommandCode::GetContactByKey.as_byte());
    assert_eq!(&read_frames[0].2[1..33], &pk(0x91));
    let _ = ack_all_writes(&mut engine, &fx_rep, clk(4_305, 5));

    let fx_upd = rx(&mut engine, g, contact_frame(&chat_orphan), clk(4_310, 5));
    let upd_frames = send_frames(&fx_upd);
    assert_eq!(upd_frames.len(), 1);
    assert_eq!(upd_frames[0].2[0], CommandCode::UpdateContact.as_byte());
    let written_flags = upd_frames[0].2[34];
    assert_eq!(
        written_flags & (ContactFlags::TELEMETRY_BASE.0 | ContactFlags::TELEMETRY_LOCATION.0),
        ContactFlags::TELEMETRY_BASE.0 | ContactFlags::TELEMETRY_LOCATION.0
    );
    let _ = ack_all_writes(&mut engine, &fx_upd, clk(4_315, 5));

    let fx_rep_done = rx(&mut engine, g, ok_frame(), clk(4_320, 5));
    assert!(fx_rep_done.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(2_103),
            result: Ok(SettingsOutput::TelemetryBaseGrantsRepaired(ids)),
        }) if ids == &[orphan_id]
    )));
    assert!(
        fx_rep_done
            .iter()
            .any(|e| e.dirty_scopes().contains(DirtyScopes::CONTACTS))
    );
    let updated = store
        .fetch_contact_without_avatar_by_id(orphan_id)
        .unwrap()
        .unwrap();
    assert_eq!(
        updated.flags & (ContactFlags::TELEMETRY_BASE.0 | ContactFlags::TELEMETRY_LOCATION.0),
        ContactFlags::TELEMETRY_BASE.0 | ContactFlags::TELEMETRY_LOCATION.0
    );
}

#[test]
fn repair_telemetry_base_grants_cancels_mid_loop_without_updating_second_contact() {
    let mut c1 = typed_contact(0xA1, ContactType::Chat, "OrphanOne", 0x00);
    c1.flags = ContactFlags::TELEMETRY_LOCATION;
    let mut c2 = typed_contact(0xA2, ContactType::Chat, "OrphanTwo", 0x00);
    c2.flags = ContactFlags::TELEMETRY_LOCATION;

    let (_dir, store, mut engine, g, rid) = open_ready_engine(
        11,
        "v1.11.0",
        pk(0xA0),
        "CancelNode",
        &[c1.clone(), c2.clone()],
    );
    let c1_id = contact_id_for(&store, rid, &pk(0xA1));
    let c2_id = contact_id_for(&store, rid, &pk(0xA2));
    let (first_id, first_c, second_id, second_c) = if c1_id < c2_id {
        (c1_id, c1, c2_id, c2)
    } else {
        (c2_id, c2, c1_id, c1)
    };

    let _ = apply_settings_ok(
        &mut engine,
        g,
        2_200,
        SettingsCommand::ApplyOtherParams {
            intent: OtherParamsIntent {
                telemetry_mode_base: Some(1),
                telemetry_mode_location: Some(1),
                ..OtherParamsIntent::default()
            },
        },
        4_200,
        4,
    );

    let op_id = RemoteOpId(2_201);
    let fx_start = engine
        .step(
            EngineInput::Settings {
                op_id,
                command: SettingsCommand::RepairTelemetryBaseGrants,
            },
            clk(4_300, 5),
        )
        .unwrap();
    let read1 = send_frames(&fx_start);
    assert_eq!(read1.len(), 1);
    assert_eq!(read1[0].2[0], CommandCode::GetContactByKey.as_byte());
    assert_eq!(&read1[0].2[1..33], &first_c.public_key);
    let _ = ack_all_writes(&mut engine, &fx_start, clk(4_305, 5));

    let fx_upd1 = rx(&mut engine, g, contact_frame(&first_c), clk(4_310, 5));
    let upd1 = send_frames(&fx_upd1);
    assert_eq!(upd1.len(), 1);
    assert_eq!(upd1[0].2[0], CommandCode::UpdateContact.as_byte());
    let _ = ack_all_writes(&mut engine, &fx_upd1, clk(4_315, 5));

    // Completing contact 1's UpdateContact advances the loop to contact 2's GetContactByKey.
    let fx_read2 = rx(&mut engine, g, ok_frame(), clk(4_320, 5));
    let read2 = send_frames(&fx_read2);
    assert_eq!(read2.len(), 1);
    assert_eq!(read2[0].2[0], CommandCode::GetContactByKey.as_byte());
    assert_eq!(&read2[0].2[1..33], &second_c.public_key);
    let _ = ack_all_writes(&mut engine, &fx_read2, clk(4_325, 5));

    // Cancel mid-loop before contact 2's UpdateContact is sent.
    let fx_cancel = engine
        .step(EngineInput::CancelEngineOp { op_id }, clk(4_330, 5))
        .unwrap();
    assert!(fx_cancel.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::SettingsOpCompleted {
            op_id: id,
            result: Err(OpError::Cancelled),
        }) if *id == op_id
    )));
    assert!(
        fx_cancel
            .iter()
            .any(|e| e.dirty_scopes().contains(DirtyScopes::CONTACTS))
    );

    // Late radio reply for contact 2's GetContactByKey must NOT transmit UpdateContact.
    let fx_late = rx(&mut engine, g, contact_frame(&second_c), clk(4_335, 5));
    assert!(send_frames(&fx_late).is_empty());

    let first_row = store
        .fetch_contact_without_avatar_by_id(first_id)
        .unwrap()
        .unwrap();
    assert_ne!(first_row.flags & ContactFlags::TELEMETRY_BASE.0, 0);

    let second_row = store
        .fetch_contact_without_avatar_by_id(second_id)
        .unwrap()
        .unwrap();
    assert_eq!(second_row.flags & ContactFlags::TELEMETRY_BASE.0, 0);
}
