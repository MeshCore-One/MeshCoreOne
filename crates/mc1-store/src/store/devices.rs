use crate::backup::dto::{ConnectionMethodDto, DeviceDto, NOTIFICATION_LEVEL_MENTIONS_ONLY};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::db::{SqliteStore, blob_uuid, opt_blob_uuid, query_all, query_exists, query_opt};
use crate::error::StorageError;
use crate::store::{PendingRadioEraseDto, UnreadCounts, bluetooth_peripheral_id, check_finite};
use mc1_codecs::PublicKey;
use meshcore::{DeviceCapabilities, SelfInfo, decode_hex, encode_hex_lower};
use rusqlite::{Connection, OptionalExtension, Row, Transaction, params};
use std::collections::BTreeSet;

const PENDING_IDENTITY_IMPORT_META_KEY: &str = "pending_identity_import";
const LOCALLY_PAIRED_RADIO_META_PREFIX: &str = "locally_paired_radio:";

pub(crate) const RADIO_SELECT_COLS: &str = "device_id, radio_id, public_key, node_name, firmware_version, firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude, ble_pin, client_repeat, path_hash_mode, default_flood_scope_name, pre_repeat_frequency, pre_repeat_bandwidth, pre_repeat_spreading_factor, pre_repeat_coding_rate, manual_add_contacts, auto_add_config, auto_add_max_hops, multi_acks, telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env, advert_location_policy, last_connected, last_contact_sync, is_active, ocv_preset, applied_radio_preset_id, custom_ocv_array_string";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct DeviceId(UuidBytes);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct RadioId(UuidBytes);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct PublicKey32([u8; 32]);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum DisplacedEndpointScope {
    All,
    BluetoothOnly,
}

#[derive(Debug, Clone, PartialEq)]
pub struct ConnectRadioOutcome {
    pub device: DeviceDto,
    pub previous_radio_id: Option<UuidBytes>,
    pub previous_public_key: Option<[u8; 32]>,
}

pub(crate) fn map_radio_row(row: &Row<'_>) -> Result<DeviceDto, StorageError> {
    crate::db::row_dto!(row => DeviceDto {
        id: u 0, radio_id: u 1, public_key: g 2, node_name: g 3, firmware_version: g 4,
        firmware_version_string: g 5, manufacturer_name: g 6, build_date: g 7, max_contacts: g 8,
        max_channels: g 9, frequency: g 10, bandwidth: g 11, spreading_factor: g 12,
        coding_rate: g 13, tx_power: g 14, max_tx_power: g 15, latitude: g 16, longitude: g 17,
        ble_pin: g 18, client_repeat: g 19, path_hash_mode: g 20, default_flood_scope_name: g 21,
        pre_repeat_frequency: g 22, pre_repeat_bandwidth: g 23, pre_repeat_spreading_factor: g 24,
        pre_repeat_coding_rate: g 25, manual_add_contacts: g 26, auto_add_config: g 27,
        auto_add_max_hops: g 28, multi_acks: g 29, telemetry_mode_base: g 30,
        telemetry_mode_loc: g 31, telemetry_mode_env: g 32, advert_location_policy: g 33,
        last_connected: g 34, last_contact_sync: g 35, is_active: g 36, ocv_preset: g 37,
        applied_radio_preset_id: g 38, custom_ocv_array_string: g 39,
        connection_methods = Vec::new(),
        known_regions = Vec::new(),
    })
}

pub(crate) fn map_endpoint_row(row: &Row<'_>) -> Result<ConnectionMethodDto, StorageError> {
    let kind: String = row.get(0)?;
    match kind.as_str() {
        "bluetooth" => Ok(ConnectionMethodDto::Bluetooth {
            peripheral_uuid: blob_uuid(row, 1)?,
            display_name: row.get(4)?,
        }),
        "wifi" => Ok(ConnectionMethodDto::Wifi {
            host: row.get(2)?,
            port: row.get(3)?,
            display_name: row.get(4)?,
        }),
        _ => Err(StorageError::InvalidData(
            "unknown radio endpoint transport",
        )),
    }
}

pub(crate) fn load_radio_endpoints(
    conn: &Connection,
    radio_id: &UuidBytes,
) -> Result<Vec<ConnectionMethodDto>, StorageError> {
    query_all(
        conn,
        "SELECT transport_kind, peripheral_uuid, host, port, display_name
         FROM radio_endpoints WHERE radio_id = ?1 ORDER BY rowid ASC;",
        [&radio_id[..]],
        map_endpoint_row,
    )
}

pub(crate) fn load_radio_regions(
    conn: &Connection,
    radio_id: &UuidBytes,
) -> Result<Vec<String>, StorageError> {
    query_all(
        conn,
        "SELECT name FROM radio_regions WHERE radio_id = ?1 ORDER BY rowid ASC;",
        [&radio_id[..]],
        |r| Ok(r.get(0)?),
    )
}

pub(crate) fn hydrate_device(
    conn: &Connection,
    mut dto: DeviceDto,
) -> Result<DeviceDto, StorageError> {
    dto.connection_methods = load_radio_endpoints(conn, &dto.radio_id)?;
    dto.known_regions = load_radio_regions(conn, &dto.radio_id)?;
    Ok(dto)
}

pub(crate) fn insert_radio_endpoints_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    methods: &[ConnectionMethodDto],
) -> Result<(), StorageError> {
    if methods.is_empty() {
        return Ok(());
    }
    let mut stmt = tx.prepare(
        "INSERT OR IGNORE INTO radio_endpoints (radio_id, transport_kind, peripheral_uuid, host, port, display_name)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6);",
    )?;
    for method in methods {
        match method {
            ConnectionMethodDto::Bluetooth {
                display_name,
                peripheral_uuid,
            } => {
                stmt.execute(params![
                    &radio_id[..],
                    "bluetooth",
                    &peripheral_uuid[..],
                    Option::<&str>::None,
                    Option::<u16>::None,
                    display_name.as_deref(),
                ])?;
            }
            ConnectionMethodDto::Wifi {
                display_name,
                host,
                port,
            } => {
                stmt.execute(params![
                    &radio_id[..],
                    "wifi",
                    Option::<&[u8]>::None,
                    host.as_str(),
                    port,
                    display_name.as_deref(),
                ])?;
            }
        }
    }
    Ok(())
}

