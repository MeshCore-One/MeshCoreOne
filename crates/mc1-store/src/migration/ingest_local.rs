use crate::error::StorageError;
use crate::migration::local_store::{
    LocalMigrationWriter, check_cancel, check_finite, check_opt_finite,
};
use crate::migration::records_local::{
    DebugLogEntryMigrationRow, LinkPreviewDataMigrationRow, PendingRadioEraseMigrationRow,
    PendingSendMigrationRow, RecentlyBlockedMessageMigrationRow, RxLogEntryMigrationRow,
    pack_ack_codes,
};
use crate::text_rules::{TextRuleMatch, utf16_highlight_to_utf8};
use rusqlite::params;
use std::sync::atomic::AtomicBool;

impl LocalMigrationWriter {
    pub fn ingest_rx_log_entries_batch(
        &mut self,
        rows: &[RxLogEntryMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        self.ingest_each(
            rows,
            cancel,
            crate::store::diagnostics::RX_LOG_INSERT_SQL,
            |stmt, row| {
                check_finite(row.received_at, "received_at")?;
                check_opt_finite(row.snr, "snr")?;
                let matches_json = serde_json::to_string(&row.region_scope_matches)?;
                Ok(stmt.execute(crate::store::diagnostics::rx_log_params!(
                    row,
                    &matches_json
                ))?)
            },
        )
    }

    pub fn ingest_debug_log_entries_batch(
        &mut self,
        rows: &[DebugLogEntryMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        let sql = "INSERT OR REPLACE INTO debug_log_entries (id, timestamp, level, subsystem, category, message) VALUES (?1,?2,?3,?4,?5,?6);";
        self.ingest_each(rows, cancel, sql, |stmt, row| {
            check_finite(row.timestamp, "timestamp")?;
            Ok(stmt.execute(params![
                &row.id[..],
                row.timestamp,
                row.level,
                &row.subsystem,
                &row.category,
                &row.message
            ])?)
        })
    }

    pub fn ingest_link_preview_data_batch(
        &mut self,
        rows: &[LinkPreviewDataMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        let sql = "INSERT OR REPLACE INTO link_preview_data (url, title, image_data, icon_data, image_width, image_height, fetched_at) VALUES (?1,?2,?3,?4,?5,?6,?7);";
        self.ingest_each(rows, cancel, sql, |stmt, row| {
            check_finite(row.fetched_at, "fetched_at")?;
            Ok(stmt.execute(params![
                &row.url,
                row.title.as_deref(),
                row.image_data.as_deref(),
                row.icon_data.as_deref(),
                row.image_width,
                row.image_height,
                row.fetched_at
            ])?)
        })
    }

    pub fn ingest_pending_radio_erases_batch(
        &mut self,
        rows: &[PendingRadioEraseMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        let sql = "INSERT OR REPLACE INTO pending_radio_erases (radio_id, device_id, pairing_id, radio_name, is_factory_reset) VALUES (?1,?2,?3,?4,?5);";
        self.ingest_each(rows, cancel, sql, |stmt, row| {
            Ok(stmt.execute(params![
                &row.radio_id[..],
                &row.device_id[..],
                &row.pairing_id[..],
                &row.radio_name,
                row.is_factory_reset
            ])?)
        })
    }

    pub fn ingest_pending_sends_batch(
        &mut self,
        rows: &[PendingSendMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        check_cancel(cancel)?;
        let sql = "INSERT OR IGNORE INTO pending_sends (id, radio_id, message_id, kind_raw_value, contact_id, channel_index, is_resend, is_single_attempt, message_text, message_timestamp, local_node_name, sequence, enqueued_at, attempt_count, next_wire_attempt, ack_codes, ack_sent_at, ack_deadline) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18);";
        self.ingest_each(rows, cancel, sql, |stmt, row| {
            let Some(attempt_count) = row.attempt_count else {
                return Ok(0);
            };
            check_finite(row.enqueued_at, "enqueued_at")?;
            check_opt_finite(row.ack_sent_at, "ack_sent_at")?;
            check_opt_finite(row.ack_deadline, "ack_deadline")?;
            let ack_blob = match row.ack_codes.as_deref() {
                Some(codes) => {
                    let valid: Vec<Vec<u8>> =
                        codes.iter().filter(|c| c.len() == 4).cloned().collect();
                    let dropped = codes.len() - valid.len();
                    if dropped > 0 {
                        crate::mc1_log!(
                            tracing::Level::WARN,
                            "dropped malformed pending send ack_codes during migration",
                            pub dropped = dropped,
                            pub kept = valid.len()
                        );
                    }
                    if valid.is_empty() {
                        None
                    } else {
                        Some(pack_ack_codes(&valid)?)
                    }
                }
                None => None,
            };
            Ok(stmt.execute(crate::store::messages::pending_send_params!(
                row,
                row.sequence,
                attempt_count,
                ack_blob.as_deref()
            ))?)
        })
    }

    pub fn ingest_recently_blocked_messages_batch(
        &mut self,
        rows: &[RecentlyBlockedMessageMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        let sql = "INSERT OR REPLACE INTO recently_blocked_messages (id, radio_id, conversation_id, sender_prefix, sender_timestamp, text_type_raw_value, wire_text, arrived_at, body, sender, conversation_name, radio_name, match_data, contact_id) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14);";
        self.ingest_each(rows, cancel, sql, |stmt, row| {
            check_finite(row.arrived_at, "arrived_at")?;
            let normalized_match =
                if let Ok(mut parsed) = serde_json::from_slice::<TextRuleMatch>(&row.match_data) {
                    parsed.body_highlights = parsed
                        .body_highlights
                        .into_iter()
                        .filter_map(|h| utf16_highlight_to_utf8(&row.body, h))
                        .collect();
                    if let Some(sender) = row.sender.as_deref() {
                        parsed.sender_highlights = parsed
                            .sender_highlights
                            .into_iter()
                            .filter_map(|h| utf16_highlight_to_utf8(sender, h))
                            .collect();
                    }
                    serde_json::to_vec(&parsed)?
                } else {
                    row.match_data.clone()
                };
            Ok(
                stmt.execute(crate::store::text_rules::recently_blocked_params!(
                    row,
                    &normalized_match
                ))?,
            )
        })
    }
}
