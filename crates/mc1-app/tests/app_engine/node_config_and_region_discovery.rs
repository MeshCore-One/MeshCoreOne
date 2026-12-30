use crate::common::raw::{
    ack_writes, clock, complete_handshake, decode_hex, err_frame, fixture_path, hex_lower,
    mesh_contact_for, message_sent_frame, ok_frame, open_engine, rx, seed_pubkey, seed_uuid, tick,
};
use mc1_app::{
    ConfigSections, DISCOVER_RATE_LIMIT_MAX, EngineEffect, EngineInput, ImportAction, NodeConfig,
    NodeConfigContact, OpError, PairingOutcome, REGION_DISCOVERY_LISTEN_MS, RegionDiscoveryOutcome,
    RemoteOpId, extract_trace_snr, plan_channel_writes, plan_config_import,
    supports_ad_hoc_repeater_request,
};
use mc1_store::store::watchlist::zc_vcontact_public_key;
use meshcore::{
    ChannelInfo, CommandCode, ContactType, ErrorCode, FLOOD_PATH_LEN_SENTINEL, ResponseCode,
    Secret, parse_rx_log,
};
use serde_json::Value;
use std::collections::BTreeMap;

fn hex32(h: &str) -> [u8; 32] {
    decode_hex(h).try_into().expect("32-byte hex")
}
fn hex16(h: &str) -> [u8; 16] {
    decode_hex(h).try_into().expect("16-byte hex")
}
fn slot(index: u8, name: &str, secret: [u8; 16], is_configured: bool) -> ChannelInfo {
    ChannelInfo {
        index,
        name: if is_configured {
            name.into()
        } else {
            String::new()
        },
        secret: Secret::new(secret),
    }
}
fn cfg_contact(name: &str, pk: [u8; 32]) -> NodeConfigContact {
    NodeConfigContact {
        contact_type: 1,
        name: name.into(),
        custom_name: None,
        public_key: hex_lower(&pk),
        flags: 0,
        latitude: "0.0".into(),
        longitude: "0.0".into(),
        last_advert: 20,
        last_modified: 20,
        out_path: None,
        path_hash_mode: None,
    }
}

