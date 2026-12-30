use crate::backup::commit::{AvatarRank, avatar_outranks};
use crate::backup::dto::{ContactNodeType, PairingState, RadioEndpoint};
use crate::backup::serde_codecs::secs_f64_to_ms_clamped;
use crate::backup::wire_v1_v2::WireConnectionMethodV1V2;
use crate::channel_slots::{
    ChannelKind, FloodScope, is_empty_zero_secret_channel, normalize_legacy_channel_secret,
};
use crate::codec::uuid_v4::UuidBytes;
use crate::codec::uuid_v5::{
    derive_channel_id, derive_contact_id, derive_radio_id_or_legacy_fallback,
    normalize_migrated_radio_public_key,
};
use crate::db::blob_uuid;
use crate::error::StorageError;
use crate::migration::local_store::{
    LocalMigrationWriter, check_cancel, check_finite, check_opt_finite,
    normalize_notification_level, normalize_out_path_length,
};
use crate::migration::records::{
    ChannelMigrationRow, ContactAvatarMigrationRow, ContactMigrationRow, DeviceMigrationRow,
};
use crate::store::devices::{
    insert_radio_endpoints_tx, insert_radio_regions_tx, replace_radio_endpoints_tx,
    replace_radio_regions_tx,
};
use crate::store::sync_meta::sha256_bytes;
use meshcore::decode_hex;
use rusqlite::{OptionalExtension, Transaction, TransactionBehavior, params};
use std::sync::atomic::AtomicBool;

fn pairing_state_rank(state: PairingState) -> i64 {
    match state {
        PairingState::Paired => 2,
        PairingState::ImportedUnpaired => 1,
        PairingState::Ghost => 0,
    }
}

fn pairing_state_from_rank(rank: i64) -> PairingState {
    match rank {
        2 => PairingState::Paired,
        1 => PairingState::ImportedUnpaired,
        _ => PairingState::Ghost,
    }
}

pub(crate) fn resolve_radio_id_opt_tx(
    tx: &Transaction<'_>,
    raw_radio_id: UuidBytes,
) -> Result<Option<UuidBytes>, StorageError> {
    Ok(tx
        .query_row(
            "SELECT canonical_radio_id FROM _mig_radio_map WHERE legacy_radio_id = ?1 LIMIT 1;",
            [&raw_radio_id[..]],
            |r| blob_uuid(r, 0),
        )
        .optional()?)
}

pub(crate) fn resolve_radio_id_tx(
    tx: &Transaction<'_>,
    raw_radio_id: UuidBytes,
) -> Result<UuidBytes, StorageError> {
    Ok(resolve_radio_id_opt_tx(tx, raw_radio_id)?.unwrap_or(raw_radio_id))
}

pub(crate) fn resolve_preferred_radio_id_tx(
    tx: &Transaction<'_>,
    radio_id: UuidBytes,
    legacy_radio_id: UuidBytes,
) -> Result<UuidBytes, StorageError> {
    if let Some(mapped) = resolve_radio_id_opt_tx(tx, radio_id)? {
        return Ok(mapped);
    }
    Ok(resolve_radio_id_opt_tx(tx, legacy_radio_id)?.unwrap_or(radio_id))
}

fn radio_rank_tx(
    tx: &Transaction<'_>,
    raw_radio_id: UuidBytes,
) -> Result<(i64, i64, i64), StorageError> {
    let rank = tx
        .query_row(
            "SELECT rank_pairing, rank_active, rank_last_connected_ms
             FROM _mig_radio_map
             WHERE legacy_radio_id = ?1
             LIMIT 1;",
            [&raw_radio_id[..]],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?;
    Ok(rank.unwrap_or((0, 0, 0)))
}

const INSERT_RADIO_SQL: &str = "INSERT INTO radios (
     radio_id, public_key, node_name, firmware_version, firmware_version_string,
     manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth,
     spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude,
     client_repeat, path_hash_mode, default_flood_scope_name, pre_repeat_frequency,
     pre_repeat_bandwidth, pre_repeat_spreading_factor, pre_repeat_coding_rate,
     manual_add_contacts, auto_add_config, auto_add_max_hops, multi_acks,
     telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env, advert_location_policy,
     ocv_preset, applied_radio_preset_id, custom_ocv_array_string
 ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24,?25,?26,?27,?28,?29,?30,?31,?32,?33,?34,?35);";

