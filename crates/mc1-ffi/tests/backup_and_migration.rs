mod common;

use common::{DIRTY_ALL, TestEnv, UNIX, clk};
#[cfg(feature = "apple-swiftdata-migration")]
use common::{TestObserver, dev_row, id, ingest_json, open_rt, pk, temp_paths};
use mc1_ffi::error::FfiError;
use mc1_ffi::events::{EngineConnectionState, PushEvent};
#[cfg(feature = "apple-swiftdata-migration")]
use mc1_ffi::migration::{FfiLocalMigrationWriter, FfiMigrationTable};
use mc1_ffi::mutations::PureStoreMutation;
use mc1_ffi::runtime::FfiCancelToken;
use mc1_store::backup::preferences::{
    BackupUserDefaultsDto, PresetLocation, PresetLocationSource, TranslationTargetPreference,
};
use mc1_store::db::MIGRATION_COPY_DIR_PREFIX;
use std::fs::{self, File};
use std::io::{Read, Seek, SeekFrom};
use std::path::Path;
use std::sync::Arc;

#[test]
fn backup_export_borrowed_fd_stage_cancel_commit_and_staging_sweep() {
    let env = TestEnv::open();
    let radio = env.connect([9; 16], [0x99; 32], "Echo", 4);
    let bp = env.tmp.path().join("export.mc1backup");
    let bp_str = bp.to_string_lossy().into_owned();
    let c = FfiCancelToken::new();

    let exported_defaults = BackupUserDefaultsDto {
        app_color_scheme_preference: Some("dark".into()),
        preset_location: Some(PresetLocation {
            administrative_area_code: Some("CA".into()),
            country_code: "US".into(),
            county_key: Some("us-ca-sf".into()),
            source: PresetLocationSource::Manual,
        }),
        translation_target_preference: Some(TranslationTargetPreference::Language("es".into())),
        ..BackupUserDefaultsDto::default()
    };
    let manifest = env
        .rt
        .export_backup_to_path(
            bp_str.clone(),
            1_700_002_000.0,
            "1.9.0".into(),
            "190".into(),
            Some(exported_defaults.clone()),
            Arc::clone(&c),
        )
        .unwrap();
    assert_eq!(manifest.version, 3);
    assert_eq!(manifest.manifest.device_count, 1);
    assert_eq!(manifest.manifest.room_membership_count, 0);
    assert_eq!(manifest.manifest.remote_admin_target_count, 0);
    assert_eq!(manifest.user_defaults.as_ref(), Some(&exported_defaults));

    #[cfg(unix)]
    {
        use std::os::fd::AsRawFd;
        let mut f = File::open(&bp).unwrap();
        let staged = env
            .rt
            .stage_backup_from_borrowed_fd(f.as_raw_fd(), Arc::clone(&c))
            .unwrap();
        assert_eq!(staged.manifest().version, 3);
        assert_eq!(staged.manifest().version, manifest.version);
        assert_eq!(staged.manifest().user_defaults, manifest.user_defaults);
        assert_eq!(staged.manifest().manifest.device_count, 1);

        let expected = fs::read(&bp).unwrap()[0];
        f.seek(SeekFrom::Start(0)).unwrap();
        let mut head = [0u8; 1];
        f.read_exact(&mut head).unwrap();
        assert_eq!(head[0], expected);

        let preset_pos = f.seek(SeekFrom::Start(12)).unwrap();
        assert_eq!(preset_pos, 12);
        let staged_preseek = env
            .rt
            .stage_backup_from_borrowed_fd(f.as_raw_fd(), Arc::clone(&c))
            .unwrap();
        assert_eq!(staged_preseek.manifest().manifest.device_count, 1);
        assert_eq!(f.stream_position().unwrap(), 12);
        staged_preseek.cancel();

        let dir_fd = File::open(env.tmp.path()).unwrap();
        assert!(matches!(
            env.rt
                .stage_backup_from_borrowed_fd(dir_fd.as_raw_fd(), Arc::clone(&c)),
            Err(FfiError::BackupInvalidFile { .. })
        ));

        assert!(matches!(
            env.rt
                .commit_staged_backup(Arc::clone(&staged), UNIX + 2100, None, Arc::clone(&c)),
            Err(FfiError::RadioConnected)
        ));

        let bad = Path::new(&env.st).join("not-a-backup.mc1backup");
        fs::write(&bad, b"not valid zlib").unwrap();
        assert!(matches!(
            env.rt
                .stage_backup_from_path(bad.to_string_lossy().into_owned(), Arc::clone(&c)),
            Err(FfiError::BackupInvalidFile { .. })
        ));
        let bad_fd = File::open(&bad).unwrap();
        assert!(matches!(
            env.rt
                .stage_backup_from_borrowed_fd(bad_fd.as_raw_fd(), Arc::clone(&c)),
            Err(FfiError::BackupInvalidFile { .. })
        ));
        drop(bad_fd);
        let _ = fs::remove_file(&bad);

        let mut fds = [-1; 2];
        // SAFETY: fds is a valid 2-element output buffer for POSIX pipe(2).
        assert_eq!(unsafe { libc::pipe(fds.as_mut_ptr()) }, 0);
        let pipe_cancel = FfiCancelToken::new();
        let cancel_trigger = Arc::clone(&pipe_cancel);
        let trigger_thread = std::thread::spawn(move || {
            std::thread::sleep(std::time::Duration::from_millis(80));
            cancel_trigger.cancel();
        });
        let pipe_res = env.rt.stage_backup_from_borrowed_fd(fds[0], pipe_cancel);
        trigger_thread.join().unwrap();
        // SAFETY: fds[0] and fds[1] are open pipe descriptors owned by this test.
        unsafe {
            libc::close(fds[0]);
            libc::close(fds[1]);
        }
        assert!(matches!(pipe_res, Err(FfiError::Cancelled)));

        staged.cancel();
        assert_eq!(
            fs::read_dir(&env.st)
                .unwrap()
                .filter_map(Result::ok)
                .filter(|e| e
                    .file_name()
                    .to_string_lossy()
                    .starts_with("backup-staging-"))
                .count(),
            0
        );
        assert!(matches!(
            env.rt.stage_backup_from_borrowed_fd(-1, Arc::clone(&c)),
            Err(FfiError::InvalidArgument { .. })
        ));
    }

    env.rt
        .transport_disconnected(
            radio.generation,
            mc1_ffi::events::LinkDropReason::LocalDisconnect,
            clk(6_000, UNIX + 2200),
        )
        .expect("disconnect");
    assert!(env.has_ev(|e| matches!(
        e,
        PushEvent::ConnectionStateChanged(EngineConnectionState::Disconnected {
            generation,
            reason: Some(mc1_ffi::events::LinkDropReason::LocalDisconnect),
        }) if generation.map(|g| g.0) == Some(radio.generation)
    )));

    let env2 = TestEnv::open();
    let staged2 = env2
        .rt
        .stage_backup_from_path(bp_str.clone(), Arc::clone(&c))
        .unwrap();
    assert_eq!(staged2.manifest().version, 3);
    let import_no_defaults = env2
        .rt
        .commit_staged_backup(staged2, UNIX + 2300, None, Arc::clone(&c))
        .unwrap();
    assert!(import_no_defaults.total_inserted >= 1);
    assert!(
        import_no_defaults
            .counts_by_model
            .contains_key(&mc1_store::backup::dto::BackupModelKind::RoomMemberships)
    );
    assert!(
        import_no_defaults
            .counts_by_model
            .contains_key(&mc1_store::backup::dto::BackupModelKind::RemoteAdminTargets)
    );
    assert_eq!(
        import_no_defaults.restored_devices,
        vec![mc1_store::ImportedDeviceSummary {
            radio_id: radio.radio_id.0,
            node_name: "Echo".to_owned(),
        }]
    );
    assert!(
        !import_no_defaults.user_defaults_restored,
        "passing local_user_defaults = None must opt out of restoring userDefaults"
    );
    assert_eq!(import_no_defaults.user_defaults, None);
    assert!(env2.has_dirty(|s| s == DIRTY_ALL));
    assert_eq!(env2.rt.fetch_devices().unwrap().len(), 1);

    let staged3 = env2
        .rt
        .stage_backup_from_path(bp_str, Arc::clone(&c))
        .unwrap();
    let import_with_defaults = env2
        .rt
        .commit_staged_backup(
            staged3,
            UNIX + 2301,
            Some(BackupUserDefaultsDto::default()),
            Arc::clone(&c),
        )
        .unwrap();
    assert!(import_with_defaults.user_defaults_restored);
    assert_eq!(
        import_with_defaults.user_defaults.as_ref(),
        Some(&exported_defaults)
    );

    let imported_dev = &env2.rt.fetch_devices().unwrap()[0];
    env2.rt
        .apply_pure_store_mutation(PureStoreMutation::RecordSelfTelemetrySnapshot {
            radio_id: mc1_codecs::RadioId(imported_dev.radio_id),
            node_public_key: mc1_codecs::PublicKey([0x99; 32]),
            telemetry: None,
            latitude: None,
            longitude: None,
            altitude: None,
            captured_at: f64::from(UNIX + 2302),
        })
        .unwrap();
    let bp_rt = env.tmp.path().join("export-roundtrip.mc1backup");
    let bp_rt_str = bp_rt.to_string_lossy().into_owned();
    let rt_manifest = env2
        .rt
        .export_backup_to_path(
            bp_rt_str.clone(),
            1_700_002_305.0,
            "1.9.0".into(),
            "190".into(),
            None,
            Arc::clone(&c),
        )
        .unwrap();
    assert_eq!(rt_manifest.version, 3);
    let staged_rt = env2.rt.stage_backup_from_path(bp_rt_str, c).unwrap();
    assert_eq!(staged_rt.manifest().version, 3);
    staged_rt.cancel();
    env2.rt.shutdown();

    env.rt.shutdown();
    let st = Path::new(&env.st);
    fs::create_dir_all(st).unwrap();
    let (orphan_tmp, orphan_copy) = (
        st.join("stale.mc1backup.tmp"),
        st.join(format!("{MIGRATION_COPY_DIR_PREFIX}old")),
    );
    fs::write(&orphan_tmp, b"tmp").unwrap();
    fs::create_dir_all(&orphan_copy).unwrap();

    let reopened = mc1_ffi::runtime::Mc1Runtime::open(
        env.db.clone(),
        env.st.clone(),
        Arc::clone(&env.obs) as _,
        Arc::clone(&env.secrets) as _,
        false,
    )
    .unwrap();
    assert!(!orphan_tmp.exists() && !orphan_copy.exists());
    reopened.shutdown();
}

