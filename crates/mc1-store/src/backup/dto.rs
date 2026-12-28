use crate::backup::serde_codecs::{
    base64_bytes, finite_ts, opt_base64_bytes, opt_finite_ts, opt_uuid_str,
    serialize_finite_number, uuid_str,
};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::error::StorageError;
use crate::text_rules::TextRulesOverride;
use serde::{
    Deserialize, Deserializer, Serialize, Serializer, de::Error as _, ser::SerializeStruct,
};

const DEFAULT_DEVICE_FREQUENCY_KHZ: u32 = 915_000;
const DEFAULT_DEVICE_BANDWIDTH_KHZ: u32 = 250_000;
const DEFAULT_DEVICE_SPREADING_FACTOR: u8 = 10;
const DEFAULT_DEVICE_CODING_RATE: u8 = 5;
const DEFAULT_DEVICE_TX_POWER: i8 = 20;
const DEFAULT_DEVICE_MAX_TX_POWER: i8 = 20;
const DEFAULT_DEVICE_LATITUDE: f64 = 0.0;
const DEFAULT_DEVICE_LONGITUDE: f64 = 0.0;
const DEFAULT_DEVICE_BLE_PIN: u32 = 0;
const DEFAULT_DEVICE_MULTI_ACKS: u8 = 2;
const DEFAULT_DEVICE_TELEMETRY_MODE_BASE: u8 = 2;

pub const NOTIFICATION_LEVEL_MUTED: u8 = 0;
pub const NOTIFICATION_LEVEL_MENTIONS_ONLY: u8 = 1;
pub const NOTIFICATION_LEVEL_ALL: u8 = 2;

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum BackupModelKind {
    Messages,
    Contacts,
    Channels,
    Devices,
    RoomMessages,
    Reactions,
    MessageRepeats,
    SavedTracePaths,
    RemoteNodeSessions,
    BlockedChannelSenders,
    NodeStatusSnapshots,
    DiscoveredNodes,
}

