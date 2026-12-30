use crate::backup::dto::{
    BluetoothAddress, DeviceDto, NOTIFICATION_LEVEL_MENTIONS_ONLY, PairingState, RadioEndpoint,
    WifiEndpoint,
};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::codec::uuid_v5::derive_radio_id;
use crate::db::{SqliteStore, SyncEntityKind, blob_uuid, query_all, query_exists, query_opt};
use crate::error::StorageError;
use crate::store::{
    DeleteDeviceOutcome, OrphanedSecret, PendingRadioEraseDto, SecretScope, UnreadCounts,
    check_finite,
    sync_meta::{clear_tombstone_tx, mark_sync_dirty_tx, record_tombstone_tx, wall_clock_now_ms},
};
use meshcore::{DeviceCapabilities, SelfInfo};
use rusqlite::{Connection, OptionalExtension, Row, Transaction, params};
use std::collections::BTreeSet;

pub(crate) const RADIO_SELECT_COLS: &str = "radios.radio_id, radios.public_key, radios.node_name, radios.firmware_version, radios.firmware_version_string, radios.manufacturer_name, radios.build_date, radios.max_contacts, radios.max_channels, radios.frequency, radios.bandwidth, radios.spreading_factor, radios.coding_rate, radios.tx_power, radios.max_tx_power, radios.latitude, radios.longitude, COALESCE((SELECT lrs.ble_pin FROM local_radio_state lrs WHERE lrs.radio_id = radios.radio_id), 0), radios.client_repeat, radios.path_hash_mode, radios.default_flood_scope_name, radios.pre_repeat_frequency, radios.pre_repeat_bandwidth, radios.pre_repeat_spreading_factor, radios.pre_repeat_coding_rate, radios.manual_add_contacts, radios.auto_add_config, radios.auto_add_max_hops, radios.multi_acks, radios.telemetry_mode_base, radios.telemetry_mode_loc, radios.telemetry_mode_env, radios.advert_location_policy, COALESCE((SELECT lrs.last_connected_ms FROM local_radio_state lrs WHERE lrs.radio_id = radios.radio_id), 0), COALESCE((SELECT lrs.last_contact_sync_secs FROM local_radio_state lrs WHERE lrs.radio_id = radios.radio_id), 0), COALESCE((SELECT lrs.pairing_state FROM local_radio_state lrs WHERE lrs.radio_id = radios.radio_id), 'imported_unpaired'), radios.ocv_preset, radios.applied_radio_preset_id, radios.custom_ocv_array_string, radios.config_updated_at_ms, radios.user_updated_at_ms";

const RADIO_ORDER_BY_SQL: &str = "COALESCE((SELECT lrs.last_connected_ms FROM local_radio_state lrs WHERE lrs.radio_id = radios.radio_id), 0) DESC, radios.radio_id ASC";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct RadioId(UuidBytes);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct PublicKey32([u8; 32]);

#[derive(Debug, Clone, PartialEq)]
pub struct ConnectRadioOutcome {
    pub device: DeviceDto,
    pub previous_radio_id: Option<UuidBytes>,
    pub previous_public_key: Option<[u8; 32]>,
    pub orphaned_secrets: Vec<OrphanedSecret>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct ImportIdentityOutcome {
    pub device: DeviceDto,
    pub orphaned_secrets: Vec<OrphanedSecret>,
}

pub(crate) fn map_radio_row(row: &Row<'_>) -> Result<DeviceDto, StorageError> {
    let pairing_state_raw: String = row.get(35)?;
    let pairing_state = PairingState::from_sql_str(&pairing_state_raw)?;
    let raw_default_scope: Option<String> = row.get(20)?;
    let default_flood_scope_name = crate::channel_slots::FloodScope::normalize_default_scope_name(
        raw_default_scope.as_deref(),
    );
    crate::db::row_dto!(row => DeviceDto {
        radio_id: u 0, public_key: g 1, node_name: g 2, firmware_version: g 3,
        firmware_version_string: g 4, manufacturer_name: g 5, build_date: g 6, max_contacts: g 7,
        max_channels: g 8, frequency: g 9, bandwidth: g 10, spreading_factor: g 11,
        coding_rate: g 12, tx_power: g 13, max_tx_power: g 14, latitude: g 15, longitude: g 16,
        ble_pin: g 17, client_repeat: g 18, path_hash_mode: g 19,
        default_flood_scope_name = default_flood_scope_name,
        pre_repeat_frequency: g 21, pre_repeat_bandwidth: g 22, pre_repeat_spreading_factor: g 23,
        pre_repeat_coding_rate: g 24, manual_add_contacts: g 25, auto_add_config: g 26,
        auto_add_max_hops: g 27, multi_acks: g 28, telemetry_mode_base: g 29,
        telemetry_mode_loc: g 30, telemetry_mode_env: g 31, advert_location_policy: g 32,
        last_connected_ms: g 33, last_contact_sync: g 34, pairing_state = pairing_state,
        ocv_preset: g 36, applied_radio_preset_id: g 37, custom_ocv_array_string: g 38,
        config_updated_at_ms: g 39, user_updated_at_ms: g 40,
        endpoints = Vec::new(),
        known_regions = Vec::new(),
    })
}

fn normalize_wifi_host(host: &str) -> String {
    host.trim().to_lowercase()
}

pub(crate) fn load_radio_endpoints(
    conn: &Connection,
    radio_id: &UuidBytes,
) -> Result<Vec<RadioEndpoint>, StorageError> {
    let mut keyed = query_all(
        conn,
        "SELECT sort_order, transport_kind, ble_address, display_name
         FROM local_radio_ble_endpoints
         WHERE radio_id = ?1
         ORDER BY sort_order ASC, transport_kind ASC, ble_address ASC;",
        [&radio_id[..]],
        |row| {
            let sort_order: i64 = row.get(0)?;
            let kind: String = row.get(1)?;
            let raw: Vec<u8> = row.get(2)?;
            let address = BluetoothAddress::from_sql(&kind, &raw)?;
            Ok((
                sort_order,
                0u8,
                RadioEndpoint::Bluetooth {
                    address,
                    display_name: row.get(3)?,
                },
            ))
        },
    )?;
    let wifi = query_all(
        conn,
        "SELECT sort_order, host, port, display_name
         FROM radio_wifi_endpoints
         WHERE radio_id = ?1
         ORDER BY sort_order ASC, host_norm ASC, port ASC;",
        [&radio_id[..]],
        |row| {
            let sort_order: i64 = row.get(0)?;
            Ok((
                sort_order,
                1u8,
                RadioEndpoint::Wifi(WifiEndpoint {
                    host: row.get(1)?,
                    port: row.get(2)?,
                    display_name: row.get(3)?,
                }),
            ))
        },
    )?;
    keyed.extend(wifi);
    keyed.sort_by_key(|(sort_order, table_tie, _)| (*sort_order, *table_tie));
    Ok(keyed.into_iter().map(|(_, _, ep)| ep).collect())
}

pub(crate) fn load_radio_regions(
    conn: &Connection,
    radio_id: &UuidBytes,
) -> Result<Vec<String>, StorageError> {
    query_all(
        conn,
        "SELECT name FROM radio_regions WHERE radio_id = ?1 ORDER BY sort_order ASC, name ASC;",
        [&radio_id[..]],
        |r| Ok(r.get(0)?),
    )
}

pub(crate) fn hydrate_device(
    conn: &Connection,
    mut dto: DeviceDto,
) -> Result<DeviceDto, StorageError> {
    dto.endpoints = load_radio_endpoints(conn, &dto.radio_id)?;
    dto.known_regions = load_radio_regions(conn, &dto.radio_id)?;
    Ok(dto)
}

pub(crate) fn insert_radio_endpoints_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    endpoints: &[RadioEndpoint],
) -> Result<(), StorageError> {
    insert_radio_endpoints_with_updated_at_tx(tx, radio_id, endpoints, wall_clock_now_ms())
}

fn insert_radio_endpoints_with_base_order_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    endpoints: &[RadioEndpoint],
    base_sort_order: i64,
    updated_at_ms: i64,
) -> Result<(), StorageError> {
    if endpoints.is_empty() {
        return Ok(());
    }
    let mut ble_stmt = tx.prepare(
        "INSERT OR IGNORE INTO local_radio_ble_endpoints (radio_id, transport_kind, ble_address, display_name, sort_order)
         VALUES (?1, ?2, ?3, ?4, ?5);",
    )?;
    let mut wifi_stmt = tx.prepare(
        "INSERT OR IGNORE INTO radio_wifi_endpoints (radio_id, host, host_norm, port, display_name, sort_order, updated_at_ms)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7);",
    )?;
    for (offset, endpoint) in endpoints.iter().enumerate() {
        let sort_order = base_sort_order.saturating_add(i64::try_from(offset).unwrap_or(i64::MAX));
        match endpoint {
            RadioEndpoint::Bluetooth {
                address,
                display_name,
            } => {
                ble_stmt.execute(params![
                    &radio_id[..],
                    address.sql_transport_kind(),
                    address.as_bytes(),
                    display_name.as_deref(),
                    sort_order,
                ])?;
            }
            RadioEndpoint::Wifi(WifiEndpoint {
                display_name,
                host,
                port,
            }) => {
                let host_norm = normalize_wifi_host(host);
                wifi_stmt.execute(params![
                    &radio_id[..],
                    host.as_str(),
                    host_norm.as_str(),
                    port,
                    display_name.as_deref(),
                    sort_order,
                    updated_at_ms,
                ])?;
            }
        }
    }
    Ok(())
}

