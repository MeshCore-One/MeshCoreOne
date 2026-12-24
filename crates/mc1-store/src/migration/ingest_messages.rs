use crate::error::StorageError;
use crate::migration::local_store::{
    LocalMigrationWriter, SWIFT_DISTANT_PAST_MAX_EPOCH_SECS, check_cancel, check_finite,
    check_opt_finite, normalize_notification_level,
};
use crate::migration::records::{
    MessageMigrationRow, MessageRepeatMigrationRow, ReactionMigrationRow,
    RemoteNodeSessionMigrationRow,
};
use crate::store::messages::{MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING};
use crate::store::rooms::REMOTE_NODE_ROLE_REPEATER;
use crate::store::text_rules::migration_override_to_db;
use mc1_codecs::media::MessageTransport;
use mc1_codecs::{ContactId, content_based_dedup_key};
use rusqlite::{TransactionBehavior, params};
use std::sync::atomic::AtomicBool;

impl LocalMigrationWriter {
    pub fn ingest_messages_batch(
        &mut self,
        rows: &[MessageMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        check_cancel(cancel)?;
        if rows.is_empty() {
            return Ok(0);
        }
        let tx = self
            .conn_mut()?
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        let mut count = 0usize;
        {
            let mut stmt = tx.prepare(
                "INSERT INTO messages (id, radio_id, contact_id, channel_index, text, timestamp, created_at, sort_date, direction_raw_value, status_raw_value, text_type_raw_value, ack_code, path_length, snr, rssi, path_nodes, sender_key_prefix, sender_node_name, is_read, reply_to_id, round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts, deduplication_key, link_preview_url, link_preview_title, contains_self_mention, mention_seen, failure_seen, timestamp_corrected, sender_timestamp, reaction_summary, reaction_target_message_id, reaction_sender_name, route_type_raw_value, region_scope, region_scope_matches_json, transport_raw_value) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24,?25,?26,?27,?28,?29,?30,?31,?32,?33,?34,?35,?36,?37,?38,?39,?40)
            ON CONFLICT(id) DO UPDATE SET
                radio_id=excluded.radio_id, contact_id=excluded.contact_id, channel_index=excluded.channel_index,
                text=excluded.text, timestamp=excluded.timestamp, created_at=excluded.created_at,
                sort_date=excluded.sort_date, direction_raw_value=excluded.direction_raw_value,
                status_raw_value=excluded.status_raw_value, text_type_raw_value=excluded.text_type_raw_value,
                ack_code=excluded.ack_code, path_length=excluded.path_length, snr=excluded.snr, rssi=excluded.rssi,
                path_nodes=excluded.path_nodes, sender_key_prefix=excluded.sender_key_prefix,
                sender_node_name=excluded.sender_node_name, is_read=excluded.is_read,
                reply_to_id=excluded.reply_to_id, round_trip_time=excluded.round_trip_time,
                heard_repeats=excluded.heard_repeats, send_count=excluded.send_count,
                retry_attempt=excluded.retry_attempt, max_retry_attempts=excluded.max_retry_attempts,
                deduplication_key=excluded.deduplication_key, link_preview_url=excluded.link_preview_url,
                link_preview_title=excluded.link_preview_title,
                contains_self_mention=excluded.contains_self_mention, mention_seen=excluded.mention_seen,
                failure_seen=excluded.failure_seen, timestamp_corrected=excluded.timestamp_corrected,
                sender_timestamp=excluded.sender_timestamp, reaction_summary=excluded.reaction_summary,
                reaction_target_message_id=excluded.reaction_target_message_id,
                reaction_sender_name=excluded.reaction_sender_name,
                route_type_raw_value=excluded.route_type_raw_value,
                region_scope=excluded.region_scope,
                region_scope_matches_json=excluded.region_scope_matches_json,
                transport_raw_value=excluded.transport_raw_value;",
            )?;
            let mut blob_stmt = tx.prepare(
                "INSERT OR REPLACE INTO legacy_message_preview_blobs (message_id, radio_id, image_data, icon_data) VALUES (?1, ?2, ?3, ?4);",
            )?;
            let mut del_blob_stmt =
                tx.prepare("DELETE FROM legacy_message_preview_blobs WHERE message_id = ?1;")?;
            for row in rows {
                check_cancel(cancel)?;
                check_finite(row.created_at, "created_at")?;
                check_finite(row.sort_date, "sort_date")?;
                check_opt_finite(row.snr, "snr")?;
                let matches_json = serde_json::to_string(&row.region_scope_matches)?;
                let sort_date = if row.sort_date <= SWIFT_DISTANT_PAST_MAX_EPOCH_SECS {
                    row.created_at
                } else {
                    row.sort_date
                };
                let dedup_key = if row.direction_raw_value == MESSAGE_DIRECTION_INCOMING {
                    row.deduplication_key.clone().or_else(|| {
                        Some(content_based_dedup_key(
                            row.contact_id.map(ContactId).as_ref(),
                            row.channel_index,
                            row.sender_node_name.as_deref(),
                            row.timestamp,
                            &row.text,
                        ))
                    })
                } else {
                    row.deduplication_key.clone()
                };
                let transport = MessageTransport::infer(
                    row.channel_index,
                    row.direction_raw_value == MESSAGE_DIRECTION_OUTGOING,
                    &row.text,
                    row.sender_timestamp,
                    row.sender_node_name.as_deref(),
                    dedup_key.as_deref(),
                );
                count += stmt.execute(params![
                    &row.id[..],
                    &row.radio_id[..],
                    row.contact_id.as_ref().map(|b| &b[..]),
                    row.channel_index,
                    &row.text,
                    row.timestamp,
                    row.created_at,
                    sort_date,
                    row.direction_raw_value,
                    row.status_raw_value,
                    row.text_type_raw_value,
                    row.ack_code,
                    row.path_length,
                    row.snr,
                    row.rssi,
                    row.path_nodes.as_deref(),
                    row.sender_key_prefix.as_deref(),
                    row.sender_node_name.as_deref(),
                    row.is_read,
                    row.reply_to_id.as_ref().map(|b| &b[..]),
                    row.round_trip_time,
                    row.heard_repeats,
                    row.send_count,
                    row.retry_attempt,
                    row.max_retry_attempts,
                    dedup_key.as_deref(),
                    row.link_preview_url.as_deref(),
                    row.link_preview_title.as_deref(),
                    row.contains_self_mention,
                    row.mention_seen,
                    row.failure_seen,
                    row.timestamp_corrected,
                    row.sender_timestamp,
                    row.reaction_summary.as_deref(),
                    row.reaction_target_message_id.as_ref().map(|b| &b[..]),
                    row.reaction_sender_name.as_deref(),
                    (0..=3)
                        .contains(&row.route_type_raw_value)
                        .then_some(row.route_type_raw_value),
                    row.region_scope.as_deref(),
                    &matches_json,
                    transport.as_i64(),
                ])?;
                if row.link_preview_image_data.is_some() || row.link_preview_icon_data.is_some() {
                    blob_stmt.execute(params![
                        &row.id[..],
                        &row.radio_id[..],
                        row.link_preview_image_data.as_deref(),
                        row.link_preview_icon_data.as_deref(),
                    ])?;
                } else {
                    del_blob_stmt.execute([&row.id[..]])?;
                }
            }
        }
        tx.commit()?;
        Ok(count)
    }

    pub fn ingest_message_repeats_batch(
        &mut self,
        rows: &[MessageRepeatMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        check_cancel(cancel)?;
        let sql = "INSERT OR IGNORE INTO message_repeats (id, message_id, received_at, path_nodes, path_length, snr, rssi, rx_log_entry_id)
            SELECT ?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8
            WHERE ?8 IS NOT NULL
               OR NOT EXISTS (SELECT 1 FROM messages m WHERE m.id = ?2 AND m.direction_raw_value = 0)
               OR NOT EXISTS (
                   SELECT 1 FROM message_repeats r
                   WHERE r.message_id = ?2
                     AND r.path_nodes = ?4
                     AND r.rx_log_entry_id IS NULL
               );";
        self.ingest_each(rows, cancel, sql, |stmt, row| {
            check_finite(row.received_at, "received_at")?;
            check_opt_finite(row.snr, "snr")?;
            Ok(stmt.execute(crate::store::messages::message_repeat_params!(row))?)
        })
    }

    pub fn ingest_reactions_batch(
        &mut self,
        rows: &[ReactionMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        check_cancel(cancel)?;
        let sql = "INSERT OR IGNORE INTO reactions (id, message_id, emoji, sender_name, message_hash, raw_text, received_at, channel_index, contact_id, radio_id) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10);";
        self.ingest_each(rows, cancel, sql, |stmt, row| {
            check_finite(row.received_at, "received_at")?;
            Ok(stmt.execute(crate::store::reactions::reaction_params!(row))?)
        })
    }

    pub fn ingest_remote_node_sessions_batch(
        &mut self,
        rows: &[RemoteNodeSessionMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        check_cancel(cancel)?;
        if rows.is_empty() {
            return Ok(0);
        }
        let Some(conn) = self.conn.as_mut() else {
            return Err(StorageError::Io(std::io::Error::other("migration closed")));
        };
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        {
            let mut stmt = tx.prepare(
                "INSERT INTO remote_node_sessions (id, radio_id, public_key, name, role_raw_value, latitude, longitude, permission_level_raw_value, last_connected_date, last_battery_millivolts, last_uptime_seconds, last_noise_floor, unread_count, notification_level, is_pinned, last_rx_airtime_seconds, neighbor_count, last_sync_timestamp, last_message_date, text_rules_override) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20)
                ON CONFLICT(id) DO UPDATE SET
                    radio_id=excluded.radio_id, public_key=excluded.public_key, name=excluded.name,
                    role_raw_value=excluded.role_raw_value, latitude=excluded.latitude,
                    longitude=excluded.longitude,
                    permission_level_raw_value=excluded.permission_level_raw_value,
                    last_connected_date=excluded.last_connected_date,
                    last_battery_millivolts=excluded.last_battery_millivolts,
                    last_uptime_seconds=excluded.last_uptime_seconds,
                    last_noise_floor=excluded.last_noise_floor,
                    unread_count=excluded.unread_count,
                    notification_level=excluded.notification_level,
                    is_pinned=excluded.is_pinned,
                    last_rx_airtime_seconds=excluded.last_rx_airtime_seconds,
                    neighbor_count=excluded.neighbor_count,
                    last_sync_timestamp=excluded.last_sync_timestamp,
                    last_message_date=excluded.last_message_date,
                    text_rules_override=excluded.text_rules_override
                ON CONFLICT(radio_id, public_key) DO UPDATE SET
                    name=excluded.name,
                    role_raw_value=excluded.role_raw_value, latitude=excluded.latitude,
                    longitude=excluded.longitude,
                    permission_level_raw_value=excluded.permission_level_raw_value,
                    last_connected_date=excluded.last_connected_date,
                    last_battery_millivolts=excluded.last_battery_millivolts,
                    last_uptime_seconds=excluded.last_uptime_seconds,
                    last_noise_floor=excluded.last_noise_floor,
                    unread_count=excluded.unread_count,
                    notification_level=excluded.notification_level,
                    is_pinned=excluded.is_pinned,
                    last_rx_airtime_seconds=excluded.last_rx_airtime_seconds,
                    neighbor_count=excluded.neighbor_count,
                    last_sync_timestamp=excluded.last_sync_timestamp,
                    last_message_date=excluded.last_message_date,
                    text_rules_override=excluded.text_rules_override;",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                check_finite(row.latitude, "latitude")?;
                check_finite(row.longitude, "longitude")?;
                check_opt_finite(row.last_connected_date, "last_connected_date")?;
                check_opt_finite(row.last_message_date, "last_message_date")?;
                let notif =
                    normalize_notification_level(row.notification_level, row.legacy_is_muted);
                let unread_count = if row.role_raw_value == REMOTE_NODE_ROLE_REPEATER {
                    0
                } else {
                    row.unread_count
                };
                let ovr = migration_override_to_db(&row.text_rules_override);
                stmt.execute(params![
                    &row.id[..],
                    &row.radio_id[..],
                    &row.public_key,
                    &row.name,
                    row.role_raw_value,
                    row.latitude,
                    row.longitude,
                    row.permission_level_raw_value,
                    row.last_connected_date,
                    row.last_battery_millivolts,
                    row.last_uptime_seconds,
                    row.last_noise_floor,
                    unread_count,
                    notif,
                    row.is_pinned,
                    row.last_rx_airtime_seconds,
                    row.neighbor_count,
                    row.last_sync_timestamp,
                    row.last_message_date,
                    ovr,
                ])?;
            }
        }
        tx.commit()?;
        Ok(rows.len())
    }
}
