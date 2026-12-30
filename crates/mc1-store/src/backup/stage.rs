use crate::backup::{
    UnlinkGuard, VfsStagingCleanup,
    dto::{
        BackupManifest, BlockedChannelSenderDto, ChannelDto, ContactDto, DeviceDto,
        DiscoveredNodeDto, MessagePayloadKind, MessageRepeatDto, NodeStatusSnapshotDto,
        ReactionDto, RemoteAdminTargetDto, RoomMembershipDto, RoomMessageDto, SavedTracePathDto,
    },
    preferences::BackupUserDefaultsDto,
    serde_codecs::deserialize_finite_number,
    wire_v1_v2::{
        StagedChannelWire, StagedDeviceWire, StagedManifestWire, StagedMessageWire,
        StagedNodeStatusSnapshotWire, StagedReactionWire, StagedRoomMessageWire,
        StagedSavedTracePathWire, StagedUserDefaultsWire, StagedV1V2SessionWire,
        upcast_legacy_media_fields,
    },
};
use crate::channel_slots::canonical_channel_secret;
use crate::codec::uuid_v4::new_uuid_v4;
use crate::error::{
    BackupError, MAX_BACKUP_COMPRESSED_BYTES, MAX_BACKUP_UNCOMPRESSED_BYTES,
    MAX_SUPPORTED_BACKUP_VERSION, StorageError,
};
use crate::store::{
    channels::CHANNEL_STAGE_COLS,
    diagnostics::SNAPSHOT_SELECT_COLS,
    discovered_nodes::DISCOVERED_NODE_SELECT_COLS,
    messages::{
        MESSAGE_DIRECTION_OUTGOING, MESSAGE_REPEAT_SELECT_COLS, MESSAGE_STAGE_COLS,
        compute_text_searchable_override, resolve_message_dto_transport,
    },
    reactions::REACTION_SELECT_COLS,
    rooms::{REMOTE_ADMIN_TARGET_STAGE_COLS, ROOM_MEMBERSHIP_STAGE_COLS, ROOM_MESSAGE_STAGE_COLS},
    text_rules::BLOCKED_SENDER_SELECT_COLS,
};
use flate2::bufread::DeflateDecoder;
use mc1_codecs::format_uuid_upper;
use mc1_codecs::media::{MessageTransport, has_inline_media_text};
use rusqlite::{
    Connection, ErrorCode, OpenFlags, Statement, Transaction, TransactionBehavior, params,
};
use serde::{
    Deserialize,
    de::{DeserializeSeed, Error as _, IgnoredAny, MapAccess, SeqAccess, Visitor},
};
use std::cell::{Cell, RefCell};
use std::collections::BTreeSet;
use std::fmt;
use std::fs::{self, File};
use std::io::{self, BufReader, Read};
use std::marker::PhantomData;
use std::path::{Path, PathBuf};
use std::rc::Rc;
use std::sync::atomic::{AtomicBool, Ordering};

pub enum BackupSource {
    Path(PathBuf),
}

#[derive(Debug, Clone, Copy)]
pub struct BackupLimits {
    pub max_compressed_bytes: u64,
    pub max_uncompressed_bytes: u64,
}

impl Default for BackupLimits {
    fn default() -> Self {
        Self {
            max_compressed_bytes: MAX_BACKUP_COMPRESSED_BYTES,
            max_uncompressed_bytes: MAX_BACKUP_UNCOMPRESSED_BYTES,
        }
    }
}

pub struct StagedBackup {
    pub(crate) guard: UnlinkGuard,
    pub(crate) staging_lock: Option<crate::db::StagingSharedLock>,
    pub version: i64,
    pub export_date: f64,
    pub app_version: String,
    pub app_build: String,
    pub manifest: BackupManifest,
    pub user_defaults: Option<BackupUserDefaultsDto>,
}

impl fmt::Debug for StagedBackup {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("StagedBackup")
            .field("staging_path", &self.guard.path())
            .field("version", &self.version)
            .field("export_date", &self.export_date)
            .field("app_version", &self.app_version)
            .field("app_build", &self.app_build)
            .field("manifest", &self.manifest)
            .field("user_defaults", &self.user_defaults)
            .finish_non_exhaustive()
    }
}

impl StagedBackup {
    pub fn staging_path(&self) -> Option<&Path> {
        self.guard.path()
    }

    pub fn cancel(self) {
        drop(self);
    }

    pub(crate) fn into_staging_parts(
        mut self,
    ) -> Option<(
        PathBuf,
        Option<VfsStagingCleanup>,
        Option<crate::db::StagingSharedLock>,
    )> {
        let lock = self.staging_lock.take();
        self.guard
            .into_parts()
            .map(|(path, cleanup)| (path, cleanup, lock))
    }
}

pub fn open_staging_connection_with_vfs(
    path: &Path,
    vfs_name: Option<&str>,
) -> Result<Connection, StorageError> {
    let flags = OpenFlags::SQLITE_OPEN_READ_WRITE
        | OpenFlags::SQLITE_OPEN_CREATE
        | OpenFlags::SQLITE_OPEN_NO_MUTEX;
    let conn = match vfs_name {
        Some(vfs) => Connection::open_with_flags_and_vfs(path, flags, vfs)?,
        None => Connection::open_with_flags(path, flags)?,
    };
    conn.execute_batch(crate::db::schema::STAGING_TABLES_DDL)?;
    Ok(conn)
}

