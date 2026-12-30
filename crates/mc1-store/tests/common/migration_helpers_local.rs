#![allow(dead_code)]

use super::uid;
use mc1_store::backup::dto::NeighborSnapshotEntryDto;
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::migration::{
    BlockedChannelSenderMigrationRow, DiscoveredNodeMigrationRow, LinkPreviewDataMigrationRow,
    NodeStatusSnapshotMigrationRow, PendingSendMigrationRow, SavedTracePathMigrationRow,
    TelemetrySnapshotEntryMigrationRow, TracePathRunMigrationRow,
};

pub fn trace_path_row(id: UuidBytes, rid: UuidBytes) -> SavedTracePathMigrationRow {
    SavedTracePathMigrationRow {
        id,
        radio_id: rid,
        name: "Loop".to_owned(),
        path_bytes: vec![1, 2],
        hash_size: 1,
        created_date: 400.0,
    }
}

pub fn trace_run_row(id: UuidBytes, saved_path_id: Option<UuidBytes>) -> TracePathRunMigrationRow {
    TracePathRunMigrationRow {
        id,
        saved_path_id,
        date: 401.0,
        success: true,
        round_trip_ms: 88,
        hops_snr: vec![1.5, -2.5],
        end_snr: None,
    }
}

pub fn blocked_sender_row(id: UuidBytes, rid: UuidBytes) -> BlockedChannelSenderMigrationRow {
    BlockedChannelSenderMigrationRow {
        id,
        name: "Troll".to_owned(),
        radio_id: rid,
        date_blocked: 500.0,
    }
}

pub fn snapshot_row(id: UuidBytes, self_rid: Option<UuidBytes>) -> NodeStatusSnapshotMigrationRow {
    NodeStatusSnapshotMigrationRow {
        id,
        timestamp: 600.0,
        node_public_key: vec![0x77; 32],
        self_radio_id: self_rid,
        battery_millivolts: Some(3900),
        last_snr: Some(3.25),
        last_rssi: Some(-85),
        noise_floor: Some(-110),
        uptime_seconds: Some(7200),
        rx_airtime_seconds: Some(12),
        packets_sent: Some(10),
        packets_received: Some(20),
        receive_errors: Some(1),
        sent_direct: Some(4),
        sent_flood: Some(6),
        received_direct: Some(8),
        received_flood: Some(12),
        direct_duplicates: Some(0),
        flood_duplicates: Some(1),
        posted_count: Some(2),
        post_push_count: Some(3),
        neighbor_snapshots: Some(vec![NeighborSnapshotEntryDto {
            public_key_prefix: vec![0x11, 0x22],
            seconds_ago: 5,
            snr: 4.5,
        }]),
        telemetry_entries: Some(vec![TelemetrySnapshotEntryMigrationRow {
            channel: 1,
            entry_type: "Voltage".to_owned(),
            value: 3.9,
        }]),
        latitude: Some(37.7),
        longitude: Some(-122.4),
        altitude: Some(15.0),
    }
}

pub fn discovered_node_row(
    id: UuidBytes,
    rid: UuidBytes,
    pk: Vec<u8>,
) -> DiscoveredNodeMigrationRow {
    DiscoveredNodeMigrationRow {
        id,
        radio_id: rid,
        public_key: pk,
        name: "Repeater".to_owned(),
        type_raw_value: 2,
        last_heard: 700.0,
        last_advert_timestamp: 700,
        latitude: 37.8,
        longitude: -122.3,
        out_path_length: 2,
        out_path: vec![0x33, 0x44],
        inbound_hop_count: Some(1),
        inbound_hop_advert_timestamp: Some(699),
    }
}

pub fn link_preview_row(url: &str) -> LinkPreviewDataMigrationRow {
    LinkPreviewDataMigrationRow {
        url: url.to_owned(),
        title: Some("Example".to_owned()),
        image_data: Some(b"HERO".to_vec()),
        icon_data: Some(b"FAV".to_vec()),
        image_width: Some(640),
        image_height: Some(480),
        fetched_at_ms: 910_000,
    }
}

pub fn pending_send_row(
    id: UuidBytes,
    rid: UuidBytes,
    msg_id: UuidBytes,
) -> PendingSendMigrationRow {
    PendingSendMigrationRow {
        id,
        radio_id: rid,
        legacy_radio_id: None,
        message_id: msg_id,
        kind_raw_value: 1,
        contact_id: Some(uid(2, 1)),
        channel_id: None,
        channel_index: Some(0),
        is_resend: true,
        is_single_attempt: true,
        message_text: "retry".to_owned(),
        message_timestamp: 920,
        local_node_name: Some("Ops".to_owned()),
        sequence: 7,
        enqueued_at: 920.0,
        attempt_count: Some(1),
        next_wire_attempt: 2,
        ack_codes: Some(vec![vec![1, 2, 3, 4], vec![5, 6, 7, 8]]),
        ack_sent_at: Some(921.0),
        ack_deadline: Some(951.0),
    }
}
