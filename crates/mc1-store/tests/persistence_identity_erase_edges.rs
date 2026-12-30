#![forbid(unsafe_code)]

mod common;

use crate::common::persistence_seeds::{
    make_contact_frame, make_device, make_msg, open_temp_store, seed_pubkey, seed_uuid,
};
use mc1_codecs::ChannelSlotIndex;
use mc1_store::StorageError;
use mc1_store::backup::dto::{
    BluetoothAddress, ChannelDto, PairingState, RadioEndpoint, RoomMessageDto, WifiEndpoint,
};
use mc1_store::channel_slots::{
    ChannelKind, PUBLIC_CHANNEL_SECRET, PersistedChannelSlot, RadioChannelSlotBinding,
    diff_channel_slots,
};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::store::{
    ChannelIdTextRulesInput, ChannelTextRulesDecision, TextRule, TextRuleLookIn, TextRuleMatchKind,
    TextRulesKind, TextRulesPreference, TextRulesSelection, UnassignedChannelFrame,
};
use meshcore::{ChannelInfo, ContactType};
use rusqlite::params;
use std::collections::BTreeMap;

fn sync_channels(
    store: &mc1_store::db::SqliteStore,
    radio_id: [u8; 16],
    configured: &[ChannelInfo],
    unconfigured: &[u8],
) -> Vec<PersistedChannelSlot> {
    let prior = store.fetch_persisted_channel_slots(radio_id).unwrap();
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
    let live_rid = seed_uuid(101);
    let erase_rid = seed_uuid(103);
    let erase_ble = BluetoothAddress::CoreBluetoothUuid(seed_uuid(102));
    let live_dev = make_device(
        live_rid,
        seed_pubkey(0x11, 1).to_vec(),
        "Live",
        PairingState::Paired,
        vec![],
        vec![],
    );
    let erase_dev = make_device(
        erase_rid,
        seed_pubkey(0x22, 1).to_vec(),
        "Erasing",
        PairingState::Paired,
        vec![RadioEndpoint::Bluetooth {
            address: erase_ble,
            display_name: Some("Erasing-BLE".to_owned()),
        }],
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
            Some(erase_ch_id),
            "pending-erase-msg",
            1_700_000_010,
            1_700_000_010_000,
            MESSAGE_DIRECTION_INCOMING,
            mc1_store::backup::dto::MessageStatus::Received,
        ))
        .unwrap();
    let erase_sess = store
        .reuse_or_create_room_membership(&mc1_store::store::rooms::RoomMembershipPresentation {
            radio_id: erase_rid,
            public_key: seed_pubkey(0x33, 1).to_vec(),
            name: "Room".to_owned(),
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    let erase_rm_id = seed_uuid(111);
    store
        .insert_outgoing_room_message(&RoomMessageDto {
            admitted_seq: 0,
            id: erase_rm_id,
            room_membership_id: erase_sess.id,
            author: mc1_store::backup::dto::RoomPostAuthor::SelfLocal,
            author_name: None,
            text: "room-msg".to_owned(),
            timestamp: 1_700_000_020,
            created_at_ms: 1_700_000_020_000,
            deduplication_key: "rm-erase-1".to_owned(),
            status: mc1_store::backup::dto::RoomMessageStatus::Outgoing(
                mc1_store::backup::dto::BroadcastDeliveryStatus::Sent,
            ),
            ack_code: None,
            round_trip_time: None,
            retry_attempt: 0,
            max_retry_attempts: 3,
            failure_seen: false,
            has_inline_media: false,
            updated_at_ms: 0,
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

    let erase_row = store.begin_radio_erase(erase_rid, true).unwrap();
    assert_eq!(erase_row.radio_id, erase_rid);
    assert_eq!(erase_row.bluetooth_address, Some(erase_ble));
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
            .fetch_room_membership_by_id(erase_sess.id)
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
    let (ble_uuid, rid) = (seed_uuid(200), seed_uuid(201));
    let ble_addr = BluetoothAddress::CoreBluetoothUuid(ble_uuid);
    let pk = seed_pubkey(0x41, 1).to_vec();
    let mut initial = make_device(
        rid,
        pk.clone(),
        "Initial",
        PairingState::Paired,
        vec![RadioEndpoint::Bluetooth {
            display_name: Some("Initial".to_owned()),
            address: ble_addr,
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
        .connect_radio(None, &reconnect_info, &caps, 1_700_001_000_000)
        .unwrap()
        .device;
    let stored = store.fetch_device_by_radio_id(rid).unwrap().unwrap();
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
        assert_eq!(d.pairing_state, PairingState::Paired);
        assert_eq!(d.pre_repeat_frequency, Some(910_525));
    }

    caps.client_repeat = false;
    let _ = store
        .connect_radio(None, &reconnect_info, &caps, 1_700_001_001_000)
        .unwrap();
    let after_no_repeat = store.fetch_device_by_radio_id(rid).unwrap().unwrap();
    assert_eq!(after_no_repeat.auto_add_config, 0b1011);
    assert_eq!(after_no_repeat.auto_add_max_hops, 5);
    assert_eq!(after_no_repeat.pre_repeat_frequency, None);

    let ghost_rid = seed_uuid(203);
    let ghost_pk = seed_pubkey(0x42, 2);
    let ghost = make_device(
        ghost_rid,
        ghost_pk.to_vec(),
        "Ghost",
        PairingState::Ghost,
        vec![],
        vec![],
    );
    store.save_device(&ghost).unwrap();
    store.begin_radio_erase(ghost_rid, false).unwrap();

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
        store.import_connection_identity(rid, pk_arr, &info, None, None),
        Err(StorageError::RadioErasePending)
    ));

    store.cancel_radio_erase(ghost_rid).unwrap();

    store.begin_radio_erase(rid, false).unwrap();
    assert!(matches!(
        store.import_connection_identity(rid, pk_arr, &info, None, None),
        Err(StorageError::RadioErasePending)
    ));
    store.cancel_radio_erase(rid).unwrap();

    let adopted = store
        .import_connection_identity(rid, pk_arr, &info, None, None)
        .unwrap()
        .expect("ghost adoption succeeds after clearing pending erase")
        .device;
    assert_eq!(adopted.radio_id, ghost_rid);
    assert_eq!(adopted.bluetooth_address(), Some(ble_addr));
    assert_eq!(adopted.pairing_state, PairingState::Paired);
    assert_eq!(adopted.public_key, ghost_pk);
}

#[test]
fn channel_save_preserves_is_pinned_and_applies_firmware_slot_and_secret_semantics() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(211);
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(0x51, 1).to_vec(),
            "Radio",
            PairingState::Paired,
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
            Some(ch_id),
            "keep me",
            1_700_000_010,
            10_000,
            0,
            mc1_store::backup::dto::MessageStatus::Received,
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
    let prior_unslotted = store.fetch_channel_by_id(ch_id).unwrap().unwrap();
    assert_eq!(prior_unslotted.slot_index, None);
    assert!(prior_unslotted.is_pinned);
    assert_eq!(prior_unslotted.name, "OpsRenamed");
    let after_reassign = store.fetch_channel_by_index(rid, 1).unwrap().unwrap();
    assert_ne!(after_reassign.id, ch_id);
    assert_eq!(after_reassign.slot_index, Some(1));
    assert!(!after_reassign.is_pinned);
    assert_eq!(after_reassign.name, "OpsReset");
    assert!(store.fetch_message(msg_id).unwrap().is_some());

    let _ = sync_channels(&store, rid, &[], &[1]);
    assert!(store.fetch_channel_by_index(rid, 1).unwrap().is_none());
    let reset_unslotted = store
        .fetch_channel_by_id(after_reassign.id)
        .unwrap()
        .unwrap();
    assert_eq!(reset_unslotted.slot_index, None);
}

#[test]
fn channel_catalog_secret_identity_slot_moves_duplicates_unslotted_ordering_and_kind() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(214);
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(0x52, 1).to_vec(),
            "CatalogRadio",
            PairingState::Paired,
            vec![],
            vec![],
        ))
        .unwrap();

    let hashtag_secret = meshcore::hashtag_channel_secret("#mesh-ops");
    let private_secret = [0xA1; 16];
    let unslotted_old_secret = [0xB2; 16];
    let unslotted_new_secret = [0xC3; 16];

    assert_eq!(
        ChannelKind::classify("Public", &PUBLIC_CHANNEL_SECRET),
        ChannelKind::Public
    );
    let mut padded_public = [0u8; 32];
    padded_public[..16].copy_from_slice(&PUBLIC_CHANNEL_SECRET);
    assert_eq!(
        ChannelKind::classify("RenamedPublic", &padded_public),
        ChannelKind::Public
    );
    assert_eq!(
        ChannelKind::classify("#mesh-ops", &hashtag_secret),
        ChannelKind::Hashtag
    );
    assert_eq!(
        ChannelKind::classify("#Mesh-Ops", &hashtag_secret),
        ChannelKind::Hashtag
    );
    assert_eq!(
        ChannelKind::classify("#mesh-ops", &private_secret),
        ChannelKind::Private
    );
    assert_eq!(
        ChannelKind::classify("#", &private_secret),
        ChannelKind::Private
    );
    assert_eq!(
        ChannelKind::classify("Ops", &private_secret),
        ChannelKind::Private
    );
    assert_eq!(
        TextRulesKind::from_channel_kind(ChannelKind::Public),
        TextRulesKind::PublicChannel
    );
    assert_eq!(
        TextRulesKind::from_channel_kind(ChannelKind::Hashtag),
        TextRulesKind::HashtagChannel
    );
    assert_eq!(
        TextRulesKind::from_channel_kind(ChannelKind::Private),
        TextRulesKind::PrivateChannel
    );

    let hashtag_secret_b64 = {
        use base64::Engine as _;
        base64::engine::general_purpose::STANDARD.encode(hashtag_secret)
    };
    let legacy_json = serde_json::json!({
        "id": "00000000-0000-4000-8000-0000000000AA",
        "radioID": "00000000-0000-4000-8000-0000000000BB",
        "index": 2,
        "name": "#mesh-ops",
        "secret": hashtag_secret_b64,
        "isEnabled": true,
        "unreadCount": 0
    });
    let decoded_legacy: ChannelDto = serde_json::from_value(legacy_json).unwrap();
    assert_eq!(decoded_legacy.kind, ChannelKind::Hashtag);
    assert_eq!(decoded_legacy.slot_index, None);
    let reencoded = serde_json::to_value(&decoded_legacy).unwrap();
    assert_eq!(reencoded["kind"], serde_json::json!("hashtag"));
    assert!(reencoded.get("slotIndex").is_none());

    let _ = sync_channels(
        &store,
        rid,
        &[
            ChannelInfo {
                index: 0,
                name: "Public".to_owned(),
                secret: meshcore::Secret::new(PUBLIC_CHANNEL_SECRET),
            },
            ChannelInfo {
                index: 1,
                name: "#mesh-ops".to_owned(),
                secret: meshcore::Secret::new(hashtag_secret),
            },
            ChannelInfo {
                index: 2,
                name: "Alpha".to_owned(),
                secret: meshcore::Secret::new(unslotted_old_secret),
            },
            ChannelInfo {
                index: 4,
                name: "Beta".to_owned(),
                secret: meshcore::Secret::new(unslotted_new_secret),
            },
        ],
        &[],
    );

    let pub_ch = store.fetch_channel_by_index(rid, 0).unwrap().unwrap();
    let hash_ch = store.fetch_channel_by_index(rid, 1).unwrap().unwrap();
    let alpha_ch = store.fetch_channel_by_index(rid, 2).unwrap().unwrap();
    let beta_ch = store.fetch_channel_by_index(rid, 4).unwrap().unwrap();
    assert_eq!(pub_ch.kind, ChannelKind::Public);
    assert_eq!(hash_ch.kind, ChannelKind::Hashtag);
    assert_eq!(alpha_ch.kind, ChannelKind::Private);
    assert_eq!(beta_ch.kind, ChannelKind::Private);

    store.set_channel_pinned(hash_ch.id, true).unwrap();
    store
        .update_channel_last_message(alpha_ch.id, Some(100_000))
        .unwrap();
    store
        .update_channel_last_message(beta_ch.id, Some(250_000))
        .unwrap();
    store
        .with_write_tx(|tx| {
            tx.execute(
                "UPDATE channels SET text_rules_override = 'off' WHERE id = ?1;",
                [&hash_ch.id[..]],
            )?;
            Ok(())
        })
        .unwrap();

    let _ = sync_channels(
        &store,
        rid,
        &[
            ChannelInfo {
                index: 0,
                name: "Public".to_owned(),
                secret: meshcore::Secret::new(PUBLIC_CHANNEL_SECRET),
            },
            ChannelInfo {
                index: 3,
                name: "#mesh-ops".to_owned(),
                secret: meshcore::Secret::new(hashtag_secret),
            },
            ChannelInfo {
                index: 5,
                name: "#mesh-ops".to_owned(),
                secret: meshcore::Secret::new(hashtag_secret),
            },
        ],
        &[1, 2, 4],
    );

    let moved = store
        .fetch_channel_by_secret(rid, &hashtag_secret)
        .unwrap()
        .unwrap();
    assert_eq!(moved.id, hash_ch.id);
    assert_eq!(moved.slot_index, Some(3));
    assert!(moved.is_pinned);
    let override_after: Option<String> = store
        .with_read(|conn| {
            Ok(conn.query_row(
                "SELECT text_rules_override FROM channels WHERE id = ?1;",
                [&hash_ch.id[..]],
                |r| r.get(0),
            )?)
        })
        .unwrap();
    assert_eq!(override_after.as_deref(), Some("off"));

    let slot_bindings = store.fetch_radio_channel_slots(rid).unwrap();
    assert_eq!(
        slot_bindings,
        vec![
            RadioChannelSlotBinding {
                slot_index: 0,
                channel_id: pub_ch.id,
            },
            RadioChannelSlotBinding {
                slot_index: 3,
                channel_id: hash_ch.id,
            },
            RadioChannelSlotBinding {
                slot_index: 5,
                channel_id: hash_ch.id,
            },
        ]
    );
    assert_eq!(
        store.fetch_channel_id_for_slot(rid, 3).unwrap(),
        Some(hash_ch.id)
    );
    assert_eq!(
        store.fetch_channel_id_for_slot(rid, 5).unwrap(),
        Some(hash_ch.id)
    );
    assert_eq!(store.fetch_channel_id_for_slot(rid, 1).unwrap(), None);
    assert_eq!(
        store.fetch_slots_for_channel(rid, hash_ch.id).unwrap(),
        vec![3, 5]
    );
    assert_eq!(
        store.fetch_channel_by_index(rid, 5).unwrap().unwrap().id,
        hash_ch.id
    );

    let ordered = store.fetch_channels(rid).unwrap();
    let summary: Vec<(UuidBytes, Option<u8>)> =
        ordered.iter().map(|c| (c.id, c.slot_index)).collect();
    assert_eq!(
        summary,
        vec![
            (pub_ch.id, Some(0)),
            (hash_ch.id, Some(3)),
            (beta_ch.id, None),
            (alpha_ch.id, None),
        ]
    );

    let hash_convs = store
        .text_rules_conversations(Some(TextRulesKind::HashtagChannel))
        .unwrap();
    assert_eq!(hash_convs.len(), 1);
    assert_eq!(hash_convs[0].key.conversation_id, hash_ch.id);
    let priv_convs = store
        .text_rules_conversations(Some(TextRulesKind::PrivateChannel))
        .unwrap();
    assert_eq!(priv_convs.len(), 2);

    let pref = TextRulesPreference::new(
        BTreeMap::from([(TextRulesKind::HashtagChannel, TextRulesSelection::All)]),
        vec![TextRule {
            id: seed_uuid(215),
            phrase: "blocked-word".to_owned(),
            look_in: TextRuleLookIn::Message,
            match_kind: TextRuleMatchKind::Contains,
        }],
    );
    let by_id_decision = store
        .admit_channel_text_rules_by_id(
            &ChannelIdTextRulesInput {
                radio_id: rid,
                channel_id: hash_ch.id,
                sender_timestamp: 500,
                wire_text_type: 0,
                wire_text: b"Bob: blocked-word",
                field_sender: Some("Bob"),
                field_body: "blocked-word",
                arrived_at_ms: 500_000,
                is_reaction: false,
            },
            Some(&pref),
        )
        .unwrap();
    assert_eq!(
        by_id_decision,
        ChannelTextRulesDecision::Suppressed { recorded: true }
    );
}

