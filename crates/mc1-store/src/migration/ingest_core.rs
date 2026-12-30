use crate::backup::commit::{AvatarRank, avatar_outranks};
use crate::backup::dto::{ContactNodeType, PairingState, RadioEndpoint};
use crate::backup::serde_codecs::secs_f64_to_ms_clamped;
use crate::backup::wire_v1_v2::WireConnectionMethodV1V2;
use crate::channel_slots::{
    ChannelKind, FloodScope, is_empty_zero_secret_channel, normalize_legacy_channel_secret,
};
use crate::codec::uuid_v4::UuidBytes;
use crate::db::blob_uuid;
use crate::error::StorageError;
use crate::migration::local_store::{
    LocalMigrationWriter, check_cancel, check_finite, check_opt_finite,
    normalize_notification_level, normalize_out_path_length,
};
use crate::migration::records::{
    ChannelMigrationRow, ContactAvatarMigrationRow, ContactMigrationRow, DeviceMigrationRow,
};
use crate::store::devices::{replace_radio_endpoints_tx, replace_radio_regions_tx};
use crate::store::sync_meta::sha256_bytes;
use meshcore::decode_hex;
use rusqlite::{OptionalExtension, TransactionBehavior, params};
use std::sync::atomic::AtomicBool;

macro_rules! radio_non_key_updates {
    () => {
        "node_name=excluded.node_name, firmware_version=excluded.firmware_version, \
         firmware_version_string=excluded.firmware_version_string, \
         manufacturer_name=excluded.manufacturer_name, build_date=excluded.build_date, \
         max_contacts=excluded.max_contacts, max_channels=excluded.max_channels, \
         frequency=excluded.frequency, bandwidth=excluded.bandwidth, \
         spreading_factor=excluded.spreading_factor, coding_rate=excluded.coding_rate, \
         tx_power=excluded.tx_power, max_tx_power=excluded.max_tx_power, \
         latitude=excluded.latitude, longitude=excluded.longitude, \
         client_repeat=excluded.client_repeat, path_hash_mode=excluded.path_hash_mode, \
         default_flood_scope_name=excluded.default_flood_scope_name, \
         pre_repeat_frequency=excluded.pre_repeat_frequency, \
         pre_repeat_bandwidth=excluded.pre_repeat_bandwidth, \
         pre_repeat_spreading_factor=excluded.pre_repeat_spreading_factor, \
         pre_repeat_coding_rate=excluded.pre_repeat_coding_rate, \
         manual_add_contacts=excluded.manual_add_contacts, \
         auto_add_config=excluded.auto_add_config, auto_add_max_hops=excluded.auto_add_max_hops, \
         multi_acks=excluded.multi_acks, telemetry_mode_base=excluded.telemetry_mode_base, \
         telemetry_mode_loc=excluded.telemetry_mode_loc, \
         telemetry_mode_env=excluded.telemetry_mode_env, \
         advert_location_policy=excluded.advert_location_policy, \
         ocv_preset=excluded.ocv_preset, \
         applied_radio_preset_id=excluded.applied_radio_preset_id, \
         custom_ocv_array_string=excluded.custom_ocv_array_string"
    };
}

macro_rules! contact_non_key_updates {
    () => {
        "name=excluded.name, type_raw_value=excluded.type_raw_value, flags=excluded.flags, \
         out_path_length=excluded.out_path_length, out_path=excluded.out_path, \
         last_advert_timestamp=excluded.last_advert_timestamp, latitude=excluded.latitude, \
         longitude=excluded.longitude, rf_last_modified_secs=excluded.rf_last_modified_secs, \
         last_heard_timestamp=excluded.last_heard_timestamp, nickname=excluded.nickname, \
         is_blocked=excluded.is_blocked, is_muted=excluded.is_muted, is_pinned=excluded.is_pinned, \
         last_message_date_ms=excluded.last_message_date_ms, unread_count=excluded.unread_count, \
         unread_mention_count=excluded.unread_mention_count, ocv_preset=excluded.ocv_preset, \
         custom_ocv_array_string=excluded.custom_ocv_array_string, is_my_node=excluded.is_my_node, \
         my_node_firmware_version=excluded.my_node_firmware_version"
    };
}

macro_rules! channel_non_key_updates {
    () => {
        "name=excluded.name, secret=excluded.secret, canonical_secret=excluded.canonical_secret, \
         kind=excluded.kind, \
         last_message_date_ms=excluded.last_message_date_ms, unread_count=excluded.unread_count, \
         unread_mention_count=excluded.unread_mention_count, \
         notification_level=excluded.notification_level, is_pinned=excluded.is_pinned, \
         flood_scope=excluded.flood_scope"
    };
}

const UPSERT_RADIO_SQL: &str = concat!(
    "INSERT INTO radios (radio_id, public_key, node_name, firmware_version, \
     firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels, \
     frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power, latitude, \
     longitude, client_repeat, path_hash_mode, default_flood_scope_name, \
     pre_repeat_frequency, pre_repeat_bandwidth, pre_repeat_spreading_factor, \
     pre_repeat_coding_rate, manual_add_contacts, auto_add_config, auto_add_max_hops, \
     multi_acks, telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env, \
     advert_location_policy, ocv_preset, \
     applied_radio_preset_id, custom_ocv_array_string) \
     VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24,?25,?26,?27,?28,?29,?30,?31,?32,?33,?34,?35) \
     ON CONFLICT(radio_id) DO UPDATE SET public_key=excluded.public_key, ",
    radio_non_key_updates!(),
    " ON CONFLICT(public_key) DO UPDATE SET ",
    radio_non_key_updates!(),
    " RETURNING radio_id;"
);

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