pub fn create_staging_indexes(conn: &Connection) -> Result<(), StorageError> {
    conn.execute_batch(
        "CREATE INDEX IF NOT EXISTS idx_staging_messages_radio_ch ON messages(radio_id, channel_id);
         CREATE INDEX IF NOT EXISTS idx_staging_messages_radio_legacy_ch ON messages(radio_id, legacy_channel_index);
         CREATE INDEX IF NOT EXISTS idx_staging_reactions_radio_msg ON reactions(radio_id, message_id);",
    )?;
    Ok(())
}

pub(crate) fn insert_sql(table: &str, cols: &str) -> String {
    let count = cols.split(',').count();
    let placeholders = (1..=count)
        .map(|i| format!("?{i}"))
        .collect::<Vec<_>>()
        .join(",");
    format!("INSERT INTO {table} ({cols}) VALUES ({placeholders});")
}

const STAGING_DEVICE_COLS: &str = "radio_id, public_key, node_name, firmware_version, firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude, ble_pin, client_repeat, path_hash_mode, default_flood_scope_name, pre_repeat_frequency, pre_repeat_bandwidth, pre_repeat_spreading_factor, pre_repeat_coding_rate, manual_add_contacts, auto_add_config, auto_add_max_hops, multi_acks, telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env, advert_location_policy, last_connected_ms, last_contact_sync_secs, pairing_state, ocv_preset, applied_radio_preset_id, custom_ocv_array_string, endpoints_json, known_regions_json";
const STAGING_CONTACT_COLS: &str = "id, radio_id, public_key, name, type_raw_value, flags, out_path_length, out_path, last_advert_timestamp, latitude, longitude, rf_last_modified_secs, last_heard_timestamp, nickname, is_blocked, is_muted, is_favorite, is_pinned, last_message_date_ms, unread_count, unread_mention_count, ocv_preset, custom_ocv_array_string, is_my_node, my_node_firmware_version, avatar_image_data";
const STAGING_TRACE_PATH_COLS: &str =
    "id, radio_id, name, path_bytes, hash_width, is_auto_return, created_at_ms";
const STAGING_TRACE_RUN_COLS: &str =
    "id, saved_path_id, run_at_ms, success, round_trip_ms, hops_data, end_snr";

pub(crate) fn insert_device(stmt: &mut Statement<'_>, d: &DeviceDto) -> Result<(), BackupError> {
    let endpoints_json = serde_json::to_string(&d.endpoints)?;
    let regions_json = serde_json::to_string(&d.known_regions)?;
    stmt.execute(crate::store::devices::radio_params!(
        d,
        &endpoints_json,
        &regions_json
    ))?;
    Ok(())
}

pub(crate) fn insert_contact(stmt: &mut Statement<'_>, c: &ContactDto) -> Result<(), BackupError> {
    stmt.execute(params![
        &c.id[..],
        &c.radio_id[..],
        &c.public_key[..],
        &c.name,
        c.node_type.as_byte(),
        c.flags,
        c.out_path_length,
        &c.out_path[..],
        c.last_advert_timestamp,
        c.latitude,
        c.longitude,
        c.rf_last_modified_secs,
        c.last_heard_timestamp.unwrap_or(0),
        c.nickname.as_deref(),
        c.is_blocked,
        c.is_muted,
        c.is_favorite,
        c.is_pinned,
        c.last_message_date_ms,
        c.unread_count,
        c.unread_mention_count,
        c.ocv_preset.as_deref(),
        c.custom_ocv_array_string.as_deref(),
        c.is_my_node,
        c.my_node_firmware_version.as_deref(),
        c.avatar_image_data.as_deref()
    ])?;
    Ok(())
}

pub(crate) fn insert_staged_channel(
    stmt: &mut Statement<'_>,
    c: &ChannelDto,
    is_enabled: bool,
    legacy_channel_index: Option<u8>,
) -> Result<(), BackupError> {
    let canonical_secret = canonical_channel_secret(&c.secret);
    let flood_scope_sql = c.flood_scope.to_sql_string();
    match stmt.execute(params![
        &c.id[..],
        &c.radio_id[..],
        &c.name,
        &c.secret[..],
        canonical_secret,
        c.kind.as_sql_str(),
        c.last_message_date_ms,
        c.unread_count,
        c.unread_mention_count,
        c.notification_level,
        c.is_pinned,
        &flood_scope_sql,
        is_enabled,
        legacy_channel_index
    ]) {
        Ok(_) => Ok(()),
        Err(rusqlite::Error::SqliteFailure(err, _))
            if err.code == ErrorCode::ConstraintViolation =>
        {
            Err(BackupError::InvalidFile)
        }
        Err(err) => Err(err.into()),
    }
}