const UPDATE_RADIO_WINNING_SQL: &str = "UPDATE radios SET
     node_name = ?2, firmware_version = ?3, firmware_version_string = ?4,
     manufacturer_name = ?5, build_date = ?6,
     max_contacts = MAX(max_contacts, ?7), max_channels = MAX(max_channels, ?8),
     frequency = ?9, bandwidth = ?10, spreading_factor = ?11, coding_rate = ?12,
     tx_power = ?13, max_tx_power = ?14, latitude = ?15, longitude = ?16,
     client_repeat = ?17, path_hash_mode = ?18,
     default_flood_scope_name = COALESCE(?19, default_flood_scope_name),
     pre_repeat_frequency = COALESCE(?20, pre_repeat_frequency),
     pre_repeat_bandwidth = COALESCE(?21, pre_repeat_bandwidth),
     pre_repeat_spreading_factor = COALESCE(?22, pre_repeat_spreading_factor),
     pre_repeat_coding_rate = COALESCE(?23, pre_repeat_coding_rate),
     manual_add_contacts = ?24, auto_add_config = ?25, auto_add_max_hops = ?26,
     multi_acks = ?27, telemetry_mode_base = ?28, telemetry_mode_loc = ?29,
     telemetry_mode_env = ?30, advert_location_policy = ?31,
     ocv_preset = COALESCE(?32, ocv_preset),
     applied_radio_preset_id = COALESCE(?33, applied_radio_preset_id),
     custom_ocv_array_string = COALESCE(?34, custom_ocv_array_string)
 WHERE radio_id = ?1;";

const UPDATE_RADIO_LOSING_SQL: &str = "UPDATE radios SET
     max_contacts = MAX(max_contacts, ?2),
     max_channels = MAX(max_channels, ?3),
     default_flood_scope_name = COALESCE(default_flood_scope_name, ?4),
     ocv_preset = COALESCE(ocv_preset, ?5),
     applied_radio_preset_id = COALESCE(applied_radio_preset_id, ?6),
     custom_ocv_array_string = COALESCE(custom_ocv_array_string, ?7)
 WHERE radio_id = ?1;";

const UPSERT_LOCAL_RADIO_STATE_SQL: &str = "INSERT INTO local_radio_state (radio_id, pairing_state, ble_pin, last_connected_ms, last_contact_sync_secs) \
     VALUES (?1, ?2, ?3, ?4, ?5) \
     ON CONFLICT(radio_id) DO UPDATE SET \
         pairing_state=excluded.pairing_state, \
         ble_pin=excluded.ble_pin, \
         last_connected_ms=excluded.last_connected_ms, \
         last_contact_sync_secs=excluded.last_contact_sync_secs;";

fn upcast_1x_pairing_state(row: &DeviceMigrationRow) -> PairingState {
    let has_bluetooth = row
        .connection_methods
        .iter()
        .any(|m| matches!(m, WireConnectionMethodV1V2::Bluetooth { .. }));
    let has_wifi = row
        .connection_methods
        .iter()
        .any(|m| matches!(m, WireConnectionMethodV1V2::Wifi { .. }));
    let locally_paired_wifi = has_wifi
        && !row.public_key.is_empty()
        && row.id == mc1_codecs::derive_device_uuid_bytes(&row.public_key);
    if row.is_active || has_bluetooth || locally_paired_wifi {
        PairingState::Paired
    } else if has_wifi {
        PairingState::ImportedUnpaired
    } else {
        PairingState::Ghost
    }
}

