#![forbid(unsafe_code)]

mod common;

use crate::common::persistence_seeds::{
    make_contact_frame, make_device, make_msg, open_temp_store, seed_pubkey, seed_uuid,
};
use mc1_codecs::{ChannelId, ChannelSlotIndex};
use mc1_store::StorageError;
use mc1_store::backup::dto::RoomMessageDto;
use mc1_store::channel_slots::{ChannelSlotUpsert, PersistedChannelSlot, diff_channel_slots};
use mc1_store::store::{
    ChannelTextRulesDecision, ChannelTextRulesInput, TextRule, TextRuleLookIn, TextRuleMatchKind,
    TextRulesKind, TextRulesPreference, TextRulesSelection,
};
use meshcore::{ChannelInfo, ChannelSecret, ContactType};
use rusqlite::params;
use std::collections::{BTreeMap, BTreeSet};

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
fn pending_radio_erase_filters_channels_traces_and_room_author_lookup() {
    let (_dir, store) = open_temp_store();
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
        seed_pubkey(0x22, 2).to_vec(),
        "Erasing",
        false,
        vec![],
        vec![],
    );
    store.save_device(&live_dev).unwrap();
    store.save_device(&erase_dev).unwrap();

    let live_ch_id = save_channel(
        &store,
        live_rid,
        &ChannelInfo {
            index: 0,
            name: "LiveCh".to_owned(),
            secret: meshcore::Secret::new([0x11; 16]),
        },
    );
    let erase_ch_id = save_channel(
        &store,
        erase_rid,
        &ChannelInfo {
            index: 1,
            name: "EraseCh".to_owned(),
            secret: meshcore::Secret::new([0x22; 16]),
        },
    );

    let live_tp_id = seed_uuid(110);
    let erase_tp_id = seed_uuid(111);
    store
        .create_saved_trace_path_with_id(live_tp_id, live_rid, "LivePath", &[1, 2], 1, 100.0, None)
        .unwrap();
    store
        .create_saved_trace_path_with_id(
            erase_tp_id,
            erase_rid,
            "ErasePath",
            &[3, 4],
            1,
            101.0,
            None,
        )
        .unwrap();

    let erasing_author_pk = seed_pubkey(0x33, 0);
    store
        .save_contact_from_frame(
            erase_rid,
            &make_contact_frame(erasing_author_pk, "ErasingName", ContactType::Chat, 0, 10),
        )
        .unwrap();
    let ws_author_pk = seed_pubkey(0x44, 0);
    let (ws_cid, _) = store
        .save_contact_from_frame(
            live_rid,
            &make_contact_frame(ws_author_pk, "RealFallback", ContactType::Chat, 0, 10),
        )
        .unwrap();
    store
        .with_write_tx(|tx| {
            tx.execute(
                "UPDATE contacts SET nickname = '   ' WHERE id = ?1;",
                [&ws_cid[..]],
            )?;
            tx.execute(
                "INSERT INTO remote_node_sessions (
                    id, radio_id, public_key, name,
                    role_raw_value, latitude, longitude, permission_level_raw_value,
                    last_connected_date, unread_count, notification_level, is_pinned,
                    neighbor_count, last_sync_timestamp
                 ) VALUES (?1, ?2, ?3, 'RoomA', 3, 0.0, 0.0, 1, 10.0, 0, 2, 0, 0, 0);",
                params![
                    &seed_uuid(120)[..],
                    &live_rid[..],
                    &seed_pubkey(0x55, 0)[..]
                ],
            )?;
            Ok(())
        })
        .unwrap();

    store.begin_radio_erase(&erase_dev, false).unwrap();

    assert!(store.fetch_channels(erase_rid).unwrap().is_empty());
    assert!(
        store
            .fetch_channels_with_local_meta(erase_rid)
            .unwrap()
            .is_empty()
    );
    assert!(matches!(
        store.save_device(&erase_dev),
        Err(StorageError::RadioErasePending)
    ));
    let mut erase_dev_rekeyed_id = erase_dev.clone();
    erase_dev_rekeyed_id.id = seed_uuid(199);
    assert!(matches!(
        store.save_device(&erase_dev_rekeyed_id),
        Err(StorageError::RadioErasePending)
    ));
    assert!(matches!(
        store.save_contact_from_frame(
            erase_rid,
            &make_contact_frame(
                seed_pubkey(0x98, 0),
                "BlockedSingleContact",
                ContactType::Chat,
                0,
                100,
            ),
        ),
        Err(StorageError::RadioErasePending)
    ));
    assert!(
        store
            .apply_channel_batch_sync_plan(
                erase_rid,
                &mc1_store::channel_slots::ChannelBatchSyncPlan {
                    upserts: vec![ChannelSlotUpsert::InsertNew {
                        slot: ChannelSlotIndex(2),
                        name: "Blocked".to_owned(),
                        secret: meshcore::Secret::new([0x99; 16]),
                    }],
                    deletions: Vec::new(),
                    message_wipes: Vec::new(),
                    occupant_changed_slots: BTreeSet::new(),
                },
            )
            .unwrap()
            .is_empty()
    );
    assert_eq!(
        store
            .batch_save_contacts_from_frames(
                erase_rid,
                &[make_contact_frame(
                    seed_pubkey(0x99, 0),
                    "BlockedContact",
                    ContactType::Chat,
                    0,
                    100,
                )],
                100.0,
            )
            .unwrap(),
        0
    );
    assert!(
        store
            .fetch_channel_by_index(erase_rid, 2)
            .unwrap()
            .is_none()
    );
    assert!(
        store
            .fetch_contact_without_avatar_by_public_key(erase_rid, &seed_pubkey(0x99, 0))
            .unwrap()
            .is_none()
    );
    assert!(store.fetch_channel_by_id(live_ch_id).unwrap().is_some());
    assert!(
        store
            .fetch_channel_with_local_meta_by_id(live_ch_id)
            .unwrap()
            .is_some()
    );
    assert!(store.fetch_channel_by_id(erase_ch_id).unwrap().is_none());
    assert!(
        store
            .fetch_channel_with_local_meta_by_id(erase_ch_id)
            .unwrap()
            .is_none()
    );
    assert!(store.fetch_saved_trace_path(live_tp_id).unwrap().is_some());
    assert!(store.fetch_saved_trace_path(erase_tp_id).unwrap().is_none());

    let saved_erasing_author = store
        .insert_received_room_post(
            &RoomMessageDto {
                ack_code: None,
                author_key_prefix: erasing_author_pk[..4].to_vec(),
                author_name: None,
                created_at: 200.0,
                deduplication_key: "rm-erasing-author".to_owned(),
                failure_seen: false,
                id: seed_uuid(121),
                is_from_self: false,
                max_retry_attempts: 0,
                retry_attempt: 0,
                round_trip_time: None,
                session_id: seed_uuid(120),
                status_raw_value: 1,
                text: "hello".to_owned(),
                timestamp: 200,
            },
            live_rid,
            true,
        )
        .unwrap();
    assert_eq!(
        saved_erasing_author.and_then(|m| m.author_name),
        None,
        "room post must not adopt contact name from pending_radio_erases radio"
    );

    let saved_ws_author = store
        .insert_received_room_post(
            &RoomMessageDto {
                ack_code: None,
                author_key_prefix: ws_author_pk[..4].to_vec(),
                author_name: None,
                created_at: 201.0,
                deduplication_key: "rm-ws-author".to_owned(),
                failure_seen: false,
                id: seed_uuid(122),
                is_from_self: false,
                max_retry_attempts: 0,
                retry_attempt: 0,
                round_trip_time: None,
                session_id: seed_uuid(120),
                status_raw_value: 1,
                text: "hello2".to_owned(),
                timestamp: 201,
            },
            live_rid,
            true,
        )
        .unwrap();
    assert_eq!(
        saved_ws_author.and_then(|m| m.author_name).as_deref(),
        Some("RealFallback")
    );

    store.cancel_radio_erase(erase_rid).unwrap();
    assert!(store.fetch_channel_by_id(erase_ch_id).unwrap().is_some());
    assert!(
        store
            .fetch_channel_with_local_meta_by_id(erase_ch_id)
            .unwrap()
            .is_some()
    );
    assert!(store.fetch_saved_trace_path(erase_tp_id).unwrap().is_some());
}