pub(crate) fn insert_radio_endpoints_with_updated_at_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    endpoints: &[RadioEndpoint],
    updated_at_ms: i64,
) -> Result<(), StorageError> {
    insert_radio_endpoints_with_base_order_tx(tx, radio_id, endpoints, 0, updated_at_ms)
}

pub(crate) fn replace_radio_endpoints_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    endpoints: &[RadioEndpoint],
) -> Result<(), StorageError> {
    tx.execute(
        "DELETE FROM local_radio_ble_endpoints WHERE radio_id = ?1;",
        [&radio_id[..]],
    )?;
    tx.execute(
        "DELETE FROM radio_wifi_endpoints WHERE radio_id = ?1;",
        [&radio_id[..]],
    )?;
    insert_radio_endpoints_tx(tx, radio_id, endpoints)
}

fn upsert_radio_endpoint_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    endpoint: &RadioEndpoint,
) -> Result<(), StorageError> {
    if endpoint.is_bluetooth() {
        tx.execute(
            "DELETE FROM local_radio_ble_endpoints WHERE radio_id = ?1;",
            [&radio_id[..]],
        )?;
    } else {
        tx.execute(
            "DELETE FROM radio_wifi_endpoints WHERE radio_id = ?1;",
            [&radio_id[..]],
        )?;
    }
    let next_order: i64 = tx.query_row(
        "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM (
             SELECT sort_order FROM local_radio_ble_endpoints WHERE radio_id = ?1
             UNION ALL
             SELECT sort_order FROM radio_wifi_endpoints WHERE radio_id = ?1
         );",
        [&radio_id[..]],
        |r| r.get(0),
    )?;
    insert_radio_endpoints_with_base_order_tx(
        tx,
        radio_id,
        std::slice::from_ref(endpoint),
        next_order,
        wall_clock_now_ms(),
    )
}

pub(crate) fn insert_radio_regions_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    regions: &[String],
) -> Result<(), StorageError> {
    insert_radio_regions_with_updated_at_tx(tx, radio_id, regions, wall_clock_now_ms())
}

pub(crate) fn insert_radio_regions_with_updated_at_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    regions: &[String],
    updated_at_ms: i64,
) -> Result<(), StorageError> {
    if regions.is_empty() {
        return Ok(());
    }
    let mut stmt = tx.prepare(
        "INSERT OR IGNORE INTO radio_regions (radio_id, name, sort_order, updated_at_ms)
         VALUES (?1, ?2, ?3, ?4);",
    )?;
    for (idx, region) in regions.iter().enumerate() {
        stmt.execute(params![
            &radio_id[..],
            region.as_str(),
            i64::try_from(idx).unwrap_or(i64::MAX),
            updated_at_ms,
        ])?;
    }
    Ok(())
}

pub(crate) fn replace_radio_regions_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    regions: &[String],
) -> Result<(), StorageError> {
    tx.execute(
        "DELETE FROM radio_regions WHERE radio_id = ?1;",
        [&radio_id[..]],
    )?;
    insert_radio_regions_tx(tx, radio_id, regions)
}

fn device_matches_wifi_endpoint(dev: &DeviceDto, in_host: &str, in_port: u16) -> bool {
    let norm_in = normalize_wifi_host(in_host);
    dev.endpoints.iter().any(|ep| match ep {
        RadioEndpoint::Wifi(WifiEndpoint { host, port, .. }) => {
            *port == in_port && normalize_wifi_host(host) == norm_in
        }
        RadioEndpoint::Bluetooth { .. } => false,
    })
}

fn has_wifi_endpoint_tx(conn: &Connection, radio_id: &UuidBytes) -> Result<bool, StorageError> {
    query_exists(
        conn,
        "SELECT EXISTS(SELECT 1 FROM radio_wifi_endpoints WHERE radio_id = ?1);",
        [&radio_id[..]],
    )
}

fn radio_id_by_bluetooth_address_tx(
    conn: &Connection,
    address: BluetoothAddress,
) -> Result<Option<UuidBytes>, StorageError> {
    Ok(conn
        .query_row(
            "SELECT radio_id FROM local_radio_ble_endpoints
             WHERE transport_kind = ?1 AND ble_address = ?2
             LIMIT 1;",
            params![address.sql_transport_kind(), address.as_bytes()],
            |r| blob_uuid(r, 0),
        )
        .optional()?)
}

fn map_pending_identity_import_row(
    rid: UuidBytes,
    pk_vec: Vec<u8>,
) -> Result<(UuidBytes, [u8; 32]), StorageError> {
    let pk: [u8; 32] = pk_vec.try_into().map_err(|_| {
        StorageError::InvalidData("invalid local_pending_identity_import public key")
    })?;
    Ok((rid, pk))
}

fn load_pending_identity_import_tx(
    conn: &Connection,
) -> Result<Option<(UuidBytes, [u8; 32])>, StorageError> {
    let Some((rid, pk_vec)) = conn
        .query_row(
            "SELECT radio_id, target_public_key FROM local_pending_identity_import ORDER BY radio_id ASC LIMIT 1;",
            [],
            |r| Ok((blob_uuid(r, 0)?, r.get::<_, Vec<u8>>(1)?)),
        )
        .optional()?
    else {
        return Ok(None);
    };
    map_pending_identity_import_row(rid, pk_vec).map(Some)
}

fn load_pending_identity_import_for_target_tx(
    conn: &Connection,
    target_public_key: &[u8; 32],
) -> Result<Option<(UuidBytes, [u8; 32])>, StorageError> {
    if let Some((rid, pk_vec)) = conn
        .query_row(
            "SELECT radio_id, target_public_key FROM local_pending_identity_import
             WHERE target_public_key = ?1 ORDER BY radio_id ASC LIMIT 1;",
            [&target_public_key[..]],
            |r| Ok((blob_uuid(r, 0)?, r.get::<_, Vec<u8>>(1)?)),
        )
        .optional()?
    {
        return map_pending_identity_import_row(rid, pk_vec).map(Some);
    }
    load_pending_identity_import_tx(conn)
}

fn clear_pending_identity_import_tx(conn: &Connection) -> Result<(), StorageError> {
    conn.execute("DELETE FROM local_pending_identity_import;", [])?;
    Ok(())
}

fn clear_pending_identity_import_for_radio_tx(
    conn: &Connection,
    radio_id: &UuidBytes,
) -> Result<(), StorageError> {
    conn.execute(
        "DELETE FROM local_pending_identity_import WHERE radio_id = ?1;",
        [&radio_id[..]],
    )?;
    Ok(())
}

fn fresh_handshake_dto(
    radio_id: UuidBytes,
    info: &SelfInfo,
    caps: &DeviceCapabilities,
    now_ms: i64,
) -> DeviceDto {
    DeviceDto {
        radio_id,
        public_key: info.public_key.to_vec(),
        node_name: info.name.clone(),
        firmware_version: caps.firmware_version,
        firmware_version_string: caps.version.clone(),
        manufacturer_name: caps.model.clone(),
        build_date: caps.firmware_build.clone(),
        max_contacts: caps.max_contacts,
        max_channels: caps.max_channels,
        frequency: info.radio_frequency_khz,
        bandwidth: info.radio_bandwidth_hz,
        spreading_factor: info.radio_spreading_factor,
        coding_rate: info.radio_coding_rate,
        tx_power: info.tx_power,
        max_tx_power: info.max_tx_power,
        latitude: info.latitude(),
        longitude: info.longitude(),
        ble_pin: caps.ble_pin,
        client_repeat: caps.client_repeat,
        path_hash_mode: caps.path_hash_mode,
        default_flood_scope_name: None,
        pre_repeat_frequency: None,
        pre_repeat_bandwidth: None,
        pre_repeat_spreading_factor: None,
        pre_repeat_coding_rate: None,
        manual_add_contacts: info.other_params.manual_add_contacts,
        auto_add_config: 0,
        auto_add_max_hops: 0,
        multi_acks: info.other_params.multi_acks,
        telemetry_mode_base: info.other_params.telemetry_mode_base,
        telemetry_mode_loc: info.other_params.telemetry_mode_location,
        telemetry_mode_env: info.other_params.telemetry_mode_environment,
        advert_location_policy: info.other_params.advertisement_location_policy,
        last_connected_ms: now_ms,
        last_contact_sync: 0,
        pairing_state: PairingState::Paired,
        ocv_preset: None,
        applied_radio_preset_id: None,
        custom_ocv_array_string: None,
        config_updated_at_ms: now_ms,
        user_updated_at_ms: 0,
        endpoints: Vec::new(),
        known_regions: Vec::new(),
    }
}

fn apply_self_info_fields(dst: &mut DeviceDto, info: &SelfInfo, config_ts_ms: i64) {
    dst.public_key = info.public_key.to_vec();
    dst.node_name = info.name.clone();
    dst.frequency = info.radio_frequency_khz;
    dst.bandwidth = info.radio_bandwidth_hz;
    dst.spreading_factor = info.radio_spreading_factor;
    dst.coding_rate = info.radio_coding_rate;
    dst.tx_power = info.tx_power;
    dst.latitude = info.latitude();
    dst.longitude = info.longitude();
    dst.manual_add_contacts = info.other_params.manual_add_contacts;
    dst.multi_acks = info.other_params.multi_acks;
    dst.telemetry_mode_base = info.other_params.telemetry_mode_base;
    dst.telemetry_mode_loc = info.other_params.telemetry_mode_location;
    dst.telemetry_mode_env = info.other_params.telemetry_mode_environment;
    dst.advert_location_policy = info.other_params.advertisement_location_policy;
    dst.config_updated_at_ms = dst.config_updated_at_ms.max(config_ts_ms);
}