macro_rules! contact_merge_updates {
    () => {
        "name = CASE WHEN excluded.rf_last_modified_secs >= contacts.rf_last_modified_secs THEN excluded.name ELSE contacts.name END, \
         type_raw_value = CASE WHEN excluded.rf_last_modified_secs >= contacts.rf_last_modified_secs THEN excluded.type_raw_value ELSE contacts.type_raw_value END, \
         flags = (contacts.flags | (excluded.flags & 1)) | CASE WHEN excluded.rf_last_modified_secs >= contacts.rf_last_modified_secs THEN excluded.flags ELSE 0 END, \
         out_path_length = CASE WHEN excluded.rf_last_modified_secs >= contacts.rf_last_modified_secs THEN excluded.out_path_length ELSE contacts.out_path_length END, \
         out_path = CASE WHEN excluded.rf_last_modified_secs >= contacts.rf_last_modified_secs THEN excluded.out_path ELSE contacts.out_path END, \
         last_advert_timestamp = MAX(contacts.last_advert_timestamp, excluded.last_advert_timestamp), \
         latitude = CASE WHEN excluded.rf_last_modified_secs >= contacts.rf_last_modified_secs THEN excluded.latitude ELSE contacts.latitude END, \
         longitude = CASE WHEN excluded.rf_last_modified_secs >= contacts.rf_last_modified_secs THEN excluded.longitude ELSE contacts.longitude END, \
         rf_last_modified_secs = MAX(contacts.rf_last_modified_secs, excluded.rf_last_modified_secs), \
         last_heard_timestamp = MAX(contacts.last_heard_timestamp, excluded.last_heard_timestamp), \
         nickname = COALESCE(excluded.nickname, contacts.nickname), \
         is_blocked = MAX(contacts.is_blocked, excluded.is_blocked), \
         is_muted = MAX(contacts.is_muted, excluded.is_muted), \
         is_pinned = MAX(contacts.is_pinned, excluded.is_pinned), \
         last_message_date_ms = CASE \
             WHEN contacts.last_message_date_ms IS NULL THEN excluded.last_message_date_ms \
             WHEN excluded.last_message_date_ms IS NULL THEN contacts.last_message_date_ms \
             ELSE MAX(contacts.last_message_date_ms, excluded.last_message_date_ms) \
         END, \
         unread_count = MAX(contacts.unread_count, excluded.unread_count), \
         unread_mention_count = MAX(contacts.unread_mention_count, excluded.unread_mention_count), \
         ocv_preset = COALESCE(excluded.ocv_preset, contacts.ocv_preset), \
         custom_ocv_array_string = COALESCE(excluded.custom_ocv_array_string, contacts.custom_ocv_array_string), \
         is_my_node = MAX(contacts.is_my_node, excluded.is_my_node), \
         my_node_firmware_version = COALESCE(excluded.my_node_firmware_version, contacts.my_node_firmware_version)"
    };
}

const UPSERT_CONTACT_SQL: &str = concat!(
    "INSERT INTO contacts (id, radio_id, public_key, name, type_raw_value, flags, \
     out_path_length, out_path, last_advert_timestamp, latitude, longitude, rf_last_modified_secs, \
     last_heard_timestamp, nickname, is_blocked, is_muted, is_pinned, last_message_date_ms, \
     unread_count, unread_mention_count, ocv_preset, custom_ocv_array_string, is_my_node, \
     my_node_firmware_version) \
     VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24) \
     ON CONFLICT(id) DO UPDATE SET ",
    contact_merge_updates!(),
    " ON CONFLICT(radio_id, public_key) DO UPDATE SET ",
    contact_merge_updates!(),
    " RETURNING id;"
);

const UPSERT_CHANNEL_BY_ID_SQL: &str = "INSERT INTO channels (id, radio_id, name, secret, canonical_secret, kind, \
     last_message_date_ms, unread_count, unread_mention_count, notification_level, is_pinned, \
     flood_scope) \
     VALUES (?1,?2,?3,?4,?4,?5,?6,?7,?8,?9,?10,?11) \
     ON CONFLICT(id) DO UPDATE SET \
         name=excluded.name, secret=excluded.secret, canonical_secret=excluded.canonical_secret, \
         kind=excluded.kind, last_message_date_ms=excluded.last_message_date_ms, \
         unread_count=excluded.unread_count, unread_mention_count=excluded.unread_mention_count, \
         notification_level=excluded.notification_level, is_pinned=excluded.is_pinned, \
         flood_scope=excluded.flood_scope;";

