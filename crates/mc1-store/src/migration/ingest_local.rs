use crate::backup::serde_codecs::secs_f64_to_ms_clamped;
use crate::error::StorageError;
use crate::migration::local_store::{
    LocalMigrationWriter, check_cancel, check_finite, check_opt_finite,
};
use crate::migration::records_local::{
    LinkPreviewDataMigrationRow, PendingRadioEraseMigrationRow, PendingSendMigrationRow,
    TextRulesMigrationRow, pack_ack_codes,
};
use crate::store::text_rules::replace_text_rules_tx;
use crate::text_rules::{TextRule, TextRuleLookIn, TextRuleMatchKind, TextRulesKind};
use rusqlite::{TransactionBehavior, params};
use std::sync::atomic::AtomicBool;

impl LocalMigrationWriter {
    pub fn ingest_link_preview_data_batch(
        &mut self,
        rows: &[LinkPreviewDataMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        let sql = "INSERT OR REPLACE INTO local_link_preview_data (url, title, image_data, icon_data, image_width, image_height, fetched_at_ms) VALUES (?1,?2,?3,?4,?5,?6,?7);";
        self.ingest_each(rows, cancel, sql, |stmt, row| {
            Ok(stmt.execute(params![
                &row.url,
                row.title.as_deref(),
                row.image_data.as_deref(),
                row.icon_data.as_deref(),
                row.image_width,
                row.image_height,
                row.fetched_at_ms
            ])?)
        })
    }

    pub fn ingest_pending_sends_batch(
        &mut self,
        rows: &[PendingSendMigrationRow],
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
                "INSERT OR IGNORE INTO _mig_pending_sends (id, radio_id, legacy_radio_id, target_id, kind_raw_value, contact_id, channel_id, channel_index, is_resend, is_single_attempt, message_text, message_timestamp, local_node_name, sequence, enqueued_at_ms, attempt_count, next_wire_attempt, ack_codes, ack_sent_at_ms, ack_deadline_ms)
                 VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20);",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                let Some(attempt_count) = row.attempt_count else {
                    continue;
                };
                check_finite(row.enqueued_at, "enqueued_at")?;
                check_opt_finite(row.ack_sent_at, "ack_sent_at")?;
                check_opt_finite(row.ack_deadline, "ack_deadline")?;
                let enqueued_at_ms = secs_f64_to_ms_clamped(row.enqueued_at);
                let ack_sent_at_ms = row.ack_sent_at.map(secs_f64_to_ms_clamped);
                let ack_deadline_ms = row.ack_deadline.map(secs_f64_to_ms_clamped);
                let raw_legacy_radio_id = row.legacy_radio_id.unwrap_or(row.radio_id);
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
                count += stmt.execute(params![
                    &row.id[..],
                    &row.radio_id[..],
                    &raw_legacy_radio_id[..],
                    &row.message_id[..],
                    row.kind_raw_value,
                    row.contact_id.as_ref().map(|b| &b[..]),
                    row.channel_id.as_ref().map(|b| &b[..]),
                    row.channel_index,
                    row.is_resend,
                    row.is_single_attempt,
                    &row.message_text,
                    row.message_timestamp,
                    row.local_node_name.as_deref(),
                    row.sequence,
                    enqueued_at_ms,
                    attempt_count,
                    row.next_wire_attempt,
                    ack_blob.as_deref(),
                    ack_sent_at_ms,
                    ack_deadline_ms,
                ])?;
            }
        }
        tx.commit()?;
        Ok(count)
    }

    pub fn ingest_pending_radio_erases_batch(
        &mut self,
        rows: &[PendingRadioEraseMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        let sql = "INSERT OR REPLACE INTO _mig_pending_radio_erases (
                radio_id, bluetooth_peripheral_id, bluetooth_mac, radio_name, is_factory_reset
            ) VALUES (?1, ?2, ?3, ?4, ?5);";
        self.ingest_each(rows, cancel, sql, |stmt, row| {
            Ok(stmt.execute(params![
                &row.radio_id[..],
                row.bluetooth_peripheral_id.as_ref().map(|b| &b[..]),
                row.bluetooth_mac.as_deref(),
                &row.radio_name,
                row.is_factory_reset,
            ])?)
        })
    }

    pub fn ingest_text_rules_batch(
        &mut self,
        rows: &[TextRulesMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        check_cancel(cancel)?;
        if rows.is_empty() {
            return Ok(0);
        }
        let tx = self
            .conn_mut()?
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        {
            let mut sel_stmt = tx.prepare(
                "INSERT INTO _mig_text_rules_selections (kind, mode, fixed_keys_json)
                 VALUES (?1, ?2, ?3)
                 ON CONFLICT(kind) DO UPDATE SET
                     mode = excluded.mode,
                     fixed_keys_json = excluded.fixed_keys_json;",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                let mut parsed_rules = Vec::with_capacity(row.rules.len());
                for entry in &row.rules {
                    let look_in = TextRuleLookIn::from_wire_str(&entry.look_in)
                        .ok_or(StorageError::InvalidData("unknown text_rule look_in"))?;
                    let match_kind = TextRuleMatchKind::from_wire_str(&entry.match_kind)
                        .ok_or(StorageError::InvalidData("unknown text_rule match_kind"))?;
                    parsed_rules.push(TextRule {
                        id: entry.id,
                        phrase: entry.phrase.clone(),
                        look_in,
                        match_kind,
                    });
                }
                replace_text_rules_tx(&tx, &parsed_rules)?;
                for sel in &row.selections {
                    let kind = TextRulesKind::from_wire_str(&sel.kind)
                        .ok_or(StorageError::InvalidData("unknown text_rules kind"))?;
                    let mode = match sel.mode.as_str() {
                        "off" | "all" | "fixed" => sel.mode.as_str(),
                        _ => {
                            return Err(StorageError::InvalidData(
                                "unknown text_rules selection mode",
                            ));
                        }
                    };
                    let fixed_keys_json = serde_json::to_string(&sel.fixed_keys)?;
                    sel_stmt.execute(params![kind.as_sql_str(), mode, &fixed_keys_json])?;
                }
            }
        }
        tx.commit()?;
        Ok(rows.len())
    }
}
