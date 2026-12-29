#![allow(dead_code)]

pub mod persistence_seeds;

use flate2::Compression;
use flate2::read::DeflateDecoder;
use flate2::write::DeflateEncoder;
use mc1_store::backup::dto::{RadioEndpoint, WifiEndpoint};
use mc1_store::backup::export::{ExportMetadata, export_backup};
use mc1_store::backup::stage::{BackupLimits, stage_backup_reader_with_limits};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::db::SqliteStore;
use rusqlite::{Row, TransactionBehavior, params};
use serde_json::{Map, Value};
use std::collections::HashSet;
use std::io::{Cursor, Read, Write};
use std::path::Path;
use std::sync::atomic::AtomicBool;

pub fn deflate_bytes(raw: &[u8]) -> Vec<u8> {
    let mut enc = DeflateEncoder::new(Vec::new(), Compression::default());
    enc.write_all(raw).expect("deflate write");
    enc.finish().expect("deflate finish")
}

fn blob16(r: &Row<'_>, idx: usize) -> rusqlite::Result<UuidBytes> {
    let v: Vec<u8> = r.get(idx)?;
    Ok(v.try_into().expect("uuid16"))
}

pub fn seed_unredacted_snapshot(store: &SqliteStore, snapshot: &Value, staging_dir: &Path) {
    let raw = serde_json::to_vec(snapshot).expect("serialize snapshot");
    let cancel = AtomicBool::new(false);
    let staged = stage_backup_reader_with_limits(
        Cursor::new(deflate_bytes(&raw)),
        staging_dir,
        &cancel,
        BackupLimits::default(),
    )
    .expect("stage preExistingSnapshot");
    let path_str = staged
        .staging_path()
        .expect("path")
        .to_str()
        .expect("utf8 path")
        .to_owned();

    store
        .with_write(|conn| {
            conn.execute("ATTACH DATABASE ?1 AS seed_src;", [&path_str])?;
            let res = {
                let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
                tx.execute_batch(
                    "
                    INSERT INTO main.radios (
                        radio_id, public_key, node_name, firmware_version, firmware_version_string,
                        manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth,
                        spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude, ble_pin,
                        client_repeat, path_hash_mode, default_flood_scope_name, pre_repeat_frequency,
                        pre_repeat_bandwidth, pre_repeat_spreading_factor, pre_repeat_coding_rate,
                        manual_add_contacts, auto_add_config, auto_add_max_hops, multi_acks, telemetry_mode_base,
                        telemetry_mode_loc, telemetry_mode_env, advert_location_policy, last_connected,
                        last_contact_sync, pairing_state, ocv_preset, applied_radio_preset_id, custom_ocv_array_string
                    ) SELECT radio_id, public_key, node_name, firmware_version, firmware_version_string,
                             manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth,
                             spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude, ble_pin,
                             client_repeat, path_hash_mode, default_flood_scope_name, pre_repeat_frequency,
                             pre_repeat_bandwidth, pre_repeat_spreading_factor, pre_repeat_coding_rate,
                             manual_add_contacts, auto_add_config, auto_add_max_hops, multi_acks, telemetry_mode_base,
                             telemetry_mode_loc, telemetry_mode_env, advert_location_policy, last_connected,
                             last_contact_sync, pairing_state, ocv_preset, applied_radio_preset_id, custom_ocv_array_string
                      FROM seed_src.devices;
                    ",
                )?;
                {
                    let mut dev_meta = tx.prepare(
                        "SELECT radio_id, endpoints_json, known_regions_json FROM seed_src.devices;",
                    )?;
                    let mut ep_ins = tx.prepare(
                        "INSERT OR IGNORE INTO main.radio_endpoints (radio_id, transport_kind, ble_address, host, port, display_name)
                         VALUES (?1, ?2, ?3, ?4, ?5, ?6);",
                    )?;
                    let mut reg_ins = tx.prepare(
                        "INSERT OR IGNORE INTO main.radio_regions (radio_id, name) VALUES (?1, ?2);",
                    )?;
                    let mut rows = dev_meta.query([])?;
                    while let Some(r) = rows.next()? {
                        let rid = blob16(r, 0)?;
                        let endpoints: Vec<RadioEndpoint> =
                            serde_json::from_str(&r.get::<_, String>(1)?).expect("endpoints");
                        let regions: Vec<String> =
                            serde_json::from_str(&r.get::<_, String>(2)?).expect("regions");
                        for ep in endpoints {
                            match ep {
                                RadioEndpoint::Bluetooth {
                                    address,
                                    display_name,
                                } => {
                                    ep_ins.execute(params![
                                        &rid[..],
                                        address.sql_transport_kind(),
                                        address.as_bytes(),
                                        Option::<&str>::None,
                                        Option::<u16>::None,
                                        display_name.as_deref(),
                                    ])?;
                                }
                                RadioEndpoint::Wifi(WifiEndpoint {
                                    display_name,
                                    host,
                                    port,
                                }) => {
                                    ep_ins.execute(params![
                                        &rid[..],
                                        "wifi",
                                        Option::<&[u8]>::None,
                                        host.as_str(),
                                        port,
                                        display_name.as_deref(),
                                    ])?;
                                }
                            }
                        }
                        for reg in regions {
                            reg_ins.execute(params![&rid[..], reg.as_str()])?;
                        }
                    }
                }
                tx.execute_batch(
                    "
                    INSERT INTO main.contacts (
                        id, radio_id, public_key, name, type_raw_value,
                        flags, out_path_length, out_path, last_advert_timestamp, latitude, longitude,
                        last_modified, last_heard_timestamp, nickname, is_blocked, is_muted,
                        is_pinned, last_message_date, unread_count, unread_mention_count, ocv_preset,
                        custom_ocv_array_string, is_my_node, my_node_firmware_version
                    ) SELECT id, radio_id, public_key, name, type_raw_value,
                             flags | CASE WHEN is_favorite != 0 THEN 1 ELSE 0 END,
                             out_path_length, out_path, last_advert_timestamp, latitude, longitude,
                             last_modified, COALESCE(last_heard_timestamp, 0), nickname, is_blocked, is_muted,
                             is_pinned, last_message_date, unread_count, unread_mention_count,
                             ocv_preset, custom_ocv_array_string, is_my_node, my_node_firmware_version
                      FROM seed_src.contacts;
                    INSERT OR IGNORE INTO main.contact_avatars (public_key, image_data, updated_at)
                      SELECT public_key, avatar_image_data, 0.0 FROM seed_src.contacts
                      WHERE avatar_image_data IS NOT NULL AND LENGTH(avatar_image_data) > 0;
                    INSERT INTO main.channels (
                        id, radio_id, name, secret, canonical_secret, kind,
                        is_enabled, last_message_date, unread_count, unread_mention_count,
                        notification_level, is_pinned, region_scope, flood_scope_mode_raw_value
                    ) SELECT id, radio_id, name, secret, canonical_secret, kind, is_enabled,
                             last_message_date, unread_count, unread_mention_count, notification_level,
                             is_pinned, region_scope, flood_scope_mode_raw_value
                      FROM seed_src.channels;
                    INSERT INTO main.remote_node_sessions (
                        id, radio_id, public_key, name, role_raw_value,
                        latitude, longitude, permission_level_raw_value, last_connected_date,
                        last_battery_millivolts, last_uptime_seconds, last_noise_floor, unread_count,
                        notification_level, is_pinned, last_rx_airtime_seconds, neighbor_count,
                        last_sync_timestamp, last_message_date
                    ) SELECT id, radio_id, public_key, name, role_raw_value,
                             latitude, longitude, permission_level_raw_value, last_connected_date,
                             last_battery_millivolts, last_uptime_seconds, last_noise_floor, unread_count,
                             notification_level, is_pinned, last_rx_airtime_seconds, neighbor_count,
                             last_sync_timestamp, last_message_date
                      FROM seed_src.remote_node_sessions;
                    INSERT INTO main.messages (
                        admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp, created_at, sort_date,
                        direction_raw_value, status, text_type_raw_value, ack_code, path_length, snr,
                        rssi, path_nodes, sender_key_prefix, sender_node_name, reply_to_id,
                        round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts,
                        deduplication_key, link_preview_url, link_preview_title, contains_self_mention,
                        mention_seen, failure_seen, timestamp_corrected, sender_timestamp, reaction_summary,
                        reaction_target_message_id, reaction_sender_name, route_type_raw_value, region_scope,
                        region_scope_matches_json, transport_raw_value, payload_kind, media_blob,
                        has_wire_send_time, has_inline_media, searchable_text_override
                    ) SELECT ROW_NUMBER() OVER (ORDER BY m.sort_date ASC, m.timestamp ASC, m.created_at ASC, m.id ASC),
                             m.id, m.radio_id, m.contact_id,
                             COALESCE(
                                 m.channel_id,
                                 (SELECT c.id FROM seed_src.channels c
                                  WHERE c.radio_id = m.radio_id
                                    AND c.legacy_channel_index = m.legacy_channel_index
                                  LIMIT 1)
                             ),
                             m.text, m.timestamp, m.created_at, m.sort_date,
                             m.direction_raw_value, m.status, m.text_type_raw_value, m.ack_code, m.path_length, m.snr,
                             m.rssi, m.path_nodes, m.sender_key_prefix, m.sender_node_name, m.reply_to_id,
                             m.round_trip_time, m.heard_repeats, m.send_count, m.retry_attempt, m.max_retry_attempts,
                             m.deduplication_key, m.link_preview_url, m.link_preview_title, m.contains_self_mention,
                             m.mention_seen, m.failure_seen, m.timestamp_corrected, m.sender_timestamp, m.reaction_summary,
                             m.reaction_target_message_id, m.reaction_sender_name, m.route_type_raw_value, m.region_scope,
                             m.region_scope_matches_json, m.transport_raw_value, m.payload_kind, m.media_blob,
                             m.has_wire_send_time, m.has_inline_media, m.searchable_text_override
                      FROM seed_src.messages m;
                    INSERT INTO main.message_repeats SELECT * FROM seed_src.message_repeats;
                    INSERT INTO main.reactions (
                        id, message_id, emoji, sender_name, message_hash, raw_text,
                        received_at, contact_id, radio_id, status_raw_value, failure_seen
                    ) SELECT id, message_id, emoji, sender_name, message_hash, raw_text,
                             received_at, contact_id, radio_id, status_raw_value, failure_seen
                      FROM seed_src.reactions;
                    INSERT INTO main.room_messages (
                        admitted_seq, id, session_id, author_key_prefix, author_name, text,
                        timestamp, created_at, is_from_self, deduplication_key, status,
                        ack_code, round_trip_time, retry_attempt, max_retry_attempts,
                        failure_seen, has_inline_media, searchable_text_override
                    ) SELECT COALESCE((SELECT MAX(admitted_seq) FROM main.messages), 0)
                             + ROW_NUMBER() OVER (ORDER BY timestamp ASC, created_at ASC, id ASC),
                             id, session_id, author_key_prefix, author_name, text,
                             timestamp, created_at, is_from_self, deduplication_key, status,
                             ack_code, round_trip_time, retry_attempt, max_retry_attempts,
                             failure_seen, has_inline_media, searchable_text_override
                      FROM seed_src.room_messages;
                    INSERT INTO main.admitted_seq_counter (singleton, high_water)
                    VALUES (1, MAX(
                        COALESCE((SELECT MAX(admitted_seq) FROM main.messages), 0),
                        COALESCE((SELECT MAX(admitted_seq) FROM main.room_messages), 0)
                    ))
                    ON CONFLICT(singleton) DO UPDATE SET high_water = MAX(high_water, excluded.high_water);
                    UPDATE main.contacts
                    SET last_read_watermark = (
                        SELECT MAX(m.admitted_seq) FROM main.messages m
                        WHERE m.contact_id = main.contacts.id AND m.channel_id IS NULL
                    )
                    WHERE unread_count = 0;
                    UPDATE main.channels
                    SET last_read_watermark = (
                        SELECT MAX(m.admitted_seq) FROM main.messages m
                        WHERE m.channel_id = main.channels.id
                    )
                    WHERE unread_count = 0;
                    UPDATE main.remote_node_sessions
                    SET last_read_watermark = (
                        SELECT MAX(rm.admitted_seq) FROM main.room_messages rm
                        WHERE rm.session_id = main.remote_node_sessions.id
                    )
                    WHERE unread_count = 0;
                    INSERT INTO main.saved_trace_paths SELECT * FROM seed_src.saved_trace_paths;
                    INSERT INTO main.trace_path_runs SELECT * FROM seed_src.trace_path_runs;
                    INSERT INTO main.blocked_channel_senders SELECT * FROM seed_src.blocked_channel_senders;
                    INSERT INTO main.node_status_snapshots SELECT * FROM seed_src.node_status_snapshots;
                    INSERT INTO main.discovered_nodes SELECT * FROM seed_src.discovered_nodes;
                    ",
                )?;
                tx.commit()?;
                Ok(())
            };
            let _ = conn.execute_batch("DETACH DATABASE seed_src;");
            res
        })
        .expect("seed snapshot");
}

