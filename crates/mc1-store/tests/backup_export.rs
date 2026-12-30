#![forbid(unsafe_code)]

mod common;

use mc1_store::BackupError;
use mc1_store::backup::export::{ExportMetadata, export_backup, export_backup_to_path};
use mc1_store::backup::preferences::BackupUserDefaultsDto;
use mc1_store::backup::stage::{BackupSource, stage_backup};
use mc1_store::db::{SqliteStore, StoragePaths};
use rusqlite::{Connection, Transaction, params};
use serde::de::{DeserializeSeed, MapAccess, SeqAccess, Visitor};
use sha2::{Digest, Sha256};
use std::fmt;
use std::io::{self, Read, Write};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Barrier};
use std::time::Duration;
use tempfile::TempDir;

fn id_b(tag: u8) -> [u8; 16] {
    [tag, 0, 0, 0, 0, 0, 0x40, 0, 0x80, 0, 0, 0, 0, 0, 0, tag]
}

fn meta(user_defaults: Option<BackupUserDefaultsDto>) -> ExportMetadata {
    ExportMetadata {
        export_date: 1_750_000_000.0,
        app_version: "1.0".to_owned(),
        app_build: "1".to_owned(),
        user_defaults,
    }
}

struct BarrierWriter(Option<Arc<Barrier>>);
impl Write for BarrierWriter {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        if let Some(b) = self.0.take() {
            b.wait();
        }
        Ok(buf.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

struct OrderCheck;
impl<'de> DeserializeSeed<'de> for OrderCheck {
    type Value = ();
    fn deserialize<D: serde::Deserializer<'de>>(self, d: D) -> Result<(), D::Error> {
        d.deserialize_any(self)
    }
}
impl<'de> Visitor<'de> for OrderCheck {
    type Value = ();
    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("any json")
    }
    fn visit_bool<E>(self, _: bool) -> Result<(), E> {
        Ok(())
    }
    fn visit_i64<E>(self, _: i64) -> Result<(), E> {
        Ok(())
    }
    fn visit_u64<E>(self, _: u64) -> Result<(), E> {
        Ok(())
    }
    fn visit_f64<E>(self, _: f64) -> Result<(), E> {
        Ok(())
    }
    fn visit_str<E>(self, _: &str) -> Result<(), E> {
        Ok(())
    }
    fn visit_unit<E>(self) -> Result<(), E> {
        Ok(())
    }
    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<(), A::Error> {
        while seq.next_element_seed(OrderCheck)?.is_some() {}
        Ok(())
    }
    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<(), A::Error> {
        let mut prev: Option<String> = None;
        while let Some(key) = map.next_key::<String>()? {
            if let Some(p) = &prev {
                assert!(*p < key, "key order violated: {p:?} before {key:?}");
            }
            prev = Some(key);
            map.next_value_seed(OrderCheck)?;
        }
        Ok(())
    }
}

fn seed_radio_tx(tx: &Transaction<'_>, radio_id: &[u8; 16], pk_byte: u8) {
    tx.execute(
        "INSERT OR IGNORE INTO radios (radio_id, public_key, node_name, firmware_version, firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude, manual_add_contacts, multi_acks, telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env, advert_location_policy) VALUES (?1,?2,'R',10,'1.0','M','2026',100,8,915000,250000,10,5,20,20,0.0,0.0,0,2,2,0,0,0);",
        params![&radio_id[..], &[pk_byte; 32][..]],
    )
    .unwrap();
    tx.execute(
        "INSERT OR IGNORE INTO local_radio_state (radio_id, pairing_state, ble_pin, last_connected_ms, last_contact_sync_secs) VALUES (?1,'paired',0,1000,0);",
        params![&radio_id[..]],
    )
    .unwrap();
}

fn insert_msgs(
    tx: &Transaction<'_>,
    tag: u8,
    radio_id: &[u8; 16],
    range: std::ops::Range<u32>,
    text: &str,
) {
    seed_radio_tx(tx, radio_id, tag);
    let mut stmt = tx
        .prepare(
            "INSERT INTO messages (admitted_seq, id, radio_id, text, timestamp, created_at_ms, sort_date_ms,
             direction_raw_value, status, text_type_raw_value, path_length, deduplication_key)
             VALUES (?4 + 1,?1,?2,?3,?4,1000,1000,0,'received',0,0,?5)",
        )
        .unwrap();
    for i in range {
        let mut mid = id_b(tag);
        mid[12..16].copy_from_slice(&i.to_be_bytes());
        stmt.execute(params![
            &mid[..],
            &radio_id[..],
            format!("{text}-{i}"),
            i,
            format!("dk-{tag}-{i}")
        ])
        .unwrap();
    }
}

#[test]
fn export_snapshot_consistency_under_concurrent_writes_and_background_cancel() {
    let tmp = TempDir::new().expect("tempdir");
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap());
    let radio_id = id_b(1);
    store
        .with_write_tx(|tx| {
            insert_msgs(tx, 50, &radio_id, 0..3_000, "msg");
            Ok(())
        })
        .unwrap();

    let stop = Arc::new(AtomicBool::new(false));
    let (w_store, w_stop) = (Arc::clone(&store), Arc::clone(&stop));
    let writer = std::thread::spawn(move || {
        let mut seq = 10_000u32;
        while !w_stop.load(Ordering::Acquire) {
            w_store
                .with_write_tx(|tx| {
                    insert_msgs(tx, 60, &radio_id, seq..seq + 1, "conc");
                    Ok(())
                })
                .unwrap();
            seq += 1;
        }
    });

    let cancel = AtomicBool::new(false);
    let m = meta(None);
    for idx in 0..4 {
        let out = tmp.path().join(format!("snap-{idx}.mc1backup"));
        export_backup_to_path(&store, &out, &m, &cancel).unwrap();
        let staged = stage_backup(BackupSource::Path(out), tmp.path(), &cancel).unwrap();
        assert!(staged.manifest.message_count >= 3_000);
    }
    stop.store(true, Ordering::Release);
    writer.join().unwrap();

    assert!(matches!(
        export_backup(&store, io::sink(), &m, &AtomicBool::new(true)),
        Err(BackupError::Cancelled)
    ));

    store
        .with_write_tx(|tx| {
            insert_msgs(tx, 51, &radio_id, 3_000..25_000, "payload-large-chunk");
            Ok(())
        })
        .unwrap();

    let barrier = Arc::new(Barrier::new(2));
    let (e_barrier, e_store) = (Arc::clone(&barrier), Arc::clone(&store));
    let exporter = std::thread::spawn(move || {
        export_backup(
            &e_store,
            BarrierWriter(Some(e_barrier)),
            &meta(None),
            &AtomicBool::new(false),
        )
    });
    barrier.wait();
    store
        .prepare_for_background(Duration::from_secs(2))
        .unwrap();
    assert!(matches!(
        exporter.join().unwrap(),
        Err(BackupError::Cancelled)
    ));
}

