use crate::custom_types::UuidBytes;
use crate::error::{FfiError, lock_unpoisoned};
use crate::runtime::{FfiCancelToken, Mc1Runtime};
use mc1_store::db::StoragePaths;
use mc1_store::migration::{
    BlockedChannelSenderMigrationRow, ChannelMigrationRow, ContactAvatarMigrationRow,
    ContactMigrationRow, DebugLogEntryMigrationRow, DeviceMigrationRow, DiscoveredNodeMigrationRow,
    LinkPreviewDataMigrationRow, LocalMigrationWriter, MessageMigrationRow,
    MessageRepeatMigrationRow, NodeStatusSnapshotMigrationRow, PendingRadioEraseMigrationRow,
    PendingSendMigrationRow, ReactionMigrationRow, RecentlyBlockedMessageMigrationRow,
    RemoteNodeSessionMigrationRow, RoomMessageMigrationRow, RxLogEntryMigrationRow,
    SavedTracePathMigrationRow, TracePathRunMigrationRow,
};
use mc1_store::store::messages::LegacyMessagePreviewBlobs;
use std::sync::{Arc, Mutex};

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiMigrationTable {
    Devices,
    ContactAvatars,
    Contacts,
    Channels,
    Messages,
    MessageRepeats,
    Reactions,
    RemoteNodeSessions,
    RoomMessages,
    SavedTracePaths,
    TracePathRuns,
    BlockedChannelSenders,
    NodeStatusSnapshots,
    DiscoveredNodes,
    RxLogEntries,
    DebugLogEntries,
    LinkPreviewData,
    PendingRadioErases,
    PendingSends,
    RecentlyBlockedMessages,
}

#[derive(uniffi::Object)]
pub struct FfiLocalMigrationWriter {
    inner: Mutex<Option<LocalMigrationWriter>>,
}

fn parse_rows<T: serde::de::DeserializeOwned>(json: &str) -> Result<Vec<T>, FfiError> {
    serde_json::from_str(json).map_err(|e| FfiError::InvalidArgument {
        detail: format!("invalid migration batch json: {e}"),
    })
}

#[uniffi::export]
impl FfiLocalMigrationWriter {
    #[uniffi::constructor]
    pub fn create(
        db_dir: String,
        staging_dir: String,
        now_secs: f64,
    ) -> Result<Arc<Self>, FfiError> {
        crate::logging::init_logging_once();
        let paths = StoragePaths::new(db_dir, staging_dir);
        let writer = LocalMigrationWriter::create(&paths, now_secs)?;
        Ok(Arc::new(Self {
            inner: Mutex::new(Some(writer)),
        }))
    }

    pub fn ingest_json_batch(
        &self,
        table: FfiMigrationTable,
        rows_json: String,
        cancel: Arc<FfiCancelToken>,
    ) -> Result<u32, FfiError> {
        let mut guard = lock_unpoisoned(&self.inner);
        let w = guard.as_mut().ok_or_else(|| FfiError::InvalidState {
            detail: "migration writer has already been finalized or aborted".to_owned(),
        })?;
        let flag = cancel.flag();
        macro_rules! ingest {
            ($row:ty, $method:ident) => {{
                let rows: Vec<$row> = parse_rows(&rows_json)?;
                w.$method(&rows, flag)?
            }};
        }
        let count = match table {
            FfiMigrationTable::Devices => ingest!(DeviceMigrationRow, ingest_devices_batch),
            FfiMigrationTable::ContactAvatars => {
                ingest!(ContactAvatarMigrationRow, ingest_contact_avatars_batch)
            }
            FfiMigrationTable::Contacts => ingest!(ContactMigrationRow, ingest_contacts_batch),
            FfiMigrationTable::Channels => ingest!(ChannelMigrationRow, ingest_channels_batch),
            FfiMigrationTable::Messages => ingest!(MessageMigrationRow, ingest_messages_batch),
            FfiMigrationTable::MessageRepeats => {
                ingest!(MessageRepeatMigrationRow, ingest_message_repeats_batch)
            }
            FfiMigrationTable::Reactions => ingest!(ReactionMigrationRow, ingest_reactions_batch),
            FfiMigrationTable::RemoteNodeSessions => {
                ingest!(
                    RemoteNodeSessionMigrationRow,
                    ingest_remote_node_sessions_batch
                )
            }
            FfiMigrationTable::RoomMessages => {
                ingest!(RoomMessageMigrationRow, ingest_room_messages_batch)
            }
            FfiMigrationTable::SavedTracePaths => {
                ingest!(SavedTracePathMigrationRow, ingest_saved_trace_paths_batch)
            }
            FfiMigrationTable::TracePathRuns => {
                ingest!(TracePathRunMigrationRow, ingest_trace_path_runs_batch)
            }
            FfiMigrationTable::BlockedChannelSenders => {
                ingest!(
                    BlockedChannelSenderMigrationRow,
                    ingest_blocked_channel_senders_batch
                )
            }
            FfiMigrationTable::NodeStatusSnapshots => {
                ingest!(
                    NodeStatusSnapshotMigrationRow,
                    ingest_node_status_snapshots_batch
                )
            }
            FfiMigrationTable::DiscoveredNodes => {
                ingest!(DiscoveredNodeMigrationRow, ingest_discovered_nodes_batch)
            }
            FfiMigrationTable::RxLogEntries => {
                ingest!(RxLogEntryMigrationRow, ingest_rx_log_entries_batch)
            }
            FfiMigrationTable::DebugLogEntries => {
                ingest!(DebugLogEntryMigrationRow, ingest_debug_log_entries_batch)
            }
            FfiMigrationTable::LinkPreviewData => {
                ingest!(LinkPreviewDataMigrationRow, ingest_link_preview_data_batch)
            }
            FfiMigrationTable::PendingRadioErases => {
                ingest!(
                    PendingRadioEraseMigrationRow,
                    ingest_pending_radio_erases_batch
                )
            }
            FfiMigrationTable::PendingSends => {
                ingest!(PendingSendMigrationRow, ingest_pending_sends_batch)
            }
            FfiMigrationTable::RecentlyBlockedMessages => {
                ingest!(
                    RecentlyBlockedMessageMigrationRow,
                    ingest_recently_blocked_messages_batch
                )
            }
        };
        Ok(u32::try_from(count).unwrap_or(u32::MAX))
    }

