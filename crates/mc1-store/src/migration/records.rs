use crate::backup::wire_v1_v2::WireConnectionMethodV1V2;
use crate::codec::uuid_v4::UuidBytes;
use crate::migration::serde_codecs::{
    base64_or_seq, opt_base64_or_seq, opt_uuid_str_or_bytes, uuid_str_or_bytes,
};

macro_rules! migration_row_structs {
    ($(pub struct $name:ident { $( $(#[$meta:meta])* $f:ident : $ty:ty ),* $(,)? })*) => {
        $(#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)] pub struct $name { $( $(#[$meta])* pub $f: $ty, )* })*
    };
}
pub(crate) use migration_row_structs;

migration_row_structs! {
    pub struct DeviceMigrationRow {
        #[serde(with = "uuid_str_or_bytes")] id: UuidBytes,
        #[serde(with = "uuid_str_or_bytes")] radio_id: UuidBytes,
        #[serde(with = "base64_or_seq")] public_key: Vec<u8>,
        node_name: String,
        firmware_version: u8, firmware_version_string: String, manufacturer_name: String,
        build_date: String, max_contacts: u16, max_channels: u8, frequency: u32, bandwidth: u32,
        spreading_factor: u8, coding_rate: u8, tx_power: i8, max_tx_power: i8, latitude: f64,
        longitude: f64, ble_pin: u32, client_repeat: bool, path_hash_mode: u8,
        default_flood_scope_name: Option<String>, pre_repeat_frequency: Option<u32>,
        pre_repeat_bandwidth: Option<u32>, pre_repeat_spreading_factor: Option<u8>,
        pre_repeat_coding_rate: Option<u8>, manual_add_contacts: bool, auto_add_config: u8,
        auto_add_max_hops: u8, multi_acks: u8, telemetry_mode_base: u8, telemetry_mode_loc: u8,
        telemetry_mode_env: u8, advert_location_policy: u8, last_connected: f64,
        last_contact_sync: u32, is_active: bool, ocv_preset: Option<String>,
        applied_radio_preset_id: Option<String>, custom_ocv_array_string: Option<String>,
        connection_methods: Vec<WireConnectionMethodV1V2>, known_regions: Vec<String>,
    }
    pub struct ContactMigrationRow {
        #[serde(with = "uuid_str_or_bytes")] id: UuidBytes,
        #[serde(with = "uuid_str_or_bytes")] radio_id: UuidBytes,
        #[serde(with = "base64_or_seq")] public_key: Vec<u8>,
        name: String, type_raw_value: u8,
        flags: u8, out_path_length: i64,
        #[serde(with = "base64_or_seq")] out_path: Vec<u8>,
        last_advert_timestamp: u32,
        latitude: f64, longitude: f64, last_modified: u32, last_heard_timestamp: u32,
        nickname: Option<String>, is_blocked: bool, is_muted: bool, is_favorite: bool,
        is_pinned: bool, last_message_date: Option<f64>, unread_count: i64,
        unread_mention_count: i64, ocv_preset: Option<String>,
        custom_ocv_array_string: Option<String>, is_my_node: bool,
        my_node_firmware_version: Option<String>,
        #[serde(default, with = "opt_base64_or_seq")] avatar_image_data: Option<Vec<u8>>,
    }
    pub struct ContactAvatarMigrationRow {
        public_key_hex: String,
        #[serde(with = "base64_or_seq")] image_data: Vec<u8>,
        updated_at: f64,
    }
    pub struct ChannelMigrationRow {
        #[serde(with = "uuid_str_or_bytes")] id: UuidBytes,
        #[serde(with = "uuid_str_or_bytes")] radio_id: UuidBytes,
        #[serde(default, with = "opt_uuid_str_or_bytes")] legacy_radio_id: Option<UuidBytes>,
        channel_index: u8, name: String,
        #[serde(with = "base64_or_seq")] secret: Vec<u8>,
        is_enabled: bool, last_message_date: Option<f64>, unread_count: i64,
        unread_mention_count: i64, notification_level: i64, legacy_is_muted: Option<bool>,
        is_pinned: bool, region_scope: Option<String>, flood_scope_mode_raw_value: String,
    }
    pub struct MessageMigrationRow {
        #[serde(with = "uuid_str_or_bytes")] id: UuidBytes,
        #[serde(with = "uuid_str_or_bytes")] radio_id: UuidBytes,
        #[serde(default, with = "opt_uuid_str_or_bytes")] legacy_radio_id: Option<UuidBytes>,
        #[serde(default, with = "opt_uuid_str_or_bytes")] contact_id: Option<UuidBytes>,
        #[serde(default, with = "opt_uuid_str_or_bytes")] channel_id: Option<UuidBytes>,
        channel_index: Option<u8>, text: String, timestamp: u32, created_at: f64, sort_date: f64,
        direction_raw_value: i64, status_raw_value: i64, text_type_raw_value: i64,
        ack_code: Option<u32>, path_length: u8, snr: Option<f64>, rssi: Option<i64>,
        #[serde(default, with = "opt_base64_or_seq")] path_nodes: Option<Vec<u8>>,
        #[serde(default, with = "opt_base64_or_seq")] sender_key_prefix: Option<Vec<u8>>,
        sender_node_name: Option<String>, is_read: bool,
        #[serde(default, with = "opt_uuid_str_or_bytes")] reply_to_id: Option<UuidBytes>,
        round_trip_time: Option<u32>, heard_repeats: i64, send_count: i64, retry_attempt: i64,
        max_retry_attempts: i64, deduplication_key: Option<String>,
        link_preview_url: Option<String>, link_preview_title: Option<String>,
        #[serde(default, with = "opt_base64_or_seq")] link_preview_image_data: Option<Vec<u8>>,
        #[serde(default, with = "opt_base64_or_seq")] link_preview_icon_data: Option<Vec<u8>>,
        link_preview_fetched: bool, contains_self_mention: bool, mention_seen: bool,
        failure_seen: bool, timestamp_corrected: bool, sender_timestamp: Option<u32>,
        reaction_summary: Option<String>,
        #[serde(default, with = "opt_uuid_str_or_bytes")] reaction_target_message_id: Option<UuidBytes>,
        reaction_sender_name: Option<String>, route_type_raw_value: i64,
        region_scope: Option<String>, region_scope_matches: Vec<String>,
    }
    pub struct MessageRepeatMigrationRow {
        #[serde(with = "uuid_str_or_bytes")] id: UuidBytes,
        #[serde(with = "uuid_str_or_bytes")] message_id: UuidBytes,
        received_at: f64,
        #[serde(with = "base64_or_seq")] path_nodes: Vec<u8>,
        path_length: u8, snr: Option<f64>, rssi: Option<i64>,
        #[serde(default, with = "opt_uuid_str_or_bytes")] rx_log_entry_id: Option<UuidBytes>,
    }
    pub struct ReactionMigrationRow {
        #[serde(with = "uuid_str_or_bytes")] id: UuidBytes,
        #[serde(with = "uuid_str_or_bytes")] message_id: UuidBytes,
        emoji: String, sender_name: String,
        message_hash: String, raw_text: String, received_at: f64, channel_index: Option<u8>,
        #[serde(default, with = "opt_uuid_str_or_bytes")] channel_id: Option<UuidBytes>,
        #[serde(default, with = "opt_uuid_str_or_bytes")] contact_id: Option<UuidBytes>,
        #[serde(with = "uuid_str_or_bytes")] radio_id: UuidBytes,
        #[serde(default, with = "opt_uuid_str_or_bytes")] legacy_radio_id: Option<UuidBytes>,
        #[serde(default)] status_raw_value: Option<i64>,
        #[serde(default)] failure_seen: bool,
    }
    pub struct RemoteNodeSessionMigrationRow {
        #[serde(with = "uuid_str_or_bytes")] id: UuidBytes,
        #[serde(with = "uuid_str_or_bytes")] radio_id: UuidBytes,
        #[serde(with = "base64_or_seq")] public_key: Vec<u8>,
        name: String, role_raw_value: u8,
        latitude: f64, longitude: f64, #[serde(default)] is_connected: bool, permission_level_raw_value: u8,
        last_connected_date: Option<f64>, last_battery_millivolts: Option<u16>,
        last_uptime_seconds: Option<u32>, last_noise_floor: Option<i16>, unread_count: i64,
        notification_level: i64, legacy_is_muted: Option<bool>, is_pinned: bool,
        last_rx_airtime_seconds: Option<u32>, neighbor_count: i64, last_sync_timestamp: u32,
        last_message_date: Option<f64>,
    }
}
