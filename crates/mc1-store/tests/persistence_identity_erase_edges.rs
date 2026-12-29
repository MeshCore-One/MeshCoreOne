#![forbid(unsafe_code)]

mod common;

use crate::common::persistence_seeds::{
    make_contact_frame, make_device, make_msg, open_temp_store, seed_pubkey, seed_uuid,
};
use mc1_codecs::{ChannelId, ChannelSlotIndex};
use mc1_store::StorageError;
use mc1_store::backup::dto::RoomMessageDto;
use mc1_store::channel_slots::{PersistedChannelSlot, diff_channel_slots};
use mc1_store::store::{
    ChannelTextRulesDecision, ChannelTextRulesInput, TextRule, TextRuleLookIn, TextRuleMatchKind,
    TextRulesKind, TextRulesPreference, TextRulesSelection,
};
use meshcore::{ChannelInfo, ChannelSecret, ContactType};
use rusqlite::params;
use std::collections::BTreeMap;

fn sync_channels(
    store: &mc1_store::db::SqliteStore,
    radio_id: [u8; 16],
    configured: &[ChannelInfo],
    unconfigured: &[u8],
) -> Vec<PersistedChannelSlot> {
    let existing = store.fetch_channels(radio_id).unwrap();
    let prior: Vec<PersistedChannelSlot> = existing
        .into_iter()
        .filter_map(|c| {
            let secret = ChannelSecret::from_slice(&c.secret).ok()?;
            Some(PersistedChannelSlot {
                id: ChannelId(c.id),
                slot: ChannelSlotIndex(c.index),
                name: c.name,
                secret,
            })
        })
        .collect();
    let unconf: Vec<ChannelSlotIndex> =
        unconfigured.iter().copied().map(ChannelSlotIndex).collect();
    let plan = diff_channel_slots(&prior, configured, &unconf, None);
    store
        .apply_channel_batch_sync_plan(radio_id, &plan)
        .unwrap()
}

fn save_channel(
    store: &mc1_store::db::SqliteStore,
    radio_id: [u8; 16],
    info: &ChannelInfo,
) -> [u8; 16] {
    let _ = sync_channels(store, radio_id, std::slice::from_ref(info), &[]);
    store
        .fetch_channel_by_index(radio_id, info.index)
        .unwrap()
        .unwrap()
        .id
}

