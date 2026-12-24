use crate::backup::dto::{ChannelDto, NOTIFICATION_LEVEL_ALL};
use crate::channel_slots::{
    ChannelBatchSyncPlan, ChannelFloodScope, ChannelSlotUpsert, PersistedChannelSlot,
};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::db::{SqliteStore, query_all, query_opt};
use crate::error::StorageError;
use crate::store::{
    TextRulesOverride, blob_uuid, check_opt_finite, devices::is_radio_erase_pending_tx,
    text_rules::parse_opt_override,
};
use mc1_codecs::{ChannelId, ChannelSlotIndex};
use meshcore::ChannelSecret;
use rusqlite::{Connection, Row, Transaction, params};

pub(crate) const CHANNEL_SELECT_COLS: &str = "id, radio_id, channel_index, name, secret, is_enabled, last_message_date, unread_count, unread_mention_count, notification_level, is_pinned, region_scope, flood_scope_mode_raw_value";

const CHANNEL_SELECT_COLS_WITH_LOCAL: &str = "id, radio_id, channel_index, name, secret, is_enabled, last_message_date, unread_count, unread_mention_count, notification_level, is_pinned, region_scope, flood_scope_mode_raw_value, text_rules_override";

const INSERT_CHANNEL_DEFAULT_SQL: &str = "INSERT INTO channels (id, radio_id, channel_index, name, secret, is_enabled, last_message_date, unread_count, unread_mention_count, notification_level, is_pinned, region_scope, flood_scope_mode_raw_value, text_rules_override) VALUES (?1,?2,?3,?4,?5,1,NULL,0,0,?6,0,NULL,'inherit',NULL);";

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ChannelWithLocalMeta {
    pub channel: ChannelDto,
    pub text_rules_override: TextRulesOverride,
}

fn map_channel_with_local_row(row: &Row<'_>) -> Result<ChannelWithLocalMeta, StorageError> {
    let channel = map_channel_row(row)?;
    let ovr: Option<String> = row.get(13)?;
    Ok(ChannelWithLocalMeta {
        channel,
        text_rules_override: parse_opt_override(ovr),
    })
}

pub(crate) fn map_channel_row(row: &Row<'_>) -> Result<ChannelDto, StorageError> {
    crate::db::row_dto!(row => ChannelDto {
        id: u 0, radio_id: u 1, index: g 2, name: g 3, secret: g 4, is_enabled: g 5,
        last_message_date: g 6, unread_count: g 7, unread_mention_count: g 8,
        notification_level: g 9, is_pinned: g 10, region_scope: g 11,
        flood_scope_mode_raw_value: g 12,
    })
}

pub(crate) fn delete_messages_for_channel_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    channel_index: u8,
) -> Result<(), StorageError> {
    tx.execute(
        "DELETE FROM messages WHERE radio_id = ?1 AND channel_index = ?2;",
        params![&radio_id[..], channel_index],
    )?;
    Ok(())
}

pub(crate) fn delete_channel_recently_blocked_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    channel_id: &UuidBytes,
) -> Result<(), StorageError> {
    tx.execute(
        "DELETE FROM recently_blocked_messages WHERE radio_id = ?1 AND conversation_id = ?2;",
        params![&radio_id[..], &channel_id[..]],
    )?;
    Ok(())
}

fn fetch_channel_meta_opt(
    store: &SqliteStore,
    where_clause: &str,
    params: impl rusqlite::Params,
) -> Result<Option<ChannelWithLocalMeta>, StorageError> {
    let sql = format!(
        "SELECT {CHANNEL_SELECT_COLS_WITH_LOCAL} FROM channels WHERE {where_clause} LIMIT 1;"
    );
    store.with_read(|conn| query_opt(conn, &sql, params, map_channel_with_local_row))
}

const NOT_ERASING_CHANNEL: &str = "id = ?1 AND NOT EXISTS (SELECT 1 FROM pending_radio_erases p WHERE p.radio_id = channels.radio_id)";

impl SqliteStore {
    pub fn fetch_channels(&self, radio_id: UuidBytes) -> Result<Vec<ChannelDto>, StorageError> {
        Ok(self
            .fetch_channels_with_local_meta(radio_id)?
            .into_iter()
            .map(|c| c.channel)
            .collect())
    }

    pub fn fetch_channel_by_index(
        &self,
        radio_id: UuidBytes,
        index: u8,
    ) -> Result<Option<ChannelDto>, StorageError> {
        Ok(self
            .fetch_channel_with_local_meta_by_index(radio_id, index)?
            .map(|c| c.channel))
    }