impl BackupModelKind {
    pub const ALL: [Self; 12] = [
        Self::Messages,
        Self::Contacts,
        Self::Channels,
        Self::Devices,
        Self::RoomMessages,
        Self::Reactions,
        Self::MessageRepeats,
        Self::SavedTracePaths,
        Self::RemoteNodeSessions,
        Self::BlockedChannelSenders,
        Self::NodeStatusSnapshots,
        Self::DiscoveredNodes,
    ];

    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Messages => "messages",
            Self::Contacts => "contacts",
            Self::Channels => "channels",
            Self::Devices => "devices",
            Self::RoomMessages => "roomMessages",
            Self::Reactions => "reactions",
            Self::MessageRepeats => "messageRepeats",
            Self::SavedTracePaths => "savedTracePaths",
            Self::RemoteNodeSessions => "remoteNodeSessions",
            Self::BlockedChannelSenders => "blockedChannelSenders",
            Self::NodeStatusSnapshots => "nodeStatusSnapshots",
            Self::DiscoveredNodes => "discoveredNodes",
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct BackupManifest {
    pub blocked_channel_sender_count: u64,
    pub channel_count: u64,
    pub contact_count: u64,
    pub device_count: u64,
    #[serde(default)]
    pub discovered_node_count: u64,
    pub message_count: u64,
    pub message_repeat_count: u64,
    pub node_status_snapshot_count: u64,
    pub reaction_count: u64,
    pub remote_node_session_count: u64,
    pub room_message_count: u64,
    pub saved_trace_path_count: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum ConnectionMethodDto {
    #[serde(rename = "bluetooth", rename_all = "camelCase")]
    Bluetooth {
        #[serde(default, skip_serializing_if = "Option::is_none")]
        display_name: Option<String>,
        #[serde(rename = "peripheralUUID", with = "uuid_str")]
        peripheral_uuid: UuidBytes,
    },
    #[serde(rename = "wifi", rename_all = "camelCase")]
    Wifi {
        #[serde(default, skip_serializing_if = "Option::is_none")]
        display_name: Option<String>,
        host: String,
        port: u16,
    },
}

impl ConnectionMethodDto {
    pub const fn is_bluetooth(&self) -> bool {
        matches!(self, Self::Bluetooth { .. })
    }
}

fn deserialize_null_default<'de, D, T>(d: D) -> Result<T, D::Error>
where
    D: Deserializer<'de>,
    T: Default + Deserialize<'de>,
{
    Ok(Option::<T>::deserialize(d)?.unwrap_or_default())
}

fn missing_sort_date() -> f64 {
    f64::NAN
}

mod sort_date_serde {
    use super::*;

    pub fn serialize<S: Serializer>(val: &f64, s: S) -> Result<S::Ok, S::Error> {
        serialize_finite_number(*val, s)
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<f64, D::Error> {
        Ok(opt_finite_ts::deserialize(d)?.unwrap_or(f64::NAN))
    }
}

struct UuidStr<'a>(&'a UuidBytes);
impl Serialize for UuidStr<'_> {
    fn serialize<S: Serializer>(&self, s: S) -> Result<S::Ok, S::Error> {
        uuid_str::serialize(self.0, s)
    }
}

struct FiniteTs(f64);
impl Serialize for FiniteTs {
    fn serialize<S: Serializer>(&self, s: S) -> Result<S::Ok, S::Error> {
        serialize_finite_number(self.0, s)
    }
}

struct Base64Bytes<'a>(&'a [u8]);
impl Serialize for Base64Bytes<'_> {
    fn serialize<S: Serializer>(&self, s: S) -> Result<S::Ok, S::Error> {
        base64_bytes::serialize(self.0, s)
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct DeviceDto {
    pub advert_location_policy: u8,
    #[serde(
        rename = "appliedRadioPresetID",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub applied_radio_preset_id: Option<String>,
    #[serde(default)]
    pub auto_add_config: u8,
    #[serde(default)]
    pub auto_add_max_hops: u8,
    pub bandwidth: u32,
    pub ble_pin: u32,
    pub build_date: String,
    #[serde(default)]
    pub client_repeat: bool,
    pub coding_rate: u8,
    #[serde(default)]
    pub connection_methods: Vec<ConnectionMethodDto>,
    #[serde(
        rename = "customOCVArrayString",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub custom_ocv_array_string: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub default_flood_scope_name: Option<String>,
    pub firmware_version: u8,
    pub firmware_version_string: String,
    pub frequency: u32,
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    pub is_active: bool,
    #[serde(default)]
    pub known_regions: Vec<String>,
    #[serde(with = "finite_ts")]
    pub last_connected: f64,
    pub last_contact_sync: u32,
    #[serde(with = "finite_ts")]
    pub latitude: f64,
    #[serde(with = "finite_ts")]
    pub longitude: f64,
    pub manual_add_contacts: bool,
    pub manufacturer_name: String,
    pub max_channels: u8,
    pub max_contacts: u16,
    pub max_tx_power: i8,
    pub multi_acks: u8,
    pub node_name: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub ocv_preset: Option<String>,
    #[serde(default)]
    pub path_hash_mode: u8,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pre_repeat_bandwidth: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pre_repeat_coding_rate: Option<u8>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pre_repeat_frequency: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pre_repeat_spreading_factor: Option<u8>,
    #[serde(with = "base64_bytes")]
    pub public_key: Vec<u8>,
    #[serde(rename = "radioID", with = "uuid_str")]
    pub radio_id: UuidBytes,
    pub spreading_factor: u8,
    pub telemetry_mode_base: u8,
    pub telemetry_mode_env: u8,
    pub telemetry_mode_loc: u8,
    pub tx_power: i8,
}

impl DeviceDto {
    pub fn redacted_for_backup(&self) -> Result<Self, StorageError> {
        let mut copy = Self {
            id: new_uuid_v4()?,
            frequency: DEFAULT_DEVICE_FREQUENCY_KHZ,
            bandwidth: DEFAULT_DEVICE_BANDWIDTH_KHZ,
            spreading_factor: DEFAULT_DEVICE_SPREADING_FACTOR,
            coding_rate: DEFAULT_DEVICE_CODING_RATE,
            applied_radio_preset_id: None,
            tx_power: DEFAULT_DEVICE_TX_POWER,
            max_tx_power: DEFAULT_DEVICE_MAX_TX_POWER,
            latitude: DEFAULT_DEVICE_LATITUDE,
            longitude: DEFAULT_DEVICE_LONGITUDE,
            ble_pin: DEFAULT_DEVICE_BLE_PIN,
            client_repeat: false,
            path_hash_mode: 0,
            pre_repeat_frequency: None,
            pre_repeat_bandwidth: None,
            pre_repeat_spreading_factor: None,
            pre_repeat_coding_rate: None,
            manual_add_contacts: false,
            auto_add_config: 0,
            auto_add_max_hops: 0,
            multi_acks: DEFAULT_DEVICE_MULTI_ACKS,
            telemetry_mode_base: DEFAULT_DEVICE_TELEMETRY_MODE_BASE,
            telemetry_mode_loc: 0,
            telemetry_mode_env: 0,
            advert_location_policy: 0,
            ..self.clone()
        };
        copy.connection_methods.retain(|m| !m.is_bluetooth());
        Ok(copy)
    }
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ContactDto {
    pub avatar_image_data: Option<Vec<u8>>,
    pub avatar_updated_at: Option<f64>,
    pub custom_ocv_array_string: Option<String>,
    pub flags: u8,
    pub has_avatar: bool,
    pub id: UuidBytes,
    pub is_blocked: bool,
    pub is_favorite: bool,
    pub is_muted: bool,
    pub is_my_node: bool,
    pub is_pinned: bool,
    pub last_advert_timestamp: u32,
    pub last_heard_timestamp: Option<u32>,
    pub last_message_date: Option<f64>,
    pub last_modified: u32,
    pub latitude: f64,
    pub longitude: f64,
    pub my_node_firmware_version: Option<String>,
    pub name: String,
    pub nickname: Option<String>,
    pub ocv_preset: Option<String>,
    pub out_path: Vec<u8>,
    pub out_path_length: u8,
    pub public_key: Vec<u8>,
    pub radio_id: UuidBytes,
    pub text_rules_override: TextRulesOverride,
    pub type_raw_value: u8,
    pub unread_count: i64,
    pub unread_mention_count: i64,
}

#[derive(Serialize, Deserialize)]
#[serde(remote = "ContactDto", rename_all = "camelCase")]
struct ContactDtoSerde {
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_base64_bytes"
    )]
    avatar_image_data: Option<Vec<u8>>,
    #[serde(skip)]
    avatar_updated_at: Option<f64>,
    #[serde(
        rename = "customOCVArrayString",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    custom_ocv_array_string: Option<String>,
    flags: u8,
    #[serde(skip)]
    has_avatar: bool,
    #[serde(with = "uuid_str")]
    id: UuidBytes,
    is_blocked: bool,
    is_favorite: bool,
    is_muted: bool,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    is_my_node: bool,
    #[serde(default)]
    is_pinned: bool,
    last_advert_timestamp: u32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    last_heard_timestamp: Option<u32>,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_finite_ts"
    )]
    last_message_date: Option<f64>,
    last_modified: u32,
    #[serde(with = "finite_ts")]
    latitude: f64,
    #[serde(with = "finite_ts")]
    longitude: f64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    my_node_firmware_version: Option<String>,
    name: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    nickname: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    ocv_preset: Option<String>,
    #[serde(with = "base64_bytes")]
    out_path: Vec<u8>,
    out_path_length: u8,
    #[serde(with = "base64_bytes")]
    public_key: Vec<u8>,
    #[serde(rename = "radioID", with = "uuid_str")]
    radio_id: UuidBytes,
    #[serde(skip)]
    text_rules_override: TextRulesOverride,
    type_raw_value: u8,
    unread_count: i64,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    unread_mention_count: i64,
}

