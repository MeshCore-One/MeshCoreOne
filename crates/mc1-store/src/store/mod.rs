pub mod channels;
pub mod contacts;
pub mod devices;
pub mod diagnostics;
pub mod discovered_nodes;
pub mod link_previews;
pub mod message_search;
pub mod message_window;
pub mod messages;
pub mod reactions;
pub mod rooms;
pub mod text_rules;
pub mod watchlist;

pub(crate) use crate::db::{blob_uuid, opt_blob_uuid};
pub use crate::text_rules::{
    TextRule, TextRuleHighlight, TextRuleLookIn, TextRuleMatch, TextRuleMatchKind, TextRulesKey,
    TextRulesKind, TextRulesOverride, TextRulesPreference, TextRulesSelection,
};
pub use text_rules::{ChannelTextRulesDecision, ChannelTextRulesInput};

use crate::backup::dto::{ConnectionMethodDto, ContactDto, DeviceDto};
use crate::codec::uuid_v4::UuidBytes;
use crate::error::StorageError;

pub const CHUNK_BIND_LIMIT: usize = 900;

macro_rules! store_structs {
    ($($(#[$attr:meta])* pub struct $name:ident { $( $(#[$fmeta:meta])* $f:ident : $ty:ty ),* $(,)? })*) => {
        $($(#[$attr])* pub struct $name { $( $(#[$fmeta])* pub $f: $ty, )* })*
    };
}

#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RxLogEntryDto {
    #[cfg_attr(
        feature = "apple-swiftdata-migration",
        serde(with = "crate::migration::serde_codecs::uuid_str_or_bytes")
    )]
    pub id: UuidBytes,
    #[cfg_attr(
        feature = "apple-swiftdata-migration",
        serde(with = "crate::migration::serde_codecs::uuid_str_or_bytes")
    )]
    pub radio_id: UuidBytes,
    pub received_at: f64,
    pub snr: Option<f64>,
    pub rssi: Option<i64>,
    pub route_type: i64,
    pub payload_type: i64,
    pub payload_version: i64,
    #[cfg_attr(
        feature = "apple-swiftdata-migration",
        serde(default, with = "crate::migration::serde_codecs::opt_base64_or_seq")
    )]
    pub transport_code: Option<Vec<u8>>,
    pub path_length: i64,
    #[cfg_attr(
        feature = "apple-swiftdata-migration",
        serde(with = "crate::migration::serde_codecs::base64_or_seq")
    )]
    pub path_nodes: Vec<u8>,
    #[cfg_attr(
        feature = "apple-swiftdata-migration",
        serde(with = "crate::migration::serde_codecs::base64_or_seq")
    )]
    pub packet_payload: Vec<u8>,
    #[cfg_attr(
        feature = "apple-swiftdata-migration",
        serde(with = "crate::migration::serde_codecs::base64_or_seq")
    )]
    pub raw_payload: Vec<u8>,
    pub packet_hash: String,
    pub channel_index: Option<i64>,
    pub channel_name: Option<String>,
    pub decrypt_status: i64,
    pub from_contact_name: Option<String>,
    pub to_contact_name: Option<String>,
    pub sender_timestamp: Option<i64>,
    pub region_scope: Option<String>,
    pub region_scope_matches: Vec<String>,
    pub payload_type_bits: i64,
    #[serde(default)]
    pub decoded_text: Option<String>,
    #[serde(default)]
    pub datagram_data_type: Option<u16>,
    #[serde(default)]
    #[cfg_attr(
        feature = "apple-swiftdata-migration",
        serde(with = "crate::migration::serde_codecs::opt_base64_or_seq")
    )]
    pub datagram_data: Option<Vec<u8>>,
    #[serde(skip)]
    pub summary: meshcore::RxLogPacketSummary,
}

