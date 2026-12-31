use crate::backup::dto::{ChannelDto, NOTIFICATION_LEVEL_ALL};
use crate::channel_slots::{
    ChannelBatchSyncPlan, ChannelKind, ChannelSlotUpsert, FloodScope, PersistedChannelSlot,
    RadioChannelSlotBinding, canonical_channel_secret,
};
use crate::codec::uuid_v4::UuidBytes;
use crate::codec::uuid_v5::derive_channel_id;
use crate::db::{SqliteStore, SyncEntityKind, opt_blob_uuid, query_all, query_opt};
use crate::error::StorageError;
use crate::store::blob_uuid;
use crate::store::diagnostics::DECRYPT_STATUS_NO_MATCHING_KEY;
use crate::store::sync_meta::{
    clear_tombstone_tx, mark_sync_dirty_tx, record_tombstone_tx, wall_clock_now_ms,
};
use mc1_codecs::{ChannelId, ChannelSlotIndex};
use meshcore::ChannelSecret;
use rusqlite::{Connection, OptionalExtension, Row, Transaction, params};

const CHANNEL_JOIN_SELECT_COLS: &str = "c.id, c.radio_id, c.name, c.secret, c.kind, c.last_message_date_ms, c.unread_count, c.unread_mention_count, c.notification_level, c.is_pinned, c.flood_scope, c.user_updated_at_ms, c.last_read_sort_date_ms, c.last_read_message_id, c.has_unread_reminder, MIN(rcs.slot_index)";

pub(crate) fn map_channel_row(row: &Row<'_>) -> Result<ChannelDto, StorageError> {
    let kind_raw: String = row.get(4)?;
    let kind = ChannelKind::from_sql_str(&kind_raw)?;
    let scope_raw: String = row.get(10)?;
    let flood_scope = FloodScope::from_sql_str(&scope_raw)?;
    let slot_index: Option<u8> = row.get(15)?;
    crate::db::row_dto!(row => ChannelDto {
        id: u 0, radio_id: u 1, name: g 2, secret: g 3, kind = kind,
        last_message_date_ms: g 5, unread_count: g 6, unread_mention_count: g 7,
        notification_level: g 8, is_pinned: g 9, flood_scope = flood_scope,
        user_updated_at_ms: g 11, last_read_sort_date_ms: g 12,
        last_read_message_id: ou 13, has_unread_reminder: g 14,
        slot_index = slot_index,
    })
}

pub(crate) fn delete_messages_for_channel_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    channel_id: &UuidBytes,
) -> Result<(), StorageError> {
    let now_ms = wall_clock_now_ms();
    let msg_ids = query_all(
        tx,
        "SELECT id FROM messages WHERE channel_id = ?1 AND radio_id = ?2;",
        params![&channel_id[..], &radio_id[..]],
        |r| Ok(blob_uuid(r, 0)?),
    )?;
    for mid in &msg_ids {
        record_tombstone_tx(tx, SyncEntityKind::Messages, mid, Some(radio_id), now_ms)?;
    }
    tx.execute(
        "DELETE FROM messages WHERE channel_id = ?1 AND radio_id = ?2;",
        params![&channel_id[..], &radio_id[..]],
    )?;
    Ok(())
}

fn fetch_channel_opt(
    store: &SqliteStore,
    where_clause: &str,
    order_clause: &str,
    params: impl rusqlite::Params,
) -> Result<Option<ChannelDto>, StorageError> {
    let sql = format!(
        "SELECT {CHANNEL_JOIN_SELECT_COLS}
         FROM channels c
         LEFT JOIN radio_channel_slots rcs
             ON rcs.radio_id = c.radio_id AND rcs.channel_id = c.id
         WHERE {where_clause}
         GROUP BY c.id
         {order_clause}
         LIMIT 1;"
    );
    store.with_read(|conn| query_opt(conn, &sql, params, map_channel_row))
}

pub(crate) fn fetch_channels_conn(
    conn: &Connection,
    radio_id: UuidBytes,
) -> Result<Vec<ChannelDto>, StorageError> {
    let sql = format!(
        "SELECT {CHANNEL_JOIN_SELECT_COLS}
         FROM channels c
         LEFT JOIN radio_channel_slots rcs
             ON rcs.radio_id = c.radio_id AND rcs.channel_id = c.id
         WHERE c.radio_id = ?1
         GROUP BY c.id
         ORDER BY
             CASE WHEN MIN(rcs.slot_index) IS NULL THEN 1 ELSE 0 END ASC,
             MIN(rcs.slot_index) ASC,
             c.last_message_date_ms DESC,
             c.name ASC,
             c.id ASC;"
    );
    query_all(conn, &sql, [&radio_id[..]], map_channel_row)
}