impl Serialize for ContactDto {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        ContactDtoSerde::serialize(self, serializer)
    }
}

impl<'de> Deserialize<'de> for ContactDto {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Wire {
            #[serde(default)]
            is_pinned: Option<bool>,
            #[serde(flatten, with = "ContactDtoSerde")]
            dto: ContactDto,
        }
        let mut w = Wire::deserialize(d)?;
        w.dto.is_pinned = w.is_pinned.unwrap_or(w.dto.is_favorite);
        Ok(w.dto)
    }
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ChannelDto {
    pub flood_scope_mode_raw_value: String,
    pub id: UuidBytes,
    pub index: u8,
    pub is_enabled: bool,
    pub is_pinned: bool,
    pub last_message_date: Option<f64>,
    pub name: String,
    pub notification_level: u8,
    pub radio_id: UuidBytes,
    pub region_scope: Option<String>,
    pub secret: Vec<u8>,
    pub text_rules_override: TextRulesOverride,
    pub unread_count: i64,
    pub unread_mention_count: i64,
}

#[derive(Serialize, Deserialize)]
#[serde(remote = "ChannelDto", rename_all = "camelCase")]
struct ChannelDtoSerde {
    #[serde(default)]
    flood_scope_mode_raw_value: String,
    #[serde(with = "uuid_str")]
    id: UuidBytes,
    index: u8,
    is_enabled: bool,
    #[serde(default)]
    is_pinned: bool,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_finite_ts"
    )]
    last_message_date: Option<f64>,
    name: String,
    #[serde(default)]
    notification_level: u8,
    #[serde(rename = "radioID", with = "uuid_str")]
    radio_id: UuidBytes,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    region_scope: Option<String>,
    #[serde(with = "base64_bytes")]
    secret: Vec<u8>,
    #[serde(skip)]
    text_rules_override: TextRulesOverride,
    unread_count: i64,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    unread_mention_count: i64,
}

