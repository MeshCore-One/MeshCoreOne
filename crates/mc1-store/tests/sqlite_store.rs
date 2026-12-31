#![forbid(unsafe_code)]

use mc1_store::db::{
    LOCAL_TABLES, SCHEMA_VERSION, SYNC_INFRA_TABLES, SqliteStore, StoragePaths, SyncEntityKind,
    WITHOUT_ROWID_TABLES, pool::JOURNAL_SIZE_LIMIT_BYTES,
};
use rusqlite::Connection;
use std::collections::HashSet;
use tempfile::tempdir;

const EXPECTED_TABLES: &[&str] = &[
    "radios",
    "radio_key_aliases",
    "radio_regions",
    "radio_wifi_endpoints",
    "radio_channel_slots",
    "contacts",
    "contact_avatars",
    "channels",
    "media_blobs",
    "messages",
    "message_repeats",
    "reactions",
    "room_memberships",
    "room_messages",
    "remote_admin_targets",
    "saved_trace_paths",
    "trace_path_runs",
    "text_rules",
    "blocked_channel_senders",
    "user_preferences",
    "local_radio_state",
    "local_radio_ble_endpoints",
    "local_admitted_seq_counter",
    "local_pending_sends",
    "local_pending_radio_erases",
    "local_pending_identity_import",
    "local_pending_route_restores",
    "local_pending_secret_ops",
    "local_unassigned_channel_messages",
    "local_room_sync_cursors",
    "local_watchlist_failures",
    "local_discovered_nodes",
    "local_node_status_snapshots",
    "local_rx_log_entries",
    "local_debug_log_entries",
    "local_recently_blocked_messages",
    "local_link_preview_data",
    "local_pending_reactions",
    "store_meta",
    "entity_tombstones",
    "sync_record_meta",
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

    store
        .with_write(|conn| {
            let foreign_keys: i64 = conn.query_row("PRAGMA foreign_keys;", [], |r| r.get(0))?;
            let journal_size_limit: i64 =
                conn.query_row("PRAGMA journal_size_limit;", [], |r| r.get(0))?;
            assert_eq!(foreign_keys, 1);
            assert_eq!(journal_size_limit, JOURNAL_SIZE_LIMIT_BYTES);
            assert_eq!(journal_size_limit, 67_108_864);
            Ok(())
        })
        .expect("writer foreign_keys and journal_size_limit pragmas");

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
                radio_id, public_key, node_name, firmware_version, firmware_version_string,
                manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth,
                spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude,
                manual_add_contacts, multi_acks, telemetry_mode_base, telemetry_mode_loc,
                telemetry_mode_env, advert_location_policy
            ) VALUES (?1, ?2, 'Node', 10, '1.10', 'M', '2026', 100, 8, 915000, 250000,
                      10, 5, 20, 20, 0.0, 0.0, 0, 2, 2, 0, 0, 0);";
            tx.execute(radio_sql, (&shared_radio[..], &[0x21u8; 32][..]))?;
            assert!(
                tx.execute(radio_sql, (&shared_radio[..], &[0x22u8; 32][..]))
                    .is_err()
            );
            assert!(
                tx.execute(radio_sql, (&[0x12u8; 16][..], &[0x21u8; 32][..]))
                    .is_err()
            );
            tx.execute(
                "INSERT INTO local_radio_state (radio_id, pairing_state, ble_pin, last_connected_ms, last_contact_sync_secs)
                 VALUES (?1, ?2, 0, 1000, 0);",
                (&shared_radio[..], "paired"),
            )?;
            let second_radio = [0x12u8; 16];
            tx.execute(radio_sql, (&second_radio[..], &[0x22u8; 32][..]))?;
            assert!(
                tx.execute(
                    "INSERT INTO local_radio_state (radio_id, pairing_state, ble_pin, last_connected_ms, last_contact_sync_secs)
                     VALUES (?1, ?2, 0, 1000, 0);",
                    (&second_radio[..], "invalid_state"),
                )
                .is_err()
            );

            tx.execute(
                "INSERT INTO contacts (
                    id, radio_id, public_key, name, type_raw_value, flags,
                    out_path_length, out_path, last_advert_timestamp, latitude, longitude,
                    rf_last_modified_secs, is_blocked, unread_count
                ) VALUES (?1, ?2, ?3, 'Alice', 1, 0, 255, X'', 0, 0.0, 0.0, 0, 0, 0);",
                (&[0x31u8; 16][..], &shared_radio[..], &[0x41u8; 32][..]),
            )?;
            tx.execute(
                "INSERT INTO channels (id, radio_id, name, secret, canonical_secret, kind, unread_count)
                 VALUES (?1, ?2, 'Public', ?3, ?3, 'public', 0);",
                (&[0x32u8; 16][..], &shared_radio[..], &[0u8; 16][..]),
            )?;
            tx.execute(
                "INSERT INTO room_memberships (
                    id, radio_id, public_key, name, latitude,
                    longitude, permission_level_raw_value, unread_count
                ) VALUES (?1, ?2, ?3, 'Room', 0.0, 0.0, 0, 0);",
                (&[0x33u8; 16][..], &shared_radio[..], &[0x42u8; 32][..]),
            )?;
            tx.execute(
                "INSERT INTO remote_admin_targets (
                    id, radio_id, public_key, name, role_raw_value, latitude,
                    longitude, permission_level_raw_value
                ) VALUES (?1, ?2, ?3, 'Repeater', 2, 0.0, 0.0, 2);",
                (&[0x34u8; 16][..], &shared_radio[..], &[0x43u8; 32][..]),
            )?;

            let msg_id = [0x51u8; 16];
            tx.execute(
                "INSERT INTO messages (
                    admitted_seq, id, radio_id, text, timestamp, created_at_ms, sort_date_ms,
                    direction_raw_value, status, text_type_raw_value, path_length, deduplication_key
                ) VALUES (1, ?1, ?2, 'hi', 100, 1000, 1000, 0, 'received', 0, 0, 'dk-1');",
                (&msg_id[..], &shared_radio[..]),
            )?;
            tx.execute(
                "INSERT INTO message_repeats (id, message_id, received_at_ms, path_nodes)
                 VALUES (?1, ?2, 2000, X'AA');",
                (&[0x52u8; 16][..], &msg_id[..]),
            )?;
            tx.execute("DELETE FROM messages WHERE id = ?1;", [&msg_id[..]])?;
            let repeats: i64 =
                tx.query_row("SELECT COUNT(*) FROM message_repeats;", [], |r| r.get(0))?;
            assert_eq!(repeats, 0);

            let path_id = [0x61u8; 16];
            tx.execute(
                "INSERT INTO saved_trace_paths (id, radio_id, name, path_bytes, created_at_ms)
                 VALUES (?1, ?2, 'Route', X'0102', 1000);",
                (&path_id[..], &shared_radio[..]),
            )?;
            tx.execute(
                "INSERT INTO trace_path_runs (id, saved_path_id, run_at_ms, success, round_trip_ms, hops_data)
                 VALUES (?1, ?2, 2000, 1, 120, X'5B5D');",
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
    let (rid, c_id, ch_id, s_id) = (u16_id(2), u16_id(10), u16_id(20), u16_id(30));
    let (m_dm, m_short, m_ch, rm_id) = (u16_id(40), u16_id(41), u16_id(42), u16_id(80));

    store
        .with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO radios (radio_id, public_key, node_name, firmware_version,
                 firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels,
                 frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power,
                 latitude, longitude, manual_add_contacts, multi_acks, telemetry_mode_base,
                 telemetry_mode_loc, telemetry_mode_env, advert_location_policy)
                 VALUES (?1,?2,'Radio',12,'1.12','Heltec','2026',100,8,915000,250000,10,5,20,20,
                         0.0,0.0,0,2,2,0,0,0);",
                params![&rid[..], &[0x11u8; 32][..]],
            )?;
            tx.execute(
                "INSERT INTO contacts (id, radio_id, public_key, name, type_raw_value, flags,
                 out_path_length, out_path, last_advert_timestamp, latitude, longitude, rf_last_modified_secs,
                 is_blocked, unread_count)
                 VALUES (?1,?2,?3,'Alice',1,1,255,X'',10,0.0,0.0,10,0,0);",
                params![&c_id[..], &rid[..], &[0xAAu8; 32][..]],
            )?;
            tx.execute(
                "INSERT INTO channels (id, radio_id, name, secret, canonical_secret, kind, unread_count)
                 VALUES (?1,?2,'Public',?3,?3,'public',0);",
                params![&ch_id[..], &rid[..], &[0x55u8; 16][..]],
            )?;
            tx.execute(
                "INSERT INTO room_memberships (id, radio_id, public_key, name,
                 latitude, longitude, permission_level_raw_value, unread_count)
                 VALUES (?1,?2,?3,'OpsRoom',0.0,0.0,1,0);",
                params![&s_id[..], &rid[..], &[0xBBu8; 32][..]],
            )?;
            for (seq, (mid, cid, ch, txt, ts, sender)) in [
                (m_dm, Some(&c_id[..]), None, "Emergency beacon @[Alice]", 100u32, None),
                (m_short, Some(&c_id[..]), None, "Route one flood ok", 101, None),
                (m_ch, None, Some(&ch_id[..]), "Channel weather beacon", 102, Some("WeatherBot")),
            ]
            .into_iter()
            .enumerate()
            {
                tx.execute(
                    "INSERT INTO messages (admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp,
                     created_at_ms, sort_date_ms, direction_raw_value, status, text_type_raw_value,
                     path_length, deduplication_key, sender_node_name)
                     VALUES (?9,?1,?2,?3,?4,?5,?6,?7,?7,0,'received',0,0,?10,?8);",
                    params![&mid[..], &rid[..], cid, ch, txt, ts, i64::from(ts) * 1_000, sender, (seq + 1) as i64, format!("dk-{seq}")],
                )?;
            }
            tx.execute(
                "INSERT INTO reactions (id, message_id, emoji, sender_name, message_hash, raw_text, received_at_ms, contact_id, radio_id)
                 VALUES (?1,?2,'👍','Alice','h1','raw',10000,?3,?4);",
                params![&u16_id(501)[..], &m_dm[..], &c_id[..], &rid[..]],
            )?;
            tx.execute(
                "INSERT INTO message_repeats (id, message_id, received_at_ms, path_nodes, path_length)
                 VALUES (?1,?2,1000,X'11',1);",
                params![&u16_id(511)[..], &m_dm[..]],
            )?;
            tx.execute(
                "INSERT INTO local_pending_sends (id, radio_id, kind, message_id, contact_id, is_resend, message_text, message_timestamp, sequence, enqueued_at_ms, attempt_count)
                 VALUES (?1,?2,'text_send',?3,?4,0,'t',100,1,100000,0);",
                params![&u16_id(60)[..], &rid[..], &m_dm[..], &c_id[..]],
            )?;
            tx.execute(
                "INSERT INTO room_messages (admitted_seq, id, room_membership_id, author_kind, author_key_prefix, author_name, text, timestamp, created_at_ms, deduplication_key, status)
                 VALUES (4,?1,?2,'remote',X'DEADBEEF',NULL,'Room beacon status',200,200000,'k-keep','received');",
                params![&rm_id[..], &s_id[..]],
            )?;
            Ok(())
        })
        .unwrap();

    let cancel = AtomicBool::new(false);
    let dm_target =
        mc1_store::store::message_search::SearchConversationTarget::Direct { contact_id: c_id };
    let ch_target =
        mc1_store::store::message_search::SearchConversationTarget::Channel { channel_id: ch_id };
    let rm_target = mc1_store::store::message_search::SearchConversationTarget::Room {
        room_membership_id: s_id,
    };
    let q = |raw: &str| mc1_store::store::message_search::MessageSearchFilter {
        raw_query: raw.to_owned(),
        ..Default::default()
    };
    assert_eq!(
        store
            .search_conversation_page(rid, dm_target, &q("@alice"), None, 50, &cancel)
            .unwrap()
            .hits[0]
            .id,
        m_dm
    );
    assert_eq!(
        store
            .search_conversation_page(rid, dm_target, &q("ok"), None, 50, &cancel)
            .unwrap()
            .hits[0]
            .id,
        m_short
    );
    assert_eq!(
        store
            .search_conversation_page(rid, ch_target, &q("weatherbot beacon"), None, 50, &cancel)
            .unwrap()
            .hits[0]
            .id,
        m_ch
    );
    assert_eq!(
        store
            .search_conversation_page(rid, rm_target, &q("deadbeef"), None, 50, &cancel)
            .unwrap()
            .hits[0]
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
            .search_conversation_page(rid, rm_target, &q("deadbeef"), None, 50, &cancel)
            .unwrap()
            .hits
            .is_empty()
    );
    assert_eq!(
        store
            .search_conversation_page(rid, rm_target, &q("resolved"), None, 50, &cancel)
            .unwrap()
            .hits[0]
            .id,
        rm_id
    );

    store
        .with_write_tx(|tx| {
            tx.execute("DELETE FROM messages WHERE id = ?1;", [&m_dm[..]])?;
            tx.execute("DELETE FROM room_memberships WHERE id = ?1;", [&s_id[..]])?;
            Ok(())
        })
        .unwrap();
    assert!(store.fetch_reactions(m_dm, 10).unwrap().is_empty());
    assert!(store.fetch_message_repeats(m_dm).unwrap().is_empty());
    assert!(store.fetch_pending_sends(rid).unwrap().is_empty());
    assert!(
        store
            .fetch_room_messages_for_radio(rid, s_id, None, None)
            .unwrap()
            .is_empty()
    );
    assert!(
        store
            .search_conversation_page(rid, dm_target, &q("Emergency"), None, 50, &cancel)
            .unwrap()
            .hits
            .is_empty()
    );
    assert!(
        store
            .search_conversation_page(rid, rm_target, &q("resolved"), None, 50, &cancel)
            .unwrap()
            .hits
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
                "INSERT INTO radios (radio_id, public_key, node_name, firmware_version,
                 firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels,
                 frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power,
                 latitude, longitude, manual_add_contacts, multi_acks, telemetry_mode_base,
                 telemetry_mode_loc, telemetry_mode_env, advert_location_policy)
                 VALUES (?1,?2,'Radio',12,'1.12','Heltec','2026',100,8,915000,250000,10,5,20,20,
                         0.0,0.0,0,2,2,0,0,0);",
                params![&rid[..], &[0x91u8; 32][..]],
            )?;
            tx.execute(
                "INSERT INTO messages (admitted_seq, id, radio_id, text, timestamp, created_at_ms, sort_date_ms,
                 direction_raw_value, status, text_type_raw_value, path_length, deduplication_key)
                 VALUES (1,?1,?2,'cross-feature',100,100000,100000,0,'received',0,0,'dk-seed');",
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
    let msg = reopened
        .fetch_message(mid)
        .expect("fetch message")
        .expect("message present");
    assert_eq!(msg.text, "cross-feature");
    assert!(msg.link_preview_image_data.is_none());
    assert!(msg.link_preview_icon_data.is_none());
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
    let (rid, ch_id) = (u16_id(911), u16_id(912));
    store
        .with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO radios (radio_id, public_key, node_name, firmware_version,
                 firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels,
                 frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power,
                 latitude, longitude, manual_add_contacts, multi_acks, telemetry_mode_base,
                 telemetry_mode_loc, telemetry_mode_env, advert_location_policy)
                 VALUES (?1,?2,'Radio',14,'1.19','Heltec','2026',100,8,915000,250000,10,5,20,20,
                         0.0,0.0,0,2,2,0,0,0);",
                params![&rid[..], &[0x41u8; 32][..]],
            )?;
            tx.execute(
                "INSERT INTO channels (id, radio_id, name, secret, canonical_secret, kind, unread_count)
                 VALUES (?1,?2,'Public',?3,?3,'public',0);",
                params![&ch_id[..], &rid[..], &[0x55u8; 16][..]],
            )?;
            let mut ins = tx.prepare(
                "INSERT INTO messages (admitted_seq, id, radio_id, channel_id, text, timestamp, created_at_ms, sort_date_ms,
                 direction_raw_value, status, text_type_raw_value, path_length, deduplication_key)
                 VALUES (?5,?1,?2,?3,?4,?5,?6,?6,0,'received',0,0,?7);",
            )?;
            for i in 0u32..5 {
                let ts = 1_000 + i;
                ins.execute(params![
                    &u16_id(1_000 + i)[..],
                    &rid[..],
                    &ch_id[..],
                    format!("Emergency dispatch {i}"),
                    ts,
                    i64::from(ts) * 1_000,
                    format!("dk-em-{i}"),
                ])?;
            }
            for i in 0u32..250 {
                let ts = 5_000 + i;
                ins.execute(params![
                    &u16_id(2_000 + i)[..],
                    &rid[..],
                    &ch_id[..],
                    format!("MECP/1/HEARTBEAT/{i}"),
                    ts,
                    i64::from(ts) * 1_000,
                    format!("dk-hb-{i}"),
                ])?;
            }
            Ok(())
        })
        .expect("seed");

    let cancel = AtomicBool::new(false);
    let hits = store
        .search_conversation_page(
            rid,
            mc1_store::store::message_search::SearchConversationTarget::Channel {
                channel_id: ch_id,
            },
            &mc1_store::store::message_search::MessageSearchFilter {
                raw_query: "emergency".to_owned(),
                ..Default::default()
            },
            None,
            200,
            &cancel,
        )
        .expect("search")
        .hits;
    assert_eq!(hits.len(), 5);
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

