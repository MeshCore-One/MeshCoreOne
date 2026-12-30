use crate::backup::{
    UnlinkGuard, VfsStagingCleanup,
    commit::{fallback_incoming_message_dedup_key, room_post_sort_ms},
    dto::{
        BackupManifest, DeviceDto, MessagePayloadKind, MessageStatus, NodeStatusSnapshotDto,
        RemoteAdminTargetDto, RoomMembershipDto, SavedTracePathDto,
    },
    preferences::BackupUserDefaultsDto,
    serde_codecs::deserialize_finite_number,
    wire_v1_v2::{
        StagedBlockedChannelSenderWire, StagedChannelWire, StagedContactWire, StagedDeviceWire,
        StagedDiscoveredNodeWire, StagedManifestWire, StagedMessageRepeatWire, StagedMessageWire,
        StagedNodeStatusSnapshotWire, StagedReactionWire, StagedRoomMessageWire,
        StagedSavedTracePathWire, StagedUserDefaultsWire, StagedV1V2SessionWire,
        is_legacy_reaction_carrier, upcast_legacy_media_fields,
    },
    wire_v3::{
        WireManifestV3, WireMediaBlobV3, WireRadioChannelSlotV3, WireRadioKeyAliasV3,
        WireRadioWifiEndpointV3, WireRemoteAdminTargetV3, WireRoomMembershipV3, WireTextRuleV3,
        WireUserPreferenceV3,
    },
};
use crate::channel_slots::{
    ChannelKind, canonical_channel_secret, is_empty_zero_secret_channel,
    normalize_legacy_channel_secret,
};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::codec::uuid_v5::{
    derive_blocked_channel_sender_id, derive_channel_id, derive_contact_id,
    derive_discovered_node_id, derive_legacy_keyless_placeholder_public_key, derive_message_id,
    derive_message_repeat_id, derive_radio_id_or_legacy_fallback, derive_reaction_id,
    derive_remote_admin_target_id, derive_room_membership_id, derive_room_message_id,
    derive_trace_path_id, ms_to_secs_f64, ms_to_unix_secs_floor, outgoing_message_dedup_key,
    outgoing_room_message_dedup_key,
};
use crate::error::{
    BackupError, MAX_BACKUP_COMPRESSED_BYTES, MAX_BACKUP_UNCOMPRESSED_BYTES,
    MAX_SUPPORTED_BACKUP_VERSION, StorageError,
};
use crate::store::{
    diagnostics::SNAPSHOT_SELECT_COLS,
    discovered_nodes::DISCOVERED_NODE_SELECT_COLS,
    messages::{
        MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING, MESSAGE_REPEAT_SELECT_COLS,
        compute_searchable_text_override, compute_text_searchable_override,
        resolve_message_dto_transport,
    },
    rooms::canonical_remote_room_dedup_key,
    sync_meta::sha256_bytes,
};
use flate2::bufread::DeflateDecoder;
use mc1_codecs::media::{
    MCO_IMAGE_APP_DATA_TYPE, MESH_SEQ_APP_DATA_TYPE, MessageTransport,
    classify_channel_datagram_for_transport, has_inline_media_text,
};
use mc1_codecs::{
    channel_datagram_dedup_key, channel_text_dedup_key, direct_message_dedup_key, format_uuid_upper,
};
use meshcore::ContactFlags;
use rusqlite::{
    Connection, ErrorCode, OpenFlags, Statement, Transaction, TransactionBehavior, params,
};
use serde::{
    Deserialize,
    de::{DeserializeSeed, Error as _, IgnoredAny, MapAccess, SeqAccess, Visitor},
};
use std::cell::{Cell, RefCell};
use std::collections::{BTreeSet, HashMap};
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

const STAGING_DEVICE_COLS: &str = "radio_id, raw_radio_id, public_key, node_name, firmware_version, firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude, ble_pin, client_repeat, path_hash_mode, default_flood_scope_name, pre_repeat_frequency, pre_repeat_bandwidth, pre_repeat_spreading_factor, pre_repeat_coding_rate, manual_add_contacts, auto_add_config, auto_add_max_hops, multi_acks, telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env, advert_location_policy, last_connected_ms, last_contact_sync_secs, pairing_state, ocv_preset, applied_radio_preset_id, custom_ocv_array_string, endpoints_json, known_regions_json, config_updated_at_ms, user_updated_at_ms";
const STAGING_KEY_ALIAS_COLS: &str = "public_key, radio_id, recorded_at_ms";
const STAGING_WIFI_ENDPOINT_COLS: &str =
    "radio_id, host, host_norm, port, display_name, sort_order, updated_at_ms";
const STAGING_CHANNEL_SLOT_COLS: &str = "radio_id, slot_index, channel_id, updated_at_ms";
const STAGING_TEXT_RULE_COLS: &str = "id, phrase, look_in, match_kind, sort_order, updated_at_ms";
const STAGING_USER_PREF_COLS: &str = "key, value_json, updated_at_ms";
const STAGING_CONTACT_COLS: &str = "id, radio_id, public_key, name, type_raw_value, flags, out_path_length, out_path, last_advert_timestamp, latitude, longitude, rf_last_modified_secs, last_heard_timestamp, nickname, is_blocked, is_muted, is_favorite, is_pinned, last_message_date_ms, unread_count, unread_mention_count, ocv_preset, custom_ocv_array_string, is_my_node, my_node_firmware_version, text_rules_override, user_updated_at_ms, last_read_sort_date_ms, last_read_message_id, has_unread_reminder, avatar_image_data, avatar_updated_at_ms";
const STAGING_CHANNEL_COLS: &str = "id, radio_id, name, secret, canonical_secret, kind, last_message_date_ms, unread_count, unread_mention_count, notification_level, is_pinned, flood_scope, text_rules_override, user_updated_at_ms, last_read_sort_date_ms, last_read_message_id, has_unread_reminder, raw_radio_id, is_enabled, legacy_channel_index";
const STAGING_MESSAGE_COLS: &str = concat!(
    "id, radio_id, contact_id, channel_id, text, timestamp, created_at_ms, sort_date_ms, ",
    "direction_raw_value, status, text_type_raw_value, ack_code, path_length, snr, ",
    "rssi, path_nodes, sender_key_prefix, sender_node_name, reply_to_id, ",
    "round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts, ",
    "deduplication_key, link_preview_url, link_preview_title, ",
    "contains_self_mention, mention_seen, failure_seen, timestamp_corrected, sender_timestamp, ",
    "reaction_summary, route_type_raw_value, region_scope, region_scope_matches_json, ",
    "transport_raw_value, payload_kind, media_sha256, has_wire_send_time, has_inline_media, ",
    "searchable_text_override, updated_at_ms, reaction_target_message_id, reaction_sender_name, ",
    "is_read, legacy_channel_index, raw_radio_id"
);
const STAGING_REACTION_COLS: &str = "id, message_id, emoji, sender_name, message_hash, raw_text, received_at_ms, contact_id, radio_id, status_raw_value, failure_seen, updated_at_ms, legacy_channel_index";
const STAGING_ROOM_MEMBERSHIP_COLS: &str = "id, radio_id, public_key, name, latitude, longitude, permission_level_raw_value, last_connected_ms, unread_count, notification_level, is_pinned, last_message_date_ms, text_rules_override, user_updated_at_ms, last_read_sort_date_ms, last_read_message_id, has_unread_reminder, last_sync_timestamp_secs";
const STAGING_ADMIN_TARGET_COLS: &str = "id, radio_id, public_key, name, role_raw_value, latitude, longitude, permission_level_raw_value, last_connected_ms, updated_at_ms";
const STAGING_ROOM_MESSAGE_COLS: &str = "id, room_membership_id, author_kind, author_key_prefix, author_name, text, timestamp, created_at_ms, deduplication_key, status, ack_code, round_trip_time, retry_attempt, max_retry_attempts, failure_seen, has_inline_media, searchable_text_override, updated_at_ms";
const STAGING_TRACE_PATH_COLS: &str =
    "id, radio_id, name, path_bytes, hash_width, is_auto_return, created_at_ms, updated_at_ms";
const STAGING_TRACE_RUN_COLS: &str =
    "id, saved_path_id, run_at_ms, success, round_trip_ms, hops_data, end_snr";
const STAGING_BLOCKED_SENDER_COLS: &str = "id, radio_id, name, blocked_at_ms";

pub(crate) fn insert_device(stmt: &mut Statement<'_>, d: &DeviceDto) -> Result<(), BackupError> {
    let endpoints_json = serde_json::to_string(&d.endpoints)?;
    let regions_json = serde_json::to_string(&d.known_regions)?;
    stmt.execute(params![
        &d.radio_id[..],
        &d.radio_id[..],
        &d.public_key[..],
        &d.node_name,
        d.firmware_version,
        &d.firmware_version_string,
        &d.manufacturer_name,
        &d.build_date,
        d.max_contacts,
        d.max_channels,
        d.frequency,
        d.bandwidth,
        d.spreading_factor,
        d.coding_rate,
        d.tx_power,
        d.max_tx_power,
        d.latitude,
        d.longitude,
        d.ble_pin,
        d.client_repeat,
        d.path_hash_mode,
        d.default_flood_scope_name.as_deref(),
        d.pre_repeat_frequency,
        d.pre_repeat_bandwidth,
        d.pre_repeat_spreading_factor,
        d.pre_repeat_coding_rate,
        d.manual_add_contacts,
        d.auto_add_config,
        d.auto_add_max_hops,
        d.multi_acks,
        d.telemetry_mode_base,
        d.telemetry_mode_loc,
        d.telemetry_mode_env,
        d.advert_location_policy,
        d.last_connected_ms,
        d.last_contact_sync,
        d.pairing_state.as_sql_str(),
        d.ocv_preset.as_deref(),
        d.applied_radio_preset_id.as_deref(),
        d.custom_ocv_array_string.as_deref(),
        &endpoints_json,
        &regions_json,
        d.config_updated_at_ms,
        d.user_updated_at_ms,
    ])?;
    Ok(())
}

