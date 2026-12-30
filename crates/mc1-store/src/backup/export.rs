use crate::backup::{
    UnlinkGuard,
    dto::{
        BackupManifest, ChannelKind, ContactNodeType, FloodScope, MessagePayloadKind,
        MessageStatus, ReactionStatus, RoomMessageStatus, RoomPostAuthor, TraceHashWidth,
    },
    preferences::BackupUserDefaultsDto,
    serde_codecs::secs_f64_to_ms_clamped,
    wire_v3::{
        WireBlockedChannelSenderV3, WireChannelV3, WireContactV3, WireDeviceV3,
        WireDiscoveredNodeV3, WireManifestV3, WireMediaBlobV3, WireMessageRepeatV3, WireMessageV3,
        WireNodeStatusSnapshotV3, WireRadioChannelSlotV3, WireRadioKeyAliasV3,
        WireRadioWifiEndpointV3, WireReactionV3, WireRemoteAdminTargetV3, WireRoomMembershipV3,
        WireRoomMessageV3, WireSavedTracePathV3, WireTextRuleV3, WireTracePathRunV3,
        WireUserPreferenceV3,
    },
};
use crate::db::{SqliteStore, blob_uuid, opt_blob_sha256, opt_blob_uuid};
use crate::error::{BackupError, StorageError};
use crate::store::{
    diagnostics::{SNAPSHOT_SELECT_COLS, map_snapshot_row},
    discovered_nodes::{DISCOVERED_NODE_SELECT_COLS, map_discovered_node_row},
};
use flate2::{Compression, write::DeflateEncoder};
use rusqlite::{Row, Statement, Transaction};
use serde::Serialize;
use std::fs::{self, File, OpenOptions};
use std::io::{BufWriter, ErrorKind, Write};
use std::path::{Path, PathBuf};
use std::sync::{
    Arc,
    atomic::{AtomicBool, AtomicU64, Ordering},
};

const SELECT_DEVICES: &str = "SELECT r.radio_id, r.public_key, r.node_name, r.firmware_version, r.firmware_version_string, r.manufacturer_name, r.build_date, r.max_contacts, r.max_channels, r.default_flood_scope_name, r.ocv_preset, r.custom_ocv_array_string, COALESCE(lrs.last_connected_ms, 0), COALESCE(lrs.last_contact_sync_secs, 0), r.config_updated_at_ms, r.user_updated_at_ms FROM radios r LEFT JOIN local_radio_state lrs ON lrs.radio_id = r.radio_id;";
const SELECT_RADIO_KEY_ALIASES: &str = "SELECT public_key, radio_id, recorded_at_ms FROM radio_key_aliases ORDER BY radio_id ASC, public_key ASC;";
const SELECT_RADIO_WIFI_ENDPOINTS: &str = "SELECT radio_id, host, host_norm, port, display_name, sort_order, updated_at_ms FROM radio_wifi_endpoints ORDER BY radio_id ASC, sort_order ASC, host_norm ASC, port ASC;";
const SELECT_RADIO_CHANNEL_SLOTS: &str = "SELECT rcs.radio_id, rcs.slot_index, rcs.channel_id, rcs.updated_at_ms FROM radio_channel_slots rcs WHERE EXISTS (SELECT 1 FROM channels c WHERE c.id = rcs.channel_id AND c.radio_id = rcs.radio_id) ORDER BY rcs.radio_id ASC, rcs.slot_index ASC;";
const SELECT_MEDIA_BLOBS: &str = "SELECT mb.sha256, mb.media_kind, mb.byte_len, mb.created_at_ms, mb.data FROM media_blobs mb WHERE EXISTS (SELECT 1 FROM messages m WHERE m.media_sha256 = mb.sha256) ORDER BY mb.sha256 ASC;";
const SELECT_TEXT_RULES: &str = "SELECT id, phrase, look_in, match_kind, sort_order, updated_at_ms FROM text_rules ORDER BY sort_order ASC, id ASC;";
const SELECT_USER_PREFERENCES: &str =
    "SELECT key, value_json, updated_at_ms FROM user_preferences ORDER BY key ASC;";
