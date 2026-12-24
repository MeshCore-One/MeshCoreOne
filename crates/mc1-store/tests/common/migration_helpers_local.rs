#![allow(dead_code)]

use super::uid;
use mc1_store::backup::dto::{NeighborSnapshotEntryDto, TelemetrySnapshotEntryDto};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::migration::{
    BlockedChannelSenderMigrationRow, DebugLogEntryMigrationRow, DiscoveredNodeMigrationRow,
    LinkPreviewDataMigrationRow, NodeStatusSnapshotMigrationRow, PendingRadioEraseMigrationRow,
    PendingSendMigrationRow, RecentlyBlockedMessageMigrationRow, RxLogEntryMigrationRow,
    SavedTracePathMigrationRow, TracePathRunMigrationRow,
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
        telemetry_entries: Some(vec![TelemetrySnapshotEntryDto {
            channel: 1,
            entry_type: "voltage".to_owned(),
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

pub fn rx_log_row(id: UuidBytes, rid: UuidBytes) -> RxLogEntryMigrationRow {
    RxLogEntryMigrationRow {
        id,
        radio_id: rid,
        received_at: 800.0,
        snr: Some(5.0),
        rssi: Some(-75),
        route_type: 1,
        payload_type: 5,
        payload_version: 0,
        transport_code: Some(vec![9, 8]),
        path_length: 1,
        path_nodes: vec![0x11],
        packet_payload: vec![1, 2, 3],
        raw_payload: vec![0, 1, 2, 3],
        packet_hash: "hash1".to_owned(),
        channel_index: Some(0),
        channel_name: Some("Public".to_owned()),
        decrypt_status: 1,
        from_contact_name: Some("Alice".to_owned()),
        to_contact_name: None,
        sender_timestamp: Some(799),
        region_scope: Some("bay".to_owned()),
        region_scope_matches: vec!["bay".to_owned()],
        payload_type_bits: 0x5,
        decoded_text: None,
        datagram_data_type: None,
        datagram_data: None,
        summary: Default::default(),
    }
}

pub fn debug_log_row(id: UuidBytes) -> DebugLogEntryMigrationRow {
    DebugLogEntryMigrationRow {
        id,
        timestamp: 900.0,
        level: 2,
        subsystem: "com.mc1".to_owned(),
        category: "sync".to_owned(),
        message: "ok".to_owned(),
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
        fetched_at: 910.0,
    }
}

pub fn pending_erase_row(rid: UuidBytes, dev_id: UuidBytes) -> PendingRadioEraseMigrationRow {
    PendingRadioEraseMigrationRow {
        radio_id: rid,
        device_id: dev_id,
        pairing_id: uid(18, 1),
        radio_name: "Ops".to_owned(),
        is_factory_reset: Some(false),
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
        message_id: msg_id,
        kind_raw_value: 1,
        contact_id: Some(uid(2, 1)),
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

pub fn recently_blocked_row(id: UuidBytes, rid: UuidBytes) -> RecentlyBlockedMessageMigrationRow {
    RecentlyBlockedMessageMigrationRow {
        id,
        radio_id: rid,
        conversation_id: None,
        sender_prefix: Some(vec![0x21; 6]),
        sender_timestamp: 930,
        text_type_raw_value: Some(0),
        wire_text: b"wire".to_vec(),
        arrived_at: 930.0,
        body: "blocked body".to_owned(),
        sender: Some("Peer".to_owned()),
        conversation_name: None,
        radio_name: Some("Ops".to_owned()),
        match_data: b"{}".to_vec(),
        contact_id: None,
    }
}
