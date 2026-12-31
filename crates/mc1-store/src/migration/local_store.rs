use crate::backup::{
    commit::{AvatarRank, fallback_incoming_message_dedup_key, room_post_sort_ms},
    dto::{
        MessagePayloadKind, MessageStatus, NOTIFICATION_LEVEL_ALL,
        NOTIFICATION_LEVEL_MENTIONS_ONLY, NOTIFICATION_LEVEL_MUTED, ReactionStatus,
    },
    wire_v1_v2::{map_legacy_carrier_status, parse_legacy_reaction_carrier_text},
};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::codec::uuid_v5::{
    derive_message_id, derive_message_repeat_id, derive_reaction_id, derive_room_message_id,
    ms_to_unix_secs_floor, outgoing_message_dedup_key, outgoing_room_message_dedup_key,
};
use crate::db::{
    MigrationLockGuard, SCHEMA_VERSION, StoragePaths, acquire_migration_guard,
    acquire_staging_shared_locks, blob_uuid, opt_blob_uuid,
    schema::create_migration_base_tables,
    schema_indexes::{FTS_INDEXES_DDL, OPERATIONAL_INDEXES_DDL},
    sweep_orphan_staging_files,
};
use crate::error::StorageError;
use crate::migration::ingest_core::{resolve_preferred_radio_id_tx, resolve_radio_id_tx};
use crate::migration::ingest_messages::upsert_migrated_reaction_tx;
use crate::migration::records_local::TextRulesKeyMigrationEntry;
use crate::store::diagnostics::DECRYPT_STATUS_NO_MATCHING_KEY;
use crate::store::messages::{MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING};
use crate::store::reactions::recompute_message_reaction_summary_tx;
use crate::store::rooms::ROOM_MESSAGE_INSERT_COLS;
use crate::store::text_rules::set_text_rules_selection_tx;
use crate::text_rules::{TextRulesKey, TextRulesKind, TextRulesSelection};
use mc1_codecs::media::{
    MCO_IMAGE_APP_DATA_TYPE, MESH_SEQ_APP_DATA_TYPE, MessageTransport,
    classify_channel_datagram_for_transport,
};
use mc1_codecs::{channel_datagram_dedup_key, channel_text_dedup_key, direct_message_dedup_key};
use rusqlite::{
    Connection, OpenFlags, OptionalExtension, Transaction, TransactionBehavior, params,
};
use std::collections::{BTreeSet, HashMap, HashSet};
use std::fs;
use std::io::ErrorKind;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

pub const STORE_META_MIGRATION_FINGERPRINT_KEY: &str = "migration_fingerprint";
pub const STORE_META_MIGRATION_USER_DEFAULTS_REMAP_KEY: &str = "migration_user_defaults_remap";
pub const SWIFT_DISTANT_PAST_MAX_EPOCH_SECS: f64 = -60_000_000_000.0;

const MIG_STREAM_BATCH_SIZE: i64 = 500;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum MigrationStoreProbe {
    MissingOrEmpty,
    Committed {
        fingerprint: String,
        pending_user_defaults_remap_json: Option<String>,
    },
    FreshRuntimeStore,
    UncommittedOrInvalid,
}

pub fn probe_migration_store_state(db_dir: &Path) -> MigrationStoreProbe {
    let db_path = StoragePaths::with_single_dir(db_dir).db_path();
    let meta = match fs::metadata(&db_path) {
        Ok(m) => m,
        Err(err) if err.kind() == ErrorKind::NotFound => {
            return MigrationStoreProbe::MissingOrEmpty;
        }
        Err(_) => return MigrationStoreProbe::UncommittedOrInvalid,
    };
    if !meta.is_file() {
        return MigrationStoreProbe::UncommittedOrInvalid;
    }
    if meta.len() == 0 {
        return MigrationStoreProbe::MissingOrEmpty;
    }
    let flags = OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX;
    let Ok(conn) = Connection::open_with_flags(&db_path, flags) else {
        return MigrationStoreProbe::UncommittedOrInvalid;
    };
    let _ = conn.busy_timeout(Duration::from_millis(250));
    let Ok(user_version) = conn.query_row::<i32, _, _>("PRAGMA user_version;", [], |r| r.get(0))
    else {
        return MigrationStoreProbe::UncommittedOrInvalid;
    };
    let Ok(has_store_meta) = conn.query_row::<bool, _, _>(
        "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'store_meta');",
        [],
        |r| r.get(0),
    ) else {
        return MigrationStoreProbe::UncommittedOrInvalid;
    };
    if !has_store_meta {
        return MigrationStoreProbe::UncommittedOrInvalid;
    }
    let Ok(fp) = conn
        .query_row::<String, _, _>(
            "SELECT value FROM store_meta WHERE key = ?1 LIMIT 1;",
            [STORE_META_MIGRATION_FINGERPRINT_KEY],
            |r| r.get(0),
        )
        .optional()
    else {
        return MigrationStoreProbe::UncommittedOrInvalid;
    };
    if let Some(fingerprint) = fp.filter(|s| !s.trim().is_empty()) {
        let pending_user_defaults_remap_json = conn
            .query_row::<String, _, _>(
                "SELECT value FROM store_meta WHERE key = ?1 LIMIT 1;",
                [STORE_META_MIGRATION_USER_DEFAULTS_REMAP_KEY],
                |r| r.get(0),
            )
            .optional()
            .ok()
            .flatten();
        return MigrationStoreProbe::Committed {
            fingerprint,
            pending_user_defaults_remap_json,
        };
    }
    let has_schema_version_meta = conn
        .query_row::<bool, _, _>(
            "SELECT EXISTS(SELECT 1 FROM store_meta WHERE key = 'schema_version');",
            [],
            |r| r.get(0),
        )
        .unwrap_or(false);
    let has_radios_table = conn
        .query_row::<bool, _, _>(
            "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'radios');",
            [],
            |r| r.get(0),
        )
        .unwrap_or(false);
    if has_schema_version_meta || (user_version > 0 && has_radios_table) {
        return MigrationStoreProbe::FreshRuntimeStore;
    }
    MigrationStoreProbe::UncommittedOrInvalid
}

pub fn clear_migration_pending_user_defaults_remap(db_dir: &Path) -> Result<(), StorageError> {
    let db_path = StoragePaths::with_single_dir(db_dir).db_path();
    if !db_path.exists() {
        return Ok(());
    }
    let flags = OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_NO_MUTEX;
    let conn = Connection::open_with_flags(&db_path, flags)?;
    conn.busy_timeout(Duration::from_millis(5_000))?;
    conn.execute(
        "DELETE FROM store_meta WHERE key = ?1;",
        [STORE_META_MIGRATION_USER_DEFAULTS_REMAP_KEY],
    )?;
    Ok(())
}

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

pub struct LocalMigrationWriter {
    _lock: MigrationLockGuard,
    paths: StoragePaths,
    pub(crate) conn: Option<Connection>,
    pub(crate) now_secs: f64,
    pub(crate) explicit_avatar_keys: HashSet<Vec<u8>>,
    pub(crate) legacy_avatar_winners: HashMap<Vec<u8>, AvatarRank>,
    pending_user_defaults_remap: Option<String>,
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
        let mut lock = acquire_migration_guard(paths)?;
        sweep_orphan_staging_files(paths)?;
        lock.attach_staging_locks(acquire_staging_shared_locks(paths)?);
        remove_staging_files(paths)?;

        let flags = OpenFlags::SQLITE_OPEN_READ_WRITE
            | OpenFlags::SQLITE_OPEN_CREATE
            | OpenFlags::SQLITE_OPEN_NO_MUTEX;
        let conn = Connection::open_with_flags(paths.local_migration_staging_path(), flags)?;
        conn.execute_batch(
            "PRAGMA journal_mode = OFF;\nPRAGMA synchronous = OFF;\nPRAGMA foreign_keys = OFF;\nPRAGMA recursive_triggers = ON;",
        )?;
        create_migration_base_tables(&conn)?;
        conn.execute_batch(
            "CREATE TABLE _mig_radio_map (
                 legacy_radio_id BLOB PRIMARY KEY NOT NULL,
                 canonical_radio_id BLOB NOT NULL,
                 rank_pairing INTEGER NOT NULL,
                 rank_active INTEGER NOT NULL,
                 rank_last_connected_ms INTEGER NOT NULL
             );
             CREATE TABLE _mig_contact_id_map (
                 legacy_id BLOB PRIMARY KEY NOT NULL,
                 canonical_id BLOB NOT NULL
             );
             CREATE TABLE _mig_channel_id_map (
                 legacy_id BLOB PRIMARY KEY NOT NULL,
                 canonical_id BLOB NOT NULL
             );
             CREATE TABLE _mig_legacy_channel_slots (
                 legacy_radio_id BLOB NOT NULL,
                 slot_index INTEGER NOT NULL,
                 channel_id BLOB NOT NULL,
                 PRIMARY KEY (legacy_radio_id, slot_index)
             );
             CREATE TABLE _mig_active_channel_slots (
                 radio_id BLOB NOT NULL,
                 slot_index INTEGER NOT NULL,
                 channel_id BLOB NOT NULL,
                 rank_pairing INTEGER NOT NULL,
                 rank_active INTEGER NOT NULL,
                 rank_last_connected_ms INTEGER NOT NULL,
                 PRIMARY KEY (radio_id, slot_index)
             );
             CREATE TABLE _mig_room_membership_id_map (
                 legacy_id BLOB PRIMARY KEY NOT NULL,
                 canonical_id BLOB NOT NULL
             );
             CREATE TABLE _mig_message_id_map (
                 legacy_id BLOB PRIMARY KEY NOT NULL,
                 canonical_id BLOB NOT NULL
             );
             CREATE TABLE _mig_room_message_id_map (
                 legacy_id BLOB PRIMARY KEY NOT NULL,
                 canonical_id BLOB NOT NULL
             );
             CREATE TABLE _mig_reaction_id_map (
                 legacy_id BLOB PRIMARY KEY NOT NULL,
                 canonical_id BLOB NOT NULL
             );
             CREATE TABLE _mig_trace_path_id_map (
                 legacy_id BLOB PRIMARY KEY NOT NULL,
                 canonical_id BLOB NOT NULL
             );
             CREATE TABLE _mig_message_slots (
                 message_id BLOB PRIMARY KEY NOT NULL,
                 legacy_radio_id BLOB NOT NULL,
                 channel_id BLOB,
                 channel_index INTEGER
             );
             CREATE TABLE _mig_message_read (
                 message_id BLOB PRIMARY KEY NOT NULL,
                 is_read INTEGER NOT NULL
             );
             CREATE TABLE _mig_message_repeats (
                 seq INTEGER PRIMARY KEY AUTOINCREMENT,
                 raw_id BLOB NOT NULL,
                 message_id BLOB NOT NULL,
                 received_at_ms INTEGER NOT NULL,
                 path_nodes BLOB NOT NULL,
                 path_length INTEGER NOT NULL,
                 snr REAL,
                 rssi INTEGER,
                 has_rx_log_entry INTEGER NOT NULL
             );
             CREATE TABLE _mig_reactions (
                 seq INTEGER PRIMARY KEY AUTOINCREMENT,
                 raw_id BLOB NOT NULL,
                 message_id BLOB NOT NULL,
                 radio_id BLOB NOT NULL,
                 legacy_radio_id BLOB NOT NULL,
                 contact_id BLOB,
                 channel_id BLOB,
                 channel_index INTEGER,
                 emoji TEXT NOT NULL,
                 sender_name TEXT NOT NULL,
                 message_hash TEXT NOT NULL,
                 raw_text TEXT NOT NULL,
                 received_at_ms INTEGER NOT NULL,
                 status_raw_value INTEGER NOT NULL,
                 failure_seen INTEGER NOT NULL
             );
             CREATE TABLE _mig_reaction_carriers (
                 id BLOB PRIMARY KEY NOT NULL,
                 radio_id BLOB NOT NULL,
                 legacy_radio_id BLOB NOT NULL,
                 contact_id BLOB,
                 channel_id BLOB,
                 channel_index INTEGER,
                 target_message_id BLOB NOT NULL,
                 text TEXT NOT NULL,
                 created_at_ms INTEGER NOT NULL,
                 direction_raw_value INTEGER NOT NULL,
                 status TEXT NOT NULL,
                 failure_seen INTEGER NOT NULL,
                 reaction_sender_name TEXT,
                 sender_node_name TEXT
             );
             CREATE TABLE _mig_room_messages (
                 seq INTEGER PRIMARY KEY AUTOINCREMENT,
                 raw_id BLOB NOT NULL,
                 session_id BLOB NOT NULL,
                 author_kind TEXT NOT NULL,
                 author_key_prefix BLOB,
                 author_name TEXT,
                 text TEXT NOT NULL,
                 timestamp INTEGER NOT NULL,
                 created_at_ms INTEGER NOT NULL,
                 deduplication_key TEXT NOT NULL,
                 status TEXT NOT NULL,
                 ack_code INTEGER,
                 round_trip_time INTEGER,
                 retry_attempt INTEGER NOT NULL,
                 max_retry_attempts INTEGER NOT NULL,
                 failure_seen INTEGER NOT NULL,
                 has_inline_media INTEGER NOT NULL,
                 searchable_text_override TEXT
             );
             CREATE TABLE _mig_pending_sends (
                 id BLOB PRIMARY KEY NOT NULL,
                 radio_id BLOB NOT NULL,
                 legacy_radio_id BLOB NOT NULL,
                 target_id BLOB NOT NULL,
                 kind_raw_value INTEGER NOT NULL,
                 contact_id BLOB,
                 channel_id BLOB,
                 channel_index INTEGER,
                 is_resend INTEGER NOT NULL,
                 is_single_attempt INTEGER NOT NULL,
                 message_text TEXT NOT NULL,
                 message_timestamp INTEGER NOT NULL,
                 local_node_name TEXT,
                 sequence INTEGER NOT NULL,
                 enqueued_at_ms INTEGER NOT NULL,
                 attempt_count INTEGER NOT NULL,
                 next_wire_attempt INTEGER NOT NULL,
                 ack_codes BLOB,
                 ack_sent_at_ms INTEGER,
                 ack_deadline_ms INTEGER
             );
             CREATE TABLE _mig_pending_radio_erases (
                 radio_id BLOB PRIMARY KEY NOT NULL,
                 bluetooth_peripheral_id BLOB,
                 bluetooth_mac BLOB,
                 radio_name TEXT NOT NULL,
                 is_factory_reset INTEGER
             );
             CREATE TABLE _mig_text_rules_selections (
                 kind TEXT PRIMARY KEY NOT NULL,
                 mode TEXT NOT NULL,
                 fixed_keys_json TEXT NOT NULL
             );",
        )?;
        conn.pragma_update(None, "user_version", SCHEMA_VERSION)?;

        Ok(Self {
            _lock: lock,
            paths: paths.clone(),
            conn: Some(conn),
            now_secs,
            explicit_avatar_keys: HashSet::new(),
            legacy_avatar_winners: HashMap::new(),
            pending_user_defaults_remap: None,
            finalized: false,
        })
    }

    pub fn set_pending_user_defaults_remap(&mut self, remap_json: String) {
        self.pending_user_defaults_remap = Some(remap_json);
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
            rekey_channels_for_radio_map_tx(&tx)?;
            check_cancel(cancel)?;
            resolve_legacy_channel_slots_tx(&tx, cancel)?;
            check_cancel(cancel)?;
            prune_pre_canonicalize_messages_tx(&tx)?;
            check_cancel(cancel)?;
            recompute_canonical_message_dedup_keys_tx(&tx, cancel)?;
            check_cancel(cancel)?;
            resolve_migrated_message_repeats_tx(&tx, cancel)?;
            check_cancel(cancel)?;
            let mut affected_reaction_messages = resolve_migrated_reactions_tx(&tx, cancel)?;
            check_cancel(cancel)?;
            affected_reaction_messages.extend(lift_legacy_reaction_carriers_tx(&tx, cancel)?);
            check_cancel(cancel)?;
            resolve_migrated_room_messages_tx(&tx, cancel)?;
            check_cancel(cancel)?;
            remap_trace_and_snapshot_references_tx(&tx)?;
            check_cancel(cancel)?;
            resolve_migrated_pending_sends_tx(&tx, cancel)?;
            check_cancel(cancel)?;
            prune_dangling_radio_rows_tx(&tx)?;
            check_cancel(cancel)?;
            resolve_migrated_pending_radio_erases_tx(&tx, cancel)?;
            check_cancel(cancel)?;
            coerce_orphaned_pending_reactions_tx(&tx, &mut affected_reaction_messages, cancel)?;
            check_cancel(cancel)?;
            apply_migrated_text_rules_selections_tx(&tx)?;
            check_cancel(cancel)?;
            assign_admitted_seq_and_watermarks_tx(&tx, cancel)?;
            check_cancel(cancel)?;
            tx.execute(
                "INSERT OR REPLACE INTO store_meta (key, value) VALUES (?1, ?2);",
                params![STORE_META_MIGRATION_FINGERPRINT_KEY, fingerprint],
            )?;
            if let Some(remap_json) = self.pending_user_defaults_remap.as_deref() {
                tx.execute(
                    "INSERT OR REPLACE INTO store_meta (key, value) VALUES (?1, ?2);",
                    params![STORE_META_MIGRATION_USER_DEFAULTS_REMAP_KEY, remap_json],
                )?;
            }
            tx.commit()?;
        }

        conn.execute_batch(
            "DROP TABLE IF EXISTS _mig_radio_map;
             DROP TABLE IF EXISTS _mig_contact_id_map;
             DROP TABLE IF EXISTS _mig_channel_id_map;
             DROP TABLE IF EXISTS _mig_legacy_channel_slots;
             DROP TABLE IF EXISTS _mig_active_channel_slots;
             DROP TABLE IF EXISTS _mig_room_membership_id_map;
             DROP TABLE IF EXISTS _mig_message_id_map;
             DROP TABLE IF EXISTS _mig_room_message_id_map;
             DROP TABLE IF EXISTS _mig_reaction_id_map;
             DROP TABLE IF EXISTS _mig_trace_path_id_map;
             DROP TABLE IF EXISTS _mig_message_slots;
             DROP TABLE IF EXISTS _mig_message_read;
             DROP TABLE IF EXISTS _mig_message_repeats;
             DROP TABLE IF EXISTS _mig_reactions;
             DROP TABLE IF EXISTS _mig_reaction_carriers;
             DROP TABLE IF EXISTS _mig_room_messages;
             DROP TABLE IF EXISTS _mig_pending_sends;
             DROP TABLE IF EXISTS _mig_pending_radio_erases;
             DROP TABLE IF EXISTS _mig_text_rules_selections;",
        )?;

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