#[test]
fn parity_fixture_node_config_and_region_discovery() {
    let env: Value = serde_json::from_str(
        &std::fs::read_to_string(fixture_path("node_config_and_region_discovery.json")).unwrap(),
    )
    .unwrap();
    assert_eq!(
        env["scenario"].as_str(),
        Some("node_config_and_region_discovery")
    );
    let p = &env["payload"];
    let cfg: NodeConfig = serde_json::from_str(p["sampleConfigJson"].as_str().unwrap()).unwrap();
    let dbg = format!("{cfg:?}");
    assert!(dbg.contains("[REDACTED]") && !dbg.contains("42424242"));
    assert_eq!(
        cfg,
        serde_json::from_str::<NodeConfig>(&serde_json::to_string(&cfg).unwrap()).unwrap()
    );

    let existing_ch = [
        slot(0, "Public", hex16("8b3387e9c5cdea6ac9e5edbaa115cd72"), true),
        slot(1, "OpsOld", hex16("101112131415161718191a1b1c1d1e1f"), true),
        slot(
            2,
            "#alerts",
            hex16("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"),
            true,
        ),
        slot(3, "", [0; 16], false),
    ];
    let bob_pk = hex32("6339000000000000000000000000000000000000000000000000000000000063");
    let mut bob = mesh_contact_for(
        bob_pk,
        "UnchangedBob",
        ContactType::Chat,
        FLOOD_PATH_LEN_SENTINEL,
        Vec::new(),
        0,
    );
    (bob.last_advertisement_secs, bob.last_modified_secs) = (50, 50);
    let plan = plan_config_import(
        &cfg,
        ConfigSections::all(),
        4,
        10,
        22,
        &existing_ch,
        &BTreeMap::from([(bob_pk, bob)]),
        None,
        None,
        None,
        None,
    )
    .unwrap();
    let has_private_key = plan
        .iter()
        .any(|a| matches!(a, ImportAction::IdentitySwitchover(_)));
    let node_name = plan.iter().find_map(|a| match a {
        ImportAction::NodeName(name) => Some(name.as_str()),
        _ => None,
    });
    let channel_writes: Vec<_> = plan
        .iter()
        .filter_map(|a| match a {
            ImportAction::Channel(w) => Some(w),
            _ => None,
        })
        .collect();
    let contact_records: Vec<_> = plan
        .iter()
        .filter_map(|a| match a {
            ImportAction::Contact(c) => Some(c),
            _ => None,
        })
        .collect();
    let (_, channels_overwrite_existing) =
        plan_channel_writes(cfg.channels.as_deref().unwrap_or(&[]), 4, &existing_ch).unwrap();
    let ps = &p["planSummary"];
    assert_eq!(
        (has_private_key, node_name, channels_overwrite_existing),
        (
            ps["hasPrivateKey"].as_bool().unwrap(),
            ps["nodeName"].as_str(),
            ps["channelsOverwriteExisting"].as_bool().unwrap()
        )
    );
    let cw = ps["channelWrites"].as_array().unwrap();
    assert_eq!(channel_writes.len(), cw.len());
    for (g, w) in channel_writes.iter().zip(cw) {
        assert_eq!(
            (g.index, g.name.as_str(), hex_lower(&*g.secret).as_str()),
            (
                w["index"].as_u64().unwrap() as u8,
                w["name"].as_str().unwrap(),
                w["secretHex"].as_str().unwrap()
            )
        );
    }
    let cr = ps["contactRecords"].as_array().unwrap();
    assert_eq!(contact_records.len(), cr.len());
    for (g, w) in contact_records.iter().zip(cr) {
        assert_eq!(
            (
                hex_lower(&g.public_key).as_str(),
                g.advertised_name.as_str(),
                g.last_modified_secs
            ),
            (
                w["publicKeyHex"].as_str().unwrap(),
                w["name"].as_str().unwrap(),
                w["lastModified"].as_u64().unwrap() as u32
            )
        );
    }

    let (live_pk, imp_pk) = (
        seed_pubkey(11),
        hex32("114b000000000000000000000000000000000000000000000000000000000011"),
    );
    let (live_vk, imp_vk) = (
        zc_vcontact_public_key(&live_pk).unwrap(),
        zc_vcontact_public_key(&imp_pk).unwrap(),
    );
    let over_cap: BTreeMap<_, _> = (1..=5u8)
        .map(|i| (seed_pubkey(200 + i), format!("Existing{i}")))
        .chain([(live_vk, "LiveV".into())])
        .map(|(pk, n)| {
            let mut c = mesh_contact_for(
                pk,
                &n,
                ContactType::Chat,
                FLOOD_PATH_LEN_SENTINEL,
                Vec::new(),
                0,
            );
            (c.last_advertisement_secs, c.last_modified_secs) = (10, 10);
            (pk, c)
        })
        .collect();
    let upd_cfg = NodeConfig {
        public_key: Some(hex_lower(&imp_pk)),
        contacts: Some(vec![
            cfg_contact("Existing1Updated", seed_pubkey(201)),
            cfg_contact("LiveV", live_vk),
            cfg_contact("ImportedV", imp_vk),
        ]),
        ..NodeConfig::default()
    };
    let only_c = ConfigSections {
        contacts: true,
        ..ConfigSections::default()
    };
    let op = plan_config_import(
        &upd_cfg,
        only_c,
        4,
        3,
        22,
        &[],
        &over_cap,
        Some(live_pk),
        None,
        None,
        None,
    )
    .unwrap();
    let op_contacts: Vec<_> = op
        .iter()
        .filter_map(|a| match a {
            ImportAction::Contact(c) => Some(c),
            _ => None,
        })
        .collect();
    assert_eq!(
        (op_contacts.len(), op_contacts[0].advertised_name.as_str()),
        (1, "Existing1Updated")
    );
    let mut one_new = upd_cfg;
    one_new
        .contacts
        .as_mut()
        .unwrap()
        .push(cfg_contact("BrandNew", seed_pubkey(250)));
    assert_eq!(
        plan_config_import(
            &one_new,
            only_c,
            4,
            3,
            22,
            &[],
            &over_cap,
            Some(live_pk),
            None,
            None,
            None,
        )
        .unwrap_err(),
        OpError::ContactCapacityExceeded {
            needed: 1,
            available: 0
        }
    );

    for v in p["adHocSupportVectors"].as_array().unwrap() {
        assert_eq!(
            supports_ad_hoc_repeater_request(
                v["firmwareVersion"].as_u64().unwrap() as u8,
                v["firmwareVersionString"].as_str().unwrap()
            ),
            v["supportsAdHocRepeaterRequest"].as_bool().unwrap()
        );
    }
    let trace_cases = [
        (
            "260208f6785634120000000000",
            6.25f64,
            Some((0x1234_5678u32, Some(-2.5))),
        ),
        ("2600785634120000000000", 3.5, Some((0x1234_5678u32, None))),
        ("26007856341200000000", 3.5, None),
        ("2601100102", 1.0, None),
    ];
    for (raw_hex, lsnr, expected) in trace_cases {
        let parsed = parse_rx_log(
            Some((lsnr * 4.0).round() as i8),
            Some(-70),
            &decode_hex(raw_hex),
        )
        .unwrap();
        match (extract_trace_snr(&parsed), expected) {
            (Some((tag, ls, rs)), Some((et, ers))) => {
                assert_eq!(tag, et);
                assert!((ls - lsnr).abs() < 1e-6);
                assert_eq!(rs, ers);
            }
            (None, None) => {}
            other => panic!("unexpected {other:?} for {raw_hex}"),
        }
    }
}