fn insert_key_alias(stmt: &mut Statement<'_>, a: &WireRadioKeyAliasV3) -> Result<(), BackupError> {
    stmt.execute(params![
        &a.public_key[..],
        &a.radio_id[..],
        a.recorded_at_ms,
    ])?;
    Ok(())
}

fn insert_wifi_endpoint(
    stmt: &mut Statement<'_>,
    w: &WireRadioWifiEndpointV3,
) -> Result<(), BackupError> {
    let host_norm = if w.host_norm.trim().is_empty() {
        w.host.trim().to_lowercase()
    } else {
        w.host_norm.trim().to_lowercase()
    };
    stmt.execute(params![
        &w.radio_id[..],
        &w.host,
        &host_norm,
        w.port,
        w.display_name.as_deref(),
        w.sort_order,
        w.updated_at_ms,
    ])?;
    Ok(())
}

fn insert_channel_slot(
    stmt: &mut Statement<'_>,
    s: &WireRadioChannelSlotV3,
) -> Result<(), BackupError> {
    stmt.execute(params![
        &s.radio_id[..],
        s.slot_index,
        &s.channel_id[..],
        s.updated_at_ms,
    ])?;
    Ok(())
}

fn insert_media_blob(stmt: &mut Statement<'_>, b: &WireMediaBlobV3) -> Result<(), BackupError> {
    b.validate()?;
    stmt.execute(params![
        &b.sha256[..],
        &b.media_kind,
        i64::try_from(b.byte_len).map_err(|_| BackupError::InvalidFile)?,
        b.created_at_ms,
        &b.data[..],
    ])?;
    Ok(())
}

fn insert_text_rule(stmt: &mut Statement<'_>, r: &WireTextRuleV3) -> Result<(), BackupError> {
    r.validate()?;
    stmt.execute(params![
        &r.id[..],
        &r.phrase,
        &r.look_in,
        &r.match_kind,
        r.sort_order,
        r.updated_at_ms,
    ])?;
    Ok(())
}

fn insert_user_preference(
    stmt: &mut Statement<'_>,
    p: &WireUserPreferenceV3,
) -> Result<(), BackupError> {
    p.validate()?;
    stmt.execute(params![&p.key, &p.value_json, p.updated_at_ms])?;
    Ok(())
}

fn insert_staged_contact(
    stmt: &mut Statement<'_>,
    wire: &StagedContactWire,
) -> Result<(), BackupError> {
    match wire {
        StagedContactWire::V1V2(c) => {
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
                Option::<&str>::None,
                c.user_updated_at_ms,
                c.last_read_sort_date_ms,
                c.last_read_message_id.as_ref().map(|b| &b[..]),
                c.has_unread_reminder,
                c.avatar_image_data.as_deref(),
                c.avatar_updated_at_ms,
            ])?;
        }
        StagedContactWire::V3(c) => {
            let is_favorite = (c.flags & ContactFlags::FAVORITE.0) != 0;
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
                is_favorite,
                c.is_pinned,
                c.last_message_date_ms,
                c.unread_count,
                c.unread_mention_count,
                c.ocv_preset.as_deref(),
                c.custom_ocv_array_string.as_deref(),
                c.is_my_node,
                c.my_node_firmware_version.as_deref(),
                c.text_rules_override.as_deref(),
                c.user_updated_at_ms,
                c.last_read_sort_date_ms,
                c.last_read_message_id.as_ref().map(|b| &b[..]),
                c.has_unread_reminder,
                c.avatar_image_data.as_deref(),
                c.avatar_updated_at_ms,
            ])?;
        }
    }
    Ok(())
}

fn insert_staged_channel(
    stmt: &mut Statement<'_>,
    wire: &StagedChannelWire,
) -> Result<(), BackupError> {
    let res = match wire {
        StagedChannelWire::V1V2 {
            dto: c,
            is_enabled,
            legacy_channel_index,
        } => {
            let canonical_secret = canonical_channel_secret(&c.secret);
            let flood_scope_sql = c.flood_scope.to_sql_string();
            stmt.execute(params![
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
                Option::<&str>::None,
                c.user_updated_at_ms,
                c.last_read_sort_date_ms,
                c.last_read_message_id.as_ref().map(|b| &b[..]),
                c.has_unread_reminder,
                &c.radio_id[..],
                *is_enabled,
                Some(*legacy_channel_index),
            ])
        }
        StagedChannelWire::V3(c) => {
            let canonical_secret = canonical_channel_secret(&c.secret);
            let flood_scope_sql = c.flood_scope.to_sql_string();
            stmt.execute(params![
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
                c.text_rules_override.as_deref(),
                c.user_updated_at_ms,
                c.last_read_sort_date_ms,
                c.last_read_message_id.as_ref().map(|b| &b[..]),
                c.has_unread_reminder,
                &c.radio_id[..],
                true,
                Option::<u8>::None,
            ])
        }
    };
    match res {
        Ok(_) => Ok(()),
        Err(rusqlite::Error::SqliteFailure(err, _))
            if err.code == ErrorCode::ConstraintViolation =>
        {
            Err(BackupError::InvalidFile)
        }
        Err(err) => Err(err.into()),
    }
}

fn insert_staged_message(
    stmt: &mut Statement<'_>,
    blob_stmt: &mut Statement<'_>,
    wire: &StagedMessageWire,
) -> Result<(), BackupError> {
    match wire {
        StagedMessageWire::V1V2 {
            dto: m,
            legacy_channel_index,
            legacy_is_read,
            reaction_target_message_id,
            reaction_sender_name,
            saw_explicit_has_wire_send_time,
        } => {
            let matches_json = serde_json::to_string(&m.region_scope_matches)?;
            let transport = if m.payload_kind != MessagePayloadKind::Text {
                m.payload_kind.to_transport()
            } else {
                match m.transport_raw_value {
                    Some(raw) => MessageTransport::from_i64(i64::from(raw)),
                    None if legacy_channel_index.is_some() => MessageTransport::infer(
                        *legacy_channel_index,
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
                ms_to_unix_secs_floor(m.created_at_ms)
            } else {
                m.timestamp
            };
            let upcast = upcast_legacy_media_fields(
                transport,
                m.payload_kind,
                m.media_blob.as_deref(),
                m.has_wire_send_time,
                *saw_explicit_has_wire_send_time,
                &m.text,
                effective_ts,
                m.sender_timestamp,
                m.sender_node_name.as_deref(),
            );
            let media_sha256: Option<[u8; 32]> = if let Some(bytes) = upcast.media_blob.as_deref() {
                let sha = sha256_bytes(bytes);
                let media_kind = match upcast.payload_kind {
                    MessagePayloadKind::MeshSeq => "mesh_seq",
                    MessagePayloadKind::McoImage | MessagePayloadKind::Text => "mco_image",
                };
                blob_stmt.execute(params![
                    &sha[..],
                    media_kind,
                    i64::try_from(bytes.len()).unwrap_or(i64::MAX),
                    m.created_at_ms,
                    bytes,
                ])?;
                Some(sha)
            } else {
                None
            };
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
                m.deduplication_key.as_deref(),
                m.link_preview_url.as_deref(),
                m.link_preview_title.as_deref(),
                m.contains_self_mention,
                m.mention_seen,
                m.failure_seen,
                m.timestamp_corrected,
                m.sender_timestamp,
                m.reaction_summary.as_deref(),
                m.route_type.map(i64::from),
                m.region_scope.as_deref(),
                &matches_json,
                upcast.payload_kind.to_transport().as_i64(),
                upcast.payload_kind.as_sql_str(),
                media_sha256.as_ref().map(|h| &h[..]),
                upcast.has_wire_send_time,
                upcast.has_inline_media,
                upcast.searchable_override.as_deref(),
                m.updated_at_ms,
                reaction_target_message_id.as_ref().map(|b| &b[..]),
                reaction_sender_name.as_deref(),
                *legacy_is_read,
                *legacy_channel_index,
                &m.radio_id[..],
            ])?;
        }
        StagedMessageWire::V3(m) => {
            let matches_json = serde_json::to_string(&m.region_scope_matches)?;
            let transport = if let Some(raw) = m.transport_raw_value {
                MessageTransport::from_i64(i64::from(raw))
            } else if m.payload_kind != MessagePayloadKind::Text {
                m.payload_kind.to_transport()
            } else if m.channel_id.is_some() {
                MessageTransport::infer(
                    Some(0),
                    m.direction == MESSAGE_DIRECTION_OUTGOING,
                    &m.text,
                    m.sender_timestamp,
                    m.sender_node_name.as_deref(),
                    Some(m.deduplication_key.as_str()),
                )
            } else {
                MessageTransport::Text
            };
            let has_inline_media =
                m.payload_kind == MessagePayloadKind::Text && has_inline_media_text(&m.text);
            let searchable_override = compute_searchable_text_override(m.payload_kind, &m.text);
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
                &m.deduplication_key,
                m.link_preview_url.as_deref(),
                m.link_preview_title.as_deref(),
                m.contains_self_mention,
                m.mention_seen,
                m.failure_seen,
                m.timestamp_corrected,
                m.sender_timestamp,
                m.reaction_summary.as_deref(),
                m.route_type.map(i64::from),
                m.region_scope.as_deref(),
                &matches_json,
                transport.as_i64(),
                m.payload_kind.as_sql_str(),
                m.media_sha256.as_ref().map(|h| &h[..]),
                m.has_wire_send_time,
                has_inline_media,
                searchable_override.as_deref(),
                m.updated_at_ms,
                Option::<&[u8]>::None,
                Option::<&str>::None,
                Option::<bool>::None,
                Option::<u8>::None,
                &m.radio_id[..],
            ])?;
        }
    }
    Ok(())
}

