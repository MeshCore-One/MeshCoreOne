#![cfg(feature = "apple-swiftdata-migration")]
#![forbid(unsafe_code)]

mod common;
#[path = "common/migration_helpers.rs"]
mod mig;

use flate2::read::DeflateDecoder;
use mc1_store::backup::dto::{
    BluetoothAddress, NeighborSnapshotEntryDto, PairingState, RadioEndpoint, WifiEndpoint,
};
use mc1_store::backup::export::{ExportMetadata, export_backup};
use mc1_store::backup::wire_v1_v2::WireConnectionMethodV1V2;
use mc1_store::codec::uuid_v5::{
    derive_blocked_channel_sender_id, derive_channel_id, derive_contact_id,
    derive_discovered_node_id, derive_legacy_keyless_radio_id, derive_radio_id,
    derive_remote_admin_target_id, derive_room_membership_id, derive_trace_path_id,
};
use mc1_store::db::{SqliteStore, StoragePaths};
use mc1_store::error::StorageError;
use mc1_store::migration::{
    ContactAvatarMigrationRow, LocalMigrationWriter, MigrationStoreProbe,
    PendingRadioEraseMigrationRow, STORE_META_MIGRATION_FINGERPRINT_KEY,
    STORE_META_MIGRATION_USER_DEFAULTS_REMAP_KEY, SWIFT_DISTANT_PAST_MAX_EPOCH_SECS,
    clear_migration_pending_user_defaults_remap, probe_migration_store_state,
};
use mc1_store::store::messages::unpack_ack_codes;
use meshcore::encode_hex_upper;
use mig::*;
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::fs;
use std::io::Read;
use std::sync::atomic::AtomicBool;
use tempfile::TempDir;

#[test]
fn lock_stale_wal_non_finite_rejections_and_cancel_cleanup() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let (cancel_off, cancel_on) = (AtomicBool::new(false), AtomicBool::new(true));

    let s = SqliteStore::open(paths.clone()).unwrap();
    assert!(matches!(
        LocalMigrationWriter::create(&paths, 1.0),
        Err(StorageError::StoreAlreadyOpen)
    ));
    s.with_write_tx(|tx| {
        tx.execute(
            "INSERT INTO store_meta(key, value) VALUES ('decoy', 'stale');",
            [],
        )?;
        Ok(())
    })
    .unwrap();
    let (wal, shm) = (
        fs::read(paths.wal_path()).unwrap(),
        fs::read(paths.shm_path()).unwrap(),
    );
    drop(s);
    fs::remove_file(paths.db_path()).unwrap();
    fs::write(paths.wal_path(), wal).unwrap();
    fs::write(paths.shm_path(), shm).unwrap();

    let mut w = LocalMigrationWriter::create(&paths, 10.0).unwrap();
    assert!(matches!(
        SqliteStore::open(paths.clone()),
        Err(StorageError::StoreAlreadyOpen)
    ));
    assert!(matches!(
        LocalMigrationWriter::create(&paths, f64::NAN),
        Err(StorageError::NonFiniteFloat { field: "now_secs" })
    ));

    let rid = uid(1, 1);
    macro_rules! nf {
        ($e:expr) => {
            assert!(matches!($e, Err(StorageError::NonFiniteFloat { .. })));
        };
    }
    let mut d = device_row(uid(1, 2), rid, vec![0x11; 32]);
    d.latitude = f64::INFINITY;
    nf!(w.ingest_devices_batch(&[d], &cancel_off));
    nf!(w.ingest_contact_avatars_batch(
        &[ContactAvatarMigrationRow {
            public_key_hex: "aa".into(),
            image_data: b"A".to_vec(),
            updated_at: f64::NAN
        }],
        &cancel_off
    ));
    let mut c = contact_row(uid(2, 1), rid, vec![0x21; 32]);
    c.longitude = f64::NEG_INFINITY;
    nf!(w.ingest_contacts_batch(&[c], &cancel_off));
    let mut m = message_row(uid(3, 2), rid, None);
    m.created_at = f64::NAN;
    nf!(w.ingest_messages_batch(&[m], &cancel_off));
    let mut sn = snapshot_row(uid(10, 2), None);
    sn.neighbor_snapshots = Some(vec![NeighborSnapshotEntryDto {
        public_key_prefix: vec![1],
        seconds_ago: 1,
        snr: f64::NAN,
    }]);
    nf!(w.ingest_node_status_snapshots_batch(&[sn], &cancel_off));
    let mut sn2 = snapshot_row(uid(10, 3), None);
    sn2.telemetry_entries = Some(vec![
        mc1_store::migration::TelemetrySnapshotEntryMigrationRow {
            channel: 0,
            entry_type: "Voltage".to_owned(),
            value: f64::INFINITY,
        },
    ]);
    nf!(w.ingest_node_status_snapshots_batch(&[sn2], &cancel_off));
    let mut ps = pending_send_row(uid(14, 1), rid, uid(3, 1));
    ps.ack_deadline = Some(f64::NAN);
    nf!(w.ingest_pending_sends_batch(&[ps], &cancel_off));

    assert!(matches!(
        w.ingest_devices_batch(&[], &cancel_on),
        Err(StorageError::Cancelled)
    ));
    assert!(paths.local_migration_staging_path().exists());
    assert!(matches!(
        w.finalize("v", &cancel_on),
        Err(StorageError::Cancelled)
    ));
    assert!(!paths.local_migration_staging_path().exists());

    let mut w2 = LocalMigrationWriter::create(&paths, 10.0).unwrap();
    assert_eq!(
        w2.ingest_devices_batch(&[], &cancel_off).unwrap()
            + w2.ingest_contacts_batch(&[], &cancel_off).unwrap()
            + w2.ingest_messages_batch(&[], &cancel_off).unwrap(),
        0
    );
    w2.finalize("v2-migrated", &cancel_off).unwrap();
    assert!(!paths.wal_path().exists() && !paths.shm_path().exists());
    let store = SqliteStore::open(paths).unwrap();
    store
        .with_read(|conn| {
            assert_eq!(
                conn.query_row::<String, _, _>("PRAGMA integrity_check;", [], |r| r.get(0))?,
                "ok"
            );
            assert_eq!(
                conn.query_row::<String, _, _>(
                    "SELECT value FROM store_meta WHERE key = ?1;",
                    [STORE_META_MIGRATION_FINGERPRINT_KEY],
                    |r| r.get(0)
                )?,
                "v2-migrated"
            );
            assert_eq!(
                conn.query_row::<i64, _, _>("SELECT COUNT(*) FROM store_meta;", [], |r| r.get(0))?,
                1
            );
            Ok(())
        })
        .unwrap();
}

