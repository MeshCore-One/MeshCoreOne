use crate::error::StorageError;
use crate::migration::local_store::{
    LocalMigrationWriter, check_cancel, check_finite, check_opt_finite, normalize_out_path_length,
};
use crate::migration::records_local::{
    BlockedChannelSenderMigrationRow, DiscoveredNodeMigrationRow, NodeStatusSnapshotMigrationRow,
    RoomMessageMigrationRow, SavedTracePathMigrationRow, TracePathRunMigrationRow,
};
use rusqlite::params;
use std::sync::atomic::AtomicBool;

impl LocalMigrationWriter {
    pub fn ingest_room_messages_batch(
        &mut self,
        rows: &[RoomMessageMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        check_cancel(cancel)?;
        let sql = "INSERT OR IGNORE INTO room_messages (id, session_id, author_key_prefix, author_name, text, timestamp, created_at, is_from_self, deduplication_key, status_raw_value, ack_code, round_trip_time, retry_attempt, max_retry_attempts, failure_seen) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15);";
        self.ingest_each(rows, cancel, sql, |stmt, row| {
            check_finite(row.created_at, "created_at")?;
            Ok(stmt.execute(crate::store::rooms::room_message_params!(row))?)
        })
    }

    pub fn ingest_saved_trace_paths_batch(
        &mut self,
        rows: &[SavedTracePathMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        check_cancel(cancel)?;
        let sql = "INSERT OR REPLACE INTO saved_trace_paths (id, radio_id, name, path_bytes, hash_size, created_date) VALUES (?1,?2,?3,?4,?5,?6);";
        self.ingest_each(rows, cancel, sql, |stmt, row| {
            check_finite(row.created_date, "created_date")?;
            Ok(stmt.execute(params![
                &row.id[..],
                &row.radio_id[..],
                &row.name,
                &row.path_bytes,
                row.hash_size,
                row.created_date
            ])?)
        })
    }

    pub fn ingest_trace_path_runs_batch(
        &mut self,
        rows: &[TracePathRunMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        check_cancel(cancel)?;
        let sql = "INSERT OR IGNORE INTO trace_path_runs (id, saved_path_id, date, success, round_trip_ms, hops_data, end_snr) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7);";
        self.ingest_each(rows, cancel, sql, |stmt, row| {
            let Some(parent_id) = row.saved_path_id else {
                return Ok(0);
            };
            check_finite(row.date, "date")?;
            check_opt_finite(row.end_snr, "end_snr")?;
            for &hop in &row.hops_snr {
                check_finite(hop, "hops_snr")?;
            }
            let hops_data = serde_json::to_vec(&row.hops_snr)?;
            Ok(stmt.execute(params![
                &row.id[..],
                &parent_id[..],
                row.date,
                row.success,
                row.round_trip_ms,
                &hops_data,
                row.end_snr
            ])?)
        })
    }

    pub fn ingest_blocked_channel_senders_batch(
        &mut self,
        rows: &[BlockedChannelSenderMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        let sql = "INSERT OR REPLACE INTO blocked_channel_senders (id, name, radio_id, date_blocked) VALUES (?1,?2,?3,?4);";
        self.ingest_each(rows, cancel, sql, |stmt, row| {
            check_finite(row.date_blocked, "date_blocked")?;
            Ok(stmt.execute(params![
                &row.id[..],
                &row.name,
                &row.radio_id[..],
                row.date_blocked
            ])?)
        })
    }

    pub fn ingest_node_status_snapshots_batch(
        &mut self,
        rows: &[NodeStatusSnapshotMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        let sql = "INSERT OR REPLACE INTO node_status_snapshots (id, timestamp, node_public_key, self_radio_id, battery_millivolts, last_snr, last_rssi, noise_floor, uptime_seconds, rx_airtime_seconds, packets_sent, packets_received, receive_errors, sent_direct, sent_flood, received_direct, received_flood, direct_duplicates, flood_duplicates, posted_count, post_push_count, neighbor_snapshots_json, telemetry_entries_json, latitude, longitude, altitude) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24,?25,?26);";
        self.ingest_each(rows, cancel, sql, |stmt, row| {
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
            let neighbors_json = row
                .neighbor_snapshots
                .as_ref()
                .map(serde_json::to_string)
                .transpose()?;
            let telemetry_json = row
                .telemetry_entries
                .as_ref()
                .map(serde_json::to_string)
                .transpose()?;
            Ok(stmt.execute(crate::store::diagnostics::snapshot_params!(
                row,
                neighbors_json.as_deref(),
                telemetry_json.as_deref()
            ))?)
        })
    }

    pub fn ingest_discovered_nodes_batch(
        &mut self,
        rows: &[DiscoveredNodeMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        let sql = "INSERT OR REPLACE INTO discovered_nodes (id, radio_id, public_key, name, type_raw_value, last_heard, last_advert_timestamp, latitude, longitude, out_path_length, out_path, inbound_hop_count, inbound_hop_advert_timestamp) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13);";
        self.ingest_each(rows, cancel, sql, |stmt, row| {
            check_finite(row.last_heard, "last_heard")?;
            check_finite(row.latitude, "latitude")?;
            check_finite(row.longitude, "longitude")?;
            Ok(stmt.execute(params![
                &row.id[..],
                &row.radio_id[..],
                &row.public_key,
                &row.name,
                row.type_raw_value,
                row.last_heard,
                row.last_advert_timestamp,
                row.latitude,
                row.longitude,
                normalize_out_path_length(row.out_path_length),
                &row.out_path,
                row.inbound_hop_count,
                row.inbound_hop_advert_timestamp,
            ])?)
        })
    }
}