pub(crate) fn insert_staged_message(
    stmt: &mut Statement<'_>,
    wire: &StagedMessageWire,
) -> Result<(), BackupError> {
    let m = &wire.dto;
    let legacy_is_read = wire.legacy_is_read;
    let legacy_channel_index = wire.legacy_channel_index;
    let explicit_has_wire_send_time = wire.saw_explicit_has_wire_send_time;
    let matches_json = serde_json::to_string(&m.region_scope_matches)?;
    let transport = if m.payload_kind != MessagePayloadKind::Text {
        m.payload_kind.to_transport()
    } else {
        match m.transport_raw_value {
            Some(raw) => MessageTransport::from_i64(i64::from(raw)),
            None if legacy_channel_index.is_some() => MessageTransport::infer(
                legacy_channel_index,
                m.direction == MESSAGE_DIRECTION_OUTGOING,
                &m.text,
                m.sender_timestamp,
                m.sender_node_name.as_deref(),
                m.deduplication_key.as_deref(),
            ),
            None => resolve_message_dto_transport(m),
        }
    };
    let effective_ts = if m.timestamp == 0 {
        crate::codec::uuid_v5::ms_to_unix_secs_floor(m.created_at_ms)
    } else {
        m.timestamp
    };
    let upcast = upcast_legacy_media_fields(
        transport,
        m.payload_kind,
        m.media_blob.as_deref(),
        m.has_wire_send_time,
        explicit_has_wire_send_time,
        &m.text,
        effective_ts,
        m.sender_timestamp,
        m.sender_node_name.as_deref(),
    );
    stmt.execute(params![
        &m.id[..],
        &m.radio_id[..],
        m.contact_id.as_ref().map(|b| &b[..]),
        m.channel_id.as_ref().map(|b| &b[..]),
        &m.text,
        m.timestamp,
        m.created_at_ms,
        m.sort_date_ms,
        m.direction,
        m.status.as_sql_str(),
        m.text_type,
        m.ack_code,
        m.path_length,
        m.snr,
        m.rssi,
        m.path_nodes.as_deref(),
        m.sender_key_prefix.as_deref(),
        m.sender_node_name.as_deref(),
        m.reply_to_id.as_ref().map(|b| &b[..]),
        m.round_trip_time,
        m.heard_repeats,
        m.send_count,
        m.retry_attempt,
        m.max_retry_attempts,
        Option::<&str>::None,
        m.link_preview_url.as_deref(),
        m.link_preview_title.as_deref(),
        m.contains_self_mention,
        m.mention_seen,
        m.failure_seen,
        m.timestamp_corrected,
        m.sender_timestamp,
        m.reaction_summary.as_deref(),
        wire.reaction_target_message_id.as_ref().map(|b| &b[..]),
        wire.reaction_sender_name.as_deref(),
        m.route_type.map(i64::from),
        m.region_scope.as_deref(),
        &matches_json,
        upcast.payload_kind.to_transport().as_i64(),
        upcast.payload_kind.as_sql_str(),
        upcast.media_blob.as_deref(),
        upcast.has_wire_send_time,
        upcast.has_inline_media,
        upcast.searchable_override.as_deref(),
        legacy_is_read,
        legacy_channel_index,
    ])?;
    Ok(())
}

pub(crate) fn insert_message_repeat(
    stmt: &mut Statement<'_>,
    r: &MessageRepeatDto,
) -> Result<(), BackupError> {
    stmt.execute(crate::store::messages::message_repeat_params!(r))?;
    Ok(())
}

pub(crate) fn insert_staged_reaction(
    stmt: &mut Statement<'_>,
    r: &ReactionDto,
    legacy_channel_index: Option<u8>,
) -> Result<(), BackupError> {
    stmt.execute(params![
        &r.id[..],
        &r.message_id[..],
        &r.emoji,
        &r.sender_name,
        &r.message_hash,
        &r.raw_text,
        r.received_at_ms,
        r.contact_id.as_ref().map(|b| &b[..]),
        &r.radio_id[..],
        r.status.as_i64(),
        r.failure_seen,
        r.updated_at_ms,
        legacy_channel_index,
    ])?;
    Ok(())
}

pub(crate) fn insert_room_membership(
    stmt: &mut Statement<'_>,
    m: &RoomMembershipDto,
) -> Result<(), BackupError> {
    stmt.execute(crate::store::rooms::room_membership_stage_params!(m))?;
    Ok(())
}

pub(crate) fn insert_remote_admin_target(
    stmt: &mut Statement<'_>,
    t: &RemoteAdminTargetDto,
) -> Result<(), BackupError> {
    stmt.execute(crate::store::rooms::remote_admin_target_stage_params!(t))?;
    Ok(())
}

pub(crate) fn insert_room_message(
    stmt: &mut Statement<'_>,
    m: &RoomMessageDto,
) -> Result<(), BackupError> {
    let has_inline_media = has_inline_media_text(&m.text);
    let searchable_override = compute_text_searchable_override(&m.text);
    stmt.execute(crate::store::rooms::room_message_stage_params!(
        m,
        has_inline_media,
        searchable_override.as_deref()
    ))?;
    Ok(())
}

pub(crate) fn insert_trace_path(
    path_stmt: &mut Statement<'_>,
    run_stmt: &mut Statement<'_>,
    p: &SavedTracePathDto,
) -> Result<(), BackupError> {
    path_stmt.execute(params![
        &p.id[..],
        &p.radio_id[..],
        &p.name,
        &p.path_bytes[..],
        p.hash_width.as_i64(),
        p.is_auto_return,
        p.created_at_ms
    ])?;
    for run in &p.runs {
        let hops_json = serde_json::to_vec(&run.hops_snr)?;
        run_stmt.execute(params![
            &run.id[..],
            &p.id[..],
            run.run_at_ms,
            run.success,
            run.round_trip_ms,
            &hops_json[..],
            run.end_snr
        ])?;
    }
    Ok(())
}

