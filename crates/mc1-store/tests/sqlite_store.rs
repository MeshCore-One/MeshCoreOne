#![forbid(unsafe_code)]

use mc1_store::db::{SCHEMA_VERSION, SqliteStore, StoragePaths};
use rusqlite::Connection;
use std::collections::HashSet;
use tempfile::tempdir;

const EXPECTED_TABLES: &[&str] = &[
    "store_meta",
    "radios",
    "radio_endpoints",
    "radio_regions",
    "contacts",
    "contact_avatars",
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
    #[cfg(feature = "apple-swiftdata-migration")]
    "legacy_message_preview_blobs",
    "pending_radio_erases",
    "pending_sends",
    "recently_blocked_messages",
    "watchlist_failures",
    "messages_fts",
    "room_messages_fts",
];

#[test]
fn schema_constraints_cascades_and_partial_index() {
    let dir = tempdir().expect("tempdir");
    let store = SqliteStore::open(StoragePaths::with_single_dir(dir.path())).expect("open store");

    let tables: HashSet<String> = store
        .with_read(|conn| {
            let mut stmt = conn.prepare(
                "SELECT name FROM sqlite_master
                 WHERE type = 'table'
                   AND name NOT LIKE 'sqlite_%'
                   AND name NOT LIKE 'messages_fts_%'
                   AND name NOT LIKE 'room_messages_fts_%';",
            )?;
            let names = stmt
                .query_map([], |row| row.get::<_, String>(0))?
                .collect::<Result<HashSet<_>, _>>()?;
            Ok(names)
        })
        .expect("query tables");
    assert_eq!(tables.len(), EXPECTED_TABLES.len());
    for expected in EXPECTED_TABLES {
        assert!(tables.contains(*expected), "missing table {expected}");
    }
    #[cfg(not(feature = "apple-swiftdata-migration"))]
    assert!(
        !tables.contains("legacy_message_preview_blobs"),
        "legacy_message_preview_blobs must not exist without apple-swiftdata-migration"
    );

    store
        .with_write(|conn| {
            let foreign_keys: i64 = conn.query_row("PRAGMA foreign_keys;", [], |r| r.get(0))?;
            assert_eq!(foreign_keys, 1);
            Ok(())
        })
        .expect("writer foreign_keys pragma");

    store
        .with_read(|conn| {
            let version: i32 = conn.query_row("PRAGMA user_version;", [], |r| r.get(0))?;
            let query_only: i64 = conn.query_row("PRAGMA query_only;", [], |r| r.get(0))?;
            assert_eq!(version, SCHEMA_VERSION);
            assert_eq!(query_only, 1);
            assert!(
                conn.execute("INSERT INTO store_meta(key, value) VALUES ('k', 'v');", [],)
                    .is_err()
            );
            Ok(())
        })
        .expect("ro checks");

    store
        .with_write_tx(|tx| {
            let mode: String = tx.query_row("PRAGMA journal_mode;", [], |r| r.get(0))?;
            assert_eq!(mode.to_lowercase(), "wal");

            let shared_radio = [0x11u8; 16];
            let radio_sql = "INSERT INTO radios (
                device_id, radio_id, public_key, node_name, firmware_version, firmware_version_string,
                manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth,
                spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude,
                ble_pin, manual_add_contacts, multi_acks, telemetry_mode_base, telemetry_mode_loc,
                telemetry_mode_env, advert_location_policy, last_connected, last_contact_sync, is_active
            ) VALUES (?1, ?2, ?3, 'Node', 10, '1.10', 'M', '2026', 100, 8, 915000, 250000,
                      10, 5, 20, 20, 0.0, 0.0, 0, 0, 2, 2, 0, 0, 0, 1.0, 0, ?4);";
            tx.execute(
                radio_sql,
                (&[0x01u8; 16][..], &shared_radio[..], &[0x21u8; 32][..], 1i64),
            )?;
            assert!(
                tx.execute(
                    radio_sql,
                    (&[0x02u8; 16][..], &shared_radio[..], &[0x22u8; 32][..], 0i64),
                )
                .is_err()
            );
            assert!(
                tx.execute(
                    radio_sql,
                    (&[0x02u8; 16][..], &[0x12u8; 16][..], &[0x21u8; 32][..], 0i64),
                )
                .is_err()
            );
            assert!(
                tx.execute(
                    radio_sql,
                    (&[0x02u8; 16][..], &[0x12u8; 16][..], &[0x22u8; 32][..], 1i64),
                )
                .is_err()
            );

            tx.execute(
                "INSERT INTO contacts (
                    id, radio_id, public_key, name, type_raw_value, flags,
                    out_path_length, out_path, last_advert_timestamp, latitude, longitude,
                    last_modified, is_blocked, unread_count
                ) VALUES (?1, ?2, ?3, 'Alice', 1, 0, 255, X'', 0, 0.0, 0.0, 0, 0, 0);",
                (&[0x31u8; 16][..], &shared_radio[..], &[0x41u8; 32][..]),
            )?;
            tx.execute(
                "INSERT INTO channels (id, radio_id, channel_index, name, secret, is_enabled, unread_count)
                 VALUES (?1, ?2, 0, 'Public', ?3, 1, 0);",
                (&[0x32u8; 16][..], &shared_radio[..], &[0u8; 16][..]),
            )?;
            tx.execute(
                "INSERT INTO remote_node_sessions (
                    id, radio_id, public_key, name, role_raw_value, latitude,
                    longitude, permission_level_raw_value, unread_count,
                    neighbor_count, last_sync_timestamp
                ) VALUES (?1, ?2, ?3, 'Room', 3, 0.0, 0.0, 0, 0, 0, 0);",
                (&[0x33u8; 16][..], &shared_radio[..], &[0x42u8; 32][..]),
            )?;

            let msg_id = [0x51u8; 16];
            tx.execute(
                "INSERT INTO messages (
                    id, radio_id, text, timestamp, created_at, sort_date,
                    direction_raw_value, status_raw_value, text_type_raw_value,
                    path_length, is_read
                ) VALUES (?1, ?2, 'hi', 100, 1.0, 1.0, 0, 3, 0, 0, 1);",
                (&msg_id[..], &shared_radio[..]),
            )?;
            tx.execute(
                "INSERT INTO message_repeats (id, message_id, received_at, path_nodes)
                 VALUES (?1, ?2, 2.0, X'AA');",
                (&[0x52u8; 16][..], &msg_id[..]),
            )?;
            tx.execute("DELETE FROM messages WHERE id = ?1;", [&msg_id[..]])?;
            let repeats: i64 =
                tx.query_row("SELECT COUNT(*) FROM message_repeats;", [], |r| r.get(0))?;
            assert_eq!(repeats, 0);

            let path_id = [0x61u8; 16];
            tx.execute(
                "INSERT INTO saved_trace_paths (id, radio_id, name, path_bytes, created_date)
                 VALUES (?1, ?2, 'Route', X'0102', 1.0);",
                (&path_id[..], &shared_radio[..]),
            )?;
            tx.execute(
                "INSERT INTO trace_path_runs (id, saved_path_id, date, success, round_trip_ms, hops_data)
                 VALUES (?1, ?2, 2.0, 1, 120, X'5B5D');",
                (&[0x62u8; 16][..], &path_id[..]),
            )?;
            tx.execute("DELETE FROM saved_trace_paths WHERE id = ?1;", [&path_id[..]])?;
            let runs: i64 =
                tx.query_row("SELECT COUNT(*) FROM trace_path_runs;", [], |r| r.get(0))?;
            assert_eq!(runs, 0);
            Ok(())
        })
        .expect("constraints and cascades");
}

