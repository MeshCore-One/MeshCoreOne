use crate::backup::{
    UnlinkGuard,
    dto::{
        BackupManifest, DeviceDto, MessageDto, RadioEndpoint, SavedTracePathDto, TraceHashWidth,
        WifiEndpoint,
    },
    preferences::BackupUserDefaultsDto,
    serde_codecs::serialize_finite_number,
};
use crate::db::{SqliteStore, blob_uuid};
use crate::error::{BackupError, StorageError};
use crate::store::{
    channels::{CHANNEL_EXPORT_SELECT_COLS, map_channel_row},
    contacts::map_contact_row as store_map_contact_row,
    devices::{RADIO_SELECT_COLS, map_radio_row},
    diagnostics::{SNAPSHOT_SELECT_COLS, map_snapshot_row, map_trace_run_row},
    discovered_nodes::{DISCOVERED_NODE_SELECT_COLS, map_discovered_node_row},
    messages::{
        map_message_repeat_row, map_message_row as store_map_message_row, message_select_no_preview,
    },
    reactions::{REACTION_SELECT_COLS, map_reaction_row},
    rooms::{
        REMOTE_ADMIN_TARGET_SELECT_COLS, ROOM_MEMBERSHIP_EXPORT_SELECT_COLS,
        map_remote_admin_target_row, map_room_membership_row, map_room_message_row,
    },
    text_rules::{BLOCKED_SENDER_SELECT_COLS, map_blocked_sender_row},
};
use flate2::{Compression, write::DeflateEncoder};
use rusqlite::{Row, Statement, Transaction};
use serde::{Serialize, Serializer};
use std::fs::{self, File, OpenOptions};
use std::io::{BufWriter, ErrorKind, Write};
use std::path::{Path, PathBuf};
use std::sync::{
    Arc,
    atomic::{AtomicBool, AtomicU64, Ordering},
};

pub(crate) const SELECT_CONTACTS: &str = "SELECT c.id, c.radio_id, c.public_key, c.name, c.type_raw_value, c.flags, c.out_path_length, c.out_path, c.last_advert_timestamp, c.latitude, c.longitude, c.rf_last_modified_secs, c.last_heard_timestamp, c.nickname, c.is_blocked, c.is_muted, c.is_pinned, c.last_message_date_ms, c.unread_count, c.unread_mention_count, c.ocv_preset, c.custom_ocv_array_string, c.is_my_node, c.my_node_firmware_version, c.user_updated_at_ms, c.last_read_sort_date_ms, c.last_read_message_id, c.has_unread_reminder, ca.image_data FROM contacts c LEFT JOIN contact_avatars ca ON ca.public_key = c.public_key;";
pub(crate) const SELECT_MESSAGE_REPEATS: &str = "SELECT mr.id, mr.message_id, mr.received_at_ms, mr.path_nodes, mr.path_length, mr.snr, mr.rssi, mr.rx_log_entry_id FROM message_repeats mr WHERE EXISTS (SELECT 1 FROM messages m WHERE m.id = mr.message_id);";
pub(crate) const SELECT_ROOM_MESSAGES: &str = "SELECT rm.admitted_seq, rm.id, rm.room_membership_id, rm.author_kind, rm.author_key_prefix, rm.author_name, rm.text, rm.timestamp, rm.created_at_ms, rm.deduplication_key, rm.status, rm.ack_code, rm.round_trip_time, rm.retry_attempt, rm.max_retry_attempts, rm.failure_seen, rm.has_inline_media, rm.updated_at_ms FROM room_messages rm WHERE EXISTS (SELECT 1 FROM room_memberships m WHERE m.id = rm.room_membership_id);";
pub(crate) const SELECT_SAVED_TRACE_PATHS: &str = "SELECT id, radio_id, name, path_bytes, hash_width, is_auto_return, created_at_ms, updated_at_ms FROM saved_trace_paths;";
pub(crate) const SELECT_TRACE_PATH_RUNS: &str = "SELECT id, run_at_ms, success, round_trip_ms, hops_data, end_snr FROM trace_path_runs WHERE saved_path_id = ?1 ORDER BY run_at_ms ASC, id ASC;";

const CANCEL_POLL_INTERVAL: usize = 500;
static EXPORT_TMP_SEQ: AtomicU64 = AtomicU64::new(0);

