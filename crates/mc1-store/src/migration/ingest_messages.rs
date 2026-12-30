use crate::backup::dto::{MessagePayloadKind, MessageStatus, ReactionStatus};
use crate::backup::serde_codecs::secs_f64_to_ms_clamped;
use crate::backup::wire_v1_v2::{is_legacy_reaction_carrier, upcast_legacy_media_fields};
use crate::codec::uuid_v4::UuidBytes;
use crate::codec::uuid_v5::{
    derive_remote_admin_target_id, derive_room_membership_id, ms_to_unix_secs_floor,
};
use crate::db::blob_uuid;
use crate::error::StorageError;
use crate::migration::ingest_core::{resolve_preferred_radio_id_tx, resolve_radio_id_tx};
use crate::migration::local_store::{
    LocalMigrationWriter, SWIFT_DISTANT_PAST_MAX_EPOCH_SECS, check_cancel, check_finite,
    check_opt_finite, normalize_notification_level,
};
use crate::migration::records::{
    MessageMigrationRow, MessageRepeatMigrationRow, ReactionMigrationRow,
    RemoteNodeSessionMigrationRow,
};
use crate::store::messages::{MESSAGE_DIRECTION_OUTGOING, MESSAGE_INSERT_COLS};
use crate::store::rooms::{
    REMOTE_NODE_ROLE_REPEATER, REMOTE_NODE_ROLE_ROOM_SERVER, REMOTE_NODE_ROLE_SENSOR,
    ROOM_PERMISSION_ADMIN,
};
use crate::store::sync_meta::upsert_media_blob_tx;
use mc1_codecs::format_uuid_upper;
use mc1_codecs::media::MessageTransport;
use rusqlite::{OptionalExtension, Transaction, TransactionBehavior, params};
use std::sync::atomic::AtomicBool;

const PLACEHOLDER_CHANNEL_ID: UuidBytes = [0u8; 16];

fn resolve_contact_id_tx(
    tx: &Transaction<'_>,
    raw_contact_id: Option<UuidBytes>,
) -> Result<Option<UuidBytes>, StorageError> {
    let Some(cid) = raw_contact_id else {
        return Ok(None);
    };
    let mapped: Option<UuidBytes> = tx
        .query_row(
            "SELECT canonical_id FROM _mig_contact_id_map WHERE legacy_id = ?1 LIMIT 1;",
            [&cid[..]],
            |r| blob_uuid(r, 0),
        )
        .optional()?;
    Ok(Some(mapped.unwrap_or(cid)))
}