pub(crate) fn insert_blocked_sender(
    stmt: &mut Statement<'_>,
    b: &BlockedChannelSenderDto,
) -> Result<(), BackupError> {
    stmt.execute(params![
        &b.id[..],
        &b.radio_id[..],
        &b.name,
        b.blocked_at_ms
    ])?;
    Ok(())
}

pub(crate) fn insert_node_snapshot(
    stmt: &mut Statement<'_>,
    s: &NodeStatusSnapshotDto,
) -> Result<(), BackupError> {
    let neighbors_json = s
        .neighbor_snapshots
        .as_ref()
        .map(serde_json::to_string)
        .transpose()?;
    let telemetry_json = s
        .telemetry_entries
        .as_ref()
        .map(serde_json::to_string)
        .transpose()?;
    stmt.execute(crate::store::diagnostics::snapshot_params!(
        s,
        s.sample_kind.as_sql_str(),
        neighbors_json.as_deref(),
        telemetry_json.as_deref()
    ))?;
    Ok(())
}

pub(crate) fn insert_discovered_node(
    stmt: &mut Statement<'_>,
    n: &DiscoveredNodeDto,
) -> Result<(), BackupError> {
    stmt.execute(crate::store::discovered_nodes::discovered_node_params!(n))?;
    Ok(())
}

struct SeqSeed<'s, 'a, 'c, T, F> {
    ctx: &'s mut SeedContext<'a, 'c>,
    count_field: Option<fn(&mut BackupManifest) -> &mut u64>,
    insert: F,
    _marker: PhantomData<T>,
}

impl<'de, T, F> DeserializeSeed<'de> for SeqSeed<'_, '_, '_, T, F>
where
    T: Deserialize<'de>,
    F: FnMut(&T) -> Result<(), BackupError>,
{
    type Value = ();
    fn deserialize<D: serde::Deserializer<'de>>(self, d: D) -> Result<(), D::Error> {
        d.deserialize_seq(self)
    }
}

impl<'de, T, F> Visitor<'de> for SeqSeed<'_, '_, '_, T, F>
where
    T: Deserialize<'de>,
    F: FnMut(&T) -> Result<(), BackupError>,
{
    type Value = ();
    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("a JSON array")
    }
    fn visit_seq<A: SeqAccess<'de>>(mut self, mut seq: A) -> Result<(), A::Error> {
        let mut rows = 0usize;
        while let Some(item) = seq.next_element::<T>()? {
            if rows.is_multiple_of(CANCEL_POLL_INTERVAL)
                && let Err(err) = self.ctx.check_cancel()
            {
                self.ctx.set_abort(err);
                return Err(A::Error::custom("cancelled"));
            }
            if let Err(err) = (self.insert)(&item) {
                self.ctx.set_abort(err);
                return Err(A::Error::custom("staging insert failed"));
            }
            rows += 1;
        }
        if let Some(count_field) = self.count_field {
            *count_field(&mut self.ctx.observed) = rows as u64;
        }
        Ok(())
    }
}

fn stage_seq<'de, A: MapAccess<'de>, T: Deserialize<'de>>(
    map: &mut A,
    ctx: &mut SeedContext<'_, '_>,
    table: &str,
    cols: &str,
    count_field: fn(&mut BackupManifest) -> &mut u64,
    insert: fn(&mut Statement<'_>, &T) -> Result<(), BackupError>,
) -> Result<(), A::Error> {
    let sql = insert_sql(table, cols);
    let mut stmt = ctx.tx.prepare(&sql).map_err(|e| {
        ctx.set_abort(e.into());
        A::Error::custom("staging prepare failed")
    })?;
    map.next_value_seed(SeqSeed {
        ctx,
        count_field: Some(count_field),
        insert: |item: &T| insert(&mut stmt, item),
        _marker: PhantomData,
    })
}

pub(crate) const CANCEL_POLL_INTERVAL: usize = 500;

const COMMON_REQUIRED_TOP_LEVEL_KEYS: [&str; 15] = [
    "version",
    "exportDate",
    "appVersion",
    "appBuild",
    "manifest",
    "devices",
    "contacts",
    "channels",
    "messages",
    "messageRepeats",
    "reactions",
    "roomMessages",
    "savedTracePaths",
    "blockedChannelSenders",
    "nodeStatusSnapshots",
];

const V1_V2_SESSION_KEYS: [&str; 1] = ["remoteNodeSessions"];
const V3_SESSION_KEYS: [&str; 2] = ["roomMemberships", "remoteAdminTargets"];
const OPTIONAL_TOP_LEVEL_KEYS: [&str; 2] = ["discoveredNodes", "userDefaults"];

fn known_top_level_key(key: &str) -> Option<&'static str> {
    COMMON_REQUIRED_TOP_LEVEL_KEYS
        .into_iter()
        .chain(V1_V2_SESSION_KEYS)
        .chain(V3_SESSION_KEYS)
        .chain(OPTIONAL_TOP_LEVEL_KEYS)
        .find(|&k| k == key)
}