store_structs! {
    #[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    pub struct DebugLogEntryDto {
        #[cfg_attr(feature = "apple-swiftdata-migration", serde(with = "crate::migration::serde_codecs::uuid_str_or_bytes"))]
        id: UuidBytes,
        timestamp: f64, level: i64, subsystem: String,
        category: String, message: String,
    }
    #[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    pub struct LinkPreviewDataDto {
        url: String, title: Option<String>,
        #[cfg_attr(feature = "apple-swiftdata-migration", serde(default, with = "crate::migration::serde_codecs::opt_base64_or_seq"))]
        image_data: Option<Vec<u8>>,
        #[cfg_attr(feature = "apple-swiftdata-migration", serde(default, with = "crate::migration::serde_codecs::opt_base64_or_seq"))]
        icon_data: Option<Vec<u8>>,
        image_width: Option<i64>, image_height: Option<i64>,
        fetched_at: f64,
    }
    #[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    pub struct PendingRadioEraseDto {
        #[cfg_attr(feature = "apple-swiftdata-migration", serde(with = "crate::migration::serde_codecs::uuid_str_or_bytes"))]
        radio_id: UuidBytes,
        #[cfg_attr(feature = "apple-swiftdata-migration", serde(with = "crate::migration::serde_codecs::uuid_str_or_bytes"))]
        device_id: UuidBytes,
        #[cfg_attr(feature = "apple-swiftdata-migration", serde(with = "crate::migration::serde_codecs::uuid_str_or_bytes"))]
        pairing_id: UuidBytes,
        radio_name: String, is_factory_reset: Option<bool>,
    }
    #[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
    pub struct PendingSendDto {
        #[cfg_attr(feature = "apple-swiftdata-migration", serde(with = "crate::migration::serde_codecs::uuid_str_or_bytes"))]
        id: UuidBytes,
        #[cfg_attr(feature = "apple-swiftdata-migration", serde(with = "crate::migration::serde_codecs::uuid_str_or_bytes"))]
        radio_id: UuidBytes,
        #[cfg_attr(feature = "apple-swiftdata-migration", serde(with = "crate::migration::serde_codecs::uuid_str_or_bytes"))]
        message_id: UuidBytes,
        kind_raw_value: i64,
        #[cfg_attr(feature = "apple-swiftdata-migration", serde(default, with = "crate::migration::serde_codecs::opt_uuid_str_or_bytes"))]
        contact_id: Option<UuidBytes>,
        channel_index: Option<u8>, is_resend: bool,
        is_single_attempt: bool, message_text: String, message_timestamp: u32,
        local_node_name: Option<String>, sequence: i64, enqueued_at: f64,
        attempt_count: Option<i64>, next_wire_attempt: u8,
        #[cfg_attr(feature = "apple-swiftdata-migration", serde(default, with = "crate::migration::serde_codecs::opt_vec_base64_or_seq"))]
        ack_codes: Option<Vec<Vec<u8>>>,
        ack_sent_at: Option<f64>, ack_deadline: Option<f64>,
    }
    #[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    pub struct RecentlyBlockedMessageDto {
        #[cfg_attr(feature = "apple-swiftdata-migration", serde(with = "crate::migration::serde_codecs::uuid_str_or_bytes"))]
        id: UuidBytes,
        #[cfg_attr(feature = "apple-swiftdata-migration", serde(with = "crate::migration::serde_codecs::uuid_str_or_bytes"))]
        radio_id: UuidBytes,
        #[cfg_attr(feature = "apple-swiftdata-migration", serde(default, with = "crate::migration::serde_codecs::opt_uuid_str_or_bytes"))]
        conversation_id: Option<UuidBytes>,
        #[cfg_attr(feature = "apple-swiftdata-migration", serde(default, with = "crate::migration::serde_codecs::opt_base64_or_seq"))]
        sender_prefix: Option<Vec<u8>>,
        sender_timestamp: u32,
        text_type_raw_value: Option<u8>,
        #[cfg_attr(feature = "apple-swiftdata-migration", serde(with = "crate::migration::serde_codecs::base64_or_seq"))]
        wire_text: Vec<u8>,
        arrived_at: f64,
        body: String, sender: Option<String>, conversation_name: Option<String>,
        radio_name: Option<String>, rule_match: Option<TextRuleMatch>,
        #[cfg_attr(feature = "apple-swiftdata-migration", serde(default, with = "crate::migration::serde_codecs::opt_uuid_str_or_bytes"))]
        contact_id: Option<UuidBytes>,
    }
    #[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    pub struct UnreadCounts { contacts: i64, channels: i64, rooms: i64 }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum WatchlistFailureKind {
    NoReply = 0,
    DeviceLocked = 1,
    Other = 2,
}

impl WatchlistFailureKind {
    pub const fn as_i64(self) -> i64 {
        self as i64
    }

    pub const fn from_i64(raw: i64) -> Self {
        match raw {
            0 => Self::NoReply,
            1 => Self::DeviceLocked,
            _ => Self::Other,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct WatchlistFailureEntry {
    pub contact_id: UuidBytes,
    pub kind: WatchlistFailureKind,
    pub failed_at_unix: u32,
}

pub use crate::ChannelFloodScope;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ContactNicknameUpdate {
    Unchanged,
    Clear,
    Set(String),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BlockTransition {
    None,
    Blocked,
    Unblocked,
}

#[derive(Debug, Clone, PartialEq)]
pub struct ContactPreferenceCommit {
    pub contact: ContactDto,
    pub block_transition: BlockTransition,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct TextRulesConversation {
    pub key: TextRulesKey,
    pub kind: TextRulesKind,
    pub name: String,
    pub radio_name: String,
    pub text_rules_override: TextRulesOverride,
}

store_structs! {
    #[derive(Debug, Clone, PartialEq, Default)]
    pub struct NodeStatusMetrics {
        battery_millivolts: Option<u16>, last_snr: Option<f64>, last_rssi: Option<i16>,
        noise_floor: Option<i16>, uptime_seconds: Option<u32>, rx_airtime_seconds: Option<u32>,
        packets_sent: Option<u32>, packets_received: Option<u32>, receive_errors: Option<u32>,
        sent_direct: Option<u32>, sent_flood: Option<u32>, received_direct: Option<u32>,
        received_flood: Option<u32>, direct_duplicates: Option<u32>,
        flood_duplicates: Option<u32>, posted_count: Option<u16>, post_push_count: Option<u16>,
    }
}

pub(crate) fn bluetooth_peripheral_id(device: &DeviceDto) -> Option<UuidBytes> {
    device.connection_methods.iter().find_map(|m| match m {
        ConnectionMethodDto::Bluetooth {
            peripheral_uuid, ..
        } => Some(*peripheral_uuid),
        ConnectionMethodDto::Wifi { .. } => None,
    })
}

pub(crate) fn check_finite(value: f64, field: &'static str) -> Result<(), StorageError> {
    if !value.is_finite() {
        return Err(StorageError::NonFiniteFloat { field });
    }
    Ok(())
}

pub(crate) fn check_opt_finite(
    value: Option<f64>,
    field: &'static str,
) -> Result<(), StorageError> {
    if let Some(v) = value {
        check_finite(v, field)?;
    }
    Ok(())
}

pub(crate) fn clamp_sql_limit(value: usize) -> i64 {
    i64::try_from(value).unwrap_or(i64::MAX)
}
