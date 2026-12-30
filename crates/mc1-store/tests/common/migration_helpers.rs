#![allow(dead_code)]

#[path = "migration_helpers_local.rs"]
mod mig_local;

pub use mig_local::*;

use mc1_store::backup::wire_v1_v2::WireConnectionMethodV1V2;
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::migration::{
    ChannelMigrationRow, ContactMigrationRow, DeviceMigrationRow, MessageMigrationRow,
    MessageRepeatMigrationRow, ReactionMigrationRow, RemoteNodeSessionMigrationRow,
    RoomMessageMigrationRow,
};

pub fn uid(tag: u8, seq: u16) -> UuidBytes {
    let mut b = [0u8; 16];
    b[0] = tag;
    b[6] = 0x40;
    b[8] = 0x80;
    b[14..16].copy_from_slice(&seq.to_be_bytes());
    b
}

pub fn device_row(id: UuidBytes, rid: UuidBytes, pk: Vec<u8>) -> DeviceMigrationRow {
    DeviceMigrationRow {
        id,
        radio_id: rid,
        public_key: pk,
        node_name: "OpsNode".to_owned(),
        firmware_version: 11,
        firmware_version_string: "1.11".to_owned(),
        manufacturer_name: "Heltec".to_owned(),
        build_date: "2026-01".to_owned(),
        max_contacts: 250,
        max_channels: 8,
        frequency: 906_875,
        bandwidth: 62_500,
        spreading_factor: 9,
        coding_rate: 7,
        tx_power: 22,
        max_tx_power: 22,
        latitude: 37.77,
        longitude: -122.41,
        ble_pin: 424_242,
        client_repeat: true,
        path_hash_mode: 2,
        default_flood_scope_name: Some("bayarea".to_owned()),
        pre_repeat_frequency: Some(915_000),
        pre_repeat_bandwidth: Some(250_000),
        pre_repeat_spreading_factor: Some(10),
        pre_repeat_coding_rate: Some(5),
        manual_add_contacts: true,
        auto_add_config: 3,
        auto_add_max_hops: 4,
        multi_acks: 1,
        telemetry_mode_base: 1,
        telemetry_mode_loc: 2,
        telemetry_mode_env: 3,
        advert_location_policy: 2,
        last_connected: 1234.5,
        last_contact_sync: 99,
        is_active: true,
        ocv_preset: Some("li-ion".to_owned()),
        applied_radio_preset_id: Some("preset-us".to_owned()),
        custom_ocv_array_string: Some("[3.3,4.2]".to_owned()),
        connection_methods: vec![
            WireConnectionMethodV1V2::Bluetooth {
                display_name: Some("BLE".to_owned()),
                peripheral_uuid: uid(1, 90),
            },
            WireConnectionMethodV1V2::Wifi {
                display_name: Some("LAN".to_owned()),
                host: "192.168.1.5".to_owned(),
                port: 5000,
            },
        ],
        known_regions: vec!["bayarea".to_owned()],
    }
}

pub fn contact_row(id: UuidBytes, rid: UuidBytes, pk: Vec<u8>) -> ContactMigrationRow {
    ContactMigrationRow {
        id,
        radio_id: rid,
        public_key: pk,
        name: "Peer".to_owned(),
        type_raw_value: 1,
        flags: 0x10,
        out_path_length: 0,
        out_path: vec![1, 2],
        last_advert_timestamp: 50,
        latitude: 37.0,
        longitude: -122.0,
        last_modified: 100,
        last_heard_timestamp: 10,
        nickname: Some("Nick".to_owned()),
        is_blocked: false,
        is_muted: false,
        is_favorite: true,
        is_pinned: true,
        last_message_date: Some(100.0),
        unread_count: 2,
        unread_mention_count: 1,
        ocv_preset: Some("p".to_owned()),
        custom_ocv_array_string: None,
        is_my_node: false,
        my_node_firmware_version: Some("1.2".to_owned()),
        avatar_image_data: None,
    }
}

pub fn channel_row(id: UuidBytes, rid: UuidBytes, idx: u8) -> ChannelMigrationRow {
    ChannelMigrationRow {
        id,
        radio_id: rid,
        legacy_radio_id: None,
        channel_index: idx,
        name: format!("Ch{idx}"),
        secret: vec![0xAA; 16],
        is_enabled: true,
        last_message_date: Some(12.5),
        unread_count: 1,
        unread_mention_count: 0,
        notification_level: 2,
        legacy_is_muted: None,
        is_pinned: false,
        region_scope: Some("bay".to_owned()),
        flood_scope_mode_raw_value: "specific".to_owned(),
    }
}

