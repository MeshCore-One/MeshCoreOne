use crate::backup::{
    commit::AvatarRank,
    dto::{NOTIFICATION_LEVEL_ALL, NOTIFICATION_LEVEL_MENTIONS_ONLY, NOTIFICATION_LEVEL_MUTED},
};
use crate::codec::uuid_v4::UuidBytes;
use crate::db::{
    BUSY_TIMEOUT_MS, MIGRATION_COPY_DIR_PREFIX, MigrationLockGuard, ROLLBACK_ARCHIVE_PREFIX,
    SCHEMA_VERSION, SqliteStore, StoragePaths, acquire_migration_guard, query_all,
    schema::create_migration_base_tables,
    schema_indexes::{FTS_INDEXES_DDL, OPERATIONAL_INDEXES_DDL},
    sweep_orphan_staging_files,
};
use crate::error::StorageError;
use crate::store::text_rules::bind_recently_blocked_contacts_tx;
use rusqlite::{Connection, ErrorCode, OpenFlags, OptionalExtension, TransactionBehavior, params};
use std::collections::{HashMap, HashSet};
use std::fs;
use std::io::ErrorKind;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::Duration;

static ARCHIVE_NONCE: AtomicU64 = AtomicU64::new(0);

pub const STORE_META_MIGRATION_FINGERPRINT_KEY: &str = "migration_fingerprint";
pub const SWIFT_DISTANT_PAST_MAX_EPOCH_SECS: f64 = -60_000_000_000.0;

pub fn normalize_out_path_length(raw: i64) -> u8 {
    u8::try_from(raw).unwrap_or(u8::MAX)
}

pub fn normalize_notification_level(raw: i64, legacy_is_muted: Option<bool>) -> u8 {
    match raw {
        -1 if legacy_is_muted == Some(true) => NOTIFICATION_LEVEL_MUTED,
        0 => NOTIFICATION_LEVEL_MUTED,
        1 => NOTIFICATION_LEVEL_MENTIONS_ONLY,
        _ => NOTIFICATION_LEVEL_ALL,
    }
}

pub(crate) fn check_cancel(cancel: &AtomicBool) -> Result<(), StorageError> {
    if cancel.load(Ordering::Acquire) {
        return Err(StorageError::Cancelled);
    }
    Ok(())
}

pub(crate) fn check_finite(val: f64, field: &'static str) -> Result<f64, StorageError> {
    if !val.is_finite() {
        return Err(StorageError::NonFiniteFloat { field });
    }
    Ok(val)
}

pub(crate) fn check_opt_finite(
    val: Option<f64>,
    field: &'static str,
) -> Result<Option<f64>, StorageError> {
    val.map(|v| check_finite(v, field)).transpose()
}

pub(crate) fn default_override(raw: &str) -> &str {
    if raw.is_empty() { "inherit" } else { raw }
}

pub struct LocalMigrationWriter {
    _lock: MigrationLockGuard,
    paths: StoragePaths,
    pub(crate) conn: Option<Connection>,
    pub(crate) now_secs: f64,
    pub(crate) explicit_avatar_keys: HashSet<Vec<u8>>,
    pub(crate) legacy_avatar_winners: HashMap<Vec<u8>, AvatarRank>,
    finalized: bool,
}

impl Drop for LocalMigrationWriter {
    fn drop(&mut self) {
        drop(self.conn.take());
        if !self.finalized {
            let _ = remove_staging_files(&self.paths);
        }
    }
}