#[test]
fn pending_radio_erase_blocks_backup_export_and_commit_and_keeps_reads_consistent() {
    use mc1_store::BackupError;
    use mc1_store::backup::commit::commit_staged_backup;
    use mc1_store::backup::export::{ExportMetadata, export_backup};
    use mc1_store::backup::stage::{BackupSource, stage_backup};
    use mc1_store::store::messages::MESSAGE_DIRECTION_INCOMING;
    use std::sync::atomic::AtomicBool;

    let (dir, store) = open_temp_store();
    let cancel = AtomicBool::new(false);
    let (live_id, live_rid) = (seed_uuid(100), seed_uuid(101));
    let (erase_id, erase_rid) = (seed_uuid(102), seed_uuid(103));
    let live_dev = make_device(
        live_id,
        live_rid,
        seed_pubkey(0x11, 1).to_vec(),
        "Live",
        true,
        vec![],
        vec![],
    );
    let erase_dev = make_device(
        erase_id,
        erase_rid,
        seed_pubkey(0x22, 1).to_vec(),
        "Erasing",
        false,
        vec![],
        vec![],
    );
    store.save_device(&live_dev).unwrap();
    store.save_device(&erase_dev).unwrap();

    let ch_info = ChannelInfo {
        index: 0,
        name: "General".to_owned(),
        secret: [0xAA; 16].into(),
    };
    let erase_ch_id = save_channel(&store, erase_rid, &ch_info);
    let erase_msg_id = seed_uuid(110);
    store
        .save_message(&make_msg(
            erase_msg_id,
            erase_rid,
            None,
            Some(0),
            "pending-erase-msg",
            1_700_000_010,
            1_700_000_010.0,
            MESSAGE_DIRECTION_INCOMING,
            2,
        ))
        .unwrap();
    let erase_sess = store
        .reuse_or_create_remote_node_session(&mc1_store::store::rooms::RoomSessionPresentation {
            radio_id: erase_rid,
            public_key: seed_pubkey(0x33, 1).to_vec(),
            name: "Room".to_owned(),
            role: 3,
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    let erase_rm_id = seed_uuid(111);
    store
        .insert_outgoing_room_message(&RoomMessageDto {
            id: erase_rm_id,
            session_id: erase_sess.id,
            author_key_prefix: vec![0x01, 0x02, 0x03, 0x04, 0x05, 0x06],
            author_name: Some("Alice".to_owned()),
            text: "room-msg".to_owned(),
            timestamp: 1_700_000_020,
            created_at: 1_700_000_020.0,
            is_from_self: true,
            deduplication_key: "rm-erase-1".to_owned(),
            status_raw_value: 2,
            ack_code: None,
            round_trip_time: None,
            retry_attempt: 0,
            max_retry_attempts: 3,
            failure_seen: false,
        })
        .unwrap();

    let meta = ExportMetadata {
        export_date: 1_700_000_100.0,
        app_version: "2.0".to_owned(),
        app_build: "1".to_owned(),
        user_defaults: None,
    };
    let mut baseline_backup = Vec::new();
    let baseline_res = export_backup(&store, &mut baseline_backup, &meta, &cancel).unwrap();
    assert_eq!(baseline_res.manifest.device_count, 2);
    assert_eq!(baseline_res.manifest.message_count, 1);

    let backup_path = dir.path().join("baseline.mc1backup");
    std::fs::write(&backup_path, &baseline_backup).unwrap();

    let erase_row = store.begin_radio_erase(&erase_dev, true).unwrap();
    assert_eq!(erase_row.radio_id, erase_rid);
    assert_eq!(erase_row.device_id, erase_id);
    assert_eq!(erase_row.radio_name, "Erasing");
    assert_eq!(erase_row.is_factory_reset, Some(true));
    assert!(store.is_radio_erase_pending(erase_rid).unwrap());

    assert_eq!(
        store
            .fetch_channel_by_id(erase_ch_id)
            .unwrap()
            .map(|c| c.id),
        store
            .fetch_channel_by_index(erase_rid, 0)
            .unwrap()
            .map(|c| c.id)
    );
    assert_eq!(
        store.fetch_message(erase_msg_id).unwrap().map(|m| m.text),
        Some("pending-erase-msg".to_owned())
    );
    assert_eq!(
        store
            .fetch_remote_node_session_by_id(erase_sess.id)
            .unwrap()
            .map(|s| s.id),
        Some(erase_sess.id)
    );
    assert_eq!(
        store
            .fetch_room_message(erase_rm_id)
            .unwrap()
            .map(|m| m.text),
        Some("room-msg".to_owned())
    );

    let mut blocked_export = Vec::new();
    assert!(matches!(
        export_backup(&store, &mut blocked_export, &meta, &cancel),
        Err(BackupError::Storage(StorageError::RadioErasePending))
    ));
    assert!(blocked_export.is_empty());

    let staged = stage_backup(BackupSource::Path(backup_path), dir.path(), &cancel).unwrap();
    assert!(matches!(
        commit_staged_backup(&store, staged, 1_700_000_200, None, &cancel),
        Err(BackupError::Storage(StorageError::RadioErasePending))
    ));

    store.cancel_radio_erase(erase_rid).unwrap();
    assert!(!store.is_radio_erase_pending(erase_rid).unwrap());
    let mut after_cancel = Vec::new();
    let after_res = export_backup(&store, &mut after_cancel, &meta, &cancel).unwrap();
    assert_eq!(after_res.manifest.device_count, 2);
    assert_eq!(after_res.manifest.message_count, 1);
}

#[test]
fn reconnect_preserves_auto_add_and_local_fields_and_maps_erase_pending() {
    let (_dir, store) = open_temp_store();
    let (dev_id, rid) = (seed_uuid(200), seed_uuid(201));
    let pk = seed_pubkey(0x41, 1).to_vec();
    let mut initial = make_device(
        dev_id,
        rid,
        pk.clone(),
        "Initial",
        true,
        vec![mc1_store::backup::dto::ConnectionMethodDto::Bluetooth {
            display_name: Some("Initial".to_owned()),
            peripheral_uuid: dev_id,
        }],
        vec![],
    );
    initial.auto_add_config = 0b1011;
    initial.auto_add_max_hops = 5;
    initial.known_regions = vec!["#west".to_owned(), "#north".to_owned()];
    initial.default_flood_scope_name = Some("#ops".to_owned());
    initial.applied_radio_preset_id = Some("us-narrow".to_owned());
    initial.ocv_preset = Some("liion".to_owned());
    initial.custom_ocv_array_string = Some("4200,3700".to_owned());
    initial.last_contact_sync = 1_700_000_999;
    initial.client_repeat = true;
    initial.pre_repeat_frequency = Some(910_525);
    initial.pre_repeat_bandwidth = Some(62_500);
    initial.pre_repeat_spreading_factor = Some(7);
    initial.pre_repeat_coding_rate = Some(5);
    store.save_device(&initial).unwrap();

    let pk_arr: [u8; 32] = pk.as_slice().try_into().unwrap();
    let reconnect_info = meshcore::SelfInfo {
        advertisement_type: ContactType::Chat,
        tx_power: 20,
        max_tx_power: 22,
        public_key: pk_arr,
        latitude_e6: 0,
        longitude_e6: 0,
        other_params: meshcore::OtherParamsConfig::default(),
        radio_frequency_khz: 915_000,
        radio_bandwidth_hz: 250_000,
        radio_spreading_factor: 10,
        radio_coding_rate: 5,
        name: "Renamed".to_owned(),
    };
    let mut caps = meshcore::DeviceCapabilities {
        firmware_version: 14,
        max_contacts: 100,
        max_channels: 8,
        ble_pin: 0,
        firmware_build: "2026".to_owned(),
        model: "M".to_owned(),
        version: "1.14".to_owned(),
        client_repeat: true,
        path_hash_mode: 0,
    };
    let reg = store
        .connect_radio(dev_id, None, &reconnect_info, &caps, 1_700_001_000.0)
        .unwrap()
        .device;
    let stored = store.fetch_device_by_id(dev_id).unwrap().unwrap();
    for d in [&reg, &stored] {
        assert_eq!(d.radio_id, rid);
        assert_eq!(d.node_name, "Renamed");
        assert_eq!(d.frequency, 915_000);
        assert_eq!(d.auto_add_config, 0b1011);
        assert_eq!(d.auto_add_max_hops, 5);
        assert_eq!(d.known_regions, vec!["#west", "#north"]);
        assert_eq!(d.default_flood_scope_name.as_deref(), Some("#ops"));
        assert_eq!(d.applied_radio_preset_id.as_deref(), Some("us-narrow"));
        assert_eq!(d.ocv_preset.as_deref(), Some("liion"));
        assert_eq!(d.custom_ocv_array_string.as_deref(), Some("4200,3700"));
        assert_eq!(d.last_contact_sync, 1_700_000_999);
        assert!(d.is_active);
        assert_eq!(d.pre_repeat_frequency, Some(910_525));
    }

    caps.client_repeat = false;
    let _ = store
        .connect_radio(dev_id, None, &reconnect_info, &caps, 1_700_001_001.0)
        .unwrap();
    let after_no_repeat = store.fetch_device_by_id(dev_id).unwrap().unwrap();
    assert_eq!(after_no_repeat.auto_add_config, 0b1011);
    assert_eq!(after_no_repeat.auto_add_max_hops, 5);
    assert_eq!(after_no_repeat.pre_repeat_frequency, None);

    let (ghost_id, ghost_rid) = (seed_uuid(202), seed_uuid(203));
    let ghost_pk = seed_pubkey(0x42, 2);
    let ghost = make_device(
        ghost_id,
        ghost_rid,
        ghost_pk.to_vec(),
        "Ghost",
        false,
        vec![],
        vec![],
    );
    store.save_device(&ghost).unwrap();
    store.begin_radio_erase(&ghost, false).unwrap();

    let info = meshcore::SelfInfo {
        advertisement_type: meshcore::ContactType::Chat,
        tx_power: 20,
        max_tx_power: 22,
        public_key: ghost_pk,
        latitude_e6: 0,
        longitude_e6: 0,
        other_params: meshcore::OtherParamsConfig::default(),
        radio_frequency_khz: 915_000,
        radio_bandwidth_hz: 250_000,
        radio_spreading_factor: 11,
        radio_coding_rate: 5,
        name: "Rotated".to_owned(),
    };
    assert!(matches!(
        store.import_connection_identity(dev_id, rid, pk_arr, &info, None, None),
        Err(StorageError::RadioErasePending)
    ));

    store.cancel_radio_erase(ghost_rid).unwrap();

    let cur_dev = store.fetch_device_by_id(dev_id).unwrap().unwrap();
    store.begin_radio_erase(&cur_dev, false).unwrap();
    assert!(matches!(
        store.import_connection_identity(dev_id, rid, pk_arr, &info, None, None),
        Err(StorageError::RadioErasePending)
    ));
    store.cancel_radio_erase(rid).unwrap();

    let adopted = store
        .import_connection_identity(dev_id, rid, pk_arr, &info, None, None)
        .unwrap()
        .expect("ghost adoption succeeds after clearing pending erase");
    assert_eq!(adopted.radio_id, ghost_rid);
    assert_eq!(adopted.id, dev_id);
    assert_eq!(adopted.public_key, ghost_pk);
}

#[test]
fn channel_save_preserves_is_pinned_and_applies_firmware_slot_and_secret_semantics() {
    let (_dir, store) = open_temp_store();
    let (dev_id, rid) = (seed_uuid(210), seed_uuid(211));
    store
        .save_device(&make_device(
            dev_id,
            rid,
            seed_pubkey(0x51, 1).to_vec(),
            "Radio",
            true,
            vec![],
            vec![],
        ))
        .unwrap();

    let ch_id = save_channel(
        &store,
        rid,
        &ChannelInfo {
            index: 1,
            name: "Ops".to_owned(),
            secret: meshcore::Secret::new([0xAB; 16]),
        },
    );
    assert!(!store.fetch_channel_by_id(ch_id).unwrap().unwrap().is_pinned);

    store.set_channel_pinned(ch_id, true).unwrap();
    assert!(store.fetch_channel_by_id(ch_id).unwrap().unwrap().is_pinned);

    let msg_id = seed_uuid(213);
    store
        .save_message(&make_msg(
            msg_id,
            rid,
            None,
            Some(1),
            "keep me",
            1_700_000_010,
            10.0,
            0,
            2,
        ))
        .unwrap();

    let _ = sync_channels(
        &store,
        rid,
        &[ChannelInfo {
            index: 1,
            name: "OpsRenamed".to_owned(),
            secret: meshcore::Secret::new([0xAB; 16]),
        }],
        &[],
    );
    let after_rename = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert!(after_rename.is_pinned);
    assert_eq!(after_rename.name, "OpsRenamed");
    assert_eq!(after_rename.secret, [0xAB; 16]);
    assert!(store.fetch_message(msg_id).unwrap().is_some());

    let _ = sync_channels(
        &store,
        rid,
        &[ChannelInfo {
            index: 1,
            name: "OpsReset".to_owned(),
            secret: meshcore::Secret::new([0xCD; 16]),
        }],
        &[],
    );
    assert!(store.fetch_channel_by_id(ch_id).unwrap().is_none());
    let after_reassign = store.fetch_channel_by_index(rid, 1).unwrap().unwrap();
    assert_ne!(after_reassign.id, ch_id);
    assert!(!after_reassign.is_pinned);
    assert_eq!(after_reassign.name, "OpsReset");
    assert!(store.fetch_message(msg_id).unwrap().is_none());

    let _ = sync_channels(&store, rid, &[], &[1]);
    assert!(store.fetch_channel_by_index(rid, 1).unwrap().is_none());
}

#[test]
fn contact_prefix_lookup_rejects_empty_and_matches_short_prefixes() {
    let (_dir, store) = open_temp_store();
    let (dev_id, rid) = (seed_uuid(220), seed_uuid(221));
    store
        .save_device(&make_device(
            dev_id,
            rid,
            seed_pubkey(0x61, 1).to_vec(),
            "Radio",
            true,
            vec![],
            vec![],
        ))
        .unwrap();

    let mut pk_a = [0xAA; 32];
    pk_a[0..6].copy_from_slice(&[0x11, 0x22, 0x33, 0x44, 0x55, 0x66]);
    let pk_ff = [0xFF; 32];
    store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(pk_a, "Alice", ContactType::Chat, 0, 100),
        )
        .unwrap();
    store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(pk_ff, "Zulu", ContactType::Chat, 0, 101),
        )
        .unwrap();

    assert_eq!(
        store
            .fetch_contact_without_avatar_by_prefix(rid, &[])
            .unwrap(),
        None
    );
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_prefix(rid, &[0x11, 0x22, 0x33, 0x44])
            .unwrap()
            .map(|c| c.name),
        Some("Alice".to_owned())
    );
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_prefix(rid, &[0x11])
            .unwrap()
            .map(|c| c.name),
        Some("Alice".to_owned())
    );
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_prefix(rid, &[0xFF, 0xFF, 0xFF, 0xFF])
            .unwrap()
            .map(|c| c.name),
        Some("Zulu".to_owned())
    );
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_prefix(rid, &[0x11, 0x22, 0x33, 0x99])
            .unwrap(),
        None
    );
}