#[test]
fn channel_delete_fk_cascade_uses_seekge_without_child_table_rewinds() {
    use std::collections::{BTreeMap, BTreeSet};

    let dir = tempdir().expect("tempdir");
    let store = SqliteStore::open(StoragePaths::with_single_dir(dir.path())).expect("open store");
    let ch_id = u16_id(777);

    store
        .with_write(|conn| {
            let fk: i64 = conn.query_row("PRAGMA foreign_keys;", [], |r| r.get(0))?;
            assert_eq!(fk, 1, "PRAGMA foreign_keys must be enabled for cascade check");

            let mut root_meta: BTreeMap<i64, (String, String, String)> = BTreeMap::new();
            {
                let mut stmt = conn.prepare(
                    "SELECT rootpage, type, name, tbl_name FROM sqlite_master WHERE rootpage > 0;",
                )?;
                let mut rows = stmt.query([])?;
                while let Some(r) = rows.next()? {
                    root_meta.insert(r.get(0)?, (r.get(1)?, r.get(2)?, r.get(3)?));
                }
            }

            let mut cursor_meta: BTreeMap<i64, (String, String, String)> = BTreeMap::new();
            let mut seekge_index_tables: BTreeSet<String> = BTreeSet::new();
            let mut rewind_tables: Vec<(String, String)> = Vec::new();
            let mut stmt = conn.prepare("EXPLAIN DELETE FROM channels WHERE id = ?1;")?;
            let mut rows = stmt.query([&ch_id[..]])?;
            while let Some(r) = rows.next()? {
                let opcode: String = r.get(1)?;
                let p1: i64 = r.get(2)?;
                let p2: i64 = r.get(3)?;
                match opcode.as_str() {
                    "OpenRead" | "OpenWrite" => {
                        if let Some(meta) = root_meta.get(&p2) {
                            cursor_meta.insert(p1, meta.clone());
                        }
                    }
                    "SeekGE" => {
                        if let Some((kind, _name, tbl)) = cursor_meta.get(&p1)
                            && kind == "index"
                        {
                            seekge_index_tables.insert(tbl.clone());
                        }
                    }
                    "Rewind" => {
                        if let Some((kind, name, tbl)) = cursor_meta.get(&p1)
                            && kind == "table"
                        {
                            rewind_tables.push((tbl.clone(), name.clone()));
                        }
                    }
                    _ => {}
                }
            }

            for child_table in [
                "messages",
                "local_rx_log_entries",
                "local_pending_sends",
                "radio_channel_slots",
            ] {
                assert!(
                    seekge_index_tables.contains(child_table),
                    "expected SeekGE index range seek on child table {child_table}, saw: {seekge_index_tables:?}"
                );
                assert!(
                    !rewind_tables.iter().any(|(tbl, _)| tbl == child_table),
                    "unexpected full-table Rewind scan on {child_table}: {rewind_tables:?}"
                );
            }
            assert!(
                rewind_tables.is_empty(),
                "expected zero full-table Rewind scans during DELETE FROM channels, saw: {rewind_tables:?}"
            );
            Ok(())
        })
        .expect("explain channel delete");
}

#[test]
fn dm_region_probe_and_rx_log_dm_find_use_leading_channel_id_indexes() {
    use mc1_store::store::diagnostics::{DM_REGION_PROBE_SENDER_TS_SQL, RX_LOG_FIND_DM_SQL};
    use rusqlite::params;

    let dir = tempdir().expect("tempdir");
    let store = SqliteStore::open(StoragePaths::with_single_dir(dir.path())).expect("open store");
    let rid = u16_id(888);

    store
        .with_read(|conn| {
            let eqp = |sql: &str, p: &[&dyn rusqlite::ToSql]| -> Vec<String> {
                let mut stmt = conn
                    .prepare(&format!("EXPLAIN QUERY PLAN {sql}"))
                    .expect("prepare EQP");
                stmt.query_map(p, |r| r.get::<_, String>(3))
                    .expect("query EQP")
                    .map(|res| res.expect("detail"))
                    .collect()
            };

            let dm_probe_plan = eqp(
                DM_REGION_PROBE_SENDER_TS_SQL,
                params![&rid[..], 1_700_000_000i64, 0i64],
            );
            assert!(
                dm_probe_plan
                    .iter()
                    .any(|d| d.contains("idx_messages_ch_radio_sender_ts")),
                "expected DM_REGION_PROBE_SENDER_TS_SQL to use idx_messages_ch_radio_sender_ts, got: {dm_probe_plan:?}"
            );

            let rx_dm_plan = eqp(
                RX_LOG_FIND_DM_SQL,
                params![&rid[..], 1_700_000_000i64, 2i64, &[0xA0u8][..]],
            );
            assert!(
                rx_dm_plan
                    .iter()
                    .any(|d| d.contains("idx_local_rx_log_ch_radio_sts")),
                "expected RX_LOG_FIND_DM_SQL to use idx_local_rx_log_ch_radio_sts, got: {rx_dm_plan:?}"
            );
            Ok(())
        })
        .expect("explain query plans");
}

#[test]
fn node_status_snapshot_queries_use_sample_kind_and_latest_battery_indexes() {
    use mc1_store::backup::dto::{
        LppSensorType, NeighborSnapshotEntryDto, TelemetrySnapshotEntryDto,
    };
    use mc1_store::store::NodeStatusMetrics;
    use mc1_store::store::diagnostics::{
        SNAPSHOT_LATEST_BATTERY_SQL, SNAPSHOT_LATEST_REMOTE_BY_KIND_SINCE_SQL,
        SNAPSHOT_LATEST_REMOTE_BY_KIND_SQL, SNAPSHOT_LATEST_REMOTE_BY_KIND_TS_SQL,
        SNAPSHOT_LATEST_TELEMETRY_BATTERY_SQL, SNAPSHOT_OLDER_NEIGHBOR_JSON_SQL,
        SNAPSHOT_PREV_NEIGHBOR_SQL, SNAPSHOT_PREV_STATUS_SQL,
    };
    use rusqlite::params;

    let dir = tempdir().expect("tempdir");
    let store = SqliteStore::open(StoragePaths::with_single_dir(dir.path())).expect("open store");
    let pk = [0x5A; 32];
    let now_ms: i64 = 1_750_000_000_000;

    let status_old = store
        .record_node_status_snapshot(
            &pk,
            Some(&NodeStatusMetrics {
                battery_millivolts: Some(3_750),
                uptime_seconds: Some(1_000),
                ..Default::default()
            }),
            None,
            None,
            None,
            now_ms - 3_600_000,
        )
        .unwrap();
    assert_eq!(status_old.len(), 1);
    let nb_old = store
        .record_node_status_snapshot(
            &pk,
            None,
            None,
            Some(&[NeighborSnapshotEntryDto {
                public_key_prefix: vec![0x01, 0x02, 0x03, 0x04],
                seconds_ago: 10,
                snr: 5.0,
            }]),
            None,
            now_ms - 2_400_000,
        )
        .unwrap();
    assert_eq!(nb_old.len(), 1);
    let tel_batt = store
        .record_node_status_snapshot(
            &pk,
            None,
            Some(&[TelemetrySnapshotEntryDto {
                channel: 1,
                is_mcu_temperature: false,
                sensor_type: LppSensorType::Voltage,
                value: 3.96,
            }]),
            None,
            Some((37.7, -122.4, Some(10.0))),
            now_ms - 1_200_000,
        )
        .unwrap();
    assert_eq!(tel_batt.len(), 2);

    assert_eq!(
        store
            .fetch_status_baseline(&pk, now_ms)
            .unwrap()
            .unwrap()
            .id,
        status_old[0]
    );
    assert_eq!(
        store
            .fetch_neighbor_baseline(&pk, now_ms)
            .unwrap()
            .0
            .unwrap()
            .id,
        nb_old[0]
    );
    assert_eq!(
        store
            .fetch_latest_battery_snapshots(&[pk.to_vec()])
            .unwrap()[&pk.to_vec()]
            .id,
        tel_batt[0]
    );
    assert_eq!(
        store
            .fetch_latest_telemetry_battery_snapshots(&[pk.to_vec()])
            .unwrap()[&pk.to_vec()]
            .id,
        tel_batt[0]
    );

    store
        .with_read(|conn| {
            let eqp = |sql: &str, p: &[&dyn rusqlite::ToSql]| -> Vec<String> {
                let mut stmt = conn
                    .prepare(&format!("EXPLAIN QUERY PLAN {sql}"))
                    .expect("prepare EQP");
                stmt.query_map(p, |r| r.get::<_, String>(3))
                    .expect("query EQP")
                    .map(|res| res.expect("detail"))
                    .collect()
            };

            for (label, sql, args) in [
                (
                    "SNAPSHOT_PREV_STATUS_SQL",
                    SNAPSHOT_PREV_STATUS_SQL,
                    params![&pk[..], now_ms],
                ),
                (
                    "SNAPSHOT_PREV_NEIGHBOR_SQL",
                    SNAPSHOT_PREV_NEIGHBOR_SQL,
                    params![&pk[..], now_ms, now_ms - 86_400_000],
                ),
                (
                    "SNAPSHOT_OLDER_NEIGHBOR_JSON_SQL",
                    SNAPSHOT_OLDER_NEIGHBOR_JSON_SQL,
                    params![&pk[..], now_ms, now_ms - 86_400_000, 512i64],
                ),
                (
                    "SNAPSHOT_LATEST_REMOTE_BY_KIND_SQL",
                    SNAPSHOT_LATEST_REMOTE_BY_KIND_SQL,
                    params![&pk[..], "telemetry"],
                ),
                (
                    "SNAPSHOT_LATEST_REMOTE_BY_KIND_SINCE_SQL",
                    SNAPSHOT_LATEST_REMOTE_BY_KIND_SINCE_SQL,
                    params![&pk[..], "status", now_ms - 900_000],
                ),
                (
                    "SNAPSHOT_LATEST_REMOTE_BY_KIND_TS_SQL",
                    SNAPSHOT_LATEST_REMOTE_BY_KIND_TS_SQL,
                    params![&pk[..], "neighbors", now_ms],
                ),
            ] {
                let plan = eqp(sql, args);
                assert!(
                    plan.iter()
                        .any(|d| d.contains("idx_local_node_status_pk_kind_ts")),
                    "expected {label} to use idx_local_node_status_pk_kind_ts, got: {plan:?}"
                );
            }

            for (label, sql) in [
                ("SNAPSHOT_LATEST_BATTERY_SQL", SNAPSHOT_LATEST_BATTERY_SQL),
                (
                    "SNAPSHOT_LATEST_TELEMETRY_BATTERY_SQL",
                    SNAPSHOT_LATEST_TELEMETRY_BATTERY_SQL,
                ),
            ] {
                let plan = eqp(sql, params![&pk[..]]);
                assert!(
                    plan.iter()
                        .any(|d| d.contains("idx_local_node_status_latest_battery")),
                    "expected {label} to use idx_local_node_status_latest_battery, got: {plan:?}"
                );
            }

            let watchlist_reconcile_plan = eqp(
                "SELECT EXISTS(SELECT 1 FROM local_node_status_snapshots WHERE node_public_key = ?1 AND self_radio_id IS NULL AND battery_millivolts IS NOT NULL AND timestamp_ms > ?2);",
                params![&pk[..], now_ms - 2_000_000],
            );
            assert!(
                watchlist_reconcile_plan
                    .iter()
                    .any(|d| d.contains("idx_local_node_status_latest_battery")),
                "expected watchlist battery reconciliation EXISTS to use idx_local_node_status_latest_battery, got: {watchlist_reconcile_plan:?}"
            );

            Ok(())
        })
        .expect("snapshot explain query plans");
}