pub(crate) fn fetch_radio_channel_slots_conn(
    conn: &Connection,
    radio_id: UuidBytes,
) -> Result<Vec<RadioChannelSlotBinding>, StorageError> {
    query_all(
        conn,
        "SELECT slot_index, channel_id
         FROM radio_channel_slots
         WHERE radio_id = ?1
         ORDER BY slot_index ASC;",
        [&radio_id[..]],
        |r| {
            Ok(RadioChannelSlotBinding {
                slot_index: r.get(0)?,
                channel_id: blob_uuid(r, 1)?,
            })
        },
    )
}

impl SqliteStore {
    pub fn fetch_channels(&self, radio_id: UuidBytes) -> Result<Vec<ChannelDto>, StorageError> {
        self.with_read(|conn| fetch_channels_conn(conn, radio_id))
    }

    pub fn fetch_channel_by_index(
        &self,
        radio_id: UuidBytes,
        index: u8,
    ) -> Result<Option<ChannelDto>, StorageError> {
        fetch_channel_opt(
            self,
            "c.radio_id = ?1 AND EXISTS (
                SELECT 1 FROM radio_channel_slots rcs_hit
                WHERE rcs_hit.radio_id = c.radio_id
                  AND rcs_hit.channel_id = c.id
                  AND rcs_hit.slot_index = ?2
            )",
            "",
            params![&radio_id[..], index],
        )
    }

    pub fn fetch_channel_by_id(&self, id: UuidBytes) -> Result<Option<ChannelDto>, StorageError> {
        fetch_channel_opt(self, "c.id = ?1", "", [&id[..]])
    }

    pub fn fetch_channel_by_secret(
        &self,
        radio_id: UuidBytes,
        secret: &[u8],
    ) -> Result<Option<ChannelDto>, StorageError> {
        let canon = canonical_channel_secret(secret);
        fetch_channel_opt(
            self,
            "c.radio_id = ?1 AND c.canonical_secret = ?2",
            "",
            params![&radio_id[..], canon],
        )
    }

    pub fn fetch_radio_channel_slots(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<RadioChannelSlotBinding>, StorageError> {
        self.with_read(|conn| fetch_radio_channel_slots_conn(conn, radio_id))
    }

    pub fn fetch_channel_id_for_slot(
        &self,
        radio_id: UuidBytes,
        slot_index: u8,
    ) -> Result<Option<UuidBytes>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                "SELECT channel_id
                 FROM radio_channel_slots
                 WHERE radio_id = ?1 AND slot_index = ?2
                 LIMIT 1;",
                params![&radio_id[..], slot_index],
                |r| Ok(blob_uuid(r, 0)?),
            )
        })
    }

    pub fn fetch_slots_for_channel(
        &self,
        radio_id: UuidBytes,
        channel_id: UuidBytes,
    ) -> Result<Vec<u8>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                "SELECT slot_index
                 FROM radio_channel_slots
                 WHERE radio_id = ?1 AND channel_id = ?2
                 ORDER BY slot_index ASC;",
                params![&radio_id[..], &channel_id[..]],
                |r| Ok(r.get::<_, u8>(0)?),
            )
        })
    }
}

pub(crate) const FETCH_PERSISTED_CHANNEL_SLOTS_SQL: &str =
    "SELECT c.id, rcs.slot_index, c.name, c.secret
     FROM radio_channel_slots rcs
     INNER JOIN channels c ON c.id = rcs.channel_id
     WHERE rcs.radio_id = ?1
     ORDER BY rcs.slot_index ASC;";

fn map_persisted_channel_slot_row(row: &Row<'_>) -> Result<PersistedChannelSlot, StorageError> {
    let raw_secret: Vec<u8> = row.get(3)?;
    let secret = ChannelSecret::from_slice(&raw_secret)
        .map_err(|_| StorageError::InvalidData("invalid channel secret length"))?;
    Ok(PersistedChannelSlot {
        id: ChannelId(blob_uuid(row, 0)?),
        slot: ChannelSlotIndex(row.get(1)?),
        name: row.get(2)?,
        secret,
    })
}

