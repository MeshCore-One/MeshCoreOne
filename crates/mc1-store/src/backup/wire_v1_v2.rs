use crate::backup::dto::{
    BluetoothAddress, BroadcastDeliveryStatus, ChannelDto, ChannelKind, DeviceDto,
    DmDeliveryStatus, MessageDto, MessagePayloadKind, MessageStatus, NOTIFICATION_LEVEL_ALL,
    PairingState, RadioEndpoint, ReactionDto, ReactionStatus, RemoteNodeSessionDto, RoomMessageDto,
    RoomMessageStatus, WifiEndpoint, deserialize_message_dto_with_scope,
};
use crate::backup::serde_codecs::{base64_bytes, finite_ts, opt_finite_ts, uuid_str};
use crate::codec::uuid_v4::UuidBytes;
use crate::store::messages::{
    MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING, compute_searchable_text_override,
};
use mc1_codecs::media::{
    MessageTransport, classify_channel_datagram_for_transport, has_inline_media_text,
};
use mc1_codecs::reactions::{
    is_parsed_non_mco_reaction, is_reaction_text, parse_channel_reaction, parse_dm_reaction,
    parse_mco_reaction,
};
use serde::{Deserialize, Deserializer, Serialize, de::Error as _};
use serde_json::{Map, Value};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum WireConnectionMethodV1V2 {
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

impl WireConnectionMethodV1V2 {
    pub fn into_endpoint(self) -> RadioEndpoint {
        match self {
            Self::Bluetooth {
                display_name,
                peripheral_uuid,
            } => RadioEndpoint::Bluetooth {
                address: BluetoothAddress::CoreBluetoothUuid(peripheral_uuid),
                display_name,
            },
            Self::Wifi {
                display_name,
                host,
                port,
            } => RadioEndpoint::Wifi(WifiEndpoint {
                display_name,
                host,
                port,
            }),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireDeviceV1V2 {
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
    pub connection_methods: Vec<WireConnectionMethodV1V2>,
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

impl WireDeviceV1V2 {
    pub fn into_domain(self) -> DeviceDto {
        DeviceDto {
            advert_location_policy: self.advert_location_policy,
            applied_radio_preset_id: self.applied_radio_preset_id,
            auto_add_config: self.auto_add_config,
            auto_add_max_hops: self.auto_add_max_hops,
            bandwidth: self.bandwidth,
            ble_pin: self.ble_pin,
            build_date: self.build_date,
            client_repeat: self.client_repeat,
            coding_rate: self.coding_rate,
            custom_ocv_array_string: self.custom_ocv_array_string,
            default_flood_scope_name: self.default_flood_scope_name,
            endpoints: self
                .connection_methods
                .into_iter()
                .map(WireConnectionMethodV1V2::into_endpoint)
                .collect(),
            firmware_version: self.firmware_version,
            firmware_version_string: self.firmware_version_string,
            frequency: self.frequency,
            known_regions: self.known_regions,
            last_connected: self.last_connected,
            last_contact_sync: self.last_contact_sync,
            latitude: self.latitude,
            longitude: self.longitude,
            manual_add_contacts: self.manual_add_contacts,
            manufacturer_name: self.manufacturer_name,
            max_channels: self.max_channels,
            max_contacts: self.max_contacts,
            max_tx_power: self.max_tx_power,
            multi_acks: self.multi_acks,
            node_name: self.node_name,
            ocv_preset: self.ocv_preset,
            pairing_state: PairingState::ImportedUnpaired,
            path_hash_mode: self.path_hash_mode,
            pre_repeat_bandwidth: self.pre_repeat_bandwidth,
            pre_repeat_coding_rate: self.pre_repeat_coding_rate,
            pre_repeat_frequency: self.pre_repeat_frequency,
            pre_repeat_spreading_factor: self.pre_repeat_spreading_factor,
            public_key: self.public_key,
            radio_id: self.radio_id,
            spreading_factor: self.spreading_factor,
            telemetry_mode_base: self.telemetry_mode_base,
            telemetry_mode_env: self.telemetry_mode_env,
            telemetry_mode_loc: self.telemetry_mode_loc,
            tx_power: self.tx_power,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireRemoteNodeSessionV1V2 {
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    #[serde(default)]
    pub is_connected: Option<bool>,
    #[serde(default)]
    pub is_favorite: Option<bool>,
    #[serde(default)]
    pub is_pinned: Option<bool>,
    #[serde(default)]
    pub last_battery_millivolts: Option<u16>,
    #[serde(default, with = "opt_finite_ts")]
    pub last_connected_date: Option<f64>,
    #[serde(default, with = "opt_finite_ts")]
    pub last_message_date: Option<f64>,
    #[serde(default)]
    pub last_noise_floor: Option<i16>,
    #[serde(default)]
    pub last_rx_airtime_seconds: Option<u32>,
    pub last_sync_timestamp: u32,
    #[serde(default)]
    pub last_uptime_seconds: Option<u32>,
    #[serde(with = "finite_ts")]
    pub latitude: f64,
    #[serde(with = "finite_ts")]
    pub longitude: f64,
    pub name: String,
    pub neighbor_count: i64,
    #[serde(default)]
    pub notification_level: Option<u8>,
    pub permission_level: u8,
    #[serde(with = "base64_bytes")]
    pub public_key: Vec<u8>,
    #[serde(rename = "radioID", with = "uuid_str")]
    pub radio_id: UuidBytes,
    pub role: u8,
    pub unread_count: i64,
}

impl WireRemoteNodeSessionV1V2 {
    pub fn into_domain<E: serde::de::Error>(self) -> Result<RemoteNodeSessionDto, E> {
        let notification_level = self.notification_level.unwrap_or(NOTIFICATION_LEVEL_ALL);
        if notification_level > NOTIFICATION_LEVEL_ALL {
            return Err(E::custom("invalid NotificationLevel value"));
        }
        if !(2..=4).contains(&self.role) {
            return Err(E::custom("invalid RemoteNodeRole value"));
        }
        if self.permission_level > 2 {
            return Err(E::custom("invalid RoomPermissionLevel value"));
        }
        Ok(RemoteNodeSessionDto {
            has_unread_reminder: false,
            id: self.id,
            is_pinned: self
                .is_pinned
                .unwrap_or_else(|| self.is_favorite.unwrap_or(false)),
            last_battery_millivolts: self.last_battery_millivolts,
            last_connected_date: self.last_connected_date,
            last_message_date: self.last_message_date,
            last_noise_floor: self.last_noise_floor,
            last_read_watermark: None,
            last_rx_airtime_seconds: self.last_rx_airtime_seconds,
            last_sync_timestamp: self.last_sync_timestamp,
            last_uptime_seconds: self.last_uptime_seconds,
            latitude: self.latitude,
            longitude: self.longitude,
            name: self.name,
            neighbor_count: self.neighbor_count,
            notification_level,
            permission_level: self.permission_level,
            public_key: self.public_key,
            radio_id: self.radio_id,
            role: self.role,
            unread_count: self.unread_count,
        })
    }
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) enum StagedDeviceWire {
    V1V2(DeviceDto),
    V3(DeviceDto),
}

impl StagedDeviceWire {
    pub(crate) fn as_device(&self) -> &DeviceDto {
        match self {
            Self::V1V2(d) | Self::V3(d) => d,
        }
    }

    pub(crate) const fn is_v1_v2(&self) -> bool {
        matches!(self, Self::V1V2(_))
    }
}

impl<'de> Deserialize<'de> for StagedDeviceWire {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let map = Map::<String, Value>::deserialize(d)?;
        let has_legacy = map.contains_key("id")
            || map.contains_key("isActive")
            || map.contains_key("connectionMethods");
        let has_v3 = map.contains_key("endpoints") || map.contains_key("pairingState");
        if has_legacy && has_v3 {
            return Err(D::Error::custom(
                "mixed v1/v2 and v3 device fields in backup",
            ));
        }
        if has_legacy {
            let wire: WireDeviceV1V2 =
                serde_json::from_value(Value::Object(map)).map_err(D::Error::custom)?;
            Ok(Self::V1V2(wire.into_domain()))
        } else {
            let dto: DeviceDto =
                serde_json::from_value(Value::Object(map)).map_err(D::Error::custom)?;
            Ok(Self::V3(dto))
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) struct StagedSessionWire {
    pub(crate) dto: RemoteNodeSessionDto,
    pub(crate) saw_legacy_fields: bool,
}

impl<'de> Deserialize<'de> for StagedSessionWire {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let map = Map::<String, Value>::deserialize(d)?;
        let saw_legacy_fields = map.contains_key("isConnected") || map.contains_key("isFavorite");
        if saw_legacy_fields {
            let wire: WireRemoteNodeSessionV1V2 =
                serde_json::from_value(Value::Object(map)).map_err(D::Error::custom)?;
            Ok(Self {
                dto: wire.into_domain::<D::Error>()?,
                saw_legacy_fields: true,
            })
        } else {
            let dto: RemoteNodeSessionDto =
                serde_json::from_value(Value::Object(map)).map_err(D::Error::custom)?;
            Ok(Self {
                dto,
                saw_legacy_fields: false,
            })
        }
    }
}

fn deserialize_null_default<'de, D, T>(d: D) -> Result<T, D::Error>
where
    D: Deserializer<'de>,
    T: Default + Deserialize<'de>,
{
    Ok(Option::<T>::deserialize(d)?.unwrap_or_default())
}

#[derive(Debug, Clone, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireChannelV1V2 {
    #[serde(default)]
    pub flood_scope_mode_raw_value: Option<String>,
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    pub index: u8,
    pub is_enabled: bool,
    #[serde(default)]
    pub is_favorite: Option<bool>,
    #[serde(default)]
    pub is_pinned: Option<bool>,
    #[serde(default)]
    pub kind: Option<ChannelKind>,
    #[serde(default, with = "opt_finite_ts")]
    pub last_message_date: Option<f64>,
    pub name: String,
    #[serde(default)]
    pub notification_level: Option<u8>,
    #[serde(rename = "radioID", with = "uuid_str")]
    pub radio_id: UuidBytes,
    #[serde(default)]
    pub region_scope: Option<String>,
    #[serde(with = "base64_bytes")]
    pub secret: Vec<u8>,
    pub unread_count: i64,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub unread_mention_count: i64,
}

impl WireChannelV1V2 {
    pub fn into_domain<E: serde::de::Error>(self) -> Result<(ChannelDto, u8), E> {
        let notification_level = self.notification_level.unwrap_or(NOTIFICATION_LEVEL_ALL);
        if notification_level > NOTIFICATION_LEVEL_ALL {
            return Err(E::custom("invalid NotificationLevel value"));
        }
        let flood_scope_mode_raw_value = self.flood_scope_mode_raw_value.unwrap_or_else(|| {
            if self.region_scope.is_some() {
                "specific"
            } else {
                "inherit"
            }
            .to_owned()
        });
        let kind = self
            .kind
            .unwrap_or_else(|| ChannelKind::classify(&self.name, &self.secret));
        let dto = ChannelDto {
            flood_scope_mode_raw_value,
            has_unread_reminder: false,
            id: self.id,
            is_enabled: self.is_enabled,
            is_pinned: self
                .is_pinned
                .unwrap_or_else(|| self.is_favorite.unwrap_or(false)),
            kind,
            last_message_date: self.last_message_date,
            last_read_watermark: None,
            name: self.name,
            notification_level,
            radio_id: self.radio_id,
            region_scope: self.region_scope,
            secret: self.secret,
            slot_index: None,
            unread_count: self.unread_count,
            unread_mention_count: self.unread_mention_count,
        };
        Ok((dto, self.index))
    }
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) struct StagedChannelWire {
    pub(crate) dto: ChannelDto,
    pub(crate) legacy_channel_index: Option<u8>,
    pub(crate) saw_v1_v2: bool,
}

impl<'de> Deserialize<'de> for StagedChannelWire {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let map = Map::<String, Value>::deserialize(d)?;
        let saw_v1_v2 = map.contains_key("index") || map.contains_key("isFavorite");
        if saw_v1_v2 {
            let wire: WireChannelV1V2 =
                serde_json::from_value(Value::Object(map)).map_err(D::Error::custom)?;
            let (dto, idx) = wire.into_domain::<D::Error>()?;
            Ok(Self {
                dto,
                legacy_channel_index: Some(idx),
                saw_v1_v2: true,
            })
        } else {
            let dto: ChannelDto =
                serde_json::from_value(Value::Object(map)).map_err(D::Error::custom)?;
            Ok(Self {
                dto,
                legacy_channel_index: None,
                saw_v1_v2: false,
            })
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) struct StagedMessageWire {
    pub(crate) dto: MessageDto,
    pub(crate) legacy_channel_index: Option<u8>,
    pub(crate) legacy_is_read: Option<bool>,
    pub(crate) saw_v1_v2: bool,
    pub(crate) saw_v3_message: bool,
    pub(crate) saw_explicit_has_wire_send_time: bool,
}

impl<'de> Deserialize<'de> for StagedMessageWire {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let mut map = Map::<String, Value>::deserialize(d)?;
        let has_legacy_ch = map.contains_key("channelIndex");
        let has_v3_ch = map.contains_key("channelID");
        let saw_explicit_has_wire_send_time = map.contains_key("hasWireSendTime");
        if has_legacy_ch && has_v3_ch {
            return Err(D::Error::custom(
                "mixed v1/v2 channelIndex and v3 channelID in backup message",
            ));
        }
        let legacy_channel_index = if let Some(raw_idx) = map.remove("channelIndex") {
            serde_json::from_value::<Option<u8>>(raw_idx).map_err(D::Error::custom)?
        } else {
            None
        };
        let legacy_is_read = if let Some(raw_read) = map.remove("isRead") {
            serde_json::from_value::<Option<bool>>(raw_read).map_err(D::Error::custom)?
        } else {
            None
        };
        let legacy_deduplication_key = if let Some(raw_dk) = map.remove("deduplicationKey") {
            serde_json::from_value::<Option<String>>(raw_dk).map_err(D::Error::custom)?
        } else {
            None
        };
        let has_channel_scope =
            map.get("channelID").is_some_and(|v| !v.is_null()) || legacy_channel_index.is_some();
        let (saw_legacy_status, saw_v3_status) = match map.get("status") {
            Some(Value::Number(num)) => {
                let raw_status = num
                    .as_i64()
                    .ok_or_else(|| D::Error::custom("invalid MessageStatus"))?;
                let direction = map
                    .get("direction")
                    .and_then(Value::as_i64)
                    .ok_or_else(|| D::Error::custom("invalid MessageDirection"))?;
                let upcast =
                    MessageStatus::from_legacy_i64(direction, has_channel_scope, raw_status)
                        .ok_or_else(|| D::Error::custom("invalid MessageStatus"))?;
                map.insert(
                    "status".to_owned(),
                    serde_json::to_value(upcast).map_err(D::Error::custom)?,
                );
                (true, false)
            }
            Some(_) => (false, true),
            None => (false, false),
        };
        let mut dto =
            deserialize_message_dto_with_scope(Value::Object(map), legacy_channel_index.is_some())
                .map_err(D::Error::custom)?;
        dto.deduplication_key = legacy_deduplication_key;
        Ok(Self {
            dto,
            legacy_channel_index,
            legacy_is_read,
            saw_v1_v2: has_legacy_ch || legacy_is_read.is_some() || saw_legacy_status,
            saw_v3_message: has_v3_ch || saw_v3_status,
            saw_explicit_has_wire_send_time,
        })
    }
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) struct StagedRoomMessageWire {
    pub(crate) dto: RoomMessageDto,
    pub(crate) saw_v1_v2: bool,
    pub(crate) saw_v3: bool,
}

impl<'de> Deserialize<'de> for StagedRoomMessageWire {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let mut map = Map::<String, Value>::deserialize(d)?;
        let has_legacy = map.contains_key("statusRawValue");
        let has_v3 = map.contains_key("status");
        if has_legacy && has_v3 {
            return Err(D::Error::custom(
                "mixed v1/v2 statusRawValue and v3 status in backup room message",
            ));
        }
        let (saw_v1_v2, saw_v3) = if let Some(raw_val) = map.remove("statusRawValue") {
            let raw_status: i64 = serde_json::from_value(raw_val).map_err(D::Error::custom)?;
            let is_from_self = map
                .get("isFromSelf")
                .and_then(Value::as_bool)
                .ok_or_else(|| D::Error::custom("missing or invalid isFromSelf"))?;
            let upcast = RoomMessageStatus::from_legacy_i64(is_from_self, raw_status)
                .ok_or_else(|| D::Error::custom("invalid RoomMessageStatus"))?;
            map.insert(
                "status".to_owned(),
                serde_json::to_value(upcast).map_err(D::Error::custom)?,
            );
            (true, false)
        } else {
            (false, has_v3)
        };
        let dto: RoomMessageDto =
            serde_json::from_value(Value::Object(map)).map_err(D::Error::custom)?;
        Ok(Self {
            dto,
            saw_v1_v2,
            saw_v3,
        })
    }
}

pub(crate) struct UpcastMessageMedia {
    pub(crate) payload_kind: MessagePayloadKind,
    pub(crate) media_blob: Option<Vec<u8>>,
    pub(crate) has_wire_send_time: bool,
    pub(crate) has_inline_media: bool,
    pub(crate) searchable_override: Option<String>,
}

#[allow(clippy::too_many_arguments)]
pub(crate) fn upcast_legacy_media_fields(
    transport: MessageTransport,
    existing_payload_kind: MessagePayloadKind,
    existing_media_blob: Option<&[u8]>,
    existing_has_wire_send_time: bool,
    explicit_has_wire_send_time: bool,
    text: &str,
    effective_ts: u32,
    sender_timestamp: Option<u32>,
    sender_node_name: Option<&str>,
) -> UpcastMessageMedia {
    let payload_kind = if existing_payload_kind != MessagePayloadKind::Text {
        existing_payload_kind
    } else {
        MessagePayloadKind::from_transport(transport)
    };
    let media_blob = if let Some(blob) = existing_media_blob {
        Some(blob.to_vec())
    } else if payload_kind != MessagePayloadKind::Text {
        classify_channel_datagram_for_transport(
            payload_kind.to_transport(),
            text,
            effective_ts,
            sender_timestamp,
            sender_node_name,
        )
        .map(|(_, bytes)| bytes)
    } else {
        None
    };
    let has_wire_send_time = match payload_kind {
        MessagePayloadKind::McoImage => false,
        MessagePayloadKind::MeshSeq => {
            if explicit_has_wire_send_time {
                existing_has_wire_send_time
            } else {
                sender_timestamp.unwrap_or(effective_ts) != 0
            }
        }
        MessagePayloadKind::Text => existing_has_wire_send_time,
    };
    let has_inline_media = payload_kind == MessagePayloadKind::Text && has_inline_media_text(text);
    let searchable_override = compute_searchable_text_override(payload_kind, text);
    UpcastMessageMedia {
        payload_kind,
        media_blob,
        has_wire_send_time,
        has_inline_media,
        searchable_override,
    }
}

pub(crate) fn is_legacy_reaction_carrier(
    has_target: bool,
    text: &str,
    direction: i64,
    status: MessageStatus,
    is_dm: bool,
) -> bool {
    if has_target {
        return true;
    }
    if direction == MESSAGE_DIRECTION_OUTGOING {
        return !status.is_failed() && is_parsed_non_mco_reaction(text, is_dm);
    }
    is_reaction_text(text, is_dm)
}

pub(crate) fn parse_legacy_reaction_carrier_text(
    text: &str,
    is_dm: bool,
) -> Option<(String, String)> {
    if is_dm {
        if let Some(parsed) = parse_dm_reaction(text) {
            return Some((parsed.emoji, parsed.message_hash));
        }
    } else if let Some(parsed) = parse_channel_reaction(text) {
        return Some((parsed.emoji, parsed.message_hash));
    }
    if let Some(parsed) = parse_mco_reaction(text) {
        return Some((parsed.emoji, parsed.dart_hash));
    }
    if let Some((hash, emoji)) = text
        .strip_prefix("r:")
        .and_then(|rest| rest.split_once(':'))
        && !hash.is_empty()
        && !emoji.is_empty()
    {
        return Some((emoji.to_owned(), hash.to_owned()));
    }
    let trimmed = text.trim();
    (!trimmed.is_empty()).then(|| (trimmed.to_owned(), String::new()))
}

pub(crate) fn map_legacy_carrier_status(
    direction: i64,
    status: MessageStatus,
    failure_seen: bool,
) -> (ReactionStatus, bool) {
    if direction == MESSAGE_DIRECTION_INCOMING {
        return (ReactionStatus::Incoming, false);
    }
    match status {
        MessageStatus::Received => (ReactionStatus::Incoming, false),
        MessageStatus::DmOutgoing(DmDeliveryStatus::Pending)
        | MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Pending) => {
            (ReactionStatus::OutgoingPending, false)
        }
        MessageStatus::DmOutgoing(DmDeliveryStatus::Sent)
        | MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent) => {
            (ReactionStatus::OutgoingSent, false)
        }
        MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered) => {
            (ReactionStatus::OutgoingDelivered, false)
        }
        MessageStatus::DmOutgoing(DmDeliveryStatus::Failed)
        | MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Failed) => {
            (ReactionStatus::OutgoingFailed, failure_seen)
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) struct StagedReactionWire {
    pub(crate) dto: ReactionDto,
    pub(crate) legacy_channel_index: Option<u8>,
    pub(crate) saw_v1_v2: bool,
}

impl<'de> Deserialize<'de> for StagedReactionWire {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let mut map = Map::<String, Value>::deserialize(d)?;
        let has_legacy = map.contains_key("channelIndex");
        let legacy_channel_index = if let Some(raw_idx) = map.remove("channelIndex") {
            serde_json::from_value::<Option<u8>>(raw_idx).map_err(D::Error::custom)?
        } else {
            None
        };
        let dto: ReactionDto =
            serde_json::from_value(Value::Object(map)).map_err(D::Error::custom)?;
        Ok(Self {
            dto,
            legacy_channel_index,
            saw_v1_v2: has_legacy,
        })
    }
}