#[cfg(feature = "apple-swiftdata-migration")]
#[test]
fn local_migration_writer_lifecycle() {
    let (_tmp, db, st) = temp_paths();
    let (db_p, c) = (Path::new(&db), FfiCancelToken::new());
    let now = f64::from(UNIX);

    let aborted = FfiLocalMigrationWriter::create(db.clone(), st.clone(), now).unwrap();
    aborted.abort();
    assert!(matches!(
        aborted.ingest_json_batch(FfiMigrationTable::Devices, "[]".into(), Arc::clone(&c)),
        Err(FfiError::InvalidState { .. })
    ));
    assert!(!db_p.join("mc1.sqlite").exists());

    let w = FfiLocalMigrationWriter::create(db.clone(), st.clone(), now).unwrap();
    assert!(matches!(
        open_rt(db.clone(), st.clone(), TestObserver::new()),
        Err(FfiError::InvalidState { .. })
    ));

    let dev = dev_row(id(0x32), id(0x31), pk(0x31), "Migrated");
    assert_eq!(ingest_json(&w, FfiMigrationTable::Devices, &[dev], &c), 1);
    w.finalize("fp-ffi".into(), Arc::clone(&c)).unwrap();
    assert!(matches!(
        w.ingest_json_batch(FfiMigrationTable::Devices, "[]".into(), c),
        Err(FfiError::InvalidState { .. })
    ));
    assert!(db_p.join("mc1.sqlite").exists());

    let rt = open_rt(db.clone(), st.clone(), TestObserver::new()).unwrap();
    assert!(matches!(
        FfiLocalMigrationWriter::create(db, st, now + 100.0),
        Err(FfiError::InvalidState { .. })
    ));
    let devices = rt.fetch_devices().unwrap();
    assert_eq!(devices.len(), 1);
    assert_eq!(devices[0].node_name, "Migrated");
    rt.shutdown();
}