impl Serialize for ChannelDto {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        ChannelDtoSerde::serialize(self, serializer)
    }
}

impl<'de> Deserialize<'de> for ChannelDto {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Wire {
            #[serde(default)]
            flood_scope_mode_raw_value: Option<String>,
            #[serde(default)]
            is_pinned: Option<bool>,
            #[serde(default)]
            is_favorite: Option<bool>,
            #[serde(default)]
            notification_level: Option<u8>,
            #[serde(flatten, with = "ChannelDtoSerde")]
            dto: ChannelDto,
        }
        let mut w = Wire::deserialize(d)?;
        let notification_level = w.notification_level.unwrap_or(NOTIFICATION_LEVEL_ALL);
        if notification_level > NOTIFICATION_LEVEL_ALL {
            return Err(D::Error::custom("invalid NotificationLevel value"));
        }
        w.dto.notification_level = notification_level;
        w.dto.flood_scope_mode_raw_value = w.flood_scope_mode_raw_value.unwrap_or_else(|| {
            if w.dto.region_scope.is_some() {
                "specific"
            } else {
                "inherit"
            }
            .to_owned()
        });
        w.dto.is_pinned = w
            .is_pinned
            .unwrap_or_else(|| w.is_favorite.unwrap_or(false));
        Ok(w.dto)
    }
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MessageDto {
    pub ack_code: Option<u32>,
    pub channel_index: Option<u8>,
    pub contact_id: Option<UuidBytes>,
    pub contains_self_mention: bool,
    pub created_at: f64,
    pub deduplication_key: Option<String>,
    pub direction: i64,
    pub failure_seen: bool,
    pub heard_repeats: i64,
    pub id: UuidBytes,
    pub is_read: bool,
    pub link_preview_fetched: bool,
    pub link_preview_icon_data: Option<Vec<u8>>,
    pub link_preview_image_data: Option<Vec<u8>>,
    pub link_preview_title: Option<String>,
    pub link_preview_url: Option<String>,
    pub max_retry_attempts: i64,
    pub mention_seen: bool,
    pub path_length: u8,
    pub path_nodes: Option<Vec<u8>>,
    pub radio_id: UuidBytes,
    pub reaction_sender_name: Option<String>,
    pub reaction_summary: Option<String>,
    pub reaction_target_message_id: Option<UuidBytes>,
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
    pub status: i64,
    pub text: String,
    pub text_type: u8,
    pub timestamp: u32,
    pub timestamp_corrected: bool,
    pub transport_raw_value: Option<u8>,
}