fn apply_handshake_fields(
    dst: &mut DeviceDto,
    info: &SelfInfo,
    caps: &DeviceCapabilities,
    now_ms: i64,
) {
    apply_self_info_fields(dst, info, now_ms);
    dst.firmware_version = caps.firmware_version;
    dst.firmware_version_string = caps.version.clone();
    dst.manufacturer_name = caps.model.clone();
    dst.build_date = caps.firmware_build.clone();
    dst.max_contacts = caps.max_contacts;
    dst.max_channels = caps.max_channels;
    dst.max_tx_power = info.max_tx_power;
    dst.ble_pin = caps.ble_pin;
    dst.client_repeat = caps.client_repeat;
    dst.path_hash_mode = caps.path_hash_mode;
    if !caps.client_repeat {
        dst.pre_repeat_frequency = None;
        dst.pre_repeat_bandwidth = None;
        dst.pre_repeat_spreading_factor = None;
        dst.pre_repeat_coding_rate = None;
    }
    dst.last_connected_ms = now_ms;
    dst.pairing_state = PairingState::Paired;
}

fn upsert_local_radio_state_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    pairing_state: PairingState,
    ble_pin: u32,
    last_connected_ms: i64,
    last_contact_sync_secs: u32,
) -> Result<(), StorageError> {
    tx.execute(
        "INSERT INTO local_radio_state (radio_id, pairing_state, ble_pin, last_connected_ms, last_contact_sync_secs)
         VALUES (?1, ?2, ?3, ?4, ?5)
         ON CONFLICT(radio_id) DO UPDATE SET
             pairing_state = excluded.pairing_state,
             ble_pin = excluded.ble_pin,
             last_connected_ms = excluded.last_connected_ms,
             last_contact_sync_secs = excluded.last_contact_sync_secs;",
        params![
            &radio_id[..],
            pairing_state.as_sql_str(),
            ble_pin,
            last_connected_ms,
            i64::from(last_contact_sync_secs),
        ],
    )?;
    Ok(())
}

fn upsert_radio_row_tx(tx: &Transaction<'_>, dto: &DeviceDto) -> Result<(), StorageError> {
    macro_rules! radio_row_params {
        ($d:expr) => {
            params![
                &$d.radio_id[..],
                &$d.public_key,
                &$d.node_name,
                $d.firmware_version,
                &$d.firmware_version_string,
                &$d.manufacturer_name,
                &$d.build_date,
                $d.max_contacts,
                $d.max_channels,
                $d.frequency,
                $d.bandwidth,
                $d.spreading_factor,
                $d.coding_rate,
                $d.tx_power,
                $d.max_tx_power,
                $d.latitude,
                $d.longitude,
                $d.client_repeat,
                $d.path_hash_mode,
                $d.default_flood_scope_name.as_deref(),
                $d.pre_repeat_frequency,
                $d.pre_repeat_bandwidth,
                $d.pre_repeat_spreading_factor,
                $d.pre_repeat_coding_rate,
                $d.manual_add_contacts,
                $d.auto_add_config,
                $d.auto_add_max_hops,
                $d.multi_acks,
                $d.telemetry_mode_base,
                $d.telemetry_mode_loc,
                $d.telemetry_mode_env,
                $d.advert_location_policy,
                $d.ocv_preset.as_deref(),
                $d.applied_radio_preset_id.as_deref(),
                $d.custom_ocv_array_string.as_deref(),
                $d.config_updated_at_ms,
                $d.user_updated_at_ms,
            ]
        };
    }
    check_finite(dto.latitude, "latitude")?;
    check_finite(dto.longitude, "longitude")?;
    let updated = tx.execute(
        "UPDATE radios SET public_key=?2, node_name=?3, firmware_version=?4, firmware_version_string=?5, manufacturer_name=?6, build_date=?7, max_contacts=?8, max_channels=?9, frequency=?10, bandwidth=?11, spreading_factor=?12, coding_rate=?13, tx_power=?14, max_tx_power=?15, latitude=?16, longitude=?17, client_repeat=?18, path_hash_mode=?19, default_flood_scope_name=?20, pre_repeat_frequency=?21, pre_repeat_bandwidth=?22, pre_repeat_spreading_factor=?23, pre_repeat_coding_rate=?24, manual_add_contacts=?25, auto_add_config=?26, auto_add_max_hops=?27, multi_acks=?28, telemetry_mode_base=?29, telemetry_mode_loc=?30, telemetry_mode_env=?31, advert_location_policy=?32, ocv_preset=?33, applied_radio_preset_id=?34, custom_ocv_array_string=?35, config_updated_at_ms=?36, user_updated_at_ms=?37 WHERE radio_id = ?1;",
        radio_row_params!(dto),
    )?;
    if updated == 0 {
        tx.execute(
            "INSERT INTO radios (radio_id, public_key, node_name, firmware_version, firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude, client_repeat, path_hash_mode, default_flood_scope_name, pre_repeat_frequency, pre_repeat_bandwidth, pre_repeat_spreading_factor, pre_repeat_coding_rate, manual_add_contacts, auto_add_config, auto_add_max_hops, multi_acks, telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env, advert_location_policy, ocv_preset, applied_radio_preset_id, custom_ocv_array_string, config_updated_at_ms, user_updated_at_ms) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24,?25,?26,?27,?28,?29,?30,?31,?32,?33,?34,?35,?36,?37);",
            radio_row_params!(dto),
        )?;
    }
    upsert_local_radio_state_tx(
        tx,
        &dto.radio_id,
        dto.pairing_state,
        dto.ble_pin,
        dto.last_connected_ms,
        dto.last_contact_sync,
    )
}

fn ensure_radio_exists_tx(conn: &Connection, radio_id: &UuidBytes) -> Result<(), StorageError> {
    if !query_exists(
        conn,
        "SELECT EXISTS(SELECT 1 FROM radios WHERE radio_id = ?1);",
        [&radio_id[..]],
    )? {
        return Err(StorageError::DeviceNotFound);
    }
    Ok(())
}

fn radio_has_persisted_history_tx(
    conn: &Connection,
    radio_id: RadioId,
) -> Result<bool, StorageError> {
    query_exists(
        conn,
        "SELECT EXISTS(SELECT 1 FROM messages WHERE radio_id = ?1)
             OR EXISTS(SELECT 1 FROM contacts WHERE radio_id = ?1)
             OR EXISTS(SELECT 1 FROM channels WHERE radio_id = ?1)
             OR EXISTS(SELECT 1 FROM room_memberships WHERE radio_id = ?1)
             OR EXISTS(SELECT 1 FROM remote_admin_targets WHERE radio_id = ?1)
             OR EXISTS(SELECT 1 FROM saved_trace_paths WHERE radio_id = ?1)
             OR EXISTS(SELECT 1 FROM blocked_channel_senders WHERE radio_id = ?1)
             OR EXISTS(SELECT 1 FROM local_discovered_nodes WHERE radio_id = ?1)
             OR EXISTS(SELECT 1 FROM local_rx_log_entries WHERE radio_id = ?1);",
        [&radio_id.0[..]],
    )
}

fn record_radio_key_rotation_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    old_pk: &[u8],
    new_pk: &[u8],
    recorded_at_ms: i64,
) -> Result<(), StorageError> {
    for pk in [old_pk, new_pk] {
        if pk.len() == 32 {
            tx.execute(
                "INSERT OR REPLACE INTO radio_key_aliases (public_key, radio_id, recorded_at_ms)
                 VALUES (?1, ?2, ?3);",
                params![pk, &radio_id[..], recorded_at_ms],
            )?;
        }
    }
    if old_pk != new_pk
        && let (Some(old_vpk), Some(new_vpk)) = (
            mc1_codecs::zc_vcontact_public_key(old_pk),
            mc1_codecs::zc_vcontact_public_key(new_pk),
        )
        && old_vpk != new_vpk
    {
        let old_vcid: Option<UuidBytes> = tx
            .query_row(
                "SELECT id FROM contacts WHERE radio_id = ?1 AND public_key = ?2 LIMIT 1;",
                params![&radio_id[..], &old_vpk[..]],
                |r| blob_uuid(r, 0),
            )
            .optional()?;
        if let Some(old_id) = old_vcid {
            let existing_new_vcid: Option<UuidBytes> = tx
                .query_row(
                    "SELECT id FROM contacts WHERE radio_id = ?1 AND public_key = ?2 LIMIT 1;",
                    params![&radio_id[..], &new_vpk[..]],
                    |r| blob_uuid(r, 0),
                )
                .optional()?;
            if let Some(new_id) = existing_new_vcid {
                if new_id != old_id {
                    tx.execute(
                        "UPDATE messages SET contact_id = ?2 WHERE contact_id = ?1;",
                        params![&old_id[..], &new_id[..]],
                    )?;
                    tx.execute(
                        "UPDATE reactions SET contact_id = ?2 WHERE contact_id = ?1;",
                        params![&old_id[..], &new_id[..]],
                    )?;
                    tx.execute(
                        "UPDATE local_pending_sends SET contact_id = ?2 WHERE contact_id = ?1;",
                        params![&old_id[..], &new_id[..]],
                    )?;
                    tx.execute(
                        "UPDATE local_pending_reactions SET contact_id = ?2 WHERE contact_id = ?1;",
                        params![&old_id[..], &new_id[..]],
                    )?;
                    tx.execute(
                        "UPDATE local_recently_blocked_messages SET contact_id = ?2 WHERE contact_id = ?1;",
                        params![&old_id[..], &new_id[..]],
                    )?;
                    tx.execute("DELETE FROM contacts WHERE id = ?1;", [&old_id[..]])?;
                    crate::store::contacts::recompute_contact_conversation_stats_tx(tx, &new_id)?;
                    mark_sync_dirty_tx(tx, SyncEntityKind::Contacts, &new_id)?;
                }
            } else {
                tx.execute(
                    "UPDATE contacts SET public_key = ?2, user_updated_at_ms = MAX(user_updated_at_ms, ?3) WHERE id = ?1;",
                    params![&old_id[..], &new_vpk[..], recorded_at_ms],
                )?;
                mark_sync_dirty_tx(tx, SyncEntityKind::Contacts, &old_id)?;
            }
        }
    }
    Ok(())
}