pub(crate) fn map_export_device_row(
    row: &Row<'_>,
    wifi_stmt: &mut Statement<'_>,
    reg_stmt: &mut Statement<'_>,
) -> Result<DeviceDto, BackupError> {
    let mut dto = map_radio_row(row)?;
    let mut wifi_rows = wifi_stmt.query([&dto.radio_id[..]])?;
    while let Some(r) = wifi_rows.next()? {
        dto.endpoints.push(RadioEndpoint::Wifi(WifiEndpoint {
            host: r.get(0)?,
            port: r.get(1)?,
            display_name: r.get(2)?,
        }));
    }
    let mut reg_rows = reg_stmt.query([&dto.radio_id[..]])?;
    while let Some(r) = reg_rows.next()? {
        dto.known_regions.push(r.get(0)?);
    }
    Ok(dto.redacted_for_backup())
}

pub(crate) fn map_export_contact_row(
    row: &Row<'_>,
) -> Result<crate::backup::dto::ContactDto, BackupError> {
    let mut dto = store_map_contact_row(row)?;
    dto.avatar_image_data = row.get(28)?;
    Ok(dto)
}

pub(crate) fn map_export_message_row(row: &Row<'_>) -> Result<MessageDto, BackupError> {
    let mut dto = store_map_message_row(row)?;
    dto.deduplication_key = None;
    Ok(dto)
}

pub(crate) fn map_trace_path_row(
    row: &Row<'_>,
    run_stmt: &mut Statement<'_>,
) -> Result<SavedTracePathDto, BackupError> {
    let id = blob_uuid(row, 0)?;
    let mut runs_rows = run_stmt.query([&id[..]])?;
    let mut runs = Vec::new();
    while let Some(r) = runs_rows.next()? {
        runs.push(map_trace_run_row(r, 0)?);
    }
    let raw_width: i64 = row.get(4)?;
    let hash_width = TraceHashWidth::from_i64(raw_width)
        .ok_or(StorageError::InvalidData("invalid trace hash width"))?;
    Ok(SavedTracePathDto {
        id,
        radio_id: blob_uuid(row, 1)?,
        name: row.get(2)?,
        path_bytes: row.get(3)?,
        hash_width,
        is_auto_return: row.get(5)?,
        created_at_ms: row.get(6)?,
        updated_at_ms: row.get(7)?,
        runs,
    })
}

pub(crate) fn query_version_and_manifest(
    tx: &Transaction<'_>,
) -> Result<(i64, BackupManifest), BackupError> {
    let count_sql = |sql: &str| -> Result<u64, BackupError> {
        let n: i64 = tx.query_row(sql, [], |r| r.get(0))?;
        u64::try_from(n).map_err(|_| BackupError::CorruptedManifest)
    };
    let count = |table: &str| -> Result<u64, BackupError> {
        count_sql(&format!("SELECT COUNT(*) FROM {table};"))
    };
    Ok((
        3,
        BackupManifest {
            blocked_channel_sender_count: count("blocked_channel_senders")?,
            channel_count: count("channels")?,
            contact_count: count("contacts")?,
            device_count: count("radios")?,
            discovered_node_count: count("local_discovered_nodes")?,
            message_count: count("messages")?,
            message_repeat_count: count_sql(
                "SELECT COUNT(*) FROM message_repeats mr WHERE EXISTS (SELECT 1 FROM messages m WHERE m.id = mr.message_id);",
            )?,
            node_status_snapshot_count: count("local_node_status_snapshots")?,
            reaction_count: count_sql(
                "SELECT COUNT(*) FROM reactions WHERE EXISTS (SELECT 1 FROM messages m WHERE m.id = reactions.message_id);",
            )?,
            remote_admin_target_count: count("remote_admin_targets")?,
            room_membership_count: count("room_memberships")?,
            room_message_count: count_sql(
                "SELECT COUNT(*) FROM room_messages rm WHERE EXISTS (SELECT 1 FROM room_memberships m WHERE m.id = rm.room_membership_id);",
            )?,
            saved_trace_path_count: count("saved_trace_paths")?,
        },
    ))
}

struct FiniteNumber(f64);

impl Serialize for FiniteNumber {
    fn serialize<S: Serializer>(&self, s: S) -> Result<S::Ok, S::Error> {
        serialize_finite_number(self.0, s)
    }
}