fn insert_staged_message_repeat(
    stmt: &mut Statement<'_>,
    wire: &StagedMessageRepeatWire,
) -> Result<(), BackupError> {
    match wire {
        StagedMessageRepeatWire::V1V2(r) => {
            stmt.execute(params![
                &r.id[..],
                &r.message_id[..],
                r.received_at_ms,
                &r.path_nodes[..],
                r.path_length,
                r.snr,
                r.rssi,
                r.rx_log_entry_id.as_ref().map(|b| &b[..]),
            ])?;
        }
        StagedMessageRepeatWire::V3(r) => {
            stmt.execute(params![
                &r.id[..],
                &r.message_id[..],
                r.received_at_ms,
                &r.path_nodes[..],
                r.path_length,
                r.snr,
                r.rssi,
                r.rx_log_entry_id.as_ref().map(|b| &b[..]),
            ])?;
        }
    }
    Ok(())
}

fn insert_staged_reaction(
    stmt: &mut Statement<'_>,
    wire: &StagedReactionWire,
) -> Result<(), BackupError> {
    match wire {
        StagedReactionWire::V1V2 {
            dto: r,
            legacy_channel_index,
        } => {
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
                *legacy_channel_index,
            ])?;
        }
        StagedReactionWire::V3(r) => {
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
                Option::<u8>::None,
            ])?;
        }
    }
    Ok(())
}

fn insert_room_membership_v1_v2(
    stmt: &mut Statement<'_>,
    m: &RoomMembershipDto,
) -> Result<(), BackupError> {
    stmt.execute(params![
        &m.id[..],
        &m.radio_id[..],
        &m.public_key[..],
        &m.name,
        m.latitude,
        m.longitude,
        m.permission_level,
        m.last_connected_ms,
        m.unread_count,
        m.notification_level,
        m.is_pinned,
        m.last_message_date_ms,
        Option::<&str>::None,
        m.user_updated_at_ms,
        m.last_read_sort_date_ms,
        m.last_read_message_id.as_ref().map(|b| &b[..]),
        m.has_unread_reminder,
        m.last_sync_timestamp,
    ])?;
    Ok(())
}

fn insert_room_membership_v3(
    stmt: &mut Statement<'_>,
    m: &WireRoomMembershipV3,
) -> Result<(), BackupError> {
    stmt.execute(params![
        &m.id[..],
        &m.radio_id[..],
        &m.public_key[..],
        &m.name,
        m.latitude,
        m.longitude,
        m.permission_level,
        m.last_connected_ms,
        m.unread_count,
        m.notification_level,
        m.is_pinned,
        m.last_message_date_ms,
        m.text_rules_override.as_deref(),
        m.user_updated_at_ms,
        m.last_read_sort_date_ms,
        m.last_read_message_id.as_ref().map(|b| &b[..]),
        m.has_unread_reminder,
        m.last_sync_timestamp_secs,
    ])?;
    Ok(())
}

fn insert_remote_admin_target_v1_v2(
    stmt: &mut Statement<'_>,
    t: &RemoteAdminTargetDto,
) -> Result<(), BackupError> {
    stmt.execute(params![
        &t.id[..],
        &t.radio_id[..],
        &t.public_key[..],
        &t.name,
        t.role,
        t.latitude,
        t.longitude,
        t.permission_level,
        t.last_connected_ms,
        t.updated_at_ms,
    ])?;
    Ok(())
}

fn insert_remote_admin_target_v3(
    stmt: &mut Statement<'_>,
    t: &WireRemoteAdminTargetV3,
) -> Result<(), BackupError> {
    stmt.execute(params![
        &t.id[..],
        &t.radio_id[..],
        &t.public_key[..],
        &t.name,
        t.role,
        t.latitude,
        t.longitude,
        t.permission_level,
        t.last_connected_ms,
        t.updated_at_ms,
    ])?;
    Ok(())
}

