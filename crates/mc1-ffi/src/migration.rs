use crate::error::{FfiError, lock_unpoisoned};
use crate::runtime::FfiCancelToken;
use mc1_store::channel_slots::{is_empty_zero_secret_channel, normalize_legacy_channel_secret};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::codec::uuid_v5::{
    derive_channel_id, derive_contact_id, derive_radio_id_or_legacy_fallback,
};
use mc1_store::db::StoragePaths;
use mc1_store::migration::{
    BlockedChannelSenderMigrationRow, ChannelMigrationRow, ContactAvatarMigrationRow,
    ContactMigrationRow, DeviceMigrationRow, DiscoveredNodeMigrationRow,
    LinkPreviewDataMigrationRow, LocalMigrationWriter, MessageMigrationRow,
    MessageRepeatMigrationRow, MigrationStoreProbe, NodeStatusSnapshotMigrationRow,
    PendingRadioEraseMigrationRow, PendingSendMigrationRow, ReactionMigrationRow,
    RemoteNodeSessionMigrationRow, RoomMessageMigrationRow, SavedTracePathMigrationRow,
    TextRulesMigrationRow, TracePathRunMigrationRow,
    clear_migration_pending_user_defaults_remap as store_clear_migration_pending_user_defaults_remap,
    probe_migration_store_state as store_probe_migration_store_state,
};
use std::path::Path;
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
    LinkPreviewData,
    PendingSends,
    PendingRadioErases,
    TextRules,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiMigrationStoreProbe {
    MissingOrEmpty,
    Committed {
        fingerprint: String,
        pending_user_defaults_remap_json: Option<String>,
    },
    FreshRuntimeStore,
    UncommittedOrInvalid,
}

fn parse_uuid_bytes(raw: &[u8], field: &str) -> Result<UuidBytes, FfiError> {
    raw.try_into().map_err(|_| FfiError::InvalidArgument {
        detail: format!("{field} must be 16 bytes, got {}", raw.len()),
    })
}

#[uniffi::export]
pub fn migration_derive_radio_id(
    public_key: Vec<u8>,
    legacy_radio_id: Vec<u8>,
) -> Result<Vec<u8>, FfiError> {
    let legacy = parse_uuid_bytes(&legacy_radio_id, "legacy_radio_id")?;
    Ok(derive_radio_id_or_legacy_fallback(&public_key, &legacy).to_vec())
}

#[uniffi::export]
pub fn migration_derive_contact_id(
    canonical_radio_id: Vec<u8>,
    contact_public_key: Vec<u8>,
) -> Result<Vec<u8>, FfiError> {
    let radio_id = parse_uuid_bytes(&canonical_radio_id, "canonical_radio_id")?;
    Ok(derive_contact_id(&radio_id, &contact_public_key).to_vec())
}

#[uniffi::export]
pub fn migration_derive_channel_id(
    canonical_radio_id: Vec<u8>,
    slot_index: u8,
    name: String,
    raw_secret: Vec<u8>,
) -> Result<Option<Vec<u8>>, FfiError> {
    let radio_id = parse_uuid_bytes(&canonical_radio_id, "canonical_radio_id")?;
    if is_empty_zero_secret_channel(&name, &raw_secret) {
        return Ok(None);
    }
    let norm_secret = normalize_legacy_channel_secret(&name, &raw_secret, Some(slot_index));
    if norm_secret.is_empty() {
        return Ok(None);
    }
    Ok(Some(derive_channel_id(&radio_id, &norm_secret).to_vec()))
}

#[uniffi::export]
pub fn probe_migration_store_state(db_dir: String) -> FfiMigrationStoreProbe {
    match store_probe_migration_store_state(Path::new(&db_dir)) {
        MigrationStoreProbe::MissingOrEmpty => FfiMigrationStoreProbe::MissingOrEmpty,
        MigrationStoreProbe::Committed {
            fingerprint,
            pending_user_defaults_remap_json,
        } => FfiMigrationStoreProbe::Committed {
            fingerprint,
            pending_user_defaults_remap_json,
        },
        MigrationStoreProbe::FreshRuntimeStore => FfiMigrationStoreProbe::FreshRuntimeStore,
        MigrationStoreProbe::UncommittedOrInvalid => FfiMigrationStoreProbe::UncommittedOrInvalid,
    }
}

