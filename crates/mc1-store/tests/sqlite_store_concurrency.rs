#![forbid(unsafe_code)]

use mc1_store::db::{SqliteStore, StoragePaths, WalCheckpointMode, pool::checkpoint_wal};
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
        .with_write(|conn| checkpoint_wal(conn, WalCheckpointMode::Passive))
        .expect("passive checkpoint after with_read_tx");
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
        .with_write(|conn| checkpoint_wal(conn, WalCheckpointMode::Passive))
        .expect("passive checkpoint after dropped raw BEGIN");
    assert_eq!(report_after_err.busy, 0);

    let final_count: i64 = store
        .with_read(|conn| Ok(conn.query_row("SELECT COUNT(*) FROM store_meta;", [], |r| r.get(0))?))
        .expect("final read");
    assert_eq!(final_count, 2);
}

#[test]
fn prepare_for_background_times_out_then_succeeds_after_reader_exits() {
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

#[test]
fn multi_workload_ro_pool_saturation_stress() {
    use mc1_store::BackupError;
    use mc1_store::backup::export::{ExportMetadata, export_backup};
    use rusqlite::params;
    use std::io;
    use std::sync::atomic::AtomicUsize;

    let dir = tempdir().expect("tempdir");
    let store =
        Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).expect("open store"));
    let id = |tag: u8, seq: u32| -> [u8; 16] {
        let mut b = [0u8; 16];
        b[0] = tag;
        b[6] = 0x40;
        b[8] = 0x80;
        b[12..16].copy_from_slice(&seq.to_be_bytes());
        b
    };
    let rid = id(1, 1);
    let dm_cid = id(2, 0);

    store
        .with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO radios (radio_id, public_key, node_name, firmware_version,
                 firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels,
                 frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power,
                 latitude, longitude, manual_add_contacts, multi_acks, telemetry_mode_base,
                 telemetry_mode_loc, telemetry_mode_env, advert_location_policy)
                 VALUES (?1,?2,'StressRadio',14,'1.19','MC','2026',300,8,915000,250000,10,5,20,20,
                         0.0,0.0,0,2,2,0,0,0);",
                params![&rid[..], &[0x11u8; 32][..]],
            )?;
            tx.execute(
                "INSERT INTO local_radio_state (radio_id, pairing_state, ble_pin, last_connected_ms, last_contact_sync_secs)
                 VALUES (?1,'paired',0,100000,0);",
                params![&rid[..]],
            )?;
            tx.execute(
                "INSERT INTO channels (id, radio_id, name, secret, canonical_secret, kind, unread_count)
                 VALUES (?1,?2,'Ops',?3,?3,'private',0);",
                params![&id(3, 0)[..], &rid[..], &[0x55u8; 16][..]],
            )?;
            Ok(())
        })
        .expect("seed radio and channel");
    let ch_id = id(3, 0);

    let stop = Arc::new(AtomicBool::new(false));
    let reader_ops = Arc::new(AtomicUsize::new(0));
    let export_ok = Arc::new(AtomicUsize::new(0));
    let export_cancelled = Arc::new(AtomicUsize::new(0));
    let bg_ok = Arc::new(AtomicUsize::new(0));
    let bg_timeout = Arc::new(AtomicUsize::new(0));
    let started = Instant::now();

    let writer_store = Arc::clone(&store);
    let writer = thread::spawn(move || {
        writer_store
            .with_write_tx(|tx| {
                let mut ins_c = tx.prepare(
                    "INSERT INTO contacts (id, radio_id, public_key, name, type_raw_value, flags,
                     out_path_length, out_path, last_advert_timestamp, latitude, longitude,
                     rf_last_modified_secs, is_blocked, unread_count)
                     VALUES (?1,?2,?3,?4,1,0,255,X'',0,0.0,0.0,0,0,0);",
                )?;
                for i in 0u32..256 {
                    let mut pk = [0u8; 32];
                    pk[0..4].copy_from_slice(&i.to_be_bytes());
                    ins_c.execute(params![&id(2, i)[..], &rid[..], &pk[..], format!("Peer-{i}")])?;
                }
                let mut ins_m = tx.prepare(
                    "INSERT INTO messages (admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp,
                     created_at_ms, sort_date_ms, direction_raw_value, status, text_type_raw_value,
                     path_length, deduplication_key)
                     VALUES (?6,?1,?2,?3,?4,?5,?6,?7,?7,0,'received',0,0,?8);",
                )?;
                for i in 0u32..400 {
                    let ts = 1_000 + i;
                    let (cid, ch) = if i % 2 == 0 {
                        (Some(&dm_cid[..]), None)
                    } else {
                        (None, Some(&ch_id[..]))
                    };
                    ins_m.execute(params![
                        &id(4, i)[..],
                        &rid[..],
                        cid,
                        ch,
                        format!("stress beacon dispatch {i}"),
                        ts,
                        i64::from(ts) * 1_000,
                        format!("stress-dk-{i}"),
                    ])?;
                }
                Ok(())
            })
            .expect("batch write 256 contacts + 400 messages");

        for round in 0u32..8 {
            writer_store
                .with_write_tx(|tx| {
                    for j in 0u32..25 {
                        let seq = 10_000 + round * 100 + j;
                        let ts = 2_000 + seq;
                        tx.execute(
                            "INSERT INTO messages (admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp,
                             created_at_ms, sort_date_ms, direction_raw_value, status, text_type_raw_value,
                             path_length, deduplication_key)
                             VALUES (?4,?1,?2,NULL,?6,?3,?4,?5,?5,0,'received',0,0,?7);",
                            params![
                                &id(5, seq)[..],
                                &rid[..],
                                format!("incremental beacon round {round} msg {j}"),
                                ts,
                                i64::from(ts) * 1_000,
                                &ch_id[..],
                                format!("stress-inc-{seq}"),
                            ],
                        )?;
                    }
                    Ok(())
                })
                .expect("incremental batch write");
            thread::sleep(Duration::from_millis(5));
        }
    });

    let mut readers = Vec::with_capacity(8);
    for t in 0usize..8 {
        let r_store = Arc::clone(&store);
        let r_stop = Arc::clone(&stop);
        let r_ops = Arc::clone(&reader_ops);
        readers.push(thread::spawn(move || {
            let cancel = AtomicBool::new(false);
            let mut local = 0usize;
            while !r_stop.load(Ordering::Acquire) || local < 8 {
                match (t + local) % 4 {
                    0 => {
                        let _ = r_store
                            .search_conversation_page(
                                rid,
                                mc1_store::store::message_search::SearchConversationTarget::Channel {
                                    channel_id: ch_id,
                                },
                                &mc1_store::store::message_search::MessageSearchFilter {
                                    raw_query: "beacon".to_owned(),
                                    ..Default::default()
                                },
                                None,
                                50,
                                &cancel,
                            )
                            .expect("channel fts5 search");
                    }
                    1 => {
                        let _ = r_store
                            .search_conversation_page(
                                rid,
                                mc1_store::store::message_search::SearchConversationTarget::Direct {
                                    contact_id: dm_cid,
                                },
                                &mc1_store::store::message_search::MessageSearchFilter {
                                    raw_query: "dispatch".to_owned(),
                                    ..Default::default()
                                },
                                None,
                                50,
                                &cancel,
                            )
                            .expect("dm fts5 search");
                    }
                    2 => {
                        let _ = r_store
                            .fetch_contacts_without_avatars(rid)
                            .expect("contacts read");
                    }
                    _ => {
                        let _ = r_store
                            .fetch_dm_message_window(rid, dm_cid, None, 50)
                            .expect("dm window read");
                    }
                }
                local += 1;
            }
            r_ops.fetch_add(local, Ordering::Relaxed);
        }));
    }

    let e_store = Arc::clone(&store);
    let e_stop = Arc::clone(&stop);
    let e_ok = Arc::clone(&export_ok);
    let e_cancel = Arc::clone(&export_cancelled);
    let exporter = thread::spawn(move || {
        let meta = ExportMetadata {
            export_date: 1_750_000_000.0,
            app_version: "1.0".to_owned(),
            app_build: "1".to_owned(),
            user_defaults: None,
        };
        while !e_stop.load(Ordering::Acquire) || e_ok.load(Ordering::Acquire) == 0 {
            match export_backup(&e_store, io::sink(), &meta, &AtomicBool::new(false)) {
                Ok(_) => {
                    e_ok.fetch_add(1, Ordering::Relaxed);
                }
                Err(BackupError::Cancelled) => {
                    e_cancel.fetch_add(1, Ordering::Relaxed);
                }
                Err(err) => panic!("unexpected export error: {err:?}"),
            }
        }
    });

    let b_store = Arc::clone(&store);
    let b_stop = Arc::clone(&stop);
    let b_ok = Arc::clone(&bg_ok);
    let b_timeout = Arc::clone(&bg_timeout);
    let lifecycle = thread::spawn(move || {
        while !b_stop.load(Ordering::Acquire) {
            match b_store.prepare_for_background(Duration::from_millis(80)) {
                Ok(report) => {
                    assert_eq!(report.busy, 0);
                    b_ok.fetch_add(1, Ordering::Relaxed);
                }
                Err(StorageError::BackgroundDrainTimeout { .. }) => {
                    b_timeout.fetch_add(1, Ordering::Relaxed);
                }
                Err(err) => panic!("unexpected prepare_for_background error: {err:?}"),
            }
            thread::sleep(Duration::from_millis(10));
        }
    });

    writer.join().expect("writer join");
    stop.store(true, Ordering::Release);
    for h in readers {
        h.join().expect("reader join");
    }
    exporter.join().expect("exporter join");
    lifecycle.join().expect("lifecycle join");

    let elapsed = started.elapsed();
    assert!(
        elapsed < Duration::from_secs(30),
        "stress test took too long: {elapsed:?}"
    );
    assert!(reader_ops.load(Ordering::Acquire) >= 64);
    assert!(export_ok.load(Ordering::Acquire) >= 1);
    assert!(
        bg_ok.load(Ordering::Acquire) + bg_timeout.load(Ordering::Acquire) >= 1,
        "expected prepare_for_background witness"
    );

    let final_report = store
        .prepare_for_background(Duration::from_secs(2))
        .expect("final prepare_for_background succeeds when idle");
    assert_eq!(final_report.busy, 0);
    assert_eq!(
        store.fetch_contacts_without_avatars(rid).unwrap().len(),
        256
    );
    assert_eq!(
        store
            .with_read(|conn| Ok(conn.query_row::<i64, _, _>(
                "SELECT COUNT(*) FROM messages WHERE radio_id = ?1;",
                [&rid[..]],
                |r| r.get(0)
            )?))
            .unwrap(),
        600
    );
}
