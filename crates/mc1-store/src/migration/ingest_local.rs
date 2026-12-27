use crate::error::StorageError;
use crate::migration::local_store::{
    LocalMigrationWriter, check_cancel, check_finite, check_opt_finite,
};
use crate::migration::records_local::{
    LinkPreviewDataMigrationRow, PendingSendMigrationRow, pack_ack_codes,
};
use rusqlite::params;
use std::sync::atomic::AtomicBool;

impl LocalMigrationWriter {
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
}
