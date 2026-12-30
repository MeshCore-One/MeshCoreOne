#![allow(dead_code)]

use mc1_codecs::format_uuid_upper;
use mc1_store::backup::dto::{
    DeviceDto, MessageDto, MessagePayloadKind, MessageStatus, PairingState, RadioEndpoint,
};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::db::{SqliteStore, StoragePaths};
use meshcore::{ContactFlags, ContactType, MeshContact};
use std::collections::{BTreeMap, BTreeSet};

#[allow(clippy::too_many_arguments)]
pub fn make_msg(
    id: UuidBytes,
    radio_id: UuidBytes,
    contact_id: Option<UuidBytes>,
    channel_id: Option<UuidBytes>,
    text: &str,
    timestamp: u32,
    created_at_ms: i64,
    direction: i64,
    status: MessageStatus,
) -> MessageDto {
    MessageDto {
        ack_code: None,
        admitted_seq: 0,
        channel_id,
        contact_id,
        contains_self_mention: false,
        created_at_ms,
        deduplication_key: None,
        direction,
        failure_seen: false,
        has_inline_media: false,
        has_wire_send_time: false,
        heard_repeats: 0,
        id,
        link_preview_fetched: false,
        link_preview_icon_data: None,
        link_preview_image_data: None,
        link_preview_title: None,
        link_preview_url: None,
        max_retry_attempts: 0,
        media_blob: None,
        media_sha256: None,
        mention_seen: false,
        path_length: 0,
        path_nodes: None,
        payload_kind: MessagePayloadKind::Text,
        radio_id,
        reaction_summary: None,
        region_scope: None,
        region_scope_matches: Vec::new(),
        reply_to_id: None,
        retry_attempt: 0,
        round_trip_time: None,
        route_type: None,
        rssi: None,
        send_count: 1,
        sender_key_prefix: None,
        sender_node_name: channel_id.map(|_| "Alice".to_owned()),
        sender_timestamp: None,
        snr: None,
        sort_date_ms: created_at_ms,
        status,
        text: text.to_owned(),
        text_type: 0,
        timestamp,
        timestamp_corrected: false,
        transport_raw_value: None,
        updated_at_ms: 0,
    }
}

pub const SENTINEL_RUNTIME_EPOCH_MS: i64 = 1_800_000_000_000;
pub const BASE_EPOCH_MS: i64 = 1_700_000_000_000;
pub const SENTINEL_RUNTIME_EPOCH: f64 = 1_800_000_000.0;
pub const BASE_EPOCH: f64 = 1_700_000_000.0;

pub fn seed_uuid(index: u32) -> UuidBytes {
    let mut bytes = [0u8; 16];
    bytes[0..8].copy_from_slice(&[0x10, 0x00, 0x00, 0x00, 0x00, 0x00, 0x40, 0x00]);
    bytes[8] = 0x80;
    bytes[9] = 0x00;
    bytes[10..14].copy_from_slice(&index.to_be_bytes());
    bytes
}

pub fn seed_pubkey(byte: u8, salt: u8) -> [u8; 32] {
    let mut bytes = [salt; 32];
    bytes[0] = byte;
    bytes[1] = byte ^ 0x5A;
    bytes[31] = byte.wrapping_add(salt);
    bytes
}

pub fn seed_secret(byte: u8) -> Vec<u8> {
    (0u8..16).map(|i| byte.wrapping_add(i)).collect()
}

pub fn seed_date(offset_secs: i64) -> i64 {
    BASE_EPOCH_MS + (offset_secs * 1_000)
}

pub fn seed_date_f64(offset_secs: i64) -> f64 {
    BASE_EPOCH + (offset_secs as f64)
}