fn rekey_channels_for_radio_map_tx(tx: &Transaction<'_>) -> Result<(), StorageError> {
    let stale: Vec<(UuidBytes, UuidBytes, Vec<u8>)> = {
        let mut stmt = tx.prepare(
            "SELECT c.id, rm.canonical_radio_id, c.canonical_secret
             FROM channels c
             INNER JOIN _mig_radio_map rm ON rm.legacy_radio_id = c.radio_id
             WHERE rm.legacy_radio_id != rm.canonical_radio_id;",
        )?;
        stmt.query_map([], |r| Ok((blob_uuid(r, 0)?, blob_uuid(r, 1)?, r.get(2)?)))?
            .collect::<Result<Vec<_>, _>>()?
    };
    for (old_id, canon_rid, canon_secret) in stale {
        let canon_id = crate::codec::uuid_v5::derive_channel_id(&canon_rid, &canon_secret);
        let target_exists: bool = tx.query_row(
            "SELECT EXISTS(SELECT 1 FROM channels WHERE id = ?1 AND id != ?2);",
            params![&canon_id[..], &old_id[..]],
            |r| r.get(0),
        )?;
        if target_exists {
            tx.execute("DELETE FROM channels WHERE id = ?1;", [&old_id[..]])?;
        } else {
            tx.execute(
                "UPDATE channels SET id = ?2, radio_id = ?3 WHERE id = ?1;",
                params![&old_id[..], &canon_id[..], &canon_rid[..]],
            )?;
        }
        tx.execute(
            "UPDATE _mig_channel_id_map SET canonical_id = ?2 WHERE canonical_id = ?1;",
            params![&old_id[..], &canon_id[..]],
        )?;
        tx.execute(
            "UPDATE _mig_legacy_channel_slots SET channel_id = ?2 WHERE channel_id = ?1;",
            params![&old_id[..], &canon_id[..]],
        )?;
        tx.execute(
            "UPDATE _mig_active_channel_slots SET channel_id = ?2 WHERE channel_id = ?1;",
            params![&old_id[..], &canon_id[..]],
        )?;
    }
    Ok(())
}

fn resolve_channel_binding_tx(
    tx: &Transaction<'_>,
    legacy_radio_id: UuidBytes,
    channel_id: Option<UuidBytes>,
    channel_index: Option<u8>,
) -> Result<Option<UuidBytes>, StorageError> {
    if let Some(cid) = channel_id {
        let mapped: Option<UuidBytes> = tx
            .query_row(
                "SELECT canonical_id FROM _mig_channel_id_map WHERE legacy_id = ?1 LIMIT 1;",
                [&cid[..]],
                |r| blob_uuid(r, 0),
            )
            .optional()?;
        return Ok(mapped);
    }
    if let Some(slot_idx) = channel_index {
        let mapped: Option<UuidBytes> = tx
            .query_row(
                "SELECT channel_id FROM _mig_legacy_channel_slots
                 WHERE legacy_radio_id = ?1 AND slot_index = ?2
                 LIMIT 1;",
                params![&legacy_radio_id[..], slot_idx],
                |r| blob_uuid(r, 0),
            )
            .optional()?;
        return Ok(mapped);
    }
    Ok(None)
}

fn resolve_legacy_channel_slots_tx(
    tx: &Transaction<'_>,
    cancel: &AtomicBool,
) -> Result<(), StorageError> {
    check_cancel(cancel)?;
    tx.execute_batch(
        "INSERT OR REPLACE INTO radio_channel_slots (radio_id, slot_index, channel_id)
         SELECT COALESCE(rm.canonical_radio_id, s.radio_id), s.slot_index, COALESCE(cm.canonical_id, s.channel_id)
         FROM _mig_active_channel_slots s
         LEFT JOIN _mig_radio_map rm ON rm.legacy_radio_id = s.radio_id
         LEFT JOIN _mig_channel_id_map cm ON cm.legacy_id = s.channel_id
         INNER JOIN radios r ON r.radio_id = COALESCE(rm.canonical_radio_id, s.radio_id)
         INNER JOIN channels c ON c.id = COALESCE(cm.canonical_id, s.channel_id)
         WHERE s.slot_index < r.max_channels;
         UPDATE messages
         SET radio_id = COALESCE(
                 (SELECT rm.canonical_radio_id FROM _mig_radio_map rm WHERE rm.legacy_radio_id = messages.radio_id),
                 radio_id
             ),
             contact_id = CASE
                 WHEN contact_id IS NOT NULL THEN COALESCE(
                     (SELECT cm.canonical_id FROM _mig_contact_id_map cm WHERE cm.legacy_id = messages.contact_id),
                     contact_id
                 )
                 ELSE NULL
             END;
         DELETE FROM messages
         WHERE id IN (
             SELECT ms.message_id
             FROM _mig_message_slots ms
             LEFT JOIN _mig_channel_id_map cm
               ON ms.channel_id IS NOT NULL AND cm.legacy_id = ms.channel_id
             LEFT JOIN _mig_legacy_channel_slots lcs
               ON ms.channel_id IS NULL
              AND lcs.legacy_radio_id = ms.legacy_radio_id
              AND lcs.slot_index = ms.channel_index
             WHERE COALESCE(cm.canonical_id, lcs.channel_id) IS NULL
                OR COALESCE(cm.canonical_id, lcs.channel_id) = X'00000000000000000000000000000000'
         );
         UPDATE messages
         SET channel_id = (
             SELECT CASE
                 WHEN ms.channel_id IS NOT NULL THEN (
                     SELECT cm.canonical_id
                     FROM _mig_channel_id_map cm
                     WHERE cm.legacy_id = ms.channel_id
                 )
                 ELSE (
                     SELECT lcs.channel_id
                     FROM _mig_legacy_channel_slots lcs
                     WHERE lcs.legacy_radio_id = ms.legacy_radio_id
                       AND lcs.slot_index = ms.channel_index
                 )
             END
             FROM _mig_message_slots ms
             WHERE ms.message_id = messages.id
         )
         WHERE id IN (SELECT message_id FROM _mig_message_slots);",
    )?;
    Ok(())
}

fn prune_pre_canonicalize_messages_tx(tx: &Transaction<'_>) -> Result<(), StorageError> {
    tx.execute_batch(
        "DELETE FROM messages
         WHERE NOT EXISTS (SELECT 1 FROM radios d WHERE d.radio_id = messages.radio_id);
         DELETE FROM messages
         WHERE channel_id IS NOT NULL
           AND NOT EXISTS (SELECT 1 FROM channels c WHERE c.id = messages.channel_id);
         DELETE FROM messages
         WHERE direction_raw_value = 1 AND channel_id IS NULL
           AND (contact_id IS NULL OR NOT EXISTS (SELECT 1 FROM contacts c WHERE c.id = messages.contact_id));
         UPDATE messages
         SET contact_id = NULL
         WHERE direction_raw_value = 0 AND contact_id IS NOT NULL
           AND NOT EXISTS (SELECT 1 FROM contacts c WHERE c.id = messages.contact_id);",
    )?;
    Ok(())
}

