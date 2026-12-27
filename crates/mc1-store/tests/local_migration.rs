#![cfg(feature = "apple-swiftdata-migration")]
#![forbid(unsafe_code)]

mod common;
#[path = "common/migration_helpers.rs"]
mod mig;

use flate2::read::DeflateDecoder;
use mc1_store::backup::dto::{NeighborSnapshotEntryDto, TelemetrySnapshotEntryDto};
use mc1_store::backup::export::{ExportMetadata, export_backup};
use mc1_store::db::{
    MIGRATION_COPY_DIR_PREFIX, ROLLBACK_ARCHIVE_PREFIX, SqliteStore, StoragePaths,
};
use mc1_store::error::StorageError;
use mc1_store::migration::{
    ContactAvatarMigrationRow, LocalMigrationWriter, STORE_META_MIGRATION_FINGERPRINT_KEY,
    SWIFT_DISTANT_PAST_MAX_EPOCH_SECS, read_migration_fingerprint,
    read_migration_fingerprint_at_path,
};
use mc1_store::store::messages::{LegacyMessagePreviewBlobs, unpack_ack_codes};
use mc1_store::store::{TextRuleHighlight, TextRuleLookIn, TextRuleMatchKind};
use meshcore::encode_hex_upper;
use mig::*;
use serde_json::Value;
use std::fs;
use std::io::Read;
use std::sync::atomic::AtomicBool;
use tempfile::TempDir;

#[test]
fn lock_stale_wal_non_finite_rejections_and_cancel_cleanup() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let (cancel_off, cancel_on) = (AtomicBool::new(false), AtomicBool::new(true));

    let s = SqliteStore::open(paths.clone()).unwrap();
    assert!(matches!(
        LocalMigrationWriter::create(&paths, 1.0),
        Err(StorageError::StoreAlreadyOpen)
    ));
    s.with_write_tx(|tx| {
        tx.execute(
            "INSERT INTO store_meta(key, value) VALUES ('decoy', 'stale');",
            [],
        )?;
        Ok(())
    })
    .unwrap();
    let (wal, shm) = (
        fs::read(paths.wal_path()).unwrap(),
        fs::read(paths.shm_path()).unwrap(),
    );
    drop(s);
    fs::write(paths.wal_path(), wal).unwrap();
    fs::write(paths.shm_path(), shm).unwrap();

    let mut w = LocalMigrationWriter::create(&paths, 10.0).unwrap();
    assert!(matches!(
        SqliteStore::open(paths.clone()),
        Err(StorageError::StoreAlreadyOpen)
    ));
    assert!(matches!(
        LocalMigrationWriter::create(&paths, f64::NAN),
        Err(StorageError::NonFiniteFloat { field: "now_secs" })
    ));

    let rid = uid(1, 1);
    macro_rules! nf {
        ($e:expr) => {
            assert!(matches!($e, Err(StorageError::NonFiniteFloat { .. })));
        };
    }
    let mut d = device_row(uid(1, 2), rid, vec![0x11; 32]);
    d.latitude = f64::INFINITY;
    nf!(w.ingest_devices_batch(&[d], &cancel_off));
    nf!(w.ingest_contact_avatars_batch(
        &[ContactAvatarMigrationRow {
            public_key_hex: "aa".into(),
            image_data: b"A".to_vec(),
            updated_at: f64::NAN
        }],
        &cancel_off
    ));
    let mut c = contact_row(uid(2, 1), rid, vec![0x21; 32]);
    c.longitude = f64::NEG_INFINITY;
    nf!(w.ingest_contacts_batch(&[c], &cancel_off));
    let mut m = message_row(uid(3, 2), rid, None);
    m.created_at = f64::NAN;
    nf!(w.ingest_messages_batch(&[m], &cancel_off));
    let mut sn = snapshot_row(uid(10, 2), None);
    sn.neighbor_snapshots = Some(vec![NeighborSnapshotEntryDto {
        public_key_prefix: vec![1],
        seconds_ago: 1,
        snr: f64::NAN,
    }]);
    nf!(w.ingest_node_status_snapshots_batch(&[sn], &cancel_off));
    let mut sn2 = snapshot_row(uid(10, 3), None);
    sn2.telemetry_entries = Some(vec![TelemetrySnapshotEntryDto {
        channel: 0,
        entry_type: "v".into(),
        value: f64::INFINITY,
    }]);
    nf!(w.ingest_node_status_snapshots_batch(&[sn2], &cancel_off));
    let mut ps = pending_send_row(uid(14, 1), rid, uid(3, 1));
    ps.ack_deadline = Some(f64::NAN);
    nf!(w.ingest_pending_sends_batch(&[ps], &cancel_off));

    assert!(matches!(
        w.ingest_devices_batch(&[], &cancel_on),
        Err(StorageError::Cancelled)
    ));
    assert!(paths.local_migration_staging_path().exists());
    assert!(matches!(
        w.finalize("v", &cancel_on),
        Err(StorageError::Cancelled)
    ));
    assert!(!paths.local_migration_staging_path().exists());

    let mut w2 = LocalMigrationWriter::create(&paths, 10.0).unwrap();
    assert_eq!(
        w2.ingest_devices_batch(&[], &cancel_off).unwrap()
            + w2.ingest_contacts_batch(&[], &cancel_off).unwrap()
            + w2.ingest_messages_batch(&[], &cancel_off).unwrap(),
        0
    );
    w2.finalize("v2-migrated", &cancel_off).unwrap();
    assert!(!paths.wal_path().exists() && !paths.shm_path().exists());
    let store = SqliteStore::open(paths).unwrap();
    assert_eq!(
        read_migration_fingerprint(&store).unwrap().as_deref(),
        Some("v2-migrated")
    );
    store
        .with_read(|conn| {
            assert_eq!(
                conn.query_row::<String, _, _>("PRAGMA integrity_check;", [], |r| r.get(0))?,
                "ok"
            );
            assert_eq!(
                conn.query_row::<i64, _, _>("SELECT COUNT(*) FROM store_meta;", [], |r| r.get(0))?,
                1
            );
            Ok(())
        })
        .unwrap();
}