#[test]
fn deferred_normalizations_on_one_way_migration() {
    let dir = TempDir::new().unwrap();
    let paths = StoragePaths::new(dir.path().join("db"), dir.path().join("staging"));
    let cancel_off = AtomicBool::new(false);

    let (dev_a, rid_a, dev_b, rid_b) = (uid(1, 10), uid(1, 11), uid(1, 12), uid(1, 13));
    let mut w1 = LocalMigrationWriter::create(&paths, 1_700_000_000.0).unwrap();
    w1.ingest_devices_batch(
        &[
            device_row(dev_a, rid_a, vec![0xA1; 32]),
            device_row(dev_b, rid_b, vec![0xB1; 32]),
        ],
        &cancel_off,
    )
    .unwrap();
    let mut c_rep = contact_row(uid(2, 1), rid_a, vec![0x21; 32]);
    c_rep.type_raw_value = 2;
    c_rep.unread_count = 7;
    let c_b = contact_row(uid(2, 2), rid_b, vec![0x22; 32]);
    let mut ch = channel_row(uid(6, 1), rid_a, 0);
    ch.region_scope = Some("north".into());
    ch.flood_scope_mode_raw_value = "inherit".into();
    let mut m_out = message_row(uid(3, 1), rid_b, Some(uid(2, 2)));
    m_out.channel_index = None;
    m_out.direction_raw_value = 1;
    m_out.deduplication_key = None;
    m_out.created_at = 1_700_000_123.0;
    m_out.sort_date = SWIFT_DISTANT_PAST_MAX_EPOCH_SECS - 1_000.0;
    m_out.text = "OnlyInV1".into();
    let mut m_a = message_row(uid(3, 2), rid_a, None);
    m_a.direction_raw_value = 0;
    m_a.deduplication_key = None;
    w1.ingest_contacts_batch(&[c_rep, c_b], &cancel_off)
        .unwrap();
    w1.ingest_channels_batch(&[ch], &cancel_off).unwrap();
    w1.ingest_messages_batch(&[m_out, m_a], &cancel_off)
        .unwrap();
    w1.finalize("fp-v1", &cancel_off).unwrap();

    let s1 = SqliteStore::open(paths).unwrap();
    let canon_ra = derive_radio_id(&[0xA1; 32]);
    let canon_rb = derive_radio_id(&[0xB1; 32]);
    let canon_c_rep = derive_contact_id(&canon_ra, &[0x21; 32]);
    let canon_c_b = derive_contact_id(&canon_rb, &[0x22; 32]);
    let canon_ch_a = derive_channel_id(&canon_ra, &[0xAA; 16]);
    s1.with_read(|conn| {
        assert_eq!(
            conn.query_row::<i64, _, _>(
                "SELECT unread_count FROM contacts WHERE id = ?1;",
                [&canon_c_rep[..]],
                |r| r.get(0)
            )?,
            0
        );
        assert_eq!(
            conn.query_row::<String, _, _>(
                "SELECT flood_scope FROM channels WHERE id = ?1;",
                [&canon_ch_a[..]],
                |r| r.get(0)
            )?,
            "named:north"
        );
        let (dk_out, sort_ms): (String, i64) = conn.query_row(
            "SELECT deduplication_key, sort_date_ms FROM messages WHERE text = 'OnlyInV1';",
            [],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?;
        assert_eq!(
            dk_out,
            mc1_store::codec::uuid_v5::outgoing_message_dedup_key(
                &canon_c_b,
                1_700_000_123_000,
                &uid(3, 1),
            )
        );
        assert_eq!(sort_ms, 1_700_000_123_000);
        let dk_in: String = conn.query_row(
            "SELECT deduplication_key FROM messages WHERE radio_id = ?1;",
            [&canon_ra[..]],
            |r| r.get(0),
        )?;
        assert!(!dk_in.is_empty() && !dk_in.starts_with("out:v1:"));
        Ok(())
    })
    .unwrap();
}

#[test]
fn unredacted_local_migration_preserves_all_20_tables_and_exports_redacted_backup() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);
    let rid = uid(1, 1);
    let mut w = LocalMigrationWriter::create(&paths, 1_000.0).unwrap();
    assert_eq!(
        w.ingest_devices_batch(&[device_row(uid(1, 10), rid, vec![0x11; 32])], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_contact_avatars_batch(
            &[ContactAvatarMigrationRow {
                public_key_hex: encode_hex_upper(&[0x21; 32]),
                image_data: b"AV21".to_vec(),
                updated_at: 50.0
            }],
            &cancel
        )
        .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_contacts_batch(&[contact_row(uid(2, 1), rid, vec![0x21; 32])], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_channels_batch(&[channel_row(uid(6, 1), rid, 0)], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_messages_batch(&[message_row(uid(3, 1), rid, Some(uid(2, 1)))], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_message_repeats_batch(&[repeat_row(uid(4, 1), uid(3, 1))], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_reactions_batch(&[reaction_row(uid(5, 1), uid(3, 1), rid)], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_remote_node_sessions_batch(
            &[session_row(uid(7, 1), rid, vec![0x51; 32])],
            &cancel
        )
        .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_room_messages_batch(&[room_msg_row(uid(8, 1), uid(7, 1))], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_saved_trace_paths_batch(&[trace_path_row(uid(9, 1), rid)], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_trace_path_runs_batch(&[trace_run_row(uid(9, 2), Some(uid(9, 1)))], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_blocked_channel_senders_batch(&[blocked_sender_row(uid(10, 1), rid)], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_node_status_snapshots_batch(&[snapshot_row(uid(10, 2), Some(rid))], &cancel)
            .unwrap(),
        4
    );
    assert_eq!(
        w.ingest_discovered_nodes_batch(
            &[discovered_node_row(uid(10, 3), rid, vec![0x61; 32])],
            &cancel
        )
        .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_link_preview_data_batch(&[link_preview_row("https://example.com")], &cancel)
            .unwrap(),
        1
    );
    assert_eq!(
        w.ingest_pending_sends_batch(&[pending_send_row(uid(14, 1), rid, uid(3, 1))], &cancel)
            .unwrap(),
        1
    );
    w.finalize("swiftdata-v13-abc", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let canon_rid = derive_radio_id(&[0x11; 32]);
    let migrated_dev = store.fetch_device_by_radio_id(canon_rid).unwrap().unwrap();
    assert_eq!(migrated_dev.pairing_state, PairingState::Paired);
    assert_eq!(
        migrated_dev.bluetooth_address(),
        Some(BluetoothAddress::CoreBluetoothUuid(uid(1, 90)))
    );
    store
        .with_read(|conn| {
            for tbl in [
                "radios",
                "local_radio_state",
                "local_radio_ble_endpoints",
                "radio_wifi_endpoints",
                "radio_regions",
                "contact_avatars",
                "contacts",
                "channels",
                "radio_channel_slots",
                "messages",
                "message_repeats",
                "reactions",
                "room_memberships",
                "remote_admin_targets",
                "local_room_sync_cursors",
                "room_messages",
                "saved_trace_paths",
                "trace_path_runs",
                "blocked_channel_senders",
                "local_discovered_nodes",
                "local_link_preview_data",
                "local_pending_sends",
            ] {
                assert_eq!(
                    conn.query_row::<i64, _, _>(
                        &format!("SELECT COUNT(*) FROM {tbl};"),
                        [],
                        |r| r.get(0)
                    )?,
                    1,
                    "{tbl}"
                );
            }
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT COUNT(*) FROM local_node_status_snapshots;",
                    [],
                    |r| r.get(0)
                )?,
                4,
                "local_node_status_snapshots"
            );
            let (ack_blob, is_tx, enq_ms, sent_ms, dl_ms): (
                Vec<u8>,
                i64,
                i64,
                Option<i64>,
                Option<i64>,
            ) = conn.query_row(
                "SELECT ack_codes, is_transmitted, enqueued_at_ms, ack_sent_at_ms, ack_deadline_ms FROM local_pending_sends WHERE id = ?1;",
                [&uid(14, 1)[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
            )?;
            assert_eq!(
                unpack_ack_codes(&ack_blob).unwrap(),
                vec![vec![1, 2, 3, 4], vec![5, 6, 7, 8]]
            );
            assert_eq!(
                (is_tx, enq_ms, sent_ms, dl_ms),
                (0, 920_000, Some(921_000), Some(951_000))
            );
            let (img, ico, fetched_ms): (Option<Vec<u8>>, Option<Vec<u8>>, i64) = conn.query_row(
                "SELECT image_data, icon_data, fetched_at_ms FROM local_link_preview_data WHERE url = 'https://example.com';",
                [],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )?;
            assert_eq!(img.as_deref(), Some(&b"HERO"[..]));
            assert_eq!(ico.as_deref(), Some(&b"FAV"[..]));
            assert_eq!(fetched_ms, 910_000);
            let (rep_rx_id, rep_recv_ms): (Option<Vec<u8>>, i64) = conn.query_row(
                "SELECT rx_log_entry_id, received_at_ms FROM message_repeats LIMIT 1;",
                [],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )?;
            assert_eq!((rep_rx_id, rep_recv_ms), (None, 101_000));
            let flags: i64 = conn.query_row(
                "SELECT flags FROM contacts WHERE id = ?1;",
                [&derive_contact_id(&canon_rid, &[0x21; 32])[..]],
                |r| r.get(0),
            )?;
            assert_eq!(flags & i64::from(meshcore::ContactFlags::FAVORITE.0), 1);
            assert!(matches!(
                conn.prepare("PRAGMA foreign_key_check;")?
                    .query_row([], |r| r.get::<_, String>(0)),
                Err(rusqlite::Error::QueryReturnedNoRows)
            ));
            assert_eq!(
                conn.query_row::<String, _, _>(
                    "SELECT key FROM store_meta WHERE key = ?1;",
                    [STORE_META_MIGRATION_FINGERPRINT_KEY],
                    |r| r.get(0)
                )?,
                STORE_META_MIGRATION_FINGERPRINT_KEY
            );
            Ok(())
        })
        .unwrap();

    let meta = ExportMetadata {
        export_date: 2_000.0,
        app_version: "1.0".into(),
        app_build: "1".into(),
        user_defaults: None,
    };
    let (mut out, mut raw) = (Vec::new(), Vec::new());
    export_backup(&store, &mut out, &meta, &cancel).unwrap();
    DeflateDecoder::new(out.as_slice())
        .read_to_end(&mut raw)
        .unwrap();
    let env: Value = serde_json::from_slice(&raw).unwrap();
    assert_eq!(env["version"], 3);
    assert!(env["devices"][0].get("blePin").is_none());
    assert!(env["messages"][0]["linkPreviewImageData"].is_null());

    let reimport_tmp = TempDir::new().unwrap();
    let backup_file = reimport_tmp.path().join("migrated.mc1backup");
    fs::write(&backup_file, &out).unwrap();
    let reimport_store = SqliteStore::open(StoragePaths::with_single_dir(
        reimport_tmp.path().join("db"),
    ))
    .unwrap();
    let staged = mc1_store::backup::stage::stage_backup(
        mc1_store::backup::stage::BackupSource::Path(backup_file),
        reimport_tmp.path(),
        &cancel,
    )
    .unwrap();
    assert_eq!(staged.version, 3);
    let import_res = mc1_store::backup::commit::commit_staged_backup(
        &reimport_store,
        staged,
        2_100,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(import_res.restored_devices.len(), 1);
    let imp_rid = import_res.restored_devices[0].radio_id;
    assert_eq!(imp_rid, canon_rid);

    reimport_store
        .with_read(|conn| {
            let (freq, client_repeat, preset): (i64, i64, Option<String>) = conn.query_row(
                "SELECT frequency, client_repeat, applied_radio_preset_id FROM radios WHERE radio_id = ?1;",
                [&imp_rid[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )?;
            let (ble_pin, pairing_state): (i64, String) = conn.query_row(
                "SELECT ble_pin, pairing_state FROM local_radio_state WHERE radio_id = ?1;",
                [&imp_rid[..]],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )?;
            assert_eq!(
                (ble_pin, pairing_state.as_str(), freq, client_repeat, preset),
                (0, "imported_unpaired", 915_000, 0, None)
            );
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT COUNT(*) FROM local_radio_ble_endpoints WHERE radio_id = ?1;",
                    [&imp_rid[..]],
                    |r| r.get(0),
                )?,
                0
            );
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT COUNT(*) FROM radio_wifi_endpoints WHERE radio_id = ?1;",
                    [&imp_rid[..]],
                    |r| r.get(0),
                )?,
                1
            );

            let canon_cid = derive_contact_id(&imp_rid, &[0x21; 32]);
            let (name, flags, blocked, muted, pinned, nick): (
                String,
                i64,
                i64,
                i64,
                i64,
                Option<String>,
            ) = conn.query_row(
                "SELECT name, flags, is_blocked, is_muted, is_pinned, nickname FROM contacts WHERE id = ?1;",
                [&canon_cid[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?)),
            )?;
            let (ocv, custom_ocv, fw, out_len, lat, lon, last_heard): (
                Option<String>,
                Option<String>,
                Option<String>,
                i64,
                f64,
                f64,
                i64,
            ) = conn.query_row(
                "SELECT ocv_preset, custom_ocv_array_string, my_node_firmware_version, out_path_length, latitude, longitude, last_heard_timestamp FROM contacts WHERE id = ?1;",
                [&canon_cid[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?)),
            )?;
            assert_eq!(name, "Peer");
            assert_eq!(flags & i64::from(meshcore::ContactFlags::FAVORITE.0), 1);
            assert_eq!((blocked, muted, pinned), (0, 0, 1));
            assert_eq!(nick.as_deref(), Some("Nick"));
            assert_eq!(ocv.as_deref(), Some("p"));
            assert_eq!(custom_ocv, None);
            assert_eq!(fw.as_deref(), Some("1.2"));
            assert_eq!((out_len, lat, lon, last_heard), (0, 37.0, -122.0, 10));
            let (avatar, avatar_sha): (Vec<u8>, Vec<u8>) = conn.query_row(
                "SELECT image_data, image_sha256 FROM contact_avatars WHERE public_key = ?1;",
                [&[0x21u8; 32][..]],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )?;
            assert_eq!(avatar, b"AV21");
            assert_eq!(avatar_sha.as_slice(), &Sha256::digest(b"AV21")[..]);

            let (ch_name, ch_secret, ch_kind, ch_scope): (String, Vec<u8>, String, String) = conn.query_row(
                "SELECT name, secret, kind, flood_scope FROM channels WHERE radio_id = ?1 AND canonical_secret = ?2;",
                rusqlite::params![&imp_rid[..], &[0xAAu8; 16][..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )?;
            assert_eq!(ch_name, "Ch0");
            assert_eq!(ch_secret, vec![0xAA; 16]);
            assert_eq!(ch_kind, "private");
            assert_eq!(ch_scope, "named:bay");
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT COUNT(*) FROM radio_channel_slots WHERE radio_id = ?1;",
                    [&imp_rid[..]],
                    |r| r.get(0),
                )?,
                1
            );

            let (msg_text, lp_url, lp_title, route_type, sender_name): (String, Option<String>, Option<String>, Option<i64>, Option<String>) = conn.query_row(
                "SELECT text, link_preview_url, link_preview_title, route_type_raw_value, sender_node_name FROM messages WHERE radio_id = ?1;",
                [&imp_rid[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
            )?;
            assert_eq!(msg_text, "hello");
            assert_eq!(lp_url.as_deref(), Some("https://example.com"));
            assert_eq!(lp_title.as_deref(), Some("Ex"));
            assert_eq!(route_type, Some(1));
            assert_eq!(sender_name.as_deref(), Some("Alice"));

            let (rx_emoji, rx_sender, rx_hash, rx_raw): (String, String, String, String) = conn.query_row(
                "SELECT emoji, sender_name, message_hash, raw_text FROM reactions WHERE radio_id = ?1;",
                [&imp_rid[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )?;
            assert_eq!((rx_emoji.as_str(), rx_sender.as_str(), rx_hash.as_str(), rx_raw.as_str()), ("👍", "Alice", "abcd", "raw"));

            let canon_room = derive_room_membership_id(&imp_rid, &[0x51; 32]);
            let (m_name, m_perm, m_pin): (String, i64, i64) = conn.query_row(
                "SELECT name, permission_level_raw_value, is_pinned FROM room_memberships WHERE id = ?1;",
                [&canon_room[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )?;
            assert_eq!((m_name.as_str(), m_perm, m_pin), ("Room", 2, 1));

            let (a_name, a_role, a_perm): (String, i64, i64) = conn.query_row(
                "SELECT name, role_raw_value, permission_level_raw_value FROM remote_admin_targets WHERE radio_id = ?1 AND public_key = ?2;",
                rusqlite::params![&imp_rid[..], &[0x51u8; 32][..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )?;
            assert_eq!((a_name.as_str(), a_role, a_perm), ("Room", 3, 2));

            let (rm_kind, rm_prefix, rm_author): (String, Option<Vec<u8>>, Option<String>) = conn
                .query_row(
                    "SELECT author_kind, author_key_prefix, author_name FROM room_messages WHERE room_membership_id = ?1;",
                    [&canon_room[..]],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
                )?;
            let (rm_text, rm_dk, rm_ack): (String, String, Option<i64>) = conn.query_row(
                "SELECT text, deduplication_key, ack_code FROM room_messages WHERE room_membership_id = ?1;",
                [&canon_room[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )?;
            assert_eq!(
                (rm_kind.as_str(), rm_prefix, rm_author.as_deref()),
                ("self_local", None, None)
            );
            assert_eq!(
                (rm_text.as_str(), rm_dk.as_str(), rm_ack),
                ("room hi", "rdk-1", Some(77))
            );

            let canon_tp = derive_trace_path_id(&imp_rid, &[1, 2], 1);
            let (tp_name, tp_bytes, tp_hw, tp_auto): (String, Vec<u8>, i64, bool) = conn.query_row(
                "SELECT name, path_bytes, hash_width, is_auto_return FROM saved_trace_paths WHERE id = ?1;",
                [&canon_tp[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )?;
            assert_eq!(
                (tp_name.as_str(), tp_bytes.as_slice(), tp_hw, tp_auto),
                ("Loop", &[1, 2][..], 1, false)
            );
            let (run_ok, run_rtt, run_hops, run_end): (i64, i64, Vec<u8>, Option<f64>) = conn.query_row(
                "SELECT success, round_trip_ms, hops_data, end_snr FROM trace_path_runs WHERE saved_path_id = ?1;",
                [&canon_tp[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )?;
            assert_eq!((run_ok, run_rtt, run_end), (1, 88, None));
            let hops: Vec<f64> = serde_json::from_slice(&run_hops).unwrap();
            assert_eq!(hops, vec![1.5, -2.5]);

            let canon_bs = derive_blocked_channel_sender_id(&imp_rid, "Troll");
            let (bs_name, bs_date_ms): (String, i64) = conn.query_row(
                "SELECT name, blocked_at_ms FROM blocked_channel_senders WHERE id = ?1;",
                [&canon_bs[..]],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )?;
            assert_eq!((bs_name.as_str(), bs_date_ms), ("Troll", 500_000));
            Ok(())
        })
        .unwrap();
}

#[test]
fn duplicate_natural_key_ingestion_deduplicates_without_orphans() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);
    let rid = uid(1, 1);
    let rid_pk_dup = uid(1, 2);
    let dev_id_orig = uid(1, 10);
    let dev_id_dup = uid(1, 11);

    let mut w = LocalMigrationWriter::create(&paths, 1_000.0).unwrap();
    let mut d1 = device_row(dev_id_orig, rid, vec![0x11; 32]);
    d1.node_name = "RadioOriginal".to_owned();
    let mut d2_same_pk = device_row(dev_id_dup, rid_pk_dup, vec![0x11; 32]);
    d2_same_pk.node_name = "RadioUpdatedByPk".to_owned();
    d2_same_pk.known_regions = vec!["updated-region".to_owned()];
    let mut d3_same_rid = device_row(dev_id_dup, rid, vec![0x11; 32]);
    d3_same_rid.node_name = "RadioUpdatedByRid".to_owned();
    d3_same_rid.known_regions = vec!["final-region".to_owned()];
    w.ingest_devices_batch(&[d1, d2_same_pk, d3_same_rid], &cancel)
        .unwrap();

    let rid_dev_orig = uid(1, 20);
    let shared_dev_id = uid(1, 22);
    let mut d_dev1 = device_row(shared_dev_id, rid_dev_orig, vec![0x12; 32]);
    d_dev1.is_active = false;
    d_dev1.node_name = "DevOrig".to_owned();
    let mut d_dev2 = device_row(shared_dev_id, rid_dev_orig, vec![0x13; 32]);
    d_dev2.is_active = false;
    d_dev2.node_name = "DevUpdatedByRadioId".to_owned();
    w.ingest_devices_batch(&[d_dev1, d_dev2], &cancel).unwrap();

    let c1 = contact_row(uid(2, 1), rid, vec![0x21; 32]);
    let mut c2 = contact_row(uid(2, 2), rid, vec![0x21; 32]);
    c2.name = "PeerUpdated".to_owned();
    let c3 = contact_row(uid(2, 3), rid, vec![0x22; 32]);
    let mut c4 = contact_row(uid(2, 3), rid, vec![0x22; 32]);
    c4.name = "PeerUpdatedByPk".to_owned();
    w.ingest_contacts_batch(&[c1, c2, c3, c4], &cancel).unwrap();

    let dm_id = uid(3, 1);
    let mut dm = message_row(dm_id, rid, Some(uid(2, 1)));
    dm.channel_index = None;
    dm.deduplication_key = Some("dm-dup-contact".to_owned());
    w.ingest_messages_batch(&[dm], &cancel).unwrap();

    let ch1 = channel_row(uid(6, 1), rid, 1);
    let mut ch2 = channel_row(uid(6, 2), rid, 1);
    ch2.name = "Ch1Updated".to_owned();
    ch2.is_pinned = true;
    let mut ch3 = channel_row(uid(6, 3), rid, 2);
    ch3.secret = vec![0xBB; 16];
    let mut ch4 = channel_row(uid(6, 3), rid, 2);
    ch4.secret = vec![0xBB; 16];
    ch4.name = "Ch2UpdatedByPk".to_owned();
    w.ingest_channels_batch(&[ch1, ch2, ch3, ch4], &cancel)
        .unwrap();

    let s1 = session_row(uid(7, 1), rid, vec![0x51; 32]);
    let mut s2 = session_row(uid(7, 2), rid, vec![0x51; 32]);
    s2.name = "RoomUpdated".to_owned();
    let s3 = session_row(uid(7, 3), rid, vec![0x52; 32]);
    let s4 = session_row(uid(7, 4), rid, vec![0x52; 32]);
    w.ingest_remote_node_sessions_batch(&[s1, s2, s3, s4], &cancel)
        .unwrap();
    w.ingest_room_messages_batch(&[room_msg_row(uid(8, 1), uid(7, 1))], &cancel)
        .unwrap();

    let tp_id = uid(9, 1);
    let tp1 = trace_path_row(tp_id, rid);
    let mut tp2 = trace_path_row(tp_id, rid);
    tp2.name = "TraceUpdatedByPk".to_owned();
    tp2.path_bytes = vec![0x0A, 0x0B, 0x0C];
    w.ingest_saved_trace_paths_batch(&[tp1], &cancel).unwrap();
    w.ingest_trace_path_runs_batch(&[trace_run_row(uid(9, 10), Some(tp_id))], &cancel)
        .unwrap();
    w.ingest_saved_trace_paths_batch(&[tp2], &cancel).unwrap();

    w.finalize("fp-dups", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let canon_rid = derive_radio_id(&[0x11; 32]);
    let canon_r_dev = derive_radio_id(&[0x13; 32]);
    let canon_c1 = derive_contact_id(&canon_rid, &[0x21; 32]);
    let canon_c3 = derive_contact_id(&canon_rid, &[0x22; 32]);
    let canon_ch1 = derive_channel_id(&canon_rid, &[0xAA; 16]);
    let canon_ch3 = derive_channel_id(&canon_rid, &[0xBB; 16]);
    let canon_s1 = derive_room_membership_id(&canon_rid, &[0x51; 32]);
    let canon_tp = derive_trace_path_id(&canon_rid, &[1, 2], 1);

    let r1 = store.fetch_device_by_radio_id(canon_rid).unwrap().unwrap();
    assert_eq!(r1.node_name, "RadioUpdatedByRid");
    assert_eq!(r1.pairing_state, PairingState::Paired);
    assert_eq!(
        r1.bluetooth_address(),
        Some(BluetoothAddress::CoreBluetoothUuid(uid(1, 90)))
    );
    assert_eq!(
        r1.known_regions,
        vec![
            "bayarea".to_owned(),
            "final-region".to_owned(),
            "updated-region".to_owned(),
        ]
    );
    assert!(
        store
            .fetch_device_by_radio_id(rid_pk_dup)
            .unwrap()
            .is_none()
    );

    let r_dev = store
        .fetch_device_by_radio_id(canon_r_dev)
        .unwrap()
        .unwrap();
    assert_eq!(r_dev.node_name, "DevUpdatedByRadioId");
    assert_eq!(r_dev.public_key, vec![0x13; 32]);
    assert_eq!(r_dev.pairing_state, PairingState::Paired);

    let got_c1 = store
        .fetch_contact_without_avatar_by_id(canon_c1)
        .unwrap()
        .unwrap();
    assert_eq!(got_c1.name, "PeerUpdated");
    assert!(
        store
            .fetch_contact_without_avatar_by_id(uid(2, 2))
            .unwrap()
            .is_none()
    );
    let got_c3 = store
        .fetch_contact_without_avatar_by_id(canon_c3)
        .unwrap()
        .unwrap();
    assert_eq!(got_c3.name, "PeerUpdatedByPk");
    let dm_msgs = store
        .fetch_dm_message_window(canon_rid, canon_c1, None, 10)
        .unwrap()
        .messages;
    assert_eq!(dm_msgs.len(), 1);
    assert_eq!(dm_msgs[0].contact_id, Some(canon_c1));

    let got_ch1 = store.fetch_channel_by_id(canon_ch1).unwrap().unwrap();
    assert_eq!(got_ch1.name, "Ch1");
    assert!(got_ch1.is_pinned);
    assert!(store.fetch_channel_by_id(uid(6, 2)).unwrap().is_none());
    let got_ch3 = store.fetch_channel_by_id(canon_ch3).unwrap().unwrap();
    assert_eq!(got_ch3.name, "Ch2");

    let got_tp = store.fetch_saved_trace_path(canon_tp).unwrap().unwrap();
    assert_eq!(got_tp.name, "Loop");
    assert_eq!(got_tp.path_bytes, vec![1, 2]);
    assert_eq!(got_tp.runs.len(), 1);
    assert_eq!(got_tp.runs[0].id, uid(9, 10));

    store
        .with_read(|conn| {
            assert_eq!(
                conn.query_row::<i64, _, _>("SELECT COUNT(*) FROM radios;", [], |r| r.get(0))?,
                3
            );
            assert_eq!(
                conn.query_row::<i64, _, _>("SELECT COUNT(*) FROM contacts;", [], |r| r.get(0))?,
                2
            );
            assert_eq!(
                conn.query_row::<i64, _, _>("SELECT COUNT(*) FROM channels;", [], |r| r.get(0))?,
                2
            );
            assert_eq!(
                conn.query_row::<i64, _, _>("SELECT COUNT(*) FROM room_memberships;", [], |r| r
                    .get(0))?,
                2
            );
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT COUNT(*) FROM remote_admin_targets;",
                    [],
                    |r| r.get(0)
                )?,
                2
            );
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT COUNT(*) FROM local_room_sync_cursors;",
                    [],
                    |r| r.get(0)
                )?,
                2
            );
            assert_eq!(
                conn.query_row::<i64, _, _>("SELECT COUNT(*) FROM room_messages;", [], |r| r
                    .get(0))?,
                1
            );
            assert_eq!(
                conn.query_row::<i64, _, _>("SELECT COUNT(*) FROM saved_trace_paths;", [], |r| r
                    .get(0))?,
                2
            );
            assert_eq!(
                conn.query_row::<i64, _, _>("SELECT COUNT(*) FROM trace_path_runs;", [], |r| r
                    .get(0))?,
                1
            );

            let s1_name: String = conn.query_row(
                "SELECT name FROM room_memberships WHERE id = ?1;",
                [&canon_s1[..]],
                |r| r.get(0),
            )?;
            assert_eq!(s1_name.as_str(), "RoomUpdated");
            let a1_name: String = conn.query_row(
                "SELECT name FROM remote_admin_targets WHERE radio_id = ?1 AND public_key = ?2;",
                rusqlite::params![&canon_rid[..], &[0x51u8; 32][..]],
                |r| r.get(0),
            )?;
            assert_eq!(a1_name.as_str(), "RoomUpdated");
            Ok(())
        })
        .unwrap();
}

#[test]
fn finalize_enforces_foreign_keys_regardless_of_batch_order() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);
    let rid = uid(1, 1);

    let mut w = LocalMigrationWriter::create(&paths, 1_000.0).unwrap();
    w.ingest_reactions_batch(&[reaction_row(uid(5, 1), uid(3, 1), rid)], &cancel)
        .unwrap();
    w.ingest_room_messages_batch(&[room_msg_row(uid(8, 1), uid(7, 1))], &cancel)
        .unwrap();
    w.ingest_messages_batch(&[message_row(uid(3, 1), rid, None)], &cancel)
        .unwrap();
    w.ingest_remote_node_sessions_batch(&[session_row(uid(7, 1), rid, vec![0x51; 32])], &cancel)
        .unwrap();
    w.ingest_devices_batch(&[device_row(uid(1, 10), rid, vec![0x11; 32])], &cancel)
        .unwrap();
    w.finalize("order-independent", &cancel).unwrap();

    let tmp_orphans = TempDir::new().unwrap();
    let paths_orphans = StoragePaths::with_single_dir(tmp_orphans.path());
    let mut w_orphans = LocalMigrationWriter::create(&paths_orphans, 1_000.0).unwrap();
    let (cid, valid_mid, missing_mid, orphan_rid) = (uid(2, 1), uid(3, 1), uid(3, 99), uid(1, 99));
    let (valid_sid, missing_sid, valid_tp, missing_tp) =
        (uid(7, 1), uid(7, 99), uid(9, 1), uid(9, 99));
    w_orphans
        .ingest_devices_batch(&[device_row(uid(1, 10), rid, vec![0x11; 32])], &cancel)
        .unwrap();
    w_orphans
        .ingest_contacts_batch(&[contact_row(cid, rid, vec![0x21; 32])], &cancel)
        .unwrap();
    let mut dm_valid = message_row(valid_mid, rid, Some(cid));
    dm_valid.channel_index = None;
    dm_valid.text = "Migrated DM beacon".into();
    let mut orphan_radio_msg = message_row(uid(3, 98), orphan_rid, None);
    orphan_radio_msg.link_preview_url = Some("   ".to_owned());
    w_orphans
        .ingest_messages_batch(&[dm_valid, orphan_radio_msg], &cancel)
        .unwrap();
    {
        let staging =
            rusqlite::Connection::open(paths_orphans.local_migration_staging_path()).unwrap();
        let has_fts: i64 = staging
            .query_row(
                "SELECT COUNT(*) FROM sqlite_master WHERE name = 'messages_fts';",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(has_fts, 0);
    }
    w_orphans
        .ingest_message_repeats_batch(
            &[
                repeat_row(uid(4, 1), valid_mid),
                repeat_row(uid(4, 2), missing_mid),
            ],
            &cancel,
        )
        .unwrap();
    let mut rx_valid = reaction_row(uid(5, 1), valid_mid, rid);
    rx_valid.channel_index = None;
    let mut rx_missing = reaction_row(uid(5, 2), missing_mid, rid);
    rx_missing.channel_index = None;
    w_orphans
        .ingest_reactions_batch(&[rx_valid, rx_missing], &cancel)
        .unwrap();
    let mut room_srv = session_row(valid_sid, rid, vec![0x51; 32]);
    room_srv.role_raw_value = 3;
    w_orphans
        .ingest_remote_node_sessions_batch(&[room_srv], &cancel)
        .unwrap();
    let mut valid_rm = room_msg_row(uid(8, 1), valid_sid);
    valid_rm.is_from_self = false;
    valid_rm.author_name = None;
    valid_rm.author_key_prefix = vec![0xCA, 0xFE, 0xBA, 0xBE];
    valid_rm.text = "Migrated room dispatch".into();
    w_orphans
        .ingest_room_messages_batch(&[valid_rm, room_msg_row(uid(8, 2), missing_sid)], &cancel)
        .unwrap();
    w_orphans
        .ingest_saved_trace_paths_batch(&[trace_path_row(valid_tp, rid)], &cancel)
        .unwrap();
    w_orphans
        .ingest_trace_path_runs_batch(
            &[
                trace_run_row(uid(10, 1), Some(valid_tp)),
                trace_run_row(uid(10, 2), Some(missing_tp)),
            ],
            &cancel,
        )
        .unwrap();
    w_orphans.finalize("orphan-pruned", &cancel).unwrap();

    let store = SqliteStore::open(paths_orphans).unwrap();
    let canon_rid = derive_radio_id(&[0x11; 32]);
    let canon_cid = derive_contact_id(&canon_rid, &[0x21; 32]);
    let canon_sid = derive_room_membership_id(&canon_rid, &[0x51; 32]);
    let canon_tp = derive_trace_path_id(&canon_rid, &[1, 2], 1);
    let dm_msgs = store
        .fetch_dm_message_window(canon_rid, canon_cid, None, 10)
        .unwrap()
        .messages;
    assert_eq!(dm_msgs.len(), 1);
    let canon_valid_mid = dm_msgs[0].id;
    assert_eq!(
        store.fetch_message_repeats(canon_valid_mid).unwrap().len(),
        1
    );
    assert_eq!(store.fetch_message_repeats(missing_mid).unwrap().len(), 0);
    assert_eq!(store.fetch_reactions(canon_valid_mid, 10).unwrap().len(), 1);
    assert_eq!(store.fetch_reactions(missing_mid, 10).unwrap().len(), 0);
    let lp = store
        .fetch_link_preview("https://example.com")
        .unwrap()
        .expect("migrated inline preview persisted in link_preview_data");
    assert_eq!(lp.title.as_deref(), Some("Ex"));
    assert_eq!(lp.image_data.as_deref(), Some(&b"IMG"[..]));
    assert_eq!(lp.icon_data.as_deref(), Some(&b"ICO"[..]));
    assert!(store.fetch_link_preview("   ").unwrap().is_none());
    let rms = store
        .fetch_room_messages_for_radio(canon_rid, canon_sid, None, None)
        .unwrap();
    assert_eq!(rms.len(), 1);
    assert_eq!(
        store
            .fetch_saved_trace_path(canon_tp)
            .unwrap()
            .unwrap()
            .runs
            .len(),
        1
    );
    assert_eq!(
        store
            .search_direct_messages(canon_rid, canon_cid, "Migrated DM", false, 20, &cancel)
            .unwrap()[0]
            .id,
        canon_valid_mid
    );
    assert_eq!(
        store
            .search_room_messages(canon_rid, canon_sid, "cafebabe", false, 20, &cancel)
            .unwrap()[0]
            .id,
        rms[0].id
    );
    store
        .with_read(|conn| {
            let mut fk = conn.prepare("PRAGMA foreign_key_check;")?;
            assert_eq!(fk.query_map([], |_| Ok(()))?.count(), 0);
            for (tbl, exp) in [
                ("message_repeats", 1i64),
                ("local_link_preview_data", 1),
                ("reactions", 1),
                ("room_messages", 1),
                ("trace_path_runs", 1),
            ] {
                let n: i64 =
                    conn.query_row(&format!("SELECT COUNT(*) FROM {tbl};"), [], |r| r.get(0))?;
                assert_eq!(n, exp, "{tbl}");
            }
            Ok(())
        })
        .unwrap();
    store
        .with_write(|conn| {
            conn.execute_batch(
                "INSERT INTO messages_fts(messages_fts, rank) VALUES('integrity-check', 1);
                 INSERT INTO room_messages_fts(room_messages_fts, rank) VALUES('integrity-check', 1);",
            )?;
            Ok(())
        })
        .unwrap();
}

#[test]
fn finalize_prunes_dangling_pending_sends_missing_either_parent() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);
    let rid = uid(1, 1);
    let missing_rid = uid(1, 99);
    let valid_mid = uid(3, 1);
    let missing_mid = uid(3, 99);

    let mut w = LocalMigrationWriter::create(&paths, 1_000.0).unwrap();
    w.ingest_devices_batch(&[device_row(uid(1, 10), rid, vec![0x11; 32])], &cancel)
        .unwrap();
    w.ingest_channels_batch(&[channel_row(uid(6, 1), rid, 0)], &cancel)
        .unwrap();
    w.ingest_messages_batch(&[message_row(valid_mid, rid, None)], &cancel)
        .unwrap();
    let ingested = w
        .ingest_pending_sends_batch(
            &[
                pending_send_row(uid(16, 1), rid, valid_mid),
                pending_send_row(uid(16, 2), rid, missing_mid),
                pending_send_row(uid(16, 3), missing_rid, valid_mid),
            ],
            &cancel,
        )
        .unwrap();
    assert_eq!(ingested, 3);

    w.finalize("prune-dangling-pending-sends", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let canon_rid = derive_radio_id(&[0x11; 32]);
    let canon_ch = derive_channel_id(&canon_rid, &[0xAA; 16]);
    let canon_mid = store
        .fetch_channel_message_window(canon_rid, canon_ch, None, 10)
        .unwrap()
        .messages[0]
        .id;
    let kept = store.fetch_pending_sends(canon_rid).unwrap();
    assert_eq!(kept.len(), 1);
    assert_eq!(kept[0].id, uid(16, 1));
    assert_eq!(kept[0].target.message_id(), Some(canon_mid));
    assert!(!kept[0].is_transmitted);
    assert_eq!(kept[0].enqueued_at_ms, 920_000);
    store
        .with_read(|conn| {
            let total: i64 =
                conn.query_row("SELECT COUNT(*) FROM local_pending_sends;", [], |r| {
                    r.get(0)
                })?;
            assert_eq!(total, 1);
            let mut fk = conn.prepare("PRAGMA foreign_key_check;")?;
            assert_eq!(fk.query_map([], |_| Ok(()))?.count(), 0);
            Ok(())
        })
        .unwrap();
}

#[test]
fn local_migration_field_level_readbacks_and_sentinels() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);
    let rid = uid(1, 1);
    let avatar_pk = [0xABu8; 32];

    let mut w = LocalMigrationWriter::create(&paths, 1_000.0).unwrap();
    w.ingest_devices_batch(&[device_row(uid(1, 10), rid, vec![0x11; 32])], &cancel)
        .unwrap();
    w.ingest_contact_avatars_batch(
        &[ContactAvatarMigrationRow {
            public_key_hex: encode_hex_upper(&avatar_pk),
            image_data: b"PNGDATA".to_vec(),
            updated_at: 42.5,
        }],
        &cancel,
    )
    .unwrap();

    let mut c_empty_fw = contact_row(uid(2, 1), rid, avatar_pk.to_vec());
    c_empty_fw.out_path_length = -1;
    c_empty_fw.is_my_node = true;
    c_empty_fw.my_node_firmware_version = Some(String::new());

    let mut c_none_fw = contact_row(uid(2, 2), rid, vec![0xCD; 32]);
    c_none_fw.out_path_length = 3;
    c_none_fw.is_my_node = false;
    c_none_fw.my_node_firmware_version = None;
    w.ingest_contacts_batch(&[c_empty_fw, c_none_fw], &cancel)
        .unwrap();

    let mut ch_muted = channel_row(uid(6, 1), rid, 1);
    ch_muted.notification_level = -1;
    ch_muted.legacy_is_muted = Some(true);

    let mut ch_unmuted = channel_row(uid(6, 2), rid, 2);
    ch_unmuted.secret = vec![0xBB; 16];
    ch_unmuted.notification_level = -1;
    ch_unmuted.legacy_is_muted = Some(false);
    w.ingest_channels_batch(&[ch_muted, ch_unmuted], &cancel)
        .unwrap();

    let mut s_muted = session_row(uid(7, 1), rid, vec![0x61; 32]);
    s_muted.notification_level = -1;
    s_muted.legacy_is_muted = Some(true);

    let mut s_unmuted = session_row(uid(7, 2), rid, vec![0x62; 32]);
    s_unmuted.notification_level = -1;
    s_unmuted.legacy_is_muted = None;
    w.ingest_remote_node_sessions_batch(&[s_muted, s_unmuted], &cancel)
        .unwrap();

    let mut msgs = Vec::new();
    for (idx, raw_rt) in [-1i64, 0, 1, 2, 3, 4].into_iter().enumerate() {
        let mut m = message_row(uid(3, idx as u16 + 1), rid, Some(uid(2, 1)));
        m.channel_index = None;
        m.route_type_raw_value = raw_rt;
        m.text = format!("m{idx}");
        if idx == 0 {
            m.link_preview_image_data = Some(b"HERO_IMG".to_vec());
            m.link_preview_icon_data = Some(b"FAV_ICO".to_vec());
        } else {
            m.link_preview_image_data = None;
            m.link_preview_icon_data = None;
        }
        msgs.push(m);
    }
    w.ingest_messages_batch(&msgs, &cancel).unwrap();

    let mut dn = discovered_node_row(uid(10, 3), rid, vec![0x71; 32]);
    dn.out_path_length = -1;
    w.ingest_discovered_nodes_batch(&[dn], &cancel).unwrap();

    w.finalize("fp-sentinels", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let canon_rid = derive_radio_id(&[0x11; 32]);
    let canon_c1 = derive_contact_id(&canon_rid, &avatar_pk);
    let canon_c2 = derive_contact_id(&canon_rid, &[0xCD; 32]);
    let canon_ch1 = derive_channel_id(&canon_rid, &[0xAA; 16]);
    let canon_ch2 = derive_channel_id(&canon_rid, &[0xBB; 16]);
    let canon_r1 = derive_room_membership_id(&canon_rid, &[0x61; 32]);
    let canon_r2 = derive_room_membership_id(&canon_rid, &[0x62; 32]);
    let canon_dn = derive_discovered_node_id(&canon_rid, &[0x71; 32]);
    let msg_routes: Vec<(String, Option<i64>)> = store
        .with_read(|conn| {
            let mut stmt = conn.prepare(
                "SELECT text, route_type_raw_value FROM messages ORDER BY created_at_ms ASC, text ASC;",
            )?;
            let rows = stmt
                .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
                .collect::<Result<Vec<_>, _>>()?;
            Ok(rows)
        })
        .unwrap();
    assert_eq!(msg_routes.len(), 6);
    let migrated_lp = store
        .fetch_link_preview("https://example.com")
        .unwrap()
        .expect("migrated inline preview in link_preview_data");
    assert_eq!(migrated_lp.image_data.as_deref(), Some(&b"HERO_IMG"[..]));
    assert_eq!(migrated_lp.icon_data.as_deref(), Some(&b"FAV_ICO"[..]));

    store
        .with_read(|conn| {
            for (idx, expected) in [None, Some(0i64), Some(1), Some(2), Some(3), None]
                .into_iter()
                .enumerate()
            {
                let got: Option<i64> = conn.query_row(
                    "SELECT route_type_raw_value FROM messages WHERE text = ?1;",
                    [format!("m{idx}")],
                    |r| r.get(0),
                )?;
                assert_eq!(got, expected, "msg idx {idx}");
            }
            let (av_pk, av_sha, av_data, av_ts_ms): (Vec<u8>, Vec<u8>, Vec<u8>, i64) = conn
                .query_row(
                    "SELECT public_key, image_sha256, image_data, updated_at_ms FROM contact_avatars WHERE public_key = ?1;",
                    [&avatar_pk[..]],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
                )?;
            assert_eq!(av_pk, avatar_pk);
            assert_eq!(av_sha.as_slice(), &Sha256::digest(b"PNGDATA")[..]);
            assert_eq!(av_data, b"PNGDATA");
            assert_eq!(av_ts_ms, 42_500);

            assert_eq!(
                conn.query_row::<(i64, Option<String>), _, _>(
                    "SELECT out_path_length, my_node_firmware_version FROM contacts WHERE id = ?1;",
                    [&canon_c1[..]],
                    |r| Ok((r.get(0)?, r.get(1)?))
                )?,
                (255, Some(String::new()))
            );
            assert_eq!(
                conn.query_row::<(i64, Option<String>), _, _>(
                    "SELECT out_path_length, my_node_firmware_version FROM contacts WHERE id = ?1;",
                    [&canon_c2[..]],
                    |r| Ok((r.get(0)?, r.get(1)?))
                )?,
                (3, None)
            );
            assert_eq!(
                conn.query_row::<(i64, i64), _, _>(
                    "SELECT out_path_length, last_heard_ms FROM local_discovered_nodes WHERE id = ?1;",
                    [&canon_dn[..]],
                    |r| Ok((r.get(0)?, r.get(1)?))
                )?,
                (255, 700_000)
            );

            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT notification_level FROM channels WHERE id = ?1;",
                    [&canon_ch1[..]],
                    |r| r.get(0)
                )?,
                0
            );
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT notification_level FROM channels WHERE id = ?1;",
                    [&canon_ch2[..]],
                    |r| r.get(0)
                )?,
                2
            );
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT notification_level FROM room_memberships WHERE id = ?1;",
                    [&canon_r1[..]],
                    |r| r.get(0)
                )?,
                0
            );
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT notification_level FROM room_memberships WHERE id = ?1;",
                    [&canon_r2[..]],
                    |r| r.get(0)
                )?,
                2
            );
            Ok(())
        })
        .unwrap();
}

#[test]
fn ingest_message_repeats_preserves_outgoing_identical_path_no_rx_and_dedups_incoming() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);
    let rid = uid(70, 1);
    let out_mid = uid(71, 1);
    let inc_mid = uid(71, 2);

    let mut w = LocalMigrationWriter::create(&paths, 1_700_000_000.0).unwrap();
    w.ingest_devices_batch(&[device_row(uid(70, 2), rid, vec![0x70; 32])], &cancel)
        .unwrap();
    w.ingest_channels_batch(&[channel_row(uid(70, 6), rid, 0)], &cancel)
        .unwrap();
    let mut out_msg = message_row(out_mid, rid, None);
    out_msg.direction_raw_value = 1;
    out_msg.heard_repeats = 2;
    let mut inc_msg = message_row(inc_mid, rid, None);
    inc_msg.direction_raw_value = 0;
    inc_msg.heard_repeats = 1;
    w.ingest_messages_batch(&[out_msg, inc_msg], &cancel)
        .unwrap();

    let mk_rep = |id, mid, at| mc1_store::migration::MessageRepeatMigrationRow {
        id,
        message_id: mid,
        received_at: at,
        path_nodes: vec![0xAA, 0xBB],
        path_length: 2,
        snr: Some(4.0),
        rssi: Some(-70),
        rx_log_entry_id: None,
    };
    w.ingest_message_repeats_batch(
        &[
            mk_rep(uid(72, 1), out_mid, 100.5),
            mk_rep(uid(72, 2), out_mid, 101.0),
            mk_rep(uid(72, 3), inc_mid, 101.5),
            mk_rep(uid(72, 4), inc_mid, 102.0),
        ],
        &cancel,
    )
    .unwrap();
    w.finalize("fp-repeats", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let canon_rid = derive_radio_id(&[0x70; 32]);
    let canon_ch = derive_channel_id(&canon_rid, &[0xAA; 16]);
    let ch_msgs = store
        .fetch_channel_message_window(canon_rid, canon_ch, None, 10)
        .unwrap()
        .messages;
    let canon_out_mid = ch_msgs.iter().find(|m| m.direction == 1).unwrap().id;
    let canon_inc_mid = ch_msgs.iter().find(|m| m.direction == 0).unwrap().id;
    assert_eq!(
        store.fetch_message_repeats(canon_out_mid).unwrap().len(),
        2,
        "outgoing message must preserve multiple identical-path repeats with rx_log_entry_id = None"
    );
    assert_eq!(
        store.fetch_message_repeats(canon_inc_mid).unwrap().len(),
        1,
        "incoming message must deduplicate identical-path repeats with rx_log_entry_id = None"
    );
}

#[test]
fn duplicate_device_key_and_orphan_radio_children_finalize_without_fk_violation() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);

    let shared_pk = vec![0x81; 32];
    let rid_old = uid(80, 1);
    let rid_new = uid(80, 2);
    let rid_orphan = uid(80, 3);
    let shared_dev_id = uid(80, 10);
    let rid_dev_old = uid(80, 4);

    let mut w = LocalMigrationWriter::create(&paths, 1_700_000_000.0).unwrap();
    let mut d_old = device_row(uid(80, 11), rid_old, shared_pk.clone());
    d_old.is_active = false;
    d_old.connection_methods.clear();
    let d_new = device_row(uid(80, 12), rid_new, shared_pk.clone());
    let mut d_dev_old = device_row(shared_dev_id, rid_dev_old, vec![0x82; 32]);
    d_dev_old.is_active = false;
    d_dev_old.connection_methods[0] =
        mc1_store::backup::wire_v1_v2::WireConnectionMethodV1V2::Bluetooth {
            display_name: Some("BLE-2".to_owned()),
            peripheral_uuid: uid(1, 91),
        };
    let mut d_dev_new = device_row(shared_dev_id, rid_dev_old, vec![0x83; 32]);
    d_dev_new.is_active = false;
    d_dev_new.connection_methods[0] =
        mc1_store::backup::wire_v1_v2::WireConnectionMethodV1V2::Bluetooth {
            display_name: Some("BLE-2".to_owned()),
            peripheral_uuid: uid(1, 91),
        };
    w.ingest_devices_batch(&[d_old, d_new, d_dev_old, d_dev_new], &cancel)
        .unwrap();

    let mut ch_old = channel_row(uid(81, 2), rid_old, 0);
    let mut padded_secret = vec![0u8; 32];
    padded_secret[..16].copy_from_slice(&[0x55; 16]);
    ch_old.secret = padded_secret;
    let ch_new = channel_row(uid(81, 1), rid_new, 0);
    let ch_orphan = channel_row(uid(81, 3), rid_orphan, 0);
    w.ingest_channels_batch(&[ch_new, ch_old, ch_orphan], &cancel)
        .unwrap();

    w.ingest_contacts_batch(
        &[
            contact_row(uid(82, 1), rid_new, vec![0x91; 32]),
            contact_row(uid(82, 2), rid_old, vec![0x91; 32]),
            contact_row(uid(82, 3), rid_orphan, vec![0x92; 32]),
        ],
        &cancel,
    )
    .unwrap();

    let m_valid = uid(83, 1);
    let m_old = uid(83, 2);
    let m_orphan = uid(83, 3);
    w.ingest_messages_batch(
        &[
            message_row(m_valid, rid_new, Some(uid(82, 1))),
            message_row(m_old, rid_old, Some(uid(82, 2))),
            message_row(m_orphan, rid_orphan, Some(uid(82, 3))),
        ],
        &cancel,
    )
    .unwrap();
    let mut rep_valid = repeat_row(uid(84, 1), m_valid);
    rep_valid.rx_log_entry_id = Some(uid(11, 1));
    let mut rep_old = repeat_row(uid(84, 2), m_old);
    rep_old.rx_log_entry_id = Some(uid(11, 2));
    let mut rep_orphan = repeat_row(uid(84, 3), m_orphan);
    rep_orphan.rx_log_entry_id = Some(uid(11, 3));
    w.ingest_message_repeats_batch(&[rep_valid, rep_old, rep_orphan], &cancel)
        .unwrap();
    w.ingest_reactions_batch(
        &[
            reaction_row(uid(85, 1), m_valid, rid_new),
            reaction_row(uid(85, 2), m_old, rid_old),
            reaction_row(uid(85, 3), m_orphan, rid_orphan),
        ],
        &cancel,
    )
    .unwrap();

    let s_valid = uid(86, 1);
    let s_old = uid(86, 2);
    let s_orphan = uid(86, 3);
    w.ingest_remote_node_sessions_batch(
        &[
            session_row(s_valid, rid_new, vec![0xA1; 32]),
            session_row(s_old, rid_old, vec![0xA1; 32]),
            session_row(s_orphan, rid_orphan, vec![0xA2; 32]),
        ],
        &cancel,
    )
    .unwrap();
    w.ingest_room_messages_batch(
        &[
            room_msg_row(uid(87, 1), s_valid),
            room_msg_row(uid(87, 2), s_old),
            room_msg_row(uid(87, 3), s_orphan),
        ],
        &cancel,
    )
    .unwrap();

    let tp_valid = uid(88, 1);
    let tp_old = uid(88, 2);
    w.ingest_saved_trace_paths_batch(
        &[
            trace_path_row(tp_valid, rid_new),
            trace_path_row(tp_old, rid_old),
        ],
        &cancel,
    )
    .unwrap();
    w.ingest_trace_path_runs_batch(
        &[
            trace_run_row(uid(88, 10), Some(tp_valid)),
            trace_run_row(uid(88, 11), Some(tp_old)),
        ],
        &cancel,
    )
    .unwrap();

    w.ingest_blocked_channel_senders_batch(
        &[
            blocked_sender_row(uid(89, 1), rid_old),
            blocked_sender_row(uid(89, 2), rid_orphan),
        ],
        &cancel,
    )
    .unwrap();
    w.ingest_discovered_nodes_batch(
        &[
            discovered_node_row(uid(89, 3), rid_old, vec![0xB1; 32]),
            discovered_node_row(uid(89, 4), rid_orphan, vec![0xB2; 32]),
        ],
        &cancel,
    )
    .unwrap();
    w.ingest_pending_sends_batch(
        &[
            pending_send_row(uid(89, 7), rid_new, m_valid),
            pending_send_row(uid(89, 8), rid_old, m_old),
        ],
        &cancel,
    )
    .unwrap();
    w.ingest_node_status_snapshots_batch(
        &[
            snapshot_row(uid(89, 11), Some(rid_new)),
            snapshot_row(uid(89, 12), Some(rid_old)),
            snapshot_row(uid(89, 13), Some(rid_orphan)),
            snapshot_row(uid(89, 14), None),
        ],
        &cancel,
    )
    .unwrap();

    w.finalize("fp-dup-device-and-orphans", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let canon_pk_rid = derive_radio_id(&shared_pk);
    let canon_dev_new = derive_radio_id(&[0x83; 32]);
    let devices = store.fetch_devices().unwrap();
    assert_eq!(devices.len(), 3);
    let kept_pk_dev = devices.iter().find(|d| d.radio_id == canon_pk_rid).unwrap();
    assert_eq!(kept_pk_dev.pairing_state, PairingState::Paired);
    assert_eq!(
        kept_pk_dev.bluetooth_address(),
        Some(BluetoothAddress::CoreBluetoothUuid(uid(1, 90)))
    );
    let kept_dev_id = devices
        .iter()
        .find(|d| d.radio_id == canon_dev_new)
        .unwrap();
    assert_eq!(kept_dev_id.public_key, vec![0x83; 32]);

    let chs = store.fetch_channels(canon_pk_rid).unwrap();
    assert_eq!(chs.len(), 2);
    assert!(chs.iter().any(|c| c.secret == [0x55; 16]));
    assert!(chs.iter().any(|c| c.secret == [0xAA; 16]));

    store
        .with_read(|conn| {
            let mut fk = conn.prepare("PRAGMA foreign_key_check;")?;
            assert_eq!(fk.query_map([], |_| Ok(()))?.count(), 0);
            for (table, expected) in [
                ("radios", 3i64),
                ("local_radio_state", 3),
                ("local_radio_ble_endpoints", 2),
                ("radio_wifi_endpoints", 3),
                ("radio_regions", 3),
                ("contacts", 1),
                ("channels", 2),
                ("radio_channel_slots", 1),
                ("messages", 2),
                ("local_link_preview_data", 1),
                ("message_repeats", 2),
                ("reactions", 2),
                ("room_memberships", 1),
                ("remote_admin_targets", 1),
                ("local_room_sync_cursors", 1),
                ("room_messages", 1),
                ("saved_trace_paths", 1),
                ("trace_path_runs", 2),
                ("blocked_channel_senders", 1),
                ("local_discovered_nodes", 1),
                ("local_pending_sends", 2),
                ("local_node_status_snapshots", 12),
            ] {
                let cnt: i64 =
                    conn.query_row(&format!("SELECT COUNT(*) FROM {table};"), [], |r| r.get(0))?;
                assert_eq!(cnt, expected, "table {table}");
            }
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT COUNT(*) FROM message_repeats WHERE rx_log_entry_id IS NULL;",
                    [],
                    |r| r.get(0)
                )?,
                2
            );
            Ok(())
        })
        .unwrap();
}

#[test]
fn ingest_pending_sends_skips_missing_attempt_count_and_colliding_device_preserves_existing_radio_pk()
 {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);

    let shared_pk = vec![0xD1; 32];
    let rid_old = uid(91, 1);
    let rid_new = uid(91, 2);
    let mut w = LocalMigrationWriter::create(&paths, 1_700_000_000.0).unwrap();

    w.ingest_devices_batch(
        &[device_row(uid(91, 10), rid_old, shared_pk.clone())],
        &cancel,
    )
    .unwrap();
    let old_contact = uid(91, 20);
    let old_msg = uid(91, 30);
    w.ingest_contacts_batch(
        &[contact_row(old_contact, rid_old, vec![0xD2; 32])],
        &cancel,
    )
    .unwrap();
    w.ingest_channels_batch(&[channel_row(uid(91, 6), rid_old, 0)], &cancel)
        .unwrap();
    w.ingest_messages_batch(&[message_row(old_msg, rid_old, Some(old_contact))], &cancel)
        .unwrap();
    let mut ps_old = pending_send_row(uid(91, 40), rid_old, old_msg);
    ps_old.sequence = 1;
    w.ingest_pending_sends_batch(&[ps_old], &cancel).unwrap();

    let mut d_colliding = device_row(uid(91, 11), rid_new, shared_pk);
    d_colliding.node_name = "UpdatedRadioName".to_owned();
    w.ingest_devices_batch(&[d_colliding], &cancel).unwrap();

    let new_contact = uid(91, 21);
    let new_msg = uid(91, 31);
    w.ingest_contacts_batch(
        &[contact_row(new_contact, rid_new, vec![0xD3; 32])],
        &cancel,
    )
    .unwrap();
    w.ingest_messages_batch(&[message_row(new_msg, rid_new, Some(new_contact))], &cancel)
        .unwrap();

    let mut ps_legacy_none = pending_send_row(uid(91, 41), rid_old, old_msg);
    ps_legacy_none.attempt_count = None;
    let mut ps_valid_minimal = pending_send_row(uid(91, 42), rid_old, old_msg);
    ps_valid_minimal.sequence = 2;
    ps_valid_minimal.attempt_count = Some(0);
    ps_valid_minimal.local_node_name = None;
    ps_valid_minimal.ack_codes = None;
    ps_valid_minimal.ack_sent_at = None;
    ps_valid_minimal.ack_deadline = None;
    let ps_dangling_new = pending_send_row(uid(91, 43), rid_new, new_msg);
    assert_eq!(
        w.ingest_pending_sends_batch(
            &[ps_legacy_none, ps_valid_minimal, ps_dangling_new],
            &cancel
        )
        .unwrap(),
        2
    );

    w.finalize("fp-migration-defaults", &cancel).unwrap();
    let store = SqliteStore::open(paths).unwrap();
    let canon_rid = derive_radio_id(&[0xD1; 32]);
    let canon_ch = derive_channel_id(&canon_rid, &[0xAA; 16]);
    let canon_old_msg = store
        .fetch_channel_message_window(canon_rid, canon_ch, None, 10)
        .unwrap()
        .messages[0]
        .id;
    let kept = store.fetch_device_by_radio_id(canon_rid).unwrap().unwrap();
    assert_eq!(kept.node_name, "UpdatedRadioName");
    assert_eq!(kept.radio_id, canon_rid);
    assert_eq!(kept.pairing_state, PairingState::Paired);
    assert_eq!(
        kept.bluetooth_address(),
        Some(BluetoothAddress::CoreBluetoothUuid(uid(1, 90)))
    );
    assert!(store.fetch_device_by_radio_id(rid_new).unwrap().is_none());
    assert!(store.fetch_pending_sends(rid_new).unwrap().is_empty());

    let sends = store.fetch_pending_sends(canon_rid).unwrap();
    assert_eq!(sends.len(), 2);
    assert_eq!(sends[0].id, uid(91, 40));
    assert_eq!(sends[0].target.message_id(), Some(canon_old_msg));
    assert!(!sends[0].is_transmitted);
    assert_eq!(sends[0].enqueued_at_ms, 920_000);
    assert_eq!(sends[0].ack_sent_at_ms, Some(921_000));
    assert_eq!(sends[0].ack_deadline_ms, Some(951_000));
    assert_eq!(sends[1].id, uid(91, 42));
    assert_eq!(sends[1].target.message_id(), Some(canon_old_msg));
    assert!(!sends[1].is_transmitted);
    assert_eq!(sends[1].attempt_count, Some(0));
    assert_eq!(sends[1].local_node_name, None);
    assert_eq!(sends[1].ack_codes, None);
    assert_eq!(sends[1].ack_sent_at_ms, None);
    assert_eq!(sends[1].ack_deadline_ms, None);
}

#[test]
fn swift_json_base64_uuid_strings_omitted_optionals_and_legacy_byte_arrays_roundtrip() {
    use base64::Engine as _;
    use base64::engine::general_purpose::STANDARD as B64;
    use mc1_store::migration::{
        BlockedChannelSenderMigrationRow, ChannelMigrationRow, ContactAvatarMigrationRow,
        ContactMigrationRow, DeviceMigrationRow, DiscoveredNodeMigrationRow,
        LinkPreviewDataMigrationRow, MessageMigrationRow, MessageRepeatMigrationRow,
        NodeStatusSnapshotMigrationRow, PendingSendMigrationRow, ReactionMigrationRow,
        RemoteNodeSessionMigrationRow, RoomMessageMigrationRow, SavedTracePathMigrationRow,
        TracePathRunMigrationRow,
    };

    fn roundtrip_omitting<T: serde::Serialize + serde::de::DeserializeOwned>(
        row: &T,
        omit: &[&str],
        patch: impl FnOnce(&mut serde_json::Map<String, Value>),
    ) -> T {
        let mut v = serde_json::to_value(row).unwrap();
        let obj = v.as_object_mut().unwrap();
        for &k in omit {
            obj.remove(k);
        }
        patch(obj);
        serde_json::from_value(v).unwrap()
    }

    let (dev_id, rid, cid, mid, sid, tpid) = (
        uid(1, 1),
        uid(1, 2),
        uid(2, 1),
        uid(3, 1),
        uid(7, 1),
        uid(9, 1),
    );
    let mut base_dev = device_row(dev_id, rid, vec![0x11; 32]);
    base_dev.tx_power = -3;
    let dev: DeviceMigrationRow = roundtrip_omitting(&base_dev, &[], |o| {
        assert!(o["public_key"].is_string() && o["id"].is_string());
        assert!(o["connection_methods"][0]["bluetooth"]["peripheralUUID"].is_string());
        o.insert(
            "radio_id".into(),
            Value::String(encode_hex_upper(&rid).to_lowercase()),
        );
    });
    let av: ContactAvatarMigrationRow = roundtrip_omitting(
        &ContactAvatarMigrationRow {
            public_key_hex: encode_hex_upper(&[0x22; 32]),
            image_data: b"AVATAR_PNG".to_vec(),
            updated_at: 1_700_000_010.0,
        },
        &[],
        |o| assert!(o["image_data"].is_string()),
    );
    let contact: ContactMigrationRow = roundtrip_omitting(
        &contact_row(cid, rid, vec![0x22; 32]),
        &["avatar_image_data"],
        |o| {
            o.insert("id".into(), Value::Array(cid.map(Value::from).to_vec()));
        },
    );
    assert_eq!(contact.avatar_image_data, None);
    let ch: ChannelMigrationRow = roundtrip_omitting(&channel_row(uid(6, 1), rid, 0), &[], |_| {});
    let mut base_msg = message_row(mid, rid, Some(cid));
    base_msg.channel_index = None;
    base_msg.direction_raw_value = 1;
    base_msg.deduplication_key = None;
    let msg: MessageMigrationRow = roundtrip_omitting(
        &base_msg,
        &[
            "reply_to_id",
            "link_preview_icon_data",
            "sender_key_prefix",
            "reaction_target_message_id",
            "deduplication_key",
        ],
        |o| {
            o.insert(
                "link_preview_image_data".into(),
                Value::String(B64.encode(b"PREVIEW_IMG")),
            );
        },
    );
    assert_eq!(msg.link_preview_icon_data, None);
    let rep: MessageRepeatMigrationRow =
        roundtrip_omitting(&repeat_row(uid(4, 1), mid), &["rx_log_entry_id"], |_| {});
    assert_eq!(rep.rx_log_entry_id, None);
    let rx: ReactionMigrationRow =
        roundtrip_omitting(&reaction_row(uid(5, 1), mid, rid), &["contact_id"], |_| {});
    assert_eq!(rx.contact_id, None);
    let sess: RemoteNodeSessionMigrationRow =
        roundtrip_omitting(&session_row(sid, rid, vec![0x33; 32]), &[], |_| {});
    let rmsg: RoomMessageMigrationRow =
        roundtrip_omitting(&room_msg_row(uid(8, 1), sid), &[], |_| {});
    let tp: SavedTracePathMigrationRow =
        roundtrip_omitting(&trace_path_row(tpid, rid), &[], |_| {});
    let tr: TracePathRunMigrationRow =
        roundtrip_omitting(&trace_run_row(uid(10, 1), Some(tpid)), &[], |_| {});
    let bs: BlockedChannelSenderMigrationRow =
        roundtrip_omitting(&blocked_sender_row(uid(11, 1), rid), &[], |_| {});
    let snap: NodeStatusSnapshotMigrationRow = roundtrip_omitting(
        &snapshot_row(uid(12, 1), Some(rid)),
        &["self_radio_id"],
        |o| {
            assert!(o["neighbor_snapshots"][0]["publicKeyPrefix"].is_string());
            assert_eq!(o["telemetry_entries"][0]["type"], "Voltage");
        },
    );
    assert_eq!(snap.self_radio_id, None);
    let disc: DiscoveredNodeMigrationRow = roundtrip_omitting(
        &discovered_node_row(uid(13, 1), rid, vec![0x44; 32]),
        &[],
        |_| {},
    );
    let lp: LinkPreviewDataMigrationRow = roundtrip_omitting(
        &link_preview_row("https://meshcore.one"),
        &["icon_data"],
        |_| {},
    );
    assert_eq!(lp.icon_data, None);
    let ps_none: PendingSendMigrationRow = roundtrip_omitting(
        &pending_send_row(uid(16, 2), rid, mid),
        &["contact_id", "ack_codes"],
        |_| {},
    );
    assert_eq!((ps_none.contact_id, ps_none.ack_codes), (None, None));
    let ps: PendingSendMigrationRow =
        roundtrip_omitting(&pending_send_row(uid(16, 1), rid, mid), &[], |o| {
            o.insert(
                "ack_codes".into(),
                serde_json::json!([B64.encode([1, 2, 3, 4]), [5, 6, 7, 8]]),
            );
        });

    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);
    let mut w = LocalMigrationWriter::create(&paths, 1_700_000_200.0).unwrap();
    w.ingest_devices_batch(&[dev], &cancel).unwrap();
    w.ingest_contact_avatars_batch(&[av], &cancel).unwrap();
    w.ingest_contacts_batch(&[contact], &cancel).unwrap();
    w.ingest_channels_batch(&[ch], &cancel).unwrap();
    w.ingest_messages_batch(&[msg], &cancel).unwrap();
    w.ingest_message_repeats_batch(&[rep], &cancel).unwrap();
    w.ingest_reactions_batch(&[rx], &cancel).unwrap();
    w.ingest_remote_node_sessions_batch(&[sess], &cancel)
        .unwrap();
    w.ingest_room_messages_batch(&[rmsg], &cancel).unwrap();
    w.ingest_saved_trace_paths_batch(&[tp], &cancel).unwrap();
    w.ingest_trace_path_runs_batch(&[tr], &cancel).unwrap();
    w.ingest_blocked_channel_senders_batch(&[bs], &cancel)
        .unwrap();
    w.ingest_node_status_snapshots_batch(&[snap], &cancel)
        .unwrap();
    w.ingest_discovered_nodes_batch(&[disc], &cancel).unwrap();
    w.ingest_link_preview_data_batch(&[lp], &cancel).unwrap();
    w.ingest_pending_sends_batch(&[ps], &cancel).unwrap();
    w.finalize("fp-swift-wire", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let canon_rid = derive_radio_id(&[0x11; 32]);
    let got_dev = store.fetch_device_by_radio_id(canon_rid).unwrap().unwrap();
    assert_eq!(
        (got_dev.tx_power, got_dev.public_key.as_slice()),
        (-3, &[0x11u8; 32][..])
    );
    let canon_cid = derive_contact_id(&canon_rid, &[0x22; 32]);
    let got_msg = &store
        .fetch_dm_message_window(canon_rid, canon_cid, None, 10)
        .unwrap()
        .messages[0];
    assert_eq!(
        got_msg.deduplication_key,
        Some(mc1_store::codec::uuid_v5::outgoing_message_dedup_key(
            &canon_cid, 100_000, &mid
        ))
    );
    let migrated_lp = store
        .fetch_link_preview("https://example.com")
        .unwrap()
        .expect("inline message preview migrated into link_preview_data");
    assert_eq!(migrated_lp.image_data.as_deref(), Some(&b"PREVIEW_IMG"[..]));
    assert_eq!(migrated_lp.icon_data, None);
    assert_eq!(
        store.fetch_pending_sends(canon_rid).unwrap()[0].ack_codes,
        Some(vec![vec![1, 2, 3, 4], vec![5, 6, 7, 8]])
    );
    let got_lp = store
        .fetch_link_preview("https://meshcore.one")
        .unwrap()
        .unwrap();
    assert_eq!(
        (
            got_lp.image_data.as_deref(),
            got_lp.icon_data,
            got_lp.fetched_at_ms
        ),
        (Some(&b"HERO"[..]), None, 910_000)
    );
}

#[test]
fn migration_clears_stale_favorite_flag_and_filters_malformed_pending_send_ack_codes() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);

    let (dev_id, rid) = (uid(1, 50), uid(1, 51));
    let (cid_unfav, cid_fav) = (uid(2, 50), uid(2, 51));
    let (mid_mixed, mid_all_bad) = (uid(3, 50), uid(3, 51));
    let (ps_mixed_id, ps_all_bad_id) = (uid(16, 50), uid(16, 51));

    let mut c_unfav = contact_row(cid_unfav, rid, vec![0x61; 32]);
    c_unfav.is_favorite = false;
    c_unfav.flags = 0x11;

    let mut c_fav = contact_row(cid_fav, rid, vec![0x62; 32]);
    c_fav.is_favorite = true;
    c_fav.flags = 0x10;

    let mut ps_mixed = pending_send_row(ps_mixed_id, rid, mid_mixed);
    ps_mixed.sequence = 1;
    ps_mixed.ack_codes = Some(vec![
        vec![1, 2],
        vec![0xAA, 0xBB, 0xCC, 0xDD],
        vec![9; 8],
        vec![],
    ]);

    let mut ps_all_bad = pending_send_row(ps_all_bad_id, rid, mid_all_bad);
    ps_all_bad.sequence = 2;
    ps_all_bad.ack_codes = Some(vec![vec![1, 2, 3]]);

    let mut w = LocalMigrationWriter::create(&paths, 1_700_000_300.0).unwrap();
    w.ingest_devices_batch(&[device_row(dev_id, rid, vec![0x51; 32])], &cancel)
        .unwrap();
    w.ingest_contacts_batch(&[c_unfav, c_fav], &cancel).unwrap();
    w.ingest_channels_batch(&[channel_row(uid(6, 50), rid, 0)], &cancel)
        .unwrap();
    w.ingest_messages_batch(
        &[
            message_row(mid_mixed, rid, Some(cid_unfav)),
            message_row(mid_all_bad, rid, Some(cid_fav)),
        ],
        &cancel,
    )
    .unwrap();
    w.ingest_pending_sends_batch(&[ps_mixed, ps_all_bad], &cancel)
        .unwrap();
    w.finalize("fp-fav-and-ack-filter", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let canon_rid = derive_radio_id(&[0x51; 32]);
    let canon_unfav = derive_contact_id(&canon_rid, &[0x61; 32]);
    let canon_fav = derive_contact_id(&canon_rid, &[0x62; 32]);

    let got_unfav = store
        .fetch_contact_without_avatar_by_id(canon_unfav)
        .unwrap()
        .unwrap();
    assert_eq!((got_unfav.flags, got_unfav.is_favorite), (0x10, false));

    let got_fav = store
        .fetch_contact_without_avatar_by_id(canon_fav)
        .unwrap()
        .unwrap();
    assert_eq!((got_fav.flags, got_fav.is_favorite), (0x11, true));

    let sends = store.fetch_pending_sends(canon_rid).unwrap();
    assert_eq!(sends.len(), 2);
    assert_eq!(sends[0].id, ps_mixed_id);
    assert_eq!(sends[0].ack_codes, Some(vec![vec![0xAA, 0xBB, 0xCC, 0xDD]]));
    assert_eq!(sends[1].id, ps_all_bad_id);
    assert_eq!(sends[1].ack_codes, None);
}

#[test]
fn migration_preserves_end_snr_and_leaves_outgoing_dedup_key_null() {
    use mc1_store::backup::dto::MessageDto;
    use mc1_store::migration::TracePathRunMigrationRow;
    use mc1_store::store::messages::{
        ChannelMessageSaveOutcome, MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING,
    };
    const LEGACY_STATUS_SENT: i64 = 2;
    const LEGACY_STATUS_DELIVERED: i64 = 3;

    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);

    let (dev_id, rid, cid, tpid) = (uid(1, 70), uid(1, 71), uid(2, 70), uid(9, 70));
    let (run_some_id, run_none_id, run_legacy_id) = (uid(9, 71), uid(9, 72), uid(9, 73));
    let (dm_out_id, ch_out_id, ch_in_id, ch_in_next_id) =
        (uid(3, 70), uid(3, 71), uid(3, 72), uid(3, 73));

    let mut run_some = trace_run_row(run_some_id, Some(tpid));
    run_some.date = 410.0;
    run_some.end_snr = Some(-4.25);

    let mut run_none = trace_run_row(run_none_id, Some(tpid));
    run_none.date = 411.0;
    run_none.end_snr = None;

    let legacy_json = serde_json::json!({
        "id": encode_hex_upper(&run_legacy_id),
        "saved_path_id": encode_hex_upper(&tpid),
        "date": 412.0,
        "success": true,
        "round_trip_ms": 90,
        "hops_snr": [2.0]
    });
    let mut legacy_obj = legacy_json.as_object().unwrap().clone();
    legacy_obj.insert(
        "id".into(),
        Value::Array(run_legacy_id.map(Value::from).to_vec()),
    );
    legacy_obj.insert(
        "saved_path_id".into(),
        Value::Array(tpid.map(Value::from).to_vec()),
    );
    let run_legacy: TracePathRunMigrationRow =
        serde_json::from_value(Value::Object(legacy_obj)).unwrap();
    assert_eq!(run_legacy.end_snr, None);

    let mut dm_out = message_row(dm_out_id, rid, Some(cid));
    dm_out.channel_index = None;
    dm_out.direction_raw_value = MESSAGE_DIRECTION_OUTGOING;
    dm_out.status_raw_value = LEGACY_STATUS_SENT;
    dm_out.deduplication_key = None;

    let mut ch_out = message_row(ch_out_id, rid, None);
    ch_out.channel_index = Some(0);
    ch_out.direction_raw_value = MESSAGE_DIRECTION_OUTGOING;
    ch_out.status_raw_value = LEGACY_STATUS_SENT;
    ch_out.deduplication_key = None;

    let mut ch_in = message_row(ch_in_id, rid, None);
    ch_in.channel_index = Some(0);
    ch_in.direction_raw_value = MESSAGE_DIRECTION_INCOMING;
    ch_in.status_raw_value = LEGACY_STATUS_DELIVERED;
    ch_in.deduplication_key = None;
    ch_in.text = "alpha".to_owned();
    ch_in.timestamp = 500;

    let mut bad_run = trace_run_row(uid(9, 74), Some(tpid));
    bad_run.end_snr = Some(f64::NAN);

    let mut w = LocalMigrationWriter::create(&paths, 1_700_000_400.0).unwrap();
    w.ingest_devices_batch(&[device_row(dev_id, rid, vec![0x71; 32])], &cancel)
        .unwrap();
    w.ingest_contacts_batch(&[contact_row(cid, rid, vec![0x72; 32])], &cancel)
        .unwrap();
    w.ingest_channels_batch(&[channel_row(uid(6, 70), rid, 0)], &cancel)
        .unwrap();
    w.ingest_saved_trace_paths_batch(&[trace_path_row(tpid, rid)], &cancel)
        .unwrap();
    assert!(matches!(
        w.ingest_trace_path_runs_batch(&[bad_run], &cancel),
        Err(StorageError::NonFiniteFloat { field: "end_snr" })
    ));
    w.ingest_trace_path_runs_batch(&[run_some, run_none, run_legacy], &cancel)
        .unwrap();
    w.ingest_messages_batch(&[dm_out, ch_out, ch_in], &cancel)
        .unwrap();
    w.finalize("fp-b8-end-snr-and-dedup", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let canon_rid = derive_radio_id(&[0x71; 32]);
    let canon_cid = derive_contact_id(&canon_rid, &[0x72; 32]);
    let canon_ch = derive_channel_id(&canon_rid, &[0xAA; 16]);
    let canon_tp = derive_trace_path_id(&canon_rid, &[1, 2], 1);
    let path = store.fetch_saved_trace_path(canon_tp).unwrap().unwrap();
    assert_eq!(path.runs.len(), 3);
    assert_eq!(path.runs[0].id, run_some_id);
    assert_eq!(path.runs[0].run_at_ms, 410_000);
    assert_eq!(path.runs[0].end_snr, Some(-4.25));
    assert_eq!(path.runs[1].id, run_none_id);
    assert_eq!(path.runs[1].run_at_ms, 411_000);
    assert_eq!(path.runs[1].end_snr, None);
    assert_eq!(path.runs[2].id, run_legacy_id);
    assert_eq!(path.runs[2].run_at_ms, 412_000);
    assert_eq!(path.runs[2].end_snr, None);

    let dm_out_got = &store
        .fetch_dm_message_window(canon_rid, canon_cid, None, 10)
        .unwrap()
        .messages[0];
    assert_eq!(
        dm_out_got.deduplication_key,
        Some(mc1_store::codec::uuid_v5::outgoing_message_dedup_key(
            &canon_cid, 100_000, &dm_out_id,
        ))
    );
    let ch_msgs_got = store
        .fetch_channel_message_window(canon_rid, canon_ch, None, 10)
        .unwrap()
        .messages;
    let ch_out_got = ch_msgs_got.iter().find(|m| m.direction == 1).unwrap();
    assert_eq!(
        ch_out_got.deduplication_key,
        Some(mc1_store::codec::uuid_v5::outgoing_message_dedup_key(
            &canon_ch, 100_000, &ch_out_id,
        ))
    );

    let migrated_in = ch_msgs_got.iter().find(|m| m.direction == 0).unwrap();
    let synthesized_key = migrated_in
        .deduplication_key
        .clone()
        .expect("incoming message without dedup key must synthesize one");
    let next_in = MessageDto {
        id: ch_in_next_id,
        deduplication_key: Some("ch-0-next-key".to_owned()),
        text: "beta".to_owned(),
        timestamp: 501,
        created_at_ms: 501_000,
        sort_date_ms: 501_000,
        ..migrated_in.clone()
    };
    assert_eq!(
        store
            .save_received_channel_message(&next_in, false)
            .unwrap(),
        ChannelMessageSaveOutcome::Saved
    );
    let replay_in = MessageDto {
        id: uid(3, 74),
        deduplication_key: Some(synthesized_key),
        ..next_in
    };
    assert_eq!(
        store
            .save_received_channel_message(&replay_in, false)
            .unwrap(),
        ChannelMessageSaveOutcome::Duplicate(migrated_in.id)
    );
}

#[test]
fn golden_dirty_1x_migration_corpus_field_level_readbacks() {
    use mc1_store::store::messages::{MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING};
    const MESSAGE_STATUS_PENDING: i64 = 0;
    const MESSAGE_STATUS_SENT: i64 = 2;
    const MESSAGE_STATUS_DELIVERED: i64 = 3;
    const MESSAGE_STATUS_FAILED: i64 = 4;

    const DISTANT_PAST: f64 = -62_135_769_600.0;
    const DISTANT_PAST_MS: i64 = -62_135_769_600_000;
    const VALID_IM4: &str = r#"im4:S[wr7*}F]C)qzB$geYLC[N;DH"~MdZ4^Vt6D=N7y49>]XBco_wR|x(YYqbUgg4B[^yTy3+T|eLd(wioM?ttPFlwJS,<:BIP#671iF,s/H:SK`ICjcEfRTD5I#i|b&>%uXeKNrp8U~$fCAA"#;
    const VALID_SQ1: &str = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\"";

    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);

    let rid = uid(100, 1);
    let ghost_dup_rid = uid(100, 2);
    let radio_pk = vec![0x99; 32];

    let mut w = LocalMigrationWriter::create(&paths, 1_750_000_000.0).unwrap();

    let mut dev = device_row(uid(100, 10), rid, radio_pk.clone());
    dev.max_channels = 8;
    dev.last_connected = DISTANT_PAST;
    let mut ghost_dup_dev = device_row(uid(100, 11), ghost_dup_rid, radio_pk);
    ghost_dup_dev.max_channels = 8;
    ghost_dup_dev.last_connected = DISTANT_PAST;
    ghost_dup_dev.node_name = "CollapsedGhostRadio".to_owned();
    w.ingest_devices_batch(&[dev, ghost_dup_dev], &cancel)
        .unwrap();

    let cid = uid(101, 1);
    let mut contact = contact_row(cid, rid, vec![0xA1; 32]);
    contact.last_message_date = Some(DISTANT_PAST);
    contact.nickname = None;
    contact.my_node_firmware_version = None;
    w.ingest_contacts_batch(&[contact], &cancel).unwrap();

    let ch_pub_id = uid(102, 0);
    let mut ch_pub = channel_row(ch_pub_id, rid, 0);
    ch_pub.name = "Public".to_owned();
    ch_pub.secret = vec![0u8; 32];
    ch_pub.is_enabled = true;
    ch_pub.unread_count = 4;
    ch_pub.notification_level = -1;
    ch_pub.legacy_is_muted = Some(false);
    ch_pub.region_scope = None;
    ch_pub.flood_scope_mode_raw_value = String::new();
    ch_pub.last_message_date = Some(DISTANT_PAST);

    let ch_dup_a_id = uid(102, 1);
    let mut ch_dup_a = channel_row(ch_dup_a_id, rid, 1);
    ch_dup_a.name = "GhostDupA".to_owned();
    ch_dup_a.secret = vec![0x44; 16];
    ch_dup_a.notification_level = -1;
    ch_dup_a.legacy_is_muted = Some(true);
    ch_dup_a.region_scope = None;
    ch_dup_a.flood_scope_mode_raw_value = "inherit".to_owned();

    let ch_dup_b_id = uid(102, 2);
    let mut ch_dup_b = channel_row(ch_dup_b_id, rid, 2);
    ch_dup_b.name = "GhostDupB".to_owned();
    ch_dup_b.secret = vec![0x44; 16];
    ch_dup_b.notification_level = -1;
    ch_dup_b.legacy_is_muted = None;
    ch_dup_b.region_scope = Some("us-west".to_owned());
    ch_dup_b.flood_scope_mode_raw_value = String::new();

    let ch_empty_id = uid(102, 3);
    let mut ch_empty = channel_row(ch_empty_id, rid, 3);
    ch_empty.name = String::new();
    ch_empty.secret = vec![0u8; 16];
    ch_empty.is_enabled = false;
    ch_empty.unread_count = 0;
    ch_empty.unread_mention_count = 0;
    ch_empty.last_message_date = None;
    ch_empty.region_scope = None;
    ch_empty.flood_scope_mode_raw_value = String::new();

    let ch_overflow_id = uid(102, 12);
    let mut ch_overflow = channel_row(ch_overflow_id, rid, 12);
    ch_overflow.name = "Overflow12".to_owned();
    ch_overflow.secret = vec![0xCC; 16];
    ch_overflow.region_scope = None;
    ch_overflow.flood_scope_mode_raw_value = "allRegions".to_owned();

    w.ingest_channels_batch(
        &[ch_pub, ch_dup_a, ch_dup_b, ch_empty, ch_overflow],
        &cancel,
    )
    .unwrap();

    let orphan_msg_id = uid(103, 1);
    let mut orphan_msg = message_row(orphan_msg_id, rid, None);
    orphan_msg.channel_index = Some(5);
    orphan_msg.text = "orphan slot message".to_owned();
    orphan_msg.timestamp = 1_700_000_050;
    orphan_msg.created_at = 1_700_000_050.0;
    orphan_msg.sort_date = DISTANT_PAST;
    orphan_msg.direction_raw_value = MESSAGE_DIRECTION_INCOMING;
    orphan_msg.status_raw_value = MESSAGE_STATUS_DELIVERED;
    orphan_msg.deduplication_key = None;
    orphan_msg.route_type_raw_value = -1;
    orphan_msg.link_preview_url = None;
    orphan_msg.link_preview_title = None;
    orphan_msg.link_preview_image_data = None;
    orphan_msg.link_preview_icon_data = None;

    let overflow_msg_id = uid(103, 2);
    let mut overflow_msg = message_row(overflow_msg_id, rid, None);
    overflow_msg.channel_index = Some(12);
    overflow_msg.text = "overflow channel message".to_owned();
    overflow_msg.timestamp = 1_700_000_060;
    overflow_msg.created_at = 1_700_000_060.0;
    overflow_msg.sort_date = 1_700_000_060.0;
    overflow_msg.deduplication_key = Some("ch-12-overflow".to_owned());

    let im4_in_id = uid(103, 3);
    let mut im4_in = message_row(im4_in_id, rid, None);
    im4_in.channel_index = Some(1);
    im4_in.text = VALID_IM4.to_owned();
    im4_in.timestamp = 1_700_000_100;
    im4_in.created_at = 1_700_000_100.0;
    im4_in.sort_date = 1_700_000_100.0;
    im4_in.direction_raw_value = MESSAGE_DIRECTION_INCOMING;
    im4_in.status_raw_value = MESSAGE_STATUS_DELIVERED;
    im4_in.sender_timestamp = Some(0);
    im4_in.sender_node_name = Some("PhotoSender".to_owned());
    im4_in.deduplication_key = Some("ch-1-im4-datagram".to_owned());

    let sq1_in_id = uid(103, 4);
    let mut sq1_in = message_row(sq1_in_id, rid, None);
    sq1_in.channel_index = Some(2);
    sq1_in.text = VALID_SQ1.to_owned();
    sq1_in.timestamp = 1_700_000_110;
    sq1_in.created_at = 1_700_000_110.0;
    sq1_in.sort_date = 1_700_000_110.0;
    sq1_in.direction_raw_value = MESSAGE_DIRECTION_INCOMING;
    sq1_in.status_raw_value = MESSAGE_STATUS_DELIVERED;
    sq1_in.sender_timestamp = Some(1_700_000_110);
    sq1_in.sender_node_name = Some("SongSender".to_owned());
    sq1_in.deduplication_key = Some("ch-2-sq1-110".to_owned());

    let sq1_out_id = uid(103, 5);
    let mut sq1_out = message_row(sq1_out_id, rid, None);
    sq1_out.channel_index = Some(2);
    sq1_out.text = VALID_SQ1.to_owned();
    sq1_out.timestamp = 1_700_000_115;
    sq1_out.created_at = 1_700_000_115.0;
    sq1_out.sort_date = 1_700_000_115.0;
    sq1_out.direction_raw_value = MESSAGE_DIRECTION_OUTGOING;
    sq1_out.status_raw_value = MESSAGE_STATUS_SENT;
    sq1_out.sender_node_name = Some("CollapsedGhostRadio".to_owned());
    sq1_out.deduplication_key = None;

    let rx_sent_id = uid(103, 6);
    let mut rx_sent = message_row(rx_sent_id, rid, None);
    rx_sent.channel_index = Some(1);
    rx_sent.text = "r:11223344:👍".to_owned();
    rx_sent.timestamp = 1_700_000_200;
    rx_sent.created_at = 1_700_000_200.0;
    rx_sent.sort_date = 1_700_000_200.0;
    rx_sent.direction_raw_value = MESSAGE_DIRECTION_OUTGOING;
    rx_sent.status_raw_value = MESSAGE_STATUS_SENT;
    rx_sent.deduplication_key = None;
    rx_sent.reaction_target_message_id = Some(im4_in_id);
    rx_sent.reaction_sender_name = Some("Me".to_owned());

    let rx_unsent_pending_id = uid(103, 7);
    let mut rx_unsent_pending = message_row(rx_unsent_pending_id, rid, Some(cid));
    rx_unsent_pending.channel_index = None;
    rx_unsent_pending.text = "r:55667788:🔥".to_owned();
    rx_unsent_pending.timestamp = 1_700_000_210;
    rx_unsent_pending.created_at = 1_700_000_210.0;
    rx_unsent_pending.sort_date = 1_700_000_210.0;
    rx_unsent_pending.direction_raw_value = MESSAGE_DIRECTION_OUTGOING;
    rx_unsent_pending.status_raw_value = MESSAGE_STATUS_PENDING;
    rx_unsent_pending.deduplication_key = None;
    rx_unsent_pending.reaction_target_message_id = Some(im4_in_id);
    rx_unsent_pending.reaction_sender_name = None;

    let rx_unsent_failed_id = uid(103, 8);
    let mut rx_unsent_failed = message_row(rx_unsent_failed_id, rid, None);
    rx_unsent_failed.channel_index = Some(1);
    rx_unsent_failed.text = "r:99aabbcc:❤️".to_owned();
    rx_unsent_failed.timestamp = 1_700_000_220;
    rx_unsent_failed.created_at = 1_700_000_220.0;
    rx_unsent_failed.sort_date = 1_700_000_220.0;
    rx_unsent_failed.direction_raw_value = MESSAGE_DIRECTION_OUTGOING;
    rx_unsent_failed.status_raw_value = MESSAGE_STATUS_FAILED;
    rx_unsent_failed.failure_seen = false;
    rx_unsent_failed.deduplication_key = None;
    rx_unsent_failed.reaction_target_message_id = Some(im4_in_id);
    rx_unsent_failed.reaction_sender_name = Some("Me".to_owned());

    w.ingest_messages_batch(
        &[
            orphan_msg,
            overflow_msg,
            im4_in,
            sq1_in,
            sq1_out,
            rx_sent,
            rx_unsent_pending,
            rx_unsent_failed,
        ],
        &cancel,
    )
    .unwrap();

    let ps_rx_id = uid(104, 1);
    let mut ps_rx = pending_send_row(ps_rx_id, rid, rx_unsent_pending_id);
    ps_rx.contact_id = Some(cid);
    ps_rx.channel_index = None;
    ps_rx.message_text = "r:55667788:🔥".to_owned();
    ps_rx.attempt_count = Some(1);
    w.ingest_pending_sends_batch(&[ps_rx], &cancel).unwrap();

    let admin_room_id = uid(105, 1);
    let mut admin_room = session_row(admin_room_id, rid, vec![0xE1; 32]);
    admin_room.name = "AdminRoomServer".to_owned();
    admin_room.role_raw_value = 3;
    admin_room.permission_level_raw_value = 2;
    admin_room.is_connected = true;
    admin_room.unread_count = 4;
    admin_room.notification_level = -1;
    admin_room.legacy_is_muted = Some(true);
    admin_room.is_pinned = true;
    admin_room.last_connected_date = Some(DISTANT_PAST);
    admin_room.last_message_date = Some(1_700_000_300.0);
    admin_room.last_battery_millivolts = Some(3950);
    admin_room.last_uptime_seconds = Some(7200);
    admin_room.last_noise_floor = Some(-112);
    admin_room.last_rx_airtime_seconds = Some(88);
    admin_room.neighbor_count = 5;
    admin_room.last_sync_timestamp = 1_700_000_290;

    let muted_room_none_id = uid(105, 2);
    let mut muted_room_none = session_row(muted_room_none_id, rid, vec![0xE2; 32]);
    muted_room_none.role_raw_value = 3;
    muted_room_none.permission_level_raw_value = 1;
    muted_room_none.notification_level = -1;
    muted_room_none.legacy_is_muted = None;
    muted_room_none.last_battery_millivolts = None;
    muted_room_none.last_noise_floor = None;
    muted_room_none.last_message_date = None;

    w.ingest_remote_node_sessions_batch(&[admin_room, muted_room_none], &cancel)
        .unwrap();
    let admin_rm_id = uid(106, 1);
    w.ingest_room_messages_batch(&[room_msg_row(admin_rm_id, admin_room_id)], &cancel)
        .unwrap();

    w.finalize("fp-golden-1x-dirty-corpus", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let rid = derive_radio_id(&[0x99; 32]);
    let cid = derive_contact_id(&rid, &[0xA1; 32]);
    let ch_pub_id = derive_channel_id(&rid, &mc1_store::PUBLIC_CHANNEL_SECRET);
    let ch_dup_a_id = derive_channel_id(&rid, &[0x44; 16]);
    let ch_overflow_id = derive_channel_id(&rid, &[0xCC; 16]);
    let admin_room_id = derive_room_membership_id(&rid, &[0xE1; 32]);
    let muted_room_none_id = derive_room_membership_id(&rid, &[0xE2; 32]);

    let got_dev = store.fetch_device_by_radio_id(rid).unwrap().unwrap();
    assert_eq!(got_dev.node_name, "CollapsedGhostRadio");
    assert_eq!(got_dev.max_channels, 8);
    assert_eq!(got_dev.last_connected_ms, DISTANT_PAST_MS);
    assert_eq!(got_dev.pairing_state, PairingState::Paired);
    assert_eq!(
        got_dev.bluetooth_address(),
        Some(BluetoothAddress::CoreBluetoothUuid(uid(1, 90)))
    );
    assert!(
        store
            .fetch_device_by_radio_id(ghost_dup_rid)
            .unwrap()
            .is_none()
    );

    let got_contact = store
        .fetch_contact_without_avatar_by_id(cid)
        .unwrap()
        .unwrap();
    assert_eq!(got_contact.last_message_date_ms, Some(DISTANT_PAST_MS));
    assert_eq!(got_contact.nickname, None);
    assert_eq!(got_contact.my_node_firmware_version, None);

    let got_pub = store.fetch_channel_by_index(rid, 0).unwrap().unwrap();
    assert_eq!(got_pub.id, ch_pub_id);
    assert_eq!(got_pub.name, "Public");
    assert_eq!(got_pub.secret, mc1_store::PUBLIC_CHANNEL_SECRET.to_vec());
    assert_eq!(got_pub.kind, mc1_store::ChannelKind::Public);
    assert_eq!(got_pub.slot_index, Some(0));
    assert_eq!(got_pub.unread_count, 4);
    assert_eq!(got_pub.notification_level, 2);
    assert_eq!(got_pub.flood_scope, mc1_store::FloodScope::Inherit);
    assert_eq!(got_pub.last_message_date_ms, Some(DISTANT_PAST_MS));

    let got_dup_a = store.fetch_channel_by_index(rid, 1).unwrap().unwrap();
    assert_eq!(got_dup_a.id, ch_dup_a_id);
    assert_eq!(got_dup_a.secret, vec![0x44; 16]);
    assert_eq!(got_dup_a.kind, mc1_store::ChannelKind::Private);
    assert_eq!(got_dup_a.slot_index, Some(1));
    assert_eq!(got_dup_a.notification_level, 0);
    assert_eq!(
        got_dup_a.flood_scope,
        mc1_store::FloodScope::Named("us-west".to_owned())
    );

    let got_dup_b = store.fetch_channel_by_index(rid, 2).unwrap().unwrap();
    assert_eq!(got_dup_b.id, ch_dup_a_id);
    assert!(store.fetch_channel_by_id(ch_dup_b_id).unwrap().is_none());
    assert_eq!(
        store.fetch_slots_for_channel(rid, ch_dup_a_id).unwrap(),
        vec![1, 2]
    );

    assert!(store.fetch_channel_by_index(rid, 3).unwrap().is_none());
    assert!(store.fetch_channel_by_id(ch_empty_id).unwrap().is_none());
    assert!(store.fetch_channel_by_index(rid, 5).unwrap().is_none());

    assert!(store.fetch_channel_by_index(rid, 12).unwrap().is_none());
    let got_overflow = store.fetch_channel_by_id(ch_overflow_id).unwrap().unwrap();
    assert_eq!(got_overflow.id, ch_overflow_id);
    assert_eq!(got_overflow.name, "Overflow12");
    assert_eq!(got_overflow.secret, vec![0xCC; 16]);
    assert_eq!(got_overflow.kind, mc1_store::ChannelKind::Private);
    assert_eq!(got_overflow.slot_index, None);
    assert_eq!(got_overflow.flood_scope, mc1_store::FloodScope::Unscoped);

    assert!(store.fetch_message(orphan_msg_id).unwrap().is_none());

    let overflow_msgs = store
        .fetch_channel_message_window(rid, ch_overflow_id, None, 10)
        .unwrap()
        .messages;
    assert_eq!(overflow_msgs.len(), 1);
    let got_overflow_msg = &overflow_msgs[0];
    assert_eq!(got_overflow_msg.channel_id, Some(ch_overflow_id));
    assert_eq!(got_overflow_msg.text, "overflow channel message");
    assert_eq!(
        got_overflow_msg.deduplication_key.as_deref(),
        Some(
            mc1_codecs::channel_text_dedup_key(
                &[0xCC; 16],
                got_overflow_msg
                    .sender_timestamp
                    .unwrap_or(got_overflow_msg.timestamp),
                got_overflow_msg.sender_node_name.as_deref(),
                "overflow channel message",
            )
            .as_str()
        )
    );

    let dup_msgs = store
        .fetch_channel_message_window(rid, ch_dup_a_id, None, 10)
        .unwrap()
        .messages;
    let got_im4 = dup_msgs.iter().find(|m| m.text == VALID_IM4).unwrap();
    let im4_in_id = got_im4.id;
    assert_eq!(got_im4.channel_id, Some(ch_dup_a_id));
    assert_eq!(got_im4.text, VALID_IM4);
    assert_eq!(got_im4.transport_raw_value, Some(1));
    assert_eq!(
        got_im4.payload_kind,
        mc1_store::backup::dto::MessagePayloadKind::McoImage
    );
    assert!(got_im4.media_blob.is_some());
    assert!(got_im4.media_sha256.is_some());
    assert!(!got_im4.has_wire_send_time);
    assert!(!got_im4.has_inline_media);
    assert_eq!(got_im4.sender_timestamp, Some(0));
    assert_eq!(got_im4.sender_node_name.as_deref(), Some("PhotoSender"));
    assert_eq!(
        got_im4.deduplication_key.as_deref(),
        Some(
            mc1_codecs::channel_datagram_dedup_key(
                &[0x44; 16],
                mc1_codecs::media::MCO_IMAGE_APP_DATA_TYPE,
                got_im4.media_blob.as_deref().unwrap(),
            )
            .as_str()
        )
    );

    let got_sq1_in = dup_msgs
        .iter()
        .find(|m| m.text == VALID_SQ1 && m.direction == 0)
        .unwrap();
    assert_eq!(got_sq1_in.channel_id, Some(ch_dup_a_id));
    assert_eq!(got_sq1_in.text, VALID_SQ1);
    assert_eq!(got_sq1_in.transport_raw_value, Some(2));
    assert_eq!(
        got_sq1_in.payload_kind,
        mc1_store::backup::dto::MessagePayloadKind::MeshSeq
    );
    assert!(got_sq1_in.media_blob.is_some());
    assert!(got_sq1_in.media_sha256.is_some());
    assert!(got_sq1_in.has_wire_send_time);
    assert_eq!(
        got_sq1_in.deduplication_key.as_deref(),
        Some(
            mc1_codecs::channel_datagram_dedup_key(
                &[0x44; 16],
                mc1_codecs::media::MESH_SEQ_APP_DATA_TYPE,
                got_sq1_in.media_blob.as_deref().unwrap(),
            )
            .as_str()
        )
    );

    let got_sq1_out = dup_msgs
        .iter()
        .find(|m| m.text == VALID_SQ1 && m.direction == 1)
        .unwrap();
    assert_eq!(got_sq1_out.channel_id, Some(ch_dup_a_id));
    assert_eq!(got_sq1_out.text, VALID_SQ1);
    assert_eq!(got_sq1_out.transport_raw_value, Some(2));
    assert_eq!(
        got_sq1_out.payload_kind,
        mc1_store::backup::dto::MessagePayloadKind::MeshSeq
    );
    assert!(got_sq1_out.media_blob.is_some());
    assert!(got_sq1_out.media_sha256.is_some());
    assert_ne!(got_sq1_out.media_sha256, got_sq1_in.media_sha256);
    assert_eq!(
        got_im4.media_sha256,
        Some(<sha2::Sha256 as sha2::Digest>::digest(got_im4.media_blob.as_deref().unwrap()).into())
    );
    assert_eq!(
        got_sq1_in.media_sha256,
        Some(
            <sha2::Sha256 as sha2::Digest>::digest(got_sq1_in.media_blob.as_deref().unwrap())
                .into()
        )
    );
    assert_eq!(
        got_sq1_out.media_sha256,
        Some(
            <sha2::Sha256 as sha2::Digest>::digest(got_sq1_out.media_blob.as_deref().unwrap())
                .into()
        )
    );
    store
        .with_read(|conn| {
            assert_eq!(
                conn.query_row::<i64, _, _>("SELECT COUNT(*) FROM media_blobs;", [], |r| r.get(0))?,
                3
            );
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT COUNT(*) FROM messages WHERE media_sha256 IS NOT NULL;",
                    [],
                    |r| r.get(0)
                )?,
                3
            );
            Ok(())
        })
        .unwrap();
    assert_eq!(
        got_sq1_out.deduplication_key.as_deref(),
        Some(
            mc1_codecs::channel_datagram_dedup_key(
                &[0x44; 16],
                mc1_codecs::media::MESH_SEQ_APP_DATA_TYPE,
                got_sq1_out.media_blob.as_deref().unwrap(),
            )
            .as_str()
        )
    );

    // Hidden 1.x reaction carrier rows must be lifted into reactions, not inserted into messages.
    assert!(store.fetch_message(rx_sent_id).unwrap().is_none());
    assert!(store.fetch_message(rx_unsent_pending_id).unwrap().is_none());
    assert!(store.fetch_message(rx_unsent_failed_id).unwrap().is_none());

    let im4_rxs = store.fetch_reactions(im4_in_id, 10).unwrap();
    assert_eq!(im4_rxs.len(), 3);
    let got_rx_sent = im4_rxs.iter().find(|r| r.emoji == "👍").unwrap();
    assert_eq!(got_rx_sent.message_id, im4_in_id);
    assert_eq!(got_rx_sent.sender_name, "Me");
    assert_eq!(
        got_rx_sent.status,
        mc1_store::backup::dto::ReactionStatus::OutgoingSent
    );

    let got_rx_pending = im4_rxs.iter().find(|r| r.emoji == "🔥").unwrap();
    assert_eq!(got_rx_pending.message_id, im4_in_id);
    assert_eq!(got_rx_pending.contact_id, Some(cid));
    assert_eq!(got_rx_pending.sender_name, "Alice");
    // ps_rx had attempt_count = Some(1) (already attempted), so OutgoingPending coerces to OutgoingFailed.
    assert_eq!(
        got_rx_pending.status,
        mc1_store::backup::dto::ReactionStatus::OutgoingFailed
    );
    assert!(store.fetch_pending_sends(rid).unwrap().is_empty());

    let got_rx_failed = im4_rxs.iter().find(|r| r.emoji == "❤️").unwrap();
    assert_eq!(got_rx_failed.message_id, im4_in_id);
    assert_eq!(got_rx_failed.sender_name, "Me");
    assert_eq!(
        got_rx_failed.status,
        mc1_store::backup::dto::ReactionStatus::OutgoingFailed
    );
    assert!(!got_rx_failed.failure_seen);
    assert_eq!(
        store
            .fetch_message(im4_in_id)
            .unwrap()
            .unwrap()
            .reaction_summary
            .as_deref(),
        Some("👍:1")
    );

    let got_admin_room = store
        .fetch_room_membership_by_id(admin_room_id)
        .unwrap()
        .unwrap();
    assert_eq!(got_admin_room.permission_level, 2);
    assert_eq!(got_admin_room.unread_count, 4);
    assert_eq!(got_admin_room.notification_level, 0);
    assert!(got_admin_room.is_pinned);
    assert_eq!(got_admin_room.last_connected_ms, Some(DISTANT_PAST_MS));
    assert_eq!(got_admin_room.last_message_date_ms, Some(1_700_000_300_000));
    assert_eq!(got_admin_room.last_sync_timestamp, 1_700_000_290);

    let got_admin_target = store
        .fetch_remote_admin_target_by_public_key(rid, &[0xE1; 32])
        .unwrap()
        .unwrap();
    assert_ne!(got_admin_target.id, admin_room_id);
    assert_eq!(got_admin_target.role, 3);
    assert_eq!(got_admin_target.permission_level, 2);
    assert_eq!(got_admin_target.name, "AdminRoomServer");
    assert_eq!(got_admin_target.last_connected_ms, Some(DISTANT_PAST_MS));

    let got_room_none = store
        .fetch_room_membership_by_id(muted_room_none_id)
        .unwrap()
        .unwrap();
    assert_eq!(got_room_none.permission_level, 1);
    assert_eq!(got_room_none.notification_level, 2);
    assert_eq!(got_room_none.last_message_date_ms, None);
    assert!(
        store
            .fetch_remote_admin_target_by_public_key(rid, &[0xE2; 32])
            .unwrap()
            .is_none()
    );

    let got_room_msgs = store
        .fetch_room_messages_for_radio(rid, admin_room_id, None, None)
        .unwrap();
    assert_eq!(got_room_msgs.len(), 1);
    let got_room_msg = &got_room_msgs[0];
    assert_eq!(got_room_msg.room_membership_id, admin_room_id);
    assert_eq!(
        got_room_msg.author,
        mc1_store::backup::dto::RoomPostAuthor::SelfLocal
    );
    assert_eq!(got_room_msg.author_name, None);
    assert_eq!(got_room_msg.text, "room hi");
}