fn fetch_persisted_channel_slots_conn(
    conn: &Connection,
    radio_id: &UuidBytes,
) -> Result<Vec<PersistedChannelSlot>, StorageError> {
    query_all(
        conn,
        FETCH_PERSISTED_CHANNEL_SLOTS_SQL,
        [&radio_id[..]],
        map_persisted_channel_slot_row,
    )
}

fn upsert_channel_by_secret_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    name: &str,
    secret: &[u8],
) -> Result<UuidBytes, StorageError> {
    let canon = canonical_channel_secret(secret);
    let kind = ChannelKind::classify(name, canon);
    let derived_id = derive_channel_id(radio_id, canon);
    let resolved_id: UuidBytes = tx.query_row(
        "INSERT INTO channels (
            id, radio_id, name, secret, canonical_secret, kind,
            last_message_date_ms, unread_count, unread_mention_count,
            notification_level, is_pinned, flood_scope, user_updated_at_ms
        ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, NULL, 0, 0, ?7, 0, 'inherit', 0)
        ON CONFLICT(radio_id, canonical_secret) DO UPDATE SET
            name = excluded.name,
            secret = excluded.secret,
            kind = excluded.kind
        RETURNING id;",
        params![
            &derived_id[..],
            &radio_id[..],
            name,
            canon,
            canon,
            kind.as_sql_str(),
            NOTIFICATION_LEVEL_ALL,
        ],
        |r| blob_uuid(r, 0),
    )?;
    clear_tombstone_tx(tx, SyncEntityKind::Channels, &resolved_id)?;
    mark_sync_dirty_tx(tx, SyncEntityKind::Channels, &resolved_id)?;
    Ok(resolved_id)
}

fn bind_radio_channel_slot_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    slot_index: u8,
    channel_id: &UuidBytes,
) -> Result<(), StorageError> {
    let now_ms = wall_clock_now_ms();
    tx.execute(
        "INSERT INTO radio_channel_slots (radio_id, slot_index, channel_id, updated_at_ms)
         VALUES (?1, ?2, ?3, ?4)
         ON CONFLICT(radio_id, slot_index) DO UPDATE SET
             channel_id = excluded.channel_id,
             updated_at_ms = MAX(radio_channel_slots.updated_at_ms, excluded.updated_at_ms);",
        params![&radio_id[..], slot_index, &channel_id[..], now_ms],
    )?;
    Ok(())
}