fn recompute_canonical_message_dedup_keys_tx(
    tx: &Transaction<'_>,
    cancel: &AtomicBool,
) -> Result<(), StorageError> {
    struct MsgDedupBatchRow {
        rowid: i64,
        id: UuidBytes,
        rid: UuidBytes,
        cid: Option<UuidBytes>,
        ch_id: Option<UuidBytes>,
        dir: i64,
        payload_kind: MessagePayloadKind,
        media_blob: Option<Vec<u8>>,
        sender_key_prefix: Option<Vec<u8>>,
        sender_node_name: Option<String>,
        text_type: u8,
        raw_ts: u32,
        created_at_ms: i64,
        sts: Option<u32>,
        text: String,
        ch_secret: Option<Vec<u8>>,
        contact_pk: Option<Vec<u8>>,
        mention_seen: bool,
        contains_self_mention: bool,
        failure_seen: bool,
        heard_repeats: i64,
        send_count: i64,
        retry_attempt: i64,
        max_retry_attempts: i64,
        round_trip_time: Option<u32>,
        snr: Option<f64>,
        rssi: Option<i64>,
        path_nodes: Option<Vec<u8>>,
        link_preview_url: Option<String>,
        link_preview_title: Option<String>,
        media_sha256: Option<Vec<u8>>,
        reply_to_id: Option<UuidBytes>,
        reaction_summary: Option<String>,
        ack_code: Option<u32>,
        timestamp_corrected: bool,
        is_read: bool,
    }

    let mut sel_batch = tx.prepare(
        "SELECT m.rowid, m.id, m.radio_id, m.contact_id, m.channel_id, m.direction_raw_value,
                m.payload_kind,
                (SELECT mb.data FROM media_blobs mb WHERE mb.sha256 = m.media_sha256),
                m.sender_key_prefix, m.sender_node_name, m.text_type_raw_value,
                m.timestamp, m.created_at_ms, m.sender_timestamp, m.text,
                ch.canonical_secret, ct.public_key,
                m.mention_seen, m.contains_self_mention, m.failure_seen,
                m.heard_repeats, m.send_count, m.retry_attempt, m.max_retry_attempts,
                m.round_trip_time, m.snr, m.rssi, m.path_nodes,
                m.link_preview_url, m.link_preview_title, m.media_sha256,
                m.reply_to_id, m.reaction_summary, m.ack_code, m.timestamp_corrected,
                COALESCE(r.is_read, 1)
         FROM messages m
         LEFT JOIN channels ch ON ch.id = m.channel_id
         LEFT JOIN contacts ct ON ct.id = m.contact_id
         LEFT JOIN _mig_message_read r ON r.message_id = m.id
         WHERE m.rowid > ?1
           AND m.deduplication_key LIKE '__mig:%'
         ORDER BY m.rowid ASC
         LIMIT ?2;",
    )?;
    let mut find_by_dk = tx.prepare(
        "SELECT id FROM messages WHERE radio_id = ?1 AND deduplication_key = ?2 LIMIT 1;",
    )?;
    let mut find_other_by_id = tx.prepare(
        "SELECT rowid FROM messages
         WHERE id = ?1 AND rowid != ?2 AND deduplication_key LIKE '__mig:%'
         LIMIT 1;",
    )?;
    let mut relocate_id = tx.prepare("UPDATE messages SET id = ?2 WHERE rowid = ?1;")?;
    let mut relocate_read = tx.prepare(
        "UPDATE OR REPLACE _mig_message_read SET message_id = ?2 WHERE message_id = ?1;",
    )?;
    let mut merge_dup = tx.prepare(
        "UPDATE messages
         SET mention_seen = MAX(mention_seen, ?2),
             contains_self_mention = MAX(contains_self_mention, ?3),
             failure_seen = MAX(failure_seen, ?4),
             heard_repeats = MAX(heard_repeats, ?5),
             send_count = MAX(send_count, ?6),
             retry_attempt = MAX(retry_attempt, ?7),
             max_retry_attempts = MAX(max_retry_attempts, ?8),
             round_trip_time = COALESCE(round_trip_time, ?9),
             snr = COALESCE(snr, ?10),
             rssi = COALESCE(rssi, ?11),
             path_nodes = COALESCE(path_nodes, ?12),
             link_preview_url = COALESCE(link_preview_url, ?13),
             link_preview_title = COALESCE(link_preview_title, ?14),
             media_sha256 = COALESCE(media_sha256, ?15),
             reply_to_id = COALESCE(reply_to_id, ?16),
             reaction_summary = COALESCE(reaction_summary, ?17),
             ack_code = COALESCE(ack_code, ?18),
             timestamp_corrected = MAX(timestamp_corrected, ?19)
         WHERE id = ?1;",
    )?;
    let mut del_msg_rowid = tx.prepare("DELETE FROM messages WHERE rowid = ?1;")?;
    let mut upd_msg_canon =
        tx.prepare("UPDATE messages SET id = ?2, deduplication_key = ?3 WHERE rowid = ?1;")?;
    let mut upsert_read_max = tx.prepare(
        "INSERT INTO _mig_message_read (message_id, is_read) VALUES (?1, ?2)
         ON CONFLICT(message_id) DO UPDATE SET is_read = MAX(_mig_message_read.is_read, excluded.is_read);",
    )?;
    let mut del_read = tx.prepare("DELETE FROM _mig_message_read WHERE message_id = ?1;")?;
    let mut map_msg = tx.prepare(
        "INSERT OR REPLACE INTO _mig_message_id_map (legacy_id, canonical_id) VALUES (?1, ?2);",
    )?;

    let mut last_rowid: i64 = 0;
    loop {
        check_cancel(cancel)?;
        let mut batch = Vec::new();
        {
            let mut rows = sel_batch.query(params![last_rowid, MIG_STREAM_BATCH_SIZE])?;
            while let Some(r) = rows.next()? {
                let payload_kind_raw: String = r.get(6)?;
                batch.push(MsgDedupBatchRow {
                    rowid: r.get(0)?,
                    id: blob_uuid(r, 1)?,
                    rid: blob_uuid(r, 2)?,
                    cid: opt_blob_uuid(r, 3)?,
                    ch_id: opt_blob_uuid(r, 4)?,
                    dir: r.get(5)?,
                    payload_kind: MessagePayloadKind::from_sql_str(&payload_kind_raw)?,
                    media_blob: r.get(7)?,
                    sender_key_prefix: r.get(8)?,
                    sender_node_name: r.get(9)?,
                    text_type: u8::try_from(r.get::<_, i64>(10)?).unwrap_or(0),
                    raw_ts: r.get(11)?,
                    created_at_ms: r.get(12)?,
                    sts: r.get(13)?,
                    text: r.get(14)?,
                    ch_secret: r.get(15)?,
                    contact_pk: r.get(16)?,
                    mention_seen: r.get(17)?,
                    contains_self_mention: r.get(18)?,
                    failure_seen: r.get(19)?,
                    heard_repeats: r.get(20)?,
                    send_count: r.get(21)?,
                    retry_attempt: r.get(22)?,
                    max_retry_attempts: r.get(23)?,
                    round_trip_time: r.get(24)?,
                    snr: r.get(25)?,
                    rssi: r.get(26)?,
                    path_nodes: r.get(27)?,
                    link_preview_url: r.get(28)?,
                    link_preview_title: r.get(29)?,
                    media_sha256: r.get(30)?,
                    reply_to_id: opt_blob_uuid(r, 31)?,
                    reaction_summary: r.get(32)?,
                    ack_code: r.get(33)?,
                    timestamp_corrected: r.get(34)?,
                    is_read: r.get(35)?,
                });
            }
        }
        if batch.is_empty() {
            break;
        }

        for row in batch {
            check_cancel(cancel)?;
            last_rowid = row.rowid;

            let effective_ts = if row.raw_ts == 0 {
                ms_to_unix_secs_floor(row.created_at_ms)
            } else {
                row.raw_ts
            };
            let wire_sender_ts = row.sts.unwrap_or(effective_ts);

            let compute_datagram_dk = |secret_16: &[u8; 16]| -> Option<String> {
                match row.payload_kind {
                    MessagePayloadKind::Text => None,
                    MessagePayloadKind::McoImage => row
                        .media_blob
                        .as_deref()
                        .map(|raw| {
                            channel_datagram_dedup_key(secret_16, MCO_IMAGE_APP_DATA_TYPE, raw)
                        })
                        .or_else(|| {
                            classify_channel_datagram_for_transport(
                                MessageTransport::ChannelDataMcoImage,
                                &row.text,
                                effective_ts,
                                row.sts,
                                row.sender_node_name.as_deref(),
                            )
                            .map(|(dt, raw)| channel_datagram_dedup_key(secret_16, dt, &raw))
                        }),
                    MessagePayloadKind::MeshSeq => row
                        .media_blob
                        .as_deref()
                        .map(|raw| {
                            channel_datagram_dedup_key(secret_16, MESH_SEQ_APP_DATA_TYPE, raw)
                        })
                        .or_else(|| {
                            classify_channel_datagram_for_transport(
                                MessageTransport::ChannelDataMeshSeq,
                                &row.text,
                                effective_ts,
                                row.sts,
                                row.sender_node_name.as_deref(),
                            )
                            .map(|(dt, raw)| channel_datagram_dedup_key(secret_16, dt, &raw))
                        }),
                }
            };

            let final_dk = if row.dir == MESSAGE_DIRECTION_OUTGOING {
                let dg_dk = if row.payload_kind != MessagePayloadKind::Text && row.ch_id.is_some() {
                    row.ch_secret
                        .as_deref()
                        .and_then(|b| <[u8; 16]>::try_from(b).ok())
                        .and_then(|sec| compute_datagram_dk(&sec))
                } else {
                    None
                };
                if let Some(dk) = dg_dk
                    && find_by_dk
                        .query_row(params![&row.rid[..], dk.as_str()], |r| blob_uuid(r, 0))
                        .optional()?
                        .is_none()
                {
                    dk
                } else {
                    let conv_id = row.cid.or(row.ch_id).unwrap_or(row.rid);
                    let mut cand = outgoing_message_dedup_key(&conv_id, row.created_at_ms, &row.id);
                    while find_by_dk
                        .query_row(params![&row.rid[..], cand.as_str()], |r| blob_uuid(r, 0))
                        .optional()?
                        .is_some()
                    {
                        let fresh = new_uuid_v4()?;
                        cand = outgoing_message_dedup_key(&conv_id, row.created_at_ms, &fresh);
                    }
                    cand
                }
            } else {
                let canonical_dk = if row.ch_id.is_some() {
                    row.ch_secret
                        .as_deref()
                        .and_then(|b| <[u8; 16]>::try_from(b).ok())
                        .and_then(|secret_16| match row.payload_kind {
                            MessagePayloadKind::Text => Some(channel_text_dedup_key(
                                &secret_16,
                                wire_sender_ts,
                                row.sender_node_name.as_deref(),
                                &row.text,
                            )),
                            MessagePayloadKind::McoImage | MessagePayloadKind::MeshSeq => {
                                compute_datagram_dk(&secret_16)
                            }
                        })
                } else {
                    let prefix6 = row
                        .sender_key_prefix
                        .as_deref()
                        .and_then(|p| <[u8; 6]>::try_from(p).ok())
                        .or_else(|| {
                            row.contact_pk
                                .as_deref()
                                .and_then(|pk| pk.get(..6))
                                .and_then(|s| <[u8; 6]>::try_from(s).ok())
                        });
                    prefix6.map(|p| {
                        direct_message_dedup_key(&p, wire_sender_ts, row.text_type, &row.text)
                    })
                };
                let base_dk = canonical_dk.unwrap_or_else(|| {
                    fallback_incoming_message_dedup_key(
                        row.rid,
                        row.cid,
                        row.ch_id,
                        wire_sender_ts,
                        row.text_type,
                        row.sender_key_prefix.as_deref(),
                        row.sender_node_name.as_deref(),
                        &row.text,
                        row.media_blob.as_deref(),
                    )
                });
                if let Some(existing_id) = find_by_dk
                    .query_row(params![&row.rid[..], base_dk.as_str()], |r| blob_uuid(r, 0))
                    .optional()?
                {
                    merge_dup.execute(params![
                        &existing_id[..],
                        row.mention_seen,
                        row.contains_self_mention,
                        row.failure_seen,
                        row.heard_repeats,
                        row.send_count,
                        row.retry_attempt,
                        row.max_retry_attempts,
                        row.round_trip_time,
                        row.snr,
                        row.rssi,
                        row.path_nodes.as_deref(),
                        row.link_preview_url.as_deref(),
                        row.link_preview_title.as_deref(),
                        row.media_sha256.as_deref(),
                        row.reply_to_id.as_ref().map(|b| &b[..]),
                        row.reaction_summary.as_deref(),
                        row.ack_code,
                        row.timestamp_corrected,
                    ])?;
                    upsert_read_max.execute(params![&existing_id[..], row.is_read])?;
                    del_msg_rowid.execute([row.rowid])?;
                    if row.id != existing_id {
                        del_read.execute([&row.id[..]])?;
                    }
                    map_msg.execute(params![&row.id[..], &existing_id[..]])?;
                    continue;
                }
                base_dk
            };

            let canonical_id = derive_message_id(&row.rid, &final_dk);
            let relocated_other = if let Some(other_rowid) = find_other_by_id
                .query_row(params![&canonical_id[..], row.rowid], |r| {
                    r.get::<_, i64>(0)
                })
                .optional()?
            {
                let temp_id = new_uuid_v4()?;
                relocate_id.execute(params![other_rowid, &temp_id[..]])?;
                relocate_read.execute(params![&canonical_id[..], &temp_id[..]])?;
                true
            } else {
                false
            };

            upd_msg_canon.execute(params![row.rowid, &canonical_id[..], final_dk.as_str()])?;
            if row.id != canonical_id {
                del_read.execute([&row.id[..]])?;
                upsert_read_max.execute(params![&canonical_id[..], row.is_read])?;
            }
            map_msg.execute(params![&row.id[..], &canonical_id[..]])?;
            map_msg.execute(params![&canonical_id[..], &canonical_id[..]])?;

            if relocated_other {
                // Re-fetch subsequent rows so the relocated row is read with its new temporary id.
                break;
            }
        }
    }

    drop(sel_batch);
    drop(find_by_dk);
    drop(find_other_by_id);
    drop(relocate_id);
    drop(relocate_read);
    drop(merge_dup);
    drop(del_msg_rowid);
    drop(upd_msg_canon);
    drop(upsert_read_max);
    drop(del_read);
    drop(map_msg);

    tx.execute(
        "UPDATE messages
         SET reply_to_id = COALESCE(
             (SELECT m.canonical_id FROM _mig_message_id_map m WHERE m.legacy_id = messages.reply_to_id),
             reply_to_id
         )
         WHERE reply_to_id IS NOT NULL;",
        [],
    )?;
    Ok(())
}

fn resolve_migrated_message_repeats_tx(
    tx: &Transaction<'_>,
    cancel: &AtomicBool,
) -> Result<(), StorageError> {
    struct StagedRepeat {
        seq: i64,
        message_id: UuidBytes,
        received_at_ms: i64,
        path_nodes: Vec<u8>,
        path_length: u8,
        snr: Option<f64>,
        rssi: Option<i64>,
        has_rx_log_entry: bool,
    }
    let mut sel_batch = tx.prepare(
        "SELECT seq, message_id, received_at_ms, path_nodes, path_length, snr, rssi, has_rx_log_entry
         FROM _mig_message_repeats
         WHERE seq > ?1
         ORDER BY seq ASC
         LIMIT ?2;",
    )?;
    let mut map_msg =
        tx.prepare("SELECT canonical_id FROM _mig_message_id_map WHERE legacy_id = ?1 LIMIT 1;")?;
    let mut msg_dir =
        tx.prepare("SELECT direction_raw_value FROM messages WHERE id = ?1 LIMIT 1;")?;
    let mut dup_incoming_path = tx.prepare(
        "SELECT EXISTS(
             SELECT 1 FROM message_repeats
             WHERE message_id = ?1 AND path_nodes = ?2 AND rx_log_entry_id IS NULL
         );",
    )?;
    let mut id_exists =
        tx.prepare("SELECT EXISTS(SELECT 1 FROM message_repeats WHERE id = ?1);")?;
    let mut ins = tx.prepare(
        "INSERT OR IGNORE INTO message_repeats (
             id, message_id, received_at_ms, path_nodes, path_length, snr, rssi, rx_log_entry_id
         ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, NULL);",
    )?;

    let mut last_seq = 0i64;
    loop {
        check_cancel(cancel)?;
        let mut batch = Vec::new();
        {
            let mut rows = sel_batch.query(params![last_seq, MIG_STREAM_BATCH_SIZE])?;
            while let Some(r) = rows.next()? {
                batch.push(StagedRepeat {
                    seq: r.get(0)?,
                    message_id: blob_uuid(r, 1)?,
                    received_at_ms: r.get(2)?,
                    path_nodes: r.get(3)?,
                    path_length: r.get(4)?,
                    snr: r.get(5)?,
                    rssi: r.get(6)?,
                    has_rx_log_entry: r.get::<_, i64>(7)? != 0,
                });
            }
        }
        if batch.is_empty() {
            break;
        }
        for rep in batch {
            check_cancel(cancel)?;
            last_seq = rep.seq;
            let canonical_msg_id = map_msg
                .query_row([&rep.message_id[..]], |r| blob_uuid(r, 0))
                .optional()?
                .unwrap_or(rep.message_id);
            let Some(direction) = msg_dir
                .query_row([&canonical_msg_id[..]], |r| r.get::<_, i64>(0))
                .optional()?
            else {
                continue;
            };
            if !rep.has_rx_log_entry
                && direction == MESSAGE_DIRECTION_INCOMING
                && dup_incoming_path
                    .query_row(params![&canonical_msg_id[..], &rep.path_nodes], |r| {
                        r.get::<_, bool>(0)
                    })?
            {
                continue;
            }
            let mut ordinal = 0i64;
            let mut canonical_id = derive_message_repeat_id(
                &canonical_msg_id,
                rep.path_length,
                &rep.path_nodes,
                rep.received_at_ms,
                None,
                ordinal,
            );
            while id_exists.query_row([&canonical_id[..]], |r| r.get::<_, bool>(0))? {
                ordinal += 1;
                canonical_id = derive_message_repeat_id(
                    &canonical_msg_id,
                    rep.path_length,
                    &rep.path_nodes,
                    rep.received_at_ms,
                    None,
                    ordinal,
                );
            }
            ins.execute(params![
                &canonical_id[..],
                &canonical_msg_id[..],
                rep.received_at_ms,
                &rep.path_nodes,
                rep.path_length,
                rep.snr,
                rep.rssi,
            ])?;
        }
    }
    Ok(())
}

fn resolve_migrated_reactions_tx(
    tx: &Transaction<'_>,
    cancel: &AtomicBool,
) -> Result<HashSet<UuidBytes>, StorageError> {
    struct StagedReaction {
        seq: i64,
        raw_id: UuidBytes,
        message_id: UuidBytes,
        radio_id: UuidBytes,
        legacy_radio_id: UuidBytes,
        contact_id: Option<UuidBytes>,
        channel_id: Option<UuidBytes>,
        channel_index: Option<u8>,
        emoji: String,
        sender_name: String,
        message_hash: String,
        raw_text: String,
        received_at_ms: i64,
        status_raw_value: i64,
        failure_seen: bool,
    }
    let mut sel_batch = tx.prepare(
        "SELECT seq, raw_id, message_id, radio_id, legacy_radio_id, contact_id, channel_id,
                channel_index, emoji, sender_name, message_hash, raw_text, received_at_ms,
                status_raw_value, failure_seen
         FROM _mig_reactions
         WHERE seq > ?1
         ORDER BY seq ASC
         LIMIT ?2;",
    )?;
    let mut map_msg =
        tx.prepare("SELECT canonical_id FROM _mig_message_id_map WHERE legacy_id = ?1 LIMIT 1;")?;
    let mut map_contact =
        tx.prepare("SELECT canonical_id FROM _mig_contact_id_map WHERE legacy_id = ?1 LIMIT 1;")?;
    let mut find_msg =
        tx.prepare("SELECT radio_id, channel_id FROM messages WHERE id = ?1 LIMIT 1;")?;
    let mut map_reaction = tx.prepare(
        "INSERT OR REPLACE INTO _mig_reaction_id_map (legacy_id, canonical_id) VALUES (?1, ?2);",
    )?;

    let mut affected = HashSet::new();
    let mut last_seq = 0i64;
    loop {
        check_cancel(cancel)?;
        let mut batch = Vec::new();
        {
            let mut rows = sel_batch.query(params![last_seq, MIG_STREAM_BATCH_SIZE])?;
            while let Some(r) = rows.next()? {
                batch.push(StagedReaction {
                    seq: r.get(0)?,
                    raw_id: blob_uuid(r, 1)?,
                    message_id: blob_uuid(r, 2)?,
                    radio_id: blob_uuid(r, 3)?,
                    legacy_radio_id: blob_uuid(r, 4)?,
                    contact_id: opt_blob_uuid(r, 5)?,
                    channel_id: opt_blob_uuid(r, 6)?,
                    channel_index: r.get::<_, Option<i64>>(7)?.map(|v| v as u8),
                    emoji: r.get(8)?,
                    sender_name: r.get(9)?,
                    message_hash: r.get(10)?,
                    raw_text: r.get(11)?,
                    received_at_ms: r.get(12)?,
                    status_raw_value: r.get(13)?,
                    failure_seen: r.get(14)?,
                });
            }
        }
        if batch.is_empty() {
            break;
        }
        for rx in batch {
            check_cancel(cancel)?;
            last_seq = rx.seq;
            let canonical_radio_id =
                resolve_preferred_radio_id_tx(tx, rx.radio_id, rx.legacy_radio_id)?;
            let canonical_message_id = map_msg
                .query_row([&rx.message_id[..]], |r| blob_uuid(r, 0))
                .optional()?
                .unwrap_or(rx.message_id);
            let Some((msg_radio_id, msg_channel_id)) = find_msg
                .query_row([&canonical_message_id[..]], |r| {
                    Ok((blob_uuid(r, 0)?, opt_blob_uuid(r, 1)?))
                })
                .optional()?
            else {
                continue;
            };
            if msg_radio_id != canonical_radio_id {
                continue;
            }
            let is_channel_rx = rx.channel_id.is_some() || rx.channel_index.is_some();
            if is_channel_rx {
                let Some(resolved_ch) = resolve_channel_binding_tx(
                    tx,
                    rx.legacy_radio_id,
                    rx.channel_id,
                    rx.channel_index,
                )?
                else {
                    continue;
                };
                if msg_channel_id != Some(resolved_ch) {
                    continue;
                }
            }
            let canonical_contact_id = if is_channel_rx {
                None
            } else {
                match rx.contact_id {
                    Some(cid) => Some(
                        map_contact
                            .query_row([&cid[..]], |r| blob_uuid(r, 0))
                            .optional()?
                            .unwrap_or(cid),
                    ),
                    None => None,
                }
            };
            let canonical_reaction_id =
                derive_reaction_id(&canonical_message_id, &rx.sender_name, &rx.emoji);
            let status = ReactionStatus::from_sql_i64(rx.status_raw_value)?;
            let (surviving_id, changed) = upsert_migrated_reaction_tx(
                tx,
                canonical_reaction_id,
                canonical_message_id,
                &rx.emoji,
                &rx.sender_name,
                &rx.message_hash,
                &rx.raw_text,
                rx.received_at_ms,
                canonical_contact_id,
                canonical_radio_id,
                status,
                rx.failure_seen,
            )?;
            map_reaction.execute(params![&rx.raw_id[..], &surviving_id[..]])?;
            map_reaction.execute(params![&surviving_id[..], &surviving_id[..]])?;
            if changed && status != ReactionStatus::Incoming {
                affected.insert(canonical_message_id);
            }
        }
    }
    Ok(affected)
}

