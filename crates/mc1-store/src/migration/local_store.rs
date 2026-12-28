use crate::backup::{
    commit::AvatarRank,
    dto::{NOTIFICATION_LEVEL_ALL, NOTIFICATION_LEVEL_MENTIONS_ONLY, NOTIFICATION_LEVEL_MUTED},
};
use crate::db::{
    MigrationLockGuard, SCHEMA_VERSION, StoragePaths, acquire_migration_guard,
    schema::create_migration_base_tables,
    schema_indexes::{FTS_INDEXES_DDL, OPERATIONAL_INDEXES_DDL},
    sweep_orphan_staging_files,
};
use crate::error::StorageError;
use rusqlite::{Connection, OpenFlags, TransactionBehavior, params};
use std::collections::{HashMap, HashSet};
use std::fs;
use std::io::ErrorKind;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};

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

    pub fn finalize(mut self, fingerprint: &str, cancel: &AtomicBool) -> Result<(), StorageError> {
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

        // Flush pages written while synchronous = OFF before atomically installing the DB.
        sync_file(&self.paths.local_migration_staging_path())?;
        check_cancel(cancel)?;

        remove_wal_pair(&self.paths.wal_path(), &self.paths.shm_path())?;
        fs::rename(
            self.paths.local_migration_staging_path(),
            self.paths.db_path(),
        )?;
        sync_dir(self.paths.db_dir())?;
        self.finalized = true;
        Ok(())
    }
}

fn prune_dangling_radio_rows_tx(tx: &Connection) -> Result<(), StorageError> {
    for table in [
        "radio_endpoints",
        "radio_regions",
        "contacts",
        "channels",
        "messages",
        "reactions",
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
}