#[derive(Debug, Clone)]
pub struct ExportMetadata {
    pub export_date: f64,
    pub app_version: String,
    pub app_build: String,
    pub user_defaults: Option<BackupUserDefaultsDto>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ExportResult {
    pub version: i64,
    pub manifest: BackupManifest,
}

fn check_export_cancel(cancel: &AtomicBool, bg_cancel: &AtomicBool) -> Result<(), BackupError> {
    if cancel.load(Ordering::Acquire) || bg_cancel.load(Ordering::Acquire) {
        return Err(BackupError::Cancelled);
    }
    Ok(())
}

fn create_unique_export_tmp(output_path: &Path) -> Result<(PathBuf, File), BackupError> {
    if let Some(parent) = output_path.parent()
        && !parent.as_os_str().is_empty()
    {
        fs::create_dir_all(parent)?;
    }
    let pid = std::process::id();
    let base = output_path
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("export");
    for _ in 0..64 {
        let seq = EXPORT_TMP_SEQ.fetch_add(1, Ordering::Relaxed);
        let name = format!("{base}.{pid}-{seq}.mc1backup.tmp");
        let tmp_path = match output_path.parent() {
            Some(parent) if !parent.as_os_str().is_empty() => parent.join(name),
            _ => PathBuf::from(name),
        };
        match OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&tmp_path)
        {
            Ok(file) => return Ok((tmp_path, file)),
            Err(err) if err.kind() == ErrorKind::AlreadyExists => continue,
            Err(err) => return Err(err.into()),
        }
    }
    Err(BackupError::ExportFailed(
        "failed to allocate unique temporary export path".to_owned(),
    ))
}

fn export_parent_dir(output_path: &Path) -> &Path {
    match output_path.parent() {
        Some(parent) if !parent.as_os_str().is_empty() => parent,
        _ => Path::new("."),
    }
}

fn write_to_unique_tmp(
    output_path: &Path,
    write_fn: impl FnOnce(&mut File) -> Result<ExportResult, BackupError>,
) -> Result<ExportResult, BackupError> {
    let _staging_lock = crate::db::acquire_staging_shared_lock_dir(export_parent_dir(output_path))?;
    let (tmp_path, mut file) = create_unique_export_tmp(output_path)?;
    let mut guard = UnlinkGuard::new(tmp_path.clone(), None);
    let exported = write_fn(&mut file)?;
    file.sync_all()?;
    drop(file);
    fs::rename(&tmp_path, output_path)?;
    guard.disarm();
    Ok(exported)
}

fn finish_deflate_writer<W: Write>(
    mut buf_writer: BufWriter<DeflateEncoder<W>>,
) -> Result<(), BackupError> {
    buf_writer.flush()?;
    let mut inner_writer = buf_writer
        .into_inner()
        .map_err(|e| BackupError::Io(e.into_error()))?
        .finish()?;
    inner_writer.flush()?;
    Ok(())
}

pub fn export_backup_to_path(
    store: &SqliteStore,
    output_path: &Path,
    meta: &ExportMetadata,
    cancel: &AtomicBool,
) -> Result<ExportResult, BackupError> {
    write_to_unique_tmp(output_path, |file| export_backup(store, file, meta, cancel))
}

pub fn export_backup<W: Write>(
    store: &SqliteStore,
    writer: W,
    meta: &ExportMetadata,
    cancel: &AtomicBool,
) -> Result<ExportResult, BackupError> {
    let bg_cancel = Arc::new(AtomicBool::new(false));
    let _token_guard = store.register_cancel_token(&bg_cancel)?;
    check_export_cancel(cancel, &bg_cancel)?;

    let (exported, buf_writer) = store
        .try_with_read_tx::<(ExportResult, BufWriter<DeflateEncoder<W>>), BackupError, _>(|tx| {
            check_export_cancel(cancel, &bg_cancel)?;
            let has_erase: bool = tx.query_row(
                "SELECT EXISTS(SELECT 1 FROM local_pending_radio_erases);",
                [],
                |r| r.get(0),
            )?;
            if has_erase {
                return Err(StorageError::RadioErasePending.into());
            }
            let mut buf_writer =
                BufWriter::new(DeflateEncoder::new(writer, Compression::default()));
            let exported = write_envelope(tx, &mut buf_writer, meta, cancel, &bg_cancel)?;
            Ok((exported, buf_writer))
        })?;
    finish_deflate_writer(buf_writer)?;
    Ok(exported)
}

