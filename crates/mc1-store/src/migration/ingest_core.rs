use crate::backup::commit::{AvatarRank, avatar_outranks};
use crate::channel_slots::canonical_channel_secret;
use crate::error::StorageError;
use crate::migration::local_store::{
    LocalMigrationWriter, check_cancel, check_finite, check_opt_finite, default_override,
    normalize_notification_level, normalize_out_path_length,
};
use crate::migration::records::{
    ChannelMigrationRow, ContactAvatarMigrationRow, ContactMigrationRow, DeviceMigrationRow,
};
use crate::store::devices::{
    clear_locally_paired_radio_tx, insert_radio_regions_tx, mark_locally_paired_radio_tx,
    replace_radio_endpoints_tx,
};
use crate::store::text_rules::migration_override_to_db;
use meshcore::decode_hex;
use rusqlite::{TransactionBehavior, params};
use std::sync::atomic::AtomicBool;

fn cascade_delete_colliding_radio_tx(
    tx: &rusqlite::Transaction<'_>,
    old_rid: &[u8],
) -> Result<(), StorageError> {
    for sql in [
        "DELETE FROM message_repeats WHERE message_id IN (SELECT id FROM messages WHERE radio_id = ?1);",
        "DELETE FROM legacy_message_preview_blobs WHERE radio_id = ?1 OR message_id IN (SELECT id FROM messages WHERE radio_id = ?1);",
        "DELETE FROM reactions WHERE radio_id = ?1 OR message_id IN (SELECT id FROM messages WHERE radio_id = ?1);",
        "DELETE FROM room_messages WHERE session_id IN (SELECT id FROM remote_node_sessions WHERE radio_id = ?1);",
        "DELETE FROM trace_path_runs WHERE saved_path_id IN (SELECT id FROM saved_trace_paths WHERE radio_id = ?1);",
        "DELETE FROM node_status_snapshots WHERE self_radio_id = ?1;",
        "DELETE FROM pending_sends WHERE radio_id = ?1;",
        "DELETE FROM radio_endpoints WHERE radio_id = ?1;",
        "DELETE FROM radio_regions WHERE radio_id = ?1;",
        "DELETE FROM contacts WHERE radio_id = ?1;",
        "DELETE FROM channels WHERE radio_id = ?1;",
        "DELETE FROM messages WHERE radio_id = ?1;",
        "DELETE FROM remote_node_sessions WHERE radio_id = ?1;",
        "DELETE FROM saved_trace_paths WHERE radio_id = ?1;",
        "DELETE FROM blocked_channel_senders WHERE radio_id = ?1;",
        "DELETE FROM discovered_nodes WHERE radio_id = ?1;",
        "DELETE FROM rx_log_entries WHERE radio_id = ?1;",
        "DELETE FROM recently_blocked_messages WHERE radio_id = ?1;",
        "DELETE FROM watchlist_failures WHERE radio_id = ?1;",
        "DELETE FROM radios WHERE radio_id = ?1;",
    ] {
        tx.execute(sql, [old_rid])?;
    }
    if let Ok(rid) = <[u8; 16]>::try_from(old_rid) {
        clear_locally_paired_radio_tx(tx, &rid)?;
    }
    Ok(())
}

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
            let mut find_colliding = tx.prepare(
                "SELECT radio_id FROM radios WHERE radio_id = ?1 OR public_key = ?2 OR device_id = ?3;",
            )?;
            let mut del_endpoints =
                tx.prepare("DELETE FROM radio_endpoints WHERE radio_id = ?1;")?;
            let mut del_regions = tx.prepare("DELETE FROM radio_regions WHERE radio_id = ?1;")?;
            let mut del_radio = tx.prepare("DELETE FROM radios WHERE radio_id = ?1;")?;
            let mut stmt = tx.prepare(
                "INSERT OR REPLACE INTO radios (device_id, radio_id, public_key, node_name, firmware_version, firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude, ble_pin, client_repeat, path_hash_mode, default_flood_scope_name, pre_repeat_frequency, pre_repeat_bandwidth, pre_repeat_spreading_factor, pre_repeat_coding_rate, manual_add_contacts, auto_add_config, auto_add_max_hops, multi_acks, telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env, advert_location_policy, last_connected, last_contact_sync, is_active, ocv_preset, applied_radio_preset_id, custom_ocv_array_string) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24,?25,?26,?27,?28,?29,?30,?31,?32,?33,?34,?35,?36,?37,?38,?39,?40);",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                check_finite(row.latitude, "latitude")?;
                check_finite(row.longitude, "longitude")?;
                check_finite(row.last_connected, "last_connected")?;
                let colliding: Vec<Vec<u8>> = find_colliding
                    .query_map(
                        params![&row.radio_id[..], &row.public_key, &row.id[..]],
                        |r| r.get(0),
                    )?
                    .collect::<Result<_, _>>()?;
                for old_rid in &colliding {
                    if old_rid.as_slice() == row.radio_id.as_slice() {
                        del_endpoints.execute([old_rid.as_slice()])?;
                        del_regions.execute([old_rid.as_slice()])?;
                        del_radio.execute([old_rid.as_slice()])?;
                        clear_locally_paired_radio_tx(&tx, &row.radio_id)?;
                    } else {
                        cascade_delete_colliding_radio_tx(&tx, old_rid.as_slice())?;
                    }
                }
                if row.is_active {
                    tx.execute(
                        "UPDATE radios SET is_active = 0 WHERE is_active != 0 AND radio_id != ?1;",
                        [&row.radio_id[..]],
                    )?;
                }
                stmt.execute(crate::store::devices::radio_params!(row))?;
                replace_radio_endpoints_tx(&tx, &row.radio_id, &row.connection_methods)?;
                del_regions.execute([&row.radio_id[..]])?;
                insert_radio_regions_tx(&tx, &row.radio_id, &row.known_regions)?;
                if row.connection_methods.iter().any(|m| !m.is_bluetooth())
                    && (row.is_active
                        || (!row.public_key.is_empty()
                            && row.id == mc1_codecs::derive_device_uuid_bytes(&row.public_key)))
                {
                    mark_locally_paired_radio_tx(&tx, &row.radio_id)?;
                }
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
            let mut stmt = tx.prepare(
                "INSERT OR REPLACE INTO contacts (id, radio_id, public_key, name, type_raw_value, flags, out_path_length, out_path, last_advert_timestamp, latitude, longitude, last_modified, last_heard_timestamp, nickname, is_blocked, is_muted, is_pinned, last_message_date, unread_count, unread_mention_count, ocv_preset, custom_ocv_array_string, is_my_node, my_node_firmware_version, text_rules_override) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24,?25);",
            )?;
            let mut av_stmt = tx.prepare(
                "INSERT OR REPLACE INTO contact_avatars (public_key, image_data, updated_at) VALUES (?1, ?2, ?3);",
            )?;
            for row in rows {
                check_cancel(cancel)?;
                check_finite(row.latitude, "latitude")?;
                check_finite(row.longitude, "longitude")?;
                check_opt_finite(row.last_message_date, "last_message_date")?;
                let norm_path_len = normalize_out_path_length(row.out_path_length);
                let ovr = migration_override_to_db(&row.text_rules_override);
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
                    ovr,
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
        {
            let mut stmt = tx.prepare(
                "INSERT OR REPLACE INTO channels (id, radio_id, channel_index, name, secret, is_enabled, last_message_date, unread_count, unread_mention_count, notification_level, is_pinned, region_scope, flood_scope_mode_raw_value, text_rules_override) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14);",
            )?;
            for row in rows {
                check_cancel(cancel)?;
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
                let ovr = migration_override_to_db(&row.text_rules_override);
                let canon_secret = canonical_channel_secret(&row.secret);
                stmt.execute(params![
                    &row.id[..],
                    &row.radio_id[..],
                    row.channel_index,
                    &row.name,
                    canon_secret,
                    row.is_enabled,
                    row.last_message_date,
                    row.unread_count,
                    row.unread_mention_count,
                    notif,
                    row.is_pinned,
                    row.region_scope.as_deref(),
                    mode,
                    ovr,
                ])?;
            }
        }
        tx.commit()?;
        Ok(rows.len())
    }
}