const SELECT_CONTACTS: &str = "SELECT c.id, c.radio_id, c.public_key, c.name, c.type_raw_value, c.flags, c.out_path_length, c.out_path, c.last_advert_timestamp, c.latitude, c.longitude, c.rf_last_modified_secs, c.last_heard_timestamp, c.nickname, c.is_blocked, c.is_muted, c.is_pinned, c.last_message_date_ms, c.unread_count, c.unread_mention_count, c.ocv_preset, c.custom_ocv_array_string, c.is_my_node, c.my_node_firmware_version, c.text_rules_override, c.user_updated_at_ms, c.last_read_sort_date_ms, c.last_read_message_id, c.has_unread_reminder, ca.image_data, ca.updated_at_ms FROM contacts c LEFT JOIN contact_avatars ca ON ca.public_key = c.public_key;";
const SELECT_CHANNELS: &str = "SELECT id, radio_id, name, secret, kind, last_message_date_ms, unread_count, unread_mention_count, notification_level, is_pinned, flood_scope, text_rules_override, user_updated_at_ms, last_read_sort_date_ms, last_read_message_id, has_unread_reminder FROM channels;";
const SELECT_MESSAGES: &str = "SELECT id, radio_id, contact_id, channel_id, text, timestamp, created_at_ms, sort_date_ms, direction_raw_value, status, text_type_raw_value, ack_code, path_length, snr, rssi, path_nodes, sender_key_prefix, sender_node_name, reply_to_id, round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts, deduplication_key, link_preview_url, link_preview_title, contains_self_mention, mention_seen, failure_seen, timestamp_corrected, sender_timestamp, reaction_summary, route_type_raw_value, region_scope, region_scope_matches_json, payload_kind, media_sha256, has_wire_send_time, updated_at_ms, transport_raw_value FROM messages;";
const SELECT_MESSAGE_REPEATS: &str = "SELECT mr.id, mr.message_id, mr.received_at_ms, mr.path_nodes, mr.path_length, mr.snr, mr.rssi, mr.rx_log_entry_id FROM message_repeats mr WHERE EXISTS (SELECT 1 FROM messages m WHERE m.id = mr.message_id);";
const SELECT_REACTIONS: &str = "SELECT id, message_id, emoji, sender_name, message_hash, raw_text, received_at_ms, contact_id, radio_id, status_raw_value, failure_seen, updated_at_ms FROM reactions WHERE EXISTS (SELECT 1 FROM messages m WHERE m.id = reactions.message_id);";
const SELECT_ROOM_MEMBERSHIPS: &str = "SELECT m.id, m.radio_id, m.public_key, m.name, m.latitude, m.longitude, m.permission_level_raw_value, m.last_connected_ms, m.unread_count, m.notification_level, m.is_pinned, m.last_message_date_ms, m.text_rules_override, m.user_updated_at_ms, m.last_read_sort_date_ms, m.last_read_message_id, m.has_unread_reminder, COALESCE(rsc.last_sync_timestamp_secs, 0) FROM room_memberships m LEFT JOIN local_room_sync_cursors rsc ON rsc.room_membership_id = m.id;";
const SELECT_REMOTE_ADMIN_TARGETS: &str = "SELECT id, radio_id, public_key, name, role_raw_value, latitude, longitude, permission_level_raw_value, last_connected_ms, updated_at_ms FROM remote_admin_targets;";
const SELECT_ROOM_MESSAGES: &str = "SELECT rm.id, rm.room_membership_id, rm.author_kind, rm.author_key_prefix, rm.author_name, rm.text, rm.timestamp, rm.created_at_ms, rm.deduplication_key, rm.status, rm.ack_code, rm.round_trip_time, rm.retry_attempt, rm.max_retry_attempts, rm.failure_seen, rm.updated_at_ms FROM room_messages rm WHERE EXISTS (SELECT 1 FROM room_memberships m WHERE m.id = rm.room_membership_id);";
const SELECT_SAVED_TRACE_PATHS: &str = "SELECT id, radio_id, name, path_bytes, hash_width, is_auto_return, created_at_ms, updated_at_ms FROM saved_trace_paths;";
const SELECT_TRACE_PATH_RUNS: &str = "SELECT id, run_at_ms, success, round_trip_ms, hops_data, end_snr FROM trace_path_runs WHERE saved_path_id = ?1 ORDER BY run_at_ms ASC, id ASC;";
const SELECT_BLOCKED_SENDERS: &str =
    "SELECT id, radio_id, name, blocked_at_ms FROM blocked_channel_senders;";