#[test]
fn device_migration_upcasts_1x_pairing_states_and_core_bluetooth_uuid() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);

    let rid_ble = uid(110, 1);
    let pk_ble = vec![0xB1; 32];
    let cb_uuid = uid(110, 91);
    let mut d_ble = device_row(uid(110, 11), rid_ble, pk_ble);
    d_ble.is_active = false;
    d_ble.connection_methods = vec![WireConnectionMethodV1V2::Bluetooth {
        display_name: Some("AppleBLE".to_owned()),
        peripheral_uuid: cb_uuid,
    }];

    let rid_wifi_paired = uid(110, 2);
    let pk_wifi_paired = vec![0xB2; 32];
    let derived_wifi_id = mc1_codecs::derive_device_uuid_bytes(&pk_wifi_paired);
    let mut d_wifi_paired = device_row(derived_wifi_id, rid_wifi_paired, pk_wifi_paired);
    d_wifi_paired.is_active = false;
    d_wifi_paired.connection_methods = vec![WireConnectionMethodV1V2::Wifi {
        display_name: Some("HomeWiFi".to_owned()),
        host: "10.0.0.20".to_owned(),
        port: 5000,
    }];

    let rid_wifi_imported = uid(110, 3);
    let pk_wifi_imported = vec![0xB3; 32];
    let mut d_wifi_imported = device_row(uid(110, 13), rid_wifi_imported, pk_wifi_imported);
    d_wifi_imported.is_active = false;
    d_wifi_imported.connection_methods = vec![WireConnectionMethodV1V2::Wifi {
        display_name: Some("BackupWiFi".to_owned()),
        host: "10.0.0.30".to_owned(),
        port: 5001,
    }];

    let rid_ghost = uid(110, 4);
    let pk_ghost = vec![0xB4; 32];
    let mut d_ghost = device_row(uid(110, 14), rid_ghost, pk_ghost);
    d_ghost.is_active = false;
    d_ghost.connection_methods.clear();

    let rid_active_no_ep = uid(110, 5);
    let pk_active_no_ep = vec![0xB5; 32];
    let mut d_active_no_ep = device_row(uid(110, 15), rid_active_no_ep, pk_active_no_ep);
    d_active_no_ep.is_active = true;
    d_active_no_ep.connection_methods.clear();

    let mut w = LocalMigrationWriter::create(&paths, 1_750_000_000.0).unwrap();
    w.ingest_devices_batch(
        &[
            d_ble,
            d_wifi_paired,
            d_wifi_imported,
            d_ghost,
            d_active_no_ep,
        ],
        &cancel,
    )
    .unwrap();
    w.finalize("fp-pairing-upcast", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let rid_ble = derive_radio_id(&[0xB1; 32]);
    let rid_wifi_paired = derive_radio_id(&[0xB2; 32]);
    let rid_wifi_imported = derive_radio_id(&[0xB3; 32]);
    let rid_ghost = derive_radio_id(&[0xB4; 32]);
    let rid_active_no_ep = derive_radio_id(&[0xB5; 32]);

    let got_ble = store.fetch_device_by_radio_id(rid_ble).unwrap().unwrap();
    assert_eq!(got_ble.radio_id, rid_ble);
    assert_eq!(got_ble.pairing_state, PairingState::Paired);
    assert_eq!(
        got_ble.endpoints,
        vec![RadioEndpoint::Bluetooth {
            address: BluetoothAddress::CoreBluetoothUuid(cb_uuid),
            display_name: Some("AppleBLE".to_owned()),
        }]
    );

    let got_wifi_paired = store
        .fetch_device_by_radio_id(rid_wifi_paired)
        .unwrap()
        .unwrap();
    assert_eq!(got_wifi_paired.radio_id, rid_wifi_paired);
    assert_eq!(got_wifi_paired.pairing_state, PairingState::Paired);
    assert_eq!(
        got_wifi_paired.endpoints,
        vec![RadioEndpoint::Wifi(WifiEndpoint {
            display_name: Some("HomeWiFi".to_owned()),
            host: "10.0.0.20".to_owned(),
            port: 5000,
        })]
    );

    let got_wifi_imported = store
        .fetch_device_by_radio_id(rid_wifi_imported)
        .unwrap()
        .unwrap();
    assert_eq!(got_wifi_imported.radio_id, rid_wifi_imported);
    assert_eq!(
        got_wifi_imported.pairing_state,
        PairingState::ImportedUnpaired
    );
    assert_eq!(got_wifi_imported.endpoints.len(), 1);

    let got_ghost = store.fetch_device_by_radio_id(rid_ghost).unwrap().unwrap();
    assert_eq!(got_ghost.radio_id, rid_ghost);
    assert_eq!(got_ghost.pairing_state, PairingState::Ghost);
    assert!(got_ghost.endpoints.is_empty());

    let got_active = store
        .fetch_device_by_radio_id(rid_active_no_ep)
        .unwrap()
        .unwrap();
    assert_eq!(got_active.radio_id, rid_active_no_ep);
    assert_eq!(got_active.pairing_state, PairingState::Paired);
}

