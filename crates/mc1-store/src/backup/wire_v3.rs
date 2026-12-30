use crate::backup::dto::{
    BackupManifest, ChannelKind, ContactNodeType, DeviceDto, FloodScope, MessagePayloadKind,
    MessageStatus, NOTIFICATION_LEVEL_ALL, NeighborSnapshotEntryDto, PairingState, ReactionStatus,
    RoomMessageStatus, RoomPostAuthor, SnapshotSampleKind, TelemetrySnapshotEntryDto,
    TraceHashWidth, contact_node_type_u8, trace_hash_width_serde,
};
use crate::backup::serde_codecs::{
    base64_bytes, base64_bytes_32, finite_f64_vec, finite_ts, opt_base64_bytes,
    opt_base64_bytes_32, opt_finite_ts, opt_uuid_str, uuid_str,
};
use crate::codec::uuid_v4::UuidBytes;
use crate::error::BackupError;
use crate::store::sync_meta::sha256_bytes;
use crate::text_rules::{TextRuleLookIn, TextRuleMatchKind};
use serde::{Deserialize, Deserializer, Serialize, de::Error as _};

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireManifestV3 {
    pub blocked_channel_sender_count: u64,
    pub channel_count: u64,
    pub contact_count: u64,
    pub device_count: u64,
    pub discovered_node_count: u64,
    pub media_blob_count: u64,
    pub message_count: u64,
    pub message_repeat_count: u64,
    pub node_status_snapshot_count: u64,
    pub radio_channel_slot_count: u64,
    pub radio_key_alias_count: u64,
    pub radio_wifi_endpoint_count: u64,
    pub reaction_count: u64,
    pub remote_admin_target_count: u64,
    pub room_membership_count: u64,
    pub room_message_count: u64,
    pub saved_trace_path_count: u64,
    pub text_rule_count: u64,
    pub user_preference_count: u64,
}

impl WireManifestV3 {
    pub fn into_backup_manifest(self) -> BackupManifest {
        BackupManifest {
            blocked_channel_sender_count: self.blocked_channel_sender_count,
            channel_count: self.channel_count,
            contact_count: self.contact_count,
            device_count: self.device_count,
            discovered_node_count: self.discovered_node_count,
            message_count: self.message_count,
            message_repeat_count: self.message_repeat_count,
            node_status_snapshot_count: self.node_status_snapshot_count,
            reaction_count: self.reaction_count,
            remote_admin_target_count: self.remote_admin_target_count,
            room_membership_count: self.room_membership_count,
            room_message_count: self.room_message_count,
            saved_trace_path_count: self.saved_trace_path_count,
        }
    }