#[test]
fn unassigned_channel_messages_append_drain_clear_reopen_and_cascade() {
    use mc1_store::db::{SqliteStore, StoragePaths};
    use tempfile::TempDir;

    let tmp = TempDir::new().unwrap();
    let rid1 = seed_uuid(216);
    let rid2 = seed_uuid(217);

    {
        let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
        store
            .save_device(&make_device(
                rid1,
                seed_pubkey(0x53, 1).to_vec(),
                "RadioOne",
                PairingState::Paired,
                vec![],
                vec![],
            ))
            .unwrap();
        store
            .save_device(&make_device(
                rid2,
                seed_pubkey(0x54, 1).to_vec(),
                "RadioTwo",
                PairingState::Paired,
                vec![],
                vec![],
            ))
            .unwrap();

        let text_frame = UnassignedChannelFrame::Text {
            txt_type: 0,
            text: "Alice: first".to_owned(),
            path_len: 2,
            snr_quarter_db: Some(24),
            sender_timestamp: 1_700_000_001,
        };
        let dgram_frame = UnassignedChannelFrame::GroupData {
            data_type: 0x0104,
            payload_bytes: vec![0xDE, 0xAD, 0xBE, 0xEF],
            path_len: 1,
            snr_quarter_db: -12,
        };
        let text_no_snr = UnassignedChannelFrame::Text {
            txt_type: 1,
            text: "Bob: third".to_owned(),
            path_len: 0xFF,
            snr_quarter_db: None,
            sender_timestamp: 1_700_000_003,
        };

        let seq1 = store
            .append_unassigned_channel_message(rid1, 2, 100_500, &text_frame)
            .unwrap();
        let seq2 = store
            .append_unassigned_channel_message(rid1, 2, 101_500, &dgram_frame)
            .unwrap();
        let seq3 = store
            .append_unassigned_channel_message(rid1, 2, 102_500, &text_no_snr)
            .unwrap();
        assert_eq!((seq1, seq2, seq3), (1, 2, 3));
        assert_eq!(text_frame.snr(), Some(6.0));
        assert_eq!(dgram_frame.snr(), Some(-3.0));
        assert_eq!(text_no_snr.snr(), None);

        let _ = store
            .append_unassigned_channel_message(rid1, 4, 103_000, &text_frame)
            .unwrap();
        let _ = store
            .append_unassigned_channel_message(rid2, 2, 104_000, &dgram_frame)
            .unwrap();
        assert_eq!(
            store.fetch_unassigned_channel_slots(rid1).unwrap(),
            vec![2, 4]
        );
    }

    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let peeked = store.fetch_unassigned_channel_messages(rid1, 2).unwrap();
    assert_eq!(peeked.len(), 3);
    assert_eq!(
        peeked.iter().map(|m| m.arrival_seq).collect::<Vec<_>>(),
        vec![1, 2, 3]
    );

    let drained = store.drain_unassigned_channel_messages(rid1, 2).unwrap();
    assert_eq!(drained, peeked);
    assert_eq!(drained[0].received_at_ms, 100_500);
    assert_eq!(
        drained[0].frame,
        UnassignedChannelFrame::Text {
            txt_type: 0,
            text: "Alice: first".to_owned(),
            path_len: 2,
            snr_quarter_db: Some(24),
            sender_timestamp: 1_700_000_001,
        }
    );
    assert_eq!(
        drained[1].frame,
        UnassignedChannelFrame::GroupData {
            data_type: 0x0104,
            payload_bytes: vec![0xDE, 0xAD, 0xBE, 0xEF],
            path_len: 1,
            snr_quarter_db: -12,
        }
    );
    assert_eq!(
        drained[2].frame,
        UnassignedChannelFrame::Text {
            txt_type: 1,
            text: "Bob: third".to_owned(),
            path_len: 0xFF,
            snr_quarter_db: None,
            sender_timestamp: 1_700_000_003,
        }
    );
    assert!(
        store
            .fetch_unassigned_channel_messages(rid1, 2)
            .unwrap()
            .is_empty()
    );
    assert_eq!(
        store
            .fetch_unassigned_channel_messages(rid1, 4)
            .unwrap()
            .len(),
        1
    );
    assert_eq!(
        store
            .fetch_unassigned_channel_messages(rid2, 2)
            .unwrap()
            .len(),
        1
    );

    let cleared = store.clear_unassigned_channel_messages(rid1, 4).unwrap();
    assert_eq!(cleared, 1);
    assert!(
        store
            .fetch_unassigned_channel_messages(rid1, 4)
            .unwrap()
            .is_empty()
    );
    assert_eq!(
        store
            .fetch_unassigned_channel_messages(rid2, 2)
            .unwrap()
            .len(),
        1
    );

    store
        .with_write_tx(|tx| {
            tx.execute("DELETE FROM radios WHERE radio_id = ?1;", [&rid2[..]])?;
            Ok(())
        })
        .unwrap();
    assert!(
        store
            .fetch_unassigned_channel_messages(rid2, 2)
            .unwrap()
            .is_empty()
    );
}