#[test]
fn syncing_two_identical_secret_slots_binds_both_to_one_channel_id() {
    use mc1_codecs::ChannelSlotIndex;
    use mc1_store::channel_slots::{ChannelBatchSyncPlan, ChannelSlotUpsert};
    use rusqlite::params;
    use std::collections::BTreeSet;

    let dir = tempdir().expect("tempdir");
    let store = SqliteStore::open(StoragePaths::with_single_dir(dir.path())).expect("open store");
    let rid = u16_id(901);
    store
        .with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO radios (radio_id, public_key, node_name, firmware_version,
                 firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels,
                 frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power,
                 latitude, longitude, manual_add_contacts, multi_acks, telemetry_mode_base,
                 telemetry_mode_loc, telemetry_mode_env, advert_location_policy)
                 VALUES (?1,?2,'Radio',14,'1.19','Heltec','2026',100,8,915000,250000,10,5,20,20,
                         0.0,0.0,0,2,2,0,0,0);",
                params![&rid[..], &[0x61u8; 32][..]],
            )?;
            Ok(())
        })
        .unwrap();

    let shared_secret = [0x42u8; 16];
    let slots = store
        .apply_channel_batch_sync_plan(
            rid,
            &ChannelBatchSyncPlan {
                upserts: vec![
                    ChannelSlotUpsert::InsertNew {
                        slot: ChannelSlotIndex(1),
                        name: "Ops".to_owned(),
                        secret: meshcore::Secret::new(shared_secret),
                    },
                    ChannelSlotUpsert::InsertNew {
                        slot: ChannelSlotIndex(3),
                        name: "Ops".to_owned(),
                        secret: meshcore::Secret::new(shared_secret),
                    },
                ],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap();

    assert_eq!(slots.len(), 2);
    assert_eq!(slots[0].id, slots[1].id);
    let ch_id = slots[0].id.0;
    assert_eq!(
        ch_id,
        mc1_store::codec::uuid_v5::derive_channel_id(&rid, &shared_secret)
    );
    assert_eq!(
        store.fetch_channel_id_for_slot(rid, 1).unwrap(),
        Some(ch_id)
    );
    assert_eq!(
        store.fetch_channel_id_for_slot(rid, 3).unwrap(),
        Some(ch_id)
    );
    assert_eq!(
        store.fetch_slots_for_channel(rid, ch_id).unwrap(),
        vec![1, 3]
    );
    let channels = store.fetch_channels(rid).unwrap();
    assert_eq!(channels.len(), 1);
    assert_eq!(channels[0].id, ch_id);
    assert_eq!(channels[0].slot_index, Some(1));
}

#[test]
fn delete_channel_cascades_children_scrubs_rx_log_and_redecrypts_on_rejoin() {
    use mc1_codecs::ChannelSlotIndex;
    use mc1_store::channel_slots::{ChannelBatchSyncPlan, ChannelSlotUpsert};
    use mc1_store::store::RxLogEntryDto;
    use mc1_store::store::diagnostics::{
        DECRYPT_STATUS_NO_MATCHING_KEY, DECRYPT_STATUS_SUCCESS, RxLogDecryptionUpdate,
    };
    use meshcore::{ChannelSecret, PayloadType, RouteType, decode_hex, decrypt_channel};
    use rusqlite::params;
    use serde_json::Value;
    use std::collections::BTreeSet;

    let vectors: Value = serde_json::from_str(include_str!(
        "../../../fixtures/protocol/protocol_vectors.json"
    ))
    .expect("parse protocol vectors");
    let vec_entry = vectors["channelCrypto"]
        .as_array()
        .unwrap()
        .iter()
        .find(|e| e["status"].as_str() == Some("success"))
        .expect("channelCrypto success vector");
    let raw_secret = decode_hex(vec_entry["secretHex"].as_str().unwrap()).unwrap();
    let secret_16: [u8; 16] = raw_secret[..16].try_into().unwrap();
    let payload_bytes = decode_hex(vec_entry["payloadHex"].as_str().unwrap()).unwrap();
    let expected_ts = vec_entry["timestamp"].as_u64().unwrap() as u32;
    let expected_text = vec_entry["text"].as_str().unwrap().to_owned();

    let dir = tempdir().expect("tempdir");
    let store = SqliteStore::open(StoragePaths::with_single_dir(dir.path())).expect("open store");
    let rid = u16_id(920);
    store
        .with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO radios (radio_id, public_key, node_name, firmware_version,
                 firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels,
                 frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power,
                 latitude, longitude, manual_add_contacts, multi_acks, telemetry_mode_base,
                 telemetry_mode_loc, telemetry_mode_env, advert_location_policy)
                 VALUES (?1,?2,'Radio',14,'1.19','Heltec','2026',100,8,915000,250000,10,5,20,20,
                         0.0,0.0,0,2,2,0,0,0);",
                params![&rid[..], &[0x71u8; 32][..]],
            )?;
            Ok(())
        })
        .unwrap();

    let initial_slots = store
        .apply_channel_batch_sync_plan(
            rid,
            &ChannelBatchSyncPlan {
                upserts: vec![ChannelSlotUpsert::InsertNew {
                    slot: ChannelSlotIndex(2),
                    name: "SecretOps".to_owned(),
                    secret: meshcore::Secret::new(secret_16),
                }],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap();
    let ch_id = initial_slots[0].id.0;

    let msg_id = u16_id(921);
    let ps_id = u16_id(922);
    let rx_id = u16_id(923);
    store
        .with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO messages (admitted_seq, id, radio_id, channel_id, text, timestamp, created_at_ms, sort_date_ms,
                 direction_raw_value, status, text_type_raw_value, path_length, deduplication_key)
                 VALUES (1,?1,?2,?3,'classified',100,100000,100000,1,'pending',0,0,'dk-921');",
                params![&msg_id[..], &rid[..], &ch_id[..]],
            )?;
            tx.execute(
                "INSERT INTO local_pending_sends (id, radio_id, kind, message_id, channel_id,
                 is_resend, message_text, message_timestamp, sequence, enqueued_at_ms, attempt_count)
                 VALUES (?1,?2,'text_send',?3,?4,0,'classified',100,1,100000,0);",
                params![&ps_id[..], &rid[..], &msg_id[..], &ch_id[..]],
            )?;
            Ok(())
        })
        .unwrap();

    store
        .save_rx_log_entry(RxLogEntryDto {
            id: rx_id,
            radio_id: rid,
            received_at_ms: 200_000,
            snr: Some(5.5),
            rssi: Some(-82),
            route_type: i64::from(RouteType::Flood as u8),
            payload_type: i64::from(PayloadType::GroupText.as_byte()),
            payload_version: 0,
            transport_code: None,
            path_length: 1,
            path_nodes: vec![0xAA],
            packet_payload: payload_bytes.clone(),
            raw_payload: payload_bytes.clone(),
            packet_hash: "deadbeef00112233".to_owned(),
            channel_id: Some(ch_id),
            channel_name: Some("SecretOps".to_owned()),
            decrypt_status: DECRYPT_STATUS_SUCCESS,
            from_contact_name: None,
            to_contact_name: None,
            sender_timestamp: Some(i64::from(expected_ts)),
            region_scope: None,
            region_scope_matches: Vec::new(),
            payload_type_bits: i64::from(PayloadType::GroupText.as_byte()),
            decoded_text: Some(expected_text.clone()),
            datagram_data_type: Some(1),
            datagram_data: Some(vec![0xDE, 0xAD]),
            summary: Default::default(),
        })
        .unwrap();

    assert!(store.fetch_message(msg_id).unwrap().is_some());
    assert_eq!(store.fetch_pending_sends(rid).unwrap().len(), 1);
    assert!(store.delete_channel(ch_id).unwrap());

    assert!(store.fetch_channel_by_id(ch_id).unwrap().is_none());
    assert!(store.fetch_message(msg_id).unwrap().is_none());
    assert!(store.fetch_pending_sends(rid).unwrap().is_empty());
    assert!(store.fetch_radio_channel_slots(rid).unwrap().is_empty());

    let scrubbed = store.fetch_rx_log_entries(rid, 10).unwrap();
    assert_eq!(scrubbed.len(), 1);
    assert_eq!(scrubbed[0].id, rx_id);
    assert_eq!(scrubbed[0].channel_id, None);
    assert_eq!(scrubbed[0].channel_name, None);
    assert_eq!(scrubbed[0].sender_timestamp, None);
    assert_eq!(scrubbed[0].decoded_text, None);
    assert_eq!(scrubbed[0].datagram_data_type, None);
    assert_eq!(scrubbed[0].datagram_data, None);
    assert_eq!(scrubbed[0].decrypt_status, DECRYPT_STATUS_NO_MATCHING_KEY);
    assert_eq!(scrubbed[0].packet_payload, payload_bytes);
    assert_eq!(scrubbed[0].raw_payload, payload_bytes);

    let rejoined_slots = store
        .apply_channel_batch_sync_plan(
            rid,
            &ChannelBatchSyncPlan {
                upserts: vec![ChannelSlotUpsert::InsertNew {
                    slot: ChannelSlotIndex(4),
                    name: "SecretOpsRejoined".to_owned(),
                    secret: meshcore::Secret::new(secret_16),
                }],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap();
    let rejoined_ch_id = rejoined_slots[0].id.0;
    assert_eq!(rejoined_ch_id, ch_id);
    assert_eq!(
        rejoined_ch_id,
        mc1_store::codec::uuid_v5::derive_channel_id(&rid, &secret_16)
    );
    assert!(
        !store
            .has_entity_tombstone(SyncEntityKind::Channels, &rejoined_ch_id)
            .unwrap()
    );

    let pending_rx = store
        .fetch_entries_by_decrypt_status(rid, DECRYPT_STATUS_NO_MATCHING_KEY)
        .unwrap();
    assert_eq!(pending_rx.len(), 1);
    let ch_secret = ChannelSecret::from_16(secret_16);
    let decrypted = decrypt_channel(&pending_rx[0].packet_payload, &ch_secret).unwrap();
    assert_eq!(decrypted.timestamp_secs, expected_ts);
    assert_eq!(decrypted.text, expected_text);

    store
        .batch_update_rx_log_decryption(&[RxLogDecryptionUpdate {
            id: pending_rx[0].id,
            channel_id: Some(rejoined_ch_id),
            channel_name: Some("SecretOpsRejoined".to_owned()),
            sender_timestamp: Some(decrypted.timestamp_secs),
            decoded_text: Some(decrypted.text),
            datagram_data_type: None,
            datagram_data: None,
        }])
        .unwrap();

    let restored = store
        .find_channel_rx_log_entry(rid, rejoined_ch_id, expected_ts)
        .unwrap()
        .expect("redecrypted rx log entry");
    assert_eq!(restored.id, rx_id);
    assert_eq!(restored.channel_id, Some(rejoined_ch_id));
    assert_eq!(restored.channel_name.as_deref(), Some("SecretOpsRejoined"));
    assert_eq!(restored.decrypt_status, DECRYPT_STATUS_SUCCESS);
    assert_eq!(
        restored.decoded_text.as_deref(),
        Some(expected_text.as_str())
    );
    assert_eq!(restored.sender_timestamp, Some(i64::from(expected_ts)));
}

fn seed_radio_and_contact(tx: &rusqlite::Transaction<'_>, rid: [u8; 16], cid: [u8; 16]) {
    use rusqlite::params;
    let pk_radio = [rid[15].wrapping_add(1); 32];
    let pk_contact = [cid[15].wrapping_add(0x40); 32];
    tx.execute(
        "INSERT INTO radios (radio_id, public_key, node_name, firmware_version, firmware_version_string,
         manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth, spreading_factor,
         coding_rate, tx_power, max_tx_power, latitude, longitude, manual_add_contacts, multi_acks,
         telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env, advert_location_policy)
         VALUES (?1,?2,'Radio',11,'1.11.0','M','2026',100,8,915000,250000,10,5,20,20,0.0,0.0,0,2,2,0,0,0);",
        params![&rid[..], &pk_radio[..]],
    )
    .unwrap();
    tx.execute(
        "INSERT INTO contacts (id, radio_id, public_key, name, type_raw_value, flags, out_path_length, out_path,
         last_advert_timestamp, latitude, longitude, rf_last_modified_secs, is_blocked, unread_count)
         VALUES (?1,?2,?3,'Alice',1,0,255,X'',0,0.0,0.0,0,0,0);",
        params![&cid[..], &rid[..], &pk_contact[..]],
    )
    .unwrap();
}

fn seed_channel(
    tx: &rusqlite::Transaction<'_>,
    ch_id: [u8; 16],
    rid: [u8; 16],
    name: &str,
    secret_byte: u8,
) {
    use rusqlite::params;
    let secret = [secret_byte; 16];
    tx.execute(
        "INSERT INTO channels (id, radio_id, name, secret, canonical_secret, kind, unread_count)
         VALUES (?1,?2,?3,?4,?4,'private',0);",
        params![&ch_id[..], &rid[..], name, &secret[..]],
    )
    .unwrap();
}