#[test]
fn open_rejects_newer_user_version() {
    let dir = tempdir().expect("tempdir");
    let paths = StoragePaths::with_single_dir(dir.path());
    drop(SqliteStore::open(paths.clone()).expect("init store"));

    let raw = Connection::open(paths.db_path()).expect("raw open");
    raw.pragma_update(None, "user_version", SCHEMA_VERSION + 1)
        .expect("bump version");
    drop(raw);

    assert!(matches!(
        SqliteStore::open(paths),
        Err(mc1_store::error::StorageError::UnsupportedSchemaVersion {
            found: 2,
            max_supported: 1,
        })
    ));
}

fn u16_id(n: u32) -> [u8; 16] {
    let mut b = [0u8; 16];
    b[12..16].copy_from_slice(&n.to_be_bytes());
    b
}

#[test]
fn fts5_search_triggers_and_fk_cascades_stay_consistent() {
    use rusqlite::params;
    use std::sync::atomic::AtomicBool;

    let dir = tempdir().expect("tempdir");
    let paths = StoragePaths::with_single_dir(dir.path());
    let store = SqliteStore::open(paths).expect("open store");
    let (dev_id, rid, c_id, ch_id, s_id) =
        (u16_id(1), u16_id(2), u16_id(10), u16_id(20), u16_id(30));
    let (m_dm, m_short, m_ch, rm_id) = (u16_id(40), u16_id(41), u16_id(42), u16_id(80));

    store
        .with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO radios (device_id, radio_id, public_key, node_name, firmware_version,
                 firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels,
                 frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power,
                 latitude, longitude, ble_pin, manual_add_contacts, multi_acks, telemetry_mode_base,
                 telemetry_mode_loc, telemetry_mode_env, advert_location_policy, last_connected,
                 last_contact_sync, is_active)
                 VALUES (?1,?2,?3,'Radio',12,'1.12','Heltec','2026',100,8,915000,250000,10,5,20,20,
                         0.0,0.0,0,0,2,2,0,0,0,100.0,0,1);",
                params![&dev_id[..], &rid[..], &[0x11u8; 32][..]],
            )?;
            tx.execute(
                "INSERT INTO contacts (id, radio_id, public_key, name, type_raw_value, flags,
                 out_path_length, out_path, last_advert_timestamp, latitude, longitude, last_modified,
                 is_blocked, unread_count)
                 VALUES (?1,?2,?3,'Alice',1,1,255,X'',10,0.0,0.0,10,0,0);",
                params![&c_id[..], &rid[..], &[0xAAu8; 32][..]],
            )?;
            tx.execute(
                "INSERT INTO channels (id, radio_id, channel_index, name, secret, is_enabled, unread_count)
                 VALUES (?1,?2,0,'Public',?3,1,0);",
                params![&ch_id[..], &rid[..], &[0x55u8; 16][..]],
            )?;
            tx.execute(
                "INSERT INTO remote_node_sessions (id, radio_id, public_key, name, role_raw_value,
                 latitude, longitude, permission_level_raw_value, unread_count,
                 neighbor_count, last_sync_timestamp)
                 VALUES (?1,?2,?3,'OpsRoom',3,0.0,0.0,1,0,0,50);",
                params![&s_id[..], &rid[..], &[0xBBu8; 32][..]],
            )?;
            for (mid, cid, ch, txt, ts, sender) in [
                (m_dm, Some(&c_id[..]), None, "Emergency beacon @[Alice]", 100u32, None),
                (m_short, Some(&c_id[..]), None, "Route one flood ok", 101, None),
                (m_ch, None, Some(0i64), "Channel weather beacon", 102, Some("WeatherBot")),
            ] {
                tx.execute(
                    "INSERT INTO messages (id, radio_id, contact_id, channel_index, text, timestamp,
                     created_at, sort_date, direction_raw_value, status_raw_value, text_type_raw_value,
                     path_length, is_read, sender_node_name)
                     VALUES (?1,?2,?3,?4,?5,?6,?7,?7,0,3,0,0,1,?8);",
                    params![&mid[..], &rid[..], cid, ch, txt, ts, f64::from(ts), sender],
                )?;
            }
            tx.execute(
                "INSERT INTO reactions (id, message_id, emoji, sender_name, message_hash, raw_text, received_at, contact_id, radio_id)
                 VALUES (?1,?2,'👍','Alice','h1','raw',10.0,?3,?4);",
                params![&u16_id(501)[..], &m_dm[..], &c_id[..], &rid[..]],
            )?;
            tx.execute(
                "INSERT INTO message_repeats (id, message_id, received_at, path_nodes, path_length)
                 VALUES (?1,?2,1.0,X'11',1);",
                params![&u16_id(511)[..], &m_dm[..]],
            )?;
            tx.execute(
                "INSERT INTO pending_sends (id, radio_id, message_id, kind_raw_value, contact_id, is_resend, message_text, message_timestamp, sequence, enqueued_at, attempt_count)
                 VALUES (?1,?2,?3,0,?4,0,'t',100,1,100.0,0);",
                params![&u16_id(60)[..], &rid[..], &m_dm[..], &c_id[..]],
            )?;
            tx.execute(
                "INSERT INTO room_messages (id, session_id, author_key_prefix, author_name, text, timestamp, created_at, is_from_self, deduplication_key)
                 VALUES (?1,?2,X'DEADBEEF',NULL,'Room beacon status',200,200.0,0,'k-keep');",
                params![&rm_id[..], &s_id[..]],
            )?;
            Ok(())
        })
        .unwrap();

    let cancel = AtomicBool::new(false);
    assert_eq!(
        store
            .search_direct_messages(rid, c_id, "@alice", false, 50, &cancel)
            .unwrap()[0]
            .id,
        m_dm
    );
    assert_eq!(
        store
            .search_direct_messages(rid, c_id, "ok", false, 50, &cancel)
            .unwrap()[0]
            .id,
        m_short
    );
    assert_eq!(
        store
            .search_channel_messages(rid, 0, "weatherbot beacon", false, 50, &cancel)
            .unwrap()[0]
            .id,
        m_ch
    );
    assert_eq!(
        store
            .search_room_messages(rid, s_id, "deadbeef", false, 50, &cancel)
            .unwrap()[0]
            .id,
        rm_id
    );

    store
        .with_write_tx(|tx| {
            tx.execute(
                "UPDATE room_messages SET author_name = 'Resolved' WHERE id = ?1;",
                [&rm_id[..]],
            )?;
            Ok(())
        })
        .unwrap();
    assert!(
        store
            .search_room_messages(rid, s_id, "deadbeef", false, 50, &cancel)
            .unwrap()
            .is_empty()
    );
    assert_eq!(
        store
            .search_room_messages(rid, s_id, "resolved", false, 50, &cancel)
            .unwrap()[0]
            .id,
        rm_id
    );

    store
        .with_write_tx(|tx| {
            tx.execute("DELETE FROM messages WHERE id = ?1;", [&m_dm[..]])?;
            tx.execute(
                "DELETE FROM remote_node_sessions WHERE id = ?1;",
                [&s_id[..]],
            )?;
            Ok(())
        })
        .unwrap();
    assert!(store.fetch_reactions(m_dm, 10).unwrap().is_empty());
    assert!(store.fetch_message_repeats(m_dm).unwrap().is_empty());
    assert!(store.fetch_pending_sends(rid).unwrap().is_empty());
    assert!(
        store
            .fetch_room_messages(s_id, None, None)
            .unwrap()
            .is_empty()
    );
    assert!(
        store
            .search_direct_messages(rid, c_id, "Emergency", false, 50, &cancel)
            .unwrap()
            .is_empty()
    );
    assert!(
        store
            .search_room_messages(rid, s_id, "resolved", false, 50, &cancel)
            .unwrap()
            .is_empty()
    );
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
fn open_rejects_duplicate_in_process_store_handle_on_same_path() {
    let dir = tempdir().expect("tempdir");
    let paths = StoragePaths::with_single_dir(dir.path());
    let first = SqliteStore::open(paths.clone()).expect("first open");
    assert!(matches!(
        SqliteStore::open(paths.clone()),
        Err(mc1_store::error::StorageError::StoreAlreadyOpen)
    ));
    drop(first);
    let reopened = SqliteStore::open(paths).expect("reopen after drop");
    drop(reopened);
}