#[test]
fn vanity_keygen_prefix_validation_and_cancellation() {
    use meshcore::{KeygenError, generate_identity_seeded};
    use std::sync::atomic::AtomicBool;

    let seed = [0x42u8; 32];
    let generated = generate_identity_seeded(&seed, Some("a"), None).unwrap();
    assert_eq!(generated.public_key[0] >> 4, 0x0A);
    assert!(generate_identity_seeded(&seed, None, None).is_ok());
    for (prefix, expected) in [
        ("00", KeygenError::ReservedPrefix),
        ("FF", KeygenError::ReservedPrefix),
        ("abcde", KeygenError::InvalidPrefix),
        ("", KeygenError::InvalidPrefix),
    ] {
        assert_eq!(
            generate_identity_seeded(&seed, Some(prefix), None).unwrap_err(),
            expected
        );
    }
    let cancel = AtomicBool::new(true);
    assert_eq!(
        generate_identity_seeded(&seed, Some("ab"), Some(&cancel)).unwrap_err(),
        KeygenError::Cancelled
    );
}

fn build_large_backup_file(
    dir: &Path,
    radio_id: [u8; 16],
    node_name: &str,
    count: usize,
) -> String {
    use mc1_store::backup::dto::{DeviceDto, MessageDto};
    use mc1_store::backup::export::{ExportMetadata, export_backup_to_path};
    use mc1_store::db::{SqliteStore, StoragePaths};
    use std::sync::atomic::AtomicBool;

    let src_db = dir.join("seed-db");
    let src_st = dir.join("seed-staging");
    let store = SqliteStore::open(StoragePaths::new(src_db, src_st)).expect("open seed store");
    store
        .save_device(&DeviceDto {
            radio_id,
            public_key: vec![0xA2; 32],
            node_name: node_name.to_owned(),
            firmware_version: 10,
            firmware_version_string: "1.11.0".into(),
            manufacturer_name: "MC".into(),
            build_date: "2026-01-01".into(),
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
            ble_pin: 123_456,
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
            last_connected_ms: i64::from(UNIX) * 1_000,
            last_contact_sync: 0,
            pairing_state: mc1_store::backup::dto::PairingState::Paired,
            ocv_preset: None,
            applied_radio_preset_id: None,
            custom_ocv_array_string: None,
            endpoints: vec![],
            known_regions: vec![],
            config_updated_at_ms: 0,
            user_updated_at_ms: 0,
        })
        .expect("save seed device");
    let contact_id = store
        .save_contact_from_frame(
            radio_id,
            &meshcore::MeshContact {
                public_key: [0xA3; 32],
                contact_type: meshcore::ContactType::Chat,
                flags: meshcore::ContactFlags(0),
                out_path: meshcore::MeshPath::flood(),
                advertised_name: "Peer".into(),
                last_advertisement_secs: UNIX,
                latitude_e6: 0,
                longitude_e6: 0,
                last_modified_secs: UNIX,
            },
        )
        .expect("save seed contact")
        .0;
    let pad = "x".repeat(4096);
    for i in 0..count {
        let mut mid = [0u8; 16];
        mid[..8].copy_from_slice(&(i as u64 + 1).to_le_bytes());
        mid[8..].copy_from_slice(&[0xB4; 8]);
        let ts = UNIX + i as u32;
        store
            .save_message(&MessageDto {
                ack_code: None,
                admitted_seq: 0,
                channel_id: None,
                contact_id: Some(contact_id),
                contains_self_mention: false,
                created_at_ms: i64::from(ts) * 1_000,
                deduplication_key: Some(format!("seed-dm-{i}")),
                direction: 0,
                failure_seen: false,
                has_inline_media: false,
                has_wire_send_time: true,
                heard_repeats: 0,
                id: mid,
                link_preview_fetched: false,
                link_preview_icon_data: None,
                link_preview_image_data: None,
                link_preview_title: None,
                link_preview_url: None,
                max_retry_attempts: 0,
                media_blob: None,
                media_sha256: None,
                mention_seen: false,
                path_length: 0,
                path_nodes: None,
                payload_kind: mc1_store::backup::dto::MessagePayloadKind::Text,
                radio_id,
                reaction_summary: None,
                region_scope: None,
                region_scope_matches: vec![],
                reply_to_id: None,
                retry_attempt: 0,
                round_trip_time: None,
                route_type: None,
                rssi: None,
                send_count: 0,
                sender_key_prefix: None,
                sender_node_name: Some("Peer".into()),
                sender_timestamp: Some(ts),
                snr: None,
                sort_date_ms: i64::from(ts) * 1_000,
                status: mc1_store::backup::dto::MessageStatus::Received,
                text: format!("msg-{i:05}-{pad}"),
                text_type: 0,
                timestamp: ts,
                timestamp_corrected: false,
                transport_raw_value: Some(0),
                updated_at_ms: 0,
            })
            .expect("save seed message");
    }
    let bp = dir.join("large-commit.mc1backup");
    let cancel = AtomicBool::new(false);
    export_backup_to_path(
        &store,
        &bp,
        &ExportMetadata {
            export_date: f64::from(UNIX + 100),
            app_version: "2.0.0".into(),
            app_build: "200".into(),
            user_defaults: None,
        },
        &cancel,
    )
    .expect("export large backup");
    bp.to_string_lossy().into_owned()
}

