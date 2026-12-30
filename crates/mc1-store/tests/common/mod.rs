#![allow(dead_code)]

pub mod persistence_seeds;

use flate2::Compression;
use flate2::read::DeflateDecoder;
use flate2::write::DeflateEncoder;
use mc1_store::backup::dto::{MessagePayloadKind, RadioEndpoint, WifiEndpoint};
use mc1_store::backup::export::{ExportMetadata, export_backup};
use mc1_store::backup::stage::{BackupLimits, stage_backup_reader_with_limits};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::codec::uuid_v5::outgoing_message_dedup_key;
use mc1_store::db::SqliteStore;
use rusqlite::{Row, TransactionBehavior, params};
use serde_json::{Map, Value};
use sha2::{Digest, Sha256};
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
                        spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude,
                        client_repeat, path_hash_mode, default_flood_scope_name, pre_repeat_frequency,
                        pre_repeat_bandwidth, pre_repeat_spreading_factor, pre_repeat_coding_rate,
                        manual_add_contacts, auto_add_config, auto_add_max_hops, multi_acks, telemetry_mode_base,
                        telemetry_mode_loc, telemetry_mode_env, advert_location_policy,
                        ocv_preset, applied_radio_preset_id, custom_ocv_array_string
                    ) SELECT radio_id, public_key, node_name, firmware_version, firmware_version_string,
                             manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth,
                             spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude,
                             client_repeat, path_hash_mode, default_flood_scope_name, pre_repeat_frequency,
                             pre_repeat_bandwidth, pre_repeat_spreading_factor, pre_repeat_coding_rate,
                             manual_add_contacts, auto_add_config, auto_add_max_hops, multi_acks, telemetry_mode_base,
                             telemetry_mode_loc, telemetry_mode_env, advert_location_policy,
                             ocv_preset, applied_radio_preset_id, custom_ocv_array_string
                      FROM seed_src.devices;
                    INSERT INTO main.local_radio_state (
                        radio_id, pairing_state, ble_pin, last_connected_ms, last_contact_sync_secs
                    ) SELECT radio_id, pairing_state, ble_pin, last_connected_ms, last_contact_sync_secs
                      FROM seed_src.devices;
                    ",
                )?;
                {
                    let mut dev_meta = tx.prepare(
                        "SELECT radio_id, endpoints_json, known_regions_json FROM seed_src.devices;",
                    )?;
                    let mut ble_ins = tx.prepare(
                        "INSERT OR REPLACE INTO main.local_radio_ble_endpoints (radio_id, transport_kind, ble_address, display_name)
                         VALUES (?1, ?2, ?3, ?4);",
                    )?;
                    let mut wifi_ins = tx.prepare(
                        "INSERT OR REPLACE INTO main.radio_wifi_endpoints (radio_id, host, host_norm, port, display_name, sort_order, updated_at_ms)
                         VALUES (?1, ?2, ?3, ?4, ?5, ?6, 0);",
                    )?;
                    let mut reg_ins = tx.prepare(
                        "INSERT OR IGNORE INTO main.radio_regions (radio_id, name, sort_order, updated_at_ms) VALUES (?1, ?2, ?3, 0);",
                    )?;
                    let mut rows = dev_meta.query([])?;
                    while let Some(r) = rows.next()? {
                        let rid = blob16(r, 0)?;
                        let endpoints: Vec<RadioEndpoint> =
                            serde_json::from_str(&r.get::<_, String>(1)?).expect("endpoints");
                        let regions: Vec<String> =
                            serde_json::from_str(&r.get::<_, String>(2)?).expect("regions");
                        for (ep_idx, ep) in endpoints.into_iter().enumerate() {
                            match ep {
                                RadioEndpoint::Bluetooth {
                                    address,
                                    display_name,
                                } => {
                                    ble_ins.execute(params![
                                        &rid[..],
                                        address.sql_transport_kind(),
                                        address.as_bytes(),
                                        display_name.as_deref(),
                                    ])?;
                                }
                                RadioEndpoint::Wifi(WifiEndpoint {
                                    display_name,
                                    host,
                                    port,
                                }) => {
                                    let host_norm = host.trim().to_ascii_lowercase();
                                    wifi_ins.execute(params![
                                        &rid[..],
                                        host.as_str(),
                                        host_norm.as_str(),
                                        port,
                                        display_name.as_deref(),
                                        ep_idx as i64,
                                    ])?;
                                }
                            }
                        }
                        for (reg_idx, reg) in regions.into_iter().enumerate() {
                            reg_ins.execute(params![&rid[..], reg.as_str(), reg_idx as i64])?;
                        }
                    }
                }
                tx.execute_batch(
                    "
                    INSERT INTO main.contacts (
                        id, radio_id, public_key, name, type_raw_value,
                        flags, out_path_length, out_path, last_advert_timestamp, latitude, longitude,
                        rf_last_modified_secs, last_heard_timestamp, nickname, is_blocked, is_muted,
                        is_pinned, last_message_date_ms, unread_count, unread_mention_count, ocv_preset,
                        custom_ocv_array_string, is_my_node, my_node_firmware_version
                    ) SELECT id, radio_id, public_key, name, type_raw_value,
                             flags | CASE WHEN is_favorite != 0 THEN 1 ELSE 0 END,
                             out_path_length, out_path, last_advert_timestamp, latitude, longitude,
                             rf_last_modified_secs, COALESCE(last_heard_timestamp, 0), nickname, is_blocked, is_muted,
                             is_pinned, last_message_date_ms, unread_count, unread_mention_count,
                             ocv_preset, custom_ocv_array_string, is_my_node, my_node_firmware_version
                      FROM seed_src.contacts;
                    ",
                )?;
                {
                    let mut av_q = tx.prepare(
                        "SELECT public_key, avatar_image_data FROM seed_src.contacts
                         WHERE avatar_image_data IS NOT NULL AND LENGTH(avatar_image_data) > 0;",
                    )?;
                    let mut av_ins = tx.prepare(
                        "INSERT OR IGNORE INTO main.contact_avatars (public_key, image_sha256, updated_at_ms, image_data)
                         VALUES (?1, ?2, 0, ?3);",
                    )?;
                    let mut av_rows = av_q.query([])?;
                    while let Some(r) = av_rows.next()? {
                        let pk: Vec<u8> = r.get(0)?;
                        let img: Vec<u8> = r.get(1)?;
                        let sha = Sha256::digest(&img);
                        av_ins.execute(params![pk.as_slice(), &sha[..], img.as_slice()])?;
                    }
                }
                tx.execute_batch(
                    "
                    INSERT INTO main.channels (
                        id, radio_id, name, secret, canonical_secret, kind,
                        last_message_date_ms, unread_count, unread_mention_count,
                        notification_level, is_pinned, flood_scope
                    ) SELECT id, radio_id, name, secret, canonical_secret, kind,
                             last_message_date_ms, unread_count, unread_mention_count, notification_level,
                             is_pinned, flood_scope
                      FROM seed_src.channels;
                    INSERT OR IGNORE INTO main.radio_channel_slots (radio_id, slot_index, channel_id, updated_at_ms)
                      SELECT radio_id, legacy_channel_index, id, 0
                      FROM seed_src.channels
                      WHERE legacy_channel_index IS NOT NULL AND is_enabled != 0;
                    INSERT INTO main.room_memberships (
                        id, radio_id, public_key, name,
                        latitude, longitude, permission_level_raw_value, last_connected_ms,
                        unread_count, notification_level, is_pinned, last_message_date_ms
                    ) SELECT id, radio_id, public_key, name,
                             latitude, longitude, permission_level_raw_value, last_connected_ms,
                             unread_count, notification_level, is_pinned, last_message_date_ms
                      FROM seed_src.room_memberships;
                    INSERT INTO main.remote_admin_targets (
                        id, radio_id, public_key, name, role_raw_value,
                        latitude, longitude, permission_level_raw_value, last_connected_ms
                    ) SELECT id, radio_id, public_key, name, role_raw_value,
                             latitude, longitude, permission_level_raw_value, last_connected_ms
                      FROM seed_src.remote_admin_targets;
                    ",
                )?;
                {
                    let mut mb_q = tx.prepare(
                        "SELECT m.id, m.radio_id,
                                CASE WHEN m.contact_id IS NOT NULL AND EXISTS(SELECT 1 FROM main.contacts c WHERE c.id = m.contact_id)
                                     THEN m.contact_id ELSE NULL END,
                                COALESCE(
                                    m.channel_id,
                                    (SELECT c.id FROM seed_src.channels c
                                     WHERE c.radio_id = m.radio_id
                                       AND c.legacy_channel_index = m.legacy_channel_index
                                     LIMIT 1)
                                ),
                                m.created_at_ms, m.payload_kind,
                                (SELECT mb.data FROM seed_src.media_blobs mb WHERE mb.sha256 = m.media_sha256),
                                m.deduplication_key,
                                m.direction_raw_value, m.sender_key_prefix, m.sender_node_name,
                                m.text_type_raw_value, m.timestamp, m.sender_timestamp, m.text
                         FROM seed_src.messages m
                         ORDER BY m.sort_date_ms ASC, m.timestamp ASC, m.created_at_ms ASC, m.id ASC;",
                    )?;
                    let mut mb_ins = tx.prepare(
                        "INSERT OR IGNORE INTO main.media_blobs (sha256, media_kind, byte_len, created_at_ms, data)
                         VALUES (?1, ?2, ?3, ?4, ?5);",
                    )?;
                    let mut upd_dk = tx.prepare(
                        "UPDATE seed_src.messages SET deduplication_key = ?2 WHERE id = ?1;",
                    )?;
                    let mut q_ch_sec = tx.prepare(
                        "SELECT canonical_secret FROM main.channels WHERE id = ?1 LIMIT 1;",
                    )?;
                    let mut q_ct_pk = tx.prepare(
                        "SELECT public_key FROM main.contacts WHERE id = ?1 LIMIT 1;",
                    )?;
                    let mut used_dks: HashSet<(UuidBytes, String)> = HashSet::new();
                    let mut rows = mb_q.query([])?;
                    while let Some(r) = rows.next()? {
                        let mid = blob16(r, 0)?;
                        let rid = blob16(r, 1)?;
                        let cid: Option<Vec<u8>> = r.get(2)?;
                        let chid: Option<Vec<u8>> = r.get(3)?;
                        let created_at_ms: i64 = r.get(4)?;
                        let pk_str: String = r.get(5)?;
                        let blob: Option<Vec<u8>> = r.get(6)?;
                        let dk: Option<String> = r.get(7)?;
                        let dir: i64 = r.get(8)?;
                        let sender_pfx: Option<Vec<u8>> = r.get(9)?;
                        let sender_name: Option<String> = r.get(10)?;
                        let text_type = u8::try_from(r.get::<_, i64>(11)?).unwrap_or(0);
                        let raw_ts: u32 = r.get(12)?;
                        let sts: Option<u32> = r.get(13)?;
                        let text: String = r.get(14)?;
                        let payload_kind = MessagePayloadKind::from_sql_str(&pk_str)
                            .unwrap_or(MessagePayloadKind::Text);
                        if let Some(bytes) = blob.as_deref() {
                            let kind = match payload_kind {
                                MessagePayloadKind::MeshSeq => "mesh_seq",
                                _ => "mco_image",
                            };
                            let sha = Sha256::digest(bytes);
                            mb_ins.execute(params![
                                &sha[..],
                                kind,
                                bytes.len() as i64,
                                created_at_ms,
                                bytes
                            ])?;
                        }
                        let effective_ts = if raw_ts == 0 {
                            mc1_store::codec::uuid_v5::ms_to_unix_secs_floor(created_at_ms)
                        } else {
                            raw_ts
                        };
                        let wire_sts = sts.unwrap_or(effective_ts);
                        let canonical_opt = if dir == 0 {
                            if let Some(ref ch_bytes) = chid {
                                let sec_opt: Option<Vec<u8>> = q_ch_sec
                                    .query_row([ch_bytes.as_slice()], |x| x.get(0))
                                    .ok();
                                sec_opt
                                    .and_then(|b| <[u8; 16]>::try_from(b.as_slice()).ok())
                                    .and_then(|sec| match payload_kind {
                                        MessagePayloadKind::Text => Some(
                                            mc1_codecs::channel_text_dedup_key(
                                                &sec,
                                                wire_sts,
                                                sender_name.as_deref(),
                                                &text,
                                            ),
                                        ),
                                        MessagePayloadKind::McoImage => blob.as_deref().map(|raw| {
                                            mc1_codecs::channel_datagram_dedup_key(
                                                &sec,
                                                mc1_codecs::media::MCO_IMAGE_APP_DATA_TYPE,
                                                raw,
                                            )
                                        }),
                                        MessagePayloadKind::MeshSeq => blob.as_deref().map(|raw| {
                                            mc1_codecs::channel_datagram_dedup_key(
                                                &sec,
                                                mc1_codecs::media::MESH_SEQ_APP_DATA_TYPE,
                                                raw,
                                            )
                                        }),
                                    })
                            } else {
                                let pfx6 = sender_pfx
                                    .as_deref()
                                    .and_then(|p| <[u8; 6]>::try_from(p).ok())
                                    .or_else(|| {
                                        cid.as_deref()
                                            .and_then(|c| {
                                                q_ct_pk
                                                    .query_row([c], |x| x.get::<_, Vec<u8>>(0))
                                                    .ok()
                                            })
                                            .and_then(|pk| {
                                                pk.get(..6)
                                                    .and_then(|s| <[u8; 6]>::try_from(s).ok())
                                            })
                                    });
                                pfx6.map(|p| {
                                    mc1_codecs::direct_message_dedup_key(&p, wire_sts, text_type, &text)
                                })
                            }
                        } else {
                            None
                        };
                        let next_dk = if let Some(canon) = canonical_opt {
                            canon
                        } else if let Some(existing) = dk.filter(|s| !s.is_empty()) {
                            existing
                        } else {
                            let conv = cid
                                .or(chid)
                                .and_then(|v| <[u8; 16]>::try_from(v).ok())
                                .unwrap_or(rid);
                            outgoing_message_dedup_key(&conv, created_at_ms, &mid)
                        };
                        let final_dk = if used_dks.insert((rid, next_dk.clone())) {
                            next_dk
                        } else {
                            format!("{next_dk}#{}", mc1_codecs::format_uuid_upper(&mid))
                        };
                        upd_dk.execute(params![&mid[..], &final_dk])?;
                    }
                }
                tx.execute_batch(
                    "
                    INSERT INTO main.messages (
                        admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp, created_at_ms, sort_date_ms,
                        direction_raw_value, status, text_type_raw_value, ack_code, path_length, snr,
                        rssi, path_nodes, sender_key_prefix, sender_node_name, reply_to_id,
                        round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts,
                        deduplication_key, link_preview_url, link_preview_title, contains_self_mention,
                        mention_seen, failure_seen, timestamp_corrected, sender_timestamp, reaction_summary,
                        route_type_raw_value, region_scope,
                        region_scope_matches_json, transport_raw_value, payload_kind, media_sha256,
                        has_wire_send_time, has_inline_media, searchable_text_override
                    ) SELECT ROW_NUMBER() OVER (ORDER BY m.sort_date_ms ASC, m.timestamp ASC, m.created_at_ms ASC, m.id ASC),
                             m.id, m.radio_id,
                             CASE WHEN m.contact_id IS NOT NULL AND EXISTS(SELECT 1 FROM main.contacts c WHERE c.id = m.contact_id)
                                  THEN m.contact_id ELSE NULL END,
                             COALESCE(
                                 m.channel_id,
                                 (SELECT c.id FROM seed_src.channels c
                                  WHERE c.radio_id = m.radio_id
                                    AND c.legacy_channel_index = m.legacy_channel_index
                                  LIMIT 1)
                             ),
                             m.text, m.timestamp, m.created_at_ms, m.sort_date_ms,
                             m.direction_raw_value, m.status, m.text_type_raw_value, m.ack_code, m.path_length, m.snr,
                             m.rssi, m.path_nodes, m.sender_key_prefix, m.sender_node_name, m.reply_to_id,
                             m.round_trip_time, m.heard_repeats, m.send_count, retry_attempt, max_retry_attempts,
                             m.deduplication_key, m.link_preview_url, m.link_preview_title, m.contains_self_mention,
                             m.mention_seen, m.failure_seen, m.timestamp_corrected, m.sender_timestamp, m.reaction_summary,
                             m.route_type_raw_value, m.region_scope,
                             m.region_scope_matches_json, m.transport_raw_value, m.payload_kind,
                             m.media_sha256,
                             m.has_wire_send_time, m.has_inline_media, m.searchable_text_override
                      FROM seed_src.messages m;
                    INSERT INTO main.message_repeats (
                        id, message_id, received_at_ms, path_nodes, path_length, snr, rssi, rx_log_entry_id
                    ) SELECT id, message_id, received_at_ms, path_nodes, path_length, snr, rssi,
                             CASE WHEN rx_log_entry_id IS NOT NULL AND EXISTS(SELECT 1 FROM main.local_rx_log_entries rx WHERE rx.id = seed_src.message_repeats.rx_log_entry_id)
                                  THEN rx_log_entry_id ELSE NULL END
                      FROM seed_src.message_repeats;
                    INSERT INTO main.reactions (
                        id, message_id, emoji, sender_name, message_hash, raw_text,
                        received_at_ms, contact_id, radio_id, status_raw_value, failure_seen
                    ) SELECT id, message_id, emoji, sender_name, message_hash, raw_text,
                             received_at_ms,
                             CASE WHEN contact_id IS NOT NULL AND EXISTS(SELECT 1 FROM main.contacts c WHERE c.id = seed_src.reactions.contact_id)
                                  THEN contact_id ELSE NULL END,
                             radio_id, status_raw_value, failure_seen
                      FROM seed_src.reactions;
                    INSERT INTO main.room_messages (
                        admitted_seq, id, room_membership_id, author_kind, author_key_prefix, author_name, text,
                        timestamp, created_at_ms, deduplication_key, status,
                        ack_code, round_trip_time, retry_attempt, max_retry_attempts,
                        failure_seen, has_inline_media, searchable_text_override
                    ) SELECT COALESCE((SELECT MAX(admitted_seq) FROM main.messages), 0)
                             + ROW_NUMBER() OVER (ORDER BY timestamp ASC, created_at_ms ASC, id ASC),
                             id, room_membership_id, author_kind, author_key_prefix, author_name, text,
                             timestamp, created_at_ms, deduplication_key, status,
                             ack_code, round_trip_time, retry_attempt, max_retry_attempts,
                             failure_seen, has_inline_media, searchable_text_override
                      FROM seed_src.room_messages;
                    INSERT INTO main.local_admitted_seq_counter (singleton, high_water)
                    VALUES (1, MAX(
                        COALESCE((SELECT MAX(admitted_seq) FROM main.messages), 0),
                        COALESCE((SELECT MAX(admitted_seq) FROM main.room_messages), 0)
                    ))
                    ON CONFLICT(singleton) DO UPDATE SET high_water = MAX(high_water, excluded.high_water);
                    UPDATE main.contacts
                    SET last_read_sort_date_ms = (
                            SELECT m.sort_date_ms FROM main.messages m
                            WHERE m.contact_id = main.contacts.id AND m.channel_id IS NULL
                            ORDER BY m.sort_date_ms DESC, m.id DESC LIMIT 1
                        ),
                        last_read_message_id = (
                            SELECT m.id FROM main.messages m
                            WHERE m.contact_id = main.contacts.id AND m.channel_id IS NULL
                            ORDER BY m.sort_date_ms DESC, m.id DESC LIMIT 1
                        )
                    WHERE unread_count = 0;
                    UPDATE main.channels
                    SET last_read_sort_date_ms = (
                            SELECT m.sort_date_ms FROM main.messages m
                            WHERE m.channel_id = main.channels.id
                            ORDER BY m.sort_date_ms DESC, m.id DESC LIMIT 1
                        ),
                        last_read_message_id = (
                            SELECT m.id FROM main.messages m
                            WHERE m.channel_id = main.channels.id
                            ORDER BY m.sort_date_ms DESC, m.id DESC LIMIT 1
                        )
                    WHERE unread_count = 0;
                    UPDATE main.room_memberships
                    SET last_read_sort_date_ms = (
                            SELECT CASE WHEN rm.timestamp > 0 THEN rm.timestamp * 1000 ELSE rm.created_at_ms END
                            FROM main.room_messages rm
                            WHERE rm.room_membership_id = main.room_memberships.id
                            ORDER BY rm.timestamp DESC, rm.created_at_ms DESC, rm.id DESC LIMIT 1
                        ),
                        last_read_message_id = (
                            SELECT rm.id FROM main.room_messages rm
                            WHERE rm.room_membership_id = main.room_memberships.id
                            ORDER BY rm.timestamp DESC, rm.created_at_ms DESC, rm.id DESC LIMIT 1
                        )
                    WHERE unread_count = 0;
                    INSERT INTO main.saved_trace_paths (id, radio_id, name, path_bytes, hash_width, is_auto_return, created_at_ms, updated_at_ms)
                      SELECT id, radio_id, name, path_bytes, hash_width, is_auto_return, created_at_ms, updated_at_ms FROM seed_src.saved_trace_paths;
                    INSERT INTO main.trace_path_runs SELECT * FROM seed_src.trace_path_runs;
                    INSERT INTO main.blocked_channel_senders SELECT * FROM seed_src.blocked_channel_senders;
                    INSERT INTO main.local_node_status_snapshots SELECT * FROM seed_src.node_status_snapshots;
                    INSERT INTO main.local_discovered_nodes SELECT * FROM seed_src.discovered_nodes;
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