const CANCEL_POLL_INTERVAL: usize = 500;
static EXPORT_TMP_SEQ: AtomicU64 = AtomicU64::new(0);

fn map_v3_device_row(
    row: &Row<'_>,
    reg_stmt: &mut Statement<'_>,
) -> Result<WireDeviceV3, BackupError> {
    let radio_id = blob_uuid(row, 0)?;
    let mut known_regions = Vec::new();
    let mut reg_rows = reg_stmt.query([&radio_id[..]])?;
    while let Some(r) = reg_rows.next()? {
        known_regions.push(r.get(0)?);
    }
    let default_flood_scope_name: Option<String> = row.get(9)?;
    Ok(WireDeviceV3 {
        radio_id,
        public_key: row.get(1)?,
        node_name: row.get(2)?,
        firmware_version: row.get(3)?,
        firmware_version_string: row.get(4)?,
        manufacturer_name: row.get(5)?,
        build_date: row.get(6)?,
        max_contacts: row.get(7)?,
        max_channels: row.get(8)?,
        default_flood_scope_name: FloodScope::normalize_default_scope_name(
            default_flood_scope_name.as_deref(),
        ),
        ocv_preset: row.get(10)?,
        custom_ocv_array_string: row.get(11)?,
        known_regions,
        last_connected_ms: row.get(12)?,
        last_contact_sync_secs: row.get(13)?,
        config_updated_at_ms: row.get(14)?,
        user_updated_at_ms: row.get(15)?,
    })
}

fn map_v3_key_alias_row(row: &Row<'_>) -> Result<WireRadioKeyAliasV3, BackupError> {
    let pk_vec: Vec<u8> = row.get(0)?;
    let public_key: [u8; 32] = pk_vec
        .try_into()
        .map_err(|_| StorageError::InvalidData("invalid radio_key_aliases public_key"))?;
    Ok(WireRadioKeyAliasV3 {
        public_key,
        radio_id: blob_uuid(row, 1)?,
        recorded_at_ms: row.get(2)?,
    })
}

fn map_v3_wifi_endpoint_row(row: &Row<'_>) -> Result<WireRadioWifiEndpointV3, BackupError> {
    Ok(WireRadioWifiEndpointV3 {
        radio_id: blob_uuid(row, 0)?,
        host: row.get(1)?,
        host_norm: row.get(2)?,
        port: row.get(3)?,
        display_name: row.get(4)?,
        sort_order: row.get(5)?,
        updated_at_ms: row.get(6)?,
    })
}

fn map_v3_channel_slot_row(row: &Row<'_>) -> Result<WireRadioChannelSlotV3, BackupError> {
    Ok(WireRadioChannelSlotV3 {
        radio_id: blob_uuid(row, 0)?,
        slot_index: row.get(1)?,
        channel_id: blob_uuid(row, 2)?,
        updated_at_ms: row.get(3)?,
    })
}

fn map_v3_media_blob_row(row: &Row<'_>) -> Result<WireMediaBlobV3, BackupError> {
    let sha_vec: Vec<u8> = row.get(0)?;
    let sha256: [u8; 32] = sha_vec
        .try_into()
        .map_err(|_| StorageError::InvalidData("invalid media_blobs sha256"))?;
    let byte_len_i64: i64 = row.get(2)?;
    let byte_len =
        u64::try_from(byte_len_i64).map_err(|_| StorageError::InvalidData("negative byte_len"))?;
    Ok(WireMediaBlobV3 {
        sha256,
        media_kind: row.get(1)?,
        byte_len,
        created_at_ms: row.get(3)?,
        data: row.get(4)?,
    })
}