#[test]
fn commit_staged_backup_rejects_while_connected_and_aborts_inflight_on_cancel() {
    use std::time::{Duration, Instant};

    let env = TestEnv::open();
    let pre = env.connect([0x51; 16], [0x52; 32], "PreExisting", 4);
    let large_path = build_large_backup_file(env.tmp.path(), [0x53; 16], "ImportedRadio", 3_000);

    let staged_conn = env
        .rt
        .stage_backup_from_path(large_path.clone(), FfiCancelToken::new())
        .unwrap();
    assert!(matches!(
        env.rt.commit_staged_backup(
            Arc::clone(&staged_conn),
            UNIX + 3000,
            None,
            FfiCancelToken::new(),
        ),
        Err(FfiError::RadioConnected)
    ));
    staged_conn.cancel();

    env.rt
        .transport_disconnected(
            pre.generation,
            mc1_ffi::events::LinkDropReason::LocalDisconnect,
            clk(5_000, UNIX + 3010),
        )
        .unwrap();
    env.rt
        .prepare_for_background(2_000, 5_010, UNIX + 3011)
        .unwrap();

    let wal_path = Path::new(&env.db).join("mc1.sqlite-wal");
    let wal_before = fs::metadata(&wal_path).map(|m| m.len()).unwrap_or(0);

    let staged = env
        .rt
        .stage_backup_from_path(large_path, FfiCancelToken::new())
        .unwrap();
    let cancel = FfiCancelToken::new();
    let rt_commit = Arc::clone(&env.rt);
    let cancel_commit = Arc::clone(&cancel);
    let commit_handle = std::thread::spawn(move || {
        rt_commit.commit_staged_backup(staged, UNIX + 3020, None, cancel_commit)
    });

    let mut wal_grew = false;
    let dl = Instant::now() + Duration::from_secs(10);
    while Instant::now() < dl {
        let wal_now = fs::metadata(&wal_path).map(|m| m.len()).unwrap_or(0);
        if wal_now > wal_before.saturating_add(256 * 1024) {
            wal_grew = true;
            break;
        }
        std::thread::sleep(Duration::from_micros(200));
    }
    cancel.cancel();

    let commit_res = commit_handle.join().unwrap();
    assert!(
        wal_grew,
        "positive witness: SQLite WAL must grow during commit before cancel fires"
    );
    assert!(
        matches!(commit_res, Err(FfiError::Cancelled)),
        "expected Cancelled after mid-transaction abort, got {commit_res:?}"
    );

    let devices = env.rt.fetch_devices().unwrap();
    assert_eq!(devices.len(), 1);
    assert_eq!(devices[0].radio_id, pre.radio_id.0);
    assert_eq!(devices[0].node_name, "PreExisting");
    env.rt.shutdown();
}