#[test]
fn v13_uncached_region_discovery_queries_without_sqlite_rows() {
    let (_d, store, mut e) = open_engine();
    let (g, _, _) = complete_handshake(
        &mut e,
        seed_pubkey(0x11),
        "Radio-v13",
        13,
        None,
        clock(1_000, 10),
    );
    let rid = e.active().unwrap().radio_id().unwrap();
    let uncached_pk = seed_pubkey(0x99);
    assert!(
        store
            .fetch_repeater_contacts_without_avatars(rid.0)
            .unwrap()
            .is_empty()
    );
    assert!(store.fetch_discovered_nodes(rid.0).unwrap().is_empty());

    let tag: u32 = 0x1234_ABCD;
    let fx_start = e
        .step(
            EngineInput::DiscoverRegions {
                op_id: RemoteOpId(501),
                known_regions: Vec::new(),
                tag,
            },
            clock(2_000, 20),
        )
        .unwrap();
    let start_writes = ack_writes(&mut e, &fx_start, clock(2_010, 20));
    assert_eq!(start_writes[0].2[0], CommandCode::SendControlData.as_byte());
    let _ = rx(&mut e, g, ok_frame(), clock(2_020, 20));

    let mut disc_frame = vec![
        ResponseCode::ControlData.as_byte(),
        12,
        -70i8 as u8,
        0,
        0x90 | ContactType::Repeater.as_byte(),
        8,
    ];
    disc_frame.extend_from_slice(&tag.to_le_bytes());
    disc_frame.extend_from_slice(&uncached_pk);
    let _ = rx(&mut e, g, disc_frame, clock(2_100, 20));

    let fx_due = tick(&mut e, clock(2_020 + REGION_DISCOVERY_LISTEN_MS + 10, 35));
    let get_writes = ack_writes(
        &mut e,
        &fx_due,
        clock(2_020 + REGION_DISCOVERY_LISTEN_MS + 20, 35),
    );
    assert_eq!(get_writes.len(), 1);
    assert_eq!(get_writes[0].2[0], CommandCode::GetContactByKey.as_byte());

    let fx_anon = rx(
        &mut e,
        g,
        err_frame(ErrorCode::NotFound.as_byte()),
        clock(2_020 + REGION_DISCOVERY_LISTEN_MS + 30, 35),
    );
    let anon_writes = ack_writes(
        &mut e,
        &fx_anon,
        clock(2_020 + REGION_DISCOVERY_LISTEN_MS + 40, 35),
    );
    assert_eq!(anon_writes.len(), 1);
    assert_eq!(anon_writes[0].2[0], CommandCode::SendAnonReq.as_byte());
    assert_eq!(&anon_writes[0].2[1..33], &uncached_pk);

    let req_tag = [0xAA, 0xBB, 0xCC, 0xDD];
    let _ = rx(
        &mut e,
        g,
        message_sent_frame(0, req_tag, 2_000),
        clock(2_020 + REGION_DISCOVERY_LISTEN_MS + 50, 35),
    );
    let mut regions_frame = vec![ResponseCode::BinaryResponse.as_byte(), 0];
    regions_frame.extend_from_slice(&req_tag);
    regions_frame.extend_from_slice(&1_700_000_000u32.to_le_bytes());
    regions_frame.extend_from_slice(b"US,EU");
    let fx_done = rx(
        &mut e,
        g,
        regions_frame,
        clock(2_020 + REGION_DISCOVERY_LISTEN_MS + 60, 35),
    );
    assert!(fx_done.iter().any(|x| matches!(
        x,
        EngineEffect::Op(mc1_app::OpCompletion::RegionDiscoveryCompleted {
            op_id: RemoteOpId(501),
            outcome: RegionDiscoveryOutcome::Completed {
                new_regions,
                any_table_full: false,
                all_repeaters_table_full: false,
            },
        }) if new_regions == &vec!["EU".to_owned(), "US".to_owned()]
    )));
}