impl SqliteStore {
    pub fn fetch_persisted_channel_slots(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<PersistedChannelSlot>, StorageError> {
        self.with_read(|conn| fetch_persisted_channel_slots_conn(conn, &radio_id))
    }

    pub fn apply_channel_batch_sync_plan(
        &self,
        radio_id: UuidBytes,
        plan: &ChannelBatchSyncPlan,
    ) -> Result<Vec<PersistedChannelSlot>, StorageError> {
        self.with_write_tx(|tx| {
            for deletion in &plan.deletions {
                tx.execute(
                    "DELETE FROM radio_channel_slots WHERE radio_id = ?1 AND slot_index = ?2;",
                    params![&radio_id[..], deletion.slot.0],
                )?;
            }

            for upsert in &plan.upserts {
                match upsert {
                    ChannelSlotUpsert::InsertNew { slot, name, secret }
                    | ChannelSlotUpsert::ReassignExisting {
                        slot, name, secret, ..
                    } => {
                        let channel_id = upsert_channel_by_secret_tx(
                            tx,
                            &radio_id,
                            name,
                            secret.as_slice(),
                        )?;
                        bind_radio_channel_slot_tx(tx, &radio_id, slot.0, &channel_id)?;
                    }
                    ChannelSlotUpsert::UpdateSameSecret { id, slot, name } => {
                        let existing_secret: Option<Vec<u8>> = tx
                            .query_row(
                                "SELECT secret FROM channels WHERE id = ?1 AND radio_id = ?2 LIMIT 1;",
                                params![&id.0[..], &radio_id[..]],
                                |r| r.get(0),
                            )
                            .optional()?;
                        if let Some(secret_bytes) = existing_secret {
                            let canon = canonical_channel_secret(&secret_bytes);
                            let kind = ChannelKind::classify(name, canon);
                            tx.execute(
                                "UPDATE channels
                                 SET name = ?2, canonical_secret = COALESCE(canonical_secret, ?3), kind = ?4
                                 WHERE id = ?1 AND radio_id = ?5;",
                                params![&id.0[..], name, canon, kind.as_sql_str(), &radio_id[..]],
                            )?;
                            clear_tombstone_tx(tx, SyncEntityKind::Channels, &id.0)?;
                            mark_sync_dirty_tx(tx, SyncEntityKind::Channels, &id.0)?;
                            bind_radio_channel_slot_tx(tx, &radio_id, slot.0, &id.0)?;
                        }
                    }
                }
            }

            fetch_persisted_channel_slots_conn(tx, &radio_id)
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum UnassignedChannelFrame {
    Text {
        txt_type: u8,
        text: String,
        path_len: u8,
        snr_quarter_db: Option<i8>,
        sender_timestamp: u32,
    },
    GroupData {
        data_type: u16,
        payload_bytes: Vec<u8>,
        path_len: u8,
        snr_quarter_db: i8,
    },
}

impl UnassignedChannelFrame {
    pub fn snr(&self) -> Option<f64> {
        match *self {
            Self::Text { snr_quarter_db, .. } => snr_quarter_db.map(|v| f64::from(v) / 4.0),
            Self::GroupData { snr_quarter_db, .. } => Some(f64::from(snr_quarter_db) / 4.0),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UnassignedChannelMessage {
    pub radio_id: UuidBytes,
    pub slot_index: u8,
    pub arrival_seq: i64,
    pub received_at_ms: i64,
    pub frame: UnassignedChannelFrame,
}

const UNASSIGNED_CHANNEL_SELECT_SQL: &str = "SELECT radio_id, slot_index, arrival_seq, frame_kind, txt_type, data_type, text, payload_bytes, path_len, snr_quarter_db, sender_timestamp, received_at_ms
     FROM local_unassigned_channel_messages
     WHERE radio_id = ?1 AND slot_index = ?2
     ORDER BY arrival_seq ASC;";

fn map_unassigned_channel_message_row(
    row: &Row<'_>,
) -> Result<UnassignedChannelMessage, StorageError> {
    let frame_kind: String = row.get(3)?;
    let path_len: u8 = row.get(8)?;
    let snr_quarter_db: Option<i8> = row.get(9)?;
    let frame =
        match frame_kind.as_str() {
            "text" => UnassignedChannelFrame::Text {
                txt_type: row
                    .get::<_, Option<u8>>(4)?
                    .ok_or(StorageError::InvalidData("missing unassigned txt_type"))?,
                text: row
                    .get::<_, Option<String>>(6)?
                    .ok_or(StorageError::InvalidData("missing unassigned text"))?,
                path_len,
                snr_quarter_db,
                sender_timestamp: row.get::<_, Option<u32>>(10)?.ok_or(
                    StorageError::InvalidData("missing unassigned sender_timestamp"),
                )?,
            },
            "group_data" => UnassignedChannelFrame::GroupData {
                data_type: row
                    .get::<_, Option<u16>>(5)?
                    .ok_or(StorageError::InvalidData("missing unassigned data_type"))?,
                payload_bytes: row.get::<_, Option<Vec<u8>>>(7)?.ok_or(
                    StorageError::InvalidData("missing unassigned payload_bytes"),
                )?,
                path_len,
                snr_quarter_db: snr_quarter_db.ok_or(StorageError::InvalidData(
                    "missing unassigned snr_quarter_db",
                ))?,
            },
            _ => return Err(StorageError::InvalidData("unknown unassigned frame_kind")),
        };
    Ok(UnassignedChannelMessage {
        radio_id: blob_uuid(row, 0)?,
        slot_index: row.get(1)?,
        arrival_seq: row.get(2)?,
        received_at_ms: row.get(11)?,
        frame,
    })
}

impl SqliteStore {
    pub fn append_unassigned_channel_message(
        &self,
        radio_id: UuidBytes,
        slot_index: u8,
        received_at_ms: i64,
        frame: &UnassignedChannelFrame,
    ) -> Result<i64, StorageError> {
        self.with_write_tx(|tx| {
            let next_seq: i64 = tx.query_row(
                "SELECT COALESCE(MAX(arrival_seq), 0) + 1
                 FROM local_unassigned_channel_messages
                 WHERE radio_id = ?1 AND slot_index = ?2;",
                params![&radio_id[..], slot_index],
                |r| r.get(0),
            )?;
            match frame {
                UnassignedChannelFrame::Text {
                    txt_type,
                    text,
                    path_len,
                    snr_quarter_db,
                    sender_timestamp,
                } => {
                    tx.execute(
                        "INSERT INTO local_unassigned_channel_messages (
                            radio_id, slot_index, arrival_seq, frame_kind,
                            txt_type, data_type, text, payload_bytes,
                            path_len, snr_quarter_db, sender_timestamp, received_at_ms
                        ) VALUES (?1, ?2, ?3, 'text', ?4, NULL, ?5, NULL, ?6, ?7, ?8, ?9);",
                        params![
                            &radio_id[..],
                            slot_index,
                            next_seq,
                            txt_type,
                            text,
                            path_len,
                            snr_quarter_db,
                            sender_timestamp,
                            received_at_ms,
                        ],
                    )?;
                }
                UnassignedChannelFrame::GroupData {
                    data_type,
                    payload_bytes,
                    path_len,
                    snr_quarter_db,
                } => {
                    tx.execute(
                        "INSERT INTO local_unassigned_channel_messages (
                            radio_id, slot_index, arrival_seq, frame_kind,
                            txt_type, data_type, text, payload_bytes,
                            path_len, snr_quarter_db, sender_timestamp, received_at_ms
                        ) VALUES (?1, ?2, ?3, 'group_data', NULL, ?4, NULL, ?5, ?6, ?7, NULL, ?8);",
                        params![
                            &radio_id[..],
                            slot_index,
                            next_seq,
                            data_type,
                            payload_bytes,
                            path_len,
                            snr_quarter_db,
                            received_at_ms,
                        ],
                    )?;
                }
            }
            Ok(next_seq)
        })
    }

    pub fn fetch_unassigned_channel_messages(
        &self,
        radio_id: UuidBytes,
        slot_index: u8,
    ) -> Result<Vec<UnassignedChannelMessage>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                UNASSIGNED_CHANNEL_SELECT_SQL,
                params![&radio_id[..], slot_index],
                map_unassigned_channel_message_row,
            )
        })
    }

    pub fn drain_unassigned_channel_messages(
        &self,
        radio_id: UuidBytes,
        slot_index: u8,
    ) -> Result<Vec<UnassignedChannelMessage>, StorageError> {
        self.with_write_tx(|tx| {
            let rows = query_all(
                tx,
                UNASSIGNED_CHANNEL_SELECT_SQL,
                params![&radio_id[..], slot_index],
                map_unassigned_channel_message_row,
            )?;
            if !rows.is_empty() {
                tx.execute(
                    "DELETE FROM local_unassigned_channel_messages
                     WHERE radio_id = ?1 AND slot_index = ?2;",
                    params![&radio_id[..], slot_index],
                )?;
            }
            Ok(rows)
        })
    }

    pub fn clear_unassigned_channel_messages(
        &self,
        radio_id: UuidBytes,
        slot_index: u8,
    ) -> Result<usize, StorageError> {
        self.exec_write(
            "DELETE FROM local_unassigned_channel_messages WHERE radio_id = ?1 AND slot_index = ?2;",
            params![&radio_id[..], slot_index],
        )
    }

    pub fn fetch_unassigned_channel_slots(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<u8>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                "SELECT DISTINCT slot_index
                 FROM local_unassigned_channel_messages
                 WHERE radio_id = ?1
                 ORDER BY slot_index ASC;",
                [&radio_id[..]],
                |r| Ok(r.get::<_, u8>(0)?),
            )
        })
    }
}