pub fn make_device(
    radio_id: UuidBytes,
    public_key: Vec<u8>,
    name: &str,
    pairing_state: PairingState,
    endpoints: Vec<RadioEndpoint>,
    known_regions: Vec<String>,
) -> DeviceDto {
    DeviceDto {
        radio_id,
        public_key,
        node_name: name.to_owned(),
        firmware_version: 11,
        firmware_version_string: "1.11.0".to_owned(),
        manufacturer_name: "TestManufacturer".to_owned(),
        build_date: "2026-01-01".to_owned(),
        max_contacts: 100,
        max_channels: 8,
        frequency: 915_000,
        bandwidth: 250_000,
        spreading_factor: 10,
        coding_rate: 5,
        tx_power: 20,
        max_tx_power: 20,
        latitude: 45.5,
        longitude: -122.6,
        ble_pin: 123_456,
        client_repeat: false,
        path_hash_mode: 0,
        default_flood_scope_name: None,
        pre_repeat_frequency: None,
        pre_repeat_bandwidth: None,
        pre_repeat_spreading_factor: None,
        pre_repeat_coding_rate: None,
        manual_add_contacts: false,
        auto_add_config: 0,
        auto_add_max_hops: 0,
        multi_acks: 2,
        telemetry_mode_base: 2,
        telemetry_mode_loc: 0,
        telemetry_mode_env: 0,
        advert_location_policy: 0,
        last_connected_ms: seed_date(0),
        last_contact_sync: 0,
        pairing_state,
        ocv_preset: Some("liIon".to_owned()),
        applied_radio_preset_id: None,
        custom_ocv_array_string: None,
        endpoints,
        known_regions,
        config_updated_at_ms: 0,
        user_updated_at_ms: 0,
    }
}

pub fn make_contact_frame(
    public_key: [u8; 32],
    name: &str,
    contact_type: ContactType,
    flags: u8,
    last_advertisement_secs: u32,
) -> MeshContact {
    MeshContact {
        public_key,
        contact_type,
        flags: ContactFlags(flags),
        out_path: meshcore::MeshPath::flood(),
        advertised_name: name.to_owned(),
        last_advertisement_secs,
        latitude_e6: 45_500_000,
        longitude_e6: -122_600_000,
        last_modified_secs: 1_700_000_050,
    }
}

pub fn open_temp_store() -> (tempfile::TempDir, SqliteStore) {
    let dir = tempfile::tempdir().expect("tempdir");
    let store = SqliteStore::open(StoragePaths::with_single_dir(dir.path())).expect("open store");
    (dir, store)
}

pub struct TestNormalizer {
    fixed: BTreeSet<UuidBytes>,
    dynamic: BTreeMap<UuidBytes, String>,
    next_counter: u64,
}

impl TestNormalizer {
    pub fn new(seeds: &[UuidBytes]) -> Self {
        Self {
            fixed: seeds.iter().copied().collect(),
            dynamic: BTreeMap::new(),
            next_counter: 1,
        }
    }

    pub fn register_seed(&mut self, id: UuidBytes) {
        self.fixed.insert(id);
    }

    pub fn uuid(&mut self, value: UuidBytes) -> String {
        if self.fixed.contains(&value) {
            return format_uuid_upper(&value);
        }
        if let Some(existing) = self.dynamic.get(&value) {
            return existing.clone();
        }
        let assigned = format!("F0000000-0000-4000-8000-{:012X}", self.next_counter);
        self.next_counter += 1;
        self.dynamic.insert(value, assigned.clone());
        assigned
    }

    pub fn opt_uuid(&mut self, value: Option<UuidBytes>) -> Option<String> {
        value.map(|v| self.uuid(v))
    }

    pub fn epoch(&self, ts_ms: i64) -> i64 {
        if (ts_ms - SENTINEL_RUNTIME_EPOCH_MS).abs() < 5_000 {
            SENTINEL_RUNTIME_EPOCH_MS
        } else {
            ts_ms
        }
    }

    pub fn opt_epoch(&self, ts_ms: Option<i64>) -> Option<i64> {
        ts_ms.map(|v| self.epoch(v))
    }

    pub fn normalize_embedded_uuids(&self, text: &str) -> String {
        let mut out = text.to_owned();
        for (raw, mapped) in &self.dynamic {
            let upper = format_uuid_upper(raw);
            let lower = upper.to_ascii_lowercase();
            out = out.replace(&upper, mapped).replace(&lower, mapped);
        }
        out
    }
}