struct ReconciledRadioIdentity {
    radio_id: RadioId,
    previous_radio_id: Option<RadioId>,
    previous_public_key: Option<PublicKey32>,
    orphaned_secrets: Vec<OrphanedSecret>,
    adopted_shell_radio_id: Option<UuidBytes>,
}

fn displace_bluetooth_endpoint_tx(
    tx: &Transaction<'_>,
    existing_rid: &UuidBytes,
) -> Result<(), StorageError> {
    if is_radio_erase_pending_tx(tx, existing_rid)? {
        return Err(StorageError::RadioErasePending);
    }
    tx.execute(
        "DELETE FROM local_radio_ble_endpoints WHERE radio_id = ?1;",
        [&existing_rid[..]],
    )?;
    if !has_wifi_endpoint_tx(tx, existing_rid)? {
        tx.execute(
            "UPDATE local_radio_state SET pairing_state = 'ghost' WHERE radio_id = ?1 AND pairing_state = 'paired';",
            [&existing_rid[..]],
        )?;
    }
    Ok(())
}

fn displace_conflicting_bluetooth_address_tx(
    tx: &Transaction<'_>,
    address: BluetoothAddress,
    incoming_radio_id: RadioId,
) -> Result<(), StorageError> {
    let Some(existing_rid) = radio_id_by_bluetooth_address_tx(tx, address)? else {
        return Ok(());
    };
    if existing_rid == incoming_radio_id.0 {
        return Ok(());
    }
    displace_bluetooth_endpoint_tx(tx, &existing_rid)
}

fn reconcile_endpoint_collision_tx(
    tx: &Transaction<'_>,
    cur: &DeviceDto,
    mut target: DeviceDto,
    self_info: &SelfInfo,
    caps: &DeviceCapabilities,
    now_ms: i64,
) -> Result<ReconciledRadioIdentity, StorageError> {
    let prev_pk = <[u8; 32]>::try_from(cur.public_key.as_slice())
        .ok()
        .map(PublicKey32);
    let target_old_pk = target.public_key.clone();
    let target_is_paired = target.pairing_state == PairingState::Paired;
    let cur_has_history = radio_has_persisted_history_tx(tx, RadioId(cur.radio_id))?;
    if target_is_paired || cur_has_history {
        if is_radio_erase_pending_tx(tx, &target.radio_id)? {
            return Err(StorageError::RadioErasePending);
        }
        displace_bluetooth_endpoint_tx(tx, &cur.radio_id)?;
        if !target_is_paired {
            copy_missing_local_presets(cur, &mut target);
        }
        apply_handshake_fields(&mut target, self_info, caps, now_ms);
        upsert_radio_row_tx(tx, &target)?;
        if target_old_pk.as_slice() != self_info.public_key.as_slice() {
            record_radio_key_rotation_tx(
                tx,
                &target.radio_id,
                &target_old_pk,
                &self_info.public_key,
                now_ms,
            )?;
        }
        return Ok(ReconciledRadioIdentity {
            radio_id: RadioId(target.radio_id),
            previous_radio_id: Some(RadioId(cur.radio_id)),
            previous_public_key: prev_pk,
            orphaned_secrets: Vec::new(),
            adopted_shell_radio_id: None,
        });
    }
    copy_missing_local_presets(cur, &mut target);
    apply_handshake_fields(&mut target, self_info, caps, now_ms);
    let orphaned_secrets = adopt_ghost_tx(tx, cur, &target)?;
    if target_old_pk.as_slice() != self_info.public_key.as_slice() {
        record_radio_key_rotation_tx(
            tx,
            &target.radio_id,
            &target_old_pk,
            &self_info.public_key,
            now_ms,
        )?;
    }
    Ok(ReconciledRadioIdentity {
        radio_id: RadioId(target.radio_id),
        previous_radio_id: Some(RadioId(cur.radio_id)),
        previous_public_key: prev_pk,
        orphaned_secrets,
        adopted_shell_radio_id: Some(cur.radio_id),
    })
}

pub(crate) fn save_device_tx(tx: &Transaction<'_>, dto: &DeviceDto) -> Result<(), StorageError> {
    if is_radio_erase_pending_tx(tx, &dto.radio_id)? {
        return Err(StorageError::RadioErasePending);
    }
    if let Some(addr) = dto.bluetooth_address() {
        displace_conflicting_bluetooth_address_tx(tx, addr, RadioId(dto.radio_id))?;
    }
    upsert_radio_row_tx(tx, dto)?;
    replace_radio_endpoints_tx(tx, &dto.radio_id, &dto.endpoints)?;
    replace_radio_regions_tx(tx, &dto.radio_id, &dto.known_regions)?;
    clear_tombstone_tx(tx, SyncEntityKind::Radios, &dto.radio_id)?;
    mark_sync_dirty_tx(tx, SyncEntityKind::Radios, &dto.radio_id)
}

pub(crate) fn query_device_opt(
    conn: &Connection,
    where_clause: &str,
    param: &dyn rusqlite::ToSql,
) -> Result<Option<DeviceDto>, StorageError> {
    let sql = format!(
        "SELECT {RADIO_SELECT_COLS} FROM radios WHERE {where_clause} ORDER BY {RADIO_ORDER_BY_SQL} LIMIT 1;"
    );
    let Some(dto) = query_opt(conn, &sql, [param], map_radio_row)? else {
        return Ok(None);
    };
    Ok(Some(hydrate_device(conn, dto)?))
}

pub(crate) fn query_device_by_pk_or_alias_opt(
    conn: &Connection,
    public_key: &[u8],
) -> Result<Option<DeviceDto>, StorageError> {
    if let Some(dev) = query_device_opt(conn, "public_key = ?1", &public_key)? {
        return Ok(Some(dev));
    }
    let Some(aliased_rid) = conn
        .query_row(
            "SELECT radio_id FROM radio_key_aliases WHERE public_key = ?1 LIMIT 1;",
            [public_key],
            |r| blob_uuid(r, 0),
        )
        .optional()?
    else {
        return Ok(None);
    };
    query_device_opt(conn, "radio_id = ?1", &&aliased_rid[..])
}

impl SqliteStore {
    pub fn save_device(&self, dto: &DeviceDto) -> Result<(), StorageError> {
        self.with_write_tx(|tx| save_device_tx(tx, dto))
    }

