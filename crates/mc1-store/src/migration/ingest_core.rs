use crate::backup::commit::{AvatarRank, avatar_outranks};
use crate::backup::dto::{PairingState, RadioEndpoint};
use crate::backup::wire_v1_v2::WireConnectionMethodV1V2;
use crate::channel_slots::{
    ChannelFloodScope, ChannelKind, is_empty_zero_secret_channel, normalize_legacy_channel_secret,
};
use crate::codec::uuid_v4::UuidBytes;
use crate::db::blob_uuid;
use crate::error::StorageError;
use crate::migration::local_store::{
    LocalMigrationWriter, check_cancel, check_finite, check_opt_finite, default_override,
    normalize_notification_level, normalize_out_path_length,
};
use crate::migration::records::{
    ChannelMigrationRow, ContactAvatarMigrationRow, ContactMigrationRow, DeviceMigrationRow,
};
use crate::store::devices::{replace_radio_endpoints_tx, replace_radio_regions_tx};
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
         latitude=excluded.latitude, longitude=excluded.longitude, ble_pin=excluded.ble_pin, \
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
         last_connected=excluded.last_connected, last_contact_sync=excluded.last_contact_sync, \
         pairing_state=excluded.pairing_state, ocv_preset=excluded.ocv_preset, \
         applied_radio_preset_id=excluded.applied_radio_preset_id, \
         custom_ocv_array_string=excluded.custom_ocv_array_string"
    };
}

macro_rules! contact_non_key_updates {
    () => {
        "name=excluded.name, type_raw_value=excluded.type_raw_value, flags=excluded.flags, \
         out_path_length=excluded.out_path_length, out_path=excluded.out_path, \
         last_advert_timestamp=excluded.last_advert_timestamp, latitude=excluded.latitude, \
         longitude=excluded.longitude, last_modified=excluded.last_modified, \
         last_heard_timestamp=excluded.last_heard_timestamp, nickname=excluded.nickname, \
         is_blocked=excluded.is_blocked, is_muted=excluded.is_muted, is_pinned=excluded.is_pinned, \
         last_message_date=excluded.last_message_date, unread_count=excluded.unread_count, \
         unread_mention_count=excluded.unread_mention_count, ocv_preset=excluded.ocv_preset, \
         custom_ocv_array_string=excluded.custom_ocv_array_string, is_my_node=excluded.is_my_node, \
         my_node_firmware_version=excluded.my_node_firmware_version"
    };
}

macro_rules! channel_non_key_updates {
    () => {
        "name=excluded.name, secret=excluded.secret, canonical_secret=excluded.canonical_secret, \
         kind=excluded.kind, is_enabled=excluded.is_enabled, \
         last_message_date=excluded.last_message_date, unread_count=excluded.unread_count, \
         unread_mention_count=excluded.unread_mention_count, \
         notification_level=excluded.notification_level, is_pinned=excluded.is_pinned, \
         region_scope=excluded.region_scope, \
         flood_scope_mode_raw_value=excluded.flood_scope_mode_raw_value"
    };
}