impl SqliteStore {
    pub fn delete_channel(&self, channel_id: UuidBytes) -> Result<bool, StorageError> {
        self.with_write_tx(|tx| {
            let Some(radio_id) = tx
                .query_row(
                    "SELECT radio_id FROM channels WHERE id = ?1 LIMIT 1;",
                    [&channel_id[..]],
                    |r| blob_uuid(r, 0),
                )
                .optional()?
            else {
                return Ok(false);
            };
            let now_ms = wall_clock_now_ms();
            let msg_ids = query_all(
                tx,
                "SELECT id FROM messages WHERE channel_id = ?1;",
                [&channel_id[..]],
                |r| Ok(blob_uuid(r, 0)?),
            )?;
            for mid in &msg_ids {
                record_tombstone_tx(tx, SyncEntityKind::Messages, mid, Some(&radio_id), now_ms)?;
            }
            tx.execute(
                "DELETE FROM local_recently_blocked_messages
                 WHERE conversation_id = ?1 AND radio_id = ?2;",
                params![&channel_id[..], &radio_id[..]],
            )?;
            tx.execute(
                "UPDATE local_rx_log_entries
                 SET channel_id = NULL,
                     channel_name = NULL,
                     sender_timestamp = NULL,
                     decoded_text = NULL,
                     datagram_data_type = NULL,
                     datagram_data = NULL,
                     decrypt_status = ?2
                 WHERE channel_id = ?1;",
                params![&channel_id[..], DECRYPT_STATUS_NO_MATCHING_KEY],
            )?;
            let deleted = tx.execute("DELETE FROM channels WHERE id = ?1;", [&channel_id[..]])?;
            if deleted > 0 {
                record_tombstone_tx(
                    tx,
                    SyncEntityKind::Channels,
                    &channel_id,
                    Some(&radio_id),
                    now_ms,
                )?;
            }
            Ok(deleted > 0)
        })
    }