    pub fn update_device_ble_pin(
        &self,
        radio_id: UuidBytes,
        ble_pin: u32,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            if !query_exists(
                tx,
                "SELECT EXISTS(SELECT 1 FROM radios WHERE radio_id = ?1);",
                [&radio_id[..]],
            )? {
                return Ok(());
            }
            tx.execute(
                "INSERT INTO local_radio_state (radio_id, pairing_state, ble_pin, last_connected_ms, last_contact_sync_secs)
                 VALUES (?1, 'paired', ?2, 0, 0)
                 ON CONFLICT(radio_id) DO UPDATE SET ble_pin = excluded.ble_pin;",
                params![&radio_id[..], ble_pin],
            )?;
            Ok(())
        })
    }

    pub fn update_device_auto_add_config(
        &self,
        radio_id: UuidBytes,
        bitmask: u8,
        max_hops: u8,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            let now_ms = wall_clock_now_ms();
            let updated = tx.execute(
                "UPDATE radios SET auto_add_config = ?2, auto_add_max_hops = ?3, config_updated_at_ms = MAX(config_updated_at_ms, ?4) WHERE radio_id = ?1;",
                params![&radio_id[..], i64::from(bitmask), i64::from(max_hops), now_ms],
            )?;
            if updated == 0 {
                return Err(StorageError::DeviceNotFound);
            }
            mark_sync_dirty_tx(tx, SyncEntityKind::Radios, &radio_id)
        })
    }

    pub fn update_device_ocv_settings(
        &self,
        radio_id: UuidBytes,
        preset: &str,
        custom_array: Option<&str>,
    ) -> Result<Option<DeviceDto>, StorageError> {
        self.with_write_tx(|tx| {
            let now_ms = wall_clock_now_ms();
            let updated = tx.execute(
                "UPDATE radios SET ocv_preset = ?2, custom_ocv_array_string = ?3, user_updated_at_ms = MAX(user_updated_at_ms, ?4) WHERE radio_id = ?1;",
                params![&radio_id[..], preset, custom_array, now_ms],
            )?;
            if updated == 0 {
                return Ok(None);
            }
            mark_sync_dirty_tx(tx, SyncEntityKind::Radios, &radio_id)?;
            query_device_opt(tx, "radio_id = ?1", &&radio_id[..])
        })
    }

    pub fn update_device_last_contact_sync(
        &self,
        radio_id: UuidBytes,
        timestamp: u32,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            ensure_radio_exists_tx(tx, &radio_id)?;
            tx.execute(
                "INSERT INTO local_radio_state (radio_id, pairing_state, ble_pin, last_connected_ms, last_contact_sync_secs)
                 VALUES (?1, 'paired', 0, 0, ?2)
                 ON CONFLICT(radio_id) DO UPDATE SET last_contact_sync_secs = excluded.last_contact_sync_secs;",
                params![&radio_id[..], i64::from(timestamp)],
            )?;
            Ok(())
        })
    }

    pub fn update_device_last_connected(
        &self,
        radio_id: UuidBytes,
        last_connected_ms: i64,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            ensure_radio_exists_tx(tx, &radio_id)?;
            tx.execute(
                "INSERT INTO local_radio_state (radio_id, pairing_state, ble_pin, last_connected_ms, last_contact_sync_secs)
                 VALUES (?1, 'paired', 0, ?2, 0)
                 ON CONFLICT(radio_id) DO UPDATE SET last_connected_ms = excluded.last_connected_ms;",
                params![&radio_id[..], last_connected_ms],
            )?;
            Ok(())
        })
    }

    pub fn add_device_known_region(
        &self,
        radio_id: UuidBytes,
        region: &str,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            ensure_radio_exists_tx(tx, &radio_id)?;
            let now_ms = wall_clock_now_ms();
            let next_order: i64 = tx.query_row(
                "SELECT COALESCE(MAX(sort_order) + 1, 0) FROM radio_regions WHERE radio_id = ?1;",
                [&radio_id[..]],
                |r| r.get(0),
            )?;
            let inserted = tx.execute(
                "INSERT OR IGNORE INTO radio_regions (radio_id, name, sort_order, updated_at_ms)
                 VALUES (?1, ?2, ?3, ?4);",
                params![&radio_id[..], region, next_order, now_ms],
            )?;
            if inserted > 0 {
                tx.execute(
                    "UPDATE radios SET user_updated_at_ms = MAX(user_updated_at_ms, ?2) WHERE radio_id = ?1;",
                    params![&radio_id[..], now_ms],
                )?;
                mark_sync_dirty_tx(tx, SyncEntityKind::Radios, &radio_id)?;
            }
            Ok(())
        })
    }

    pub fn remove_device_known_region(
        &self,
        radio_id: UuidBytes,
        region: &str,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            ensure_radio_exists_tx(tx, &radio_id)?;
            let now_ms = wall_clock_now_ms();
            tx.execute(
                "DELETE FROM radio_regions WHERE radio_id = ?1 AND name = ?2;",
                params![&radio_id[..], region],
            )?;
            tx.execute(
                "UPDATE radios SET default_flood_scope_name = NULL, user_updated_at_ms = MAX(user_updated_at_ms, ?3)
                 WHERE radio_id = ?1 AND default_flood_scope_name = ?2;",
                params![&radio_id[..], region, now_ms],
            )?;
            let scope = crate::channel_slots::FloodScope::named(region);
            if let crate::channel_slots::FloodScope::Named(ref norm_name) = scope {
                if norm_name != region {
                    tx.execute(
                        "UPDATE radios SET default_flood_scope_name = NULL, user_updated_at_ms = MAX(user_updated_at_ms, ?3)
                         WHERE radio_id = ?1 AND default_flood_scope_name = ?2;",
                        params![&radio_id[..], norm_name.as_str(), now_ms],
                    )?;
                }
                tx.execute(
                    "UPDATE channels SET flood_scope = 'inherit', user_updated_at_ms = MAX(user_updated_at_ms, ?3)
                     WHERE radio_id = ?1 AND flood_scope = ?2;",
                    params![&radio_id[..], scope.to_sql_string(), now_ms],
                )?;
            }
            tx.execute(
                "UPDATE radios SET user_updated_at_ms = MAX(user_updated_at_ms, ?2) WHERE radio_id = ?1;",
                params![&radio_id[..], now_ms],
            )?;
            mark_sync_dirty_tx(tx, SyncEntityKind::Radios, &radio_id)?;
            Ok(())
        })
    }

    pub fn delete_device(&self, radio_id: UuidBytes) -> Result<DeleteDeviceOutcome, StorageError> {
        let mut writer = self.lock_writer()?;
        let crate::db::pool::WriterState {
            conn,
            pre_advert_log_rx_hops,
            rx_log_inserts,
        } = &mut *writer;
        let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        if !query_exists(
            &tx,
            "SELECT EXISTS(SELECT 1 FROM radios WHERE radio_id = ?1);",
            [&radio_id[..]],
        )? {
            return Ok(DeleteDeviceOutcome {
                deleted: false,
                orphaned_secrets: Vec::new(),
            });
        }
        if is_radio_erase_pending_tx(&tx, &radio_id)? {
            return Err(StorageError::RadioErasePending);
        }
        let orphaned_secrets = delete_radio_and_cleanup_shared_tx(&tx, &radio_id)?;
        record_tombstone_tx(
            &tx,
            SyncEntityKind::Radios,
            &radio_id,
            Some(&radio_id),
            wall_clock_now_ms(),
        )?;
        tx.commit()?;
        pre_advert_log_rx_hops.clear_for_radio(&radio_id);
        rx_log_inserts.remove(&radio_id);
        Ok(DeleteDeviceOutcome {
            deleted: true,
            orphaned_secrets,
        })
    }

    pub fn update_device_pre_repeat_settings(
        &self,
        radio_id: UuidBytes,
        frequency: Option<u32>,
        bandwidth: Option<u32>,
        spreading_factor: Option<u8>,
        coding_rate: Option<u8>,
    ) -> Result<bool, StorageError> {
        self.with_write_tx(|tx| {
            let now_ms = wall_clock_now_ms();
            let updated = tx.execute(
                "UPDATE radios SET pre_repeat_frequency = ?2, pre_repeat_bandwidth = ?3, pre_repeat_spreading_factor = ?4, pre_repeat_coding_rate = ?5, config_updated_at_ms = MAX(config_updated_at_ms, ?6) WHERE radio_id = ?1;",
                params![
                    &radio_id[..],
                    frequency,
                    bandwidth,
                    spreading_factor,
                    coding_rate,
                    now_ms,
                ],
            )?;
            if updated > 0 {
                mark_sync_dirty_tx(tx, SyncEntityKind::Radios, &radio_id)?;
                Ok(true)
            } else {
                Ok(false)
            }
        })
    }

    pub fn remove_bluetooth_method(
        &self,
        address: BluetoothAddress,
    ) -> Result<Option<DeviceDto>, StorageError> {
        self.with_write_tx(|tx| {
            let Some(radio_id) = tx
                .query_row(
                    "SELECT e.radio_id FROM local_radio_ble_endpoints e
                     WHERE e.transport_kind = ?1 AND e.ble_address = ?2
                       AND EXISTS (
                           SELECT 1 FROM radio_wifi_endpoints w
                           WHERE w.radio_id = e.radio_id
                       )
                     LIMIT 1;",
                    params![address.sql_transport_kind(), address.as_bytes()],
                    |r| blob_uuid(r, 0),
                )
                .optional()?
            else {
                return Ok(None);
            };
            tx.execute(
                "DELETE FROM local_radio_ble_endpoints WHERE radio_id = ?1;",
                [&radio_id[..]],
            )?;
            query_device_opt(tx, "radio_id = ?1", &&radio_id[..])
        })
    }

    pub fn update_connection_device<F>(
        &self,
        radio_id: UuidBytes,
        update: F,
    ) -> Result<bool, StorageError>
    where
        F: FnOnce(DeviceDto) -> Option<DeviceDto>,
    {
        self.with_write_tx(|tx| {
            let Some(current) = query_device_opt(tx, "radio_id = ?1", &&radio_id[..])? else {
                return Ok(false);
            };
            let Some(mut updated) = update(current.clone()) else {
                return Ok(false);
            };
            let now_ms = wall_clock_now_ms();
            if (updated.default_flood_scope_name != current.default_flood_scope_name
                || updated.applied_radio_preset_id != current.applied_radio_preset_id
                || updated.ocv_preset != current.ocv_preset
                || updated.custom_ocv_array_string != current.custom_ocv_array_string
                || updated.known_regions != current.known_regions)
                && updated.user_updated_at_ms == current.user_updated_at_ms
            {
                updated.user_updated_at_ms = updated.user_updated_at_ms.max(now_ms);
            }
            if (updated.node_name != current.node_name
                || updated.frequency != current.frequency
                || updated.bandwidth != current.bandwidth
                || updated.spreading_factor != current.spreading_factor
                || updated.coding_rate != current.coding_rate
                || updated.tx_power != current.tx_power
                || updated.latitude != current.latitude
                || updated.longitude != current.longitude
                || updated.client_repeat != current.client_repeat
                || updated.path_hash_mode != current.path_hash_mode
                || updated.manual_add_contacts != current.manual_add_contacts
                || updated.auto_add_config != current.auto_add_config
                || updated.auto_add_max_hops != current.auto_add_max_hops
                || updated.multi_acks != current.multi_acks
                || updated.telemetry_mode_base != current.telemetry_mode_base
                || updated.telemetry_mode_loc != current.telemetry_mode_loc
                || updated.telemetry_mode_env != current.telemetry_mode_env
                || updated.advert_location_policy != current.advert_location_policy)
                && updated.config_updated_at_ms == current.config_updated_at_ms
            {
                updated.config_updated_at_ms = updated.config_updated_at_ms.max(now_ms);
            }
            save_device_tx(tx, &updated)?;
            Ok(true)
        })
    }

    pub fn connect_radio(
        &self,
        endpoint: Option<RadioEndpoint>,
        self_info: &SelfInfo,
        caps: &DeviceCapabilities,
        now_ms: i64,
    ) -> Result<ConnectRadioOutcome, StorageError> {
        check_finite(self_info.latitude(), "latitude")?;
        check_finite(self_info.longitude(), "longitude")?;
        let mut writer = self.lock_writer()?;
        let crate::db::pool::WriterState {
            conn,
            pre_advert_log_rx_hops,
            rx_log_inserts,
        } = &mut *writer;
        let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        let incoming_wifi = match endpoint.as_ref() {
            Some(RadioEndpoint::Wifi(WifiEndpoint { host, port, .. })) => {
                Some((host.as_str(), *port))
            }
            _ => None,
        };
        let incoming_ble = match endpoint.as_ref() {
            Some(RadioEndpoint::Bluetooth { address, .. }) => Some(*address),
            _ => None,
        };
        let is_wifi = incoming_wifi.is_some();
        let pending = load_pending_identity_import_for_target_tx(&tx, &self_info.public_key)?;
        let by_pk = query_device_by_pk_or_alias_opt(&tx, &self_info.public_key[..])?;
        let mut pending_endpoint_matched = false;
        let by_endpoint = if let (Some((pending_rid, target_pk)), Some((in_host, in_port))) =
            (pending, incoming_wifi)
            && self_info.public_key == target_pk
            && !is_radio_erase_pending_tx(&tx, &pending_rid)?
            && let Some(cur) = query_device_opt(&tx, "radio_id = ?1", &&pending_rid[..])?
            && device_matches_wifi_endpoint(&cur, in_host, in_port)
        {
            pending_endpoint_matched = true;
            let can_adopt_by_pk = match by_pk.as_ref() {
                None => true,
                Some(target) if target.radio_id == cur.radio_id => true,
                Some(target) => match check_adoptable_target_tx(&tx, target) {
                    Ok(()) => true,
                    Err(StorageError::RadioErasePending | StorageError::InvalidData(_)) => false,
                    Err(err) => return Err(err),
                },
            };
            can_adopt_by_pk.then_some(cur)
        } else if let Some(addr) = incoming_ble {
            match radio_id_by_bluetooth_address_tx(&tx, addr)? {
                Some(rid) => query_device_opt(&tx, "radio_id = ?1", &&rid[..])?,
                None => None,
            }
        } else {
            None
        };

        let mut adopted_shell_radio_id = None;
        let (radio_id, previous_radio_id, previous_public_key, orphaned_secrets) =
            match (by_endpoint, by_pk) {
                (None, None) => {
                    let derived = derive_radio_id(&self_info.public_key);
                    let radio_id = if query_exists(
                        &tx,
                        "SELECT EXISTS(SELECT 1 FROM radios WHERE radio_id = ?1);",
                        [&derived[..]],
                    )? {
                        new_uuid_v4()?
                    } else {
                        derived
                    };
                    let fresh = fresh_handshake_dto(radio_id, self_info, caps, now_ms);
                    upsert_radio_row_tx(&tx, &fresh)?;
                    (radio_id, None, None, Vec::new())
                }
                (Some(cur), Some(target)) if cur.radio_id != target.radio_id => {
                    let reconciled = reconcile_endpoint_collision_tx(
                        &tx, &cur, target, self_info, caps, now_ms,
                    )?;
                    adopted_shell_radio_id = reconciled.adopted_shell_radio_id;
                    (
                        reconciled.radio_id.0,
                        reconciled.previous_radio_id.map(|r| r.0),
                        reconciled.previous_public_key.map(|k| k.0),
                        reconciled.orphaned_secrets,
                    )
                }
                (Some(mut row), _) | (None, Some(mut row)) => {
                    if is_radio_erase_pending_tx(&tx, &row.radio_id)? {
                        return Err(StorageError::RadioErasePending);
                    }
                    let prev_pk_vec = row.public_key.clone();
                    let prev_pk = <[u8; 32]>::try_from(prev_pk_vec.as_slice()).ok();
                    let rid = row.radio_id;
                    apply_handshake_fields(&mut row, self_info, caps, now_ms);
                    upsert_radio_row_tx(&tx, &row)?;
                    if prev_pk_vec.as_slice() != self_info.public_key.as_slice() {
                        record_radio_key_rotation_tx(
                            &tx,
                            &rid,
                            &prev_pk_vec,
                            &self_info.public_key,
                            now_ms,
                        )?;
                    }
                    (rid, Some(rid), prev_pk, Vec::new())
                }
            };

        clear_tombstone_tx(&tx, SyncEntityKind::Radios, &radio_id)?;
        mark_sync_dirty_tx(&tx, SyncEntityKind::Radios, &radio_id)?;

        if let Some((pending_rid, target_pk)) = pending
            && (pending_endpoint_matched
                || radio_id == pending_rid
                || previous_radio_id == Some(pending_rid)
                || (!is_wifi && self_info.public_key == target_pk))
        {
            clear_pending_identity_import_for_radio_tx(&tx, &pending_rid)?;
        }

        if let Some(ref ep) = endpoint {
            if let RadioEndpoint::Bluetooth { address, .. } = ep {
                displace_conflicting_bluetooth_address_tx(&tx, *address, RadioId(radio_id))?;
            }
            upsert_radio_endpoint_tx(&tx, &radio_id, ep)?;
        }
        let device = query_device_opt(&tx, "radio_id = ?1", &&radio_id[..])?
            .ok_or(StorageError::DeviceNotFound)?;
        tx.commit()?;
        if let Some(shell_rid) = adopted_shell_radio_id {
            pre_advert_log_rx_hops.clear_for_radio(&shell_rid);
            rx_log_inserts.remove(&shell_rid);
        }
        Ok(ConnectRadioOutcome {
            device,
            previous_radio_id,
            previous_public_key,
            orphaned_secrets,
        })
    }

    pub fn update_device_wifi_endpoint(
        &self,
        radio_id: UuidBytes,
        host: String,
        port: u16,
        display_name: Option<String>,
    ) -> Result<bool, StorageError> {
        self.with_write_tx(|tx| {
            if !query_exists(
                tx,
                "SELECT EXISTS(SELECT 1 FROM radios WHERE radio_id = ?1);",
                [&radio_id[..]],
            )? {
                return Ok(false);
            }
            let existing_name: Option<String> = if display_name.is_none() {
                tx.query_row(
                    "SELECT display_name FROM radio_wifi_endpoints
                     WHERE radio_id = ?1 AND display_name IS NOT NULL
                     ORDER BY sort_order ASC, host_norm ASC, port ASC LIMIT 1;",
                    [&radio_id[..]],
                    |r| r.get(0),
                )
                .optional()?
                .flatten()
            } else {
                None
            };
            let endpoint = RadioEndpoint::Wifi(WifiEndpoint {
                display_name: display_name.or(existing_name),
                host,
                port,
            });
            upsert_radio_endpoint_tx(tx, &radio_id, &endpoint)?;
            let now_ms = wall_clock_now_ms();
            tx.execute(
                "UPDATE radios SET user_updated_at_ms = MAX(user_updated_at_ms, ?2) WHERE radio_id = ?1;",
                params![&radio_id[..], now_ms],
            )?;
            mark_sync_dirty_tx(tx, SyncEntityKind::Radios, &radio_id)?;
            Ok(true)
        })
    }
}