#[test]
fn export_redacts_backfills_orders_keys_and_roundtrips() {
    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let rid = id_b(1);
    let cpk = [5u8; 32];

    let avatar_img = [1u8, 2, 3, 4];
    let avatar_sha = Sha256::digest(avatar_img);
    store
        .with_write(|conn| {
            conn.execute_batch("PRAGMA foreign_keys = OFF;")?;
            let tx = conn.transaction()?;
            tx.execute(
                "INSERT INTO radios (radio_id, public_key, node_name, firmware_version, firmware_version_string,
                 manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth, spreading_factor,
                 coding_rate, tx_power, max_tx_power, latitude, longitude, client_repeat, path_hash_mode,
                 manual_add_contacts, multi_acks, telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env,
                 advert_location_policy, applied_radio_preset_id)
                 VALUES (?1,?2,'MyRadio',10,'1.0','Maker','2026',100,8,906875,62500,8,6,22,22,37.5,-122.4,1,2,0,2,2,1,1,1,'preset-1')",
                params![&rid[..], &[3u8; 32][..]],
            )?;
            tx.execute(
                "INSERT INTO local_radio_state (radio_id, pairing_state, ble_pin, last_connected_ms, last_contact_sync_secs)
                 VALUES (?1, 'paired', 123456, 100000, 10)",
                params![&rid[..]],
            )?;
            tx.execute(
                "INSERT INTO local_radio_ble_endpoints (radio_id, transport_kind, ble_address, display_name)
                 VALUES (?1, 'bluetooth_uuid', ?2, 'BT')",
                params![&rid[..], &id_b(1)[..]],
            )?;
            tx.execute(
                "INSERT INTO radio_wifi_endpoints (radio_id, host, host_norm, port, display_name, sort_order)
                 VALUES (?1, '10.0.0.2', '10.0.0.2', 5000, 'LAN', 0)",
                params![&rid[..]],
            )?;
            tx.execute(
                "INSERT INTO contacts (id, radio_id, public_key, name, type_raw_value, flags, out_path_length, out_path,
                 last_advert_timestamp, latitude, longitude, rf_last_modified_secs, last_heard_timestamp, is_blocked, unread_count)
                 VALUES (?1,?2,?3,'Alice',1,0,0,X'',10,0.0,0.0,20,25,0,0)",
                params![&id_b(4)[..], &rid[..], &cpk[..]],
            )?;
            tx.execute(
                "INSERT INTO contact_avatars (public_key, image_sha256, updated_at_ms, image_data) VALUES (?1,?2,50000,?3)",
                params![&cpk[..], &avatar_sha[..], &avatar_img[..]],
            )?;
            tx.execute(
                "INSERT INTO channels (id, radio_id, name, secret, canonical_secret, kind, unread_count)
                 VALUES (?1,?2,'Ops',X'000102030405060708090A0B0C0D0E0F',X'000102030405060708090A0B0C0D0E0F','private',0)",
                params![&id_b(6)[..], &rid[..]],
            )?;
            tx.execute(
                "INSERT INTO radio_channel_slots (radio_id, slot_index, channel_id) VALUES (?1, 1, ?2)",
                params![&rid[..], &id_b(6)[..]],
            )?;
            tx.execute(
                "INSERT INTO messages (admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp, created_at_ms, sort_date_ms,
                 direction_raw_value, status, text_type_raw_value, path_length, deduplication_key, sender_timestamp)
                 VALUES (1,?1,?2,?3,NULL,'hello',1000,10000,10000,0,'received',0,0,'dk-in-7',1000)",
                params![&id_b(7)[..], &rid[..], &id_b(4)[..]],
            )?;
            tx.execute(
                "INSERT INTO messages (admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp, created_at_ms, sort_date_ms,
                 direction_raw_value, status, text_type_raw_value, path_length, deduplication_key)
                 VALUES (2,?1,?2,?3,NULL,'reply',1001,11000,11000,1,'sent',0,0,'dk-out-8')",
                params![&id_b(8)[..], &rid[..], &id_b(4)[..]],
            )?;
            tx.execute("INSERT INTO message_repeats (id, message_id, received_at_ms, path_nodes, path_length) VALUES (?1,?2,12000,X'AA',1)", params![&id_b(9)[..], &id_b(7)[..]])?;
            tx.execute("INSERT INTO reactions (id, message_id, emoji, sender_name, message_hash, raw_text, received_at_ms, radio_id) VALUES (?1,?2,'👍','Alice','deadbeef','👍',13000,?3)", params![&id_b(11)[..], &id_b(7)[..], &rid[..]])?;
            tx.execute(
                "INSERT INTO room_memberships (id, radio_id, public_key, name, latitude, longitude,
                 permission_level_raw_value, unread_count)
                 VALUES (?1,?2,?3,'RoomA',0.0,0.0,1,0)",
                params![&id_b(12)[..], &rid[..], &[13u8; 32][..]],
            )?;
            tx.execute("INSERT INTO room_messages (admitted_seq, id, room_membership_id, author_kind, author_key_prefix, text, timestamp, created_at_ms, deduplication_key, status) VALUES (3,?1,?2,'remote',X'01020304','valid',500,5000,'rk-1','received'), (4,?3,?4,'remote',X'01020304','orphan',501,6000,'rk-2','received')", params![&id_b(14)[..], &id_b(12)[..], &id_b(15)[..], &id_b(99)[..]])?;
            tx.execute("INSERT INTO saved_trace_paths (id, radio_id, name, path_bytes, hash_width, is_auto_return, created_at_ms) VALUES (?1,?2,'T1',X'0102',1,0,1000)", params![&id_b(16)[..], &rid[..]])?;
            tx.execute("INSERT INTO trace_path_runs (id, saved_path_id, run_at_ms, success, round_trip_ms, hops_data) VALUES (?1,?2,2000,1,40,?3)", params![&id_b(17)[..], &id_b(16)[..], &b"[1.5,-2.0]"[..]])?;
            tx.execute("INSERT INTO blocked_channel_senders (id, name, radio_id, blocked_at_ms) VALUES (?1,'Spam',?2,3000)", params![&id_b(18)[..], &rid[..]])?;
            tx.execute("INSERT INTO local_node_status_snapshots (id, timestamp_ms, node_public_key, self_radio_id) VALUES (?1,4000,?2,NULL)", params![&id_b(19)[..], &[20u8; 32][..]])?;
            tx.execute("INSERT INTO local_discovered_nodes (id, radio_id, public_key, name, type_raw_value, last_heard_ms, last_advert_timestamp, latitude, longitude, out_path_length, out_path) VALUES (?1,?2,?3,'Disc',1,5000,5,0.0,0.0,0,X'')", params![&id_b(21)[..], &rid[..], &[22u8; 32][..]])?;
            tx.commit()?;
            conn.execute_batch("PRAGMA foreign_keys = ON;")?;
            Ok(())
        })
        .unwrap();

    let cancel = AtomicBool::new(false);
    let m = meta(Some(BackupUserDefaultsDto::default()));
    let out_v3 = tmp.path().join("v3.mc1backup");
    let v3_exported = export_backup_to_path(&store, &out_v3, &m, &cancel).unwrap();
    assert_eq!(v3_exported.version, 3);
    assert_eq!(v3_exported.manifest.room_message_count, 1);

    let mut raw_json = Vec::new();
    flate2::read::DeflateDecoder::new(std::fs::read(&out_v3).unwrap().as_slice())
        .read_to_end(&mut raw_json)
        .unwrap();
    OrderCheck
        .deserialize(&mut serde_json::Deserializer::from_slice(&raw_json))
        .expect("sorted keys");

    let staged = stage_backup(BackupSource::Path(out_v3), tmp.path(), &cancel).unwrap();
    assert_eq!(staged.version, 3);
    let sc = Connection::open(staged.staging_path().unwrap()).unwrap();
    let (pin, freq, repeat, pairing_state, preset, endpoints): (
        i64,
        i64,
        i64,
        String,
        Option<String>,
        String,
    ) = sc
        .query_row(
            "SELECT ble_pin, frequency, client_repeat, pairing_state, applied_radio_preset_id, endpoints_json FROM devices",
            [],
            |r| {
                Ok((
                    r.get(0)?,
                    r.get(1)?,
                    r.get(2)?,
                    r.get(3)?,
                    r.get(4)?,
                    r.get(5)?,
                ))
            },
        )
        .unwrap();
    assert_eq!(
        (pin, freq, repeat, pairing_state.as_str(), preset),
        (0, 915_000, 0, "imported_unpaired", None)
    );
    assert_eq!(endpoints, "[]");
    let wifi_rows: Vec<(String, i64)> = sc
        .prepare("SELECT host, port FROM radio_wifi_endpoints;")
        .unwrap()
        .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))
        .unwrap()
        .map(Result::unwrap)
        .collect();
    assert_eq!(wifi_rows.len(), 1);
    assert_eq!(wifi_rows[0].1, 5000);
    assert_eq!(
        sc.query_row::<Option<Vec<u8>>, _, _>("SELECT avatar_image_data FROM contacts", [], |r| r
            .get(0))
            .unwrap(),
        Some(vec![1, 2, 3, 4])
    );
    let exported_val: serde_json::Value = serde_json::from_slice(&raw_json).unwrap();
    let exported_dev = exported_val["devices"][0].as_object().unwrap();
    assert!(!exported_dev.contains_key("id"));
    assert!(!exported_dev.contains_key("isActive"));
    assert!(!exported_dev.contains_key("connectionMethods"));
    assert!(!exported_dev.contains_key("pairingState"));
    assert!(!exported_dev.contains_key("frequency"));
    assert!(!exported_dev.contains_key("blePin"));
    assert_eq!(
        exported_val["radioWifiEndpoints"].as_array().unwrap().len(),
        1
    );
    for msg_val in exported_val["messages"].as_array().unwrap() {
        assert!(
            msg_val
                .get("deduplicationKey")
                .and_then(|v| v.as_str())
                .is_some_and(|s| !s.is_empty())
        );
    }
    let in_dk: Option<String> = sc
        .query_row(
            "SELECT deduplication_key FROM messages WHERE direction_raw_value = 0",
            [],
            |r| r.get(0),
        )
        .unwrap();
    assert!(in_dk.is_some_and(|s| !s.is_empty()));
    assert!(
        sc.query_row::<Option<String>, _, _>(
            "SELECT deduplication_key FROM messages WHERE direction_raw_value = 1",
            [],
            |r| r.get(0)
        )
        .unwrap()
        .is_some_and(|s| !s.is_empty())
    );

    store
        .with_write_tx(|tx| {
            tx.execute("DELETE FROM local_node_status_snapshots", [])?;
            tx.execute(
                "INSERT INTO local_node_status_snapshots (id, timestamp_ms, node_public_key, self_radio_id) VALUES (?1,5000,?2,?3)",
                params![&id_b(29)[..], &[30u8; 32][..], &rid[..]],
            )?;
            Ok(())
        })
        .unwrap();
    let out_v3_self = tmp.path().join("v3-self.mc1backup");
    let v3_self_exported = export_backup_to_path(&store, &out_v3_self, &m, &cancel).unwrap();
    assert_eq!(v3_self_exported.version, 3);
    assert_eq!(
        stage_backup(BackupSource::Path(out_v3_self), tmp.path(), &cancel)
            .unwrap()
            .version,
        3
    );
}