#[test]
fn local_migration_wave2_channels_overflow_pending_sends_and_sync_survival() {
    use mc1_codecs::ChannelSlotIndex;
    use mc1_store::channel_slots::{ChannelKind, PUBLIC_CHANNEL_SECRET, diff_channel_slots};
    use meshcore::{ChannelInfo, Secret, hashtag_channel_secret};

    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);

    let rid = uid(140, 1);
    let mut dev = device_row(uid(140, 10), rid, vec![0xB7; 32]);
    dev.max_channels = 4;

    let hash_secret = hashtag_channel_secret("#field");
    let dup_secret = vec![0x66u8; 16];
    let overflow_secret = vec![0xEEu8; 16];

    let ch_pub_id = uid(141, 0);
    let mut ch_pub = channel_row(ch_pub_id, rid, 0);
    ch_pub.name = "Public".to_owned();
    ch_pub.secret = vec![0u8; 16];

    let ch_open_id = uid(141, 1);
    let mut ch_open = channel_row(ch_open_id, rid, 1);
    ch_open.name = "CustomOpenZero".to_owned();
    ch_open.secret = vec![0u8; 16];

    let ch_dup_a_id = uid(141, 2);
    let mut ch_dup_a = channel_row(ch_dup_a_id, rid, 2);
    ch_dup_a.name = "DupPrimary".to_owned();
    ch_dup_a.secret = dup_secret.clone();
    ch_dup_a.notification_level = 0;
    ch_dup_a.is_pinned = false;
    ch_dup_a.flood_scope_mode_raw_value = "inherit".to_owned();
    ch_dup_a.region_scope = None;

    let ch_dup_b_id = uid(141, 3);
    let mut ch_dup_b = channel_row(ch_dup_b_id, rid, 3);
    ch_dup_b.name = "DupSecondary".to_owned();
    ch_dup_b.secret = dup_secret.clone();
    ch_dup_b.notification_level = 2;
    ch_dup_b.is_pinned = true;
    ch_dup_b.flood_scope_mode_raw_value = "specific".to_owned();
    ch_dup_b.region_scope = Some("nw".to_owned());

    let mut ch_empty_blank = channel_row(uid(141, 4), rid, 4);
    ch_empty_blank.name = "   ".to_owned();
    ch_empty_blank.secret = vec![0u8; 16];

    let mut ch_empty_nul = channel_row(uid(141, 5), rid, 5);
    ch_empty_nul.name = "\0stale".to_owned();
    ch_empty_nul.secret = vec![0u8; 32];

    let ch_overflow_id = uid(141, 9);
    let mut ch_overflow = channel_row(ch_overflow_id, rid, 9);
    ch_overflow.name = "OverflowFullSlots".to_owned();
    ch_overflow.secret = overflow_secret.clone();

    let ch_hash_overflow_id = uid(141, 10);
    let mut ch_hash_overflow = channel_row(ch_hash_overflow_id, rid, 10);
    ch_hash_overflow.name = "#field".to_owned();
    ch_hash_overflow.secret = hash_secret.to_vec();

    let msg_pub = uid(142, 1);
    let msg_open = uid(142, 2);
    let msg_dup_slot3 = uid(142, 3);
    let msg_overflow = uid(142, 4);
    let msg_orphan_slot = uid(142, 5);
    let msg_pruned_nul_slot = uid(142, 6);

    let mut m1 = message_row(msg_pub, rid, None);
    m1.channel_index = Some(0);
    m1.deduplication_key = None;
    let mut m2 = message_row(msg_open, rid, None);
    m2.channel_index = Some(1);
    let mut m3 = message_row(msg_dup_slot3, rid, None);
    m3.channel_index = Some(3);
    m3.deduplication_key = Some("ch-3-folded-msg".to_owned());
    let mut m4 = message_row(msg_overflow, rid, None);
    m4.channel_index = Some(9);
    m4.text = "overflow message must survive sync".to_owned();
    m4.deduplication_key = Some("ch-9-overflow-msg".to_owned());
    let mut m5 = message_row(msg_orphan_slot, rid, None);
    m5.channel_index = Some(7);
    let mut m6 = message_row(msg_pruned_nul_slot, rid, None);
    m6.channel_index = Some(5);

    let ps_dup_id = uid(143, 1);
    let mut ps_dup = pending_send_row(ps_dup_id, rid, msg_dup_slot3);
    ps_dup.contact_id = None;
    ps_dup.channel_index = Some(3);
    ps_dup.sequence = 1;

    let ps_overflow_id = uid(143, 2);
    let mut ps_overflow = pending_send_row(ps_overflow_id, rid, msg_overflow);
    ps_overflow.contact_id = None;
    ps_overflow.channel_index = Some(9);
    ps_overflow.sequence = 2;

    let ps_orphan_id = uid(143, 3);
    let mut ps_orphan = pending_send_row(ps_orphan_id, rid, msg_orphan_slot);
    ps_orphan.contact_id = None;
    ps_orphan.channel_index = Some(7);
    ps_orphan.sequence = 3;

    let ps_pruned_id = uid(143, 4);
    let mut ps_pruned = pending_send_row(ps_pruned_id, rid, msg_pruned_nul_slot);
    ps_pruned.contact_id = None;
    ps_pruned.channel_index = Some(5);
    ps_pruned.sequence = 4;

    let mut w = LocalMigrationWriter::create(&paths, 1_760_000_000.0).unwrap();
    w.ingest_messages_batch(&[m1, m2, m3, m4, m5, m6], &cancel)
        .unwrap();
    let mut rx_overflow = reaction_row(uid(144, 1), msg_overflow, rid);
    rx_overflow.channel_index = Some(9);
    let mut rx_orphan = reaction_row(uid(144, 2), msg_orphan_slot, rid);
    rx_orphan.channel_index = Some(7);
    let mut rx_pruned = reaction_row(uid(144, 3), msg_pruned_nul_slot, rid);
    rx_pruned.channel_index = Some(5);
    w.ingest_reactions_batch(&[rx_overflow, rx_orphan, rx_pruned], &cancel)
        .unwrap();
    w.ingest_pending_sends_batch(&[ps_dup, ps_overflow, ps_orphan, ps_pruned], &cancel)
        .unwrap();
    let ingested_channels = w
        .ingest_channels_batch(
            &[
                ch_pub,
                ch_open,
                ch_dup_a,
                ch_dup_b,
                ch_empty_blank,
                ch_empty_nul,
                ch_overflow,
                ch_hash_overflow,
            ],
            &cancel,
        )
        .unwrap();
    assert_eq!(ingested_channels, 6);
    w.ingest_devices_batch(&[dev], &cancel).unwrap();
    w.finalize("fp-wave2-channels", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let rid = derive_radio_id(&[0xB7; 32]);
    let ch_pub_id = derive_channel_id(&rid, &PUBLIC_CHANNEL_SECRET);
    let ch_open_id = derive_channel_id(&rid, &[0u8; 16]);
    let ch_dup_a_id = derive_channel_id(&rid, &dup_secret);
    let ch_overflow_id = derive_channel_id(&rid, &overflow_secret);
    let ch_hash_overflow_id = derive_channel_id(&rid, &hash_secret);

    let got_pub = store.fetch_channel_by_index(rid, 0).unwrap().unwrap();
    assert_eq!(got_pub.id, ch_pub_id);
    assert_eq!(got_pub.secret, PUBLIC_CHANNEL_SECRET.to_vec());
    assert_eq!(got_pub.kind, ChannelKind::Public);
    assert_eq!(got_pub.slot_index, Some(0));

    let got_open = store.fetch_channel_by_index(rid, 1).unwrap().unwrap();
    assert_eq!(got_open.id, ch_open_id);
    assert_eq!(got_open.name, "CustomOpenZero");
    assert_eq!(got_open.secret, vec![0u8; 16]);
    assert_eq!(got_open.kind, ChannelKind::Private);
    assert_eq!(got_open.slot_index, Some(1));

    let got_dup = store.fetch_channel_by_index(rid, 2).unwrap().unwrap();
    assert_eq!(got_dup.id, ch_dup_a_id);
    assert_eq!(got_dup.notification_level, 0);
    assert!(got_dup.is_pinned);
    assert_eq!(
        got_dup.flood_scope,
        mc1_store::FloodScope::Named("nw".to_owned())
    );
    assert_eq!(
        store.fetch_slots_for_channel(rid, ch_dup_a_id).unwrap(),
        vec![2, 3]
    );
    assert!(store.fetch_channel_by_id(ch_dup_b_id).unwrap().is_none());

    assert_eq!(store.fetch_radio_channel_slots(rid).unwrap().len(), 4);
    let got_overflow = store.fetch_channel_by_id(ch_overflow_id).unwrap().unwrap();
    assert_eq!(got_overflow.slot_index, None);
    assert_eq!(got_overflow.secret, overflow_secret);
    assert_eq!(got_overflow.kind, ChannelKind::Private);
    let got_hash = store
        .fetch_channel_by_id(ch_hash_overflow_id)
        .unwrap()
        .unwrap();
    assert_eq!(got_hash.slot_index, None);
    assert_eq!(got_hash.kind, ChannelKind::Hashtag);

    let got_m1 = &store
        .fetch_channel_message_window(rid, ch_pub_id, None, 10)
        .unwrap()
        .messages[0];
    assert_eq!(got_m1.channel_id, Some(ch_pub_id));
    assert_eq!(
        got_m1.deduplication_key.as_deref(),
        Some(
            mc1_codecs::channel_text_dedup_key(
                &PUBLIC_CHANNEL_SECRET,
                got_m1.sender_timestamp.unwrap_or(got_m1.timestamp),
                got_m1.sender_node_name.as_deref(),
                &got_m1.text,
            )
            .as_str()
        )
    );
    assert_eq!(
        store
            .fetch_channel_message_window(rid, ch_open_id, None, 10)
            .unwrap()
            .messages[0]
            .channel_id,
        Some(ch_open_id)
    );
    assert_eq!(
        store
            .fetch_channel_message_window(rid, ch_dup_a_id, None, 10)
            .unwrap()
            .messages[0]
            .channel_id,
        Some(ch_dup_a_id)
    );
    let overflow_msgs = store
        .fetch_channel_message_window(rid, ch_overflow_id, None, 10)
        .unwrap()
        .messages;
    let msg_overflow = overflow_msgs[0].id;
    assert_eq!(overflow_msgs[0].channel_id, Some(ch_overflow_id));
    assert!(store.fetch_message(msg_orphan_slot).unwrap().is_none());
    assert!(store.fetch_message(msg_pruned_nul_slot).unwrap().is_none());
    assert_eq!(store.fetch_reactions(msg_overflow, 10).unwrap().len(), 1);
    assert!(
        store
            .fetch_reactions(msg_orphan_slot, 10)
            .unwrap()
            .is_empty()
    );
    assert!(
        store
            .fetch_reactions(msg_pruned_nul_slot, 10)
            .unwrap()
            .is_empty()
    );

    let sends = store.fetch_pending_sends(rid).unwrap();
    assert_eq!(sends.len(), 2);
    assert_eq!(sends[0].id, ps_dup_id);
    assert_eq!(sends[0].target.channel_id(), Some(ch_dup_a_id));
    assert_eq!(sends[1].id, ps_overflow_id);
    assert_eq!(sends[1].target.channel_id(), Some(ch_overflow_id));

    let prior = store.fetch_persisted_channel_slots(rid).unwrap();
    let configured = [
        ChannelInfo {
            index: 0,
            name: "Public".to_owned(),
            secret: Secret::new(PUBLIC_CHANNEL_SECRET),
        },
        ChannelInfo {
            index: 1,
            name: "CustomOpenZero".to_owned(),
            secret: Secret::new([0u8; 16]),
        },
        ChannelInfo {
            index: 2,
            name: "DupPrimary".to_owned(),
            secret: Secret::new([0x66u8; 16]),
        },
        ChannelInfo {
            index: 3,
            name: "FreshSlot3".to_owned(),
            secret: Secret::new([0x99u8; 16]),
        },
    ];
    let plan = diff_channel_slots(&prior, &configured, &[], Some(ChannelSlotIndex(4)));
    store.apply_channel_batch_sync_plan(rid, &plan).unwrap();

    let overflow_after_sync = store.fetch_channel_by_id(ch_overflow_id).unwrap().unwrap();
    assert_eq!(overflow_after_sync.slot_index, None);
    assert_eq!(
        store
            .fetch_message(msg_overflow)
            .unwrap()
            .unwrap()
            .channel_id,
        Some(ch_overflow_id)
    );

    store
        .with_read(|conn| {
            let mut fk = conn.prepare("PRAGMA foreign_key_check;")?;
            assert_eq!(fk.query_map([], |_| Ok(()))?.count(), 0);
            let null_canon: i64 = conn.query_row(
                "SELECT COUNT(*) FROM channels WHERE canonical_secret IS NULL;",
                [],
                |r| r.get(0),
            )?;
            assert_eq!(null_canon, 0);
            Ok(())
        })
        .unwrap();
}