impl SqliteStore {
    pub fn fetch_devices(&self) -> Result<Vec<DeviceDto>, StorageError> {
        let sql = format!("SELECT {RADIO_SELECT_COLS} FROM radios ORDER BY {RADIO_ORDER_BY_SQL};");
        self.with_read_tx(|tx| {
            let rows = query_all(tx, &sql, [], map_radio_row)?;
            rows.into_iter().map(|d| hydrate_device(tx, d)).collect()
        })
    }

    pub fn fetch_device_by_radio_id(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Option<DeviceDto>, StorageError> {
        self.with_read_tx(|tx| query_device_opt(tx, "radio_id = ?1", &&radio_id[..]))
    }

    pub fn fetch_device_by_public_key(
        &self,
        public_key: &[u8],
    ) -> Result<Option<DeviceDto>, StorageError> {
        self.with_read_tx(|tx| query_device_by_pk_or_alias_opt(tx, public_key))
    }

    pub fn fetch_device_by_bluetooth_address(
        &self,
        address: BluetoothAddress,
    ) -> Result<Option<DeviceDto>, StorageError> {
        self.with_read_tx(|tx| {
            let Some(radio_id) = radio_id_by_bluetooth_address_tx(tx, address)? else {
                return Ok(None);
            };
            query_device_opt(tx, "radio_id = ?1", &&radio_id[..])
        })
    }

    pub fn get_total_unread_counts(
        &self,
        radio_id: UuidBytes,
    ) -> Result<UnreadCounts, StorageError> {
        self.with_read_tx(|conn| {
            let contacts: i64 = conn.query_row(
                "SELECT COALESCE(SUM(MAX(unread_count, has_unread_reminder)), 0)
                 FROM contacts
                 WHERE radio_id = ?1
                   AND (unread_count > 0 OR has_unread_reminder != 0)
                   AND is_muted = 0
                   AND is_blocked = 0
                   AND type_raw_value != 2;",
                [&radio_id[..]],
                |r| r.get(0),
            )?;
            let channels: i64 = conn.query_row(
                "SELECT COALESCE(SUM(CASE WHEN notification_level = ?2 THEN unread_mention_count ELSE MAX(unread_count, has_unread_reminder) END), 0)
                 FROM channels
                 WHERE radio_id = ?1
                   AND notification_level != 0
                   AND (unread_count > 0 OR unread_mention_count > 0 OR has_unread_reminder != 0);",
                params![&radio_id[..], NOTIFICATION_LEVEL_MENTIONS_ONLY],
                |r| r.get(0),
            )?;
            let rooms: i64 = conn.query_row(
                "SELECT COALESCE(SUM(MAX(unread_count, has_unread_reminder)), 0)
                 FROM room_memberships
                 WHERE radio_id = ?1
                   AND notification_level != 0
                   AND (unread_count > 0 OR has_unread_reminder != 0);",
                [&radio_id[..]],
                |r| r.get(0),
            )?;
            Ok(UnreadCounts { contacts, channels, rooms })
        })
    }
}

fn load_identity_import_source_tx(
    conn: &Connection,
    expected_radio_id: UuidBytes,
    expected_public_key: [u8; 32],
) -> Result<Option<DeviceDto>, StorageError> {
    let Some(cur) = query_device_opt(conn, "radio_id = ?1", &&expected_radio_id[..])? else {
        return Ok(None);
    };
    if cur.public_key.as_slice() != expected_public_key.as_slice() || cur.endpoints.is_empty() {
        return Ok(None);
    }
    if is_radio_erase_pending_tx(conn, &cur.radio_id)? {
        return Err(StorageError::RadioErasePending);
    }
    Ok(Some(cur))
}

fn check_adoptable_target_tx(conn: &Connection, target: &DeviceDto) -> Result<(), StorageError> {
    if is_radio_erase_pending_tx(conn, &target.radio_id)? {
        return Err(StorageError::RadioErasePending);
    }
    if target.pairing_state == PairingState::Paired {
        return Err(StorageError::InvalidData(
            "public key belongs to another paired radio",
        ));
    }
    Ok(())
}

fn adopt_ghost_tx(
    tx: &Transaction<'_>,
    cur: &DeviceDto,
    updated_ghost: &DeviceDto,
) -> Result<Vec<OrphanedSecret>, StorageError> {
    if is_radio_erase_pending_tx(tx, &cur.radio_id)? {
        return Err(StorageError::RadioErasePending);
    }
    let stored_ghost = query_device_opt(tx, "radio_id = ?1", &&updated_ghost.radio_id[..])?
        .ok_or(StorageError::DeviceNotFound)?;
    check_adoptable_target_tx(tx, &stored_ghost)?;
    let mut merged_endpoints = cur.endpoints.clone();
    if !merged_endpoints.is_empty()
        && !merged_endpoints.iter().any(|ep| !ep.is_bluetooth())
        && let Some(wifi) = updated_ghost.endpoints.iter().find(|ep| !ep.is_bluetooth())
    {
        merged_endpoints.insert(0, wifi.clone());
    }
    tx.execute(
        "UPDATE local_node_status_snapshots SET self_radio_id = ?2 WHERE self_radio_id = ?1;",
        params![&cur.radio_id[..], &updated_ghost.radio_id[..]],
    )?;
    let orphaned_secrets = delete_radio_and_cleanup_shared_tx(tx, &cur.radio_id)?;
    upsert_radio_row_tx(tx, updated_ghost)?;
    replace_radio_endpoints_tx(tx, &updated_ghost.radio_id, &merged_endpoints)?;
    Ok(orphaned_secrets)
}

fn copy_missing_local_presets(cur: &DeviceDto, target: &mut DeviceDto) {
    if target.ocv_preset.is_none() && cur.ocv_preset.is_some() {
        target.ocv_preset = cur.ocv_preset.clone();
        target.custom_ocv_array_string = cur.custom_ocv_array_string.clone();
    }
    if target.applied_radio_preset_id.is_none() {
        target.applied_radio_preset_id = cur.applied_radio_preset_id.clone();
    }
}

fn adopted_metadata_from_current(cur: &DeviceDto, ghost: &DeviceDto) -> DeviceDto {
    let mut next = cur.clone();
    next.radio_id = ghost.radio_id;
    next.public_key = ghost.public_key.clone();
    next.endpoints = ghost.endpoints.clone();
    next.known_regions = ghost.known_regions.clone();
    next.last_connected_ms = cur.last_connected_ms.max(ghost.last_connected_ms);
    next.last_contact_sync = ghost.last_contact_sync;
    next.default_flood_scope_name = ghost.default_flood_scope_name.clone();
    next.ocv_preset = ghost.ocv_preset.clone();
    next.custom_ocv_array_string = ghost.custom_ocv_array_string.clone();
    next.applied_radio_preset_id = ghost.applied_radio_preset_id.clone();
    next.config_updated_at_ms = ghost.config_updated_at_ms.max(cur.config_updated_at_ms);
    next.user_updated_at_ms = ghost.user_updated_at_ms.max(cur.user_updated_at_ms);
    next.pairing_state = PairingState::Paired;
    copy_missing_local_presets(cur, &mut next);
    next
}

impl SqliteStore {
    pub fn demote_device_to_ghost(&self, radio_id: UuidBytes) -> Result<bool, StorageError> {
        self.with_write_tx(|tx| {
            if !query_exists(
                tx,
                "SELECT EXISTS(SELECT 1 FROM radios WHERE radio_id = ?1);",
                [&radio_id[..]],
            )? {
                return Ok(false);
            }
            if is_radio_erase_pending_tx(tx, &radio_id)? {
                return Err(StorageError::RadioErasePending);
            }
            tx.execute(
                "INSERT INTO local_radio_state (radio_id, pairing_state, ble_pin, last_connected_ms, last_contact_sync_secs)
                 VALUES (?1, 'ghost', 0, 0, 0)
                 ON CONFLICT(radio_id) DO UPDATE SET pairing_state = 'ghost';",
                [&radio_id[..]],
            )?;
            tx.execute(
                "DELETE FROM local_radio_ble_endpoints WHERE radio_id = ?1;",
                [&radio_id[..]],
            )?;
            tx.execute(
                "DELETE FROM radio_wifi_endpoints WHERE radio_id = ?1;",
                [&radio_id[..]],
            )?;
            clear_pending_identity_import_for_radio_tx(tx, &radio_id)?;
            Ok(true)
        })
    }