pub(crate) struct SeedContext<'a, 'c> {
    pub tx: &'a Transaction<'c>,
    pub cancel: &'a AtomicBool,
    pub abort_error: Option<BackupError>,
    pub seen_keys: BTreeSet<&'static str>,
    pub version: Option<i64>,
    pub saw_v1_v2_device: bool,
    pub saw_v3_device: bool,
    pub saw_v1_v2_channel: bool,
    pub saw_v3_channel: bool,
    pub saw_v1_v2_message: bool,
    pub saw_v3_message: bool,
    pub saw_v1_v2_reaction: bool,
    pub saw_v1_v2_room_message: bool,
    pub saw_v3_room_message: bool,
    pub saw_v1_v2_snapshot: bool,
    pub saw_v3_snapshot: bool,
    pub saw_v1_v2_trace_path: bool,
    pub saw_v3_trace_path: bool,
    pub saw_v1_v2_user_defaults: bool,
    pub saw_v3_user_defaults: bool,
    pub export_date: Option<f64>,
    pub app_version: Option<String>,
    pub app_build: Option<String>,
    pub manifest: Option<StagedManifestWire>,
    pub observed: BackupManifest,
    pub observed_v1_v2_session_count: u64,
    pub user_defaults: Option<BackupUserDefaultsDto>,
}

impl SeedContext<'_, '_> {
    pub fn set_abort(&mut self, err: BackupError) {
        if self.abort_error.is_none() {
            self.abort_error = Some(err);
        }
    }

    pub fn check_cancel(&mut self) -> Result<(), BackupError> {
        if self.cancel.load(Ordering::Acquire) {
            return Err(BackupError::Cancelled);
        }
        Ok(())
    }
}

struct ExportDateValue(f64);

impl<'de> Deserialize<'de> for ExportDateValue {
    fn deserialize<D: serde::Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        deserialize_finite_number(d).map(Self)
    }
}