#[test]
fn polymorphic_pending_sends_check_constraints_and_cascades() {
    use mc1_codecs::reactions::generate_message_hash;
    use mc1_store::backup::dto::RoomPostAuthor;
    use mc1_store::backup::dto::{
        BroadcastDeliveryStatus, DmDeliveryStatus, MessageDto, MessagePayloadKind, MessageStatus,
        ReactionStatus, RoomMessageDto, RoomMessageStatus,
    };
    use mc1_store::store::messages::{MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING};
    use mc1_store::store::rooms::RoomMembershipPresentation;
    use mc1_store::store::{
        OutgoingReactionInput, PendingSendDestination, PendingSendDto, PendingSendTarget,
    };
    use rusqlite::params;

    let dir = tempdir().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap();
    let rid = u16_id(1001);
    let cid = u16_id(1002);
    let ch_id = u16_id(1003);
    store
        .with_write_tx(|tx| {
            seed_radio_and_contact(tx, rid, cid);
            seed_channel(tx, ch_id, rid, "Ops", 0x55);
            Ok(())
        })
        .unwrap();

    let mk_msg = |id, contact_id, channel_id, text: &str, kind, dir_val, status| MessageDto {
        ack_code: None,
        admitted_seq: 0,
        channel_id,
        contact_id,
        contains_self_mention: false,
        created_at_ms: 1_700_000_100_000,
        deduplication_key: None,
        direction: dir_val,
        failure_seen: false,
        has_inline_media: false,
        has_wire_send_time: true,
        heard_repeats: 0,
        id,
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
        payload_kind: kind,
        radio_id: rid,
        reaction_summary: None,
        region_scope: None,
        region_scope_matches: Vec::new(),
        reply_to_id: None,
        retry_attempt: 0,
        round_trip_time: None,
        route_type: None,
        rssi: None,
        send_count: 1,
        sender_key_prefix: None,
        sender_node_name: Some("Alice".to_owned()),
        sender_timestamp: Some(1_700_000_100),
        snr: None,
        sort_date_ms: 1_700_000_100_000,
        status,
        text: text.to_owned(),
        text_type: 0,
        timestamp: 1_700_000_100,
        timestamp_corrected: false,
        transport_raw_value: None,
        updated_at_ms: 0,
    };

    let dm_msg_id = u16_id(1010);
    let dg_msg_id = u16_id(1011);
    let target_msg_id = u16_id(1012);
    store
        .save_message(&mk_msg(
            dm_msg_id,
            Some(cid),
            None,
            "dm out",
            MessagePayloadKind::Text,
            MESSAGE_DIRECTION_OUTGOING,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Pending),
        ))
        .unwrap();
    store
        .save_message(&mk_msg(
            dg_msg_id,
            None,
            Some(ch_id),
            "im4:ABCD",
            MessagePayloadKind::McoImage,
            MESSAGE_DIRECTION_OUTGOING,
            MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Pending),
        ))
        .unwrap();
    store
        .save_message(&mk_msg(
            target_msg_id,
            Some(cid),
            None,
            "react target",
            MessagePayloadKind::Text,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();

    let sess = store
        .reuse_or_create_room_membership(&RoomMembershipPresentation {
            radio_id: rid,
            public_key: vec![0x77; 32],
            name: "OpsRoom".to_owned(),
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    let rm_id = u16_id(1013);
    store
        .insert_outgoing_room_message(&RoomMessageDto {
            ack_code: None,
            admitted_seq: 0,
            author: RoomPostAuthor::SelfLocal,
            author_name: None,
            created_at_ms: 1_700_000_200_000,
            deduplication_key: "rm-out-1".to_owned(),
            failure_seen: false,
            has_inline_media: false,
            id: rm_id,
            max_retry_attempts: 3,
            retry_attempt: 0,
            room_membership_id: sess.id,
            round_trip_time: None,
            status: RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Pending),
            text: "room out".to_owned(),
            timestamp: 1_700_000_200,
            updated_at_ms: 0,
        })
        .unwrap();

    let mk_pending = |id, target| PendingSendDto {
        id,
        radio_id: rid,
        target,
        is_resend: false,
        is_single_attempt: false,
        is_transmitted: false,
        message_text: "payload".to_owned(),
        message_timestamp: 1_700_000_100,
        local_node_name: None,
        sequence: 0,
        enqueued_at_ms: 1_700_000_100_000,
        attempt_count: Some(0),
        next_wire_attempt: 0,
        ack_codes: None,
        ack_sent_at_ms: None,
        ack_deadline_ms: None,
    };

    let ps_text = mk_pending(
        u16_id(1020),
        PendingSendTarget::TextSend {
            message_id: dm_msg_id,
            destination: PendingSendDestination::Direct(cid),
        },
    );
    let ps_dg = mk_pending(
        u16_id(1021),
        PendingSendTarget::DatagramSend {
            message_id: dg_msg_id,
            channel_id: ch_id,
        },
    );
    let ps_room = mk_pending(
        u16_id(1022),
        PendingSendTarget::RoomPostSend {
            room_message_id: rm_id,
        },
    );
    assert_eq!(
        store
            .insert_pending_send_assigning_sequence(&ps_text)
            .unwrap(),
        1
    );
    assert_eq!(
        store
            .insert_pending_send_assigning_sequence(&ps_dg)
            .unwrap(),
        2
    );
    assert_eq!(
        store
            .insert_pending_send_assigning_sequence(&ps_room)
            .unwrap(),
        3
    );

    let dm_hash = generate_message_hash("react target", 1_700_000_100);
    let rx_id = u16_id(1023);
    let admitted = store
        .admit_outgoing_reaction(&OutgoingReactionInput {
            id: rx_id,
            radio_id: rid,
            target_message_id: target_msg_id,
            contact_id: Some(cid),
            channel_id: None,
            sender_name: "Me".to_owned(),
            raw_text: format!("🔥\n{dm_hash}"),
            timestamp: 1_700_000_150,
            created_at_ms: 1_700_000_150_000,
        })
        .unwrap()
        .expect("reaction admitted");
    assert_eq!(admitted.reaction.status, ReactionStatus::OutgoingPending);
    assert_eq!(admitted.pending_send.sequence, 4);

    let all = store.fetch_pending_sends(rid).unwrap();
    assert_eq!(all.len(), 4);
    assert!(matches!(all[0].target, PendingSendTarget::TextSend { .. }));
    assert!(matches!(
        all[1].target,
        PendingSendTarget::DatagramSend { .. }
    ));
    assert!(matches!(
        all[2].target,
        PendingSendTarget::RoomPostSend { .. }
    ));
    assert!(matches!(
        all[3].target,
        PendingSendTarget::ReactionSend { .. }
    ));

    store
        .with_write_tx(|tx| {
            assert!(tx.execute(
                "INSERT INTO local_pending_sends (id, radio_id, kind, message_id, contact_id, is_resend, message_text, message_timestamp, sequence, enqueued_at_ms)
                 VALUES (?1, ?2, 'reaction_send', ?3, ?4, 0, 'x', 1, 99, 1000);",
                params![&u16_id(1090)[..], &rid[..], &dm_msg_id[..], &cid[..]],
            ).is_err());
            assert!(tx.execute(
                "INSERT INTO local_pending_sends (id, radio_id, kind, message_id, contact_id, channel_id, is_resend, message_text, message_timestamp, sequence, enqueued_at_ms)
                 VALUES (?1, ?2, 'text_send', ?3, ?4, ?5, 0, 'x', 1, 100, 1000);",
                params![&u16_id(1091)[..], &rid[..], &dm_msg_id[..], &cid[..], &ch_id[..]],
            ).is_err());
            assert!(tx.execute(
                "INSERT INTO local_pending_sends (id, radio_id, kind, room_message_id, channel_id, is_resend, message_text, message_timestamp, sequence, enqueued_at_ms)
                 VALUES (?1, ?2, 'room_post_send', ?3, ?4, 0, 'x', 1, 101, 1000);",
                params![&u16_id(1092)[..], &rid[..], &rm_id[..], &ch_id[..]],
            ).is_err());
            Ok(())
        })
        .unwrap();

    assert_eq!(
        store
            .stage_pending_send_for_retry(
                dm_msg_id,
                Some("dm retried"),
                &mk_pending(u16_id(1024), ps_text.target),
            )
            .unwrap(),
        Some((5, false))
    );
    assert_eq!(
        store
            .stage_pending_send_for_retry(
                target_msg_id,
                None,
                &mk_pending(u16_id(1025), ps_text.target),
            )
            .unwrap(),
        None
    );
    assert_eq!(
        store
            .stage_pending_reaction_send_for_retry(
                rx_id,
                &mk_pending(
                    u16_id(1026),
                    PendingSendTarget::ReactionSend {
                        reaction_id: rx_id,
                        destination: PendingSendDestination::Direct(cid),
                    },
                ),
            )
            .unwrap(),
        Some(6)
    );
    assert_eq!(
        store
            .stage_pending_room_post_for_retry(rm_id, &mk_pending(u16_id(1027), ps_room.target))
            .unwrap(),
        Some(7)
    );

    let _ = store
        .delete_message_with_parent_recompute(target_msg_id)
        .unwrap();
    assert!(store.fetch_reaction(rx_id).unwrap().is_none());
    assert!(!store.has_pending_reaction_send(rx_id).unwrap());
    assert_eq!(
        store
            .stage_pending_reaction_send_for_retry(
                rx_id,
                &mk_pending(
                    u16_id(1028),
                    PendingSendTarget::ReactionSend {
                        reaction_id: rx_id,
                        destination: PendingSendDestination::Direct(cid),
                    },
                ),
            )
            .unwrap(),
        None
    );

    let _ = store
        .delete_message_with_parent_recompute(dm_msg_id)
        .unwrap();
    assert!(!store.has_pending_send(dm_msg_id).unwrap());
    assert_eq!(
        store
            .stage_pending_send_for_retry(
                dm_msg_id,
                None,
                &mk_pending(u16_id(1029), ps_text.target),
            )
            .unwrap(),
        None
    );

    let _ = store
        .delete_message_with_parent_recompute(dg_msg_id)
        .unwrap();
    assert!(!store.has_pending_send(dg_msg_id).unwrap());

    let _ = store.delete_room_membership(sess.id).unwrap();
    assert!(!store.has_pending_room_post_send(rm_id).unwrap());
    assert_eq!(
        store
            .stage_pending_room_post_for_retry(rm_id, &mk_pending(u16_id(1030), ps_room.target))
            .unwrap(),
        None
    );
    assert!(store.fetch_pending_sends(rid).unwrap().is_empty());
}

#[test]
fn reaction_partial_indexes_explain_query_plan_and_delivery_status_transitions() {
    use mc1_codecs::reactions::{ReactionSummaryEntry, generate_message_hash};
    use mc1_store::backup::dto::{
        MessageDto, MessagePayloadKind, MessageStatus, ReactionDto, ReactionStatus,
    };
    use mc1_store::store::OutgoingReactionInput;
    use mc1_store::store::messages::MESSAGE_DIRECTION_INCOMING;

    let dir = tempdir().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap();
    let rid = u16_id(1101);
    let cid = u16_id(1102);
    let ch_id = u16_id(1103);
    store
        .with_write_tx(|tx| {
            seed_radio_and_contact(tx, rid, cid);
            seed_channel(tx, ch_id, rid, "General", 0x66);
            Ok(())
        })
        .unwrap();

    let explain = |sql: &str| -> String {
        store
            .with_read(|conn| {
                let mut stmt = conn.prepare(&format!("EXPLAIN QUERY PLAN {sql}"))?;
                let rows = stmt
                    .query_map([], |r| r.get::<_, String>(3))?
                    .collect::<Result<Vec<_>, _>>()?;
                Ok(rows.join(" | "))
            })
            .unwrap()
    };

    let plan_active = explain(
        "SELECT id FROM reactions WHERE radio_id = X'00' AND (status_raw_value = 1 OR status_raw_value = 4) ORDER BY received_at_ms ASC;",
    );
    assert!(
        plan_active.contains("idx_reactions_radio_outgoing_active"),
        "expected idx_reactions_radio_outgoing_active, got: {plan_active}"
    );

    let plan_dm_unseen = explain(
        "SELECT contact_id, received_at_ms FROM reactions WHERE contact_id IS NOT NULL AND +radio_id = X'00' AND status_raw_value = 4 AND failure_seen = 0;",
    );
    assert!(
        plan_dm_unseen.contains("idx_reactions_failed_unseen"),
        "expected idx_reactions_failed_unseen for DM unseen query, got: {plan_dm_unseen}"
    );

    let plan_ch_unseen = explain(
        "SELECT DISTINCT m.channel_id FROM reactions r INNER JOIN messages m ON m.id = r.message_id WHERE r.contact_id IS NULL AND r.radio_id = X'00' AND r.status_raw_value = 4 AND r.failure_seen = 0 AND m.channel_id IS NOT NULL;",
    );
    assert!(
        plan_ch_unseen.contains("idx_reactions_failed_unseen"),
        "expected idx_reactions_failed_unseen for channel unseen query, got: {plan_ch_unseen}"
    );

    let plan_dm_seen = explain(
        "UPDATE reactions SET failure_seen = 1 WHERE contact_id = X'00' AND status_raw_value = 4 AND failure_seen = 0;",
    );
    assert!(
        plan_dm_seen.contains("idx_reactions_failed_unseen"),
        "expected idx_reactions_failed_unseen for DM mark_failed_sends_seen, got: {plan_dm_seen}"
    );

    let plan_ch_seen = explain(
        "UPDATE reactions SET failure_seen = 1 WHERE contact_id IS NULL AND radio_id = X'00' AND status_raw_value = 4 AND failure_seen = 0 AND EXISTS (SELECT 1 FROM messages m WHERE m.id = reactions.message_id AND m.channel_id = X'01' AND m.radio_id = X'00');",
    );
    assert!(
        plan_ch_seen.contains("idx_reactions_failed_unseen"),
        "expected idx_reactions_failed_unseen for channel mark_failed_sends_seen, got: {plan_ch_seen}"
    );

    let mk_in = |id, contact_id, channel_id, text: &str, ts| MessageDto {
        ack_code: None,
        admitted_seq: 0,
        channel_id,
        contact_id,
        contains_self_mention: false,
        created_at_ms: i64::from(ts) * 1_000,
        deduplication_key: None,
        direction: MESSAGE_DIRECTION_INCOMING,
        failure_seen: false,
        has_inline_media: false,
        has_wire_send_time: true,
        heard_repeats: 0,
        id,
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
        payload_kind: MessagePayloadKind::Text,
        radio_id: rid,
        reaction_summary: None,
        region_scope: None,
        region_scope_matches: Vec::new(),
        reply_to_id: None,
        retry_attempt: 0,
        round_trip_time: None,
        route_type: None,
        rssi: None,
        send_count: 1,
        sender_key_prefix: None,
        sender_node_name: Some("Alice".to_owned()),
        sender_timestamp: Some(ts),
        snr: None,
        sort_date_ms: i64::from(ts) * 1_000,
        status: MessageStatus::Received,
        text: text.to_owned(),
        text_type: 0,
        timestamp: ts,
        timestamp_corrected: false,
        transport_raw_value: None,
        updated_at_ms: 0,
    };

    let dm_target = u16_id(1110);
    let ch_target = u16_id(1111);
    store
        .save_message(&mk_in(dm_target, Some(cid), None, "dm hi", 1_700_001_000))
        .unwrap();
    store
        .save_message(&mk_in(ch_target, None, Some(ch_id), "ch hi", 1_700_001_001))
        .unwrap();

    let dm_hash = generate_message_hash("dm hi", 1_700_001_000);
    store
        .admit_reaction(&ReactionDto {
            id: u16_id(1120),
            message_id: dm_target,
            emoji: "👍".to_owned(),
            sender_name: "Alice".to_owned(),
            message_hash: dm_hash.clone(),
            raw_text: format!("👍\n{dm_hash}"),
            received_at_ms: 100_000,
            contact_id: Some(cid),
            radio_id: rid,
            status: ReactionStatus::Incoming,
            failure_seen: false,
            updated_at_ms: 0,
        })
        .unwrap();

    let dm_rx_id = u16_id(1121);
    store
        .admit_outgoing_reaction(&OutgoingReactionInput {
            id: dm_rx_id,
            radio_id: rid,
            target_message_id: dm_target,
            contact_id: Some(cid),
            channel_id: None,
            sender_name: "Me".to_owned(),
            raw_text: format!("👍\n{dm_hash}"),
            timestamp: 1_700_001_010,
            created_at_ms: 110_000,
        })
        .unwrap()
        .expect("dm outgoing reaction");
    let ch_hash = generate_message_hash("ch hi", 1_700_001_001);
    let ch_rx_id = u16_id(1122);
    store
        .admit_outgoing_reaction(&OutgoingReactionInput {
            id: ch_rx_id,
            radio_id: rid,
            target_message_id: ch_target,
            contact_id: None,
            channel_id: Some(ch_id),
            sender_name: "Me".to_owned(),
            raw_text: format!("🔥@[Alice]\n{ch_hash}"),
            timestamp: 1_700_001_011,
            created_at_ms: 111_000,
        })
        .unwrap()
        .expect("channel outgoing reaction");

    assert_eq!(
        store
            .fetch_message(dm_target)
            .unwrap()
            .unwrap()
            .reaction_summary
            .as_deref(),
        Some("👍:1")
    );
    assert_eq!(
        store
            .fetch_message(ch_target)
            .unwrap()
            .unwrap()
            .reaction_summary,
        None
    );
    assert_eq!(store.fetch_active_outgoing_reactions(rid).unwrap().len(), 2);

    let fail_dm = store
        .update_reaction_status(dm_rx_id, ReactionStatus::OutgoingFailed)
        .unwrap()
        .unwrap();
    assert_eq!(fail_dm.summary.as_deref(), Some("👍:1"));
    let fail_ch = store
        .update_reaction_status(ch_rx_id, ReactionStatus::OutgoingFailed)
        .unwrap()
        .unwrap();
    assert_eq!(fail_ch.summary, None);

    let failed_keys = store.fetch_failed_send_conversation_keys(rid).unwrap();
    assert!(failed_keys.contact_ids.contains(&cid));
    assert!(failed_keys.channel_ids.contains(&ch_id));
    assert_eq!(failed_keys.unseen_failed_dm_count, 1);

    store.mark_failed_sends_seen_for_contact(cid).unwrap();
    store
        .mark_failed_sends_seen_for_channel(rid, ch_id)
        .unwrap();
    let cleared = store.fetch_failed_send_conversation_keys(rid).unwrap();
    assert!(cleared.contact_ids.is_empty());
    assert!(cleared.channel_ids.is_empty());
    assert!(
        store
            .fetch_reaction(dm_rx_id)
            .unwrap()
            .unwrap()
            .failure_seen
    );
    assert!(
        store
            .fetch_reaction(ch_rx_id)
            .unwrap()
            .unwrap()
            .failure_seen
    );

    let sent_dm = store
        .update_reaction_status(dm_rx_id, ReactionStatus::OutgoingSent)
        .unwrap()
        .unwrap();
    assert_eq!(sent_dm.summary.as_deref(), Some("👍:2"));
    assert_eq!(
        sent_dm.summary_entries,
        vec![ReactionSummaryEntry {
            emoji: "👍".to_owned(),
            count: 2,
        }]
    );
    let sent_ch = store
        .update_reaction_status(ch_rx_id, ReactionStatus::OutgoingSent)
        .unwrap()
        .unwrap();
    assert_eq!(sent_ch.summary.as_deref(), Some("🔥:1"));
    assert!(
        store
            .fetch_active_outgoing_reactions(rid)
            .unwrap()
            .is_empty()
    );
    assert_eq!(
        store.fetch_reaction_summary(ch_target).unwrap(),
        vec![ReactionSummaryEntry {
            emoji: "🔥".to_owned(),
            count: 1,
        }]
    );

    let deleted = store.delete_reaction(ch_rx_id).unwrap().unwrap();
    assert_eq!(deleted.summary, None);
    assert_eq!(
        store
            .fetch_message(ch_target)
            .unwrap()
            .unwrap()
            .reaction_summary,
        None
    );
}

#[test]
fn raw_media_blob_wire_sha256_dedup_text_rules_crud_and_virtual_searchable_text_fts5() {
    use mc1_codecs::media::MCO_IMAGE_APP_DATA_TYPE;
    use mc1_codecs::{
        channel_datagram_dedup_key, channel_text_dedup_key, direct_message_dedup_key,
    };
    use mc1_store::backup::dto::RoomPostAuthor;
    use mc1_store::backup::dto::{
        BroadcastDeliveryStatus, DmDeliveryStatus, MessageDto, MessagePayloadKind, MessageStatus,
        RoomMessageDto, RoomMessageStatus,
    };
    use mc1_store::store::messages::{
        DirectMessageAdmission, MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING,
    };
    use mc1_store::store::rooms::RoomMembershipPresentation;
    use mc1_store::store::{
        TextRule, TextRuleLookIn, TextRuleMatchKind, TextRulesKey, TextRulesKind,
        TextRulesPreference, TextRulesSelection,
    };
    use std::collections::{BTreeMap, BTreeSet};
    use std::sync::atomic::AtomicBool;

    let dir = tempdir().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap();
    let rid = u16_id(1201);
    let cid = u16_id(1202);
    let ch_id = u16_id(1203);
    store
        .with_write_tx(|tx| {
            seed_radio_and_contact(tx, rid, cid);
            seed_channel(tx, ch_id, rid, "Rescue", 0x77);
            Ok(())
        })
        .unwrap();
    let secret_16 = [0x77u8; 16];

    let mk_msg = |id, contact_id, channel_id, text: &str, dir_val, status| MessageDto {
        ack_code: None,
        admitted_seq: 0,
        channel_id,
        contact_id,
        contains_self_mention: false,
        created_at_ms: 1_700_002_000_000,
        deduplication_key: None,
        direction: dir_val,
        failure_seen: false,
        has_inline_media: false,
        has_wire_send_time: true,
        heard_repeats: 0,
        id,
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
        payload_kind: MessagePayloadKind::Text,
        radio_id: rid,
        reaction_summary: None,
        region_scope: None,
        region_scope_matches: Vec::new(),
        reply_to_id: None,
        retry_attempt: 0,
        round_trip_time: None,
        route_type: None,
        rssi: None,
        send_count: 1,
        sender_key_prefix: None,
        sender_node_name: Some("Scout".to_owned()),
        sender_timestamp: Some(1_700_002_000),
        snr: None,
        sort_date_ms: 1_700_002_000_000,
        status,
        text: text.to_owned(),
        text_type: 0,
        timestamp: 1_700_002_000,
        timestamp_corrected: false,
        transport_raw_value: None,
        updated_at_ms: 0,
    };

    let out_dm = mk_msg(
        u16_id(1210),
        Some(cid),
        None,
        "plain outgoing",
        MESSAGE_DIRECTION_OUTGOING,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Pending),
    );
    store.save_message(&out_dm).unwrap();
    let loaded_out_dm = store.fetch_message(out_dm.id).unwrap().unwrap();
    assert_eq!(
        loaded_out_dm.deduplication_key,
        Some(mc1_store::codec::uuid_v5::outgoing_message_dedup_key(
            &cid,
            out_dm.created_at_ms,
            &out_dm.id,
        ))
    );
    assert!(!loaded_out_dm.has_inline_media);

    let raw_dg = vec![0x05, b'S', b'c', b'o', b'u', b't', 0x14, 0xAA, 0xBB];
    let mut out_img = mk_msg(
        u16_id(1211),
        None,
        Some(ch_id),
        "im4:ABCD",
        MESSAGE_DIRECTION_OUTGOING,
        MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Pending),
    );
    out_img.payload_kind = MessagePayloadKind::McoImage;
    out_img.media_blob = Some(raw_dg.clone());
    out_img.has_wire_send_time = false;
    out_img.sender_timestamp = Some(0);
    store.save_message(&out_img).unwrap();
    let loaded_img = store.fetch_message(out_img.id).unwrap().unwrap();
    assert_eq!(loaded_img.payload_kind, MessagePayloadKind::McoImage);
    assert_eq!(loaded_img.media_blob.as_deref(), Some(raw_dg.as_slice()));
    assert!(!loaded_img.has_wire_send_time);
    assert!(!loaded_img.has_inline_media);
    let expected_dg_key = channel_datagram_dedup_key(&secret_16, MCO_IMAGE_APP_DATA_TYPE, &raw_dg);
    assert_eq!(
        loaded_img.deduplication_key.as_deref(),
        Some(expected_dg_key.as_str())
    );
    let refreshed_dg_key =
        channel_datagram_dedup_key(&secret_16, MCO_IMAGE_APP_DATA_TYPE, &[0x01, 0x02]);
    store
        .update_message_deduplication_key(out_img.id, &refreshed_dg_key)
        .unwrap();
    assert_eq!(
        store
            .fetch_message(out_img.id)
            .unwrap()
            .unwrap()
            .deduplication_key
            .as_deref(),
        Some(refreshed_dg_key.as_str())
    );

    let in_mecp = mk_msg(
        u16_id(1212),
        None,
        Some(ch_id),
        "MECP/0/M01 T01 ridge",
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    store.save_message(&in_mecp).unwrap();
    let loaded_mecp = store.fetch_message(in_mecp.id).unwrap().unwrap();
    assert_eq!(
        loaded_mecp.deduplication_key.as_deref(),
        Some(
            channel_text_dedup_key(
                &secret_16,
                1_700_002_000,
                Some("Scout"),
                "MECP/0/M01 T01 ridge"
            )
            .as_str()
        )
    );

    let inline_msg = mk_msg(
        u16_id(1213),
        Some(cid),
        None,
        "im3:ABCD",
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    store.save_message(&inline_msg).unwrap();
    assert!(
        store
            .fetch_message(inline_msg.id)
            .unwrap()
            .unwrap()
            .has_inline_media
    );

    let contact_dto = store
        .fetch_contact_without_avatar_by_id(cid)
        .unwrap()
        .unwrap();
    let sender_prefix6: [u8; 6] = contact_dto.public_key[..6].try_into().unwrap();
    let dm_key = direct_message_dedup_key(&sender_prefix6, 1_700_002_500, 0, "legacy dm");
    let mut legacy_saved = mk_msg(
        u16_id(1214),
        Some(cid),
        None,
        "legacy dm",
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    legacy_saved.sender_key_prefix = None;
    legacy_saved.sender_timestamp = Some(1_700_002_500);
    legacy_saved.timestamp = 1_700_002_500;
    legacy_saved.deduplication_key = Some(dm_key);
    store.save_message(&legacy_saved).unwrap();

    let mut replayed = mk_msg(
        u16_id(1215),
        Some(cid),
        None,
        "legacy dm",
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    replayed.sender_key_prefix = Some(sender_prefix6.to_vec());
    replayed.sender_timestamp = Some(1_700_002_500);
    replayed.timestamp = 1_700_002_500;
    let (adm, _) = store
        .admit_direct_message_with_rules(&replayed, 0, Some(&contact_dto), None, false)
        .unwrap();
    assert!(matches!(adm, DirectMessageAdmission::Replay(saved) if saved.id == legacy_saved.id));

    let sess = store
        .reuse_or_create_room_membership(&RoomMembershipPresentation {
            radio_id: rid,
            public_key: vec![0x88; 32],
            name: "AlertRoom".to_owned(),
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    let rm_mecp_id = u16_id(1220);
    store
        .insert_received_room_post_with_rules(
            &RoomMessageDto {
                ack_code: None,
                admitted_seq: 0,
                author: RoomPostAuthor::Remote {
                    prefix: Some([0x01, 0x02, 0x03, 0x04]),
                },
                author_name: Some("Ranger".to_owned()),
                created_at_ms: 1_700_002_100_000,
                deduplication_key: "rm-mecp".to_owned(),
                failure_seen: false,
                has_inline_media: false,
                id: rm_mecp_id,
                max_retry_attempts: 0,
                retry_attempt: 0,
                room_membership_id: sess.id,
                round_trip_time: None,
                status: RoomMessageStatus::Received,
                text: "MECP/1/W01 north pass".to_owned(),
                timestamp: 1_700_002_100,
                updated_at_ms: 0,
            },
            rid,
            false,
            None,
        )
        .unwrap();
    let rm_inline_id = u16_id(1221);
    store
        .insert_received_room_post_with_rules(
            &RoomMessageDto {
                ack_code: None,
                admitted_seq: 0,
                author: RoomPostAuthor::Remote {
                    prefix: Some([0x01, 0x02, 0x03, 0x04]),
                },
                author_name: Some("Ranger".to_owned()),
                created_at_ms: 1_700_002_101_000,
                deduplication_key: "rm-inline".to_owned(),
                failure_seen: false,
                has_inline_media: false,
                id: rm_inline_id,
                max_retry_attempts: 0,
                retry_attempt: 0,
                room_membership_id: sess.id,
                round_trip_time: None,
                status: RoomMessageStatus::Received,
                text: "im3:ABCD".to_owned(),
                timestamp: 1_700_002_101,
                updated_at_ms: 0,
            },
            rid,
            false,
            None,
        )
        .unwrap();
    assert!(
        !store
            .fetch_room_message(rm_mecp_id)
            .unwrap()
            .unwrap()
            .has_inline_media
    );
    assert!(
        store
            .fetch_room_message(rm_inline_id)
            .unwrap()
            .unwrap()
            .has_inline_media
    );

    let cancel = AtomicBool::new(false);
    let ch_target =
        mc1_store::store::message_search::SearchConversationTarget::Channel { channel_id: ch_id };
    let rm_target = mc1_store::store::message_search::SearchConversationTarget::Room {
        room_membership_id: sess.id,
    };
    let q = |raw: &str| mc1_store::store::message_search::MessageSearchFilter {
        raw_query: raw.to_owned(),
        ..Default::default()
    };
    let ch_hits = store
        .search_conversation_page(rid, ch_target, &q("injury"), None, 50, &cancel)
        .unwrap()
        .hits;
    assert_eq!(ch_hits.len(), 1);
    assert_eq!(ch_hits[0].id, in_mecp.id);
    assert_eq!(ch_hits[0].text, "MECP/0/M01 T01 ridge");
    assert!(
        store
            .search_conversation_page(rid, ch_target, &q("ABCD"), None, 50, &cancel)
            .unwrap()
            .hits
            .is_empty(),
        "MCOimg base91 payload must not hit messages_fts"
    );
    let rm_hits = store
        .search_conversation_page(rid, rm_target, &q("storm approaching"), None, 50, &cancel)
        .unwrap()
        .hits;
    assert_eq!(rm_hits.len(), 1);
    assert_eq!(rm_hits[0].id, rm_mecp_id);
    assert!(
        store
            .search_conversation_page(rid, rm_target, &q("ABCD"), None, 50, &cancel)
            .unwrap()
            .hits
            .is_empty(),
        "room inline MCOimg must not hit room_messages_fts"
    );

    let r1 = TextRule {
        id: u16_id(1230),
        phrase: "spam".to_owned(),
        look_in: TextRuleLookIn::Message,
        match_kind: TextRuleMatchKind::Contains,
    };
    let r2 = TextRule {
        id: u16_id(1231),
        phrase: "bot".to_owned(),
        look_in: TextRuleLookIn::Sender,
        match_kind: TextRuleMatchKind::WholeField,
    };
    let blank = TextRule {
        id: u16_id(1232),
        phrase: "   ".to_owned(),
        look_in: TextRuleLookIn::MessageOrSender,
        match_kind: TextRuleMatchKind::Contains,
    };
    assert!(store.upsert_text_rule(&r1).unwrap());
    assert!(store.upsert_text_rule(&r2).unwrap());
    assert!(!store.upsert_text_rule(&blank).unwrap());
    assert_eq!(
        store.fetch_text_rules().unwrap(),
        vec![r1.clone(), r2.clone()]
    );

    let mut r1_updated = r1.clone();
    r1_updated.phrase = "ad-spam".to_owned();
    assert!(store.upsert_text_rule(&r1_updated).unwrap());
    assert_eq!(
        store.fetch_text_rules().unwrap(),
        vec![r1_updated.clone(), r2.clone()]
    );
    assert!(store.delete_text_rule(r2.id).unwrap());
    assert!(!store.delete_text_rule(r2.id).unwrap());
    assert_eq!(store.fetch_text_rules().unwrap(), vec![r1_updated.clone()]);

    let pref = TextRulesPreference::new(
        BTreeMap::from([
            (TextRulesKind::PublicChannel, TextRulesSelection::Off),
            (
                TextRulesKind::PrivateChannel,
                TextRulesSelection::Fixed(BTreeSet::from([TextRulesKey {
                    radio_id: rid,
                    conversation_id: ch_id,
                }])),
            ),
            (
                TextRulesKind::DirectMessage,
                TextRulesSelection::Fixed(BTreeSet::from([TextRulesKey {
                    radio_id: rid,
                    conversation_id: cid,
                }])),
            ),
            (
                TextRulesKind::Room,
                TextRulesSelection::Fixed(BTreeSet::from([TextRulesKey {
                    radio_id: rid,
                    conversation_id: sess.id,
                }])),
            ),
        ]),
        vec![r2.clone(), r1_updated.clone()],
    );
    store.save_text_rules_preference(&pref).unwrap();
    assert_eq!(store.fetch_text_rules_preference().unwrap(), pref);

    assert!(
        store
            .set_conversation_text_rules_override(
                TextRulesKind::DirectMessage,
                TextRulesKey {
                    radio_id: rid,
                    conversation_id: cid,
                },
                Some(false),
            )
            .unwrap()
    );
    assert_eq!(
        store
            .fetch_text_rules_preference()
            .unwrap()
            .selection(TextRulesKind::DirectMessage),
        &TextRulesSelection::Fixed(BTreeSet::new())
    );
}

#[test]
fn admitted_seq_covering_indexes_use_seekle_without_deferred_seek_and_enforce_split_delivery_status()
 {
    use mc1_store::backup::dto::RoomPostAuthor;
    use mc1_store::backup::dto::{
        BroadcastDeliveryStatus, DmDeliveryStatus, MessageDto, MessagePayloadKind, MessageStatus,
        RoomMessageDto, RoomMessageStatus,
    };
    use mc1_store::store::messages::{MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING};
    use mc1_store::store::rooms::RoomMembershipPresentation;
    use rusqlite::params;

    let dir = tempdir().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap();
    let rid = u16_id(1301);
    let cid = u16_id(1302);
    let ch_id = u16_id(1303);
    store
        .with_write_tx(|tx| {
            seed_radio_and_contact(tx, rid, cid);
            seed_channel(tx, ch_id, rid, "Ops", 0x88);
            Ok(())
        })
        .unwrap();
    let sess = store
        .reuse_or_create_room_membership(&RoomMembershipPresentation {
            radio_id: rid,
            public_key: vec![0x99; 32],
            name: "OpsRoom".to_owned(),
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();

    for (sql, expected_idx) in [
        (
            "SELECT MAX(admitted_seq) FROM messages WHERE contact_id = X'00' AND contact_id IS NOT NULL;",
            "idx_messages_contact_admitted_seq",
        ),
        (
            "SELECT MAX(admitted_seq) FROM messages WHERE channel_id = X'00' AND channel_id IS NOT NULL;",
            "idx_messages_channel_admitted_seq",
        ),
        (
            "SELECT MAX(admitted_seq) FROM room_messages WHERE room_membership_id = X'00';",
            "idx_room_messages_membership_admitted_seq",
        ),
    ] {
        let (plan, opcodes) = store
            .with_read(|conn| {
                let mut plan_stmt = conn.prepare(&format!("EXPLAIN QUERY PLAN {sql}"))?;
                let plan = plan_stmt
                    .query_map([], |r| r.get::<_, String>(3))?
                    .collect::<Result<Vec<_>, _>>()?
                    .join(" | ");
                let mut op_stmt = conn.prepare(&format!("EXPLAIN {sql}"))?;
                let opcodes = op_stmt
                    .query_map([], |r| r.get::<_, String>(1))?
                    .collect::<Result<Vec<_>, _>>()?;
                Ok((plan, opcodes))
            })
            .unwrap();
        assert!(
            plan.contains("COVERING INDEX") && plan.contains(expected_idx),
            "expected COVERING INDEX {expected_idx}, got: {plan}"
        );
        assert!(
            opcodes.iter().any(|op| op == "SeekLE"),
            "expected SeekLE opcode for {expected_idx}, got: {opcodes:?}"
        );
        assert!(
            opcodes.iter().all(|op| op != "DeferredSeek"),
            "unexpected DeferredSeek opcode for {expected_idx}: {opcodes:?}"
        );
    }

    let forbidden_rootpages: std::collections::BTreeSet<i64> = store
        .with_read(|conn| {
            let mut stmt = conn.prepare(
                "SELECT rootpage FROM sqlite_master WHERE tbl_name IN ('messages', 'room_messages') AND rootpage IS NOT NULL;",
            )?;
            let pages = stmt
                .query_map([], |r| r.get::<_, i64>(0))?
                .collect::<Result<std::collections::BTreeSet<_>, _>>()?;
            Ok(pages)
        })
        .unwrap();
    assert!(
        !forbidden_rootpages.is_empty(),
        "positive witness: messages/room_messages rootpages must exist"
    );

    for sql in [
        "SELECT COALESCE(SUM(MAX(unread_count, has_unread_reminder)), 0)
         FROM contacts
         WHERE radio_id = X'00'
           AND (unread_count > 0 OR has_unread_reminder != 0)
           AND is_muted = 0
           AND is_blocked = 0
           AND type_raw_value != 2;",
        "SELECT COALESCE(SUM(CASE WHEN notification_level = 1 THEN unread_mention_count ELSE MAX(unread_count, has_unread_reminder) END), 0)
         FROM channels
         WHERE radio_id = X'00'
           AND notification_level != 0
           AND (unread_count > 0 OR unread_mention_count > 0 OR has_unread_reminder != 0);",
        "SELECT COALESCE(SUM(MAX(unread_count, has_unread_reminder)), 0)
         FROM room_memberships
         WHERE radio_id = X'00'
           AND notification_level != 0
           AND (unread_count > 0 OR has_unread_reminder != 0);",
        "UPDATE contacts SET has_unread_reminder = 1 WHERE id = X'00';",
        "UPDATE channels SET has_unread_reminder = 1 WHERE id = X'00';",
        "UPDATE room_memberships SET has_unread_reminder = 1 WHERE id = X'00';",
    ] {
        let (plan, opened_pages) = store
            .with_read(|conn| {
                let mut plan_stmt = conn.prepare(&format!("EXPLAIN QUERY PLAN {sql}"))?;
                let plan = plan_stmt
                    .query_map([], |r| r.get::<_, String>(3))?
                    .collect::<Result<Vec<_>, _>>()?
                    .join(" | ");
                let mut op_stmt = conn.prepare(&format!("EXPLAIN {sql}"))?;
                let opened = op_stmt
                    .query_map([], |r| Ok((r.get::<_, String>(1)?, r.get::<_, i64>(3)?)))?
                    .collect::<Result<Vec<_>, _>>()?
                    .into_iter()
                    .filter(|(op, _)| op == "OpenRead" || op == "OpenWrite")
                    .map(|(_, p2)| p2)
                    .collect::<Vec<_>>();
                Ok((plan, opened))
            })
            .unwrap();
        assert!(
            !plan.contains("messages") && !plan.contains("room_messages"),
            "query must not scan messages or room_messages, got plan: {plan}"
        );
        assert!(
            !opened_pages.is_empty(),
            "positive witness: query must open at least one table/index btree"
        );
        assert!(
            opened_pages
                .iter()
                .all(|p| !forbidden_rootpages.contains(p)),
            "VDBE must not open any messages/room_messages btree: opened={opened_pages:?}, forbidden={forbidden_rootpages:?}"
        );
    }

    store
        .with_write_tx(|tx| {
            type BadMsgCase<'a> = (Option<&'a [u8]>, Option<&'a [u8]>, i64, &'a str);
            let bad_msg_cases: &[BadMsgCase<'_>] = &[
                (Some(&cid[..]), None, 0, "delivered"),
                (Some(&cid[..]), None, 0, "sent"),
                (Some(&cid[..]), None, 0, "pending"),
                (Some(&cid[..]), None, 0, "failed"),
                (None, Some(&ch_id[..]), 0, "delivered"),
                (Some(&cid[..]), None, 1, "received"),
                (None, Some(&ch_id[..]), 1, "delivered"),
                (None, Some(&ch_id[..]), 1, "received"),
            ];
            for (idx, &(c, ch, dir_val, status)) in bad_msg_cases.iter().enumerate() {
                let mid = u16_id(1310 + idx as u32);
                let err = tx.execute(
                    "INSERT INTO messages (admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp, created_at_ms, sort_date_ms, direction_raw_value, status, text_type_raw_value, path_length, deduplication_key)
                     VALUES (?1, ?2, ?3, ?4, ?5, 'bad', 100, 100000, 100000, ?6, ?7, 0, 0, ?8);",
                    params![(idx + 1) as i64, &mid[..], &rid[..], c, ch, dir_val, status, format!("bad-dk-{idx}")],
                );
                assert!(
                    err.is_err(),
                    "SQLite CHECK must reject dir={dir_val} ch={} status={status}",
                    ch.is_some()
                );
            }
            for (idx, &(author_kind, prefix, author_name, status)) in [
                ("remote", Some(&[0x01u8, 0x02, 0x03, 0x04][..]), None, "delivered"),
                ("remote", Some(&[0x01u8, 0x02, 0x03, 0x04][..]), None, "sent"),
                ("remote", Some(&[0x01u8, 0x02, 0x03, 0x04][..]), None, "pending"),
                ("remote", Some(&[0x00u8, 0x00, 0x00, 0x00][..]), None, "received"),
                ("self_local", None, None, "delivered"),
                ("self_local", None, None, "received"),
                ("self_local", Some(&[0x01u8, 0x02, 0x03, 0x04][..]), None, "sent"),
                ("self_local", None, Some("Me"), "sent"),
            ]
            .iter()
            .enumerate()
            {
                let rmid = u16_id(1330 + idx as u32);
                let err = tx.execute(
                    "INSERT INTO room_messages (admitted_seq, id, room_membership_id, author_kind, author_key_prefix, author_name, text, timestamp, created_at_ms, deduplication_key, status)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, 'bad', 100, 100000, ?8, ?7);",
                    params![(idx + 10) as i64, &rmid[..], &sess.id[..], author_kind, prefix, author_name, status, format!("bad-rm-dk-{idx}")],
                );
                assert!(
                    err.is_err(),
                    "SQLite CHECK must reject room author_kind={author_kind} prefix={prefix:?} author_name={author_name:?} status={status}"
                );
            }
            Ok(())
        })
        .unwrap();

    let mk_msg = |id, contact_id, channel_id, direction, status| MessageDto {
        ack_code: None,
        admitted_seq: 0,
        channel_id,
        contact_id,
        contains_self_mention: false,
        created_at_ms: 1_700_003_000_000,
        deduplication_key: None,
        direction,
        failure_seen: false,
        has_inline_media: false,
        has_wire_send_time: true,
        heard_repeats: 0,
        id,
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
        payload_kind: MessagePayloadKind::Text,
        radio_id: rid,
        reaction_summary: None,
        region_scope: None,
        region_scope_matches: Vec::new(),
        reply_to_id: None,
        retry_attempt: 0,
        round_trip_time: None,
        route_type: None,
        rssi: None,
        send_count: 1,
        sender_key_prefix: None,
        sender_node_name: None,
        sender_timestamp: None,
        snr: None,
        sort_date_ms: 1_700_003_000_000,
        status,
        text: "body".to_owned(),
        text_type: 0,
        timestamp: 1_700_003_000,
        timestamp_corrected: false,
        transport_raw_value: None,
        updated_at_ms: 0,
    };

    assert!(
        store
            .save_message(&mk_msg(
                u16_id(1350),
                Some(cid),
                None,
                MESSAGE_DIRECTION_INCOMING,
                MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered),
            ))
            .is_err()
    );
    assert!(
        store
            .save_message(&mk_msg(
                u16_id(1351),
                None,
                Some(ch_id),
                MESSAGE_DIRECTION_OUTGOING,
                MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered),
            ))
            .is_err()
    );

    let dm_id = u16_id(1352);
    let ch_msg_id = u16_id(1353);
    store
        .save_message(&mk_msg(
            dm_id,
            Some(cid),
            None,
            MESSAGE_DIRECTION_OUTGOING,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Pending),
        ))
        .unwrap();
    store
        .save_message(&mk_msg(
            ch_msg_id,
            None,
            Some(ch_id),
            MESSAGE_DIRECTION_OUTGOING,
            MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Pending),
        ))
        .unwrap();

    assert!(
        store
            .update_message_status_unless_delivered_with_reaction(
                ch_msg_id,
                MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered),
            )
            .is_err()
    );
    assert!(
        store
            .update_message_ack(
                ch_msg_id,
                0xAABB_CCDD,
                DmDeliveryStatus::Delivered,
                Some(50)
            )
            .is_err()
    );
    store
        .update_message_status_unless_delivered_with_reaction(
            ch_msg_id,
            MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent),
        )
        .unwrap();
    assert_eq!(
        store.fetch_message(ch_msg_id).unwrap().unwrap().status,
        MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent)
    );

    store
        .update_message_ack(dm_id, 0x1122_3344, DmDeliveryStatus::Delivered, Some(80))
        .unwrap();
    assert_eq!(
        store.fetch_message(dm_id).unwrap().unwrap().status,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered)
    );
    let no_downgrade = store
        .update_message_status_unless_delivered_with_reaction(
            dm_id,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Failed),
        )
        .unwrap();
    assert!(!no_downgrade.updated);

    let room_in_id = u16_id(1354);
    let room_out_id = u16_id(1355);
    store
        .insert_received_room_post_with_rules(
            &RoomMessageDto {
                ack_code: None,
                admitted_seq: 0,
                author: RoomPostAuthor::Remote {
                    prefix: Some([0xAA, 0xBB, 0xCC, 0xDD]),
                },
                author_name: Some("Peer".to_owned()),
                created_at_ms: 1_700_003_100_000,
                deduplication_key: "rm-in".to_owned(),
                failure_seen: false,
                has_inline_media: false,
                id: room_in_id,
                max_retry_attempts: 0,
                retry_attempt: 0,
                room_membership_id: sess.id,
                round_trip_time: None,
                status: RoomMessageStatus::Received,
                text: "room in".to_owned(),
                timestamp: 1_700_003_100,
                updated_at_ms: 0,
            },
            rid,
            true,
            None,
        )
        .unwrap();
    assert!(
        store
            .update_room_message_status(room_in_id, BroadcastDeliveryStatus::Failed, None, None)
            .is_err()
    );
    store
        .insert_outgoing_room_message(&RoomMessageDto {
            ack_code: None,
            admitted_seq: 0,
            author: RoomPostAuthor::SelfLocal,
            author_name: None,
            created_at_ms: 1_700_003_200_000,
            deduplication_key: "rm-out".to_owned(),
            failure_seen: false,
            has_inline_media: false,
            id: room_out_id,
            max_retry_attempts: 3,
            retry_attempt: 0,
            room_membership_id: sess.id,
            round_trip_time: None,
            status: RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Pending),
            text: "room out".to_owned(),
            timestamp: 1_700_003_200,
            updated_at_ms: 0,
        })
        .unwrap();
    store
        .update_room_message_status(room_out_id, BroadcastDeliveryStatus::Sent, None, None)
        .unwrap();
    store
        .update_room_message_status(room_out_id, BroadcastDeliveryStatus::Failed, None, None)
        .unwrap();
    assert_eq!(
        store
            .fetch_room_message(room_out_id)
            .unwrap()
            .unwrap()
            .status,
        RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Failed)
    );
}