#[test]
fn export_preserves_route_type_firmware_version_out_path_and_flood_scope_modes() {
    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let rid = id_b(40);

    store
        .with_write_tx(|tx| {
            seed_radio_tx(tx, &rid, 0x40);
            tx.execute(
                "INSERT INTO contacts (id, radio_id, public_key, name, type_raw_value, flags, out_path_length, out_path,
                 last_advert_timestamp, latitude, longitude, rf_last_modified_secs, last_heard_timestamp, is_blocked,
                 unread_count, is_my_node, my_node_firmware_version)
                 VALUES (?1,?2,?3,'MyNode',1,0,255,X'',10,0.0,0.0,20,25,0,0,1,''),
                        (?4,?2,?5,'Peer',1,0,0,X'',10,0.0,0.0,20,25,0,0,0,NULL)",
                params![&id_b(41)[..], &rid[..], &[0x41u8; 32][..], &id_b(42)[..], &[0x42u8; 32][..]],
            )?;
            tx.execute(
                "INSERT INTO channels (id, radio_id, name, secret, canonical_secret, kind, unread_count, flood_scope)
                 VALUES (?1,?2,'Public',X'000102030405060708090A0B0C0D0E0F',X'000102030405060708090A0B0C0D0E0F','private',0,'inherit'),
                        (?3,?2,'AllReg',X'101112131415161718191A1B1C1D1E1F',X'101112131415161718191A1B1C1D1E1F','private',0,'unscoped'),
                        (?4,?2,'BayOps',X'202122232425262728292A2B2C2D2E2F',X'202122232425262728292A2B2C2D2E2F','private',0,'named:bay')",
                params![&id_b(43)[..], &rid[..], &id_b(44)[..], &id_b(45)[..]],
            )?;
            for (offset, rt) in [None, Some(0i64), Some(1), Some(2), Some(3)]
                .into_iter()
                .enumerate()
            {
                let mid = id_b(50 + offset as u8);
                tx.execute(
                    "INSERT INTO messages (admitted_seq, id, radio_id, contact_id, text, timestamp, created_at_ms, sort_date_ms,
                     direction_raw_value, status, text_type_raw_value, path_length, deduplication_key, route_type_raw_value)
                     VALUES (?5,?1,?2,?3,?4,?5,10000,10000,0,'received',0,0,?7,?6)",
                    params![
                        &mid[..],
                        &rid[..],
                        &id_b(41)[..],
                        format!("m-{offset}"),
                        100 + offset as u32,
                        rt,
                        format!("dk-m-{offset}")
                    ],
                )?;
            }
            Ok(())
        })
        .unwrap();

    let cancel = AtomicBool::new(false);
    let out = tmp.path().join("sentinels.mc1backup");
    export_backup_to_path(&store, &out, &meta(None), &cancel).unwrap();

    let mut raw_json = Vec::new();
    flate2::read::DeflateDecoder::new(std::fs::read(&out).unwrap().as_slice())
        .read_to_end(&mut raw_json)
        .unwrap();
    let env: serde_json::Value = serde_json::from_slice(&raw_json).unwrap();

    let contacts = env["contacts"].as_array().unwrap();
    let my_node = contacts.iter().find(|c| c["name"] == "MyNode").unwrap();
    let peer = contacts.iter().find(|c| c["name"] == "Peer").unwrap();
    assert_eq!(my_node["outPathLength"], 255);
    assert_eq!(my_node["myNodeFirmwareVersion"], "");
    assert_eq!(peer["outPathLength"], 0);
    assert!(
        !peer
            .as_object()
            .unwrap()
            .contains_key("myNodeFirmwareVersion")
    );

    let channels = env["channels"].as_array().unwrap();
    for (name, expected_scope) in [
        ("Public", serde_json::json!({ "mode": "inherit" })),
        ("AllReg", serde_json::json!({ "mode": "unscoped" })),
        (
            "BayOps",
            serde_json::json!({ "mode": "named", "name": "bay" }),
        ),
    ] {
        let ch = channels.iter().find(|c| c["name"] == name).unwrap();
        assert_eq!(ch["floodScope"], expected_scope);
    }

    let messages = env["messages"].as_array().unwrap();
    let m0 = messages.iter().find(|m| m["text"] == "m-0").unwrap();
    assert!(!m0.as_object().unwrap().contains_key("routeType"));
    for rt in 0..=3u64 {
        let msg = messages
            .iter()
            .find(|m| m["text"] == format!("m-{}", rt + 1))
            .unwrap();
        assert_eq!(msg["routeType"], rt);
    }

    let staged = stage_backup(BackupSource::Path(out), tmp.path(), &cancel).unwrap();
    let sc = Connection::open(staged.staging_path().unwrap()).unwrap();
    assert_eq!(
        sc.query_row::<(i64, Option<String>), _, _>(
            "SELECT out_path_length, my_node_firmware_version FROM contacts WHERE id = ?1",
            [&id_b(41)[..]],
            |r| Ok((r.get(0)?, r.get(1)?))
        )
        .unwrap(),
        (255, Some(String::new()))
    );
    assert_eq!(
        sc.query_row::<(i64, Option<String>), _, _>(
            "SELECT out_path_length, my_node_firmware_version FROM contacts WHERE id = ?1",
            [&id_b(42)[..]],
            |r| Ok((r.get(0)?, r.get(1)?))
        )
        .unwrap(),
        (0, None)
    );
    for (id, expected_scope) in [
        (id_b(43), "inherit"),
        (id_b(44), "unscoped"),
        (id_b(45), "named:bay"),
    ] {
        assert_eq!(
            sc.query_row::<String, _, _>(
                "SELECT flood_scope FROM channels WHERE id = ?1",
                [&id[..]],
                |r| r.get(0)
            )
            .unwrap(),
            expected_scope
        );
    }
    for (offset, expected_rt) in [None, Some(0i64), Some(1), Some(2), Some(3)]
        .into_iter()
        .enumerate()
    {
        assert_eq!(
            sc.query_row::<Option<i64>, _, _>(
                "SELECT route_type_raw_value FROM messages WHERE id = ?1",
                [&id_b(50 + offset as u8)[..]],
                |r| r.get(0)
            )
            .unwrap(),
            expected_rt
        );
    }
}