fn lift_legacy_reaction_carriers_tx(
    tx: &Transaction<'_>,
    cancel: &AtomicBool,
) -> Result<HashSet<UuidBytes>, StorageError> {
    struct CarrierRow {
        id: UuidBytes,
        radio_id: UuidBytes,
        legacy_radio_id: UuidBytes,
        contact_id: Option<UuidBytes>,
        channel_id: Option<UuidBytes>,
        channel_index: Option<u8>,
        target_message_id: UuidBytes,
        text: String,
        created_at_ms: i64,
        direction: i64,
        status: String,
        failure_seen: bool,
        reaction_sender_name: Option<String>,
        sender_node_name: Option<String>,
    }
    let carriers: Vec<CarrierRow> = {
        let mut sel = tx.prepare(
            "SELECT rc.id, rc.radio_id, rc.legacy_radio_id, rc.contact_id, rc.channel_id,
                    rc.channel_index, rc.target_message_id, rc.text, rc.created_at_ms,
                    rc.direction_raw_value, rc.status, rc.failure_seen,
                    rc.reaction_sender_name, rc.sender_node_name
             FROM _mig_reaction_carriers rc
             ORDER BY rc.rowid ASC;",
        )?;
        let mut rows = sel.query([])?;
        let mut out = Vec::new();
        while let Some(r) = rows.next()? {
            check_cancel(cancel)?;
            out.push(CarrierRow {
                id: blob_uuid(r, 0)?,
                radio_id: blob_uuid(r, 1)?,
                legacy_radio_id: blob_uuid(r, 2)?,
                contact_id: opt_blob_uuid(r, 3)?,
                channel_id: opt_blob_uuid(r, 4)?,
                channel_index: r.get::<_, Option<i64>>(5)?.map(|v| v as u8),
                target_message_id: blob_uuid(r, 6)?,
                text: r.get(7)?,
                created_at_ms: r.get(8)?,
                direction: r.get(9)?,
                status: r.get(10)?,
                failure_seen: r.get(11)?,
                reaction_sender_name: r.get(12)?,
                sender_node_name: r.get(13)?,
            });
        }
        out
    };
    let mut find_radio_name =
        tx.prepare("SELECT node_name FROM radios WHERE radio_id = ?1 LIMIT 1;")?;
    let mut map_msg =
        tx.prepare("SELECT canonical_id FROM _mig_message_id_map WHERE legacy_id = ?1 LIMIT 1;")?;
    let mut map_contact =
        tx.prepare("SELECT canonical_id FROM _mig_contact_id_map WHERE legacy_id = ?1 LIMIT 1;")?;
    let mut find_msg =
        tx.prepare("SELECT channel_id FROM messages WHERE id = ?1 AND radio_id = ?2 LIMIT 1;")?;
    let mut map_reaction = tx.prepare(
        "INSERT OR REPLACE INTO _mig_reaction_id_map (legacy_id, canonical_id) VALUES (?1, ?2);",
    )?;
    let mut affected = HashSet::new();
    for c in carriers {
        check_cancel(cancel)?;
        let canonical_radio_id = resolve_preferred_radio_id_tx(tx, c.radio_id, c.legacy_radio_id)?;
        let Some(radio_node_name) = find_radio_name
            .query_row([&canonical_radio_id[..]], |r| r.get::<_, String>(0))
            .optional()?
        else {
            continue;
        };
        let canonical_target_msg_id = map_msg
            .query_row([&c.target_message_id[..]], |r| blob_uuid(r, 0))
            .optional()?
            .unwrap_or(c.target_message_id);
        let Some(msg_channel_id) = find_msg
            .query_row(
                params![&canonical_target_msg_id[..], &canonical_radio_id[..]],
                |r| opt_blob_uuid(r, 0),
            )
            .optional()?
        else {
            continue;
        };
        let is_channel = c.channel_id.is_some() || c.channel_index.is_some();
        if is_channel {
            let Some(resolved_ch) =
                resolve_channel_binding_tx(tx, c.legacy_radio_id, c.channel_id, c.channel_index)?
            else {
                continue;
            };
            if msg_channel_id != Some(resolved_ch) {
                continue;
            }
        }
        let Some((emoji, mhash)) = parse_legacy_reaction_carrier_text(&c.text, !is_channel) else {
            continue;
        };
        let sender = c
            .reaction_sender_name
            .as_deref()
            .filter(|s| !s.is_empty())
            .or_else(|| c.sender_node_name.as_deref().filter(|s| !s.is_empty()))
            .or_else(|| (!radio_node_name.is_empty()).then_some(radio_node_name.as_str()))
            .unwrap_or("");
        let carrier_status = MessageStatus::from_sql(c.direction, is_channel, &c.status)?;
        let (status, failure_seen) =
            map_legacy_carrier_status(c.direction, carrier_status, c.failure_seen);
        let canonical_contact_id = if is_channel {
            None
        } else {
            match c.contact_id {
                Some(cid) => Some(
                    map_contact
                        .query_row([&cid[..]], |r| blob_uuid(r, 0))
                        .optional()?
                        .unwrap_or(cid),
                ),
                None => None,
            }
        };
        let canonical_reaction_id = derive_reaction_id(&canonical_target_msg_id, sender, &emoji);
        let (surviving_id, changed) = upsert_migrated_reaction_tx(
            tx,
            canonical_reaction_id,
            canonical_target_msg_id,
            &emoji,
            sender,
            &mhash,
            &c.text,
            c.created_at_ms,
            canonical_contact_id,
            canonical_radio_id,
            status,
            failure_seen,
        )?;
        map_reaction.execute(params![&c.id[..], &surviving_id[..]])?;
        map_reaction.execute(params![&surviving_id[..], &surviving_id[..]])?;
        if changed {
            affected.insert(canonical_target_msg_id);
        }
    }
    Ok(affected)
}

fn resolve_migrated_room_messages_tx(
    tx: &Transaction<'_>,
    cancel: &AtomicBool,
) -> Result<(), StorageError> {
    struct StagedRoomMsg {
        seq: i64,
        raw_id: UuidBytes,
        session_id: UuidBytes,
        author_kind: String,
        author_key_prefix: Option<Vec<u8>>,
        author_name: Option<String>,
        text: String,
        timestamp: u32,
        created_at_ms: i64,
        deduplication_key: String,
        status: String,
        ack_code: Option<u32>,
        round_trip_time: Option<u32>,
        retry_attempt: i64,
        max_retry_attempts: i64,
        failure_seen: bool,
        has_inline_media: bool,
        searchable_text_override: Option<String>,
    }
    let mut sel_batch = tx.prepare(
        "SELECT seq, raw_id, session_id, author_kind, author_key_prefix, author_name, text,
                timestamp, created_at_ms, deduplication_key, status, ack_code, round_trip_time,
                retry_attempt, max_retry_attempts, failure_seen, has_inline_media,
                searchable_text_override
         FROM _mig_room_messages
         WHERE seq > ?1
         ORDER BY seq ASC
         LIMIT ?2;",
    )?;
    let mut map_room = tx.prepare(
        "SELECT canonical_id FROM _mig_room_membership_id_map WHERE legacy_id = ?1 LIMIT 1;",
    )?;
    let mut room_exists =
        tx.prepare("SELECT EXISTS(SELECT 1 FROM room_memberships WHERE id = ?1);")?;
    let ins_sql = format!(
        "INSERT INTO room_messages ({ROOM_MESSAGE_INSERT_COLS}) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18)
         ON CONFLICT(id) DO UPDATE SET
             author_name = CASE
                 WHEN room_messages.author_kind = 'remote'
                     THEN COALESCE(room_messages.author_name, excluded.author_name)
                 ELSE room_messages.author_name
             END,
             status = CASE
                 WHEN room_messages.author_kind = 'self_local' AND excluded.author_kind = 'self_local' THEN
                     CASE
                         WHEN room_messages.status = 'sent' OR excluded.status = 'sent' THEN 'sent'
                         WHEN room_messages.status = 'pending' OR excluded.status = 'pending' THEN 'pending'
                         ELSE 'failed'
                     END
                 ELSE room_messages.status
             END,
             ack_code = COALESCE(room_messages.ack_code, excluded.ack_code),
             round_trip_time = COALESCE(room_messages.round_trip_time, excluded.round_trip_time),
             retry_attempt = MAX(room_messages.retry_attempt, excluded.retry_attempt),
             max_retry_attempts = MAX(room_messages.max_retry_attempts, excluded.max_retry_attempts),
             failure_seen = MAX(room_messages.failure_seen, excluded.failure_seen)
         ON CONFLICT(room_membership_id, deduplication_key) DO UPDATE SET
             author_name = CASE
                 WHEN room_messages.author_kind = 'remote'
                     THEN COALESCE(room_messages.author_name, excluded.author_name)
                 ELSE room_messages.author_name
             END,
             status = CASE
                 WHEN room_messages.author_kind = 'self_local' AND excluded.author_kind = 'self_local' THEN
                     CASE
                         WHEN room_messages.status = 'sent' OR excluded.status = 'sent' THEN 'sent'
                         WHEN room_messages.status = 'pending' OR excluded.status = 'pending' THEN 'pending'
                         ELSE 'failed'
                     END
                 ELSE room_messages.status
             END,
             ack_code = COALESCE(room_messages.ack_code, excluded.ack_code),
             round_trip_time = COALESCE(room_messages.round_trip_time, excluded.round_trip_time),
             retry_attempt = MAX(room_messages.retry_attempt, excluded.retry_attempt),
             max_retry_attempts = MAX(room_messages.max_retry_attempts, excluded.max_retry_attempts),
             failure_seen = MAX(room_messages.failure_seen, excluded.failure_seen)
         RETURNING id;"
    );
    let mut ins = tx.prepare(&ins_sql)?;
    let mut map_rm = tx.prepare(
        "INSERT OR REPLACE INTO _mig_room_message_id_map (legacy_id, canonical_id) VALUES (?1, ?2);",
    )?;

    let mut last_seq = 0i64;
    loop {
        check_cancel(cancel)?;
        let mut batch = Vec::new();
        {
            let mut rows = sel_batch.query(params![last_seq, MIG_STREAM_BATCH_SIZE])?;
            while let Some(r) = rows.next()? {
                batch.push(StagedRoomMsg {
                    seq: r.get(0)?,
                    raw_id: blob_uuid(r, 1)?,
                    session_id: blob_uuid(r, 2)?,
                    author_kind: r.get(3)?,
                    author_key_prefix: r.get(4)?,
                    author_name: r.get(5)?,
                    text: r.get(6)?,
                    timestamp: r.get(7)?,
                    created_at_ms: r.get(8)?,
                    deduplication_key: r.get(9)?,
                    status: r.get(10)?,
                    ack_code: r.get(11)?,
                    round_trip_time: r.get(12)?,
                    retry_attempt: r.get(13)?,
                    max_retry_attempts: r.get(14)?,
                    failure_seen: r.get(15)?,
                    has_inline_media: r.get(16)?,
                    searchable_text_override: r.get(17)?,
                });
            }
        }
        if batch.is_empty() {
            break;
        }
        for rm in batch {
            check_cancel(cancel)?;
            last_seq = rm.seq;
            let canonical_membership_id = map_room
                .query_row([&rm.session_id[..]], |r| blob_uuid(r, 0))
                .optional()?
                .unwrap_or(rm.session_id);
            if !room_exists.query_row([&canonical_membership_id[..]], |r| r.get::<_, bool>(0))? {
                continue;
            }
            let effective_dk = if rm.deduplication_key.trim().is_empty() {
                outgoing_room_message_dedup_key(
                    &canonical_membership_id,
                    rm.created_at_ms,
                    &rm.raw_id,
                )
            } else {
                rm.deduplication_key
            };
            let canonical_id = derive_room_message_id(&canonical_membership_id, &effective_dk);
            let surviving_id: UuidBytes = ins.query_row(
                params![
                    0i64,
                    &canonical_id[..],
                    &canonical_membership_id[..],
                    &rm.author_kind,
                    rm.author_key_prefix.as_deref(),
                    rm.author_name.as_deref(),
                    &rm.text,
                    rm.timestamp,
                    rm.created_at_ms,
                    effective_dk.as_str(),
                    &rm.status,
                    rm.ack_code,
                    rm.round_trip_time,
                    rm.retry_attempt,
                    rm.max_retry_attempts,
                    rm.failure_seen,
                    rm.has_inline_media,
                    rm.searchable_text_override.as_deref(),
                ],
                |r| blob_uuid(r, 0),
            )?;
            map_rm.execute(params![&rm.raw_id[..], &surviving_id[..]])?;
            map_rm.execute(params![&surviving_id[..], &surviving_id[..]])?;
        }
    }
    Ok(())
}

fn remap_trace_and_snapshot_references_tx(tx: &Transaction<'_>) -> Result<(), StorageError> {
    tx.execute_batch(
        "UPDATE trace_path_runs
         SET saved_path_id = COALESCE(
             (SELECT m.canonical_id FROM _mig_trace_path_id_map m WHERE m.legacy_id = trace_path_runs.saved_path_id),
             saved_path_id
         );
         UPDATE local_node_status_snapshots
         SET self_radio_id = COALESCE(
             (SELECT rm.canonical_radio_id FROM _mig_radio_map rm WHERE rm.legacy_radio_id = local_node_status_snapshots.self_radio_id),
             self_radio_id
         )
         WHERE self_radio_id IS NOT NULL;",
    )?;
    Ok(())
}