    pub fn from_backup_manifest_and_extras(
        m: &BackupManifest,
        media_blob_count: u64,
        radio_channel_slot_count: u64,
        radio_key_alias_count: u64,
        radio_wifi_endpoint_count: u64,
        text_rule_count: u64,
        user_preference_count: u64,
    ) -> Self {
        Self {
            blocked_channel_sender_count: m.blocked_channel_sender_count,
            channel_count: m.channel_count,
            contact_count: m.contact_count,
            device_count: m.device_count,
            discovered_node_count: m.discovered_node_count,
            media_blob_count,
            message_count: m.message_count,
            message_repeat_count: m.message_repeat_count,
            node_status_snapshot_count: m.node_status_snapshot_count,
            radio_channel_slot_count,
            radio_key_alias_count,
            radio_wifi_endpoint_count,
            reaction_count: m.reaction_count,
            remote_admin_target_count: m.remote_admin_target_count,
            room_membership_count: m.room_membership_count,
            room_message_count: m.room_message_count,
            saved_trace_path_count: m.saved_trace_path_count,
            text_rule_count,
            user_preference_count,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireDeviceV3 {
    pub build_date: String,
    #[serde(default)]
    pub config_updated_at_ms: i64,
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
    #[serde(default)]
    pub known_regions: Vec<String>,
    pub last_connected_ms: i64,
    pub last_contact_sync_secs: u32,
    pub manufacturer_name: String,
    pub max_channels: u8,
    pub max_contacts: u16,
    pub node_name: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub ocv_preset: Option<String>,
    #[serde(with = "base64_bytes")]
    pub public_key: Vec<u8>,
    #[serde(rename = "radioID", with = "uuid_str")]
    pub radio_id: UuidBytes,
    #[serde(default)]
    pub user_updated_at_ms: i64,
}

impl WireDeviceV3 {
    pub fn from_domain(d: &DeviceDto) -> Self {
        Self {
            build_date: d.build_date.clone(),
            config_updated_at_ms: d.config_updated_at_ms,
            custom_ocv_array_string: d.custom_ocv_array_string.clone(),
            default_flood_scope_name: FloodScope::normalize_default_scope_name(
                d.default_flood_scope_name.as_deref(),
            ),
            firmware_version: d.firmware_version,
            firmware_version_string: d.firmware_version_string.clone(),
            known_regions: d.known_regions.clone(),
            last_connected_ms: d.last_connected_ms,
            last_contact_sync_secs: d.last_contact_sync,
            manufacturer_name: d.manufacturer_name.clone(),
            max_channels: d.max_channels,
            max_contacts: d.max_contacts,
            node_name: d.node_name.clone(),
            ocv_preset: d.ocv_preset.clone(),
            public_key: d.public_key.clone(),
            radio_id: d.radio_id,
            user_updated_at_ms: d.user_updated_at_ms,
        }
    }

    pub fn into_domain(self) -> DeviceDto {
        DeviceDto {
            advert_location_policy: 0,
            applied_radio_preset_id: None,
            auto_add_config: 0,
            auto_add_max_hops: 0,
            bandwidth: 250_000,
            ble_pin: 0,
            build_date: self.build_date,
            client_repeat: false,
            coding_rate: 5,
            config_updated_at_ms: self.config_updated_at_ms,
            custom_ocv_array_string: self.custom_ocv_array_string,
            default_flood_scope_name: FloodScope::normalize_default_scope_name(
                self.default_flood_scope_name.as_deref(),
            ),
            endpoints: Vec::new(),
            firmware_version: self.firmware_version,
            firmware_version_string: self.firmware_version_string,
            frequency: 915_000,
            known_regions: self.known_regions,
            last_connected_ms: self.last_connected_ms,
            last_contact_sync: self.last_contact_sync_secs,
            latitude: 0.0,
            longitude: 0.0,
            manual_add_contacts: false,
            manufacturer_name: self.manufacturer_name,
            max_channels: self.max_channels,
            max_contacts: self.max_contacts,
            max_tx_power: 20,
            multi_acks: 2,
            node_name: self.node_name,
            ocv_preset: self.ocv_preset,
            pairing_state: PairingState::ImportedUnpaired,
            path_hash_mode: 0,
            pre_repeat_bandwidth: None,
            pre_repeat_coding_rate: None,
            pre_repeat_frequency: None,
            pre_repeat_spreading_factor: None,
            public_key: self.public_key,
            radio_id: self.radio_id,
            spreading_factor: 10,
            telemetry_mode_base: 2,
            telemetry_mode_env: 0,
            telemetry_mode_loc: 0,
            tx_power: 20,
            user_updated_at_ms: self.user_updated_at_ms,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireRadioKeyAliasV3 {
    #[serde(with = "base64_bytes_32")]
    pub public_key: [u8; 32],
    #[serde(rename = "radioID", with = "uuid_str")]
    pub radio_id: UuidBytes,
    #[serde(default)]
    pub recorded_at_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireRadioWifiEndpointV3 {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub display_name: Option<String>,
    pub host: String,
    #[serde(default)]
    pub host_norm: String,
    pub port: u16,
    #[serde(rename = "radioID", with = "uuid_str")]
    pub radio_id: UuidBytes,
    #[serde(default)]
    pub sort_order: i64,
    #[serde(default)]
    pub updated_at_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireRadioChannelSlotV3 {
    #[serde(rename = "channelID", with = "uuid_str")]
    pub channel_id: UuidBytes,
    #[serde(rename = "radioID", with = "uuid_str")]
    pub radio_id: UuidBytes,
    pub slot_index: u8,
    #[serde(default)]
    pub updated_at_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireMediaBlobV3 {
    pub byte_len: u64,
    pub created_at_ms: i64,
    #[serde(with = "base64_bytes")]
    pub data: Vec<u8>,
    pub media_kind: String,
    #[serde(with = "base64_bytes_32")]
    pub sha256: [u8; 32],
}

impl WireMediaBlobV3 {
    pub fn validate(&self) -> Result<(), BackupError> {
        if !matches!(self.media_kind.as_str(), "mco_image" | "mesh_seq") {
            return Err(BackupError::InvalidFile);
        }
        if self.byte_len != self.data.len() as u64 {
            return Err(BackupError::CorruptedManifest);
        }
        if sha256_bytes(&self.data) != self.sha256 {
            return Err(BackupError::CorruptedManifest);
        }
        Ok(())
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireTextRuleV3 {
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    pub look_in: String,
    pub match_kind: String,
    pub phrase: String,
    pub sort_order: i64,
    #[serde(default)]
    pub updated_at_ms: i64,
}

impl WireTextRuleV3 {
    pub fn validate(&self) -> Result<(), BackupError> {
        if TextRuleLookIn::from_sql_str(&self.look_in).is_none()
            || TextRuleMatchKind::from_sql_str(&self.match_kind).is_none()
        {
            return Err(BackupError::InvalidFile);
        }
        Ok(())
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireUserPreferenceV3 {
    pub key: String,
    #[serde(default)]
    pub updated_at_ms: i64,
    pub value_json: String,
}

impl WireUserPreferenceV3 {
    pub fn validate(&self) -> Result<(), BackupError> {
        if self.key.is_empty() {
            return Err(BackupError::InvalidFile);
        }
        serde_json::from_str::<serde_json::Value>(&self.value_json)
            .map_err(|_| BackupError::InvalidFile)?;
        Ok(())
    }
}

fn validate_text_rules_override<E: serde::de::Error>(val: Option<&str>) -> Result<(), E> {
    if let Some(raw) = val
        && !matches!(raw, "on" | "off")
    {
        return Err(E::custom("invalid textRulesOverride value"));
    }
    Ok(())
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WireContactV3 {
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_base64_bytes"
    )]
    pub avatar_image_data: Option<Vec<u8>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub avatar_updated_at_ms: Option<i64>,
    #[serde(
        rename = "customOCVArrayString",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub custom_ocv_array_string: Option<String>,
    pub flags: u8,
    #[serde(default)]
    pub has_unread_reminder: bool,
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    pub is_blocked: bool,
    pub is_muted: bool,
    #[serde(default)]
    pub is_my_node: bool,
    #[serde(default)]
    pub is_pinned: bool,
    pub last_advert_timestamp: u32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_heard_timestamp: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_message_date_ms: Option<i64>,
    #[serde(
        rename = "lastReadMessageID",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_uuid_str"
    )]
    pub last_read_message_id: Option<UuidBytes>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_read_sort_date_ms: Option<i64>,
    #[serde(with = "finite_ts")]
    pub latitude: f64,
    #[serde(with = "finite_ts")]
    pub longitude: f64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub my_node_firmware_version: Option<String>,
    pub name: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub nickname: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub ocv_preset: Option<String>,
    #[serde(with = "base64_bytes")]
    pub out_path: Vec<u8>,
    pub out_path_length: u8,
    #[serde(with = "base64_bytes")]
    pub public_key: Vec<u8>,
    #[serde(rename = "radioID", with = "uuid_str")]
    pub radio_id: UuidBytes,
    pub rf_last_modified_secs: u32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub text_rules_override: Option<String>,
    #[serde(rename = "typeRawValue", with = "contact_node_type_u8")]
    pub node_type: ContactNodeType,
    pub unread_count: i64,
    #[serde(default)]
    pub unread_mention_count: i64,
    #[serde(default)]
    pub user_updated_at_ms: i64,
}

impl<'de> Deserialize<'de> for WireContactV3 {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Raw {
            #[serde(default, with = "opt_base64_bytes")]
            avatar_image_data: Option<Vec<u8>>,
            #[serde(default)]
            avatar_updated_at_ms: Option<i64>,
            #[serde(rename = "customOCVArrayString", default)]
            custom_ocv_array_string: Option<String>,
            flags: u8,
            #[serde(default)]
            has_unread_reminder: bool,
            #[serde(with = "uuid_str")]
            id: UuidBytes,
            is_blocked: bool,
            is_muted: bool,
            #[serde(default)]
            is_my_node: bool,
            #[serde(default)]
            is_pinned: bool,
            last_advert_timestamp: u32,
            #[serde(default)]
            last_heard_timestamp: Option<u32>,
            #[serde(default)]
            last_message_date_ms: Option<i64>,
            #[serde(rename = "lastReadMessageID", default, with = "opt_uuid_str")]
            last_read_message_id: Option<UuidBytes>,
            #[serde(default)]
            last_read_sort_date_ms: Option<i64>,
            #[serde(with = "finite_ts")]
            latitude: f64,
            #[serde(with = "finite_ts")]
            longitude: f64,
            #[serde(default)]
            my_node_firmware_version: Option<String>,
            name: String,
            #[serde(default)]
            nickname: Option<String>,
            #[serde(default)]
            ocv_preset: Option<String>,
            #[serde(with = "base64_bytes")]
            out_path: Vec<u8>,
            out_path_length: u8,
            #[serde(with = "base64_bytes")]
            public_key: Vec<u8>,
            #[serde(rename = "radioID", with = "uuid_str")]
            radio_id: UuidBytes,
            rf_last_modified_secs: u32,
            #[serde(default)]
            text_rules_override: Option<String>,
            #[serde(rename = "typeRawValue", with = "contact_node_type_u8")]
            node_type: ContactNodeType,
            unread_count: i64,
            #[serde(default)]
            unread_mention_count: i64,
            #[serde(default)]
            user_updated_at_ms: i64,
        }
        let r = Raw::deserialize(d)?;
        validate_text_rules_override::<D::Error>(r.text_rules_override.as_deref())?;
        Ok(Self {
            avatar_image_data: r.avatar_image_data,
            avatar_updated_at_ms: r.avatar_updated_at_ms,
            custom_ocv_array_string: r.custom_ocv_array_string,
            flags: r.flags,
            has_unread_reminder: r.has_unread_reminder,
            id: r.id,
            is_blocked: r.is_blocked,
            is_muted: r.is_muted,
            is_my_node: r.is_my_node,
            is_pinned: r.is_pinned,
            last_advert_timestamp: r.last_advert_timestamp,
            last_heard_timestamp: r.last_heard_timestamp,
            last_message_date_ms: r.last_message_date_ms,
            last_read_message_id: r.last_read_message_id,
            last_read_sort_date_ms: r.last_read_sort_date_ms,
            latitude: r.latitude,
            longitude: r.longitude,
            my_node_firmware_version: r.my_node_firmware_version,
            name: r.name,
            nickname: r.nickname,
            ocv_preset: r.ocv_preset,
            out_path: r.out_path,
            out_path_length: r.out_path_length,
            public_key: r.public_key,
            radio_id: r.radio_id,
            rf_last_modified_secs: r.rf_last_modified_secs,
            text_rules_override: r.text_rules_override,
            node_type: r.node_type,
            unread_count: r.unread_count,
            unread_mention_count: r.unread_mention_count,
            user_updated_at_ms: r.user_updated_at_ms,
        })
    }
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WireChannelV3 {
    pub flood_scope: FloodScope,
    #[serde(default)]
    pub has_unread_reminder: bool,
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    pub is_pinned: bool,
    pub kind: ChannelKind,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_message_date_ms: Option<i64>,
    #[serde(
        rename = "lastReadMessageID",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_uuid_str"
    )]
    pub last_read_message_id: Option<UuidBytes>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_read_sort_date_ms: Option<i64>,
    pub name: String,
    pub notification_level: u8,
    #[serde(rename = "radioID", with = "uuid_str")]
    pub radio_id: UuidBytes,
    #[serde(with = "base64_bytes")]
    pub secret: Vec<u8>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub text_rules_override: Option<String>,
    pub unread_count: i64,
    #[serde(default)]
    pub unread_mention_count: i64,
    #[serde(default)]
    pub user_updated_at_ms: i64,
}

impl<'de> Deserialize<'de> for WireChannelV3 {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Raw {
            flood_scope: FloodScope,
            #[serde(default)]
            has_unread_reminder: bool,
            #[serde(with = "uuid_str")]
            id: UuidBytes,
            is_pinned: bool,
            kind: ChannelKind,
            #[serde(default)]
            last_message_date_ms: Option<i64>,
            #[serde(rename = "lastReadMessageID", default, with = "opt_uuid_str")]
            last_read_message_id: Option<UuidBytes>,
            #[serde(default)]
            last_read_sort_date_ms: Option<i64>,
            name: String,
            notification_level: u8,
            #[serde(rename = "radioID", with = "uuid_str")]
            radio_id: UuidBytes,
            #[serde(with = "base64_bytes")]
            secret: Vec<u8>,
            #[serde(default)]
            text_rules_override: Option<String>,
            unread_count: i64,
            #[serde(default)]
            unread_mention_count: i64,
            #[serde(default)]
            user_updated_at_ms: i64,
        }
        let r = Raw::deserialize(d)?;
        if r.notification_level > NOTIFICATION_LEVEL_ALL {
            return Err(D::Error::custom("invalid NotificationLevel value"));
        }
        validate_text_rules_override::<D::Error>(r.text_rules_override.as_deref())?;
        Ok(Self {
            flood_scope: r.flood_scope.normalize(),
            has_unread_reminder: r.has_unread_reminder,
            id: r.id,
            is_pinned: r.is_pinned,
            kind: r.kind,
            last_message_date_ms: r.last_message_date_ms,
            last_read_message_id: r.last_read_message_id,
            last_read_sort_date_ms: r.last_read_sort_date_ms,
            name: r.name,
            notification_level: r.notification_level,
            radio_id: r.radio_id,
            secret: r.secret,
            text_rules_override: r.text_rules_override,
            unread_count: r.unread_count,
            unread_mention_count: r.unread_mention_count,
            user_updated_at_ms: r.user_updated_at_ms,
        })
    }
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WireMessageV3 {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub ack_code: Option<u32>,
    #[serde(
        rename = "channelID",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_uuid_str"
    )]
    pub channel_id: Option<UuidBytes>,
    #[serde(
        rename = "contactID",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_uuid_str"
    )]
    pub contact_id: Option<UuidBytes>,
    pub contains_self_mention: bool,
    pub created_at_ms: i64,
    pub deduplication_key: String,
    pub direction: i64,
    #[serde(default)]
    pub failure_seen: bool,
    #[serde(default)]
    pub has_wire_send_time: bool,
    pub heard_repeats: i64,
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub link_preview_title: Option<String>,
    #[serde(
        rename = "linkPreviewURL",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub link_preview_url: Option<String>,
    pub max_retry_attempts: i64,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_base64_bytes_32"
    )]
    pub media_sha256: Option<[u8; 32]>,
    pub mention_seen: bool,
    pub path_length: u8,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_base64_bytes"
    )]
    pub path_nodes: Option<Vec<u8>>,
    #[serde(default)]
    pub payload_kind: MessagePayloadKind,
    #[serde(rename = "radioID", with = "uuid_str")]
    pub radio_id: UuidBytes,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reaction_summary: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub region_scope: Option<String>,
    #[serde(default)]
    pub region_scope_matches: Vec<String>,
    #[serde(
        rename = "replyToID",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_uuid_str"
    )]
    pub reply_to_id: Option<UuidBytes>,
    pub retry_attempt: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub round_trip_time: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub route_type: Option<u8>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub rssi: Option<i64>,
    pub send_count: i64,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_base64_bytes"
    )]
    pub sender_key_prefix: Option<Vec<u8>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sender_node_name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sender_timestamp: Option<u32>,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_finite_ts"
    )]
    pub snr: Option<f64>,
    pub sort_date_ms: i64,
    pub status: MessageStatus,
    pub text: String,
    pub text_type: u8,
    pub timestamp: u32,
    pub timestamp_corrected: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub transport_raw_value: Option<u8>,
    #[serde(default)]
    pub updated_at_ms: i64,
}