#[test]
fn watchlist_failures_are_installation_local_and_omitted_from_mc1backup() {
    use mc1_store::store::WatchlistFailureKind;

    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let radio_id = id_b(60);
    let contact_id = id_b(62);
    store
        .with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO radios (radio_id, public_key, node_name, firmware_version, firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude, client_repeat, path_hash_mode, manual_add_contacts, auto_add_config, auto_add_max_hops, multi_acks, telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env, advert_location_policy)
                 VALUES (?1,?2,'BackupNode',11,'1.14','MC','2026',100,8,915000,250000,10,5,20,22,0,0,0,0,0,0,0,0,0,0,0,0)",
                params![&radio_id[..], vec![0x61u8; 32]],
            )?;
            tx.execute(
                "INSERT INTO local_radio_state (radio_id, pairing_state, ble_pin, last_connected_ms, last_contact_sync_secs)
                 VALUES (?1,'paired',0,1000,0)",
                params![&radio_id[..]],
            )?;
            tx.execute(
                "INSERT INTO contacts (id, radio_id, public_key, name, type_raw_value, flags, out_path_length, out_path, last_advert_timestamp, latitude, longitude, rf_last_modified_secs, is_blocked, unread_count, is_my_node)
                 VALUES (?1,?2,?3,'RepWatch',2,0,255,X'',0,0,0,0,0,0,1)",
                params![&contact_id[..], &radio_id[..], vec![0x62u8; 32]],
            )?;
            Ok(())
        })
        .unwrap();

    let saved = store
        .save_watchlist_failure(
            radio_id,
            contact_id,
            WatchlistFailureKind::NoReply,
            1_700_000_555,
        )
        .unwrap();
    assert_eq!(saved.len(), 1);
    assert_eq!(saved[0].contact_id, contact_id);
    assert_eq!(saved[0].kind, WatchlistFailureKind::NoReply);
    assert_eq!(saved[0].failed_at_unix, 1_700_000_555);

    let cancel = AtomicBool::new(false);
    let backup_path = tmp.path().join("no-wl.mc1backup");
    let exported = export_backup_to_path(&store, &backup_path, &meta(None), &cancel).unwrap();
    assert_eq!(exported.version, 3);
    assert_eq!(exported.manifest.device_count, 1);
    assert_eq!(exported.manifest.contact_count, 1);

    let compressed = std::fs::read(&backup_path).unwrap();
    let mut raw_json = String::new();
    flate2::read::DeflateDecoder::new(&compressed[..])
        .read_to_string(&mut raw_json)
        .unwrap();
    assert!(
        !raw_json.contains("watchlist_failures") && !raw_json.contains("1700000555"),
        "installation-local watchlist_failures must never be serialized into .mc1backup"
    );

    let dst_tmp = TempDir::new().unwrap();
    let dst_paths = StoragePaths::with_single_dir(dst_tmp.path());
    let dst_store = SqliteStore::open(dst_paths).unwrap();
    let staged = stage_backup(BackupSource::Path(backup_path), dst_tmp.path(), &cancel).unwrap();
    assert_eq!(staged.manifest.contact_count, 1);
    let _ = mc1_store::backup::commit::commit_staged_backup(
        &dst_store,
        staged,
        1_700_001_000,
        None,
        &cancel,
    )
    .unwrap();
    let imported_rid = dst_store.fetch_devices().unwrap()[0].radio_id;
    assert_eq!(
        dst_store
            .fetch_contacts_without_avatars(imported_rid)
            .unwrap()
            .len(),
        1
    );
    assert!(
        dst_store
            .fetch_watchlist_failures(imported_rid)
            .unwrap()
            .is_empty()
    );
}

#[test]
fn concurrent_exports_to_same_directory_and_path_never_collide_on_tmp_file() {
    let tmp = TempDir::new().unwrap();
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap());
    let radio_id = id_b(70);
    store
        .with_write_tx(|tx| {
            insert_msgs(tx, 71, &radio_id, 0..1_000, "concurrent-export");
            Ok(())
        })
        .unwrap();

    let threads = 6usize;
    let barrier = Arc::new(Barrier::new(threads));
    let shared_target = tmp.path().join("same-name.mc1backup");
    let mut handles = Vec::with_capacity(threads);
    for t in 0..threads {
        let store = Arc::clone(&store);
        let barrier = Arc::clone(&barrier);
        let target = if t < 3 {
            shared_target.clone()
        } else {
            tmp.path().join(format!("same-stem-{t}.mc1backup"))
        };
        handles.push(std::thread::spawn(move || {
            let cancel = AtomicBool::new(false);
            barrier.wait();
            export_backup_to_path(&store, &target, &meta(None), &cancel).unwrap()
        }));
    }
    for h in handles {
        let res = h.join().unwrap();
        assert_eq!(res.manifest.message_count, 1_000);
    }

    let cancel = AtomicBool::new(false);
    for path in [
        shared_target,
        tmp.path().join("same-stem-3.mc1backup"),
        tmp.path().join("same-stem-4.mc1backup"),
        tmp.path().join("same-stem-5.mc1backup"),
    ] {
        let staged = stage_backup(BackupSource::Path(path), tmp.path(), &cancel)
            .expect("each concurrent export must produce a valid backup");
        assert_eq!(staged.manifest.message_count, 1_000);
    }

    let leftover_tmps: Vec<_> = std::fs::read_dir(tmp.path())
        .unwrap()
        .filter_map(Result::ok)
        .filter(|e| e.file_name().to_str().is_some_and(|n| n.ends_with(".tmp")))
        .collect();
    assert!(
        leftover_tmps.is_empty(),
        "leftover tmp files: {leftover_tmps:?}"
    );

    drop(store);
    let orphan_tmp = tmp.path().join("crashed.mc1backup.12345-99.mc1backup.tmp");
    std::fs::write(&orphan_tmp, b"partial").unwrap();
    assert!(orphan_tmp.exists());
    let swept =
        mc1_store::db::sweep_orphan_staging_files(&StoragePaths::with_single_dir(tmp.path()))
            .unwrap();
    assert_eq!(swept, 1);
    assert!(!orphan_tmp.exists());
}

