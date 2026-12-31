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
pub mod snapshot;
pub mod sync_meta;
pub mod text_rules;
pub mod watchlist;

pub use crate::backup::dto::{
    BroadcastDeliveryStatus, ContactNodeType, DmDeliveryStatus, LppSensorType, MessagePayloadKind,
    MessageStatus, OutboundRoute, PacketPath, ReactionStatus, RemoteAdminTargetDto,
    RoomMembershipDto, RoomMessageStatus, RoomPostAuthor, RoutingHashWidth, SnapshotSampleKind,
    TraceHashWidth,
};
pub use crate::backup::preferences::{
    PresetLocation, PresetLocationSource, TranslationTargetPreference,
};
pub(crate) use crate::db::{blob_uuid, opt_blob_uuid};
pub use crate::text_rules::{
    TextRule, TextRuleHighlight, TextRuleLookIn, TextRuleMatch, TextRuleMatchKind, TextRulesKey,
    TextRulesKind, TextRulesPreference, TextRulesSelection,
};
pub use channels::{UnassignedChannelFrame, UnassignedChannelMessage};
pub use contacts::{
    BatchDeleteContactsOutcome, MeshNodeCoordinate, MeshNodeDirectory, MeshNodeEntry,
    MeshNodePrefixMatch, MeshNodeSource, PrefixMatch,
};
pub use diagnostics::NodeStatusSnapshotHistory;
pub use mc1_codecs::reactions::ReactionSummaryEntry;
pub use message_window::{MAX_INITIAL_PAGE_SIZE, MessageWindowPage};
pub use reactions::{AdmittedOutgoingReaction, OutgoingReactionInput, ReactionStatusUpdate};
pub use rooms::{RoomMessagePageCursor, RoomMessageWindowPage};
pub use snapshot::ConversationListSnapshot;
pub use sync_meta::{
    EntityTombstoneRow, PendingRouteRestoreRow, PendingSecretOpKind, PendingSecretOpRow,
    SyncRecordMetaRow,
};
pub use text_rules::{ChannelIdTextRulesInput, ChannelTextRulesDecision};

use crate::backup::dto::{BluetoothAddress, ContactDto};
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
    pub id: UuidBytes,
    pub radio_id: UuidBytes,
    #[serde(
        rename = "received_at",
        alias = "received_at_ms",
        with = "crate::backup::serde_codecs::ms_as_finite_sec"
    )]
    pub received_at_ms: i64,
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
    #[serde(default)]
    pub decoded_text: Option<String>,
    #[serde(default)]
    pub datagram_data_type: Option<u16>,
    #[serde(default)]
    pub datagram_data: Option<Vec<u8>>,
    #[serde(skip)]
    pub summary: meshcore::RxLogPacketSummary,
}

impl RxLogEntryDto {
    pub fn packet_path(&self) -> Option<PacketPath> {
        self.summary.packet_path.clone().or_else(|| {
            let rt = u8::try_from(self.route_type)
                .ok()
                .and_then(meshcore::RouteType::from_byte)?;
            let pt = meshcore::PayloadType::from_byte(u8::try_from(self.payload_type).ok()?);
            let pl = u8::try_from(self.path_length).ok()?;
            PacketPath::from_rx_log_wire(rt, pt, pl, &self.path_nodes)
        })
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, serde::Serialize, serde::Deserialize)]
pub enum PendingSendDestination {
    Direct(UuidBytes),
    Channel(UuidBytes),
}

impl PendingSendDestination {
    pub const fn contact_id(self) -> Option<UuidBytes> {
        match self {
            Self::Direct(id) => Some(id),
            Self::Channel(_) => None,
        }
    }