    pub fn set_pending_identity_import(
        &self,
        source_radio_id: UuidBytes,
        target_public_key: [u8; 32],
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            ensure_radio_exists_tx(tx, &source_radio_id)?;
            tx.execute(
                "INSERT INTO local_pending_identity_import (radio_id, target_public_key)
                 VALUES (?1, ?2)
                 ON CONFLICT(radio_id) DO UPDATE SET target_public_key = excluded.target_public_key;",
                params![&source_radio_id[..], &target_public_key[..]],
            )?;
            Ok(())
        })
    }

    pub fn clear_pending_identity_import(&self) -> Result<(), StorageError> {
        self.with_write_tx(|tx| clear_pending_identity_import_tx(tx))
    }

    pub fn pending_identity_import(&self) -> Result<Option<(UuidBytes, [u8; 32])>, StorageError> {
        self.with_read(load_pending_identity_import_tx)
    }

    pub fn validate_identity_import_target(
        &self,
        expected_radio_id: UuidBytes,
        expected_public_key: [u8; 32],
        target_public_key: [u8; 32],
    ) -> Result<(), StorageError> {
        self.with_read_tx(|tx| {
            let cur = load_identity_import_source_tx(tx, expected_radio_id, expected_public_key)?
                .ok_or(StorageError::DeviceNotFound)?;
            if let Some(target) = query_device_by_pk_or_alias_opt(tx, &target_public_key[..])?
                && target.radio_id != cur.radio_id
            {
                check_adoptable_target_tx(tx, &target)?;
            }
            Ok(())
        })
    }

    pub fn import_connection_identity(
        &self,
        expected_radio_id: UuidBytes,
        expected_public_key: [u8; 32],
        self_info: &SelfInfo,
        endpoint: Option<RadioEndpoint>,
        now_ms: Option<i64>,
    ) -> Result<Option<ImportIdentityOutcome>, StorageError> {
        check_finite(self_info.latitude(), "latitude")?;
        check_finite(self_info.longitude(), "longitude")?;
        let mut writer = self.lock_writer()?;
        let crate::db::pool::WriterState {
            conn,
            pre_advert_log_rx_hops,
            rx_log_inserts,
        } = &mut *writer;
        let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        let Some(mut cur) =
            load_identity_import_source_tx(&tx, expected_radio_id, expected_public_key)?
        else {
            return Ok(None);
        };

        let ts_ms = now_ms.unwrap_or_else(wall_clock_now_ms);
        let mut adopted_shell_radio_id = None;
        let (target_radio_id, orphaned_secrets) =
            match query_device_by_pk_or_alias_opt(&tx, &self_info.public_key[..])? {
                Some(ghost) if ghost.radio_id != cur.radio_id => {
                    let ghost_old_pk = ghost.public_key.clone();
                    let mut updated = adopted_metadata_from_current(&cur, &ghost);
                    if let Some(now) = now_ms {
                        updated.last_connected_ms = now;
                    }
                    apply_self_info_fields(&mut updated, self_info, ts_ms);
                    let orphaned = adopt_ghost_tx(&tx, &cur, &updated)?;
                    if ghost_old_pk.as_slice() != self_info.public_key.as_slice() {
                        record_radio_key_rotation_tx(
                            &tx,
                            &ghost.radio_id,
                            &ghost_old_pk,
                            &self_info.public_key,
                            ts_ms,
                        )?;
                    }
                    adopted_shell_radio_id = Some(cur.radio_id);
                    (ghost.radio_id, orphaned)
                }
                _ => {
                    cur.pairing_state = PairingState::Paired;
                    if let Some(now) = now_ms {
                        cur.last_connected_ms = now;
                    }
                    apply_self_info_fields(&mut cur, self_info, ts_ms);
                    upsert_radio_row_tx(&tx, &cur)?;
                    record_radio_key_rotation_tx(
                        &tx,
                        &cur.radio_id,
                        &expected_public_key,
                        &self_info.public_key,
                        ts_ms,
                    )?;
                    (cur.radio_id, Vec::new())
                }
            };

        clear_tombstone_tx(&tx, SyncEntityKind::Radios, &target_radio_id)?;
        mark_sync_dirty_tx(&tx, SyncEntityKind::Radios, &target_radio_id)?;

        if let Some(ref ep) = endpoint {
            if let RadioEndpoint::Bluetooth { address, .. } = ep {
                displace_conflicting_bluetooth_address_tx(&tx, *address, RadioId(target_radio_id))?;
            }
            upsert_radio_endpoint_tx(&tx, &target_radio_id, ep)?;
        }
        clear_pending_identity_import_for_radio_tx(&tx, &expected_radio_id)?;
        let device = query_device_opt(&tx, "radio_id = ?1", &&target_radio_id[..])?
            .ok_or(StorageError::DeviceNotFound)?;
        tx.commit()?;
        if let Some(shell_rid) = adopted_shell_radio_id {
            pre_advert_log_rx_hops.clear_for_radio(&shell_rid);
            rx_log_inserts.remove(&shell_rid);
        }
        Ok(Some(ImportIdentityOutcome {
            device,
            orphaned_secrets,
        }))
    }
}