impl<'de> Deserialize<'de> for WireMessageV3 {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Raw {
            #[serde(default)]
            ack_code: Option<u32>,
            #[serde(rename = "channelID", default, with = "opt_uuid_str")]
            channel_id: Option<UuidBytes>,
            #[serde(rename = "contactID", default, with = "opt_uuid_str")]
            contact_id: Option<UuidBytes>,
            contains_self_mention: bool,
            created_at_ms: i64,
            deduplication_key: String,
            direction: i64,
            #[serde(default)]
            failure_seen: bool,
            #[serde(default)]
            has_wire_send_time: bool,
            heard_repeats: i64,
            #[serde(with = "uuid_str")]
            id: UuidBytes,
            #[serde(default)]
            link_preview_title: Option<String>,
            #[serde(rename = "linkPreviewURL", default)]
            link_preview_url: Option<String>,
            max_retry_attempts: i64,
            #[serde(default, with = "opt_base64_bytes_32")]
            media_sha256: Option<[u8; 32]>,
            mention_seen: bool,
            path_length: u8,
            #[serde(default, with = "opt_base64_bytes")]
            path_nodes: Option<Vec<u8>>,
            #[serde(default)]
            payload_kind: MessagePayloadKind,
            #[serde(rename = "radioID", with = "uuid_str")]
            radio_id: UuidBytes,
            #[serde(default)]
            reaction_summary: Option<String>,
            #[serde(default)]
            region_scope: Option<String>,
            #[serde(default)]
            region_scope_matches: Vec<String>,
            #[serde(rename = "replyToID", default, with = "opt_uuid_str")]
            reply_to_id: Option<UuidBytes>,
            retry_attempt: i64,
            #[serde(default)]
            round_trip_time: Option<u32>,
            #[serde(default)]
            route_type: Option<u8>,
            #[serde(default)]
            rssi: Option<i64>,
            send_count: i64,
            #[serde(default, with = "opt_base64_bytes")]
            sender_key_prefix: Option<Vec<u8>>,
            #[serde(default)]
            sender_node_name: Option<String>,
            #[serde(default)]
            sender_timestamp: Option<u32>,
            #[serde(default, with = "opt_finite_ts")]
            snr: Option<f64>,
            sort_date_ms: i64,
            status: MessageStatus,
            text: String,
            text_type: u8,
            timestamp: u32,
            timestamp_corrected: bool,
            #[serde(default)]
            transport_raw_value: Option<u8>,
            #[serde(default)]
            updated_at_ms: i64,
        }
        let r = Raw::deserialize(d)?;
        if !(0..=1).contains(&r.direction) {
            return Err(D::Error::custom("invalid MessageDirection"));
        }
        if r.contact_id.is_some() && r.channel_id.is_some() {
            return Err(D::Error::custom(
                "message cannot set both contactID and channelID",
            ));
        }
        if !r
            .status
            .matches_context(r.direction, r.channel_id.is_some())
        {
            return Err(D::Error::custom(
                "message status does not match direction or scope",
            ));
        }
        if r.text_type > 3 {
            return Err(D::Error::custom("invalid TextType"));
        }
        if r.route_type.is_some_and(|rt| rt > 3) {
            return Err(D::Error::custom("invalid RouteType"));
        }
        if r.transport_raw_value.is_some_and(|v| v > 2) {
            return Err(D::Error::custom("invalid MessageTransport"));
        }
        if r.deduplication_key.is_empty() {
            return Err(D::Error::custom(
                "v3 message deduplicationKey cannot be empty",
            ));
        }
        Ok(Self {
            ack_code: r.ack_code,
            channel_id: r.channel_id,
            contact_id: r.contact_id,
            contains_self_mention: r.contains_self_mention,
            created_at_ms: r.created_at_ms,
            deduplication_key: r.deduplication_key,
            direction: r.direction,
            failure_seen: r.failure_seen,
            has_wire_send_time: r.has_wire_send_time,
            heard_repeats: r.heard_repeats,
            id: r.id,
            link_preview_title: r.link_preview_title,
            link_preview_url: r.link_preview_url,
            max_retry_attempts: r.max_retry_attempts,
            media_sha256: r.media_sha256,
            mention_seen: r.mention_seen,
            path_length: r.path_length,
            path_nodes: r.path_nodes,
            payload_kind: r.payload_kind,
            radio_id: r.radio_id,
            reaction_summary: r.reaction_summary,
            region_scope: r.region_scope,
            region_scope_matches: r.region_scope_matches,
            reply_to_id: r.reply_to_id,
            retry_attempt: r.retry_attempt,
            round_trip_time: r.round_trip_time,
            route_type: r.route_type,
            rssi: r.rssi,
            send_count: r.send_count,
            sender_key_prefix: r.sender_key_prefix,
            sender_node_name: r.sender_node_name,
            sender_timestamp: r.sender_timestamp,
            snr: r.snr,
            sort_date_ms: r.sort_date_ms,
            status: r.status,
            text: r.text,
            text_type: r.text_type,
            timestamp: r.timestamp,
            timestamp_corrected: r.timestamp_corrected,
            transport_raw_value: r.transport_raw_value,
            updated_at_ms: r.updated_at_ms,
        })
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireMessageRepeatV3 {
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    #[serde(rename = "messageID", with = "uuid_str")]
    pub message_id: UuidBytes,
    pub path_length: u8,
    #[serde(with = "base64_bytes")]
    pub path_nodes: Vec<u8>,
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

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireReactionV3 {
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
    pub received_at_ms: i64,
    pub sender_name: String,
    #[serde(default)]
    pub status: ReactionStatus,
    #[serde(default)]
    pub updated_at_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WireRoomMembershipV3 {
    #[serde(default)]
    pub has_unread_reminder: bool,
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    #[serde(default)]
    pub is_pinned: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_connected_ms: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_message_date_ms: Option<i64>,
    #[serde(
        rename = "lastReadMessageID",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_uuid_str"
    )]
    pub last_read_message_id: Option<UuidBytes>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_read_sort_date_ms: Option<i64>,
    #[serde(default)]
    pub last_sync_timestamp_secs: u32,
    #[serde(with = "finite_ts")]
    pub latitude: f64,
    #[serde(with = "finite_ts")]
    pub longitude: f64,
    pub name: String,
    pub notification_level: u8,
    pub permission_level: u8,
    #[serde(with = "base64_bytes")]
    pub public_key: Vec<u8>,
    #[serde(rename = "radioID", with = "uuid_str")]
    pub radio_id: UuidBytes,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub text_rules_override: Option<String>,
    pub unread_count: i64,
    #[serde(default)]
    pub user_updated_at_ms: i64,
}

impl<'de> Deserialize<'de> for WireRoomMembershipV3 {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Raw {
            #[serde(default)]
            has_unread_reminder: bool,
            #[serde(with = "uuid_str")]
            id: UuidBytes,
            #[serde(default)]
            is_pinned: bool,
            #[serde(default)]
            last_connected_ms: Option<i64>,
            #[serde(default)]
            last_message_date_ms: Option<i64>,
            #[serde(rename = "lastReadMessageID", default, with = "opt_uuid_str")]
            last_read_message_id: Option<UuidBytes>,
            #[serde(default)]
            last_read_sort_date_ms: Option<i64>,
            #[serde(default)]
            last_sync_timestamp_secs: u32,
            #[serde(with = "finite_ts")]
            latitude: f64,
            #[serde(with = "finite_ts")]
            longitude: f64,
            name: String,
            notification_level: u8,
            permission_level: u8,
            #[serde(with = "base64_bytes")]
            public_key: Vec<u8>,
            #[serde(rename = "radioID", with = "uuid_str")]
            radio_id: UuidBytes,
            #[serde(default)]
            text_rules_override: Option<String>,
            unread_count: i64,
            #[serde(default)]
            user_updated_at_ms: i64,
        }
        let r = Raw::deserialize(d)?;
        if r.notification_level > NOTIFICATION_LEVEL_ALL {
            return Err(D::Error::custom("invalid NotificationLevel value"));
        }
        if r.permission_level > 2 {
            return Err(D::Error::custom("invalid RoomPermissionLevel value"));
        }
        validate_text_rules_override::<D::Error>(r.text_rules_override.as_deref())?;
        Ok(Self {
            has_unread_reminder: r.has_unread_reminder,
            id: r.id,
            is_pinned: r.is_pinned,
            last_connected_ms: r.last_connected_ms,
            last_message_date_ms: r.last_message_date_ms,
            last_read_message_id: r.last_read_message_id,
            last_read_sort_date_ms: r.last_read_sort_date_ms,
            last_sync_timestamp_secs: r.last_sync_timestamp_secs,
            latitude: r.latitude,
            longitude: r.longitude,
            name: r.name,
            notification_level: r.notification_level,
            permission_level: r.permission_level,
            public_key: r.public_key,
            radio_id: r.radio_id,
            text_rules_override: r.text_rules_override,
            unread_count: r.unread_count,
            user_updated_at_ms: r.user_updated_at_ms,
        })
    }
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WireRemoteAdminTargetV3 {
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_connected_ms: Option<i64>,
    #[serde(with = "finite_ts")]
    pub latitude: f64,
    #[serde(with = "finite_ts")]
    pub longitude: f64,
    pub name: String,
    pub permission_level: u8,
    #[serde(with = "base64_bytes")]
    pub public_key: Vec<u8>,
    #[serde(rename = "radioID", with = "uuid_str")]
    pub radio_id: UuidBytes,
    pub role: u8,
    #[serde(default)]
    pub updated_at_ms: i64,
}

impl<'de> Deserialize<'de> for WireRemoteAdminTargetV3 {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Raw {
            #[serde(with = "uuid_str")]
            id: UuidBytes,
            #[serde(default)]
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
            #[serde(default)]
            updated_at_ms: i64,
        }
        let r = Raw::deserialize(d)?;
        if !(2..=4).contains(&r.role) {
            return Err(D::Error::custom("invalid RemoteNodeRole value"));
        }
        if r.permission_level > 2 {
            return Err(D::Error::custom("invalid RoomPermissionLevel value"));
        }
        Ok(Self {
            id: r.id,
            last_connected_ms: r.last_connected_ms,
            latitude: r.latitude,
            longitude: r.longitude,
            name: r.name,
            permission_level: r.permission_level,
            public_key: r.public_key,
            radio_id: r.radio_id,
            role: r.role,
            updated_at_ms: r.updated_at_ms,
        })
    }
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WireRoomMessageV3 {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub ack_code: Option<u32>,
    pub author: RoomPostAuthor,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub author_name: Option<String>,
    pub created_at_ms: i64,
    pub deduplication_key: String,
    #[serde(default)]
    pub failure_seen: bool,
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    pub max_retry_attempts: i64,
    pub retry_attempt: i64,
    #[serde(rename = "roomMembershipID", with = "uuid_str")]
    pub room_membership_id: UuidBytes,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub round_trip_time: Option<u32>,
    pub status: RoomMessageStatus,
    pub text: String,
    pub timestamp: u32,
    #[serde(default)]
    pub updated_at_ms: i64,
}

impl<'de> Deserialize<'de> for WireRoomMessageV3 {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Raw {
            #[serde(default)]
            ack_code: Option<u32>,
            author: RoomPostAuthor,
            #[serde(default)]
            author_name: Option<String>,
            created_at_ms: i64,
            deduplication_key: String,
            #[serde(default)]
            failure_seen: bool,
            #[serde(with = "uuid_str")]
            id: UuidBytes,
            max_retry_attempts: i64,
            retry_attempt: i64,
            #[serde(rename = "roomMembershipID", with = "uuid_str")]
            room_membership_id: UuidBytes,
            #[serde(default)]
            round_trip_time: Option<u32>,
            status: RoomMessageStatus,
            text: String,
            timestamp: u32,
            #[serde(default)]
            updated_at_ms: i64,
        }
        let r = Raw::deserialize(d)?;
        if r.author.is_self() && r.author_name.is_some() {
            return Err(D::Error::custom(
                "selfLocal room message must not carry authorName",
            ));
        }
        if r.author
            == (RoomPostAuthor::Remote {
                prefix: Some([0; 4]),
            })
        {
            return Err(D::Error::custom(
                "remote room message author prefix must not be all zeros",
            ));
        }
        if !r.status.matches_context(r.author.is_self()) {
            return Err(D::Error::custom(
                "room message status does not match author",
            ));
        }
        if r.deduplication_key.is_empty() {
            return Err(D::Error::custom(
                "v3 room message deduplicationKey cannot be empty",
            ));
        }
        Ok(Self {
            ack_code: r.ack_code,
            author: r.author,
            author_name: r.author_name,
            created_at_ms: r.created_at_ms,
            deduplication_key: r.deduplication_key,
            failure_seen: r.failure_seen,
            id: r.id,
            max_retry_attempts: r.max_retry_attempts,
            retry_attempt: r.retry_attempt,
            room_membership_id: r.room_membership_id,
            round_trip_time: r.round_trip_time,
            status: r.status,
            text: r.text,
            timestamp: r.timestamp,
            updated_at_ms: r.updated_at_ms,
        })
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireTracePathRunV3 {
    #[serde(
        rename = "endSNR",
        default,
        skip_serializing_if = "Option::is_none",
        with = "opt_finite_ts"
    )]
    pub end_snr: Option<f64>,
    #[serde(rename = "hopsSNR", with = "finite_f64_vec")]
    pub hops_snr: Vec<f64>,
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    pub round_trip_ms: i64,
    pub run_at_ms: i64,
    pub success: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireSavedTracePathV3 {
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
    pub runs: Vec<WireTracePathRunV3>,
    #[serde(default)]
    pub updated_at_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireBlockedChannelSenderV3 {
    pub blocked_at_ms: i64,
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    pub name: String,
    #[serde(rename = "radioID", with = "uuid_str")]
    pub radio_id: UuidBytes,
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireNodeStatusSnapshotV3 {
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
    pub timestamp_ms: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub uptime_seconds: Option<u32>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WireDiscoveredNodeV3 {
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub inbound_hop_advert_timestamp: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub inbound_hop_count: Option<i64>,
    pub last_advert_timestamp: u32,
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