const UPSERT_CONTACT_SQL: &str = concat!(
    "INSERT INTO contacts (id, radio_id, public_key, name, type_raw_value, flags, \
     out_path_length, out_path, last_advert_timestamp, latitude, longitude, rf_last_modified_secs, \
     last_heard_timestamp, nickname, is_blocked, is_muted, is_pinned, last_message_date_ms, \
     unread_count, unread_mention_count, ocv_preset, custom_ocv_array_string, is_my_node, \
     my_node_firmware_version) \
     VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24) \
     ON CONFLICT(id) DO UPDATE SET radio_id=excluded.radio_id, public_key=excluded.public_key, ",
    contact_non_key_updates!(),
    " ON CONFLICT(radio_id, public_key) DO UPDATE SET ",
    contact_non_key_updates!(),
    ";"
);

const UPSERT_CHANNEL_BY_ID_SQL: &str = concat!(
    "INSERT INTO channels (id, radio_id, name, secret, canonical_secret, kind, \
     last_message_date_ms, unread_count, unread_mention_count, notification_level, is_pinned, \
     flood_scope) \
     VALUES (?1,?2,?3,?4,?4,?5,?6,?7,?8,?9,?10,?11) \
     ON CONFLICT(id) DO UPDATE SET radio_id=excluded.radio_id, ",
    channel_non_key_updates!(),
    ";"
);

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
            let mut stmt = tx.prepare(UPSERT_RADIO_SQL)?;
            let mut state_stmt = tx.prepare(UPSERT_LOCAL_RADIO_STATE_SQL)?;
            for row in rows {
                check_cancel(cancel)?;
                check_finite(row.latitude, "latitude")?;
                check_finite(row.longitude, "longitude")?;
                check_finite(row.last_connected, "last_connected")?;
                let pairing_state = upcast_1x_pairing_state(row);
                let last_connected_ms = secs_f64_to_ms_clamped(row.last_connected);
                let endpoints: Vec<RadioEndpoint> = row
                    .connection_methods
                    .iter()
                    .cloned()
                    .map(WireConnectionMethodV1V2::into_endpoint)
                    .collect();
                let normalized_default_scope = FloodScope::normalize_default_scope_name(
                    row.default_flood_scope_name.as_deref(),
                );
                let effective_radio_id: UuidBytes = stmt.query_row(
                    params![
                        &row.radio_id[..],
                        &row.public_key,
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
                    ],
                    |r| blob_uuid(r, 0),
                )?;
                state_stmt.execute(params![
                    &effective_radio_id[..],
                    pairing_state.as_sql_str(),
                    row.ble_pin,
                    last_connected_ms,
                    row.last_contact_sync,
                ])?;
                replace_radio_endpoints_tx(&tx, &effective_radio_id, &endpoints)?;
                replace_radio_regions_tx(&tx, &effective_radio_id, &row.known_regions)?;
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
            let mut av_stmt = tx.prepare(
                "INSERT OR REPLACE INTO contact_avatars (public_key, image_sha256, updated_at_ms, image_data)
                 VALUES (?1, ?2, ?3, ?4);",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                check_finite(row.latitude, "latitude")?;
                check_finite(row.longitude, "longitude")?;
                check_opt_finite(row.last_message_date, "last_message_date")?;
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
                stmt.execute(params![
                    &row.id[..],
                    &row.radio_id[..],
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
                ])?;

                if let Some(av_data) = row.avatar_image_data.as_ref().filter(|d| !d.is_empty())
                    && row.public_key.len() == 32
                    && !self.explicit_avatar_keys.contains(&row.public_key)
                {
                    let rank = AvatarRank {
                        last_msg_ms: last_message_date_ms,
                        last_heard: row.last_heard_timestamp,
                        last_mod: row.last_modified,
                        id: row.id,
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
            let mut slot_stmt = tx.prepare(
                "INSERT OR REPLACE INTO _mig_channel_slots (radio_id, slot_index, channel_id)
                 VALUES (?1, ?2, ?3);",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                if is_empty_zero_secret_channel(&row.name, &row.secret) {
                    continue;
                }
                check_opt_finite(row.last_message_date, "last_message_date")?;
                let last_message_date_ms = row.last_message_date.map(secs_f64_to_ms_clamped);
                let notif =
                    normalize_notification_level(row.notification_level, row.legacy_is_muted);
                let incoming_scope = FloodScope::from_legacy(
                    Some(&row.flood_scope_mode_raw_value),
                    row.region_scope.as_deref(),
                );
                let norm_secret = normalize_legacy_channel_secret(
                    &row.name,
                    &row.secret,
                    Some(row.channel_index),
                );
                let existing = find_by_secret
                    .query_row(params![&row.radio_id[..], norm_secret.as_slice()], |r| {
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
                    })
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
                        &row.id[..],
                        &row.radio_id[..],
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
                    row.id
                };
                slot_stmt.execute(params![
                    &row.radio_id[..],
                    row.channel_index,
                    &surviving_id[..],
                ])?;
                ingested += 1;
            }
        }
        tx.commit()?;
        Ok(ingested)
    }
}
