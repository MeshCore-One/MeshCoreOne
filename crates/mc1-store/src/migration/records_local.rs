use crate::backup::dto::NeighborSnapshotEntryDto;
use crate::codec::uuid_v4::UuidBytes;
use crate::migration::serde_codecs::{
    base64_or_seq, opt_uuid_str_or_bytes, opt_vec_base64_or_seq, uuid_str_or_bytes,
};
pub use crate::store::LinkPreviewDataDto as LinkPreviewDataMigrationRow;
pub use crate::store::messages::{pack_ack_codes, unpack_ack_codes};

crate::migration::records::migration_row_structs! {
    pub struct PendingSendMigrationRow {
        #[serde(with = "uuid_str_or_bytes")] id: UuidBytes,
        #[serde(with = "uuid_str_or_bytes")] radio_id: UuidBytes,
        #[serde(default, with = "opt_uuid_str_or_bytes")] legacy_radio_id: Option<UuidBytes>,
        #[serde(with = "uuid_str_or_bytes")] message_id: UuidBytes,
        kind_raw_value: i64,
        #[serde(default, with = "opt_uuid_str_or_bytes")] contact_id: Option<UuidBytes>,
        #[serde(default, with = "opt_uuid_str_or_bytes")] channel_id: Option<UuidBytes>,
        #[serde(default)] channel_index: Option<u8>,
        is_resend: bool,
        is_single_attempt: bool,
        message_text: String,
        message_timestamp: u32,
        #[serde(default)] local_node_name: Option<String>,
        sequence: i64,
        enqueued_at: f64,
        #[serde(default)] attempt_count: Option<i64>,
        next_wire_attempt: u8,
        #[serde(default, with = "opt_vec_base64_or_seq")] ack_codes: Option<Vec<Vec<u8>>>,
        #[serde(default)] ack_sent_at: Option<f64>,
        #[serde(default)] ack_deadline: Option<f64>,
    }
    pub struct PendingRadioEraseMigrationRow {
        #[serde(with = "uuid_str_or_bytes")] radio_id: UuidBytes,
        #[serde(default, with = "opt_uuid_str_or_bytes")] bluetooth_peripheral_id: Option<UuidBytes>,
        #[serde(default, with = "crate::migration::serde_codecs::opt_base64_or_seq")] bluetooth_mac: Option<Vec<u8>>,
        radio_name: String,
        #[serde(default)] is_factory_reset: Option<bool>,
    }
    pub struct RoomMessageMigrationRow {
        #[serde(with = "uuid_str_or_bytes")] id: UuidBytes,
        #[serde(with = "uuid_str_or_bytes")] session_id: UuidBytes,
        #[serde(with = "base64_or_seq")] author_key_prefix: Vec<u8>,
        author_name: Option<String>, text: String, timestamp: u32, created_at: f64,
        is_from_self: bool, deduplication_key: String, status_raw_value: i64,
        ack_code: Option<u32>, round_trip_time: Option<u32>, retry_attempt: i64,
        max_retry_attempts: i64, failure_seen: bool,
    }
    pub struct SavedTracePathMigrationRow {
        #[serde(with = "uuid_str_or_bytes")] id: UuidBytes,
        #[serde(with = "uuid_str_or_bytes")] radio_id: UuidBytes,
        name: String,
        #[serde(with = "base64_or_seq")] path_bytes: Vec<u8>,
        hash_size: i64, created_date: f64,
    }
    pub struct TracePathRunMigrationRow {
        #[serde(with = "uuid_str_or_bytes")] id: UuidBytes,
        #[serde(default, with = "opt_uuid_str_or_bytes")] saved_path_id: Option<UuidBytes>,
        date: f64, success: bool,
        round_trip_ms: i64, hops_snr: Vec<f64>,
        #[serde(default)] end_snr: Option<f64>,
    }
    pub struct BlockedChannelSenderMigrationRow {
        #[serde(with = "uuid_str_or_bytes")] id: UuidBytes,
        name: String,
        #[serde(with = "uuid_str_or_bytes")] radio_id: UuidBytes,
        date_blocked: f64,
    }
    pub struct TelemetrySnapshotEntryMigrationRow {
        channel: i64,
        #[serde(rename = "type", alias = "entryType", alias = "entry_type")]
        entry_type: String,
        value: f64,
    }
    pub struct NodeStatusSnapshotMigrationRow {
        #[serde(with = "uuid_str_or_bytes")] id: UuidBytes,
        timestamp: f64,
        #[serde(with = "base64_or_seq")] node_public_key: Vec<u8>,
        #[serde(default, with = "opt_uuid_str_or_bytes")] self_radio_id: Option<UuidBytes>,
        battery_millivolts: Option<u16>, last_snr: Option<f64>, last_rssi: Option<i64>,
        noise_floor: Option<i16>, uptime_seconds: Option<u32>, rx_airtime_seconds: Option<u32>,
        packets_sent: Option<u32>, packets_received: Option<u32>, receive_errors: Option<u32>,
        sent_direct: Option<u32>, sent_flood: Option<u32>, received_direct: Option<u32>,
        received_flood: Option<u32>, direct_duplicates: Option<u32>, flood_duplicates: Option<u32>,
        posted_count: Option<u16>, post_push_count: Option<u16>,
        neighbor_snapshots: Option<Vec<NeighborSnapshotEntryDto>>,
        telemetry_entries: Option<Vec<TelemetrySnapshotEntryMigrationRow>>,
        latitude: Option<f64>, longitude: Option<f64>, altitude: Option<f64>,
    }
    pub struct DiscoveredNodeMigrationRow {
        #[serde(with = "uuid_str_or_bytes")] id: UuidBytes,
        #[serde(with = "uuid_str_or_bytes")] radio_id: UuidBytes,
        #[serde(with = "base64_or_seq")] public_key: Vec<u8>,
        name: String,
        type_raw_value: u8, last_heard: f64, last_advert_timestamp: u32, latitude: f64,
        longitude: f64, out_path_length: i64,
        #[serde(with = "base64_or_seq")] out_path: Vec<u8>,
        inbound_hop_count: Option<i64>,
        inbound_hop_advert_timestamp: Option<u32>,
    }
    pub struct TextRuleMigrationEntry {
        #[serde(with = "uuid_str_or_bytes")] id: UuidBytes,
        phrase: String,
        #[serde(alias = "lookIn")] look_in: String,
        #[serde(alias = "match", alias = "matchKind")] match_kind: String,
    }
    pub struct TextRulesKeyMigrationEntry {
        #[serde(with = "uuid_str_or_bytes", alias = "radioID")] radio_id: UuidBytes,
        #[serde(with = "uuid_str_or_bytes", alias = "conversationID")] conversation_id: UuidBytes,
    }
    pub struct TextRulesSelectionMigrationEntry {
        kind: String,
        mode: String,
        #[serde(default, alias = "fixedKeys")] fixed_keys: Vec<TextRulesKeyMigrationEntry>,
    }
    pub struct TextRulesMigrationRow {
        #[serde(default)] rules: Vec<TextRuleMigrationEntry>,
        #[serde(default)] selections: Vec<TextRulesSelectionMigrationEntry>,
    }
}