    pub fn clear_channel_conversation(
        &self,
        radio_id: UuidBytes,
        channel_id: UuidBytes,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            delete_messages_for_channel_tx(tx, &radio_id, &channel_id)?;
            tx.execute(
                "UPDATE channels
                 SET unread_count = 0,
                     unread_mention_count = 0,
                     last_read_sort_date_ms = NULL,
                     last_read_message_id = NULL,
                     has_unread_reminder = 0,
                     last_message_date_ms = NULL
                 WHERE id = ?1 AND radio_id = ?2;",
                params![&channel_id[..], &radio_id[..]],
            )?;
            Ok(())
        })
    }

    pub fn update_channel_last_message(
        &self,
        channel_id: UuidBytes,
        date_ms: Option<i64>,
    ) -> Result<(), StorageError> {
        let _ = self.exec_write(
            "UPDATE channels SET last_message_date_ms = ?2 WHERE id = ?1;",
            params![&channel_id[..], date_ms],
        )?;
        Ok(())
    }

    pub fn clear_channel_unread(&self, channel_id: UuidBytes) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            mark_channel_read_tx(tx, &channel_id)?;
            Ok(())
        })
    }

    pub fn update_channel_preferences(
        &self,
        channel_id: UuidBytes,
        is_pinned: Option<bool>,
        notification_level: Option<u8>,
        flood_scope: Option<&FloodScope>,
    ) -> Result<Option<ChannelDto>, StorageError> {
        if let Some(level) = notification_level
            && level > crate::backup::dto::NOTIFICATION_LEVEL_ALL
        {
            return Err(StorageError::InvalidData("invalid notification_level"));
        }
        self.with_write_tx(|tx| {
            let now_ms = wall_clock_now_ms();
            let mut changed = false;
            if let Some(pinned) = is_pinned {
                changed |= tx.execute(
                    "UPDATE channels SET is_pinned = ?2, user_updated_at_ms = MAX(user_updated_at_ms, ?3) WHERE id = ?1;",
                    params![&channel_id[..], i64::from(pinned), now_ms],
                )? > 0;
            }
            if let Some(level) = notification_level {
                changed |= tx.execute(
                    "UPDATE channels SET notification_level = ?2, user_updated_at_ms = MAX(user_updated_at_ms, ?3) WHERE id = ?1;",
                    params![&channel_id[..], level, now_ms],
                )? > 0;
            }
            if let Some(scope) = flood_scope {
                let encoded = scope.to_sql_string();
                changed |= tx.execute(
                    "UPDATE channels SET flood_scope = ?2, user_updated_at_ms = MAX(user_updated_at_ms, ?3) WHERE id = ?1;",
                    params![&channel_id[..], encoded, now_ms],
                )? > 0;
            }
            if changed {
                mark_sync_dirty_tx(tx, SyncEntityKind::Channels, &channel_id)?;
            }
            let sql = format!(
                "SELECT {CHANNEL_JOIN_SELECT_COLS}
                 FROM channels c
                 LEFT JOIN radio_channel_slots rcs
                     ON rcs.radio_id = c.radio_id AND rcs.channel_id = c.id
                 WHERE c.id = ?1
                 GROUP BY c.id
                 LIMIT 1;"
            );
            query_opt(tx, &sql, [&channel_id[..]], map_channel_row)
        })
    }

    pub fn set_channel_notification_level(
        &self,
        channel_id: UuidBytes,
        level: u8,
    ) -> Result<(), StorageError> {
        if level > NOTIFICATION_LEVEL_ALL {
            return Err(StorageError::InvalidData("invalid notification level"));
        }
        self.with_write_tx(|tx| {
            let now_ms = wall_clock_now_ms();
            let changed = tx.execute(
                "UPDATE channels SET notification_level = ?2, user_updated_at_ms = MAX(user_updated_at_ms, ?3) WHERE id = ?1;",
                params![&channel_id[..], level, now_ms],
            )?;
            if changed == 0 {
                return Err(StorageError::ChannelNotFound);
            }
            mark_sync_dirty_tx(tx, SyncEntityKind::Channels, &channel_id)
        })
    }

    pub fn set_channel_pinned(
        &self,
        channel_id: UuidBytes,
        is_pinned: bool,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            let now_ms = wall_clock_now_ms();
            let changed = tx.execute(
                "UPDATE channels SET is_pinned = ?2, user_updated_at_ms = MAX(user_updated_at_ms, ?3) WHERE id = ?1;",
                params![&channel_id[..], is_pinned, now_ms],
            )?;
            if changed == 0 {
                return Err(StorageError::ChannelNotFound);
            }
            mark_sync_dirty_tx(tx, SyncEntityKind::Channels, &channel_id)
        })
    }

    pub fn set_channel_flood_scope(
        &self,
        channel_id: UuidBytes,
        scope: FloodScope,
    ) -> Result<(), StorageError> {
        let encoded = scope.to_sql_string();
        self.with_write_tx(|tx| {
            let now_ms = wall_clock_now_ms();
            let changed = tx.execute(
                "UPDATE channels SET flood_scope = ?2, user_updated_at_ms = MAX(user_updated_at_ms, ?3) WHERE id = ?1;",
                params![&channel_id[..], encoded, now_ms],
            )?;
            if changed == 0 {
                return Err(StorageError::ChannelNotFound);
            }
            mark_sync_dirty_tx(tx, SyncEntityKind::Channels, &channel_id)
        })
    }
}