#[test]
fn mark_mentions_seen_queries_use_partial_indexes_without_temp_btree() {
    use mc1_codecs::ChannelSlotIndex;
    use mc1_store::backup::dto::{MessageDto, MessageStatus};
    use mc1_store::channel_slots::{ChannelBatchSyncPlan, ChannelSlotUpsert};
    use mc1_store::store::messages::{
        CHANNEL_UNSEEN_MENTIONS_WHERE, DIRECT_UNSEEN_MENTIONS_WHERE, MESSAGE_DIRECTION_INCOMING,
    };
    use meshcore::{ContactFlags, ContactType, MeshContact, MeshPath};
    use rusqlite::params;
    use std::collections::BTreeSet;

    let dir = tempdir().expect("tempdir");
    let store = SqliteStore::open(StoragePaths::with_single_dir(dir.path())).expect("open store");
    let rid = u16_id(990);
    store
        .with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO radios (
                    radio_id, public_key, node_name, firmware_version, firmware_version_string,
                    manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth,
                    spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude,
                    client_repeat, path_hash_mode, manual_add_contacts, auto_add_config,
                    auto_add_max_hops, multi_acks, telemetry_mode_base, telemetry_mode_loc,
                    telemetry_mode_env, advert_location_policy
                ) VALUES (
                    ?1, ?2, 'MentionRadio', 14, '1.14', 'M', '2026', 100, 8, 915000, 250000, 10, 5,
                    20, 22, 0.0, 0.0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0
                );",
                params![&rid[..], &[0x71u8; 32][..]],
            )?;
            Ok(())
        })
        .unwrap();
    let (cid, _) = store
        .save_contact_from_frame(
            rid,
            &MeshContact {
                public_key: [0x72; 32],
                contact_type: ContactType::Chat,
                flags: ContactFlags(0),
                out_path: MeshPath::flood(),
                advertised_name: "Alice".to_owned(),
                last_advertisement_secs: 0,
                latitude_e6: 0,
                longitude_e6: 0,
                last_modified_secs: 0,
            },
        )
        .unwrap();
    let ch_id = store
        .apply_channel_batch_sync_plan(
            rid,
            &ChannelBatchSyncPlan {
                upserts: vec![ChannelSlotUpsert::InsertNew {
                    slot: ChannelSlotIndex(0),
                    name: "Public".to_owned(),
                    secret: meshcore::Secret::new([0x88; 16]),
                }],
                deletions: vec![],
                message_wipes: vec![],
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap()[0]
        .id
        .0;

    let make_mention =
        |id: [u8; 16], contact_id: Option<[u8; 16]>, channel_id: Option<[u8; 16]>, ts: u32| {
            MessageDto {
                admitted_seq: 0,
                id,
                radio_id: rid,
                contact_id,
                channel_id,
                text: "hi @[MentionRadio]".to_owned(),
                timestamp: ts,
                created_at_ms: i64::from(ts) * 1_000,
                sort_date_ms: i64::from(ts) * 1_000,
                direction: MESSAGE_DIRECTION_INCOMING,
                status: MessageStatus::Received,
                text_type: 0,
                ack_code: None,
                path_length: 0,
                snr: None,
                rssi: None,
                path_nodes: None,
                sender_key_prefix: None,
                sender_node_name: None,
                reply_to_id: None,
                round_trip_time: None,
                heard_repeats: 0,
                send_count: 0,
                retry_attempt: 0,
                max_retry_attempts: 0,
                deduplication_key: None,
                link_preview_url: None,
                link_preview_title: None,
                link_preview_image_data: None,
                link_preview_icon_data: None,
                link_preview_fetched: false,
                contains_self_mention: true,
                mention_seen: false,
                failure_seen: false,
                timestamp_corrected: false,
                sender_timestamp: None,
                reaction_summary: None,
                route_type: None,
                region_scope: None,
                region_scope_matches: vec![],
                transport_raw_value: Some(0),
                payload_kind: mc1_store::backup::dto::MessagePayloadKind::Text,
                media_blob: None,
                media_sha256: None,
                has_wire_send_time: true,
                has_inline_media: false,
                updated_at_ms: 0,
            }
        };
    let dm_m1 = u16_id(992);
    let dm_m2 = u16_id(993);
    let ch_m1 = u16_id(994);
    let ch_m2 = u16_id(995);
    store
        .save_message(&make_mention(dm_m2, Some(cid), None, 200))
        .unwrap();
    store
        .save_message(&make_mention(dm_m1, Some(cid), None, 100))
        .unwrap();
    store
        .save_message(&make_mention(ch_m2, None, Some(ch_id), 250))
        .unwrap();
    store
        .save_message(&make_mention(ch_m1, None, Some(ch_id), 150))
        .unwrap();

    store
        .with_read(|conn| {
            let eqp = |sql: &str, p: &[&dyn rusqlite::ToSql]| -> Vec<String> {
                let mut stmt = conn
                    .prepare(&format!("EXPLAIN QUERY PLAN {sql}"))
                    .expect("prepare EQP");
                stmt.query_map(p, |r| r.get::<_, String>(3))
                    .expect("query EQP")
                    .map(|res| res.expect("detail"))
                    .collect()
            };

            let dm_select_sql = format!(
                "SELECT id FROM messages WHERE {DIRECT_UNSEEN_MENTIONS_WHERE} ORDER BY timestamp ASC;"
            );
            let dm_plan = eqp(&dm_select_sql, params![&cid[..]]);
            assert!(
                dm_plan
                    .iter()
                    .any(|d| d.contains("idx_messages_contact_mention")),
                "dm select: expected idx_messages_contact_mention, got: {dm_plan:?}"
            );
            assert!(
                !dm_plan.iter().any(|d| d.contains("USE TEMP B-TREE")),
                "dm select: unexpected temp B-tree: {dm_plan:?}"
            );

            let ch_select_sql = format!(
                "SELECT id FROM messages WHERE {CHANNEL_UNSEEN_MENTIONS_WHERE} ORDER BY timestamp ASC;"
            );
            let ch_plan = eqp(&ch_select_sql, params![&ch_id[..], &rid[..]]);
            assert!(
                ch_plan
                    .iter()
                    .any(|d| d.contains("idx_messages_channel_mention")),
                "ch select: expected idx_messages_channel_mention, got: {ch_plan:?}"
            );
            assert!(
                !ch_plan.iter().any(|d| d.contains("USE TEMP B-TREE")),
                "ch select: unexpected temp B-tree: {ch_plan:?}"
            );
            Ok(())
        })
        .unwrap();

    assert_eq!(
        store.mark_direct_mentions_seen_returning_ids(cid).unwrap(),
        vec![dm_m1, dm_m2]
    );
    assert!(
        store
            .mark_direct_mentions_seen_returning_ids(cid)
            .unwrap()
            .is_empty()
    );
    assert_eq!(
        store
            .mark_channel_mentions_seen_returning_ids(rid, ch_id)
            .unwrap(),
        vec![ch_m1, ch_m2]
    );
    assert!(
        store
            .mark_channel_mentions_seen_returning_ids(rid, ch_id)
            .unwrap()
            .is_empty()
    );
}

#[test]
fn schema_boundary_without_rowid_media_blobs_dedup_and_five_new_fks() {
    use mc1_store::backup::dto::{
        BroadcastDeliveryStatus, MessageDto, MessagePayloadKind, MessageStatus,
    };
    use mc1_store::store::messages::MESSAGE_DIRECTION_OUTGOING;
    use mc1_store::store::{RxLogEntryDto, WatchlistFailureKind};
    use rusqlite::params;
    use sha2::{Digest, Sha256};
    use std::collections::BTreeSet;

    let dir = tempdir().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap();

    assert_eq!(SyncEntityKind::ALL.len(), 20);
    assert_eq!(SyncEntityKind::ALL_TABLES.len(), 20);
    for kind in SyncEntityKind::ALL {
        assert_eq!(
            SyncEntityKind::from_table_name(kind.table_name()),
            Some(kind)
        );
    }
    assert_eq!(SyncEntityKind::from_table_name("local_pending_sends"), None);

    let sync_set: BTreeSet<&str> = SyncEntityKind::ALL_TABLES.into_iter().collect();
    let local_set: BTreeSet<&str> = LOCAL_TABLES.iter().copied().collect();
    let infra_set: BTreeSet<&str> = SYNC_INFRA_TABLES.iter().copied().collect();
    assert_eq!(sync_set.len(), 20);
    assert_eq!(local_set.len(), 18);
    assert_eq!(infra_set.len(), 3);
    assert!(sync_set.is_disjoint(&local_set));
    assert!(sync_set.is_disjoint(&infra_set));
    assert!(local_set.is_disjoint(&infra_set));

    let expected_base: BTreeSet<String> = sync_set
        .iter()
        .chain(local_set.iter())
        .chain(infra_set.iter())
        .map(|s| (*s).to_owned())
        .collect();
    let expected_without_rowid: BTreeSet<String> = WITHOUT_ROWID_TABLES
        .iter()
        .map(|s| (*s).to_owned())
        .collect();
    assert_eq!(expected_without_rowid.len(), 11);

    store
        .with_read(|conn| {
            let mut stmt = conn.prepare(
                "SELECT name FROM sqlite_master
                 WHERE type = 'table'
                   AND name NOT LIKE 'sqlite_%'
                   AND name NOT LIKE 'messages_fts%'
                   AND name NOT LIKE 'room_messages_fts%';",
            )?;
            let actual_base: BTreeSet<String> = stmt
                .query_map([], |r| r.get::<_, String>(0))?
                .collect::<Result<BTreeSet<_>, _>>()?;
            assert_eq!(actual_base, expected_base);

            let mut actual_without_rowid = BTreeSet::new();
            let mut rowid_witnesses = 0usize;
            for tbl in &actual_base {
                let probe = format!("SELECT _rowid_ FROM {tbl} LIMIT 0;");
                if conn.prepare(&probe).is_err() {
                    actual_without_rowid.insert(tbl.clone());
                } else {
                    rowid_witnesses += 1;
                }
            }
            assert_eq!(actual_without_rowid, expected_without_rowid);
            assert_eq!(rowid_witnesses, 30);
            Ok(())
        })
        .unwrap();

    let rid = u16_id(2001);
    let cid = u16_id(2002);
    let ch1 = u16_id(2003);
    let ch2 = u16_id(2004);
    store
        .with_write_tx(|tx| {
            seed_radio_and_contact(tx, rid, cid);
            seed_channel(tx, ch1, rid, "Media1", 0x31);
            seed_channel(tx, ch2, rid, "Media2", 0x32);
            Ok(())
        })
        .unwrap();

    let shared_img = vec![
        0x05, b'A', b'l', b'i', b'c', b'e', 0x14, 0xDE, 0xAD, 0xBE, 0xEF,
    ];
    let expected_img_sha: [u8; 32] = Sha256::digest(&shared_img).into();
    let seq_payload = vec![0x05, b'A', b'l', b'i', b'c', b'e', 0x01, 0x02, 0x03];
    let expected_seq_sha: [u8; 32] = Sha256::digest(&seq_payload).into();

    let mk_media_msg = |id, channel_id, kind, blob: Vec<u8>, ts| MessageDto {
        ack_code: None,
        admitted_seq: 0,
        channel_id: Some(channel_id),
        contact_id: None,
        contains_self_mention: false,
        created_at_ms: i64::from(ts) * 1_000,
        deduplication_key: None,
        direction: MESSAGE_DIRECTION_OUTGOING,
        failure_seen: false,
        has_inline_media: false,
        has_wire_send_time: false,
        heard_repeats: 0,
        id,
        link_preview_fetched: false,
        link_preview_icon_data: None,
        link_preview_image_data: None,
        link_preview_title: None,
        link_preview_url: None,
        max_retry_attempts: 0,
        media_blob: Some(blob),
        media_sha256: None,
        mention_seen: false,
        path_length: 0,
        path_nodes: None,
        payload_kind: kind,
        radio_id: rid,
        reaction_summary: None,
        region_scope: None,
        region_scope_matches: Vec::new(),
        reply_to_id: None,
        retry_attempt: 0,
        round_trip_time: None,
        route_type: None,
        rssi: None,
        send_count: 1,
        sender_key_prefix: None,
        sender_node_name: Some("Alice".to_owned()),
        sender_timestamp: Some(0),
        snr: None,
        sort_date_ms: i64::from(ts) * 1_000,
        status: MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Pending),
        text: "media".to_owned(),
        text_type: 0,
        timestamp: ts,
        timestamp_corrected: false,
        transport_raw_value: None,
        updated_at_ms: 0,
    };

    let m_img1 = u16_id(2010);
    let m_img2 = u16_id(2011);
    let m_seq = u16_id(2012);
    store
        .save_message(&mk_media_msg(
            m_img1,
            ch1,
            MessagePayloadKind::McoImage,
            shared_img.clone(),
            1_700_010_001,
        ))
        .unwrap();
    store
        .save_message(&mk_media_msg(
            m_img2,
            ch2,
            MessagePayloadKind::McoImage,
            shared_img.clone(),
            1_700_010_002,
        ))
        .unwrap();
    store
        .save_message(&mk_media_msg(
            m_seq,
            ch1,
            MessagePayloadKind::MeshSeq,
            seq_payload.clone(),
            1_700_010_003,
        ))
        .unwrap();

    let r1 = store.fetch_message(m_img1).unwrap().unwrap();
    let r2 = store.fetch_message(m_img2).unwrap().unwrap();
    let r3 = store.fetch_message(m_seq).unwrap().unwrap();
    assert_eq!(r1.media_sha256, Some(expected_img_sha));
    assert_eq!(r2.media_sha256, Some(expected_img_sha));
    assert_eq!(r3.media_sha256, Some(expected_seq_sha));
    assert_eq!(r1.media_blob.as_deref(), Some(shared_img.as_slice()));
    assert_eq!(r2.media_blob.as_deref(), Some(shared_img.as_slice()));
    assert_eq!(r3.media_blob.as_deref(), Some(seq_payload.as_slice()));

    let media_count: i64 = store
        .with_read(|c| Ok(c.query_row("SELECT COUNT(*) FROM media_blobs;", [], |r| r.get(0))?))
        .unwrap();
    assert_eq!(media_count, 2);

    let missing_cid = u16_id(2099);
    let missing_rx_log_id = u16_id(2098);
    store
        .with_write_tx(|tx| {
            assert!(
                tx.execute(
                    "INSERT INTO messages (admitted_seq, id, radio_id, contact_id, text, timestamp, created_at_ms, sort_date_ms, direction_raw_value, status, text_type_raw_value, path_length, deduplication_key)
                     VALUES (10, ?1, ?2, ?3, 'bad-fk', 100, 100000, 100000, 0, 'received', 0, 0, 'dk-bad-cid');",
                    params![&u16_id(2020)[..], &rid[..], &missing_cid[..]],
                )
                .is_err()
            );
            assert!(
                tx.execute(
                    "INSERT INTO reactions (id, message_id, emoji, sender_name, message_hash, raw_text, received_at_ms, contact_id, radio_id)
                     VALUES (?1, ?2, '👍', 'Peer', 'h', '👍', 100000, ?3, ?4);",
                    params![&u16_id(2021)[..], &m_img1[..], &missing_cid[..], &rid[..]],
                )
                .is_err()
            );
            tx.execute(
                "INSERT INTO reactions (id, message_id, emoji, sender_name, message_hash, raw_text, received_at_ms, contact_id, radio_id)
                 VALUES (?1, ?2, '🔥', 'ChannelPeer', 'h', '🔥', 100000, NULL, ?3);",
                params![&u16_id(2022)[..], &m_img1[..], &rid[..]],
            )?;
            assert!(
                tx.execute(
                    "INSERT INTO local_pending_sends (id, radio_id, kind, reaction_id, contact_id, is_resend, message_text, message_timestamp, sequence, enqueued_at_ms)
                     VALUES (?1, ?2, 'reaction_send', ?3, ?4, 0, '🔥', 100, 1, 100000);",
                    params![&u16_id(2023)[..], &rid[..], &u16_id(2022)[..], &missing_cid[..]],
                )
                .is_err()
            );
            assert!(
                tx.execute(
                    "INSERT INTO local_watchlist_failures (radio_id, contact_id, kind, failed_at_secs)
                     VALUES (?1, ?2, 0, 100);",
                    params![&rid[..], &missing_cid[..]],
                )
                .is_err()
            );
            assert!(
                tx.execute(
                    "INSERT INTO message_repeats (id, message_id, received_at_ms, path_nodes, path_length, rx_log_entry_id)
                     VALUES (?1, ?2, 100000, X'AA', 1, ?3);",
                    params![&u16_id(2024)[..], &m_img1[..], &missing_rx_log_id[..]],
                )
                .is_err()
            );
            Ok(())
        })
        .unwrap();

    let rx_log_id = u16_id(2030);
    store
        .save_rx_log_entry(RxLogEntryDto {
            id: rx_log_id,
            radio_id: rid,
            received_at_ms: 120_000,
            snr: Some(4.0),
            rssi: Some(-85),
            route_type: 1,
            payload_type: 5,
            payload_version: 0,
            transport_code: None,
            path_length: 1,
            path_nodes: vec![0xAA],
            packet_payload: vec![0x01],
            raw_payload: vec![0x01],
            packet_hash: "fk-hash".to_owned(),
            channel_id: Some(ch1),
            channel_name: Some("Media1".to_owned()),
            decrypt_status: 4,
            from_contact_name: None,
            to_contact_name: None,
            sender_timestamp: Some(1_700_010_001),
            region_scope: None,
            region_scope_matches: Vec::new(),
            payload_type_bits: 5,
            decoded_text: None,
            datagram_data_type: None,
            datagram_data: None,
            summary: Default::default(),
        })
        .unwrap();

    let dm_fk_msg = u16_id(2031);
    let rx_fk_id = u16_id(2032);
    let ps_fk_id = u16_id(2033);
    let rep_fk_id = u16_id(2034);
    store
        .save_watchlist_failure(rid, cid, WatchlistFailureKind::DeviceLocked, 500)
        .unwrap();
    store
        .with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO messages (admitted_seq, id, radio_id, contact_id, text, timestamp, created_at_ms, sort_date_ms, direction_raw_value, status, text_type_raw_value, path_length, deduplication_key)
                 VALUES (20, ?1, ?2, ?3, 'dm-fk', 100, 100000, 100000, 0, 'received', 0, 0, 'dk-dm-fk');",
                params![&dm_fk_msg[..], &rid[..], &cid[..]],
            )?;
            tx.execute(
                "INSERT INTO reactions (id, message_id, emoji, sender_name, message_hash, raw_text, received_at_ms, contact_id, radio_id)
                 VALUES (?1, ?2, '👍', 'Alice', 'h', '👍', 100000, ?3, ?4);",
                params![&rx_fk_id[..], &m_img1[..], &cid[..], &rid[..]],
            )?;
            tx.execute(
                "INSERT INTO local_pending_sends (id, radio_id, kind, reaction_id, contact_id, is_resend, message_text, message_timestamp, sequence, enqueued_at_ms)
                 VALUES (?1, ?2, 'reaction_send', ?3, ?4, 0, '🔥', 100, 1, 100000);",
                params![&ps_fk_id[..], &rid[..], &u16_id(2022)[..], &cid[..]],
            )?;
            tx.execute(
                "INSERT INTO message_repeats (id, message_id, received_at_ms, path_nodes, path_length, rx_log_entry_id)
                 VALUES (?1, ?2, 121000, X'BB', 1, ?3);",
                params![&rep_fk_id[..], &m_img1[..], &rx_log_id[..]],
            )?;
            Ok(())
        })
        .unwrap();

    assert!(store.fetch_message(dm_fk_msg).unwrap().is_some());
    assert!(store.fetch_reaction(rx_fk_id).unwrap().is_some());
    assert_eq!(store.fetch_pending_sends(rid).unwrap().len(), 1);
    assert_eq!(
        store.fetch_message_repeats(m_img1).unwrap()[0].rx_log_entry_id,
        Some(rx_log_id)
    );
    let wl_before: i64 = store
        .with_read(|c| {
            Ok(c.query_row(
                "SELECT COUNT(*) FROM local_watchlist_failures WHERE contact_id = ?1;",
                [&cid[..]],
                |r| r.get(0),
            )?)
        })
        .unwrap();
    assert_eq!(wl_before, 1);

    store.clear_rx_log_entries(rid).unwrap();
    let repeats_after_rx_clear = store.fetch_message_repeats(m_img1).unwrap();
    assert_eq!(repeats_after_rx_clear.len(), 1);
    assert_eq!(repeats_after_rx_clear[0].id, rep_fk_id);
    assert_eq!(repeats_after_rx_clear[0].rx_log_entry_id, None);

    store
        .with_write_tx(|tx| {
            tx.execute("DELETE FROM contacts WHERE id = ?1;", [&cid[..]])?;
            Ok(())
        })
        .unwrap();

    assert!(store.fetch_message(m_img1).unwrap().is_some());
    assert!(store.fetch_reaction(u16_id(2022)).unwrap().is_some());
    assert!(store.fetch_message(dm_fk_msg).unwrap().is_none());
    assert!(store.fetch_reaction(rx_fk_id).unwrap().is_none());
    assert!(store.fetch_pending_sends(rid).unwrap().is_empty());
    let wl_after: i64 = store
        .with_read(|c| {
            Ok(c.query_row(
                "SELECT COUNT(*) FROM local_watchlist_failures WHERE contact_id = ?1;",
                [&cid[..]],
                |r| r.get(0),
            )?)
        })
        .unwrap();
    assert_eq!(wl_after, 0);
}

