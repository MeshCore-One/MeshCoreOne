use crate::backup::dto::{
    self as dto2, ChannelKind, ContactNodeType, FloodScope, MessagePayloadKind, MessageStatus,
    NeighborSnapshotEntryDto, PairingState, RadioEndpoint, ReactionStatus, RoomMessageStatus,
    RoomPostAuthor, SnapshotSampleKind, TelemetrySnapshotEntryDto, TraceHashWidth,
};
use crate::codec::uuid_v4::UuidBytes;
use crate::codec::uuid_v5::{ms_to_secs_f64, secs_f64_to_ms};
use crate::error::StorageError;
use crate::store::contacts::{self as contacts2};
use crate::store::diagnostics::{self as diag2};
use crate::store::message_search::{self as search2, SearchConversationKind};
use crate::store::message_window::{self as win2};
use crate::store::{self as store2};
use crate::text_rules::TextRuleMatch;

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct DeviceDto {
    pub advert_location_policy: u8,
    pub applied_radio_preset_id: Option<String>,
    pub auto_add_config: u8,
    pub auto_add_max_hops: u8,
    pub bandwidth: u32,
    pub ble_pin: u32,
    pub build_date: String,
    pub client_repeat: bool,
    pub coding_rate: u8,
    pub custom_ocv_array_string: Option<String>,
    pub default_flood_scope_name: Option<String>,
    pub endpoints: Vec<RadioEndpoint>,
    pub firmware_version: u8,
    pub firmware_version_string: String,
    pub frequency: u32,
    pub known_regions: Vec<String>,
    pub last_connected: f64,
    pub last_contact_sync: u32,
    pub latitude: f64,
    pub longitude: f64,
    pub manual_add_contacts: bool,
    pub manufacturer_name: String,
    pub max_channels: u8,
    pub max_contacts: u16,
    pub max_tx_power: i8,
    pub multi_acks: u8,
    pub node_name: String,
    pub ocv_preset: Option<String>,
    pub pairing_state: PairingState,
    pub path_hash_mode: u8,
    pub pre_repeat_bandwidth: Option<u32>,
    pub pre_repeat_coding_rate: Option<u8>,
    pub pre_repeat_frequency: Option<u32>,
    pub pre_repeat_spreading_factor: Option<u8>,
    pub public_key: Vec<u8>,
    pub radio_id: UuidBytes,
    pub spreading_factor: u8,
    pub telemetry_mode_base: u8,
    pub telemetry_mode_env: u8,
    pub telemetry_mode_loc: u8,
    pub tx_power: i8,
}