#[test]
fn trace_path_run_end_snr_round_trips_and_decodes_legacy_json() {
    use mc1_store::backup::{commit::commit_staged_backup, dto::TracePathRunDto};

    let legacy_json = r#"{"date":100.0,"hopsSNR":[5.5,-1.0],"id":"00000000-0000-4000-8000-000000000001","roundTripMs":120,"success":true}"#;
    let decoded_legacy: TracePathRunDto = serde_json::from_str(legacy_json).unwrap();
    assert_eq!(decoded_legacy.run_at_ms, 100_000);
    assert_eq!(decoded_legacy.end_snr, None);
    assert_eq!(decoded_legacy.hops_snr, vec![5.5, -1.0]);
    let reencoded_legacy = serde_json::to_string(&decoded_legacy).unwrap();
    assert!(
        !reencoded_legacy.contains("endSNR"),
        "None end_snr must be omitted for legacy JSON compatibility: {reencoded_legacy}"
    );

    let tmp = TempDir::new().unwrap();
    let src_dir = tmp.path().join("src");
    let dst_dir = tmp.path().join("dst");
    std::fs::create_dir_all(&src_dir).unwrap();
    std::fs::create_dir_all(&dst_dir).unwrap();
    let src_store = SqliteStore::open(StoragePaths::with_single_dir(&src_dir)).unwrap();
    let rid = id_b(51);
    let path_id = id_b(53);
    let run_some_id = id_b(54);
    let run_none_id = id_b(55);
    src_store
        .with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO radios (radio_id, public_key, node_name, firmware_version, firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude, manual_add_contacts, multi_acks, telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env, advert_location_policy) VALUES (?1,?2,'R',10,'1','M','d',10,8,915000,250000,10,5,20,20,0.0,0.0,0,2,2,0,0,0)",
                params![&rid[..], &[0x55u8; 32][..]],
            )?;
            tx.execute(
                "INSERT INTO local_radio_state (radio_id, pairing_state, ble_pin, last_connected_ms, last_contact_sync_secs) VALUES (?1,'paired',0,1000,1)",
                params![&rid[..]],
            )?;
            Ok(())
        })
        .unwrap();
    src_store
        .create_saved_trace_path_with_id(
            path_id,
            rid,
            "EndSnrPath",
            &[0x11, 0x22],
            mc1_store::TraceHashWidth::OneByte,
            false,
            100_000,
            Some(&TracePathRunDto {
                id: run_some_id,
                run_at_ms: 101_000,
                success: true,
                round_trip_ms: 140,
                hops_snr: vec![6.25, 3.5],
                end_snr: Some(-4.25),
            }),
        )
        .unwrap();
    src_store
        .append_trace_path_run(
            path_id,
            &TracePathRunDto {
                id: run_none_id,
                run_at_ms: 102_000,
                success: true,
                round_trip_ms: 150,
                hops_snr: vec![2.0],
                end_snr: None,
            },
        )
        .unwrap();

    let cancel = AtomicBool::new(false);
    let backup_path = tmp.path().join("end-snr.mc1backup");
    export_backup_to_path(&src_store, &backup_path, &meta(None), &cancel).unwrap();

    let mut raw_json = Vec::new();
    flate2::read::DeflateDecoder::new(std::fs::read(&backup_path).unwrap().as_slice())
        .read_to_end(&mut raw_json)
        .unwrap();
    OrderCheck
        .deserialize(&mut serde_json::Deserializer::from_slice(&raw_json))
        .expect("exported JSON keys must remain alphabetically sorted");

    let staged = stage_backup(BackupSource::Path(backup_path), tmp.path(), &cancel).unwrap();
    let dst_store = SqliteStore::open(StoragePaths::with_single_dir(&dst_dir)).unwrap();
    commit_staged_backup(&dst_store, staged, 1_750_000_000, None, &cancel).unwrap();

    let restored = dst_store.fetch_saved_trace_path(path_id).unwrap().unwrap();
    assert_eq!(restored.created_at_ms, 100_000);
    assert_eq!(restored.runs.len(), 2);
    assert_eq!(restored.runs[0].id, run_some_id);
    assert_eq!(restored.runs[0].run_at_ms, 101_000);
    assert_eq!(restored.runs[0].hops_snr, vec![6.25, 3.5]);
    assert_eq!(restored.runs[0].end_snr, Some(-4.25));
    assert_eq!(restored.runs[1].id, run_none_id);
    assert_eq!(restored.runs[1].run_at_ms, 102_000);
    assert_eq!(restored.runs[1].hops_snr, vec![2.0]);
    assert_eq!(restored.runs[1].end_snr, None);
}

fn dump_table_rows(
    store: &SqliteStore,
    sql: &str,
) -> Vec<std::collections::BTreeMap<String, serde_json::Value>> {
    use rusqlite::types::ValueRef;
    use serde_json::{Number, Value};

    store
        .with_read(|conn| {
            let mut stmt = conn.prepare(sql)?;
            let col_names: Vec<String> = stmt.column_names().map(ToOwned::to_owned).collect();
            let mut rows = stmt.query([])?;
            let mut out = Vec::new();
            while let Some(row) = rows.next()? {
                let mut map = std::collections::BTreeMap::new();
                for (i, name) in col_names.iter().enumerate() {
                    let val = match row.get_ref(i)? {
                        ValueRef::Null => Value::Null,
                        ValueRef::Integer(n) => Value::Number(Number::from(n)),
                        ValueRef::Real(f) => {
                            Value::Number(Number::from_f64(f).expect("finite real"))
                        }
                        ValueRef::Text(bytes) => {
                            Value::String(String::from_utf8(bytes.to_vec()).expect("utf8 text"))
                        }
                        ValueRef::Blob(bytes) => Value::String(meshcore::encode_hex_upper(bytes)),
                    };
                    map.insert(name.clone(), val);
                }
                out.push(map);
            }
            Ok(out)
        })
        .expect("dump table rows")
}