#[test]
fn post_1x_migration_null_prefix_dm_rf_replay_returns_replay_and_monotonic_reaction_promotion() {
    use mc1_store::backup::dto::{MessageDto, MessagePayloadKind, MessageStatus, ReactionStatus};
    use mc1_store::store::PendingSendTarget;
    use mc1_store::store::messages::{
        DirectMessageAdmission, MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING,
    };
    const MESSAGE_STATUS_PENDING: i64 = 0;
    const MESSAGE_STATUS_DELIVERED: i64 = 3;

    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);

    let rid = uid(210, 1);
    let cid = uid(210, 2);
    let dm_id = uid(210, 3);
    let rx_promote_id = uid(210, 4);
    let rx_no_downgrade_id = uid(210, 5);
    let carrier_unattempted_id = uid(210, 6);
    let carrier_no_ps_id = uid(210, 7);
    let ps_unattempted_id = uid(210, 8);

    let mut contact_pk = [0x33u8; 32];
    contact_pk[..6].copy_from_slice(&[0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0xFF]);

    let mut dm = message_row(dm_id, rid, Some(cid));
    dm.channel_index = None;
    dm.sender_key_prefix = None;
    dm.text = "Trailhead clear".to_owned();
    dm.timestamp = 1_700_005_000;
    dm.sender_timestamp = Some(1_700_005_000);
    dm.created_at = 1_700_005_000.0;
    dm.sort_date = 1_700_005_000.0;
    dm.direction_raw_value = MESSAGE_DIRECTION_INCOMING;
    dm.status_raw_value = MESSAGE_STATUS_DELIVERED;
    dm.text_type_raw_value = 0;
    dm.deduplication_key = Some("dm-legacy-ignored".to_owned());

    let mut carrier_unattempted = message_row(carrier_unattempted_id, rid, Some(cid));
    carrier_unattempted.channel_index = None;
    carrier_unattempted.text = "r:11223344:🚀".to_owned();
    carrier_unattempted.direction_raw_value = MESSAGE_DIRECTION_OUTGOING;
    carrier_unattempted.status_raw_value = MESSAGE_STATUS_PENDING;
    carrier_unattempted.reaction_target_message_id = Some(dm_id);
    carrier_unattempted.reaction_sender_name = Some("Me".to_owned());

    let mut carrier_no_ps = message_row(carrier_no_ps_id, rid, Some(cid));
    carrier_no_ps.channel_index = None;
    carrier_no_ps.text = "r:55667788:❤️".to_owned();
    carrier_no_ps.direction_raw_value = MESSAGE_DIRECTION_OUTGOING;
    carrier_no_ps.status_raw_value = MESSAGE_STATUS_PENDING;
    carrier_no_ps.reaction_target_message_id = Some(dm_id);
    carrier_no_ps.reaction_sender_name = Some("Me".to_owned());

    let mut ps_unattempted = pending_send_row(ps_unattempted_id, rid, carrier_unattempted_id);
    ps_unattempted.kind_raw_value = 0;
    ps_unattempted.contact_id = Some(cid);
    ps_unattempted.channel_index = None;
    ps_unattempted.attempt_count = Some(0);
    ps_unattempted.ack_deadline = None;

    let mut rx_failed_first = reaction_row(rx_promote_id, dm_id, rid);
    rx_failed_first.channel_index = None;
    rx_failed_first.contact_id = Some(cid);
    rx_failed_first.emoji = "👍".to_owned();
    rx_failed_first.sender_name = "Me".to_owned();
    rx_failed_first.status_raw_value = Some(ReactionStatus::OutgoingFailed.as_i64());
    rx_failed_first.failure_seen = true;

    let mut rx_delivered_second = rx_failed_first.clone();
    rx_delivered_second.id = uid(210, 40);
    rx_delivered_second.status_raw_value = Some(ReactionStatus::OutgoingDelivered.as_i64());
    rx_delivered_second.failure_seen = false;

    let mut rx_delivered_first = reaction_row(rx_no_downgrade_id, dm_id, rid);
    rx_delivered_first.channel_index = None;
    rx_delivered_first.contact_id = Some(cid);
    rx_delivered_first.emoji = "🔥".to_owned();
    rx_delivered_first.sender_name = "Me".to_owned();
    rx_delivered_first.status_raw_value = Some(ReactionStatus::OutgoingDelivered.as_i64());

    let mut rx_failed_downgrade = rx_delivered_first.clone();
    rx_failed_downgrade.status_raw_value = Some(ReactionStatus::OutgoingFailed.as_i64());

    let mut w = LocalMigrationWriter::create(&paths, 1_700_006_000.0).unwrap();
    w.ingest_devices_batch(&[device_row(uid(210, 10), rid, vec![0x91; 32])], &cancel)
        .unwrap();
    w.ingest_contacts_batch(&[contact_row(cid, rid, contact_pk.to_vec())], &cancel)
        .unwrap();
    w.ingest_messages_batch(&[dm, carrier_unattempted, carrier_no_ps], &cancel)
        .unwrap();
    w.ingest_pending_sends_batch(&[ps_unattempted], &cancel)
        .unwrap();
    w.ingest_reactions_batch(
        &[
            rx_failed_first,
            rx_delivered_second,
            rx_delivered_first,
            rx_failed_downgrade,
        ],
        &cancel,
    )
    .unwrap();
    w.finalize("fp-null-prefix-dm-replay", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let rid = derive_radio_id(&[0x91; 32]);
    let cid = derive_contact_id(&rid, &contact_pk);
    let expected_dk = mc1_codecs::direct_message_dedup_key(
        &[0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0xFF],
        1_700_005_000,
        0,
        "Trailhead clear",
    );
    let migrated_dm = &store
        .fetch_dm_message_window(rid, cid, None, 10)
        .unwrap()
        .messages[0];
    let dm_id = migrated_dm.id;
    assert_eq!(migrated_dm.sender_key_prefix, None);
    assert_eq!(
        migrated_dm.deduplication_key.as_deref(),
        Some(expected_dk.as_str())
    );

    // RF replay carrying 6-byte sender_key_prefix must hit DirectMessageAdmission::Replay.
    let replay_dto = MessageDto {
        ack_code: None,
        admitted_seq: 0,
        channel_id: None,
        contact_id: Some(cid),
        contains_self_mention: false,
        created_at_ms: 1_700_006_100_000,
        deduplication_key: None,
        direction: MESSAGE_DIRECTION_INCOMING,
        failure_seen: false,
        has_inline_media: false,
        has_wire_send_time: true,
        heard_repeats: 0,
        id: uid(210, 99),
        link_preview_fetched: false,
        link_preview_icon_data: None,
        link_preview_image_data: None,
        link_preview_title: None,
        link_preview_url: None,
        max_retry_attempts: 0,
        media_blob: None,
        media_sha256: None,
        mention_seen: false,
        path_length: 1,
        path_nodes: Some(vec![0x42]),
        payload_kind: MessagePayloadKind::Text,
        radio_id: rid,
        reaction_summary: None,
        region_scope: None,
        region_scope_matches: Vec::new(),
        reply_to_id: None,
        retry_attempt: 0,
        round_trip_time: None,
        route_type: Some(1),
        rssi: Some(-82),
        send_count: 1,
        sender_key_prefix: Some(vec![0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0xFF]),
        sender_node_name: None,
        sender_timestamp: Some(1_700_005_000),
        snr: Some(6.0),
        sort_date_ms: 1_700_006_100_000,
        status: MessageStatus::Received,
        text: "Trailhead clear".to_owned(),
        text_type: 0,
        timestamp: 1_700_005_000,
        timestamp_corrected: false,
        transport_raw_value: Some(0),
        updated_at_ms: 0,
    };
    let contact = store
        .fetch_contact_without_avatar_by_id(cid)
        .unwrap()
        .unwrap();
    let (outcome, _) = store
        .admit_direct_message_with_rules(&replay_dto, 0, Some(&contact), None, false)
        .unwrap();
    match outcome {
        DirectMessageAdmission::Replay(existing) => assert_eq!(existing.id, dm_id),
        other => panic!("expected DirectMessageAdmission::Replay, got {other:?}"),
    }
    assert!(store.fetch_message(uid(210, 99)).unwrap().is_none());

    // Monotonic reaction promotion & unattempted vs missing pending_sends coercion.
    let dm_rxs = store.fetch_reactions(dm_id, 20).unwrap();
    let got_promoted = dm_rxs.iter().find(|r| r.emoji == "👍").unwrap();
    assert_eq!(got_promoted.status, ReactionStatus::OutgoingDelivered);
    assert!(!got_promoted.failure_seen);
    let got_kept = dm_rxs.iter().find(|r| r.emoji == "🔥").unwrap();
    assert_eq!(got_kept.status, ReactionStatus::OutgoingDelivered);

    let got_unattempted = dm_rxs.iter().find(|r| r.emoji == "🚀").unwrap();
    assert_eq!(got_unattempted.status, ReactionStatus::OutgoingPending);
    let got_coerced = dm_rxs.iter().find(|r| r.emoji == "❤️").unwrap();
    assert_eq!(got_coerced.status, ReactionStatus::OutgoingFailed);
    let pending_sends = store.fetch_pending_sends(rid).unwrap();
    assert_eq!(pending_sends.len(), 1);
    assert_eq!(pending_sends[0].id, ps_unattempted_id);
    assert!(!pending_sends[0].is_transmitted);
    assert_eq!(
        pending_sends[0].target,
        PendingSendTarget::ReactionSend {
            reaction_id: got_unattempted.id,
            destination: mc1_store::store::PendingSendDestination::Direct(cid),
        }
    );
}

