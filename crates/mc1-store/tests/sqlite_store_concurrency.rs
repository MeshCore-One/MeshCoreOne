#![forbid(unsafe_code)]

use mc1_store::db::{
    RO_POOL_SLOTS, SqliteStore, StoragePaths, WalCheckpointMode, pool::checkpoint_wal,
};
use mc1_store::error::StorageError;
use std::fs;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, mpsc};
use std::thread;
use std::time::{Duration, Instant};
use tempfile::tempdir;

#[test]
fn with_read_does_not_pin_wal_after_return_and_isolates_snapshots() {
    let dir = tempdir().expect("tempdir");
    let store = SqliteStore::open(StoragePaths::with_single_dir(dir.path())).expect("open store");
    store
        .with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO store_meta(key, value) VALUES ('k1', 'v1');",
                [],
            )?;
            Ok(())
        })
        .expect("seed k1");

    store
        .with_read_tx(|tx| {
            let count_before: i64 =
                tx.query_row("SELECT COUNT(*) FROM store_meta;", [], |r| r.get(0))?;
            assert_eq!(count_before, 1);

            store.with_write_tx(|wtx| {
                wtx.execute(
                    "INSERT INTO store_meta(key, value) VALUES ('k2', 'v2');",
                    [],
                )?;
                Ok(())
            })?;

            let count_still: i64 =
                tx.query_row("SELECT COUNT(*) FROM store_meta;", [], |r| r.get(0))?;
            assert_eq!(count_still, 1);
            Ok(())
        })
        .expect("snapshot isolated");

    let report = store
        .with_write(|conn| checkpoint_wal(conn, WalCheckpointMode::Truncate))
        .expect("truncate after with_read_tx");
    assert_eq!(report.busy, 0);

    let err = store.with_read(|conn| {
        conn.execute_batch("BEGIN DEFERRED;")?;
        let _: i64 = conn.query_row("SELECT COUNT(*) FROM store_meta;", [], |r| r.get(0))?;
        Err::<(), _>(StorageError::BackgroundDrainTimeout { active_readers: 0 })
    });
    assert!(matches!(
        err,
        Err(StorageError::BackgroundDrainTimeout { active_readers: 0 })
    ));

    let report_after_err = store
        .with_write(|conn| checkpoint_wal(conn, WalCheckpointMode::Truncate))
        .expect("truncate after dropped raw BEGIN");
    assert_eq!(report_after_err.busy, 0);

    let final_count: i64 = store
        .with_read(|conn| Ok(conn.query_row("SELECT COUNT(*) FROM store_meta;", [], |r| r.get(0))?))
        .expect("final read");
    assert_eq!(final_count, 2);
}

#[test]
fn prepare_for_background_times_out_then_succeeds_after_reader_exits() {
    assert_eq!(RO_POOL_SLOTS, 4);
    let dir = tempdir().expect("tempdir");
    let store =
        Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).expect("open store"));
    let cancel_token = Arc::new(AtomicBool::new(false));
    let _guard = store
        .register_cancel_token(&cancel_token)
        .expect("register token");

    let (entered_tx, entered_rx) = mpsc::channel();
    let (release_tx, release_rx) = mpsc::channel();
    let reader_store = Arc::clone(&store);
    let handle = thread::spawn(move || {
        reader_store
            .with_read(|conn| {
                entered_tx.send(()).expect("signal entered");
                release_rx.recv().expect("wait release");
                let count: i64 =
                    conn.query_row("SELECT COUNT(*) FROM store_meta;", [], |r| r.get(0))?;
                Ok(count)
            })
            .expect("reader finishes")
    });

    entered_rx.recv().expect("reader in slot");
    let started = Instant::now();
    let timeout_err = store.prepare_for_background(Duration::from_millis(40));
    assert!(started.elapsed() < Duration::from_secs(1));
    assert!(matches!(
        timeout_err,
        Err(StorageError::BackgroundDrainTimeout { active_readers: 1 })
    ));
    assert!(cancel_token.load(Ordering::Acquire));

    release_tx.send(()).expect("release reader");
    assert_eq!(handle.join().expect("join"), 0);

    let report = store
        .prepare_for_background(Duration::from_secs(1))
        .expect("background drain succeeds once idle");
    assert_eq!(report.busy, 0);
}

#[test]
fn open_sweeps_orphan_staging_files() {
    let dir = tempdir().expect("tempdir");
    let db_dir = dir.path().join("db");
    let staging_dir = dir.path().join("staging");
    fs::create_dir_all(&db_dir).expect("mkdir db");
    fs::create_dir_all(&staging_dir).expect("mkdir staging");

    let orphans = [
        staging_dir.join("backup-staging-deadbeef.sqlite"),
        staging_dir.join("backup-staging-deadbeef.sqlite-journal"),
        db_dir.join("mc1.sqlite.staging"),
        db_dir.join("mc1.sqlite.staging-wal"),
        db_dir.join("mc1.sqlite.staging-shm"),
    ];
    for p in &orphans {
        fs::write(p, b"stale").expect("write orphan");
    }
    let keep = db_dir.join("keep.txt");
    fs::write(&keep, b"keep").expect("write keep");

    let paths = StoragePaths::new(&db_dir, &staging_dir);
    let store = SqliteStore::open(paths.clone()).expect("open sweeps orphans");
    drop(store);

    for p in &orphans {
        assert!(!p.exists(), "orphan should be removed: {}", p.display());
    }
    assert!(paths.db_path().exists());
    assert!(keep.exists());
}
