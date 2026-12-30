use crate::backup::dto::{RoomMessageStatus, TraceHashWidth};
use crate::backup::serde_codecs::secs_f64_to_ms_clamped;
use crate::backup::wire_v1_v2::{
    WireNodeStatusSnapshotV1V2, WireTelemetrySnapshotEntryV1V2, upcast_legacy_room_post_author,
};
use crate::codec::uuid_v4::UuidBytes;
use crate::codec::uuid_v5::{
    derive_blocked_channel_sender_id, derive_discovered_node_id, derive_trace_path_id,
};
use crate::db::blob_uuid;
use crate::error::StorageError;
use crate::migration::ingest_core::resolve_radio_id_tx;
use crate::migration::local_store::{
    LocalMigrationWriter, check_cancel, check_finite, check_opt_finite, normalize_out_path_length,
};
use crate::migration::records_local::{
    BlockedChannelSenderMigrationRow, DiscoveredNodeMigrationRow, NodeStatusSnapshotMigrationRow,
    RoomMessageMigrationRow, SavedTracePathMigrationRow, TracePathRunMigrationRow,
};
use crate::store::messages::compute_text_searchable_override;
use mc1_codecs::media::has_inline_media_text;
use rusqlite::{OptionalExtension, TransactionBehavior, params};
use std::sync::atomic::AtomicBool;

impl LocalMigrationWriter {
    pub fn ingest_room_messages_batch(
        &mut self,
        rows: &[RoomMessageMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        check_cancel(cancel)?;
        let sql = "INSERT INTO _mig_room_messages (
                raw_id, session_id, author_kind, author_key_prefix, author_name, text,
                timestamp, created_at_ms, deduplication_key, status, ack_code, round_trip_time,
                retry_attempt, max_retry_attempts, failure_seen, has_inline_media,
                searchable_text_override
            ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17);";
        self.ingest_each(rows, cancel, sql, |stmt, row| {
            check_finite(row.created_at, "created_at")?;
            let created_at_ms = secs_f64_to_ms_clamped(row.created_at);
            let author = upcast_legacy_room_post_author(row.is_from_self, &row.author_key_prefix);
            let author_name = (!author.is_self())
                .then_some(row.author_name.as_deref())
                .flatten();
            let status = RoomMessageStatus::from_legacy_i64(author.is_self(), row.status_raw_value)
                .ok_or(StorageError::InvalidData(
                    "invalid legacy room message status",
                ))?;
            let has_inline_media = has_inline_media_text(&row.text);
            let searchable_override = compute_text_searchable_override(&row.text);
            Ok(stmt.execute(params![
                &row.id[..],
                &row.session_id[..],
                author.sql_kind(),
                author.sql_prefix_bytes(),
                author_name,
                &row.text,
                row.timestamp,
                created_at_ms,
                &row.deduplication_key,
                status.as_sql_str(),
                row.ack_code,
                row.round_trip_time,
                row.retry_attempt,
                row.max_retry_attempts,
                row.failure_seen,
                has_inline_media,
                searchable_override.as_deref(),
            ])?)
        })
    }