    pub fn finalize(
        &self,
        fingerprint: String,
        archive_prior_epoch_secs: Option<i64>,
        cancel: Arc<FfiCancelToken>,
    ) -> Result<Option<String>, FfiError> {
        let writer = lock_unpoisoned(&self.inner)
            .take()
            .ok_or_else(|| FfiError::InvalidState {
                detail: "migration writer has already been finalized or aborted".to_owned(),
            })?;
        Ok(writer.finalize_with_archive(&fingerprint, archive_prior_epoch_secs, cancel.flag())?)
    }

    pub fn abort(&self) {
        drop(lock_unpoisoned(&self.inner).take());
    }
}

#[uniffi::export]
impl Mc1Runtime {
    pub fn fetch_legacy_message_preview_blobs(
        &self,
        radio_id: UuidBytes,
        message_id: UuidBytes,
    ) -> Result<Option<LegacyMessagePreviewBlobs>, FfiError> {
        self.with_store(|s| Ok(s.fetch_legacy_message_preview_blobs(radio_id, message_id)?))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn migration_writer_initializes_logging_and_captures_malformed_ack_warning() {
        let dir = tempfile::tempdir().unwrap();
        let db_dir = dir.path().join("db");
        let staging_dir = dir.path().join("staging");
        std::fs::create_dir_all(&db_dir).unwrap();
        std::fs::create_dir_all(&staging_dir).unwrap();

        let writer = FfiLocalMigrationWriter::create(
            db_dir.to_string_lossy().into_owned(),
            staging_dir.to_string_lossy().into_owned(),
            1_700_000_000.0,
        )
        .unwrap();

        let row = PendingSendMigrationRow {
            id: [1u8; 16],
            radio_id: [2u8; 16],
            message_id: [3u8; 16],
            kind_raw_value: 0,
            contact_id: Some([4u8; 16]),
            channel_index: None,
            is_resend: false,
            is_single_attempt: false,
            message_text: "hello".to_owned(),
            message_timestamp: 1_700_000_000,
            local_node_name: None,
            sequence: 1,
            enqueued_at: 1_700_000_000.0,
            attempt_count: Some(1),
            next_wire_attempt: 0,
            ack_codes: Some(vec![vec![0xAA, 0xBB]]),
            ack_sent_at: None,
            ack_deadline: None,
        };
        let rows_json = serde_json::to_string(&[row]).unwrap();
        let count = writer
            .ingest_json_batch(
                FfiMigrationTable::PendingSends,
                rows_json,
                FfiCancelToken::new(),
            )
            .unwrap();
        assert_eq!(count, 1);

        let lines = crate::diagnostics_log_snapshot();
        assert!(
            lines.iter().any(|l| {
                l.contains("[WARN]")
                    && l.contains("dropped malformed pending send ack_codes during migration")
                    && l.contains("dropped=1")
                    && l.contains("kept=0")
            }),
            "expected malformed ack_codes warning in diagnostics ring, got:\n{}",
            lines.join("\n")
        );
        writer.abort();
    }
}