#[test]
fn channel_and_room_text_rules_evaluate_current_db_state_regardless_of_expected_id() {
    let (_dir, store) = open_temp_store();
    let (dev_id, rid) = (seed_uuid(230), seed_uuid(231));
    store
        .save_device(&make_device(
            dev_id,
            rid,
            seed_pubkey(0x71, 1).to_vec(),
            "Radio",
            true,
            vec![],
            vec![],
        ))
        .unwrap();
    let _ch_id = save_channel(
        &store,
        rid,
        &ChannelInfo {
            index: 0,
            name: "Public".to_owned(),
            secret: meshcore::Secret::new([0x11; 16]),
        },
    );

    let pref = TextRulesPreference::new(
        BTreeMap::from([
            (TextRulesKind::PublicChannel, TextRulesSelection::All),
            (TextRulesKind::Room, TextRulesSelection::All),
        ]),
        vec![TextRule {
            id: seed_uuid(232),
            phrase: "spam".to_owned(),
            look_in: TextRuleLookIn::Message,
            match_kind: TextRuleMatchKind::Contains,
        }],
    );

    let blocked_none = store
        .admit_channel_text_rules(
            &ChannelTextRulesInput {
                radio_id: rid,
                channel_index: 0,
                sender_timestamp: 100,
                wire_text_type: 0,
                wire_text: b"Bob: buy spam",
                field_sender: Some("Bob"),
                field_body: "buy spam",
                arrived_at: 100.0,
                is_reaction: false,
            },
            Some(&pref),
        )
        .unwrap();
    assert_eq!(
        blocked_none,
        ChannelTextRulesDecision::Suppressed { recorded: true }
    );

    let allowed_mismatch = store
        .admit_channel_text_rules(
            &ChannelTextRulesInput {
                radio_id: rid,
                channel_index: 0,
                sender_timestamp: 101,
                wire_text_type: 0,
                wire_text: b"Bob: clean message",
                field_sender: Some("Bob"),
                field_body: "clean message",
                arrived_at: 101.0,
                is_reaction: false,
            },
            Some(&pref),
        )
        .unwrap();
    assert_eq!(allowed_mismatch, ChannelTextRulesDecision::Allowed);

    let room_pk = seed_pubkey(0x72, 2);
    let sess = store
        .reuse_or_create_remote_node_session(&mc1_store::store::rooms::RoomSessionPresentation {
            radio_id: rid,
            public_key: room_pk.to_vec(),
            name: "Lounge".to_owned(),
            role: 3,
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    let sess_id = sess.id;
    store
        .update_remote_node_session_login(sess_id, 2, Some(100.0))
        .unwrap();
    let author_pk = seed_pubkey(0x73, 3);
    let make_post = |id, text: &str, ts, key: &str| RoomMessageDto {
        ack_code: None,
        author_key_prefix: author_pk[..4].to_vec(),
        author_name: None,
        created_at: f64::from(ts),
        deduplication_key: key.to_owned(),
        failure_seen: false,
        id,
        is_from_self: false,
        max_retry_attempts: 0,
        retry_attempt: 0,
        round_trip_time: None,
        session_id: sess_id,
        status_raw_value: 1,
        text: text.to_owned(),
        timestamp: ts,
    };

    let admitted = store
        .insert_received_room_post_with_rules(
            &make_post(seed_uuid(234), "clean room post", 102, "rm-clean"),
            rid,
            true,
            Some(&pref),
        )
        .unwrap();
    assert!(admitted.saved.is_some() && !admitted.recorded_blocked);

    let blocked_room = store
        .insert_received_room_post_with_rules(
            &make_post(seed_uuid(235), "room spam", 103, "rm-spam"),
            rid,
            true,
            Some(&pref),
        )
        .unwrap();
    assert!(blocked_room.saved.is_none() && blocked_room.recorded_blocked);

    let wrong_radio = store
        .insert_received_room_post_with_rules(
            &make_post(seed_uuid(236), "cross radio", 104, "rm-cross"),
            seed_uuid(299),
            true,
            Some(&pref),
        )
        .unwrap();
    assert!(wrong_radio.saved.is_none() && !wrong_radio.recorded_blocked);
}

#[test]
fn delete_device_and_ghost_adoption_cascade_all_per_radio_tables_and_unreferenced_shared_rows() {
    use mc1_store::backup::dto::ConnectionMethodDto;
    use mc1_store::store::{LinkPreviewDataDto, WatchlistFailureKind};

    let (_dir, store) = open_temp_store();
    let (r1_dev, r1, r1_pk) = (seed_uuid(501), seed_uuid(502), seed_pubkey(0xA1, 1));
    let (r2_dev, r2, r2_pk) = (seed_uuid(503), seed_uuid(504), seed_pubkey(0xA2, 2));
    let (ghost_dev, ghost_rid, ghost_pk) = (seed_uuid(505), seed_uuid(506), seed_pubkey(0xA3, 3));

    let d1 = make_device(
        r1_dev,
        r1,
        r1_pk.to_vec(),
        "RadioOne",
        true,
        vec![
            ConnectionMethodDto::Bluetooth {
                display_name: Some("BLE-1".into()),
                peripheral_uuid: r1_dev,
            },
            ConnectionMethodDto::Bluetooth {
                display_name: Some("BLE-Dup".into()),
                peripheral_uuid: seed_uuid(599),
            },
            ConnectionMethodDto::Wifi {
                display_name: Some("LAN".into()),
                host: "Radio.Local".into(),
                port: 5000,
            },
            ConnectionMethodDto::Wifi {
                display_name: Some("LAN-Dup".into()),
                host: "radio.local".into(),
                port: 5000,
            },
        ],
        vec!["#west".into(), "#north".into()],
    );
    store.save_device(&d1).unwrap();
    let loaded_d1 = store.fetch_device_by_id(r1_dev).unwrap().unwrap();
    assert_eq!(loaded_d1.connection_methods.len(), 2);
    assert_eq!(loaded_d1.known_regions, vec!["#west", "#north"]);

    let d2 = make_device(
        r2_dev,
        r2,
        r2_pk.to_vec(),
        "RadioTwo",
        false,
        vec![ConnectionMethodDto::Wifi {
            display_name: Some("Two".into()),
            host: "10.0.0.2".into(),
            port: 5000,
        }],
        vec!["#keep".into()],
    );
    store.save_device(&d2).unwrap();

    let ghost = make_device(
        ghost_dev,
        ghost_rid,
        ghost_pk.to_vec(),
        "BackupGhost",
        false,
        vec![],
        vec!["#ghost-region".into()],
    );
    store.save_device(&ghost).unwrap();

    let shared_pk = seed_pubkey(0xB1, 1);
    let only_r1_pk = seed_pubkey(0xB2, 2);
    let shared_url = "https://shared.example/post";
    let only_r1_url = "https://r1-only.example/post";

    let seed_full_radio = |rid: [u8; 16], tag: u32, own_pk: [u8; 32], url: &str| {
        let (c_shared, _) = store
            .save_contact_from_frame(
                rid,
                &make_contact_frame(shared_pk, "Shared", ContactType::Chat, 0, 10),
            )
            .unwrap();
        let (c_own, _) = store
            .save_contact_from_frame(
                rid,
                &make_contact_frame(own_pk, "OwnPeer", ContactType::Chat, 0, 11),
            )
            .unwrap();
        store
            .update_contact_avatar(c_shared, Some(b"AV-SH"), 10.0)
            .unwrap();
        store
            .update_contact_avatar(c_own, Some(b"AV-OWN"), 11.0)
            .unwrap();
        let _ = save_channel(
            &store,
            rid,
            &ChannelInfo {
                index: 0,
                name: "Public".into(),
                secret: meshcore::Secret::new([0x11; 16]),
            },
        );
        let msg_id = seed_uuid(tag + 1);
        let mut msg = make_msg(msg_id, rid, Some(c_own), None, "hi", 100, 100.0, 0, 2);
        msg.link_preview_url = Some(url.to_owned());
        store.save_message(&msg).unwrap();
        let shared_msg_id = seed_uuid(tag + 2);
        let mut smsg = make_msg(
            shared_msg_id,
            rid,
            Some(c_shared),
            None,
            "shared",
            101,
            101.0,
            0,
            2,
        );
        smsg.link_preview_url = Some(shared_url.to_owned());
        store.save_message(&smsg).unwrap();
        store
            .save_link_preview(&LinkPreviewDataDto {
                url: url.to_owned(),
                title: Some("Own".into()),
                image_data: None,
                icon_data: None,
                image_width: None,
                image_height: None,
                fetched_at: 100.0,
            })
            .unwrap();
        store
            .save_link_preview(&LinkPreviewDataDto {
                url: shared_url.to_owned(),
                title: Some("Shared".into()),
                image_data: None,
                icon_data: None,
                image_width: None,
                image_height: None,
                fetched_at: 100.0,
            })
            .unwrap();
        store
            .create_saved_trace_path_with_id(
                seed_uuid(tag + 3),
                rid,
                "Path",
                &[1, 2],
                1,
                100.0,
                None,
            )
            .unwrap();
        store
            .save_watchlist_failure(rid, c_own, WatchlistFailureKind::NoReply, 200)
            .unwrap();
        store
            .with_write_tx(|tx| {
                tx.execute(
                    "INSERT INTO message_repeats (id, message_id, received_at, path_nodes) VALUES (?1, ?2, 100.0, X'AA');",
                    params![&seed_uuid(tag + 4)[..], &msg_id[..]],
                )?;
                tx.execute(
                    "INSERT INTO reactions (id, message_id, emoji, sender_name, message_hash, raw_text, received_at, radio_id) VALUES (?1, ?2, '👍', 'Own', 'h', '👍', 100.0, ?3);",
                    params![&seed_uuid(tag + 5)[..], &msg_id[..], &rid[..]],
                )?;
                tx.execute(
                    "INSERT INTO remote_node_sessions (id, radio_id, public_key, name, role_raw_value, latitude, longitude, permission_level_raw_value, unread_count, neighbor_count, last_sync_timestamp) VALUES (?1, ?2, ?3, 'Room', 3, 0.0, 0.0, 1, 0, 0, 0);",
                    params![&seed_uuid(tag + 6)[..], &rid[..], &own_pk[..]],
                )?;
                tx.execute(
                    "INSERT INTO room_messages (id, session_id, author_key_prefix, text, timestamp, created_at, is_from_self, deduplication_key) VALUES (?1, ?2, X'01020304', 'post', 100, 100.0, 0, 'dk');",
                    params![&seed_uuid(tag + 7)[..], &seed_uuid(tag + 6)[..]],
                )?;
                tx.execute(
                    "INSERT INTO trace_path_runs (id, saved_path_id, date, success, round_trip_ms, hops_data) VALUES (?1, ?2, 100.0, 1, 50, X'5B5D');",
                    params![&seed_uuid(tag + 8)[..], &seed_uuid(tag + 3)[..]],
                )?;
                tx.execute(
                    "INSERT INTO blocked_channel_senders (id, name, radio_id, date_blocked) VALUES (?1, 'Spam', ?2, 100.0);",
                    params![&seed_uuid(tag + 9)[..], &rid[..]],
                )?;
                tx.execute(
                    "INSERT INTO discovered_nodes (id, radio_id, public_key, name, type_raw_value, last_heard, last_advert_timestamp, latitude, longitude, out_path_length, out_path) VALUES (?1, ?2, ?3, 'Disc', 1, 100.0, 100, 0.0, 0.0, 0, X'');",
                    params![&seed_uuid(tag + 10)[..], &rid[..], &own_pk[..]],
                )?;
                tx.execute(
                    "INSERT INTO rx_log_entries (id, radio_id, received_at, route_type, payload_type, payload_version, path_length, path_nodes, packet_payload, raw_payload, packet_hash, decrypt_status) VALUES (?1, ?2, 100.0, 1, 2, 0, 0, X'', X'01', X'01', 'h', 0);",
                    params![&seed_uuid(tag + 11)[..], &rid[..]],
                )?;
                tx.execute(
                    "INSERT INTO pending_sends (id, radio_id, message_id, kind_raw_value, is_resend, message_text, message_timestamp, sequence, enqueued_at) VALUES (?1, ?2, ?3, 0, 0, 'hi', 100, 1, 100.0);",
                    params![&seed_uuid(tag + 12)[..], &rid[..], &msg_id[..]],
                )?;
                tx.execute(
                    "INSERT INTO recently_blocked_messages (id, radio_id, sender_timestamp, wire_text, arrived_at, body, match_data) VALUES (?1, ?2, 100, X'6869', 100.0, 'hi', X'7B7D');",
                    params![&seed_uuid(tag + 13)[..], &rid[..]],
                )?;
                tx.execute(
                    "INSERT INTO node_status_snapshots (id, timestamp, node_public_key, self_radio_id) VALUES (?1, 100.0, ?2, ?3), (?4, 101.0, ?5, NULL);",
                    params![&seed_uuid(tag + 14)[..], &own_pk[..], &rid[..], &seed_uuid(tag + 15)[..], &own_pk[..]],
                )?;
                Ok(())
            })
            .unwrap();
    };

    seed_full_radio(r1, 600, only_r1_pk, only_r1_url);
    seed_full_radio(
        r2,
        700,
        seed_pubkey(0xB3, 3),
        "https://r2-only.example/post",
    );

    let count_for_radio = |rid: [u8; 16]| -> i64 {
        store
            .with_read(|c| {
                let mut total = 0i64;
                for tbl in [
                    "radio_endpoints",
                    "radio_regions",
                    "contacts",
                    "channels",
                    "messages",
                    "reactions",
                    "remote_node_sessions",
                    "saved_trace_paths",
                    "blocked_channel_senders",
                    "discovered_nodes",
                    "rx_log_entries",
                    "pending_sends",
                    "recently_blocked_messages",
                    "watchlist_failures",
                ] {
                    total += c.query_row::<i64, _, _>(
                        &format!("SELECT COUNT(*) FROM {tbl} WHERE radio_id = ?1;"),
                        [&rid[..]],
                        |r| r.get(0),
                    )?;
                }
                total += c.query_row::<i64, _, _>(
                    "SELECT COUNT(*) FROM node_status_snapshots WHERE self_radio_id = ?1;",
                    [&rid[..]],
                    |r| r.get(0),
                )?;
                Ok(total)
            })
            .unwrap()
    };
    assert!(count_for_radio(r1) >= 15);
    assert!(count_for_radio(r2) >= 15);

    let ghost_info = meshcore::SelfInfo {
        advertisement_type: ContactType::Chat,
        tx_power: 20,
        max_tx_power: 22,
        public_key: ghost_pk,
        latitude_e6: 0,
        longitude_e6: 0,
        other_params: meshcore::OtherParamsConfig::default(),
        radio_frequency_khz: 915_000,
        radio_bandwidth_hz: 250_000,
        radio_spreading_factor: 10,
        radio_coding_rate: 5,
        name: "BackupGhost".to_owned(),
    };
    let adopted = store
        .import_connection_identity(r1_dev, r1, r1_pk, &ghost_info, None, None)
        .unwrap()
        .expect("ghost adoption succeeds");
    assert_eq!(adopted.radio_id, ghost_rid);
    assert_eq!(adopted.id, r1_dev);
    assert_eq!(adopted.public_key, ghost_pk);
    assert_eq!(count_for_radio(r1), 0);
    let self_snaps_on_ghost: i64 = store
        .with_read(|c| {
            Ok(c.query_row(
                "SELECT COUNT(*) FROM node_status_snapshots WHERE self_radio_id = ?1;",
                [&ghost_rid[..]],
                |r| r.get(0),
            )?)
        })
        .unwrap();
    assert_eq!(self_snaps_on_ghost, 1);
    assert!(store.fetch_link_preview(only_r1_url).unwrap().is_none());
    assert!(store.fetch_link_preview(shared_url).unwrap().is_some());
    assert_eq!(
        store
            .fetch_device_by_id(r1_dev)
            .unwrap()
            .unwrap()
            .known_regions,
        vec!["#ghost-region"]
    );

    let demoted_id = store.demote_device_to_ghost(r2_dev).unwrap().unwrap();
    assert_ne!(demoted_id, r2_dev);
    let demoted = store.fetch_device_by_id(demoted_id).unwrap().unwrap();
    assert!(!demoted.is_active && demoted.connection_methods.is_empty());
    assert_eq!(demoted.known_regions, vec!["#keep"]);
    assert!(count_for_radio(r2) >= 13);

    store.begin_radio_erase(&demoted, false).unwrap();
    assert!(matches!(
        store.delete_device(demoted_id),
        Err(StorageError::RadioErasePending)
    ));
    store.cancel_radio_erase(r2).unwrap();
    assert!(store.delete_device(demoted_id).unwrap());
    assert_eq!(count_for_radio(r2), 0);
    assert!(
        store
            .fetch_link_preview("https://r2-only.example/post")
            .unwrap()
            .is_none()
    );
    assert!(store.fetch_link_preview(shared_url).unwrap().is_none());
    store
        .with_read(|c| {
            let mut stmt = c.prepare("PRAGMA foreign_key_check;")?;
            assert_eq!(stmt.query_map([], |_| Ok(()))?.count(), 0);
            Ok(())
        })
        .unwrap();
}

#[test]
fn save_device_syncs_known_regions_remints_colliding_device_id_and_delete_cleans_shared() {
    use mc1_store::backup::dto::ConnectionMethodDto;
    use mc1_store::store::LinkPreviewDataDto;

    let (_dir, store) = open_temp_store();
    let shared_dev_id = seed_uuid(801);
    let r1 = seed_uuid(802);
    let r2 = seed_uuid(803);
    let r_keep_dev = seed_uuid(804);
    let r_keep = seed_uuid(805);

    let shared_ble = ConnectionMethodDto::Bluetooth {
        display_name: Some("SharedBLE".into()),
        peripheral_uuid: shared_dev_id,
    };
    let r1_wifi = ConnectionMethodDto::Wifi {
        display_name: Some("R1-LAN".into()),
        host: "192.168.1.11".into(),
        port: 5000,
    };
    let r2_wifi = ConnectionMethodDto::Wifi {
        display_name: Some("R2-LAN".into()),
        host: "192.168.1.12".into(),
        port: 5000,
    };

    let mut d1 = make_device(
        shared_dev_id,
        r1,
        seed_pubkey(0xE1, 1).to_vec(),
        "First",
        true,
        vec![shared_ble.clone(), r1_wifi],
        vec!["#alpha".into(), "#beta".into()],
    );
    store.save_device(&d1).unwrap();
    assert_eq!(
        store
            .fetch_device_by_radio_id(r1)
            .unwrap()
            .unwrap()
            .connection_methods
            .len(),
        2
    );
    assert_eq!(
        store
            .fetch_device_by_radio_id(r1)
            .unwrap()
            .unwrap()
            .known_regions,
        vec!["#alpha", "#beta"]
    );

    d1.known_regions = vec!["#gamma".into(), "#alpha".into()];
    store.save_device(&d1).unwrap();
    assert_eq!(
        store
            .fetch_device_by_radio_id(r1)
            .unwrap()
            .unwrap()
            .known_regions,
        vec!["#gamma", "#alpha"]
    );

    d1.known_regions.clear();
    store.save_device(&d1).unwrap();
    assert!(
        store
            .fetch_device_by_radio_id(r1)
            .unwrap()
            .unwrap()
            .known_regions
            .is_empty()
    );

    let d_keep = make_device(
        r_keep_dev,
        r_keep,
        seed_pubkey(0xE2, 2).to_vec(),
        "Keeper",
        false,
        vec![],
        vec![],
    );
    store.save_device(&d_keep).unwrap();

    let only_r1_pk = seed_pubkey(0xF1, 1);
    let shared_pk = seed_pubkey(0xF2, 2);
    let only_r1_url = "https://evict-only.example/p";
    let shared_url = "https://evict-shared.example/p";

    let (c_only, _) = store
        .save_contact_from_frame(
            r1,
            &make_contact_frame(only_r1_pk, "OnlyR1", ContactType::Chat, 0, 10),
        )
        .unwrap();
    let (c_sh1, _) = store
        .save_contact_from_frame(
            r1,
            &make_contact_frame(shared_pk, "Shared", ContactType::Chat, 0, 11),
        )
        .unwrap();
    let (c_sh2, _) = store
        .save_contact_from_frame(
            r_keep,
            &make_contact_frame(shared_pk, "Shared", ContactType::Chat, 0, 12),
        )
        .unwrap();
    store
        .update_contact_avatar(c_only, Some(b"AV-ONLY"), 10.0)
        .unwrap();
    store
        .update_contact_avatar(c_sh1, Some(b"AV-SHARED"), 11.0)
        .unwrap();

    let mut m_only = make_msg(
        seed_uuid(810),
        r1,
        Some(c_only),
        None,
        "only",
        100,
        100.0,
        0,
        2,
    );
    m_only.link_preview_url = Some(only_r1_url.to_owned());
    store.save_message(&m_only).unwrap();
    let mut m_sh = make_msg(
        seed_uuid(811),
        r_keep,
        Some(c_sh2),
        None,
        "shared",
        101,
        101.0,
        0,
        2,
    );
    m_sh.link_preview_url = Some(shared_url.to_owned());
    store.save_message(&m_sh).unwrap();
    for url in [only_r1_url, shared_url] {
        store
            .save_link_preview(&LinkPreviewDataDto {
                url: url.to_owned(),
                title: Some("Title".into()),
                image_data: None,
                icon_data: None,
                image_width: None,
                image_height: None,
                fetched_at: 100.0,
            })
            .unwrap();
    }
    store
        .with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO node_status_snapshots (id, timestamp, node_public_key, self_radio_id) VALUES (?1, 100.0, ?2, NULL), (?3, 101.0, ?4, NULL);",
                params![&seed_uuid(812)[..], &only_r1_pk[..], &seed_uuid(813)[..], &shared_pk[..]],
            )?;
            Ok(())
        })
        .unwrap();

    let d2 = make_device(
        shared_dev_id,
        r2,
        seed_pubkey(0xE3, 3).to_vec(),
        "Replacement",
        true,
        vec![shared_ble, r2_wifi.clone()],
        vec!["#fresh".into()],
    );

    store.begin_radio_erase(&d1, false).unwrap();
    assert!(matches!(
        store.save_device(&d2),
        Err(StorageError::RadioErasePending)
    ));
    assert!(store.fetch_device_by_radio_id(r1).unwrap().is_some());

    store.cancel_radio_erase(r1).unwrap();
    store.save_device(&d2).unwrap();

    let displaced_d1 = store
        .fetch_device_by_radio_id(r1)
        .unwrap()
        .expect("displaced radio row preserved");
    assert_ne!(displaced_d1.id, shared_dev_id);
    assert!(!displaced_d1.is_active);
    assert!(
        displaced_d1.connection_methods.is_empty(),
        "displaced radio must not retain stale endpoints"
    );
    assert_eq!(
        store.fetch_message(seed_uuid(810)).unwrap().map(|m| m.text),
        Some("only".to_owned())
    );
    assert!(store.fetch_link_preview(only_r1_url).unwrap().is_some());

    let loaded_d2 = store.fetch_device_by_id(shared_dev_id).unwrap().unwrap();
    assert_eq!(loaded_d2.radio_id, r2);
    assert!(loaded_d2.is_active);
    assert_eq!(loaded_d2.known_regions, vec!["#fresh"]);
    assert_eq!(loaded_d2.connection_methods.len(), 2);

    let stripped = store
        .remove_bluetooth_method(shared_dev_id)
        .unwrap()
        .expect("remove_bluetooth_method should target active replacement radio");
    assert_eq!(stripped.radio_id, r2);
    assert_eq!(stripped.connection_methods, vec![r2_wifi]);

    assert!(store.delete_device(displaced_d1.id).unwrap());

    assert!(store.fetch_device_by_radio_id(r1).unwrap().is_none());
    assert_eq!(
        store
            .fetch_device_by_radio_id(r2)
            .unwrap()
            .unwrap()
            .known_regions,
        vec!["#fresh"]
    );
    assert!(store.fetch_link_preview(only_r1_url).unwrap().is_none());
    assert!(store.fetch_link_preview(shared_url).unwrap().is_some());
    store
        .with_read(|conn| {
            let only_av: i64 = conn.query_row(
                "SELECT COUNT(*) FROM contact_avatars WHERE public_key = ?1;",
                [&only_r1_pk[..]],
                |r| r.get(0),
            )?;
            let shared_av: i64 = conn.query_row(
                "SELECT COUNT(*) FROM contact_avatars WHERE public_key = ?1;",
                [&shared_pk[..]],
                |r| r.get(0),
            )?;
            let only_snap: i64 = conn.query_row(
                "SELECT COUNT(*) FROM node_status_snapshots WHERE node_public_key = ?1;",
                [&only_r1_pk[..]],
                |r| r.get(0),
            )?;
            let shared_snap: i64 = conn.query_row(
                "SELECT COUNT(*) FROM node_status_snapshots WHERE node_public_key = ?1;",
                [&shared_pk[..]],
                |r| r.get(0),
            )?;
            assert_eq!((only_av, shared_av, only_snap, shared_snap), (0, 1, 0, 1));
            Ok(())
        })
        .unwrap();
}