fn map_v3_text_rule_row(row: &Row<'_>) -> Result<WireTextRuleV3, BackupError> {
    Ok(WireTextRuleV3 {
        id: blob_uuid(row, 0)?,
        phrase: row.get(1)?,
        look_in: row.get(2)?,
        match_kind: row.get(3)?,
        sort_order: row.get(4)?,
        updated_at_ms: row.get(5)?,
    })
}

fn map_v3_user_preference_row(row: &Row<'_>) -> Result<WireUserPreferenceV3, BackupError> {
    Ok(WireUserPreferenceV3 {
        key: row.get(0)?,
        value_json: row.get(1)?,
        updated_at_ms: row.get(2)?,
    })
}

fn map_v3_contact_row(row: &Row<'_>) -> Result<WireContactV3, BackupError> {
    let type_raw: u8 = row.get(4)?;
    let out_len: i64 = row.get(6)?;
    let last_heard: u32 = row.get(12)?;
    Ok(WireContactV3 {
        id: blob_uuid(row, 0)?,
        radio_id: blob_uuid(row, 1)?,
        public_key: row.get(2)?,
        name: row.get(3)?,
        node_type: ContactNodeType::from_byte(type_raw),
        flags: row.get(5)?,
        out_path_length: (out_len as i8) as u8,
        out_path: row.get(7)?,
        last_advert_timestamp: row.get(8)?,
        latitude: row.get(9)?,
        longitude: row.get(10)?,
        rf_last_modified_secs: row.get(11)?,
        last_heard_timestamp: Some(last_heard),
        nickname: row.get(13)?,
        is_blocked: row.get(14)?,
        is_muted: row.get(15)?,
        is_pinned: row.get(16)?,
        last_message_date_ms: row.get(17)?,
        unread_count: row.get(18)?,
        unread_mention_count: row.get(19)?,
        ocv_preset: row.get(20)?,
        custom_ocv_array_string: row.get(21)?,
        is_my_node: row.get(22)?,
        my_node_firmware_version: row.get(23)?,
        text_rules_override: row.get(24)?,
        user_updated_at_ms: row.get(25)?,
        last_read_sort_date_ms: row.get(26)?,
        last_read_message_id: opt_blob_uuid(row, 27)?,
        has_unread_reminder: row.get(28)?,
        avatar_image_data: row.get(29)?,
        avatar_updated_at_ms: row.get(30)?,
    })
}

fn map_v3_channel_row(row: &Row<'_>) -> Result<WireChannelV3, BackupError> {
    let kind_raw: String = row.get(4)?;
    let scope_raw: String = row.get(10)?;
    Ok(WireChannelV3 {
        id: blob_uuid(row, 0)?,
        radio_id: blob_uuid(row, 1)?,
        name: row.get(2)?,
        secret: row.get(3)?,
        kind: ChannelKind::from_sql_str(&kind_raw)?,
        last_message_date_ms: row.get(5)?,
        unread_count: row.get(6)?,
        unread_mention_count: row.get(7)?,
        notification_level: row.get(8)?,
        is_pinned: row.get(9)?,
        flood_scope: FloodScope::from_sql_str(&scope_raw)?,
        text_rules_override: row.get(11)?,
        user_updated_at_ms: row.get(12)?,
        last_read_sort_date_ms: row.get(13)?,
        last_read_message_id: opt_blob_uuid(row, 14)?,
        has_unread_reminder: row.get(15)?,
    })
}