fn seed_radio_and_message(store: &SqliteStore, rid: [u8; 16], mid: [u8; 16]) {
    use rusqlite::params;
    store
        .with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO radios (device_id, radio_id, public_key, node_name, firmware_version,
                 firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels,
                 frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power,
                 latitude, longitude, ble_pin, manual_add_contacts, multi_acks, telemetry_mode_base,
                 telemetry_mode_loc, telemetry_mode_env, advert_location_policy, last_connected,
                 last_contact_sync, is_active)
                 VALUES (?1,?2,?3,'Radio',12,'1.12','Heltec','2026',100,8,915000,250000,10,5,20,20,
                         0.0,0.0,0,0,2,2,0,0,0,100.0,0,1);",
                params![&u16_id(901)[..], &rid[..], &[0x91u8; 32][..]],
            )?;
            tx.execute(
                "INSERT INTO messages (id, radio_id, text, timestamp, created_at, sort_date,
                 direction_raw_value, status_raw_value, text_type_raw_value, path_length, is_read)
                 VALUES (?1,?2,'cross-feature',100,100.0,100.0,0,3,0,0,1);",
                params![&mid[..], &rid[..]],
            )?;
            Ok(())
        })
        .expect("seed radio and message");
}

#[cfg(not(feature = "apple-swiftdata-migration"))]
#[test]
fn open_v1_db_with_legacy_preview_blobs_table_without_migration_feature() {
    let dir = tempdir().expect("tempdir");
    let paths = StoragePaths::with_single_dir(dir.path());
    let (rid, mid) = (u16_id(902), u16_id(903));
    {
        let store = SqliteStore::open(paths.clone()).expect("initial open");
        seed_radio_and_message(&store, rid, mid);
    }

    let raw = Connection::open(paths.db_path()).expect("raw open");
    raw.execute_batch(
        "CREATE TABLE IF NOT EXISTS legacy_message_preview_blobs (
             message_id BLOB PRIMARY KEY NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
             radio_id BLOB NOT NULL REFERENCES radios(radio_id) ON DELETE CASCADE,
             image_data BLOB,
             icon_data BLOB
         );",
    )
    .expect("create legacy_message_preview_blobs");
    drop(raw);

    let reopened = SqliteStore::open(paths).expect("reopen v1 db with legacy table");
    let summary = reopened
        .fetch_message_summary_by_id(mid)
        .expect("fetch summary")
        .expect("message present");
    assert_eq!(summary.message.text, "cross-feature");
    assert!(!summary.has_legacy_preview_blobs);
}