#[test]
fn connect_radio_wifi_three_axis_resolution_transport_switch_and_ghost_adoption() {
    use mc1_store::backup::dto::ConnectionMethodDto;
    use meshcore::{DeviceCapabilities, OtherParamsConfig, SelfInfo};

    let (_dir, store) = open_temp_store();
    let mk_info = |pk: [u8; 32], name: &str| SelfInfo {
        advertisement_type: ContactType::Chat,
        tx_power: 20,
        max_tx_power: 22,
        public_key: pk,
        latitude_e6: 0,
        longitude_e6: 0,
        other_params: OtherParamsConfig::default(),
        radio_frequency_khz: 915_000,
        radio_bandwidth_hz: 250_000,
        radio_spreading_factor: 10,
        radio_coding_rate: 5,
        name: name.to_owned(),
    };
    let caps = DeviceCapabilities {
        firmware_version: 14,
        max_contacts: 100,
        max_channels: 8,
        ble_pin: 0,
        firmware_build: "2026".to_owned(),
        model: "M".to_owned(),
        version: "1.14".to_owned(),
        client_repeat: false,
        path_hash_mode: 0,
    };

    let ble_id = seed_uuid(900);
    let pk_a = seed_pubkey(0xA1, 1);
    let ble_method = ConnectionMethodDto::Bluetooth {
        display_name: Some("RadioA-BLE".to_owned()),
        peripheral_uuid: ble_id,
    };
    let out_ble = store
        .connect_radio(
            ble_id,
            Some(ble_method.clone()),
            &mk_info(pk_a, "RadioA"),
            &caps,
            1_000.0,
        )
        .unwrap();
    assert_eq!(out_ble.device.id, ble_id);
    assert_eq!(out_ble.previous_radio_id, None);
    assert_eq!(out_ble.previous_public_key, None);
    let rid_a = out_ble.device.radio_id;

    let wifi_method_a = ConnectionMethodDto::Wifi {
        display_name: Some("RadioA-LAN".to_owned()),
        host: "192.168.1.10".to_owned(),
        port: 5000,
    };
    let out_wifi_switch = store
        .connect_radio(
            seed_uuid(901),
            Some(wifi_method_a.clone()),
            &mk_info(pk_a, "RadioA-WiFi"),
            &caps,
            1_005.0,
        )
        .unwrap();
    assert_eq!(out_wifi_switch.device.id, ble_id);
    assert_eq!(out_wifi_switch.device.radio_id, rid_a);
    assert_eq!(out_wifi_switch.previous_radio_id, Some(rid_a));
    assert_eq!(out_wifi_switch.previous_public_key, Some(pk_a));
    assert!(
        out_wifi_switch
            .device
            .connection_methods
            .contains(&ble_method)
    );
    assert!(
        out_wifi_switch
            .device
            .connection_methods
            .contains(&wifi_method_a)
    );

    let pk_b = seed_pubkey(0xA2, 2);
    let wifi_method_b = ConnectionMethodDto::Wifi {
        display_name: Some("RadioB-LAN".to_owned()),
        host: "192.168.1.20".to_owned(),
        port: 5000,
    };
    let out_wifi_new = store
        .connect_radio(
            seed_uuid(902),
            Some(wifi_method_b),
            &mk_info(pk_b, "RadioB"),
            &caps,
            1_010.0,
        )
        .unwrap();
    assert_eq!(
        out_wifi_new.device.id,
        mc1_codecs::derive_device_id(&mc1_codecs::PublicKey(pk_b)).0
    );
    assert_ne!(out_wifi_new.device.radio_id, rid_a);

    let (ghost_wifi_dev_id, ghost_wifi_rid) = (seed_uuid(903), seed_uuid(904));
    let pk_c = seed_pubkey(0xA3, 3);
    store
        .save_device(&make_device(
            ghost_wifi_dev_id,
            ghost_wifi_rid,
            pk_c.to_vec(),
            "GhostC",
            false,
            vec![],
            vec!["#ghost-c".to_owned()],
        ))
        .unwrap();
    let out_wifi_ghost = store
        .connect_radio(
            seed_uuid(905),
            Some(ConnectionMethodDto::Wifi {
                display_name: None,
                host: "192.168.1.30".to_owned(),
                port: 5000,
            }),
            &mk_info(pk_c, "GhostC-Live"),
            &caps,
            1_015.0,
        )
        .unwrap();
    assert_eq!(out_wifi_ghost.device.id, ghost_wifi_dev_id);
    assert_eq!(out_wifi_ghost.device.radio_id, ghost_wifi_rid);
    assert_eq!(out_wifi_ghost.device.known_regions, vec!["#ghost-c"]);

    let (cur_dev_id, cur_rid) = (seed_uuid(910), seed_uuid(911));
    let pk_cur = seed_pubkey(0xA4, 4);
    let mut cur_dev = make_device(
        cur_dev_id,
        cur_rid,
        pk_cur.to_vec(),
        "CurBLE",
        true,
        vec![ConnectionMethodDto::Bluetooth {
            display_name: Some("CurBLE".to_owned()),
            peripheral_uuid: cur_dev_id,
        }],
        vec!["#cur".to_owned()],
    );
    cur_dev.ocv_preset = Some("custom".to_owned());
    cur_dev.custom_ocv_array_string = Some("4200,3700,3200".to_owned());
    cur_dev.applied_radio_preset_id = Some("us-narrow".to_owned());
    cur_dev.last_contact_sync = 9_999;
    cur_dev.default_flood_scope_name = Some("#cur".to_owned());
    store.save_device(&cur_dev).unwrap();

    let (target_dev_id, target_rid) = (seed_uuid(912), seed_uuid(913));
    let pk_target = seed_pubkey(0xA5, 5);
    let mut target_ghost = make_device(
        target_dev_id,
        target_rid,
        pk_target.to_vec(),
        "BackupGhost",
        false,
        vec![],
        vec!["#backup".to_owned()],
    );
    target_ghost.ocv_preset = None;
    target_ghost.custom_ocv_array_string = None;
    target_ghost.applied_radio_preset_id = None;
    target_ghost.last_contact_sync = 123;
    target_ghost.default_flood_scope_name = Some("#backup".to_owned());
    store.save_device(&target_ghost).unwrap();

    let adopted = store
        .connect_radio(
            cur_dev_id,
            Some(ConnectionMethodDto::Bluetooth {
                display_name: Some("CurBLE".to_owned()),
                peripheral_uuid: cur_dev_id,
            }),
            &mk_info(pk_target, "AdoptedName"),
            &caps,
            1_020.0,
        )
        .unwrap();
    assert_eq!(adopted.device.id, cur_dev_id);
    assert_eq!(adopted.device.radio_id, target_rid);
    assert_eq!(adopted.previous_radio_id, Some(cur_rid));
    assert_eq!(adopted.previous_public_key, Some(pk_cur));
    assert_eq!(adopted.device.last_contact_sync, 123);
    assert_eq!(
        adopted.device.default_flood_scope_name.as_deref(),
        Some("#backup")
    );
    assert_eq!(adopted.device.known_regions, vec!["#backup"]);
    assert_eq!(adopted.device.ocv_preset.as_deref(), Some("custom"));
    assert_eq!(
        adopted.device.custom_ocv_array_string.as_deref(),
        Some("4200,3700,3200")
    );
    assert_eq!(
        adopted.device.applied_radio_preset_id.as_deref(),
        Some("us-narrow")
    );
    assert!(store.fetch_device_by_radio_id(cur_rid).unwrap().is_none());

    let displaced_connect = store
        .connect_radio(
            cur_dev_id,
            Some(ConnectionMethodDto::Bluetooth {
                display_name: Some("CurBLE".to_owned()),
                peripheral_uuid: cur_dev_id,
            }),
            &mk_info(pk_a, "Collision"),
            &caps,
            1_025.0,
        )
        .unwrap();
    assert_eq!(displaced_connect.device.radio_id, rid_a);
    assert_eq!(displaced_connect.device.id, cur_dev_id);
    assert_eq!(displaced_connect.previous_radio_id, Some(target_rid));
    assert_eq!(displaced_connect.previous_public_key, Some(pk_target));
    assert!(
        displaced_connect
            .device
            .connection_methods
            .contains(&wifi_method_a)
    );
    let displaced_target = store
        .fetch_device_by_radio_id(target_rid)
        .unwrap()
        .expect("displaced radio must survive");
    assert_ne!(displaced_target.id, cur_dev_id);
    assert!(!displaced_target.is_active);
    assert!(
        displaced_target
            .connection_methods
            .iter()
            .all(|m| !m.is_bluetooth())
    );

    store.begin_radio_erase(&displaced_target, false).unwrap();
    assert!(matches!(
        store.connect_radio(
            displaced_target.id,
            None,
            &mk_info(pk_target, "Blocked"),
            &caps,
            1_030.0
        ),
        Err(StorageError::RadioErasePending)
    ));
}

