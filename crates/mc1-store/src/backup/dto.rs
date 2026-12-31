use crate::backup::serde_codecs::{
    base64_bytes, finite_ts, mac_str, ms_as_finite_sec, opt_base64_bytes, opt_base64_bytes_4,
    opt_finite_ts, opt_ms_as_finite_sec, opt_uuid_str, serialize_finite_number, uuid_str,
};
pub use crate::channel_slots::{ChannelKind, FloodScope};
use crate::codec::uuid_v4::{BleMacBytes, RoomAuthorPrefixBytes, UuidBytes};
use crate::error::StorageError;
use mc1_codecs::media::{MessageTransport, has_inline_media_text};
pub use meshcore::lpp::LppSensorType;
pub use meshcore::{OutboundRoute, PacketPath, RoutingHashWidth, TraceHashWidth};
use serde::{Deserialize, Deserializer, Serialize, Serializer, de::Error as _};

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
    RoomMemberships,
    RemoteAdminTargets,
    BlockedChannelSenders,
    NodeStatusSnapshots,
    DiscoveredNodes,
}

impl BackupModelKind {
    pub const ALL: [Self; 13] = [
        Self::Messages,
        Self::Contacts,
        Self::Channels,
        Self::Devices,
        Self::RoomMessages,
        Self::Reactions,
        Self::MessageRepeats,
        Self::SavedTracePaths,
        Self::RoomMemberships,
        Self::RemoteAdminTargets,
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
            Self::RoomMemberships => "roomMemberships",
            Self::RemoteAdminTargets => "remoteAdminTargets",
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
    pub remote_admin_target_count: u64,
    pub room_membership_count: u64,
    pub room_message_count: u64,
    pub saved_trace_path_count: u64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum ContactNodeType {
    Chat,
    Repeater,
    Room,
    Sensor,
    Unknown(u8),
}

impl ContactNodeType {
    pub const fn from_byte(byte: u8) -> Self {
        match byte {
            1 => Self::Chat,
            2 => Self::Repeater,
            3 => Self::Room,
            4 => Self::Sensor,
            other => Self::Unknown(other),
        }
    }

    pub const fn as_byte(self) -> u8 {
        match self {
            Self::Chat => 1,
            Self::Repeater => 2,
            Self::Room => 3,
            Self::Sensor => 4,
            Self::Unknown(raw) => raw,
        }
    }

    pub const fn from_wire(contact_type: meshcore::ContactType) -> Self {
        Self::from_byte(contact_type.as_byte())
    }

    pub const fn to_wire(self) -> meshcore::ContactType {
        meshcore::ContactType::from_byte(self.as_byte())
    }

    pub const fn is_known(self) -> bool {
        !matches!(self, Self::Unknown(_))
    }
}

pub(crate) mod contact_node_type_u8 {
    use super::ContactNodeType;
    use serde::{Deserialize, Deserializer, Serializer};

    pub fn serialize<S: Serializer>(val: &ContactNodeType, s: S) -> Result<S::Ok, S::Error> {
        s.serialize_u8(val.as_byte())
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<ContactNodeType, D::Error> {
        u8::deserialize(d).map(ContactNodeType::from_byte)
    }
}

pub(crate) mod trace_hash_width_serde {
    use meshcore::TraceHashWidth;
    use serde::{Deserialize, Deserializer, Serializer, de::Error as _};

    pub fn serialize<S: Serializer>(val: &TraceHashWidth, s: S) -> Result<S::Ok, S::Error> {
        s.serialize_str(val.as_wire_str())
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<TraceHashWidth, D::Error> {
        let raw = String::deserialize(d)?;
        match raw.as_str() {
            "oneByte" => Ok(TraceHashWidth::OneByte),
            "twoByte" => Ok(TraceHashWidth::TwoByte),
            "fourByte" => Ok(TraceHashWidth::FourByte),
            "eightByte" => Ok(TraceHashWidth::EightByte),
            other => Err(D::Error::custom(format!("unknown TraceHashWidth: {other}"))),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum PairingState {
    #[serde(rename = "paired")]
    Paired,
    #[serde(rename = "ghost")]
    Ghost,
    #[serde(rename = "importedUnpaired")]
    ImportedUnpaired,
}

impl PairingState {
    pub const fn as_sql_str(self) -> &'static str {
        match self {
            Self::Paired => "paired",
            Self::Ghost => "ghost",
            Self::ImportedUnpaired => "imported_unpaired",
        }
    }

    pub fn from_sql_str(raw: &str) -> Result<Self, StorageError> {
        match raw {
            "paired" => Ok(Self::Paired),
            "ghost" => Ok(Self::Ghost),
            "imported_unpaired" => Ok(Self::ImportedUnpaired),
            _ => Err(StorageError::InvalidData("unknown radio pairing_state")),
        }
    }
}

fn default_imported_unpaired() -> PairingState {
    PairingState::ImportedUnpaired
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum BluetoothAddress {
    #[serde(rename = "coreBluetoothUuid")]
    CoreBluetoothUuid(#[serde(with = "uuid_str")] UuidBytes),
    #[serde(rename = "bleMac")]
    BleMac(#[serde(with = "mac_str")] BleMacBytes),
}

impl BluetoothAddress {
    pub const fn sql_transport_kind(self) -> &'static str {
        match self {
            Self::CoreBluetoothUuid(_) => "bluetooth_uuid",
            Self::BleMac(_) => "bluetooth_mac",
        }
    }

    pub fn as_bytes(&self) -> &[u8] {
        match self {
            Self::CoreBluetoothUuid(uuid) => uuid,
            Self::BleMac(mac) => mac,
        }
    }

    pub fn from_sql(kind: &str, bytes: &[u8]) -> Result<Self, StorageError> {
        match kind {
            "bluetooth_uuid" => bytes
                .try_into()
                .map(Self::CoreBluetoothUuid)
                .map_err(|_| StorageError::InvalidData("invalid bluetooth_uuid length")),
            "bluetooth_mac" => bytes
                .try_into()
                .map(Self::BleMac)
                .map_err(|_| StorageError::InvalidData("invalid bluetooth_mac length")),
            _ => Err(StorageError::InvalidData("unknown bluetooth address kind")),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct WifiEndpoint {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub display_name: Option<String>,
    pub host: String,
    pub port: u16,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum RadioEndpoint {
    #[serde(rename = "bluetooth", rename_all = "camelCase")]
    Bluetooth {
        address: BluetoothAddress,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        display_name: Option<String>,
    },
    #[serde(rename = "wifi")]
    Wifi(WifiEndpoint),
}

impl RadioEndpoint {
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

const MISSING_SORT_DATE_MS: i64 = i64::MIN;

fn missing_sort_date_ms() -> i64 {
    MISSING_SORT_DATE_MS
}

mod sort_date_ms_serde {
    use super::*;

    pub fn serialize<S: Serializer>(val: &i64, s: S) -> Result<S::Ok, S::Error> {
        serialize_finite_number((*val as f64) / 1000.0, s)
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<i64, D::Error> {
        Ok(opt_ms_as_finite_sec::deserialize(d)?.unwrap_or(MISSING_SORT_DATE_MS))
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
    #[serde(skip)]
    pub config_updated_at_ms: i64,
    #[serde(
        rename = "customOCVArrayString",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub custom_ocv_array_string: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub default_flood_scope_name: Option<String>,
    #[serde(default)]
    pub endpoints: Vec<RadioEndpoint>,
    pub firmware_version: u8,
    pub firmware_version_string: String,
    pub frequency: u32,
    #[serde(default)]
    pub known_regions: Vec<String>,
    #[serde(rename = "lastConnected", with = "ms_as_finite_sec")]
    pub last_connected_ms: i64,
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
    #[serde(default = "default_imported_unpaired")]
    pub pairing_state: PairingState,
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
    #[serde(skip)]
    pub user_updated_at_ms: i64,
}

impl DeviceDto {
    pub fn default_flood_scope(&self) -> FloodScope {
        FloodScope::from_default_scope_name(self.default_flood_scope_name.as_deref())
    }

    pub const fn routing_hash_width(&self) -> Option<RoutingHashWidth> {
        RoutingHashWidth::from_wire_mode(self.path_hash_mode)
    }

    pub fn bluetooth_address(&self) -> Option<BluetoothAddress> {
        self.endpoints.iter().find_map(|ep| match ep {
            RadioEndpoint::Bluetooth { address, .. } => Some(*address),
            RadioEndpoint::Wifi(_) => None,
        })
    }

    pub fn redacted_for_backup(&self) -> Self {
        let mut copy = Self {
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
            pairing_state: PairingState::ImportedUnpaired,
            ..self.clone()
        };
        copy.endpoints.retain(|e| !e.is_bluetooth());
        copy
    }
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ContactDto {
    pub avatar_image_data: Option<Vec<u8>>,
    pub avatar_sha256: Option<[u8; 32]>,
    pub avatar_updated_at_ms: Option<i64>,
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
    pub last_message_date_ms: Option<i64>,
    pub last_read_message_id: Option<UuidBytes>,
    pub last_read_sort_date_ms: Option<i64>,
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
    pub rf_last_modified_secs: u32,
    pub unread_count: i64,
    pub unread_mention_count: i64,
    pub user_updated_at_ms: i64,
}

impl ContactDto {
    pub fn outbound_route(&self) -> OutboundRoute {
        OutboundRoute::from_wire_lossy(self.out_path_length, &self.out_path)
    }

    pub fn packet_path(&self) -> PacketPath {
        PacketPath::from_outbound_wire(self.out_path_length, &self.out_path)
    }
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
    avatar_sha256: Option<[u8; 32]>,
    #[serde(skip)]
    avatar_updated_at_ms: Option<i64>,
    #[serde(
        rename = "customOCVArrayString",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    custom_ocv_array_string: Option<String>,
    flags: u8,
    #[serde(skip)]
    has_avatar: bool,
    #[serde(skip)]
    has_unread_reminder: bool,
    #[serde(with = "uuid_str")]
    id: UuidBytes,
    is_blocked: bool,
    is_favorite: bool,
    is_muted: bool,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    is_my_node: bool,
    #[serde(default)]
    is_pinned: bool,
    #[serde(skip)]
    is_virtual_local_cli: bool,
    last_advert_timestamp: u32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    last_heard_timestamp: Option<u32>,
    #[serde(
        rename = "lastMessageDate",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_ms_as_finite_sec"
    )]
    last_message_date_ms: Option<i64>,
    #[serde(rename = "lastModified")]
    rf_last_modified_secs: u32,
    #[serde(skip)]
    last_read_message_id: Option<UuidBytes>,
    #[serde(skip)]
    last_read_sort_date_ms: Option<i64>,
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
    #[serde(rename = "typeRawValue", with = "contact_node_type_u8")]
    node_type: ContactNodeType,
    unread_count: i64,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    unread_mention_count: i64,
    #[serde(skip)]
    user_updated_at_ms: i64,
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
    pub flood_scope: FloodScope,
    pub has_unread_reminder: bool,
    pub id: UuidBytes,
    pub is_pinned: bool,
    pub kind: ChannelKind,
    pub last_message_date_ms: Option<i64>,
    pub last_read_message_id: Option<UuidBytes>,
    pub last_read_sort_date_ms: Option<i64>,
    pub name: String,
    pub notification_level: u8,
    pub radio_id: UuidBytes,
    pub secret: Vec<u8>,
    pub slot_index: Option<u8>,
    pub unread_count: i64,
    pub unread_mention_count: i64,
    pub user_updated_at_ms: i64,
}

impl Serialize for ChannelDto {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        #[derive(Serialize)]
        #[serde(rename_all = "camelCase")]
        struct WireOut<'a> {
            flood_scope: &'a FloodScope,
            #[serde(with = "uuid_str")]
            id: &'a UuidBytes,
            is_enabled: bool,
            is_pinned: bool,
            kind: ChannelKind,
            #[serde(skip_serializing_if = "Option::is_none", with = "opt_ms_as_finite_sec")]
            last_message_date: &'a Option<i64>,
            name: &'a str,
            notification_level: u8,
            #[serde(rename = "radioID", with = "uuid_str")]
            radio_id: &'a UuidBytes,
            #[serde(with = "base64_bytes")]
            secret: &'a [u8],
            unread_count: i64,
            unread_mention_count: i64,
        }
        WireOut {
            flood_scope: &self.flood_scope,
            id: &self.id,
            is_enabled: self.slot_index.unwrap_or(1) != u8::MAX,
            is_pinned: self.is_pinned,
            kind: self.kind,
            last_message_date: &self.last_message_date_ms,
            name: &self.name,
            notification_level: self.notification_level,
            radio_id: &self.radio_id,
            secret: &self.secret,
            unread_count: self.unread_count,
            unread_mention_count: self.unread_mention_count,
        }
        .serialize(serializer)
    }
}

impl<'de> Deserialize<'de> for ChannelDto {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Wire {
            #[serde(default)]
            flood_scope: FloodScope,
            #[serde(with = "uuid_str")]
            id: UuidBytes,
            #[allow(dead_code)]
            is_enabled: bool,
            #[serde(default)]
            is_pinned: Option<bool>,
            #[serde(default)]
            is_favorite: Option<bool>,
            #[serde(default)]
            kind: Option<ChannelKind>,
            #[serde(default, with = "opt_ms_as_finite_sec")]
            last_message_date: Option<i64>,
            name: String,
            #[serde(default)]
            notification_level: Option<u8>,
            #[serde(rename = "radioID", with = "uuid_str")]
            radio_id: UuidBytes,
            #[serde(with = "base64_bytes")]
            secret: Vec<u8>,
            unread_count: i64,
            #[serde(default, deserialize_with = "deserialize_null_default")]
            unread_mention_count: i64,
        }
        let w = Wire::deserialize(d)?;
        let notification_level = w.notification_level.unwrap_or(NOTIFICATION_LEVEL_ALL);
        if notification_level > NOTIFICATION_LEVEL_ALL {
            return Err(D::Error::custom("invalid NotificationLevel value"));
        }
        let flood_scope = w.flood_scope.normalize();
        let is_pinned = w
            .is_pinned
            .unwrap_or_else(|| w.is_favorite.unwrap_or(false));
        let kind = w
            .kind
            .unwrap_or_else(|| ChannelKind::classify(&w.name, &w.secret));
        Ok(Self {
            flood_scope,
            has_unread_reminder: false,
            id: w.id,
            is_pinned,
            kind,
            last_message_date_ms: w.last_message_date,
            last_read_message_id: None,
            last_read_sort_date_ms: None,
            name: w.name,
            notification_level,
            radio_id: w.radio_id,
            secret: w.secret,
            slot_index: None,
            unread_count: w.unread_count,
            unread_mention_count: w.unread_mention_count,
            user_updated_at_ms: 0,
        })
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum MessagePayloadKind {
    #[default]
    #[serde(rename = "text")]
    Text,
    #[serde(rename = "mcoImage")]
    McoImage,
    #[serde(rename = "meshSeq")]
    MeshSeq,
}

impl MessagePayloadKind {
    pub const fn as_sql_str(self) -> &'static str {
        match self {
            Self::Text => "text",
            Self::McoImage => "mco_image",
            Self::MeshSeq => "mesh_seq",
        }
    }

    pub fn from_sql_str(raw: &str) -> Result<Self, StorageError> {
        match raw {
            "text" => Ok(Self::Text),
            "mco_image" => Ok(Self::McoImage),
            "mesh_seq" => Ok(Self::MeshSeq),
            _ => Err(StorageError::InvalidData("unknown message payload_kind")),
        }
    }

    pub const fn from_transport(transport: MessageTransport) -> Self {
        match transport {
            MessageTransport::Text => Self::Text,
            MessageTransport::ChannelDataMcoImage => Self::McoImage,
            MessageTransport::ChannelDataMeshSeq => Self::MeshSeq,
        }
    }

    pub const fn to_transport(self) -> MessageTransport {
        match self {
            Self::Text => MessageTransport::Text,
            Self::McoImage => MessageTransport::ChannelDataMcoImage,
            Self::MeshSeq => MessageTransport::ChannelDataMeshSeq,
        }
    }
}

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum ReactionStatus {
    #[default]
    #[serde(rename = "incoming")]
    Incoming = 0,
    #[serde(rename = "outgoingPending")]
    OutgoingPending = 1,
    #[serde(rename = "outgoingSent")]
    OutgoingSent = 2,
    #[serde(rename = "outgoingDelivered")]
    OutgoingDelivered = 3,
    #[serde(rename = "outgoingFailed")]
    OutgoingFailed = 4,
}

impl ReactionStatus {
    pub const fn as_i64(self) -> i64 {
        self as u8 as i64
    }

    pub fn from_sql_i64(raw: i64) -> Result<Self, StorageError> {
        match raw {
            0 => Ok(Self::Incoming),
            1 => Ok(Self::OutgoingPending),
            2 => Ok(Self::OutgoingSent),
            3 => Ok(Self::OutgoingDelivered),
            4 => Ok(Self::OutgoingFailed),
            _ => Err(StorageError::InvalidData("unknown reaction status")),
        }
    }

    pub const fn counts_in_summary(self) -> bool {
        matches!(
            self,
            Self::Incoming | Self::OutgoingSent | Self::OutgoingDelivered
        )
    }

    pub const fn delivery_rank(self) -> u8 {
        match self {
            Self::OutgoingFailed => 0,
            Self::OutgoingPending => 1,
            Self::OutgoingSent => 2,
            Self::OutgoingDelivered | Self::Incoming => 3,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum DmDeliveryStatus {
    #[serde(rename = "pending")]
    Pending,
    #[serde(rename = "sent")]
    Sent,
    #[serde(rename = "delivered")]
    Delivered,
    #[serde(rename = "failed")]
    Failed,
}

impl DmDeliveryStatus {
    pub const fn as_sql_str(self) -> &'static str {
        match self {
            Self::Pending => "pending",
            Self::Sent => "sent",
            Self::Delivered => "delivered",
            Self::Failed => "failed",
        }
    }

    pub fn from_sql_str(raw: &str) -> Result<Self, StorageError> {
        match raw {
            "pending" => Ok(Self::Pending),
            "sent" => Ok(Self::Sent),
            "delivered" => Ok(Self::Delivered),
            "failed" => Ok(Self::Failed),
            _ => Err(StorageError::InvalidData("unknown DM delivery status")),
        }
    }

    pub const fn from_legacy_i64(raw: i64) -> Option<Self> {
        match raw {
            0 | 1 | 5 => Some(Self::Pending),
            2 => Some(Self::Sent),
            3 => Some(Self::Delivered),
            4 => Some(Self::Failed),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum BroadcastDeliveryStatus {
    #[serde(rename = "pending")]
    Pending,
    #[serde(rename = "sent")]
    Sent,
    #[serde(rename = "failed")]
    Failed,
}

impl BroadcastDeliveryStatus {
    pub const fn as_sql_str(self) -> &'static str {
        match self {
            Self::Pending => "pending",
            Self::Sent => "sent",
            Self::Failed => "failed",
        }
    }

    pub fn from_sql_str(raw: &str) -> Result<Self, StorageError> {
        match raw {
            "pending" => Ok(Self::Pending),
            "sent" => Ok(Self::Sent),
            "failed" => Ok(Self::Failed),
            _ => Err(StorageError::InvalidData(
                "unknown broadcast delivery status",
            )),
        }
    }

    pub const fn from_legacy_i64(raw: i64) -> Option<Self> {
        match raw {
            0 | 1 | 5 => Some(Self::Pending),
            2 | 3 => Some(Self::Sent),
            4 => Some(Self::Failed),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum MessageStatus {
    #[serde(rename = "received")]
    Received,
    #[serde(rename = "dmOutgoing")]
    DmOutgoing(DmDeliveryStatus),
    #[serde(rename = "channelOutgoing")]
    ChannelOutgoing(BroadcastDeliveryStatus),
}

impl MessageStatus {
    pub const fn as_sql_str(self) -> &'static str {
        match self {
            Self::Received => "received",
            Self::DmOutgoing(s) => s.as_sql_str(),
            Self::ChannelOutgoing(s) => s.as_sql_str(),
        }
    }

    pub fn from_sql(direction: i64, is_channel: bool, raw: &str) -> Result<Self, StorageError> {
        match direction {
            0 => {
                if raw == "received" {
                    Ok(Self::Received)
                } else {
                    Err(StorageError::InvalidData(
                        "incoming message must have received status",
                    ))
                }
            }
            1 if is_channel => Ok(Self::ChannelOutgoing(
                BroadcastDeliveryStatus::from_sql_str(raw)?,
            )),
            1 => Ok(Self::DmOutgoing(DmDeliveryStatus::from_sql_str(raw)?)),
            _ => Err(StorageError::InvalidData("unknown message direction")),
        }
    }

    pub const fn from_legacy_i64(direction: i64, is_channel: bool, raw: i64) -> Option<Self> {
        if raw < 0 || raw > 5 {
            return None;
        }
        match direction {
            0 => Some(Self::Received),
            1 if is_channel => match BroadcastDeliveryStatus::from_legacy_i64(raw) {
                Some(s) => Some(Self::ChannelOutgoing(s)),
                None => None,
            },
            1 => match DmDeliveryStatus::from_legacy_i64(raw) {
                Some(s) => Some(Self::DmOutgoing(s)),
                None => None,
            },
            _ => None,
        }
    }

    pub const fn matches_context(self, direction: i64, is_channel: bool) -> bool {
        match self {
            Self::Received => direction == 0,
            Self::DmOutgoing(_) => direction == 1 && !is_channel,
            Self::ChannelOutgoing(_) => direction == 1 && is_channel,
        }
    }

    pub const fn is_pending(self) -> bool {
        matches!(
            self,
            Self::DmOutgoing(DmDeliveryStatus::Pending)
                | Self::ChannelOutgoing(BroadcastDeliveryStatus::Pending)
        )
    }

    pub const fn is_sent(self) -> bool {
        matches!(
            self,
            Self::DmOutgoing(DmDeliveryStatus::Sent)
                | Self::ChannelOutgoing(BroadcastDeliveryStatus::Sent)
        )
    }

    pub const fn is_delivered(self) -> bool {
        matches!(self, Self::DmOutgoing(DmDeliveryStatus::Delivered))
    }

    pub const fn is_failed(self) -> bool {
        matches!(
            self,
            Self::DmOutgoing(DmDeliveryStatus::Failed)
                | Self::ChannelOutgoing(BroadcastDeliveryStatus::Failed)
        )
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum RoomMessageStatus {
    #[serde(rename = "received")]
    Received,
    #[serde(rename = "outgoing")]
    Outgoing(BroadcastDeliveryStatus),
}

impl RoomMessageStatus {
    pub const fn as_sql_str(self) -> &'static str {
        match self {
            Self::Received => "received",
            Self::Outgoing(s) => s.as_sql_str(),
        }
    }

    pub fn from_sql(is_from_self: bool, raw: &str) -> Result<Self, StorageError> {
        if !is_from_self {
            if raw == "received" {
                Ok(Self::Received)
            } else {
                Err(StorageError::InvalidData(
                    "incoming room message must have received status",
                ))
            }
        } else {
            Ok(Self::Outgoing(BroadcastDeliveryStatus::from_sql_str(raw)?))
        }
    }

    pub const fn from_legacy_i64(is_from_self: bool, raw: i64) -> Option<Self> {
        if raw < 0 || raw > 5 {
            return None;
        }
        if !is_from_self {
            Some(Self::Received)
        } else {
            match BroadcastDeliveryStatus::from_legacy_i64(raw) {
                Some(s) => Some(Self::Outgoing(s)),
                None => None,
            }
        }
    }

    pub const fn matches_context(self, is_from_self: bool) -> bool {
        match self {
            Self::Received => !is_from_self,
            Self::Outgoing(_) => is_from_self,
        }
    }

    pub const fn is_pending(self) -> bool {
        matches!(self, Self::Outgoing(BroadcastDeliveryStatus::Pending))
    }

    pub const fn is_sent(self) -> bool {
        matches!(self, Self::Outgoing(BroadcastDeliveryStatus::Sent))
    }

    pub const fn is_failed(self) -> bool {
        matches!(self, Self::Outgoing(BroadcastDeliveryStatus::Failed))
    }
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MessageDto {
    pub ack_code: Option<u32>,
    pub admitted_seq: i64,
    pub channel_id: Option<UuidBytes>,
    pub contact_id: Option<UuidBytes>,
    pub contains_self_mention: bool,
    pub created_at_ms: i64,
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
    pub media_sha256: Option<[u8; 32]>,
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
    pub sort_date_ms: i64,
    pub status: MessageStatus,
    pub text: String,
    pub text_type: u8,
    pub timestamp: u32,
    pub timestamp_corrected: bool,
    pub transport_raw_value: Option<u8>,
    pub updated_at_ms: i64,
}

#[derive(Serialize, Deserialize)]
#[serde(remote = "MessageDto", rename_all = "camelCase")]
struct MessageDtoSerde {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    ack_code: Option<u32>,
    #[serde(skip)]
    admitted_seq: i64,
    #[serde(
        rename = "channelID",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_uuid_str"
    )]
    channel_id: Option<UuidBytes>,
    #[serde(
        rename = "contactID",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_uuid_str"
    )]
    contact_id: Option<UuidBytes>,
    contains_self_mention: bool,
    #[serde(rename = "createdAt", with = "ms_as_finite_sec")]
    created_at_ms: i64,
    #[serde(skip)]
    deduplication_key: Option<String>,
    direction: i64,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    failure_seen: bool,
    #[serde(skip)]
    has_inline_media: bool,
    #[serde(default)]
    has_wire_send_time: bool,
    heard_repeats: i64,
    #[serde(with = "uuid_str")]
    id: UuidBytes,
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
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_base64_bytes"
    )]
    media_blob: Option<Vec<u8>>,
    #[serde(skip)]
    media_sha256: Option<[u8; 32]>,
    mention_seen: bool,
    path_length: u8,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_base64_bytes"
    )]
    path_nodes: Option<Vec<u8>>,
    #[serde(default)]
    payload_kind: MessagePayloadKind,
    #[serde(rename = "radioID", with = "uuid_str")]
    radio_id: UuidBytes,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    reaction_summary: Option<String>,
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
    #[serde(
        rename = "sortDate",
        default = "missing_sort_date_ms",
        with = "sort_date_ms_serde"
    )]
    sort_date_ms: i64,
    status: MessageStatus,
    text: String,
    text_type: u8,
    timestamp: u32,
    timestamp_corrected: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    transport_raw_value: Option<u8>,
    #[serde(skip)]
    updated_at_ms: i64,
}

impl MessageDto {
    pub fn packet_path(&self) -> Option<PacketPath> {
        let route_type = self.route_type.and_then(meshcore::RouteType::from_byte);
        PacketPath::from_message_wire(
            self.path_length,
            self.path_nodes.as_deref().unwrap_or(&[]),
            route_type,
        )
    }
}

impl Serialize for MessageDto {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        MessageDtoSerde::serialize(self, serializer)
    }
}

pub(crate) fn deserialize_message_dto_with_scope<'de, D: Deserializer<'de>>(
    d: D,
    legacy_is_channel: bool,
) -> Result<MessageDto, D::Error> {
    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct Wire {
        #[serde(default)]
        has_wire_send_time: Option<bool>,
        #[serde(default)]
        payload_kind: Option<MessagePayloadKind>,
        #[serde(flatten, with = "MessageDtoSerde")]
        dto: MessageDto,
    }
    let mut w = Wire::deserialize(d)?;
    if w.dto.sort_date_ms == MISSING_SORT_DATE_MS {
        w.dto.sort_date_ms = w.dto.created_at_ms;
    }
    if !(0..=1).contains(&w.dto.direction) {
        return Err(D::Error::custom("invalid MessageDirection"));
    }
    let is_channel = legacy_is_channel || w.dto.channel_id.is_some();
    if !w.dto.status.matches_context(w.dto.direction, is_channel) {
        return Err(D::Error::custom(
            "message status does not match direction or scope",
        ));
    }
    if w.dto.text_type > 3 {
        return Err(D::Error::custom("invalid TextType"));
    }
    if w.dto.route_type.is_some_and(|rt| rt > 3) {
        return Err(D::Error::custom("invalid RouteType"));
    }
    w.dto.payload_kind = w.payload_kind.unwrap_or_else(|| {
        w.dto
            .transport_raw_value
            .map_or(MessagePayloadKind::Text, |raw| {
                MessagePayloadKind::from_transport(MessageTransport::from_i64(i64::from(raw)))
            })
    });
    w.dto.has_wire_send_time = w
        .has_wire_send_time
        .unwrap_or_else(|| w.dto.sender_timestamp.is_some_and(|ts| ts != 0));
    w.dto.has_inline_media =
        w.dto.payload_kind == MessagePayloadKind::Text && has_inline_media_text(&w.dto.text);
    Ok(w.dto)
}

impl<'de> Deserialize<'de> for MessageDto {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        deserialize_message_dto_with_scope(d, false)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum RoomPostAuthor {
    #[serde(rename = "selfLocal")]
    SelfLocal,
    #[serde(rename = "remote", rename_all = "camelCase")]
    Remote {
        #[serde(
            default,
            skip_serializing_if = "Option::is_none",
            with = "opt_base64_bytes_4"
        )]
        prefix: Option<RoomAuthorPrefixBytes>,
    },
}

impl RoomPostAuthor {
    pub const fn is_self(self) -> bool {
        matches!(self, Self::SelfLocal)
    }

    pub const fn remote_prefix(self) -> Option<RoomAuthorPrefixBytes> {
        match self {
            Self::SelfLocal => None,
            Self::Remote { prefix } => prefix,
        }
    }

    pub const fn sql_kind(self) -> &'static str {
        match self {
            Self::SelfLocal => "self_local",
            Self::Remote { .. } => "remote",
        }
    }

    pub fn sql_prefix_bytes(&self) -> Option<&[u8]> {
        match self {
            Self::SelfLocal => None,
            Self::Remote { prefix } => prefix.as_ref().map(|p| &p[..]),
        }
    }

    pub fn from_sql(kind: &str, prefix: Option<&[u8]>) -> Result<Self, StorageError> {
        match (kind, prefix) {
            ("self_local", None) => Ok(Self::SelfLocal),
            ("remote", None) => Ok(Self::Remote { prefix: None }),
            ("remote", Some(bytes)) => {
                let arr: RoomAuthorPrefixBytes = bytes.try_into().map_err(|_| {
                    StorageError::InvalidData("invalid room author_key_prefix length")
                })?;
                if arr == [0; 4] {
                    return Err(StorageError::InvalidData(
                        "zero room author_key_prefix is not allowed",
                    ));
                }
                Ok(Self::Remote { prefix: Some(arr) })
            }
            _ => Err(StorageError::InvalidData("invalid room author columns")),
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RoomMessageDto {
    pub ack_code: Option<u32>,
    pub admitted_seq: i64,
    pub author: RoomPostAuthor,
    pub author_name: Option<String>,
    pub created_at_ms: i64,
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
    pub updated_at_ms: i64,
}

impl RoomMessageDto {
    pub const fn is_from_self(&self) -> bool {
        self.author.is_self()
    }

    pub const fn author_prefix(&self) -> Option<RoomAuthorPrefixBytes> {
        self.author.remote_prefix()
    }
}

#[derive(Serialize, Deserialize)]
#[serde(remote = "RoomMessageDto", rename_all = "camelCase")]
struct RoomMessageDtoSerde {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    ack_code: Option<u32>,
    #[serde(skip)]
    admitted_seq: i64,
    author: RoomPostAuthor,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    author_name: Option<String>,
    #[serde(rename = "createdAt", with = "ms_as_finite_sec")]
    created_at_ms: i64,
    deduplication_key: String,
    #[serde(default)]
    failure_seen: bool,
    #[serde(skip)]
    has_inline_media: bool,
    #[serde(with = "uuid_str")]
    id: UuidBytes,
    max_retry_attempts: i64,
    retry_attempt: i64,
    #[serde(rename = "roomMembershipID", with = "uuid_str")]
    room_membership_id: UuidBytes,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    round_trip_time: Option<u32>,
    status: RoomMessageStatus,
    text: String,
    timestamp: u32,
    #[serde(skip)]
    updated_at_ms: i64,
}

impl Serialize for RoomMessageDto {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        RoomMessageDtoSerde::serialize(self, serializer)
    }
}

impl<'de> Deserialize<'de> for RoomMessageDto {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let mut dto = RoomMessageDtoSerde::deserialize(d)?;
        if dto.author.is_self() && dto.author_name.is_some() {
            return Err(D::Error::custom(
                "selfLocal room message must not carry authorName",
            ));
        }
        if dto.author
            == (RoomPostAuthor::Remote {
                prefix: Some([0; 4]),
            })
        {
            return Err(D::Error::custom(
                "remote room message author prefix must not be all zeros",
            ));
        }
        if !dto.status.matches_context(dto.author.is_self()) {
            return Err(D::Error::custom(
                "room message status does not match author",
            ));
        }
        dto.has_inline_media = has_inline_media_text(&dto.text);
        Ok(dto)
    }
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
    #[serde(rename = "receivedAt", with = "ms_as_finite_sec")]
    pub received_at_ms: i64,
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

impl MessageRepeatDto {
    pub fn packet_path(&self) -> Option<PacketPath> {
        PacketPath::from_inbound_message_wire(self.path_length, &self.path_nodes)
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct ReactionDto {
    #[serde(
        rename = "contactID",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_uuid_str"
    )]
    pub contact_id: Option<UuidBytes>,
    pub emoji: String,
    #[serde(default)]
    pub failure_seen: bool,
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    pub message_hash: String,
    #[serde(rename = "messageID", with = "uuid_str")]
    pub message_id: UuidBytes,
    #[serde(rename = "radioID", with = "uuid_str")]
    pub radio_id: UuidBytes,
    pub raw_text: String,
    #[serde(rename = "receivedAt", with = "ms_as_finite_sec")]
    pub received_at_ms: i64,
    pub sender_name: String,
    #[serde(default)]
    pub status: ReactionStatus,
    #[serde(skip)]
    pub updated_at_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct TracePathRunDto {
    #[serde(rename = "date", with = "ms_as_finite_sec")]
    pub run_at_ms: i64,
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
    #[serde(rename = "createdDate", with = "ms_as_finite_sec")]
    pub created_at_ms: i64,
    #[serde(with = "trace_hash_width_serde")]
    pub hash_width: TraceHashWidth,
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    #[serde(default)]
    pub is_auto_return: bool,
    pub name: String,
    #[serde(with = "base64_bytes")]
    pub path_bytes: Vec<u8>,
    #[serde(rename = "radioID", with = "uuid_str")]
    pub radio_id: UuidBytes,
    pub runs: Vec<TracePathRunDto>,
    #[serde(skip)]
    pub updated_at_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct BlockedChannelSenderDto {
    #[serde(rename = "dateBlocked", with = "ms_as_finite_sec")]
    pub blocked_at_ms: i64,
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

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum SnapshotSampleKind {
    #[default]
    #[serde(rename = "status")]
    Status,
    #[serde(rename = "telemetry")]
    Telemetry,
    #[serde(rename = "neighbors")]
    Neighbors,
    #[serde(rename = "locationFix")]
    LocationFix,
}

impl SnapshotSampleKind {
    pub const fn as_sql_str(self) -> &'static str {
        match self {
            Self::Status => "status",
            Self::Telemetry => "telemetry",
            Self::Neighbors => "neighbors",
            Self::LocationFix => "location_fix",
        }
    }

    pub fn from_sql_str(raw: &str) -> Result<Self, StorageError> {
        match raw {
            "status" => Ok(Self::Status),
            "telemetry" => Ok(Self::Telemetry),
            "neighbors" => Ok(Self::Neighbors),
            "location_fix" => Ok(Self::LocationFix),
            _ => Err(StorageError::InvalidData("unknown snapshot sample_kind")),
        }
    }
}

pub(crate) mod lpp_sensor_type_serde {
    use meshcore::lpp::LppSensorType;
    use serde::{Deserialize, Deserializer, Serializer, de::Error as _};

    pub const fn as_wire_str(kind: LppSensorType) -> &'static str {
        match kind {
            LppSensorType::DigitalInput => "digitalInput",
            LppSensorType::DigitalOutput => "digitalOutput",
            LppSensorType::AnalogInput => "analogInput",
            LppSensorType::AnalogOutput => "analogOutput",
            LppSensorType::GenericSensor => "genericSensor",
            LppSensorType::Illuminance => "illuminance",
            LppSensorType::Presence => "presence",
            LppSensorType::Temperature => "temperature",
            LppSensorType::Humidity => "humidity",
            LppSensorType::Accelerometer => "accelerometer",
            LppSensorType::Barometer => "barometer",
            LppSensorType::Voltage => "voltage",
            LppSensorType::Current => "current",
            LppSensorType::Frequency => "frequency",
            LppSensorType::Percentage => "percentage",
            LppSensorType::Altitude => "altitude",
            LppSensorType::Load => "load",
            LppSensorType::Concentration => "concentration",
            LppSensorType::Power => "power",
            LppSensorType::Distance => "distance",
            LppSensorType::Energy => "energy",
            LppSensorType::Direction => "direction",
            LppSensorType::UnixTime => "unixTime",
            LppSensorType::Gyrometer => "gyrometer",
            LppSensorType::Colour => "colour",
            LppSensorType::Gps => "gps",
            LppSensorType::SwitchValue => "switchValue",
            LppSensorType::Polyline => "polyline",
        }
    }

    pub fn from_wire_str(raw: &str) -> Option<LppSensorType> {
        match raw {
            "digitalInput" => Some(LppSensorType::DigitalInput),
            "digitalOutput" => Some(LppSensorType::DigitalOutput),
            "analogInput" => Some(LppSensorType::AnalogInput),
            "analogOutput" => Some(LppSensorType::AnalogOutput),
            "genericSensor" => Some(LppSensorType::GenericSensor),
            "illuminance" => Some(LppSensorType::Illuminance),
            "presence" => Some(LppSensorType::Presence),
            "temperature" => Some(LppSensorType::Temperature),
            "humidity" => Some(LppSensorType::Humidity),
            "accelerometer" => Some(LppSensorType::Accelerometer),
            "barometer" => Some(LppSensorType::Barometer),
            "voltage" => Some(LppSensorType::Voltage),
            "current" => Some(LppSensorType::Current),
            "frequency" => Some(LppSensorType::Frequency),
            "percentage" => Some(LppSensorType::Percentage),
            "altitude" => Some(LppSensorType::Altitude),
            "load" => Some(LppSensorType::Load),
            "concentration" => Some(LppSensorType::Concentration),
            "power" => Some(LppSensorType::Power),
            "distance" => Some(LppSensorType::Distance),
            "energy" => Some(LppSensorType::Energy),
            "direction" => Some(LppSensorType::Direction),
            "unixTime" => Some(LppSensorType::UnixTime),
            "gyrometer" => Some(LppSensorType::Gyrometer),
            "colour" => Some(LppSensorType::Colour),
            "gps" => Some(LppSensorType::Gps),
            "switchValue" => Some(LppSensorType::SwitchValue),
            "polyline" => Some(LppSensorType::Polyline),
            _ => None,
        }
    }

    pub fn serialize<S: Serializer>(val: &LppSensorType, s: S) -> Result<S::Ok, S::Error> {
        s.serialize_str(as_wire_str(*val))
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<LppSensorType, D::Error> {
        let raw = String::deserialize(d)?;
        from_wire_str(&raw).ok_or_else(|| D::Error::custom(format!("unknown LppSensorType: {raw}")))
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct TelemetrySnapshotEntryDto {
    pub channel: i64,
    #[serde(default)]
    pub is_mcu_temperature: bool,
    #[serde(with = "lpp_sensor_type_serde")]
    pub sensor_type: LppSensorType,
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
    #[serde(default)]
    pub sample_kind: SnapshotSampleKind,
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
    #[serde(rename = "timestamp", with = "ms_as_finite_sec")]
    pub timestamp_ms: i64,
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
    #[serde(rename = "lastHeard", with = "ms_as_finite_sec")]
    pub last_heard_ms: i64,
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
    #[serde(rename = "typeRawValue", with = "contact_node_type_u8")]
    pub node_type: ContactNodeType,
}

impl DiscoveredNodeDto {
    pub fn outbound_route(&self) -> OutboundRoute {
        OutboundRoute::from_wire_lossy(self.out_path_length, &self.out_path)
    }

    pub fn packet_path(&self) -> PacketPath {
        PacketPath::from_outbound_wire(self.out_path_length, &self.out_path)
    }
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RoomMembershipDto {
    pub has_unread_reminder: bool,
    pub id: UuidBytes,
    pub is_pinned: bool,
    pub last_connected_ms: Option<i64>,
    pub last_message_date_ms: Option<i64>,
    pub last_read_message_id: Option<UuidBytes>,
    pub last_read_sort_date_ms: Option<i64>,
    pub last_sync_timestamp: u32,
    pub latitude: f64,
    pub longitude: f64,
    pub name: String,
    pub notification_level: u8,
    pub permission_level: u8,
    pub public_key: Vec<u8>,
    pub radio_id: UuidBytes,
    pub unread_count: i64,
    pub user_updated_at_ms: i64,
}

#[derive(Serialize, Deserialize)]
#[serde(remote = "RoomMembershipDto", rename_all = "camelCase")]
struct RoomMembershipDtoSerde {
    #[serde(skip)]
    has_unread_reminder: bool,
    #[serde(with = "uuid_str")]
    id: UuidBytes,
    #[serde(default)]
    is_pinned: bool,
    #[serde(
        rename = "lastConnectedDate",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_ms_as_finite_sec"
    )]
    last_connected_ms: Option<i64>,
    #[serde(
        rename = "lastMessageDate",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_ms_as_finite_sec"
    )]
    last_message_date_ms: Option<i64>,
    #[serde(skip)]
    last_read_message_id: Option<UuidBytes>,
    #[serde(skip)]
    last_read_sort_date_ms: Option<i64>,
    #[serde(skip)]
    last_sync_timestamp: u32,
    #[serde(with = "finite_ts")]
    latitude: f64,
    #[serde(with = "finite_ts")]
    longitude: f64,
    name: String,
    #[serde(default = "default_notification_level")]
    notification_level: u8,
    permission_level: u8,
    #[serde(with = "base64_bytes")]
    public_key: Vec<u8>,
    #[serde(rename = "radioID", with = "uuid_str")]
    radio_id: UuidBytes,
    unread_count: i64,
    #[serde(skip)]
    user_updated_at_ms: i64,
}

fn default_notification_level() -> u8 {
    NOTIFICATION_LEVEL_ALL
}

impl Serialize for RoomMembershipDto {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        RoomMembershipDtoSerde::serialize(self, serializer)
    }
}

impl<'de> Deserialize<'de> for RoomMembershipDto {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let dto = RoomMembershipDtoSerde::deserialize(d)?;
        if dto.notification_level > NOTIFICATION_LEVEL_ALL {
            return Err(D::Error::custom("invalid NotificationLevel value"));
        }
        if dto.permission_level > 2 {
            return Err(D::Error::custom("invalid RoomPermissionLevel value"));
        }
        Ok(dto)
    }
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RemoteAdminTargetDto {
    pub id: UuidBytes,
    pub last_connected_ms: Option<i64>,
    pub latitude: f64,
    pub longitude: f64,
    pub name: String,
    pub permission_level: u8,
    pub public_key: Vec<u8>,
    pub radio_id: UuidBytes,
    pub role: u8,
    pub updated_at_ms: i64,
}

#[derive(Serialize, Deserialize)]
#[serde(remote = "RemoteAdminTargetDto", rename_all = "camelCase")]
struct RemoteAdminTargetDtoSerde {
    #[serde(with = "uuid_str")]
    id: UuidBytes,
    #[serde(
        rename = "lastConnectedDate",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_ms_as_finite_sec"
    )]
    last_connected_ms: Option<i64>,
    #[serde(with = "finite_ts")]
    latitude: f64,
    #[serde(with = "finite_ts")]
    longitude: f64,
    name: String,
    permission_level: u8,
    #[serde(with = "base64_bytes")]
    public_key: Vec<u8>,
    #[serde(rename = "radioID", with = "uuid_str")]
    radio_id: UuidBytes,
    role: u8,
    #[serde(skip)]
    updated_at_ms: i64,
}

impl Serialize for RemoteAdminTargetDto {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        RemoteAdminTargetDtoSerde::serialize(self, serializer)
    }
}

impl<'de> Deserialize<'de> for RemoteAdminTargetDto {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let dto = RemoteAdminTargetDtoSerde::deserialize(d)?;
        if !(2..=4).contains(&dto.role) {
            return Err(D::Error::custom("invalid RemoteNodeRole value"));
        }
        if dto.permission_level > 2 {
            return Err(D::Error::custom("invalid RoomPermissionLevel value"));
        }
        Ok(dto)
    }
}