impl LocalMigrationWriter {
    pub fn ingest_devices_batch(
        &mut self,
        rows: &[DeviceMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        check_cancel(cancel)?;
        if rows.is_empty() {
            return Ok(0);
        }
        let tx = self
            .conn_mut()?
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        {
            let mut find_existing = tx.prepare(
                "SELECT r.radio_id, COALESCE(s.pairing_state, 'ghost'), COALESCE(s.ble_pin, 0),
                        COALESCE(s.last_connected_ms, 0), COALESCE(s.last_contact_sync_secs, 0)
                 FROM radios r
                 LEFT JOIN local_radio_state s ON s.radio_id = r.radio_id
                 WHERE r.radio_id = ?1 OR r.public_key = ?2
                 LIMIT 1;",
            )?;
            let mut ins_radio = tx.prepare(INSERT_RADIO_SQL)?;
            let mut upd_winning = tx.prepare(UPDATE_RADIO_WINNING_SQL)?;
            let mut upd_losing = tx.prepare(UPDATE_RADIO_LOSING_SQL)?;
            let mut state_stmt = tx.prepare(UPSERT_LOCAL_RADIO_STATE_SQL)?;
            let mut map_stmt = tx.prepare(
                "INSERT INTO _mig_radio_map (legacy_radio_id, canonical_radio_id, rank_pairing, rank_active, rank_last_connected_ms)
                 VALUES (?1, ?2, ?3, ?4, ?5)
                 ON CONFLICT(legacy_radio_id) DO UPDATE SET
                     canonical_radio_id = excluded.canonical_radio_id,
                     rank_pairing = MAX(_mig_radio_map.rank_pairing, excluded.rank_pairing),
                     rank_active = MAX(_mig_radio_map.rank_active, excluded.rank_active),
                     rank_last_connected_ms = MAX(_mig_radio_map.rank_last_connected_ms, excluded.rank_last_connected_ms);",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                check_finite(row.latitude, "latitude")?;
                check_finite(row.longitude, "longitude")?;
                check_finite(row.last_connected, "last_connected")?;
                let pairing_state = upcast_1x_pairing_state(row);
                let incoming_pairing_rank = pairing_state_rank(pairing_state);
                let incoming_active_rank = i64::from(row.is_active);
                let last_connected_ms = secs_f64_to_ms_clamped(row.last_connected);
                let canonical_radio_id =
                    derive_radio_id_or_legacy_fallback(&row.public_key, &row.radio_id);
                let effective_public_key =
                    normalize_migrated_radio_public_key(&row.public_key, &canonical_radio_id);
                let endpoints: Vec<RadioEndpoint> = row
                    .connection_methods
                    .iter()
                    .cloned()
                    .map(WireConnectionMethodV1V2::into_endpoint)
                    .collect();
                let normalized_default_scope = FloodScope::normalize_default_scope_name(
                    row.default_flood_scope_name.as_deref(),
                );
                let existing = find_existing
                    .query_row(
                        params![&canonical_radio_id[..], &effective_public_key],
                        |r| {
                            Ok((
                                blob_uuid(r, 0)?,
                                r.get::<_, String>(1)?,
                                r.get::<_, u32>(2)?,
                                r.get::<_, i64>(3)?,
                                r.get::<_, u32>(4)?,
                            ))
                        },
                    )
                    .optional()?;
                let effective_radio_id = if let Some((
                    existing_rid,
                    existing_state_raw,
                    existing_ble_pin,
                    existing_last_connected_ms,
                    existing_last_contact_sync,
                )) = existing
                {
                    let existing_state = PairingState::from_sql_str(&existing_state_raw)?;
                    let existing_pairing_rank = pairing_state_rank(existing_state);
                    let (_, existing_active_rank, _) = radio_rank_tx(&tx, existing_rid)?;
                    let incoming_wins = (
                        incoming_pairing_rank,
                        incoming_active_rank,
                        last_connected_ms,
                    ) >= (
                        existing_pairing_rank,
                        existing_active_rank,
                        existing_last_connected_ms,
                    );
                    if incoming_wins {
                        upd_winning.execute(params![
                            &existing_rid[..],
                            &row.node_name,
                            row.firmware_version,
                            &row.firmware_version_string,
                            &row.manufacturer_name,
                            &row.build_date,
                            row.max_contacts,
                            row.max_channels,
                            row.frequency,
                            row.bandwidth,
                            row.spreading_factor,
                            row.coding_rate,
                            row.tx_power,
                            row.max_tx_power,
                            row.latitude,
                            row.longitude,
                            row.client_repeat,
                            row.path_hash_mode,
                            normalized_default_scope.as_deref(),
                            row.pre_repeat_frequency,
                            row.pre_repeat_bandwidth,
                            row.pre_repeat_spreading_factor,
                            row.pre_repeat_coding_rate,
                            row.manual_add_contacts,
                            row.auto_add_config,
                            row.auto_add_max_hops,
                            row.multi_acks,
                            row.telemetry_mode_base,
                            row.telemetry_mode_loc,
                            row.telemetry_mode_env,
                            row.advert_location_policy,
                            row.ocv_preset.as_deref(),
                            row.applied_radio_preset_id.as_deref(),
                            row.custom_ocv_array_string.as_deref(),
                        ])?;
                    } else {
                        upd_losing.execute(params![
                            &existing_rid[..],
                            row.max_contacts,
                            row.max_channels,
                            normalized_default_scope.as_deref(),
                            row.ocv_preset.as_deref(),
                            row.applied_radio_preset_id.as_deref(),
                            row.custom_ocv_array_string.as_deref(),
                        ])?;
                    }
                    let merged_pairing =
                        pairing_state_from_rank(existing_pairing_rank.max(incoming_pairing_rank));
                    let merged_ble_pin = if incoming_wins && row.ble_pin != 0 {
                        row.ble_pin
                    } else if existing_ble_pin != 0 {
                        existing_ble_pin
                    } else {
                        row.ble_pin
                    };
                    state_stmt.execute(params![
                        &existing_rid[..],
                        merged_pairing.as_sql_str(),
                        merged_ble_pin,
                        existing_last_connected_ms.max(last_connected_ms),
                        existing_last_contact_sync.max(row.last_contact_sync),
                    ])?;
                    if incoming_wins && endpoints.iter().any(RadioEndpoint::is_bluetooth) {
                        tx.execute(
                            "DELETE FROM local_radio_ble_endpoints WHERE radio_id = ?1;",
                            [&existing_rid[..]],
                        )?;
                    }
                    insert_radio_endpoints_tx(&tx, &existing_rid, &endpoints)?;
                    insert_radio_regions_tx(&tx, &existing_rid, &row.known_regions)?;
                    existing_rid
                } else {
                    ins_radio.execute(params![
                        &canonical_radio_id[..],
                        &effective_public_key,
                        &row.node_name,
                        row.firmware_version,
                        &row.firmware_version_string,
                        &row.manufacturer_name,
                        &row.build_date,
                        row.max_contacts,
                        row.max_channels,
                        row.frequency,
                        row.bandwidth,
                        row.spreading_factor,
                        row.coding_rate,
                        row.tx_power,
                        row.max_tx_power,
                        row.latitude,
                        row.longitude,
                        row.client_repeat,
                        row.path_hash_mode,
                        normalized_default_scope.as_deref(),
                        row.pre_repeat_frequency,
                        row.pre_repeat_bandwidth,
                        row.pre_repeat_spreading_factor,
                        row.pre_repeat_coding_rate,
                        row.manual_add_contacts,
                        row.auto_add_config,
                        row.auto_add_max_hops,
                        row.multi_acks,
                        row.telemetry_mode_base,
                        row.telemetry_mode_loc,
                        row.telemetry_mode_env,
                        row.advert_location_policy,
                        row.ocv_preset.as_deref(),
                        row.applied_radio_preset_id.as_deref(),
                        row.custom_ocv_array_string.as_deref(),
                    ])?;
                    state_stmt.execute(params![
                        &canonical_radio_id[..],
                        pairing_state.as_sql_str(),
                        row.ble_pin,
                        last_connected_ms,
                        row.last_contact_sync,
                    ])?;
                    replace_radio_endpoints_tx(&tx, &canonical_radio_id, &endpoints)?;
                    replace_radio_regions_tx(&tx, &canonical_radio_id, &row.known_regions)?;
                    canonical_radio_id
                };
                map_stmt.execute(params![
                    &row.radio_id[..],
                    &effective_radio_id[..],
                    incoming_pairing_rank,
                    incoming_active_rank,
                    last_connected_ms,
                ])?;
                map_stmt.execute(params![
                    &effective_radio_id[..],
                    &effective_radio_id[..],
                    incoming_pairing_rank,
                    incoming_active_rank,
                    last_connected_ms,
                ])?;
            }
        }
        tx.commit()?;
        Ok(rows.len())
    }

    pub fn ingest_contact_avatars_batch(
        &mut self,
        rows: &[ContactAvatarMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        check_cancel(cancel)?;
        if rows.is_empty() {
            return Ok(0);
        }
        let mut inserted = 0usize;
        let Some(conn) = self.conn.as_mut() else {
            return Err(StorageError::Io(std::io::Error::other("migration closed")));
        };
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        {
            let mut stmt = tx.prepare(
                "INSERT OR REPLACE INTO contact_avatars (public_key, image_sha256, updated_at_ms, image_data)
                 VALUES (?1, ?2, ?3, ?4);",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                if row.public_key_hex.is_empty() || row.image_data.is_empty() {
                    continue;
                }
                check_finite(row.updated_at, "updated_at")?;
                let Ok(pk) = decode_hex(row.public_key_hex.trim()) else {
                    continue;
                };
                if pk.len() != 32 {
                    continue;
                }
                let sha = sha256_bytes(&row.image_data);
                let updated_at_ms = secs_f64_to_ms_clamped(row.updated_at);
                stmt.execute(params![
                    pk.as_slice(),
                    &sha[..],
                    updated_at_ms,
                    &row.image_data
                ])?;
                self.legacy_avatar_winners.remove(&pk);
                self.explicit_avatar_keys.insert(pk);
                inserted += 1;
            }
        }
        tx.commit()?;
        Ok(inserted)
    }

    pub fn ingest_contacts_batch(
        &mut self,
        rows: &[ContactMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        check_cancel(cancel)?;
        if rows.is_empty() {
            return Ok(0);
        }
        let now_ms = secs_f64_to_ms_clamped(self.now_secs);
        let Some(conn) = self.conn.as_mut() else {
            return Err(StorageError::Io(std::io::Error::other("migration closed")));
        };
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        {
            let mut stmt = tx.prepare(UPSERT_CONTACT_SQL)?;
            let mut map_stmt = tx.prepare(
                "INSERT OR REPLACE INTO _mig_contact_id_map (legacy_id, canonical_id)
                 VALUES (?1, ?2);",
            )?;
            let mut av_stmt = tx.prepare(
                "INSERT OR REPLACE INTO contact_avatars (public_key, image_sha256, updated_at_ms, image_data)
                 VALUES (?1, ?2, ?3, ?4);",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                check_finite(row.latitude, "latitude")?;
                check_finite(row.longitude, "longitude")?;
                check_opt_finite(row.last_message_date, "last_message_date")?;
                let canonical_radio_id = resolve_radio_id_tx(&tx, row.radio_id)?;
                let canonical_contact_id = derive_contact_id(&canonical_radio_id, &row.public_key);
                let last_message_date_ms = row.last_message_date.map(secs_f64_to_ms_clamped);
                let norm_path_len = normalize_out_path_length(row.out_path_length);
                let flags = if row.is_favorite {
                    row.flags | meshcore::ContactFlags::FAVORITE.0
                } else {
                    row.flags & !meshcore::ContactFlags::FAVORITE.0
                };
                let is_repeater =
                    ContactNodeType::from_byte(row.type_raw_value) == ContactNodeType::Repeater;
                let unread_count = if is_repeater { 0 } else { row.unread_count };
                let unread_mention_count = if is_repeater {
                    0
                } else {
                    row.unread_mention_count
                };
                let surviving_id: UuidBytes = stmt.query_row(
                    params![
                        &canonical_contact_id[..],
                        &canonical_radio_id[..],
                        &row.public_key,
                        &row.name,
                        row.type_raw_value,
                        flags,
                        norm_path_len,
                        &row.out_path,
                        row.last_advert_timestamp,
                        row.latitude,
                        row.longitude,
                        row.last_modified,
                        row.last_heard_timestamp,
                        row.nickname.as_deref(),
                        row.is_blocked,
                        row.is_muted,
                        row.is_pinned,
                        last_message_date_ms,
                        unread_count,
                        unread_mention_count,
                        row.ocv_preset.as_deref(),
                        row.custom_ocv_array_string.as_deref(),
                        row.is_my_node,
                        row.my_node_firmware_version.as_deref(),
                    ],
                    |r| blob_uuid(r, 0),
                )?;
                map_stmt.execute(params![&row.id[..], &surviving_id[..]])?;
                map_stmt.execute(params![&surviving_id[..], &surviving_id[..]])?;

                if let Some(av_data) = row.avatar_image_data.as_ref().filter(|d| !d.is_empty())
                    && row.public_key.len() == 32
                    && !self.explicit_avatar_keys.contains(&row.public_key)
                {
                    let rank = AvatarRank {
                        last_msg_ms: last_message_date_ms,
                        last_heard: row.last_heard_timestamp,
                        last_mod: row.last_modified,
                        id: surviving_id,
                    };
                    let wins = self
                        .legacy_avatar_winners
                        .get(&row.public_key)
                        .is_none_or(|&prev| avatar_outranks(rank, prev));
                    if wins {
                        let sha = sha256_bytes(av_data);
                        av_stmt.execute(params![
                            row.public_key.as_slice(),
                            &sha[..],
                            now_ms,
                            av_data
                        ])?;
                        self.legacy_avatar_winners
                            .insert(row.public_key.clone(), rank);
                    }
                }
            }
        }
        tx.commit()?;
        Ok(rows.len())
    }

    pub fn ingest_channels_batch(
        &mut self,
        rows: &[ChannelMigrationRow],
        cancel: &AtomicBool,
    ) -> Result<usize, StorageError> {
        check_cancel(cancel)?;
        if rows.is_empty() {
            return Ok(0);
        }
        let Some(conn) = self.conn.as_mut() else {
            return Err(StorageError::Io(std::io::Error::other("migration closed")));
        };
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let mut ingested = 0usize;
        {
            let mut find_by_secret = tx.prepare(
                "SELECT id, name, last_message_date_ms, unread_count, unread_mention_count,
                        notification_level, is_pinned, flood_scope
                 FROM channels
                 WHERE radio_id = ?1 AND canonical_secret = ?2
                 LIMIT 1;",
            )?;
            let mut merge_stmt = tx.prepare(
                "UPDATE channels
                 SET name = ?2, kind = ?3, last_message_date_ms = ?4,
                     unread_count = ?5, unread_mention_count = ?6, notification_level = ?7,
                     is_pinned = ?8, flood_scope = ?9
                 WHERE id = ?1;",
            )?;
            let mut ins_stmt = tx.prepare(UPSERT_CHANNEL_BY_ID_SQL)?;
            let mut map_stmt = tx.prepare(
                "INSERT OR REPLACE INTO _mig_channel_id_map (legacy_id, canonical_id)
                 VALUES (?1, ?2);",
            )?;
            let mut legacy_slot_stmt = tx.prepare(
                "INSERT OR REPLACE INTO _mig_legacy_channel_slots (legacy_radio_id, slot_index, channel_id)
                 VALUES (?1, ?2, ?3);",
            )?;
            let mut find_active_slot = tx.prepare(
                "SELECT rank_pairing, rank_active, rank_last_connected_ms
                 FROM _mig_active_channel_slots
                 WHERE radio_id = ?1 AND slot_index = ?2
                 LIMIT 1;",
            )?;
            let mut active_slot_stmt = tx.prepare(
                "INSERT OR REPLACE INTO _mig_active_channel_slots (
                     radio_id, slot_index, channel_id, rank_pairing, rank_active, rank_last_connected_ms
                 ) VALUES (?1, ?2, ?3, ?4, ?5, ?6);",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                if is_empty_zero_secret_channel(&row.name, &row.secret) {
                    continue;
                }
                check_opt_finite(row.last_message_date, "last_message_date")?;
                let norm_secret = normalize_legacy_channel_secret(
                    &row.name,
                    &row.secret,
                    Some(row.channel_index),
                );
                if norm_secret.is_empty() {
                    continue;
                }
                let raw_legacy_radio_id = row.legacy_radio_id.unwrap_or(row.radio_id);
                let canonical_radio_id =
                    resolve_preferred_radio_id_tx(&tx, row.radio_id, raw_legacy_radio_id)?;
                let (rank_pairing, rank_active, rank_last_connected_ms) =
                    radio_rank_tx(&tx, raw_legacy_radio_id)?;
                let canonical_channel_id = derive_channel_id(&canonical_radio_id, &norm_secret);
                let last_message_date_ms = row.last_message_date.map(secs_f64_to_ms_clamped);
                let notif =
                    normalize_notification_level(row.notification_level, row.legacy_is_muted);
                let incoming_scope = FloodScope::from_legacy(
                    Some(&row.flood_scope_mode_raw_value),
                    row.region_scope.as_deref(),
                );
                let existing = find_by_secret
                    .query_row(
                        params![&canonical_radio_id[..], norm_secret.as_slice()],
                        |r| {
                            Ok((
                                blob_uuid(r, 0)?,
                                r.get::<_, String>(1)?,
                                r.get::<_, Option<i64>>(2)?,
                                r.get::<_, i64>(3)?,
                                r.get::<_, i64>(4)?,
                                r.get::<_, u8>(5)?,
                                r.get::<_, bool>(6)?,
                                r.get::<_, String>(7)?,
                            ))
                        },
                    )
                    .optional()?;
                let surviving_id = if let Some((
                    existing_id,
                    existing_name,
                    existing_last_msg_ms,
                    existing_unread,
                    existing_mention,
                    existing_notif,
                    existing_pinned,
                    existing_scope_raw,
                )) = existing
                {
                    let name = if existing_id == row.id || existing_name.trim().is_empty() {
                        row.name.as_str()
                    } else {
                        existing_name.as_str()
                    };
                    let kind = ChannelKind::classify(name, &norm_secret);
                    let last_msg_ms = match (existing_last_msg_ms, last_message_date_ms) {
                        (Some(a), Some(b)) => Some(a.max(b)),
                        (a, b) => a.or(b),
                    };
                    let merged_notif = if existing_notif == 2 && notif != 2 {
                        notif
                    } else {
                        existing_notif
                    };
                    let existing_scope = FloodScope::from_sql_str(&existing_scope_raw)?;
                    let merged_scope = if existing_scope == FloodScope::Inherit {
                        incoming_scope
                    } else {
                        existing_scope
                    };
                    let merged_scope_sql = merged_scope.to_sql_string();
                    merge_stmt.execute(params![
                        &existing_id[..],
                        name,
                        kind.as_sql_str(),
                        last_msg_ms,
                        existing_unread.max(row.unread_count),
                        existing_mention.max(row.unread_mention_count),
                        merged_notif,
                        existing_pinned || row.is_pinned,
                        &merged_scope_sql,
                    ])?;
                    existing_id
                } else {
                    let kind = ChannelKind::classify(&row.name, &norm_secret);
                    let scope_sql = incoming_scope.to_sql_string();
                    ins_stmt.execute(params![
                        &canonical_channel_id[..],
                        &canonical_radio_id[..],
                        &row.name,
                        norm_secret.as_slice(),
                        kind.as_sql_str(),
                        last_message_date_ms,
                        row.unread_count,
                        row.unread_mention_count,
                        notif,
                        row.is_pinned,
                        &scope_sql,
                    ])?;
                    canonical_channel_id
                };
                map_stmt.execute(params![&row.id[..], &surviving_id[..]])?;
                map_stmt.execute(params![&surviving_id[..], &surviving_id[..]])?;
                legacy_slot_stmt.execute(params![
                    &raw_legacy_radio_id[..],
                    row.channel_index,
                    &surviving_id[..],
                ])?;
                let existing_rank: Option<(i64, i64, i64)> = find_active_slot
                    .query_row(params![&canonical_radio_id[..], row.channel_index], |r| {
                        Ok((r.get(0)?, r.get(1)?, r.get(2)?))
                    })
                    .optional()?;
                let wins_active_slot = existing_rank.is_none_or(|existing_r| {
                    (rank_pairing, rank_active, rank_last_connected_ms) >= existing_r
                });
                if wins_active_slot {
                    active_slot_stmt.execute(params![
                        &canonical_radio_id[..],
                        row.channel_index,
                        &surviving_id[..],
                        rank_pairing,
                        rank_active,
                        rank_last_connected_ms,
                    ])?;
                }
                ingested += 1;
            }
        }
        tx.commit()?;
        Ok(ingested)
    }
}
