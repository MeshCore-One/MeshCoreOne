use crate::backup::dto::{ChannelDto, NOTIFICATION_LEVEL_ALL};
use crate::channel_slots::{
    ChannelBatchSyncPlan, ChannelFloodScope, ChannelKind, ChannelSlotUpsert, PersistedChannelSlot,
    RadioChannelSlotBinding, canonical_channel_secret,
};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::db::{SqliteStore, query_all, query_opt};
use crate::error::StorageError;
use crate::store::diagnostics::DECRYPT_STATUS_NO_MATCHING_KEY;
use crate::store::{blob_uuid, check_finite, check_opt_finite};
use mc1_codecs::{ChannelId, ChannelSlotIndex};
use meshcore::ChannelSecret;
use rusqlite::{Connection, OptionalExtension, Row, Transaction, params};

pub(crate) const CHANNEL_STAGE_COLS: &str = "id, radio_id, name, secret, canonical_secret, kind, is_enabled, last_message_date, unread_count, unread_mention_count, notification_level, is_pinned, region_scope, flood_scope_mode_raw_value";

pub(crate) const CHANNEL_EXPORT_SELECT_COLS: &str = "id, radio_id, name, secret, kind, is_enabled, last_message_date, unread_count, unread_mention_count, notification_level, is_pinned, region_scope, flood_scope_mode_raw_value, last_read_watermark, has_unread_reminder, NULL";

const CHANNEL_JOIN_SELECT_COLS: &str = "c.id, c.radio_id, c.name, c.secret, c.kind, c.is_enabled, c.last_message_date, c.unread_count, c.unread_mention_count, c.notification_level, c.is_pinned, c.region_scope, c.flood_scope_mode_raw_value, c.last_read_watermark, c.has_unread_reminder, MIN(rcs.slot_index)";

pub(crate) fn map_channel_row(row: &Row<'_>) -> Result<ChannelDto, StorageError> {
    let kind_raw: String = row.get(4)?;
    let kind = ChannelKind::from_sql_str(&kind_raw)?;
    let slot_index: Option<u8> = row.get(15)?;
    crate::db::row_dto!(row => ChannelDto {
        id: u 0, radio_id: u 1, name: g 2, secret: g 3, kind = kind,
        is_enabled: g 5, last_message_date: g 6, unread_count: g 7, unread_mention_count: g 8,
        notification_level: g 9, is_pinned: g 10, region_scope: g 11,
        flood_scope_mode_raw_value: g 12, last_read_watermark: g 13, has_unread_reminder: g 14,
        slot_index = slot_index,
    })
}

pub(crate) fn delete_messages_for_channel_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    channel_id: &UuidBytes,
) -> Result<(), StorageError> {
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

impl SqliteStore {
    pub fn fetch_channels(&self, radio_id: UuidBytes) -> Result<Vec<ChannelDto>, StorageError> {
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
                 c.last_message_date DESC,
                 c.name ASC,
                 c.id ASC;"
        );
        self.with_read(|conn| query_all(conn, &sql, [&radio_id[..]], map_channel_row))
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
        self.with_read(|conn| {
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
        })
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
    let new_id = new_uuid_v4()?;
    let resolved_id: UuidBytes = tx.query_row(
        "INSERT INTO channels (
            id, radio_id, name, secret, canonical_secret, kind,
            is_enabled, last_message_date, unread_count, unread_mention_count,
            notification_level, is_pinned, region_scope, flood_scope_mode_raw_value
        ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, 1, NULL, 0, 0, ?7, 0, NULL, 'inherit')
        ON CONFLICT(radio_id, canonical_secret) DO UPDATE SET
            name = excluded.name,
            secret = excluded.secret,
            kind = excluded.kind,
            is_enabled = 1
        RETURNING id;",
        params![
            &new_id[..],
            &radio_id[..],
            name,
            canon,
            canon,
            kind.as_sql_str(),
            NOTIFICATION_LEVEL_ALL,
        ],
        |r| blob_uuid(r, 0),
    )?;
    Ok(resolved_id)
}

fn bind_radio_channel_slot_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    slot_index: u8,
    channel_id: &UuidBytes,
) -> Result<(), StorageError> {
    tx.execute(
        "INSERT INTO radio_channel_slots (radio_id, slot_index, channel_id)
         VALUES (?1, ?2, ?3)
         ON CONFLICT(radio_id, slot_index) DO UPDATE SET channel_id = excluded.channel_id;",
        params![&radio_id[..], slot_index, &channel_id[..]],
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
                                 SET name = ?2, canonical_secret = COALESCE(canonical_secret, ?3), kind = ?4, is_enabled = 1
                                 WHERE id = ?1 AND radio_id = ?5;",
                                params![&id.0[..], name, canon, kind.as_sql_str(), &radio_id[..]],
                            )?;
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

#[derive(Debug, Clone, PartialEq)]
pub struct UnassignedChannelMessage {
    pub radio_id: UuidBytes,
    pub slot_index: u8,
    pub arrival_seq: i64,
    pub received_at: f64,
    pub frame: UnassignedChannelFrame,
}

const UNASSIGNED_CHANNEL_SELECT_SQL: &str = "SELECT radio_id, slot_index, arrival_seq, frame_kind, txt_type, data_type, text, payload_bytes, path_len, snr_quarter_db, sender_timestamp, received_at
     FROM unassigned_channel_messages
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
        received_at: row.get(11)?,
        frame,
    })
}