#[test]
fn migration_text_rules_roundtrip_across_batch_orders() {
    use mc1_store::migration::{
        TextRuleMigrationEntry, TextRulesKeyMigrationEntry, TextRulesMigrationRow,
        TextRulesSelectionMigrationEntry,
    };
    use mc1_store::store::{
        TextRule, TextRuleLookIn, TextRuleMatchKind, TextRulesKey, TextRulesKind,
        TextRulesSelection,
    };
    use std::collections::BTreeSet;

    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);

    let rid = uid(211, 1);
    let cid = uid(211, 2);
    let ch_pub_id = uid(211, 3);
    let ch_priv_id = uid(211, 4);
    let room_id = uid(211, 5);
    let orphan_ch_id = uid(211, 99);
    let rule_1_id = uid(211, 10);
    let rule_2_id = uid(211, 11);

    let text_rules_row = TextRulesMigrationRow {
        rules: vec![
            TextRuleMigrationEntry {
                id: rule_1_id,
                phrase: "spam".to_owned(),
                look_in: "messageOrSender".to_owned(),
                match_kind: "contains".to_owned(),
            },
            TextRuleMigrationEntry {
                id: uid(211, 12),
                phrase: "   ".to_owned(),
                look_in: "message".to_owned(),
                match_kind: "contains".to_owned(),
            },
            TextRuleMigrationEntry {
                id: rule_1_id,
                phrase: "duplicate-id-ignored".to_owned(),
                look_in: "sender".to_owned(),
                match_kind: "wholeField".to_owned(),
            },
            TextRuleMigrationEntry {
                id: rule_2_id,
                phrase: "Bot99".to_owned(),
                look_in: "sender".to_owned(),
                match_kind: "whole_field".to_owned(),
            },
        ],
        selections: vec![
            TextRulesSelectionMigrationEntry {
                kind: "publicChannel".to_owned(),
                mode: "off".to_owned(),
                fixed_keys: Vec::new(),
            },
            TextRulesSelectionMigrationEntry {
                kind: "hashtag_channel".to_owned(),
                mode: "all".to_owned(),
                fixed_keys: Vec::new(),
            },
            TextRulesSelectionMigrationEntry {
                kind: "privateChannel".to_owned(),
                mode: "fixed".to_owned(),
                fixed_keys: vec![
                    TextRulesKeyMigrationEntry {
                        radio_id: rid,
                        conversation_id: ch_priv_id,
                    },
                    TextRulesKeyMigrationEntry {
                        radio_id: rid,
                        conversation_id: orphan_ch_id,
                    },
                ],
            },
            TextRulesSelectionMigrationEntry {
                kind: "directMessage".to_owned(),
                mode: "fixed".to_owned(),
                fixed_keys: vec![TextRulesKeyMigrationEntry {
                    radio_id: rid,
                    conversation_id: cid,
                }],
            },
            TextRulesSelectionMigrationEntry {
                kind: "room".to_owned(),
                mode: "fixed".to_owned(),
                fixed_keys: vec![TextRulesKeyMigrationEntry {
                    radio_id: rid,
                    conversation_id: room_id,
                }],
            },
        ],
    };

    // Verify JSON round-trip with both snake_case and camelCase field aliases.
    let json_payload = serde_json::to_string(&[text_rules_row]).unwrap();
    let parsed_rows: Vec<TextRulesMigrationRow> = serde_json::from_str(&json_payload).unwrap();

    // Ingest TextRules BEFORE Devices/Contacts/Channels/RemoteNodeSessions to prove batch-order independence.
    let mut w = LocalMigrationWriter::create(&paths, 1_700_007_000.0).unwrap();
    assert_eq!(w.ingest_text_rules_batch(&parsed_rows, &cancel).unwrap(), 1);
    w.ingest_devices_batch(&[device_row(uid(211, 20), rid, vec![0x92; 32])], &cancel)
        .unwrap();
    w.ingest_contacts_batch(&[contact_row(cid, rid, vec![0x44; 32])], &cancel)
        .unwrap();
    let mut ch_pub = channel_row(ch_pub_id, rid, 0);
    ch_pub.name = "Public".to_owned();
    ch_pub.secret = mc1_store::PUBLIC_CHANNEL_SECRET.to_vec();
    let mut ch_priv = channel_row(ch_priv_id, rid, 1);
    ch_priv.name = "SecretOps".to_owned();
    ch_priv.secret = vec![0x77; 16];
    w.ingest_channels_batch(&[ch_pub, ch_priv], &cancel)
        .unwrap();
    let mut room = session_row(room_id, rid, vec![0x55; 32]);
    room.role_raw_value = 3;
    w.ingest_remote_node_sessions_batch(&[room], &cancel)
        .unwrap();
    w.finalize("fp-text-rules-roundtrip", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let rid = derive_radio_id(&[0x92; 32]);
    let cid = derive_contact_id(&rid, &[0x44; 32]);
    let ch_priv_id = derive_channel_id(&rid, &[0x77; 16]);
    let room_id = derive_room_membership_id(&rid, &[0x55; 32]);
    let pref = store.fetch_text_rules_preference().unwrap();
    assert_eq!(
        pref.rules(),
        &[
            TextRule {
                id: rule_1_id,
                phrase: "spam".to_owned(),
                look_in: TextRuleLookIn::MessageOrSender,
                match_kind: TextRuleMatchKind::Contains,
            },
            TextRule {
                id: rule_2_id,
                phrase: "Bot99".to_owned(),
                look_in: TextRuleLookIn::Sender,
                match_kind: TextRuleMatchKind::WholeField,
            },
        ]
    );
    assert_eq!(
        pref.selection(TextRulesKind::PublicChannel),
        &TextRulesSelection::Off
    );
    assert_eq!(
        pref.selection(TextRulesKind::HashtagChannel),
        &TextRulesSelection::All
    );
    assert_eq!(
        pref.selection(TextRulesKind::PrivateChannel),
        &TextRulesSelection::Fixed(BTreeSet::from([TextRulesKey {
            radio_id: rid,
            conversation_id: ch_priv_id,
        }]))
    );
    assert_eq!(
        pref.selection(TextRulesKind::DirectMessage),
        &TextRulesSelection::Fixed(BTreeSet::from([TextRulesKey {
            radio_id: rid,
            conversation_id: cid,
        }]))
    );
    assert_eq!(
        pref.selection(TextRulesKind::Room),
        &TextRulesSelection::Fixed(BTreeSet::from([TextRulesKey {
            radio_id: rid,
            conversation_id: room_id,
        }]))
    );
    store
        .with_read(|conn| {
            for (key, exp_json) in [
                ("text_rules_selection.public_channel", "\"off\""),
                ("text_rules_selection.hashtag_channel", "\"all\""),
                ("text_rules_selection.private_channel", "\"fixed\""),
                ("text_rules_selection.direct_message", "\"fixed\""),
                ("text_rules_selection.room", "\"fixed\""),
            ] {
                let val: String = conn.query_row(
                    "SELECT value_json FROM user_preferences WHERE key = ?1;",
                    [key],
                    |r| r.get(0),
                )?;
                assert_eq!(val, exp_json, "{key}");
            }
            let legacy_meta: i64 = conn.query_row(
                "SELECT COUNT(*) FROM store_meta WHERE key LIKE 'text_rules_selection.%';",
                [],
                |r| r.get(0),
            )?;
            assert_eq!(legacy_meta, 0);
            Ok(())
        })
        .unwrap();
}