#[allow(clippy::too_many_arguments)]
pub(crate) fn upsert_migrated_reaction_tx(
    tx: &Transaction<'_>,
    id: UuidBytes,
    message_id: UuidBytes,
    emoji: &str,
    sender_name: &str,
    message_hash: &str,
    raw_text: &str,
    received_at_ms: i64,
    contact_id: Option<UuidBytes>,
    radio_id: UuidBytes,
    incoming_status: ReactionStatus,
    incoming_failure_seen: bool,
) -> Result<(UuidBytes, bool), StorageError> {
    let existing: Option<(UuidBytes, i64, bool)> = tx
        .query_row(
            "SELECT id, status_raw_value, failure_seen FROM reactions WHERE id = ?1 LIMIT 1;",
            [&id[..]],
            |r| Ok((blob_uuid(r, 0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?;
    let conflict = match existing {
        Some(found) => Some(found),
        None => tx
            .query_row(
                "SELECT id, status_raw_value, failure_seen
                 FROM reactions
                 WHERE message_id = ?1 AND sender_name = ?2 AND emoji = ?3
                 LIMIT 1;",
                params![&message_id[..], sender_name, emoji],
                |r| Ok((blob_uuid(r, 0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?,
    };
    if let Some((existing_id, existing_raw, existing_failure_seen)) = conflict {
        let existing_status = ReactionStatus::from_sql_i64(existing_raw)?;
        if incoming_status.delivery_rank() > existing_status.delivery_rank() {
            let next_failure_seen = if incoming_status == ReactionStatus::OutgoingFailed {
                existing_failure_seen || incoming_failure_seen
            } else {
                false
            };
            tx.execute(
                "UPDATE reactions SET status_raw_value = ?2, failure_seen = ?3 WHERE id = ?1;",
                params![
                    &existing_id[..],
                    incoming_status.as_i64(),
                    next_failure_seen
                ],
            )?;
            return Ok((existing_id, true));
        }
        if incoming_status == ReactionStatus::OutgoingFailed
            && existing_status == ReactionStatus::OutgoingFailed
            && !existing_failure_seen
            && incoming_failure_seen
        {
            tx.execute(
                "UPDATE reactions SET failure_seen = 1 WHERE id = ?1;",
                [&existing_id[..]],
            )?;
            return Ok((existing_id, true));
        }
        return Ok((existing_id, false));
    }
    tx.execute(
        "INSERT INTO reactions (id, message_id, emoji, sender_name, message_hash, raw_text, received_at_ms, contact_id, radio_id, status_raw_value, failure_seen)
         VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11);",
        params![
            &id[..],
            &message_id[..],
            emoji,
            sender_name,
            message_hash,
            raw_text,
            received_at_ms,
            contact_id.as_ref().map(|b| &b[..]),
            &radio_id[..],
            incoming_status.as_i64(),
            incoming_status == ReactionStatus::OutgoingFailed && incoming_failure_seen,
        ],
    )?;
    Ok((id, true))
}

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
            let ins_sql = format!(
                "INSERT INTO messages ({MESSAGE_INSERT_COLS}) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24,?25,?26,?27,?28,?29,?30,?31,?32,?33,?34,?35,?36,?37,?38,?39,?40,?41,?42,?43)
                ON CONFLICT(id) DO UPDATE SET
                    radio_id=excluded.radio_id, contact_id=excluded.contact_id, channel_id=excluded.channel_id,
                    text=excluded.text, timestamp=excluded.timestamp, created_at_ms=excluded.created_at_ms,
                    sort_date_ms=excluded.sort_date_ms, direction_raw_value=excluded.direction_raw_value,
                    status=excluded.status, text_type_raw_value=excluded.text_type_raw_value,
                    ack_code=excluded.ack_code, path_length=excluded.path_length, snr=excluded.snr, rssi=excluded.rssi,
                    path_nodes=excluded.path_nodes, sender_key_prefix=excluded.sender_key_prefix,
                    sender_node_name=excluded.sender_node_name,
                    reply_to_id=excluded.reply_to_id, round_trip_time=excluded.round_trip_time,
                    heard_repeats=MAX(messages.heard_repeats, excluded.heard_repeats),
                    send_count=MAX(messages.send_count, excluded.send_count),
                    retry_attempt=MAX(messages.retry_attempt, excluded.retry_attempt),
                    max_retry_attempts=MAX(messages.max_retry_attempts, excluded.max_retry_attempts),
                    deduplication_key=excluded.deduplication_key, link_preview_url=excluded.link_preview_url,
                    link_preview_title=excluded.link_preview_title,
                    contains_self_mention=MAX(messages.contains_self_mention, excluded.contains_self_mention),
                    mention_seen=MAX(messages.mention_seen, excluded.mention_seen),
                    failure_seen=MAX(messages.failure_seen, excluded.failure_seen),
                    timestamp_corrected=excluded.timestamp_corrected,
                    sender_timestamp=excluded.sender_timestamp, reaction_summary=excluded.reaction_summary,
                    route_type_raw_value=excluded.route_type_raw_value,
                    region_scope=excluded.region_scope,
                    region_scope_matches_json=excluded.region_scope_matches_json,
                    transport_raw_value=excluded.transport_raw_value,
                    payload_kind=excluded.payload_kind,
                    media_sha256=excluded.media_sha256,
                    has_wire_send_time=excluded.has_wire_send_time,
                    has_inline_media=excluded.has_inline_media,
                    searchable_text_override=excluded.searchable_text_override;"
            );
            let mut stmt = tx.prepare(&ins_sql)?;
            let mut slot_ins = tx.prepare(
                "INSERT OR REPLACE INTO _mig_message_slots (message_id, legacy_radio_id, channel_id, channel_index)
                 VALUES (?1, ?2, ?3, ?4);",
            )?;
            let mut slot_del =
                tx.prepare("DELETE FROM _mig_message_slots WHERE message_id = ?1;")?;
            let mut read_ins = tx.prepare(
                "INSERT OR REPLACE INTO _mig_message_read (message_id, is_read) VALUES (?1, ?2);",
            )?;
            let mut carrier_ins = tx.prepare(
                "INSERT OR REPLACE INTO _mig_reaction_carriers (id, radio_id, legacy_radio_id, contact_id, channel_id, channel_index, target_message_id, text, created_at_ms, direction_raw_value, status, failure_seen, reaction_sender_name, sender_node_name)
                 VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14);",
            )?;
            let mut preview_stmt = tx.prepare(
                "INSERT OR IGNORE INTO local_link_preview_data (url, title, image_data, icon_data, image_width, image_height, fetched_at_ms) VALUES (?1, ?2, ?3, ?4, NULL, NULL, ?5);",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                check_finite(row.created_at, "created_at")?;
                check_finite(row.sort_date, "sort_date")?;
                check_opt_finite(row.snr, "snr")?;
                let raw_legacy_radio_id = row.legacy_radio_id.unwrap_or(row.radio_id);
                let canonical_radio_id =
                    resolve_preferred_radio_id_tx(&tx, row.radio_id, raw_legacy_radio_id)?;
                let canonical_contact_id = resolve_contact_id_tx(&tx, row.contact_id)?;
                let created_at_ms = secs_f64_to_ms_clamped(row.created_at);
                let is_channel = row.channel_id.is_some() || row.channel_index.is_some();
                let status = MessageStatus::from_legacy_i64(
                    row.direction_raw_value,
                    is_channel,
                    row.status_raw_value,
                )
                .ok_or(StorageError::InvalidData("invalid legacy message status"))?;
                if is_legacy_reaction_carrier(
                    row.reaction_target_message_id.is_some(),
                    &row.text,
                    row.direction_raw_value,
                    status,
                    !is_channel,
                ) {
                    if let Some(target_mid) = row.reaction_target_message_id {
                        carrier_ins.execute(params![
                            &row.id[..],
                            &canonical_radio_id[..],
                            &raw_legacy_radio_id[..],
                            canonical_contact_id.as_ref().map(|b| &b[..]),
                            row.channel_id.as_ref().map(|b| &b[..]),
                            row.channel_index,
                            &target_mid[..],
                            &row.text,
                            created_at_ms,
                            row.direction_raw_value,
                            status.as_sql_str(),
                            row.failure_seen,
                            row.reaction_sender_name.as_deref(),
                            row.sender_node_name.as_deref(),
                        ])?;
                    }
                    count += 1;
                    continue;
                }
                if !is_channel
                    && row.direction_raw_value == MESSAGE_DIRECTION_OUTGOING
                    && canonical_contact_id.is_none()
                {
                    continue;
                }
                let matches_json = serde_json::to_string(&row.region_scope_matches)?;
                let sort_date_ms = if row.sort_date <= SWIFT_DISTANT_PAST_MAX_EPOCH_SECS {
                    created_at_ms
                } else {
                    secs_f64_to_ms_clamped(row.sort_date)
                };
                let effective_ts = if row.timestamp == 0 {
                    ms_to_unix_secs_floor(created_at_ms)
                } else {
                    row.timestamp
                };
                let transport = MessageTransport::infer(
                    row.channel_index.or(row.channel_id.map(|_| 0u8)),
                    row.direction_raw_value == MESSAGE_DIRECTION_OUTGOING,
                    &row.text,
                    row.sender_timestamp,
                    row.sender_node_name.as_deref(),
                    row.deduplication_key.as_deref(),
                );
                let upcast = upcast_legacy_media_fields(
                    transport,
                    MessagePayloadKind::Text,
                    None,
                    row.sender_timestamp.is_some_and(|ts| ts != 0),
                    false,
                    &row.text,
                    effective_ts,
                    row.sender_timestamp,
                    row.sender_node_name.as_deref(),
                );
                let media_sha256: Option<[u8; 32]> =
                    if let Some(bytes) = upcast.media_blob.as_deref() {
                        let media_kind_str = match upcast.payload_kind {
                            MessagePayloadKind::MeshSeq => "mesh_seq",
                            MessagePayloadKind::McoImage | MessagePayloadKind::Text => "mco_image",
                        };
                        Some(upsert_media_blob_tx(
                            &tx,
                            media_kind_str,
                            created_at_ms,
                            bytes,
                        )?)
                    } else {
                        None
                    };
                let (contact_param, channel_param) = if is_channel {
                    (None, Some(&PLACEHOLDER_CHANNEL_ID[..]))
                } else {
                    (canonical_contact_id.as_ref().map(|b| &b[..]), None)
                };
                let temp_dk = format!("__mig:{}", format_uuid_upper(&row.id));
                count += stmt.execute(params![
                    0i64,
                    &row.id[..],
                    &canonical_radio_id[..],
                    contact_param,
                    channel_param,
                    &row.text,
                    row.timestamp,
                    created_at_ms,
                    sort_date_ms,
                    row.direction_raw_value,
                    status.as_sql_str(),
                    row.text_type_raw_value,
                    row.ack_code,
                    row.path_length,
                    row.snr,
                    row.rssi,
                    row.path_nodes.as_deref(),
                    row.sender_key_prefix.as_deref(),
                    row.sender_node_name.as_deref(),
                    row.reply_to_id.as_ref().map(|b| &b[..]),
                    row.round_trip_time,
                    row.heard_repeats,
                    row.send_count,
                    row.retry_attempt,
                    row.max_retry_attempts,
                    temp_dk.as_str(),
                    row.link_preview_url.as_deref(),
                    row.link_preview_title.as_deref(),
                    row.contains_self_mention,
                    row.mention_seen,
                    row.failure_seen,
                    row.timestamp_corrected,
                    row.sender_timestamp,
                    row.reaction_summary.as_deref(),
                    (0..=3)
                        .contains(&row.route_type_raw_value)
                        .then_some(row.route_type_raw_value),
                    row.region_scope.as_deref(),
                    &matches_json,
                    upcast.payload_kind.to_transport().as_i64(),
                    upcast.payload_kind.as_sql_str(),
                    media_sha256.as_ref().map(|h| &h[..]),
                    upcast.has_wire_send_time,
                    upcast.has_inline_media,
                    upcast.searchable_override.as_deref(),
                ])?;
                read_ins.execute(params![&row.id[..], row.is_read])?;
                if is_channel {
                    slot_ins.execute(params![
                        &row.id[..],
                        &raw_legacy_radio_id[..],
                        row.channel_id.as_ref().map(|b| &b[..]),
                        row.channel_index,
                    ])?;
                } else {
                    slot_del.execute([&row.id[..]])?;
                }
                if (row.link_preview_image_data.is_some() || row.link_preview_icon_data.is_some())
                    && let Some(url) = row
                        .link_preview_url
                        .as_deref()
                        .filter(|u| !u.trim().is_empty())
                {
                    preview_stmt.execute(params![
                        url,
                        row.link_preview_title.as_deref(),
                        row.link_preview_image_data.as_deref(),
                        row.link_preview_icon_data.as_deref(),
                        created_at_ms,
                    ])?;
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
        let sql = "INSERT INTO _mig_message_repeats (raw_id, message_id, received_at_ms, path_nodes, path_length, snr, rssi, has_rx_log_entry)
            VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8);";
        self.ingest_each(rows, cancel, sql, |stmt, row| {
            check_finite(row.received_at, "received_at")?;
            check_opt_finite(row.snr, "snr")?;
            let received_at_ms = secs_f64_to_ms_clamped(row.received_at);
            Ok(stmt.execute(params![
                &row.id[..],
                &row.message_id[..],
                received_at_ms,
                &row.path_nodes,
                row.path_length,
                row.snr,
                row.rssi,
                i64::from(row.rx_log_entry_id.is_some()),
            ])?)
        })
    }

    pub fn ingest_reactions_batch(
        &mut self,
        rows: &[ReactionMigrationRow],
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
                "INSERT INTO _mig_reactions (
                     raw_id, message_id, radio_id, legacy_radio_id, contact_id, channel_id,
                     channel_index, emoji, sender_name, message_hash, raw_text, received_at_ms,
                     status_raw_value, failure_seen
                 ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14);",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                check_finite(row.received_at, "received_at")?;
                let received_at_ms = secs_f64_to_ms_clamped(row.received_at);
                let status = match row.status_raw_value {
                    Some(raw) => ReactionStatus::from_sql_i64(raw)?,
                    None => ReactionStatus::Incoming,
                };
                let raw_legacy_radio_id = row.legacy_radio_id.unwrap_or(row.radio_id);
                count += stmt.execute(params![
                    &row.id[..],
                    &row.message_id[..],
                    &row.radio_id[..],
                    &raw_legacy_radio_id[..],
                    row.contact_id.as_ref().map(|b| &b[..]),
                    row.channel_id.as_ref().map(|b| &b[..]),
                    row.channel_index,
                    &row.emoji,
                    &row.sender_name,
                    &row.message_hash,
                    &row.raw_text,
                    received_at_ms,
                    status.as_i64(),
                    row.failure_seen,
                ])?;
            }
        }
        tx.commit()?;
        Ok(count)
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
            let mut room_stmt = tx.prepare(
                "INSERT INTO room_memberships (
                     id, radio_id, public_key, name, latitude, longitude,
                     permission_level_raw_value, last_connected_ms, unread_count,
                     notification_level, is_pinned, last_message_date_ms
                 ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12)
                 ON CONFLICT(id) DO UPDATE SET
                     name=excluded.name,
                     latitude=excluded.latitude, longitude=excluded.longitude,
                     permission_level_raw_value=MAX(room_memberships.permission_level_raw_value, excluded.permission_level_raw_value),
                     last_connected_ms=CASE
                         WHEN room_memberships.last_connected_ms IS NULL THEN excluded.last_connected_ms
                         WHEN excluded.last_connected_ms IS NULL THEN room_memberships.last_connected_ms
                         ELSE MAX(room_memberships.last_connected_ms, excluded.last_connected_ms)
                     END,
                     unread_count=MAX(room_memberships.unread_count, excluded.unread_count),
                     notification_level=CASE
                         WHEN room_memberships.notification_level = 2 AND excluded.notification_level != 2
                             THEN excluded.notification_level
                         ELSE room_memberships.notification_level
                     END,
                     is_pinned=MAX(room_memberships.is_pinned, excluded.is_pinned),
                     last_message_date_ms=CASE
                         WHEN room_memberships.last_message_date_ms IS NULL THEN excluded.last_message_date_ms
                         WHEN excluded.last_message_date_ms IS NULL THEN room_memberships.last_message_date_ms
                         ELSE MAX(room_memberships.last_message_date_ms, excluded.last_message_date_ms)
                     END
                 ON CONFLICT(radio_id, public_key) DO UPDATE SET
                     name=excluded.name,
                     latitude=excluded.latitude, longitude=excluded.longitude,
                     permission_level_raw_value=MAX(room_memberships.permission_level_raw_value, excluded.permission_level_raw_value),
                     last_connected_ms=CASE
                         WHEN room_memberships.last_connected_ms IS NULL THEN excluded.last_connected_ms
                         WHEN excluded.last_connected_ms IS NULL THEN room_memberships.last_connected_ms
                         ELSE MAX(room_memberships.last_connected_ms, excluded.last_connected_ms)
                     END,
                     unread_count=MAX(room_memberships.unread_count, excluded.unread_count),
                     notification_level=CASE
                         WHEN room_memberships.notification_level = 2 AND excluded.notification_level != 2
                             THEN excluded.notification_level
                         ELSE room_memberships.notification_level
                     END,
                     is_pinned=MAX(room_memberships.is_pinned, excluded.is_pinned),
                     last_message_date_ms=CASE
                         WHEN room_memberships.last_message_date_ms IS NULL THEN excluded.last_message_date_ms
                         WHEN excluded.last_message_date_ms IS NULL THEN room_memberships.last_message_date_ms
                         ELSE MAX(room_memberships.last_message_date_ms, excluded.last_message_date_ms)
                     END
                 RETURNING id;",
            )?;
            let mut room_map_stmt = tx.prepare(
                "INSERT OR REPLACE INTO _mig_room_membership_id_map (legacy_id, canonical_id)
                 VALUES (?1, ?2);",
            )?;
            let mut cursor_stmt = tx.prepare(
                "INSERT INTO local_room_sync_cursors (room_membership_id, last_sync_timestamp_secs)
                 VALUES (?1, ?2)
                 ON CONFLICT(room_membership_id) DO UPDATE SET
                     last_sync_timestamp_secs = MAX(local_room_sync_cursors.last_sync_timestamp_secs, excluded.last_sync_timestamp_secs);",
            )?;
            let mut admin_stmt = tx.prepare(
                "INSERT INTO remote_admin_targets (
                     id, radio_id, public_key, name, role_raw_value,
                     latitude, longitude, permission_level_raw_value, last_connected_ms
                 ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9)
                 ON CONFLICT(id) DO UPDATE SET
                     name=excluded.name,
                     role_raw_value=excluded.role_raw_value, latitude=excluded.latitude,
                     longitude=excluded.longitude,
                     permission_level_raw_value=MAX(remote_admin_targets.permission_level_raw_value, excluded.permission_level_raw_value),
                     last_connected_ms=CASE
                         WHEN remote_admin_targets.last_connected_ms IS NULL THEN excluded.last_connected_ms
                         WHEN excluded.last_connected_ms IS NULL THEN remote_admin_targets.last_connected_ms
                         ELSE MAX(remote_admin_targets.last_connected_ms, excluded.last_connected_ms)
                     END
                 ON CONFLICT(radio_id, public_key) DO UPDATE SET
                     name=excluded.name,
                     role_raw_value=excluded.role_raw_value, latitude=excluded.latitude,
                     longitude=excluded.longitude,
                     permission_level_raw_value=MAX(remote_admin_targets.permission_level_raw_value, excluded.permission_level_raw_value),
                     last_connected_ms=CASE
                         WHEN remote_admin_targets.last_connected_ms IS NULL THEN excluded.last_connected_ms
                         WHEN excluded.last_connected_ms IS NULL THEN remote_admin_targets.last_connected_ms
                         ELSE MAX(remote_admin_targets.last_connected_ms, excluded.last_connected_ms)
                     END;",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                check_finite(row.latitude, "latitude")?;
                check_finite(row.longitude, "longitude")?;
                check_opt_finite(row.last_connected_date, "last_connected_date")?;
                check_opt_finite(row.last_message_date, "last_message_date")?;
                let canonical_radio_id = resolve_radio_id_tx(&tx, row.radio_id)?;
                let last_connected_ms = row.last_connected_date.map(secs_f64_to_ms_clamped);
                let last_message_date_ms = row.last_message_date.map(secs_f64_to_ms_clamped);
                if !(REMOTE_NODE_ROLE_REPEATER..=REMOTE_NODE_ROLE_SENSOR)
                    .contains(&row.role_raw_value)
                {
                    return Err(StorageError::InvalidData("invalid legacy remote node role"));
                }
                if row.permission_level_raw_value > ROOM_PERMISSION_ADMIN {
                    return Err(StorageError::InvalidData(
                        "invalid legacy room permission level",
                    ));
                }
                if row.role_raw_value == REMOTE_NODE_ROLE_ROOM_SERVER {
                    let notif =
                        normalize_notification_level(row.notification_level, row.legacy_is_muted);
                    let canonical_room_id =
                        derive_room_membership_id(&canonical_radio_id, &row.public_key);
                    let surviving_id = room_stmt.query_row(
                        params![
                            &canonical_room_id[..],
                            &canonical_radio_id[..],
                            &row.public_key,
                            &row.name,
                            row.latitude,
                            row.longitude,
                            row.permission_level_raw_value,
                            last_connected_ms,
                            row.unread_count,
                            notif,
                            row.is_pinned,
                            last_message_date_ms,
                        ],
                        |r| blob_uuid(r, 0),
                    )?;
                    room_map_stmt.execute(params![&row.id[..], &surviving_id[..]])?;
                    room_map_stmt.execute(params![&surviving_id[..], &surviving_id[..]])?;
                    if row.last_sync_timestamp > 0 {
                        cursor_stmt.execute(params![&surviving_id[..], row.last_sync_timestamp])?;
                    }
                    if row.permission_level_raw_value == ROOM_PERMISSION_ADMIN {
                        let admin_id =
                            derive_remote_admin_target_id(&canonical_radio_id, &row.public_key);
                        admin_stmt.execute(params![
                            &admin_id[..],
                            &canonical_radio_id[..],
                            &row.public_key,
                            &row.name,
                            row.role_raw_value,
                            row.latitude,
                            row.longitude,
                            row.permission_level_raw_value,
                            last_connected_ms,
                        ])?;
                    }
                } else {
                    let admin_id =
                        derive_remote_admin_target_id(&canonical_radio_id, &row.public_key);
                    admin_stmt.execute(params![
                        &admin_id[..],
                        &canonical_radio_id[..],
                        &row.public_key,
                        &row.name,
                        row.role_raw_value,
                        row.latitude,
                        row.longitude,
                        row.permission_level_raw_value,
                        last_connected_ms,
                    ])?;
                }
            }
        }
        tx.commit()?;
        Ok(rows.len())
    }
}