#[derive(Serialize, Deserialize)]
#[serde(remote = "MessageDto", rename_all = "camelCase")]
struct MessageDtoSerde {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    ack_code: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    channel_index: Option<u8>,
    #[serde(
        rename = "contactID",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_uuid_str"
    )]
    contact_id: Option<UuidBytes>,
    contains_self_mention: bool,
    #[serde(with = "finite_ts")]
    created_at: f64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    deduplication_key: Option<String>,
    direction: i64,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    failure_seen: bool,
    heard_repeats: i64,
    #[serde(with = "uuid_str")]
    id: UuidBytes,
    is_read: bool,
    link_preview_fetched: bool,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_base64_bytes"
    )]
    link_preview_icon_data: Option<Vec<u8>>,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_base64_bytes"
    )]
    link_preview_image_data: Option<Vec<u8>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    link_preview_title: Option<String>,
    #[serde(
        rename = "linkPreviewURL",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    link_preview_url: Option<String>,
    max_retry_attempts: i64,
    mention_seen: bool,
    path_length: u8,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_base64_bytes"
    )]
    path_nodes: Option<Vec<u8>>,
    #[serde(rename = "radioID", with = "uuid_str")]
    radio_id: UuidBytes,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    reaction_sender_name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    reaction_summary: Option<String>,
    #[serde(
        rename = "reactionTargetMessageID",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_uuid_str"
    )]
    reaction_target_message_id: Option<UuidBytes>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    region_scope: Option<String>,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    region_scope_matches: Vec<String>,
    #[serde(
        rename = "replyToID",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_uuid_str"
    )]
    reply_to_id: Option<UuidBytes>,
    retry_attempt: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    round_trip_time: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    route_type: Option<u8>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    rssi: Option<i64>,
    send_count: i64,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_base64_bytes"
    )]
    sender_key_prefix: Option<Vec<u8>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    sender_node_name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    sender_timestamp: Option<u32>,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_finite_ts"
    )]
    snr: Option<f64>,
    #[serde(default = "missing_sort_date", with = "sort_date_serde")]
    sort_date: f64,
    status: i64,
    text: String,
    text_type: u8,
    timestamp: u32,
    timestamp_corrected: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    transport_raw_value: Option<u8>,
}

impl Serialize for MessageDto {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        MessageDtoSerde::serialize(self, serializer)
    }
}