impl From<dto2::DeviceDto> for DeviceDto {
    fn from(d: dto2::DeviceDto) -> Self {
        Self {
            advert_location_policy: d.advert_location_policy,
            applied_radio_preset_id: d.applied_radio_preset_id,
            auto_add_config: d.auto_add_config,
            auto_add_max_hops: d.auto_add_max_hops,
            bandwidth: d.bandwidth,
            ble_pin: d.ble_pin,
            build_date: d.build_date,
            client_repeat: d.client_repeat,
            coding_rate: d.coding_rate,
            custom_ocv_array_string: d.custom_ocv_array_string,
            default_flood_scope_name: d.default_flood_scope_name,
            endpoints: d.endpoints,
            firmware_version: d.firmware_version,
            firmware_version_string: d.firmware_version_string,
            frequency: d.frequency,
            known_regions: d.known_regions,
            last_connected: ms_to_secs_f64(d.last_connected_ms),
            last_contact_sync: d.last_contact_sync,
            latitude: d.latitude,
            longitude: d.longitude,
            manual_add_contacts: d.manual_add_contacts,
            manufacturer_name: d.manufacturer_name,
            max_channels: d.max_channels,
            max_contacts: d.max_contacts,
            max_tx_power: d.max_tx_power,
            multi_acks: d.multi_acks,
            node_name: d.node_name,
            ocv_preset: d.ocv_preset,
            pairing_state: d.pairing_state,
            path_hash_mode: d.path_hash_mode,
            pre_repeat_bandwidth: d.pre_repeat_bandwidth,
            pre_repeat_coding_rate: d.pre_repeat_coding_rate,
            pre_repeat_frequency: d.pre_repeat_frequency,
            pre_repeat_spreading_factor: d.pre_repeat_spreading_factor,
            public_key: d.public_key,
            radio_id: d.radio_id,
            spreading_factor: d.spreading_factor,
            telemetry_mode_base: d.telemetry_mode_base,
            telemetry_mode_env: d.telemetry_mode_env,
            telemetry_mode_loc: d.telemetry_mode_loc,
            tx_power: d.tx_power,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ContactDto {
    pub avatar_image_data: Option<Vec<u8>>,
    pub avatar_updated_at: Option<f64>,
    pub custom_ocv_array_string: Option<String>,
    pub flags: u8,
    pub has_avatar: bool,
    pub has_unread_reminder: bool,
    pub id: UuidBytes,
    pub is_blocked: bool,
    pub is_favorite: bool,
    pub is_muted: bool,
    pub is_my_node: bool,
    pub is_pinned: bool,
    pub is_virtual_local_cli: bool,
    pub last_advert_timestamp: u32,
    pub last_heard_timestamp: Option<u32>,
    pub last_message_date: Option<f64>,
    pub last_modified: u32,
    pub last_read_watermark: Option<i64>,
    pub latitude: f64,
    pub longitude: f64,
    pub my_node_firmware_version: Option<String>,
    pub name: String,
    pub nickname: Option<String>,
    pub node_type: ContactNodeType,
    pub ocv_preset: Option<String>,
    pub out_path: Vec<u8>,
    pub out_path_length: u8,
    pub public_key: Vec<u8>,
    pub radio_id: UuidBytes,
    pub unread_count: i64,
    pub unread_mention_count: i64,
}

impl ContactDto {
    pub fn from_store_with_watermark(
        c: dto2::ContactDto,
        last_read_watermark: Option<i64>,
    ) -> Self {
        Self {
            avatar_image_data: c.avatar_image_data,
            avatar_updated_at: c.avatar_updated_at_ms.map(ms_to_secs_f64),
            custom_ocv_array_string: c.custom_ocv_array_string,
            flags: c.flags,
            has_avatar: c.has_avatar,
            has_unread_reminder: c.has_unread_reminder,
            id: c.id,
            is_blocked: c.is_blocked,
            is_favorite: c.is_favorite,
            is_muted: c.is_muted,
            is_my_node: c.is_my_node,
            is_pinned: c.is_pinned,
            is_virtual_local_cli: c.is_virtual_local_cli,
            last_advert_timestamp: c.last_advert_timestamp,
            last_heard_timestamp: c.last_heard_timestamp,
            last_message_date: c.last_message_date_ms.map(ms_to_secs_f64),
            last_modified: c.rf_last_modified_secs,
            last_read_watermark,
            latitude: c.latitude,
            longitude: c.longitude,
            my_node_firmware_version: c.my_node_firmware_version,
            name: c.name,
            nickname: c.nickname,
            node_type: c.node_type,
            ocv_preset: c.ocv_preset,
            out_path: c.out_path,
            out_path_length: c.out_path_length,
            public_key: c.public_key,
            radio_id: c.radio_id,
            unread_count: c.unread_count,
            unread_mention_count: c.unread_mention_count,
        }
    }
}

#[allow(clippy::large_enum_variant)]
#[derive(Debug, Clone, PartialEq, uniffi::Enum)]
pub enum PrefixMatch {
    None,
    Unique(ContactDto),
    Ambiguous,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ContactAvatarRow {
    pub public_key: Vec<u8>,
    pub image_data: Vec<u8>,
    pub updated_at: f64,
}

impl From<contacts2::ContactAvatarRow> for ContactAvatarRow {
    fn from(r: contacts2::ContactAvatarRow) -> Self {
        Self {
            public_key: r.public_key,
            image_data: r.image_data,
            updated_at: ms_to_secs_f64(r.updated_at_ms),
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ChannelDto {
    pub flood_scope: FloodScope,
    pub has_unread_reminder: bool,
    pub id: UuidBytes,
    pub is_enabled: bool,
    pub is_pinned: bool,
    pub kind: ChannelKind,
    pub last_message_date: Option<f64>,
    pub last_read_watermark: Option<i64>,
    pub name: String,
    pub notification_level: u8,
    pub radio_id: UuidBytes,
    pub secret: Vec<u8>,
    pub slot_index: Option<u8>,
    pub unread_count: i64,
    pub unread_mention_count: i64,
}

impl ChannelDto {
    pub fn from_store_with_watermark(
        c: dto2::ChannelDto,
        last_read_watermark: Option<i64>,
    ) -> Self {
        let is_enabled = c.slot_index.is_some();
        Self {
            flood_scope: c.flood_scope,
            has_unread_reminder: c.has_unread_reminder,
            id: c.id,
            is_enabled,
            is_pinned: c.is_pinned,
            kind: c.kind,
            last_message_date: c.last_message_date_ms.map(ms_to_secs_f64),
            last_read_watermark,
            name: c.name,
            notification_level: c.notification_level,
            radio_id: c.radio_id,
            secret: c.secret,
            slot_index: c.slot_index,
            unread_count: c.unread_count,
            unread_mention_count: c.unread_mention_count,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct MessageDto {
    pub ack_code: Option<u32>,
    pub admitted_seq: i64,
    pub channel_id: Option<UuidBytes>,
    pub contact_id: Option<UuidBytes>,
    pub contains_self_mention: bool,
    pub created_at: f64,
    pub deduplication_key: Option<String>,
    pub direction: i64,
    pub failure_seen: bool,
    pub has_inline_media: bool,
    pub has_wire_send_time: bool,
    pub heard_repeats: i64,
    pub id: UuidBytes,
    pub link_preview_fetched: bool,
    pub link_preview_icon_data: Option<Vec<u8>>,
    pub link_preview_image_data: Option<Vec<u8>>,
    pub link_preview_title: Option<String>,
    pub link_preview_url: Option<String>,
    pub max_retry_attempts: i64,
    pub media_blob: Option<Vec<u8>>,
    pub mention_seen: bool,
    pub path_length: u8,
    pub path_nodes: Option<Vec<u8>>,
    pub payload_kind: MessagePayloadKind,
    pub radio_id: UuidBytes,
    pub reaction_summary: Option<String>,
    pub region_scope: Option<String>,
    pub region_scope_matches: Vec<String>,
    pub reply_to_id: Option<UuidBytes>,
    pub retry_attempt: i64,
    pub round_trip_time: Option<u32>,
    pub route_type: Option<u8>,
    pub rssi: Option<i64>,
    pub send_count: i64,
    pub sender_key_prefix: Option<Vec<u8>>,
    pub sender_node_name: Option<String>,
    pub sender_timestamp: Option<u32>,
    pub snr: Option<f64>,
    pub sort_date: f64,
    pub status: MessageStatus,
    pub text: String,
    pub text_type: u8,
    pub timestamp: u32,
    pub timestamp_corrected: bool,
    pub transport_raw_value: Option<u8>,
}

impl From<dto2::MessageDto> for MessageDto {
    fn from(m: dto2::MessageDto) -> Self {
        Self {
            ack_code: m.ack_code,
            admitted_seq: m.admitted_seq,
            channel_id: m.channel_id,
            contact_id: m.contact_id,
            contains_self_mention: m.contains_self_mention,
            created_at: ms_to_secs_f64(m.created_at_ms),
            deduplication_key: m.deduplication_key,
            direction: m.direction,
            failure_seen: m.failure_seen,
            has_inline_media: m.has_inline_media,
            has_wire_send_time: m.has_wire_send_time,
            heard_repeats: m.heard_repeats,
            id: m.id,
            link_preview_fetched: m.link_preview_fetched,
            link_preview_icon_data: m.link_preview_icon_data,
            link_preview_image_data: m.link_preview_image_data,
            link_preview_title: m.link_preview_title,
            link_preview_url: m.link_preview_url,
            max_retry_attempts: m.max_retry_attempts,
            media_blob: m.media_blob,
            mention_seen: m.mention_seen,
            path_length: m.path_length,
            path_nodes: m.path_nodes,
            payload_kind: m.payload_kind,
            radio_id: m.radio_id,
            reaction_summary: m.reaction_summary,
            region_scope: m.region_scope,
            region_scope_matches: m.region_scope_matches,
            reply_to_id: m.reply_to_id,
            retry_attempt: m.retry_attempt,
            round_trip_time: m.round_trip_time,
            route_type: m.route_type,
            rssi: m.rssi,
            send_count: m.send_count,
            sender_key_prefix: m.sender_key_prefix,
            sender_node_name: m.sender_node_name,
            sender_timestamp: m.sender_timestamp,
            snr: m.snr,
            sort_date: ms_to_secs_f64(m.sort_date_ms),
            status: m.status,
            text: m.text,
            text_type: m.text_type,
            timestamp: m.timestamp,
            timestamp_corrected: m.timestamp_corrected,
            transport_raw_value: m.transport_raw_value,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct RoomMessageDto {
    pub ack_code: Option<u32>,
    pub admitted_seq: i64,
    pub author: RoomPostAuthor,
    pub author_name: Option<String>,
    pub created_at: f64,
    pub deduplication_key: String,
    pub failure_seen: bool,
    pub has_inline_media: bool,
    pub id: UuidBytes,
    pub max_retry_attempts: i64,
    pub retry_attempt: i64,
    pub room_membership_id: UuidBytes,
    pub round_trip_time: Option<u32>,
    pub status: RoomMessageStatus,
    pub text: String,
    pub timestamp: u32,
}

impl From<dto2::RoomMessageDto> for RoomMessageDto {
    fn from(m: dto2::RoomMessageDto) -> Self {
        Self {
            ack_code: m.ack_code,
            admitted_seq: m.admitted_seq,
            author: m.author,
            author_name: m.author_name,
            created_at: ms_to_secs_f64(m.created_at_ms),
            deduplication_key: m.deduplication_key,
            failure_seen: m.failure_seen,
            has_inline_media: m.has_inline_media,
            id: m.id,
            max_retry_attempts: m.max_retry_attempts,
            retry_attempt: m.retry_attempt,
            room_membership_id: m.room_membership_id,
            round_trip_time: m.round_trip_time,
            status: m.status,
            text: m.text,
            timestamp: m.timestamp,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct MessageRepeatDto {
    pub id: UuidBytes,
    pub message_id: UuidBytes,
    pub path_length: u8,
    pub path_nodes: Vec<u8>,
    pub received_at: f64,
    pub rssi: Option<i64>,
    pub rx_log_entry_id: Option<UuidBytes>,
    pub snr: Option<f64>,
}

impl From<dto2::MessageRepeatDto> for MessageRepeatDto {
    fn from(r: dto2::MessageRepeatDto) -> Self {
        Self {
            id: r.id,
            message_id: r.message_id,
            path_length: r.path_length,
            path_nodes: r.path_nodes,
            received_at: ms_to_secs_f64(r.received_at_ms),
            rssi: r.rssi,
            rx_log_entry_id: r.rx_log_entry_id,
            snr: r.snr,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ReactionDto {
    pub contact_id: Option<UuidBytes>,
    pub emoji: String,
    pub failure_seen: bool,
    pub id: UuidBytes,
    pub message_hash: String,
    pub message_id: UuidBytes,
    pub radio_id: UuidBytes,
    pub raw_text: String,
    pub received_at: f64,
    pub sender_name: String,
    pub status: ReactionStatus,
}

impl From<dto2::ReactionDto> for ReactionDto {
    fn from(r: dto2::ReactionDto) -> Self {
        Self {
            contact_id: r.contact_id,
            emoji: r.emoji,
            failure_seen: r.failure_seen,
            id: r.id,
            message_hash: r.message_hash,
            message_id: r.message_id,
            radio_id: r.radio_id,
            raw_text: r.raw_text,
            received_at: ms_to_secs_f64(r.received_at_ms),
            sender_name: r.sender_name,
            status: r.status,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct TracePathRunDto {
    pub date: f64,
    pub end_snr: Option<f64>,
    pub hops_snr: Vec<f64>,
    pub id: UuidBytes,
    pub round_trip_ms: i64,
    pub success: bool,
}

impl From<dto2::TracePathRunDto> for TracePathRunDto {
    fn from(r: dto2::TracePathRunDto) -> Self {
        Self {
            date: ms_to_secs_f64(r.run_at_ms),
            end_snr: r.end_snr,
            hops_snr: r.hops_snr,
            id: r.id,
            round_trip_ms: r.round_trip_ms,
            success: r.success,
        }
    }
}

impl TryFrom<TracePathRunDto> for dto2::TracePathRunDto {
    type Error = StorageError;

    fn try_from(r: TracePathRunDto) -> Result<Self, Self::Error> {
        Ok(Self {
            end_snr: r.end_snr,
            hops_snr: r.hops_snr,
            id: r.id,
            round_trip_ms: r.round_trip_ms,
            run_at_ms: secs_f64_to_ms(r.date, "date")?,
            success: r.success,
        })
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct SavedTracePathDto {
    pub created_date: f64,
    pub hash_width: TraceHashWidth,
    pub id: UuidBytes,
    pub is_auto_return: bool,
    pub name: String,
    pub path_bytes: Vec<u8>,
    pub radio_id: UuidBytes,
    pub runs: Vec<TracePathRunDto>,
}

impl From<dto2::SavedTracePathDto> for SavedTracePathDto {
    fn from(p: dto2::SavedTracePathDto) -> Self {
        Self {
            created_date: ms_to_secs_f64(p.created_at_ms),
            hash_width: p.hash_width,
            id: p.id,
            is_auto_return: p.is_auto_return,
            name: p.name,
            path_bytes: p.path_bytes,
            radio_id: p.radio_id,
            runs: p.runs.into_iter().map(Into::into).collect(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct BlockedChannelSenderDto {
    pub date_blocked: f64,
    pub id: UuidBytes,
    pub name: String,
    pub radio_id: UuidBytes,
}

impl From<dto2::BlockedChannelSenderDto> for BlockedChannelSenderDto {
    fn from(b: dto2::BlockedChannelSenderDto) -> Self {
        Self {
            date_blocked: ms_to_secs_f64(b.blocked_at_ms),
            id: b.id,
            name: b.name,
            radio_id: b.radio_id,
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, uniffi::Record)]
pub struct NodeStatusSnapshotDto {
    pub altitude: Option<f64>,
    pub battery_millivolts: Option<u16>,
    pub direct_duplicates: Option<u32>,
    pub flood_duplicates: Option<u32>,
    pub id: UuidBytes,
    pub last_rssi: Option<i16>,
    pub last_snr: Option<f64>,
    pub latitude: Option<f64>,
    pub longitude: Option<f64>,
    pub neighbor_snapshots: Option<Vec<NeighborSnapshotEntryDto>>,
    pub node_public_key: Vec<u8>,
    pub noise_floor: Option<i16>,
    pub packets_received: Option<u32>,
    pub packets_sent: Option<u32>,
    pub post_push_count: Option<u16>,
    pub posted_count: Option<u16>,
    pub receive_errors: Option<u32>,
    pub received_direct: Option<u32>,
    pub received_flood: Option<u32>,
    pub rx_airtime_seconds: Option<u32>,
    pub sample_kind: SnapshotSampleKind,
    pub self_radio_id: Option<UuidBytes>,
    pub sent_direct: Option<u32>,
    pub sent_flood: Option<u32>,
    pub telemetry_entries: Option<Vec<TelemetrySnapshotEntryDto>>,
    pub timestamp: f64,
    pub uptime_seconds: Option<u32>,
}

impl From<dto2::NodeStatusSnapshotDto> for NodeStatusSnapshotDto {
    fn from(s: dto2::NodeStatusSnapshotDto) -> Self {
        Self {
            altitude: s.altitude,
            battery_millivolts: s.battery_millivolts,
            direct_duplicates: s.direct_duplicates,
            flood_duplicates: s.flood_duplicates,
            id: s.id,
            last_rssi: s.last_rssi,
            last_snr: s.last_snr,
            latitude: s.latitude,
            longitude: s.longitude,
            neighbor_snapshots: s.neighbor_snapshots,
            node_public_key: s.node_public_key,
            noise_floor: s.noise_floor,
            packets_received: s.packets_received,
            packets_sent: s.packets_sent,
            post_push_count: s.post_push_count,
            posted_count: s.posted_count,
            receive_errors: s.receive_errors,
            received_direct: s.received_direct,
            received_flood: s.received_flood,
            rx_airtime_seconds: s.rx_airtime_seconds,
            sample_kind: s.sample_kind,
            self_radio_id: s.self_radio_id,
            sent_direct: s.sent_direct,
            sent_flood: s.sent_flood,
            telemetry_entries: s.telemetry_entries,
            timestamp: ms_to_secs_f64(s.timestamp_ms),
            uptime_seconds: s.uptime_seconds,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct NodeStatusSnapshotHistory {
    pub snapshots: Vec<NodeStatusSnapshotDto>,
    pub has_any_history: bool,
}

impl From<diag2::NodeStatusSnapshotHistory> for NodeStatusSnapshotHistory {
    fn from(h: diag2::NodeStatusSnapshotHistory) -> Self {
        Self {
            snapshots: h.snapshots.into_iter().map(Into::into).collect(),
            has_any_history: h.has_any_history,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct DiscoveredNodeDto {
    pub id: UuidBytes,
    pub inbound_hop_advert_timestamp: Option<u32>,
    pub inbound_hop_count: Option<i64>,
    pub last_advert_timestamp: u32,
    pub last_heard: f64,
    pub latitude: f64,
    pub longitude: f64,
    pub name: String,
    pub out_path: Vec<u8>,
    pub out_path_length: u8,
    pub public_key: Vec<u8>,
    pub radio_id: UuidBytes,
    pub node_type: ContactNodeType,
}

impl From<dto2::DiscoveredNodeDto> for DiscoveredNodeDto {
    fn from(n: dto2::DiscoveredNodeDto) -> Self {
        Self {
            id: n.id,
            inbound_hop_advert_timestamp: n.inbound_hop_advert_timestamp,
            inbound_hop_count: n.inbound_hop_count,
            last_advert_timestamp: n.last_advert_timestamp,
            last_heard: ms_to_secs_f64(n.last_heard_ms),
            latitude: n.latitude,
            longitude: n.longitude,
            name: n.name,
            out_path: n.out_path,
            out_path_length: n.out_path_length,
            public_key: n.public_key,
            radio_id: n.radio_id,
            node_type: n.node_type,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct RoomMembershipDto {
    pub has_unread_reminder: bool,
    pub id: UuidBytes,
    pub is_pinned: bool,
    pub last_connected_date: Option<f64>,
    pub last_message_date: Option<f64>,
    pub last_read_watermark: Option<i64>,
    pub last_sync_timestamp: u32,
    pub latitude: f64,
    pub longitude: f64,
    pub name: String,
    pub notification_level: u8,
    pub permission_level: u8,
    pub public_key: Vec<u8>,
    pub radio_id: UuidBytes,
    pub unread_count: i64,
}

impl RoomMembershipDto {
    pub fn from_store_with_watermark(
        m: dto2::RoomMembershipDto,
        last_read_watermark: Option<i64>,
    ) -> Self {
        Self {
            has_unread_reminder: m.has_unread_reminder,
            id: m.id,
            is_pinned: m.is_pinned,
            last_connected_date: m.last_connected_ms.map(ms_to_secs_f64),
            last_message_date: m.last_message_date_ms.map(ms_to_secs_f64),
            last_read_watermark,
            last_sync_timestamp: m.last_sync_timestamp,
            latitude: m.latitude,
            longitude: m.longitude,
            name: m.name,
            notification_level: m.notification_level,
            permission_level: m.permission_level,
            public_key: m.public_key,
            radio_id: m.radio_id,
            unread_count: m.unread_count,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct RemoteAdminTargetDto {
    pub id: UuidBytes,
    pub last_connected_date: Option<f64>,
    pub latitude: f64,
    pub longitude: f64,
    pub name: String,
    pub permission_level: u8,
    pub public_key: Vec<u8>,
    pub radio_id: UuidBytes,
    pub role: u8,
}

impl From<dto2::RemoteAdminTargetDto> for RemoteAdminTargetDto {
    fn from(t: dto2::RemoteAdminTargetDto) -> Self {
        Self {
            id: t.id,
            last_connected_date: t.last_connected_ms.map(ms_to_secs_f64),
            latitude: t.latitude,
            longitude: t.longitude,
            name: t.name,
            permission_level: t.permission_level,
            public_key: t.public_key,
            radio_id: t.radio_id,
            role: t.role,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct RxLogEntryDto {
    pub id: UuidBytes,
    pub radio_id: UuidBytes,
    pub received_at: f64,
    pub snr: Option<f64>,
    pub rssi: Option<i64>,
    pub route_type: i64,
    pub payload_type: i64,
    pub payload_version: i64,
    pub transport_code: Option<Vec<u8>>,
    pub path_length: i64,
    pub path_nodes: Vec<u8>,
    pub packet_payload: Vec<u8>,
    pub raw_payload: Vec<u8>,
    pub packet_hash: String,
    pub channel_id: Option<UuidBytes>,
    pub channel_name: Option<String>,
    pub decrypt_status: i64,
    pub from_contact_name: Option<String>,
    pub to_contact_name: Option<String>,
    pub sender_timestamp: Option<i64>,
    pub region_scope: Option<String>,
    pub region_scope_matches: Vec<String>,
    pub payload_type_bits: i64,
    pub decoded_text: Option<String>,
    pub datagram_data_type: Option<u16>,
    pub datagram_data: Option<Vec<u8>>,
    pub summary: meshcore::RxLogPacketSummary,
}

impl From<store2::RxLogEntryDto> for RxLogEntryDto {
    fn from(e: store2::RxLogEntryDto) -> Self {
        Self {
            id: e.id,
            radio_id: e.radio_id,
            received_at: ms_to_secs_f64(e.received_at_ms),
            snr: e.snr,
            rssi: e.rssi,
            route_type: e.route_type,
            payload_type: e.payload_type,
            payload_version: e.payload_version,
            transport_code: e.transport_code,
            path_length: e.path_length,
            path_nodes: e.path_nodes,
            packet_payload: e.packet_payload,
            raw_payload: e.raw_payload,
            packet_hash: e.packet_hash,
            channel_id: e.channel_id,
            channel_name: e.channel_name,
            decrypt_status: e.decrypt_status,
            from_contact_name: e.from_contact_name,
            to_contact_name: e.to_contact_name,
            sender_timestamp: e.sender_timestamp,
            region_scope: e.region_scope,
            region_scope_matches: e.region_scope_matches,
            payload_type_bits: e.payload_type_bits,
            decoded_text: e.decoded_text,
            datagram_data_type: e.datagram_data_type,
            datagram_data: e.datagram_data,
            summary: e.summary,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct DebugLogEntryDto {
    pub id: UuidBytes,
    pub timestamp: f64,
    pub level: i64,
    pub subsystem: String,
    pub category: String,
    pub message: String,
}

impl From<store2::DebugLogEntryDto> for DebugLogEntryDto {
    fn from(e: store2::DebugLogEntryDto) -> Self {
        Self {
            id: e.id,
            timestamp: ms_to_secs_f64(e.timestamp_ms),
            level: e.level,
            subsystem: e.subsystem,
            category: e.category,
            message: e.message,
        }
    }
}

impl TryFrom<DebugLogEntryDto> for store2::DebugLogEntryDto {
    type Error = StorageError;

    fn try_from(e: DebugLogEntryDto) -> Result<Self, Self::Error> {
        Ok(Self {
            id: e.id,
            timestamp_ms: secs_f64_to_ms(e.timestamp, "timestamp")?,
            level: e.level,
            subsystem: e.subsystem,
            category: e.category,
            message: e.message,
        })
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct LinkPreviewDataDto {
    pub url: String,
    pub title: Option<String>,
    pub image_data: Option<Vec<u8>>,
    pub icon_data: Option<Vec<u8>>,
    pub image_width: Option<i64>,
    pub image_height: Option<i64>,
    pub fetched_at: f64,
}

impl From<store2::LinkPreviewDataDto> for LinkPreviewDataDto {
    fn from(p: store2::LinkPreviewDataDto) -> Self {
        Self {
            url: p.url,
            title: p.title,
            image_data: p.image_data,
            icon_data: p.icon_data,
            image_width: p.image_width,
            image_height: p.image_height,
            fetched_at: ms_to_secs_f64(p.fetched_at_ms),
        }
    }
}

impl TryFrom<LinkPreviewDataDto> for store2::LinkPreviewDataDto {
    type Error = StorageError;

    fn try_from(p: LinkPreviewDataDto) -> Result<Self, Self::Error> {
        Ok(Self {
            url: p.url,
            title: p.title,
            image_data: p.image_data,
            icon_data: p.icon_data,
            image_width: p.image_width,
            image_height: p.image_height,
            fetched_at_ms: secs_f64_to_ms(p.fetched_at, "fetched_at")?,
        })
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct RecentlyBlockedMessageDto {
    pub id: UuidBytes,
    pub radio_id: UuidBytes,
    pub conversation_id: Option<UuidBytes>,
    pub sender_prefix: Option<Vec<u8>>,
    pub sender_timestamp: u32,
    pub text_type_raw_value: Option<u8>,
    pub wire_text: Vec<u8>,
    pub arrived_at: f64,
    pub body: String,
    pub sender: Option<String>,
    pub conversation_name: Option<String>,
    pub radio_name: Option<String>,
    pub rule_match: Option<TextRuleMatch>,
    pub contact_id: Option<UuidBytes>,
}

impl From<store2::RecentlyBlockedMessageDto> for RecentlyBlockedMessageDto {
    fn from(m: store2::RecentlyBlockedMessageDto) -> Self {
        Self {
            id: m.id,
            radio_id: m.radio_id,
            conversation_id: m.conversation_id,
            sender_prefix: m.sender_prefix,
            sender_timestamp: m.sender_timestamp,
            text_type_raw_value: m.text_type_raw_value,
            wire_text: m.wire_text,
            arrived_at: ms_to_secs_f64(m.arrived_at_ms),
            body: m.body,
            sender: m.sender,
            conversation_name: m.conversation_name,
            radio_name: m.radio_name,
            rule_match: m.rule_match,
            contact_id: m.contact_id,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct MessagePageCursor {
    pub sort_date: f64,
    pub timestamp: u32,
    pub created_at: f64,
    pub id: UuidBytes,
}

impl From<win2::MessagePageCursor> for MessagePageCursor {
    fn from(c: win2::MessagePageCursor) -> Self {
        Self {
            sort_date: ms_to_secs_f64(c.sort_date_ms),
            timestamp: c.timestamp,
            created_at: ms_to_secs_f64(c.created_at_ms),
            id: c.id,
        }
    }
}

impl TryFrom<MessagePageCursor> for win2::MessagePageCursor {
    type Error = StorageError;

    fn try_from(c: MessagePageCursor) -> Result<Self, Self::Error> {
        Ok(Self {
            sort_date_ms: secs_f64_to_ms(c.sort_date, "cursor.sort_date")?,
            timestamp: c.timestamp,
            created_at_ms: secs_f64_to_ms(c.created_at, "cursor.created_at")?,
            id: c.id,
        })
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct MessageCursorPage {
    pub messages: Vec<MessageDto>,
    pub has_more: bool,
    pub boundary_cursor: Option<MessagePageCursor>,
}

impl From<win2::MessageCursorPage> for MessageCursorPage {
    fn from(p: win2::MessageCursorPage) -> Self {
        Self {
            messages: p.messages.into_iter().map(Into::into).collect(),
            has_more: p.has_more,
            boundary_cursor: p.boundary_cursor.map(Into::into),
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct CenteredMessageWindow {
    pub messages: Vec<MessageDto>,
    pub has_more_older: bool,
    pub has_more_newer: bool,
    pub oldest_cursor: Option<MessagePageCursor>,
    pub newest_cursor: Option<MessagePageCursor>,
}

impl From<win2::CenteredMessageWindow> for CenteredMessageWindow {
    fn from(w: win2::CenteredMessageWindow) -> Self {
        Self {
            messages: w.messages.into_iter().map(Into::into).collect(),
            has_more_older: w.has_more_older,
            has_more_newer: w.has_more_newer,
            oldest_cursor: w.oldest_cursor.map(Into::into),
            newest_cursor: w.newest_cursor.map(Into::into),
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct MessageWindow {
    pub messages: Vec<MessageDto>,
    pub has_more: bool,
}

impl From<win2::MessageWindow> for MessageWindow {
    fn from(w: win2::MessageWindow) -> Self {
        Self {
            messages: w.messages.into_iter().map(Into::into).collect(),
            has_more: w.has_more,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ConversationSearchHit {
    pub id: UuidBytes,
    pub sort_date: f64,
    pub timestamp: u32,
    pub text: String,
    pub sender_name: Option<String>,
    pub author_key_prefix: Option<Vec<u8>>,
    pub is_outgoing: bool,
}

impl From<search2::ConversationSearchHit> for ConversationSearchHit {
    fn from(h: search2::ConversationSearchHit) -> Self {
        Self {
            id: h.id,
            sort_date: ms_to_secs_f64(h.sort_date_ms),
            timestamp: h.timestamp,
            text: h.text,
            sender_name: h.sender_name,
            author_key_prefix: h.author_key_prefix,
            is_outgoing: h.is_outgoing,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct GlobalMessageSearchHit {
    pub id: UuidBytes,
    pub conversation_id: UuidBytes,
    pub conversation_kind: SearchConversationKind,
    pub conversation_title: String,
    pub sender_name: Option<String>,
    pub author_key_prefix: Option<Vec<u8>>,
    pub is_outgoing: bool,
    pub text: String,
    pub sort_date: f64,
    pub timestamp: u32,
}

impl From<search2::GlobalMessageSearchHit> for GlobalMessageSearchHit {
    fn from(h: search2::GlobalMessageSearchHit) -> Self {
        Self {
            id: h.id,
            conversation_id: h.conversation_id,
            conversation_kind: h.conversation_kind,
            conversation_title: h.conversation_title,
            sender_name: h.sender_name,
            author_key_prefix: h.author_key_prefix,
            is_outgoing: h.is_outgoing,
            text: h.text,
            sort_date: ms_to_secs_f64(h.sort_date_ms),
            timestamp: h.timestamp,
        }
    }
}