    pub const fn channel_id(self) -> Option<UuidBytes> {
        match self {
            Self::Direct(_) => None,
            Self::Channel(id) => Some(id),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, serde::Serialize, serde::Deserialize)]
pub enum PendingSendTarget {
    TextSend {
        message_id: UuidBytes,
        destination: PendingSendDestination,
    },
    DatagramSend {
        message_id: UuidBytes,
        channel_id: UuidBytes,
    },
    ReactionSend {
        reaction_id: UuidBytes,
        destination: PendingSendDestination,
    },
    RoomPostSend {
        room_message_id: UuidBytes,
    },
}

impl PendingSendTarget {
    pub const fn kind_sql(self) -> &'static str {
        match self {
            Self::TextSend { .. } => "text_send",
            Self::DatagramSend { .. } => "datagram_send",
            Self::ReactionSend { .. } => "reaction_send",
            Self::RoomPostSend { .. } => "room_post_send",
        }
    }

    pub const fn message_id(self) -> Option<UuidBytes> {
        match self {
            Self::TextSend { message_id, .. } | Self::DatagramSend { message_id, .. } => {
                Some(message_id)
            }
            Self::ReactionSend { .. } | Self::RoomPostSend { .. } => None,
        }
    }

    pub const fn reaction_id(self) -> Option<UuidBytes> {
        match self {
            Self::ReactionSend { reaction_id, .. } => Some(reaction_id),
            Self::TextSend { .. } | Self::DatagramSend { .. } | Self::RoomPostSend { .. } => None,
        }
    }

    pub const fn room_message_id(self) -> Option<UuidBytes> {
        match self {
            Self::RoomPostSend { room_message_id } => Some(room_message_id),
            Self::TextSend { .. } | Self::DatagramSend { .. } | Self::ReactionSend { .. } => None,
        }
    }

    pub const fn contact_id(self) -> Option<UuidBytes> {
        match self {
            Self::TextSend { destination, .. } | Self::ReactionSend { destination, .. } => {
                destination.contact_id()
            }
            Self::DatagramSend { .. } | Self::RoomPostSend { .. } => None,
        }
    }

    pub const fn channel_id(self) -> Option<UuidBytes> {
        match self {
            Self::TextSend { destination, .. } | Self::ReactionSend { destination, .. } => {
                destination.channel_id()
            }
            Self::DatagramSend { channel_id, .. } => Some(channel_id),
            Self::RoomPostSend { .. } => None,
        }
    }

    pub const fn is_direct(self) -> bool {
        self.contact_id().is_some()
    }

    pub const fn is_channel(self) -> bool {
        self.channel_id().is_some()
    }

    pub fn from_sql(
        kind: &str,
        message_id: Option<UuidBytes>,
        reaction_id: Option<UuidBytes>,
        room_message_id: Option<UuidBytes>,
        contact_id: Option<UuidBytes>,
        channel_id: Option<UuidBytes>,
    ) -> Result<Self, StorageError> {
        match kind {
            "text_send" => match (
                message_id,
                reaction_id,
                room_message_id,
                contact_id,
                channel_id,
            ) {
                (Some(mid), None, None, Some(cid), None) => Ok(Self::TextSend {
                    message_id: mid,
                    destination: PendingSendDestination::Direct(cid),
                }),
                (Some(mid), None, None, None, Some(chid)) => Ok(Self::TextSend {
                    message_id: mid,
                    destination: PendingSendDestination::Channel(chid),
                }),
                _ => Err(StorageError::InvalidData(
                    "invalid text_send target columns",
                )),
            },
            "datagram_send" => match (
                message_id,
                reaction_id,
                room_message_id,
                contact_id,
                channel_id,
            ) {
                (Some(mid), None, None, None, Some(chid)) => Ok(Self::DatagramSend {
                    message_id: mid,
                    channel_id: chid,
                }),
                _ => Err(StorageError::InvalidData(
                    "invalid datagram_send target columns",
                )),
            },
            "reaction_send" => match (
                message_id,
                reaction_id,
                room_message_id,
                contact_id,
                channel_id,
            ) {
                (None, Some(rid), None, Some(cid), None) => Ok(Self::ReactionSend {
                    reaction_id: rid,
                    destination: PendingSendDestination::Direct(cid),
                }),
                (None, Some(rid), None, None, Some(chid)) => Ok(Self::ReactionSend {
                    reaction_id: rid,
                    destination: PendingSendDestination::Channel(chid),
                }),
                _ => Err(StorageError::InvalidData(
                    "invalid reaction_send target columns",
                )),
            },
            "room_post_send" => match (
                message_id,
                reaction_id,
                room_message_id,
                contact_id,
                channel_id,
            ) {
                (None, None, Some(rmid), None, None) => Ok(Self::RoomPostSend {
                    room_message_id: rmid,
                }),
                _ => Err(StorageError::InvalidData(
                    "invalid room_post_send target columns",
                )),
            },
            _ => Err(StorageError::InvalidData("unknown pending_send kind")),
        }
    }
}