impl<'de> DeserializeSeed<'de> for &mut SeedContext<'_, '_> {
    type Value = ();
    fn deserialize<D: serde::Deserializer<'de>>(self, d: D) -> Result<(), D::Error> {
        d.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for &mut SeedContext<'_, '_> {
    type Value = ();
    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("a backup envelope JSON object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<(), A::Error> {
        while let Some(key) = map.next_key::<String>()? {
            if let Err(err) = self.check_cancel() {
                self.set_abort(err);
                return Err(A::Error::custom("cancelled"));
            }
            if let Some(known) = known_top_level_key(&key)
                && !self.seen_keys.insert(known)
            {
                self.set_abort(BackupError::InvalidFile);
                return Err(A::Error::custom("duplicate key"));
            }
            macro_rules! seq_arm {
                ($table:literal, $cols:expr, $field:ident, $ins:ident) => {
                    stage_seq(&mut map, self, $table, $cols, |m| &mut m.$field, $ins)?
                };
            }
            match key.as_str() {
                "version" => {
                    let v = map.next_value::<i64>()?;
                    if !(1..=MAX_SUPPORTED_BACKUP_VERSION).contains(&v) {
                        let err = if v < 1 {
                            BackupError::InvalidFile
                        } else {
                            BackupError::UnsupportedVersion {
                                found: v,
                                max_supported: MAX_SUPPORTED_BACKUP_VERSION,
                            }
                        };
                        self.set_abort(err);
                        return Err(A::Error::custom("invalid or unsupported version"));
                    }
                    self.version = Some(v);
                }
                "exportDate" => self.export_date = Some(map.next_value::<ExportDateValue>()?.0),
                "appVersion" => self.app_version = Some(map.next_value()?),
                "appBuild" => self.app_build = Some(map.next_value()?),
                "manifest" => self.manifest = Some(map.next_value()?),
                "devices" => {
                    let sql = insert_sql("devices", STAGING_DEVICE_COLS);
                    let mut stmt = self.tx.prepare(&sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let (mut saw_v1_v2, mut saw_v3) = (false, false);
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: Some(|m| &mut m.device_count),
                        insert: |item: &StagedDeviceWire| {
                            if item.is_v1_v2() {
                                saw_v1_v2 = true;
                            } else {
                                saw_v3 = true;
                            }
                            insert_device(&mut stmt, item.as_device())
                        },
                        _marker: PhantomData,
                    })?;
                    self.saw_v1_v2_device |= saw_v1_v2;
                    self.saw_v3_device |= saw_v3;
                }
                "contacts" => {
                    seq_arm!(
                        "contacts",
                        STAGING_CONTACT_COLS,
                        contact_count,
                        insert_contact
                    )
                }
                "channels" => {
                    let cols = format!("{CHANNEL_STAGE_COLS}, is_enabled, legacy_channel_index");
                    let sql = insert_sql("channels", &cols);
                    let mut stmt = self.tx.prepare(&sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let (mut saw_v1_v2, mut saw_v3) = (false, false);
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: Some(|m| &mut m.channel_count),
                        insert: |item: &StagedChannelWire| {
                            if item.saw_v1_v2 {
                                saw_v1_v2 = true;
                            } else {
                                saw_v3 = true;
                            }
                            insert_staged_channel(
                                &mut stmt,
                                &item.dto,
                                item.is_enabled,
                                item.legacy_channel_index,
                            )
                        },
                        _marker: PhantomData,
                    })?;
                    self.saw_v1_v2_channel |= saw_v1_v2;
                    self.saw_v3_channel |= saw_v3;
                }
                "messages" => {
                    let sql = insert_sql("messages", MESSAGE_STAGE_COLS);
                    let mut stmt = self.tx.prepare(&sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let (mut saw_v1_v2, mut saw_v3) = (false, false);
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: Some(|m| &mut m.message_count),
                        insert: |item: &StagedMessageWire| {
                            saw_v1_v2 |= item.saw_v1_v2;
                            saw_v3 |= item.saw_v3_message;
                            insert_staged_message(&mut stmt, item)
                        },
                        _marker: PhantomData,
                    })?;
                    self.saw_v1_v2_message |= saw_v1_v2;
                    self.saw_v3_message |= saw_v3;
                }
                "messageRepeats" => seq_arm!(
                    "message_repeats",
                    MESSAGE_REPEAT_SELECT_COLS,
                    message_repeat_count,
                    insert_message_repeat
                ),
                "reactions" => {
                    let cols = format!("{REACTION_SELECT_COLS}, legacy_channel_index");
                    let sql = insert_sql("reactions", &cols);
                    let mut stmt = self.tx.prepare(&sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let mut saw_v1_v2 = false;
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: Some(|m| &mut m.reaction_count),
                        insert: |item: &StagedReactionWire| {
                            saw_v1_v2 |= item.saw_v1_v2;
                            insert_staged_reaction(&mut stmt, &item.dto, item.legacy_channel_index)
                        },
                        _marker: PhantomData,
                    })?;
                    self.saw_v1_v2_reaction |= saw_v1_v2;
                }
                "roomMessages" => {
                    let sql = insert_sql("room_messages", ROOM_MESSAGE_STAGE_COLS);
                    let mut stmt = self.tx.prepare(&sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let (mut saw_v1_v2, mut saw_v3) = (false, false);
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: Some(|m| &mut m.room_message_count),
                        insert: |item: &StagedRoomMessageWire| {
                            saw_v1_v2 |= item.saw_v1_v2;
                            saw_v3 |= item.saw_v3;
                            insert_room_message(&mut stmt, &item.dto)
                        },
                        _marker: PhantomData,
                    })?;
                    self.saw_v1_v2_room_message |= saw_v1_v2;
                    self.saw_v3_room_message |= saw_v3;
                }
                "remoteNodeSessions" => {
                    let room_sql = insert_sql("room_memberships", ROOM_MEMBERSHIP_STAGE_COLS);
                    let admin_sql =
                        insert_sql("remote_admin_targets", REMOTE_ADMIN_TARGET_STAGE_COLS);
                    let mut room_stmt = self.tx.prepare(&room_sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let mut admin_stmt = self.tx.prepare(&admin_sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let (mut raw_count, mut room_count, mut admin_count) = (0u64, 0u64, 0u64);
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: None,
                        insert: |item: &StagedV1V2SessionWire| {
                            raw_count += 1;
                            if let Some(ref room) = item.upcast.room_membership {
                                insert_room_membership(&mut room_stmt, room)?;
                                room_count += 1;
                            }
                            if let Some(ref admin) = item.upcast.remote_admin_target {
                                insert_remote_admin_target(&mut admin_stmt, admin)?;
                                admin_count += 1;
                            }
                            Ok(())
                        },
                        _marker: PhantomData,
                    })?;
                    self.observed_v1_v2_session_count = raw_count;
                    self.observed.room_membership_count += room_count;
                    self.observed.remote_admin_target_count += admin_count;
                }
                "roomMemberships" => seq_arm!(
                    "room_memberships",
                    ROOM_MEMBERSHIP_STAGE_COLS,
                    room_membership_count,
                    insert_room_membership
                ),
                "remoteAdminTargets" => seq_arm!(
                    "remote_admin_targets",
                    REMOTE_ADMIN_TARGET_STAGE_COLS,
                    remote_admin_target_count,
                    insert_remote_admin_target
                ),
                "savedTracePaths" => {
                    let path_sql = insert_sql("saved_trace_paths", STAGING_TRACE_PATH_COLS);
                    let run_sql = insert_sql("trace_path_runs", STAGING_TRACE_RUN_COLS);
                    let mut path_stmt = self.tx.prepare(&path_sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let mut run_stmt = self.tx.prepare(&run_sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let (mut saw_v1_v2, mut saw_v3) = (false, false);
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: Some(|m| &mut m.saved_trace_path_count),
                        insert: |item: &StagedSavedTracePathWire| {
                            saw_v1_v2 |= item.saw_v1_v2;
                            saw_v3 |= item.saw_v3;
                            insert_trace_path(&mut path_stmt, &mut run_stmt, &item.dto)
                        },
                        _marker: PhantomData,
                    })?;
                    self.saw_v1_v2_trace_path |= saw_v1_v2;
                    self.saw_v3_trace_path |= saw_v3;
                }
                "blockedChannelSenders" => seq_arm!(
                    "blocked_channel_senders",
                    BLOCKED_SENDER_SELECT_COLS,
                    blocked_channel_sender_count,
                    insert_blocked_sender
                ),
                "nodeStatusSnapshots" => {
                    let sql = insert_sql("node_status_snapshots", SNAPSHOT_SELECT_COLS);
                    let mut stmt = self.tx.prepare(&sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let (mut saw_v1_v2, mut saw_v3) = (false, false);
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: Some(|m| &mut m.node_status_snapshot_count),
                        insert: |item: &StagedNodeStatusSnapshotWire| {
                            saw_v1_v2 |= item.saw_v1_v2;
                            saw_v3 |= item.saw_v3;
                            for snap in &item.rows {
                                insert_node_snapshot(&mut stmt, snap)?;
                            }
                            Ok(())
                        },
                        _marker: PhantomData,
                    })?;
                    self.saw_v1_v2_snapshot |= saw_v1_v2;
                    self.saw_v3_snapshot |= saw_v3;
                }
                "discoveredNodes" => seq_arm!(
                    "discovered_nodes",
                    DISCOVERED_NODE_SELECT_COLS,
                    discovered_node_count,
                    insert_discovered_node
                ),
                "userDefaults" => {
                    if let Some(wire) = map.next_value::<Option<StagedUserDefaultsWire>>()? {
                        self.saw_v1_v2_user_defaults |= wire.saw_v1_v2;
                        self.saw_v3_user_defaults |= wire.saw_v3;
                        self.user_defaults = Some(wire.dto);
                    } else {
                        self.user_defaults = None;
                    }
                }
                _ => {
                    map.next_value::<IgnoredAny>()?;
                }
            }
        }
        Ok(())
    }
}