#[test]
fn deferred_normalizations_and_prior_db_archive_atomicity() {
    let dir = TempDir::new().unwrap();
    let paths = StoragePaths::new(dir.path().join("db"), dir.path().join("staging"));
    let (cancel_off, cancel_on) = (AtomicBool::new(false), AtomicBool::new(true));
    let archive_names = || -> Vec<String> {
        let mut names: Vec<_> = fs::read_dir(paths.staging_dir())
            .unwrap()
            .filter_map(|e| e.ok()?.file_name().to_str().map(str::to_owned))
            .filter(|n| n.starts_with(ROLLBACK_ARCHIVE_PREFIX))
            .collect();
        names.sort();
        names
    };

    let (dev_a, rid_a, dev_b, rid_b) = (uid(1, 10), uid(1, 11), uid(1, 12), uid(1, 13));
    let mut w1 = LocalMigrationWriter::create(&paths, 1_700_000_000.0).unwrap();
    w1.ingest_devices_batch(
        &[
            device_row(dev_a, rid_a, vec![0xA1; 32]),
            device_row(dev_b, rid_b, vec![0xB1; 32]),
        ],
        &cancel_off,
    )
    .unwrap();
    let mut c_rep = contact_row(uid(2, 1), rid_a, vec![0x21; 32]);
    c_rep.type_raw_value = 2;
    c_rep.unread_count = 7;
    let mut ch = channel_row(uid(6, 1), rid_a, 0);
    ch.region_scope = Some("north".into());
    ch.flood_scope_mode_raw_value = "inherit".into();
    let mut m_out = message_row(uid(3, 1), rid_b, None);
    m_out.channel_index = None;
    m_out.direction_raw_value = 1;
    m_out.deduplication_key = None;
    m_out.created_at = 1_700_000_123.0;
    m_out.sort_date = SWIFT_DISTANT_PAST_MAX_EPOCH_SECS - 1_000.0;
    m_out.text = "OnlyInV1".into();
    let mut m_a = message_row(uid(3, 2), rid_a, None);
    m_a.direction_raw_value = 0;
    m_a.deduplication_key = None;
    w1.ingest_contacts_batch(&[c_rep], &cancel_off).unwrap();
    w1.ingest_channels_batch(&[ch], &cancel_off).unwrap();
    w1.ingest_messages_batch(&[m_out, m_a], &cancel_off)
        .unwrap();
    assert_eq!(
        w1.finalize_with_archive("fp-v1", Some(1_700_000_000), &cancel_off)
            .unwrap(),
        None
    );
    assert!(archive_names().is_empty());

    let s1 = SqliteStore::open(paths.clone()).unwrap();
    s1.with_read(|conn| {
        assert_eq!(
            conn.query_row::<i64, _, _>(
                "SELECT unread_count FROM contacts WHERE id = ?1;",
                [&uid(2, 1)[..]],
                |r| r.get(0)
            )?,
            0
        );
        assert_eq!(
            conn.query_row::<String, _, _>(
                "SELECT flood_scope_mode_raw_value FROM channels WHERE id = ?1;",
                [&uid(6, 1)[..]],
                |r| r.get(0)
            )?,
            "specific"
        );
        let (dk_out, sort): (Option<String>, f64) = conn.query_row(
            "SELECT deduplication_key, sort_date FROM messages WHERE id = ?1;",
            [&uid(3, 1)[..]],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?;
        assert_eq!(
            dk_out.as_deref(),
            Some(
                mc1_codecs::content_based_dedup_key(None, None, Some("Alice"), 100, "OnlyInV1")
                    .as_str()
            )
        );
        assert_eq!(sort, 1_700_000_123.0);
        let dk_in: Option<String> = conn.query_row(
            "SELECT deduplication_key FROM messages WHERE id = ?1;",
            [&uid(3, 2)[..]],
            |r| r.get(0),
        )?;
        assert!(dk_in.is_some());
        Ok(())
    })
    .unwrap();
    drop(s1);

    let w_abort = LocalMigrationWriter::create(&paths, 1_700_000_100.0).unwrap();
    assert!(matches!(
        w_abort.finalize_with_archive("fp-abort", Some(1_700_000_100), &cancel_on),
        Err(StorageError::Cancelled)
    ));
    assert_eq!(
        read_migration_fingerprint_at_path(&paths)
            .unwrap()
            .as_deref(),
        Some("fp-v1")
    );
    assert!(archive_names().is_empty());

    let leaked_create = paths
        .staging_dir()
        .join(format!("{MIGRATION_COPY_DIR_PREFIX}leaked-create"));
    fs::create_dir_all(&leaked_create).unwrap();
    fs::write(leaked_create.join("mc1.sqlite"), b"stale").unwrap();
    let mut w2 = LocalMigrationWriter::create(&paths, 1_700_000_500.0).unwrap();
    assert!(!leaked_create.exists());
    let leaked_archive = paths
        .staging_dir()
        .join(format!("{MIGRATION_COPY_DIR_PREFIX}leaked-archive"));
    fs::create_dir_all(&leaked_archive).unwrap();
    fs::write(leaked_archive.join("mc1.sqlite"), b"stale2").unwrap();
    w2.ingest_devices_batch(
        &[
            device_row(dev_a, rid_a, vec![0xA1; 32]),
            device_row(dev_b, rid_b, vec![0xB1; 32]),
        ],
        &cancel_off,
    )
    .unwrap();
    assert_eq!(
        w2.finalize_with_archive("fp-v2", Some(1_700_000_500), &cancel_off)
            .unwrap()
            .as_deref(),
        Some("mc1-rollback-archive-1700000500")
    );
    assert!(!leaked_archive.exists());
    assert_eq!(archive_names(), vec!["mc1-rollback-archive-1700000500"]);

    let archive_db = paths
        .staging_dir()
        .join("mc1-rollback-archive-1700000500")
        .join("mc1.sqlite");
    let conn = rusqlite::Connection::open(&archive_db).unwrap();
    assert_eq!(
        conn.query_row::<i64, _, _>(
            "SELECT COUNT(*) FROM messages WHERE radio_id = ?1 AND text = 'OnlyInV1';",
            [&rid_b[..]],
            |r| r.get(0)
        )
        .unwrap(),
        1
    );
}

#[test]
fn unredacted_local_migration_preserves_all_20_tables_and_exports_redacted_backup() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);
    let rid = uid(1, 1);
    let mut w = LocalMigrationWriter::create(&paths, 1_000.0).unwrap();
    assert_eq!(
        w.ingest_devices_batch(&[device_row(uid(1, 10), rid, vec![0x11; 32])], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_contact_avatars_batch(
            &[ContactAvatarMigrationRow {
                public_key_hex: encode_hex_upper(&[0x21; 32]),
                image_data: b"AV21".to_vec(),
                updated_at: 50.0
            }],
            &cancel
        )
        .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_contacts_batch(&[contact_row(uid(2, 1), rid, vec![0x21; 32])], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_channels_batch(&[channel_row(uid(6, 1), rid, 0)], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_messages_batch(&[message_row(uid(3, 1), rid, Some(uid(2, 1)))], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_message_repeats_batch(&[repeat_row(uid(4, 1), uid(3, 1))], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_reactions_batch(&[reaction_row(uid(5, 1), uid(3, 1), rid)], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_remote_node_sessions_batch(
            &[session_row(uid(7, 1), rid, vec![0x51; 32])],
            &cancel
        )
        .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_room_messages_batch(&[room_msg_row(uid(8, 1), uid(7, 1))], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_saved_trace_paths_batch(&[trace_path_row(uid(9, 1), rid)], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_trace_path_runs_batch(&[trace_run_row(uid(9, 2), Some(uid(9, 1)))], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_blocked_channel_senders_batch(&[blocked_sender_row(uid(10, 1), rid)], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_node_status_snapshots_batch(&[snapshot_row(uid(10, 2), Some(rid))], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_discovered_nodes_batch(
            &[discovered_node_row(uid(10, 3), rid, vec![0x61; 32])],
            &cancel
        )
        .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_rx_log_entries_batch(&[rx_log_row(uid(11, 1), rid)], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_debug_log_entries_batch(&[debug_log_row(uid(12, 1))], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_link_preview_data_batch(&[link_preview_row("https://example.com")], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_pending_radio_erases_batch(&[pending_erase_row(rid, uid(1, 10))], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_pending_sends_batch(&[pending_send_row(uid(14, 1), rid, uid(3, 1))], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_recently_blocked_messages_batch(&[recently_blocked_row(uid(15, 1), rid)], &cancel)
            .unwrap(),
        1
    );
    w.finalize("swiftdata-v13-abc", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    assert_eq!(
        read_migration_fingerprint(&store).unwrap().as_deref(),
        Some("swiftdata-v13-abc")
    );
    store
        .with_read(|conn| {
            assert_eq!(
                conn.query_row::<i64, _, _>("SELECT COUNT(*) FROM radio_endpoints;", [], |r| r
                    .get(0))?,
                2,
                "radio_endpoints"
            );
            for tbl in [
                "radios",
                "radio_regions",
                "contact_avatars",
                "contacts",
                "channels",
                "messages",
                "message_repeats",
                "reactions",
                "remote_node_sessions",
                "room_messages",
                "saved_trace_paths",
                "trace_path_runs",
                "blocked_channel_senders",
                "node_status_snapshots",
                "discovered_nodes",
                "rx_log_entries",
                "debug_log_entries",
                "link_preview_data",
                "pending_radio_erases",
                "pending_sends",
                "recently_blocked_messages",
            ] {
                assert_eq!(
                    conn.query_row::<i64, _, _>(
                        &format!("SELECT COUNT(*) FROM {tbl};"),
                        [],
                        |r| r.get(0)
                    )?,
                    1,
                    "{tbl}"
                );
            }
            let ack_blob: Vec<u8> = conn.query_row(
                "SELECT ack_codes FROM pending_sends WHERE id = ?1;",
                [&uid(14, 1)[..]],
                |r| r.get(0),
            )?;
            assert_eq!(
                unpack_ack_codes(&ack_blob).unwrap(),
                vec![vec![1, 2, 3, 4], vec![5, 6, 7, 8]]
            );
            let (img, ico): (Option<Vec<u8>>, Option<Vec<u8>>) = conn.query_row(
                "SELECT image_data, icon_data FROM legacy_message_preview_blobs WHERE message_id = ?1;",
                [&uid(3, 1)[..]],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )?;
            assert_eq!(img.as_deref(), Some(&b"IMG"[..]));
            assert_eq!(ico.as_deref(), Some(&b"ICO"[..]));
            let flags: i64 = conn.query_row(
                "SELECT flags FROM contacts WHERE id = ?1;",
                [&uid(2, 1)[..]],
                |r| r.get(0),
            )?;
            assert_eq!(flags & i64::from(meshcore::ContactFlags::FAVORITE.0), 1);
            assert!(matches!(
                conn.prepare("PRAGMA foreign_key_check;")?
                    .query_row([], |r| r.get::<_, String>(0)),
                Err(rusqlite::Error::QueryReturnedNoRows)
            ));
            assert_eq!(
                conn.query_row::<String, _, _>(
                    "SELECT key FROM store_meta WHERE key = ?1;",
                    [STORE_META_MIGRATION_FINGERPRINT_KEY],
                    |r| r.get(0)
                )?,
                STORE_META_MIGRATION_FINGERPRINT_KEY
            );
            Ok(())
        })
        .unwrap();

    let meta = ExportMetadata {
        export_date: 2_000.0,
        app_version: "1.0".into(),
        app_build: "1".into(),
        user_defaults: None,
    };
    let mut erasing_out = Vec::new();
    let erasing_exp = export_backup(&store, &mut erasing_out, &meta, &cancel).unwrap();
    assert_eq!(erasing_exp.version, 1);
    assert_eq!(erasing_exp.manifest.device_count, 0);

    store.cancel_radio_erase(rid).unwrap();
    let (mut out, mut raw) = (Vec::new(), Vec::new());
    export_backup(&store, &mut out, &meta, &cancel).unwrap();
    DeflateDecoder::new(out.as_slice())
        .read_to_end(&mut raw)
        .unwrap();
    let env: Value = serde_json::from_slice(&raw).unwrap();
    assert_eq!(env["version"], 2);
    assert_eq!(env["devices"][0]["blePin"], 0);
    assert!(env["messages"][0]["linkPreviewImageData"].is_null());

    let reimport_tmp = TempDir::new().unwrap();
    let backup_file = reimport_tmp.path().join("migrated.mc1backup");
    fs::write(&backup_file, &out).unwrap();
    let reimport_store = SqliteStore::open(StoragePaths::with_single_dir(
        reimport_tmp.path().join("db"),
    ))
    .unwrap();
    let staged = mc1_store::backup::stage::stage_backup(
        mc1_store::backup::stage::BackupSource::Path(backup_file),
        reimport_tmp.path(),
        &cancel,
    )
    .unwrap();
    assert_eq!(staged.version, 2);
    let import_res = mc1_store::backup::commit::commit_staged_backup(
        &reimport_store,
        staged,
        2_100,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(import_res.restored_devices.len(), 1);
    let imp_rid = import_res.restored_devices[0].radio_id;
    assert_eq!(imp_rid, rid);

    reimport_store
        .with_read(|conn| {
            let (ble_pin, freq, client_repeat, preset): (i64, i64, i64, Option<String>) = conn
                .query_row(
                    "SELECT ble_pin, frequency, client_repeat, applied_radio_preset_id FROM radios WHERE radio_id = ?1;",
                    [&imp_rid[..]],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
                )?;
            assert_eq!((ble_pin, freq, client_repeat, preset), (0, 915_000, 0, None));
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT COUNT(*) FROM radio_endpoints WHERE radio_id = ?1 AND transport_kind = 'bluetooth';",
                    [&imp_rid[..]],
                    |r| r.get(0),
                )?,
                0
            );
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT COUNT(*) FROM radio_endpoints WHERE radio_id = ?1 AND transport_kind = 'wifi';",
                    [&imp_rid[..]],
                    |r| r.get(0),
                )?,
                1
            );

            let (name, flags, blocked, muted, pinned, nick): (
                String,
                i64,
                i64,
                i64,
                i64,
                Option<String>,
            ) = conn.query_row(
                "SELECT name, flags, is_blocked, is_muted, is_pinned, nickname FROM contacts WHERE id = ?1;",
                [&uid(2, 1)[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?)),
            )?;
            let (ocv, custom_ocv, fw, out_len, lat, lon, last_heard): (
                Option<String>,
                Option<String>,
                Option<String>,
                i64,
                f64,
                f64,
                i64,
            ) = conn.query_row(
                "SELECT ocv_preset, custom_ocv_array_string, my_node_firmware_version, out_path_length, latitude, longitude, last_heard_timestamp FROM contacts WHERE id = ?1;",
                [&uid(2, 1)[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?)),
            )?;
            assert_eq!(name, "Peer");
            assert_eq!(flags & i64::from(meshcore::ContactFlags::FAVORITE.0), 1);
            assert_eq!((blocked, muted, pinned), (0, 0, 1));
            assert_eq!(nick.as_deref(), Some("Nick"));
            assert_eq!(ocv.as_deref(), Some("p"));
            assert_eq!(custom_ocv, None);
            assert_eq!(fw.as_deref(), Some("1.2"));
            assert_eq!((out_len, lat, lon, last_heard), (0, 37.0, -122.0, 10));
            let avatar: Vec<u8> = conn.query_row(
                "SELECT image_data FROM contact_avatars WHERE public_key = ?1;",
                [&[0x21u8; 32][..]],
                |r| r.get(0),
            )?;
            assert_eq!(avatar, b"AV21");

            let (ch_name, ch_idx, ch_secret, ch_enabled, ch_region, ch_mode): (String, i64, Vec<u8>, i64, Option<String>, String) = conn.query_row(
                "SELECT name, channel_index, secret, is_enabled, region_scope, flood_scope_mode_raw_value FROM channels WHERE radio_id = ?1 AND channel_index = 0;",
                [&imp_rid[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?)),
            )?;
            assert_eq!(ch_name, "Ch0");
            assert_eq!(ch_idx, 0);
            assert_eq!(ch_secret, vec![0xAA; 16]);
            assert_eq!(ch_enabled, 1);
            assert_eq!(ch_region.as_deref(), Some("bay"));
            assert_eq!(ch_mode, "specific");

            let (msg_text, lp_url, lp_title, route_type, sender_name): (String, Option<String>, Option<String>, Option<i64>, Option<String>) = conn.query_row(
                "SELECT text, link_preview_url, link_preview_title, route_type_raw_value, sender_node_name FROM messages WHERE id = ?1;",
                [&uid(3, 1)[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
            )?;
            assert_eq!(msg_text, "hello");
            assert_eq!(lp_url.as_deref(), Some("https://example.com"));
            assert_eq!(lp_title.as_deref(), Some("Ex"));
            assert_eq!(route_type, Some(1));
            assert_eq!(sender_name.as_deref(), Some("Alice"));
            assert_eq!(
                conn.query_row::<i64, _, _>("SELECT COUNT(*) FROM legacy_message_preview_blobs;", [], |r| r.get(0))?,
                0
            );

            let (rx_emoji, rx_sender, rx_hash, rx_raw): (String, String, String, String) = conn.query_row(
                "SELECT emoji, sender_name, message_hash, raw_text FROM reactions WHERE id = ?1;",
                [&uid(5, 1)[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )?;
            assert_eq!((rx_emoji.as_str(), rx_sender.as_str(), rx_hash.as_str(), rx_raw.as_str()), ("👍", "Alice", "abcd", "raw"));

            let (s_name, s_role, s_perm, s_batt, s_pin): (String, i64, i64, Option<i64>, i64) = conn.query_row(
                "SELECT name, role_raw_value, permission_level_raw_value, last_battery_millivolts, is_pinned FROM remote_node_sessions WHERE id = ?1;",
                [&uid(7, 1)[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
            )?;
            assert_eq!((s_name.as_str(), s_role, s_perm, s_batt, s_pin), ("Room", 2, 2, Some(4100), 1));

            let (rm_author, rm_text, rm_dk, rm_ack): (Option<String>, String, String, Option<i64>) = conn.query_row(
                "SELECT author_name, text, deduplication_key, ack_code FROM room_messages WHERE id = ?1;",
                [&uid(8, 1)[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )?;
            assert_eq!((rm_author.as_deref(), rm_text.as_str(), rm_dk.as_str(), rm_ack), (Some("Bob"), "room hi", "rdk-1", Some(77)));

            let (tp_name, tp_bytes, tp_hs): (String, Vec<u8>, i64) = conn.query_row(
                "SELECT name, path_bytes, hash_size FROM saved_trace_paths WHERE id = ?1;",
                [&uid(9, 1)[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )?;
            assert_eq!((tp_name.as_str(), tp_bytes.as_slice(), tp_hs), ("Loop", &[1, 2][..], 1));
            let (run_ok, run_rtt, run_hops, run_end): (i64, i64, Vec<u8>, Option<f64>) = conn.query_row(
                "SELECT success, round_trip_ms, hops_data, end_snr FROM trace_path_runs WHERE id = ?1;",
                [&uid(9, 2)[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )?;
            assert_eq!((run_ok, run_rtt, run_end), (1, 88, None));
            let hops: Vec<f64> = serde_json::from_slice(&run_hops).unwrap();
            assert_eq!(hops, vec![1.5, -2.5]);

            let (bs_name, bs_date): (String, f64) = conn.query_row(
                "SELECT name, date_blocked FROM blocked_channel_senders WHERE id = ?1;",
                [&uid(10, 1)[..]],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )?;
            assert_eq!((bs_name.as_str(), bs_date), ("Troll", 500.0));
            Ok(())
        })
        .unwrap();
}

#[test]
fn duplicate_natural_key_ingestion_cleans_superseded_text_rules_without_orphans() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);
    let rid = uid(1, 1);

    let mut w = LocalMigrationWriter::create(&paths, 1_000.0).unwrap();
    w.ingest_devices_batch(&[device_row(uid(1, 10), rid, vec![0x11; 32])], &cancel)
        .unwrap();

    let mut c1 = contact_row(uid(2, 1), rid, vec![0x21; 32]);
    c1.text_rules_override = "off".to_owned();
    let mut c2 = contact_row(uid(2, 2), rid, vec![0x21; 32]);
    c2.name = "PeerUpdated".to_owned();
    c2.text_rules_override = "on".to_owned();
    let mut c3 = contact_row(uid(2, 3), rid, vec![0x22; 32]);
    c3.text_rules_override = "off".to_owned();
    let mut c4 = contact_row(uid(2, 4), rid, vec![0x22; 32]);
    c4.text_rules_override = "on".to_owned();
    w.ingest_contacts_batch(&[c1, c2, c3, c4], &cancel).unwrap();

    let mut ch1 = channel_row(uid(6, 1), rid, 1);
    ch1.text_rules_override = "off".to_owned();
    let mut ch2 = channel_row(uid(6, 2), rid, 1);
    ch2.name = "Ch1Updated".to_owned();
    ch2.text_rules_override = "on".to_owned();
    let mut ch3 = channel_row(uid(6, 3), rid, 2);
    ch3.text_rules_override = "off".to_owned();
    let mut ch4 = channel_row(uid(6, 4), rid, 2);
    ch4.text_rules_override = "on".to_owned();
    w.ingest_channels_batch(&[ch1, ch2, ch3, ch4], &cancel)
        .unwrap();

    let mut s1 = session_row(uid(7, 1), rid, vec![0x51; 32]);
    s1.text_rules_override = "off".to_owned();
    let mut s2 = session_row(uid(7, 2), rid, vec![0x51; 32]);
    s2.name = "RoomUpdated".to_owned();
    s2.text_rules_override = "on".to_owned();
    let mut s3 = session_row(uid(7, 3), rid, vec![0x52; 32]);
    s3.text_rules_override = "off".to_owned();
    let mut s4 = session_row(uid(7, 4), rid, vec![0x52; 32]);
    s4.text_rules_override = "on".to_owned();
    w.ingest_remote_node_sessions_batch(&[s1, s2, s3, s4], &cancel)
        .unwrap();
    w.ingest_room_messages_batch(&[room_msg_row(uid(8, 1), uid(7, 1))], &cancel)
        .unwrap();

    w.finalize("fp-dups", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    store
        .with_read(|conn| {
            assert_eq!(
                conn.query_row::<i64, _, _>("SELECT COUNT(*) FROM contacts;", [], |r| r.get(0))?,
                2
            );
            assert_eq!(
                conn.query_row::<i64, _, _>("SELECT COUNT(*) FROM channels;", [], |r| r.get(0))?,
                2
            );
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT COUNT(*) FROM remote_node_sessions;",
                    [],
                    |r| r.get(0)
                )?,
                2
            );
            assert_eq!(
                conn.query_row::<i64, _, _>("SELECT COUNT(*) FROM room_messages;", [], |r| r
                    .get(0))?,
                1
            );

            let c2_ovr: Option<String> = conn.query_row(
                "SELECT text_rules_override FROM contacts WHERE id = ?1;",
                [&uid(2, 2)[..]],
                |r| r.get(0),
            )?;
            assert_eq!(c2_ovr.as_deref(), Some("on"));

            let ch2_ovr: Option<String> = conn.query_row(
                "SELECT text_rules_override FROM channels WHERE id = ?1;",
                [&uid(6, 2)[..]],
                |r| r.get(0),
            )?;
            assert_eq!(ch2_ovr.as_deref(), Some("on"));

            let (s1_name, s1_ovr): (String, Option<String>) = conn.query_row(
                "SELECT name, text_rules_override
                 FROM remote_node_sessions WHERE id = ?1;",
                [&uid(7, 1)[..]],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )?;
            assert_eq!(
                (s1_name.as_str(), s1_ovr.as_deref()),
                ("RoomUpdated", Some("on"))
            );
            Ok(())
        })
        .unwrap();
}

#[test]
fn finalize_enforces_foreign_keys_regardless_of_batch_order() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);
    let rid = uid(1, 1);

    let mut w = LocalMigrationWriter::create(&paths, 1_000.0).unwrap();
    w.ingest_reactions_batch(&[reaction_row(uid(5, 1), uid(3, 1), rid)], &cancel)
        .unwrap();
    w.ingest_room_messages_batch(&[room_msg_row(uid(8, 1), uid(7, 1))], &cancel)
        .unwrap();
    w.ingest_messages_batch(&[message_row(uid(3, 1), rid, None)], &cancel)
        .unwrap();
    w.ingest_remote_node_sessions_batch(&[session_row(uid(7, 1), rid, vec![0x51; 32])], &cancel)
        .unwrap();
    w.ingest_devices_batch(&[device_row(uid(1, 10), rid, vec![0x11; 32])], &cancel)
        .unwrap();
    w.finalize("order-independent", &cancel).unwrap();

    let tmp_orphans = TempDir::new().unwrap();
    let paths_orphans = StoragePaths::with_single_dir(tmp_orphans.path());
    let mut w_orphans = LocalMigrationWriter::create(&paths_orphans, 1_000.0).unwrap();
    let (cid, valid_mid, missing_mid, orphan_rid) = (uid(2, 1), uid(3, 1), uid(3, 99), uid(1, 99));
    let (valid_sid, missing_sid, valid_tp, missing_tp) =
        (uid(7, 1), uid(7, 99), uid(9, 1), uid(9, 99));
    w_orphans
        .ingest_devices_batch(&[device_row(uid(1, 10), rid, vec![0x11; 32])], &cancel)
        .unwrap();
    w_orphans
        .ingest_contacts_batch(&[contact_row(cid, rid, vec![0x21; 32])], &cancel)
        .unwrap();
    let mut dm_valid = message_row(valid_mid, rid, Some(cid));
    dm_valid.channel_index = None;
    dm_valid.text = "Migrated DM beacon".into();
    let orphan_radio_msg = message_row(uid(3, 98), orphan_rid, None);
    w_orphans
        .ingest_messages_batch(&[dm_valid, orphan_radio_msg], &cancel)
        .unwrap();
    {
        let staging =
            rusqlite::Connection::open(paths_orphans.local_migration_staging_path()).unwrap();
        let has_fts: i64 = staging
            .query_row(
                "SELECT COUNT(*) FROM sqlite_master WHERE name = 'messages_fts';",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(has_fts, 0);
    }
    w_orphans
        .ingest_message_repeats_batch(
            &[
                repeat_row(uid(4, 1), valid_mid),
                repeat_row(uid(4, 2), missing_mid),
            ],
            &cancel,
        )
        .unwrap();
    w_orphans
        .ingest_reactions_batch(
            &[
                reaction_row(uid(5, 1), valid_mid, rid),
                reaction_row(uid(5, 2), missing_mid, rid),
            ],
            &cancel,
        )
        .unwrap();
    let mut room_srv = session_row(valid_sid, rid, vec![0x51; 32]);
    room_srv.role_raw_value = 3;
    w_orphans
        .ingest_remote_node_sessions_batch(&[room_srv], &cancel)
        .unwrap();
    let mut valid_rm = room_msg_row(uid(8, 1), valid_sid);
    valid_rm.author_name = None;
    valid_rm.author_key_prefix = vec![0xCA, 0xFE, 0xBA, 0xBE];
    valid_rm.text = "Migrated room dispatch".into();
    w_orphans
        .ingest_room_messages_batch(&[valid_rm, room_msg_row(uid(8, 2), missing_sid)], &cancel)
        .unwrap();
    w_orphans
        .ingest_saved_trace_paths_batch(&[trace_path_row(valid_tp, rid)], &cancel)
        .unwrap();
    w_orphans
        .ingest_trace_path_runs_batch(
            &[
                trace_run_row(uid(10, 1), Some(valid_tp)),
                trace_run_row(uid(10, 2), Some(missing_tp)),
            ],
            &cancel,
        )
        .unwrap();
    w_orphans.finalize("orphan-pruned", &cancel).unwrap();

    let store = SqliteStore::open(paths_orphans).unwrap();
    assert_eq!(store.fetch_message_repeats(valid_mid).unwrap().len(), 1);
    assert_eq!(store.fetch_message_repeats(missing_mid).unwrap().len(), 0);
    assert_eq!(store.fetch_reactions(valid_mid, 10).unwrap().len(), 1);
    assert_eq!(store.fetch_reactions(missing_mid, 10).unwrap().len(), 0);
    assert_eq!(
        store
            .fetch_legacy_message_preview_blobs(rid, valid_mid)
            .unwrap(),
        Some(LegacyMessagePreviewBlobs {
            image_data: Some(b"IMG".to_vec()),
            icon_data: Some(b"ICO".to_vec()),
        })
    );
    assert!(
        store
            .fetch_legacy_message_preview_blobs(orphan_rid, uid(3, 98))
            .unwrap()
            .is_none()
    );
    assert_eq!(
        store
            .fetch_room_messages(valid_sid, None, None)
            .unwrap()
            .len(),
        1
    );
    assert_eq!(
        store
            .fetch_saved_trace_path(valid_tp)
            .unwrap()
            .unwrap()
            .runs
            .len(),
        1
    );
    assert_eq!(
        store
            .search_direct_messages(rid, cid, "Migrated DM", false, 20, &cancel)
            .unwrap()[0]
            .id,
        valid_mid
    );
    assert_eq!(
        store
            .search_room_messages(rid, valid_sid, "cafebabe", false, 20, &cancel)
            .unwrap()[0]
            .id,
        uid(8, 1)
    );
    store
        .with_read(|conn| {
            let mut fk = conn.prepare("PRAGMA foreign_key_check;")?;
            assert_eq!(fk.query_map([], |_| Ok(()))?.count(), 0);
            for (tbl, exp) in [
                ("message_repeats", 1i64),
                ("legacy_message_preview_blobs", 1),
                ("reactions", 1),
                ("room_messages", 1),
                ("trace_path_runs", 1),
            ] {
                let n: i64 =
                    conn.query_row(&format!("SELECT COUNT(*) FROM {tbl};"), [], |r| r.get(0))?;
                assert_eq!(n, exp, "{tbl}");
            }
            Ok(())
        })
        .unwrap();
    store
        .with_write(|conn| {
            conn.execute_batch(
                "INSERT INTO messages_fts(messages_fts, rank) VALUES('integrity-check', 1);
                 INSERT INTO room_messages_fts(room_messages_fts, rank) VALUES('integrity-check', 1);",
            )?;
            Ok(())
        })
        .unwrap();
}

#[test]
fn finalize_prunes_dangling_pending_sends_missing_either_parent() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);
    let rid = uid(1, 1);
    let missing_rid = uid(1, 99);
    let valid_mid = uid(3, 1);
    let missing_mid = uid(3, 99);

    let mut w = LocalMigrationWriter::create(&paths, 1_000.0).unwrap();
    w.ingest_devices_batch(&[device_row(uid(1, 10), rid, vec![0x11; 32])], &cancel)
        .unwrap();
    w.ingest_messages_batch(&[message_row(valid_mid, rid, None)], &cancel)
        .unwrap();
    let ingested = w
        .ingest_pending_sends_batch(
            &[
                pending_send_row(uid(16, 1), rid, valid_mid),
                pending_send_row(uid(16, 2), rid, missing_mid),
                pending_send_row(uid(16, 3), missing_rid, valid_mid),
            ],
            &cancel,
        )
        .unwrap();
    assert_eq!(ingested, 3);

    w.finalize("prune-dangling-pending-sends", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let kept = store.fetch_pending_sends(rid).unwrap();
    assert_eq!(kept.len(), 1);
    assert_eq!(kept[0].id, uid(16, 1));
    assert_eq!(kept[0].message_id, valid_mid);
    store
        .with_read(|conn| {
            let total: i64 =
                conn.query_row("SELECT COUNT(*) FROM pending_sends;", [], |r| r.get(0))?;
            assert_eq!(total, 1);
            let mut fk = conn.prepare("PRAGMA foreign_key_check;")?;
            assert_eq!(fk.query_map([], |_| Ok(()))?.count(), 0);
            Ok(())
        })
        .unwrap();
}

#[test]
fn archive_prior_db_captures_uncheckpointed_wal_rows_via_vacuum_into() {
    let dir = TempDir::new().unwrap();
    let paths = StoragePaths::new(dir.path().join("db"), dir.path().join("staging"));
    let cancel = AtomicBool::new(false);
    let (dev_id, rid) = (uid(90, 1), uid(90, 2));

    let mut w1 = LocalMigrationWriter::create(&paths, 1_700_000_000.0).unwrap();
    w1.ingest_devices_batch(&[device_row(dev_id, rid, vec![0x91; 32])], &cancel)
        .unwrap();
    w1.finalize("fp-wal-v1", &cancel).unwrap();

    {
        let conn = rusqlite::Connection::open(paths.db_path()).unwrap();
        conn.execute_batch("PRAGMA journal_mode = WAL; PRAGMA wal_autocheckpoint = 0;")
            .unwrap();
        conn.execute(
            "INSERT INTO store_meta (key, value) VALUES ('wal_only_marker', 'present-in-wal');",
            [],
        )
        .unwrap();
        let wal_bytes = fs::metadata(paths.wal_path()).unwrap().len();
        assert!(
            wal_bytes > 0,
            "positive witness: WAL must hold uncheckpointed frames"
        );
    }

    let mut w2 = LocalMigrationWriter::create(&paths, 1_700_000_500.0).unwrap();
    w2.ingest_devices_batch(&[device_row(dev_id, rid, vec![0x91; 32])], &cancel)
        .unwrap();
    let archive_name = w2
        .finalize_with_archive("fp-wal-v2", Some(1_700_000_500), &cancel)
        .unwrap()
        .expect("archive created");

    let archive_dir = paths.staging_dir().join(&archive_name);
    assert!(archive_dir.join("mc1.sqlite").exists());
    assert!(
        !archive_dir.join("mc1.sqlite-wal").exists(),
        "VACUUM INTO archive must be a single self-contained file without sidecar WAL"
    );

    let archived = rusqlite::Connection::open(archive_dir.join("mc1.sqlite")).unwrap();
    assert_eq!(
        archived
            .query_row::<String, _, _>("PRAGMA integrity_check;", [], |r| r.get(0))
            .unwrap(),
        "ok"
    );
    assert_eq!(
        archived
            .query_row::<String, _, _>(
                "SELECT value FROM store_meta WHERE key = 'wal_only_marker';",
                [],
                |r| r.get(0)
            )
            .unwrap(),
        "present-in-wal"
    );
}

#[test]
fn local_migration_field_level_readbacks_and_sentinels() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);
    let rid = uid(1, 1);
    let avatar_pk = [0xABu8; 32];

    let mut w = LocalMigrationWriter::create(&paths, 1_000.0).unwrap();
    w.ingest_devices_batch(&[device_row(uid(1, 10), rid, vec![0x11; 32])], &cancel)
        .unwrap();
    w.ingest_contact_avatars_batch(
        &[ContactAvatarMigrationRow {
            public_key_hex: encode_hex_upper(&avatar_pk),
            image_data: b"PNGDATA".to_vec(),
            updated_at: 42.5,
        }],
        &cancel,
    )
    .unwrap();

    let mut c_empty_fw = contact_row(uid(2, 1), rid, avatar_pk.to_vec());
    c_empty_fw.out_path_length = -1;
    c_empty_fw.is_my_node = true;
    c_empty_fw.my_node_firmware_version = Some(String::new());
    c_empty_fw.text_rules_override = "off".to_owned();

    let mut c_none_fw = contact_row(uid(2, 2), rid, vec![0xCD; 32]);
    c_none_fw.out_path_length = 3;
    c_none_fw.is_my_node = false;
    c_none_fw.my_node_firmware_version = None;
    c_none_fw.text_rules_override = String::new();
    w.ingest_contacts_batch(&[c_empty_fw, c_none_fw], &cancel)
        .unwrap();

    let mut ch_muted = channel_row(uid(6, 1), rid, 1);
    ch_muted.notification_level = -1;
    ch_muted.legacy_is_muted = Some(true);
    ch_muted.text_rules_override = "on".to_owned();

    let mut ch_unmuted = channel_row(uid(6, 2), rid, 2);
    ch_unmuted.notification_level = -1;
    ch_unmuted.legacy_is_muted = Some(false);
    ch_unmuted.text_rules_override = "inherit".to_owned();
    w.ingest_channels_batch(&[ch_muted, ch_unmuted], &cancel)
        .unwrap();

    let mut s_muted = session_row(uid(7, 1), rid, vec![0x61; 32]);
    s_muted.notification_level = -1;
    s_muted.legacy_is_muted = Some(true);
    s_muted.text_rules_override = "off".to_owned();

    let mut s_unmuted = session_row(uid(7, 2), rid, vec![0x62; 32]);
    s_unmuted.notification_level = -1;
    s_unmuted.legacy_is_muted = None;
    s_unmuted.text_rules_override = String::new();
    w.ingest_remote_node_sessions_batch(&[s_muted, s_unmuted], &cancel)
        .unwrap();

    let mut msgs = Vec::new();
    for (idx, raw_rt) in [-1i64, 0, 1, 2, 3, 4].into_iter().enumerate() {
        let mut m = message_row(uid(3, idx as u16 + 1), rid, Some(uid(2, 1)));
        m.route_type_raw_value = raw_rt;
        if idx == 0 {
            m.link_preview_image_data = Some(b"HERO_IMG".to_vec());
            m.link_preview_icon_data = Some(b"FAV_ICO".to_vec());
        } else {
            m.link_preview_image_data = None;
            m.link_preview_icon_data = None;
        }
        msgs.push(m);
    }
    w.ingest_messages_batch(&msgs, &cancel).unwrap();

    let mut dn = discovered_node_row(uid(10, 3), rid, vec![0x71; 32]);
    dn.out_path_length = -1;
    w.ingest_discovered_nodes_batch(&[dn], &cancel).unwrap();

    let mut blocked = recently_blocked_row(uid(15, 1), rid);
    blocked.body = "🚀alert🔥".to_owned();
    blocked.sender = Some("😀👋alert".to_owned());
    blocked.match_data = serde_json::to_vec(&serde_json::json!({
        "rule": {
            "id": "00000000-0000-0000-0000-000000000099",
            "phrase": "alert",
            "lookIn": "messageOrSender",
            "match": "contains"
        },
        "bodyHighlights": [{ "location": 2, "length": 5 }],
        "senderHighlights": [{ "location": 4, "length": 5 }]
    }))
    .unwrap();
    w.ingest_recently_blocked_messages_batch(&[blocked], &cancel)
        .unwrap();

    w.finalize("fp-sentinels", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let blocked_rows = store.recently_blocked_messages().unwrap();
    assert_eq!(blocked_rows.len(), 1);
    let rb = &blocked_rows[0];
    let rm = rb.rule_match.as_ref().expect("RuleMatch decoded");
    assert_eq!(rm.rule.phrase, "alert");
    assert_eq!(rm.rule.look_in, TextRuleLookIn::MessageOrSender);
    assert_eq!(rm.rule.match_kind, TextRuleMatchKind::Contains);
    assert_eq!(
        rm.body_highlights,
        vec![TextRuleHighlight {
            location: 4,
            length: 5
        }]
    );
    assert_eq!(
        rm.sender_highlights,
        vec![TextRuleHighlight {
            location: 8,
            length: 5
        }]
    );
    let bh = rm.body_highlights[0];
    assert_eq!(
        &rb.body[bh.location as usize..(bh.location + bh.length) as usize],
        "alert"
    );
    let sh = rm.sender_highlights[0];
    assert_eq!(
        &rb.sender.as_deref().unwrap()[sh.location as usize..(sh.location + sh.length) as usize],
        "alert"
    );

    let msg_with_blobs = store
        .fetch_message_summary_by_id(uid(3, 1))
        .unwrap()
        .unwrap();
    assert!(msg_with_blobs.has_legacy_preview_blobs);
    assert_eq!(
        store
            .fetch_legacy_message_preview_blobs(rid, uid(3, 1))
            .unwrap(),
        Some(LegacyMessagePreviewBlobs {
            image_data: Some(b"HERO_IMG".to_vec()),
            icon_data: Some(b"FAV_ICO".to_vec()),
        })
    );
    assert_eq!(
        store
            .fetch_legacy_message_preview_blobs(uid(99, 99), uid(3, 1))
            .unwrap(),
        None
    );

    let msg_without_blobs = store
        .fetch_message_summary_by_id(uid(3, 2))
        .unwrap()
        .unwrap();
    assert!(!msg_without_blobs.has_legacy_preview_blobs);
    assert_eq!(
        store
            .fetch_legacy_message_preview_blobs(rid, uid(3, 2))
            .unwrap(),
        None
    );
    store
        .with_read(|conn| {
            for (idx, expected) in [None, Some(0i64), Some(1), Some(2), Some(3), None]
                .into_iter()
                .enumerate()
            {
                let got: Option<i64> = conn.query_row(
                    "SELECT route_type_raw_value FROM messages WHERE id = ?1;",
                    [&uid(3, idx as u16 + 1)[..]],
                    |r| r.get(0),
                )?;
                assert_eq!(got, expected, "msg idx {idx}");
            }

            let (av_pk, av_data, av_ts): (Vec<u8>, Vec<u8>, f64) = conn.query_row(
                "SELECT public_key, image_data, updated_at FROM contact_avatars WHERE public_key = ?1;",
                [&avatar_pk[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )?;
            assert_eq!(av_pk, avatar_pk);
            assert_eq!(av_data, b"PNGDATA");
            assert_eq!(av_ts, 42.5);

            assert_eq!(
                conn.query_row::<(i64, Option<String>), _, _>(
                    "SELECT out_path_length, my_node_firmware_version FROM contacts WHERE id = ?1;",
                    [&uid(2, 1)[..]],
                    |r| Ok((r.get(0)?, r.get(1)?))
                )?,
                (255, Some(String::new()))
            );
            assert_eq!(
                conn.query_row::<(i64, Option<String>), _, _>(
                    "SELECT out_path_length, my_node_firmware_version FROM contacts WHERE id = ?1;",
                    [&uid(2, 2)[..]],
                    |r| Ok((r.get(0)?, r.get(1)?))
                )?,
                (3, None)
            );
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT out_path_length FROM discovered_nodes WHERE id = ?1;",
                    [&uid(10, 3)[..]],
                    |r| r.get(0)
                )?,
                255
            );

            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT notification_level FROM channels WHERE id = ?1;",
                    [&uid(6, 1)[..]],
                    |r| r.get(0)
                )?,
                0
            );
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT notification_level FROM channels WHERE id = ?1;",
                    [&uid(6, 2)[..]],
                    |r| r.get(0)
                )?,
                2
            );
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT notification_level FROM remote_node_sessions WHERE id = ?1;",
                    [&uid(7, 1)[..]],
                    |r| r.get(0)
                )?,
                0
            );
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT notification_level FROM remote_node_sessions WHERE id = ?1;",
                    [&uid(7, 2)[..]],
                    |r| r.get(0)
                )?,
                2
            );

            for (table, target, expected_ovr) in [
                ("contacts", uid(2, 1), Some("off")),
                ("contacts", uid(2, 2), None),
                ("channels", uid(6, 1), Some("on")),
                ("channels", uid(6, 2), None),
                ("remote_node_sessions", uid(7, 1), Some("off")),
                ("remote_node_sessions", uid(7, 2), None),
            ] {
                let ovr: Option<String> = conn.query_row(
                    &format!("SELECT text_rules_override FROM {table} WHERE id = ?1;"),
                    [&target[..]],
                    |r| r.get(0),
                )?;
                assert_eq!(ovr.as_deref(), expected_ovr, "table {table}");
            }
            Ok(())
        })
        .unwrap();
}

#[test]
fn ingest_message_repeats_preserves_outgoing_identical_path_no_rx_and_dedups_incoming() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);
    let rid = uid(70, 1);
    let out_mid = uid(71, 1);
    let inc_mid = uid(71, 2);

    let mut w = LocalMigrationWriter::create(&paths, 1_700_000_000.0).unwrap();
    w.ingest_devices_batch(&[device_row(uid(70, 2), rid, vec![0x70; 32])], &cancel)
        .unwrap();
    let mut out_msg = message_row(out_mid, rid, None);
    out_msg.direction_raw_value = 1;
    out_msg.heard_repeats = 2;
    let mut inc_msg = message_row(inc_mid, rid, None);
    inc_msg.direction_raw_value = 0;
    inc_msg.heard_repeats = 1;
    w.ingest_messages_batch(&[out_msg, inc_msg], &cancel)
        .unwrap();

    let mk_rep = |id, mid, at| mc1_store::migration::MessageRepeatMigrationRow {
        id,
        message_id: mid,
        received_at: at,
        path_nodes: vec![0xAA, 0xBB],
        path_length: 2,
        snr: Some(4.0),
        rssi: Some(-70),
        rx_log_entry_id: None,
    };
    w.ingest_message_repeats_batch(
        &[
            mk_rep(uid(72, 1), out_mid, 100.5),
            mk_rep(uid(72, 2), out_mid, 101.0),
            mk_rep(uid(72, 3), inc_mid, 101.5),
            mk_rep(uid(72, 4), inc_mid, 102.0),
        ],
        &cancel,
    )
    .unwrap();
    w.finalize("fp-repeats", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    assert_eq!(
        store.fetch_message_repeats(out_mid).unwrap().len(),
        2,
        "outgoing message must preserve multiple identical-path repeats with rx_log_entry_id = None"
    );
    assert_eq!(
        store.fetch_message_repeats(inc_mid).unwrap().len(),
        1,
        "incoming message must deduplicate identical-path repeats with rx_log_entry_id = None"
    );
}

#[test]
fn duplicate_device_key_and_orphan_radio_children_finalize_without_fk_violation() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);

    let shared_pk = vec![0x81; 32];
    let rid_old = uid(80, 1);
    let rid_new = uid(80, 2);
    let rid_orphan = uid(80, 3);
    let shared_dev_id = uid(80, 10);
    let rid_dev_old = uid(80, 4);
    let rid_dev_new = uid(80, 5);

    let mut w = LocalMigrationWriter::create(&paths, 1_700_000_000.0).unwrap();
    let mut d_old = device_row(uid(80, 11), rid_old, shared_pk.clone());
    d_old.is_active = false;
    let d_new = device_row(uid(80, 12), rid_new, shared_pk.clone());
    let mut d_dev_old = device_row(shared_dev_id, rid_dev_old, vec![0x82; 32]);
    d_dev_old.is_active = false;
    let mut d_dev_new = device_row(shared_dev_id, rid_dev_new, vec![0x83; 32]);
    d_dev_new.is_active = false;
    w.ingest_devices_batch(&[d_old, d_new, d_dev_old, d_dev_new], &cancel)
        .unwrap();

    let mut ch_valid = channel_row(uid(81, 1), rid_new, 0);
    let mut padded_secret = vec![0u8; 32];
    padded_secret[..16].copy_from_slice(&[0x55; 16]);
    ch_valid.secret = padded_secret;
    let ch_old = channel_row(uid(81, 2), rid_old, 0);
    let ch_orphan = channel_row(uid(81, 3), rid_orphan, 0);
    w.ingest_channels_batch(&[ch_valid, ch_old, ch_orphan], &cancel)
        .unwrap();

    w.ingest_contacts_batch(
        &[
            contact_row(uid(82, 1), rid_new, vec![0x91; 32]),
            contact_row(uid(82, 2), rid_old, vec![0x91; 32]),
            contact_row(uid(82, 3), rid_orphan, vec![0x92; 32]),
        ],
        &cancel,
    )
    .unwrap();

    let m_valid = uid(83, 1);
    let m_old = uid(83, 2);
    let m_orphan = uid(83, 3);
    w.ingest_messages_batch(
        &[
            message_row(m_valid, rid_new, Some(uid(82, 1))),
            message_row(m_old, rid_old, Some(uid(82, 2))),
            message_row(m_orphan, rid_orphan, Some(uid(82, 3))),
        ],
        &cancel,
    )
    .unwrap();
    w.ingest_message_repeats_batch(
        &[
            repeat_row(uid(84, 1), m_valid),
            repeat_row(uid(84, 2), m_old),
            repeat_row(uid(84, 3), m_orphan),
        ],
        &cancel,
    )
    .unwrap();
    w.ingest_reactions_batch(
        &[
            reaction_row(uid(85, 1), m_valid, rid_new),
            reaction_row(uid(85, 2), m_old, rid_old),
            reaction_row(uid(85, 3), m_orphan, rid_orphan),
        ],
        &cancel,
    )
    .unwrap();

    let s_valid = uid(86, 1);
    let s_old = uid(86, 2);
    let s_orphan = uid(86, 3);
    w.ingest_remote_node_sessions_batch(
        &[
            session_row(s_valid, rid_new, vec![0xA1; 32]),
            session_row(s_old, rid_old, vec![0xA1; 32]),
            session_row(s_orphan, rid_orphan, vec![0xA2; 32]),
        ],
        &cancel,
    )
    .unwrap();
    w.ingest_room_messages_batch(
        &[
            room_msg_row(uid(87, 1), s_valid),
            room_msg_row(uid(87, 2), s_old),
            room_msg_row(uid(87, 3), s_orphan),
        ],
        &cancel,
    )
    .unwrap();

    let tp_valid = uid(88, 1);
    let tp_old = uid(88, 2);
    w.ingest_saved_trace_paths_batch(
        &[
            trace_path_row(tp_valid, rid_new),
            trace_path_row(tp_old, rid_old),
        ],
        &cancel,
    )
    .unwrap();
    w.ingest_trace_path_runs_batch(
        &[
            trace_run_row(uid(88, 10), Some(tp_valid)),
            trace_run_row(uid(88, 11), Some(tp_old)),
        ],
        &cancel,
    )
    .unwrap();

    w.ingest_blocked_channel_senders_batch(
        &[
            blocked_sender_row(uid(89, 1), rid_new),
            blocked_sender_row(uid(89, 2), rid_orphan),
        ],
        &cancel,
    )
    .unwrap();
    w.ingest_discovered_nodes_batch(
        &[
            discovered_node_row(uid(89, 3), rid_new, vec![0xB1; 32]),
            discovered_node_row(uid(89, 4), rid_orphan, vec![0xB2; 32]),
        ],
        &cancel,
    )
    .unwrap();
    w.ingest_rx_log_entries_batch(
        &[
            rx_log_row(uid(89, 5), rid_new),
            rx_log_row(uid(89, 6), rid_orphan),
        ],
        &cancel,
    )
    .unwrap();
    w.ingest_pending_sends_batch(
        &[
            pending_send_row(uid(89, 7), rid_new, m_valid),
            pending_send_row(uid(89, 8), rid_old, m_old),
        ],
        &cancel,
    )
    .unwrap();
    w.ingest_recently_blocked_messages_batch(
        &[
            recently_blocked_row(uid(89, 9), rid_new),
            recently_blocked_row(uid(89, 10), rid_orphan),
        ],
        &cancel,
    )
    .unwrap();
    w.ingest_node_status_snapshots_batch(
        &[
            snapshot_row(uid(89, 11), Some(rid_new)),
            snapshot_row(uid(89, 12), Some(rid_old)),
            snapshot_row(uid(89, 13), Some(rid_orphan)),
            snapshot_row(uid(89, 14), None),
        ],
        &cancel,
    )
    .unwrap();

    w.finalize("fp-dup-device-and-orphans", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let devices = store.fetch_devices().unwrap();
    assert_eq!(devices.len(), 2);
    assert!(devices.iter().any(|d| d.radio_id == rid_new));
    assert!(devices.iter().any(|d| d.radio_id == rid_dev_new));

    let chs = store.fetch_channels(rid_new).unwrap();
    assert_eq!(chs.len(), 1);
    assert_eq!(chs[0].secret, [0x55; 16]);

    store
        .with_read(|conn| {
            let mut fk = conn.prepare("PRAGMA foreign_key_check;")?;
            assert_eq!(fk.query_map([], |_| Ok(()))?.count(), 0);
            for (table, expected) in [
                ("radios", 2i64),
                ("radio_endpoints", 4),
                ("radio_regions", 2),
                ("contacts", 1),
                ("channels", 1),
                ("messages", 1),
                ("legacy_message_preview_blobs", 1),
                ("message_repeats", 1),
                ("reactions", 1),
                ("remote_node_sessions", 1),
                ("room_messages", 1),
                ("saved_trace_paths", 1),
                ("trace_path_runs", 1),
                ("blocked_channel_senders", 1),
                ("discovered_nodes", 1),
                ("rx_log_entries", 1),
                ("pending_sends", 1),
                ("recently_blocked_messages", 1),
                ("node_status_snapshots", 2),
            ] {
                let cnt: i64 =
                    conn.query_row(&format!("SELECT COUNT(*) FROM {table};"), [], |r| r.get(0))?;
                assert_eq!(cnt, expected, "table {table}");
            }
            Ok(())
        })
        .unwrap();
}

#[test]
fn ingest_pending_sends_skips_missing_attempt_count_and_colliding_device_cascades_children() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);

    let shared_pk = vec![0xD1; 32];
    let rid_old = uid(91, 1);
    let rid_new = uid(91, 2);
    let mut w = LocalMigrationWriter::create(&paths, 1_700_000_000.0).unwrap();

    w.ingest_devices_batch(
        &[device_row(uid(91, 10), rid_old, shared_pk.clone())],
        &cancel,
    )
    .unwrap();
    let old_contact = uid(91, 20);
    let old_msg = uid(91, 30);
    w.ingest_contacts_batch(
        &[contact_row(old_contact, rid_old, vec![0xD2; 32])],
        &cancel,
    )
    .unwrap();
    w.ingest_messages_batch(&[message_row(old_msg, rid_old, Some(old_contact))], &cancel)
        .unwrap();
    w.ingest_pending_sends_batch(&[pending_send_row(uid(91, 40), rid_old, old_msg)], &cancel)
        .unwrap();

    w.ingest_devices_batch(&[device_row(uid(91, 11), rid_new, shared_pk)], &cancel)
        .unwrap();

    let new_contact = uid(91, 21);
    let new_msg = uid(91, 31);
    w.ingest_contacts_batch(
        &[contact_row(new_contact, rid_new, vec![0xD3; 32])],
        &cancel,
    )
    .unwrap();
    w.ingest_messages_batch(&[message_row(new_msg, rid_new, Some(new_contact))], &cancel)
        .unwrap();

    let mut ps_legacy_none = pending_send_row(uid(91, 41), rid_new, new_msg);
    ps_legacy_none.attempt_count = None;
    let mut ps_valid_minimal = pending_send_row(uid(91, 42), rid_new, new_msg);
    ps_valid_minimal.attempt_count = Some(0);
    ps_valid_minimal.local_node_name = None;
    ps_valid_minimal.ack_codes = None;
    ps_valid_minimal.ack_sent_at = None;
    ps_valid_minimal.ack_deadline = None;
    assert_eq!(
        w.ingest_pending_sends_batch(&[ps_legacy_none, ps_valid_minimal], &cancel)
            .unwrap(),
        1
    );

    w.finalize("fp-migration-defaults", &cancel).unwrap();
    let store = SqliteStore::open(paths).unwrap();
    assert!(store.fetch_device_by_radio_id(rid_old).unwrap().is_none());
    assert!(store.fetch_pending_sends(rid_old).unwrap().is_empty());

    let sends = store.fetch_pending_sends(rid_new).unwrap();
    assert_eq!(sends.len(), 1);
    assert_eq!(sends[0].id, uid(91, 42));
    assert_eq!(sends[0].message_id, new_msg);
    assert_eq!(sends[0].attempt_count, Some(0));
    assert_eq!(sends[0].local_node_name, None);
    assert_eq!(sends[0].ack_codes, None);
    assert_eq!(sends[0].ack_sent_at, None);
    assert_eq!(sends[0].ack_deadline, None);
}

#[test]
fn wal_flush_busy_preserves_live_wal_and_crash_fingerprint_recovers_without_shm() {
    let dir = TempDir::new().unwrap();
    let paths = StoragePaths::new(dir.path().join("db"), dir.path().join("staging"));
    let cancel = AtomicBool::new(false);

    assert_eq!(read_migration_fingerprint_at_path(&paths).unwrap(), None);
    assert!(!paths.db_path().exists());

    let mut w1 = LocalMigrationWriter::create(&paths, 1_700_000_000.0).unwrap();
    w1.ingest_devices_batch(
        &[device_row(uid(95, 1), uid(95, 2), vec![0x95; 32])],
        &cancel,
    )
    .unwrap();
    w1.finalize("fp-initial", &cancel).unwrap();

    let pre_wal_db = fs::read(paths.db_path()).unwrap();
    let crashed_wal = {
        let conn = rusqlite::Connection::open(paths.db_path()).unwrap();
        conn.execute_batch("PRAGMA journal_mode = WAL; PRAGMA wal_autocheckpoint = 0;")
            .unwrap();
        conn.execute(
            "INSERT OR REPLACE INTO store_meta (key, value) VALUES (?1, 'fp-crash-no-shm');",
            [STORE_META_MIGRATION_FINGERPRINT_KEY],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO store_meta (key, value) VALUES ('live_wal_only', 'must_not_lose');",
            [],
        )
        .unwrap();
        fs::read(paths.wal_path()).unwrap()
    };
    fs::write(paths.db_path(), &pre_wal_db).unwrap();
    fs::write(paths.wal_path(), &crashed_wal).unwrap();
    let _ = fs::remove_file(paths.shm_path());
    assert!(!crashed_wal.is_empty() && !paths.shm_path().exists());
    assert!(
        !pre_wal_db
            .windows(b"fp-crash-no-shm".len())
            .any(|w| w == b"fp-crash-no-shm")
    );
    assert!(
        !pre_wal_db
            .windows(b"must_not_lose".len())
            .any(|w| w == b"must_not_lose")
    );

    assert_eq!(
        read_migration_fingerprint_at_path(&paths)
            .unwrap()
            .as_deref(),
        Some("fp-crash-no-shm")
    );

    fs::write(paths.db_path(), &pre_wal_db).unwrap();
    fs::write(paths.wal_path(), &crashed_wal).unwrap();
    let _ = fs::remove_file(paths.shm_path());
    let blocker = rusqlite::Connection::open(paths.db_path()).unwrap();
    blocker.execute_batch("BEGIN IMMEDIATE;").unwrap();

    let mut w_busy = LocalMigrationWriter::create(&paths, 1_700_000_200.0).unwrap();
    w_busy
        .ingest_devices_batch(
            &[device_row(uid(95, 1), uid(95, 2), vec![0x95; 32])],
            &cancel,
        )
        .unwrap();
    assert!(w_busy.finalize("fp-blocked", &cancel).is_err());
    assert!(
        paths.wal_path().exists() && fs::metadata(paths.wal_path()).unwrap().len() > 0,
        "failed pre-rename flush must never unlink live WAL"
    );
    drop(blocker);

    let check = rusqlite::Connection::open(paths.db_path()).unwrap();
    let survived: String = check
        .query_row(
            "SELECT value FROM store_meta WHERE key = 'live_wal_only';",
            [],
            |r| r.get(0),
        )
        .unwrap();
    assert_eq!(survived, "must_not_lose");
}

#[test]
fn swift_json_base64_uuid_strings_omitted_optionals_and_legacy_byte_arrays_roundtrip() {
    use base64::Engine as _;
    use base64::engine::general_purpose::STANDARD as B64;
    use mc1_store::migration::{
        BlockedChannelSenderMigrationRow, ChannelMigrationRow, ContactAvatarMigrationRow,
        ContactMigrationRow, DebugLogEntryMigrationRow, DeviceMigrationRow,
        DiscoveredNodeMigrationRow, LinkPreviewDataMigrationRow, MessageMigrationRow,
        MessageRepeatMigrationRow, NodeStatusSnapshotMigrationRow, PendingRadioEraseMigrationRow,
        PendingSendMigrationRow, ReactionMigrationRow, RecentlyBlockedMessageMigrationRow,
        RemoteNodeSessionMigrationRow, RoomMessageMigrationRow, RxLogEntryMigrationRow,
        SavedTracePathMigrationRow, TracePathRunMigrationRow,
    };

    fn roundtrip_omitting<T: serde::Serialize + serde::de::DeserializeOwned>(
        row: &T,
        omit: &[&str],
        patch: impl FnOnce(&mut serde_json::Map<String, Value>),
    ) -> T {
        let mut v = serde_json::to_value(row).unwrap();
        let obj = v.as_object_mut().unwrap();
        for &k in omit {
            obj.remove(k);
        }
        patch(obj);
        serde_json::from_value(v).unwrap()
    }

    let (dev_id, rid, cid, mid, sid, tpid) = (
        uid(1, 1),
        uid(1, 2),
        uid(2, 1),
        uid(3, 1),
        uid(7, 1),
        uid(9, 1),
    );
    let mut base_dev = device_row(dev_id, rid, vec![0x11; 32]);
    base_dev.tx_power = -3;
    let dev: DeviceMigrationRow = roundtrip_omitting(&base_dev, &[], |o| {
        assert!(o["public_key"].is_string() && o["id"].is_string());
        assert!(o["connection_methods"][0]["bluetooth"]["peripheralUUID"].is_string());
        o.insert(
            "radio_id".into(),
            Value::String(encode_hex_upper(&rid).to_lowercase()),
        );
    });
    let av: ContactAvatarMigrationRow = roundtrip_omitting(
        &ContactAvatarMigrationRow {
            public_key_hex: encode_hex_upper(&[0x22; 32]),
            image_data: b"AVATAR_PNG".to_vec(),
            updated_at: 1_700_000_010.0,
        },
        &[],
        |o| assert!(o["image_data"].is_string()),
    );
    let contact: ContactMigrationRow = roundtrip_omitting(
        &contact_row(cid, rid, vec![0x22; 32]),
        &["avatar_image_data"],
        |o| {
            o.insert("id".into(), Value::Array(cid.map(Value::from).to_vec()));
        },
    );
    assert_eq!(contact.avatar_image_data, None);
    let ch: ChannelMigrationRow = roundtrip_omitting(&channel_row(uid(6, 1), rid, 0), &[], |_| {});
    let mut base_msg = message_row(mid, rid, Some(cid));
    base_msg.channel_index = None;
    base_msg.direction_raw_value = 1;
    base_msg.deduplication_key = None;
    let msg: MessageMigrationRow = roundtrip_omitting(
        &base_msg,
        &[
            "reply_to_id",
            "link_preview_icon_data",
            "sender_key_prefix",
            "reaction_target_message_id",
            "deduplication_key",
        ],
        |o| {
            o.insert(
                "link_preview_image_data".into(),
                Value::String(B64.encode(b"PREVIEW_IMG")),
            );
        },
    );
    assert_eq!(msg.link_preview_icon_data, None);
    let rep: MessageRepeatMigrationRow =
        roundtrip_omitting(&repeat_row(uid(4, 1), mid), &["rx_log_entry_id"], |_| {});
    assert_eq!(rep.rx_log_entry_id, None);
    let rx: ReactionMigrationRow =
        roundtrip_omitting(&reaction_row(uid(5, 1), mid, rid), &["contact_id"], |_| {});
    assert_eq!(rx.contact_id, None);
    let sess: RemoteNodeSessionMigrationRow =
        roundtrip_omitting(&session_row(sid, rid, vec![0x33; 32]), &[], |_| {});
    let rmsg: RoomMessageMigrationRow =
        roundtrip_omitting(&room_msg_row(uid(8, 1), sid), &[], |_| {});
    let tp: SavedTracePathMigrationRow =
        roundtrip_omitting(&trace_path_row(tpid, rid), &[], |_| {});
    let tr: TracePathRunMigrationRow =
        roundtrip_omitting(&trace_run_row(uid(10, 1), Some(tpid)), &[], |_| {});
    let bs: BlockedChannelSenderMigrationRow =
        roundtrip_omitting(&blocked_sender_row(uid(11, 1), rid), &[], |_| {});
    let snap: NodeStatusSnapshotMigrationRow = roundtrip_omitting(
        &snapshot_row(uid(12, 1), Some(rid)),
        &["self_radio_id"],
        |o| {
            assert!(o["neighbor_snapshots"][0]["publicKeyPrefix"].is_string());
            assert_eq!(o["telemetry_entries"][0]["type"], "voltage");
        },
    );
    assert_eq!(snap.self_radio_id, None);
    let disc: DiscoveredNodeMigrationRow = roundtrip_omitting(
        &discovered_node_row(uid(13, 1), rid, vec![0x44; 32]),
        &[],
        |_| {},
    );
    let rxlog: RxLogEntryMigrationRow = roundtrip_omitting(
        &rx_log_row(uid(14, 1), rid),
        &["transport_code", "datagram_data"],
        |_| {},
    );
    assert_eq!(rxlog.transport_code, None);
    let dbg: DebugLogEntryMigrationRow =
        roundtrip_omitting(&debug_log_row(uid(15, 1)), &[], |_| {});
    let lp: LinkPreviewDataMigrationRow = roundtrip_omitting(
        &link_preview_row("https://meshcore.one"),
        &["icon_data"],
        |_| {},
    );
    assert_eq!(lp.icon_data, None);
    let erase: PendingRadioEraseMigrationRow =
        roundtrip_omitting(&pending_erase_row(uid(99, 1), uid(99, 2)), &[], |_| {});
    let ps_none: PendingSendMigrationRow = roundtrip_omitting(
        &pending_send_row(uid(16, 2), rid, mid),
        &["contact_id", "ack_codes"],
        |_| {},
    );
    assert_eq!((ps_none.contact_id, ps_none.ack_codes), (None, None));
    let ps: PendingSendMigrationRow =
        roundtrip_omitting(&pending_send_row(uid(16, 1), rid, mid), &[], |o| {
            o.insert(
                "ack_codes".into(),
                serde_json::json!([B64.encode([1, 2, 3, 4]), [5, 6, 7, 8]]),
            );
        });
    let rb: RecentlyBlockedMessageMigrationRow = roundtrip_omitting(
        &recently_blocked_row(uid(17, 1), rid),
        &["conversation_id", "sender_prefix", "contact_id"],
        |_| {},
    );
    assert_eq!(
        (rb.conversation_id, rb.sender_prefix.as_deref()),
        (None, None)
    );

    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);
    let mut w = LocalMigrationWriter::create(&paths, 1_700_000_200.0).unwrap();
    w.ingest_devices_batch(&[dev], &cancel).unwrap();
    w.ingest_contact_avatars_batch(&[av], &cancel).unwrap();
    w.ingest_contacts_batch(&[contact], &cancel).unwrap();
    w.ingest_channels_batch(&[ch], &cancel).unwrap();
    w.ingest_messages_batch(&[msg], &cancel).unwrap();
    w.ingest_message_repeats_batch(&[rep], &cancel).unwrap();
    w.ingest_reactions_batch(&[rx], &cancel).unwrap();
    w.ingest_remote_node_sessions_batch(&[sess], &cancel)
        .unwrap();
    w.ingest_room_messages_batch(&[rmsg], &cancel).unwrap();
    w.ingest_saved_trace_paths_batch(&[tp], &cancel).unwrap();
    w.ingest_trace_path_runs_batch(&[tr], &cancel).unwrap();
    w.ingest_blocked_channel_senders_batch(&[bs], &cancel)
        .unwrap();
    w.ingest_node_status_snapshots_batch(&[snap], &cancel)
        .unwrap();
    w.ingest_discovered_nodes_batch(&[disc], &cancel).unwrap();
    w.ingest_rx_log_entries_batch(&[rxlog], &cancel).unwrap();
    w.ingest_debug_log_entries_batch(&[dbg], &cancel).unwrap();
    w.ingest_link_preview_data_batch(&[lp], &cancel).unwrap();
    w.ingest_pending_radio_erases_batch(&[erase], &cancel)
        .unwrap();
    w.ingest_pending_sends_batch(&[ps], &cancel).unwrap();
    w.ingest_recently_blocked_messages_batch(&[rb], &cancel)
        .unwrap();
    w.finalize("fp-swift-wire", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let got_dev = store.fetch_device_by_radio_id(rid).unwrap().unwrap();
    assert_eq!(
        (got_dev.tx_power, got_dev.public_key.as_slice()),
        (-3, &[0x11u8; 32][..])
    );
    let got_msg = store.fetch_message(mid).unwrap().unwrap();
    assert!(got_msg.deduplication_key.is_some());
    assert_eq!(
        store.fetch_legacy_message_preview_blobs(rid, mid).unwrap(),
        Some(LegacyMessagePreviewBlobs {
            image_data: Some(b"PREVIEW_IMG".to_vec()),
            icon_data: None,
        })
    );
    assert_eq!(
        store.fetch_pending_sends(rid).unwrap()[0].ack_codes,
        Some(vec![vec![1, 2, 3, 4], vec![5, 6, 7, 8]])
    );
    let got_lp = store
        .fetch_link_preview("https://meshcore.one")
        .unwrap()
        .unwrap();
    assert_eq!(
        (got_lp.image_data.as_deref(), got_lp.icon_data),
        (Some(&b"HERO"[..]), None)
    );
}

#[test]
fn migration_clears_stale_favorite_flag_and_filters_malformed_pending_send_ack_codes() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);

    let (dev_id, rid) = (uid(1, 50), uid(1, 51));
    let (cid_unfav, cid_fav) = (uid(2, 50), uid(2, 51));
    let (mid_mixed, mid_all_bad) = (uid(3, 50), uid(3, 51));
    let (ps_mixed_id, ps_all_bad_id) = (uid(16, 50), uid(16, 51));

    let mut c_unfav = contact_row(cid_unfav, rid, vec![0x61; 32]);
    c_unfav.is_favorite = false;
    c_unfav.flags = 0x11;

    let mut c_fav = contact_row(cid_fav, rid, vec![0x62; 32]);
    c_fav.is_favorite = true;
    c_fav.flags = 0x10;

    let mut ps_mixed = pending_send_row(ps_mixed_id, rid, mid_mixed);
    ps_mixed.sequence = 1;
    ps_mixed.ack_codes = Some(vec![
        vec![1, 2],
        vec![0xAA, 0xBB, 0xCC, 0xDD],
        vec![9; 8],
        vec![],
    ]);

    let mut ps_all_bad = pending_send_row(ps_all_bad_id, rid, mid_all_bad);
    ps_all_bad.sequence = 2;
    ps_all_bad.ack_codes = Some(vec![vec![1, 2, 3]]);

    let mut w = LocalMigrationWriter::create(&paths, 1_700_000_300.0).unwrap();
    w.ingest_devices_batch(&[device_row(dev_id, rid, vec![0x51; 32])], &cancel)
        .unwrap();
    w.ingest_contacts_batch(&[c_unfav, c_fav], &cancel).unwrap();
    w.ingest_messages_batch(
        &[
            message_row(mid_mixed, rid, Some(cid_unfav)),
            message_row(mid_all_bad, rid, Some(cid_fav)),
        ],
        &cancel,
    )
    .unwrap();
    w.ingest_pending_sends_batch(&[ps_mixed, ps_all_bad], &cancel)
        .unwrap();
    w.finalize("fp-fav-and-ack-filter", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();

    let got_unfav = store
        .fetch_contact_without_avatar_by_id(cid_unfav)
        .unwrap()
        .unwrap();
    assert_eq!((got_unfav.flags, got_unfav.is_favorite), (0x10, false));

    let got_fav = store
        .fetch_contact_without_avatar_by_id(cid_fav)
        .unwrap()
        .unwrap();
    assert_eq!((got_fav.flags, got_fav.is_favorite), (0x11, true));

    let sends = store.fetch_pending_sends(rid).unwrap();
    assert_eq!(sends.len(), 2);
    assert_eq!(sends[0].id, ps_mixed_id);
    assert_eq!(sends[0].ack_codes, Some(vec![vec![0xAA, 0xBB, 0xCC, 0xDD]]));
    assert_eq!(sends[1].id, ps_all_bad_id);
    assert_eq!(sends[1].ack_codes, None);
}

#[cfg(unix)]
#[test]
fn permission_fault_cleans_up_staging_preserves_prior_db_and_recovers_on_retry() {
    use std::os::unix::fs::PermissionsExt;
    use std::path::PathBuf;

    let is_root = std::process::Command::new("id")
        .arg("-u")
        .output()
        .ok()
        .and_then(|out| String::from_utf8(out.stdout).ok())
        .is_some_and(|uid| uid.trim() == "0");
    if is_root {
        return;
    }

    struct ModeRestoreGuard {
        path: PathBuf,
        restore_mode: u32,
    }

    impl ModeRestoreGuard {
        fn set_readonly(path: &std::path::Path) -> Self {
            fs::set_permissions(path, fs::Permissions::from_mode(0o555)).unwrap();
            Self {
                path: path.to_path_buf(),
                restore_mode: 0o755,
            }
        }
    }

    impl Drop for ModeRestoreGuard {
        fn drop(&mut self) {
            let _ = fs::set_permissions(&self.path, fs::Permissions::from_mode(self.restore_mode));
        }
    }

    let dir = TempDir::new().unwrap();
    let paths = StoragePaths::new(dir.path().join("db"), dir.path().join("staging"));
    let cancel = AtomicBool::new(false);
    let (dev_id, rid) = (uid(1, 70), uid(1, 71));
    let (prior_msg_id, retry_msg_id) = (uid(3, 70), uid(3, 71));

    let mut prior_msg = message_row(prior_msg_id, rid, None);
    prior_msg.text = "prior-db-sentinel".to_owned();

    let mut seed = LocalMigrationWriter::create(&paths, 1_700_000_000.0).unwrap();
    seed.ingest_devices_batch(&[device_row(dev_id, rid, vec![0x71; 32])], &cancel)
        .unwrap();
    seed.ingest_messages_batch(&[prior_msg], &cancel).unwrap();
    seed.finalize("fp-prior-intact", &cancel).unwrap();

    let assert_no_staging_leaks = || {
        for dir_path in [paths.db_dir(), paths.staging_dir()] {
            let leaked: Vec<String> = fs::read_dir(dir_path)
                .unwrap()
                .filter_map(|e| e.ok()?.file_name().to_str().map(str::to_owned))
                .filter(|name| name.starts_with("mc1.sqlite.staging"))
                .collect();
            assert!(
                leaked.is_empty(),
                "leaked staging files in {}: {leaked:?}",
                dir_path.display()
            );
        }
    };

    {
        let _db_guard = ModeRestoreGuard::set_readonly(paths.db_dir());
        assert!(
            LocalMigrationWriter::create(&paths, 1_700_000_100.0).is_err(),
            "read-only db_dir must fail writer creation"
        );
        assert_no_staging_leaks();
    }
    assert_eq!(
        read_migration_fingerprint_at_path(&paths)
            .unwrap()
            .as_deref(),
        Some("fp-prior-intact")
    );

    let mut retry_msg = message_row(retry_msg_id, rid, None);
    retry_msg.text = "post-retry-message".to_owned();

    {
        let mut w = LocalMigrationWriter::create(&paths, 1_700_000_200.0).unwrap();
        assert!(paths.local_migration_staging_path().exists());
        w.ingest_devices_batch(&[device_row(dev_id, rid, vec![0x71; 32])], &cancel)
            .unwrap();
        w.ingest_messages_batch(&[retry_msg.clone()], &cancel)
            .unwrap();

        let _staging_guard = ModeRestoreGuard::set_readonly(paths.staging_dir());
        assert!(
            w.finalize_with_archive("fp-staging-fault", Some(1_700_000_200), &cancel)
                .is_err(),
            "read-only staging_dir must fail finalize_with_archive"
        );
    }
    assert_no_staging_leaks();
    assert_eq!(
        read_migration_fingerprint_at_path(&paths)
            .unwrap()
            .as_deref(),
        Some("fp-prior-intact")
    );
    {
        let prior_store = SqliteStore::open(paths.clone()).unwrap();
        assert_eq!(
            prior_store
                .fetch_message(prior_msg_id)
                .unwrap()
                .map(|m| m.text),
            Some("prior-db-sentinel".to_owned())
        );
        assert!(prior_store.fetch_message(retry_msg_id).unwrap().is_none());
    }

    let mut retry = LocalMigrationWriter::create(&paths, 1_700_000_300.0).unwrap();
    retry
        .ingest_devices_batch(&[device_row(dev_id, rid, vec![0x71; 32])], &cancel)
        .unwrap();
    retry.ingest_messages_batch(&[retry_msg], &cancel).unwrap();
    assert_eq!(
        retry
            .finalize_with_archive("fp-recovered", Some(1_700_000_300), &cancel)
            .unwrap()
            .as_deref(),
        Some("mc1-rollback-archive-1700000300")
    );
    assert_no_staging_leaks();

    let recovered = SqliteStore::open(paths).unwrap();
    assert_eq!(
        read_migration_fingerprint(&recovered).unwrap().as_deref(),
        Some("fp-recovered")
    );
    assert_eq!(
        recovered
            .fetch_message(retry_msg_id)
            .unwrap()
            .map(|m| m.text),
        Some("post-retry-message".to_owned())
    );
}
