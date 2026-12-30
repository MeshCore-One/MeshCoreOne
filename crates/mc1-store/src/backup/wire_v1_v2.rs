use crate::backup::dto::{
    BackupManifest, BluetoothAddress, BroadcastDeliveryStatus, ChannelDto, ChannelKind, DeviceDto,
    DmDeliveryStatus, FloodScope, LppSensorType, MessageDto, MessagePayloadKind, MessageStatus,
    NOTIFICATION_LEVEL_ALL, NeighborSnapshotEntryDto, NodeStatusSnapshotDto, PairingState,
    RadioEndpoint, ReactionDto, ReactionStatus, RemoteAdminTargetDto, RoomMembershipDto,
    RoomMessageDto, RoomMessageStatus, RoomPostAuthor, SavedTracePathDto, SnapshotSampleKind,
    TelemetrySnapshotEntryDto, TraceHashWidth, TracePathRunDto, WifiEndpoint,
    deserialize_message_dto_with_scope,
};
use crate::backup::preferences::{
    BackupUserDefaultsDto, PresetLocation, TranslationTargetPreference,
};
use crate::backup::serde_codecs::{
    base64_bytes, finite_ts, opt_finite_ts, opt_uuid_str, secs_f64_to_ms_clamped, uuid_str,
};
use crate::codec::uuid_v4::UuidBytes;
use crate::store::diagnostics::telemetry_battery_millivolts;
use crate::store::messages::{
    MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING, compute_searchable_text_override,
};
use crate::store::rooms::{REMOTE_NODE_ROLE_ROOM_SERVER, ROOM_PERMISSION_ADMIN};
use mc1_codecs::media::{
    MessageTransport, classify_channel_datagram_for_transport, has_inline_media_text,
};
use mc1_codecs::reactions::{
    is_parsed_non_mco_reaction, is_reaction_text, parse_channel_reaction, parse_dm_reaction,
    parse_mco_reaction,
};
use serde::{Deserialize, Deserializer, Serialize, de::Error as _};
use serde_json::{Map, Value};
use sha2::{Digest, Sha256};
use std::collections::HashMap;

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
            config_updated_at_ms: 0,
            custom_ocv_array_string: self.custom_ocv_array_string,
            default_flood_scope_name: FloodScope::normalize_default_scope_name(
                self.default_flood_scope_name.as_deref(),
            ),
            endpoints: self
                .connection_methods
                .into_iter()
                .map(WireConnectionMethodV1V2::into_endpoint)
                .collect(),
            firmware_version: self.firmware_version,
            firmware_version_string: self.firmware_version_string,
            frequency: self.frequency,
            known_regions: self.known_regions,
            last_connected_ms: secs_f64_to_ms_clamped(self.last_connected),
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
            user_updated_at_ms: 0,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireManifestV1V2 {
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

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum StagedManifestWire {
    V1V2 {
        manifest: BackupManifest,
        remote_node_session_count: u64,
    },
    V3(BackupManifest),
}

impl<'de> Deserialize<'de> for StagedManifestWire {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let map = Map::<String, Value>::deserialize(d)?;
        let has_v1_v2 = map.contains_key("remoteNodeSessionCount");
        let has_v3 =
            map.contains_key("roomMembershipCount") || map.contains_key("remoteAdminTargetCount");
        if has_v1_v2 && has_v3 {
            return Err(D::Error::custom(
                "mixed v1/v2 and v3 manifest fields in backup",
            ));
        }
        if has_v1_v2 {
            let wire: WireManifestV1V2 =
                serde_json::from_value(Value::Object(map)).map_err(D::Error::custom)?;
            Ok(Self::V1V2 {
                manifest: BackupManifest {
                    blocked_channel_sender_count: wire.blocked_channel_sender_count,
                    channel_count: wire.channel_count,
                    contact_count: wire.contact_count,
                    device_count: wire.device_count,
                    discovered_node_count: wire.discovered_node_count,
                    message_count: wire.message_count,
                    message_repeat_count: wire.message_repeat_count,
                    node_status_snapshot_count: wire.node_status_snapshot_count,
                    reaction_count: wire.reaction_count,
                    remote_admin_target_count: 0,
                    room_membership_count: 0,
                    room_message_count: wire.room_message_count,
                    saved_trace_path_count: wire.saved_trace_path_count,
                },
                remote_node_session_count: wire.remote_node_session_count,
            })
        } else {
            let manifest: BackupManifest =
                serde_json::from_value(Value::Object(map)).map_err(D::Error::custom)?;
            Ok(Self::V3(manifest))
        }
    }
}