impl LocalMigrationWriter {
    pub fn create(paths: &StoragePaths, now_secs: f64) -> Result<Self, StorageError> {
        check_finite(now_secs, "now_secs")?;
        fs::create_dir_all(paths.db_dir())?;
        fs::create_dir_all(paths.staging_dir())?;
        let lock = acquire_migration_guard(paths)?;
        sweep_orphan_staging_files(paths)?;
        remove_staging_files(paths)?;

        let flags = OpenFlags::SQLITE_OPEN_READ_WRITE
            | OpenFlags::SQLITE_OPEN_CREATE
            | OpenFlags::SQLITE_OPEN_NO_MUTEX;
        let conn = Connection::open_with_flags(paths.local_migration_staging_path(), flags)?;
        conn.execute_batch(
            "PRAGMA journal_mode = OFF;\nPRAGMA synchronous = OFF;\nPRAGMA foreign_keys = OFF;\nPRAGMA recursive_triggers = ON;",
        )?;
        create_migration_base_tables(&conn)?;
        conn.pragma_update(None, "user_version", SCHEMA_VERSION)?;

        Ok(Self {
            _lock: lock,
            paths: paths.clone(),
            conn: Some(conn),
            now_secs,
            explicit_avatar_keys: HashSet::new(),
            legacy_avatar_winners: HashMap::new(),
            finalized: false,
        })
    }