const STAGING_PREFIX: &str = "backup-staging-";

pub fn stage_backup(
    source: BackupSource,
    staging_dir: &Path,
    cancel: &AtomicBool,
) -> Result<StagedBackup, BackupError> {
    stage_backup_with_limits(source, staging_dir, cancel, BackupLimits::default())
}

pub fn stage_backup_with_limits(
    source: BackupSource,
    staging_dir: &Path,
    cancel: &AtomicBool,
    limits: BackupLimits,
) -> Result<StagedBackup, BackupError> {
    let file = match source {
        BackupSource::Path(path) => {
            let meta = fs::metadata(&path)?;
            if !meta.is_file() {
                return Err(BackupError::InvalidFile);
            }
            if meta.len() > limits.max_compressed_bytes {
                return Err(BackupError::CompressedTooLarge {
                    actual_bytes: meta.len(),
                    max_bytes: limits.max_compressed_bytes,
                });
            }
            File::open(path)?
        }
    };
    stage_backup_reader_with_limits(file, staging_dir, cancel, limits)
}

pub fn stage_backup_reader_with_limits<R: Read>(
    reader: R,
    staging_dir: &Path,
    cancel: &AtomicBool,
    limits: BackupLimits,
) -> Result<StagedBackup, BackupError> {
    stage_backup_reader_with_limits_and_vfs(reader, staging_dir, cancel, limits, None, None)
}

struct BoundedReader<R> {
    inner: R,
    remaining: u64,
    exceeded: Rc<Cell<bool>>,
    io_error: Option<Rc<RefCell<Option<io::Error>>>>,
}

impl<R: Read> Read for BoundedReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.remaining == 0 {
            self.exceeded.set(true);
            return Ok(0);
        }
        let max_len = (buf.len() as u64).min(self.remaining) as usize;
        match self.inner.read(&mut buf[..max_len]) {
            Ok(n) => {
                self.remaining -= n as u64;
                if self.remaining == 0 {
                    self.exceeded.set(true);
                }
                Ok(n)
            }
            Err(err) => {
                if let Some(slot) = &self.io_error {
                    let kind = err.kind();
                    *slot.borrow_mut() = Some(err);
                    Err(io::Error::new(kind, "source read failed"))
                } else {
                    Err(err)
                }
            }
        }
    }
}

