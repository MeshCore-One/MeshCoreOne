#![forbid(unsafe_code)]

use mc1_codecs::media::{decode_base91, encode_base91};
use mc1_store::backup::stage::{BackupLimits, stage_backup_reader_with_limits};
use mc1_store::db::{SqliteStore, StoragePaths, sweep_orphan_staging_files};
use mc1_store::error::{BackupError, MAX_BACKUP_COMPRESSED_BYTES, MAX_BACKUP_UNCOMPRESSED_BYTES};
use std::collections::HashSet;
use std::fs;
use std::io::Cursor;
use std::sync::atomic::AtomicBool;

fn titled_mesh_seq() -> String {
    let mut payload = decode_base91("#fKAyc7W0pXd1Em&+\"uJPY\"").unwrap();
    payload[2] |= 0x10;
    payload.extend_from_slice(&[7, b"Nokia Tune".len() as u8]);
    payload.extend_from_slice(b"Nokia Tune");
    format!("sq1:{}", encode_base91(&payload))
}

#[test]
fn search_strips_valid_sq1_and_keeps_invalid_prose() {
    let titled = titled_mesh_seq();
    let dir = tempfile::tempdir().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap();
    let id = |n: u32| {
        let mut b = [0u8; 16];
        b[12..16].copy_from_slice(&n.to_be_bytes());
        b
    };
    let (rid, cid, ch_id, room_id) = (id(1), id(2), id(3), id(4));
    let mixed = format!("check {titled}");
    let (pure_dm, mixed_dm, bad_dm, pure_ch, mixed_ch, pure_rm, mixed_rm) =
        (id(10), id(11), id(16), id(12), id(13), id(14), id(15));
    store
        .with_write_tx(|tx| {
            tx.execute("INSERT INTO radios (radio_id, public_key, node_name, firmware_version, firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude, ble_pin, manual_add_contacts, multi_acks, telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env, advert_location_policy, last_connected, last_contact_sync, pairing_state) VALUES (?1,?2,'R',10,'1.0','M','2026',100,8,915000,250000,10,5,20,20,0.0,0.0,0,0,2,2,0,0,0,1.0,0,'paired')", rusqlite::params![&rid[..], vec![4u8; 32]])?;
            tx.execute("INSERT INTO contacts (id, radio_id, public_key, name, type_raw_value, flags, out_path_length, out_path, last_advert_timestamp, latitude, longitude, last_modified, is_blocked, unread_count) VALUES (?1,?2,?3,'Alice',1,0,255,X'',0,0.0,0.0,0,0,0)", rusqlite::params![&cid[..], &rid[..], vec![5u8; 32]])?;
            tx.execute("INSERT INTO channels (id, radio_id, name, secret, canonical_secret, kind, is_enabled, unread_count, notification_level) VALUES (?1,?2,'Ops',?3,?3,'private',1,0,2)", rusqlite::params![&ch_id[..], &rid[..], vec![0x15u8; 16]])?;
            tx.execute("INSERT INTO remote_node_sessions (id, radio_id, public_key, name, role_raw_value, latitude, longitude, permission_level_raw_value, last_connected_date, unread_count, notification_level, neighbor_count, last_sync_timestamp) VALUES (?1,?2,?3,'Ops Room',3,0.0,0.0,1,10.0,0,2,0,0)", rusqlite::params![&room_id[..], &rid[..], vec![6u8; 32]])?;
            let mut ms = tx.prepare("INSERT INTO messages (admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp, created_at, sort_date, direction_raw_value, status, text_type_raw_value, path_length, sender_node_name) VALUES (?6,?1,?2,?3,?4,?5,?6,?7,?7,0,'received',0,0,?8)")?;
            for (mid, c, ch, txt, ts, sn) in [
                (pure_dm, Some(&cid[..]), None, titled.as_str(), 100u32, None),
                (mixed_dm, Some(&cid[..]), None, mixed.as_str(), 110, None),
                (bad_dm, Some(&cid[..]), None, "play sq1:notvalid", 120, None),
                (pure_ch, None, Some(&ch_id[..]), titled.as_str(), 200, Some("Ranger")),
                (mixed_ch, None, Some(&ch_id[..]), mixed.as_str(), 210, Some("Ranger")),
            ] {
                ms.execute(rusqlite::params![&mid[..], &rid[..], c, ch, txt, ts, f64::from(ts), sn])?;
            }
            let mut rs = tx.prepare("INSERT INTO room_messages (admitted_seq, id, session_id, author_key_prefix, author_name, text, timestamp, created_at, is_from_self, deduplication_key, status, retry_attempt, max_retry_attempts, failure_seen) VALUES (?5,?1,?2,?3,'Scout',?4,?5,?6,0,?7,'received',0,0,0)")?;
            for (mid, txt, ts) in [(pure_rm, titled.as_str(), 300u32), (mixed_rm, mixed.as_str(), 310)] {
                rs.execute(rusqlite::params![&mid[..], &room_id[..], vec![0xAAu8; 4], txt, ts, f64::from(ts), format!("sq-{ts}")])?;
            }
            Ok(())
        })
        .unwrap();

    let cancel = AtomicBool::new(false);
    assert_eq!(
        store
            .search_direct_messages(rid, cid, "check", false, 50, &cancel)
            .unwrap()
            .iter()
            .map(|h| h.id)
            .collect::<Vec<_>>(),
        vec![mixed_dm]
    );
    assert_eq!(
        store
            .search_direct_messages(rid, cid, "sq1:notvalid", false, 50, &cancel)
            .unwrap()
            .iter()
            .map(|h| h.id)
            .collect::<Vec<_>>(),
        vec![bad_dm]
    );
    assert_eq!(
        store
            .search_global_messages(rid, "check", true, true, true, false, 50, &cancel)
            .unwrap()
            .iter()
            .map(|h| h.id)
            .collect::<HashSet<_>>(),
        [mixed_dm, mixed_ch, mixed_rm].into_iter().collect()
    );
    for blocked in ["fKAyc7", "Nokia", "♪"] {
        assert!(
            store
                .search_global_messages(rid, blocked, true, true, true, false, 50, &cancel)
                .unwrap()
                .is_empty()
        );
    }
}