#[cfg(feature = "apple-swiftdata-migration")]
#[test]
fn open_v1_db_without_legacy_preview_blobs_table_with_migration_feature() {
    let dir = tempdir().expect("tempdir");
    let paths = StoragePaths::with_single_dir(dir.path());
    let (rid, mid) = (u16_id(902), u16_id(903));
    {
        let store = SqliteStore::open(paths.clone()).expect("initial open");
        seed_radio_and_message(&store, rid, mid);
    }

    let raw = Connection::open(paths.db_path()).expect("raw open");
    raw.execute_batch("DROP TABLE legacy_message_preview_blobs;")
        .expect("drop legacy_message_preview_blobs");
    let exists_before: bool = raw
        .query_row(
            "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'legacy_message_preview_blobs');",
            [],
            |r| r.get(0),
        )
        .expect("check dropped");
    assert!(!exists_before);
    drop(raw);

    let reopened = SqliteStore::open(paths).expect("reopen v1 db missing legacy table");
    let exists_after: bool = reopened
        .with_read(|conn| {
            Ok(conn.query_row(
                "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'legacy_message_preview_blobs');",
                [],
                |r| r.get(0),
            )?)
        })
        .expect("check recreated");
    assert!(exists_after);
    let summary = reopened
        .fetch_message_summary_by_id(mid)
        .expect("fetch summary")
        .expect("message present");
    assert_eq!(summary.message.text, "cross-feature");
    assert!(!summary.has_legacy_preview_blobs);
}

