use crate::backup::dto::NeighborSnapshotEntryDto;
use crate::backup::dto::TelemetrySnapshotEntryDto;
use crate::codec::uuid_v4::UuidBytes;
use crate::migration::serde_codecs::{base64_or_seq, opt_uuid_str_or_bytes, uuid_str_or_bytes};
pub use crate::store::messages::{pack_ack_codes, unpack_ack_codes};
pub use crate::store::{
    LinkPreviewDataDto as LinkPreviewDataMigrationRow, PendingSendDto as PendingSendMigrationRow,
};

crate::migration::records::migration_row_structs! {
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
        telemetry_entries: Option<Vec<TelemetrySnapshotEntryDto>>,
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
}