#[test]
fn contact_prefix_lookup_rejects_empty_and_matches_short_prefixes() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(221);
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(0x61, 1).to_vec(),
            "Radio",
            PairingState::Paired,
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

    use mc1_store::store::PrefixMatch;

    let mut pk_11_alt = [0x01; 32];
    pk_11_alt[0] = 0x11;
    pk_11_alt[1] = 0x22;
    pk_11_alt[2] = 0x99;
    store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(pk_11_alt, "Alex", ContactType::Chat, 0, 102),
        )
        .unwrap();

    assert_eq!(
        store
            .fetch_contact_without_avatar_by_prefix(rid, &[])
            .unwrap(),
        PrefixMatch::None
    );
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_prefix(rid, &[0x11, 0x22, 0x33, 0x44])
            .unwrap()
            .into_unique()
            .map(|c| c.name),
        Some("Alice".to_owned())
    );
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_prefix(rid, &[0x11, 0x22])
            .unwrap(),
        PrefixMatch::Ambiguous
    );
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_prefix(rid, &[0x11])
            .unwrap(),
        PrefixMatch::Ambiguous
    );
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_prefix(rid, &[0xFF, 0xFF, 0xFF, 0xFF])
            .unwrap()
            .into_unique()
            .map(|c| c.name),
        Some("Zulu".to_owned())
    );
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_prefix(rid, &[0x11, 0x22, 0x33, 0x99])
            .unwrap(),
        PrefixMatch::None
    );

    let other_rid = seed_uuid(239);
    store
        .save_device(&make_device(
            other_rid,
            seed_pubkey(0x79, 1).to_vec(),
            "OtherRadio",
            PairingState::Paired,
            vec![],
            vec![],
        ))
        .unwrap();
    let mut pk_ff_other = [0xEE; 32];
    pk_ff_other[0] = 0xFF;
    pk_ff_other[1] = 0xFF;
    pk_ff_other[2] = 0xFF;
    pk_ff_other[3] = 0xFF;
    store
        .save_contact_from_frame(
            other_rid,
            &make_contact_frame(pk_ff_other, "OtherZulu", ContactType::Chat, 0, 103),
        )
        .unwrap();
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_prefix(rid, &[0xFF, 0xFF, 0xFF, 0xFF])
            .unwrap()
            .into_unique()
            .map(|c| c.name),
        Some("Zulu".to_owned())
    );
}