fn resolve_migrated_pending_sends_tx(
    tx: &Transaction<'_>,
    cancel: &AtomicBool,
) -> Result<(), StorageError> {
    struct StagedPendingSend {
        id: UuidBytes,
        radio_id: UuidBytes,
        legacy_radio_id: UuidBytes,
        target_id: UuidBytes,
        kind_raw_value: i64,
        contact_id: Option<UuidBytes>,
        channel_id: Option<UuidBytes>,
        channel_index: Option<u8>,
        is_resend: bool,
        is_single_attempt: bool,
        message_text: String,
        message_timestamp: u32,
        local_node_name: Option<String>,
        sequence: i64,
        enqueued_at_ms: i64,
        attempt_count: i64,
        next_wire_attempt: u8,
        ack_codes: Option<Vec<u8>>,
        ack_sent_at_ms: Option<i64>,
        ack_deadline_ms: Option<i64>,
    }
    let staged: Vec<StagedPendingSend> = {
        let mut sel = tx.prepare(
            "SELECT id, radio_id, legacy_radio_id, target_id, kind_raw_value, contact_id,
                    channel_id, channel_index, is_resend, is_single_attempt, message_text,
                    message_timestamp, local_node_name, sequence, enqueued_at_ms, attempt_count,
                    next_wire_attempt, ack_codes, ack_sent_at_ms, ack_deadline_ms
             FROM _mig_pending_sends
             ORDER BY rowid ASC;",
        )?;
        let mut rows = sel.query([])?;
        let mut out = Vec::new();
        while let Some(r) = rows.next()? {
            check_cancel(cancel)?;
            out.push(StagedPendingSend {
                id: blob_uuid(r, 0)?,
                radio_id: blob_uuid(r, 1)?,
                legacy_radio_id: blob_uuid(r, 2)?,
                target_id: blob_uuid(r, 3)?,
                kind_raw_value: r.get(4)?,
                contact_id: opt_blob_uuid(r, 5)?,
                channel_id: opt_blob_uuid(r, 6)?,
                channel_index: r.get::<_, Option<i64>>(7)?.map(|v| v as u8),
                is_resend: r.get(8)?,
                is_single_attempt: r.get(9)?,
                message_text: r.get(10)?,
                message_timestamp: r.get(11)?,
                local_node_name: r.get(12)?,
                sequence: r.get(13)?,
                enqueued_at_ms: r.get(14)?,
                attempt_count: r.get(15)?,
                next_wire_attempt: r.get(16)?,
                ack_codes: r.get(17)?,
                ack_sent_at_ms: r.get(18)?,
                ack_deadline_ms: r.get(19)?,
            });
        }
        out
    };
    let mut channel_exists =
        tx.prepare("SELECT EXISTS(SELECT 1 FROM channels WHERE id = ?1 AND radio_id = ?2);")?;
    let mut map_contact =
        tx.prepare("SELECT canonical_id FROM _mig_contact_id_map WHERE legacy_id = ?1 LIMIT 1;")?;
    let mut contact_exists = tx.prepare("SELECT EXISTS(SELECT 1 FROM contacts WHERE id = ?1);")?;
    let mut map_reaction =
        tx.prepare("SELECT canonical_id FROM _mig_reaction_id_map WHERE legacy_id = ?1 LIMIT 1;")?;
    let mut is_reaction =
        tx.prepare("SELECT EXISTS(SELECT 1 FROM reactions WHERE id = ?1 AND radio_id = ?2);")?;
    let mut map_room_msg = tx.prepare(
        "SELECT canonical_id FROM _mig_room_message_id_map WHERE legacy_id = ?1 LIMIT 1;",
    )?;
    let mut is_room_msg = tx.prepare(
        "SELECT EXISTS(
             SELECT 1 FROM room_messages rm
             INNER JOIN room_memberships m ON m.id = rm.room_membership_id
             WHERE rm.id = ?1 AND m.radio_id = ?2
         );",
    )?;
    let mut map_msg =
        tx.prepare("SELECT canonical_id FROM _mig_message_id_map WHERE legacy_id = ?1 LIMIT 1;")?;
    let mut find_msg_kind =
        tx.prepare("SELECT payload_kind FROM messages WHERE id = ?1 AND radio_id = ?2 LIMIT 1;")?;
    let mut ins = tx.prepare(
        "INSERT OR IGNORE INTO local_pending_sends (
             id, radio_id, kind, message_id, reaction_id, room_message_id, contact_id, channel_id,
             is_resend, is_single_attempt, is_transmitted, message_text, message_timestamp, local_node_name,
             sequence, enqueued_at_ms, attempt_count, next_wire_attempt, ack_codes, ack_sent_at_ms, ack_deadline_ms
         ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,0,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20);",
    )?;

    for ps in staged {
        check_cancel(cancel)?;
        let canonical_radio_id =
            resolve_preferred_radio_id_tx(tx, ps.radio_id, ps.legacy_radio_id)?;
        let (dest_contact, dest_channel) = if ps.kind_raw_value == 1 {
            let Some(ch_id) = resolve_channel_binding_tx(
                tx,
                ps.legacy_radio_id,
                ps.channel_id,
                ps.channel_index,
            )?
            else {
                continue;
            };
            if !channel_exists.query_row(params![&ch_id[..], &canonical_radio_id[..]], |r| {
                r.get::<_, bool>(0)
            })? {
                continue;
            }
            (None, Some(ch_id))
        } else {
            let valid_cid = match ps.contact_id {
                Some(raw_cid) => {
                    let cid = map_contact
                        .query_row([&raw_cid[..]], |r| blob_uuid(r, 0))
                        .optional()?
                        .unwrap_or(raw_cid);
                    if contact_exists.query_row([&cid[..]], |r| r.get::<_, bool>(0))? {
                        Some(cid)
                    } else {
                        None
                    }
                }
                None => None,
            };
            (valid_cid, None)
        };

        struct ResolvedPendingTarget {
            kind: &'static str,
            message_id: Option<UuidBytes>,
            reaction_id: Option<UuidBytes>,
            room_message_id: Option<UuidBytes>,
            contact_id: Option<UuidBytes>,
            channel_id: Option<UuidBytes>,
        }
        let mapped_reaction_id = map_reaction
            .query_row([&ps.target_id[..]], |r| blob_uuid(r, 0))
            .optional()?
            .unwrap_or(ps.target_id);
        let mapped_room_msg_id = map_room_msg
            .query_row([&ps.target_id[..]], |r| blob_uuid(r, 0))
            .optional()?
            .unwrap_or(ps.target_id);
        let mapped_msg_id = map_msg
            .query_row([&ps.target_id[..]], |r| blob_uuid(r, 0))
            .optional()?
            .unwrap_or(ps.target_id);

        let target = if is_reaction.query_row(
            params![&mapped_reaction_id[..], &canonical_radio_id[..]],
            |r| r.get::<_, bool>(0),
        )? {
            (dest_contact.is_some() ^ dest_channel.is_some()).then_some(ResolvedPendingTarget {
                kind: "reaction_send",
                message_id: None,
                reaction_id: Some(mapped_reaction_id),
                room_message_id: None,
                contact_id: dest_contact,
                channel_id: dest_channel,
            })
        } else if is_room_msg.query_row(
            params![&mapped_room_msg_id[..], &canonical_radio_id[..]],
            |r| r.get::<_, bool>(0),
        )? {
            Some(ResolvedPendingTarget {
                kind: "room_post_send",
                message_id: None,
                reaction_id: None,
                room_message_id: Some(mapped_room_msg_id),
                contact_id: None,
                channel_id: None,
            })
        } else if let Some(payload_kind_raw) = find_msg_kind
            .query_row(params![&mapped_msg_id[..], &canonical_radio_id[..]], |r| {
                r.get::<_, String>(0)
            })
            .optional()?
        {
            let payload_kind = MessagePayloadKind::from_sql_str(&payload_kind_raw)?;
            if payload_kind != MessagePayloadKind::Text {
                dest_channel.map(|ch_id| ResolvedPendingTarget {
                    kind: "datagram_send",
                    message_id: Some(mapped_msg_id),
                    reaction_id: None,
                    room_message_id: None,
                    contact_id: None,
                    channel_id: Some(ch_id),
                })
            } else if dest_contact.is_some() ^ dest_channel.is_some() {
                Some(ResolvedPendingTarget {
                    kind: "text_send",
                    message_id: Some(mapped_msg_id),
                    reaction_id: None,
                    room_message_id: None,
                    contact_id: dest_contact,
                    channel_id: dest_channel,
                })
            } else {
                None
            }
        } else {
            None
        };

        let Some(target) = target else {
            continue;
        };
        ins.execute(params![
            &ps.id[..],
            &canonical_radio_id[..],
            target.kind,
            target.message_id.as_ref().map(|b| &b[..]),
            target.reaction_id.as_ref().map(|b| &b[..]),
            target.room_message_id.as_ref().map(|b| &b[..]),
            target.contact_id.as_ref().map(|b| &b[..]),
            target.channel_id.as_ref().map(|b| &b[..]),
            ps.is_resend,
            ps.is_single_attempt,
            &ps.message_text,
            ps.message_timestamp,
            ps.local_node_name.as_deref(),
            ps.sequence,
            ps.enqueued_at_ms,
            ps.attempt_count,
            ps.next_wire_attempt,
            ps.ack_codes.as_deref(),
            ps.ack_sent_at_ms,
            ps.ack_deadline_ms,
        ])?;
    }
    Ok(())
}

fn resolve_migrated_pending_radio_erases_tx(
    tx: &Transaction<'_>,
    cancel: &AtomicBool,
) -> Result<(), StorageError> {
    struct StagedErase {
        radio_id: UuidBytes,
        bluetooth_peripheral_id: Option<UuidBytes>,
        bluetooth_mac: Option<Vec<u8>>,
        radio_name: String,
        is_factory_reset: Option<bool>,
    }
    let staged: Vec<StagedErase> = {
        let mut sel = tx.prepare(
            "SELECT radio_id, bluetooth_peripheral_id, bluetooth_mac, radio_name, is_factory_reset
             FROM _mig_pending_radio_erases
             ORDER BY rowid ASC;",
        )?;
        let mut rows = sel.query([])?;
        let mut out = Vec::new();
        while let Some(r) = rows.next()? {
            check_cancel(cancel)?;
            out.push(StagedErase {
                radio_id: blob_uuid(r, 0)?,
                bluetooth_peripheral_id: opt_blob_uuid(r, 1)?,
                bluetooth_mac: r.get(2)?,
                radio_name: r.get(3)?,
                is_factory_reset: r.get(4)?,
            });
        }
        out
    };
    let mut find_radio_map = tx.prepare(
        "SELECT canonical_radio_id FROM _mig_radio_map WHERE legacy_radio_id = ?1 LIMIT 1;",
    )?;
    let mut find_ble = tx.prepare(
        "SELECT transport_kind, ble_address FROM local_radio_ble_endpoints WHERE radio_id = ?1 LIMIT 1;",
    )?;
    let mut ins = tx.prepare(
        "INSERT INTO local_pending_radio_erases (
             radio_id, bluetooth_address_kind, bluetooth_address, radio_name, is_factory_reset
         ) VALUES (?1, ?2, ?3, ?4, ?5)
         ON CONFLICT(radio_id) DO UPDATE SET
             bluetooth_address_kind = COALESCE(excluded.bluetooth_address_kind, local_pending_radio_erases.bluetooth_address_kind),
             bluetooth_address = COALESCE(excluded.bluetooth_address, local_pending_radio_erases.bluetooth_address),
             radio_name = CASE WHEN TRIM(excluded.radio_name) != '' THEN excluded.radio_name ELSE local_pending_radio_erases.radio_name END,
             is_factory_reset = COALESCE(excluded.is_factory_reset, local_pending_radio_erases.is_factory_reset);",
    )?;
    for row in staged {
        check_cancel(cancel)?;
        let mapped: Option<UuidBytes> = find_radio_map
            .query_row([&row.radio_id[..]], |r| blob_uuid(r, 0))
            .optional()?;
        let (final_radio_id, matched_device) = match mapped {
            Some(canonical_rid) => (canonical_rid, true),
            None => (row.radio_id, false),
        };
        let explicit_bt = match row.bluetooth_peripheral_id {
            Some(id) if id != [0u8; 16] => Some(("bluetooth_uuid".to_owned(), id.to_vec())),
            _ => match row.bluetooth_mac {
                Some(mac) if mac.len() == 6 => Some(("bluetooth_mac".to_owned(), mac)),
                _ => None,
            },
        };
        let resolved_bt = match explicit_bt {
            Some(bt) => Some(bt),
            None if matched_device => find_ble
                .query_row([&final_radio_id[..]], |r| {
                    Ok((r.get::<_, String>(0)?, r.get::<_, Vec<u8>>(1)?))
                })
                .optional()?,
            None => None,
        };
        let (bt_kind, bt_addr) = match resolved_bt {
            Some((k, a)) => (Some(k), Some(a)),
            None => (None, None),
        };
        ins.execute(params![
            &final_radio_id[..],
            bt_kind.as_deref(),
            bt_addr.as_deref(),
            &row.radio_name,
            row.is_factory_reset,
        ])?;
    }
    Ok(())
}

fn coerce_orphaned_pending_reactions_tx(
    tx: &Transaction<'_>,
    affected_messages: &mut HashSet<UuidBytes>,
    cancel: &AtomicBool,
) -> Result<(), StorageError> {
    {
        let mut sel = tx.prepare(
            "SELECT DISTINCT message_id FROM reactions
             WHERE status_raw_value IN (1, 4);",
        )?;
        let mut rows = sel.query([])?;
        while let Some(r) = rows.next()? {
            affected_messages.insert(blob_uuid(r, 0)?);
        }
    }
    tx.execute_batch(
        "UPDATE reactions
         SET status_raw_value = 4, failure_seen = 0
         WHERE status_raw_value = 1
           AND NOT EXISTS (
               SELECT 1 FROM local_pending_sends ps
               WHERE ps.kind = 'reaction_send'
                 AND ps.reaction_id = reactions.id
                 AND ps.attempt_count = 0
                 AND ps.ack_deadline_ms IS NULL
           );
         DELETE FROM local_pending_sends
         WHERE kind = 'reaction_send'
           AND EXISTS (
               SELECT 1 FROM reactions r
               WHERE r.id = local_pending_sends.reaction_id
                 AND r.status_raw_value != 1
           );",
    )?;
    for mid in affected_messages.iter().copied() {
        check_cancel(cancel)?;
        let _ = recompute_message_reaction_summary_tx(tx, mid)?;
    }
    Ok(())
}

fn apply_migrated_text_rules_selections_tx(tx: &Transaction<'_>) -> Result<(), StorageError> {
    let entries: Vec<(String, String, String)> = {
        let mut sel =
            tx.prepare("SELECT kind, mode, fixed_keys_json FROM _mig_text_rules_selections;")?;
        let mut rows = sel.query([])?;
        let mut out = Vec::new();
        while let Some(r) = rows.next()? {
            out.push((r.get(0)?, r.get(1)?, r.get(2)?));
        }
        out
    };
    let mut map_contact =
        tx.prepare("SELECT canonical_id FROM _mig_contact_id_map WHERE legacy_id = ?1 LIMIT 1;")?;
    let mut map_channel =
        tx.prepare("SELECT canonical_id FROM _mig_channel_id_map WHERE legacy_id = ?1 LIMIT 1;")?;
    let mut map_room = tx.prepare(
        "SELECT canonical_id FROM _mig_room_membership_id_map WHERE legacy_id = ?1 LIMIT 1;",
    )?;
    for (kind_raw, mode, fixed_keys_json) in entries {
        let kind = TextRulesKind::from_wire_str(&kind_raw)
            .ok_or(StorageError::InvalidData("unknown text_rules kind"))?;
        let selection = match mode.as_str() {
            "off" => TextRulesSelection::Off,
            "all" => TextRulesSelection::All,
            "fixed" => {
                let raw_keys: Vec<TextRulesKeyMigrationEntry> =
                    serde_json::from_str(&fixed_keys_json)?;
                let mut keys = BTreeSet::new();
                for k in raw_keys {
                    let radio_id = resolve_radio_id_tx(tx, k.radio_id)?;
                    let conversation_id = map_contact
                        .query_row([&k.conversation_id[..]], |r| blob_uuid(r, 0))
                        .optional()?
                        .or(map_channel
                            .query_row([&k.conversation_id[..]], |r| blob_uuid(r, 0))
                            .optional()?)
                        .or(map_room
                            .query_row([&k.conversation_id[..]], |r| blob_uuid(r, 0))
                            .optional()?)
                        .unwrap_or(k.conversation_id);
                    keys.insert(TextRulesKey {
                        radio_id,
                        conversation_id,
                    });
                }
                TextRulesSelection::Fixed(keys)
            }
            _ => {
                return Err(StorageError::InvalidData(
                    "unknown text_rules selection mode",
                ));
            }
        };
        set_text_rules_selection_tx(tx, kind, &selection)?;
    }
    Ok(())
}