fn map_v3_message_row(row: &Row<'_>) -> Result<WireMessageV3, BackupError> {
    let channel_id = opt_blob_uuid(row, 3)?;
    let direction: i64 = row.get(8)?;
    let status_raw: String = row.get(9)?;
    let status = MessageStatus::from_sql(direction, channel_id.is_some(), &status_raw)?;
    let path_len: i64 = row.get(12)?;
    let matches_json: String = row.get(35)?;
    let region_scope_matches: Vec<String> = serde_json::from_str(&matches_json)?;
    let payload_kind_raw: String = row.get(36)?;
    let payload_kind = MessagePayloadKind::from_sql_str(&payload_kind_raw)?;
    let route_type: Option<i64> = row.get(33)?;
    let transport_raw_value: Option<i64> = row.get(40)?;
    Ok(WireMessageV3 {
        id: blob_uuid(row, 0)?,
        radio_id: blob_uuid(row, 1)?,
        contact_id: opt_blob_uuid(row, 2)?,
        channel_id,
        text: row.get(4)?,
        timestamp: row.get(5)?,
        created_at_ms: row.get(6)?,
        sort_date_ms: row.get(7)?,
        direction,
        status,
        text_type: row.get(10)?,
        ack_code: row.get(11)?,
        path_length: (path_len as i8) as u8,
        snr: row.get(13)?,
        rssi: row.get(14)?,
        path_nodes: row.get(15)?,
        sender_key_prefix: row.get(16)?,
        sender_node_name: row.get(17)?,
        reply_to_id: opt_blob_uuid(row, 18)?,
        round_trip_time: row.get(19)?,
        heard_repeats: row.get(20)?,
        send_count: row.get(21)?,
        retry_attempt: row.get(22)?,
        max_retry_attempts: row.get(23)?,
        deduplication_key: row.get(24)?,
        link_preview_url: row.get(25)?,
        link_preview_title: row.get(26)?,
        contains_self_mention: row.get(27)?,
        mention_seen: row.get(28)?,
        failure_seen: row.get(29)?,
        timestamp_corrected: row.get(30)?,
        sender_timestamp: row.get(31)?,
        reaction_summary: row.get(32)?,
        route_type: route_type.map(|v| v as u8),
        region_scope: row.get(34)?,
        region_scope_matches,
        payload_kind,
        media_sha256: opt_blob_sha256(row, 37)?,
        has_wire_send_time: row.get(38)?,
        transport_raw_value: transport_raw_value.map(|v| v as u8),
        updated_at_ms: row.get(39)?,
    })
}

fn map_v3_message_repeat_row(row: &Row<'_>) -> Result<WireMessageRepeatV3, BackupError> {
    let path_len: i64 = row.get(4)?;
    Ok(WireMessageRepeatV3 {
        id: blob_uuid(row, 0)?,
        message_id: blob_uuid(row, 1)?,
        received_at_ms: row.get(2)?,
        path_nodes: row.get(3)?,
        path_length: (path_len as i8) as u8,
        snr: row.get(5)?,
        rssi: row.get(6)?,
        rx_log_entry_id: opt_blob_uuid(row, 7)?,
    })
}

fn map_v3_reaction_row(row: &Row<'_>) -> Result<WireReactionV3, BackupError> {
    Ok(WireReactionV3 {
        id: blob_uuid(row, 0)?,
        message_id: blob_uuid(row, 1)?,
        emoji: row.get(2)?,
        sender_name: row.get(3)?,
        message_hash: row.get(4)?,
        raw_text: row.get(5)?,
        received_at_ms: row.get(6)?,
        contact_id: opt_blob_uuid(row, 7)?,
        radio_id: blob_uuid(row, 8)?,
        status: ReactionStatus::from_sql_i64(row.get(9)?)?,
        failure_seen: row.get(10)?,
        updated_at_ms: row.get(11)?,
    })
}

fn map_v3_room_membership_row(row: &Row<'_>) -> Result<WireRoomMembershipV3, BackupError> {
    Ok(WireRoomMembershipV3 {
        id: blob_uuid(row, 0)?,
        radio_id: blob_uuid(row, 1)?,
        public_key: row.get(2)?,
        name: row.get(3)?,
        latitude: row.get(4)?,
        longitude: row.get(5)?,
        permission_level: row.get(6)?,
        last_connected_ms: row.get(7)?,
        unread_count: row.get(8)?,
        notification_level: row.get(9)?,
        is_pinned: row.get(10)?,
        last_message_date_ms: row.get(11)?,
        text_rules_override: row.get(12)?,
        user_updated_at_ms: row.get(13)?,
        last_read_sort_date_ms: row.get(14)?,
        last_read_message_id: opt_blob_uuid(row, 15)?,
        has_unread_reminder: row.get(16)?,
        last_sync_timestamp_secs: row.get(17)?,
    })
}