#[test]
fn migration_derives_watermarks_for_initial_sync_splits_same_second_bursts_skewed_rooms_and_split_statuses()
 {
    use mc1_store::backup::dto::{
        BroadcastDeliveryStatus, DmDeliveryStatus, MessageStatus, RoomMessageStatus,
    };
    use mc1_store::store::messages::{MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING};

    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);

    let rid = uid(230, 1);
    let cid_initial_sync = uid(230, 2);
    let cid_burst = uid(230, 3);
    let cid_read_legacy_false = uid(230, 4);
    let ch_partial_id = uid(230, 5);
    let room_skew_id = uid(230, 6);

    let mut c_init = contact_row(cid_initial_sync, rid, vec![0xB1; 32]);
    c_init.unread_count = 2;
    c_init.unread_mention_count = 2;

    let mut c_burst = contact_row(cid_burst, rid, vec![0xB2; 32]);
    c_burst.unread_count = 2;
    c_burst.unread_mention_count = 0;

    let mut c_read = contact_row(cid_read_legacy_false, rid, vec![0xB3; 32]);
    c_read.unread_count = 0;
    c_read.unread_mention_count = 0;

    let mut ch_partial = channel_row(ch_partial_id, rid, 0);
    ch_partial.unread_count = 2;
    ch_partial.unread_mention_count = 0;

    let mut room_skew = session_row(room_skew_id, rid, vec![0xB4; 32]);
    room_skew.role_raw_value = 3;
    room_skew.unread_count = 1;

    // 1.x InitialSync partial unread_count split: 6 incoming messages sharing one anchor sort_date,
    // all with legacy is_read = false, contact.unread_count = 2.
    let mut all_msgs = Vec::new();
    let init_ids: Vec<[u8; 16]> = (0u16..6).map(|i| uid(231, i)).collect();
    for (i, &mid) in init_ids.iter().enumerate() {
        let mut m = message_row(mid, rid, Some(cid_initial_sync));
        m.channel_index = None;
        m.direction_raw_value = MESSAGE_DIRECTION_INCOMING;
        m.status_raw_value = 3;
        m.is_read = false;
        m.sort_date = 1_700_100_000.0;
        m.timestamp = 1_700_100_000;
        m.created_at = 1_700_100_000.0;
        m.text = format!("init-sync-{i}");
        m.contains_self_mention = i == 1 || i == 5;
        m.mention_seen = false;
        all_msgs.push(m);
    }

    // Same-second inbound burst: 5 incoming messages with identical sort_date/timestamp/created_at,
    // ingested in reverse id order to verify canonical display-order sequencing.
    let burst_ids: Vec<[u8; 16]> = (0u16..5).map(|i| uid(232, i)).collect();
    for (i, &mid) in burst_ids.iter().enumerate().rev() {
        let mut m = message_row(mid, rid, Some(cid_burst));
        m.channel_index = None;
        m.direction_raw_value = MESSAGE_DIRECTION_INCOMING;
        m.status_raw_value = 2;
        m.is_read = i < 3;
        m.sort_date = 1_700_200_000.0;
        m.timestamp = 1_700_200_000;
        m.created_at = 1_700_200_000.0;
        m.text = format!("same-sec-burst-{i}");
        m.contains_self_mention = false;
        all_msgs.push(m);
    }

    // Read contact with unread_count = 0 but legacy is_read = false + outgoing DM statuses.
    let dm_read_id = uid(233, 1);
    let dm_out_deliv_id = uid(233, 2);
    let dm_out_retry_id = uid(233, 3);
    {
        let mut m = message_row(dm_read_id, rid, Some(cid_read_legacy_false));
        m.channel_index = None;
        m.direction_raw_value = MESSAGE_DIRECTION_INCOMING;
        m.status_raw_value = 3;
        m.is_read = false;
        m.sort_date = 1_700_300_001.0;
        m.timestamp = 1_700_300_001;
        m.created_at = 1_700_300_001.0;
        all_msgs.push(m);

        let mut out_d = message_row(dm_out_deliv_id, rid, Some(cid_read_legacy_false));
        out_d.channel_index = None;
        out_d.direction_raw_value = MESSAGE_DIRECTION_OUTGOING;
        out_d.status_raw_value = 3;
        out_d.sort_date = 1_700_300_002.0;
        out_d.timestamp = 1_700_300_002;
        out_d.created_at = 1_700_300_002.0;
        all_msgs.push(out_d);

        let mut out_r = message_row(dm_out_retry_id, rid, Some(cid_read_legacy_false));
        out_r.channel_index = None;
        out_r.direction_raw_value = MESSAGE_DIRECTION_OUTGOING;
        out_r.status_raw_value = 5;
        out_r.sort_date = 1_700_300_003.0;
        out_r.timestamp = 1_700_300_003;
        out_r.created_at = 1_700_300_003.0;
        all_msgs.push(out_r);
    }

    // Channel with 5 incoming rows (all legacy is_read = true) + unread_count = 2 + outgoing legacy
    // status 3 (Delivered) which must upcast to ChannelOutgoing(Sent).
    let ch_in_ids: Vec<[u8; 16]> = (0u16..5).map(|i| uid(234, i)).collect();
    for (i, &mid) in ch_in_ids.iter().enumerate() {
        let mut m = message_row(mid, rid, None);
        m.channel_index = Some(0);
        m.direction_raw_value = MESSAGE_DIRECTION_INCOMING;
        m.status_raw_value = 2;
        m.is_read = true;
        m.sort_date = 1_700_400_000.0 + (i as f64);
        m.timestamp = 1_700_400_000 + i as u32;
        m.created_at = 1_700_400_000.0 + (i as f64);
        m.text = format!("ch-partial-{i}");
        m.contains_self_mention = i == 4;
        m.mention_seen = false;
        all_msgs.push(m);
    }
    let ch_out_id = uid(234, 99);
    {
        let mut ch_out = message_row(ch_out_id, rid, None);
        ch_out.channel_index = Some(0);
        ch_out.direction_raw_value = MESSAGE_DIRECTION_OUTGOING;
        ch_out.status_raw_value = 3;
        ch_out.sort_date = 1_700_400_002.5;
        ch_out.timestamp = 1_700_400_002;
        ch_out.created_at = 1_700_400_002.5;
        all_msgs.push(ch_out);
    }

    // Skewed room timestamps: ingested out of timestamp order + outgoing status 3 -> Outgoing(Sent).
    let rm_2000 = uid(235, 1);
    let rm_1000 = uid(235, 2);
    let rm_1500 = uid(235, 3);
    let rm_3000 = uid(235, 4);
    let rm_self_out = uid(235, 5);
    let mk_rm = |id, ts: u32, created: f64, is_self: bool, status_raw: i64| {
        let mut rm = room_msg_row(id, room_skew_id);
        rm.timestamp = ts;
        rm.created_at = created;
        rm.is_from_self = is_self;
        rm.status_raw_value = status_raw;
        rm.deduplication_key = format!("skew-rm-{ts}-{is_self}");
        rm
    };
    let room_msgs = vec![
        mk_rm(rm_2000, 1_700_502_000, 1_700_500_001.0, false, 2),
        mk_rm(rm_1000, 1_700_501_000, 1_700_500_002.0, false, 3),
        mk_rm(rm_self_out, 1_700_501_200, 1_700_500_003.0, true, 3),
        mk_rm(rm_1500, 1_700_501_500, 1_700_500_004.0, false, 2),
        mk_rm(rm_3000, 1_700_503_000, 1_700_500_005.0, false, 2),
    ];

    let mut w = LocalMigrationWriter::create(&paths, 1_700_600_000.0).unwrap();
    w.ingest_devices_batch(&[device_row(uid(230, 10), rid, vec![0xB0; 32])], &cancel)
        .unwrap();
    w.ingest_contacts_batch(&[c_init, c_burst, c_read], &cancel)
        .unwrap();
    w.ingest_channels_batch(&[ch_partial], &cancel).unwrap();
    w.ingest_messages_batch(&all_msgs, &cancel).unwrap();
    w.ingest_remote_node_sessions_batch(&[room_skew], &cancel)
        .unwrap();
    w.ingest_room_messages_batch(&room_msgs, &cancel).unwrap();
    w.finalize("fp-watermarks-bursts-skew", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let rid = derive_radio_id(&[0xB0; 32]);
    let cid_initial_sync = derive_contact_id(&rid, &[0xB1; 32]);
    let cid_burst = derive_contact_id(&rid, &[0xB2; 32]);
    let cid_read_legacy_false = derive_contact_id(&rid, &[0xB3; 32]);
    let ch_partial_id = derive_channel_id(&rid, &[0xAA; 16]);
    let room_skew_id = derive_room_membership_id(&rid, &[0xB4; 32]);

    // 1. InitialSync partial unread_count split: first 4 read, last 2 unread, 1 unread mention.
    let got_init = store
        .fetch_contact_without_avatar_by_id(cid_initial_sync)
        .unwrap()
        .unwrap();
    assert_eq!(got_init.unread_count, 2);
    assert_eq!(got_init.unread_mention_count, 1);
    let init_msgs = store
        .fetch_dm_message_window(rid, cid_initial_sync, None, 20)
        .unwrap()
        .messages;
    assert_eq!(init_msgs.len(), 6);
    assert!(
        init_msgs
            .windows(2)
            .all(|w| w[0].admitted_seq < w[1].admitted_seq)
    );
    assert_eq!(
        (
            got_init.last_read_sort_date_ms,
            got_init.last_read_message_id
        ),
        (Some(init_msgs[3].sort_date_ms), Some(init_msgs[3].id))
    );
    assert!(
        (init_msgs[4].sort_date_ms, init_msgs[4].id) > (init_msgs[3].sort_date_ms, init_msgs[3].id)
            && (init_msgs[5].sort_date_ms, init_msgs[5].id)
                > (init_msgs[3].sort_date_ms, init_msgs[3].id)
    );
    assert_eq!(
        store
            .newest_unread_incoming_message(cid_initial_sync)
            .unwrap()
            .map(|m| m.id),
        Some(init_msgs[5].id)
    );

    // 2. Same-second inbound burst: ordered by id despite reverse ingest; first 3 <= wm, last 2 > wm.
    let got_burst = store
        .fetch_contact_without_avatar_by_id(cid_burst)
        .unwrap()
        .unwrap();
    assert_eq!(got_burst.unread_count, 2);
    let burst_msgs = store
        .fetch_dm_message_window(rid, cid_burst, None, 20)
        .unwrap()
        .messages;
    assert_eq!(burst_msgs.len(), 5);
    assert!(
        burst_msgs
            .windows(2)
            .all(|w| w[0].admitted_seq < w[1].admitted_seq)
    );
    assert_eq!(
        (
            got_burst.last_read_sort_date_ms,
            got_burst.last_read_message_id,
        ),
        (Some(burst_msgs[2].sort_date_ms), Some(burst_msgs[2].id))
    );

    // 3. Read contact with legacy is_read=false + split status upcasts.
    let got_read = store
        .fetch_contact_without_avatar_by_id(cid_read_legacy_false)
        .unwrap()
        .unwrap();
    assert_eq!(got_read.unread_count, 0);
    assert_eq!(got_read.unread_mention_count, 0);
    let read_msgs = store
        .fetch_dm_message_window(rid, cid_read_legacy_false, None, 20)
        .unwrap()
        .messages;
    let read_in = read_msgs.iter().find(|m| m.direction == 0).unwrap();
    let _out_d = read_msgs
        .iter()
        .find(|m| m.status == MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered))
        .unwrap();
    let out_r = read_msgs
        .iter()
        .find(|m| m.status == MessageStatus::DmOutgoing(DmDeliveryStatus::Pending))
        .unwrap();
    assert_eq!(read_in.status, MessageStatus::Received);
    assert_eq!(
        (
            got_read.last_read_sort_date_ms,
            got_read.last_read_message_id
        ),
        (Some(out_r.sort_date_ms), Some(out_r.id))
    );
    assert!(
        store
            .newest_unread_incoming_message(cid_read_legacy_false)
            .unwrap()
            .is_none()
    );

    // 4. Channel partial split + BroadcastDeliveryStatus upcast (legacy 3 -> Sent).
    let got_ch = store.fetch_channel_by_id(ch_partial_id).unwrap().unwrap();
    assert_eq!(got_ch.unread_count, 2);
    assert_eq!(got_ch.unread_mention_count, 1);
    let ch_all = store
        .fetch_channel_message_window(rid, ch_partial_id, None, 20)
        .unwrap()
        .messages;
    let ch_out = ch_all.iter().find(|m| m.direction == 1).unwrap();
    assert_eq!(
        ch_out.status,
        MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent)
    );
    let ch_in_msgs: Vec<_> = ch_all.iter().filter(|m| m.direction == 0).collect();
    assert!(
        ch_in_msgs[2].admitted_seq < ch_out.admitted_seq
            && ch_out.admitted_seq < ch_in_msgs[3].admitted_seq
    );
    assert_eq!(
        (got_ch.last_read_sort_date_ms, got_ch.last_read_message_id),
        (Some(ch_out.sort_date_ms), Some(ch_out.id))
    );
    assert!(
        (ch_in_msgs[3].sort_date_ms, ch_in_msgs[3].id) > (ch_out.sort_date_ms, ch_out.id)
            && (ch_in_msgs[4].sort_date_ms, ch_in_msgs[4].id) > (ch_out.sort_date_ms, ch_out.id)
    );

    // 5. Skewed room timestamps: canonical timestamp order + RoomMessageStatus upcast.
    let got_room = store
        .fetch_room_membership_by_id(room_skew_id)
        .unwrap()
        .unwrap();
    assert_eq!(got_room.unread_count, 1);
    let rms = store
        .fetch_room_messages_for_radio(rid, room_skew_id, None, None)
        .unwrap();
    assert_eq!(rms.len(), 5);
    let (s_1000, s_self, s_1500, s_2000, s_3000) = (&rms[0], &rms[1], &rms[2], &rms[3], &rms[4]);
    assert_eq!(s_1000.status, RoomMessageStatus::Received);
    assert_eq!(
        s_self.status,
        RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent)
    );
    assert!(
        s_1000.admitted_seq < s_self.admitted_seq
            && s_self.admitted_seq < s_1500.admitted_seq
            && s_1500.admitted_seq < s_2000.admitted_seq
            && s_2000.admitted_seq < s_3000.admitted_seq
    );
    assert_eq!(
        (
            got_room.last_read_sort_date_ms,
            got_room.last_read_message_id
        ),
        (Some(i64::from(s_2000.timestamp) * 1_000), Some(s_2000.id))
    );

    // 6. local_admitted_seq_counter.high_water >= max(admitted_seq) across both tables.
    let (high_water, max_m, max_rm): (i64, i64, i64) = store
        .with_read(|conn| {
            Ok((
                conn.query_row(
                    "SELECT high_water FROM local_admitted_seq_counter WHERE singleton = 1;",
                    [],
                    |r| r.get(0),
                )?,
                conn.query_row("SELECT MAX(admitted_seq) FROM messages;", [], |r| r.get(0))?,
                conn.query_row("SELECT MAX(admitted_seq) FROM room_messages;", [], |r| {
                    r.get(0)
                })?,
            ))
        })
        .unwrap();
    assert!(high_water > 0 && high_water >= max_m && high_water >= max_rm);
}

#[test]
fn migration_splits_1x_remote_sessions_room_authors_and_sync_cursors() {
    use mc1_store::backup::dto::{BroadcastDeliveryStatus, RoomMessageStatus, RoomPostAuthor};
    use mc1_store::store::rooms::{
        REMOTE_NODE_ROLE_REPEATER, REMOTE_NODE_ROLE_ROOM_SERVER, REMOTE_NODE_ROLE_SENSOR,
        ROOM_PERMISSION_ADMIN, ROOM_PERMISSION_GUEST, ROOM_PERMISSION_READ_WRITE,
    };

    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);

    let rid = uid(240, 1);
    let orphan_rid = uid(240, 99);
    let admin_room_id = uid(241, 1);
    let guest_room_id = uid(241, 2);
    let repeater_id = uid(241, 3);
    let sensor_id = uid(241, 4);
    let orphan_room_id = uid(241, 5);

    let mut w = LocalMigrationWriter::create(&paths, 1_700_700_000.0).unwrap();
    w.ingest_devices_batch(&[device_row(uid(240, 10), rid, vec![0xD0; 32])], &cancel)
        .unwrap();

    let mut invalid_role = session_row(uid(241, 90), rid, vec![0xD9; 32]);
    invalid_role.role_raw_value = 1;
    assert!(matches!(
        w.ingest_remote_node_sessions_batch(&[invalid_role], &cancel),
        Err(StorageError::InvalidData(_))
    ));
    let mut invalid_perm = session_row(uid(241, 91), rid, vec![0xDA; 32]);
    invalid_perm.permission_level_raw_value = 3;
    assert!(matches!(
        w.ingest_remote_node_sessions_batch(&[invalid_perm], &cancel),
        Err(StorageError::InvalidData(_))
    ));

    let mut admin_room = session_row(admin_room_id, rid, vec![0xD1; 32]);
    admin_room.name = "OpsRoom".to_owned();
    admin_room.role_raw_value = REMOTE_NODE_ROLE_ROOM_SERVER;
    admin_room.permission_level_raw_value = ROOM_PERMISSION_ADMIN;
    admin_room.last_sync_timestamp = 1_700_700_555;
    admin_room.unread_count = 1;
    admin_room.last_connected_date = Some(1_700_700_400.0);

    let mut guest_room = session_row(guest_room_id, rid, vec![0xD2; 32]);
    guest_room.name = "Lobby".to_owned();
    guest_room.role_raw_value = REMOTE_NODE_ROLE_ROOM_SERVER;
    guest_room.permission_level_raw_value = ROOM_PERMISSION_GUEST;
    guest_room.last_sync_timestamp = 0;
    guest_room.unread_count = 0;

    let mut repeater = session_row(repeater_id, rid, vec![0xD3; 32]);
    repeater.name = "RidgeRepeater".to_owned();
    repeater.role_raw_value = REMOTE_NODE_ROLE_REPEATER;
    repeater.permission_level_raw_value = ROOM_PERMISSION_ADMIN;

    let mut sensor = session_row(sensor_id, rid, vec![0xD4; 32]);
    sensor.name = "SummitSensor".to_owned();
    sensor.role_raw_value = REMOTE_NODE_ROLE_SENSOR;
    sensor.permission_level_raw_value = ROOM_PERMISSION_READ_WRITE;

    let mut orphan_room = session_row(orphan_room_id, orphan_rid, vec![0xD5; 32]);
    orphan_room.name = "OrphanRoom".to_owned();
    orphan_room.role_raw_value = REMOTE_NODE_ROLE_ROOM_SERVER;
    orphan_room.permission_level_raw_value = ROOM_PERMISSION_ADMIN;
    orphan_room.last_sync_timestamp = 1_700_700_123;

    w.ingest_remote_node_sessions_batch(
        &[admin_room, guest_room, repeater, sensor, orphan_room],
        &cancel,
    )
    .unwrap();

    let rm_self_id = uid(242, 1);
    let rm_remote_id = uid(242, 2);
    let rm_zero_prefix_id = uid(242, 3);
    let rm_short_prefix_id = uid(242, 4);

    let mut rm_self = room_msg_row(rm_self_id, admin_room_id);
    rm_self.is_from_self = true;
    rm_self.author_name = Some("Me".to_owned());
    rm_self.author_key_prefix = vec![0xAA, 0xBB, 0xCC, 0xDD];
    rm_self.timestamp = 1_700_700_100;
    rm_self.created_at = 1_700_700_100.0;
    rm_self.status_raw_value = 2;
    rm_self.deduplication_key = "dk-self".to_owned();

    let mut rm_remote = room_msg_row(rm_remote_id, admin_room_id);
    rm_remote.is_from_self = false;
    rm_remote.author_name = Some("Carol".to_owned());
    rm_remote.author_key_prefix = vec![0xDE, 0xAD, 0xBE, 0xEF];
    rm_remote.timestamp = 1_700_700_200;
    rm_remote.created_at = 1_700_700_200.0;
    rm_remote.status_raw_value = 2;
    rm_remote.deduplication_key = "dk-remote".to_owned();

    let mut rm_zero = room_msg_row(rm_zero_prefix_id, admin_room_id);
    rm_zero.is_from_self = false;
    rm_zero.author_name = Some("ZeroSig".to_owned());
    rm_zero.author_key_prefix = vec![0, 0, 0, 0];
    rm_zero.timestamp = 1_700_700_300;
    rm_zero.created_at = 1_700_700_300.0;
    rm_zero.status_raw_value = 2;
    rm_zero.deduplication_key = "dk-zero".to_owned();

    let mut rm_short = room_msg_row(rm_short_prefix_id, admin_room_id);
    rm_short.is_from_self = false;
    rm_short.author_name = None;
    rm_short.author_key_prefix = vec![0x12, 0x34];
    rm_short.timestamp = 1_700_700_400;
    rm_short.created_at = 1_700_700_400.0;
    rm_short.status_raw_value = 2;
    rm_short.deduplication_key = "dk-short".to_owned();

    w.ingest_room_messages_batch(&[rm_self, rm_remote, rm_zero, rm_short], &cancel)
        .unwrap();
    w.finalize("fp-rooms-vs-admin-split", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let rid = derive_radio_id(&[0xD0; 32]);
    let admin_room_id = derive_room_membership_id(&rid, &[0xD1; 32]);
    let guest_room_id = derive_room_membership_id(&rid, &[0xD2; 32]);
    let repeater_id = derive_remote_admin_target_id(&rid, &[0xD3; 32]);
    let sensor_id = derive_remote_admin_target_id(&rid, &[0xD4; 32]);

    let got_admin_mem = store
        .fetch_room_membership_by_id(admin_room_id)
        .unwrap()
        .unwrap();
    assert_eq!(got_admin_mem.name, "OpsRoom");
    assert_eq!(got_admin_mem.permission_level, ROOM_PERMISSION_ADMIN);
    assert_eq!(got_admin_mem.last_sync_timestamp, 1_700_700_555);
    assert_eq!(got_admin_mem.unread_count, 1);

    let got_admin_target = store
        .fetch_remote_admin_target_by_public_key(rid, &[0xD1; 32])
        .unwrap()
        .unwrap();
    assert_ne!(got_admin_target.id, admin_room_id);
    assert_eq!(got_admin_target.id[6] >> 4, 5);
    assert_eq!(got_admin_target.id[8] >> 6, 2);
    assert_eq!(got_admin_target.role, REMOTE_NODE_ROLE_ROOM_SERVER);
    assert_eq!(got_admin_target.permission_level, ROOM_PERMISSION_ADMIN);
    assert_eq!(got_admin_target.name, "OpsRoom");
    assert_eq!(got_admin_target.last_connected_ms, Some(1_700_700_400_000));

    let got_guest_mem = store
        .fetch_room_membership_by_id(guest_room_id)
        .unwrap()
        .unwrap();
    assert_eq!(got_guest_mem.name, "Lobby");
    assert_eq!(got_guest_mem.permission_level, ROOM_PERMISSION_GUEST);
    assert_eq!(got_guest_mem.last_sync_timestamp, 0);
    assert!(
        store
            .fetch_remote_admin_target_by_public_key(rid, &[0xD2; 32])
            .unwrap()
            .is_none()
    );

    assert!(
        store
            .fetch_room_membership_by_id(repeater_id)
            .unwrap()
            .is_none()
    );
    let got_repeater = store
        .fetch_remote_admin_target_by_id(repeater_id)
        .unwrap()
        .unwrap();
    assert_eq!(got_repeater.name, "RidgeRepeater");
    assert_eq!(got_repeater.role, REMOTE_NODE_ROLE_REPEATER);
    assert_eq!(got_repeater.permission_level, ROOM_PERMISSION_ADMIN);

    assert!(
        store
            .fetch_room_membership_by_id(sensor_id)
            .unwrap()
            .is_none()
    );
    let got_sensor = store
        .fetch_remote_admin_target_by_id(sensor_id)
        .unwrap()
        .unwrap();
    assert_eq!(got_sensor.name, "SummitSensor");
    assert_eq!(got_sensor.role, REMOTE_NODE_ROLE_SENSOR);
    assert_eq!(got_sensor.permission_level, ROOM_PERMISSION_READ_WRITE);

    let admin_rms = store
        .fetch_room_messages_for_radio(rid, admin_room_id, None, None)
        .unwrap();
    let got_self = admin_rms
        .iter()
        .find(|m| m.deduplication_key == "dk-self")
        .unwrap();
    assert_eq!(got_self.room_membership_id, admin_room_id);
    assert_eq!(got_self.author, RoomPostAuthor::SelfLocal);
    assert_eq!(got_self.author_name, None);
    assert_eq!(
        got_self.status,
        RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent)
    );

    let got_remote = admin_rms
        .iter()
        .find(|m| m.deduplication_key == "dk-remote")
        .unwrap();
    assert_eq!(
        got_remote.author,
        RoomPostAuthor::Remote {
            prefix: Some([0xDE, 0xAD, 0xBE, 0xEF]),
        }
    );
    assert_eq!(got_remote.author_name.as_deref(), Some("Carol"));
    assert_eq!(got_remote.status, RoomMessageStatus::Received);

    let got_zero = admin_rms
        .iter()
        .find(|m| m.deduplication_key == "dk-zero")
        .unwrap();
    assert_eq!(got_zero.author, RoomPostAuthor::Remote { prefix: None });
    assert_eq!(got_zero.author_name.as_deref(), Some("ZeroSig"));

    let got_short = admin_rms
        .iter()
        .find(|m| m.deduplication_key == "dk-short")
        .unwrap();
    assert_eq!(got_short.author, RoomPostAuthor::Remote { prefix: None });
    assert_eq!(got_short.author_name, None);
    assert_eq!(
        (
            got_admin_mem.last_read_sort_date_ms,
            got_admin_mem.last_read_message_id,
        ),
        (
            Some(i64::from(got_zero.timestamp) * 1_000),
            Some(got_zero.id)
        )
    );
    assert!(got_short.admitted_seq > got_zero.admitted_seq);

    store
        .with_read(|conn| {
            let mut fk = conn.prepare("PRAGMA foreign_key_check;")?;
            assert_eq!(fk.query_map([], |_| Ok(()))?.count(), 0);
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT COUNT(*) FROM local_room_sync_cursors;",
                    [],
                    |r| r.get(0)
                )?,
                1
            );
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT last_sync_timestamp_secs FROM local_room_sync_cursors WHERE room_membership_id = ?1;",
                    [&admin_room_id[..]],
                    |r| r.get(0)
                )?,
                1_700_700_555
            );
            assert_eq!(
                conn.query_row::<i64, _, _>("SELECT COUNT(*) FROM room_memberships;", [], |r| r
                    .get(0))?,
                2
            );
            assert_eq!(
                conn.query_row::<i64, _, _>(
                    "SELECT COUNT(*) FROM remote_admin_targets;",
                    [],
                    |r| r.get(0)
                )?,
                3
            );
            Ok(())
        })
        .unwrap();
}

#[test]
fn migration_splits_1x_multi_modality_snapshots_and_upcasts_lpp_sensors() {
    use base64::Engine as _;
    use base64::engine::general_purpose::STANDARD as B64;
    use mc1_store::backup::dto::{LppSensorType, SnapshotSampleKind};
    use mc1_store::migration::NodeStatusSnapshotMigrationRow;

    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);

    let rid = uid(250, 1);
    let remote_pk = vec![0xE5; 32];
    let combined_id = uid(251, 1);
    let empty_id = uid(251, 2);

    let combined_json = serde_json::json!([{
        "id": mc1_codecs::format_uuid_upper(&combined_id),
        "timestamp": 1_700_800_000.0,
        "node_public_key": B64.encode(&remote_pk),
        "self_radio_id": null,
        "battery_millivolts": 4050,
        "last_snr": 5.25,
        "last_rssi": -82,
        "noise_floor": -108,
        "uptime_seconds": 3600,
        "rx_airtime_seconds": 45,
        "packets_sent": 10,
        "packets_received": 20,
        "receive_errors": 0,
        "sent_direct": 4,
        "sent_flood": 6,
        "received_direct": 8,
        "received_flood": 12,
        "direct_duplicates": 0,
        "flood_duplicates": 1,
        "posted_count": null,
        "post_push_count": null,
        "neighbor_snapshots": [{
            "publicKeyPrefix": B64.encode([0x11u8, 0x22, 0x33, 0x44]),
            "secondsAgo": 18,
            "snr": 6.5
        }],
        "telemetry_entries": [
            { "channel": 1, "type": "Voltage", "value": 3.87 },
            { "channel": 1, "type": "Temperature", "value": 22.4 },
            { "channel": 1, "type": "Temperature", "value": 31.2 },
            { "channel": 2, "type": "Temperature-MCU", "value": 34.0 },
            { "channel": 3, "type": "Pressure", "value": 1013.25 },
            { "channel": 4, "type": "UnknownLegacySensor", "value": 99.0 }
        ],
        "latitude": 37.7749,
        "longitude": -122.4194,
        "altitude": 42.5
    }, {
        "id": mc1_codecs::format_uuid_upper(&empty_id),
        "timestamp": 1_700_800_100.0,
        "node_public_key": B64.encode(&remote_pk),
        "self_radio_id": null,
        "battery_millivolts": null,
        "last_snr": null,
        "last_rssi": null,
        "noise_floor": null,
        "uptime_seconds": null,
        "rx_airtime_seconds": null,
        "packets_sent": null,
        "packets_received": null,
        "receive_errors": null,
        "sent_direct": null,
        "sent_flood": null,
        "received_direct": null,
        "received_flood": null,
        "direct_duplicates": null,
        "flood_duplicates": null,
        "posted_count": null,
        "post_push_count": null,
        "neighbor_snapshots": null,
        "telemetry_entries": null,
        "latitude": null,
        "longitude": null,
        "altitude": null
    }]);
    let parsed: Vec<NodeStatusSnapshotMigrationRow> =
        serde_json::from_value(combined_json).unwrap();

    let mut w = LocalMigrationWriter::create(&paths, 1_700_800_500.0).unwrap();
    w.ingest_devices_batch(&[device_row(uid(250, 10), rid, vec![0xE0; 32])], &cancel)
        .unwrap();
    assert_eq!(
        w.ingest_node_status_snapshots_batch(&parsed, &cancel)
            .unwrap(),
        5
    );
    w.finalize("fp-snapshot-modality-split", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let all_snaps = store.fetch_node_status_snapshots(&remote_pk, None).unwrap();
    assert_eq!(all_snaps.len(), 5);

    let status_snap = all_snaps
        .iter()
        .find(|s| s.id == combined_id)
        .expect("primary combined snapshot keeps original id for Status modality");
    assert_eq!(status_snap.sample_kind, SnapshotSampleKind::Status);
    assert_eq!(status_snap.timestamp_ms, 1_700_800_000_000);
    assert_eq!(status_snap.battery_millivolts, Some(4050));
    assert_eq!(status_snap.last_snr, Some(5.25));
    assert_eq!(status_snap.last_rssi, Some(-82));
    assert_eq!(status_snap.uptime_seconds, Some(3600));
    assert!(status_snap.telemetry_entries.is_none());
    assert!(status_snap.neighbor_snapshots.is_none());
    assert!(status_snap.latitude.is_none());

    let tel_snap = store
        .fetch_latest_node_status_snapshot_by_kind(&remote_pk, SnapshotSampleKind::Telemetry)
        .unwrap()
        .unwrap();
    assert_ne!(tel_snap.id, combined_id);
    assert_eq!(tel_snap.sample_kind, SnapshotSampleKind::Telemetry);
    assert_eq!(tel_snap.battery_millivolts, Some(3870));
    assert!(tel_snap.uptime_seconds.is_none());
    let entries = tel_snap.telemetry_entries.as_deref().unwrap();
    assert_eq!(entries.len(), 5);
    assert_eq!(entries[0].channel, 1);
    assert_eq!(entries[0].sensor_type, LppSensorType::Voltage);
    assert!(!entries[0].is_mcu_temperature);
    assert_eq!(entries[1].channel, 1);
    assert_eq!(entries[1].sensor_type, LppSensorType::Temperature);
    assert!(!entries[1].is_mcu_temperature);
    assert_eq!(entries[2].channel, 1);
    assert_eq!(entries[2].sensor_type, LppSensorType::Temperature);
    assert!(entries[2].is_mcu_temperature);
    assert_eq!(entries[3].channel, 2);
    assert_eq!(entries[3].sensor_type, LppSensorType::Temperature);
    assert!(entries[3].is_mcu_temperature);
    assert_eq!(entries[4].channel, 3);
    assert_eq!(entries[4].sensor_type, LppSensorType::Barometer);
    assert!(!entries[4].is_mcu_temperature);

    let nb_snap = store
        .fetch_latest_node_status_snapshot_by_kind(&remote_pk, SnapshotSampleKind::Neighbors)
        .unwrap()
        .unwrap();
    assert_ne!(nb_snap.id, combined_id);
    assert_eq!(nb_snap.sample_kind, SnapshotSampleKind::Neighbors);
    assert_eq!(nb_snap.battery_millivolts, None);
    let neighbors = nb_snap.neighbor_snapshots.as_deref().unwrap();
    assert_eq!(neighbors.len(), 1);
    assert_eq!(neighbors[0].public_key_prefix, vec![0x11, 0x22, 0x33, 0x44]);
    assert_eq!(neighbors[0].seconds_ago, 18);
    assert_eq!(neighbors[0].snr, 6.5);

    let loc_snap = store
        .fetch_latest_node_status_snapshot_by_kind(&remote_pk, SnapshotSampleKind::LocationFix)
        .unwrap()
        .unwrap();
    assert_ne!(loc_snap.id, combined_id);
    assert_eq!(loc_snap.sample_kind, SnapshotSampleKind::LocationFix);
    assert_eq!(loc_snap.battery_millivolts, None);
    assert_eq!(loc_snap.latitude, Some(37.7749));
    assert_eq!(loc_snap.longitude, Some(-122.4194));
    assert_eq!(loc_snap.altitude, Some(42.5));

    let empty_snap = all_snaps
        .iter()
        .find(|s| s.id == empty_id)
        .expect("empty-modality snapshot falls back to Status");
    assert_eq!(empty_snap.sample_kind, SnapshotSampleKind::Status);
    assert_eq!(empty_snap.timestamp_ms, 1_700_800_100_000);
    assert_eq!(empty_snap.battery_millivolts, None);

    store
        .with_read(|conn| {
            let mut fk = conn.prepare("PRAGMA foreign_key_check;")?;
            assert_eq!(fk.query_map([], |_| Ok(()))?.count(), 0);
            Ok(())
        })
        .unwrap();
}