pub(crate) fn advance_read_watermark(
    cur_sort: Option<i64>,
    cur_id: Option<UuidBytes>,
    newest: Option<(i64, UuidBytes)>,
) -> (Option<i64>, Option<UuidBytes>) {
    match (cur_sort, newest) {
        (_, None) => (cur_sort, cur_id),
        (None, Some((ns, nid))) => (Some(ns), Some(nid)),
        (Some(cs), Some((ns, nid))) => {
            if ns > cs || (ns == cs && cur_id.is_none_or(|cid| nid > cid)) {
                (Some(ns), Some(nid))
            } else {
                (Some(cs), cur_id)
            }
        }
    }
}

pub(crate) fn mark_channel_read_tx(
    tx: &Transaction<'_>,
    channel_id: &UuidBytes,
) -> Result<usize, StorageError> {
    let Some((cur_sort, cur_id)) = tx
        .query_row(
            "SELECT last_read_sort_date_ms, last_read_message_id FROM channels WHERE id = ?1 LIMIT 1;",
            [&channel_id[..]],
            |r| Ok((r.get::<_, Option<i64>>(0)?, opt_blob_uuid(r, 1)?)),
        )
        .optional()?
    else {
        return Ok(0);
    };
    let newest: Option<(i64, UuidBytes)> = tx
        .query_row(
            "SELECT sort_date_ms, id FROM messages
             WHERE channel_id = ?1
             ORDER BY sort_date_ms DESC, id DESC
             LIMIT 1;",
            [&channel_id[..]],
            |r| Ok((r.get(0)?, blob_uuid(r, 1)?)),
        )
        .optional()?;
    let (next_sort, next_id) = advance_read_watermark(cur_sort, cur_id, newest);
    tx.execute(
        "UPDATE messages
         SET mention_seen = 1
         WHERE channel_id = ?1 AND contains_self_mention = 1 AND mention_seen = 0;",
        [&channel_id[..]],
    )?;
    let changed = tx.execute(
        "UPDATE channels
         SET unread_count = 0,
             unread_mention_count = 0,
             has_unread_reminder = 0,
             last_read_sort_date_ms = ?2,
             last_read_message_id = ?3
         WHERE id = ?1;",
        params![
            &channel_id[..],
            next_sort,
            next_id.as_ref().map(|id| &id[..]),
        ],
    )?;
    Ok(changed)
}