fn map_v3_remote_admin_target_row(row: &Row<'_>) -> Result<WireRemoteAdminTargetV3, BackupError> {
    Ok(WireRemoteAdminTargetV3 {
        id: blob_uuid(row, 0)?,
        radio_id: blob_uuid(row, 1)?,
        public_key: row.get(2)?,
        name: row.get(3)?,
        role: row.get(4)?,
        latitude: row.get(5)?,
        longitude: row.get(6)?,
        permission_level: row.get(7)?,
        last_connected_ms: row.get(8)?,
        updated_at_ms: row.get(9)?,
    })
}

fn map_v3_room_message_row(row: &Row<'_>) -> Result<WireRoomMessageV3, BackupError> {
    let author_kind: String = row.get(2)?;
    let author_prefix: Option<Vec<u8>> = row.get(3)?;
    let author = RoomPostAuthor::from_sql(&author_kind, author_prefix.as_deref())?;
    let status_raw: String = row.get(9)?;
    let status = RoomMessageStatus::from_sql(author.is_self(), &status_raw)?;
    Ok(WireRoomMessageV3 {
        id: blob_uuid(row, 0)?,
        room_membership_id: blob_uuid(row, 1)?,
        author,
        author_name: row.get(4)?,
        text: row.get(5)?,
        timestamp: row.get(6)?,
        created_at_ms: row.get(7)?,
        deduplication_key: row.get(8)?,
        status,
        ack_code: row.get(10)?,
        round_trip_time: row.get(11)?,
        retry_attempt: row.get(12)?,
        max_retry_attempts: row.get(13)?,
        failure_seen: row.get(14)?,
        updated_at_ms: row.get(15)?,
    })
}