store_structs! {
    #[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    pub struct DebugLogEntryDto {
        id: UuidBytes,
        #[serde(rename = "timestamp", alias = "timestamp_ms", with = "crate::backup::serde_codecs::ms_as_finite_sec")]
        timestamp_ms: i64,
        level: i64, subsystem: String,
        category: String, message: String,
    }
    #[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    pub struct LinkPreviewDataDto {
        url: String, title: Option<String>,
        #[cfg_attr(feature = "apple-swiftdata-migration", serde(default, with = "crate::migration::serde_codecs::opt_base64_or_seq"))]
        image_data: Option<Vec<u8>>,
        #[cfg_attr(feature = "apple-swiftdata-migration", serde(default, with = "crate::migration::serde_codecs::opt_base64_or_seq"))]
        icon_data: Option<Vec<u8>>,
        image_width: Option<i64>, image_height: Option<i64>,
        #[serde(rename = "fetched_at", alias = "fetched_at_ms", with = "crate::backup::serde_codecs::ms_as_finite_sec")]
        fetched_at_ms: i64,
    }
    #[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    pub struct PendingRadioEraseDto {
        radio_id: UuidBytes,
        bluetooth_address: Option<BluetoothAddress>,
        radio_name: String, is_factory_reset: Option<bool>,
    }
    #[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
    pub struct PendingSendDto {
        id: UuidBytes,
        radio_id: UuidBytes,
        target: PendingSendTarget,
        is_resend: bool,
        is_single_attempt: bool,
        #[serde(default)]
        is_transmitted: bool,
        message_text: String, message_timestamp: u32,
        local_node_name: Option<String>, sequence: i64,
        enqueued_at_ms: i64,
        attempt_count: Option<i64>, next_wire_attempt: u8,
        ack_codes: Option<Vec<Vec<u8>>>,
        ack_sent_at_ms: Option<i64>, ack_deadline_ms: Option<i64>,
    }
    #[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    pub struct RecentlyBlockedMessageDto {
        id: UuidBytes,
        radio_id: UuidBytes,
        conversation_id: Option<UuidBytes>,
        sender_prefix: Option<Vec<u8>>,
        sender_timestamp: u32,
        text_type_raw_value: Option<u8>,
        wire_text: Vec<u8>,
        arrived_at_ms: i64,
        body: String, sender: Option<String>, conversation_name: Option<String>,
        radio_name: Option<String>, rule_match: Option<TextRuleMatch>,
        contact_id: Option<UuidBytes>,
    }
    #[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    pub struct UnreadCounts { contacts: i64, channels: i64, rooms: i64 }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum SecretScope {
    RoomMember,
    RemoteAdmin,
}

#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct OrphanedSecret {
    pub scope: SecretScope,
    pub public_key: Vec<u8>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct DeleteDeviceOutcome {
    pub deleted: bool,
    pub orphaned_secrets: Vec<OrphanedSecret>,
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

pub use crate::{ChannelKind, FloodScope, PUBLIC_CHANNEL_SECRET, RadioChannelSlotBinding};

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

pub(crate) fn next_admitted_seq_tx(tx: &rusqlite::Transaction<'_>) -> Result<i64, StorageError> {
    tx.query_row(
        "INSERT INTO local_admitted_seq_counter (singleton, high_water) VALUES (1, 1)
         ON CONFLICT(singleton) DO UPDATE SET high_water = high_water + 1
         RETURNING high_water;",
        [],
        |r| r.get(0),
    )
    .map_err(StorageError::from)
}