pub fn message_row(id: UuidBytes, rid: UuidBytes, cid: Option<UuidBytes>) -> MessageMigrationRow {
    MessageMigrationRow {
        id,
        radio_id: rid,
        legacy_radio_id: None,
        contact_id: cid,
        channel_id: None,
        channel_index: Some(0),
        text: "hello".to_owned(),
        timestamp: 100,
        created_at: 100.0,
        sort_date: 100.0,
        direction_raw_value: 0,
        status_raw_value: 2,
        text_type_raw_value: 0,
        ack_code: Some(9),
        path_length: 1,
        snr: Some(6.5),
        rssi: Some(-70),
        path_nodes: Some(vec![0x11]),
        sender_key_prefix: Some(vec![0x21; 6]),
        sender_node_name: Some("Alice".to_owned()),
        is_read: true,
        reply_to_id: None,
        round_trip_time: Some(50),
        heard_repeats: 1,
        send_count: 1,
        retry_attempt: 0,
        max_retry_attempts: 3,
        deduplication_key: Some("ch-0-dk".to_owned()),
        link_preview_url: Some("https://example.com".to_owned()),
        link_preview_title: Some("Ex".to_owned()),
        link_preview_image_data: Some(b"IMG".to_vec()),
        link_preview_icon_data: Some(b"ICO".to_vec()),
        link_preview_fetched: true,
        contains_self_mention: true,
        mention_seen: false,
        failure_seen: false,
        timestamp_corrected: true,
        sender_timestamp: Some(99),
        reaction_summary: None,
        reaction_target_message_id: None,
        reaction_sender_name: None,
        route_type_raw_value: 1,
        region_scope: Some("bay".to_owned()),
        region_scope_matches: vec!["bay".to_owned()],
    }
}

pub fn repeat_row(id: UuidBytes, msg_id: UuidBytes) -> MessageRepeatMigrationRow {
    MessageRepeatMigrationRow {
        id,
        message_id: msg_id,
        received_at: 101.0,
        path_nodes: vec![0x22],
        path_length: 1,
        snr: Some(4.0),
        rssi: Some(-80),
        rx_log_entry_id: Some(uid(11, 1)),
    }
}

pub fn reaction_row(id: UuidBytes, msg_id: UuidBytes, rid: UuidBytes) -> ReactionMigrationRow {
    ReactionMigrationRow {
        id,
        message_id: msg_id,
        emoji: "👍".to_owned(),
        sender_name: "Alice".to_owned(),
        message_hash: "abcd".to_owned(),
        raw_text: "raw".to_owned(),
        received_at: 102.0,
        channel_index: Some(0),
        channel_id: None,
        contact_id: Some(uid(2, 1)),
        radio_id: rid,
        legacy_radio_id: None,
        status_raw_value: None,
        failure_seen: false,
    }
}

pub fn session_row(id: UuidBytes, rid: UuidBytes, pk: Vec<u8>) -> RemoteNodeSessionMigrationRow {
    RemoteNodeSessionMigrationRow {
        id,
        radio_id: rid,
        public_key: pk,
        name: "Room".to_owned(),
        role_raw_value: 3,
        latitude: 37.5,
        longitude: -122.1,
        is_connected: true,
        permission_level_raw_value: 2,
        last_connected_date: Some(200.0),
        last_battery_millivolts: Some(4100),
        last_uptime_seconds: Some(3600),
        last_noise_floor: Some(-105),
        unread_count: 3,
        notification_level: 1,
        legacy_is_muted: None,
        is_pinned: true,
        last_rx_airtime_seconds: Some(42),
        neighbor_count: 4,
        last_sync_timestamp: 150,
        last_message_date: Some(210.0),
    }
}

pub fn room_msg_row(id: UuidBytes, sid: UuidBytes) -> RoomMessageMigrationRow {
    RoomMessageMigrationRow {
        id,
        session_id: sid,
        author_key_prefix: vec![1, 2, 3, 4],
        author_name: Some("Bob".to_owned()),
        text: "room hi".to_owned(),
        timestamp: 300,
        created_at: 300.0,
        is_from_self: true,
        deduplication_key: "rdk-1".to_owned(),
        status_raw_value: 2,
        ack_code: Some(77),
        round_trip_time: Some(15),
        retry_attempt: 1,
        max_retry_attempts: 2,
        failure_seen: false,
    }
}
