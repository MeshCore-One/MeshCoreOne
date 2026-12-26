mod common;

use common::{DIRTY_ALL, TestEnv, UNIX, clk};
#[cfg(feature = "apple-swiftdata-migration")]
use common::{TestObserver, dev_row, id, ingest_json, open_rt, pk, temp_paths};
use mc1_ffi::error::FfiError;
use mc1_ffi::events::{EngineConnectionState, PushEvent};
#[cfg(feature = "apple-swiftdata-migration")]
use mc1_ffi::migration::{FfiLocalMigrationWriter, FfiMigrationTable};
use mc1_ffi::mutations::FfiStoreMutation;
#[cfg(feature = "apple-swiftdata-migration")]
use mc1_ffi::read_migration_fingerprint_at_path;
use mc1_ffi::runtime::FfiCancelToken;
use mc1_store::backup::preferences::BackupUserDefaultsDto;
use mc1_store::db::{MIGRATION_COPY_DIR_PREFIX, ROLLBACK_ARCHIVE_PREFIX};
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
    assert_eq!(manifest.version, 1);
    assert_eq!(manifest.manifest.device_count, 1);
    assert_eq!(manifest.user_defaults.as_ref(), Some(&exported_defaults));

    #[cfg(unix)]
    {
        use std::os::fd::AsRawFd;
        let mut f = File::open(&bp).unwrap();
        let staged = env
            .rt
            .stage_backup_from_borrowed_fd(f.as_raw_fd(), Arc::clone(&c))
            .unwrap();
        assert_eq!(staged.manifest().version, 1);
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
        assert_eq!(unsafe { libc::pipe(fds.as_mut_ptr()) }, 0);
        let pipe_cancel = FfiCancelToken::new();
        let cancel_trigger = Arc::clone(&pipe_cancel);
        let trigger_thread = std::thread::spawn(move || {
            std::thread::sleep(std::time::Duration::from_millis(80));
            cancel_trigger.cancel();
        });
        let pipe_res = env.rt.stage_backup_from_borrowed_fd(fds[0], pipe_cancel);
        trigger_thread.join().unwrap();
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
        .transport_disconnected(radio.generation, clk(6_000, UNIX + 2200))
        .expect("disconnect");
    assert!(env.has_ev(|e| matches!(
        e,
        PushEvent::ConnectionStateChanged(EngineConnectionState::Disconnected { generation })
            if generation.map(|g| g.0) == Some(radio.generation)
    )));

    let env2 = TestEnv::open();
    let staged2 = env2
        .rt
        .stage_backup_from_path(bp_str.clone(), Arc::clone(&c))
        .unwrap();
    assert_eq!(staged2.manifest().version, 1);
    let import_no_defaults = env2
        .rt
        .commit_staged_backup(staged2, UNIX + 2300, None, Arc::clone(&c))
        .unwrap();
    assert!(import_no_defaults.total_inserted >= 1);
    assert_eq!(
        import_no_defaults.restored_devices,
        vec![mc1_store::ImportedDeviceSummary {
            radio_id: radio.radio_id,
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
        .apply_mutation(
            FfiStoreMutation::RecordSelfTelemetrySnapshot {
                device_id: imported_dev.id,
                radio_id: imported_dev.radio_id,
                node_public_key: [0x99; 32],
                telemetry: None,
                latitude: None,
                longitude: None,
                altitude: None,
                captured_at: f64::from(UNIX + 2302),
            },
            6_050,
            UNIX + 2302,
        )
        .unwrap();
    let bp_v2 = env.tmp.path().join("export-v2.mc1backup");
    let bp_v2_str = bp_v2.to_string_lossy().into_owned();
    let v2_manifest = env2
        .rt
        .export_backup_to_path(
            bp_v2_str.clone(),
            1_700_002_305.0,
            "1.9.0".into(),
            "190".into(),
            None,
            Arc::clone(&c),
        )
        .unwrap();
    assert_eq!(v2_manifest.version, 2);
    let staged_v2 = env2.rt.stage_backup_from_path(bp_v2_str, c).unwrap();
    assert_eq!(staged_v2.manifest().version, 2);
    staged_v2.cancel();
    env2.rt.shutdown();

    env.rt.shutdown();
    let st = Path::new(&env.st);
    fs::create_dir_all(st).unwrap();
    let (orphan_tmp, orphan_copy, archive) = (
        st.join("stale.mc1backup.tmp"),
        st.join(format!("{MIGRATION_COPY_DIR_PREFIX}old")),
        st.join(format!("{ROLLBACK_ARCHIVE_PREFIX}1700000000.sqlite")),
    );
    fs::write(&orphan_tmp, b"tmp").unwrap();
    fs::create_dir_all(&orphan_copy).unwrap();
    fs::write(&archive, b"archive").unwrap();

    let reopened = mc1_ffi::runtime::Mc1Runtime::open(
        env.db.clone(),
        env.st.clone(),
        Arc::clone(&env.obs) as _,
        Arc::clone(&env.secrets) as _,
        false,
    )
    .unwrap();
    assert!(!orphan_tmp.exists() && !orphan_copy.exists() && archive.exists());
    reopened.shutdown();
}

#[cfg(feature = "apple-swiftdata-migration")]
#[test]
fn local_migration_writer_lifecycle_and_pre_open_fingerprint() {
    let (_tmp, db, st) = temp_paths();
    let (db_p, st_p, c) = (Path::new(&db), Path::new(&st), FfiCancelToken::new());
    let now = f64::from(UNIX);

    assert_eq!(
        read_migration_fingerprint_at_path(db.clone(), st.clone()).unwrap(),
        None
    );
    assert!(!db_p.exists() && !st_p.exists());

    let aborted = FfiLocalMigrationWriter::create(db.clone(), st.clone(), now).unwrap();
    aborted.abort();
    assert!(matches!(
        aborted.ingest_json_batch(FfiMigrationTable::Devices, "[]".into(), Arc::clone(&c)),
        Err(FfiError::InvalidState { .. })
    ));
    assert!(!db_p.join("mc1.sqlite").exists());
    assert_eq!(
        read_migration_fingerprint_at_path(db.clone(), st.clone()).unwrap(),
        None
    );

    let w = FfiLocalMigrationWriter::create(db.clone(), st.clone(), now).unwrap();
    assert!(matches!(
        open_rt(db.clone(), st.clone(), TestObserver::new()),
        Err(FfiError::InvalidState { .. })
    ));

    let dev = dev_row(id(0x32), id(0x31), pk(0x31), "Migrated");
    assert_eq!(ingest_json(&w, FfiMigrationTable::Devices, &[dev], &c), 1);
    assert_eq!(
        w.finalize("fp-ffi".into(), None, Arc::clone(&c)).unwrap(),
        None
    );
    assert!(matches!(
        w.ingest_json_batch(FfiMigrationTable::Devices, "[]".into(), c),
        Err(FfiError::InvalidState { .. })
    ));
    assert_eq!(
        read_migration_fingerprint_at_path(db.clone(), st.clone())
            .unwrap()
            .as_deref(),
        Some("fp-ffi")
    );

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