#[uniffi::export]
pub fn clear_migration_pending_user_defaults_remap(db_dir: String) -> Result<(), FfiError> {
    Ok(store_clear_migration_pending_user_defaults_remap(
        Path::new(&db_dir),
    )?)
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

    pub fn set_pending_user_defaults_remap(&self, remap_json: String) -> Result<(), FfiError> {
        let mut guard = lock_unpoisoned(&self.inner);
        let w = guard.as_mut().ok_or_else(|| FfiError::InvalidState {
            detail: "migration writer has already been finalized or aborted".to_owned(),
        })?;
        w.set_pending_user_defaults_remap(remap_json);
        Ok(())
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
            FfiMigrationTable::LinkPreviewData => {
                ingest!(LinkPreviewDataMigrationRow, ingest_link_preview_data_batch)
            }
            FfiMigrationTable::PendingSends => {
                ingest!(PendingSendMigrationRow, ingest_pending_sends_batch)
            }
            FfiMigrationTable::PendingRadioErases => {
                ingest!(
                    PendingRadioEraseMigrationRow,
                    ingest_pending_radio_erases_batch
                )
            }
            FfiMigrationTable::TextRules => {
                ingest!(TextRulesMigrationRow, ingest_text_rules_batch)
            }
        };
        Ok(u32::try_from(count).unwrap_or(u32::MAX))
    }

    pub fn finalize(
        &self,
        fingerprint: String,
        cancel: Arc<FfiCancelToken>,
    ) -> Result<(), FfiError> {
        let writer = lock_unpoisoned(&self.inner)
            .take()
            .ok_or_else(|| FfiError::InvalidState {
                detail: "migration writer has already been finalized or aborted".to_owned(),
            })?;
        Ok(writer.finalize(&fingerprint, cancel.flag())?)
    }

    pub fn abort(&self) {
        drop(lock_unpoisoned(&self.inner).take());
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use mc1_store::channel_slots::PUBLIC_CHANNEL_SECRET;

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
            legacy_radio_id: None,
            message_id: [3u8; 16],
            kind_raw_value: 0,
            contact_id: Some([4u8; 16]),
            channel_id: None,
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

    #[test]
    fn ffi_migration_derive_helpers_and_probe_clear_roundtrip() {
        let legacy_rid = vec![0x11; 16];
        let pk = vec![0x42; 32];
        let derived_rid = migration_derive_radio_id(pk.clone(), legacy_rid.clone()).unwrap();
        assert_eq!(
            derived_rid,
            derive_radio_id_or_legacy_fallback(&pk, &[0x11; 16])
        );
        let keyless_rid = migration_derive_radio_id(vec![0u8; 32], legacy_rid.clone()).unwrap();
        assert_eq!(
            keyless_rid,
            derive_radio_id_or_legacy_fallback(&[0u8; 32], &[0x11; 16])
        );

        let contact_pk = vec![0x55; 32];
        let derived_cid =
            migration_derive_contact_id(derived_rid.clone(), contact_pk.clone()).unwrap();
        let rid_arr: UuidBytes = derived_rid.clone().try_into().unwrap();
        assert_eq!(derived_cid, derive_contact_id(&rid_arr, &contact_pk));

        let healed_public =
            migration_derive_channel_id(derived_rid.clone(), 0, "Public".to_owned(), vec![0u8; 16])
                .unwrap()
                .unwrap();
        assert_eq!(
            healed_public,
            derive_channel_id(&rid_arr, &PUBLIC_CHANNEL_SECRET)
        );
        assert_eq!(
            migration_derive_channel_id(derived_rid.clone(), 1, String::new(), vec![0u8; 16])
                .unwrap(),
            None
        );
        assert_eq!(
            migration_derive_channel_id(derived_rid.clone(), 1, "Empty".to_owned(), Vec::new())
                .unwrap(),
            None
        );

        let dir = tempfile::tempdir().unwrap();
        let db_dir = dir.path().join("db");
        let staging_dir = dir.path().join("staging");
        std::fs::create_dir_all(&db_dir).unwrap();
        std::fs::create_dir_all(&staging_dir).unwrap();
        let db_str = db_dir.to_string_lossy().into_owned();
        let st_str = staging_dir.to_string_lossy().into_owned();

        assert_eq!(
            probe_migration_store_state(db_str.clone()),
            FfiMigrationStoreProbe::MissingOrEmpty
        );
        std::fs::write(db_dir.join("mc1.sqlite"), b"not-sqlite").unwrap();
        assert_eq!(
            probe_migration_store_state(db_str.clone()),
            FfiMigrationStoreProbe::UncommittedOrInvalid
        );

        let writer =
            FfiLocalMigrationWriter::create(db_str.clone(), st_str.clone(), 1_700_000_000.0)
                .unwrap();
        writer
            .set_pending_user_defaults_remap("{\"radio\":{}}".to_owned())
            .unwrap();
        let erase = PendingRadioEraseMigrationRow {
            radio_id: [0x99; 16],
            bluetooth_peripheral_id: Some([0x77; 16]),
            bluetooth_mac: None,
            radio_name: "ErasedNode".to_owned(),
            is_factory_reset: Some(true),
        };
        assert_eq!(
            writer
                .ingest_json_batch(
                    FfiMigrationTable::PendingRadioErases,
                    serde_json::to_string(&[erase]).unwrap(),
                    FfiCancelToken::new(),
                )
                .unwrap(),
            1
        );
        writer
            .finalize("fp-1".to_owned(), FfiCancelToken::new())
            .unwrap();

        assert_eq!(
            probe_migration_store_state(db_str.clone()),
            FfiMigrationStoreProbe::Committed {
                fingerprint: "fp-1".to_owned(),
                pending_user_defaults_remap_json: Some("{\"radio\":{}}".to_owned()),
            }
        );
        let reopened =
            FfiLocalMigrationWriter::create(db_str.clone(), st_str, 1_700_000_001.0).unwrap();
        reopened.abort();

        clear_migration_pending_user_defaults_remap(db_str.clone()).unwrap();
        assert_eq!(
            probe_migration_store_state(db_str),
            FfiMigrationStoreProbe::Committed {
                fingerprint: "fp-1".to_owned(),
                pending_user_defaults_remap_json: None,
            }
        );
    }
}