#[test]
fn channel_and_room_text_rules_evaluate_current_db_state_regardless_of_expected_id() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(231);
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(0x71, 1).to_vec(),
            "Radio",
            PairingState::Paired,
            vec![],
            vec![],
        ))
        .unwrap();
    let ch_id = save_channel(
        &store,
        rid,
        &ChannelInfo {
            index: 0,
            name: "Public".to_owned(),
            secret: meshcore::Secret::new(PUBLIC_CHANNEL_SECRET),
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
        .admit_channel_text_rules_by_id(
            &ChannelIdTextRulesInput {
                radio_id: rid,
                channel_id: ch_id,
                sender_timestamp: 100,
                wire_text_type: 0,
                wire_text: b"Bob: buy spam",
                field_sender: Some("Bob"),
                field_body: "buy spam",
                arrived_at_ms: 100_000,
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
        .admit_channel_text_rules_by_id(
            &ChannelIdTextRulesInput {
                radio_id: rid,
                channel_id: ch_id,
                sender_timestamp: 101,
                wire_text_type: 0,
                wire_text: b"Bob: clean message",
                field_sender: Some("Bob"),
                field_body: "clean message",
                arrived_at_ms: 101_000,
                is_reaction: false,
            },
            Some(&pref),
        )
        .unwrap();
    assert_eq!(allowed_mismatch, ChannelTextRulesDecision::Allowed);

    let room_pk = seed_pubkey(0x72, 2);
    let sess = store
        .reuse_or_create_room_membership(&mc1_store::store::rooms::RoomMembershipPresentation {
            radio_id: rid,
            public_key: room_pk.to_vec(),
            name: "Lounge".to_owned(),
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    let sess_id = sess.id;
    store
        .update_room_membership_login(sess_id, 2, Some(100_000))
        .unwrap();
    let author_pk = seed_pubkey(0x73, 3);
    let make_post = |id, text: &str, ts, key: &str| RoomMessageDto {
        ack_code: None,
        admitted_seq: 0,
        author: mc1_store::backup::dto::RoomPostAuthor::Remote {
            prefix: Some(author_pk[..4].try_into().unwrap()),
        },
        author_name: None,
        created_at_ms: i64::from(ts) * 1_000,
        deduplication_key: key.to_owned(),
        failure_seen: false,
        has_inline_media: false,
        id,
        max_retry_attempts: 0,
        retry_attempt: 0,
        room_membership_id: sess_id,
        round_trip_time: None,
        status: mc1_store::backup::dto::RoomMessageStatus::Received,
        text: text.to_owned(),
        timestamp: ts,
        updated_at_ms: 0,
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
    use mc1_store::store::{LinkPreviewDataDto, WatchlistFailureKind};

    let (_dir, store) = open_temp_store();
    let (r1_ble, r1, r1_pk) = (
        BluetoothAddress::CoreBluetoothUuid(seed_uuid(501)),
        seed_uuid(502),
        seed_pubkey(0xA1, 1),
    );
    let (r2, r2_pk) = (seed_uuid(504), seed_pubkey(0xA2, 2));
    let (ghost_rid, ghost_pk) = (seed_uuid(506), seed_pubkey(0xA3, 3));

    let d1 = make_device(
        r1,
        r1_pk.to_vec(),
        "RadioOne",
        PairingState::Paired,
        vec![
            RadioEndpoint::Bluetooth {
                display_name: Some("BLE-1".into()),
                address: r1_ble,
            },
            RadioEndpoint::Bluetooth {
                display_name: Some("BLE-Dup".into()),
                address: BluetoothAddress::CoreBluetoothUuid(seed_uuid(599)),
            },
            RadioEndpoint::Wifi(WifiEndpoint {
                display_name: Some("LAN".into()),
                host: "Radio.Local".into(),
                port: 5000,
            }),
            RadioEndpoint::Wifi(WifiEndpoint {
                display_name: Some("LAN-Dup".into()),
                host: "radio.local".into(),
                port: 5000,
            }),
        ],
        vec!["#west".into(), "#north".into()],
    );
    store.save_device(&d1).unwrap();
    let loaded_d1 = store
        .fetch_device_by_bluetooth_address(r1_ble)
        .unwrap()
        .unwrap();
    assert_eq!(loaded_d1.endpoints.len(), 2);
    assert_eq!(loaded_d1.known_regions, vec!["#west", "#north"]);

    let d2 = make_device(
        r2,
        r2_pk.to_vec(),
        "RadioTwo",
        PairingState::Paired,
        vec![RadioEndpoint::Wifi(WifiEndpoint {
            display_name: Some("Two".into()),
            host: "10.0.0.2".into(),
            port: 5000,
        })],
        vec!["#keep".into()],
    );
    store.save_device(&d2).unwrap();

    let ghost = make_device(
        ghost_rid,
        ghost_pk.to_vec(),
        "BackupGhost",
        PairingState::Ghost,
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
            .update_contact_avatar(c_shared, Some(b"AV-SH"), 10_000)
            .unwrap();
        store
            .update_contact_avatar(c_own, Some(b"AV-OWN"), 11_000)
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
        let mut msg = make_msg(
            msg_id,
            rid,
            Some(c_own),
            None,
            "hi",
            100,
            100_000,
            0,
            mc1_store::backup::dto::MessageStatus::Received,
        );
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
            101_000,
            0,
            mc1_store::backup::dto::MessageStatus::Received,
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
                fetched_at_ms: 100_000,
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
                fetched_at_ms: 100_000,
            })
            .unwrap();
        store
            .create_saved_trace_path_with_id(
                seed_uuid(tag + 3),
                rid,
                "Path",
                &[1, 2],
                mc1_store::TraceHashWidth::OneByte,
                false,
                100_000,
                None,
            )
            .unwrap();
        store
            .save_watchlist_failure(rid, c_own, WatchlistFailureKind::NoReply, 200)
            .unwrap();
        store
            .with_write_tx(|tx| {
                tx.execute(
                    "INSERT INTO message_repeats (id, message_id, received_at_ms, path_nodes) VALUES (?1, ?2, 100000, X'AA');",
                    params![&seed_uuid(tag + 4)[..], &msg_id[..]],
                )?;
                tx.execute(
                    "INSERT INTO reactions (id, message_id, emoji, sender_name, message_hash, raw_text, received_at_ms, radio_id) VALUES (?1, ?2, '👍', 'Own', 'h', '👍', 100000, ?3);",
                    params![&seed_uuid(tag + 5)[..], &msg_id[..], &rid[..]],
                )?;
                tx.execute(
                    "INSERT INTO room_memberships (id, radio_id, public_key, name, latitude, longitude, permission_level_raw_value, unread_count) VALUES (?1, ?2, ?3, 'Room', 0.0, 0.0, 1, 0);",
                    params![&seed_uuid(tag + 6)[..], &rid[..], &own_pk[..]],
                )?;
                tx.execute(
                    "INSERT INTO remote_admin_targets (id, radio_id, public_key, name, role_raw_value, latitude, longitude, permission_level_raw_value) VALUES (?1, ?2, ?3, 'AdminTarget', 2, 0.0, 0.0, 2);",
                    params![&seed_uuid(tag + 16)[..], &rid[..], &own_pk[..]],
                )?;
                tx.execute(
                    "INSERT INTO room_messages (admitted_seq, id, room_membership_id, author_kind, author_key_prefix, text, timestamp, created_at_ms, deduplication_key, status) VALUES (100, ?1, ?2, 'remote', X'01020304', 'post', 100, 100000, 'dk', 'received');",
                    params![&seed_uuid(tag + 7)[..], &seed_uuid(tag + 6)[..]],
                )?;
                tx.execute(
                    "INSERT INTO trace_path_runs (id, saved_path_id, run_at_ms, success, round_trip_ms, hops_data) VALUES (?1, ?2, 100000, 1, 50, X'5B5D');",
                    params![&seed_uuid(tag + 8)[..], &seed_uuid(tag + 3)[..]],
                )?;
                tx.execute(
                    "INSERT INTO blocked_channel_senders (id, name, radio_id, blocked_at_ms) VALUES (?1, 'Spam', ?2, 100000);",
                    params![&seed_uuid(tag + 9)[..], &rid[..]],
                )?;
                tx.execute(
                    "INSERT INTO local_discovered_nodes (id, radio_id, public_key, name, type_raw_value, last_heard_ms, last_advert_timestamp, latitude, longitude, out_path_length, out_path) VALUES (?1, ?2, ?3, 'Disc', 1, 100000, 100, 0.0, 0.0, 0, X'');",
                    params![&seed_uuid(tag + 10)[..], &rid[..], &own_pk[..]],
                )?;
                tx.execute(
                    "INSERT INTO local_rx_log_entries (id, radio_id, received_at_ms, route_type, payload_type, payload_version, path_length, path_nodes, packet_payload, raw_payload, packet_hash, decrypt_status) VALUES (?1, ?2, 100000, 1, 2, 0, 0, X'', X'01', X'01', 'h', 0);",
                    params![&seed_uuid(tag + 11)[..], &rid[..]],
                )?;
                tx.execute(
                    "INSERT INTO local_pending_sends (id, radio_id, kind, message_id, contact_id, is_resend, message_text, message_timestamp, sequence, enqueued_at_ms) VALUES (?1, ?2, 'text_send', ?3, ?4, 0, 'hi', 100, 1, 100000);",
                    params![&seed_uuid(tag + 12)[..], &rid[..], &msg_id[..], &c_own[..]],
                )?;
                tx.execute(
                    "INSERT INTO local_recently_blocked_messages (id, radio_id, sender_timestamp, wire_text, arrived_at_ms, body, match_data) VALUES (?1, ?2, 100, X'6869', 100000, 'hi', X'7B7D');",
                    params![&seed_uuid(tag + 13)[..], &rid[..]],
                )?;
                tx.execute(
                    "INSERT INTO local_node_status_snapshots (id, timestamp_ms, node_public_key, self_radio_id) VALUES (?1, 100000, ?2, ?3), (?4, 101000, ?5, NULL);",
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
                    "local_radio_state",
                    "local_radio_ble_endpoints",
                    "radio_wifi_endpoints",
                    "radio_key_aliases",
                    "radio_regions",
                    "radio_channel_slots",
                    "contacts",
                    "channels",
                    "messages",
                    "reactions",
                    "room_memberships",
                    "remote_admin_targets",
                    "saved_trace_paths",
                    "blocked_channel_senders",
                    "local_discovered_nodes",
                    "local_rx_log_entries",
                    "local_pending_sends",
                    "local_recently_blocked_messages",
                    "local_watchlist_failures",
                    "local_pending_route_restores",
                    "local_unassigned_channel_messages",
                    "local_pending_reactions",
                ] {
                    total += c.query_row::<i64, _, _>(
                        &format!("SELECT COUNT(*) FROM {tbl} WHERE radio_id = ?1;"),
                        [&rid[..]],
                        |r| r.get(0),
                    )?;
                }
                total += c.query_row::<i64, _, _>(
                    "SELECT COUNT(*) FROM local_node_status_snapshots WHERE self_radio_id = ?1;",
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
    let adopted_out = store
        .import_connection_identity(r1, r1_pk, &ghost_info, None, None)
        .unwrap()
        .expect("ghost adoption succeeds");
    assert_eq!(
        adopted_out.orphaned_secrets,
        vec![
            mc1_store::OrphanedSecret {
                scope: mc1_store::SecretScope::RoomMember,
                public_key: only_r1_pk.to_vec(),
            },
            mc1_store::OrphanedSecret {
                scope: mc1_store::SecretScope::RemoteAdmin,
                public_key: only_r1_pk.to_vec(),
            },
        ]
    );
    let adopted = adopted_out.device;
    assert_eq!(adopted.radio_id, ghost_rid);
    assert_eq!(adopted.bluetooth_address(), Some(r1_ble));
    assert_eq!(adopted.pairing_state, PairingState::Paired);
    assert_eq!(adopted.public_key, ghost_pk);
    assert_eq!(count_for_radio(r1), 0);
    let self_snaps_on_ghost: i64 = store
        .with_read(|c| {
            Ok(c.query_row(
                "SELECT COUNT(*) FROM local_node_status_snapshots WHERE self_radio_id = ?1;",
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
            .fetch_device_by_bluetooth_address(r1_ble)
            .unwrap()
            .unwrap()
            .known_regions,
        vec!["#ghost-region"]
    );

    assert!(store.demote_device_to_ghost(r2).unwrap());
    let demoted = store.fetch_device_by_radio_id(r2).unwrap().unwrap();
    assert_eq!(demoted.pairing_state, PairingState::Ghost);
    assert!(demoted.endpoints.is_empty());
    assert_eq!(demoted.known_regions, vec!["#keep"]);
    assert!(count_for_radio(r2) >= 13);

    store.begin_radio_erase(r2, false).unwrap();
    assert!(matches!(
        store.delete_device(r2),
        Err(StorageError::RadioErasePending)
    ));
    store.cancel_radio_erase(r2).unwrap();
    let r2_deleted = store.delete_device(r2).unwrap();
    assert!(r2_deleted.deleted);
    assert_eq!(
        r2_deleted.orphaned_secrets,
        vec![
            mc1_store::OrphanedSecret {
                scope: mc1_store::SecretScope::RoomMember,
                public_key: seed_pubkey(0xB3, 3).to_vec(),
            },
            mc1_store::OrphanedSecret {
                scope: mc1_store::SecretScope::RemoteAdmin,
                public_key: seed_pubkey(0xB3, 3).to_vec(),
            },
        ]
    );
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
fn save_device_syncs_known_regions_displaces_colliding_bluetooth_and_delete_cleans_shared() {
    use mc1_store::store::LinkPreviewDataDto;

    let (_dir, store) = open_temp_store();
    let shared_ble_addr = BluetoothAddress::CoreBluetoothUuid(seed_uuid(801));
    let r1 = seed_uuid(802);
    let r2 = seed_uuid(803);
    let r_keep = seed_uuid(805);

    let shared_ble = RadioEndpoint::Bluetooth {
        display_name: Some("SharedBLE".into()),
        address: shared_ble_addr,
    };
    let r1_wifi = RadioEndpoint::Wifi(WifiEndpoint {
        display_name: Some("R1-LAN".into()),
        host: "192.168.1.11".into(),
        port: 5000,
    });
    let r2_wifi = RadioEndpoint::Wifi(WifiEndpoint {
        display_name: Some("R2-LAN".into()),
        host: "192.168.1.12".into(),
        port: 5000,
    });

    let mut d1 = make_device(
        r1,
        seed_pubkey(0xE1, 1).to_vec(),
        "First",
        PairingState::Paired,
        vec![shared_ble.clone(), r1_wifi.clone()],
        vec!["#alpha".into(), "#beta".into()],
    );
    store.save_device(&d1).unwrap();
    assert_eq!(
        store
            .fetch_device_by_radio_id(r1)
            .unwrap()
            .unwrap()
            .endpoints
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
        r_keep,
        seed_pubkey(0xE2, 2).to_vec(),
        "Keeper",
        PairingState::Paired,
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
        .update_contact_avatar(c_only, Some(b"AV-ONLY"), 10_000)
        .unwrap();
    store
        .update_contact_avatar(c_sh1, Some(b"AV-SHARED"), 11_000)
        .unwrap();

    let mut m_only = make_msg(
        seed_uuid(810),
        r1,
        Some(c_only),
        None,
        "only",
        100,
        100_000,
        0,
        mc1_store::backup::dto::MessageStatus::Received,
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
        101_000,
        0,
        mc1_store::backup::dto::MessageStatus::Received,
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
                fetched_at_ms: 100_000,
            })
            .unwrap();
    }
    store
        .with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO local_node_status_snapshots (id, timestamp_ms, node_public_key, self_radio_id) VALUES (?1, 100000, ?2, NULL), (?3, 101000, ?4, NULL);",
                params![&seed_uuid(812)[..], &only_r1_pk[..], &seed_uuid(813)[..], &shared_pk[..]],
            )?;
            Ok(())
        })
        .unwrap();

    let d2 = make_device(
        r2,
        seed_pubkey(0xE3, 3).to_vec(),
        "Replacement",
        PairingState::Paired,
        vec![shared_ble, r2_wifi.clone()],
        vec!["#fresh".into()],
    );

    store.begin_radio_erase(r1, false).unwrap();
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
    assert_eq!(displaced_d1.endpoints, vec![r1_wifi]);
    assert_eq!(displaced_d1.pairing_state, PairingState::Paired);
    assert_eq!(
        store.fetch_message(seed_uuid(810)).unwrap().map(|m| m.text),
        Some("only".to_owned())
    );
    assert!(store.fetch_link_preview(only_r1_url).unwrap().is_some());

    let loaded_d2 = store
        .fetch_device_by_bluetooth_address(shared_ble_addr)
        .unwrap()
        .unwrap();
    assert_eq!(loaded_d2.radio_id, r2);
    assert_eq!(loaded_d2.pairing_state, PairingState::Paired);
    assert_eq!(loaded_d2.known_regions, vec!["#fresh"]);
    assert_eq!(loaded_d2.endpoints.len(), 2);

    let stripped = store
        .remove_bluetooth_method(shared_ble_addr)
        .unwrap()
        .expect("remove_bluetooth_method should target active replacement radio");
    assert_eq!(stripped.radio_id, r2);
    assert_eq!(stripped.endpoints, vec![r2_wifi]);

    assert!(store.delete_device(displaced_d1.radio_id).unwrap().deleted);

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
                "SELECT COUNT(*) FROM local_node_status_snapshots WHERE node_public_key = ?1;",
                [&only_r1_pk[..]],
                |r| r.get(0),
            )?;
            let shared_snap: i64 = conn.query_row(
                "SELECT COUNT(*) FROM local_node_status_snapshots WHERE node_public_key = ?1;",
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

    let ble_addr = BluetoothAddress::CoreBluetoothUuid(seed_uuid(900));
    let pk_a = seed_pubkey(0xA1, 1);
    let ble_method = RadioEndpoint::Bluetooth {
        display_name: Some("RadioA-BLE".to_owned()),
        address: ble_addr,
    };
    let out_ble = store
        .connect_radio(
            Some(ble_method.clone()),
            &mk_info(pk_a, "RadioA"),
            &caps,
            1_000_000,
        )
        .unwrap();
    assert_eq!(out_ble.device.bluetooth_address(), Some(ble_addr));
    assert_eq!(out_ble.device.pairing_state, PairingState::Paired);
    assert_eq!(out_ble.previous_radio_id, None);
    assert_eq!(out_ble.previous_public_key, None);
    let rid_a = out_ble.device.radio_id;
    assert_eq!(rid_a, mc1_store::codec::uuid_v5::derive_radio_id(&pk_a));

    let wifi_method_a = RadioEndpoint::Wifi(WifiEndpoint {
        display_name: Some("RadioA-LAN".to_owned()),
        host: "192.168.1.10".to_owned(),
        port: 5000,
    });
    let out_wifi_switch = store
        .connect_radio(
            Some(wifi_method_a.clone()),
            &mk_info(pk_a, "RadioA-WiFi"),
            &caps,
            1_005_000,
        )
        .unwrap();
    assert_eq!(out_wifi_switch.device.radio_id, rid_a);
    assert_eq!(out_wifi_switch.previous_radio_id, Some(rid_a));
    assert_eq!(out_wifi_switch.previous_public_key, Some(pk_a));
    assert!(out_wifi_switch.device.endpoints.contains(&ble_method));
    assert!(out_wifi_switch.device.endpoints.contains(&wifi_method_a));

    let pk_b = seed_pubkey(0xA2, 2);
    let wifi_method_b = RadioEndpoint::Wifi(WifiEndpoint {
        display_name: Some("RadioB-LAN".to_owned()),
        host: "192.168.1.20".to_owned(),
        port: 5000,
    });
    let out_wifi_new = store
        .connect_radio(
            Some(wifi_method_b),
            &mk_info(pk_b, "RadioB"),
            &caps,
            1_010_000,
        )
        .unwrap();
    assert_eq!(out_wifi_new.device.radio_id[6] >> 4, 5);
    assert_eq!(
        out_wifi_new.device.radio_id,
        mc1_store::codec::uuid_v5::derive_radio_id(&pk_b)
    );
    assert_ne!(out_wifi_new.device.radio_id, rid_a);

    let ghost_wifi_rid = seed_uuid(904);
    let pk_c = seed_pubkey(0xA3, 3);
    store
        .save_device(&make_device(
            ghost_wifi_rid,
            pk_c.to_vec(),
            "GhostC",
            PairingState::Ghost,
            vec![],
            vec!["#ghost-c".to_owned()],
        ))
        .unwrap();
    let out_wifi_ghost = store
        .connect_radio(
            Some(RadioEndpoint::Wifi(WifiEndpoint {
                display_name: None,
                host: "192.168.1.30".to_owned(),
                port: 5000,
            })),
            &mk_info(pk_c, "GhostC-Live"),
            &caps,
            1_015_000,
        )
        .unwrap();
    assert_eq!(out_wifi_ghost.device.radio_id, ghost_wifi_rid);
    assert_eq!(out_wifi_ghost.device.pairing_state, PairingState::Paired);
    assert_eq!(out_wifi_ghost.device.known_regions, vec!["#ghost-c"]);

    let cur_ble_addr = BluetoothAddress::CoreBluetoothUuid(seed_uuid(910));
    let cur_rid = seed_uuid(911);
    let pk_cur = seed_pubkey(0xA4, 4);
    let mut cur_dev = make_device(
        cur_rid,
        pk_cur.to_vec(),
        "CurBLE",
        PairingState::Paired,
        vec![RadioEndpoint::Bluetooth {
            display_name: Some("CurBLE".to_owned()),
            address: cur_ble_addr,
        }],
        vec!["#cur".to_owned()],
    );
    cur_dev.ocv_preset = Some("custom".to_owned());
    cur_dev.custom_ocv_array_string = Some("4200,3700,3200".to_owned());
    cur_dev.applied_radio_preset_id = Some("us-narrow".to_owned());
    cur_dev.last_contact_sync = 9_999;
    cur_dev.default_flood_scope_name = Some("#cur".to_owned());
    store.save_device(&cur_dev).unwrap();

    let target_rid = seed_uuid(913);
    let pk_target = seed_pubkey(0xA5, 5);
    let mut target_ghost = make_device(
        target_rid,
        pk_target.to_vec(),
        "BackupGhost",
        PairingState::ImportedUnpaired,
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
            Some(RadioEndpoint::Bluetooth {
                display_name: Some("CurBLE".to_owned()),
                address: cur_ble_addr,
            }),
            &mk_info(pk_target, "AdoptedName"),
            &caps,
            1_020_000,
        )
        .unwrap();
    assert_eq!(adopted.device.bluetooth_address(), Some(cur_ble_addr));
    assert_eq!(adopted.device.radio_id, target_rid);
    assert_eq!(adopted.device.pairing_state, PairingState::Paired);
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
            Some(RadioEndpoint::Bluetooth {
                display_name: Some("CurBLE".to_owned()),
                address: cur_ble_addr,
            }),
            &mk_info(pk_a, "Collision"),
            &caps,
            1_025_000,
        )
        .unwrap();
    assert_eq!(displaced_connect.device.radio_id, rid_a);
    assert_eq!(
        displaced_connect.device.bluetooth_address(),
        Some(cur_ble_addr)
    );
    assert_eq!(displaced_connect.previous_radio_id, Some(target_rid));
    assert_eq!(displaced_connect.previous_public_key, Some(pk_target));
    assert!(displaced_connect.device.endpoints.contains(&wifi_method_a));
    let displaced_target = store
        .fetch_device_by_radio_id(target_rid)
        .unwrap()
        .expect("displaced radio must survive");
    assert_eq!(displaced_target.pairing_state, PairingState::Ghost);
    assert!(displaced_target.endpoints.iter().all(|m| !m.is_bluetooth()));

    store
        .begin_radio_erase(displaced_target.radio_id, false)
        .unwrap();
    assert!(matches!(
        store.connect_radio(None, &mk_info(pk_target, "Blocked"), &caps, 1_030_000),
        Err(StorageError::RadioErasePending)
    ));
}

#[test]
fn connect_radio_displaces_conflicting_bluetooth_address_preserving_both_radios_history() {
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

    let shared_ble_addr = BluetoothAddress::BleMac([0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0xFF]);
    let pk_1 = seed_pubkey(0xC1, 1);
    let pk_2 = seed_pubkey(0xC2, 2);
    let pk_ghost = seed_pubkey(0xC3, 3);
    let ble_ep = RadioEndpoint::Bluetooth {
        display_name: Some("RadioX-BLE".to_owned()),
        address: shared_ble_addr,
    };
    let r1_wifi = RadioEndpoint::Wifi(WifiEndpoint {
        display_name: Some("Radio1-LAN".to_owned()),
        host: "192.168.10.1".to_owned(),
        port: 5000,
    });
    let r2_wifi = RadioEndpoint::Wifi(WifiEndpoint {
        display_name: Some("Radio2-LAN".to_owned()),
        host: "192.168.10.2".to_owned(),
        port: 5000,
    });

    let out_r1 = store
        .connect_radio(
            Some(ble_ep.clone()),
            &mk_info(pk_1, "Radio1"),
            &caps,
            2_000_000,
        )
        .unwrap();
    let rid_1 = out_r1.device.radio_id;
    let _ = store
        .connect_radio(
            Some(r1_wifi.clone()),
            &mk_info(pk_1, "Radio1"),
            &caps,
            2_005_000,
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
            2_006_000,
            0,
            mc1_store::backup::dto::MessageStatus::Received,
        ))
        .unwrap();

    let out_r2_wifi = store
        .connect_radio(
            Some(r2_wifi.clone()),
            &mk_info(pk_2, "Radio2"),
            &caps,
            2_010_000,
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
            2_011_000,
            0,
            mc1_store::backup::dto::MessageStatus::Received,
        ))
        .unwrap();

    let out_r2_ble = store
        .connect_radio(
            Some(ble_ep.clone()),
            &mk_info(pk_2, "Radio2-BLE"),
            &caps,
            2_020_000,
        )
        .unwrap();
    assert_eq!(out_r2_ble.device.radio_id, rid_2);
    assert_eq!(out_r2_ble.device.bluetooth_address(), Some(shared_ble_addr));
    assert_eq!(out_r2_ble.device.pairing_state, PairingState::Paired);
    assert!(out_r2_ble.device.endpoints.contains(&ble_ep));
    assert!(out_r2_ble.device.endpoints.contains(&r2_wifi));

    let displaced_r1 = store
        .fetch_device_by_radio_id(rid_1)
        .unwrap()
        .expect("R1 row must survive paired-target displacement");
    assert_eq!(displaced_r1.pairing_state, PairingState::Paired);
    assert_eq!(displaced_r1.public_key, pk_1.to_vec());
    assert_eq!(displaced_r1.endpoints, vec![r1_wifi]);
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

    let ghost_rid = seed_uuid(938);
    let mg_id = seed_uuid(940);
    store
        .save_device(&make_device(
            ghost_rid,
            pk_ghost.to_vec(),
            "BackupGhost",
            PairingState::ImportedUnpaired,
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
            2_015_000,
            0,
            mc1_store::backup::dto::MessageStatus::Received,
        ))
        .unwrap();

    let out_ghost_ble = store
        .connect_radio(
            Some(ble_ep.clone()),
            &mk_info(pk_ghost, "Ghost-Live"),
            &caps,
            2_030_000,
        )
        .unwrap();
    assert_eq!(out_ghost_ble.device.radio_id, ghost_rid);
    assert_eq!(out_ghost_ble.device.pairing_state, PairingState::Paired);
    assert_eq!(out_ghost_ble.device.endpoints, vec![ble_ep]);
    assert_eq!(out_ghost_ble.device.known_regions, vec!["#ghost"]);

    let displaced_r2 = store
        .fetch_device_by_radio_id(rid_2)
        .unwrap()
        .expect("R2 row with persisted history must be displaced, not cascade-deleted");
    assert_eq!(displaced_r2.pairing_state, PairingState::Paired);
    assert_eq!(displaced_r2.endpoints, vec![r2_wifi]);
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

    let (ble_addr, rid) = (
        BluetoothAddress::CoreBluetoothUuid(seed_uuid(950)),
        seed_uuid(951),
    );
    let pk_1 = seed_pubkey(0xB1, 1);
    let pk_2 = seed_pubkey(0xB2, 2);
    let ble_ep = RadioEndpoint::Bluetooth {
        display_name: Some("Radio1".to_owned()),
        address: ble_addr,
    };
    let mut cur = make_device(
        rid,
        pk_1.to_vec(),
        "Radio1",
        PairingState::Paired,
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
            .import_connection_identity(rid, pk_2, &mk_info(pk_2, "X", 915_000), None, None)
            .unwrap(),
        None
    );

    let wifi_ep = RadioEndpoint::Wifi(WifiEndpoint {
        display_name: Some("LAN".to_owned()),
        host: "10.0.0.5".to_owned(),
        port: 5000,
    });
    let rotated = store
        .import_connection_identity(
            rid,
            pk_1,
            &mk_info(pk_2, "RotatedInPlace", 906_875),
            Some(wifi_ep.clone()),
            Some(2_000_000),
        )
        .unwrap()
        .expect("in-place rotation succeeds")
        .device;
    assert_eq!(rotated.radio_id, rid);
    assert_eq!(rotated.public_key, pk_2);
    assert_eq!(rotated.node_name, "RotatedInPlace");
    assert_eq!(rotated.frequency, 906_875);
    assert_eq!(rotated.pairing_state, PairingState::Paired);
    assert_eq!(rotated.last_connected_ms, 2_000_000);
    assert!(rotated.endpoints.contains(&ble_ep));
    assert!(rotated.endpoints.contains(&wifi_ep));

    let g1_rid = seed_uuid(953);
    let pk_g1 = seed_pubkey(0xB3, 3);
    let g1_wifi = RadioEndpoint::Wifi(WifiEndpoint {
        display_name: Some("GhostWiFi".to_owned()),
        host: "10.0.0.9".to_owned(),
        port: 5000,
    });
    let mut ghost1 = make_device(
        g1_rid,
        pk_g1.to_vec(),
        "Ghost1",
        PairingState::ImportedUnpaired,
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
                "DELETE FROM radio_wifi_endpoints WHERE radio_id = ?1;",
                [&rid[..]],
            )?;
            Ok(())
        })
        .unwrap();

    let adopted1 = store
        .import_connection_identity(
            rid,
            pk_2,
            &mk_info(pk_g1, "AdoptedGhost1", 915_000),
            None,
            Some(2_010_000),
        )
        .unwrap()
        .expect("ghost adoption succeeds")
        .device;
    assert_eq!(adopted1.radio_id, g1_rid);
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
    assert!(adopted1.endpoints.contains(&ble_ep));
    assert!(adopted1.endpoints.contains(&g1_wifi));
    assert!(store.fetch_device_by_radio_id(rid).unwrap().is_none());

    store
        .with_write_tx(|tx| {
            tx.execute(
                "UPDATE radios SET ocv_preset = 'custom', custom_ocv_array_string = '4150,3600', default_flood_scope_name = '#other' WHERE radio_id = ?1;",
                [&g1_rid[..]],
            )?;
            tx.execute(
                "UPDATE local_radio_state SET last_contact_sync_secs = 7777 WHERE radio_id = ?1;",
                [&g1_rid[..]],
            )?;
            Ok(())
        })
        .unwrap();
    let g2_rid = seed_uuid(955);
    let pk_g2 = seed_pubkey(0xB4, 4);
    let mut ghost2 = make_device(
        g2_rid,
        pk_g2.to_vec(),
        "Ghost2",
        PairingState::Ghost,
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
            g1_rid,
            pk_g1,
            &mk_info(pk_g2, "AdoptedGhost2", 915_000),
            None,
            Some(2_020_000),
        )
        .unwrap()
        .expect("second ghost adoption succeeds")
        .device;
    assert_eq!(adopted2.radio_id, g2_rid);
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

#[test]
fn radio_key_aliases_case_a_key_rotation_vs_case_b_ghost_hardware_replacement() {
    use mc1_codecs::zc_vcontact_public_key;
    use mc1_store::codec::uuid_v5::derive_radio_id;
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

    let pk_old = seed_pubkey(0xE1, 1);
    let pk_new = seed_pubkey(0xE2, 2);
    let ep_1 = RadioEndpoint::Wifi(WifiEndpoint {
        display_name: Some("Radio1-WiFi".to_owned()),
        host: "10.0.1.10".to_owned(),
        port: 5000,
    });
    let ep_2 = RadioEndpoint::Wifi(WifiEndpoint {
        display_name: Some("Radio1-AltWiFi".to_owned()),
        host: "10.0.1.11".to_owned(),
        port: 5000,
    });

    let r1 = store
        .connect_radio(
            Some(ep_1.clone()),
            &mk_info(pk_old, "Radio1"),
            &caps,
            1_000_000,
        )
        .unwrap()
        .device;
    assert_eq!(r1.pairing_state, PairingState::Paired);
    let rid_1 = r1.radio_id;
    assert_eq!(rid_1, derive_radio_id(&pk_old));

    let vpk_old = zc_vcontact_public_key(&pk_old).unwrap();
    let (vc_id, _) = store
        .save_contact_from_frame(
            rid_1,
            &make_contact_frame(vpk_old, "Local CLI", ContactType::Chat, 0, 1_000),
        )
        .unwrap();
    let (c1_id, _) = store
        .save_contact_from_frame(
            rid_1,
            &make_contact_frame(seed_pubkey(0xE9, 9), "Peer1", ContactType::Chat, 0, 1_001),
        )
        .unwrap();
    let m1_id = seed_uuid(970);
    store
        .save_message(&make_msg(
            m1_id,
            rid_1,
            Some(c1_id),
            None,
            "radio1-partition",
            1_002,
            1_002_000,
            0,
            mc1_store::backup::dto::MessageStatus::Received,
        ))
        .unwrap();

    let rotated = store
        .import_connection_identity(
            rid_1,
            pk_old,
            &mk_info(pk_new, "Radio1-Rotated"),
            None,
            Some(1_010_000),
        )
        .unwrap()
        .expect("Case A in-place rotation succeeds")
        .device;
    assert_eq!(rotated.radio_id, rid_1);
    assert_eq!(rotated.public_key, pk_new);

    let alias_count_a: i64 = store
        .with_read(|c| {
            Ok(c.query_row(
                "SELECT COUNT(*) FROM radio_key_aliases WHERE radio_id = ?1 AND public_key IN (?2, ?3) AND recorded_at_ms = 1010000;",
                params![&rid_1[..], &pk_old[..], &pk_new[..]],
                |r| r.get(0),
            )?)
        })
        .unwrap();
    assert_eq!(alias_count_a, 2);
    assert_eq!(
        store
            .fetch_device_by_public_key(&pk_old)
            .unwrap()
            .map(|d| d.radio_id),
        Some(rid_1)
    );
    assert_eq!(
        store
            .fetch_device_by_public_key(&pk_new)
            .unwrap()
            .map(|d| d.radio_id),
        Some(rid_1)
    );

    let vpk_new = zc_vcontact_public_key(&pk_new).unwrap();
    let migrated_vc = store
        .fetch_contact_without_avatar_by_id(vc_id)
        .unwrap()
        .unwrap();
    assert_eq!(migrated_vc.public_key, vpk_new);
    assert!(migrated_vc.is_virtual_local_cli);

    let reconn_new = store
        .connect_radio(
            Some(ep_1.clone()),
            &mk_info(pk_new, "Radio1-NewKey"),
            &caps,
            1_015_000,
        )
        .unwrap();
    assert_eq!(reconn_new.device.radio_id, rid_1);
    assert_eq!(reconn_new.previous_radio_id, Some(rid_1));

    let reconn_old = store
        .connect_radio(
            Some(ep_2.clone()),
            &mk_info(pk_old, "Radio1-OldKeyAlias"),
            &caps,
            1_020_000,
        )
        .unwrap();
    assert_eq!(reconn_old.device.radio_id, rid_1);
    assert_eq!(reconn_old.previous_radio_id, Some(rid_1));
    assert_eq!(reconn_old.previous_public_key, Some(pk_new));
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_id(c1_id)
            .unwrap()
            .map(|c| c.name),
        Some("Peer1".to_owned())
    );
    assert_eq!(
        store.fetch_message(m1_id).unwrap().map(|m| m.text),
        Some("radio1-partition".to_owned())
    );

    let pk_existing = seed_pubkey(0xE5, 5);
    let rid_existing = derive_radio_id(&pk_existing);
    store
        .save_device(&make_device(
            rid_existing,
            pk_existing.to_vec(),
            "ExistingGhost",
            PairingState::ImportedUnpaired,
            vec![],
            vec!["#existing".to_owned()],
        ))
        .unwrap();
    let (c_ex_id, _) = store
        .save_contact_from_frame(
            rid_existing,
            &make_contact_frame(
                seed_pubkey(0xE6, 6),
                "ExistingPeer",
                ContactType::Chat,
                0,
                2_000,
            ),
        )
        .unwrap();
    let m_ex_id = seed_uuid(971);
    store
        .save_message(&make_msg(
            m_ex_id,
            rid_existing,
            Some(c_ex_id),
            None,
            "existing-history",
            2_001,
            2_001_000,
            0,
            mc1_store::backup::dto::MessageStatus::Received,
        ))
        .unwrap();

    let pk_factory = seed_pubkey(0xE7, 7);
    let ble_factory = RadioEndpoint::Bluetooth {
        address: BluetoothAddress::CoreBluetoothUuid(seed_uuid(972)),
        display_name: Some("FactoryBLE".to_owned()),
    };
    let factory_shell = store
        .connect_radio(
            Some(ble_factory.clone()),
            &mk_info(pk_factory, "FactoryShell"),
            &caps,
            2_010_000,
        )
        .unwrap()
        .device;
    let rid_factory = factory_shell.radio_id;
    assert_eq!(rid_factory, derive_radio_id(&pk_factory));
    assert_ne!(rid_factory, rid_existing);

    let adopted = store
        .import_connection_identity(
            rid_factory,
            pk_factory,
            &mk_info(pk_existing, "ReplacementHardware"),
            None,
            Some(2_020_000),
        )
        .unwrap()
        .expect("Case B ghost adoption succeeds")
        .device;
    assert_eq!(adopted.radio_id, rid_existing);
    assert_eq!(adopted.public_key, pk_existing);
    assert_eq!(adopted.pairing_state, PairingState::Paired);
    assert!(adopted.endpoints.contains(&ble_factory));
    assert!(
        store
            .fetch_device_by_radio_id(rid_factory)
            .unwrap()
            .is_none()
    );

    let factory_alias_count: i64 = store
        .with_read(|c| {
            Ok(c.query_row(
                "SELECT COUNT(*) FROM radio_key_aliases WHERE public_key = ?1;",
                [&pk_factory[..]],
                |r| r.get(0),
            )?)
        })
        .unwrap();
    assert_eq!(factory_alias_count, 0);
    assert!(
        store
            .fetch_device_by_public_key(&pk_factory)
            .unwrap()
            .is_none()
    );

    let ep_other_factory = RadioEndpoint::Wifi(WifiEndpoint {
        display_name: Some("OtherFactory-WiFi".to_owned()),
        host: "10.0.1.99".to_owned(),
        port: 5000,
    });
    let second_factory = store
        .connect_radio(
            Some(ep_other_factory.clone()),
            &mk_info(pk_factory, "SecondFactory"),
            &caps,
            2_030_000,
        )
        .unwrap()
        .device;
    assert_eq!(second_factory.radio_id, derive_radio_id(&pk_factory));
    assert_ne!(second_factory.radio_id, rid_existing);
    assert_eq!(second_factory.endpoints, vec![ep_other_factory]);
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_id(c_ex_id)
            .unwrap()
            .map(|c| c.name),
        Some("ExistingPeer".to_owned())
    );
    assert_eq!(
        store.fetch_message(m_ex_id).unwrap().map(|m| m.text),
        Some("existing-history".to_owned())
    );
}

#[test]
fn connect_radio_wifi_mid_import_drop_recovery_and_non_matching_rejections() {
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

    let pk_old = seed_pubkey(0xF1, 1);
    let pk_new = seed_pubkey(0xF2, 2);
    let pk_wrong = seed_pubkey(0xF3, 3);
    let wifi_ep = RadioEndpoint::Wifi(WifiEndpoint {
        display_name: Some("LanRadio".to_owned()),
        host: "192.168.50.10".to_owned(),
        port: 5000,
    });
    let wrong_host_ep = RadioEndpoint::Wifi(WifiEndpoint {
        display_name: Some("OtherLan".to_owned()),
        host: "192.168.50.99".to_owned(),
        port: 5000,
    });
    let wrong_port_ep = RadioEndpoint::Wifi(WifiEndpoint {
        display_name: Some("WrongPort".to_owned()),
        host: "192.168.50.10".to_owned(),
        port: 5001,
    });

    let initial = store
        .connect_radio(
            Some(wifi_ep.clone()),
            &mk_info(pk_old, "LanRadio"),
            &caps,
            1_000_000,
        )
        .unwrap()
        .device;
    let rid = initial.radio_id;
    store.set_pending_identity_import(rid, pk_new).unwrap();
    assert_eq!(
        store.pending_identity_import().unwrap(),
        Some((rid, pk_new))
    );

    let wrong_pk_out = store
        .connect_radio(
            Some(wifi_ep.clone()),
            &mk_info(pk_wrong, "WrongKey"),
            &caps,
            1_005_000,
        )
        .unwrap();
    assert_ne!(wrong_pk_out.device.radio_id, rid);
    assert_eq!(
        store
            .fetch_device_by_radio_id(rid)
            .unwrap()
            .unwrap()
            .public_key,
        pk_old
    );
    assert_eq!(
        store.pending_identity_import().unwrap(),
        Some((rid, pk_new))
    );

    let wrong_host_out = store
        .connect_radio(
            Some(wrong_host_ep),
            &mk_info(pk_new, "WrongHost"),
            &caps,
            1_010_000,
        )
        .unwrap();
    assert_ne!(wrong_host_out.device.radio_id, rid);
    assert!(
        store
            .delete_device(wrong_host_out.device.radio_id)
            .unwrap()
            .deleted
    );

    let wrong_port_out = store
        .connect_radio(
            Some(wrong_port_ep),
            &mk_info(pk_new, "WrongPort"),
            &caps,
            1_012_000,
        )
        .unwrap();
    assert_ne!(wrong_port_out.device.radio_id, rid);
    assert!(
        store
            .delete_device(wrong_port_out.device.radio_id)
            .unwrap()
            .deleted
    );

    let recovered = store
        .connect_radio(
            Some(wifi_ep.clone()),
            &mk_info(pk_new, "LanRadio-NewKey"),
            &caps,
            1_020_000,
        )
        .unwrap();
    assert_eq!(recovered.device.radio_id, rid);
    assert_eq!(recovered.device.public_key, pk_new);
    assert_eq!(recovered.previous_radio_id, Some(rid));
    assert_eq!(recovered.previous_public_key, Some(pk_old));
    assert_eq!(recovered.device.pairing_state, PairingState::Paired);
    assert_eq!(store.pending_identity_import().unwrap(), None);

    store.set_pending_identity_import(rid, pk_old).unwrap();
    assert_eq!(
        store.pending_identity_import().unwrap(),
        Some((rid, pk_old))
    );
    let rejected_reconn = store
        .connect_radio(
            Some(wifi_ep),
            &mk_info(pk_new, "StillOldKey"),
            &caps,
            1_030_000,
        )
        .unwrap();
    assert_eq!(rejected_reconn.device.radio_id, rid);
    assert_eq!(store.pending_identity_import().unwrap(), None);

    store.set_pending_identity_import(rid, pk_old).unwrap();
    assert!(store.delete_device(rid).unwrap().deleted);
    assert_eq!(store.pending_identity_import().unwrap(), None);
}

#[test]
fn scoped_orphan_secrets_are_independent_across_delete_erase_and_ghost_adoption() {
    use mc1_store::db::SqliteStore;
    use mc1_store::store::rooms::{
        REMOTE_NODE_ROLE_ROOM_SERVER, RemoteAdminTargetPresentation, RoomMembershipPresentation,
    };
    use mc1_store::{OrphanedSecret, SecretScope};

    let seed_scenario = |store: &SqliteStore, r1: [u8; 16], r2: [u8; 16], base_tag: u8| {
        let pk_r1_room_only_orphan = seed_pubkey(base_tag, 1).to_vec();
        let pk_r1_admin_only_orphan = seed_pubkey(base_tag, 2).to_vec();
        let pk_r1_both_orphan = seed_pubkey(base_tag, 3).to_vec();

        store
            .reuse_or_create_room_membership(&RoomMembershipPresentation {
                radio_id: r1,
                public_key: pk_r1_room_only_orphan.clone(),
                name: "RoomSharedWithAdminOnR2".into(),
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        store
            .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
                radio_id: r1,
                public_key: pk_r1_room_only_orphan.clone(),
                name: "RoomSharedWithAdminOnR2".into(),
                role: REMOTE_NODE_ROLE_ROOM_SERVER,
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        store
            .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
                radio_id: r2,
                public_key: pk_r1_room_only_orphan.clone(),
                name: "RoomSharedWithAdminOnR2".into(),
                role: REMOTE_NODE_ROLE_ROOM_SERVER,
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();

        store
            .reuse_or_create_room_membership(&RoomMembershipPresentation {
                radio_id: r1,
                public_key: pk_r1_admin_only_orphan.clone(),
                name: "AdminSharedWithRoomOnR2".into(),
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        store
            .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
                radio_id: r1,
                public_key: pk_r1_admin_only_orphan.clone(),
                name: "AdminSharedWithRoomOnR2".into(),
                role: REMOTE_NODE_ROLE_ROOM_SERVER,
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        store
            .reuse_or_create_room_membership(&RoomMembershipPresentation {
                radio_id: r2,
                public_key: pk_r1_admin_only_orphan.clone(),
                name: "AdminSharedWithRoomOnR2".into(),
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();

        store
            .reuse_or_create_room_membership(&RoomMembershipPresentation {
                radio_id: r1,
                public_key: pk_r1_both_orphan.clone(),
                name: "OnlyOnR1".into(),
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        store
            .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
                radio_id: r1,
                public_key: pk_r1_both_orphan.clone(),
                name: "OnlyOnR1".into(),
                role: REMOTE_NODE_ROLE_ROOM_SERVER,
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();

        assert!(
            store
                .fetch_remote_admin_target_by_public_key(r2, &pk_r1_room_only_orphan)
                .unwrap()
                .is_some()
        );
        assert!(
            store
                .fetch_room_membership_by_public_key(r2, &pk_r1_admin_only_orphan)
                .unwrap()
                .is_some()
        );

        let mut expected = vec![
            OrphanedSecret {
                scope: SecretScope::RoomMember,
                public_key: pk_r1_room_only_orphan,
            },
            OrphanedSecret {
                scope: SecretScope::RoomMember,
                public_key: pk_r1_both_orphan.clone(),
            },
            OrphanedSecret {
                scope: SecretScope::RemoteAdmin,
                public_key: pk_r1_admin_only_orphan,
            },
            OrphanedSecret {
                scope: SecretScope::RemoteAdmin,
                public_key: pk_r1_both_orphan,
            },
        ];
        expected.sort();
        expected
    };

    {
        let (_dir, store) = open_temp_store();
        let (r1, r2) = (seed_uuid(98_001), seed_uuid(98_002));
        store
            .save_device(&make_device(
                r1,
                seed_pubkey(0xA1, 0).to_vec(),
                "R1",
                PairingState::Paired,
                vec![],
                vec![],
            ))
            .unwrap();
        store
            .save_device(&make_device(
                r2,
                seed_pubkey(0xA2, 0).to_vec(),
                "R2",
                PairingState::Paired,
                vec![],
                vec![],
            ))
            .unwrap();
        let expected = seed_scenario(&store, r1, r2, 0x10);
        let outcome = store.delete_device(r1).unwrap();
        assert!(outcome.deleted);
        let mut actual = outcome.orphaned_secrets;
        actual.sort();
        assert_eq!(actual, expected);
    }

    {
        let (_dir, store) = open_temp_store();
        let (r1, r2) = (seed_uuid(98_011), seed_uuid(98_012));
        store
            .save_device(&make_device(
                r1,
                seed_pubkey(0xB1, 0).to_vec(),
                "R1",
                PairingState::Paired,
                vec![],
                vec![],
            ))
            .unwrap();
        store
            .save_device(&make_device(
                r2,
                seed_pubkey(0xB2, 0).to_vec(),
                "R2",
                PairingState::Paired,
                vec![],
                vec![],
            ))
            .unwrap();
        let expected = seed_scenario(&store, r1, r2, 0x20);
        store.begin_radio_erase(r1, false).unwrap();
        let mut actual = store.complete_radio_erase(r1).unwrap();
        actual.sort();
        assert_eq!(actual, expected);
    }

    {
        let (_dir, store) = open_temp_store();
        let (r1, r2, ghost_rid) = (seed_uuid(98_021), seed_uuid(98_022), seed_uuid(98_023));
        let r1_pk = seed_pubkey(0xC1, 0);
        let ghost_pk = seed_pubkey(0xC3, 0);
        let ble = RadioEndpoint::Bluetooth {
            address: BluetoothAddress::CoreBluetoothUuid(seed_uuid(98_024)),
            display_name: Some("BLE".into()),
        };
        store
            .save_device(&make_device(
                r1,
                r1_pk.to_vec(),
                "R1",
                PairingState::Paired,
                vec![ble],
                vec![],
            ))
            .unwrap();
        store
            .save_device(&make_device(
                r2,
                seed_pubkey(0xC2, 0).to_vec(),
                "R2",
                PairingState::Paired,
                vec![],
                vec![],
            ))
            .unwrap();
        store
            .save_device(&make_device(
                ghost_rid,
                ghost_pk.to_vec(),
                "Ghost",
                PairingState::Ghost,
                vec![],
                vec![],
            ))
            .unwrap();
        let expected = seed_scenario(&store, r1, r2, 0x30);
        let info = meshcore::SelfInfo {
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
            name: "Ghost".into(),
        };
        let adopted = store
            .import_connection_identity(r1, r1_pk, &info, None, None)
            .unwrap()
            .expect("ghost adoption succeeds");
        assert_eq!(adopted.device.radio_id, ghost_rid);
        let mut actual = adopted.orphaned_secrets;
        actual.sort();
        assert_eq!(actual, expected);
    }
}

#[test]
fn remove_device_known_region_resets_matching_named_channels_only() {
    use mc1_codecs::ChannelSlotIndex;
    use mc1_store::channel_slots::{ChannelBatchSyncPlan, ChannelSlotUpsert, FloodScope};
    use std::collections::BTreeSet;

    let (_dir, store) = open_temp_store();
    let r1 = seed_uuid(9810);
    let r2 = seed_uuid(9811);
    store
        .save_device(&make_device(
            r1,
            seed_pubkey(0xD1, 0).to_vec(),
            "R1",
            PairingState::Paired,
            vec![],
            vec!["#cascadia".to_owned(), "#north".to_owned()],
        ))
        .unwrap();
    store
        .save_device(&make_device(
            r2,
            seed_pubkey(0xD2, 0).to_vec(),
            "R2",
            PairingState::Paired,
            vec![],
            vec!["#cascadia".to_owned()],
        ))
        .unwrap();

    let upsert = |slot: u8, name: &str, secret_byte: u8| ChannelSlotUpsert::InsertNew {
        slot: ChannelSlotIndex(slot),
        name: name.to_owned(),
        secret: meshcore::Secret::new([secret_byte; 16]),
    };
    let r1_chs = store
        .apply_channel_batch_sync_plan(
            r1,
            &ChannelBatchSyncPlan {
                upserts: vec![
                    upsert(0, "Matching", 0x11),
                    upsert(1, "OtherRegion", 0x22),
                    upsert(2, "UnscopedCh", 0x33),
                ],
                deletions: vec![],
                message_wipes: vec![],
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap();
    let r2_chs = store
        .apply_channel_batch_sync_plan(
            r2,
            &ChannelBatchSyncPlan {
                upserts: vec![upsert(0, "PeerMatching", 0x44)],
                deletions: vec![],
                message_wipes: vec![],
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap();

    let ch_match = r1_chs[0].id.0;
    let ch_other = r1_chs[1].id.0;
    let ch_unscoped = r1_chs[2].id.0;
    let ch_r2 = r2_chs[0].id.0;

    store
        .set_channel_flood_scope(ch_match, FloodScope::named("#cascadia"))
        .unwrap();
    store
        .set_channel_flood_scope(ch_other, FloodScope::named("#north"))
        .unwrap();
    store
        .set_channel_flood_scope(ch_unscoped, FloodScope::Unscoped)
        .unwrap();
    store
        .set_channel_flood_scope(ch_r2, FloodScope::named("#cascadia"))
        .unwrap();

    assert_eq!(
        store
            .fetch_channel_by_id(ch_match)
            .unwrap()
            .unwrap()
            .flood_scope,
        FloodScope::Named("#cascadia".to_owned())
    );

    store.remove_device_known_region(r1, "#cascadia").unwrap();

    assert_eq!(
        store
            .fetch_device_by_radio_id(r1)
            .unwrap()
            .unwrap()
            .known_regions,
        vec!["#north".to_owned()]
    );
    assert_eq!(
        store
            .fetch_device_by_radio_id(r2)
            .unwrap()
            .unwrap()
            .known_regions,
        vec!["#cascadia".to_owned()]
    );
    assert_eq!(
        store
            .fetch_channel_by_id(ch_match)
            .unwrap()
            .unwrap()
            .flood_scope,
        FloodScope::Inherit
    );
    assert_eq!(
        store
            .fetch_channel_by_id(ch_other)
            .unwrap()
            .unwrap()
            .flood_scope,
        FloodScope::Named("#north".to_owned())
    );
    assert_eq!(
        store
            .fetch_channel_by_id(ch_unscoped)
            .unwrap()
            .unwrap()
            .flood_scope,
        FloodScope::Unscoped
    );
    assert_eq!(
        store
            .fetch_channel_by_id(ch_r2)
            .unwrap()
            .unwrap()
            .flood_scope,
        FloodScope::Named("#cascadia".to_owned())
    );
}