#[test]
fn backup_cross_version_commit_export_reimport_field_parity() {
    use mc1_store::backup::commit::commit_staged_backup;
    use std::path::PathBuf;

    let fixtures_dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../fixtures/backup");
    let cases = [
        ("security-redaction-input.json", false, true),
        ("swift-self-telemetry-v2.json", false, false),
        ("full-envelope.mc1backup", true, true),
        ("unicode-edge.json", false, false),
        ("legacy-minimal.json", false, false),
    ];

    let cancel = AtomicBool::new(false);
    let tables: [(&str, &str, bool); 17] = [
        ("contacts", "SELECT * FROM contacts ORDER BY id", false),
        (
            "contact_avatars",
            "SELECT * FROM contact_avatars ORDER BY public_key",
            false,
        ),
        (
            "channels",
            "SELECT * FROM channels ORDER BY radio_id, canonical_secret",
            false,
        ),
        (
            "media_blobs",
            "SELECT * FROM media_blobs ORDER BY sha256",
            false,
        ),
        ("messages", "SELECT * FROM messages ORDER BY id", false),
        (
            "message_repeats",
            "SELECT * FROM message_repeats ORDER BY message_id, path_nodes, received_at_ms, path_length",
            true,
        ),
        ("reactions", "SELECT * FROM reactions ORDER BY id", false),
        (
            "room_memberships",
            "SELECT * FROM room_memberships ORDER BY id",
            false,
        ),
        (
            "remote_admin_targets",
            "SELECT * FROM remote_admin_targets ORDER BY id",
            false,
        ),
        (
            "room_messages",
            "SELECT * FROM room_messages ORDER BY id",
            false,
        ),
        (
            "saved_trace_paths",
            "SELECT * FROM saved_trace_paths ORDER BY id",
            false,
        ),
        (
            "trace_path_runs",
            "SELECT * FROM trace_path_runs ORDER BY id",
            false,
        ),
        (
            "blocked_channel_senders",
            "SELECT * FROM blocked_channel_senders ORDER BY id",
            false,
        ),
        (
            "local_node_status_snapshots",
            "SELECT * FROM local_node_status_snapshots ORDER BY id",
            false,
        ),
        (
            "local_discovered_nodes",
            "SELECT * FROM local_discovered_nodes ORDER BY radio_id, public_key",
            true,
        ),
        (
            "radio_regions",
            "SELECT * FROM radio_regions ORDER BY radio_id, name",
            false,
        ),
        (
            "radio_wifi_endpoints",
            "SELECT * FROM radio_wifi_endpoints ORDER BY radio_id, sort_order, host_norm, port",
            false,
        ),
    ];

    for (name, is_compressed, expect_user_defaults) in cases {
        let tmp = TempDir::new().unwrap();
        let src_bytes = std::fs::read(fixtures_dir.join(name)).unwrap();
        let input_path = tmp.path().join("input.mc1backup");
        if is_compressed {
            std::fs::write(&input_path, src_bytes).unwrap();
        } else {
            std::fs::write(&input_path, common::deflate_bytes(&src_bytes)).unwrap();
        }

        let dir1 = tmp.path().join("store1");
        let dir2 = tmp.path().join("store2");
        let store1 = SqliteStore::open(StoragePaths::with_single_dir(&dir1)).unwrap();
        let mut ud1 = BackupUserDefaultsDto::default();
        let staged1 = stage_backup(BackupSource::Path(input_path), tmp.path(), &cancel).unwrap();
        let res1 =
            commit_staged_backup(&store1, staged1, 1_750_000_000, Some(&mut ud1), &cancel).unwrap();
        assert!(
            res1.total_inserted() > 0,
            "{name}: expected non-empty initial commit"
        );
        assert_eq!(
            res1.user_defaults_restored, expect_user_defaults,
            "{name}: user_defaults_restored mismatch"
        );
        if expect_user_defaults {
            assert_ne!(
                ud1,
                BackupUserDefaultsDto::default(),
                "{name}: expected non-default user_defaults witness"
            );
        }

        let exported_path = tmp.path().join("reexport.mc1backup");
        export_backup_to_path(&store1, &exported_path, &meta(Some(ud1.clone())), &cancel).unwrap();

        let store2 = SqliteStore::open(StoragePaths::with_single_dir(&dir2)).unwrap();
        let mut ud2 = BackupUserDefaultsDto::default();
        let staged2 = stage_backup(BackupSource::Path(exported_path), tmp.path(), &cancel).unwrap();
        commit_staged_backup(&store2, staged2, 1_750_000_000, Some(&mut ud2), &cancel).unwrap();

        let mut devs1 = store1.fetch_devices().unwrap();
        let mut devs2 = store2.fetch_devices().unwrap();
        devs1.sort_by_key(|d| d.radio_id);
        devs2.sort_by_key(|d| d.radio_id);
        assert_eq!(devs1.len(), devs2.len(), "{name}: device count mismatch");
        assert!(!devs1.is_empty(), "{name}: expected at least one device");
        for (d1, d2) in devs1.iter().zip(devs2.iter()) {
            let expected = d1.redacted_for_backup();
            assert_eq!(
                d2, &expected,
                "{name}: device parity mismatch after redaction"
            );
        }

        let mut seen_non_empty = Vec::new();
        for (table, sql, remints_id) in tables {
            let mut rows1 = dump_table_rows(&store1, sql);
            let mut rows2 = dump_table_rows(&store2, sql);
            if remints_id {
                for r in rows1.iter_mut().chain(rows2.iter_mut()) {
                    assert!(
                        r.remove("id").is_some(),
                        "{name}: expected id col in {table}"
                    );
                }
            }
            assert_eq!(rows1, rows2, "{name}: field parity mismatch in {table}");
            if !rows1.is_empty() {
                seen_non_empty.push(table);
            }
        }
        assert!(
            !seen_non_empty.is_empty(),
            "{name}: expected non-empty child tables"
        );
        assert_eq!(ud1, ud2, "{name}: user_defaults parity mismatch");
        if expect_user_defaults {
            assert_eq!(ud2, ud1);
            assert_ne!(ud2, BackupUserDefaultsDto::default());
        }
    }

    let tmp = TempDir::new().unwrap();
    let raw = std::fs::read(fixtures_dir.join("security-redaction-input.json")).unwrap();
    let input = tmp.path().join("sec.mc1backup");
    std::fs::write(&input, common::deflate_bytes(&raw)).unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("s"))).unwrap();
    let staged = stage_backup(BackupSource::Path(input), tmp.path(), &cancel).unwrap();
    let mut ud = BackupUserDefaultsDto::default();
    commit_staged_backup(&store, staged, 1_750_000_000, Some(&mut ud), &cancel).unwrap();
    let exported = tmp.path().join("sec-exp.mc1backup");
    export_backup_to_path(&store, &exported, &meta(Some(ud)), &cancel).unwrap();
    let store2 = SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("s2"))).unwrap();
    let staged2 = stage_backup(BackupSource::Path(exported), tmp.path(), &cancel).unwrap();
    commit_staged_backup(&store2, staged2, 1_750_000_000, None, &cancel).unwrap();
    let rid = store2.fetch_devices().unwrap()[0].radio_id;
    let contacts = store2.fetch_contacts_without_avatars(rid).unwrap();
    assert!(
        contacts
            .iter()
            .any(|c| c.is_favorite && c.is_blocked && c.out_path_length == 255)
    );
    assert!(contacts.iter().any(|c| c.nickname.is_some()));
    let trace_paths = store2.fetch_saved_trace_paths(rid).unwrap();
    assert_eq!(trace_paths.len(), 1);
    assert_eq!(trace_paths[0].runs[0].hops_snr, vec![7.5, 6.0]);
    assert_eq!(
        store2.fetch_blocked_channel_senders(rid).unwrap()[0].name,
        "NoiseMaker"
    );
}