#[cfg(feature = "apple-swiftdata-migration")]
#[test]
fn local_migration_text_rules_batch_round_trips_through_runtime_queries() {
    use mc1_store::migration::{
        TextRuleMigrationEntry, TextRulesMigrationRow, TextRulesSelectionMigrationEntry,
    };
    use mc1_store::store::{TextRuleLookIn, TextRuleMatchKind, TextRulesKind, TextRulesSelection};

    let (_tmp, db, st) = temp_paths();
    let cancel = FfiCancelToken::new();
    let writer = FfiLocalMigrationWriter::create(db.clone(), st.clone(), 1_700_000_000.0).unwrap();
    ingest_json(
        &writer,
        FfiMigrationTable::Devices,
        &[dev_row(id(0xA1), id(0xA1), pk(0xA1), "MigRulesNode")],
        &cancel,
    );
    let rule_id = id(0xA2);
    let ingested = ingest_json(
        &writer,
        FfiMigrationTable::TextRules,
        &[TextRulesMigrationRow {
            rules: vec![TextRuleMigrationEntry {
                id: rule_id,
                phrase: "spamlink".into(),
                look_in: "messageOrSender".into(),
                match_kind: "contains".into(),
            }],
            selections: vec![TextRulesSelectionMigrationEntry {
                kind: "directMessage".into(),
                mode: "all".into(),
                fixed_keys: vec![],
            }],
        }],
        &cancel,
    );
    assert_eq!(ingested, 1);
    writer.finalize("mig-text-rules-fp".into(), cancel).unwrap();

    let obs = TestObserver::new();
    let rt = open_rt(db, st, obs).unwrap();
    let rules = rt.fetch_text_rules().unwrap();
    assert_eq!(rules.len(), 1);
    assert_eq!(rules[0].id, rule_id);
    assert_eq!(rules[0].phrase, "spamlink");
    assert_eq!(rules[0].look_in, TextRuleLookIn::MessageOrSender);
    assert_eq!(rules[0].match_kind, TextRuleMatchKind::Contains);

    let pref = rt.fetch_text_rules_preference().unwrap();
    assert_eq!(
        pref.selection(TextRulesKind::DirectMessage),
        &TextRulesSelection::All
    );
    assert_eq!(pref.rules().len(), 1);
    rt.shutdown();
}