pub(crate) fn derive_room_admin_target_id(original_session_id: UuidBytes) -> UuidBytes {
    let mut hasher = Sha256::new();
    hasher.update(b"mc1-room-admin-target-split-v1:");
    hasher.update(original_session_id);
    let digest = hasher.finalize();
    let mut out = [0u8; 16];
    out.copy_from_slice(&digest[..16]);
    out[6] = (out[6] & 0x0F) | 0x50;
    out[8] = (out[8] & 0x3F) | 0x80;
    out
}

#[derive(Debug, Clone, PartialEq)]
pub struct UpcastRemoteNodeSessionV1V2 {
    pub room_membership: Option<RoomMembershipDto>,
    pub remote_admin_target: Option<RemoteAdminTargetDto>,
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
    pub fn into_domain<E: serde::de::Error>(self) -> Result<UpcastRemoteNodeSessionV1V2, E> {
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
        let is_pinned = self
            .is_pinned
            .unwrap_or_else(|| self.is_favorite.unwrap_or(false));
        let last_connected_ms = self.last_connected_date.map(secs_f64_to_ms_clamped);
        let last_message_date_ms = self.last_message_date.map(secs_f64_to_ms_clamped);
        if self.role == REMOTE_NODE_ROLE_ROOM_SERVER {
            let room_membership = RoomMembershipDto {
                has_unread_reminder: false,
                id: self.id,
                is_pinned,
                last_connected_ms,
                last_message_date_ms,
                last_read_message_id: None,
                last_read_sort_date_ms: None,
                last_sync_timestamp: 0,
                latitude: self.latitude,
                longitude: self.longitude,
                name: self.name.clone(),
                notification_level,
                permission_level: self.permission_level,
                public_key: self.public_key.clone(),
                radio_id: self.radio_id,
                unread_count: self.unread_count,
                user_updated_at_ms: 0,
            };
            let remote_admin_target =
                (self.permission_level == ROOM_PERMISSION_ADMIN).then(|| RemoteAdminTargetDto {
                    id: derive_room_admin_target_id(self.id),
                    last_connected_ms,
                    latitude: self.latitude,
                    longitude: self.longitude,
                    name: self.name,
                    permission_level: self.permission_level,
                    public_key: self.public_key,
                    radio_id: self.radio_id,
                    role: self.role,
                    updated_at_ms: 0,
                });
            Ok(UpcastRemoteNodeSessionV1V2 {
                room_membership: Some(room_membership),
                remote_admin_target,
            })
        } else {
            Ok(UpcastRemoteNodeSessionV1V2 {
                room_membership: None,
                remote_admin_target: Some(RemoteAdminTargetDto {
                    id: self.id,
                    last_connected_ms,
                    latitude: self.latitude,
                    longitude: self.longitude,
                    name: self.name,
                    permission_level: self.permission_level,
                    public_key: self.public_key,
                    radio_id: self.radio_id,
                    role: self.role,
                    updated_at_ms: 0,
                }),
            })
        }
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
pub(crate) struct StagedV1V2SessionWire {
    pub(crate) upcast: UpcastRemoteNodeSessionV1V2,
}

impl<'de> Deserialize<'de> for StagedV1V2SessionWire {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let wire = WireRemoteNodeSessionV1V2::deserialize(d)?;
        Ok(Self {
            upcast: wire.into_domain::<D::Error>()?,
        })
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
        let flood_scope = FloodScope::from_legacy(
            self.flood_scope_mode_raw_value.as_deref(),
            self.region_scope.as_deref(),
        );
        let kind = self
            .kind
            .unwrap_or_else(|| ChannelKind::classify(&self.name, &self.secret));
        let dto = ChannelDto {
            flood_scope,
            has_unread_reminder: false,
            id: self.id,
            is_pinned: self
                .is_pinned
                .unwrap_or_else(|| self.is_favorite.unwrap_or(false)),
            kind,
            last_message_date_ms: self.last_message_date.map(secs_f64_to_ms_clamped),
            last_read_message_id: None,
            last_read_sort_date_ms: None,
            name: self.name,
            notification_level,
            radio_id: self.radio_id,
            secret: self.secret,
            slot_index: None,
            unread_count: self.unread_count,
            unread_mention_count: self.unread_mention_count,
            user_updated_at_ms: 0,
        };
        Ok((dto, self.index))
    }
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) struct StagedChannelWire {
    pub(crate) dto: ChannelDto,
    pub(crate) is_enabled: bool,
    pub(crate) legacy_channel_index: Option<u8>,
    pub(crate) saw_v1_v2: bool,
}

impl<'de> Deserialize<'de> for StagedChannelWire {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let map = Map::<String, Value>::deserialize(d)?;
        let saw_v1_v2 = map.contains_key("index")
            || map.contains_key("isFavorite")
            || map.contains_key("floodScopeModeRawValue")
            || map.contains_key("regionScope");
        let saw_v3 = map.contains_key("floodScope");
        if saw_v1_v2 && saw_v3 {
            return Err(D::Error::custom(
                "mixed v1/v2 and v3 fields in backup channel",
            ));
        }
        if saw_v1_v2 {
            let wire: WireChannelV1V2 =
                serde_json::from_value(Value::Object(map)).map_err(D::Error::custom)?;
            let is_enabled = wire.is_enabled;
            let (dto, idx) = wire.into_domain::<D::Error>()?;
            Ok(Self {
                dto,
                is_enabled,
                legacy_channel_index: Some(idx),
                saw_v1_v2: true,
            })
        } else {
            let is_enabled = map
                .get("isEnabled")
                .and_then(Value::as_bool)
                .unwrap_or(true);
            let dto: ChannelDto =
                serde_json::from_value(Value::Object(map)).map_err(D::Error::custom)?;
            Ok(Self {
                dto,
                is_enabled,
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
    pub(crate) reaction_target_message_id: Option<UuidBytes>,
    pub(crate) reaction_sender_name: Option<String>,
    pub(crate) saw_v1_v2: bool,
    pub(crate) saw_v3_message: bool,
    pub(crate) saw_explicit_has_wire_send_time: bool,
}

#[derive(Deserialize)]
struct OptUuidField(#[serde(with = "opt_uuid_str")] Option<UuidBytes>);

impl<'de> Deserialize<'de> for StagedMessageWire {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let mut map = Map::<String, Value>::deserialize(d)?;
        let has_legacy_ch = map.contains_key("channelIndex");
        let has_v3_ch = map.contains_key("channelID");
        let saw_explicit_has_wire_send_time = map.contains_key("hasWireSendTime");
        let has_legacy_reaction_target = map.contains_key("reactionTargetMessageID");
        let has_legacy_reaction_sender = map.contains_key("reactionSenderName");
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
        let reaction_target_message_id =
            if let Some(raw_tid) = map.remove("reactionTargetMessageID") {
                serde_json::from_value::<OptUuidField>(raw_tid)
                    .map_err(D::Error::custom)?
                    .0
            } else {
                None
            };
        let reaction_sender_name = if let Some(raw_sender) = map.remove("reactionSenderName") {
            serde_json::from_value::<Option<String>>(raw_sender).map_err(D::Error::custom)?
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
            reaction_target_message_id,
            reaction_sender_name,
            saw_v1_v2: has_legacy_ch
                || legacy_is_read.is_some()
                || saw_legacy_status
                || has_legacy_reaction_target
                || has_legacy_reaction_sender,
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

#[derive(Deserialize)]
struct Base64BytesField(#[serde(with = "base64_bytes")] Vec<u8>);

pub fn upcast_legacy_room_post_author(is_from_self: bool, raw_prefix: &[u8]) -> RoomPostAuthor {
    if is_from_self {
        RoomPostAuthor::SelfLocal
    } else if raw_prefix.len() >= 4 {
        let prefix = [raw_prefix[0], raw_prefix[1], raw_prefix[2], raw_prefix[3]];
        if prefix == [0; 4] {
            RoomPostAuthor::Remote { prefix: None }
        } else {
            RoomPostAuthor::Remote {
                prefix: Some(prefix),
            }
        }
    } else {
        RoomPostAuthor::Remote { prefix: None }
    }
}

impl<'de> Deserialize<'de> for StagedRoomMessageWire {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let mut map = Map::<String, Value>::deserialize(d)?;
        let has_legacy = map.contains_key("statusRawValue")
            || map.contains_key("sessionID")
            || map.contains_key("isFromSelf")
            || map.contains_key("authorKeyPrefix");
        let has_v3 = map.contains_key("status")
            || map.contains_key("roomMembershipID")
            || map.contains_key("author");
        if has_legacy && has_v3 {
            return Err(D::Error::custom(
                "mixed v1/v2 and v3 room message fields in backup",
            ));
        }
        let (saw_v1_v2, saw_v3) = if has_legacy {
            let session_id_val = map
                .remove("sessionID")
                .ok_or_else(|| D::Error::custom("missing sessionID in legacy room message"))?;
            map.insert("roomMembershipID".to_owned(), session_id_val);
            let is_from_self = map
                .remove("isFromSelf")
                .and_then(|v| v.as_bool())
                .ok_or_else(|| D::Error::custom("missing or invalid isFromSelf"))?;
            let raw_prefix_val = map.remove("authorKeyPrefix").ok_or_else(|| {
                D::Error::custom("missing authorKeyPrefix in legacy room message")
            })?;
            let raw_prefix = serde_json::from_value::<Base64BytesField>(raw_prefix_val)
                .map_err(D::Error::custom)?
                .0;
            let raw_status_val = map
                .remove("statusRawValue")
                .ok_or_else(|| D::Error::custom("missing statusRawValue in legacy room message"))?;
            let raw_status: i64 =
                serde_json::from_value(raw_status_val).map_err(D::Error::custom)?;
            let upcast_status = RoomMessageStatus::from_legacy_i64(is_from_self, raw_status)
                .ok_or_else(|| D::Error::custom("invalid RoomMessageStatus"))?;
            map.insert(
                "status".to_owned(),
                serde_json::to_value(upcast_status).map_err(D::Error::custom)?,
            );
            let author = upcast_legacy_room_post_author(is_from_self, &raw_prefix);
            if author.is_self() {
                map.remove("authorName");
            }
            map.insert(
                "author".to_owned(),
                serde_json::to_value(author).map_err(D::Error::custom)?,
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

pub fn parse_legacy_lpp_sensor_type(raw: &str) -> Option<(LppSensorType, bool)> {
    let normalized = raw.trim().to_ascii_lowercase();
    match normalized.as_str() {
        "digital input" | "digital_input" | "digitalinput" => {
            Some((LppSensorType::DigitalInput, false))
        }
        "digital output" | "digital_output" | "digitaloutput" => {
            Some((LppSensorType::DigitalOutput, false))
        }
        "analog input" | "analog_input" | "analoginput" => {
            Some((LppSensorType::AnalogInput, false))
        }
        "analog output" | "analog_output" | "analogoutput" => {
            Some((LppSensorType::AnalogOutput, false))
        }
        "sensor" | "generic sensor" | "generic_sensor" | "genericsensor" => {
            Some((LppSensorType::GenericSensor, false))
        }
        "illuminance" => Some((LppSensorType::Illuminance, false)),
        "presence" => Some((LppSensorType::Presence, false)),
        "temperature" => Some((LppSensorType::Temperature, false)),
        "temperature-mcu" | "mcu temperature" | "mcu_temperature" | "mcutemperature" => {
            Some((LppSensorType::Temperature, true))
        }
        "humidity" => Some((LppSensorType::Humidity, false)),
        "accelerometer" => Some((LppSensorType::Accelerometer, false)),
        "pressure" | "barometer" => Some((LppSensorType::Barometer, false)),
        "voltage" => Some((LppSensorType::Voltage, false)),
        "current" => Some((LppSensorType::Current, false)),
        "frequency" => Some((LppSensorType::Frequency, false)),
        "percentage" => Some((LppSensorType::Percentage, false)),
        "altitude" => Some((LppSensorType::Altitude, false)),
        "load" => Some((LppSensorType::Load, false)),
        "concentration" => Some((LppSensorType::Concentration, false)),
        "power" => Some((LppSensorType::Power, false)),
        "distance" => Some((LppSensorType::Distance, false)),
        "energy" => Some((LppSensorType::Energy, false)),
        "direction" => Some((LppSensorType::Direction, false)),
        "time" | "unix time" | "unix_time" | "unixtime" => Some((LppSensorType::UnixTime, false)),
        "gyrometer" => Some((LppSensorType::Gyrometer, false)),
        "colour" | "color" => Some((LppSensorType::Colour, false)),
        "gps" => Some((LppSensorType::Gps, false)),
        "switch" | "switch value" | "switch_value" | "switchvalue" => {
            Some((LppSensorType::SwitchValue, false))
        }
        "polyline" => Some((LppSensorType::Polyline, false)),
        _ => None,
    }
}

pub(crate) fn derive_split_snapshot_id(
    original_id: UuidBytes,
    kind: SnapshotSampleKind,
) -> UuidBytes {
    let mut hasher = Sha256::new();
    hasher.update(b"mc1-snapshot-modality-split-v1:");
    hasher.update(original_id);
    hasher.update(kind.as_sql_str().as_bytes());
    let digest = hasher.finalize();
    let mut out = [0u8; 16];
    out.copy_from_slice(&digest[..16]);
    out[6] = (out[6] & 0x0F) | 0x50;
    out[8] = (out[8] & 0x3F) | 0x80;
    out
}

#[derive(Debug, Clone, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireTelemetrySnapshotEntryV1V2 {
    pub channel: i64,
    #[serde(rename = "type")]
    pub entry_type: String,
    #[serde(with = "finite_ts")]
    pub value: f64,
}

pub fn upcast_legacy_telemetry_entries(
    entries: &[WireTelemetrySnapshotEntryV1V2],
) -> Vec<TelemetrySnapshotEntryDto> {
    let mut temp_count_by_channel: HashMap<i64, usize> = HashMap::new();
    let mut out = Vec::with_capacity(entries.len());
    for entry in entries {
        let Some((sensor_type, explicit_mcu)) = parse_legacy_lpp_sensor_type(&entry.entry_type)
        else {
            continue;
        };
        let is_mcu_temperature = if sensor_type == LppSensorType::Temperature {
            let count = temp_count_by_channel.entry(entry.channel).or_insert(0);
            let is_mcu = explicit_mcu || *count > 0;
            *count += 1;
            is_mcu
        } else {
            false
        };
        out.push(TelemetrySnapshotEntryDto {
            channel: entry.channel,
            sensor_type,
            is_mcu_temperature,
            value: entry.value,
        });
    }
    out
}

#[derive(Debug, Clone, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireNodeStatusSnapshotV1V2 {
    #[serde(default, with = "opt_finite_ts")]
    pub altitude: Option<f64>,
    #[serde(default)]
    pub battery_millivolts: Option<u16>,
    #[serde(default)]
    pub direct_duplicates: Option<u32>,
    #[serde(default)]
    pub flood_duplicates: Option<u32>,
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    #[serde(rename = "lastRSSI", default)]
    pub last_rssi: Option<i16>,
    #[serde(rename = "lastSNR", default, with = "opt_finite_ts")]
    pub last_snr: Option<f64>,
    #[serde(default, with = "opt_finite_ts")]
    pub latitude: Option<f64>,
    #[serde(default, with = "opt_finite_ts")]
    pub longitude: Option<f64>,
    #[serde(default)]
    pub neighbor_snapshots: Option<Vec<NeighborSnapshotEntryDto>>,
    #[serde(with = "base64_bytes")]
    pub node_public_key: Vec<u8>,
    #[serde(default)]
    pub noise_floor: Option<i16>,
    #[serde(default)]
    pub packets_received: Option<u32>,
    #[serde(default)]
    pub packets_sent: Option<u32>,
    #[serde(default)]
    pub post_push_count: Option<u16>,
    #[serde(default)]
    pub posted_count: Option<u16>,
    #[serde(default)]
    pub receive_errors: Option<u32>,
    #[serde(default)]
    pub received_direct: Option<u32>,
    #[serde(default)]
    pub received_flood: Option<u32>,
    #[serde(default)]
    pub rx_airtime_seconds: Option<u32>,
    #[serde(rename = "selfRadioID", default, with = "opt_uuid_str")]
    pub self_radio_id: Option<UuidBytes>,
    #[serde(default)]
    pub sent_direct: Option<u32>,
    #[serde(default)]
    pub sent_flood: Option<u32>,
    #[serde(default)]
    pub telemetry_entries: Option<Vec<WireTelemetrySnapshotEntryV1V2>>,
    #[serde(with = "finite_ts")]
    pub timestamp: f64,
    #[serde(default)]
    pub uptime_seconds: Option<u32>,
}

impl WireNodeStatusSnapshotV1V2 {
    fn has_status_fields(&self) -> bool {
        self.battery_millivolts.is_some()
            || self.last_snr.is_some()
            || self.last_rssi.is_some()
            || self.noise_floor.is_some()
            || self.uptime_seconds.is_some()
            || self.rx_airtime_seconds.is_some()
            || self.packets_sent.is_some()
            || self.packets_received.is_some()
            || self.receive_errors.is_some()
            || self.sent_direct.is_some()
            || self.sent_flood.is_some()
            || self.received_direct.is_some()
            || self.received_flood.is_some()
            || self.direct_duplicates.is_some()
            || self.flood_duplicates.is_some()
            || self.posted_count.is_some()
            || self.post_push_count.is_some()
    }

    pub fn into_modality_snapshots(self) -> Vec<NodeStatusSnapshotDto> {
        let mut rows = Vec::new();
        let mut used_primary = false;
        let orig_id = self.id;
        let ts_ms = secs_f64_to_ms_clamped(self.timestamp);
        let pk = self.node_public_key.clone();
        let self_rid = self.self_radio_id;
        let mut alloc_id = |kind: SnapshotSampleKind| {
            if !used_primary {
                used_primary = true;
                orig_id
            } else {
                derive_split_snapshot_id(orig_id, kind)
            }
        };

        if self.has_status_fields() {
            rows.push(NodeStatusSnapshotDto {
                id: alloc_id(SnapshotSampleKind::Status),
                timestamp_ms: ts_ms,
                node_public_key: pk.clone(),
                self_radio_id: self_rid,
                sample_kind: SnapshotSampleKind::Status,
                battery_millivolts: self.battery_millivolts,
                last_snr: self.last_snr,
                last_rssi: self.last_rssi,
                noise_floor: self.noise_floor,
                uptime_seconds: self.uptime_seconds,
                rx_airtime_seconds: self.rx_airtime_seconds,
                packets_sent: self.packets_sent,
                packets_received: self.packets_received,
                receive_errors: self.receive_errors,
                sent_direct: self.sent_direct,
                sent_flood: self.sent_flood,
                received_direct: self.received_direct,
                received_flood: self.received_flood,
                direct_duplicates: self.direct_duplicates,
                flood_duplicates: self.flood_duplicates,
                posted_count: self.posted_count,
                post_push_count: self.post_push_count,
                ..Default::default()
            });
        }

        if let Some(raw_telemetry) = self.telemetry_entries {
            let was_empty = raw_telemetry.is_empty();
            let entries = upcast_legacy_telemetry_entries(&raw_telemetry);
            if was_empty || !entries.is_empty() {
                let battery_millivolts = telemetry_battery_millivolts(Some(&entries));
                rows.push(NodeStatusSnapshotDto {
                    id: alloc_id(SnapshotSampleKind::Telemetry),
                    timestamp_ms: ts_ms,
                    node_public_key: pk.clone(),
                    self_radio_id: self_rid,
                    sample_kind: SnapshotSampleKind::Telemetry,
                    battery_millivolts,
                    telemetry_entries: Some(entries),
                    ..Default::default()
                });
            }
        }

        if let Some(neighbors) = self.neighbor_snapshots {
            rows.push(NodeStatusSnapshotDto {
                id: alloc_id(SnapshotSampleKind::Neighbors),
                timestamp_ms: ts_ms,
                node_public_key: pk.clone(),
                self_radio_id: self_rid,
                sample_kind: SnapshotSampleKind::Neighbors,
                neighbor_snapshots: Some(neighbors),
                ..Default::default()
            });
        }

        if self.latitude.is_some() || self.longitude.is_some() || self.altitude.is_some() {
            rows.push(NodeStatusSnapshotDto {
                id: alloc_id(SnapshotSampleKind::LocationFix),
                timestamp_ms: ts_ms,
                node_public_key: pk.clone(),
                self_radio_id: self_rid,
                sample_kind: SnapshotSampleKind::LocationFix,
                latitude: self.latitude,
                longitude: self.longitude,
                altitude: self.altitude,
                ..Default::default()
            });
        }

        if rows.is_empty() {
            rows.push(NodeStatusSnapshotDto {
                id: orig_id,
                timestamp_ms: ts_ms,
                node_public_key: pk,
                self_radio_id: self_rid,
                sample_kind: SnapshotSampleKind::Status,
                ..Default::default()
            });
        }

        rows
    }
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) struct StagedNodeStatusSnapshotWire {
    pub(crate) rows: Vec<NodeStatusSnapshotDto>,
    pub(crate) saw_v1_v2: bool,
    pub(crate) saw_v3: bool,
}

impl<'de> Deserialize<'de> for StagedNodeStatusSnapshotWire {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let map = Map::<String, Value>::deserialize(d)?;
        let has_sample_kind = map.contains_key("sampleKind");
        let (saw_legacy_tel_key, saw_v3_tel_key) = match map.get("telemetryEntries") {
            Some(Value::Array(items)) => (
                items
                    .iter()
                    .any(|v| v.as_object().is_some_and(|o| o.contains_key("type"))),
                items.iter().any(|v| {
                    v.as_object().is_some_and(|o| {
                        o.contains_key("sensorType") || o.contains_key("isMcuTemperature")
                    })
                }),
            ),
            _ => (false, false),
        };
        if (has_sample_kind && saw_legacy_tel_key) || (!has_sample_kind && saw_v3_tel_key) {
            return Err(D::Error::custom(
                "mixed v1/v2 and v3 fields in backup node status snapshot",
            ));
        }
        if has_sample_kind {
            let mut dto: NodeStatusSnapshotDto =
                serde_json::from_value(Value::Object(map)).map_err(D::Error::custom)?;
            if dto.sample_kind == SnapshotSampleKind::Telemetry && dto.battery_millivolts.is_none()
            {
                dto.battery_millivolts =
                    telemetry_battery_millivolts(dto.telemetry_entries.as_deref());
            }
            Ok(Self {
                rows: vec![dto],
                saw_v1_v2: false,
                saw_v3: true,
            })
        } else {
            let legacy: WireNodeStatusSnapshotV1V2 =
                serde_json::from_value(Value::Object(map)).map_err(D::Error::custom)?;
            Ok(Self {
                rows: legacy.into_modality_snapshots(),
                saw_v1_v2: true,
                saw_v3: false,
            })
        }
    }
}

#[derive(Debug, Clone, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireSavedTracePathV1V2 {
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

impl WireSavedTracePathV1V2 {
    pub fn into_domain<E: serde::de::Error>(self) -> Result<SavedTracePathDto, E> {
        let hash_width = TraceHashWidth::from_i64(self.hash_size)
            .ok_or_else(|| E::custom("invalid trace hashSize"))?;
        Ok(SavedTracePathDto {
            created_at_ms: secs_f64_to_ms_clamped(self.created_date),
            hash_width,
            id: self.id,
            is_auto_return: false,
            name: self.name,
            path_bytes: self.path_bytes,
            radio_id: self.radio_id,
            runs: self.runs,
            updated_at_ms: 0,
        })
    }
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) struct StagedSavedTracePathWire {
    pub(crate) dto: SavedTracePathDto,
    pub(crate) saw_v1_v2: bool,
    pub(crate) saw_v3: bool,
}

impl<'de> Deserialize<'de> for StagedSavedTracePathWire {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let map = Map::<String, Value>::deserialize(d)?;
        let saw_v1_v2 = map.contains_key("hashSize");
        let saw_v3 = map.contains_key("hashWidth") || map.contains_key("isAutoReturn");
        if saw_v1_v2 && saw_v3 {
            return Err(D::Error::custom(
                "mixed v1/v2 and v3 fields in backup savedTracePath",
            ));
        }
        if saw_v1_v2 {
            let legacy: WireSavedTracePathV1V2 =
                serde_json::from_value(Value::Object(map)).map_err(D::Error::custom)?;
            Ok(Self {
                dto: legacy.into_domain::<D::Error>()?,
                saw_v1_v2: true,
                saw_v3: false,
            })
        } else {
            let dto: SavedTracePathDto =
                serde_json::from_value(Value::Object(map)).map_err(D::Error::custom)?;
            Ok(Self {
                dto,
                saw_v1_v2: false,
                saw_v3: true,
            })
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct StagedUserDefaultsWire {
    pub(crate) dto: BackupUserDefaultsDto,
    pub(crate) saw_v1_v2: bool,
    pub(crate) saw_v3: bool,
}

impl<'de> Deserialize<'de> for StagedUserDefaultsWire {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let mut map = Map::<String, Value>::deserialize(d)?;
        let saw_v1_v2 = map.contains_key("regionSelection")
            || map.contains_key("translationTargetLanguage")
            || map.contains_key("useDefaultTranslationApp");
        let saw_v3 =
            map.contains_key("presetLocation") || map.contains_key("translationTargetPreference");
        if saw_v1_v2 && saw_v3 {
            return Err(D::Error::custom(
                "mixed v1/v2 and v3 fields in backup userDefaults",
            ));
        }
        if saw_v1_v2 {
            let preset_location = match map.remove("regionSelection") {
                Some(Value::Null) | None => None,
                Some(v) => {
                    Some(serde_json::from_value::<PresetLocation>(v).map_err(D::Error::custom)?)
                }
            };
            let legacy_lang = match map.remove("translationTargetLanguage") {
                Some(Value::Null) | None => None,
                Some(v) => Some(serde_json::from_value::<String>(v).map_err(D::Error::custom)?),
            };
            let legacy_use_default = match map.remove("useDefaultTranslationApp") {
                Some(Value::Null) | None => None,
                Some(v) => Some(serde_json::from_value::<bool>(v).map_err(D::Error::custom)?),
            };
            let mut dto: BackupUserDefaultsDto =
                serde_json::from_value(Value::Object(map)).map_err(D::Error::custom)?;
            dto.preset_location = preset_location;
            dto.translation_target_preference = TranslationTargetPreference::from_legacy(
                legacy_lang.as_deref(),
                legacy_use_default,
            );
            Ok(Self {
                dto,
                saw_v1_v2: true,
                saw_v3: false,
            })
        } else {
            let dto: BackupUserDefaultsDto =
                serde_json::from_value(Value::Object(map)).map_err(D::Error::custom)?;
            Ok(Self {
                dto,
                saw_v1_v2: false,
                saw_v3,
            })
        }
    }
}