#[test]
fn pending_radio_erase_excludes_radio_from_export_and_point_reads() {
    use mc1_store::backup::{
        commit::commit_staged_backup,
        export::{ExportMetadata, export_backup},
        stage::{BackupLimits, stage_backup_reader_with_limits},
    };
    use mc1_store::db::{SqliteStore, StoragePaths};
    use mc1_store::store::rooms::{REMOTE_NODE_ROLE_ROOM_SERVER, RoomSessionPresentation};
    use std::io::Cursor;
    use std::sync::atomic::AtomicBool;
    use tempfile::TempDir;

    let (_dir, store) = open_temp_store();
    let (live_dev_id, live_rid) = (seed_uuid(150), seed_uuid(151));
    let (erase_dev_id, erase_rid) = (seed_uuid(152), seed_uuid(153));
    let live_pk = seed_pubkey(0x61, 1);
    let erase_pk = seed_pubkey(0x62, 2);
    let live_dev = make_device(
        live_dev_id,
        live_rid,
        live_pk.to_vec(),
        "LiveRadio",
        true,
        vec![],
        vec!["#live".into()],
    );
    let erase_dev = make_device(
        erase_dev_id,
        erase_rid,
        erase_pk.to_vec(),
        "ErasingRadio",
        false,
        vec![],
        vec!["#erase".into()],
    );
    store.save_device(&live_dev).unwrap();
    store.save_device(&erase_dev).unwrap();

    let live_ch_id = save_channel(
        &store,
        live_rid,
        &ChannelInfo {
            index: 1,
            name: "#live-ch".into(),
            secret: meshcore::Secret::new([0x31; 16]),
        },
    );
    let erase_ch_id = save_channel(
        &store,
        erase_rid,
        &ChannelInfo {
            index: 1,
            name: "#erase-ch".into(),
            secret: meshcore::Secret::new([0x32; 16]),
        },
    );
    let (live_cid, _) = store
        .save_contact_from_frame(
            live_rid,
            &make_contact_frame(seed_pubkey(0x63, 0), "LivePeer", ContactType::Chat, 0, 100),
        )
        .unwrap();
    let erase_peer_pk = seed_pubkey(0x64, 0);
    let (erase_cid, _) = store
        .save_contact_from_frame(
            erase_rid,
            &make_contact_frame(erase_peer_pk, "ErasePeer", ContactType::Chat, 0, 100),
        )
        .unwrap();
    let live_mid = seed_uuid(160);
    let erase_mid = seed_uuid(161);
    store
        .save_message(&make_msg(
            live_mid,
            live_rid,
            Some(live_cid),
            None,
            "live-msg",
            1_700_000_100,
            1_700_000_100.0,
            0,
            2,
        ))
        .unwrap();
    store
        .save_message(&make_msg(
            erase_mid,
            erase_rid,
            Some(erase_cid),
            None,
            "erase-msg",
            1_700_000_101,
            1_700_000_101.0,
            0,
            2,
        ))
        .unwrap();
    let live_room_pk = seed_pubkey(0x65, 0);
    let erase_room_pk = seed_pubkey(0x66, 0);
    let live_sess = store
        .reuse_or_create_remote_node_session(&RoomSessionPresentation {
            radio_id: live_rid,
            public_key: live_room_pk.to_vec(),
            name: "LiveRoom".into(),
            role: REMOTE_NODE_ROLE_ROOM_SERVER,
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    let erase_sess = store
        .reuse_or_create_remote_node_session(&RoomSessionPresentation {
            radio_id: erase_rid,
            public_key: erase_room_pk.to_vec(),
            name: "EraseRoom".into(),
            role: REMOTE_NODE_ROLE_ROOM_SERVER,
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    let live_rm_id = seed_uuid(162);
    let erase_rm_id = seed_uuid(163);
    for (id, sid, text, ts) in [
        (live_rm_id, live_sess.id, "live-room-post", 1_700_000_200u32),
        (
            erase_rm_id,
            erase_sess.id,
            "erase-room-post",
            1_700_000_201u32,
        ),
    ] {
        assert!(
            store
                .insert_outgoing_room_message(&RoomMessageDto {
                    id,
                    session_id: sid,
                    author_key_prefix: vec![1, 2, 3, 4],
                    author_name: Some("Author".into()),
                    text: text.into(),
                    timestamp: ts,
                    created_at: f64::from(ts),
                    is_from_self: true,
                    deduplication_key: format!("dk-{ts}"),
                    status_raw_value: 2,
                    ack_code: None,
                    round_trip_time: None,
                    retry_attempt: 0,
                    max_retry_attempts: 4,
                    failure_seen: false,
                })
                .unwrap()
        );
    }
    store
        .create_saved_trace_path_with_id(
            seed_uuid(164),
            live_rid,
            "LiveTrace",
            &[1, 2],
            1,
            200.0,
            None,
        )
        .unwrap();
    let erase_tp_id = seed_uuid(165);
    store
        .create_saved_trace_path_with_id(
            erase_tp_id,
            erase_rid,
            "EraseTrace",
            &[3, 4],
            1,
            201.0,
            None,
        )
        .unwrap();
    store
        .upsert_discovered_node(
            live_rid,
            &make_contact_frame(seed_pubkey(0x67, 0), "LiveDisc", ContactType::Chat, 0, 100),
            100.0,
        )
        .unwrap();
    store
        .upsert_discovered_node(
            erase_rid,
            &make_contact_frame(seed_pubkey(0x68, 0), "EraseDisc", ContactType::Chat, 0, 100),
            100.0,
        )
        .unwrap();
    store
        .record_self_telemetry_snapshot(erase_dev_id, erase_rid, &erase_pk, None, None, 300.0)
        .unwrap();

    assert_eq!(
        store
            .fetch_channel_by_index(erase_rid, 1)
            .unwrap()
            .map(|c| (c.id, c.name)),
        Some((erase_ch_id, "#erase-ch".to_owned()))
    );
    assert_eq!(store.fetch_saved_trace_paths(erase_rid).unwrap().len(), 1);
    assert_eq!(
        store
            .fetch_contacts_without_avatars(erase_rid)
            .unwrap()
            .len(),
        1
    );
    assert_eq!(
        store.fetch_remote_node_sessions(erase_rid).unwrap().len(),
        1
    );
    assert_eq!(
        store
            .fetch_room_max_wire_timestamp(erase_rid, &erase_room_pk)
            .unwrap(),
        Some(1_700_000_201)
    );
    assert_eq!(store.fetch_discovered_nodes(erase_rid).unwrap().len(), 1);

    let cancel = AtomicBool::new(false);
    let meta = ExportMetadata {
        export_date: 1_700_000_500.0,
        app_version: "1.9.0".into(),
        app_build: "1".into(),
        user_defaults: None,
    };
    let mut before_buf = Vec::new();
    let before_export = export_backup(&store, &mut before_buf, &meta, &cancel).unwrap();
    assert_eq!(before_export.version, 2);
    assert_eq!(before_export.manifest.device_count, 2);
    assert_eq!(before_export.manifest.channel_count, 2);
    assert_eq!(before_export.manifest.contact_count, 2);
    assert_eq!(before_export.manifest.message_count, 2);
    assert_eq!(before_export.manifest.remote_node_session_count, 2);
    assert_eq!(before_export.manifest.room_message_count, 2);
    assert_eq!(before_export.manifest.saved_trace_path_count, 2);
    assert_eq!(before_export.manifest.discovered_node_count, 2);
    assert_eq!(before_export.manifest.node_status_snapshot_count, 1);

    store.begin_radio_erase(&erase_dev, false).unwrap();

    assert!(store.fetch_channels(erase_rid).unwrap().is_empty());
    assert!(store.fetch_channel_by_id(erase_ch_id).unwrap().is_none());
    assert!(store.fetch_saved_trace_path(erase_tp_id).unwrap().is_none());
    assert!(
        store
            .fetch_contact_with_avatar_meta_by_id_any_radio(erase_cid)
            .unwrap()
            .is_none()
    );
    assert!(
        store
            .fetch_remote_node_session_with_local_meta_by_id_visible(erase_sess.id)
            .unwrap()
            .is_none()
    );
    assert!(
        store
            .fetch_room_message_visible(erase_rm_id)
            .unwrap()
            .is_none()
    );
    assert!(
        store
            .fetch_message_summary_by_id(erase_mid)
            .unwrap()
            .is_none()
    );

    assert!(store.fetch_device_by_radio_id(erase_rid).unwrap().is_some());
    assert_eq!(
        store
            .fetch_contacts_without_avatars(erase_rid)
            .unwrap()
            .len(),
        1
    );
    assert!(
        store
            .fetch_contact_without_avatar_by_id(erase_cid)
            .unwrap()
            .is_some()
    );
    assert!(
        store
            .fetch_contact_without_avatar_by_prefix(erase_rid, &erase_peer_pk[..4])
            .unwrap()
            .is_some()
    );
    assert_eq!(
        store
            .fetch_channel_by_index(erase_rid, 1)
            .unwrap()
            .map(|c| c.name),
        Some("#erase-ch".to_owned())
    );
    assert_eq!(store.fetch_saved_trace_paths(erase_rid).unwrap().len(), 1);
    assert_eq!(
        store.fetch_remote_node_sessions(erase_rid).unwrap().len(),
        1
    );
    assert!(
        store
            .fetch_remote_node_session_by_id(erase_sess.id)
            .unwrap()
            .is_some()
    );
    assert!(store.fetch_room_message(erase_rm_id).unwrap().is_some());
    assert_eq!(
        store
            .fetch_room_max_wire_timestamp(erase_rid, &erase_room_pk)
            .unwrap(),
        Some(1_700_000_201)
    );
    assert!(store.fetch_message(erase_mid).unwrap().is_some());
    assert_eq!(store.fetch_discovered_nodes(erase_rid).unwrap().len(), 1);

    let mut erasing_buf = Vec::new();
    let erasing_export = export_backup(&store, &mut erasing_buf, &meta, &cancel).unwrap();
    assert_eq!(erasing_export.version, 1);
    assert_eq!(erasing_export.manifest.device_count, 1);
    assert_eq!(erasing_export.manifest.channel_count, 1);
    assert_eq!(erasing_export.manifest.contact_count, 1);
    assert_eq!(erasing_export.manifest.message_count, 1);
    assert_eq!(erasing_export.manifest.remote_node_session_count, 1);
    assert_eq!(erasing_export.manifest.room_message_count, 1);
    assert_eq!(erasing_export.manifest.saved_trace_path_count, 1);
    assert_eq!(erasing_export.manifest.discovered_node_count, 1);
    assert_eq!(erasing_export.manifest.node_status_snapshot_count, 0);

    let dst_dir = TempDir::new().unwrap();
    let dst_store = SqliteStore::open(StoragePaths::with_single_dir(dst_dir.path())).unwrap();
    let staged = stage_backup_reader_with_limits(
        Cursor::new(&erasing_buf),
        dst_dir.path(),
        &cancel,
        BackupLimits::default(),
    )
    .unwrap();
    let res = commit_staged_backup(&dst_store, staged, 1_700_000_600, None, &cancel).unwrap();
    assert_eq!(res.restored_devices.len(), 1);
    assert_eq!(res.restored_devices[0].radio_id, live_rid);
    assert_eq!(res.restored_devices[0].node_name, "LiveRadio");
    assert!(
        dst_store
            .fetch_device_by_radio_id(erase_rid)
            .unwrap()
            .is_none()
    );
    assert_eq!(
        dst_store
            .fetch_channel_by_index(live_rid, 1)
            .unwrap()
            .map(|c| c.name),
        Some("#live-ch".to_owned())
    );
    assert_eq!(
        dst_store.fetch_message(live_mid).unwrap().map(|m| m.text),
        Some("live-msg".to_owned())
    );
    assert_eq!(
        dst_store
            .fetch_room_message(live_rm_id)
            .unwrap()
            .map(|m| m.text),
        Some("live-room-post".to_owned())
    );
    assert_eq!(
        dst_store
            .fetch_saved_trace_paths(live_rid)
            .unwrap()
            .iter()
            .map(|p| p.name.as_str())
            .collect::<Vec<_>>(),
        vec!["LiveTrace"]
    );
    assert_eq!(
        store
            .fetch_channel_by_id(live_ch_id)
            .unwrap()
            .map(|c| c.name),
        Some("#live-ch".to_owned())
    );

    store.cancel_radio_erase(erase_rid).unwrap();
    assert_eq!(
        store
            .fetch_channel_by_id(erase_ch_id)
            .unwrap()
            .map(|c| c.name),
        Some("#erase-ch".to_owned())
    );
    assert!(store.fetch_saved_trace_path(erase_tp_id).unwrap().is_some());
    assert!(
        store
            .fetch_contact_with_avatar_meta_by_id_any_radio(erase_cid)
            .unwrap()
            .is_some()
    );
    assert!(
        store
            .fetch_message_summary_by_id(erase_mid)
            .unwrap()
            .is_some()
    );
    assert!(
        store
            .fetch_room_message_visible(erase_rm_id)
            .unwrap()
            .is_some()
    );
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

    let sess_id = seed_uuid(233);
    let room_pk = seed_pubkey(0x72, 2);
    store
        .save_remote_node_session_dto(&mc1_store::backup::dto::RemoteNodeSessionDto {
            id: sess_id,
            radio_id: rid,
            public_key: room_pk.to_vec(),
            name: "Lounge".to_owned(),
            role: 3,
            latitude: 0.0,
            longitude: 0.0,
            permission_level: 2,
            last_connected_date: Some(100.0),
            last_battery_millivolts: None,
            last_uptime_seconds: None,
            last_noise_floor: None,
            last_rx_airtime_seconds: None,
            neighbor_count: 0,
            last_sync_timestamp: 0,
            last_message_date: None,
            unread_count: 0,
            is_pinned: false,
            notification_level: 2,
        })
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

    let err_conflict = store.connect_radio(
        cur_dev_id,
        Some(ConnectionMethodDto::Bluetooth {
            display_name: Some("CurBLE".to_owned()),
            peripheral_uuid: cur_dev_id,
        }),
        &mk_info(pk_a, "Collision"),
        &caps,
        1_025.0,
    );
    assert!(matches!(err_conflict, Err(StorageError::InvalidData(_))));
    assert!(store.fetch_device_by_radio_id(rid_a).unwrap().is_some());
    assert!(
        store
            .fetch_device_by_radio_id(target_rid)
            .unwrap()
            .is_some()
    );

    let erasing_dev = store.fetch_device_by_radio_id(target_rid).unwrap().unwrap();
    store.begin_radio_erase(&erasing_dev, false).unwrap();
    assert!(matches!(
        store.connect_radio(
            cur_dev_id,
            None,
            &mk_info(pk_target, "Blocked"),
            &caps,
            1_030.0
        ),
        Err(StorageError::RadioErasePending)
    ));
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

#[test]
fn wifi_pending_identity_import_receipt_reconciles_wifi_only_dual_ble_ghost_and_clears_stale() {
    use mc1_store::backup::dto::ConnectionMethodDto;
    use mc1_store::store::messages::{MESSAGE_DIRECTION_OUTGOING, MESSAGE_STATUS_SENT};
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
        version: "1.19.0".to_owned(),
        client_repeat: false,
        path_hash_mode: 0,
    };

    let pk_w1 = seed_pubkey(0xC1, 1);
    let pk_w2 = seed_pubkey(0xC2, 2);
    let wifi_ep1 = ConnectionMethodDto::Wifi {
        display_name: Some("WiFiOnly".to_owned()),
        host: "10.0.1.10".to_owned(),
        port: 5000,
    };
    let out_w1 = store
        .connect_radio(
            seed_uuid(960),
            Some(wifi_ep1.clone()),
            &mk_info(pk_w1, "WiFi1"),
            &caps,
            1_000.0,
        )
        .unwrap();
    let (dev_w1, rid_w1) = (out_w1.device.id, out_w1.device.radio_id);
    let peer_w1_pk = seed_pubkey(0xD1, 1);
    let (peer_w1_id, _) = store
        .save_contact_from_frame(
            rid_w1,
            &make_contact_frame(peer_w1_pk, "PeerW1", ContactType::Chat, 0, 100),
        )
        .unwrap();
    let msg_w1_id = seed_uuid(961);
    store
        .save_message(&make_msg(
            msg_w1_id,
            rid_w1,
            Some(peer_w1_id),
            None,
            "survives-wifi-only-switchover",
            1_001,
            1_001.0,
            MESSAGE_DIRECTION_OUTGOING,
            MESSAGE_STATUS_SENT,
        ))
        .unwrap();

    store.set_pending_identity_import(rid_w1, pk_w2).unwrap();
    assert_eq!(
        store.pending_identity_import().unwrap(),
        Some((rid_w1, pk_w2))
    );
    let out_w2 = store
        .connect_radio(
            seed_uuid(962),
            Some(wifi_ep1.clone()),
            &mk_info(pk_w2, "WiFi1Rotated"),
            &caps,
            1_010.0,
        )
        .unwrap();
    assert_eq!(out_w2.device.radio_id, rid_w1);
    assert_eq!(out_w2.device.id, dev_w1);
    assert_eq!(out_w2.device.public_key, pk_w2);
    assert_eq!(out_w2.previous_radio_id, Some(rid_w1));
    assert_eq!(out_w2.previous_public_key, Some(pk_w1));
    assert_eq!(store.pending_identity_import().unwrap(), None);
    assert_eq!(
        store.fetch_message(msg_w1_id).unwrap().unwrap().text,
        "survives-wifi-only-switchover"
    );
    assert!(
        store
            .fetch_contact_without_avatar_by_id(peer_w1_id)
            .unwrap()
            .is_some()
    );

    let ble_id = seed_uuid(963);
    let pk_d1 = seed_pubkey(0xC3, 3);
    let pk_d2 = seed_pubkey(0xC4, 4);
    let ble_ep = ConnectionMethodDto::Bluetooth {
        display_name: Some("DualBLE".to_owned()),
        peripheral_uuid: ble_id,
    };
    let wifi_ep2 = ConnectionMethodDto::Wifi {
        display_name: Some("DualLAN".to_owned()),
        host: "10.0.1.20".to_owned(),
        port: 5000,
    };
    let out_ble = store
        .connect_radio(
            ble_id,
            Some(ble_ep.clone()),
            &mk_info(pk_d1, "Dual"),
            &caps,
            2_000.0,
        )
        .unwrap();
    let rid_dual = out_ble.device.radio_id;
    let _ = store
        .connect_radio(
            seed_uuid(964),
            Some(wifi_ep2.clone()),
            &mk_info(pk_d1, "Dual"),
            &caps,
            2_005.0,
        )
        .unwrap();
    store
        .update_device_ocv_settings(ble_id, "custom", Some("4200,3700"))
        .unwrap();
    let peer_d_pk = seed_pubkey(0xD2, 2);
    let (peer_d_id, _) = store
        .save_contact_from_frame(
            rid_dual,
            &make_contact_frame(peer_d_pk, "PeerDual", ContactType::Chat, 0, 200),
        )
        .unwrap();
    let msg_d_id = seed_uuid(965);
    store
        .save_message(&make_msg(
            msg_d_id,
            rid_dual,
            Some(peer_d_id),
            None,
            "survives-dual-switchover",
            2_006,
            2_006.0,
            MESSAGE_DIRECTION_OUTGOING,
            MESSAGE_STATUS_SENT,
        ))
        .unwrap();

    store.set_pending_identity_import(rid_dual, pk_d2).unwrap();
    let out_dual_rot = store
        .connect_radio(
            seed_uuid(966),
            Some(wifi_ep2.clone()),
            &mk_info(pk_d2, "DualRotated"),
            &caps,
            2_015.0,
        )
        .unwrap();
    assert_eq!(out_dual_rot.device.radio_id, rid_dual);
    assert_eq!(out_dual_rot.device.id, ble_id);
    assert_eq!(out_dual_rot.device.public_key, pk_d2);
    assert!(out_dual_rot.device.connection_methods.contains(&ble_ep));
    assert!(out_dual_rot.device.connection_methods.contains(&wifi_ep2));
    assert_eq!(store.pending_identity_import().unwrap(), None);
    assert_eq!(
        store.fetch_message(msg_d_id).unwrap().unwrap().text,
        "survives-dual-switchover"
    );

    let (ghost_dev_id, ghost_rid) = (seed_uuid(967), seed_uuid(968));
    let pk_ghost = seed_pubkey(0xC5, 5);
    let mut ghost = make_device(
        ghost_dev_id,
        ghost_rid,
        pk_ghost.to_vec(),
        "RestoredGhost",
        false,
        vec![],
        vec!["#ghost-region".to_owned()],
    );
    ghost.ocv_preset = None;
    ghost.custom_ocv_array_string = None;
    store.save_device(&ghost).unwrap();
    let ghost_peer_pk = seed_pubkey(0xD3, 3);
    let (ghost_peer_id, _) = store
        .save_contact_from_frame(
            ghost_rid,
            &make_contact_frame(ghost_peer_pk, "GhostPeer", ContactType::Chat, 0, 300),
        )
        .unwrap();
    let ghost_msg_id = seed_uuid(969);
    store
        .save_message(&make_msg(
            ghost_msg_id,
            ghost_rid,
            Some(ghost_peer_id),
            None,
            "ghost-history-survives",
            2_021,
            2_021.0,
            MESSAGE_DIRECTION_OUTGOING,
            MESSAGE_STATUS_SENT,
        ))
        .unwrap();

    store
        .set_pending_identity_import(rid_dual, pk_ghost)
        .unwrap();
    let out_adopted = store
        .connect_radio(
            seed_uuid(970),
            Some(wifi_ep2.clone()),
            &mk_info(pk_ghost, "DualAdoptedGhost"),
            &caps,
            2_030.0,
        )
        .unwrap();
    assert_eq!(out_adopted.device.radio_id, ghost_rid);
    assert_eq!(out_adopted.device.id, ble_id);
    assert_eq!(out_adopted.previous_radio_id, Some(rid_dual));
    assert_eq!(out_adopted.previous_public_key, Some(pk_d2));
    assert!(out_adopted.device.connection_methods.contains(&ble_ep));
    assert!(out_adopted.device.connection_methods.contains(&wifi_ep2));
    assert_eq!(out_adopted.device.known_regions, vec!["#ghost-region"]);
    assert_eq!(out_adopted.device.ocv_preset.as_deref(), Some("custom"));
    assert!(store.fetch_device_by_radio_id(rid_dual).unwrap().is_none());
    assert_eq!(store.pending_identity_import().unwrap(), None);
    assert_eq!(
        store.fetch_message(ghost_msg_id).unwrap().unwrap().text,
        "ghost-history-survives"
    );
    assert!(
        store
            .fetch_contact_without_avatar_by_id(ghost_peer_id)
            .unwrap()
            .is_some()
    );

    let pk_stale = seed_pubkey(0xC6, 6);
    store
        .set_pending_identity_import(ghost_rid, pk_stale)
        .unwrap();
    assert_eq!(
        store.pending_identity_import().unwrap(),
        Some((ghost_rid, pk_stale))
    );
    let out_old_key = store
        .connect_radio(
            seed_uuid(971),
            Some(wifi_ep2.clone()),
            &mk_info(pk_ghost, "RebootedOldKey"),
            &caps,
            2_040.0,
        )
        .unwrap();
    assert_eq!(out_old_key.device.radio_id, ghost_rid);
    assert_eq!(out_old_key.device.id, ble_id);
    assert_eq!(store.pending_identity_import().unwrap(), None);

    store.set_pending_identity_import(rid_w1, pk_stale).unwrap();
    assert!(store.delete_device(dev_w1).unwrap());
    assert_eq!(store.pending_identity_import().unwrap(), None);
}

#[test]
fn wifi_local_pairing_provenance_distinguishes_ghosts_and_enforces_pending_import_affinity() {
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
        version: "1.19.0".to_owned(),
        client_repeat: false,
        path_hash_mode: 0,
    };

    let pk_a = seed_pubkey(0xE1, 1);
    let wifi_a = ConnectionMethodDto::Wifi {
        display_name: Some("RadioA".to_owned()),
        host: "10.0.2.10".to_owned(),
        port: 5000,
    };
    let out_a = store
        .connect_radio(
            seed_uuid(980),
            Some(wifi_a.clone()),
            &mk_info(pk_a, "A"),
            &caps,
            1_000.0,
        )
        .unwrap();
    let (dev_a, rid_a) = (out_a.device.id, out_a.device.radio_id);

    let pk_b = seed_pubkey(0xE2, 2);
    let wifi_b = ConnectionMethodDto::Wifi {
        display_name: Some("RadioB".to_owned()),
        host: "10.0.2.20".to_owned(),
        port: 5000,
    };
    let out_b = store
        .connect_radio(
            seed_uuid(981),
            Some(wifi_b.clone()),
            &mk_info(pk_b, "B"),
            &caps,
            1_010.0,
        )
        .unwrap();
    let (dev_b, rid_b) = (out_b.device.id, out_b.device.radio_id);

    assert!(
        !store
            .fetch_device_by_radio_id(rid_a)
            .unwrap()
            .unwrap()
            .is_active,
        "positive witness: RadioA is now inactive while remaining locally paired over WiFi"
    );

    assert!(matches!(
        store.validate_identity_import_target(dev_b, rid_b, pk_b, pk_a),
        Err(StorageError::InvalidData(_))
    ));
    assert!(matches!(
        store.import_connection_identity(
            dev_b,
            rid_b,
            pk_b,
            &mk_info(pk_a, "Collide"),
            None,
            Some(1_015.0)
        ),
        Err(StorageError::InvalidData(_))
    ));
    assert!(store.fetch_device_by_radio_id(rid_a).unwrap().is_some());
    assert!(store.fetch_device_by_radio_id(rid_b).unwrap().is_some());

    let (ghost_id, ghost_rid) = (seed_uuid(982), seed_uuid(983));
    let pk_ghost = seed_pubkey(0xE3, 3);
    store
        .save_device(&make_device(
            ghost_id,
            ghost_rid,
            pk_ghost.to_vec(),
            "BackupWifiGhost",
            false,
            vec![ConnectionMethodDto::Wifi {
                display_name: Some("GhostLAN".to_owned()),
                host: "10.0.2.30".to_owned(),
                port: 5000,
            }],
            vec![],
        ))
        .unwrap();
    store
        .validate_identity_import_target(dev_b, rid_b, pk_b, pk_ghost)
        .expect("backup-restored WiFi ghost remains adoptable");

    store.set_pending_identity_import(rid_b, pk_a).unwrap();
    let other_wifi = ConnectionMethodDto::Wifi {
        display_name: Some("OtherLAN".to_owned()),
        host: "10.0.2.99".to_owned(),
        port: 5000,
    };
    let out_unrelated = store
        .connect_radio(
            seed_uuid(984),
            Some(other_wifi),
            &mk_info(pk_a, "A-FromOtherHost"),
            &caps,
            1_020.0,
        )
        .unwrap();
    assert_eq!(out_unrelated.device.radio_id, rid_a);
    assert!(store.fetch_device_by_radio_id(rid_b).unwrap().is_some());
    assert_eq!(
        store.pending_identity_import().unwrap(),
        Some((rid_b, pk_a)),
        "unrelated WiFi host/port must preserve pending_identity_import"
    );

    let out_colliding_same_ep = store
        .connect_radio(
            seed_uuid(985),
            Some(ConnectionMethodDto::Wifi {
                display_name: Some("RadioB-CaseHost".to_owned()),
                host: " 10.0.2.20 ".to_owned(),
                port: 5000,
            }),
            &mk_info(pk_a, "A-OnBEndpoint"),
            &caps,
            1_025.0,
        )
        .unwrap();
    assert_eq!(out_colliding_same_ep.device.radio_id, rid_a);
    assert!(
        store.fetch_device_by_radio_id(rid_b).unwrap().is_some(),
        "colliding paired target must not cascade-delete source radio"
    );
    assert_eq!(
        store.pending_identity_import().unwrap(),
        None,
        "matching endpoint clears colliding pending_identity_import to avoid lockout"
    );

    let pk_fresh = seed_pubkey(0xE4, 4);
    store.set_pending_identity_import(rid_b, pk_fresh).unwrap();
    let out_other_new = store
        .connect_radio(
            seed_uuid(986),
            Some(ConnectionMethodDto::Wifi {
                display_name: Some("DifferentPort".to_owned()),
                host: "10.0.2.20".to_owned(),
                port: 5001,
            }),
            &mk_info(pk_fresh, "OtherPortRadio"),
            &caps,
            1_030.0,
        )
        .unwrap();
    assert_ne!(out_other_new.device.radio_id, rid_b);
    assert_eq!(
        store.pending_identity_import().unwrap(),
        Some((rid_b, pk_fresh)),
        "different port must not consume or clear pending_identity_import"
    );

    assert!(store.demote_device_to_ghost(dev_a).unwrap().is_some());
    store
        .validate_identity_import_target(dev_b, rid_b, pk_b, pk_a)
        .expect("demoted WiFi radio clears local-pairing provenance and becomes adoptable");

    assert!(matches!(
        store.validate_identity_import_target(seed_uuid(989), rid_b, pk_b, pk_a),
        Err(StorageError::DeviceNotFound)
    ));
    assert!(matches!(
        store.validate_identity_import_target(dev_b, rid_a, pk_b, pk_a),
        Err(StorageError::DeviceNotFound)
    ));
    assert!(matches!(
        store.validate_identity_import_target(dev_b, rid_b, pk_a, pk_a),
        Err(StorageError::DeviceNotFound)
    ));
    assert!(matches!(
        store.validate_identity_import_target(dev_a, rid_a, pk_a, pk_fresh),
        Err(StorageError::DeviceNotFound)
    ));

    let dev_a_dto = store.fetch_device_by_radio_id(rid_a).unwrap().unwrap();
    store.begin_radio_erase(&dev_a_dto, false).unwrap();
    assert!(matches!(
        store.validate_identity_import_target(dev_b, rid_b, pk_b, pk_a),
        Err(StorageError::RadioErasePending)
    ));
    store.cancel_radio_erase(rid_a).unwrap();

    let dev_b_dto = store.fetch_device_by_radio_id(rid_b).unwrap().unwrap();
    store.begin_radio_erase(&dev_b_dto, false).unwrap();
    assert!(matches!(
        store.validate_identity_import_target(dev_b, rid_b, pk_b, pk_a),
        Err(StorageError::RadioErasePending)
    ));
}

#[cfg(feature = "apple-swiftdata-migration")]
#[test]
fn migrated_wifi_devices_record_local_pairing_provenance_only_for_active_or_derived_ids() {
    use mc1_store::backup::dto::ConnectionMethodDto;
    use mc1_store::db::StoragePaths;
    use mc1_store::db::pool::SqliteStore;
    use mc1_store::migration::{DeviceMigrationRow, LocalMigrationWriter};
    use std::sync::atomic::AtomicBool;

    let dir = tempfile::tempdir().unwrap();
    let paths = StoragePaths::with_single_dir(dir.path());
    let cancel = AtomicBool::new(false);

    let pk_active = seed_pubkey(0xF1, 1);
    let rid_active = seed_uuid(990);
    let pk_derived = seed_pubkey(0xF2, 2);
    let rid_derived = seed_uuid(991);
    let pk_ghost = seed_pubkey(0xF3, 3);
    let rid_ghost = seed_uuid(992);
    let pk_ble = seed_pubkey(0xF4, 4);
    let dev_ble = seed_uuid(993);
    let rid_ble = seed_uuid(994);

    let mk_row =
        |id: [u8; 16], rid: [u8; 16], pk: [u8; 32], is_active: bool, methods| DeviceMigrationRow {
            id,
            radio_id: rid,
            public_key: pk.to_vec(),
            node_name: "Migrated".to_owned(),
            firmware_version: 14,
            firmware_version_string: "1.19.0".to_owned(),
            manufacturer_name: "M".to_owned(),
            build_date: "2026".to_owned(),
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
            last_connected: 1_000.0,
            last_contact_sync: 0,
            is_active,
            ocv_preset: None,
            applied_radio_preset_id: None,
            custom_ocv_array_string: None,
            connection_methods: methods,
            known_regions: vec![],
        };

    let wifi = |host: &str| {
        vec![ConnectionMethodDto::Wifi {
            display_name: None,
            host: host.to_owned(),
            port: 5000,
        }]
    };
    let mut writer = LocalMigrationWriter::create(&paths, 1_000.0).unwrap();
    writer
        .ingest_devices_batch(
            &[
                mk_row(
                    seed_uuid(995),
                    rid_active,
                    pk_active,
                    true,
                    wifi("10.0.3.1"),
                ),
                mk_row(
                    mc1_codecs::derive_device_uuid_bytes(&pk_derived),
                    rid_derived,
                    pk_derived,
                    false,
                    wifi("10.0.3.2"),
                ),
                mk_row(seed_uuid(996), rid_ghost, pk_ghost, false, wifi("10.0.3.3")),
                mk_row(
                    dev_ble,
                    rid_ble,
                    pk_ble,
                    false,
                    vec![ConnectionMethodDto::Bluetooth {
                        display_name: None,
                        peripheral_uuid: dev_ble,
                    }],
                ),
            ],
            &cancel,
        )
        .unwrap();
    writer.finalize("test-fp", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    store.clear_active_connection().unwrap();

    assert!(matches!(
        store.validate_identity_import_target(dev_ble, rid_ble, pk_ble, pk_active),
        Err(StorageError::InvalidData(_))
    ));
    assert!(matches!(
        store.validate_identity_import_target(dev_ble, rid_ble, pk_ble, pk_derived),
        Err(StorageError::InvalidData(_))
    ));
    store
        .validate_identity_import_target(dev_ble, rid_ble, pk_ble, pk_ghost)
        .expect("migrated backup-restored WiFi ghost with random device_id remains adoptable");
}