pub fn stage_backup_reader_with_limits_and_vfs<R: Read>(
    reader: R,
    staging_dir: &Path,
    cancel: &AtomicBool,
    limits: BackupLimits,
    vfs_name: Option<&str>,
    vfs_cleanup: Option<VfsStagingCleanup>,
) -> Result<StagedBackup, BackupError> {
    if cancel.load(Ordering::Acquire) {
        return Err(BackupError::Cancelled);
    }
    let staging_lock = if vfs_name.is_none() {
        fs::create_dir_all(staging_dir)?;
        Some(crate::db::acquire_staging_shared_lock_dir(staging_dir)?)
    } else {
        None
    };
    let uuid = new_uuid_v4()?;
    let staging_path = staging_dir.join(format!(
        "{STAGING_PREFIX}{}.sqlite",
        format_uuid_upper(&uuid)
    ));
    let unlink_guard = UnlinkGuard::new(staging_path.clone(), vfs_cleanup);

    let mut conn = open_staging_connection_with_vfs(&staging_path, vfs_name)?;
    let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let mut ctx = SeedContext {
        tx: &tx,
        cancel,
        abort_error: None,
        seen_keys: BTreeSet::new(),
        version: None,
        saw_v1_v2_device: false,
        saw_v3_device: false,
        saw_v1_v2_channel: false,
        saw_v3_channel: false,
        saw_v1_v2_message: false,
        saw_v3_message: false,
        saw_v1_v2_reaction: false,
        saw_v1_v2_room_message: false,
        saw_v3_room_message: false,
        saw_v1_v2_snapshot: false,
        saw_v3_snapshot: false,
        saw_v1_v2_trace_path: false,
        saw_v3_trace_path: false,
        saw_v1_v2_user_defaults: false,
        saw_v3_user_defaults: false,
        export_date: None,
        app_version: None,
        app_build: None,
        manifest: None,
        observed: BackupManifest::default(),
        observed_v1_v2_session_count: 0,
        user_defaults: None,
    };

    let compressed_exceeded = Rc::new(Cell::new(false));
    let decompressed_exceeded = Rc::new(Cell::new(false));
    let source_io_error = Rc::new(RefCell::new(None));

    let in_stream = BoundedReader {
        inner: reader,
        remaining: limits.max_compressed_bytes.saturating_add(1),
        exceeded: Rc::clone(&compressed_exceeded),
        io_error: Some(Rc::clone(&source_io_error)),
    };
    let out_stream = BoundedReader {
        inner: DeflateDecoder::new(BufReader::new(in_stream)),
        remaining: limits.max_uncompressed_bytes.saturating_add(1),
        exceeded: Rc::clone(&decompressed_exceeded),
        io_error: None,
    };
    let mut buf_out = BufReader::new(out_stream);

    let parse_result = {
        let mut de = serde_json::Deserializer::from_reader(&mut buf_out);
        (&mut ctx).deserialize(&mut de).and_then(|()| de.end())
    };

    if let Some(err) = ctx.abort_error.take() {
        return Err(err);
    }
    if compressed_exceeded.get() {
        return Err(BackupError::CompressedTooLarge {
            actual_bytes: limits.max_compressed_bytes.saturating_add(1),
            max_bytes: limits.max_compressed_bytes,
        });
    }
    if decompressed_exceeded.get() {
        return Err(BackupError::DecompressedTooLarge {
            max_bytes: limits.max_uncompressed_bytes,
        });
    }
    if let Some(io_err) = source_io_error.borrow_mut().take() {
        return Err(BackupError::Io(io_err));
    }
    if let Err(json_err) = parse_result {
        return Err(if json_err.is_io() {
            BackupError::InvalidFile
        } else {
            BackupError::Json(json_err)
        });
    }

    let mut trailing_buf_in = buf_out.into_inner().inner.into_inner();
    let mut trailing = [0u8; 1];
    match trailing_buf_in.read(&mut trailing) {
        Ok(0) => {}
        Ok(_) if compressed_exceeded.get() => {
            return Err(BackupError::CompressedTooLarge {
                actual_bytes: limits.max_compressed_bytes.saturating_add(1),
                max_bytes: limits.max_compressed_bytes,
            });
        }
        Ok(_) => return Err(BackupError::InvalidFile),
        Err(err) => {
            return Err(BackupError::Io(
                source_io_error.borrow_mut().take().unwrap_or(err),
            ));
        }
    }

    if !COMMON_REQUIRED_TOP_LEVEL_KEYS
        .iter()
        .all(|k| ctx.seen_keys.contains(k))
    {
        return Err(BackupError::InvalidFile);
    }
    let version = ctx.version.ok_or(BackupError::InvalidFile)?;
    let saw_v1_v2_session_key = V1_V2_SESSION_KEYS.iter().any(|k| ctx.seen_keys.contains(k));
    let saw_any_v3_session_key = V3_SESSION_KEYS.iter().any(|k| ctx.seen_keys.contains(k));
    let saw_all_v3_session_keys = V3_SESSION_KEYS.iter().all(|k| ctx.seen_keys.contains(k));
    if (version <= 2
        && (!saw_v1_v2_session_key
            || saw_any_v3_session_key
            || ctx.saw_v3_device
            || ctx.saw_v3_channel
            || ctx.saw_v3_message
            || ctx.saw_v3_room_message
            || ctx.saw_v3_snapshot
            || ctx.saw_v3_trace_path
            || ctx.saw_v3_user_defaults))
        || (version >= 3
            && (!saw_all_v3_session_keys
                || saw_v1_v2_session_key
                || ctx.saw_v1_v2_device
                || ctx.saw_v1_v2_channel
                || ctx.saw_v1_v2_message
                || ctx.saw_v1_v2_reaction
                || ctx.saw_v1_v2_room_message
                || ctx.saw_v1_v2_snapshot
                || ctx.saw_v1_v2_trace_path
                || ctx.saw_v1_v2_user_defaults))
    {
        return Err(BackupError::InvalidFile);
    }
    let manifest = match (version, ctx.manifest.ok_or(BackupError::InvalidFile)?) {
        (
            v,
            StagedManifestWire::V1V2 {
                mut manifest,
                remote_node_session_count,
            },
        ) if v <= 2 => {
            if remote_node_session_count != ctx.observed_v1_v2_session_count {
                return Err(BackupError::CorruptedManifest);
            }
            manifest.room_membership_count = ctx.observed.room_membership_count;
            manifest.remote_admin_target_count = ctx.observed.remote_admin_target_count;
            if manifest != ctx.observed {
                return Err(BackupError::CorruptedManifest);
            }
            manifest
        }
        (v, StagedManifestWire::V3(manifest)) if v >= 3 => {
            if manifest != ctx.observed {
                return Err(BackupError::CorruptedManifest);
            }
            manifest
        }
        _ => return Err(BackupError::InvalidFile),
    };

    let (export_date, app_version, app_build, user_defaults) = (
        ctx.export_date.ok_or(BackupError::InvalidFile)?,
        ctx.app_version.ok_or(BackupError::InvalidFile)?,
        ctx.app_build.ok_or(BackupError::InvalidFile)?,
        ctx.user_defaults,
    );

    create_staging_indexes(&tx)?;
    tx.commit()?;
    conn.close()
        .map_err(|(_, err)| BackupError::Storage(err.into()))?;

    Ok(StagedBackup {
        guard: unlink_guard,
        staging_lock,
        version,
        export_date,
        app_version,
        app_build,
        manifest,
        user_defaults,
    })
}