pub(crate) fn replace_radio_endpoints_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    methods: &[ConnectionMethodDto],
) -> Result<(), StorageError> {
    tx.execute(
        "DELETE FROM radio_endpoints WHERE radio_id = ?1;",
        [&radio_id[..]],
    )?;
    insert_radio_endpoints_tx(tx, radio_id, methods)
}

fn upsert_radio_endpoint_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    method: &ConnectionMethodDto,
) -> Result<(), StorageError> {
    let kind = if method.is_bluetooth() {
        "bluetooth"
    } else {
        "wifi"
    };
    tx.execute(
        "DELETE FROM radio_endpoints WHERE radio_id = ?1 AND transport_kind = ?2;",
        params![&radio_id[..], kind],
    )?;
    insert_radio_endpoints_tx(tx, radio_id, std::slice::from_ref(method))
}

pub(crate) fn insert_radio_regions_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    regions: &[String],
) -> Result<(), StorageError> {
    if regions.is_empty() {
        return Ok(());
    }
    let mut stmt =
        tx.prepare("INSERT OR IGNORE INTO radio_regions (radio_id, name) VALUES (?1, ?2);")?;
    for region in regions {
        stmt.execute(params![&radio_id[..], region.as_str()])?;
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

fn locally_paired_radio_meta_key(radio_id: &UuidBytes) -> String {
    format!(
        "{LOCALLY_PAIRED_RADIO_META_PREFIX}{}",
        encode_hex_lower(radio_id)
    )
}

pub(crate) fn mark_locally_paired_radio_tx(
    conn: &Connection,
    radio_id: &UuidBytes,
) -> Result<(), StorageError> {
    conn.execute(
        "INSERT OR REPLACE INTO store_meta (key, value) VALUES (?1, '1');",
        [locally_paired_radio_meta_key(radio_id)],
    )?;
    Ok(())
}

pub(crate) fn clear_locally_paired_radio_tx(
    conn: &Connection,
    radio_id: &UuidBytes,
) -> Result<(), StorageError> {
    conn.execute(
        "DELETE FROM store_meta WHERE key = ?1;",
        [locally_paired_radio_meta_key(radio_id)],
    )?;
    Ok(())
}

fn is_locally_paired_radio_tx(
    conn: &Connection,
    radio_id: &UuidBytes,
) -> Result<bool, StorageError> {
    query_exists(
        conn,
        "SELECT EXISTS(SELECT 1 FROM store_meta WHERE key = ?1 AND value = '1');",
        [locally_paired_radio_meta_key(radio_id)],
    )
}

fn is_paired_non_ghost_tx(conn: &Connection, row: &DeviceDto) -> Result<bool, StorageError> {
    Ok(row.is_active
        || has_bluetooth_endpoint_tx(conn, &row.radio_id)?
        || is_locally_paired_radio_tx(conn, &row.radio_id)?)
}

fn device_matches_wifi_endpoint(dev: &DeviceDto, in_host: &str, in_port: u16) -> bool {
    let norm_in = in_host.trim();
    dev.connection_methods.iter().any(|m| match m {
        ConnectionMethodDto::Wifi { host, port, .. } => {
            *port == in_port && host.trim().eq_ignore_ascii_case(norm_in)
        }
        ConnectionMethodDto::Bluetooth { .. } => false,
    })
}

fn has_bluetooth_endpoint_tx(
    conn: &Connection,
    radio_id: &UuidBytes,
) -> Result<bool, StorageError> {
    query_exists(
        conn,
        "SELECT EXISTS(SELECT 1 FROM radio_endpoints WHERE radio_id = ?1 AND transport_kind = 'bluetooth');",
        [&radio_id[..]],
    )
}

fn radio_ble_peripheral_id_tx(
    conn: &Connection,
    radio_id: &UuidBytes,
) -> Result<Option<UuidBytes>, StorageError> {
    conn.query_row(
        "SELECT peripheral_uuid FROM radio_endpoints WHERE radio_id = ?1 AND transport_kind = 'bluetooth' LIMIT 1;",
        [&radio_id[..]],
        |r| opt_blob_uuid(r, 0),
    )
    .optional()?
    .flatten()
    .map(Ok)
    .transpose()
}

fn load_pending_identity_import_tx(
    conn: &Connection,
) -> Result<Option<(UuidBytes, [u8; 32])>, StorageError> {
    let Some(hex) = conn
        .query_row(
            "SELECT value FROM store_meta WHERE key = ?1;",
            [PENDING_IDENTITY_IMPORT_META_KEY],
            |r| r.get::<_, String>(0),
        )
        .optional()?
    else {
        return Ok(None);
    };
    let Ok(bytes) = decode_hex(&hex) else {
        return Ok(None);
    };
    if bytes.len() != 48 {
        return Ok(None);
    }
    let mut rid = [0u8; 16];
    let mut pk = [0u8; 32];
    rid.copy_from_slice(&bytes[..16]);
    pk.copy_from_slice(&bytes[16..]);
    Ok(Some((rid, pk)))
}

fn clear_pending_identity_import_tx(conn: &Connection) -> Result<(), StorageError> {
    conn.execute(
        "DELETE FROM store_meta WHERE key = ?1;",
        [PENDING_IDENTITY_IMPORT_META_KEY],
    )?;
    Ok(())
}

fn clear_pending_identity_import_for_radio_tx(
    conn: &Connection,
    radio_id: &UuidBytes,
) -> Result<(), StorageError> {
    if load_pending_identity_import_tx(conn)?.is_some_and(|(rid, _)| &rid == radio_id) {
        clear_pending_identity_import_tx(conn)?;
    }
    Ok(())
}

macro_rules! radio_params {
    ($d:expr $(, $extra:expr)*) => {
        params![
            &$d.id[..], &$d.radio_id[..], &$d.public_key, &$d.node_name, $d.firmware_version,
            &$d.firmware_version_string, &$d.manufacturer_name, &$d.build_date, $d.max_contacts,
            $d.max_channels, $d.frequency, $d.bandwidth, $d.spreading_factor, $d.coding_rate,
            $d.tx_power, $d.max_tx_power, $d.latitude, $d.longitude, $d.ble_pin, $d.client_repeat,
            $d.path_hash_mode, $d.default_flood_scope_name.as_deref(), $d.pre_repeat_frequency,
            $d.pre_repeat_bandwidth, $d.pre_repeat_spreading_factor, $d.pre_repeat_coding_rate,
            $d.manual_add_contacts, $d.auto_add_config, $d.auto_add_max_hops, $d.multi_acks,
            $d.telemetry_mode_base, $d.telemetry_mode_loc, $d.telemetry_mode_env,
            $d.advert_location_policy, $d.last_connected, $d.last_contact_sync, $d.is_active,
            $d.ocv_preset.as_deref(), $d.applied_radio_preset_id.as_deref(),
            $d.custom_ocv_array_string.as_deref() $(, $extra)*
        ]
    };
}
pub(crate) use radio_params;

fn fresh_handshake_dto(
    device_id: UuidBytes,
    radio_id: UuidBytes,
    info: &SelfInfo,
    caps: &DeviceCapabilities,
    now_secs: f64,
) -> DeviceDto {
    DeviceDto {
        id: device_id,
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
        last_connected: now_secs,
        last_contact_sync: 0,
        is_active: true,
        ocv_preset: None,
        applied_radio_preset_id: None,
        custom_ocv_array_string: None,
        connection_methods: Vec::new(),
        known_regions: Vec::new(),
    }
}

fn apply_self_info_fields(dst: &mut DeviceDto, info: &SelfInfo) {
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
}

fn apply_handshake_fields(
    dst: &mut DeviceDto,
    device_id: UuidBytes,
    info: &SelfInfo,
    caps: &DeviceCapabilities,
    now_secs: f64,
) {
    dst.id = device_id;
    apply_self_info_fields(dst, info);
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
    dst.last_connected = now_secs;
    dst.is_active = true;
}

fn upsert_radio_row_tx(tx: &Transaction<'_>, dto: &DeviceDto) -> Result<(), StorageError> {
    check_finite(dto.latitude, "latitude")?;
    check_finite(dto.longitude, "longitude")?;
    check_finite(dto.last_connected, "last_connected")?;
    if dto.is_active {
        tx.execute(
            "UPDATE radios SET is_active = 0 WHERE is_active != 0 AND radio_id != ?1;",
            [&dto.radio_id[..]],
        )?;
    }
    let updated = tx.execute(
        "UPDATE radios SET device_id=?1, public_key=?3, node_name=?4, firmware_version=?5, firmware_version_string=?6, manufacturer_name=?7, build_date=?8, max_contacts=?9, max_channels=?10, frequency=?11, bandwidth=?12, spreading_factor=?13, coding_rate=?14, tx_power=?15, max_tx_power=?16, latitude=?17, longitude=?18, ble_pin=?19, client_repeat=?20, path_hash_mode=?21, default_flood_scope_name=?22, pre_repeat_frequency=?23, pre_repeat_bandwidth=?24, pre_repeat_spreading_factor=?25, pre_repeat_coding_rate=?26, manual_add_contacts=?27, auto_add_config=?28, auto_add_max_hops=?29, multi_acks=?30, telemetry_mode_base=?31, telemetry_mode_loc=?32, telemetry_mode_env=?33, advert_location_policy=?34, last_connected=?35, last_contact_sync=?36, is_active=?37, ocv_preset=?38, applied_radio_preset_id=?39, custom_ocv_array_string=?40 WHERE radio_id = ?2;",
        radio_params!(dto),
    )?;
    if updated == 0 {
        tx.execute(
            "INSERT INTO radios (device_id, radio_id, public_key, node_name, firmware_version, firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude, ble_pin, client_repeat, path_hash_mode, default_flood_scope_name, pre_repeat_frequency, pre_repeat_bandwidth, pre_repeat_spreading_factor, pre_repeat_coding_rate, manual_add_contacts, auto_add_config, auto_add_max_hops, multi_acks, telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env, advert_location_policy, last_connected, last_contact_sync, is_active, ocv_preset, applied_radio_preset_id, custom_ocv_array_string) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24,?25,?26,?27,?28,?29,?30,?31,?32,?33,?34,?35,?36,?37,?38,?39,?40);",
            radio_params!(dto),
        )?;
    }
    Ok(())
}

fn radio_id_by_device_id(
    conn: &Connection,
    device_id: &UuidBytes,
) -> Result<Option<UuidBytes>, StorageError> {
    Ok(conn
        .query_row(
            "SELECT radio_id FROM radios WHERE device_id = ?1;",
            [&device_id[..]],
            |r| blob_uuid(r, 0),
        )
        .optional()?)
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
             OR EXISTS(SELECT 1 FROM remote_node_sessions WHERE radio_id = ?1)
             OR EXISTS(SELECT 1 FROM saved_trace_paths WHERE radio_id = ?1)
             OR EXISTS(SELECT 1 FROM blocked_channel_senders WHERE radio_id = ?1)
             OR EXISTS(SELECT 1 FROM discovered_nodes WHERE radio_id = ?1)
             OR EXISTS(SELECT 1 FROM rx_log_entries WHERE radio_id = ?1);",
        [&radio_id.0[..]],
    )
}

struct ReconciledRadioIdentity {
    radio_id: RadioId,
    previous_radio_id: Option<RadioId>,
    previous_public_key: Option<PublicKey32>,
}

fn reconcile_device_id_collision_tx(
    tx: &Transaction<'_>,
    cur: &DeviceDto,
    mut target: DeviceDto,
    resolved_device_id: DeviceId,
    self_info: &SelfInfo,
    caps: &DeviceCapabilities,
    now_secs: f64,
) -> Result<ReconciledRadioIdentity, StorageError> {
    let prev_pk = <[u8; 32]>::try_from(cur.public_key.as_slice())
        .ok()
        .map(PublicKey32);
    let target_is_paired = is_paired_non_ghost_tx(tx, &target)?;
    let cur_has_history = radio_has_persisted_history_tx(tx, RadioId(cur.radio_id))?;
    if target_is_paired || cur_has_history {
        if is_radio_erase_pending_tx(tx, &target.radio_id)? {
            return Err(StorageError::RadioErasePending);
        }
        displace_conflicting_volatile_device_id(
            tx,
            resolved_device_id,
            RadioId(target.radio_id),
            DisplacedEndpointScope::BluetoothOnly,
        )?;
        if !target_is_paired {
            copy_missing_local_presets(cur, &mut target);
        }
        apply_handshake_fields(&mut target, resolved_device_id.0, self_info, caps, now_secs);
        upsert_radio_row_tx(tx, &target)?;
        return Ok(ReconciledRadioIdentity {
            radio_id: RadioId(target.radio_id),
            previous_radio_id: Some(RadioId(cur.radio_id)),
            previous_public_key: prev_pk,
        });
    }
    copy_missing_local_presets(cur, &mut target);
    apply_handshake_fields(&mut target, resolved_device_id.0, self_info, caps, now_secs);
    adopt_ghost_tx(tx, cur, &target)?;
    Ok(ReconciledRadioIdentity {
        radio_id: RadioId(target.radio_id),
        previous_radio_id: Some(RadioId(cur.radio_id)),
        previous_public_key: prev_pk,
    })
}

fn displace_conflicting_volatile_device_id(
    tx: &Transaction<'_>,
    device_id: DeviceId,
    incoming_radio_id: RadioId,
    endpoint_scope: DisplacedEndpointScope,
) -> Result<(), StorageError> {
    let Some(existing_rid) = radio_id_by_device_id(tx, &device_id.0)? else {
        return Ok(());
    };
    if existing_rid == incoming_radio_id.0 {
        return Ok(());
    }
    if is_radio_erase_pending_tx(tx, &existing_rid)? {
        return Err(StorageError::RadioErasePending);
    }
    let displaced_id = DeviceId(new_uuid_v4()?);
    tx.execute(
        "UPDATE radios SET device_id = ?1, is_active = 0 WHERE radio_id = ?2;",
        params![&displaced_id.0[..], &existing_rid[..]],
    )?;
    match endpoint_scope {
        DisplacedEndpointScope::All => {
            tx.execute(
                "DELETE FROM radio_endpoints WHERE radio_id = ?1;",
                [&existing_rid[..]],
            )?;
        }
        DisplacedEndpointScope::BluetoothOnly => {
            tx.execute(
                "DELETE FROM radio_endpoints WHERE radio_id = ?1 AND transport_kind = 'bluetooth';",
                [&existing_rid[..]],
            )?;
        }
    }
    Ok(())
}

pub(crate) fn save_device_tx(tx: &Transaction<'_>, dto: &DeviceDto) -> Result<(), StorageError> {
    if is_radio_erase_pending_tx(tx, &dto.radio_id)? {
        return Err(StorageError::RadioErasePending);
    }
    displace_conflicting_volatile_device_id(
        tx,
        DeviceId(dto.id),
        RadioId(dto.radio_id),
        DisplacedEndpointScope::All,
    )?;
    upsert_radio_row_tx(tx, dto)?;
    replace_radio_endpoints_tx(tx, &dto.radio_id, &dto.connection_methods)?;
    replace_radio_regions_tx(tx, &dto.radio_id, &dto.known_regions)
}

pub(crate) fn query_device_opt(
    conn: &Connection,
    where_clause: &str,
    param: &dyn rusqlite::ToSql,
) -> Result<Option<DeviceDto>, StorageError> {
    let sql = format!(
        "SELECT {RADIO_SELECT_COLS} FROM radios WHERE {where_clause} ORDER BY last_connected DESC, device_id ASC LIMIT 1;"
    );
    let Some(dto) = query_opt(conn, &sql, [param], map_radio_row)? else {
        return Ok(None);
    };
    Ok(Some(hydrate_device(conn, dto)?))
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
        let _ = self.exec_write(
            "UPDATE radios SET ble_pin = ?2 WHERE radio_id = ?1;",
            params![&radio_id[..], ble_pin],
        )?;
        Ok(())
    }

    pub fn update_device_auto_add_config(
        &self,
        radio_id: UuidBytes,
        bitmask: u8,
        max_hops: u8,
    ) -> Result<(), StorageError> {
        self.exec_write_checked(
            "UPDATE radios SET auto_add_config = ?2, auto_add_max_hops = ?3 WHERE radio_id = ?1;",
            params![&radio_id[..], i64::from(bitmask), i64::from(max_hops)],
            StorageError::DeviceNotFound,
        )
    }

    pub fn update_device_ocv_settings(
        &self,
        id: UuidBytes,
        preset: &str,
        custom_array: Option<&str>,
    ) -> Result<Option<DeviceDto>, StorageError> {
        self.with_write_tx(|tx| {
            let updated = tx.execute(
                "UPDATE radios SET ocv_preset = ?2, custom_ocv_array_string = ?3 WHERE device_id = ?1;",
                params![&id[..], preset, custom_array],
            )?;
            if updated == 0 {
                return Ok(None);
            }
            query_device_opt(tx, "device_id = ?1", &&id[..])
        })
    }

    pub fn clear_active_connection(&self) -> Result<(), StorageError> {
        let _ = self.exec_write("UPDATE radios SET is_active = 0 WHERE is_active != 0;", [])?;
        Ok(())
    }

    pub fn update_device_last_contact_sync(
        &self,
        radio_id: UuidBytes,
        timestamp: u32,
    ) -> Result<(), StorageError> {
        self.exec_write_checked(
            "UPDATE radios SET last_contact_sync = ?2 WHERE radio_id = ?1;",
            params![&radio_id[..], i64::from(timestamp)],
            StorageError::DeviceNotFound,
        )
    }

    pub fn add_device_known_region(
        &self,
        radio_id: UuidBytes,
        region: &str,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            ensure_radio_exists_tx(tx, &radio_id)?;
            tx.execute(
                "INSERT OR IGNORE INTO radio_regions (radio_id, name) VALUES (?1, ?2);",
                params![&radio_id[..], region],
            )?;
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
            tx.execute(
                "DELETE FROM radio_regions WHERE radio_id = ?1 AND name = ?2;",
                params![&radio_id[..], region],
            )?;
            tx.execute(
                "UPDATE channels SET flood_scope_mode_raw_value = 'inherit', region_scope = NULL
                 WHERE radio_id = ?1 AND flood_scope_mode_raw_value = 'specific' AND region_scope = ?2;",
                params![&radio_id[..], region],
            )?;
            Ok(())
        })
    }

    pub fn delete_device(&self, id: UuidBytes) -> Result<bool, StorageError> {
        let mut writer = self.lock_writer()?;
        let crate::db::pool::WriterState {
            conn,
            pre_advert_log_rx_hops,
            rx_log_inserts,
        } = &mut *writer;
        let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        let Some(radio_id) = radio_id_by_device_id(&tx, &id)? else {
            return Ok(false);
        };
        if is_radio_erase_pending_tx(&tx, &radio_id)? {
            return Err(StorageError::RadioErasePending);
        }
        let _ = delete_radio_and_cleanup_shared_tx(&tx, &radio_id)?;
        tx.commit()?;
        pre_advert_log_rx_hops.clear_for_radio(&radio_id);
        rx_log_inserts.remove(&radio_id);
        Ok(true)
    }

    pub fn update_device_pre_repeat_settings(
        &self,
        id: UuidBytes,
        frequency: Option<u32>,
        bandwidth: Option<u32>,
        spreading_factor: Option<u8>,
        coding_rate: Option<u8>,
    ) -> Result<bool, StorageError> {
        Ok(self.exec_write(
            "UPDATE radios SET pre_repeat_frequency = ?2, pre_repeat_bandwidth = ?3, pre_repeat_spreading_factor = ?4, pre_repeat_coding_rate = ?5 WHERE device_id = ?1;",
            params![&id[..], frequency, bandwidth, spreading_factor, coding_rate],
        )? > 0)
    }

    pub fn remove_bluetooth_method(
        &self,
        peripheral_id: UuidBytes,
    ) -> Result<Option<DeviceDto>, StorageError> {
        self.with_write_tx(|tx| {
            let Some(radio_id) = tx
                .query_row(
                    "SELECT e.radio_id FROM radio_endpoints e
                     WHERE e.transport_kind = 'bluetooth' AND e.peripheral_uuid = ?1
                       AND EXISTS (
                           SELECT 1 FROM radio_endpoints w
                           WHERE w.radio_id = e.radio_id AND w.transport_kind = 'wifi'
                       )
                     ORDER BY e.rowid ASC LIMIT 1;",
                    [&peripheral_id[..]],
                    |r| blob_uuid(r, 0),
                )
                .optional()?
            else {
                return Ok(None);
            };
            tx.execute(
                "DELETE FROM radio_endpoints WHERE radio_id = ?1 AND transport_kind = 'bluetooth';",
                [&radio_id[..]],
            )?;
            query_device_opt(tx, "radio_id = ?1", &&radio_id[..])
        })
    }

    pub fn update_connection_device<F>(
        &self,
        id: UuidBytes,
        update: F,
    ) -> Result<bool, StorageError>
    where
        F: FnOnce(DeviceDto) -> Option<DeviceDto>,
    {
        self.with_write_tx(|tx| {
            let Some(current) = query_device_opt(tx, "device_id = ?1", &&id[..])? else {
                return Ok(false);
            };
            let Some(updated) = update(current) else {
                return Ok(false);
            };
            save_device_tx(tx, &updated)?;
            Ok(true)
        })
    }

    pub fn connect_radio(
        &self,
        transport_id: UuidBytes,
        connection_method: Option<ConnectionMethodDto>,
        self_info: &SelfInfo,
        caps: &DeviceCapabilities,
        now_secs: f64,
    ) -> Result<ConnectRadioOutcome, StorageError> {
        check_finite(self_info.latitude(), "latitude")?;
        check_finite(self_info.longitude(), "longitude")?;
        check_finite(now_secs, "last_connected")?;
        self.with_write_tx(|tx| {
            let incoming_wifi = match connection_method.as_ref() {
                Some(ConnectionMethodDto::Wifi { host, port, .. }) => Some((host.as_str(), *port)),
                _ => None,
            };
            let is_wifi = incoming_wifi.is_some();
            let pending = load_pending_identity_import_tx(tx)?;
            let by_pk = query_device_opt(tx, "public_key = ?1", &&self_info.public_key[..])?;
            let mut pending_cur = None;
            let mut pending_endpoint_matched = false;
            if let (Some((pending_rid, target_pk)), Some((in_host, in_port))) =
                (pending, incoming_wifi)
                && self_info.public_key == target_pk
                && !is_radio_erase_pending_tx(tx, &pending_rid)?
                && let Some(cur) = query_device_opt(tx, "radio_id = ?1", &&pending_rid[..])?
                && device_matches_wifi_endpoint(&cur, in_host, in_port)
            {
                pending_endpoint_matched = true;
                let can_adopt_by_pk = match by_pk.as_ref() {
                    None => true,
                    Some(target) if target.radio_id == cur.radio_id => true,
                    Some(target) => match check_adoptable_target_tx(tx, target) {
                        Ok(()) => true,
                        Err(StorageError::RadioErasePending | StorageError::InvalidData(_)) => {
                            false
                        }
                        Err(err) => return Err(err),
                    },
                };
                if can_adopt_by_pk {
                    pending_cur = Some(cur);
                }
            }
            let (resolved_device_id, by_dev) = if let Some(cur) = pending_cur {
                let dev_id = radio_ble_peripheral_id_tx(tx, &cur.radio_id)?.unwrap_or(cur.id);
                (dev_id, Some(cur))
            } else {
                let dev_id = if is_wifi {
                    match by_pk.as_ref() {
                        Some(row) => {
                            radio_ble_peripheral_id_tx(tx, &row.radio_id)?.unwrap_or(row.id)
                        }
                        None => mc1_codecs::derive_device_id(&PublicKey(self_info.public_key)).0,
                    }
                } else {
                    transport_id
                };
                let by_dev = query_device_opt(tx, "device_id = ?1", &&dev_id[..])?;
                (dev_id, by_dev)
            };

            let (radio_id, previous_radio_id, previous_public_key) = match (by_dev, by_pk) {
                (None, None) => {
                    let radio_id = new_uuid_v4()?;
                    let fresh = fresh_handshake_dto(
                        resolved_device_id,
                        radio_id,
                        self_info,
                        caps,
                        now_secs,
                    );
                    upsert_radio_row_tx(tx, &fresh)?;
                    (radio_id, None, None)
                }
                (Some(cur), Some(target)) if cur.radio_id != target.radio_id => {
                    let reconciled = reconcile_device_id_collision_tx(
                        tx,
                        &cur,
                        target,
                        DeviceId(resolved_device_id),
                        self_info,
                        caps,
                        now_secs,
                    )?;
                    (
                        reconciled.radio_id.0,
                        reconciled.previous_radio_id.map(|r| r.0),
                        reconciled.previous_public_key.map(|k| k.0),
                    )
                }
                (Some(mut row), _) | (None, Some(mut row)) => {
                    if is_radio_erase_pending_tx(tx, &row.radio_id)? {
                        return Err(StorageError::RadioErasePending);
                    }
                    let prev_pk = <[u8; 32]>::try_from(row.public_key.as_slice()).ok();
                    let rid = row.radio_id;
                    apply_handshake_fields(&mut row, resolved_device_id, self_info, caps, now_secs);
                    upsert_radio_row_tx(tx, &row)?;
                    (rid, Some(rid), prev_pk)
                }
            };

            mark_locally_paired_radio_tx(tx, &radio_id)?;

            if pending_endpoint_matched
                || pending.is_some_and(|(pending_rid, target_pk)| {
                    radio_id == pending_rid
                        || previous_radio_id == Some(pending_rid)
                        || (!is_wifi && self_info.public_key == target_pk)
                })
            {
                clear_pending_identity_import_tx(tx)?;
            }

            if let Some(ref method) = connection_method {
                upsert_radio_endpoint_tx(tx, &radio_id, method)?;
            }
            let device = query_device_opt(tx, "radio_id = ?1", &&radio_id[..])?
                .ok_or(StorageError::DeviceNotFound)?;
            Ok(ConnectRadioOutcome {
                device,
                previous_radio_id,
                previous_public_key,
            })
        })
    }

    pub fn update_device_wifi_endpoint(
        &self,
        id: UuidBytes,
        host: String,
        port: u16,
        display_name: Option<String>,
    ) -> Result<bool, StorageError> {
        self.with_write_tx(|tx| {
            let Some(radio_id) = radio_id_by_device_id(tx, &id)? else {
                return Ok(false);
            };
            let existing_name: Option<String> = if display_name.is_none() {
                tx.query_row(
                    "SELECT display_name FROM radio_endpoints
                     WHERE radio_id = ?1 AND transport_kind = 'wifi' AND display_name IS NOT NULL
                     ORDER BY rowid ASC LIMIT 1;",
                    [&radio_id[..]],
                    |r| r.get(0),
                )
                .optional()?
                .flatten()
            } else {
                None
            };
            let method = ConnectionMethodDto::Wifi {
                display_name: display_name.or(existing_name),
                host,
                port,
            };
            upsert_radio_endpoint_tx(tx, &radio_id, &method)?;
            Ok(true)
        })
    }
}