#[test]
fn entity_tombstones_resurrection_suppression_hashtag_privacy_and_local_queues() {
    use mc1_codecs::{ChannelSlotIndex, parse_uuid};
    use mc1_store::SecretScope;
    use mc1_store::backup::dto::{
        MessageDto, MessagePayloadKind, MessageStatus, RoomMessageDto, RoomMessageStatus,
        RoomPostAuthor,
    };
    use mc1_store::channel_slots::{ChannelBatchSyncPlan, ChannelSlotUpsert};
    use mc1_store::codec::uuid_v5::{derive_channel_id, derive_contact_id};
    use mc1_store::store::messages::{
        ChannelMessageSaveOutcome, DirectMessageAdmission, MESSAGE_DIRECTION_INCOMING,
    };
    use mc1_store::store::rooms::RoomMembershipPresentation;
    use mc1_store::store::{PendingRouteRestoreRow, PendingSecretOpKind};
    use meshcore::{ContactFlags, ContactType, MeshContact, MeshPath};
    use rusqlite::params;
    use std::collections::BTreeSet;

    let dir = tempdir().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap();
    let rid = u16_id(2101);
    store
        .with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO radios (radio_id, public_key, node_name, firmware_version,
                 firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels,
                 frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power,
                 latitude, longitude, manual_add_contacts, multi_acks, telemetry_mode_base,
                 telemetry_mode_loc, telemetry_mode_env, advert_location_policy)
                 VALUES (?1,?2,'SyncRadio',14,'1.19','Heltec','2026',100,8,915000,250000,10,5,20,20,
                         0.0,0.0,0,2,2,0,0,0);",
                params![&rid[..], &[0x81u8; 32][..]],
            )?;
            Ok(())
        })
        .unwrap();

    let peer_pk = [0x92u8; 32];
    let mk_frame = |name: &str, last_mod: u32| MeshContact {
        public_key: peer_pk,
        contact_type: ContactType::Chat,
        flags: ContactFlags(0),
        out_path: MeshPath::flood(),
        advertised_name: name.to_owned(),
        last_advertisement_secs: last_mod,
        latitude_e6: 0,
        longitude_e6: 0,
        last_modified_secs: last_mod,
    };

    let (cid, inserted) = store
        .save_contact_from_frame(rid, &mk_frame("PeerV1", 1_700_000_100))
        .unwrap();
    assert!(inserted);
    assert_eq!(cid, derive_contact_id(&rid, &peer_pk));
    assert!(
        store
            .fetch_sync_record_meta(SyncEntityKind::Contacts, cid)
            .unwrap()
            .unwrap()
            .dirty
    );
    assert!(
        !store
            .has_entity_tombstone(SyncEntityKind::Contacts, &cid)
            .unwrap()
    );

    store.delete_contact(cid).unwrap();
    assert!(
        store
            .fetch_contact_without_avatar_by_id(cid)
            .unwrap()
            .is_none()
    );
    assert!(
        store
            .has_entity_tombstone(SyncEntityKind::Contacts, &cid)
            .unwrap()
    );
    assert!(
        store
            .fetch_sync_record_meta(SyncEntityKind::Contacts, cid)
            .unwrap()
            .is_none()
    );
    let tombstones = store.fetch_entity_tombstones().unwrap();
    let contact_ts = tombstones
        .iter()
        .find(|t| t.entity_kind == SyncEntityKind::Contacts && t.entity_id == cid)
        .expect("contact tombstone recorded");
    assert_eq!(contact_ts.radio_id, Some(rid));
    assert!(contact_ts.deleted_at_ms > 0);

    let saved_stale = store
        .batch_save_contacts_from_frames(
            rid,
            &[mk_frame("StaleRF", 1_700_000_200)],
            1_700_000_300.0,
        )
        .unwrap();
    assert_eq!(saved_stale, 0);
    assert!(
        store
            .fetch_contact_without_avatar_by_id(cid)
            .unwrap()
            .is_none()
    );
    assert!(
        store
            .has_entity_tombstone(SyncEntityKind::Contacts, &cid)
            .unwrap()
    );

    let fresh_secs = u32::try_from(contact_ts.deleted_at_ms / 1_000 + 60).unwrap_or(u32::MAX);
    let saved_fresh = store
        .batch_save_contacts_from_frames(
            rid,
            &[mk_frame("FreshRF", fresh_secs)],
            f64::from(fresh_secs),
        )
        .unwrap();
    assert_eq!(saved_fresh, 1);
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_id(cid)
            .unwrap()
            .unwrap()
            .name,
        "FreshRF"
    );
    assert!(
        !store
            .has_entity_tombstone(SyncEntityKind::Contacts, &cid)
            .unwrap()
    );

    let hashtag_secret = meshcore::hashtag_channel_secret("#secret-mesh-ops");
    let synced_slots = store
        .apply_channel_batch_sync_plan(
            rid,
            &ChannelBatchSyncPlan {
                upserts: vec![ChannelSlotUpsert::InsertNew {
                    slot: ChannelSlotIndex(1),
                    name: "#secret-mesh-ops".to_owned(),
                    secret: meshcore::Secret::new(hashtag_secret),
                }],
                deletions: vec![],
                message_wipes: vec![],
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap();
    let hash_ch_id = synced_slots[0].id.0;
    assert_eq!(hash_ch_id, derive_channel_id(&rid, &hashtag_secret));
    assert_eq!(hash_ch_id[6] >> 4, 5);

    let remote_name_1 = store
        .ensure_sync_remote_record_name(SyncEntityKind::Channels, hash_ch_id)
        .unwrap();
    let remote_name_idem = store
        .ensure_sync_remote_record_name(SyncEntityKind::Channels, hash_ch_id)
        .unwrap();
    assert_eq!(remote_name_1, remote_name_idem);
    let remote_uuid_1 = parse_uuid(&remote_name_1).unwrap();
    assert_eq!(remote_uuid_1[6] >> 4, 4);
    assert_eq!(remote_uuid_1[8] >> 6, 0b10);
    assert_ne!(remote_uuid_1, hash_ch_id);

    let dir2 = tempdir().unwrap();
    let store2 = SqliteStore::open(StoragePaths::with_single_dir(dir2.path())).unwrap();
    let remote_name_2 = store2
        .ensure_sync_remote_record_name(SyncEntityKind::Channels, hash_ch_id)
        .unwrap();
    assert_ne!(remote_name_1, remote_name_2);

    let mk_in_msg = |contact_id, channel_id, text: &str, ts| MessageDto {
        ack_code: None,
        admitted_seq: 0,
        channel_id,
        contact_id,
        contains_self_mention: false,
        created_at_ms: i64::from(ts) * 1_000,
        deduplication_key: None,
        direction: MESSAGE_DIRECTION_INCOMING,
        failure_seen: false,
        has_inline_media: false,
        has_wire_send_time: true,
        heard_repeats: 0,
        id: [0u8; 16],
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
        payload_kind: MessagePayloadKind::Text,
        radio_id: rid,
        reaction_summary: None,
        region_scope: None,
        region_scope_matches: Vec::new(),
        reply_to_id: None,
        retry_attempt: 0,
        round_trip_time: None,
        route_type: None,
        rssi: None,
        send_count: 1,
        sender_key_prefix: Some(peer_pk[..6].to_vec()),
        sender_node_name: Some("FreshRF".to_owned()),
        sender_timestamp: Some(ts),
        snr: None,
        sort_date_ms: i64::from(ts) * 1_000,
        status: MessageStatus::Received,
        text: text.to_owned(),
        text_type: 0,
        timestamp: ts,
        timestamp_corrected: false,
        transport_raw_value: None,
        updated_at_ms: 0,
    };

    let ch_msg = mk_in_msg(
        None,
        Some(hash_ch_id),
        "tombstoned channel broadcast",
        5_001,
    );
    let (ch_msg_id, _) = store.derive_incoming_message_id(&ch_msg).unwrap();
    assert_eq!(
        store.save_received_channel_message(&ch_msg, false).unwrap(),
        ChannelMessageSaveOutcome::Saved
    );
    assert!(store.fetch_message(ch_msg_id).unwrap().is_some());
    store
        .delete_message_with_parent_recompute(ch_msg_id)
        .unwrap();
    assert!(
        store
            .has_entity_tombstone(SyncEntityKind::Messages, &ch_msg_id)
            .unwrap()
    );
    assert_eq!(
        store.save_received_channel_message(&ch_msg, false).unwrap(),
        ChannelMessageSaveOutcome::Duplicate(ch_msg_id)
    );
    assert!(store.fetch_message(ch_msg_id).unwrap().is_none());

    let contact_dto = store
        .fetch_contact_without_avatar_by_id(cid)
        .unwrap()
        .unwrap();
    let dm_msg = mk_in_msg(Some(cid), None, "tombstoned dm", 5_002);
    let (dm_msg_id, _) = store.derive_incoming_message_id(&dm_msg).unwrap();
    let (dm_adm, _) = store
        .admit_direct_message_with_rules(&dm_msg, 0, Some(&contact_dto), None, false)
        .unwrap();
    assert!(matches!(dm_adm, DirectMessageAdmission::Saved(Some(_))));
    assert!(store.fetch_message(dm_msg_id).unwrap().is_some());
    store
        .delete_message_with_parent_recompute(dm_msg_id)
        .unwrap();
    assert!(
        store
            .has_entity_tombstone(SyncEntityKind::Messages, &dm_msg_id)
            .unwrap()
    );
    let (dm_replay_adm, _) = store
        .admit_direct_message_with_rules(&dm_msg, 0, Some(&contact_dto), None, false)
        .unwrap();
    assert_eq!(dm_replay_adm, DirectMessageAdmission::Discarded);
    assert!(store.fetch_message(dm_msg_id).unwrap().is_none());

    let room = store
        .reuse_or_create_room_membership(&RoomMembershipPresentation {
            radio_id: rid,
            public_key: vec![0x99; 32],
            name: "SyncRoom".to_owned(),
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    let room_post = RoomMessageDto {
        ack_code: None,
        admitted_seq: 0,
        author: RoomPostAuthor::Remote {
            prefix: Some([0x11, 0x22, 0x33, 0x44]),
        },
        author_name: None,
        created_at_ms: 5_003_000,
        deduplication_key: String::new(),
        failure_seen: false,
        has_inline_media: false,
        id: [0u8; 16],
        max_retry_attempts: 0,
        retry_attempt: 0,
        room_membership_id: room.id,
        round_trip_time: None,
        status: RoomMessageStatus::Received,
        text: "tombstoned room post".to_owned(),
        timestamp: 5_003,
        updated_at_ms: 0,
    };
    let room_saved = store
        .insert_received_room_post_with_rules(&room_post, rid, true, None)
        .unwrap()
        .saved
        .expect("room post saved");
    store.clear_room_conversation(room.id).unwrap();
    assert!(
        store
            .has_entity_tombstone(SyncEntityKind::RoomMessages, &room_saved.id)
            .unwrap()
    );
    let room_replayed = store
        .insert_received_room_post_with_rules(&room_post, rid, true, None)
        .unwrap();
    assert!(room_replayed.saved.is_none());
    assert!(store.fetch_room_message(room_saved.id).unwrap().is_none());

    let rr_first = PendingRouteRestoreRow {
        radio_id: rid,
        public_key: peer_pk,
        out_path_length: 2,
        out_path: vec![0xAA, 0xBB],
        created_at_ms: 50_000,
    };
    let rr_duplicate = PendingRouteRestoreRow {
        radio_id: rid,
        public_key: peer_pk,
        out_path_length: 255,
        out_path: Vec::new(),
        created_at_ms: 55_000,
    };
    store.save_pending_route_restore(&rr_first).unwrap();
    store.save_pending_route_restore(&rr_duplicate).unwrap();
    assert_eq!(
        store.fetch_pending_route_restores(rid).unwrap(),
        vec![rr_first]
    );
    assert!(store.delete_pending_route_restore(rid, &peer_pk).unwrap());
    assert!(!store.delete_pending_route_restore(rid, &peer_pk).unwrap());
    assert!(store.fetch_pending_route_restores(rid).unwrap().is_empty());

    let op1_id = store
        .enqueue_pending_secret_op(
            PendingSecretOpKind::Save,
            SecretScope::RoomMember,
            &peer_pk,
            Some(b"room-secret"),
            60_000,
        )
        .unwrap();
    let op2_id = store
        .enqueue_pending_secret_op(
            PendingSecretOpKind::Delete,
            SecretScope::RemoteAdmin,
            &[0xA5; 32],
            None,
            61_000,
        )
        .unwrap();
    assert!(op2_id > op1_id);
    let ops = store.fetch_pending_secret_ops().unwrap();
    assert_eq!(ops.len(), 2);
    assert_eq!(ops[0].id, op1_id);
    assert_eq!(ops[0].op_kind, PendingSecretOpKind::Save);
    assert_eq!(ops[0].scope, SecretScope::RoomMember);
    assert_eq!(ops[0].public_key, peer_pk);
    assert_eq!(ops[0].secret_utf8.as_deref(), Some(&b"room-secret"[..]));
    assert_eq!(ops[0].created_at_ms, 60_000);
    assert_eq!(ops[1].id, op2_id);
    assert_eq!(ops[1].op_kind, PendingSecretOpKind::Delete);
    assert_eq!(ops[1].scope, SecretScope::RemoteAdmin);
    assert_eq!(ops[1].secret_utf8, None);
    assert!(store.delete_pending_secret_op(op1_id).unwrap());
    assert!(!store.delete_pending_secret_op(op1_id).unwrap());
    assert_eq!(store.fetch_pending_secret_ops().unwrap().len(), 1);
}
