use crate::backup::dto::NeighborSnapshotEntryDto;
use crate::backup::dto::TelemetrySnapshotEntryDto;
use crate::codec::uuid_v4::UuidBytes;
pub use crate::store::messages::{pack_ack_codes, unpack_ack_codes};
pub use crate::store::{
    DebugLogEntryDto as DebugLogEntryMigrationRow,
    LinkPreviewDataDto as LinkPreviewDataMigrationRow,
    PendingRadioEraseDto as PendingRadioEraseMigrationRow,
    PendingSendDto as PendingSendMigrationRow, RxLogEntryDto as RxLogEntryMigrationRow,
};

crate::migration::records::migration_row_structs! {
    pub struct RecentlyBlockedMessageMigrationRow {
        id: UuidBytes, radio_id: UuidBytes, conversation_id: Option<UuidBytes>,
        sender_prefix: Option<Vec<u8>>, sender_timestamp: u32,
        text_type_raw_value: Option<u8>, wire_text: Vec<u8>, arrived_at: f64,
        body: String, sender: Option<String>, conversation_name: Option<String>,
        radio_name: Option<String>, match_data: Vec<u8>, contact_id: Option<UuidBytes>,
    }
    pub struct RoomMessageMigrationRow {
        id: UuidBytes, session_id: UuidBytes, author_key_prefix: Vec<u8>,
        author_name: Option<String>, text: String, timestamp: u32, created_at: f64,
        is_from_self: bool, deduplication_key: String, status_raw_value: i64,
        ack_code: Option<u32>, round_trip_time: Option<u32>, retry_attempt: i64,
        max_retry_attempts: i64, failure_seen: bool,
    }
    pub struct SavedTracePathMigrationRow {
        id: UuidBytes, radio_id: UuidBytes, name: String, path_bytes: Vec<u8>,
        hash_size: i64, created_date: f64,
    }
    pub struct TracePathRunMigrationRow {
        id: UuidBytes, saved_path_id: Option<UuidBytes>, date: f64, success: bool,
        round_trip_ms: i64, hops_snr: Vec<f64>,
    }
    pub struct BlockedChannelSenderMigrationRow {
        id: UuidBytes, name: String, radio_id: UuidBytes, date_blocked: f64,
    }
    pub struct NodeStatusSnapshotMigrationRow {
        id: UuidBytes, timestamp: f64, node_public_key: Vec<u8>, self_radio_id: Option<UuidBytes>,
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
        id: UuidBytes, radio_id: UuidBytes, public_key: Vec<u8>, name: String,
        type_raw_value: u8, last_heard: f64, last_advert_timestamp: u32, latitude: f64,
        longitude: f64, out_path_length: i64, out_path: Vec<u8>, inbound_hop_count: Option<i64>,
        inbound_hop_advert_timestamp: Option<u32>,
    }
}