impl SqliteStore {
    pub fn fetch_devices(&self) -> Result<Vec<DeviceDto>, StorageError> {
        let sql = format!(
            "SELECT {RADIO_SELECT_COLS} FROM radios ORDER BY last_connected DESC, device_id ASC;"
        );
        self.with_read_tx(|tx| {
            let rows = query_all(tx, &sql, [], map_radio_row)?;
            rows.into_iter().map(|d| hydrate_device(tx, d)).collect()
        })
    }

    pub fn fetch_device_by_id(&self, id: UuidBytes) -> Result<Option<DeviceDto>, StorageError> {
        self.with_read_tx(|tx| query_device_opt(tx, "device_id = ?1", &&id[..]))
    }

    pub fn fetch_device_by_radio_id(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Option<DeviceDto>, StorageError> {
        self.with_read_tx(|tx| query_device_opt(tx, "radio_id = ?1", &&radio_id[..]))
    }

    pub fn fetch_active_device(&self) -> Result<Option<DeviceDto>, StorageError> {
        let sql = format!(
            "SELECT {RADIO_SELECT_COLS} FROM radios WHERE is_active != 0 ORDER BY last_connected DESC, device_id ASC LIMIT 1;"
        );
        self.with_read_tx(|tx| {
            let Some(dto) = query_opt(tx, &sql, [], map_radio_row)? else {
                return Ok(None);
            };
            Ok(Some(hydrate_device(tx, dto)?))
        })
    }

    pub fn get_total_unread_counts(
        &self,
        radio_id: UuidBytes,
    ) -> Result<UnreadCounts, StorageError> {
        self.with_read_tx(|conn| {
            let contacts: i64 = conn.query_row("SELECT COALESCE(SUM(unread_count), 0) FROM contacts WHERE radio_id = ?1 AND unread_count > 0 AND is_muted = 0 AND is_blocked = 0 AND type_raw_value != 2;", [&radio_id[..]], |r| r.get(0))?;
            let channels: i64 = conn.query_row("SELECT COALESCE(SUM(CASE WHEN notification_level = ?2 THEN unread_mention_count ELSE unread_count END), 0) FROM channels WHERE radio_id = ?1 AND notification_level != 0 AND (unread_count > 0 OR unread_mention_count > 0);", params![&radio_id[..], NOTIFICATION_LEVEL_MENTIONS_ONLY], |r| r.get(0))?;
            let rooms: i64 = conn.query_row("SELECT COALESCE(SUM(unread_count), 0) FROM remote_node_sessions WHERE radio_id = ?1 AND notification_level != 0 AND unread_count > 0 AND role_raw_value = 3;", [&radio_id[..]], |r| r.get(0))?;
            Ok(UnreadCounts { contacts, channels, rooms })
        })
    }
}

fn load_identity_import_source_tx(
    conn: &Connection,
    device_id: UuidBytes,
    expected_radio_id: UuidBytes,
    expected_public_key: [u8; 32],
) -> Result<Option<DeviceDto>, StorageError> {
    let Some(cur) = query_device_opt(conn, "device_id = ?1", &&device_id[..])? else {
        return Ok(None);
    };
    if cur.radio_id != expected_radio_id
        || cur.public_key.as_slice() != expected_public_key.as_slice()
        || cur.connection_methods.is_empty()
    {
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
    if is_paired_non_ghost_tx(conn, target)? {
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
) -> Result<(), StorageError> {
    if is_radio_erase_pending_tx(tx, &cur.radio_id)? {
        return Err(StorageError::RadioErasePending);
    }
    let stored_ghost = query_device_opt(tx, "radio_id = ?1", &&updated_ghost.radio_id[..])?
        .ok_or(StorageError::DeviceNotFound)?;
    check_adoptable_target_tx(tx, &stored_ghost)?;
    let mut merged_endpoints = cur.connection_methods.clone();
    if !merged_endpoints.is_empty()
        && !merged_endpoints.iter().any(|m| !m.is_bluetooth())
        && let Some(wifi) = updated_ghost
            .connection_methods
            .iter()
            .find(|m| !m.is_bluetooth())
    {
        merged_endpoints.insert(0, wifi.clone());
    }
    tx.execute(
        "UPDATE node_status_snapshots SET self_radio_id = ?2 WHERE self_radio_id = ?1;",
        params![&cur.radio_id[..], &updated_ghost.radio_id[..]],
    )?;
    let _ = delete_radio_and_cleanup_shared_tx(tx, &cur.radio_id)?;
    upsert_radio_row_tx(tx, updated_ghost)?;
    replace_radio_endpoints_tx(tx, &updated_ghost.radio_id, &merged_endpoints)?;
    mark_locally_paired_radio_tx(tx, &updated_ghost.radio_id)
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
    next.connection_methods = ghost.connection_methods.clone();
    next.known_regions = ghost.known_regions.clone();
    next.last_contact_sync = ghost.last_contact_sync;
    next.default_flood_scope_name = ghost.default_flood_scope_name.clone();
    next.ocv_preset = ghost.ocv_preset.clone();
    next.custom_ocv_array_string = ghost.custom_ocv_array_string.clone();
    next.applied_radio_preset_id = ghost.applied_radio_preset_id.clone();
    copy_missing_local_presets(cur, &mut next);
    next
}

impl SqliteStore {
    pub fn demote_device_to_ghost(&self, id: UuidBytes) -> Result<Option<UuidBytes>, StorageError> {
        self.with_write_tx(|tx| {
            let Some(radio_id) = radio_id_by_device_id(tx, &id)? else {
                return Ok(None);
            };
            if is_radio_erase_pending_tx(tx, &radio_id)? {
                return Err(StorageError::RadioErasePending);
            }
            let new_id = new_uuid_v4()?;
            tx.execute(
                "UPDATE radios SET device_id = ?2, is_active = 0 WHERE radio_id = ?1;",
                params![&radio_id[..], &new_id[..]],
            )?;
            tx.execute(
                "DELETE FROM radio_endpoints WHERE radio_id = ?1;",
                [&radio_id[..]],
            )?;
            clear_locally_paired_radio_tx(tx, &radio_id)?;
            clear_pending_identity_import_for_radio_tx(tx, &radio_id)?;
            Ok(Some(new_id))
        })
    }

    pub fn set_pending_identity_import(
        &self,
        source_radio_id: UuidBytes,
        target_public_key: [u8; 32],
    ) -> Result<(), StorageError> {
        let mut buf = [0u8; 48];
        buf[..16].copy_from_slice(&source_radio_id);
        buf[16..].copy_from_slice(&target_public_key);
        self.exec_write(
            "INSERT OR REPLACE INTO store_meta (key, value) VALUES (?1, ?2);",
            params![PENDING_IDENTITY_IMPORT_META_KEY, encode_hex_lower(&buf)],
        )?;
        Ok(())
    }

    pub fn clear_pending_identity_import(&self) -> Result<(), StorageError> {
        self.with_write_tx(|tx| clear_pending_identity_import_tx(tx))
    }

    pub fn pending_identity_import(&self) -> Result<Option<(UuidBytes, [u8; 32])>, StorageError> {
        self.with_read(load_pending_identity_import_tx)
    }

    pub fn validate_identity_import_target(
        &self,
        device_id: UuidBytes,
        expected_radio_id: UuidBytes,
        expected_public_key: [u8; 32],
        target_public_key: [u8; 32],
    ) -> Result<(), StorageError> {
        self.with_read_tx(|tx| {
            let cur = load_identity_import_source_tx(
                tx,
                device_id,
                expected_radio_id,
                expected_public_key,
            )?
            .ok_or(StorageError::DeviceNotFound)?;
            if let Some(target) = query_device_opt(tx, "public_key = ?1", &&target_public_key[..])?
                && target.radio_id != cur.radio_id
            {
                check_adoptable_target_tx(tx, &target)?;
            }
            Ok(())
        })
    }

    pub fn import_connection_identity(
        &self,
        device_id: UuidBytes,
        expected_radio_id: UuidBytes,
        expected_public_key: [u8; 32],
        self_info: &SelfInfo,
        connection_method: Option<ConnectionMethodDto>,
        now_secs: Option<f64>,
    ) -> Result<Option<DeviceDto>, StorageError> {
        check_finite(self_info.latitude(), "latitude")?;
        check_finite(self_info.longitude(), "longitude")?;
        if let Some(now) = now_secs {
            check_finite(now, "last_connected")?;
        }
        self.with_write_tx(|tx| {
            let Some(mut cur) = load_identity_import_source_tx(
                tx,
                device_id,
                expected_radio_id,
                expected_public_key,
            )?
            else {
                return Ok(None);
            };

            let target_radio_id =
                match query_device_opt(tx, "public_key = ?1", &&self_info.public_key[..])? {
                    Some(ghost) if ghost.radio_id != cur.radio_id => {
                        let mut updated = adopted_metadata_from_current(&cur, &ghost);
                        apply_self_info_fields(&mut updated, self_info);
                        adopt_ghost_tx(tx, &cur, &updated)?;
                        ghost.radio_id
                    }
                    _ => {
                        apply_self_info_fields(&mut cur, self_info);
                        upsert_radio_row_tx(tx, &cur)?;
                        cur.radio_id
                    }
                };

            if let Some(ref method) = connection_method {
                upsert_radio_endpoint_tx(tx, &target_radio_id, method)?;
            }
            mark_locally_paired_radio_tx(tx, &target_radio_id)?;
            if let Some(now) = now_secs {
                tx.execute(
                    "UPDATE radios SET is_active = 0 WHERE is_active != 0 AND radio_id != ?1;",
                    [&target_radio_id[..]],
                )?;
                tx.execute(
                    "UPDATE radios SET is_active = 1, last_connected = ?2 WHERE radio_id = ?1;",
                    params![&target_radio_id[..], now],
                )?;
            }
            clear_pending_identity_import_for_radio_tx(tx, &expected_radio_id)?;
            query_device_opt(tx, "radio_id = ?1", &&target_radio_id[..])
        })
    }
}

fn map_pending_erase_row(r: &Row<'_>) -> Result<PendingRadioEraseDto, StorageError> {
    crate::db::row_dto!(r => PendingRadioEraseDto {
        radio_id: u 0, device_id: u 1, pairing_id: u 2, radio_name: g 3, is_factory_reset: g 4,
    })
}

pub(crate) fn is_radio_erase_pending_tx(
    conn: &Connection,
    radio_id: &UuidBytes,
) -> Result<bool, StorageError> {
    query_exists(
        conn,
        "SELECT EXISTS(SELECT 1 FROM pending_radio_erases WHERE radio_id = ?1);",
        [&radio_id[..]],
    )
}

pub(crate) fn delete_radio_and_cleanup_shared_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
) -> Result<Vec<Vec<u8>>, StorageError> {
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
    let unique_session_keys: BTreeSet<Vec<u8>> =
        pks_of("remote_node_sessions")?.into_iter().collect();
    let preview_urls: Vec<String> = query_all(
        tx,
        "SELECT DISTINCT link_preview_url FROM messages WHERE radio_id = ?1 AND link_preview_url IS NOT NULL;",
        [&radio_id[..]],
        |r| Ok(r.get::<_, String>(0)?),
    )?;

    tx.execute("DELETE FROM radios WHERE radio_id = ?1;", [&radio_id[..]])?;
    clear_locally_paired_radio_tx(tx, radio_id)?;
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

    let mut orphaned_session_keys = Vec::new();
    for pk in unique_contact_keys
        .into_iter()
        .chain(unique_session_keys.iter().cloned())
        .collect::<BTreeSet<_>>()
    {
        let in_sessions = has_pk("remote_node_sessions", &pk)?;
        if !in_sessions && unique_session_keys.contains(&pk) {
            orphaned_session_keys.push(pk.clone());
        }
        if !in_sessions && !has_pk("contacts", &pk)? {
            tx.execute(
                "DELETE FROM node_status_snapshots WHERE node_public_key = ?1 AND self_radio_id IS NULL;",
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
                "DELETE FROM link_preview_data WHERE url = ?1;",
                [url.as_str()],
            )?;
        }
    }
    Ok(orphaned_session_keys)
}

impl SqliteStore {
    pub fn fetch_pending_radio_erases(&self) -> Result<Vec<PendingRadioEraseDto>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                "SELECT radio_id, device_id, pairing_id, radio_name, is_factory_reset FROM pending_radio_erases;",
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
        device: &DeviceDto,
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
            "SELECT radio_id, device_id, pairing_id, radio_name, is_factory_reset FROM pending_radio_erases WHERE radio_id = ?1 LIMIT 1;",
            [&device.radio_id[..]],
            map_pending_erase_row,
        )?;
        let target = if let Some(found) = existing {
            found
        } else {
            let Some(stored) = query_device_opt(&tx, "device_id = ?1", &&device.id[..])? else {
                return Err(StorageError::DeviceNotFound);
            };
            if stored.radio_id != device.radio_id {
                return Err(StorageError::DeviceNotFound);
            }
            let target = PendingRadioEraseDto {
                radio_id: device.radio_id,
                device_id: device.id,
                pairing_id: bluetooth_peripheral_id(device).unwrap_or(device.id),
                radio_name: device.node_name.clone(),
                is_factory_reset: Some(is_factory_reset),
            };
            tx.execute(
                "INSERT INTO pending_radio_erases (radio_id, device_id, pairing_id, radio_name, is_factory_reset)
                 VALUES (?1, ?2, ?3, ?4, ?5);",
                params![
                    &target.radio_id[..],
                    &target.device_id[..],
                    &target.pairing_id[..],
                    &target.radio_name,
                    target.is_factory_reset,
                ],
            )?;
            clear_pending_identity_import_for_radio_tx(&tx, &device.radio_id)?;
            tx.commit()?;
            target
        };
        pre_advert_log_rx_hops.clear_for_radio(&device.radio_id);
        Ok(target)
    }

    pub fn cancel_radio_erase(&self, radio_id: UuidBytes) -> Result<(), StorageError> {
        let _ = self.exec_write(
            "DELETE FROM pending_radio_erases WHERE radio_id = ?1;",
            [&radio_id[..]],
        )?;
        Ok(())
    }

    pub fn complete_radio_erase(&self, radio_id: UuidBytes) -> Result<Vec<Vec<u8>>, StorageError> {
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
        let orphaned_session_keys = delete_radio_and_cleanup_shared_tx(&tx, &radio_id)?;
        tx.execute(
            "DELETE FROM pending_radio_erases WHERE radio_id = ?1;",
            [&radio_id[..]],
        )?;
        tx.commit()?;
        pre_advert_log_rx_hops.clear_for_radio(&radio_id);
        rx_log_inserts.remove(&radio_id);
        Ok(orphaned_session_keys)
    }
}