#[test]
fn backup_stage_size_limits_and_orphan_staging_sweep() {
    let bin = include_bytes!("../../../fixtures/backup/full-envelope.mc1backup");
    let cancel = AtomicBool::new(false);
    let dir = tempfile::tempdir().unwrap();
    let paths = StoragePaths::new(dir.path(), dir.path());

    assert!(
        stage_backup_reader_with_limits(
            Cursor::new(&bin[..]),
            dir.path(),
            &cancel,
            BackupLimits {
                max_compressed_bytes: MAX_BACKUP_COMPRESSED_BYTES,
                max_uncompressed_bytes: MAX_BACKUP_UNCOMPRESSED_BYTES,
            },
        )
        .is_ok()
    );
    assert!(matches!(
        stage_backup_reader_with_limits(
            Cursor::new(&bin[..]),
            dir.path(),
            &cancel,
            BackupLimits {
                max_compressed_bytes: 16,
                max_uncompressed_bytes: MAX_BACKUP_UNCOMPRESSED_BYTES,
            },
        ),
        Err(BackupError::CompressedTooLarge { .. })
    ));
    assert!(matches!(
        stage_backup_reader_with_limits(
            Cursor::new(&bin[..]),
            dir.path(),
            &cancel,
            BackupLimits {
                max_compressed_bytes: MAX_BACKUP_COMPRESSED_BYTES,
                max_uncompressed_bytes: 64,
            },
        ),
        Err(BackupError::DecompressedTooLarge { .. })
    ));

    fs::write(paths.db_path(), b"live").unwrap();
    fs::write(dir.path().join("custom.staging"), b"orphan").unwrap();
    fs::write(dir.path().join("backup-staging-1.sqlite"), b"orphan").unwrap();
    assert_eq!(sweep_orphan_staging_files(&paths).unwrap(), 2);
    assert!(paths.db_path().exists() && !dir.path().join("custom.staging").exists());
}

#[test]
fn text_rules_invariants() {
    use mc1_store::text_rules::{
        TextRule, TextRuleHighlight, TextRuleLookIn, TextRuleMatchKind, TextRulesPreference,
    };
    use std::collections::BTreeMap;

    let make_rule = |seed: u8, phrase: &str, look_in, match_kind| TextRule {
        id: [seed; 16],
        phrase: phrase.to_owned(),
        look_in,
        match_kind,
    };
    let titled = titled_mesh_seq();
    let r_whole = make_rule(
        3,
        "ALERT",
        TextRuleLookIn::Message,
        TextRuleMatchKind::WholeField,
    );
    let r_bad = make_rule(
        4,
        "sq1:notvalid",
        TextRuleLookIn::Message,
        TextRuleMatchKind::Contains,
    );
    let pref = TextRulesPreference::new(
        BTreeMap::new(),
        vec![
            make_rule(
                1,
                "fKAyc7",
                TextRuleLookIn::Message,
                TextRuleMatchKind::Contains,
            ),
            make_rule(
                2,
                "Nokia",
                TextRuleLookIn::Message,
                TextRuleMatchKind::Contains,
            ),
            r_whole.clone(),
            r_bad.clone(),
        ],
    );
    assert!(pref.first_match(Some(&titled), Some("Alice")).is_none());
    assert!(
        pref.first_match(Some(&format!("ok {titled}")), Some("Alice"))
            .is_none()
    );
    assert_eq!(
        pref.first_match(Some(&format!("alert {titled}")), Some("Alice"))
            .map(|m| m.rule),
        Some(r_whole)
    );
    assert_eq!(
        pref.first_match(Some("play sq1:notvalid"), Some("Alice"))
            .map(|m| m.rule),
        Some(r_bad)
    );

    let r_cafe = make_rule(
        5,
        "CAFÉ*",
        TextRuleLookIn::MessageOrSender,
        TextRuleMatchKind::Contains,
    );
    let body = "🔥 Alert café* and café*";
    let m = TextRulesPreference::new(BTreeMap::new(), vec![r_cafe.clone()])
        .first_match(Some(body), Some("café*"))
        .unwrap();
    assert_eq!(
        (m.rule, m.body_highlights.clone()),
        (
            r_cafe,
            vec![
                TextRuleHighlight {
                    location: 11,
                    length: 6
                },
                TextRuleHighlight {
                    location: 22,
                    length: 6
                },
            ]
        )
    );
    for h in &m.body_highlights {
        assert_eq!(
            &body[h.location as usize..(h.location + h.length) as usize],
            "café*"
        );
    }

    let cjk_body = "🚀 你好 spam 🎉 你好";
    let r_cjk = make_rule(
        6,
        "你好",
        TextRuleLookIn::MessageOrSender,
        TextRuleMatchKind::Contains,
    );
    let m_cjk = TextRulesPreference::new(BTreeMap::new(), vec![r_cjk])
        .first_match(Some(cjk_body), None)
        .unwrap();
    assert_eq!(
        m_cjk.body_highlights,
        vec![
            TextRuleHighlight {
                location: 5,
                length: 6,
            },
            TextRuleHighlight {
                location: 22,
                length: 6,
            },
        ]
    );
    for h in &m_cjk.body_highlights {
        assert_eq!(
            &cjk_body[h.location as usize..(h.location + h.length) as usize],
            "你好"
        );
    }
}