#[test]
fn runtime_caches_partition_by_radio_id_and_invalidate_on_erase_and_backup_import() {
    let (_d, _store, mut e) = open_engine();
    let pk_a = seed_pubkey(0xA1);
    let pk_b = seed_pubkey(0xB2);

    let (ga, _, _) = complete_handshake(&mut e, pk_a, "Radio-A", 13, None, clock(1_000, 10));
    let rid_a = e.session().unwrap().radio_id();

    let shared_room_id = seed_uuid(0x41);
    let shared_admin_id = seed_uuid(0x42);

    let (gb, _, _) = complete_handshake(&mut e, pk_b, "Radio-B", 13, None, clock(2_000, 20));
    let rid_b = e.session().unwrap().radio_id();
    assert_ne!(rid_a, rid_b);

    assert!(e.mark_room_membership_connected(rid_a, shared_room_id));
    assert!(e.mark_room_membership_connected(rid_b, shared_room_id));
    assert!(e.mark_remote_admin_target_connected(rid_a, shared_admin_id));
    assert!(e.mark_remote_admin_target_connected(rid_b, shared_admin_id));

    assert!(e.mark_room_membership_disconnected(rid_a, shared_room_id));
    assert!(!e.is_room_membership_connected(rid_a, shared_room_id));
    assert!(e.is_room_membership_connected(rid_b, shared_room_id));
    assert!(e.mark_room_membership_connected(rid_a, shared_room_id));

    let exhaust_discover_quota = |engine: &mut mc1_app::AppEngine,
                                  g: mc1_codecs::LinkGeneration,
                                  op_base: u64,
                                  t_base: u64| {
        for i in 0..u64::from(DISCOVER_RATE_LIMIT_MAX) {
            let t = t_base + i * 50;
            let fx = engine
                .step(
                    EngineInput::DiscoverRegions {
                        op_id: RemoteOpId(op_base + i),
                        known_regions: Vec::new(),
                        tag: (op_base + i) as u32,
                    },
                    clock(t, (t / 1_000) as u32),
                )
                .unwrap();
            let writes = ack_writes(engine, &fx, clock(t + 10, (t / 1_000) as u32));
            assert_eq!(writes.len(), 1);
            assert_eq!(writes[0].2[0], CommandCode::SendControlData.as_byte());
            let _ = rx(
                engine,
                g,
                err_frame(ErrorCode::NotFound.as_byte()),
                clock(t + 20, (t / 1_000) as u32),
            );
        }
        let fx_limited = engine
            .step(
                EngineInput::DiscoverRegions {
                    op_id: RemoteOpId(op_base + 99),
                    known_regions: Vec::new(),
                    tag: (op_base + 99) as u32,
                },
                clock(t_base + 500, ((t_base + 500) / 1_000) as u32),
            )
            .unwrap();
        assert!(fx_limited.iter().any(|ev| matches!(
            ev,
            EngineEffect::Op(mc1_app::OpCompletion::RegionDiscoveryCompleted {
                op_id,
                outcome: RegionDiscoveryOutcome::RateLimited,
            }) if *op_id == RemoteOpId(op_base + 99)
        )));
    };

    let (ga2, _, _) = complete_handshake(&mut e, pk_a, "Radio-A", 13, None, clock(3_000, 30));
    assert_eq!(e.session().unwrap().radio_id(), rid_a);
    let _ = (ga, gb);
    assert!(e.is_remote_admin_target_connected(rid_a, shared_admin_id));
    assert!(!e.is_remote_admin_target_connected(rid_b, shared_admin_id));
    assert!(e.mark_remote_admin_target_connected(rid_b, shared_admin_id));
    exhaust_discover_quota(&mut e, ga2, 1_000, 4_000);

    let (gb2, _, _) = complete_handshake(&mut e, pk_b, "Radio-B", 13, None, clock(5_000, 50));
    assert_eq!(e.session().unwrap().radio_id(), rid_b);
    assert!(e.is_room_membership_connected(rid_a, shared_room_id));
    assert!(e.is_room_membership_connected(rid_b, shared_room_id));
    assert!(!e.is_remote_admin_target_connected(rid_a, shared_admin_id));
    assert!(e.is_remote_admin_target_connected(rid_b, shared_admin_id));
    assert!(e.mark_remote_admin_target_connected(rid_a, shared_admin_id));

    exhaust_discover_quota(&mut e, gb2, 2_000, 6_000);

    let _ = e
        .step(
            EngineInput::BeginRadioErase {
                radio_id: rid_a,
                is_factory_reset: false,
            },
            clock(7_000, 70),
        )
        .unwrap();
    let _ = e
        .step(
            EngineInput::PairingRemoved {
                radio_id: rid_a,
                outcome: PairingOutcome::Removed,
            },
            clock(7_050, 70),
        )
        .unwrap();
    assert!(!e.is_room_membership_connected(rid_a, shared_room_id));
    assert!(!e.is_remote_admin_target_connected(rid_a, shared_admin_id));
    assert!(e.is_room_membership_connected(rid_b, shared_room_id));
    assert!(e.is_remote_admin_target_connected(rid_b, shared_admin_id));

    let fx_b_still_limited = e
        .step(
            EngineInput::DiscoverRegions {
                op_id: RemoteOpId(2_200),
                known_regions: Vec::new(),
                tag: 2_200,
            },
            clock(7_100, 71),
        )
        .unwrap();
    assert!(fx_b_still_limited.iter().any(|ev| matches!(
        ev,
        EngineEffect::Op(mc1_app::OpCompletion::RegionDiscoveryCompleted {
            op_id: RemoteOpId(2_200),
            outcome: RegionDiscoveryOutcome::RateLimited,
        })
    )));

    let _ = e
        .step(
            EngineInput::DisconnectRequested {
                fail_pending_acks: false,
            },
            clock(7_200, 72),
        )
        .unwrap();
    let _ = e
        .step(EngineInput::BackupImportCommitted, clock(7_250, 72))
        .unwrap();
    assert!(e.connected_room_memberships().is_empty());
    assert!(e.connected_remote_admin_targets().is_empty());

    let (gb3, _, _) = complete_handshake(&mut e, pk_b, "Radio-B", 13, None, clock(8_000, 80));
    assert_eq!(e.session().unwrap().radio_id(), rid_b);
    let fx_after_backup = e
        .step(
            EngineInput::DiscoverRegions {
                op_id: RemoteOpId(3_000),
                known_regions: Vec::new(),
                tag: 3_000,
            },
            clock(8_500, 85),
        )
        .unwrap();
    let writes = ack_writes(&mut e, &fx_after_backup, clock(8_510, 85));
    assert_eq!(writes.len(), 1);
    assert_eq!(writes[0].2[0], CommandCode::SendControlData.as_byte());
    let _ = rx(&mut e, gb3, ok_frame(), clock(8_520, 85));
}