impl<'de> Deserialize<'de> for MessageDto {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let mut msg = MessageDtoSerde::deserialize(d)?;
        if msg.sort_date.is_nan() {
            msg.sort_date = msg.created_at;
        }
        if !(0..=1).contains(&msg.direction) {
            return Err(D::Error::custom("invalid MessageDirection"));
        }
        if !(0..=5).contains(&msg.status) {
            return Err(D::Error::custom("invalid MessageStatus"));
        }
        if msg.text_type > 3 {
            return Err(D::Error::custom("invalid TextType"));
        }
        if msg.route_type.is_some_and(|rt| rt > 3) {
            return Err(D::Error::custom("invalid RouteType"));
        }
        Ok(msg)
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct RoomMessageDto {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub ack_code: Option<u32>,
    #[serde(with = "base64_bytes")]
    pub author_key_prefix: Vec<u8>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub author_name: Option<String>,
    #[serde(with = "finite_ts")]
    pub created_at: f64,
    pub deduplication_key: String,
    #[serde(default)]
    pub failure_seen: bool,
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    pub is_from_self: bool,
    pub max_retry_attempts: i64,
    pub retry_attempt: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub round_trip_time: Option<u32>,
    #[serde(rename = "sessionID", with = "uuid_str")]
    pub session_id: UuidBytes,
    pub status_raw_value: i64,
    pub text: String,
    pub timestamp: u32,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct MessageRepeatDto {
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    #[serde(rename = "messageID", with = "uuid_str")]
    pub message_id: UuidBytes,
    pub path_length: u8,
    #[serde(with = "base64_bytes")]
    pub path_nodes: Vec<u8>,
    #[serde(with = "finite_ts")]
    pub received_at: f64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub rssi: Option<i64>,
    #[serde(
        rename = "rxLogEntryID",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_uuid_str"
    )]
    pub rx_log_entry_id: Option<UuidBytes>,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_finite_ts"
    )]
    pub snr: Option<f64>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct ReactionDto {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub channel_index: Option<u8>,
    #[serde(
        rename = "contactID",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_uuid_str"
    )]
    pub contact_id: Option<UuidBytes>,
    pub emoji: String,
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    pub message_hash: String,
    #[serde(rename = "messageID", with = "uuid_str")]
    pub message_id: UuidBytes,
    #[serde(rename = "radioID", with = "uuid_str")]
    pub radio_id: UuidBytes,
    pub raw_text: String,
    #[serde(with = "finite_ts")]
    pub received_at: f64,
    pub sender_name: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct TracePathRunDto {
    #[serde(with = "finite_ts")]
    pub date: f64,
    #[serde(
        rename = "endSNR",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_finite_ts"
    )]
    pub end_snr: Option<f64>,
    #[serde(rename = "hopsSNR")]
    pub hops_snr: Vec<f64>,
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    pub round_trip_ms: i64,
    pub success: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct SavedTracePathDto {
    #[serde(with = "finite_ts")]
    pub created_date: f64,
    pub hash_size: i64,
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    pub name: String,
    #[serde(with = "base64_bytes")]
    pub path_bytes: Vec<u8>,
    #[serde(rename = "radioID", with = "uuid_str")]
    pub radio_id: UuidBytes,
    pub runs: Vec<TracePathRunDto>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct BlockedChannelSenderDto {
    #[serde(with = "finite_ts")]
    pub date_blocked: f64,
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    pub name: String,
    #[serde(rename = "radioID", with = "uuid_str")]
    pub radio_id: UuidBytes,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct NeighborSnapshotEntryDto {
    #[serde(with = "base64_bytes")]
    pub public_key_prefix: Vec<u8>,
    pub seconds_ago: i64,
    #[serde(with = "finite_ts")]
    pub snr: f64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct TelemetrySnapshotEntryDto {
    pub channel: i64,
    #[serde(rename = "type")]
    pub entry_type: String,
    #[serde(with = "finite_ts")]
    pub value: f64,
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct NodeStatusSnapshotDto {
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_finite_ts"
    )]
    pub altitude: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub battery_millivolts: Option<u16>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub direct_duplicates: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub flood_duplicates: Option<u32>,
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    #[serde(rename = "lastRSSI", default, skip_serializing_if = "Option::is_none")]
    pub last_rssi: Option<i16>,
    #[serde(
        rename = "lastSNR",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_finite_ts"
    )]
    pub last_snr: Option<f64>,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_finite_ts"
    )]
    pub latitude: Option<f64>,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_finite_ts"
    )]
    pub longitude: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub neighbor_snapshots: Option<Vec<NeighborSnapshotEntryDto>>,
    #[serde(with = "base64_bytes")]
    pub node_public_key: Vec<u8>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub noise_floor: Option<i16>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub packets_received: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub packets_sent: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub post_push_count: Option<u16>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub posted_count: Option<u16>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub receive_errors: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub received_direct: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub received_flood: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub rx_airtime_seconds: Option<u32>,
    #[serde(
        rename = "selfRadioID",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_uuid_str"
    )]
    pub self_radio_id: Option<UuidBytes>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sent_direct: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sent_flood: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub telemetry_entries: Option<Vec<TelemetrySnapshotEntryDto>>,
    #[serde(with = "finite_ts")]
    pub timestamp: f64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub uptime_seconds: Option<u32>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct DiscoveredNodeDto {
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub inbound_hop_advert_timestamp: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub inbound_hop_count: Option<i64>,
    pub last_advert_timestamp: u32,
    #[serde(with = "finite_ts")]
    pub last_heard: f64,
    #[serde(with = "finite_ts")]
    pub latitude: f64,
    #[serde(with = "finite_ts")]
    pub longitude: f64,
    pub name: String,
    #[serde(with = "base64_bytes")]
    pub out_path: Vec<u8>,
    pub out_path_length: u8,
    #[serde(with = "base64_bytes")]
    pub public_key: Vec<u8>,
    #[serde(rename = "radioID", with = "uuid_str")]
    pub radio_id: UuidBytes,
    pub type_raw_value: u8,
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RemoteNodeSessionDto {
    pub id: UuidBytes,
    pub is_connected: bool,
    pub is_pinned: bool,
    pub last_battery_millivolts: Option<u16>,
    pub last_connected_date: Option<f64>,
    pub last_message_date: Option<f64>,
    pub last_noise_floor: Option<i16>,
    pub last_rx_airtime_seconds: Option<u32>,
    pub last_sync_timestamp: u32,
    pub last_uptime_seconds: Option<u32>,
    pub latitude: f64,
    pub longitude: f64,
    pub name: String,
    pub neighbor_count: i64,
    pub notification_level: u8,
    pub permission_level: u8,
    pub public_key: Vec<u8>,
    pub radio_id: UuidBytes,
    pub role: u8,
    pub text_rules_override: TextRulesOverride,
    pub unread_count: i64,
}

#[derive(Deserialize)]
#[serde(remote = "RemoteNodeSessionDto", rename_all = "camelCase")]
struct RemoteNodeSessionDtoSerde {
    #[serde(with = "uuid_str")]
    id: UuidBytes,
    #[serde(skip)]
    is_connected: bool,
    #[serde(default)]
    is_pinned: bool,
    #[serde(default)]
    last_battery_millivolts: Option<u16>,
    #[serde(default, with = "opt_finite_ts")]
    last_connected_date: Option<f64>,
    #[serde(default, with = "opt_finite_ts")]
    last_message_date: Option<f64>,
    #[serde(default)]
    last_noise_floor: Option<i16>,
    #[serde(default)]
    last_rx_airtime_seconds: Option<u32>,
    last_sync_timestamp: u32,
    #[serde(default)]
    last_uptime_seconds: Option<u32>,
    #[serde(with = "finite_ts")]
    latitude: f64,
    #[serde(with = "finite_ts")]
    longitude: f64,
    name: String,
    neighbor_count: i64,
    #[serde(default)]
    notification_level: u8,
    permission_level: u8,
    #[serde(with = "base64_bytes")]
    public_key: Vec<u8>,
    #[serde(rename = "radioID", with = "uuid_str")]
    radio_id: UuidBytes,
    role: u8,
    #[serde(skip)]
    text_rules_override: TextRulesOverride,
    unread_count: i64,
}

impl Serialize for RemoteNodeSessionDto {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        let mut st = serializer.serialize_struct("RemoteNodeSessionDto", 20)?;
        st.serialize_field("id", &UuidStr(&self.id))?;
        st.serialize_field("isConnected", &false)?;
        st.serialize_field("isPinned", &self.is_pinned)?;
        if let Some(v) = self.last_battery_millivolts {
            st.serialize_field("lastBatteryMillivolts", &v)?;
        }
        if let Some(v) = self.last_connected_date {
            st.serialize_field("lastConnectedDate", &FiniteTs(v))?;
        }
        if let Some(v) = self.last_message_date {
            st.serialize_field("lastMessageDate", &FiniteTs(v))?;
        }
        if let Some(v) = self.last_noise_floor {
            st.serialize_field("lastNoiseFloor", &v)?;
        }
        if let Some(v) = self.last_rx_airtime_seconds {
            st.serialize_field("lastRxAirtimeSeconds", &v)?;
        }
        st.serialize_field("lastSyncTimestamp", &self.last_sync_timestamp)?;
        if let Some(v) = self.last_uptime_seconds {
            st.serialize_field("lastUptimeSeconds", &v)?;
        }
        st.serialize_field("latitude", &FiniteTs(self.latitude))?;
        st.serialize_field("longitude", &FiniteTs(self.longitude))?;
        st.serialize_field("name", &self.name)?;
        st.serialize_field("neighborCount", &self.neighbor_count)?;
        st.serialize_field("notificationLevel", &self.notification_level)?;
        st.serialize_field("permissionLevel", &self.permission_level)?;
        st.serialize_field("publicKey", &Base64Bytes(&self.public_key))?;
        st.serialize_field("radioID", &UuidStr(&self.radio_id))?;
        st.serialize_field("role", &self.role)?;
        st.serialize_field("unreadCount", &self.unread_count)?;
        st.end()
    }
}

impl<'de> Deserialize<'de> for RemoteNodeSessionDto {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Wire {
            #[serde(default)]
            is_pinned: Option<bool>,
            #[serde(default)]
            is_favorite: Option<bool>,
            #[serde(default)]
            notification_level: Option<u8>,
            #[serde(flatten, with = "RemoteNodeSessionDtoSerde")]
            dto: RemoteNodeSessionDto,
        }
        let mut w = Wire::deserialize(d)?;
        let notification_level = w.notification_level.unwrap_or(NOTIFICATION_LEVEL_ALL);
        if notification_level > NOTIFICATION_LEVEL_ALL {
            return Err(D::Error::custom("invalid NotificationLevel value"));
        }
        if !(2..=4).contains(&w.dto.role) {
            return Err(D::Error::custom("invalid RemoteNodeRole value"));
        }
        if w.dto.permission_level > 2 {
            return Err(D::Error::custom("invalid RoomPermissionLevel value"));
        }
        w.dto.notification_level = notification_level;
        w.dto.is_pinned = w
            .is_pinned
            .unwrap_or_else(|| w.is_favorite.unwrap_or(false));
        Ok(w.dto)
    }
}
