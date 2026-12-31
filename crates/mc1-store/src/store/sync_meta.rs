use crate::backup::dto::{ChannelDto, ContactDto, RoomMembershipDto};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::db::{
    SqliteStore, SyncEntityKind, blob_uuid, opt_blob_uuid, query_all, query_exists, query_opt,
};
use crate::error::StorageError;
use crate::store::SecretScope;
use mc1_codecs::format_uuid_upper;
use rusqlite::{Connection, OptionalExtension, Row, Transaction, params};
use sha2::{Digest, Sha256};
use std::time::{SystemTime, UNIX_EPOCH};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EntityTombstoneRow {
    pub entity_kind: SyncEntityKind,
    pub entity_id: UuidBytes,
    pub radio_id: Option<UuidBytes>,
    pub deleted_at_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SyncRecordMetaRow {
    pub entity_kind: SyncEntityKind,
    pub entity_id: UuidBytes,
    pub remote_record_name: Option<String>,
    pub dirty: bool,
    pub local_change_seq: i64,
    pub remote_change_tag: Option<String>,
    pub system_fields: Option<Vec<u8>>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PendingRouteRestoreRow {
    pub radio_id: UuidBytes,
    pub public_key: [u8; 32],
    pub out_path_length: u8,
    pub out_path: Vec<u8>,
    pub created_at_ms: i64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PendingSecretOpKind {
    Save,
    Delete,
}

impl PendingSecretOpKind {
    pub const fn as_sql_str(self) -> &'static str {
        match self {
            Self::Save => "save",
            Self::Delete => "delete",
        }
    }

    pub fn from_sql_str(raw: &str) -> Result<Self, StorageError> {
        match raw {
            "save" => Ok(Self::Save),
            "delete" => Ok(Self::Delete),
            _ => Err(StorageError::InvalidData(
                "unknown local_pending_secret_ops op_kind",
            )),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PendingSecretOpRow {
    pub id: i64,
    pub op_kind: PendingSecretOpKind,
    pub scope: SecretScope,
    pub public_key: [u8; 32],
    pub secret_utf8: Option<Vec<u8>>,
    pub created_at_ms: i64,
}

pub(crate) fn wall_clock_now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .ok()
        .and_then(|d| i64::try_from(d.as_millis()).ok())
        .unwrap_or(1)
        .max(1)
}

pub(crate) fn sha256_bytes(data: &[u8]) -> [u8; 32] {
    let digest = Sha256::digest(data);
    let mut out = [0u8; 32];
    out.copy_from_slice(&digest);
    out
}

pub(crate) fn upsert_media_blob_tx(
    tx: &Transaction<'_>,
    media_kind: &'static str,
    created_at_ms: i64,
    data: &[u8],
) -> Result<[u8; 32], StorageError> {
    let sha = sha256_bytes(data);
    let byte_len = i64::try_from(data.len()).unwrap_or(i64::MAX);
    tx.execute(
        "INSERT OR IGNORE INTO media_blobs (sha256, media_kind, byte_len, created_at_ms, data)
         VALUES (?1, ?2, ?3, ?4, ?5);",
        params![&sha[..], media_kind, byte_len, created_at_ms, data],
    )?;
    Ok(sha)
}

pub(crate) fn record_tombstone_tx(
    tx: &Transaction<'_>,
    kind: SyncEntityKind,
    entity_id: &[u8],
    radio_id: Option<&UuidBytes>,
    deleted_at_ms: i64,
) -> Result<(), StorageError> {
    let ts = if deleted_at_ms > 0 {
        deleted_at_ms
    } else {
        wall_clock_now_ms()
    };
    tx.execute(
        "INSERT INTO entity_tombstones (entity_kind, entity_id, radio_id, deleted_at_ms)
         VALUES (?1, ?2, ?3, ?4)
         ON CONFLICT(entity_kind, entity_id) DO UPDATE SET
             radio_id = COALESCE(excluded.radio_id, entity_tombstones.radio_id),
             deleted_at_ms = MAX(entity_tombstones.deleted_at_ms, excluded.deleted_at_ms);",
        params![kind.table_name(), entity_id, radio_id.map(|r| &r[..]), ts,],
    )?;
    tx.execute(
        "DELETE FROM sync_record_meta WHERE entity_kind = ?1 AND entity_id = ?2;",
        params![kind.table_name(), entity_id],
    )?;
    Ok(())
}

pub(crate) fn clear_tombstone_tx(
    tx: &Transaction<'_>,
    kind: SyncEntityKind,
    entity_id: &[u8],
) -> Result<(), StorageError> {
    tx.execute(
        "DELETE FROM entity_tombstones WHERE entity_kind = ?1 AND entity_id = ?2;",
        params![kind.table_name(), entity_id],
    )?;
    Ok(())
}

pub(crate) fn tombstone_deleted_at_ms_conn(
    conn: &Connection,
    kind: SyncEntityKind,
    entity_id: &[u8],
) -> Result<Option<i64>, StorageError> {
    Ok(conn
        .query_row(
            "SELECT deleted_at_ms FROM entity_tombstones WHERE entity_kind = ?1 AND entity_id = ?2 LIMIT 1;",
            params![kind.table_name(), entity_id],
            |r| r.get(0),
        )
        .optional()?)
}

pub(crate) fn is_tombstoned_conn(
    conn: &Connection,
    kind: SyncEntityKind,
    entity_id: &[u8],
) -> Result<bool, StorageError> {
    query_exists(
        conn,
        "SELECT EXISTS(SELECT 1 FROM entity_tombstones WHERE entity_kind = ?1 AND entity_id = ?2);",
        params![kind.table_name(), entity_id],
    )
}

pub(crate) fn is_suppressed_by_tombstone_conn(
    conn: &Connection,
    kind: SyncEntityKind,
    entity_id: &[u8],
    candidate_updated_at_ms: i64,
) -> Result<bool, StorageError> {
    let Some(deleted_at_ms) = tombstone_deleted_at_ms_conn(conn, kind, entity_id)? else {
        return Ok(false);
    };
    Ok(candidate_updated_at_ms <= deleted_at_ms)
}

pub(crate) fn mark_sync_dirty_tx(
    tx: &Transaction<'_>,
    kind: SyncEntityKind,
    entity_id: &[u8],
) -> Result<(), StorageError> {
    let seq = crate::store::next_admitted_seq_tx(tx)?;
    tx.execute(
        "INSERT INTO sync_record_meta (entity_kind, entity_id, dirty, local_change_seq)
         VALUES (?1, ?2, 1, ?3)
         ON CONFLICT(entity_kind, entity_id) DO UPDATE SET
             dirty = 1,
             local_change_seq = excluded.local_change_seq;",
        params![kind.table_name(), entity_id, seq],
    )?;
    Ok(())
}

fn secret_scope_to_sql(scope: SecretScope) -> &'static str {
    match scope {
        SecretScope::RoomMember => "room_member",
        SecretScope::RemoteAdmin => "remote_admin",
    }
}

fn secret_scope_from_sql(raw: &str) -> Result<SecretScope, StorageError> {
    match raw {
        "room_member" => Ok(SecretScope::RoomMember),
        "remote_admin" => Ok(SecretScope::RemoteAdmin),
        _ => Err(StorageError::InvalidData("unknown secret scope")),
    }
}

fn map_tombstone_row(r: &Row<'_>) -> Result<EntityTombstoneRow, StorageError> {
    let kind_raw: String = r.get(0)?;
    let entity_kind = SyncEntityKind::from_table_name(&kind_raw).ok_or(
        StorageError::InvalidData("unknown entity_tombstones entity_kind"),
    )?;
    Ok(EntityTombstoneRow {
        entity_kind,
        entity_id: blob_uuid(r, 1)?,
        radio_id: opt_blob_uuid(r, 2)?,
        deleted_at_ms: r.get(3)?,
    })
}

fn map_sync_meta_row(r: &Row<'_>) -> Result<SyncRecordMetaRow, StorageError> {
    let kind_raw: String = r.get(0)?;
    let entity_kind = SyncEntityKind::from_table_name(&kind_raw).ok_or(
        StorageError::InvalidData("unknown sync_record_meta entity_kind"),
    )?;
    let dirty_raw: i64 = r.get(3)?;
    Ok(SyncRecordMetaRow {
        entity_kind,
        entity_id: blob_uuid(r, 1)?,
        remote_record_name: r.get(2)?,
        dirty: dirty_raw != 0,
        local_change_seq: r.get(4)?,
        remote_change_tag: r.get(5)?,
        system_fields: r.get(6)?,
    })
}

impl SqliteStore {
    pub fn fetch_entity_tombstones(&self) -> Result<Vec<EntityTombstoneRow>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                "SELECT entity_kind, entity_id, radio_id, deleted_at_ms
                 FROM entity_tombstones
                 WHERE LENGTH(entity_id) = 16
                 ORDER BY deleted_at_ms ASC, entity_kind ASC, entity_id ASC;",
                [],
                map_tombstone_row,
            )
        })
    }

    pub fn has_entity_tombstone(
        &self,
        kind: SyncEntityKind,
        entity_id: &[u8],
    ) -> Result<bool, StorageError> {
        self.with_read(|conn| is_tombstoned_conn(conn, kind, entity_id))
    }

    pub fn record_entity_tombstone(
        &self,
        kind: SyncEntityKind,
        entity_id: &[u8],
        radio_id: Option<UuidBytes>,
        deleted_at_ms: i64,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            record_tombstone_tx(tx, kind, entity_id, radio_id.as_ref(), deleted_at_ms)
        })
    }

    pub fn ensure_sync_remote_record_name(
        &self,
        kind: SyncEntityKind,
        entity_id: UuidBytes,
    ) -> Result<String, StorageError> {
        self.with_write_tx(|tx| {
            if let Some(existing) = tx
                .query_row(
                    "SELECT remote_record_name FROM sync_record_meta
                     WHERE entity_kind = ?1 AND entity_id = ?2 AND remote_record_name IS NOT NULL
                     LIMIT 1;",
                    params![kind.table_name(), &entity_id[..]],
                    |r| r.get::<_, String>(0),
                )
                .optional()?
            {
                return Ok(existing);
            }
            let random_name = format_uuid_upper(&new_uuid_v4()?);
            let seq = crate::store::next_admitted_seq_tx(tx)?;
            tx.execute(
                "INSERT INTO sync_record_meta (entity_kind, entity_id, remote_record_name, dirty, local_change_seq)
                 VALUES (?1, ?2, ?3, 1, ?4)
                 ON CONFLICT(entity_kind, entity_id) DO UPDATE SET
                     remote_record_name = COALESCE(sync_record_meta.remote_record_name, excluded.remote_record_name);",
                params![kind.table_name(), &entity_id[..], &random_name, seq],
            )?;
            Ok(tx.query_row(
                "SELECT remote_record_name FROM sync_record_meta WHERE entity_kind = ?1 AND entity_id = ?2;",
                params![kind.table_name(), &entity_id[..]],
                |r| r.get(0),
            )?)
        })
    }

    pub fn upsert_sync_record_meta(
        &self,
        kind: SyncEntityKind,
        entity_id: UuidBytes,
        remote_record_name: Option<&str>,
        dirty: bool,
        remote_change_tag: Option<&str>,
        system_fields: Option<&[u8]>,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            let seq = crate::store::next_admitted_seq_tx(tx)?;
            tx.execute(
                "INSERT INTO sync_record_meta (
                    entity_kind, entity_id, remote_record_name, dirty, local_change_seq, remote_change_tag, system_fields
                 ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)
                 ON CONFLICT(entity_kind, entity_id) DO UPDATE SET
                     remote_record_name = COALESCE(excluded.remote_record_name, sync_record_meta.remote_record_name),
                     dirty = excluded.dirty,
                     local_change_seq = CASE WHEN excluded.dirty != 0 THEN excluded.local_change_seq ELSE sync_record_meta.local_change_seq END,
                     remote_change_tag = COALESCE(excluded.remote_change_tag, sync_record_meta.remote_change_tag),
                     system_fields = COALESCE(excluded.system_fields, sync_record_meta.system_fields);",
                params![
                    kind.table_name(),
                    &entity_id[..],
                    remote_record_name,
                    i64::from(dirty),
                    seq,
                    remote_change_tag,
                    system_fields,
                ],
            )?;
            Ok(())
        })
    }

    pub fn fetch_sync_record_meta(
        &self,
        kind: SyncEntityKind,
        entity_id: UuidBytes,
    ) -> Result<Option<SyncRecordMetaRow>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                "SELECT entity_kind, entity_id, remote_record_name, dirty, local_change_seq, remote_change_tag, system_fields
                 FROM sync_record_meta
                 WHERE entity_kind = ?1 AND entity_id = ?2 LIMIT 1;",
                params![kind.table_name(), &entity_id[..]],
                map_sync_meta_row,
            )
        })
    }

    pub fn set_user_preference_json(
        &self,
        key: &str,
        value_json: &str,
        updated_at_ms: i64,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO user_preferences (key, value_json, updated_at_ms)
                 VALUES (?1, ?2, ?3)
                 ON CONFLICT(key) DO UPDATE SET
                     value_json = CASE WHEN excluded.updated_at_ms >= user_preferences.updated_at_ms THEN excluded.value_json ELSE user_preferences.value_json END,
                     updated_at_ms = MAX(user_preferences.updated_at_ms, excluded.updated_at_ms);",
                params![key, value_json, updated_at_ms],
            )?;
            Ok(())
        })
    }

    pub fn fetch_user_preference_json(
        &self,
        key: &str,
    ) -> Result<Option<(String, i64)>, StorageError> {
        self.with_read(|conn| {
            Ok(conn
                .query_row(
                    "SELECT value_json, updated_at_ms FROM user_preferences WHERE key = ?1 LIMIT 1;",
                    [key],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )
                .optional()?)
        })
    }

    pub fn save_pending_route_restore(
        &self,
        row: &PendingRouteRestoreRow,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            tx.execute(
                "INSERT OR IGNORE INTO local_pending_route_restores (
                    radio_id, public_key, out_path_length, out_path, created_at_ms
                 ) VALUES (?1, ?2, ?3, ?4, ?5);",
                params![
                    &row.radio_id[..],
                    &row.public_key[..],
                    i64::from(row.out_path_length),
                    &row.out_path,
                    row.created_at_ms,
                ],
            )?;
            Ok(())
        })
    }

    pub fn fetch_pending_route_restores(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<PendingRouteRestoreRow>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                "SELECT radio_id, public_key, out_path_length, out_path, created_at_ms
                 FROM local_pending_route_restores
                 WHERE radio_id = ?1
                 ORDER BY created_at_ms ASC, public_key ASC;",
                [&radio_id[..]],
                |r| {
                    let pk_vec: Vec<u8> = r.get(1)?;
                    let public_key: [u8; 32] = pk_vec.try_into().map_err(|_| {
                        StorageError::InvalidData("invalid route restore public_key")
                    })?;
                    let out_len: i64 = r.get(2)?;
                    Ok(PendingRouteRestoreRow {
                        radio_id: blob_uuid(r, 0)?,
                        public_key,
                        out_path_length: (out_len as i8) as u8,
                        out_path: r.get(3)?,
                        created_at_ms: r.get(4)?,
                    })
                },
            )
        })
    }

    pub fn delete_pending_route_restore(
        &self,
        radio_id: UuidBytes,
        public_key: &[u8; 32],
    ) -> Result<bool, StorageError> {
        Ok(self.exec_write(
            "DELETE FROM local_pending_route_restores WHERE radio_id = ?1 AND public_key = ?2;",
            params![&radio_id[..], &public_key[..]],
        )? > 0)
    }

    pub fn enqueue_pending_secret_op(
        &self,
        op_kind: PendingSecretOpKind,
        scope: SecretScope,
        public_key: &[u8; 32],
        secret_utf8: Option<&[u8]>,
        created_at_ms: i64,
    ) -> Result<i64, StorageError> {
        self.with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO local_pending_secret_ops (op_kind, scope, public_key, secret_utf8, created_at_ms)
                 VALUES (?1, ?2, ?3, ?4, ?5);",
                params![
                    op_kind.as_sql_str(),
                    secret_scope_to_sql(scope),
                    &public_key[..],
                    secret_utf8,
                    created_at_ms,
                ],
            )?;
            Ok(tx.last_insert_rowid())
        })
    }

    pub fn fetch_pending_secret_ops(&self) -> Result<Vec<PendingSecretOpRow>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                "SELECT id, op_kind, scope, public_key, secret_utf8, created_at_ms
                 FROM local_pending_secret_ops
                 ORDER BY id ASC;",
                [],
                |r| {
                    let op_raw: String = r.get(1)?;
                    let scope_raw: String = r.get(2)?;
                    let pk_vec: Vec<u8> = r.get(3)?;
                    let public_key: [u8; 32] = pk_vec.try_into().map_err(|_| {
                        StorageError::InvalidData("invalid pending secret public_key")
                    })?;
                    Ok(PendingSecretOpRow {
                        id: r.get(0)?,
                        op_kind: PendingSecretOpKind::from_sql_str(&op_raw)?,
                        scope: secret_scope_from_sql(&scope_raw)?,
                        public_key,
                        secret_utf8: r.get(4)?,
                        created_at_ms: r.get(5)?,
                    })
                },
            )
        })
    }

    pub fn delete_pending_secret_op(&self, id: i64) -> Result<bool, StorageError> {
        Ok(self.exec_write("DELETE FROM local_pending_secret_ops WHERE id = ?1;", [id])? > 0)
    }

    pub fn fetch_known_secret_keys(&self) -> Result<Vec<(SecretScope, [u8; 32])>, StorageError> {
        self.with_read_tx(|tx| {
            let mut keys = std::collections::BTreeSet::new();
            for pk_vec in query_all(
                tx,
                "SELECT DISTINCT public_key FROM room_memberships WHERE LENGTH(public_key) = 32;",
                [],
                |r| Ok(r.get::<_, Vec<u8>>(0)?),
            )? {
                if let Ok(pk) = <[u8; 32]>::try_from(pk_vec) {
                    keys.insert((SecretScope::RoomMember, pk));
                    keys.insert((SecretScope::RemoteAdmin, pk));
                }
            }
            for pk_vec in query_all(
                tx,
                "SELECT DISTINCT public_key FROM remote_admin_targets WHERE LENGTH(public_key) = 32;",
                [],
                |r| Ok(r.get::<_, Vec<u8>>(0)?),
            )? {
                if let Ok(pk) = <[u8; 32]>::try_from(pk_vec) {
                    keys.insert((SecretScope::RemoteAdmin, pk));
                }
            }
            for (pk_vec, type_raw) in query_all(
                tx,
                "SELECT DISTINCT public_key, type_raw_value FROM contacts WHERE LENGTH(public_key) = 32 AND type_raw_value IN (2, 3, 4);",
                [],
                |r| Ok((r.get::<_, Vec<u8>>(0)?, r.get::<_, u8>(1)?)),
            )? {
                if let Ok(pk) = <[u8; 32]>::try_from(pk_vec) {
                    keys.insert((SecretScope::RemoteAdmin, pk));
                    if type_raw == 3 {
                        keys.insert((SecretScope::RoomMember, pk));
                    }
                }
            }
            Ok(keys.into_iter().collect())
        })
    }

    pub fn resolve_legacy_contact_read_watermark(
        &self,
        contact: &ContactDto,
    ) -> Result<Option<i64>, StorageError> {
        let Some(wm_ms) = contact.last_read_sort_date_ms else {
            return Ok(None);
        };
        self.with_read(|conn| {
            if let Some(mid) = contact.last_read_message_id
                && let Some(seq) = conn
                    .query_row(
                        "SELECT admitted_seq FROM messages WHERE id = ?1 LIMIT 1;",
                        [&mid[..]],
                        |r| r.get::<_, i64>(0),
                    )
                    .optional()?
            {
                return Ok(Some(seq));
            }
            let max_seq: Option<i64> = conn.query_row(
                "SELECT MAX(admitted_seq) FROM messages
                 WHERE contact_id = ?1 AND channel_id IS NULL
                   AND (sort_date_ms < ?2 OR (sort_date_ms = ?2 AND (?3 IS NULL OR id <= ?3)));",
                params![
                    &contact.id[..],
                    wm_ms,
                    contact.last_read_message_id.as_ref().map(|id| &id[..]),
                ],
                |r| r.get(0),
            )?;
            Ok(max_seq.or(Some(wm_ms)))
        })
    }

    pub fn resolve_legacy_channel_read_watermark(
        &self,
        channel: &ChannelDto,
    ) -> Result<Option<i64>, StorageError> {
        let Some(wm_ms) = channel.last_read_sort_date_ms else {
            return Ok(None);
        };
        self.with_read(|conn| {
            if let Some(mid) = channel.last_read_message_id
                && let Some(seq) = conn
                    .query_row(
                        "SELECT admitted_seq FROM messages WHERE id = ?1 LIMIT 1;",
                        [&mid[..]],
                        |r| r.get::<_, i64>(0),
                    )
                    .optional()?
            {
                return Ok(Some(seq));
            }
            let max_seq: Option<i64> = conn.query_row(
                "SELECT MAX(admitted_seq) FROM messages
                 WHERE channel_id = ?1 AND +radio_id = ?2
                   AND (sort_date_ms < ?3 OR (sort_date_ms = ?3 AND (?4 IS NULL OR id <= ?4)));",
                params![
                    &channel.id[..],
                    &channel.radio_id[..],
                    wm_ms,
                    channel.last_read_message_id.as_ref().map(|id| &id[..]),
                ],
                |r| r.get(0),
            )?;
            Ok(max_seq.or(Some(wm_ms)))
        })
    }

    pub fn resolve_legacy_room_read_watermark(
        &self,
        room: &RoomMembershipDto,
    ) -> Result<Option<i64>, StorageError> {
        let Some(wm_ms) = room.last_read_sort_date_ms else {
            return Ok(None);
        };
        self.with_read(|conn| {
            if let Some(mid) = room.last_read_message_id
                && let Some(seq) = conn
                    .query_row(
                        "SELECT admitted_seq FROM room_messages WHERE id = ?1 LIMIT 1;",
                        [&mid[..]],
                        |r| r.get::<_, i64>(0),
                    )
                    .optional()?
            {
                return Ok(Some(seq));
            }
            let max_seq: Option<i64> = conn.query_row(
                "SELECT MAX(admitted_seq) FROM room_messages
                 WHERE room_membership_id = ?1
                   AND ((CASE WHEN timestamp > 0 THEN timestamp * 1000 ELSE created_at_ms END) < ?2
                        OR ((CASE WHEN timestamp > 0 THEN timestamp * 1000 ELSE created_at_ms END) = ?2
                            AND (?3 IS NULL OR id <= ?3)));",
                params![
                    &room.id[..],
                    wm_ms,
                    room.last_read_message_id.as_ref().map(|id| &id[..]),
                ],
                |r| r.get(0),
            )?;
            Ok(max_seq.or(Some(wm_ms)))
        })
    }
}