fn write_json_array<W: Write, T: Serialize>(
    w: &mut W,
    tx: &Transaction<'_>,
    cancel: &AtomicBool,
    bg_cancel: &AtomicBool,
    sql: &str,
    mut mapper: impl FnMut(&Row<'_>) -> Result<T, BackupError>,
) -> Result<(), BackupError> {
    check_export_cancel(cancel, bg_cancel)?;
    w.write_all(b"[")?;
    let mut stmt = tx.prepare(sql)?;
    let mut rows = stmt.query([])?;
    let mut n = 0usize;
    while let Some(row) = rows.next()? {
        if n.is_multiple_of(CANCEL_POLL_INTERVAL) {
            check_export_cancel(cancel, bg_cancel)?;
        }
        if n > 0 {
            w.write_all(b",")?;
        }
        let item = mapper(row)?;
        serde_json::to_writer(&mut *w, &item)?;
        n += 1;
    }
    w.write_all(b"]")?;
    Ok(())
}

fn write_envelope<W: Write>(
    tx: &Transaction<'_>,
    w: &mut W,
    meta: &ExportMetadata,
    cancel: &AtomicBool,
    bg_cancel: &AtomicBool,
) -> Result<ExportResult, BackupError> {
    check_export_cancel(cancel, bg_cancel)?;
    let (version, manifest) = query_version_and_manifest(tx)?;
    let channels_sql = format!("SELECT {CHANNEL_EXPORT_SELECT_COLS} FROM channels;");
    let devices_sql = format!("SELECT {RADIO_SELECT_COLS} FROM radios;");
    let discovered_sql =
        format!("SELECT {DISCOVERED_NODE_SELECT_COLS} FROM local_discovered_nodes;");
    let snapshots_sql = format!("SELECT {SNAPSHOT_SELECT_COLS} FROM local_node_status_snapshots;");
    let reactions_sql = format!(
        "SELECT {REACTION_SELECT_COLS} FROM reactions WHERE EXISTS (SELECT 1 FROM messages m WHERE m.id = reactions.message_id);"
    );
    let admin_targets_sql =
        format!("SELECT {REMOTE_ADMIN_TARGET_SELECT_COLS} FROM remote_admin_targets;");
    let room_memberships_sql =
        format!("SELECT {ROOM_MEMBERSHIP_EXPORT_SELECT_COLS} FROM room_memberships;");
    let blocked_sql = format!("SELECT {BLOCKED_SENDER_SELECT_COLS} FROM blocked_channel_senders;");

    let mut first = true;
    w.write_all(b"{")?;
    let mut write_key = |w: &mut W, key: &str| -> Result<(), BackupError> {
        if !first {
            w.write_all(b",")?;
        }
        first = false;
        serde_json::to_writer(&mut *w, key)?;
        w.write_all(b":")?;
        Ok(())
    };

    macro_rules! emit_val {
        ($key:literal, $val:expr) => {
            write_key(w, $key)?;
            serde_json::to_writer(&mut *w, $val)?;
        };
    }
    macro_rules! emit_table {
        ($key:literal, $sql:expr, $mapper:expr) => {
            write_key(w, $key)?;
            write_json_array(w, tx, cancel, bg_cancel, $sql, |r| {
                $mapper(r).map_err(Into::into)
            })?;
        };
    }

    emit_val!("appBuild", &meta.app_build);
    emit_val!("appVersion", &meta.app_version);
    emit_table!(
        "blockedChannelSenders",
        &blocked_sql,
        map_blocked_sender_row
    );
    emit_table!("channels", &channels_sql, map_channel_row);
    emit_table!("contacts", SELECT_CONTACTS, map_export_contact_row);
    write_key(w, "devices")?;
    let mut wifi_stmt = tx.prepare(
        "SELECT host, port, display_name FROM radio_wifi_endpoints WHERE radio_id = ?1 ORDER BY sort_order ASC, host_norm ASC, port ASC;",
    )?;
    let mut reg_stmt = tx.prepare(
        "SELECT name FROM radio_regions WHERE radio_id = ?1 ORDER BY sort_order ASC, name ASC;",
    )?;
    write_json_array(w, tx, cancel, bg_cancel, &devices_sql, |r| {
        map_export_device_row(r, &mut wifi_stmt, &mut reg_stmt)
    })?;
    emit_table!("discoveredNodes", &discovered_sql, map_discovered_node_row);
    emit_val!("exportDate", &FiniteNumber(meta.export_date));
    emit_val!("manifest", &manifest);
    emit_table!(
        "messageRepeats",
        SELECT_MESSAGE_REPEATS,
        map_message_repeat_row
    );
    emit_table!(
        "messages",
        message_select_no_preview!(";"),
        map_export_message_row
    );
    emit_table!("nodeStatusSnapshots", &snapshots_sql, map_snapshot_row);
    emit_table!("reactions", &reactions_sql, map_reaction_row);
    emit_table!(
        "remoteAdminTargets",
        &admin_targets_sql,
        map_remote_admin_target_row
    );
    emit_table!(
        "roomMemberships",
        &room_memberships_sql,
        map_room_membership_row
    );
    emit_table!("roomMessages", SELECT_ROOM_MESSAGES, map_room_message_row);
    write_key(w, "savedTracePaths")?;
    let mut run_stmt = tx.prepare(SELECT_TRACE_PATH_RUNS)?;
    write_json_array(w, tx, cancel, bg_cancel, SELECT_SAVED_TRACE_PATHS, |r| {
        map_trace_path_row(r, &mut run_stmt)
    })?;
    if let Some(ud) = &meta.user_defaults {
        emit_val!("userDefaults", ud);
    }
    emit_val!("version", &version);
    w.write_all(b"}")?;
    Ok(ExportResult { version, manifest })
}