impl SqliteStore {
    pub fn append_unassigned_channel_message(
        &self,
        radio_id: UuidBytes,
        slot_index: u8,
        received_at: f64,
        frame: &UnassignedChannelFrame,
    ) -> Result<i64, StorageError> {
        check_finite(received_at, "received_at")?;
        self.with_write_tx(|tx| {
            let next_seq: i64 = tx.query_row(
                "SELECT COALESCE(MAX(arrival_seq), 0) + 1
                 FROM unassigned_channel_messages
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
                        "INSERT INTO unassigned_channel_messages (
                            radio_id, slot_index, arrival_seq, frame_kind,
                            txt_type, data_type, text, payload_bytes,
                            path_len, snr_quarter_db, sender_timestamp, received_at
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
                            received_at,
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
                        "INSERT INTO unassigned_channel_messages (
                            radio_id, slot_index, arrival_seq, frame_kind,
                            txt_type, data_type, text, payload_bytes,
                            path_len, snr_quarter_db, sender_timestamp, received_at
                        ) VALUES (?1, ?2, ?3, 'group_data', NULL, ?4, NULL, ?5, ?6, ?7, NULL, ?8);",
                        params![
                            &radio_id[..],
                            slot_index,
                            next_seq,
                            data_type,
                            payload_bytes,
                            path_len,
                            snr_quarter_db,
                            received_at,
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
                    "DELETE FROM unassigned_channel_messages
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
            "DELETE FROM unassigned_channel_messages WHERE radio_id = ?1 AND slot_index = ?2;",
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
                 FROM unassigned_channel_messages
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
            tx.execute(
                "DELETE FROM recently_blocked_messages
                 WHERE conversation_id = ?1
                   AND radio_id = (SELECT radio_id FROM channels WHERE id = ?1);",
                [&channel_id[..]],
            )?;
            tx.execute(
                "UPDATE rx_log_entries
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
                     last_read_watermark = NULL,
                     has_unread_reminder = 0,
                     last_message_date = NULL
                 WHERE id = ?1 AND radio_id = ?2;",
                params![&channel_id[..], &radio_id[..]],
            )?;
            Ok(())
        })
    }

    pub fn update_channel_last_message(
        &self,
        channel_id: UuidBytes,
        date: Option<f64>,
    ) -> Result<(), StorageError> {
        check_opt_finite(date, "last_message_date")?;
        let _ = self.exec_write(
            "UPDATE channels SET last_message_date = ?2 WHERE id = ?1;",
            params![&channel_id[..], date],
        )?;
        Ok(())
    }

    pub fn increment_channel_unread_count(
        &self,
        channel_id: UuidBytes,
    ) -> Result<(), StorageError> {
        let _ = self.exec_write(
            "UPDATE channels SET unread_count = unread_count + 1 WHERE id = ?1;",
            [&channel_id[..]],
        )?;
        Ok(())
    }

    pub fn increment_channel_unread_mention_count(
        &self,
        channel_id: UuidBytes,
    ) -> Result<(), StorageError> {
        let _ = self.exec_write(
            "UPDATE channels SET unread_mention_count = unread_mention_count + 1 WHERE id = ?1;",
            [&channel_id[..]],
        )?;
        Ok(())
    }

    pub fn clear_channel_unread(&self, channel_id: UuidBytes) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            mark_channel_read_tx(tx, &channel_id)?;
            Ok(())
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
        self.exec_write_checked(
            "UPDATE channels SET notification_level = ?2 WHERE id = ?1;",
            params![&channel_id[..], level],
            StorageError::ChannelNotFound,
        )
    }

    pub fn set_channel_pinned(
        &self,
        channel_id: UuidBytes,
        is_pinned: bool,
    ) -> Result<(), StorageError> {
        self.exec_write_checked(
            "UPDATE channels SET is_pinned = ?2 WHERE id = ?1;",
            params![&channel_id[..], is_pinned],
            StorageError::ChannelNotFound,
        )
    }

    pub fn set_channel_flood_scope(
        &self,
        channel_id: UuidBytes,
        scope: ChannelFloodScope,
    ) -> Result<(), StorageError> {
        let (mode, region) = scope.decompose();
        self.exec_write_checked(
            "UPDATE channels SET flood_scope_mode_raw_value = ?2, region_scope = ?3 WHERE id = ?1;",
            params![&channel_id[..], mode, region],
            StorageError::ChannelNotFound,
        )
    }
}

pub(crate) fn mark_channel_read_tx(
    tx: &Transaction<'_>,
    channel_id: &UuidBytes,
) -> Result<usize, StorageError> {
    let max_seq: Option<i64> = tx.query_row(
        "SELECT MAX(admitted_seq) FROM messages WHERE channel_id = ?1 AND channel_id IS NOT NULL;",
        [&channel_id[..]],
        |r| r.get(0),
    )?;
    let changed = tx.execute(
        "UPDATE channels
         SET unread_count = 0,
             unread_mention_count = 0,
             has_unread_reminder = 0,
             last_read_watermark = CASE
                 WHEN ?2 IS NULL THEN last_read_watermark
                 WHEN last_read_watermark IS NULL THEN ?2
                 ELSE MAX(last_read_watermark, ?2)
             END
         WHERE id = ?1;",
        params![&channel_id[..], max_seq],
    )?;
    Ok(changed)
}