fn map_pending_erase_row(r: &Row<'_>) -> Result<PendingRadioEraseDto, StorageError> {
    let radio_id = blob_uuid(r, 0)?;
    let kind: Option<String> = r.get(1)?;
    let raw_addr: Option<Vec<u8>> = r.get(2)?;
    let bluetooth_address = match (kind.as_deref(), raw_addr.as_deref()) {
        (Some(k), Some(b)) => Some(BluetoothAddress::from_sql(k, b)?),
        (None, None) => None,
        _ => {
            return Err(StorageError::InvalidData(
                "inconsistent local_pending_radio_erases bluetooth address",
            ));
        }
    };
    Ok(PendingRadioEraseDto {
        radio_id,
        bluetooth_address,
        radio_name: r.get(3)?,
        is_factory_reset: r.get(4)?,
    })
}

pub(crate) fn is_radio_erase_pending_tx(
    conn: &Connection,
    radio_id: &UuidBytes,
) -> Result<bool, StorageError> {
    query_exists(
        conn,
        "SELECT EXISTS(SELECT 1 FROM local_pending_radio_erases WHERE radio_id = ?1);",
        [&radio_id[..]],
    )
}

pub(crate) fn delete_radio_and_cleanup_shared_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
) -> Result<Vec<OrphanedSecret>, StorageError> {
    let pks_of = |tbl: &str| {
        query_all(
            tx,
            &format!(
                "SELECT DISTINCT public_key FROM {tbl} WHERE radio_id = ?1 AND LENGTH(public_key) > 0;"
            ),
            [&radio_id[..]],
            |r| Ok(r.get::<_, Vec<u8>>(0)?),
        )
    };
    let unique_contact_keys: BTreeSet<Vec<u8>> = pks_of("contacts")?.into_iter().collect();
    let unique_room_keys: BTreeSet<Vec<u8>> = pks_of("room_memberships")?.into_iter().collect();
    let unique_admin_keys: BTreeSet<Vec<u8>> =
        pks_of("remote_admin_targets")?.into_iter().collect();
    let preview_urls: Vec<String> = query_all(
        tx,
        "SELECT DISTINCT link_preview_url FROM messages WHERE radio_id = ?1 AND link_preview_url IS NOT NULL;",
        [&radio_id[..]],
        |r| Ok(r.get::<_, String>(0)?),
    )?;

    tx.execute("DELETE FROM radios WHERE radio_id = ?1;", [&radio_id[..]])?;
    clear_pending_identity_import_for_radio_tx(tx, radio_id)?;

    let has_pk = |tbl: &str, pk: &[u8]| {
        query_exists(
            tx,
            &format!("SELECT EXISTS(SELECT 1 FROM {tbl} WHERE public_key = ?1);"),
            [pk],
        )
    };
    for pk in &unique_contact_keys {
        if !has_pk("contacts", pk)? {
            tx.execute(
                "DELETE FROM contact_avatars WHERE public_key = ?1;",
                [pk.as_slice()],
            )?;
        }
    }

    let mut orphaned_secrets = Vec::new();
    for pk in &unique_room_keys {
        if !has_pk("room_memberships", pk)? {
            orphaned_secrets.push(OrphanedSecret {
                scope: SecretScope::RoomMember,
                public_key: pk.clone(),
            });
        }
    }
    for pk in &unique_admin_keys {
        if !has_pk("remote_admin_targets", pk)? {
            orphaned_secrets.push(OrphanedSecret {
                scope: SecretScope::RemoteAdmin,
                public_key: pk.clone(),
            });
        }
    }

    for pk in unique_contact_keys
        .into_iter()
        .chain(unique_room_keys)
        .chain(unique_admin_keys)
        .collect::<BTreeSet<_>>()
    {
        if !has_pk("contacts", &pk)?
            && !has_pk("room_memberships", &pk)?
            && !has_pk("remote_admin_targets", &pk)?
        {
            tx.execute(
                "DELETE FROM local_node_status_snapshots WHERE node_public_key = ?1 AND self_radio_id IS NULL;",
                [pk.as_slice()],
            )?;
        }
    }

    for url in &preview_urls {
        if !query_exists(
            tx,
            "SELECT EXISTS(SELECT 1 FROM messages WHERE link_preview_url = ?1);",
            [url.as_str()],
        )? {
            tx.execute(
                "DELETE FROM local_link_preview_data WHERE url = ?1;",
                [url.as_str()],
            )?;
        }
    }
    Ok(orphaned_secrets)
}

impl SqliteStore {
    pub fn fetch_pending_radio_erases(&self) -> Result<Vec<PendingRadioEraseDto>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                "SELECT radio_id, bluetooth_address_kind, bluetooth_address, radio_name, is_factory_reset FROM local_pending_radio_erases;",
                [],
                map_pending_erase_row,
            )
        })
    }

    pub fn is_radio_erase_pending(&self, radio_id: UuidBytes) -> Result<bool, StorageError> {
        self.with_read(|conn| is_radio_erase_pending_tx(conn, &radio_id))
    }

    pub fn begin_radio_erase(
        &self,
        radio_id: UuidBytes,
        is_factory_reset: bool,
    ) -> Result<PendingRadioEraseDto, StorageError> {
        let mut writer = self.lock_writer()?;
        let crate::db::pool::WriterState {
            conn,
            pre_advert_log_rx_hops,
            ..
        } = &mut *writer;
        let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        let existing = query_opt(
            &tx,
            "SELECT radio_id, bluetooth_address_kind, bluetooth_address, radio_name, is_factory_reset FROM local_pending_radio_erases WHERE radio_id = ?1 LIMIT 1;",
            [&radio_id[..]],
            map_pending_erase_row,
        )?;
        let target = if let Some(found) = existing {
            found
        } else {
            let Some(stored) = query_device_opt(&tx, "radio_id = ?1", &&radio_id[..])? else {
                return Err(StorageError::DeviceNotFound);
            };
            let bluetooth_address = stored.bluetooth_address();
            let target = PendingRadioEraseDto {
                radio_id,
                bluetooth_address,
                radio_name: stored.node_name,
                is_factory_reset: Some(is_factory_reset),
            };
            let addr_kind = target
                .bluetooth_address
                .map(BluetoothAddress::sql_transport_kind);
            let addr_bytes = target
                .bluetooth_address
                .as_ref()
                .map(BluetoothAddress::as_bytes);
            tx.execute(
                "INSERT INTO local_pending_radio_erases (radio_id, bluetooth_address_kind, bluetooth_address, radio_name, is_factory_reset)
                 VALUES (?1, ?2, ?3, ?4, ?5);",
                params![
                    &target.radio_id[..],
                    addr_kind,
                    addr_bytes,
                    &target.radio_name,
                    target.is_factory_reset,
                ],
            )?;
            clear_pending_identity_import_for_radio_tx(&tx, &radio_id)?;
            record_tombstone_tx(
                &tx,
                SyncEntityKind::Radios,
                &radio_id,
                Some(&radio_id),
                wall_clock_now_ms(),
            )?;
            tx.commit()?;
            target
        };
        pre_advert_log_rx_hops.clear_for_radio(&radio_id);
        Ok(target)
    }

    pub fn cancel_radio_erase(&self, radio_id: UuidBytes) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            tx.execute(
                "DELETE FROM local_pending_radio_erases WHERE radio_id = ?1;",
                [&radio_id[..]],
            )?;
            if query_exists(
                tx,
                "SELECT EXISTS(SELECT 1 FROM radios WHERE radio_id = ?1);",
                [&radio_id[..]],
            )? {
                clear_tombstone_tx(tx, SyncEntityKind::Radios, &radio_id)?;
                mark_sync_dirty_tx(tx, SyncEntityKind::Radios, &radio_id)?;
            }
            Ok(())
        })
    }

    pub fn complete_radio_erase(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<OrphanedSecret>, StorageError> {
        let mut writer = self.lock_writer()?;
        let crate::db::pool::WriterState {
            conn,
            pre_advert_log_rx_hops,
            rx_log_inserts,
        } = &mut *writer;
        let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        if !is_radio_erase_pending_tx(&tx, &radio_id)? {
            return Ok(Vec::new());
        }
        let orphaned_secrets = delete_radio_and_cleanup_shared_tx(&tx, &radio_id)?;
        tx.execute(
            "DELETE FROM local_pending_radio_erases WHERE radio_id = ?1;",
            [&radio_id[..]],
        )?;
        record_tombstone_tx(
            &tx,
            SyncEntityKind::Radios,
            &radio_id,
            Some(&radio_id),
            wall_clock_now_ms(),
        )?;
        tx.commit()?;
        pre_advert_log_rx_hops.clear_for_radio(&radio_id);
        rx_log_inserts.remove(&radio_id);
        Ok(orphaned_secrets)
    }
}