const UPSERT_RADIO_SQL: &str = concat!(
    "INSERT INTO radios (radio_id, public_key, node_name, firmware_version, \
     firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels, \
     frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power, latitude, \
     longitude, ble_pin, client_repeat, path_hash_mode, default_flood_scope_name, \
     pre_repeat_frequency, pre_repeat_bandwidth, pre_repeat_spreading_factor, \
     pre_repeat_coding_rate, manual_add_contacts, auto_add_config, auto_add_max_hops, \
     multi_acks, telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env, \
     advert_location_policy, last_connected, last_contact_sync, pairing_state, ocv_preset, \
     applied_radio_preset_id, custom_ocv_array_string) \
     VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24,?25,?26,?27,?28,?29,?30,?31,?32,?33,?34,?35,?36,?37,?38,?39) \
     ON CONFLICT(radio_id) DO UPDATE SET public_key=excluded.public_key, ",
    radio_non_key_updates!(),
    " ON CONFLICT(public_key) DO UPDATE SET ",
    radio_non_key_updates!(),
    " RETURNING radio_id;"
);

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
     out_path_length, out_path, last_advert_timestamp, latitude, longitude, last_modified, \
     last_heard_timestamp, nickname, is_blocked, is_muted, is_pinned, last_message_date, \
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
    "INSERT INTO channels (id, radio_id, name, secret, canonical_secret, kind, is_enabled, \
     last_message_date, unread_count, unread_mention_count, notification_level, is_pinned, \
     region_scope, flood_scope_mode_raw_value) \
     VALUES (?1,?2,?3,?4,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13) \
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
            for row in rows {
                check_cancel(cancel)?;
                check_finite(row.latitude, "latitude")?;
                check_finite(row.longitude, "longitude")?;
                check_finite(row.last_connected, "last_connected")?;
                let pairing_state = upcast_1x_pairing_state(row);
                let endpoints: Vec<RadioEndpoint> = row
                    .connection_methods
                    .iter()
                    .cloned()
                    .map(WireConnectionMethodV1V2::into_endpoint)
                    .collect();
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
                        row.ble_pin,
                        row.client_repeat,
                        row.path_hash_mode,
                        row.default_flood_scope_name.as_deref(),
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
                        row.last_connected,
                        row.last_contact_sync,
                        pairing_state.as_sql_str(),
                        row.ocv_preset.as_deref(),
                        row.applied_radio_preset_id.as_deref(),
                        row.custom_ocv_array_string.as_deref(),
                    ],
                    |r| blob_uuid(r, 0),
                )?;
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
            let mut stmt = tx.prepare("INSERT OR REPLACE INTO contact_avatars (public_key, image_data, updated_at) VALUES (?1, ?2, ?3);")?;
            for row in rows {
                check_cancel(cancel)?;
                if row.public_key_hex.is_empty() || row.image_data.is_empty() {
                    continue;
                }
                check_finite(row.updated_at, "updated_at")?;
                let Ok(pk) = decode_hex(row.public_key_hex.trim()) else {
                    continue;
                };
                if pk.is_empty() {
                    continue;
                }
                stmt.execute(params![pk.as_slice(), &row.image_data, row.updated_at])?;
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
        let now_secs = self.now_secs;
        let Some(conn) = self.conn.as_mut() else {
            return Err(StorageError::Io(std::io::Error::other("migration closed")));
        };
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        {
            let mut stmt = tx.prepare(UPSERT_CONTACT_SQL)?;
            let mut av_stmt = tx.prepare(
                "INSERT OR REPLACE INTO contact_avatars (public_key, image_data, updated_at) VALUES (?1, ?2, ?3);",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                check_finite(row.latitude, "latitude")?;
                check_finite(row.longitude, "longitude")?;
                check_opt_finite(row.last_message_date, "last_message_date")?;
                let norm_path_len = normalize_out_path_length(row.out_path_length);
                let flags = if row.is_favorite {
                    row.flags | meshcore::ContactFlags::FAVORITE.0
                } else {
                    row.flags & !meshcore::ContactFlags::FAVORITE.0
                };
                let unread_count =
                    if row.type_raw_value == meshcore::ContactType::Repeater.as_byte() {
                        0
                    } else {
                        row.unread_count
                    };
                let unread_mention_count =
                    if row.type_raw_value == meshcore::ContactType::Repeater.as_byte() {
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
                    row.last_message_date,
                    unread_count,
                    unread_mention_count,
                    row.ocv_preset.as_deref(),
                    row.custom_ocv_array_string.as_deref(),
                    row.is_my_node,
                    row.my_node_firmware_version.as_deref(),
                ])?;

                if let Some(av_data) = row.avatar_image_data.as_ref().filter(|d| !d.is_empty())
                    && !row.public_key.is_empty()
                    && !self.explicit_avatar_keys.contains(&row.public_key)
                {
                    let rank = AvatarRank {
                        last_msg: row.last_message_date,
                        last_heard: row.last_heard_timestamp,
                        last_mod: row.last_modified,
                        id: row.id,
                    };
                    let wins = self
                        .legacy_avatar_winners
                        .get(&row.public_key)
                        .is_none_or(|&prev| avatar_outranks(rank, prev));
                    if wins {
                        av_stmt.execute(params![row.public_key.as_slice(), av_data, now_secs])?;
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
                "SELECT id, name, is_enabled, last_message_date, unread_count, unread_mention_count,
                        notification_level, is_pinned, region_scope, flood_scope_mode_raw_value
                 FROM channels
                 WHERE radio_id = ?1 AND canonical_secret = ?2
                 LIMIT 1;",
            )?;
            let mut merge_stmt = tx.prepare(
                "UPDATE channels
                 SET name = ?2, kind = ?3, is_enabled = ?4, last_message_date = ?5,
                     unread_count = ?6, unread_mention_count = ?7, notification_level = ?8,
                     is_pinned = ?9, region_scope = ?10, flood_scope_mode_raw_value = ?11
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
                let notif =
                    normalize_notification_level(row.notification_level, row.legacy_is_muted);
                let base_mode = default_override(&row.flood_scope_mode_raw_value);
                let mode = if base_mode == "inherit"
                    && row.region_scope.as_deref().is_some_and(|s| !s.is_empty())
                {
                    "specific"
                } else {
                    base_mode
                };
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
                            r.get::<_, bool>(2)?,
                            r.get::<_, Option<f64>>(3)?,
                            r.get::<_, i64>(4)?,
                            r.get::<_, i64>(5)?,
                            r.get::<_, u8>(6)?,
                            r.get::<_, bool>(7)?,
                            r.get::<_, Option<String>>(8)?,
                            r.get::<_, String>(9)?,
                        ))
                    })
                    .optional()?;
                let surviving_id = if let Some((
                    existing_id,
                    existing_name,
                    existing_enabled,
                    existing_last_msg,
                    existing_unread,
                    existing_mention,
                    existing_notif,
                    existing_pinned,
                    existing_region,
                    existing_mode,
                )) = existing
                {
                    let name = if existing_id == row.id || existing_name.trim().is_empty() {
                        row.name.as_str()
                    } else {
                        existing_name.as_str()
                    };
                    let kind = ChannelKind::classify(name, &norm_secret);
                    let last_msg = match (existing_last_msg, row.last_message_date) {
                        (Some(a), Some(b)) => Some(a.max(b)),
                        (a, b) => a.or(b),
                    };
                    let merged_notif = if existing_notif == 2 && notif != 2 {
                        notif
                    } else {
                        existing_notif
                    };
                    let (merged_mode, merged_region) =
                        if ChannelFloodScope::recompose(&existing_mode, existing_region.as_deref())
                            == ChannelFloodScope::Inherit
                        {
                            match ChannelFloodScope::recompose(mode, row.region_scope.as_deref()) {
                                ChannelFloodScope::Inherit => (existing_mode, existing_region),
                                ChannelFloodScope::AllRegions => ("allRegions".to_owned(), None),
                                ChannelFloodScope::Region(r) => ("specific".to_owned(), Some(r)),
                            }
                        } else {
                            (existing_mode, existing_region)
                        };
                    merge_stmt.execute(params![
                        &existing_id[..],
                        name,
                        kind.as_sql_str(),
                        existing_enabled || row.is_enabled,
                        last_msg,
                        existing_unread.max(row.unread_count),
                        existing_mention.max(row.unread_mention_count),
                        merged_notif,
                        existing_pinned || row.is_pinned,
                        merged_region.as_deref(),
                        merged_mode.as_str(),
                    ])?;
                    existing_id
                } else {
                    let kind = ChannelKind::classify(&row.name, &norm_secret);
                    ins_stmt.execute(params![
                        &row.id[..],
                        &row.radio_id[..],
                        &row.name,
                        norm_secret.as_slice(),
                        kind.as_sql_str(),
                        row.is_enabled,
                        row.last_message_date,
                        row.unread_count,
                        row.unread_mention_count,
                        notif,
                        row.is_pinned,
                        row.region_scope.as_deref(),
                        mode,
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