struct MigMessageSeqRow {
    id: UuidBytes,
    sort_date_ms: i64,
    is_incoming: bool,
    is_read: bool,
    contains_self_mention: bool,
    mention_seen: bool,
}

#[allow(clippy::type_complexity)]
fn derive_conversation_seq_and_watermark(
    rows: &[MigMessageSeqRow],
    stored_unread: i64,
    stored_mention: i64,
    next_seq: &mut i64,
) -> (
    Vec<(UuidBytes, i64)>,
    Vec<(UuidBytes, i64)>,
    Option<i64>,
    Option<UuidBytes>,
    i64,
    i64,
) {
    let clamped_unread = stored_unread.max(0);
    let clamped_mention = stored_mention.max(0);
    if rows.is_empty() {
        return (
            Vec::new(),
            Vec::new(),
            None,
            None,
            clamped_unread,
            clamped_mention,
        );
    }

    let incoming_indices: Vec<usize> = rows
        .iter()
        .enumerate()
        .filter_map(|(idx, r)| r.is_incoming.then_some(idx))
        .collect();
    let target_unread = usize::try_from(clamped_unread).unwrap_or(usize::MAX);
    let mut is_unread = vec![false; rows.len()];
    if target_unread > 0 {
        let flagged_unread = incoming_indices
            .iter()
            .filter(|&&i| !rows[i].is_read)
            .count();
        if flagged_unread == target_unread {
            for &i in &incoming_indices {
                is_unread[i] = !rows[i].is_read;
            }
        } else {
            let tail = target_unread.min(incoming_indices.len());
            for &i in &incoming_indices[incoming_indices.len() - tail..] {
                is_unread[i] = true;
            }
        }
    }

    let first_unread = is_unread.iter().position(|&flag| flag);
    let contiguous =
        first_unread.is_none_or(|fu| !incoming_indices.iter().any(|&i| i > fu && !is_unread[i]));

    let mut assignments = Vec::with_capacity(rows.len());
    let (wm_sort_ms, wm_msg_id) = if contiguous {
        for r in rows {
            *next_seq += 1;
            assignments.push((r.id, *next_seq));
        }
        match first_unread {
            None if target_unread == 0 => {
                let last = rows.last().expect("non-empty rows");
                (Some(last.sort_date_ms), Some(last.id))
            }
            None | Some(0) => (None, None),
            Some(fu) => (Some(rows[fu - 1].sort_date_ms), Some(rows[fu - 1].id)),
        }
    } else {
        let mut last_read_idx = None;
        for (i, r) in rows.iter().enumerate() {
            if !is_unread[i] {
                *next_seq += 1;
                assignments.push((r.id, *next_seq));
                last_read_idx = Some(i);
            }
        }
        for (i, r) in rows.iter().enumerate() {
            if is_unread[i] {
                *next_seq += 1;
                assignments.push((r.id, *next_seq));
            }
        }
        match last_read_idx {
            Some(idx) => (Some(rows[idx].sort_date_ms), Some(rows[idx].id)),
            None => (None, None),
        }
    };

    let mut sort_bumps = Vec::new();
    if let Some(wm_ms) = wm_sort_ms {
        let bumped_ms = wm_ms.saturating_add(1);
        for (i, r) in rows.iter().enumerate() {
            if is_unread[i]
                && r.sort_date_ms.div_euclid(1_000) == wm_ms.div_euclid(1_000)
                && r.sort_date_ms <= wm_ms
            {
                sort_bumps.push((r.id, bumped_ms));
            }
        }
    }

    let (final_unread, final_mention) = if target_unread == 0 {
        (0, 0)
    } else {
        let derived_mentions = rows
            .iter()
            .enumerate()
            .filter(|&(i, r)| is_unread[i] && r.contains_self_mention && !r.mention_seen)
            .count() as i64;
        let final_mention = if target_unread <= incoming_indices.len() {
            derived_mentions
        } else {
            clamped_mention.max(derived_mentions)
        };
        (clamped_unread, final_mention)
    };
    (
        assignments,
        sort_bumps,
        wm_sort_ms,
        wm_msg_id,
        final_unread,
        final_mention,
    )
}

fn assign_admitted_seq_and_watermarks_tx(
    tx: &Transaction<'_>,
    cancel: &AtomicBool,
) -> Result<(), StorageError> {
    let mut high_water: i64 = tx
        .query_row(
            "SELECT high_water FROM local_admitted_seq_counter WHERE singleton = 1;",
            [],
            |r| r.get(0),
        )
        .optional()?
        .unwrap_or(0);

    let mut upd_msg_seq = tx.prepare("UPDATE messages SET admitted_seq = ?2 WHERE id = ?1;")?;
    let mut upd_msg_sort = tx.prepare("UPDATE messages SET sort_date_ms = ?2 WHERE id = ?1;")?;

    let contacts: Vec<(UuidBytes, i64, i64)> = {
        let mut sel = tx.prepare(
            "SELECT id, unread_count, unread_mention_count FROM contacts ORDER BY id ASC;",
        )?;
        let mut rows = sel.query([])?;
        let mut out = Vec::new();
        while let Some(r) = rows.next()? {
            out.push((blob_uuid(r, 0)?, r.get(1)?, r.get(2)?));
        }
        out
    };
    {
        let mut sel_msgs = tx.prepare(
            "SELECT m.id, m.sort_date_ms, m.direction_raw_value, COALESCE(r.is_read, 1),
                    m.contains_self_mention, m.mention_seen
             FROM messages m
             LEFT JOIN _mig_message_read r ON r.message_id = m.id
             WHERE m.contact_id = ?1 AND m.channel_id IS NULL
             ORDER BY m.sort_date_ms ASC, m.timestamp ASC, m.created_at_ms ASC, m.id ASC;",
        )?;
        let mut upd_contact = tx.prepare(
            "UPDATE contacts
             SET last_read_sort_date_ms = ?2,
                 last_read_message_id = ?3,
                 unread_count = ?4,
                 unread_mention_count = ?5
             WHERE id = ?1;",
        )?;
        for (cid, stored_unread, stored_mention) in contacts {
            check_cancel(cancel)?;
            let mut msgs = Vec::new();
            let mut rows = sel_msgs.query([&cid[..]])?;
            while let Some(r) = rows.next()? {
                msgs.push(MigMessageSeqRow {
                    id: blob_uuid(r, 0)?,
                    sort_date_ms: r.get(1)?,
                    is_incoming: r.get::<_, i64>(2)? == MESSAGE_DIRECTION_INCOMING,
                    is_read: r.get(3)?,
                    contains_self_mention: r.get(4)?,
                    mention_seen: r.get(5)?,
                });
            }
            drop(rows);
            let (assignments, sort_bumps, wm_sort_ms, wm_msg_id, unread, mention) =
                derive_conversation_seq_and_watermark(
                    &msgs,
                    stored_unread,
                    stored_mention,
                    &mut high_water,
                );
            for (mid, seq) in assignments {
                upd_msg_seq.execute(params![&mid[..], seq])?;
            }
            for (mid, bumped_ms) in sort_bumps {
                upd_msg_sort.execute(params![&mid[..], bumped_ms])?;
            }
            upd_contact.execute(params![
                &cid[..],
                wm_sort_ms,
                wm_msg_id.as_ref().map(|b| &b[..]),
                unread,
                mention,
            ])?;
        }
    }

    let channels: Vec<(UuidBytes, i64, i64)> = {
        let mut sel = tx.prepare(
            "SELECT id, unread_count, unread_mention_count FROM channels ORDER BY id ASC;",
        )?;
        let mut rows = sel.query([])?;
        let mut out = Vec::new();
        while let Some(r) = rows.next()? {
            out.push((blob_uuid(r, 0)?, r.get(1)?, r.get(2)?));
        }
        out
    };
    {
        let mut sel_msgs = tx.prepare(
            "SELECT m.id, m.sort_date_ms, m.direction_raw_value, COALESCE(r.is_read, 1),
                    m.contains_self_mention, m.mention_seen
             FROM messages m
             LEFT JOIN _mig_message_read r ON r.message_id = m.id
             WHERE m.channel_id = ?1
             ORDER BY m.sort_date_ms ASC, m.timestamp ASC, m.created_at_ms ASC, m.id ASC;",
        )?;
        let mut upd_channel = tx.prepare(
            "UPDATE channels
             SET last_read_sort_date_ms = ?2,
                 last_read_message_id = ?3,
                 unread_count = ?4,
                 unread_mention_count = ?5
             WHERE id = ?1;",
        )?;
        for (ch_id, stored_unread, stored_mention) in channels {
            check_cancel(cancel)?;
            let mut msgs = Vec::new();
            let mut rows = sel_msgs.query([&ch_id[..]])?;
            while let Some(r) = rows.next()? {
                msgs.push(MigMessageSeqRow {
                    id: blob_uuid(r, 0)?,
                    sort_date_ms: r.get(1)?,
                    is_incoming: r.get::<_, i64>(2)? == MESSAGE_DIRECTION_INCOMING,
                    is_read: r.get(3)?,
                    contains_self_mention: r.get(4)?,
                    mention_seen: r.get(5)?,
                });
            }
            drop(rows);
            let (assignments, sort_bumps, wm_sort_ms, wm_msg_id, unread, mention) =
                derive_conversation_seq_and_watermark(
                    &msgs,
                    stored_unread,
                    stored_mention,
                    &mut high_water,
                );
            for (mid, seq) in assignments {
                upd_msg_seq.execute(params![&mid[..], seq])?;
            }
            for (mid, bumped_ms) in sort_bumps {
                upd_msg_sort.execute(params![&mid[..], bumped_ms])?;
            }
            upd_channel.execute(params![
                &ch_id[..],
                wm_sort_ms,
                wm_msg_id.as_ref().map(|b| &b[..]),
                unread,
                mention,
            ])?;
        }
    }
    drop(upd_msg_sort);

    {
        let mut sel = tx.prepare(
            "SELECT id FROM messages
             WHERE admitted_seq = 0
             ORDER BY sort_date_ms ASC, timestamp ASC, created_at_ms ASC, id ASC
             LIMIT ?1;",
        )?;
        loop {
            check_cancel(cancel)?;
            let mut batch = Vec::new();
            {
                let mut rows = sel.query([MIG_STREAM_BATCH_SIZE])?;
                while let Some(r) = rows.next()? {
                    batch.push(blob_uuid(r, 0)?);
                }
            }
            if batch.is_empty() {
                break;
            }
            for mid in batch {
                check_cancel(cancel)?;
                high_water += 1;
                upd_msg_seq.execute(params![&mid[..], high_water])?;
            }
        }
    }
    drop(upd_msg_seq);

    let memberships: Vec<(UuidBytes, i64)> = {
        let mut sel =
            tx.prepare("SELECT id, unread_count FROM room_memberships ORDER BY id ASC;")?;
        let mut rows = sel.query([])?;
        let mut out = Vec::new();
        while let Some(r) = rows.next()? {
            out.push((blob_uuid(r, 0)?, r.get(1)?));
        }
        out
    };
    {
        let mut sel_rm = tx.prepare(
            "SELECT id, timestamp, created_at_ms, author_kind
             FROM room_messages
             WHERE room_membership_id = ?1
             ORDER BY timestamp ASC, created_at_ms ASC, id ASC;",
        )?;
        let mut upd_rm_seq =
            tx.prepare("UPDATE room_messages SET admitted_seq = ?2 WHERE id = ?1;")?;
        let mut upd_rm_created =
            tx.prepare("UPDATE room_messages SET created_at_ms = ?2 WHERE id = ?1;")?;
        let mut upd_membership = tx.prepare(
            "UPDATE room_memberships
             SET last_read_sort_date_ms = ?2,
                 last_read_message_id = ?3,
                 unread_count = ?4
             WHERE id = ?1;",
        )?;
        for (mid, stored_unread) in memberships {
            check_cancel(cancel)?;
            let mut rms = Vec::new();
            let mut rows = sel_rm.query([&mid[..]])?;
            while let Some(r) = rows.next()? {
                let ts: u32 = r.get(1)?;
                let created_ms: i64 = r.get(2)?;
                rms.push(MigMessageSeqRow {
                    id: blob_uuid(r, 0)?,
                    sort_date_ms: room_post_sort_ms(ts, created_ms),
                    is_incoming: r.get::<_, String>(3)? != "self_local",
                    is_read: true,
                    contains_self_mention: false,
                    mention_seen: false,
                });
            }
            drop(rows);
            let (assignments, sort_bumps, wm_sort_ms, wm_msg_id, unread, _) =
                derive_conversation_seq_and_watermark(&rms, stored_unread, 0, &mut high_water);
            for (rm_id, seq) in assignments {
                upd_rm_seq.execute(params![&rm_id[..], seq])?;
            }
            if let Some(wm_ms) = wm_sort_ms {
                for (rm_id, bumped_ms) in sort_bumps {
                    if bumped_ms.div_euclid(1_000) == wm_ms.div_euclid(1_000) {
                        upd_rm_created.execute(params![&rm_id[..], bumped_ms])?;
                    }
                }
            }
            upd_membership.execute(params![
                &mid[..],
                wm_sort_ms,
                wm_msg_id.as_ref().map(|b| &b[..]),
                unread,
            ])?;
        }
    }

    tx.execute(
        "INSERT INTO local_admitted_seq_counter (singleton, high_water) VALUES (1, ?1)
         ON CONFLICT(singleton) DO UPDATE SET high_water = MAX(high_water, excluded.high_water);",
        [high_water],
    )?;
    Ok(())
}