#[test]
fn flattened_local_metadata_is_populated_on_reads_and_legacy_text_rules_override_json_decodes() {
    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let cancel = AtomicBool::new(false);

    let rid = id_b(0x91);
    let cid = id_b(0x92);
    let chid = id_b(0x93);
    let sid = id_b(0x94);
    let cpk = vec![0xA1u8; 32];
    let spk = vec![0xB2u8; 32];

    let avatar_bytes = [0xFFu8, 0xD8, 0xFF, 0xD9];
    let avatar_sha: [u8; 32] = Sha256::digest(avatar_bytes).into();
    store
        .with_write_tx(|tx| {
            seed_radio_tx(tx, &rid, 0x90);
            tx.execute(
                "INSERT INTO contacts (id, radio_id, public_key, name, type_raw_value, flags,
                 out_path_length, out_path, last_advert_timestamp, latitude, longitude, rf_last_modified_secs,
                 last_heard_timestamp, is_blocked, is_muted, is_pinned, unread_count,
                 unread_mention_count, is_my_node)
                 VALUES (?1,?2,?3,'Alice',1,0,255,X'',100,0,0,100,100,0,0,0,0,0,0);",
                params![&cid[..], &rid[..], &cpk],
            )?;
            tx.execute(
                "INSERT INTO contact_avatars (public_key, image_sha256, updated_at_ms, image_data)
                 VALUES (?1, ?2, 1750000123500, ?3);",
                params![&cpk, &avatar_sha[..], &avatar_bytes[..]],
            )?;
            tx.execute(
                "INSERT INTO channels (id, radio_id, name, secret, canonical_secret, kind,
                 unread_count, unread_mention_count, notification_level, is_pinned,
                 flood_scope)
                 VALUES (?1,?2,'Public',?3,?3,'private',0,0,2,1,'inherit');",
                params![&chid[..], &rid[..], &[0x22u8; 16][..]],
            )?;
            tx.execute(
                "INSERT INTO room_memberships (id, radio_id, public_key, name,
                 latitude, longitude, permission_level_raw_value, unread_count, notification_level,
                 is_pinned)
                 VALUES (?1,?2,?3,'Lobby',0,0,2,0,2,1);",
                params![&sid[..], &rid[..], &spk],
            )?;
            tx.execute(
                "INSERT INTO local_room_sync_cursors (room_membership_id, last_sync_timestamp_secs)
                 VALUES (?1, 100);",
                params![&sid[..]],
            )?;
            Ok(())
        })
        .unwrap();

    let contact = store.fetch_contact_by_id(rid, cid).unwrap().unwrap();
    assert!(contact.has_avatar);
    assert_eq!(contact.avatar_sha256, Some(avatar_sha));
    assert_eq!(contact.avatar_updated_at_ms, Some(1_750_000_123_500));

    let session = store.fetch_room_membership_by_id(sid).unwrap().unwrap();
    assert_eq!(session.name, "Lobby");
    assert_eq!(session.last_sync_timestamp, 100);

    let mut deflated = Vec::new();
    export_backup(&store, &mut deflated, &meta(None), &cancel).unwrap();
    let mut json_bytes = Vec::new();
    flate2::read::DeflateDecoder::new(deflated.as_slice())
        .read_to_end(&mut json_bytes)
        .unwrap();
    let mut root: serde_json::Value = serde_json::from_slice(&json_bytes).unwrap();

    let c_obj = root["contacts"][0].as_object().unwrap();
    assert!(!c_obj.contains_key("hasAvatar"));
    assert!(!c_obj.contains_key("avatarUpdatedAt"));
    assert!(!c_obj.contains_key("textRulesOverride"));
    assert!(c_obj.contains_key("avatarImageData"));

    let ch_obj = root["channels"][0].as_object().unwrap();
    assert!(!ch_obj.contains_key("textRulesOverride"));

    let s_obj = root["roomMemberships"][0].as_object().unwrap();
    assert!(!s_obj.contains_key("textRulesOverride"));
    assert!(!s_obj.contains_key("isConnected"));
    assert_eq!(
        s_obj.get("lastSyncTimestampSecs"),
        Some(&serde_json::json!(100))
    );

    let direct_session_json = serde_json::to_value(&session).unwrap();
    assert!(
        !direct_session_json
            .as_object()
            .unwrap()
            .contains_key("isConnected")
    );
    assert!(
        !direct_session_json
            .as_object()
            .unwrap()
            .contains_key("lastSyncTimestamp")
    );

    let mut injected_contact = root["contacts"][0].clone();
    injected_contact["hasAvatar"] = serde_json::json!(true);
    injected_contact["avatarUpdatedAt"] = serde_json::json!(123.0);
    injected_contact["textRulesOverride"] = serde_json::json!("on");
    injected_contact["text_rules_override"] = serde_json::json!("off");
    let decoded_contact: mc1_store::backup::wire_v3::WireContactV3 =
        serde_json::from_value(injected_contact.clone()).unwrap();
    assert_eq!(decoded_contact.text_rules_override.as_deref(), Some("on"));
    assert_eq!(decoded_contact.name, "Alice");

    let mut injected_channel = root["channels"][0].clone();
    injected_channel["textRulesOverride"] = serde_json::json!("off");
    injected_channel["text_rules_override"] = serde_json::json!("on");
    let decoded_channel: mc1_store::backup::wire_v3::WireChannelV3 =
        serde_json::from_value(injected_channel.clone()).unwrap();
    assert_eq!(decoded_channel.text_rules_override.as_deref(), Some("off"));
    assert_eq!(decoded_channel.name, "Public");

    let mut injected_session = root["roomMemberships"][0].clone();
    injected_session["textRulesOverride"] = serde_json::json!("on");
    injected_session["text_rules_override"] = serde_json::json!("off");
    let decoded_session: mc1_store::backup::wire_v3::WireRoomMembershipV3 =
        serde_json::from_value(injected_session.clone()).unwrap();
    assert_eq!(decoded_session.text_rules_override.as_deref(), Some("on"));
    assert_eq!(decoded_session.name, "Lobby");
    assert_eq!(decoded_session.last_sync_timestamp_secs, 100);

    root["contacts"][0] = injected_contact;
    root["channels"][0] = injected_channel;
    root["roomMemberships"][0] = injected_session;
    let legacy_json = serde_json::to_vec(&root).unwrap();
    let mut enc = flate2::write::DeflateEncoder::new(Vec::new(), flate2::Compression::default());
    std::io::Write::write_all(&mut enc, &legacy_json).unwrap();
    let legacy_deflated = enc.finish().unwrap();

    let import_tmp = TempDir::new().unwrap();
    let legacy_path = import_tmp.path().join("legacy.mc1backup");
    std::fs::write(&legacy_path, &legacy_deflated).unwrap();
    let import_store = SqliteStore::open(StoragePaths::with_single_dir(import_tmp.path())).unwrap();
    let staged = stage_backup(BackupSource::Path(legacy_path), import_tmp.path(), &cancel).unwrap();
    let imported = mc1_store::backup::commit::commit_staged_backup(
        &import_store,
        staged,
        2_000,
        None,
        &cancel,
    )
    .unwrap();
    assert!(imported.total_inserted() > 0);
    let imported_rid = import_store.fetch_devices().unwrap()[0].radio_id;
    assert_eq!(
        import_store
            .fetch_contacts_without_avatars(imported_rid)
            .unwrap()[0]
            .name,
        "Alice"
    );
    assert_eq!(
        import_store.fetch_channels(imported_rid).unwrap()[0].name,
        "Public"
    );
    let imported_room = &import_store.fetch_room_memberships(imported_rid).unwrap()[0];
    assert_eq!(imported_room.name, "Lobby");
    assert_eq!(imported_room.last_sync_timestamp, 100);
}