pub(crate) fn recompute_channel_conversation_stats_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    channel_id: &UuidBytes,
) -> Result<(), StorageError> {
    let Some((wm_sort, wm_id)) = tx
        .query_row(
            "SELECT last_read_sort_date_ms, last_read_message_id
             FROM channels WHERE id = ?1 AND radio_id = ?2 LIMIT 1;",
            params![&channel_id[..], &radio_id[..]],
            |r| Ok((r.get::<_, Option<i64>>(0)?, opt_blob_uuid(r, 1)?)),
        )
        .optional()?
    else {
        return Ok(());
    };

    let mut last_message_date_ms: Option<i64> = None;
    {
        let mut stmt = tx.prepare(
            "SELECT sort_date_ms, direction_raw_value, payload_kind, text
             FROM messages
             WHERE channel_id = ?1 AND radio_id = ?2
             ORDER BY sort_date_ms DESC, id DESC;",
        )?;
        let mut rows = stmt.query(params![&channel_id[..], &radio_id[..]])?;
        while let Some(r) = rows.next()? {
            let sort_ms: i64 = r.get(0)?;
            let dir: i64 = r.get(1)?;
            let kind: String = r.get(2)?;
            let text: String = r.get(3)?;
            if dir == 1 && kind == "text" && mc1_codecs::reactions::is_reaction_text(&text, false) {
                continue;
            }
            last_message_date_ms = Some(sort_ms);
            break;
        }
    }

    let mut unread_count = 0i64;
    let mut unread_mention_count = 0i64;
    let mut tally = |rows: &mut rusqlite::Rows<'_>| -> Result<(), StorageError> {
        while let Some(r) = rows.next()? {
            let kind: String = r.get(0)?;
            let text: String = r.get(1)?;
            let self_mention: i64 = r.get(2)?;
            let mention_seen: i64 = r.get(3)?;
            if !(kind == "text" && mc1_codecs::reactions::is_reaction_text(&text, false)) {
                unread_count += 1;
            }
            if self_mention != 0 && mention_seen == 0 {
                unread_mention_count += 1;
            }
        }
        Ok(())
    };
    match (wm_sort, wm_id) {
        (Some(ws), Some(wid)) => {
            let mut stmt = tx.prepare(
                "SELECT payload_kind, text, contains_self_mention, mention_seen
                 FROM messages
                 WHERE channel_id = ?1 AND radio_id = ?2 AND direction_raw_value = 0
                   AND (sort_date_ms > ?3 OR (sort_date_ms = ?3 AND id > ?4));",
            )?;
            let mut rows = stmt.query(params![&channel_id[..], &radio_id[..], ws, &wid[..]])?;
            tally(&mut rows)?;
        }
        (Some(ws), None) => {
            let mut stmt = tx.prepare(
                "SELECT payload_kind, text, contains_self_mention, mention_seen
                 FROM messages
                 WHERE channel_id = ?1 AND radio_id = ?2 AND direction_raw_value = 0
                   AND sort_date_ms > ?3;",
            )?;
            let mut rows = stmt.query(params![&channel_id[..], &radio_id[..], ws])?;
            tally(&mut rows)?;
        }
        (None, _) => {
            let mut stmt = tx.prepare(
                "SELECT payload_kind, text, contains_self_mention, mention_seen
                 FROM messages
                 WHERE channel_id = ?1 AND radio_id = ?2 AND direction_raw_value = 0;",
            )?;
            let mut rows = stmt.query(params![&channel_id[..], &radio_id[..]])?;
            tally(&mut rows)?;
        }
    }

    tx.execute(
        "UPDATE channels
         SET last_message_date_ms = ?3,
             unread_count = ?4,
             unread_mention_count = ?5
         WHERE id = ?1 AND radio_id = ?2;",
        params![
            &channel_id[..],
            &radio_id[..],
            last_message_date_ms,
            unread_count,
            unread_mention_count,
        ],
    )?;
    Ok(())
}