#[test]
fn mecp_candidates_never_evict_older_fts5_text_hits_and_is_disk_full_classifies_errors() {
    use mc1_store::{BackupError, StorageError};
    use rusqlite::params;
    use std::io::{Error, ErrorKind};
    use std::sync::atomic::AtomicBool;

    let sqlite_full = StorageError::Sqlite(rusqlite::Error::SqliteFailure(
        rusqlite::ffi::Error::new(rusqlite::ffi::SQLITE_FULL),
        None,
    ));
    let sqlite_busy = StorageError::Sqlite(rusqlite::Error::SqliteFailure(
        rusqlite::ffi::Error::new(rusqlite::ffi::SQLITE_BUSY),
        None,
    ));
    assert!(sqlite_full.is_disk_full());
    assert!(!sqlite_busy.is_disk_full());
    assert!(StorageError::Io(Error::from(ErrorKind::StorageFull)).is_disk_full());
    assert!(!StorageError::Io(Error::from(ErrorKind::PermissionDenied)).is_disk_full());
    assert!(
        StorageError::Json(serde_json::Error::io(Error::from(ErrorKind::StorageFull)))
            .is_disk_full()
    );
    assert!(
        !StorageError::Json(serde_json::Error::io(Error::from(
            ErrorKind::PermissionDenied
        )))
        .is_disk_full()
    );
    assert!(BackupError::Storage(sqlite_full).is_disk_full());
    assert!(BackupError::Io(Error::from(ErrorKind::StorageFull)).is_disk_full());
    assert!(
        BackupError::Json(serde_json::Error::io(Error::from(ErrorKind::StorageFull)))
            .is_disk_full()
    );
    assert!(
        !BackupError::Json(serde_json::Error::io(Error::from(
            ErrorKind::PermissionDenied
        )))
        .is_disk_full()
    );
    assert!(!BackupError::Storage(sqlite_busy).is_disk_full());
    assert!(!BackupError::InvalidFile.is_disk_full());

    let dir = tempdir().expect("tempdir");
    let store = SqliteStore::open(StoragePaths::with_single_dir(dir.path())).expect("open store");
    let (dev_id, rid, ch_id) = (u16_id(910), u16_id(911), u16_id(912));
    store
        .with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO radios (device_id, radio_id, public_key, node_name, firmware_version,
                 firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels,
                 frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power,
                 latitude, longitude, ble_pin, manual_add_contacts, multi_acks, telemetry_mode_base,
                 telemetry_mode_loc, telemetry_mode_env, advert_location_policy, last_connected,
                 last_contact_sync, is_active)
                 VALUES (?1,?2,?3,'Radio',14,'1.19','Heltec','2026',100,8,915000,250000,10,5,20,20,
                         0.0,0.0,0,0,2,2,0,0,0,100.0,0,1);",
                params![&dev_id[..], &rid[..], &[0x41u8; 32][..]],
            )?;
            tx.execute(
                "INSERT INTO channels (id, radio_id, channel_index, name, secret, is_enabled, unread_count)
                 VALUES (?1,?2,0,'Public',?3,1,0);",
                params![&ch_id[..], &rid[..], &[0x55u8; 16][..]],
            )?;
            let mut ins = tx.prepare(
                "INSERT INTO messages (id, radio_id, channel_index, text, timestamp, created_at, sort_date,
                 direction_raw_value, status_raw_value, text_type_raw_value, path_length, is_read)
                 VALUES (?1,?2,0,?3,?4,?5,?5,0,3,0,0,1);",
            )?;
            for i in 0u32..5 {
                let ts = 1_000 + i;
                ins.execute(params![
                    &u16_id(1_000 + i)[..],
                    &rid[..],
                    format!("Emergency dispatch {i}"),
                    ts,
                    f64::from(ts),
                ])?;
            }
            for i in 0u32..250 {
                let ts = 5_000 + i;
                ins.execute(params![
                    &u16_id(2_000 + i)[..],
                    &rid[..],
                    format!("MECP/1/HEARTBEAT/{i}"),
                    ts,
                    f64::from(ts),
                ])?;
            }
            Ok(())
        })
        .expect("seed");

    let cancel = AtomicBool::new(false);
    let hits = store
        .search_channel_messages(rid, 0, "emergency", true, 200, &cancel)
        .expect("search");
    assert_eq!(hits.len(), 205);
    assert_eq!(
        hits.iter()
            .filter(|h| h.text.starts_with("Emergency dispatch"))
            .count(),
        5
    );
}