    pub fn ingest_saved_trace_paths_batch(
        &mut self,
        rows: &[SavedTracePathMigrationRow],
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
                "INSERT INTO saved_trace_paths (id, radio_id, name, path_bytes, hash_width, is_auto_return, created_at_ms)
                 VALUES (?1,?2,?3,?4,?5,?6,?7)
                 ON CONFLICT(id) DO UPDATE SET
                     radio_id=excluded.radio_id,
                     name=excluded.name,
                     path_bytes=excluded.path_bytes,
                     hash_width=excluded.hash_width,
                     is_auto_return=excluded.is_auto_return,
                     created_at_ms=MIN(saved_trace_paths.created_at_ms, excluded.created_at_ms);",
            )?;
            let mut map_stmt = tx.prepare(
                "INSERT OR REPLACE INTO _mig_trace_path_id_map (legacy_id, canonical_id)
                 VALUES (?1, ?2);",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                check_finite(row.created_date, "created_date")?;
                let created_at_ms = secs_f64_to_ms_clamped(row.created_date);
                let hash_width = TraceHashWidth::from_i64(row.hash_size)
                    .ok_or(StorageError::InvalidData("invalid trace hash width"))?;
                let canonical_radio_id = resolve_radio_id_tx(&tx, row.radio_id)?;
                let canonical_id = derive_trace_path_id(
                    &canonical_radio_id,
                    &row.path_bytes,
                    hash_width.byte_len(),
                );
                count += stmt.execute(params![
                    &canonical_id[..],
                    &canonical_radio_id[..],
                    &row.name,
                    &row.path_bytes,
                    hash_width.as_i64(),
                    false,
                    created_at_ms
                ])?;
                map_stmt.execute(params![&row.id[..], &canonical_id[..]])?;
                map_stmt.execute(params![&canonical_id[..], &canonical_id[..]])?;
            }
        }
        tx.commit()?;
        Ok(count)
    }

    pub fn ingest_trace_path_runs_batch(
        &mut self,
        rows: &[TracePathRunMigrationRow],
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
            let mut find_map = tx.prepare(
                "SELECT canonical_id FROM _mig_trace_path_id_map WHERE legacy_id = ?1 LIMIT 1;",
            )?;
            let mut stmt = tx.prepare(
                "INSERT OR IGNORE INTO trace_path_runs (id, saved_path_id, run_at_ms, success, round_trip_ms, hops_data, end_snr)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7);",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                let Some(parent_id) = row.saved_path_id else {
                    continue;
                };
                check_finite(row.date, "date")?;
                check_opt_finite(row.end_snr, "end_snr")?;
                for &hop in &row.hops_snr {
                    check_finite(hop, "hops_snr")?;
                }
                let canonical_parent_id: UuidBytes = find_map
                    .query_row([&parent_id[..]], |r| blob_uuid(r, 0))
                    .optional()?
                    .unwrap_or(parent_id);
                let run_at_ms = secs_f64_to_ms_clamped(row.date);
                let hops_data = serde_json::to_vec(&row.hops_snr)?;
                count += stmt.execute(params![
                    &row.id[..],
                    &canonical_parent_id[..],
                    run_at_ms,
                    row.success,
                    row.round_trip_ms,
                    &hops_data,
                    row.end_snr
                ])?;
            }
        }
        tx.commit()?;
        Ok(count)
    }

    pub fn ingest_blocked_channel_senders_batch(
        &mut self,
        rows: &[BlockedChannelSenderMigrationRow],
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
                "INSERT INTO blocked_channel_senders (id, name, radio_id, blocked_at_ms)
                 VALUES (?1, ?2, ?3, ?4)
                 ON CONFLICT(id) DO UPDATE SET
                     blocked_at_ms = MIN(blocked_channel_senders.blocked_at_ms, excluded.blocked_at_ms)
                 ON CONFLICT(radio_id, name) DO UPDATE SET
                     blocked_at_ms = MIN(blocked_channel_senders.blocked_at_ms, excluded.blocked_at_ms);",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                check_finite(row.date_blocked, "date_blocked")?;
                let canonical_radio_id = resolve_radio_id_tx(&tx, row.radio_id)?;
                let trimmed_name = row.name.trim();
                let canonical_id =
                    derive_blocked_channel_sender_id(&canonical_radio_id, trimmed_name);
                let blocked_at_ms = secs_f64_to_ms_clamped(row.date_blocked);
                count += stmt.execute(params![
                    &canonical_id[..],
                    trimmed_name,
                    &canonical_radio_id[..],
                    blocked_at_ms
                ])?;
            }
        }
        tx.commit()?;
        Ok(count)
    }

    pub fn ingest_node_status_snapshots_batch(
        &mut self,
        rows: &[NodeStatusSnapshotMigrationRow],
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
                "INSERT OR REPLACE INTO local_node_status_snapshots (id, timestamp_ms, node_public_key, self_radio_id, sample_kind, battery_millivolts, last_snr, last_rssi, noise_floor, uptime_seconds, rx_airtime_seconds, packets_sent, packets_received, receive_errors, sent_direct, sent_flood, received_direct, received_flood, direct_duplicates, flood_duplicates, posted_count, post_push_count, neighbor_snapshots_json, telemetry_entries_json, latitude, longitude, altitude)
                 VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24,?25,?26,?27);",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                check_finite(row.timestamp, "timestamp")?;
                check_opt_finite(row.last_snr, "last_snr")?;
                check_opt_finite(row.latitude, "latitude")?;
                check_opt_finite(row.longitude, "longitude")?;
                check_opt_finite(row.altitude, "altitude")?;
                for entry in row.neighbor_snapshots.iter().flatten() {
                    check_finite(entry.snr, "neighbor_snr")?;
                }
                for entry in row.telemetry_entries.iter().flatten() {
                    check_finite(entry.value, "telemetry_value")?;
                }
                let mapped_self_radio_id = row
                    .self_radio_id
                    .map(|rid| resolve_radio_id_tx(&tx, rid))
                    .transpose()?;
                let wire = WireNodeStatusSnapshotV1V2 {
                    altitude: row.altitude,
                    battery_millivolts: row.battery_millivolts,
                    direct_duplicates: row.direct_duplicates,
                    flood_duplicates: row.flood_duplicates,
                    id: row.id,
                    last_rssi: row
                        .last_rssi
                        .map(|v| v.clamp(i64::from(i16::MIN), i64::from(i16::MAX)) as i16),
                    last_snr: row.last_snr,
                    latitude: row.latitude,
                    longitude: row.longitude,
                    neighbor_snapshots: row.neighbor_snapshots.clone(),
                    node_public_key: row.node_public_key.clone(),
                    noise_floor: row.noise_floor,
                    packets_received: row.packets_received,
                    packets_sent: row.packets_sent,
                    post_push_count: row.post_push_count,
                    posted_count: row.posted_count,
                    receive_errors: row.receive_errors,
                    received_direct: row.received_direct,
                    received_flood: row.received_flood,
                    rx_airtime_seconds: row.rx_airtime_seconds,
                    self_radio_id: mapped_self_radio_id,
                    sent_direct: row.sent_direct,
                    sent_flood: row.sent_flood,
                    telemetry_entries: row.telemetry_entries.as_ref().map(|entries| {
                        entries
                            .iter()
                            .map(|e| WireTelemetrySnapshotEntryV1V2 {
                                channel: e.channel,
                                entry_type: e.entry_type.clone(),
                                value: e.value,
                            })
                            .collect()
                    }),
                    timestamp: row.timestamp,
                    uptime_seconds: row.uptime_seconds,
                };
                for snap in wire.into_modality_snapshots() {
                    let neighbors_json = snap
                        .neighbor_snapshots
                        .as_ref()
                        .map(serde_json::to_string)
                        .transpose()?;
                    let telemetry_json = snap
                        .telemetry_entries
                        .as_ref()
                        .map(serde_json::to_string)
                        .transpose()?;
                    count += stmt.execute(crate::store::diagnostics::snapshot_params!(
                        snap,
                        snap.sample_kind.as_sql_str(),
                        neighbors_json.as_deref(),
                        telemetry_json.as_deref()
                    ))?;
                }
            }
        }
        tx.commit()?;
        Ok(count)
    }

    pub fn ingest_discovered_nodes_batch(
        &mut self,
        rows: &[DiscoveredNodeMigrationRow],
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
                "INSERT INTO local_discovered_nodes (id, radio_id, public_key, name, type_raw_value, last_heard_ms, last_advert_timestamp, latitude, longitude, out_path_length, out_path, inbound_hop_count, inbound_hop_advert_timestamp)
                 VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13)
                 ON CONFLICT(id) DO UPDATE SET
                     name = CASE WHEN excluded.last_heard_ms >= local_discovered_nodes.last_heard_ms THEN excluded.name ELSE local_discovered_nodes.name END,
                     type_raw_value = CASE WHEN excluded.last_heard_ms >= local_discovered_nodes.last_heard_ms THEN excluded.type_raw_value ELSE local_discovered_nodes.type_raw_value END,
                     last_heard_ms = MAX(local_discovered_nodes.last_heard_ms, excluded.last_heard_ms),
                     last_advert_timestamp = MAX(local_discovered_nodes.last_advert_timestamp, excluded.last_advert_timestamp),
                     latitude = CASE WHEN excluded.last_heard_ms >= local_discovered_nodes.last_heard_ms THEN excluded.latitude ELSE local_discovered_nodes.latitude END,
                     longitude = CASE WHEN excluded.last_heard_ms >= local_discovered_nodes.last_heard_ms THEN excluded.longitude ELSE local_discovered_nodes.longitude END,
                     out_path_length = CASE WHEN excluded.last_heard_ms >= local_discovered_nodes.last_heard_ms THEN excluded.out_path_length ELSE local_discovered_nodes.out_path_length END,
                     out_path = CASE WHEN excluded.last_heard_ms >= local_discovered_nodes.last_heard_ms THEN excluded.out_path ELSE local_discovered_nodes.out_path END,
                     inbound_hop_count = COALESCE(excluded.inbound_hop_count, local_discovered_nodes.inbound_hop_count),
                     inbound_hop_advert_timestamp = COALESCE(excluded.inbound_hop_advert_timestamp, local_discovered_nodes.inbound_hop_advert_timestamp)
                 ON CONFLICT(radio_id, public_key) DO UPDATE SET
                     name = CASE WHEN excluded.last_heard_ms >= local_discovered_nodes.last_heard_ms THEN excluded.name ELSE local_discovered_nodes.name END,
                     type_raw_value = CASE WHEN excluded.last_heard_ms >= local_discovered_nodes.last_heard_ms THEN excluded.type_raw_value ELSE local_discovered_nodes.type_raw_value END,
                     last_heard_ms = MAX(local_discovered_nodes.last_heard_ms, excluded.last_heard_ms),
                     last_advert_timestamp = MAX(local_discovered_nodes.last_advert_timestamp, excluded.last_advert_timestamp),
                     latitude = CASE WHEN excluded.last_heard_ms >= local_discovered_nodes.last_heard_ms THEN excluded.latitude ELSE local_discovered_nodes.latitude END,
                     longitude = CASE WHEN excluded.last_heard_ms >= local_discovered_nodes.last_heard_ms THEN excluded.longitude ELSE local_discovered_nodes.longitude END,
                     out_path_length = CASE WHEN excluded.last_heard_ms >= local_discovered_nodes.last_heard_ms THEN excluded.out_path_length ELSE local_discovered_nodes.out_path_length END,
                     out_path = CASE WHEN excluded.last_heard_ms >= local_discovered_nodes.last_heard_ms THEN excluded.out_path ELSE local_discovered_nodes.out_path END,
                     inbound_hop_count = COALESCE(excluded.inbound_hop_count, local_discovered_nodes.inbound_hop_count),
                     inbound_hop_advert_timestamp = COALESCE(excluded.inbound_hop_advert_timestamp, local_discovered_nodes.inbound_hop_advert_timestamp);",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                check_finite(row.last_heard, "last_heard")?;
                check_finite(row.latitude, "latitude")?;
                check_finite(row.longitude, "longitude")?;
                let canonical_radio_id = resolve_radio_id_tx(&tx, row.radio_id)?;
                let canonical_id = derive_discovered_node_id(&canonical_radio_id, &row.public_key);
                let last_heard_ms = secs_f64_to_ms_clamped(row.last_heard);
                count += stmt.execute(params![
                    &canonical_id[..],
                    &canonical_radio_id[..],
                    &row.public_key,
                    &row.name,
                    row.type_raw_value,
                    last_heard_ms,
                    row.last_advert_timestamp,
                    row.latitude,
                    row.longitude,
                    normalize_out_path_length(row.out_path_length),
                    &row.out_path,
                    row.inbound_hop_count,
                    row.inbound_hop_advert_timestamp,
                ])?;
            }
        }
        tx.commit()?;
        Ok(count)
    }
}