fn prune_dangling_radio_rows_tx(tx: &Connection) -> Result<(), StorageError> {
    for table in [
        "local_radio_state",
        "local_radio_ble_endpoints",
        "radio_wifi_endpoints",
        "radio_key_aliases",
        "radio_regions",
        "contacts",
        "channels",
        "radio_channel_slots",
        "messages",
        "reactions",
        "local_pending_sends",
        "local_pending_identity_import",
        "local_pending_route_restores",
        "local_unassigned_channel_messages",
        "local_pending_reactions",
        "room_memberships",
        "remote_admin_targets",
        "saved_trace_paths",
        "blocked_channel_senders",
        "local_discovered_nodes",
        "local_rx_log_entries",
        "local_recently_blocked_messages",
        "local_watchlist_failures",
    ] {
        tx.execute(
            &format!(
                "DELETE FROM {table} WHERE NOT EXISTS (SELECT 1 FROM radios d WHERE d.radio_id = {table}.radio_id);"
            ),
            [],
        )?;
    }
    tx.execute(
        "DELETE FROM local_node_status_snapshots
         WHERE self_radio_id IS NOT NULL
           AND NOT EXISTS (SELECT 1 FROM radios d WHERE d.radio_id = local_node_status_snapshots.self_radio_id);",
        [],
    )?;
    tx.execute(
        "UPDATE local_rx_log_entries
         SET channel_id = NULL,
             channel_name = NULL,
             from_contact_name = NULL,
             sender_timestamp = NULL,
             decoded_text = NULL,
             datagram_data_type = NULL,
             datagram_data = NULL,
             decrypt_status = ?1
         WHERE channel_id IS NOT NULL
           AND NOT EXISTS (SELECT 1 FROM channels c WHERE c.id = local_rx_log_entries.channel_id);",
        [DECRYPT_STATUS_NO_MATCHING_KEY],
    )?;
    tx.execute_batch(
        "DELETE FROM radio_channel_slots WHERE NOT EXISTS (SELECT 1 FROM channels c WHERE c.id = radio_channel_slots.channel_id);
         DELETE FROM messages WHERE channel_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM channels c WHERE c.id = messages.channel_id);
         DELETE FROM messages WHERE direction_raw_value = 1 AND channel_id IS NULL AND (contact_id IS NULL OR NOT EXISTS (SELECT 1 FROM contacts c WHERE c.id = messages.contact_id));
         UPDATE messages SET contact_id = NULL WHERE direction_raw_value = 0 AND contact_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM contacts c WHERE c.id = messages.contact_id);
         DELETE FROM message_repeats WHERE NOT EXISTS (SELECT 1 FROM messages m WHERE m.id = message_repeats.message_id);
         UPDATE message_repeats SET rx_log_entry_id = NULL WHERE rx_log_entry_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM local_rx_log_entries rx WHERE rx.id = message_repeats.rx_log_entry_id);
         DELETE FROM reactions WHERE NOT EXISTS (SELECT 1 FROM messages m WHERE m.id = reactions.message_id);
         UPDATE reactions SET contact_id = NULL WHERE contact_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM contacts c WHERE c.id = reactions.contact_id);
         DELETE FROM room_messages WHERE NOT EXISTS (SELECT 1 FROM room_memberships m WHERE m.id = room_messages.room_membership_id);
         DELETE FROM local_room_sync_cursors WHERE NOT EXISTS (SELECT 1 FROM room_memberships m WHERE m.id = local_room_sync_cursors.room_membership_id);
         DELETE FROM local_watchlist_failures WHERE NOT EXISTS (SELECT 1 FROM contacts c WHERE c.id = local_watchlist_failures.contact_id);
         DELETE FROM local_pending_sends
         WHERE (kind IN ('text_send', 'datagram_send')
                AND NOT EXISTS (SELECT 1 FROM messages m WHERE m.id = local_pending_sends.message_id AND m.radio_id = local_pending_sends.radio_id))
            OR (kind = 'reaction_send'
                AND NOT EXISTS (SELECT 1 FROM reactions r WHERE r.id = local_pending_sends.reaction_id AND r.radio_id = local_pending_sends.radio_id))
            OR (kind = 'room_post_send'
                AND NOT EXISTS (
                    SELECT 1 FROM room_messages rm
                    INNER JOIN room_memberships m ON m.id = rm.room_membership_id
                    WHERE rm.id = local_pending_sends.room_message_id AND m.radio_id = local_pending_sends.radio_id
                ));
         DELETE FROM local_pending_sends WHERE channel_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM channels c WHERE c.id = local_pending_sends.channel_id);
         DELETE FROM local_pending_sends WHERE contact_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM contacts c WHERE c.id = local_pending_sends.contact_id);
         DELETE FROM local_pending_reactions WHERE channel_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM channels c WHERE c.id = local_pending_reactions.channel_id);
         DELETE FROM local_pending_reactions WHERE contact_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM contacts c WHERE c.id = local_pending_reactions.contact_id);
         DELETE FROM trace_path_runs WHERE NOT EXISTS (SELECT 1 FROM saved_trace_paths p WHERE p.id = trace_path_runs.saved_path_id);
         DELETE FROM media_blobs WHERE NOT EXISTS (SELECT 1 FROM messages m WHERE m.media_sha256 = media_blobs.sha256);",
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
    use crate::backup::wire_v1_v2::WireConnectionMethodV1V2;
    use crate::channel_slots::PUBLIC_CHANNEL_SECRET;
    use crate::codec::uuid_v5::{
        derive_blocked_channel_sender_id, derive_channel_id, derive_contact_id,
        derive_discovered_node_id, derive_radio_id, derive_remote_admin_target_id,
        derive_room_membership_id, derive_trace_path_id,
    };
    use crate::db::{SqliteStore, create_all_tables};
    use crate::migration::records::{
        ChannelMigrationRow, ContactMigrationRow, DeviceMigrationRow, MessageMigrationRow,
        MessageRepeatMigrationRow, ReactionMigrationRow, RemoteNodeSessionMigrationRow,
    };
    use crate::migration::records_local::{
        BlockedChannelSenderMigrationRow, DiscoveredNodeMigrationRow,
        NodeStatusSnapshotMigrationRow, PendingRadioEraseMigrationRow, PendingSendMigrationRow,
        RoomMessageMigrationRow, SavedTracePathMigrationRow, TextRuleMigrationEntry,
        TextRulesKeyMigrationEntry, TextRulesMigrationRow, TextRulesSelectionMigrationEntry,
        TracePathRunMigrationRow,
    };

    fn uid(tag: u8, n: u8) -> UuidBytes {
        [tag, 0, 0, 0, 0, 0, 0x40, 0, 0x80, 0, 0, 0, 0, 0, 0, n]
    }

    #[allow(clippy::too_many_arguments)]
    fn base_device(
        id: UuidBytes,
        rid: UuidBytes,
        pk: Vec<u8>,
        name: &str,
        is_active: bool,
        last_connected: f64,
        max_contacts: u16,
        max_channels: u8,
        ble_uuid: Option<UuidBytes>,
    ) -> DeviceMigrationRow {
        DeviceMigrationRow {
            id,
            radio_id: rid,
            public_key: pk,
            node_name: name.to_owned(),
            firmware_version: 11,
            firmware_version_string: "1.14".to_owned(),
            manufacturer_name: "MC".to_owned(),
            build_date: "2026-01-01".to_owned(),
            max_contacts,
            max_channels,
            frequency: 915_000,
            bandwidth: 250_000,
            spreading_factor: 10,
            coding_rate: 5,
            tx_power: 22,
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
            last_connected,
            last_contact_sync: 100,
            is_active,
            ocv_preset: None,
            applied_radio_preset_id: None,
            custom_ocv_array_string: None,
            connection_methods: ble_uuid
                .map(|u| {
                    vec![WireConnectionMethodV1V2::Bluetooth {
                        peripheral_uuid: u,
                        display_name: Some(name.to_owned()),
                    }]
                })
                .unwrap_or_default(),
            known_regions: Vec::new(),
        }
    }

    fn base_channel(
        id: UuidBytes,
        rid: UuidBytes,
        legacy_rid: Option<UuidBytes>,
        slot: u8,
        name: &str,
        secret: Vec<u8>,
    ) -> ChannelMigrationRow {
        ChannelMigrationRow {
            id,
            radio_id: rid,
            legacy_radio_id: legacy_rid,
            channel_index: slot,
            name: name.to_owned(),
            secret,
            is_enabled: true,
            last_message_date: None,
            unread_count: 0,
            unread_mention_count: 0,
            notification_level: 2,
            legacy_is_muted: None,
            is_pinned: false,
            region_scope: None,
            flood_scope_mode_raw_value: "inherit".to_owned(),
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn base_message(
        id: UuidBytes,
        rid: UuidBytes,
        legacy_rid: Option<UuidBytes>,
        channel_id: Option<UuidBytes>,
        channel_index: Option<u8>,
        text: &str,
        ts: u32,
        dir: i64,
        status: i64,
        is_read: bool,
    ) -> MessageMigrationRow {
        MessageMigrationRow {
            id,
            radio_id: rid,
            legacy_radio_id: legacy_rid,
            contact_id: None,
            channel_id,
            channel_index,
            text: text.to_owned(),
            timestamp: ts,
            created_at: f64::from(ts),
            sort_date: f64::from(ts),
            direction_raw_value: dir,
            status_raw_value: status,
            text_type_raw_value: 0,
            ack_code: None,
            path_length: 0,
            snr: None,
            rssi: None,
            path_nodes: None,
            sender_key_prefix: None,
            sender_node_name: (dir == 0).then(|| "Alice".to_owned()),
            is_read,
            reply_to_id: None,
            round_trip_time: None,
            heard_repeats: 0,
            send_count: 1,
            retry_attempt: 0,
            max_retry_attempts: 3,
            deduplication_key: None,
            link_preview_url: None,
            link_preview_title: None,
            link_preview_image_data: None,
            link_preview_icon_data: None,
            link_preview_fetched: false,
            contains_self_mention: false,
            mention_seen: false,
            failure_seen: false,
            timestamp_corrected: false,
            sender_timestamp: Some(ts),
            reaction_summary: None,
            reaction_target_message_id: None,
            reaction_sender_name: None,
            route_type_raw_value: 0,
            region_scope: None,
            region_scope_matches: Vec::new(),
        }
    }

    #[test]
    fn check_foreign_keys_reports_table_and_parent() {
        let conn = Connection::open_in_memory().expect("open mem");
        conn.execute_batch("PRAGMA foreign_keys = OFF;")
            .expect("fk off");
        create_all_tables(&conn).expect("schema");
        conn.execute(
            "INSERT INTO message_repeats (id, message_id, received_at_ms, path_nodes, path_length)
             VALUES (X'00000000000040008000000000000001', X'00000000000040008000000000000099', 1000, X'01', 1);",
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
    fn duplicate_device_collapse_preserves_pre_collapse_channels_dedups_messages_and_migrates_erases()
     {
        let dir = tempfile::tempdir().unwrap();
        let paths = StoragePaths::new(dir.path().join("db"), dir.path().join("staging"));
        let cancel = AtomicBool::new(false);

        let pk = vec![0x42u8; 32];
        let rid_a = uid(1, 1);
        let rid_b = uid(1, 2);
        let ble_a = uid(9, 1);
        let canon_rid = derive_radio_id(&pk);

        let mut w = LocalMigrationWriter::create(&paths, 1_700_000_000.0).unwrap();
        w.ingest_devices_batch(
            &[
                base_device(
                    uid(1, 10),
                    rid_a,
                    pk.clone(),
                    "ActiveRadio",
                    true,
                    2_000.0,
                    50,
                    8,
                    Some(ble_a),
                ),
                base_device(
                    uid(1, 11),
                    rid_b,
                    pk.clone(),
                    "StaleRadio",
                    false,
                    1_000.0,
                    120,
                    16,
                    None,
                ),
            ],
            &cancel,
        )
        .unwrap();

        let sec_gen = vec![0x11u8; 16];
        let sec_ops = vec![0x22u8; 16];
        let sec_ovf = vec![0x33u8; 16];
        let ch_pub_a = uid(2, 1);
        let ch_pub_b = uid(2, 2);
        let ch_gen = uid(2, 3);
        let ch_ops = uid(2, 4);
        let ch_ovf = uid(2, 5);
        w.ingest_channels_batch(
            &[
                base_channel(ch_pub_a, rid_a, None, 0, "Public", vec![0u8; 16]),
                base_channel(ch_pub_b, rid_b, None, 0, "Public", vec![0u8; 16]),
                base_channel(ch_gen, rid_a, None, 1, "#general", sec_gen.clone()),
                base_channel(ch_ops, rid_b, None, 1, "#ops", sec_ops.clone()),
                base_channel(ch_ovf, rid_b, None, 12, "#overflow", sec_ovf.clone()),
            ],
            &cancel,
        )
        .unwrap();

        let cid_a = uid(3, 1);
        let cid_b = uid(3, 2);
        let contact_pk = vec![0x55u8; 32];
        let make_contact = |id: UuidBytes, rid: UuidBytes| ContactMigrationRow {
            id,
            radio_id: rid,
            public_key: contact_pk.clone(),
            name: "Bob".to_owned(),
            type_raw_value: 1,
            flags: 0,
            out_path_length: 0,
            out_path: Vec::new(),
            last_advert_timestamp: 100,
            latitude: 0.0,
            longitude: 0.0,
            last_modified: 100,
            last_heard_timestamp: 100,
            nickname: None,
            is_blocked: false,
            is_muted: false,
            is_favorite: false,
            is_pinned: false,
            last_message_date: None,
            unread_count: 0,
            unread_mention_count: 0,
            ocv_preset: None,
            custom_ocv_array_string: None,
            is_my_node: false,
            my_node_firmware_version: None,
            avatar_image_data: None,
        };
        w.ingest_contacts_batch(
            &[make_contact(cid_a, rid_a), make_contact(cid_b, rid_b)],
            &cancel,
        )
        .unwrap();

        let dup_m_a = uid(4, 1);
        let dup_m_b = uid(4, 2);
        let mut msg_a = base_message(
            dup_m_a,
            rid_a,
            None,
            None,
            Some(0),
            "Shared hello",
            1_700_000_100,
            0,
            0,
            false,
        );
        msg_a.heard_repeats = 1;
        let mut msg_b = base_message(
            dup_m_b,
            rid_b,
            None,
            None,
            Some(0),
            "Shared hello",
            1_700_000_100,
            0,
            0,
            true,
        );
        msg_b.heard_repeats = 4;
        msg_b.mention_seen = true;

        let mut reply_msg = base_message(
            uid(4, 3),
            rid_a,
            None,
            None,
            Some(0),
            "Reply to shared",
            1_700_000_105,
            0,
            0,
            true,
        );
        reply_msg.reply_to_id = Some(dup_m_b);

        let ops_in_msg = base_message(
            uid(4, 4),
            canon_rid,
            Some(rid_b),
            None,
            Some(1),
            "Secret ops intel",
            1_700_000_110,
            0,
            0,
            true,
        );
        let ops_out_id = uid(4, 5);
        let ops_out_msg = base_message(
            ops_out_id,
            rid_b,
            None,
            None,
            Some(1),
            "Queued secret ops",
            1_700_000_120,
            1,
            0,
            true,
        );
        let gen_msg = base_message(
            uid(4, 6),
            rid_a,
            None,
            None,
            Some(1),
            "General chat",
            1_700_000_115,
            0,
            0,
            true,
        );

        w.ingest_messages_batch(
            &[msg_a, msg_b, reply_msg, ops_in_msg, ops_out_msg, gen_msg],
            &cancel,
        )
        .unwrap();

        w.ingest_message_repeats_batch(
            &[MessageRepeatMigrationRow {
                id: uid(5, 1),
                message_id: dup_m_b,
                received_at: 1_700_000_101.0,
                path_nodes: vec![0xAA, 0xBB],
                path_length: 2,
                snr: Some(6.5),
                rssi: Some(-80),
                rx_log_entry_id: None,
            }],
            &cancel,
        )
        .unwrap();

        w.ingest_reactions_batch(
            &[ReactionMigrationRow {
                id: uid(6, 1),
                message_id: uid(4, 4),
                emoji: "🔥".to_owned(),
                sender_name: "Alice".to_owned(),
                message_hash: "abcd".to_owned(),
                raw_text: "🔥".to_owned(),
                received_at: 1_700_000_111.0,
                channel_index: Some(1),
                channel_id: None,
                contact_id: None,
                radio_id: canon_rid,
                legacy_radio_id: Some(rid_b),
                status_raw_value: None,
                failure_seen: false,
            }],
            &cancel,
        )
        .unwrap();

        w.ingest_pending_sends_batch(
            &[PendingSendMigrationRow {
                id: uid(7, 1),
                radio_id: canon_rid,
                legacy_radio_id: Some(rid_b),
                message_id: ops_out_id,
                kind_raw_value: 1,
                contact_id: None,
                channel_id: None,
                channel_index: Some(1),
                is_resend: false,
                is_single_attempt: false,
                message_text: "Queued secret ops".to_owned(),
                message_timestamp: 1_700_000_120,
                local_node_name: None,
                sequence: 1,
                enqueued_at: 1_700_000_120.0,
                attempt_count: Some(0),
                next_wire_attempt: 0,
                ack_codes: None,
                ack_sent_at: None,
                ack_deadline: None,
            }],
            &cancel,
        )
        .unwrap();

        let room_pk = vec![0x66u8; 32];
        let legacy_room_id = uid(8, 1);
        w.ingest_remote_node_sessions_batch(
            &[RemoteNodeSessionMigrationRow {
                id: legacy_room_id,
                radio_id: rid_a,
                public_key: room_pk.clone(),
                name: "OpsRoom".to_owned(),
                role_raw_value: 3,
                latitude: 0.0,
                longitude: 0.0,
                is_connected: false,
                permission_level_raw_value: 2,
                last_connected_date: Some(1_700_000_000.0),
                last_battery_millivolts: None,
                last_uptime_seconds: None,
                last_noise_floor: None,
                unread_count: 0,
                notification_level: 2,
                legacy_is_muted: None,
                is_pinned: true,
                last_rx_airtime_seconds: None,
                neighbor_count: 0,
                last_sync_timestamp: 42,
                last_message_date: None,
            }],
            &cancel,
        )
        .unwrap();

        w.ingest_room_messages_batch(
            &[RoomMessageMigrationRow {
                id: uid(8, 2),
                session_id: legacy_room_id,
                author_key_prefix: Vec::new(),
                author_name: None,
                text: "Room post".to_owned(),
                timestamp: 1_700_000_200,
                created_at: 1_700_000_200.0,
                is_from_self: true,
                deduplication_key: String::new(),
                status_raw_value: 2,
                ack_code: None,
                round_trip_time: None,
                retry_attempt: 0,
                max_retry_attempts: 3,
                failure_seen: false,
            }],
            &cancel,
        )
        .unwrap();

        let legacy_trace_id = uid(8, 3);
        w.ingest_saved_trace_paths_batch(
            &[SavedTracePathMigrationRow {
                id: legacy_trace_id,
                radio_id: rid_b,
                name: "Ridge".to_owned(),
                path_bytes: vec![0x01, 0x02],
                hash_size: 1,
                created_date: 1_700_000_050.0,
            }],
            &cancel,
        )
        .unwrap();
        w.ingest_trace_path_runs_batch(
            &[TracePathRunMigrationRow {
                id: uid(8, 4),
                saved_path_id: Some(legacy_trace_id),
                date: 1_700_000_055.0,
                success: true,
                round_trip_ms: 120,
                hops_snr: vec![5.0],
                end_snr: Some(4.0),
            }],
            &cancel,
        )
        .unwrap();

        w.ingest_blocked_channel_senders_batch(
            &[BlockedChannelSenderMigrationRow {
                id: uid(8, 5),
                name: " Spammer ".to_owned(),
                radio_id: rid_b,
                date_blocked: 1_700_000_060.0,
            }],
            &cancel,
        )
        .unwrap();

        let disc_pk = vec![0x77u8; 32];
        w.ingest_discovered_nodes_batch(
            &[DiscoveredNodeMigrationRow {
                id: uid(8, 6),
                radio_id: rid_b,
                public_key: disc_pk.clone(),
                name: "RepeaterX".to_owned(),
                type_raw_value: 2,
                last_heard: 1_700_000_070.0,
                last_advert_timestamp: 100,
                latitude: 0.0,
                longitude: 0.0,
                out_path_length: 1,
                out_path: vec![0x01],
                inbound_hop_count: None,
                inbound_hop_advert_timestamp: None,
            }],
            &cancel,
        )
        .unwrap();

        w.ingest_node_status_snapshots_batch(
            &[NodeStatusSnapshotMigrationRow {
                id: uid(8, 7),
                timestamp: 1_700_000_080.0,
                node_public_key: pk.clone(),
                self_radio_id: Some(rid_b),
                battery_millivolts: Some(4100),
                last_snr: None,
                last_rssi: None,
                noise_floor: None,
                uptime_seconds: None,
                rx_airtime_seconds: None,
                packets_sent: None,
                packets_received: None,
                receive_errors: None,
                sent_direct: None,
                sent_flood: None,
                received_direct: None,
                received_flood: None,
                direct_duplicates: None,
                flood_duplicates: None,
                posted_count: None,
                post_push_count: None,
                neighbor_snapshots: None,
                telemetry_entries: None,
                latitude: None,
                longitude: None,
                altitude: None,
            }],
            &cancel,
        )
        .unwrap();

        w.ingest_text_rules_batch(
            &[TextRulesMigrationRow {
                rules: vec![TextRuleMigrationEntry {
                    id: uid(8, 8),
                    phrase: "alert".to_owned(),
                    look_in: "message".to_owned(),
                    match_kind: "contains".to_owned(),
                }],
                selections: vec![
                    TextRulesSelectionMigrationEntry {
                        kind: "private_channel".to_owned(),
                        mode: "fixed".to_owned(),
                        fixed_keys: vec![TextRulesKeyMigrationEntry {
                            radio_id: rid_b,
                            conversation_id: ch_ops,
                        }],
                    },
                    TextRulesSelectionMigrationEntry {
                        kind: "direct_message".to_owned(),
                        mode: "fixed".to_owned(),
                        fixed_keys: vec![TextRulesKeyMigrationEntry {
                            radio_id: rid_a,
                            conversation_id: cid_a,
                        }],
                    },
                ],
            }],
            &cancel,
        )
        .unwrap();

        let keyless_erase_rid = uid(10, 1);
        let keyless_bt_uuid = uid(10, 2);
        w.ingest_pending_radio_erases_batch(
            &[
                PendingRadioEraseMigrationRow {
                    radio_id: keyless_erase_rid,
                    bluetooth_peripheral_id: Some(keyless_bt_uuid),
                    bluetooth_mac: None,
                    radio_name: "DeletedRadio".to_owned(),
                    is_factory_reset: Some(true),
                },
                PendingRadioEraseMigrationRow {
                    radio_id: rid_a,
                    bluetooth_peripheral_id: Some([0u8; 16]),
                    bluetooth_mac: None,
                    radio_name: "MidEraseRadio".to_owned(),
                    is_factory_reset: Some(false),
                },
            ],
            &cancel,
        )
        .unwrap();

        w.set_pending_user_defaults_remap("{\"done\":false}".to_owned());
        w.finalize("fp-migration-full", &cancel).unwrap();

        let canon_pub = derive_channel_id(&canon_rid, &PUBLIC_CHANNEL_SECRET);
        let canon_gen = derive_channel_id(&canon_rid, &sec_gen);
        let canon_ops = derive_channel_id(&canon_rid, &sec_ops);
        let canon_ovf = derive_channel_id(&canon_rid, &sec_ovf);
        let canon_contact = derive_contact_id(&canon_rid, &contact_pk);
        let canon_room = derive_room_membership_id(&canon_rid, &room_pk);
        let canon_admin = derive_remote_admin_target_id(&canon_rid, &room_pk);
        let canon_trace = derive_trace_path_id(&canon_rid, &[0x01, 0x02], 1);
        let canon_blocked = derive_blocked_channel_sender_id(&canon_rid, "Spammer");
        let canon_disc = derive_discovered_node_id(&canon_rid, &disc_pk);

        let store = SqliteStore::open(paths.clone()).unwrap();
        store
            .with_read(|conn| {
                let (got_rid, max_ct, max_ch): (Vec<u8>, i64, i64) = conn.query_row(
                    "SELECT radio_id, max_contacts, max_channels FROM radios;",
                    [],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
                )?;
                assert_eq!(got_rid, canon_rid);
                assert_eq!(max_ct, 120);
                assert_eq!(max_ch, 16);

                let slot1: Vec<u8> = conn.query_row(
                    "SELECT channel_id FROM radio_channel_slots WHERE radio_id = ?1 AND slot_index = 1;",
                    [&canon_rid[..]],
                    |r| r.get(0),
                )?;
                assert_eq!(slot1, canon_gen);
                let slot12: Vec<u8> = conn.query_row(
                    "SELECT channel_id FROM radio_channel_slots WHERE radio_id = ?1 AND slot_index = 12;",
                    [&canon_rid[..]],
                    |r| r.get(0),
                )?;
                assert_eq!(slot12, canon_ovf);

                let ops_msg_ch: Vec<u8> = conn.query_row(
                    "SELECT channel_id FROM messages WHERE text = 'Secret ops intel';",
                    [],
                    |r| r.get(0),
                )?;
                assert_eq!(ops_msg_ch, canon_ops);
                let gen_msg_ch: Vec<u8> = conn.query_row(
                    "SELECT channel_id FROM messages WHERE text = 'General chat';",
                    [],
                    |r| r.get(0),
                )?;
                assert_eq!(gen_msg_ch, canon_gen);
                let ps_ch: Vec<u8> = conn.query_row(
                    "SELECT channel_id FROM local_pending_sends WHERE message_text = 'Queued secret ops';",
                    [],
                    |r| r.get(0),
                )?;
                assert_eq!(ps_ch, canon_ops);

                let dup_count: i64 = conn.query_row(
                    "SELECT COUNT(*) FROM messages WHERE text = 'Shared hello';",
                    [],
                    |r| r.get(0),
                )?;
                assert_eq!(dup_count, 1);
                let (shared_id, shared_ch, repeats, m_seen): (Vec<u8>, Vec<u8>, i64, bool) = conn
                    .query_row(
                        "SELECT id, channel_id, heard_repeats, mention_seen FROM messages WHERE text = 'Shared hello';",
                        [],
                        |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
                    )?;
                assert_eq!(shared_ch, canon_pub);
                assert_eq!(repeats, 4);
                assert!(m_seen);

                let reply_target: Vec<u8> = conn.query_row(
                    "SELECT reply_to_id FROM messages WHERE text = 'Reply to shared';",
                    [],
                    |r| r.get(0),
                )?;
                assert_eq!(reply_target, shared_id);
                let rep_target: Vec<u8> = conn.query_row(
                    "SELECT message_id FROM message_repeats;",
                    [],
                    |r| r.get(0),
                )?;
                assert_eq!(rep_target, shared_id);

                let ops_in_id: Vec<u8> = conn.query_row(
                    "SELECT id FROM messages WHERE text = 'Secret ops intel';",
                    [],
                    |r| r.get(0),
                )?;
                let ops_in_arr: UuidBytes = ops_in_id.clone().try_into().unwrap();
                let (rx_id, rx_msg): (Vec<u8>, Vec<u8>) = conn.query_row(
                    "SELECT id, message_id FROM reactions;",
                    [],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )?;
                assert_eq!(rx_msg, ops_in_id);
                assert_eq!(rx_id, derive_reaction_id(&ops_in_arr, "Alice", "🔥"));

                let got_contact: Vec<u8> = conn.query_row("SELECT id FROM contacts;", [], |r| r.get(0))?;
                assert_eq!(got_contact, canon_contact);
                let got_room: Vec<u8> = conn.query_row("SELECT id FROM room_memberships;", [], |r| r.get(0))?;
                assert_eq!(got_room, canon_room);
                let got_admin: Vec<u8> = conn.query_row("SELECT id FROM remote_admin_targets;", [], |r| r.get(0))?;
                assert_eq!(got_admin, canon_admin);
                let rm_parent: Vec<u8> = conn.query_row("SELECT room_membership_id FROM room_messages;", [], |r| r.get(0))?;
                assert_eq!(rm_parent, canon_room);
                let got_trace: Vec<u8> = conn.query_row("SELECT id FROM saved_trace_paths;", [], |r| r.get(0))?;
                assert_eq!(got_trace, canon_trace);
                let run_parent: Vec<u8> = conn.query_row("SELECT saved_path_id FROM trace_path_runs;", [], |r| r.get(0))?;
                assert_eq!(run_parent, canon_trace);
                let got_blocked: Vec<u8> = conn.query_row("SELECT id FROM blocked_channel_senders;", [], |r| r.get(0))?;
                assert_eq!(got_blocked, canon_blocked);
                let got_disc: Vec<u8> = conn.query_row("SELECT id FROM local_discovered_nodes;", [], |r| r.get(0))?;
                assert_eq!(got_disc, canon_disc);
                let snap_self: Vec<u8> = conn.query_row(
                    "SELECT self_radio_id FROM local_node_status_snapshots;",
                    [],
                    |r| r.get(0),
                )?;
                assert_eq!(snap_self, canon_rid);

                let (k_kind, k_addr): (Option<String>, Option<Vec<u8>>) = conn.query_row(
                    "SELECT bluetooth_address_kind, bluetooth_address FROM local_pending_radio_erases WHERE radio_id = ?1;",
                    [&keyless_erase_rid[..]],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )?;
                assert_eq!(k_kind.as_deref(), Some("bluetooth_uuid"));
                assert_eq!(k_addr.as_deref(), Some(&keyless_bt_uuid[..]));

                let (m_kind, m_addr): (Option<String>, Option<Vec<u8>>) = conn.query_row(
                    "SELECT bluetooth_address_kind, bluetooth_address FROM local_pending_radio_erases WHERE radio_id = ?1;",
                    [&canon_rid[..]],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )?;
                assert_eq!(m_kind.as_deref(), Some("bluetooth_uuid"));
                assert_eq!(m_addr.as_deref(), Some(&ble_a[..]));

                let ch_override: Option<String> = conn.query_row(
                    "SELECT text_rules_override FROM channels WHERE id = ?1;",
                    [&canon_ops[..]],
                    |r| r.get(0),
                )?;
                assert_eq!(ch_override.as_deref(), Some("on"));
                let ct_override: Option<String> = conn.query_row(
                    "SELECT text_rules_override FROM contacts WHERE id = ?1;",
                    [&canon_contact[..]],
                    |r| r.get(0),
                )?;
                assert_eq!(ct_override.as_deref(), Some("on"));
                Ok(())
            })
            .unwrap();
        drop(store);

        assert_eq!(
            probe_migration_store_state(paths.db_dir()),
            MigrationStoreProbe::Committed {
                fingerprint: "fp-migration-full".to_owned(),
                pending_user_defaults_remap_json: Some("{\"done\":false}".to_owned()),
            }
        );
        clear_migration_pending_user_defaults_remap(paths.db_dir()).unwrap();
        assert_eq!(
            probe_migration_store_state(paths.db_dir()),
            MigrationStoreProbe::Committed {
                fingerprint: "fp-migration-full".to_owned(),
                pending_user_defaults_remap_json: None,
            }
        );

        let fresh_dir = tempfile::tempdir().unwrap();
        let fresh_paths = StoragePaths::with_single_dir(fresh_dir.path());
        let s = SqliteStore::open(fresh_paths.clone()).unwrap();
        drop(s);
        assert_eq!(
            probe_migration_store_state(fresh_paths.db_dir()),
            MigrationStoreProbe::FreshRuntimeStore
        );
        let writer = LocalMigrationWriter::create(&fresh_paths, 1_700_000_000.0).unwrap();
        drop(writer);
    }

    #[test]
    fn streaming_message_dedup_handles_multiple_batches_over_500_rows() {
        let dir = tempfile::tempdir().unwrap();
        let paths = StoragePaths::new(dir.path().join("db"), dir.path().join("staging"));
        let cancel = AtomicBool::new(false);
        let pk = vec![0x88u8; 32];
        let rid = uid(1, 9);
        let canon_rid = derive_radio_id(&pk);
        let mut w = LocalMigrationWriter::create(&paths, 1_700_000_000.0).unwrap();
        w.ingest_devices_batch(
            &[base_device(
                uid(1, 19),
                rid,
                pk,
                "BigRadio",
                true,
                2_000.0,
                50,
                8,
                None,
            )],
            &cancel,
        )
        .unwrap();
        w.ingest_channels_batch(
            &[base_channel(
                uid(2, 9),
                rid,
                None,
                0,
                "Public",
                PUBLIC_CHANNEL_SECRET.to_vec(),
            )],
            &cancel,
        )
        .unwrap();

        let mut rows = Vec::with_capacity(550);
        for i in 0u32..550 {
            let mut mid = [0u8; 16];
            mid[0..4].copy_from_slice(&i.to_be_bytes());
            mid[6] = 0x40;
            mid[8] = 0x80;
            rows.push(base_message(
                mid,
                rid,
                None,
                None,
                Some(0),
                &format!("msg-{i}"),
                1_700_000_000 + i,
                0,
                0,
                true,
            ));
        }
        w.ingest_messages_batch(&rows, &cancel).unwrap();
        w.finalize("fp-big", &cancel).unwrap();

        let store = SqliteStore::open(paths).unwrap();
        store
            .with_read(|conn| {
                let count: i64 =
                    conn.query_row("SELECT COUNT(*) FROM messages;", [], |r| r.get(0))?;
                assert_eq!(count, 550);
                let non_mig: i64 = conn.query_row(
                    "SELECT COUNT(*) FROM messages WHERE deduplication_key LIKE '__mig:%';",
                    [],
                    |r| r.get(0),
                )?;
                assert_eq!(non_mig, 0);
                let distinct_rids: Vec<u8> =
                    conn.query_row("SELECT DISTINCT radio_id FROM messages;", [], |r| r.get(0))?;
                assert_eq!(distinct_rids, canon_rid);
                Ok(())
            })
            .unwrap();
    }
}