#[test]
fn open_recovers_open_store_guard_after_corrupt_notadb_and_bad_wal() {
    use mc1_store::error::StorageError;
    use rusqlite::ErrorCode;
    use std::fs;

    let is_sqlite_code = |err: &StorageError, expected: &[ErrorCode]| {
        matches!(
            err,
            StorageError::Sqlite(rusqlite::Error::SqliteFailure(e, _))
                if expected.contains(&e.code)
        )
    };

    let dir_notadb = tempdir().expect("tempdir notadb");
    let paths_notadb = StoragePaths::with_single_dir(dir_notadb.path());
    fs::write(
        paths_notadb.db_path(),
        b"this is definitely not a sqlite database file!",
    )
    .unwrap();
    let err_notadb = SqliteStore::open(paths_notadb.clone())
        .err()
        .expect("notadb error");
    assert!(
        is_sqlite_code(&err_notadb, &[ErrorCode::NotADatabase]),
        "expected SQLITE_NOTADB, got: {err_notadb:?}"
    );
    fs::remove_file(paths_notadb.db_path()).unwrap();
    let recovered_notadb = SqliteStore::open(paths_notadb).expect("guard released after NOTADB");
    drop(recovered_notadb);

    let dir_corrupt = tempdir().expect("tempdir corrupt");
    let paths_corrupt = StoragePaths::with_single_dir(dir_corrupt.path());
    {
        let store = SqliteStore::open(paths_corrupt.clone()).expect("init valid db");
        seed_radio_and_message(&store, u16_id(950), u16_id(951));
    }
    let mut db_bytes = fs::read(paths_corrupt.db_path()).expect("read valid db");
    assert!(db_bytes.len() >= 4096);
    for b in &mut db_bytes[100..256] {
        *b = 0xFF;
    }
    fs::write(paths_corrupt.db_path(), &db_bytes).unwrap();
    let err_corrupt = SqliteStore::open(paths_corrupt.clone())
        .err()
        .expect("corrupt error");
    assert!(
        is_sqlite_code(
            &err_corrupt,
            &[ErrorCode::DatabaseCorrupt, ErrorCode::NotADatabase]
        ),
        "expected SQLITE_CORRUPT/NOTADB, got: {err_corrupt:?}"
    );
    fs::remove_file(paths_corrupt.db_path()).unwrap();
    let _ = fs::remove_file(paths_corrupt.wal_path());
    let _ = fs::remove_file(paths_corrupt.shm_path());
    let recovered_corrupt = SqliteStore::open(paths_corrupt).expect("guard released after CORRUPT");
    drop(recovered_corrupt);

    let dir_wal = tempdir().expect("tempdir bad wal");
    let paths_wal = StoragePaths::with_single_dir(dir_wal.path());
    let valid_wal_bytes = {
        let store = SqliteStore::open(paths_wal.clone()).expect("init db for wal");
        seed_radio_and_message(&store, u16_id(960), u16_id(961));
        fs::read(paths_wal.wal_path()).expect("capture wal before clean drop")
    };
    assert!(
        !valid_wal_bytes.is_empty(),
        "expected non-empty WAL witness"
    );
    let mut bad_wal = vec![0xDEu8; 4096];
    bad_wal[..4].copy_from_slice(&[0x37, 0x7F, 0x06, 0x82]);
    fs::write(paths_wal.wal_path(), &bad_wal).unwrap();
    let _ = fs::remove_file(paths_wal.shm_path());
    match SqliteStore::open(paths_wal.clone()) {
        Ok(store) => {
            store
                .with_read(|conn| {
                    let check: String =
                        conn.query_row("PRAGMA integrity_check;", [], |r| r.get(0))?;
                    assert_eq!(check, "ok");
                    Ok(())
                })
                .expect("post-bad-wal integrity check");
            drop(store);
        }
        Err(err) => {
            assert!(
                is_sqlite_code(&err, &[ErrorCode::DatabaseCorrupt, ErrorCode::NotADatabase]),
                "expected clean corrupt/notadb error on bad wal, got: {err:?}"
            );
            let _ = fs::remove_file(paths_wal.wal_path());
            let _ = fs::remove_file(paths_wal.shm_path());
        }
    }
    let _ = fs::remove_file(paths_wal.db_path());
    let _ = fs::remove_file(paths_wal.wal_path());
    let _ = fs::remove_file(paths_wal.shm_path());
    let recovered_wal = SqliteStore::open(paths_wal).expect("guard released after bad WAL");
    drop(recovered_wal);
}