    pub(crate) fn with_batch_tx<T>(
        &mut self,
        rows_len: usize,
        cancel: &AtomicBool,
        sql: &str,
        f: impl FnOnce(&mut rusqlite::Statement<'_>) -> Result<T, StorageError>,
    ) -> Result<Option<T>, StorageError> {
        check_cancel(cancel)?;
        if rows_len == 0 {
            return Ok(None);
        }
        let tx = self
            .conn_mut()?
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        let out = {
            let mut stmt = tx.prepare(sql)?;
            f(&mut stmt)?
        };
        tx.commit()?;
        Ok(Some(out))
    }

    pub(crate) fn ingest_each<T>(
        &mut self,
        rows: &[T],
        cancel: &AtomicBool,
        sql: &str,
        mut f: impl FnMut(&mut rusqlite::Statement<'_>, &T) -> Result<usize, StorageError>,
    ) -> Result<usize, StorageError> {
        Ok(self
            .with_batch_tx(rows.len(), cancel, sql, |stmt| {
                let mut count = 0usize;
                for row in rows {
                    check_cancel(cancel)?;
                    count += f(stmt, row)?;
                }
                Ok(count)
            })?
            .unwrap_or(0))
    }

    pub(crate) fn conn_mut(&mut self) -> Result<&mut Connection, StorageError> {
        self.conn
            .as_mut()
            .ok_or_else(|| StorageError::Io(std::io::Error::other("migration closed")))
    }

    pub fn finalize(self, fingerprint: &str, cancel: &AtomicBool) -> Result<(), StorageError> {
        let _ = self.finalize_with_archive(fingerprint, None, cancel)?;
        Ok(())
    }

    pub fn finalize_with_archive(
        mut self,
        fingerprint: &str,
        archive_prior_epoch_secs: Option<i64>,
        cancel: &AtomicBool,
    ) -> Result<Option<String>, StorageError> {
        check_cancel(cancel)?;
        let mut conn = self
            .conn
            .take()
            .ok_or_else(|| StorageError::Io(std::io::Error::other("migration closed")))?;

        conn.execute_batch(OPERATIONAL_INDEXES_DDL)?;
        check_cancel(cancel)?;

        {
            let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
            prune_dangling_radio_rows_tx(&tx)?;
            check_cancel(cancel)?;
            let radios: HashSet<UuidBytes> = query_all(
                &tx,
                "SELECT DISTINCT radio_id FROM recently_blocked_messages WHERE conversation_id IS NULL AND contact_id IS NULL AND sender_prefix IS NOT NULL;",
                [],
                |r| {
                    let bytes: Vec<u8> = r.get(0)?;
                    bytes.try_into().map_err(|_| StorageError::Io(std::io::Error::new(ErrorKind::InvalidData, "invalid radio_id")))
                },
            )?.into_iter().collect();
            bind_recently_blocked_contacts_tx(&tx, &radios)?;
            tx.execute(
                "INSERT OR REPLACE INTO store_meta (key, value) VALUES (?1, ?2);",
                params![STORE_META_MIGRATION_FINGERPRINT_KEY, fingerprint],
            )?;
            tx.commit()?;
        }

        check_cancel(cancel)?;
        conn.execute_batch(FTS_INDEXES_DDL)?;
        check_cancel(cancel)?;
        conn.execute_batch(
            "INSERT INTO messages_fts(messages_fts) VALUES ('rebuild');\nINSERT INTO room_messages_fts(room_messages_fts) VALUES ('rebuild');",
        )?;
        check_cancel(cancel)?;

        check_foreign_keys(&conn)?;
        conn.execute_batch("PRAGMA journal_mode = WAL;\nPRAGMA synchronous = NORMAL;")?;
        conn.query_row("PRAGMA wal_checkpoint(TRUNCATE);", [], |_| Ok(()))?;
        conn.close().map_err(|(_, e)| StorageError::Sqlite(e))?;

        remove_wal_pair(
            &self.paths.db_dir().join("mc1.sqlite.staging-wal"),
            &self.paths.db_dir().join("mc1.sqlite.staging-shm"),
        )?;
        unlink_if_exists(&self.paths.db_dir().join("mc1.sqlite.staging-journal"))?;

        // Flush pages written while synchronous = OFF before atomically swapping over the live DB.
        sync_file(&self.paths.local_migration_staging_path())?;
        check_cancel(cancel)?;

        let archived_name = if let Some(epoch_secs) = archive_prior_epoch_secs {
            archive_prior_db_if_present(&self.paths, epoch_secs)?
        } else {
            None
        };

        flush_live_wal_before_replace(&self.paths)?;

        fs::rename(
            self.paths.local_migration_staging_path(),
            self.paths.db_path(),
        )?;
        sync_dir(self.paths.db_dir())?;
        self.finalized = true;
        Ok(archived_name)
    }
}

pub fn read_migration_fingerprint(store: &SqliteStore) -> Result<Option<String>, StorageError> {
    store.with_read(|conn| {
        let val = conn
            .query_row(
                "SELECT value FROM store_meta WHERE key = ?1;",
                [STORE_META_MIGRATION_FINGERPRINT_KEY],
                |r| r.get(0),
            )
            .optional()?;
        Ok(val)
    })
}

pub fn read_migration_fingerprint_at_path(
    paths: &StoragePaths,
) -> Result<Option<String>, StorageError> {
    let db_path = paths.db_path();
    if !db_path.exists() {
        return Ok(None);
    }
    let rw_flags = OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_NO_MUTEX;
    let conn = match Connection::open_with_flags(&db_path, rw_flags) {
        Ok(conn) => conn,
        Err(rusqlite::Error::SqliteFailure(err, _))
            if matches!(
                err.code,
                ErrorCode::ReadOnly | ErrorCode::PermissionDenied | ErrorCode::CannotOpen
            ) =>
        {
            if !db_path.exists() {
                return Ok(None);
            }
            let ro_flags = OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX;
            Connection::open_with_flags(&db_path, ro_flags)?
        }
        Err(err) => return Err(StorageError::Sqlite(err)),
    };
    conn.busy_timeout(Duration::from_millis(BUSY_TIMEOUT_MS))?;
    conn.execute_batch("PRAGMA query_only = ON;")?;
    let has_store_meta: Option<i64> = conn
        .query_row(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'store_meta' LIMIT 1;",
            [],
            |r| r.get(0),
        )
        .optional()?;
    if has_store_meta.is_none() {
        return Ok(None);
    }
    let val = conn
        .query_row(
            "SELECT value FROM store_meta WHERE key = ?1;",
            [STORE_META_MIGRATION_FINGERPRINT_KEY],
            |r| r.get(0),
        )
        .optional()?;
    Ok(val)
}

fn flush_live_wal_before_replace(paths: &StoragePaths) -> Result<(), StorageError> {
    let live_db = paths.db_path();
    if live_db.exists() {
        let conn = Connection::open_with_flags(
            &live_db,
            OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_NO_MUTEX,
        )?;
        conn.busy_timeout(Duration::from_millis(BUSY_TIMEOUT_MS))?;
        let busy: i64 = conn.query_row("PRAGMA wal_checkpoint(TRUNCATE);", [], |r| r.get(0))?;
        if busy != 0 {
            return Err(StorageError::Sqlite(rusqlite::Error::SqliteFailure(
                rusqlite::ffi::Error::new(rusqlite::ffi::SQLITE_BUSY),
                Some("live database WAL checkpoint busy".to_owned()),
            )));
        }
        let mode: String = conn.query_row("PRAGMA journal_mode = DELETE;", [], |r| r.get(0))?;
        if !mode.eq_ignore_ascii_case("delete") {
            return Err(StorageError::Sqlite(rusqlite::Error::SqliteFailure(
                rusqlite::ffi::Error::new(rusqlite::ffi::SQLITE_BUSY),
                Some(format!(
                    "failed to switch live database journal_mode to DELETE (got {mode})"
                )),
            )));
        }
        conn.close().map_err(|(_, e)| StorageError::Sqlite(e))?;
        sync_file(&live_db)?;
    }
    remove_wal_pair(&paths.wal_path(), &paths.shm_path())?;
    Ok(())
}

fn prune_dangling_radio_rows_tx(tx: &Connection) -> Result<(), StorageError> {
    for table in [
        "radio_endpoints",
        "radio_regions",
        "contacts",
        "channels",
        "messages",
        "reactions",
        "legacy_message_preview_blobs",
        "pending_sends",
        "remote_node_sessions",
        "saved_trace_paths",
        "blocked_channel_senders",
        "discovered_nodes",
        "rx_log_entries",
        "recently_blocked_messages",
        "watchlist_failures",
    ] {
        tx.execute(
            &format!(
                "DELETE FROM {table} WHERE NOT EXISTS (SELECT 1 FROM radios d WHERE d.radio_id = {table}.radio_id);"
            ),
            [],
        )?;
    }
    tx.execute(
        "DELETE FROM node_status_snapshots
         WHERE self_radio_id IS NOT NULL
           AND NOT EXISTS (SELECT 1 FROM radios d WHERE d.radio_id = node_status_snapshots.self_radio_id);",
        [],
    )?;
    tx.execute_batch(
        "DELETE FROM message_repeats WHERE NOT EXISTS (SELECT 1 FROM messages m WHERE m.id = message_repeats.message_id);
         DELETE FROM legacy_message_preview_blobs WHERE NOT EXISTS (SELECT 1 FROM messages m WHERE m.id = legacy_message_preview_blobs.message_id);
         DELETE FROM reactions WHERE NOT EXISTS (SELECT 1 FROM messages m WHERE m.id = reactions.message_id);
         DELETE FROM pending_sends WHERE NOT EXISTS (SELECT 1 FROM messages m WHERE m.id = pending_sends.message_id AND m.radio_id = pending_sends.radio_id);
         DELETE FROM room_messages WHERE NOT EXISTS (SELECT 1 FROM remote_node_sessions s WHERE s.id = room_messages.session_id);
         DELETE FROM trace_path_runs WHERE NOT EXISTS (SELECT 1 FROM saved_trace_paths p WHERE p.id = trace_path_runs.saved_path_id);",
    )?;
    Ok(())
}

fn check_foreign_keys(conn: &Connection) -> Result<(), StorageError> {
    let mut stmt = conn.prepare("PRAGMA foreign_key_check;")?;
    let mut rows = stmt.query([])?;
    if let Some(row) = rows.next()? {
        let table: String = row.get(0)?;
        let parent: String = row.get(2)?;
        return Err(StorageError::ForeignKeyViolation { table, parent });
    }
    Ok(())
}

fn staging_paths(paths: &StoragePaths) -> [PathBuf; 4] {
    [
        paths.local_migration_staging_path(),
        paths.db_dir().join("mc1.sqlite.staging-wal"),
        paths.db_dir().join("mc1.sqlite.staging-shm"),
        paths.db_dir().join("mc1.sqlite.staging-journal"),
    ]
}

fn remove_staging_files(paths: &StoragePaths) -> Result<(), StorageError> {
    for p in staging_paths(paths) {
        unlink_if_exists(&p)?;
    }
    Ok(())
}

fn remove_wal_pair(wal: &Path, shm: &Path) -> Result<(), StorageError> {
    unlink_if_exists(wal)?;
    unlink_if_exists(shm)?;
    Ok(())
}

fn unlink_if_exists(path: &Path) -> Result<(), StorageError> {
    match fs::remove_file(path) {
        Ok(()) => Ok(()),
        Err(err) if err.kind() == ErrorKind::NotFound => Ok(()),
        Err(err) => Err(StorageError::Io(err)),
    }
}

fn sync_file(path: &Path) -> Result<(), StorageError> {
    let file = fs::File::open(path)?;
    file.sync_all()?;
    Ok(())
}

#[cfg(unix)]
fn sync_dir(path: &Path) -> Result<(), StorageError> {
    let dir = fs::File::open(path)?;
    dir.sync_all()?;
    Ok(())
}

#[cfg(not(unix))]
fn sync_dir(_path: &Path) -> Result<(), StorageError> {
    Ok(())
}

fn archive_prior_db_if_present(
    paths: &StoragePaths,
    epoch_secs: i64,
) -> Result<Option<String>, StorageError> {
    let live_db = paths.db_path();
    if !live_db.exists() {
        return Ok(None);
    }
    fs::create_dir_all(paths.staging_dir())?;
    let nonce = ARCHIVE_NONCE.fetch_add(1, Ordering::Relaxed);
    let tmp_dir = paths.staging_dir().join(format!(
        "{MIGRATION_COPY_DIR_PREFIX}archive-{epoch_secs}-{nonce}"
    ));
    fs::create_dir_all(&tmp_dir)?;

    let copy_result = (|| -> Result<(), StorageError> {
        let archived_db = tmp_dir.join("mc1.sqlite");
        let archived_db_str = archived_db.to_str().ok_or_else(|| {
            StorageError::Io(std::io::Error::new(
                ErrorKind::InvalidInput,
                "non-utf8 archive path",
            ))
        })?;
        // Use VACUUM INTO for an atomic, WAL-consistent single-file snapshot.
        let src = Connection::open_with_flags(
            &live_db,
            OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_NO_MUTEX,
        )?;
        src.busy_timeout(Duration::from_millis(BUSY_TIMEOUT_MS))?;
        src.execute("VACUUM INTO ?1;", [archived_db_str])?;
        src.close().map_err(|(_, e)| StorageError::Sqlite(e))?;
        sync_file(&archived_db)?;
        sync_dir(&tmp_dir)?;
        Ok(())
    })();
    if let Err(err) = copy_result {
        let _ = fs::remove_dir_all(&tmp_dir);
        return Err(err);
    }

    let final_name = format!("{ROLLBACK_ARCHIVE_PREFIX}{epoch_secs}");
    let final_dir = paths.staging_dir().join(&final_name);
    let displaced_dir = if final_dir.exists() {
        let displaced = paths.staging_dir().join(format!(
            "{MIGRATION_COPY_DIR_PREFIX}displaced-{epoch_secs}-{nonce}"
        ));
        fs::rename(&final_dir, &displaced)?;
        Some(displaced)
    } else {
        None
    };

    if let Err(err) = fs::rename(&tmp_dir, &final_dir) {
        if let Some(ref displaced) = displaced_dir {
            let _ = fs::rename(displaced, &final_dir);
        }
        let _ = fs::remove_dir_all(&tmp_dir);
        return Err(StorageError::Io(err));
    }

    if let Some(displaced) = displaced_dir {
        let _ = fs::remove_dir_all(displaced);
    }
    for entry in fs::read_dir(paths.staging_dir())? {
        let entry = entry?;
        let Some(name) = entry.file_name().to_str().map(str::to_owned) else {
            continue;
        };
        if (name.starts_with(ROLLBACK_ARCHIVE_PREFIX) && name != final_name)
            || name.starts_with(MIGRATION_COPY_DIR_PREFIX)
        {
            let path = entry.path();
            if path.is_dir() {
                let _ = fs::remove_dir_all(path);
            } else {
                let _ = fs::remove_file(path);
            }
        }
    }
    sync_dir(paths.staging_dir())?;
    Ok(Some(final_name))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::db::create_all_tables;

    #[test]
    fn check_foreign_keys_reports_table_and_parent() {
        let conn = Connection::open_in_memory().expect("open mem");
        conn.execute_batch("PRAGMA foreign_keys = OFF;")
            .expect("fk off");
        create_all_tables(&conn).expect("schema");
        conn.execute(
            "INSERT INTO message_repeats (id, message_id, received_at, path_nodes, path_length)
             VALUES (X'00000000000040008000000000000001', X'00000000000040008000000000000099', 1.0, X'01', 1);",
            [],
        )
        .expect("insert orphan");
        let err = check_foreign_keys(&conn).expect_err("fk check");
        assert!(matches!(
            err,
            StorageError::ForeignKeyViolation { ref table, ref parent }
            if table == "message_repeats" && parent == "messages"
        ));
    }

    #[test]
    fn flush_live_wal_and_prune_active_radio_orphan_preview_blobs() {
        let dir = tempfile::tempdir().expect("tempdir");
        let paths = StoragePaths::with_single_dir(dir.path());
        {
            let conn = Connection::open(paths.db_path()).expect("open");
            conn.execute_batch(
                "PRAGMA journal_mode = WAL; PRAGMA wal_autocheckpoint = 0;
                 CREATE TABLE store_meta (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL);",
            )
            .expect("init");
            conn.execute(
                "INSERT INTO store_meta VALUES ('pre_rename', 'wal-survives-aborted-rename');",
                [],
            )
            .expect("insert wal");
            assert!(fs::metadata(paths.wal_path()).expect("wal").len() > 0);
            let raw_db = fs::read(paths.db_path()).expect("read db");
            assert!(
                !raw_db
                    .windows(b"wal-survives-aborted-rename".len())
                    .any(|w| w == b"wal-survives-aborted-rename")
            );
        }
        flush_live_wal_before_replace(&paths).expect("flush");
        assert!(!paths.wal_path().exists() && !paths.shm_path().exists());
        let check = Connection::open(paths.db_path()).expect("reopen");
        let (mode, val): (String, String) = check
            .query_row(
                "SELECT (SELECT * FROM pragma_journal_mode), value FROM store_meta WHERE key = 'pre_rename';",
                [],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .expect("readback");
        assert!(mode.eq_ignore_ascii_case("delete"));
        assert_eq!(val, "wal-survives-aborted-rename");

        let mem = Connection::open_in_memory().expect("mem");
        mem.execute_batch("PRAGMA foreign_keys = OFF;")
            .expect("fk off");
        create_migration_base_tables(&mem).expect("base tables");
        mem.execute(
            "INSERT INTO radios (device_id, radio_id, public_key, node_name, firmware_version, firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude, ble_pin, manual_add_contacts, multi_acks, telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env, advert_location_policy, last_connected, last_contact_sync, is_active)
             VALUES (X'01000000000040008000000000000001', X'01000000000040008000000000000002', X'1111111111111111111111111111111111111111111111111111111111111111', 'R', 11, '1.11', 'H', '2026', 100, 8, 915000, 250000, 10, 5, 20, 20, 0.0, 0.0, 0, 0, 1, 1, 0, 0, 0, 1.0, 0, 1);",
            [],
        )
        .expect("radio");
        mem.execute(
            "INSERT INTO messages (id, radio_id, text, timestamp, created_at, sort_date, direction_raw_value, status_raw_value, text_type_raw_value, path_length, is_read)
             VALUES (X'03000000000040008000000000000001', X'01000000000040008000000000000002', 'ok', 10, 10.0, 10.0, 0, 2, 0, 0, 1);",
            [],
        )
        .expect("msg");
        mem.execute_batch(
            "INSERT INTO legacy_message_preview_blobs (message_id, radio_id, image_data, icon_data) VALUES
             (X'03000000000040008000000000000001', X'01000000000040008000000000000002', X'4845524F', NULL),
             (X'03000000000040008000000000000099', X'01000000000040008000000000000002', X'4F525048', NULL);",
        )
        .expect("blobs");
        prune_dangling_radio_rows_tx(&mem).expect("prune");
        check_foreign_keys(&mem).expect("fk clean");
        let kept: Vec<u8> = mem
            .query_row(
                "SELECT image_data FROM legacy_message_preview_blobs;",
                [],
                |r| r.get(0),
            )
            .expect("kept blob");
        assert_eq!(kept, b"HERO");
    }
}