#[test]
fn migration_upcasts_saved_trace_paths_without_guessing_auto_return_and_normalizes_flood_scopes() {
    use mc1_store::{FloodScope, TraceHashWidth};

    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);
    let mut w = LocalMigrationWriter::create(&paths, 1_750_000_000.0).unwrap();

    let rid = uid(70, 1);
    let mut dev = device_row(uid(70, 2), rid, [0x70; 32].to_vec());
    dev.node_name = "MigratedRadio".to_owned();
    dev.default_flood_scope_name = Some("*".to_owned());
    w.ingest_devices_batch(&[dev], &cancel).unwrap();

    let mut ch_star = channel_row(uid(71, 1), rid, 1);
    ch_star.name = "StarSpecific".to_owned();
    ch_star.secret = [0x11; 16].to_vec();
    ch_star.flood_scope_mode_raw_value = "specific".to_owned();
    ch_star.region_scope = Some("*".to_owned());

    let mut ch_inherit_star = channel_row(uid(71, 2), rid, 2);
    ch_inherit_star.name = "StarInherit".to_owned();
    ch_inherit_star.secret = [0x22; 16].to_vec();
    ch_inherit_star.flood_scope_mode_raw_value = "inherit".to_owned();
    ch_inherit_star.region_scope = Some("*".to_owned());

    let mut ch_null_sentinel = channel_row(uid(71, 3), rid, 3);
    ch_null_sentinel.name = "NullSentinel".to_owned();
    ch_null_sentinel.secret = [0x33; 16].to_vec();
    ch_null_sentinel.flood_scope_mode_raw_value = "specific".to_owned();
    ch_null_sentinel.region_scope = Some("<null>".to_owned());

    let mut ch_named = channel_row(uid(71, 4), rid, 4);
    ch_named.name = "Cascadia".to_owned();
    ch_named.secret = [0x44; 16].to_vec();
    ch_named.flood_scope_mode_raw_value = "specific".to_owned();
    ch_named.region_scope = Some("Cascadia".to_owned());

    w.ingest_channels_batch(
        &[ch_star, ch_inherit_star, ch_null_sentinel, ch_named],
        &cancel,
    )
    .unwrap();

    let mut tp_palindrome = trace_path_row(uid(72, 1), rid);
    tp_palindrome.name = "Palindrome1B".to_owned();
    tp_palindrome.path_bytes = vec![0xAA, 0xBB, 0xAA];
    tp_palindrome.hash_size = 1;

    let mut tp_two_byte = trace_path_row(uid(72, 2), rid);
    tp_two_byte.name = "Palindrome2B".to_owned();
    tp_two_byte.path_bytes = vec![0x11, 0x22, 0x33, 0x44, 0x11, 0x22];
    tp_two_byte.hash_size = 2;

    let mut tp_four_byte = trace_path_row(uid(72, 3), rid);
    tp_four_byte.name = "FourByte".to_owned();
    tp_four_byte.path_bytes = vec![0x01; 8];
    tp_four_byte.hash_size = 4;

    w.ingest_saved_trace_paths_batch(&[tp_palindrome, tp_two_byte, tp_four_byte], &cancel)
        .unwrap();

    let mut tp_bad = trace_path_row(uid(72, 4), rid);
    tp_bad.hash_size = 3;
    assert!(matches!(
        w.ingest_saved_trace_paths_batch(&[tp_bad], &cancel),
        Err(StorageError::InvalidData(_))
    ));

    w.finalize("fp-4b1", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let rid = derive_radio_id(&[0x70; 32]);
    let migrated_dev = store.fetch_device_by_radio_id(rid).unwrap().unwrap();
    assert_eq!(migrated_dev.default_flood_scope_name, None);
    assert_eq!(migrated_dev.default_flood_scope(), FloodScope::Unscoped);

    assert_eq!(
        store
            .fetch_channel_by_id(derive_channel_id(&rid, &[0x11; 16]))
            .unwrap()
            .unwrap()
            .flood_scope,
        FloodScope::Unscoped
    );
    assert_eq!(
        store
            .fetch_channel_by_id(derive_channel_id(&rid, &[0x22; 16]))
            .unwrap()
            .unwrap()
            .flood_scope,
        FloodScope::Unscoped
    );
    assert_eq!(
        store
            .fetch_channel_by_id(derive_channel_id(&rid, &[0x33; 16]))
            .unwrap()
            .unwrap()
            .flood_scope,
        FloodScope::Inherit
    );
    assert_eq!(
        store
            .fetch_channel_by_id(derive_channel_id(&rid, &[0x44; 16]))
            .unwrap()
            .unwrap()
            .flood_scope,
        FloodScope::Named("Cascadia".to_owned())
    );

    let got_p1 = store
        .fetch_saved_trace_path(derive_trace_path_id(&rid, &[0xAA, 0xBB, 0xAA], 1))
        .unwrap()
        .unwrap();
    assert_eq!(got_p1.hash_width, TraceHashWidth::OneByte);
    assert!(!got_p1.is_auto_return);
    assert_eq!(got_p1.path_bytes, vec![0xAA, 0xBB, 0xAA]);

    let got_p2 = store
        .fetch_saved_trace_path(derive_trace_path_id(
            &rid,
            &[0x11, 0x22, 0x33, 0x44, 0x11, 0x22],
            2,
        ))
        .unwrap()
        .unwrap();
    assert_eq!(got_p2.hash_width, TraceHashWidth::TwoByte);
    assert!(!got_p2.is_auto_return);

    let got_p4 = store
        .fetch_saved_trace_path(derive_trace_path_id(&rid, &[0x01; 8], 4))
        .unwrap()
        .unwrap();
    assert_eq!(got_p4.hash_width, TraceHashWidth::FourByte);
    assert!(!got_p4.is_auto_return);
}

#[test]
fn pre_collapse_cross_channel_isolation_max_channels_and_dup_message_merge() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);

    let shared_pk = vec![0xC0; 32];
    let r_a = uid(250, 1);
    let r_b = uid(250, 2);
    let canon_rid = derive_radio_id(&shared_pk);

    let secret_general = [0x11u8; 16];
    let secret_ops = [0x22u8; 16];
    let secret_field = [0x33u8; 16];
    let canon_general = derive_channel_id(&canon_rid, &secret_general);
    let canon_ops = derive_channel_id(&canon_rid, &secret_ops);
    let canon_field = derive_channel_id(&canon_rid, &secret_field);

    let mut dev_a = device_row(uid(250, 10), r_a, shared_pk.clone());
    dev_a.max_channels = 8;
    dev_a.last_connected = 1_700_000_200.0;
    dev_a.is_active = true;

    let mut dev_b = device_row(uid(250, 11), r_b, shared_pk);
    dev_b.max_channels = 16;
    dev_b.last_connected = 1_700_000_100.0;
    dev_b.is_active = false;
    dev_b.connection_methods.clear();

    let mut ch_general = channel_row(uid(251, 1), r_a, 1);
    ch_general.legacy_radio_id = Some(r_a);
    ch_general.name = "#general".to_owned();
    ch_general.secret = secret_general.to_vec();

    let mut ch_ops = channel_row(uid(251, 2), r_b, 1);
    ch_ops.legacy_radio_id = Some(r_b);
    ch_ops.name = "#ops".to_owned();
    ch_ops.secret = secret_ops.to_vec();

    let mut ch_field = channel_row(uid(251, 3), r_b, 12);
    ch_field.legacy_radio_id = Some(r_b);
    ch_field.name = "#field".to_owned();
    ch_field.secret = secret_field.to_vec();

    let m_gen_a = uid(252, 1);
    let m_gen_b = uid(252, 2);
    let m_gen_reply = uid(252, 3);
    let m_ops = uid(252, 4);
    let m_ops_carrier = uid(252, 5);
    let m_ops_queued = uid(252, 6);

    let mut msg_a = message_row(m_gen_a, canon_rid, None);
    msg_a.legacy_radio_id = Some(r_a);
    msg_a.channel_index = Some(1);
    msg_a.text = "shared broadcast".to_owned();
    msg_a.timestamp = 1_700_001_000;
    msg_a.created_at = 1_700_001_000.0;
    msg_a.sort_date = 1_700_001_000.0;
    msg_a.is_read = false;
    msg_a.deduplication_key = None;

    let mut msg_b_dup = message_row(m_gen_b, canon_rid, None);
    msg_b_dup.legacy_radio_id = Some(r_a);
    msg_b_dup.channel_index = Some(1);
    msg_b_dup.text = "shared broadcast".to_owned();
    msg_b_dup.timestamp = 1_700_001_000;
    msg_b_dup.created_at = 1_700_001_000.0;
    msg_b_dup.sort_date = 1_700_001_000.0;
    msg_b_dup.is_read = true;
    msg_b_dup.deduplication_key = None;

    let mut msg_reply = message_row(m_gen_reply, canon_rid, None);
    msg_reply.legacy_radio_id = Some(r_a);
    msg_reply.channel_index = Some(1);
    msg_reply.text = "replying to dup".to_owned();
    msg_reply.timestamp = 1_700_001_010;
    msg_reply.created_at = 1_700_001_010.0;
    msg_reply.sort_date = 1_700_001_010.0;
    msg_reply.reply_to_id = Some(m_gen_b);
    msg_reply.deduplication_key = None;

    let mut msg_ops = message_row(m_ops, canon_rid, None);
    msg_ops.legacy_radio_id = Some(r_b);
    msg_ops.channel_id = Some(canon_ops);
    msg_ops.channel_index = Some(1);
    msg_ops.text = "private ops secret".to_owned();
    msg_ops.timestamp = 1_700_001_020;
    msg_ops.created_at = 1_700_001_020.0;
    msg_ops.sort_date = 1_700_001_020.0;
    msg_ops.deduplication_key = None;

    let mut msg_ops_carrier = message_row(m_ops_carrier, canon_rid, None);
    msg_ops_carrier.legacy_radio_id = Some(r_b);
    msg_ops_carrier.channel_id = Some(canon_ops);
    msg_ops_carrier.channel_index = Some(1);
    msg_ops_carrier.direction_raw_value = 1;
    msg_ops_carrier.status_raw_value = 2;
    msg_ops_carrier.text = "r:aabbccdd:🔥".to_owned();
    msg_ops_carrier.reaction_target_message_id = Some(m_ops);
    msg_ops_carrier.reaction_sender_name = Some("Me".to_owned());
    msg_ops_carrier.timestamp = 1_700_001_025;
    msg_ops_carrier.created_at = 1_700_001_025.0;
    msg_ops_carrier.sort_date = 1_700_001_025.0;

    let mut msg_ops_queued = message_row(m_ops_queued, canon_rid, None);
    msg_ops_queued.legacy_radio_id = Some(r_b);
    msg_ops_queued.channel_id = Some(canon_ops);
    msg_ops_queued.channel_index = Some(1);
    msg_ops_queued.direction_raw_value = 1;
    msg_ops_queued.status_raw_value = 0;
    msg_ops_queued.text = "queued private ops".to_owned();
    msg_ops_queued.timestamp = 1_700_001_030;
    msg_ops_queued.created_at = 1_700_001_030.0;
    msg_ops_queued.sort_date = 1_700_001_030.0;

    let mut rx_ops = reaction_row(uid(253, 1), m_ops, canon_rid);
    rx_ops.legacy_radio_id = Some(r_b);
    rx_ops.channel_id = Some(canon_ops);
    rx_ops.channel_index = Some(1);
    rx_ops.contact_id = None;
    rx_ops.emoji = "👍".to_owned();

    let mut rx_dup_b = reaction_row(uid(253, 2), m_gen_b, canon_rid);
    rx_dup_b.legacy_radio_id = Some(r_a);
    rx_dup_b.channel_index = Some(1);
    rx_dup_b.contact_id = None;
    rx_dup_b.emoji = "❤️".to_owned();

    let mut rep_a = repeat_row(uid(254, 1), m_gen_a);
    rep_a.path_nodes = vec![0xAA];
    rep_a.rx_log_entry_id = None;
    let mut rep_b = repeat_row(uid(254, 2), m_gen_b);
    rep_b.path_nodes = vec![0xBB];
    rep_b.rx_log_entry_id = None;

    let mut ps_ops = pending_send_row(uid(255, 1), canon_rid, m_ops_queued);
    ps_ops.legacy_radio_id = Some(r_b);
    ps_ops.contact_id = None;
    ps_ops.channel_id = Some(canon_ops);
    ps_ops.channel_index = Some(1);
    ps_ops.kind_raw_value = 1;
    ps_ops.message_text = "queued private ops".to_owned();

    let mut w = LocalMigrationWriter::create(&paths, 1_700_002_000.0).unwrap();
    w.ingest_devices_batch(&[dev_a, dev_b], &cancel).unwrap();
    w.ingest_channels_batch(&[ch_general, ch_ops, ch_field], &cancel)
        .unwrap();
    w.ingest_messages_batch(
        &[
            msg_a,
            msg_b_dup,
            msg_reply,
            msg_ops,
            msg_ops_carrier,
            msg_ops_queued,
        ],
        &cancel,
    )
    .unwrap();
    w.ingest_reactions_batch(&[rx_ops, rx_dup_b], &cancel)
        .unwrap();
    w.ingest_message_repeats_batch(&[rep_a, rep_b], &cancel)
        .unwrap();
    w.ingest_pending_sends_batch(&[ps_ops], &cancel).unwrap();
    w.finalize("fp-pre-collapse-isolation", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let dev = store.fetch_device_by_radio_id(canon_rid).unwrap().unwrap();
    assert_eq!(dev.max_channels, 16);

    assert!(store.fetch_channel_by_id(canon_general).unwrap().is_some());
    assert!(store.fetch_channel_by_id(canon_ops).unwrap().is_some());
    assert_eq!(
        store
            .fetch_channel_by_id(canon_field)
            .unwrap()
            .unwrap()
            .slot_index,
        Some(12)
    );

    let gen_msgs = store
        .fetch_channel_message_window(canon_rid, canon_general, None, 20)
        .unwrap()
        .messages;
    assert_eq!(gen_msgs.len(), 2);
    let shared_msg = gen_msgs
        .iter()
        .find(|m| m.text == "shared broadcast")
        .unwrap();
    let reply_msg = gen_msgs
        .iter()
        .find(|m| m.text == "replying to dup")
        .unwrap();
    assert_eq!(reply_msg.reply_to_id, Some(shared_msg.id));
    assert_eq!(store.fetch_reactions(shared_msg.id, 10).unwrap().len(), 1);
    assert_eq!(store.fetch_message_repeats(shared_msg.id).unwrap().len(), 2);
    assert!(
        gen_msgs.iter().all(|m| !m.text.contains("ops")),
        "private #ops messages must never leak onto #general"
    );

    let ops_msgs = store
        .fetch_channel_message_window(canon_rid, canon_ops, None, 20)
        .unwrap()
        .messages;
    assert_eq!(ops_msgs.len(), 2);
    let got_ops = ops_msgs
        .iter()
        .find(|m| m.text == "private ops secret")
        .unwrap();
    let ops_rxs = store.fetch_reactions(got_ops.id, 10).unwrap();
    assert_eq!(ops_rxs.len(), 2);
    assert!(ops_rxs.iter().any(|r| r.emoji == "👍"));
    assert!(ops_rxs.iter().any(|r| r.emoji == "🔥"));

    let pending = store.fetch_pending_sends(canon_rid).unwrap();
    assert_eq!(pending.len(), 1);
    assert_eq!(pending[0].target.channel_id(), Some(canon_ops));
    assert_ne!(pending[0].target.channel_id(), Some(canon_general));
}

#[test]
fn pending_radio_erase_migration_keyless_and_device_matched() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);

    let dev_pk = vec![0xE5; 32];
    let legacy_dev_rid = uid(246, 1);
    let canon_dev_rid = derive_radio_id(&dev_pk);
    let dev_ble_uuid = uid(246, 90);
    let keyless_legacy_rid = uid(246, 2);
    let keyless_ble_uuid = uid(246, 91);

    let mut dev = device_row(uid(246, 10), legacy_dev_rid, dev_pk);
    dev.connection_methods = vec![WireConnectionMethodV1V2::Bluetooth {
        display_name: Some("MatchedBLE".to_owned()),
        peripheral_uuid: dev_ble_uuid,
    }];

    let erase_matched = PendingRadioEraseMigrationRow {
        radio_id: legacy_dev_rid,
        bluetooth_peripheral_id: None,
        bluetooth_mac: None,
        radio_name: "MatchedErased".to_owned(),
        is_factory_reset: Some(true),
    };
    let erase_keyless = PendingRadioEraseMigrationRow {
        radio_id: keyless_legacy_rid,
        bluetooth_peripheral_id: Some(keyless_ble_uuid),
        bluetooth_mac: None,
        radio_name: "KeylessErased".to_owned(),
        is_factory_reset: Some(false),
    };

    let mut w = LocalMigrationWriter::create(&paths, 1_700_003_000.0).unwrap();
    w.ingest_devices_batch(&[dev], &cancel).unwrap();
    assert_eq!(
        w.ingest_pending_radio_erases_batch(&[erase_matched, erase_keyless], &cancel)
            .unwrap(),
        2
    );
    w.finalize("fp-pending-erases", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let erases = store.fetch_pending_radio_erases().unwrap();
    assert_eq!(erases.len(), 2);

    let matched = erases
        .iter()
        .find(|e| e.radio_name == "MatchedErased")
        .unwrap();
    assert_eq!(matched.radio_id, canon_dev_rid);
    assert_eq!(
        matched.bluetooth_address,
        Some(BluetoothAddress::CoreBluetoothUuid(dev_ble_uuid))
    );
    assert_eq!(matched.is_factory_reset, Some(true));

    let keyless = erases
        .iter()
        .find(|e| e.radio_name == "KeylessErased")
        .unwrap();
    assert_eq!(keyless.radio_id, keyless_legacy_rid);
    assert_eq!(
        keyless.bluetooth_address,
        Some(BluetoothAddress::CoreBluetoothUuid(keyless_ble_uuid))
    );
    assert_eq!(keyless.is_factory_reset, Some(false));
}

#[test]
fn keyless_corrupt_device_fallback_and_text_rules_remap() {
    use mc1_store::migration::{
        TextRuleMigrationEntry, TextRulesKeyMigrationEntry, TextRulesMigrationRow,
        TextRulesSelectionMigrationEntry,
    };
    use mc1_store::text_rules::{TextRulesKey, TextRulesKind, TextRulesSelection};
    use std::collections::BTreeSet;

    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);

    let empty_legacy_rid = uid(247, 0);
    let zero_legacy_rid = uid(247, 1);
    let short_legacy_rid = uid(247, 2);
    let expected_empty_rid = derive_legacy_keyless_radio_id(&empty_legacy_rid);
    let expected_zero_rid = derive_legacy_keyless_radio_id(&zero_legacy_rid);
    let expected_short_rid = derive_legacy_keyless_radio_id(&short_legacy_rid);

    let mut d_empty = device_row(uid(247, 9), empty_legacy_rid, Vec::new());
    d_empty.is_active = false;
    d_empty.connection_methods.clear();
    let d_zero = device_row(uid(247, 10), zero_legacy_rid, vec![0u8; 32]);
    let mut d_zero_dup = device_row(uid(247, 12), zero_legacy_rid, Vec::new());
    d_zero_dup.is_active = false;
    d_zero_dup.connection_methods.clear();
    let mut d_short = device_row(uid(247, 11), short_legacy_rid, vec![0xAA; 16]);
    d_short.is_active = false;
    d_short.connection_methods.clear();

    let legacy_cid = uid(248, 1);
    let contact = contact_row(legacy_cid, zero_legacy_rid, vec![0x42; 32]);
    let expected_cid = derive_contact_id(&expected_zero_rid, &[0x42; 32]);

    let rules = TextRulesMigrationRow {
        rules: vec![TextRuleMigrationEntry {
            id: uid(249, 1),
            phrase: "alert".to_owned(),
            look_in: "message".to_owned(),
            match_kind: "contains".to_owned(),
        }],
        selections: vec![TextRulesSelectionMigrationEntry {
            kind: "directMessage".to_owned(),
            mode: "fixed".to_owned(),
            fixed_keys: vec![TextRulesKeyMigrationEntry {
                radio_id: zero_legacy_rid,
                conversation_id: legacy_cid,
            }],
        }],
    };

    let mut w = LocalMigrationWriter::create(&paths, 1_700_004_000.0).unwrap();
    w.ingest_devices_batch(&[d_empty, d_zero, d_zero_dup, d_short], &cancel)
        .unwrap();
    w.ingest_contacts_batch(&[contact], &cancel).unwrap();
    w.ingest_text_rules_batch(&[rules], &cancel).unwrap();
    w.finalize("fp-keyless-fallback", &cancel).unwrap();

    let store = SqliteStore::open(paths).unwrap();
    let devices = store.fetch_devices().unwrap();
    assert_eq!(devices.len(), 3);
    let dev_empty = store
        .fetch_device_by_radio_id(expected_empty_rid)
        .unwrap()
        .unwrap();
    let dev_zero = store
        .fetch_device_by_radio_id(expected_zero_rid)
        .unwrap()
        .unwrap();
    let dev_short = store
        .fetch_device_by_radio_id(expected_short_rid)
        .unwrap()
        .unwrap();
    for (dev, expected_rid) in [
        (&dev_empty, expected_empty_rid),
        (&dev_zero, expected_zero_rid),
        (&dev_short, expected_short_rid),
    ] {
        assert_eq!(dev.public_key.len(), 32);
        assert_eq!(
            dev.public_key.as_slice(),
            &mc1_store::codec::uuid_v5::derive_legacy_keyless_placeholder_public_key(&expected_rid)
        );
    }
    let pref = store.fetch_text_rules_preference().unwrap();
    assert_eq!(
        pref.selection(TextRulesKind::DirectMessage),
        &TextRulesSelection::Fixed(BTreeSet::from([TextRulesKey {
            radio_id: expected_zero_rid,
            conversation_id: expected_cid,
        }]))
    );
}

#[test]
fn migration_store_probe_and_pending_user_defaults_remap_marker() {
    let tmp = TempDir::new().unwrap();
    let paths = StoragePaths::with_single_dir(tmp.path());
    let cancel = AtomicBool::new(false);

    assert_eq!(
        probe_migration_store_state(tmp.path()),
        MigrationStoreProbe::MissingOrEmpty
    );

    fs::write(paths.db_path(), b"stub-incomplete").unwrap();
    assert_eq!(
        probe_migration_store_state(tmp.path()),
        MigrationStoreProbe::UncommittedOrInvalid
    );

    let w = LocalMigrationWriter::create(&paths, 1_700_005_000.0).unwrap();
    let remap_json = "{\"radioIDRemap\":{\"old\":\"new\"}}".to_owned();
    let mut w = w;
    w.set_pending_user_defaults_remap(remap_json.clone());
    w.finalize("fp-probe-test", &cancel).unwrap();

    assert_eq!(
        probe_migration_store_state(tmp.path()),
        MigrationStoreProbe::Committed {
            fingerprint: "fp-probe-test".to_owned(),
            pending_user_defaults_remap_json: Some(remap_json.clone()),
        }
    );

    let store = SqliteStore::open(paths.clone()).unwrap();
    let stored_remap: String = store
        .with_read(|conn| {
            Ok(conn.query_row(
                "SELECT value FROM store_meta WHERE key = ?1;",
                [STORE_META_MIGRATION_USER_DEFAULTS_REMAP_KEY],
                |r| r.get(0),
            )?)
        })
        .unwrap();
    assert_eq!(stored_remap, remap_json);
    drop(store);

    clear_migration_pending_user_defaults_remap(tmp.path()).unwrap();
    assert_eq!(
        probe_migration_store_state(tmp.path()),
        MigrationStoreProbe::Committed {
            fingerprint: "fp-probe-test".to_owned(),
            pending_user_defaults_remap_json: None,
        }
    );

    let fresh_tmp = TempDir::new().unwrap();
    let fresh_paths = StoragePaths::with_single_dir(fresh_tmp.path());
    let fresh_store = SqliteStore::open(fresh_paths.clone()).unwrap();
    drop(fresh_store);
    assert_eq!(
        probe_migration_store_state(fresh_tmp.path()),
        MigrationStoreProbe::FreshRuntimeStore
    );
    let writer = LocalMigrationWriter::create(&fresh_paths, 1_700_005_002.0).unwrap();
    drop(writer);
    assert_eq!(
        probe_migration_store_state(fresh_tmp.path()),
        MigrationStoreProbe::FreshRuntimeStore
    );
}