#[test]
fn connect_radio_displaces_conflicting_volatile_device_id_preserving_both_radios_history() {
    use mc1_store::backup::dto::ConnectionMethodDto;
    use meshcore::{DeviceCapabilities, OtherParamsConfig, SelfInfo};

    let (_dir, store) = open_temp_store();
    let mk_info = |pk: [u8; 32], name: &str| SelfInfo {
        advertisement_type: ContactType::Chat,
        tx_power: 20,
        max_tx_power: 22,
        public_key: pk,
        latitude_e6: 0,
        longitude_e6: 0,
        other_params: OtherParamsConfig::default(),
        radio_frequency_khz: 915_000,
        radio_bandwidth_hz: 250_000,
        radio_spreading_factor: 10,
        radio_coding_rate: 5,
        name: name.to_owned(),
    };
    let caps = DeviceCapabilities {
        firmware_version: 14,
        max_contacts: 100,
        max_channels: 8,
        ble_pin: 0,
        firmware_build: "2026".to_owned(),
        model: "M".to_owned(),
        version: "1.14".to_owned(),
        client_repeat: false,
        path_hash_mode: 0,
    };

    let shared_ble_id = seed_uuid(930);
    let pk_1 = seed_pubkey(0xC1, 1);
    let pk_2 = seed_pubkey(0xC2, 2);
    let pk_ghost = seed_pubkey(0xC3, 3);
    let ble_ep = ConnectionMethodDto::Bluetooth {
        display_name: Some("RadioX-BLE".to_owned()),
        peripheral_uuid: shared_ble_id,
    };
    let r1_wifi = ConnectionMethodDto::Wifi {
        display_name: Some("Radio1-LAN".to_owned()),
        host: "192.168.10.1".to_owned(),
        port: 5000,
    };
    let r2_wifi = ConnectionMethodDto::Wifi {
        display_name: Some("Radio2-LAN".to_owned()),
        host: "192.168.10.2".to_owned(),
        port: 5000,
    };

    let out_r1 = store
        .connect_radio(
            shared_ble_id,
            Some(ble_ep.clone()),
            &mk_info(pk_1, "Radio1"),
            &caps,
            2_000.0,
        )
        .unwrap();
    let rid_1 = out_r1.device.radio_id;
    let _ = store
        .connect_radio(
            seed_uuid(931),
            Some(r1_wifi.clone()),
            &mk_info(pk_1, "Radio1"),
            &caps,
            2_005.0,
        )
        .unwrap();

    let (c1_id, _) = store
        .save_contact_from_frame(
            rid_1,
            &make_contact_frame(seed_pubkey(0xD1, 1), "Alice", ContactType::Chat, 0, 2_001),
        )
        .unwrap();
    let m1_id = seed_uuid(933);
    store
        .save_message(&make_msg(
            m1_id,
            rid_1,
            Some(c1_id),
            None,
            "r1-history",
            2_006,
            2_006.0,
            0,
            3,
        ))
        .unwrap();

    let out_r2_wifi = store
        .connect_radio(
            seed_uuid(934),
            Some(r2_wifi.clone()),
            &mk_info(pk_2, "Radio2"),
            &caps,
            2_010.0,
        )
        .unwrap();
    let rid_2 = out_r2_wifi.device.radio_id;
    let (c2_id, _) = store
        .save_contact_from_frame(
            rid_2,
            &make_contact_frame(seed_pubkey(0xD2, 2), "Bob", ContactType::Chat, 0, 2_010),
        )
        .unwrap();
    let m2_id = seed_uuid(936);
    store
        .save_message(&make_msg(
            m2_id,
            rid_2,
            Some(c2_id),
            None,
            "r2-history",
            2_011,
            2_011.0,
            0,
            3,
        ))
        .unwrap();

    let out_r2_ble = store
        .connect_radio(
            shared_ble_id,
            Some(ble_ep.clone()),
            &mk_info(pk_2, "Radio2-BLE"),
            &caps,
            2_020.0,
        )
        .unwrap();
    assert_eq!(out_r2_ble.device.radio_id, rid_2);
    assert_eq!(out_r2_ble.device.id, shared_ble_id);
    assert!(out_r2_ble.device.is_active);
    assert!(out_r2_ble.device.connection_methods.contains(&ble_ep));
    assert!(out_r2_ble.device.connection_methods.contains(&r2_wifi));

    let displaced_r1 = store
        .fetch_device_by_radio_id(rid_1)
        .unwrap()
        .expect("R1 row must survive paired-target displacement");
    assert_ne!(displaced_r1.id, shared_ble_id);
    assert!(!displaced_r1.is_active);
    assert_eq!(displaced_r1.public_key, pk_1.to_vec());
    assert_eq!(displaced_r1.connection_methods, vec![r1_wifi]);
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_id(c1_id)
            .unwrap()
            .map(|c| c.name),
        Some("Alice".to_owned())
    );
    assert_eq!(
        store.fetch_message(m1_id).unwrap().map(|m| m.text),
        Some("r1-history".to_owned())
    );
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_id(c2_id)
            .unwrap()
            .map(|c| c.name),
        Some("Bob".to_owned())
    );
    assert_eq!(
        store.fetch_message(m2_id).unwrap().map(|m| m.text),
        Some("r2-history".to_owned())
    );

    let (ghost_dev_id, ghost_rid) = (seed_uuid(937), seed_uuid(938));
    let mg_id = seed_uuid(940);
    store
        .save_device(&make_device(
            ghost_dev_id,
            ghost_rid,
            pk_ghost.to_vec(),
            "BackupGhost",
            false,
            vec![],
            vec!["#ghost".to_owned()],
        ))
        .unwrap();
    let (cg_id, _) = store
        .save_contact_from_frame(
            ghost_rid,
            &make_contact_frame(seed_pubkey(0xD3, 3), "Cara", ContactType::Chat, 0, 2_014),
        )
        .unwrap();
    store
        .save_message(&make_msg(
            mg_id,
            ghost_rid,
            Some(cg_id),
            None,
            "ghost-history",
            2_015,
            2_015.0,
            0,
            3,
        ))
        .unwrap();

    let out_ghost_ble = store
        .connect_radio(
            shared_ble_id,
            Some(ble_ep.clone()),
            &mk_info(pk_ghost, "Ghost-Live"),
            &caps,
            2_030.0,
        )
        .unwrap();
    assert_eq!(out_ghost_ble.device.radio_id, ghost_rid);
    assert_eq!(out_ghost_ble.device.id, shared_ble_id);
    assert!(out_ghost_ble.device.is_active);
    assert_eq!(out_ghost_ble.device.connection_methods, vec![ble_ep]);
    assert_eq!(out_ghost_ble.device.known_regions, vec!["#ghost"]);

    let displaced_r2 = store
        .fetch_device_by_radio_id(rid_2)
        .unwrap()
        .expect("R2 row with persisted history must be displaced, not cascade-deleted");
    assert_ne!(displaced_r2.id, shared_ble_id);
    assert!(!displaced_r2.is_active);
    assert_eq!(displaced_r2.connection_methods, vec![r2_wifi]);
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_id(c2_id)
            .unwrap()
            .map(|c| c.name),
        Some("Bob".to_owned())
    );
    assert_eq!(
        store.fetch_message(m2_id).unwrap().map(|m| m.text),
        Some("r2-history".to_owned())
    );
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_id(cg_id)
            .unwrap()
            .map(|c| c.name),
        Some("Cara".to_owned())
    );
    assert_eq!(
        store.fetch_message(mg_id).unwrap().map(|m| m.text),
        Some("ghost-history".to_owned())
    );
}