#[test]
fn export_and_commit_v3_roundtrips_trace_paths_flood_scopes_preferences_and_unknown_node_type() {
    use mc1_store::{
        ContactNodeType, FloodScope, PresetLocation, PresetLocationSource, TraceHashWidth,
        TranslationTargetPreference, backup::commit::commit_staged_backup,
    };

    let tmp = TempDir::new().unwrap();
    let src_dir = tmp.path().join("src");
    let dst_dir = tmp.path().join("dst");
    let src = SqliteStore::open(StoragePaths::with_single_dir(&src_dir)).unwrap();
    let rid = id_b(80);
    let pk = [0x80u8; 32];

    src.with_write_tx(|tx| {
        seed_radio_tx(tx, &rid, 0x80);
        tx.execute(
            "INSERT INTO contacts (id, radio_id, public_key, name, type_raw_value, flags, out_path_length, out_path,
             last_advert_timestamp, latitude, longitude, rf_last_modified_secs, last_heard_timestamp, is_blocked, unread_count)
             VALUES (?1,?2,?3,'UnknownPeer',127,0,255,X'',10,0.0,0.0,20,25,0,0)",
            params![&id_b(81)[..], &rid[..], &[0x81u8; 32][..]],
        )?;
        tx.execute(
            "INSERT INTO local_discovered_nodes (id, radio_id, public_key, name, type_raw_value, last_heard_ms,
             last_advert_timestamp, latitude, longitude, out_path_length, out_path)
             VALUES (?1,?2,?3,'UnknownDisc',99,15000,15,0.0,0.0,0,X'')",
            params![&id_b(82)[..], &rid[..], &[0x82u8; 32][..]],
        )?;
        tx.execute(
            "INSERT INTO channels (id, radio_id, name, secret, canonical_secret, kind, unread_count, flood_scope)
             VALUES (?1,?2,'InheritCh',?3,?3,'private',0,'inherit'),
                    (?4,?2,'UnscopedCh',?5,?5,'private',0,'unscoped'),
                    (?6,?2,'NamedCh',?7,?7,'private',0,'named:Cascadia')",
            params![
                &id_b(83)[..],
                &rid[..],
                &[0x31u8; 16][..],
                &id_b(84)[..],
                &[0x32u8; 16][..],
                &id_b(85)[..],
                &[0x33u8; 16][..],
            ],
        )?;
        Ok(())
    })
    .unwrap();

    let tp_auto = src
        .create_saved_trace_path_with_id(
            id_b(86),
            rid,
            "AutoReturn2B",
            &[0x11, 0x22, 0x33, 0x44, 0x11, 0x22],
            TraceHashWidth::TwoByte,
            true,
            100_000,
            None,
        )
        .unwrap();
    let tp_manual = src
        .create_saved_trace_path_with_id(
            id_b(87),
            rid,
            "ManualPalindrome4B",
            &[0x01, 0x02, 0x03, 0x04, 0x01, 0x02, 0x03, 0x04],
            TraceHashWidth::FourByte,
            false,
            200_000,
            None,
        )
        .unwrap();
    let tp_eight = src
        .create_saved_trace_path_with_id(
            id_b(88),
            rid,
            "EightByteTrace",
            &[0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70, 0x80],
            TraceHashWidth::EightByte,
            false,
            300_000,
            None,
        )
        .unwrap();

    let ud_out = BackupUserDefaultsDto {
        preset_location: Some(PresetLocation {
            administrative_area_code: Some("US-OR".to_owned()),
            country_code: "US".to_owned(),
            county_key: Some("multnomah".to_owned()),
            source: PresetLocationSource::Manual,
        }),
        translation_target_preference: Some(TranslationTargetPreference::Language("de".to_owned())),
        ..Default::default()
    };

    let cancel = AtomicBool::new(false);
    let out = tmp.path().join("v3-roundtrip.mc1backup");
    export_backup_to_path(&src, &out, &meta(Some(ud_out.clone())), &cancel).unwrap();

    let mut raw_json = Vec::new();
    flate2::read::DeflateDecoder::new(std::fs::read(&out).unwrap().as_slice())
        .read_to_end(&mut raw_json)
        .unwrap();
    OrderCheck
        .deserialize(&mut serde_json::Deserializer::from_slice(&raw_json))
        .expect("v3 export keys must be alphabetically sorted");

    let env: serde_json::Value = serde_json::from_slice(&raw_json).unwrap();
    let ud_json = env["userDefaults"].as_object().unwrap();
    assert!(ud_json.contains_key("presetLocation"));
    assert!(!ud_json.contains_key("regionSelection"));
    assert!(ud_json.contains_key("translationTargetPreference"));
    assert!(!ud_json.contains_key("translationTargetLanguage"));
    assert!(!ud_json.contains_key("useDefaultTranslationApp"));

    let traces_json = env["savedTracePaths"].as_array().unwrap();
    assert!(
        traces_json
            .iter()
            .any(|t| t["name"] == "EightByteTrace" && t["hashWidth"] == "eightByte")
    );

    let staged = stage_backup(BackupSource::Path(out.clone()), tmp.path(), &cancel).unwrap();
    assert_eq!(staged.user_defaults.as_ref(), Some(&ud_out));

    let dst = SqliteStore::open(StoragePaths::with_single_dir(&dst_dir)).unwrap();
    let mut restored_ud = BackupUserDefaultsDto::default();
    commit_staged_backup(&dst, staged, 1_750_000_000, Some(&mut restored_ud), &cancel).unwrap();
    assert_eq!(restored_ud.preset_location, ud_out.preset_location);
    assert_eq!(
        restored_ud.translation_target_preference,
        Some(TranslationTargetPreference::Language("de".to_owned()))
    );

    let dst_rid = dst
        .fetch_devices()
        .unwrap()
        .into_iter()
        .find(|d| d.public_key == pk)
        .unwrap()
        .radio_id;
    assert_eq!(
        dst.fetch_contact_by_id(dst_rid, id_b(81))
            .unwrap()
            .unwrap()
            .node_type,
        ContactNodeType::Unknown(127)
    );
    assert_eq!(
        dst.fetch_discovered_nodes(dst_rid).unwrap()[0].node_type,
        ContactNodeType::Unknown(99)
    );
    assert_eq!(
        dst.fetch_channel_by_id(id_b(83))
            .unwrap()
            .unwrap()
            .flood_scope,
        FloodScope::Inherit
    );
    assert_eq!(
        dst.fetch_channel_by_id(id_b(84))
            .unwrap()
            .unwrap()
            .flood_scope,
        FloodScope::Unscoped
    );
    assert_eq!(
        dst.fetch_channel_by_id(id_b(85))
            .unwrap()
            .unwrap()
            .flood_scope,
        FloodScope::Named("Cascadia".to_owned())
    );

    let got_auto = dst.fetch_saved_trace_path(tp_auto.id).unwrap().unwrap();
    assert_eq!(got_auto.hash_width, TraceHashWidth::TwoByte);
    assert_eq!(got_auto.created_at_ms, 100_000);
    assert!(got_auto.is_auto_return);
    let got_manual = dst.fetch_saved_trace_path(tp_manual.id).unwrap().unwrap();
    assert_eq!(got_manual.hash_width, TraceHashWidth::FourByte);
    assert_eq!(got_manual.created_at_ms, 200_000);
    assert!(!got_manual.is_auto_return);
    let got_eight = dst.fetch_saved_trace_path(tp_eight.id).unwrap().unwrap();
    assert_eq!(got_eight.hash_width, TraceHashWidth::EightByte);
    assert_eq!(got_eight.created_at_ms, 300_000);
    assert!(!got_eight.is_auto_return);

    let mut local_non_default = BackupUserDefaultsDto {
        preset_location: Some(PresetLocation {
            administrative_area_code: None,
            country_code: "GB".to_owned(),
            county_key: None,
            source: PresetLocationSource::Location,
        }),
        translation_target_preference: Some(TranslationTargetPreference::SystemOverlay),
        ..Default::default()
    };
    let staged_again = stage_backup(BackupSource::Path(out), tmp.path(), &cancel).unwrap();
    commit_staged_backup(
        &dst,
        staged_again,
        1_750_000_001,
        Some(&mut local_non_default),
        &cancel,
    )
    .unwrap();
    assert_eq!(
        local_non_default
            .preset_location
            .as_ref()
            .unwrap()
            .country_code,
        "GB"
    );
    assert_eq!(
        local_non_default.translation_target_preference,
        Some(TranslationTargetPreference::SystemOverlay)
    );
}