    pub fn fetch_channel_by_id(&self, id: UuidBytes) -> Result<Option<ChannelDto>, StorageError> {
        Ok(self
            .fetch_channel_with_local_meta_by_id(id)?
            .map(|c| c.channel))
    }

    pub fn fetch_channels_with_local_meta(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<ChannelWithLocalMeta>, StorageError> {
        let sql = format!(
            "SELECT {CHANNEL_SELECT_COLS_WITH_LOCAL} FROM channels WHERE radio_id = ?1 AND NOT EXISTS (SELECT 1 FROM pending_radio_erases p WHERE p.radio_id = channels.radio_id) ORDER BY channel_index ASC;"
        );
        self.with_read(|conn| query_all(conn, &sql, [&radio_id[..]], map_channel_with_local_row))
    }

    pub fn fetch_channel_with_local_meta_by_index(
        &self,
        radio_id: UuidBytes,
        index: u8,
    ) -> Result<Option<ChannelWithLocalMeta>, StorageError> {
        fetch_channel_meta_opt(
            self,
            "radio_id = ?1 AND channel_index = ?2",
            params![&radio_id[..], index],
        )
    }

    pub fn fetch_channel_with_local_meta_by_id(
        &self,
        id: UuidBytes,
    ) -> Result<Option<ChannelWithLocalMeta>, StorageError> {
        fetch_channel_meta_opt(self, NOT_ERASING_CHANNEL, [&id[..]])
    }
}

pub(crate) const FETCH_PERSISTED_CHANNEL_SLOTS_SQL: &str = "SELECT id, channel_index, name, secret FROM channels WHERE radio_id = ?1 ORDER BY channel_index ASC;";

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
            if is_radio_erase_pending_tx(tx, &radio_id)? {
                return Ok(Vec::new());
            }
            for &slot in &plan.message_wipes {
                delete_messages_for_channel_tx(tx, &radio_id, slot.0)?;
            }

            for upsert in &plan.upserts {
                match upsert {
                    ChannelSlotUpsert::InsertNew { slot, name, secret } => {
                        let id = new_uuid_v4()?;
                        tx.execute(INSERT_CHANNEL_DEFAULT_SQL, params![&id[..], &radio_id[..], slot.0, name, secret.as_slice(), NOTIFICATION_LEVEL_ALL])?;
                    }
                    ChannelSlotUpsert::UpdateSameSecret { id, name, .. } => {
                        tx.execute("UPDATE channels SET name = ?2 WHERE id = ?1 AND radio_id = ?3;", params![&id.0[..], name, &radio_id[..]])?;
                    }
                    ChannelSlotUpsert::ReassignExisting { id, name, secret, .. } => {
                        delete_channel_recently_blocked_tx(tx, &radio_id, &id.0)?;
                        let new_id = new_uuid_v4()?;
                        tx.execute(
                            "UPDATE channels SET id = ?6, last_message_date = NULL, unread_count = 0, unread_mention_count = 0, notification_level = ?2, is_pinned = 0, flood_scope_mode_raw_value = 'inherit', region_scope = NULL, is_enabled = 1, name = ?3, secret = ?4, text_rules_override = NULL WHERE id = ?1 AND radio_id = ?5;",
                            params![&id.0[..], NOTIFICATION_LEVEL_ALL, name, secret.as_slice(), &radio_id[..], &new_id[..]],
                        )?;
                    }
                }
            }
            for deletion in &plan.deletions {
                delete_channel_recently_blocked_tx(tx, &radio_id, &deletion.channel_id.0)?;
                tx.execute("DELETE FROM channels WHERE id = ?1 AND radio_id = ?2;", params![&deletion.channel_id.0[..], &radio_id[..]])?;
            }

            fetch_persisted_channel_slots_conn(tx, &radio_id)
        })
    }
}

impl SqliteStore {
    pub fn clear_channel_conversation(
        &self,
        radio_id: UuidBytes,
        channel_index: u8,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            delete_messages_for_channel_tx(tx, &radio_id, channel_index)?;
            tx.execute("UPDATE channels SET unread_count = 0, unread_mention_count = 0, last_message_date = NULL WHERE radio_id = ?1 AND channel_index = ?2;", params![&radio_id[..], channel_index])?;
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
        let _ = self.exec_write(
            "UPDATE channels SET unread_count = 0, unread_mention_count = 0 WHERE id = ?1;",
            [&channel_id[..]],
        )?;
        Ok(())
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