#[test]
fn import_connection_identity_in_place_rotation_ghost_adoption_and_guards() {
    use mc1_store::backup::dto::ConnectionMethodDto;
    use meshcore::{OtherParamsConfig, SelfInfo};

    let (_dir, store) = open_temp_store();
    let mk_info = |pk: [u8; 32], name: &str, freq: u32| SelfInfo {
        advertisement_type: ContactType::Chat,
        tx_power: 20,
        max_tx_power: 22,
        public_key: pk,
        latitude_e6: 0,
        longitude_e6: 0,
        other_params: OtherParamsConfig::default(),
        radio_frequency_khz: freq,
        radio_bandwidth_hz: 250_000,
        radio_spreading_factor: 10,
        radio_coding_rate: 5,
        name: name.to_owned(),
    };

    let (dev_id, rid) = (seed_uuid(950), seed_uuid(951));
    let pk_1 = seed_pubkey(0xB1, 1);
    let pk_2 = seed_pubkey(0xB2, 2);
    let ble_ep = ConnectionMethodDto::Bluetooth {
        display_name: Some("Radio1".to_owned()),
        peripheral_uuid: dev_id,
    };
    let mut cur = make_device(
        dev_id,
        rid,
        pk_1.to_vec(),
        "Radio1",
        false,
        vec![ble_ep.clone()],
        vec!["#cur-region".to_owned()],
    );
    cur.last_contact_sync = 8_888;
    cur.default_flood_scope_name = Some("#cur-region".to_owned());
    cur.ocv_preset = Some("custom".to_owned());
    cur.custom_ocv_array_string = Some("4200,3800,3300".to_owned());
    cur.applied_radio_preset_id = Some("us-narrow".to_owned());
    store.save_device(&cur).unwrap();

    assert_eq!(
        store
            .import_connection_identity(
                seed_uuid(999),
                rid,
                pk_1,
                &mk_info(pk_2, "X", 915_000),
                None,
                None,
            )
            .unwrap(),
        None
    );
    assert_eq!(
        store
            .import_connection_identity(
                dev_id,
                seed_uuid(998),
                pk_1,
                &mk_info(pk_2, "X", 915_000),
                None,
                None,
            )
            .unwrap(),
        None
    );
    assert_eq!(
        store
            .import_connection_identity(
                dev_id,
                rid,
                pk_2,
                &mk_info(pk_2, "X", 915_000),
                None,
                None,
            )
            .unwrap(),
        None
    );

    let wifi_ep = ConnectionMethodDto::Wifi {
        display_name: Some("LAN".to_owned()),
        host: "10.0.0.5".to_owned(),
        port: 5000,
    };
    let rotated = store
        .import_connection_identity(
            dev_id,
            rid,
            pk_1,
            &mk_info(pk_2, "RotatedInPlace", 906_875),
            Some(wifi_ep.clone()),
            Some(2_000.0),
        )
        .unwrap()
        .expect("in-place rotation succeeds");
    assert_eq!(rotated.radio_id, rid);
    assert_eq!(rotated.id, dev_id);
    assert_eq!(rotated.public_key, pk_2);
    assert_eq!(rotated.node_name, "RotatedInPlace");
    assert_eq!(rotated.frequency, 906_875);
    assert!(rotated.is_active);
    assert_eq!(rotated.last_connected, 2_000.0);
    assert!(rotated.connection_methods.contains(&ble_ep));
    assert!(rotated.connection_methods.contains(&wifi_ep));

    let (g1_id, g1_rid) = (seed_uuid(952), seed_uuid(953));
    let pk_g1 = seed_pubkey(0xB3, 3);
    let g1_wifi = ConnectionMethodDto::Wifi {
        display_name: Some("GhostWiFi".to_owned()),
        host: "10.0.0.9".to_owned(),
        port: 5000,
    };
    let mut ghost1 = make_device(
        g1_id,
        g1_rid,
        pk_g1.to_vec(),
        "Ghost1",
        false,
        vec![g1_wifi.clone()],
        vec!["#ghost-region".to_owned()],
    );
    ghost1.last_contact_sync = 42;
    ghost1.default_flood_scope_name = Some("#ghost-region".to_owned());
    ghost1.ocv_preset = Some("liion".to_owned());
    ghost1.custom_ocv_array_string = None;
    ghost1.applied_radio_preset_id = None;
    store.save_device(&ghost1).unwrap();

    store
        .with_write_tx(|tx| {
            tx.execute(
                "DELETE FROM radio_endpoints WHERE radio_id = ?1 AND transport_kind = 'wifi';",
                [&rid[..]],
            )?;
            Ok(())
        })
        .unwrap();

    let adopted1 = store
        .import_connection_identity(
            dev_id,
            rid,
            pk_2,
            &mk_info(pk_g1, "AdoptedGhost1", 915_000),
            None,
            Some(2_010.0),
        )
        .unwrap()
        .expect("ghost adoption succeeds");
    assert_eq!(adopted1.radio_id, g1_rid);
    assert_eq!(adopted1.id, dev_id);
    assert_eq!(adopted1.last_contact_sync, 42);
    assert_eq!(
        adopted1.default_flood_scope_name.as_deref(),
        Some("#ghost-region")
    );
    assert_eq!(adopted1.known_regions, vec!["#ghost-region"]);
    assert_eq!(adopted1.ocv_preset.as_deref(), Some("liion"));
    assert_eq!(
        adopted1.custom_ocv_array_string, None,
        "cur's custom OCV array must not leak onto ghost with an explicit ocv_preset"
    );
    assert_eq!(
        adopted1.applied_radio_preset_id.as_deref(),
        Some("us-narrow")
    );
    assert!(adopted1.connection_methods.contains(&ble_ep));
    assert!(adopted1.connection_methods.contains(&g1_wifi));
    assert!(store.fetch_device_by_radio_id(rid).unwrap().is_none());

    store
        .with_write_tx(|tx| {
            tx.execute(
                "UPDATE radios SET ocv_preset = 'custom', custom_ocv_array_string = '4150,3600', last_contact_sync = 7777, default_flood_scope_name = '#other' WHERE radio_id = ?1;",
                [&g1_rid[..]],
            )?;
            Ok(())
        })
        .unwrap();
    let (g2_id, g2_rid) = (seed_uuid(954), seed_uuid(955));
    let pk_g2 = seed_pubkey(0xB4, 4);
    let mut ghost2 = make_device(
        g2_id,
        g2_rid,
        pk_g2.to_vec(),
        "Ghost2",
        false,
        vec![],
        vec!["#g2".to_owned()],
    );
    ghost2.last_contact_sync = 77;
    ghost2.default_flood_scope_name = Some("#g2".to_owned());
    ghost2.ocv_preset = None;
    ghost2.custom_ocv_array_string = None;
    ghost2.applied_radio_preset_id = None;
    store.save_device(&ghost2).unwrap();

    let adopted2 = store
        .import_connection_identity(
            dev_id,
            g1_rid,
            pk_g1,
            &mk_info(pk_g2, "AdoptedGhost2", 915_000),
            None,
            Some(2_020.0),
        )
        .unwrap()
        .expect("second ghost adoption succeeds");
    assert_eq!(adopted2.radio_id, g2_rid);
    assert_eq!(adopted2.id, dev_id);
    assert_eq!(adopted2.last_contact_sync, 77);
    assert_eq!(adopted2.default_flood_scope_name.as_deref(), Some("#g2"));
    assert_eq!(adopted2.known_regions, vec!["#g2"]);
    assert_eq!(adopted2.ocv_preset.as_deref(), Some("custom"));
    assert_eq!(
        adopted2.custom_ocv_array_string.as_deref(),
        Some("4150,3600")
    );
    assert_eq!(
        adopted2.applied_radio_preset_id.as_deref(),
        Some("us-narrow")
    );
}