pub fn read_unredacted_post_commit_snapshot(store: &SqliteStore) -> Map<String, Value> {
    let mut deflated = Vec::new();
    let cancel = AtomicBool::new(false);
    let meta = ExportMetadata {
        export_date: 0.0,
        app_version: "snapshot".to_owned(),
        app_build: "0".to_owned(),
        user_defaults: None,
    };
    export_backup(store, &mut deflated, &meta, &cancel).expect("export post-commit");
    let mut raw = Vec::new();
    DeflateDecoder::new(deflated.as_slice())
        .read_to_end(&mut raw)
        .expect("inflate post-commit");
    let mut obj: Map<String, Value> = serde_json::from_slice(&raw).expect("parse post-commit");

    let unredacted_devices: Vec<Value> = store
        .fetch_devices()
        .expect("read unredacted devices")
        .into_iter()
        .map(|d| serde_json::to_value(d).expect("dev json"))
        .collect();

    obj.insert("devices".to_owned(), Value::Array(unredacted_devices));
    obj
}

pub fn pre_existing_ids(snapshot: Option<&Value>, field: &str) -> HashSet<String> {
    let mut out = HashSet::new();
    if let Some(arr) = snapshot
        .and_then(|s| s.get(field))
        .and_then(Value::as_array)
    {
        for item in arr {
            if let Some(id) = item.get("id").and_then(Value::as_str) {
                out.insert(id.to_owned());
            }
        }
    }
    out
}
