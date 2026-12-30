use crate::backup::{
    commit::{AvatarRank, fallback_incoming_message_dedup_key, room_post_sort_ms},
    dto::{
        MessagePayloadKind, MessageStatus, NOTIFICATION_LEVEL_ALL,
        NOTIFICATION_LEVEL_MENTIONS_ONLY, NOTIFICATION_LEVEL_MUTED,
    },
    wire_v1_v2::{map_legacy_carrier_status, parse_legacy_reaction_carrier_text},
};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::codec::uuid_v5::{ms_to_unix_secs_floor, outgoing_message_dedup_key};
use crate::db::{
    MigrationLockGuard, SCHEMA_VERSION, StoragePaths, acquire_migration_guard,
    acquire_staging_shared_locks, blob_uuid, opt_blob_uuid,
    schema::create_migration_base_tables,
    schema_indexes::{FTS_INDEXES_DDL, OPERATIONAL_INDEXES_DDL},
    sweep_orphan_staging_files,
};
use crate::error::StorageError;
use crate::migration::ingest_messages::upsert_migrated_reaction_tx;
use crate::migration::records_local::TextRulesKeyMigrationEntry;
use crate::store::diagnostics::DECRYPT_STATUS_NO_MATCHING_KEY;
use crate::store::messages::{MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING};
use crate::store::reactions::recompute_message_reaction_summary_tx;
use crate::store::text_rules::set_text_rules_selection_tx;
use crate::text_rules::{TextRulesKey, TextRulesKind, TextRulesSelection};
use mc1_codecs::media::{
    MCO_IMAGE_APP_DATA_TYPE, MESH_SEQ_APP_DATA_TYPE, MessageTransport,
    classify_channel_datagram_for_transport,
};
use mc1_codecs::{
    channel_datagram_dedup_key, channel_text_dedup_key, direct_message_dedup_key, format_uuid_upper,
};
use rusqlite::{
    Connection, OpenFlags, OptionalExtension, Transaction, TransactionBehavior, params,
};
use std::collections::{BTreeSet, HashMap, HashSet};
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
            "CREATE TABLE _mig_channel_slots (
                 radio_id BLOB NOT NULL,
                 slot_index INTEGER NOT NULL,
                 channel_id BLOB NOT NULL,
                 PRIMARY KEY (radio_id, slot_index)
             );
             CREATE TABLE _mig_message_slots (
                 message_id BLOB PRIMARY KEY NOT NULL,
                 radio_id BLOB NOT NULL,
                 channel_index INTEGER NOT NULL
             );
             CREATE TABLE _mig_message_read (
                 message_id BLOB PRIMARY KEY NOT NULL,
                 is_read INTEGER NOT NULL
             );
             CREATE TABLE _mig_reaction_carriers (
                 id BLOB PRIMARY KEY NOT NULL,
                 radio_id BLOB NOT NULL,
                 contact_id BLOB,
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
             CREATE TABLE _mig_pending_sends (
                 id BLOB PRIMARY KEY NOT NULL,
                 radio_id BLOB NOT NULL,
                 target_id BLOB NOT NULL,
                 kind_raw_value INTEGER NOT NULL,
                 contact_id BLOB,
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
            resolve_legacy_channel_slots_tx(&tx, cancel)?;
            check_cancel(cancel)?;
            let mut affected_reaction_messages = lift_legacy_reaction_carriers_tx(&tx, cancel)?;
            check_cancel(cancel)?;
            resolve_migrated_pending_sends_tx(&tx, cancel)?;
            check_cancel(cancel)?;
            prune_dangling_radio_rows_tx(&tx)?;
            check_cancel(cancel)?;
            recompute_canonical_message_dedup_keys_tx(&tx, cancel)?;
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
            tx.commit()?;
        }

        conn.execute_batch(
            "DROP TABLE IF EXISTS _mig_channel_slots;
             DROP TABLE IF EXISTS _mig_message_slots;
             DROP TABLE IF EXISTS _mig_message_read;
             DROP TABLE IF EXISTS _mig_reaction_carriers;
             DROP TABLE IF EXISTS _mig_pending_sends;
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

fn resolve_legacy_channel_slots_tx(
    tx: &Transaction<'_>,
    cancel: &AtomicBool,
) -> Result<(), StorageError> {
    check_cancel(cancel)?;
    tx.execute_batch(
        "INSERT OR REPLACE INTO radio_channel_slots (radio_id, slot_index, channel_id)
         SELECT s.radio_id, s.slot_index, s.channel_id
         FROM _mig_channel_slots s
         INNER JOIN radios r ON r.radio_id = s.radio_id
         INNER JOIN channels c ON c.id = s.channel_id
         WHERE s.slot_index < r.max_channels;
         UPDATE messages
         SET channel_id = (
             SELECT cs.channel_id
             FROM _mig_message_slots ms
             INNER JOIN _mig_channel_slots cs
                 ON cs.radio_id = ms.radio_id AND cs.slot_index = ms.channel_index
             WHERE ms.message_id = messages.id
         )
         WHERE id IN (SELECT message_id FROM _mig_message_slots);
         DELETE FROM messages
         WHERE id IN (
             SELECT ms.message_id
             FROM _mig_message_slots ms
             WHERE NOT EXISTS (
                 SELECT 1 FROM _mig_channel_slots cs
                 WHERE cs.radio_id = ms.radio_id AND cs.slot_index = ms.channel_index
             )
         );",
    )?;
    Ok(())
}

fn recompute_canonical_message_dedup_keys_tx(
    tx: &Transaction<'_>,
    cancel: &AtomicBool,
) -> Result<(), StorageError> {
    let updates: Vec<(UuidBytes, String)> = {
        let mut sel = tx.prepare(
            "SELECT m.id, m.radio_id, m.contact_id, m.channel_id, m.direction_raw_value,
                    m.payload_kind,
                    (SELECT mb.data FROM media_blobs mb WHERE mb.sha256 = m.media_sha256),
                    m.sender_key_prefix, m.sender_node_name, m.text_type_raw_value,
                    m.timestamp, m.created_at_ms, m.sender_timestamp, m.text,
                    ch.canonical_secret, ct.public_key
             FROM messages m
             LEFT JOIN channels ch ON ch.id = m.channel_id
             LEFT JOIN contacts ct ON ct.id = m.contact_id
             ORDER BY m.sort_date_ms ASC, m.timestamp ASC, m.created_at_ms ASC, m.id ASC;",
        )?;
        let mut rows = sel.query([])?;
        let mut used_dks: HashSet<(UuidBytes, String)> = HashSet::new();
        let mut out = Vec::new();
        while let Some(r) = rows.next()? {
            check_cancel(cancel)?;
            let id = blob_uuid(r, 0)?;
            let rid = blob_uuid(r, 1)?;
            let cid = opt_blob_uuid(r, 2)?;
            let ch_id = opt_blob_uuid(r, 3)?;
            let dir: i64 = r.get(4)?;
            let payload_kind_raw: String = r.get(5)?;
            let payload_kind = MessagePayloadKind::from_sql_str(&payload_kind_raw)?;
            let media_blob: Option<Vec<u8>> = r.get(6)?;
            let sender_key_prefix: Option<Vec<u8>> = r.get(7)?;
            let sender_node_name: Option<String> = r.get(8)?;
            let text_type = u8::try_from(r.get::<_, i64>(9)?).unwrap_or(0);
            let raw_ts: u32 = r.get(10)?;
            let created_at_ms: i64 = r.get(11)?;
            let sts: Option<u32> = r.get(12)?;
            let text: String = r.get(13)?;
            let ch_secret: Option<Vec<u8>> = r.get(14)?;
            let contact_pk: Option<Vec<u8>> = r.get(15)?;

            let effective_ts = if raw_ts == 0 {
                ms_to_unix_secs_floor(created_at_ms)
            } else {
                raw_ts
            };
            let wire_sender_ts = sts.unwrap_or(effective_ts);

            let compute_datagram_dk = |secret_16: &[u8; 16]| -> Option<String> {
                match payload_kind {
                    MessagePayloadKind::Text => None,
                    MessagePayloadKind::McoImage => media_blob
                        .as_deref()
                        .map(|raw| {
                            channel_datagram_dedup_key(secret_16, MCO_IMAGE_APP_DATA_TYPE, raw)
                        })
                        .or_else(|| {
                            classify_channel_datagram_for_transport(
                                MessageTransport::ChannelDataMcoImage,
                                &text,
                                effective_ts,
                                sts,
                                sender_node_name.as_deref(),
                            )
                            .map(|(dt, raw)| channel_datagram_dedup_key(secret_16, dt, &raw))
                        }),
                    MessagePayloadKind::MeshSeq => media_blob
                        .as_deref()
                        .map(|raw| {
                            channel_datagram_dedup_key(secret_16, MESH_SEQ_APP_DATA_TYPE, raw)
                        })
                        .or_else(|| {
                            classify_channel_datagram_for_transport(
                                MessageTransport::ChannelDataMeshSeq,
                                &text,
                                effective_ts,
                                sts,
                                sender_node_name.as_deref(),
                            )
                            .map(|(dt, raw)| channel_datagram_dedup_key(secret_16, dt, &raw))
                        }),
                }
            };

            let final_dk = if dir == MESSAGE_DIRECTION_OUTGOING {
                let dg_dk = if payload_kind != MessagePayloadKind::Text && ch_id.is_some() {
                    ch_secret
                        .as_deref()
                        .and_then(|b| <[u8; 16]>::try_from(b).ok())
                        .and_then(|sec| compute_datagram_dk(&sec))
                } else {
                    None
                };
                if let Some(dk) = dg_dk
                    && used_dks.insert((rid, dk.clone()))
                {
                    dk
                } else {
                    let conv_id = cid.or(ch_id).unwrap_or(rid);
                    let mut cand = outgoing_message_dedup_key(&conv_id, created_at_ms, &id);
                    while !used_dks.insert((rid, cand.clone())) {
                        let fresh = new_uuid_v4()?;
                        cand = outgoing_message_dedup_key(&conv_id, created_at_ms, &fresh);
                    }
                    cand
                }
            } else {
                let canonical_dk = if ch_id.is_some() {
                    ch_secret
                        .as_deref()
                        .and_then(|b| <[u8; 16]>::try_from(b).ok())
                        .and_then(|secret_16| match payload_kind {
                            MessagePayloadKind::Text => Some(channel_text_dedup_key(
                                &secret_16,
                                wire_sender_ts,
                                sender_node_name.as_deref(),
                                &text,
                            )),
                            MessagePayloadKind::McoImage | MessagePayloadKind::MeshSeq => {
                                compute_datagram_dk(&secret_16)
                            }
                        })
                } else {
                    let prefix6 = sender_key_prefix
                        .as_deref()
                        .and_then(|p| <[u8; 6]>::try_from(p).ok())
                        .or_else(|| {
                            contact_pk
                                .as_deref()
                                .and_then(|pk| pk.get(..6))
                                .and_then(|s| <[u8; 6]>::try_from(s).ok())
                        });
                    prefix6.map(|p| direct_message_dedup_key(&p, wire_sender_ts, text_type, &text))
                };
                let base_dk = canonical_dk.unwrap_or_else(|| {
                    fallback_incoming_message_dedup_key(
                        rid,
                        cid,
                        ch_id,
                        wire_sender_ts,
                        text_type,
                        sender_key_prefix.as_deref(),
                        sender_node_name.as_deref(),
                        &text,
                        media_blob.as_deref(),
                    )
                });
                if used_dks.insert((rid, base_dk.clone())) {
                    base_dk
                } else {
                    let mut cand = format!("{base_dk}#{}", format_uuid_upper(&id));
                    while !used_dks.insert((rid, cand.clone())) {
                        let fresh = new_uuid_v4()?;
                        cand = format!("{base_dk}#{}", format_uuid_upper(&fresh));
                    }
                    cand
                }
            };
            out.push((id, final_dk));
        }
        out
    };
    let mut upd = tx.prepare("UPDATE messages SET deduplication_key = ?2 WHERE id = ?1;")?;
    for (id, dk) in updates {
        check_cancel(cancel)?;
        upd.execute(params![&id[..], dk.as_str()])?;
    }
    Ok(())
}

fn lift_legacy_reaction_carriers_tx(
    tx: &Transaction<'_>,
    cancel: &AtomicBool,
) -> Result<HashSet<UuidBytes>, StorageError> {
    struct CarrierRow {
        id: UuidBytes,
        radio_id: UuidBytes,
        contact_id: Option<UuidBytes>,
        channel_index: Option<u8>,
        target_message_id: UuidBytes,
        text: String,
        created_at_ms: i64,
        direction: i64,
        status: String,
        failure_seen: bool,
        reaction_sender_name: Option<String>,
        sender_node_name: Option<String>,
        radio_node_name: Option<String>,
    }
    let carriers: Vec<CarrierRow> = {
        let mut sel = tx.prepare(
            "SELECT rc.id, rc.radio_id, rc.contact_id, rc.channel_index, rc.target_message_id,
                    rc.text, rc.created_at_ms, rc.direction_raw_value, rc.status,
                    rc.failure_seen, rc.reaction_sender_name, rc.sender_node_name, r.node_name
             FROM _mig_reaction_carriers rc
             INNER JOIN radios r ON r.radio_id = rc.radio_id
             INNER JOIN messages m ON m.id = rc.target_message_id AND m.radio_id = rc.radio_id
             WHERE rc.channel_index IS NULL
                OR EXISTS (
                    SELECT 1 FROM _mig_channel_slots cs
                    WHERE cs.radio_id = rc.radio_id AND cs.slot_index = rc.channel_index
                )
             ORDER BY rc.rowid ASC;",
        )?;
        let mut rows = sel.query([])?;
        let mut out = Vec::new();
        while let Some(r) = rows.next()? {
            check_cancel(cancel)?;
            out.push(CarrierRow {
                id: blob_uuid(r, 0)?,
                radio_id: blob_uuid(r, 1)?,
                contact_id: opt_blob_uuid(r, 2)?,
                channel_index: r.get::<_, Option<i64>>(3)?.map(|v| v as u8),
                target_message_id: blob_uuid(r, 4)?,
                text: r.get(5)?,
                created_at_ms: r.get(6)?,
                direction: r.get(7)?,
                status: r.get(8)?,
                failure_seen: r.get(9)?,
                reaction_sender_name: r.get(10)?,
                sender_node_name: r.get(11)?,
                radio_node_name: r.get(12)?,
            });
        }
        out
    };
    let mut affected = HashSet::new();
    for c in carriers {
        check_cancel(cancel)?;
        let Some((emoji, mhash)) =
            parse_legacy_reaction_carrier_text(&c.text, c.channel_index.is_none())
        else {
            continue;
        };
        let sender = c
            .reaction_sender_name
            .as_deref()
            .filter(|s| !s.is_empty())
            .or_else(|| c.sender_node_name.as_deref().filter(|s| !s.is_empty()))
            .or_else(|| c.radio_node_name.as_deref().filter(|s| !s.is_empty()))
            .unwrap_or("");
        let carrier_status =
            MessageStatus::from_sql(c.direction, c.channel_index.is_some(), &c.status)?;
        let (status, failure_seen) =
            map_legacy_carrier_status(c.direction, carrier_status, c.failure_seen);
        if upsert_migrated_reaction_tx(
            tx,
            c.id,
            c.target_message_id,
            &emoji,
            sender,
            &mhash,
            &c.text,
            c.created_at_ms,
            c.contact_id,
            c.radio_id,
            status,
            failure_seen,
        )? {
            affected.insert(c.target_message_id);
        }
    }
    Ok(affected)
}

fn resolve_migrated_pending_sends_tx(
    tx: &Transaction<'_>,
    cancel: &AtomicBool,
) -> Result<(), StorageError> {
    struct StagedPendingSend {
        id: UuidBytes,
        radio_id: UuidBytes,
        target_id: UuidBytes,
        kind_raw_value: i64,
        contact_id: Option<UuidBytes>,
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
            "SELECT id, radio_id, target_id, kind_raw_value, contact_id, channel_index,
                    is_resend, is_single_attempt, message_text, message_timestamp,
                    local_node_name, sequence, enqueued_at_ms, attempt_count, next_wire_attempt,
                    ack_codes, ack_sent_at_ms, ack_deadline_ms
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
                target_id: blob_uuid(r, 2)?,
                kind_raw_value: r.get(3)?,
                contact_id: opt_blob_uuid(r, 4)?,
                channel_index: r.get::<_, Option<i64>>(5)?.map(|v| v as u8),
                is_resend: r.get(6)?,
                is_single_attempt: r.get(7)?,
                message_text: r.get(8)?,
                message_timestamp: r.get(9)?,
                local_node_name: r.get(10)?,
                sequence: r.get(11)?,
                enqueued_at_ms: r.get(12)?,
                attempt_count: r.get(13)?,
                next_wire_attempt: r.get(14)?,
                ack_codes: r.get(15)?,
                ack_sent_at_ms: r.get(16)?,
                ack_deadline_ms: r.get(17)?,
            });
        }
        out
    };
    let mut find_slot = tx.prepare(
        "SELECT channel_id FROM _mig_channel_slots WHERE radio_id = ?1 AND slot_index = ?2 LIMIT 1;",
    )?;
    let mut contact_exists = tx.prepare("SELECT EXISTS(SELECT 1 FROM contacts WHERE id = ?1);")?;
    let mut is_reaction =
        tx.prepare("SELECT EXISTS(SELECT 1 FROM reactions WHERE id = ?1 AND radio_id = ?2);")?;
    let mut is_room_msg = tx.prepare(
        "SELECT EXISTS(
             SELECT 1 FROM room_messages rm
             INNER JOIN room_memberships m ON m.id = rm.room_membership_id
             WHERE rm.id = ?1 AND m.radio_id = ?2
         );",
    )?;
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
        let (dest_contact, dest_channel) = if ps.kind_raw_value == 1 {
            let Some(slot_idx) = ps.channel_index else {
                continue;
            };
            let Some(ch_id) = find_slot
                .query_row(params![&ps.radio_id[..], slot_idx], |r| blob_uuid(r, 0))
                .optional()?
            else {
                continue;
            };
            (None, Some(ch_id))
        } else {
            let valid_cid = match ps.contact_id {
                Some(cid) if contact_exists.query_row([&cid[..]], |r| r.get::<_, bool>(0))? => {
                    Some(cid)
                }
                _ => None,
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
        let target = if is_reaction
            .query_row(params![&ps.target_id[..], &ps.radio_id[..]], |r| {
                r.get::<_, bool>(0)
            })? {
            (dest_contact.is_some() ^ dest_channel.is_some()).then_some(ResolvedPendingTarget {
                kind: "reaction_send",
                message_id: None,
                reaction_id: Some(ps.target_id),
                room_message_id: None,
                contact_id: dest_contact,
                channel_id: dest_channel,
            })
        } else if is_room_msg.query_row(params![&ps.target_id[..], &ps.radio_id[..]], |r| {
            r.get::<_, bool>(0)
        })? {
            Some(ResolvedPendingTarget {
                kind: "room_post_send",
                message_id: None,
                reaction_id: None,
                room_message_id: Some(ps.target_id),
                contact_id: None,
                channel_id: None,
            })
        } else if let Some(payload_kind_raw) = find_msg_kind
            .query_row(params![&ps.target_id[..], &ps.radio_id[..]], |r| {
                r.get::<_, String>(0)
            })
            .optional()?
        {
            let payload_kind = MessagePayloadKind::from_sql_str(&payload_kind_raw)?;
            if payload_kind != MessagePayloadKind::Text {
                dest_channel.map(|ch_id| ResolvedPendingTarget {
                    kind: "datagram_send",
                    message_id: Some(ps.target_id),
                    reaction_id: None,
                    room_message_id: None,
                    contact_id: None,
                    channel_id: Some(ch_id),
                })
            } else if dest_contact.is_some() ^ dest_channel.is_some() {
                Some(ResolvedPendingTarget {
                    kind: "text_send",
                    message_id: Some(ps.target_id),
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
            &ps.radio_id[..],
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
    for (kind_raw, mode, fixed_keys_json) in entries {
        let kind = TextRulesKind::from_wire_str(&kind_raw)
            .ok_or(StorageError::InvalidData("unknown text_rules kind"))?;
        let selection = match mode.as_str() {
            "off" => TextRulesSelection::Off,
            "all" => TextRulesSelection::All,
            "fixed" => {
                let raw_keys: Vec<TextRulesKeyMigrationEntry> =
                    serde_json::from_str(&fixed_keys_json)?;
                let keys: BTreeSet<TextRulesKey> = raw_keys
                    .into_iter()
                    .map(|k| TextRulesKey {
                        radio_id: k.radio_id,
                        conversation_id: k.conversation_id,
                    })
                    .collect();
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

    let remaining_msgs: Vec<UuidBytes> = {
        let mut sel = tx.prepare(
            "SELECT id FROM messages
             WHERE admitted_seq = 0
             ORDER BY sort_date_ms ASC, timestamp ASC, created_at_ms ASC, id ASC;",
        )?;
        let mut rows = sel.query([])?;
        let mut out = Vec::new();
        while let Some(r) = rows.next()? {
            out.push(blob_uuid(r, 0)?);
        }
        out
    };
    for mid in remaining_msgs {
        check_cancel(cancel)?;
        high_water += 1;
        upd_msg_seq.execute(params![&mid[..], high_water])?;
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
    use crate::db::create_all_tables;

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
}