fn insert_staged_room_message(
    stmt: &mut Statement<'_>,
    wire: &StagedRoomMessageWire,
) -> Result<(), BackupError> {
    match wire {
        StagedRoomMessageWire::V1V2(m) => {
            let has_inline_media = has_inline_media_text(&m.text);
            let searchable_override = compute_text_searchable_override(&m.text);
            stmt.execute(params![
                &m.id[..],
                &m.room_membership_id[..],
                m.author.sql_kind(),
                m.author.sql_prefix_bytes(),
                m.author_name.as_deref(),
                &m.text,
                m.timestamp,
                m.created_at_ms,
                &m.deduplication_key,
                m.status.as_sql_str(),
                m.ack_code,
                m.round_trip_time,
                m.retry_attempt,
                m.max_retry_attempts,
                m.failure_seen,
                has_inline_media,
                searchable_override.as_deref(),
                m.updated_at_ms,
            ])?;
        }
        StagedRoomMessageWire::V3(m) => {
            let has_inline_media = has_inline_media_text(&m.text);
            let searchable_override = compute_text_searchable_override(&m.text);
            stmt.execute(params![
                &m.id[..],
                &m.room_membership_id[..],
                m.author.sql_kind(),
                m.author.sql_prefix_bytes(),
                m.author_name.as_deref(),
                &m.text,
                m.timestamp,
                m.created_at_ms,
                &m.deduplication_key,
                m.status.as_sql_str(),
                m.ack_code,
                m.round_trip_time,
                m.retry_attempt,
                m.max_retry_attempts,
                m.failure_seen,
                has_inline_media,
                searchable_override.as_deref(),
                m.updated_at_ms,
            ])?;
        }
    }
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
        p.created_at_ms,
        p.updated_at_ms,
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

fn insert_staged_blocked_sender(
    stmt: &mut Statement<'_>,
    wire: &StagedBlockedChannelSenderWire,
) -> Result<(), BackupError> {
    match wire {
        StagedBlockedChannelSenderWire::V1V2(b) => {
            stmt.execute(params![
                &b.id[..],
                &b.radio_id[..],
                &b.name,
                b.blocked_at_ms,
            ])?;
        }
        StagedBlockedChannelSenderWire::V3(b) => {
            stmt.execute(params![
                &b.id[..],
                &b.radio_id[..],
                &b.name,
                b.blocked_at_ms,
            ])?;
        }
    }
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

fn insert_staged_discovered_node(
    stmt: &mut Statement<'_>,
    wire: &StagedDiscoveredNodeWire,
) -> Result<(), BackupError> {
    match wire {
        StagedDiscoveredNodeWire::V1V2(n) => {
            stmt.execute(crate::store::discovered_nodes::discovered_node_params!(n))?;
        }
        StagedDiscoveredNodeWire::V3(n) => {
            stmt.execute(params![
                &n.id[..],
                &n.radio_id[..],
                &n.public_key[..],
                &n.name,
                n.node_type.as_byte(),
                n.last_heard_ms,
                n.last_advert_timestamp,
                n.latitude,
                n.longitude,
                n.out_path_length,
                &n.out_path[..],
                n.inbound_hop_count,
                n.inbound_hop_advert_timestamp,
            ])?;
        }
    }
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

const COMMON_REQUIRED_TOP_LEVEL_KEYS: [&str; 14] = [
    "version",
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

const V1_V2_REQUIRED_TOP_LEVEL_KEYS: [&str; 2] = ["exportDate", "remoteNodeSessions"];
const V3_REQUIRED_TOP_LEVEL_KEYS: [&str; 9] = [
    "exportDateMs",
    "roomMemberships",
    "remoteAdminTargets",
    "radioChannelSlots",
    "radioWifiEndpoints",
    "radioKeyAliases",
    "mediaBlobs",
    "textRules",
    "userPreferences",
];
const OPTIONAL_TOP_LEVEL_KEYS: [&str; 2] = ["discoveredNodes", "userDefaults"];

fn known_top_level_key(key: &str) -> Option<&'static str> {
    COMMON_REQUIRED_TOP_LEVEL_KEYS
        .into_iter()
        .chain(V1_V2_REQUIRED_TOP_LEVEL_KEYS)
        .chain(V3_REQUIRED_TOP_LEVEL_KEYS)
        .chain(OPTIONAL_TOP_LEVEL_KEYS)
        .find(|&k| k == key)
}

pub(crate) struct SeedContext<'a, 'c> {
    pub tx: &'a Transaction<'c>,
    pub cancel: &'a AtomicBool,
    pub abort_error: Option<BackupError>,
    pub seen_keys: BTreeSet<&'static str>,
    pub version: Option<i64>,
    pub saw_v1_v2_entity: bool,
    pub saw_v3_entity: bool,
    pub export_date: Option<f64>,
    pub export_date_ms: Option<i64>,
    pub app_version: Option<String>,
    pub app_build: Option<String>,
    pub manifest: Option<StagedManifestWire>,
    pub observed: BackupManifest,
    pub observed_v1_v2_session_count: u64,
    pub observed_media_blob_count: u64,
    pub observed_radio_channel_slot_count: u64,
    pub observed_radio_key_alias_count: u64,
    pub observed_radio_wifi_endpoint_count: u64,
    pub observed_text_rule_count: u64,
    pub observed_user_preference_count: u64,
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
                "exportDate" => {
                    self.saw_v1_v2_entity = true;
                    self.export_date = Some(map.next_value::<ExportDateValue>()?.0);
                }
                "exportDateMs" => {
                    self.saw_v3_entity = true;
                    self.export_date_ms = Some(map.next_value::<i64>()?);
                }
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
                    self.saw_v1_v2_entity |= saw_v1_v2;
                    self.saw_v3_entity |= saw_v3;
                }
                "radioKeyAliases" => {
                    self.saw_v3_entity = true;
                    let sql = insert_sql("radio_key_aliases", STAGING_KEY_ALIAS_COLS);
                    let mut stmt = self.tx.prepare(&sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let mut count = 0u64;
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: None,
                        insert: |item: &WireRadioKeyAliasV3| {
                            count += 1;
                            insert_key_alias(&mut stmt, item)
                        },
                        _marker: PhantomData,
                    })?;
                    self.observed_radio_key_alias_count = count;
                }
                "radioWifiEndpoints" => {
                    self.saw_v3_entity = true;
                    let sql = insert_sql("radio_wifi_endpoints", STAGING_WIFI_ENDPOINT_COLS);
                    let mut stmt = self.tx.prepare(&sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let mut count = 0u64;
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: None,
                        insert: |item: &WireRadioWifiEndpointV3| {
                            count += 1;
                            insert_wifi_endpoint(&mut stmt, item)
                        },
                        _marker: PhantomData,
                    })?;
                    self.observed_radio_wifi_endpoint_count = count;
                }
                "radioChannelSlots" => {
                    self.saw_v3_entity = true;
                    let sql = insert_sql("radio_channel_slots", STAGING_CHANNEL_SLOT_COLS);
                    let mut stmt = self.tx.prepare(&sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let mut count = 0u64;
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: None,
                        insert: |item: &WireRadioChannelSlotV3| {
                            count += 1;
                            insert_channel_slot(&mut stmt, item)
                        },
                        _marker: PhantomData,
                    })?;
                    self.observed_radio_channel_slot_count = count;
                }
                "mediaBlobs" => {
                    self.saw_v3_entity = true;
                    let mut stmt = self
                        .tx
                        .prepare(
                            "INSERT OR IGNORE INTO media_blobs (sha256, media_kind, byte_len, created_at_ms, data)
                             VALUES (?1, ?2, ?3, ?4, ?5);",
                        )
                        .map_err(|e| {
                            self.set_abort(e.into());
                            A::Error::custom("staging prepare failed")
                        })?;
                    let mut count = 0u64;
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: None,
                        insert: |item: &WireMediaBlobV3| {
                            count += 1;
                            insert_media_blob(&mut stmt, item)
                        },
                        _marker: PhantomData,
                    })?;
                    self.observed_media_blob_count = count;
                }
                "textRules" => {
                    self.saw_v3_entity = true;
                    let sql = insert_sql("text_rules", STAGING_TEXT_RULE_COLS);
                    let mut stmt = self.tx.prepare(&sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let mut count = 0u64;
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: None,
                        insert: |item: &WireTextRuleV3| {
                            count += 1;
                            insert_text_rule(&mut stmt, item)
                        },
                        _marker: PhantomData,
                    })?;
                    self.observed_text_rule_count = count;
                }
                "userPreferences" => {
                    self.saw_v3_entity = true;
                    let sql = insert_sql("user_preferences", STAGING_USER_PREF_COLS);
                    let mut stmt = self.tx.prepare(&sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let mut count = 0u64;
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: None,
                        insert: |item: &WireUserPreferenceV3| {
                            count += 1;
                            insert_user_preference(&mut stmt, item)
                        },
                        _marker: PhantomData,
                    })?;
                    self.observed_user_preference_count = count;
                }
                "contacts" => {
                    let sql = insert_sql("contacts", STAGING_CONTACT_COLS);
                    let mut stmt = self.tx.prepare(&sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let (mut saw_v1_v2, mut saw_v3) = (false, false);
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: Some(|m| &mut m.contact_count),
                        insert: |item: &StagedContactWire| {
                            match item {
                                StagedContactWire::V1V2(_) => saw_v1_v2 = true,
                                StagedContactWire::V3(_) => saw_v3 = true,
                            }
                            insert_staged_contact(&mut stmt, item)
                        },
                        _marker: PhantomData,
                    })?;
                    self.saw_v1_v2_entity |= saw_v1_v2;
                    self.saw_v3_entity |= saw_v3;
                }
                "channels" => {
                    let sql = insert_sql("channels", STAGING_CHANNEL_COLS);
                    let mut stmt = self.tx.prepare(&sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let (mut saw_v1_v2, mut saw_v3) = (false, false);
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: Some(|m| &mut m.channel_count),
                        insert: |item: &StagedChannelWire| {
                            match item {
                                StagedChannelWire::V1V2 { .. } => saw_v1_v2 = true,
                                StagedChannelWire::V3(_) => saw_v3 = true,
                            }
                            insert_staged_channel(&mut stmt, item)
                        },
                        _marker: PhantomData,
                    })?;
                    self.saw_v1_v2_entity |= saw_v1_v2;
                    self.saw_v3_entity |= saw_v3;
                }
                "messages" => {
                    let sql = insert_sql("messages", STAGING_MESSAGE_COLS);
                    let mut stmt = self.tx.prepare(&sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let mut blob_stmt = self
                        .tx
                        .prepare(
                            "INSERT OR IGNORE INTO media_blobs (sha256, media_kind, byte_len, created_at_ms, data)
                             VALUES (?1, ?2, ?3, ?4, ?5);",
                        )
                        .map_err(|e| {
                            self.set_abort(e.into());
                            A::Error::custom("staging prepare failed")
                        })?;
                    let (mut saw_v1_v2, mut saw_v3) = (false, false);
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: Some(|m| &mut m.message_count),
                        insert: |item: &StagedMessageWire| {
                            match item {
                                StagedMessageWire::V1V2 { .. } => saw_v1_v2 = true,
                                StagedMessageWire::V3(_) => saw_v3 = true,
                            }
                            insert_staged_message(&mut stmt, &mut blob_stmt, item)
                        },
                        _marker: PhantomData,
                    })?;
                    self.saw_v1_v2_entity |= saw_v1_v2;
                    self.saw_v3_entity |= saw_v3;
                }
                "messageRepeats" => {
                    let sql = insert_sql("message_repeats", MESSAGE_REPEAT_SELECT_COLS);
                    let mut stmt = self.tx.prepare(&sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let (mut saw_v1_v2, mut saw_v3) = (false, false);
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: Some(|m| &mut m.message_repeat_count),
                        insert: |item: &StagedMessageRepeatWire| {
                            match item {
                                StagedMessageRepeatWire::V1V2(_) => saw_v1_v2 = true,
                                StagedMessageRepeatWire::V3(_) => saw_v3 = true,
                            }
                            insert_staged_message_repeat(&mut stmt, item)
                        },
                        _marker: PhantomData,
                    })?;
                    self.saw_v1_v2_entity |= saw_v1_v2;
                    self.saw_v3_entity |= saw_v3;
                }
                "reactions" => {
                    let sql = insert_sql("reactions", STAGING_REACTION_COLS);
                    let mut stmt = self.tx.prepare(&sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let (mut saw_v1_v2, mut saw_v3) = (false, false);
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: Some(|m| &mut m.reaction_count),
                        insert: |item: &StagedReactionWire| {
                            match item {
                                StagedReactionWire::V1V2 { .. } => saw_v1_v2 = true,
                                StagedReactionWire::V3(_) => saw_v3 = true,
                            }
                            insert_staged_reaction(&mut stmt, item)
                        },
                        _marker: PhantomData,
                    })?;
                    self.saw_v1_v2_entity |= saw_v1_v2;
                    self.saw_v3_entity |= saw_v3;
                }
                "roomMessages" => {
                    let sql = insert_sql("room_messages", STAGING_ROOM_MESSAGE_COLS);
                    let mut stmt = self.tx.prepare(&sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let (mut saw_v1_v2, mut saw_v3) = (false, false);
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: Some(|m| &mut m.room_message_count),
                        insert: |item: &StagedRoomMessageWire| {
                            match item {
                                StagedRoomMessageWire::V1V2(_) => saw_v1_v2 = true,
                                StagedRoomMessageWire::V3(_) => saw_v3 = true,
                            }
                            insert_staged_room_message(&mut stmt, item)
                        },
                        _marker: PhantomData,
                    })?;
                    self.saw_v1_v2_entity |= saw_v1_v2;
                    self.saw_v3_entity |= saw_v3;
                }
                "remoteNodeSessions" => {
                    self.saw_v1_v2_entity = true;
                    let room_sql = insert_sql("room_memberships", STAGING_ROOM_MEMBERSHIP_COLS);
                    let admin_sql = insert_sql("remote_admin_targets", STAGING_ADMIN_TARGET_COLS);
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
                                insert_room_membership_v1_v2(&mut room_stmt, room)?;
                                room_count += 1;
                            }
                            if let Some(ref admin) = item.upcast.remote_admin_target {
                                insert_remote_admin_target_v1_v2(&mut admin_stmt, admin)?;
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
                "roomMemberships" => {
                    self.saw_v3_entity = true;
                    stage_seq(
                        &mut map,
                        self,
                        "room_memberships",
                        STAGING_ROOM_MEMBERSHIP_COLS,
                        |m| &mut m.room_membership_count,
                        insert_room_membership_v3,
                    )?;
                }
                "remoteAdminTargets" => {
                    self.saw_v3_entity = true;
                    stage_seq(
                        &mut map,
                        self,
                        "remote_admin_targets",
                        STAGING_ADMIN_TARGET_COLS,
                        |m| &mut m.remote_admin_target_count,
                        insert_remote_admin_target_v3,
                    )?;
                }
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
                    self.saw_v1_v2_entity |= saw_v1_v2;
                    self.saw_v3_entity |= saw_v3;
                }
                "blockedChannelSenders" => {
                    let sql = insert_sql("blocked_channel_senders", STAGING_BLOCKED_SENDER_COLS);
                    let mut stmt = self.tx.prepare(&sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let (mut saw_v1_v2, mut saw_v3) = (false, false);
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: Some(|m| &mut m.blocked_channel_sender_count),
                        insert: |item: &StagedBlockedChannelSenderWire| {
                            match item {
                                StagedBlockedChannelSenderWire::V1V2(_) => saw_v1_v2 = true,
                                StagedBlockedChannelSenderWire::V3(_) => saw_v3 = true,
                            }
                            insert_staged_blocked_sender(&mut stmt, item)
                        },
                        _marker: PhantomData,
                    })?;
                    self.saw_v1_v2_entity |= saw_v1_v2;
                    self.saw_v3_entity |= saw_v3;
                }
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
                    self.saw_v1_v2_entity |= saw_v1_v2;
                    self.saw_v3_entity |= saw_v3;
                }
                "discoveredNodes" => {
                    let sql = insert_sql("discovered_nodes", DISCOVERED_NODE_SELECT_COLS);
                    let mut stmt = self.tx.prepare(&sql).map_err(|e| {
                        self.set_abort(e.into());
                        A::Error::custom("staging prepare failed")
                    })?;
                    let (mut saw_v1_v2, mut saw_v3) = (false, false);
                    map.next_value_seed(SeqSeed {
                        ctx: self,
                        count_field: Some(|m| &mut m.discovered_node_count),
                        insert: |item: &StagedDiscoveredNodeWire| {
                            match item {
                                StagedDiscoveredNodeWire::V1V2(_) => saw_v1_v2 = true,
                                StagedDiscoveredNodeWire::V3(_) => saw_v3 = true,
                            }
                            insert_staged_discovered_node(&mut stmt, item)
                        },
                        _marker: PhantomData,
                    })?;
                    self.saw_v1_v2_entity |= saw_v1_v2;
                    self.saw_v3_entity |= saw_v3;
                }
                "userDefaults" => {
                    if let Some(wire) = map.next_value::<Option<StagedUserDefaultsWire>>()? {
                        self.saw_v1_v2_entity |= wire.saw_v1_v2;
                        self.saw_v3_entity |= wire.saw_v3;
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

fn staging_blob_uuid(row: &rusqlite::Row<'_>, idx: usize) -> Result<UuidBytes, BackupError> {
    crate::db::blob_uuid(row, idx).map_err(|_| BackupError::InvalidFile)
}

fn staging_opt_blob_uuid(
    row: &rusqlite::Row<'_>,
    idx: usize,
) -> Result<Option<UuidBytes>, BackupError> {
    crate::db::opt_blob_uuid(row, idx).map_err(|_| BackupError::InvalidFile)
}

fn staging_opt_sha256(
    row: &rusqlite::Row<'_>,
    idx: usize,
) -> Result<Option<[u8; 32]>, BackupError> {
    crate::db::opt_blob_sha256(row, idx).map_err(|_| BackupError::InvalidFile)
}

fn synthesize_v1_v2_read_watermark(
    unread_count: i64,
    incoming: &[(i64, UuidBytes, Option<bool>)],
) -> Option<(i64, UuidBytes)> {
    if incoming.is_empty() {
        return None;
    }
    if unread_count <= 0 {
        let &(sort_ms, id, _) = incoming.last()?;
        return Some((sort_ms, id));
    }
    let max_flagged_read = incoming
        .iter()
        .filter(|(_, _, is_read)| *is_read == Some(true))
        .map(|(sort_ms, id, _)| (*sort_ms, *id))
        .max();
    if max_flagged_read.is_some() {
        return max_flagged_read;
    }
    let unread = usize::try_from(unread_count).unwrap_or(usize::MAX);
    if unread >= incoming.len() {
        return None;
    }
    let (sort_ms, id, _) = incoming[incoming.len() - unread - 1];
    Some((sort_ms, id))
}

fn canonicalize_staged_v1_v2(tx: &Transaction<'_>, cancel: &AtomicBool) -> Result<(), BackupError> {
    let check_cancel = || {
        if cancel.load(Ordering::Acquire) {
            Err(BackupError::Cancelled)
        } else {
            Ok(())
        }
    };

    let mut raw_to_canonical_radio: HashMap<UuidBytes, UuidBytes> = HashMap::new();
    let mut raw_radio_pk: HashMap<UuidBytes, Vec<u8>> = HashMap::new();
    let mut device_priority_by_raw_radio: HashMap<UuidBytes, (std::cmp::Reverse<i64>, i64)> =
        HashMap::new();
    {
        let mut stmt = tx.prepare(
            "SELECT rowid, raw_radio_id, public_key, last_connected_ms
             FROM devices ORDER BY rowid ASC;",
        )?;
        let mut rows = stmt.query([])?;
        let mut updates = Vec::new();
        while let Some(r) = rows.next()? {
            check_cancel()?;
            let rowid: i64 = r.get(0)?;
            let raw_rid = staging_blob_uuid(r, 1)?;
            let pk: Vec<u8> = r.get(2)?;
            let last_connected_ms: i64 = r.get(3)?;
            if let Some(prev_pk) = raw_radio_pk.get(&raw_rid)
                && prev_pk != &pk
            {
                return Err(BackupError::CorruptedManifest);
            }
            raw_radio_pk.entry(raw_rid).or_insert_with(|| pk.clone());
            device_priority_by_raw_radio
                .entry(raw_rid)
                .or_insert((std::cmp::Reverse(last_connected_ms), rowid));
            let canonical_rid = derive_radio_id_or_legacy_fallback(&pk, &raw_rid);
            let effective_pk = if pk.is_empty() || (pk.len() == 32 && pk.iter().all(|&b| b == 0)) {
                derive_legacy_keyless_placeholder_public_key(&canonical_rid).to_vec()
            } else {
                pk
            };
            raw_to_canonical_radio.insert(raw_rid, canonical_rid);
            updates.push((rowid, canonical_rid, effective_pk));
        }
        drop(rows);
        drop(stmt);
        let mut upd =
            tx.prepare("UPDATE devices SET radio_id = ?2, public_key = ?3 WHERE rowid = ?1;")?;
        for (rowid, canonical_rid, effective_pk) in updates {
            upd.execute(params![rowid, &canonical_rid[..], &effective_pk])?;
        }
    }

    let resolve_rid =
        |raw: UuidBytes| -> UuidBytes { raw_to_canonical_radio.get(&raw).copied().unwrap_or(raw) };

    let mut raw_slot_to_channel: HashMap<(UuidBytes, u8), UuidBytes> = HashMap::new();
    let mut raw_ch_id_to_canonical: HashMap<(UuidBytes, UuidBytes), UuidBytes> = HashMap::new();
    let mut channel_secret_by_canonical: HashMap<UuidBytes, [u8; 16]> = HashMap::new();
    let mut channel_rows_for_wm: Vec<(i64, UuidBytes, i64)> = Vec::new();
    {
        let mut stmt = tx.prepare(
            "SELECT rowid, id, raw_radio_id, name, secret, is_enabled, legacy_channel_index, unread_count
             FROM channels ORDER BY rowid ASC;",
        )?;
        let mut rows = stmt.query([])?;
        let mut empty_updates = Vec::new();
        let mut valid_updates = Vec::new();
        type SlotBindingEntry = ((std::cmp::Reverse<i64>, i64), i64, UuidBytes, u8, UuidBytes);
        let mut slot_bindings: Vec<SlotBindingEntry> = Vec::new();
        while let Some(r) = rows.next()? {
            check_cancel()?;
            let rowid: i64 = r.get(0)?;
            let raw_ch_id = staging_blob_uuid(r, 1)?;
            let raw_rid = staging_blob_uuid(r, 2)?;
            let name: String = r.get(3)?;
            let secret: Vec<u8> = r.get(4)?;
            let is_enabled: bool = r.get(5)?;
            let legacy_idx: Option<u8> = r.get::<_, Option<i64>>(6)?.map(|v| v as u8);
            let unread_count: i64 = r.get(7)?;
            let canonical_rid = resolve_rid(raw_rid);
            if is_empty_zero_secret_channel(&name, &secret) {
                empty_updates.push((rowid, canonical_rid));
                continue;
            }
            let norm_secret = normalize_legacy_channel_secret(&name, &secret, legacy_idx);
            let kind = ChannelKind::classify(&name, &norm_secret);
            let canonical_ch_id = derive_channel_id(&canonical_rid, &norm_secret);
            valid_updates.push((
                rowid,
                canonical_ch_id,
                canonical_rid,
                norm_secret.clone(),
                kind.as_sql_str(),
            ));
            raw_ch_id_to_canonical.insert((raw_rid, raw_ch_id), canonical_ch_id);
            channel_rows_for_wm.push((rowid, canonical_ch_id, unread_count));
            if let Ok(s16) = <[u8; 16]>::try_from(norm_secret.as_slice()) {
                channel_secret_by_canonical.insert(canonical_ch_id, s16);
            }
            if let Some(idx) = legacy_idx {
                raw_slot_to_channel.insert((raw_rid, idx), canonical_ch_id);
                if is_enabled {
                    let dev_prio = device_priority_by_raw_radio
                        .get(&raw_rid)
                        .copied()
                        .unwrap_or((std::cmp::Reverse(i64::MIN), i64::MAX));
                    slot_bindings.push((dev_prio, rowid, canonical_rid, idx, canonical_ch_id));
                }
            }
        }
        drop(rows);
        drop(stmt);

        let mut upd_empty = tx.prepare("UPDATE channels SET radio_id = ?2 WHERE rowid = ?1;")?;
        for (rowid, canonical_rid) in empty_updates {
            upd_empty.execute(params![rowid, &canonical_rid[..]])?;
        }
        let mut upd_valid = tx.prepare(
            "UPDATE channels SET id = ?2, radio_id = ?3, secret = ?4, canonical_secret = ?4, kind = ?5 WHERE rowid = ?1;",
        )?;
        for (rowid, canonical_ch_id, canonical_rid, norm_secret, kind_sql) in valid_updates {
            upd_valid.execute(params![
                rowid,
                &canonical_ch_id[..],
                &canonical_rid[..],
                norm_secret.as_slice(),
                kind_sql,
            ])?;
        }
        slot_bindings.sort_by_key(|&(dev_prio, ch_rowid, _, _, _)| (dev_prio, ch_rowid));
        let mut ins_slot = tx.prepare(
            "INSERT INTO radio_channel_slots (radio_id, slot_index, channel_id, updated_at_ms)
             VALUES (?1, ?2, ?3, 0);",
        )?;
        for (_, _, canonical_rid, idx, canonical_ch_id) in slot_bindings {
            ins_slot.execute(params![&canonical_rid[..], idx, &canonical_ch_id[..]])?;
        }
    }

    let mut raw_contact_id_to_canonical: HashMap<UuidBytes, UuidBytes> = HashMap::new();
    let mut contact_prefix_by_canonical: HashMap<UuidBytes, [u8; 6]> = HashMap::new();
    let mut contact_rows_for_wm: Vec<(i64, UuidBytes, i64)> = Vec::new();
    {
        let mut stmt = tx.prepare(
            "SELECT rowid, id, radio_id, public_key, unread_count FROM contacts ORDER BY rowid ASC;",
        )?;
        let mut rows = stmt.query([])?;
        let mut updates = Vec::new();
        while let Some(r) = rows.next()? {
            check_cancel()?;
            let rowid: i64 = r.get(0)?;
            let raw_id = staging_blob_uuid(r, 1)?;
            let raw_rid = staging_blob_uuid(r, 2)?;
            let pk: Vec<u8> = r.get(3)?;
            let unread_count: i64 = r.get(4)?;
            let canonical_rid = resolve_rid(raw_rid);
            let canonical_id = derive_contact_id(&canonical_rid, &pk);
            raw_contact_id_to_canonical.insert(raw_id, canonical_id);
            if let Some(p6) = pk.get(..6).and_then(|s| <[u8; 6]>::try_from(s).ok()) {
                contact_prefix_by_canonical.insert(canonical_id, p6);
            }
            contact_rows_for_wm.push((rowid, canonical_id, unread_count));
            updates.push((rowid, canonical_id, canonical_rid));
        }
        drop(rows);
        drop(stmt);
        let mut upd = tx.prepare("UPDATE contacts SET id = ?2, radio_id = ?3 WHERE rowid = ?1;")?;
        for (rowid, canonical_id, canonical_rid) in updates {
            upd.execute(params![rowid, &canonical_id[..], &canonical_rid[..]])?;
        }
    }

    let mut raw_room_id_to_canonical: HashMap<UuidBytes, UuidBytes> = HashMap::new();
    let mut room_rows_for_wm: Vec<(i64, UuidBytes, i64)> = Vec::new();
    {
        let mut stmt = tx.prepare(
            "SELECT rowid, id, radio_id, public_key, unread_count FROM room_memberships ORDER BY rowid ASC;",
        )?;
        let mut rows = stmt.query([])?;
        let mut updates = Vec::new();
        while let Some(r) = rows.next()? {
            check_cancel()?;
            let rowid: i64 = r.get(0)?;
            let raw_id = staging_blob_uuid(r, 1)?;
            let raw_rid = staging_blob_uuid(r, 2)?;
            let pk: Vec<u8> = r.get(3)?;
            let unread_count: i64 = r.get(4)?;
            let canonical_rid = resolve_rid(raw_rid);
            let canonical_id = derive_room_membership_id(&canonical_rid, &pk);
            raw_room_id_to_canonical.insert(raw_id, canonical_id);
            room_rows_for_wm.push((rowid, canonical_id, unread_count));
            updates.push((rowid, canonical_id, canonical_rid));
        }
        drop(rows);
        drop(stmt);
        let mut upd =
            tx.prepare("UPDATE room_memberships SET id = ?2, radio_id = ?3 WHERE rowid = ?1;")?;
        for (rowid, canonical_id, canonical_rid) in updates {
            upd.execute(params![rowid, &canonical_id[..], &canonical_rid[..]])?;
        }
    }

    {
        let mut stmt = tx.prepare(
            "SELECT rowid, radio_id, public_key FROM remote_admin_targets ORDER BY rowid ASC;",
        )?;
        let mut rows = stmt.query([])?;
        let mut updates = Vec::new();
        while let Some(r) = rows.next()? {
            check_cancel()?;
            let rowid: i64 = r.get(0)?;
            let raw_rid = staging_blob_uuid(r, 1)?;
            let pk: Vec<u8> = r.get(2)?;
            let canonical_rid = resolve_rid(raw_rid);
            let canonical_id = derive_remote_admin_target_id(&canonical_rid, &pk);
            updates.push((rowid, canonical_id, canonical_rid));
        }
        drop(rows);
        drop(stmt);
        let mut upd =
            tx.prepare("UPDATE remote_admin_targets SET id = ?2, radio_id = ?3 WHERE rowid = ?1;")?;
        for (rowid, canonical_id, canonical_rid) in updates {
            upd.execute(params![rowid, &canonical_id[..], &canonical_rid[..]])?;
        }
    }

    {
        let mut stmt = tx.prepare(
            "SELECT rowid, radio_id, name FROM blocked_channel_senders ORDER BY rowid ASC;",
        )?;
        let mut rows = stmt.query([])?;
        let mut updates = Vec::new();
        while let Some(r) = rows.next()? {
            check_cancel()?;
            let rowid: i64 = r.get(0)?;
            let raw_rid = staging_blob_uuid(r, 1)?;
            let name: String = r.get(2)?;
            let canonical_rid = resolve_rid(raw_rid);
            let canonical_id = derive_blocked_channel_sender_id(&canonical_rid, &name);
            updates.push((rowid, canonical_id, canonical_rid));
        }
        drop(rows);
        drop(stmt);
        let mut upd = tx.prepare(
            "UPDATE blocked_channel_senders SET id = ?2, radio_id = ?3 WHERE rowid = ?1;",
        )?;
        for (rowid, canonical_id, canonical_rid) in updates {
            upd.execute(params![rowid, &canonical_id[..], &canonical_rid[..]])?;
        }
    }

    let mut raw_message_id_to_canonical: HashMap<UuidBytes, UuidBytes> = HashMap::new();
    let mut incoming_by_contact: HashMap<UuidBytes, Vec<(i64, UuidBytes, Option<bool>)>> =
        HashMap::new();
    let mut incoming_by_channel: HashMap<UuidBytes, Vec<(i64, UuidBytes, Option<bool>)>> =
        HashMap::new();
    {
        let mut media_lookup = tx.prepare("SELECT data FROM media_blobs WHERE sha256 = ?1;")?;
        let mut stmt = tx.prepare(
            "SELECT rowid, id, raw_radio_id, contact_id, channel_id, legacy_channel_index,
                    text, timestamp, created_at_ms, sort_date_ms, direction_raw_value, status,
                    text_type_raw_value, sender_key_prefix, sender_node_name, sender_timestamp,
                    payload_kind, media_sha256, reply_to_id, reaction_target_message_id, is_read
             FROM messages
             ORDER BY sort_date_ms ASC, timestamp ASC, created_at_ms ASC, rowid ASC;",
        )?;
        let mut rows = stmt.query([])?;
        struct MsgUpdate {
            rowid: i64,
            canonical_id: UuidBytes,
            canonical_rid: UuidBytes,
            contact_id: Option<UuidBytes>,
            channel_id: Option<UuidBytes>,
            legacy_channel_index: Option<u8>,
            dedup_key: String,
            raw_reply_to: Option<UuidBytes>,
            raw_rx_target: Option<UuidBytes>,
        }
        let mut updates: Vec<MsgUpdate> = Vec::new();
        while let Some(r) = rows.next()? {
            check_cancel()?;
            let rowid: i64 = r.get(0)?;
            let raw_id = staging_blob_uuid(r, 1)?;
            let raw_rid = staging_blob_uuid(r, 2)?;
            let raw_cid = staging_opt_blob_uuid(r, 3)?;
            let raw_ch_id = staging_opt_blob_uuid(r, 4)?;
            let legacy_idx: Option<u8> = r.get::<_, Option<i64>>(5)?.map(|v| v as u8);
            let text: String = r.get(6)?;
            let ts: u32 =
                u32::try_from(r.get::<_, i64>(7)?.clamp(0, i64::from(u32::MAX))).unwrap_or(0);
            let created_at_ms: i64 = r.get(8)?;
            let sort_date_ms: i64 = r.get(9)?;
            let dir: i64 = r.get(10)?;
            let status_raw: String = r.get(11)?;
            let text_type = u8::try_from(r.get::<_, i64>(12)?).unwrap_or(0);
            let sender_key_prefix: Option<Vec<u8>> = r.get(13)?;
            let sender_node_name: Option<String> = r.get(14)?;
            let sender_timestamp = r
                .get::<_, Option<i64>>(15)?
                .map(|v| v.clamp(0, i64::from(u32::MAX)) as u32);
            let payload_kind_raw: String = r.get(16)?;
            let payload_kind = MessagePayloadKind::from_sql_str(&payload_kind_raw)
                .map_err(|_| BackupError::InvalidFile)?;
            let media_sha256 = staging_opt_sha256(r, 17)?;
            let raw_reply_to = staging_opt_blob_uuid(r, 18)?;
            let raw_rx_target = staging_opt_blob_uuid(r, 19)?;
            let is_read: Option<bool> = r.get(20)?;

            let canonical_rid = resolve_rid(raw_rid);
            let (resolved_ch_id, resolved_cid, next_legacy_idx) = if let Some(idx) = legacy_idx {
                if let Some(&canon_ch) = raw_slot_to_channel.get(&(raw_rid, idx)) {
                    (Some(canon_ch), None, None)
                } else {
                    (None, None, Some(idx))
                }
            } else {
                let ch = raw_ch_id.map(|c| {
                    raw_ch_id_to_canonical
                        .get(&(raw_rid, c))
                        .copied()
                        .unwrap_or(c)
                });
                let cid = if ch.is_some() {
                    None
                } else {
                    raw_cid.map(|c| raw_contact_id_to_canonical.get(&c).copied().unwrap_or(c))
                };
                (ch, cid, None)
            };

            let effective_ts = if ts == 0 {
                ms_to_unix_secs_floor(created_at_ms)
            } else {
                ts
            };
            let media_bytes: Option<Vec<u8>> = if let Some(sha) = media_sha256 {
                media_lookup
                    .query_row([&sha[..]], |mr| mr.get::<_, Vec<u8>>(0))
                    .ok()
            } else {
                None
            };
            let dg = resolved_ch_id.and_then(|_| match payload_kind {
                MessagePayloadKind::Text => None,
                MessagePayloadKind::McoImage => media_bytes
                    .as_deref()
                    .map(|b| (MCO_IMAGE_APP_DATA_TYPE, b.to_vec()))
                    .or_else(|| {
                        classify_channel_datagram_for_transport(
                            MessageTransport::ChannelDataMcoImage,
                            &text,
                            effective_ts,
                            sender_timestamp,
                            sender_node_name.as_deref(),
                        )
                    }),
                MessagePayloadKind::MeshSeq => media_bytes
                    .as_deref()
                    .map(|b| (MESH_SEQ_APP_DATA_TYPE, b.to_vec()))
                    .or_else(|| {
                        classify_channel_datagram_for_transport(
                            MessageTransport::ChannelDataMeshSeq,
                            &text,
                            effective_ts,
                            sender_timestamp,
                            sender_node_name.as_deref(),
                        )
                    }),
            });

            let dedup_key = if dir == MESSAGE_DIRECTION_OUTGOING {
                let conv_id = resolved_cid.or(resolved_ch_id).unwrap_or(canonical_rid);
                outgoing_message_dedup_key(&conv_id, created_at_ms, &raw_id)
            } else {
                let wire_sender_ts = sender_timestamp.unwrap_or(effective_ts);
                let computed = if let Some(ch_id) = resolved_ch_id {
                    channel_secret_by_canonical
                        .get(&ch_id)
                        .and_then(|secret| match payload_kind {
                            MessagePayloadKind::Text => Some(channel_text_dedup_key(
                                secret,
                                wire_sender_ts,
                                sender_node_name.as_deref(),
                                &text,
                            )),
                            MessagePayloadKind::McoImage | MessagePayloadKind::MeshSeq => dg
                                .as_ref()
                                .map(|(dt, bytes)| channel_datagram_dedup_key(secret, *dt, bytes)),
                        })
                } else {
                    sender_key_prefix
                        .as_deref()
                        .and_then(|p| <[u8; 6]>::try_from(p).ok())
                        .or_else(|| {
                            resolved_cid.and_then(|c| contact_prefix_by_canonical.get(&c).copied())
                        })
                        .map(|p6| direct_message_dedup_key(&p6, wire_sender_ts, text_type, &text))
                };
                computed.unwrap_or_else(|| {
                    fallback_incoming_message_dedup_key(
                        canonical_rid,
                        resolved_cid,
                        resolved_ch_id,
                        wire_sender_ts,
                        text_type,
                        sender_key_prefix.as_deref(),
                        sender_node_name.as_deref(),
                        &text,
                        media_bytes.as_deref(),
                    )
                })
            };

            let canonical_id = derive_message_id(&canonical_rid, &dedup_key);
            raw_message_id_to_canonical.insert(raw_id, canonical_id);

            let is_ch_scope = resolved_ch_id.is_some() || next_legacy_idx.is_some();
            let status = MessageStatus::from_sql(dir, is_ch_scope, &status_raw)
                .map_err(|_| BackupError::InvalidFile)?;
            let is_carrier = is_legacy_reaction_carrier(
                raw_rx_target.is_some(),
                &text,
                dir,
                status,
                !is_ch_scope,
            );
            if dir == MESSAGE_DIRECTION_INCOMING && !is_carrier {
                if let Some(ch_id) = resolved_ch_id {
                    incoming_by_channel.entry(ch_id).or_default().push((
                        sort_date_ms,
                        canonical_id,
                        is_read,
                    ));
                } else if let Some(cid) = resolved_cid {
                    incoming_by_contact.entry(cid).or_default().push((
                        sort_date_ms,
                        canonical_id,
                        is_read,
                    ));
                }
            }

            updates.push(MsgUpdate {
                rowid,
                canonical_id,
                canonical_rid,
                contact_id: resolved_cid,
                channel_id: resolved_ch_id,
                legacy_channel_index: next_legacy_idx,
                dedup_key,
                raw_reply_to,
                raw_rx_target,
            });
        }
        drop(rows);
        drop(stmt);
        drop(media_lookup);

        let mut upd = tx.prepare(
            "UPDATE messages
             SET id = ?2,
                 radio_id = ?3,
                 contact_id = ?4,
                 channel_id = ?5,
                 legacy_channel_index = ?6,
                 deduplication_key = ?7,
                 reply_to_id = ?8,
                 reaction_target_message_id = ?9
             WHERE rowid = ?1;",
        )?;
        for u in updates {
            let reply_to = u
                .raw_reply_to
                .map(|id| raw_message_id_to_canonical.get(&id).copied().unwrap_or(id));
            let rx_target = u
                .raw_rx_target
                .map(|id| raw_message_id_to_canonical.get(&id).copied().unwrap_or(id));
            upd.execute(params![
                u.rowid,
                &u.canonical_id[..],
                &u.canonical_rid[..],
                u.contact_id.as_ref().map(|b| &b[..]),
                u.channel_id.as_ref().map(|b| &b[..]),
                u.legacy_channel_index,
                &u.dedup_key,
                reply_to.as_ref().map(|b| &b[..]),
                rx_target.as_ref().map(|b| &b[..]),
            ])?;
        }
    }

    {
        let mut upd_c = tx.prepare(
            "UPDATE contacts SET last_read_sort_date_ms = ?2, last_read_message_id = ?3 WHERE rowid = ?1;",
        )?;
        for (rowid, canonical_cid, unread_count) in contact_rows_for_wm {
            if let Some(incoming) = incoming_by_contact.get(&canonical_cid)
                && let Some((sort_ms, mid)) =
                    synthesize_v1_v2_read_watermark(unread_count, incoming)
            {
                upd_c.execute(params![rowid, sort_ms, &mid[..]])?;
            }
        }
        let mut upd_ch = tx.prepare(
            "UPDATE channels SET last_read_sort_date_ms = ?2, last_read_message_id = ?3 WHERE rowid = ?1;",
        )?;
        for (rowid, canonical_ch_id, unread_count) in channel_rows_for_wm {
            if let Some(incoming) = incoming_by_channel.get(&canonical_ch_id)
                && let Some((sort_ms, mid)) =
                    synthesize_v1_v2_read_watermark(unread_count, incoming)
            {
                upd_ch.execute(params![rowid, sort_ms, &mid[..]])?;
            }
        }
    }

    let mut remote_room_msgs_by_room: HashMap<UuidBytes, Vec<(i64, UuidBytes, Option<bool>)>> =
        HashMap::new();
    {
        let mut stmt = tx.prepare(
            "SELECT rowid, id, room_membership_id, author_kind, author_key_prefix, text, timestamp, created_at_ms, deduplication_key
             FROM room_messages
             ORDER BY timestamp ASC, created_at_ms ASC, rowid ASC;",
        )?;
        let mut rows = stmt.query([])?;
        let mut updates = Vec::new();
        while let Some(r) = rows.next()? {
            check_cancel()?;
            let rowid: i64 = r.get(0)?;
            let raw_id = staging_blob_uuid(r, 1)?;
            let raw_room_id = staging_blob_uuid(r, 2)?;
            let author_kind: String = r.get(3)?;
            let author_prefix: Option<Vec<u8>> = r.get(4)?;
            let text: String = r.get(5)?;
            let ts: u32 =
                u32::try_from(r.get::<_, i64>(6)?.clamp(0, i64::from(u32::MAX))).unwrap_or(0);
            let created_at_ms: i64 = r.get(7)?;
            let raw_dk: String = r.get(8)?;
            let canonical_room_id = raw_room_id_to_canonical
                .get(&raw_room_id)
                .copied()
                .unwrap_or(raw_room_id);
            let dedup_key = if raw_dk.trim().is_empty() {
                if author_kind == "self_local" {
                    outgoing_room_message_dedup_key(&canonical_room_id, created_at_ms, &raw_id)
                } else {
                    canonical_remote_room_dedup_key(
                        &canonical_room_id,
                        ts,
                        author_prefix.as_deref(),
                        &text,
                    )
                }
            } else {
                raw_dk
            };
            let canonical_rm_id = derive_room_message_id(&canonical_room_id, &dedup_key);
            if author_kind != "self_local" {
                remote_room_msgs_by_room
                    .entry(canonical_room_id)
                    .or_default()
                    .push((room_post_sort_ms(ts, created_at_ms), canonical_rm_id, None));
            }
            updates.push((rowid, canonical_rm_id, canonical_room_id, dedup_key));
        }
        drop(rows);
        drop(stmt);
        let mut upd = tx.prepare(
            "UPDATE room_messages SET id = ?2, room_membership_id = ?3, deduplication_key = ?4 WHERE rowid = ?1;",
        )?;
        for (rowid, canonical_rm_id, canonical_room_id, dedup_key) in updates {
            upd.execute(params![
                rowid,
                &canonical_rm_id[..],
                &canonical_room_id[..],
                &dedup_key,
            ])?;
        }
        let mut upd_room = tx.prepare(
            "UPDATE room_memberships SET last_read_sort_date_ms = ?2, last_read_message_id = ?3 WHERE rowid = ?1;",
        )?;
        for (rowid, canonical_room_id, unread_count) in room_rows_for_wm {
            if let Some(mut remote_msgs) = remote_room_msgs_by_room.remove(&canonical_room_id) {
                remote_msgs.sort_by_key(|&(sort_ms, id, _)| (sort_ms, id));
                if let Some((sort_ms, mid)) =
                    synthesize_v1_v2_read_watermark(unread_count, &remote_msgs)
                {
                    upd_room.execute(params![rowid, sort_ms, &mid[..]])?;
                }
            }
        }
    }

    {
        let mut stmt = tx.prepare(
            "SELECT rowid, message_id, radio_id, contact_id, emoji, sender_name, legacy_channel_index
             FROM reactions ORDER BY rowid ASC;",
        )?;
        let mut rows = stmt.query([])?;
        let mut updates = Vec::new();
        while let Some(r) = rows.next()? {
            check_cancel()?;
            let rowid: i64 = r.get(0)?;
            let raw_msg_id = staging_blob_uuid(r, 1)?;
            let raw_rid = staging_blob_uuid(r, 2)?;
            let raw_cid = staging_opt_blob_uuid(r, 3)?;
            let emoji: String = r.get(4)?;
            let sender_name: String = r.get(5)?;
            let legacy_idx: Option<u8> = r.get::<_, Option<i64>>(6)?.map(|v| v as u8);
            let canonical_rid = resolve_rid(raw_rid);
            let canonical_msg_id = raw_message_id_to_canonical
                .get(&raw_msg_id)
                .copied()
                .unwrap_or(raw_msg_id);
            let canonical_cid =
                raw_cid.map(|c| raw_contact_id_to_canonical.get(&c).copied().unwrap_or(c));
            let canonical_rx_id = derive_reaction_id(&canonical_msg_id, &sender_name, &emoji);
            let next_legacy_idx =
                legacy_idx.filter(|&idx| !raw_slot_to_channel.contains_key(&(raw_rid, idx)));
            updates.push((
                rowid,
                canonical_rx_id,
                canonical_msg_id,
                canonical_rid,
                canonical_cid,
                next_legacy_idx,
            ));
        }
        drop(rows);
        drop(stmt);
        let mut upd = tx.prepare(
            "UPDATE reactions
             SET id = ?2, message_id = ?3, radio_id = ?4, contact_id = ?5, legacy_channel_index = ?6
             WHERE rowid = ?1;",
        )?;
        for (rowid, rx_id, msg_id, rid, cid, legacy_idx) in updates {
            upd.execute(params![
                rowid,
                &rx_id[..],
                &msg_id[..],
                &rid[..],
                cid.as_ref().map(|b| &b[..]),
                legacy_idx,
            ])?;
        }
    }

    {
        let mut stmt = tx.prepare(
            "SELECT rowid, message_id, received_at_ms, path_nodes, path_length, rx_log_entry_id
             FROM message_repeats ORDER BY rowid ASC;",
        )?;
        let mut rows = stmt.query([])?;
        let mut ordinals: HashMap<(UuidBytes, u8, Vec<u8>, i64), i64> = HashMap::new();
        let mut updates = Vec::new();
        while let Some(r) = rows.next()? {
            check_cancel()?;
            let rowid: i64 = r.get(0)?;
            let raw_msg_id = staging_blob_uuid(r, 1)?;
            let received_at_ms: i64 = r.get(2)?;
            let path_nodes: Vec<u8> = r.get(3)?;
            let path_length = (r.get::<_, i64>(4)? as i8) as u8;
            let rx_log_entry_id = staging_opt_blob_uuid(r, 5)?;
            let canonical_msg_id = raw_message_id_to_canonical
                .get(&raw_msg_id)
                .copied()
                .unwrap_or(raw_msg_id);
            let ord_entry = ordinals
                .entry((
                    canonical_msg_id,
                    path_length,
                    path_nodes.clone(),
                    received_at_ms,
                ))
                .or_insert(0);
            let ordinal = *ord_entry;
            *ord_entry += 1;
            let canonical_rep_id = derive_message_repeat_id(
                &canonical_msg_id,
                path_length,
                &path_nodes,
                received_at_ms,
                rx_log_entry_id.as_ref(),
                ordinal,
            );
            updates.push((rowid, canonical_rep_id, canonical_msg_id));
        }
        drop(rows);
        drop(stmt);
        let mut upd =
            tx.prepare("UPDATE message_repeats SET id = ?2, message_id = ?3 WHERE rowid = ?1;")?;
        for (rowid, rep_id, msg_id) in updates {
            upd.execute(params![rowid, &rep_id[..], &msg_id[..]])?;
        }
    }

    {
        let mut raw_path_to_canonical: HashMap<UuidBytes, UuidBytes> = HashMap::new();
        let mut stmt = tx.prepare(
            "SELECT rowid, id, radio_id, path_bytes, hash_width FROM saved_trace_paths ORDER BY rowid ASC;",
        )?;
        let mut rows = stmt.query([])?;
        let mut updates = Vec::new();
        while let Some(r) = rows.next()? {
            check_cancel()?;
            let rowid: i64 = r.get(0)?;
            let raw_id = staging_blob_uuid(r, 1)?;
            let raw_rid = staging_blob_uuid(r, 2)?;
            let path_bytes: Vec<u8> = r.get(3)?;
            let hash_width = u8::try_from(r.get::<_, i64>(4)?).unwrap_or(1);
            let canonical_rid = resolve_rid(raw_rid);
            let canonical_id = derive_trace_path_id(&canonical_rid, &path_bytes, hash_width);
            raw_path_to_canonical.insert(raw_id, canonical_id);
            updates.push((rowid, canonical_id, canonical_rid));
        }
        drop(rows);
        drop(stmt);
        let mut upd =
            tx.prepare("UPDATE saved_trace_paths SET id = ?2, radio_id = ?3 WHERE rowid = ?1;")?;
        for (rowid, canonical_id, canonical_rid) in updates {
            upd.execute(params![rowid, &canonical_id[..], &canonical_rid[..]])?;
        }
        if !raw_path_to_canonical.is_empty() {
            let mut run_stmt =
                tx.prepare("SELECT rowid, saved_path_id FROM trace_path_runs ORDER BY rowid ASC;")?;
            let mut run_rows = run_stmt.query([])?;
            let mut run_updates = Vec::new();
            while let Some(r) = run_rows.next()? {
                let rowid: i64 = r.get(0)?;
                let raw_pid = staging_blob_uuid(r, 1)?;
                if let Some(&canonical_pid) = raw_path_to_canonical.get(&raw_pid)
                    && canonical_pid != raw_pid
                {
                    run_updates.push((rowid, canonical_pid));
                }
            }
            drop(run_rows);
            drop(run_stmt);
            let mut upd_run =
                tx.prepare("UPDATE trace_path_runs SET saved_path_id = ?2 WHERE rowid = ?1;")?;
            for (rowid, canonical_pid) in run_updates {
                upd_run.execute(params![rowid, &canonical_pid[..]])?;
            }
        }
    }

    {
        let mut stmt = tx.prepare(
            "SELECT rowid, radio_id, public_key FROM discovered_nodes ORDER BY rowid ASC;",
        )?;
        let mut rows = stmt.query([])?;
        let mut updates = Vec::new();
        while let Some(r) = rows.next()? {
            check_cancel()?;
            let rowid: i64 = r.get(0)?;
            let raw_rid = staging_blob_uuid(r, 1)?;
            let pk: Vec<u8> = r.get(2)?;
            let canonical_rid = resolve_rid(raw_rid);
            let canonical_id = derive_discovered_node_id(&canonical_rid, &pk);
            updates.push((rowid, canonical_id, canonical_rid));
        }
        drop(rows);
        drop(stmt);
        let mut upd =
            tx.prepare("UPDATE discovered_nodes SET id = ?2, radio_id = ?3 WHERE rowid = ?1;")?;
        for (rowid, canonical_id, canonical_rid) in updates {
            upd.execute(params![rowid, &canonical_id[..], &canonical_rid[..]])?;
        }
    }

    {
        let mut stmt = tx.prepare(
            "SELECT rowid, self_radio_id FROM node_status_snapshots WHERE self_radio_id IS NOT NULL ORDER BY rowid ASC;",
        )?;
        let mut rows = stmt.query([])?;
        let mut updates = Vec::new();
        while let Some(r) = rows.next()? {
            check_cancel()?;
            let rowid: i64 = r.get(0)?;
            let raw_rid = staging_blob_uuid(r, 1)?;
            let canonical_rid = resolve_rid(raw_rid);
            if canonical_rid != raw_rid {
                updates.push((rowid, canonical_rid));
            }
        }
        drop(rows);
        drop(stmt);
        let mut upd =
            tx.prepare("UPDATE node_status_snapshots SET self_radio_id = ?2 WHERE rowid = ?1;")?;
        for (rowid, canonical_rid) in updates {
            upd.execute(params![rowid, &canonical_rid[..]])?;
        }
    }

    Ok(())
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
        saw_v1_v2_entity: false,
        saw_v3_entity: false,
        export_date: None,
        export_date_ms: None,
        app_version: None,
        app_build: None,
        manifest: None,
        observed: BackupManifest::default(),
        observed_v1_v2_session_count: 0,
        observed_media_blob_count: 0,
        observed_radio_channel_slot_count: 0,
        observed_radio_key_alias_count: 0,
        observed_radio_wifi_endpoint_count: 0,
        observed_text_rule_count: 0,
        observed_user_preference_count: 0,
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
    let saw_all_v1_v2_keys = V1_V2_REQUIRED_TOP_LEVEL_KEYS
        .iter()
        .all(|k| ctx.seen_keys.contains(k));
    let saw_any_v1_v2_key = V1_V2_REQUIRED_TOP_LEVEL_KEYS
        .iter()
        .any(|k| ctx.seen_keys.contains(k));
    let saw_all_v3_keys = V3_REQUIRED_TOP_LEVEL_KEYS
        .iter()
        .all(|k| ctx.seen_keys.contains(k));
    let saw_any_v3_key = V3_REQUIRED_TOP_LEVEL_KEYS
        .iter()
        .any(|k| ctx.seen_keys.contains(k));

    if (version <= 2 && (!saw_all_v1_v2_keys || saw_any_v3_key || ctx.saw_v3_entity))
        || (version >= 3 && (!saw_all_v3_keys || saw_any_v1_v2_key || ctx.saw_v1_v2_entity))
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
            let expected = WireManifestV3::from_backup_manifest_and_extras(
                &ctx.observed,
                ctx.observed_media_blob_count,
                ctx.observed_radio_channel_slot_count,
                ctx.observed_radio_key_alias_count,
                ctx.observed_radio_wifi_endpoint_count,
                ctx.observed_text_rule_count,
                ctx.observed_user_preference_count,
            );
            if manifest != expected {
                return Err(BackupError::CorruptedManifest);
            }
            manifest.into_backup_manifest()
        }
        _ => return Err(BackupError::InvalidFile),
    };

    let export_date = if version <= 2 {
        ctx.export_date.ok_or(BackupError::InvalidFile)?
    } else {
        ms_to_secs_f64(ctx.export_date_ms.ok_or(BackupError::InvalidFile)?)
    };
    let (app_version, app_build, user_defaults) = (
        ctx.app_version.ok_or(BackupError::InvalidFile)?,
        ctx.app_build.ok_or(BackupError::InvalidFile)?,
        ctx.user_defaults,
    );

    if version >= 3 {
        let missing_media_blob: bool = tx.query_row(
            "SELECT EXISTS(
                 SELECT 1 FROM messages m
                 WHERE m.media_sha256 IS NOT NULL
                   AND NOT EXISTS (SELECT 1 FROM media_blobs mb WHERE mb.sha256 = m.media_sha256)
             );",
            [],
            |r| r.get(0),
        )?;
        if missing_media_blob {
            return Err(BackupError::CorruptedManifest);
        }
    } else {
        canonicalize_staged_v1_v2(&tx, cancel)?;
    }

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