#[test]
fn export_node_config_excludes_virtual_local_cli_and_includes_peer_contact() {
    use crate::common::raw::{contact_frame, contacts_end_frame, contacts_start_frame};

    let (_d, _store, mut e) = open_engine();
    let self_pk = seed_pubkey(0x55);
    let v_pk = zc_vcontact_public_key(&self_pk).unwrap();
    let peer_pk = seed_pubkey(0x77);
    let (g, _, _) = complete_handshake(&mut e, self_pk, "ExportRadio", 14, None, clock(1_000, 10));

    let fx_start = e
        .step(
            EngineInput::ExportNodeConfig {
                op_id: RemoteOpId(601),
                sections: ConfigSections {
                    contacts: true,
                    ..ConfigSections::default()
                },
            },
            clock(2_000, 20),
        )
        .unwrap();
    let writes = ack_writes(&mut e, &fx_start, clock(2_010, 20));
    assert_eq!(writes.len(), 1);
    assert_eq!(writes[0].2[0], CommandCode::GetContacts.as_byte());

    let v_contact = mesh_contact_for(
        v_pk,
        "LocalCli",
        ContactType::Chat,
        FLOOD_PATH_LEN_SENTINEL,
        Vec::new(),
        0,
    );
    let peer = mesh_contact_for(peer_pk, "PeerAlpha", ContactType::Chat, 1, vec![0xAA], 1);
    let _ = rx(&mut e, g, contacts_start_frame(2), clock(2_020, 20));
    let _ = rx(&mut e, g, contact_frame(&v_contact), clock(2_030, 20));
    let _ = rx(&mut e, g, contact_frame(&peer), clock(2_040, 20));
    let fx_done = rx(&mut e, g, contacts_end_frame(Some(20)), clock(2_050, 20));

    let exported = fx_done
        .iter()
        .find_map(|x| match x {
            EngineEffect::Op(mc1_app::OpCompletion::NodeConfigExported {
                op_id: RemoteOpId(601),
                result: Ok(cfg),
            }) => Some(cfg.clone()),
            _ => None,
        })
        .expect("NodeConfigExported");
    let contacts = exported.contacts.expect("contacts section");
    assert_eq!(contacts.len(), 1);
    assert_eq!(contacts[0].name, "PeerAlpha");
    assert_eq!(contacts[0].public_key, hex_lower(&peer_pk));
}