fn map_v3_trace_path_row(
    row: &Row<'_>,
    run_stmt: &mut Statement<'_>,
) -> Result<WireSavedTracePathV3, BackupError> {
    let id = blob_uuid(row, 0)?;
    let mut runs_rows = run_stmt.query([&id[..]])?;
    let mut runs = Vec::new();
    while let Some(r) = runs_rows.next()? {
        let hops_blob: Vec<u8> = r.get(4)?;
        let hops_snr: Vec<f64> = serde_json::from_slice(&hops_blob)?;
        runs.push(WireTracePathRunV3 {
            id: blob_uuid(r, 0)?,
            run_at_ms: r.get(1)?,
            success: r.get(2)?,
            round_trip_ms: r.get(3)?,
            hops_snr,
            end_snr: r.get(5)?,
        });
    }
    let raw_width: i64 = row.get(4)?;
    let hash_width = TraceHashWidth::from_i64(raw_width)
        .ok_or(StorageError::InvalidData("invalid trace hash width"))?;
    Ok(WireSavedTracePathV3 {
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

fn map_v3_blocked_sender_row(row: &Row<'_>) -> Result<WireBlockedChannelSenderV3, BackupError> {
    Ok(WireBlockedChannelSenderV3 {
        id: blob_uuid(row, 0)?,
        radio_id: blob_uuid(row, 1)?,
        name: row.get(2)?,
        blocked_at_ms: row.get(3)?,
    })
}

fn map_v3_snapshot_row(row: &Row<'_>) -> Result<WireNodeStatusSnapshotV3, BackupError> {
    let dto = map_snapshot_row(row)?;
    Ok(WireNodeStatusSnapshotV3 {
        altitude: dto.altitude,
        battery_millivolts: dto.battery_millivolts,
        direct_duplicates: dto.direct_duplicates,
        flood_duplicates: dto.flood_duplicates,
        id: dto.id,
        last_rssi: dto.last_rssi,
        last_snr: dto.last_snr,
        latitude: dto.latitude,
        longitude: dto.longitude,
        neighbor_snapshots: dto.neighbor_snapshots,
        node_public_key: dto.node_public_key,
        noise_floor: dto.noise_floor,
        packets_received: dto.packets_received,
        packets_sent: dto.packets_sent,
        post_push_count: dto.post_push_count,
        posted_count: dto.posted_count,
        receive_errors: dto.receive_errors,
        received_direct: dto.received_direct,
        received_flood: dto.received_flood,
        rx_airtime_seconds: dto.rx_airtime_seconds,
        sample_kind: dto.sample_kind,
        self_radio_id: dto.self_radio_id,
        sent_direct: dto.sent_direct,
        sent_flood: dto.sent_flood,
        telemetry_entries: dto.telemetry_entries,
        timestamp_ms: dto.timestamp_ms,
        uptime_seconds: dto.uptime_seconds,
    })
}

fn map_v3_discovered_node_row(row: &Row<'_>) -> Result<WireDiscoveredNodeV3, BackupError> {
    let dto = map_discovered_node_row(row)?;
    Ok(WireDiscoveredNodeV3 {
        id: dto.id,
        inbound_hop_advert_timestamp: dto.inbound_hop_advert_timestamp,
        inbound_hop_count: dto.inbound_hop_count,
        last_advert_timestamp: dto.last_advert_timestamp,
        last_heard_ms: dto.last_heard_ms,
        latitude: dto.latitude,
        longitude: dto.longitude,
        name: dto.name,
        node_type: dto.node_type,
        out_path: dto.out_path,
        out_path_length: dto.out_path_length,
        public_key: dto.public_key,
        radio_id: dto.radio_id,
    })
}

fn query_version_and_manifest(tx: &Transaction<'_>) -> Result<(i64, WireManifestV3), BackupError> {
    let count_sql = |sql: &str| -> Result<u64, BackupError> {
        let n: i64 = tx.query_row(sql, [], |r| r.get(0))?;
        u64::try_from(n).map_err(|_| BackupError::CorruptedManifest)
    };
    let count = |table: &str| -> Result<u64, BackupError> {
        count_sql(&format!("SELECT COUNT(*) FROM {table};"))
    };
    Ok((
        3,
        WireManifestV3 {
            blocked_channel_sender_count: count("blocked_channel_senders")?,
            channel_count: count("channels")?,
            contact_count: count("contacts")?,
            device_count: count("radios")?,
            discovered_node_count: count("local_discovered_nodes")?,
            media_blob_count: count_sql(
                "SELECT COUNT(*) FROM media_blobs mb WHERE EXISTS (SELECT 1 FROM messages m WHERE m.media_sha256 = mb.sha256);",
            )?,
            message_count: count("messages")?,
            message_repeat_count: count_sql(
                "SELECT COUNT(*) FROM message_repeats mr WHERE EXISTS (SELECT 1 FROM messages m WHERE m.id = mr.message_id);",
            )?,
            node_status_snapshot_count: count("local_node_status_snapshots")?,
            radio_channel_slot_count: count_sql(
                "SELECT COUNT(*) FROM radio_channel_slots rcs WHERE EXISTS (SELECT 1 FROM channels c WHERE c.id = rcs.channel_id AND c.radio_id = rcs.radio_id);",
            )?,
            radio_key_alias_count: count("radio_key_aliases")?,
            radio_wifi_endpoint_count: count("radio_wifi_endpoints")?,
            reaction_count: count_sql(
                "SELECT COUNT(*) FROM reactions WHERE EXISTS (SELECT 1 FROM messages m WHERE m.id = reactions.message_id);",
            )?,
            remote_admin_target_count: count("remote_admin_targets")?,
            room_membership_count: count("room_memberships")?,
            room_message_count: count_sql(
                "SELECT COUNT(*) FROM room_messages rm WHERE EXISTS (SELECT 1 FROM room_memberships m WHERE m.id = rm.room_membership_id);",
            )?,
            saved_trace_path_count: count("saved_trace_paths")?,
            text_rule_count: count("text_rules")?,
            user_preference_count: count("user_preferences")?,
        },
    ))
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
    if !meta.export_date.is_finite() {
        return Err(StorageError::NonFiniteFloat {
            field: "export_date",
        }
        .into());
    }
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
    let (version, wire_manifest) = query_version_and_manifest(tx)?;
    let export_date_ms = secs_f64_to_ms_clamped(meta.export_date);
    let discovered_sql =
        format!("SELECT {DISCOVERED_NODE_SELECT_COLS} FROM local_discovered_nodes;");
    let snapshots_sql = format!("SELECT {SNAPSHOT_SELECT_COLS} FROM local_node_status_snapshots;");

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
            write_json_array(w, tx, cancel, bg_cancel, $sql, $mapper)?;
        };
    }

    emit_val!("appBuild", &meta.app_build);
    emit_val!("appVersion", &meta.app_version);
    emit_table!(
        "blockedChannelSenders",
        SELECT_BLOCKED_SENDERS,
        map_v3_blocked_sender_row
    );
    emit_table!("channels", SELECT_CHANNELS, map_v3_channel_row);
    emit_table!("contacts", SELECT_CONTACTS, map_v3_contact_row);
    write_key(w, "devices")?;
    let mut reg_stmt = tx.prepare(
        "SELECT name FROM radio_regions WHERE radio_id = ?1 ORDER BY sort_order ASC, name ASC;",
    )?;
    write_json_array(w, tx, cancel, bg_cancel, SELECT_DEVICES, |r| {
        map_v3_device_row(r, &mut reg_stmt)
    })?;
    emit_table!(
        "discoveredNodes",
        &discovered_sql,
        map_v3_discovered_node_row
    );
    emit_val!("exportDateMs", &export_date_ms);
    emit_val!("manifest", &wire_manifest);
    emit_table!("mediaBlobs", SELECT_MEDIA_BLOBS, map_v3_media_blob_row);
    emit_table!(
        "messageRepeats",
        SELECT_MESSAGE_REPEATS,
        map_v3_message_repeat_row
    );
    emit_table!("messages", SELECT_MESSAGES, map_v3_message_row);
    emit_table!("nodeStatusSnapshots", &snapshots_sql, map_v3_snapshot_row);
    emit_table!(
        "radioChannelSlots",
        SELECT_RADIO_CHANNEL_SLOTS,
        map_v3_channel_slot_row
    );
    emit_table!(
        "radioKeyAliases",
        SELECT_RADIO_KEY_ALIASES,
        map_v3_key_alias_row
    );
    emit_table!(
        "radioWifiEndpoints",
        SELECT_RADIO_WIFI_ENDPOINTS,
        map_v3_wifi_endpoint_row
    );
    emit_table!("reactions", SELECT_REACTIONS, map_v3_reaction_row);
    emit_table!(
        "remoteAdminTargets",
        SELECT_REMOTE_ADMIN_TARGETS,
        map_v3_remote_admin_target_row
    );
    emit_table!(
        "roomMemberships",
        SELECT_ROOM_MEMBERSHIPS,
        map_v3_room_membership_row
    );
    emit_table!(
        "roomMessages",
        SELECT_ROOM_MESSAGES,
        map_v3_room_message_row
    );
    write_key(w, "savedTracePaths")?;
    let mut run_stmt = tx.prepare(SELECT_TRACE_PATH_RUNS)?;
    write_json_array(w, tx, cancel, bg_cancel, SELECT_SAVED_TRACE_PATHS, |r| {
        map_v3_trace_path_row(r, &mut run_stmt)
    })?;
    emit_table!("textRules", SELECT_TEXT_RULES, map_v3_text_rule_row);
    if let Some(ud) = &meta.user_defaults {
        emit_val!("userDefaults", ud);
    }
    emit_table!(
        "userPreferences",
        SELECT_USER_PREFERENCES,
        map_v3_user_preference_row
    );
    emit_val!("version", &version);
    w.write_all(b"}")?;
    Ok(ExportResult {
        version,
        manifest: wire_manifest.into_backup_manifest(),
    })
}
