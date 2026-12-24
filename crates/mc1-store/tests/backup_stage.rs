#![forbid(unsafe_code)]

mod common;

use common::deflate_bytes;
use mc1_store::BackupError;
use mc1_store::backup::preferences::QuickRepliesPreferencesDto;
use mc1_store::backup::stage::{
    BackupLimits, BackupSource, StagedBackup, stage_backup, stage_backup_reader_with_limits,
    stage_backup_with_limits,
};
use rusqlite::Connection;
use serde_json::{Map, Value, json};
use std::fs::{self, File};
use std::io::Cursor;
use std::path::{Path, PathBuf};
use std::sync::atomic::AtomicBool;
use tempfile::TempDir;

fn fixtures_dir() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("../../fixtures/backup")
}

fn stage_bytes(
    compressed: Vec<u8>,
    dir: &Path,
    cancel: &AtomicBool,
    limits: BackupLimits,
) -> Result<StagedBackup, BackupError> {
    stage_backup_reader_with_limits(Cursor::new(compressed), dir, cancel, limits)
}

fn stage_val(val: &Value, dir: &Path, cancel: &AtomicBool) -> Result<StagedBackup, BackupError> {
    stage_bytes(
        deflate_bytes(&serde_json::to_vec(val).unwrap()),
        dir,
        cancel,
        BackupLimits::default(),
    )
}

fn staging_count(dir: &Path) -> usize {
    fs::read_dir(dir)
        .unwrap()
        .filter_map(Result::ok)
        .filter(|e| {
            e.file_name()
                .to_str()
                .is_some_and(|n| n.starts_with("backup-staging-"))
        })
        .count()
}

fn collect_trace_envelopes(val: &Value, out: &mut Vec<Value>) {
    match val {
        Value::Object(map) if map.contains_key("manifest") && map.contains_key("version") => {
            out.push(val.clone());
        }
        Value::Object(map) => map.values().for_each(|c| collect_trace_envelopes(c, out)),
        Value::Array(items) => items.iter().for_each(|c| collect_trace_envelopes(c, out)),
        _ => {}
    }
}

#[test]
fn stage_all_repo_backup_fixtures_and_owned_fd() {
    let tmp = TempDir::new().unwrap();
    let dir = fixtures_dir();
    let cancel = AtomicBool::new(false);
    let bin_path = dir.join("full-envelope.mc1backup");
    let staged_bin =
        stage_backup(BackupSource::Path(bin_path.clone()), tmp.path(), &cancel).unwrap();
    let sqlite_path = staged_bin.staging_path().unwrap().to_path_buf();
    assert!(sqlite_path.exists());
    drop(staged_bin);
    assert!(!sqlite_path.exists());

    #[cfg(unix)]
    {
        let fd = File::open(&bin_path).unwrap().into();
        assert!(
            stage_backup(BackupSource::OwnedFd(fd), tmp.path(), &cancel)
                .unwrap()
                .manifest
                .device_count
                > 0
        );
    }

    for name in [
        "full-envelope.json",
        "kotlin-reexport-full.json",
        "swift-self-telemetry-v2.json",
        "unicode-edge.json",
    ] {
        let val: Value = serde_json::from_slice(&fs::read(dir.join(name)).unwrap()).unwrap();
        assert!(
            stage_val(&val, tmp.path(), &cancel)
                .unwrap()
                .staging_path()
                .is_some(),
            "{name}"
        );
    }

    let legacy: Value =
        serde_json::from_slice(&fs::read(dir.join("legacy-minimal.json")).unwrap()).unwrap();
    let sl = stage_val(&legacy, tmp.path(), &cancel).unwrap();
    let lc = Connection::open(sl.staging_path().unwrap()).unwrap();
    assert_eq!(
        lc.query_row::<(i64, String), _, _>(
            "SELECT notification_level, flood_scope_mode_raw_value FROM channels LIMIT 1",
            [],
            |r| Ok((r.get(0)?, r.get(1)?))
        )
        .unwrap(),
        (2, "specific".to_owned())
    );

    let sec: Value =
        serde_json::from_slice(&fs::read(dir.join("security-redaction-input.json")).unwrap())
            .unwrap();
    let ss = stage_val(&sec, tmp.path(), &cancel).unwrap();
    assert_eq!(ss.version, 2);
    let ud = ss.user_defaults.as_ref().unwrap();
    assert_eq!(
        (
            ud.live_activity_enabled,
            ud.auto_delete_stale_nodes_days,
            ud.map_clustering_enabled
        ),
        (Some(false), Some(14), None)
    );
    assert!(
        !ud.quick_replies_preferences
            .as_ref()
            .unwrap()
            .templates
            .is_empty()
    );
    let sc = Connection::open(ss.staging_path().unwrap()).unwrap();
    let methods: String = sc
        .query_row(
            "SELECT connection_methods_json FROM devices LIMIT 1",
            [],
            |r| r.get(0),
        )
        .unwrap();
    assert!(methods.contains("bluetooth") && methods.contains("wifi"));
    assert!(
        sc.query_row::<i64, _, _>(
            "SELECT COUNT(*) FROM node_status_snapshots WHERE self_radio_id IS NOT NULL",
            [],
            |r| r.get(0)
        )
        .unwrap()
            > 0
    );

    let traces: Value =
        serde_json::from_slice(&fs::read(dir.join("reconciliation-traces.json")).unwrap()).unwrap();
    let mut envs = Vec::new();
    collect_trace_envelopes(&traces, &mut envs);
    assert_eq!(envs.len(), 11);
    let mut dup_channel_slot_witnesses = 0usize;
    for (i, env) in envs.iter().enumerate() {
        let has_dup_slot = env["channels"].as_array().is_some_and(|chs| {
            let mut seen = std::collections::HashSet::new();
            chs.iter()
                .any(|c| !seen.insert((c["radioID"].as_str(), c["index"].as_u64())))
        });
        if has_dup_slot {
            assert!(
                matches!(
                    stage_val(env, tmp.path(), &cancel),
                    Err(BackupError::InvalidFile)
                ),
                "trace {i} has duplicate (radioID, index) and must fail staging"
            );
            dup_channel_slot_witnesses += 1;
        } else {
            assert!(
                stage_val(env, tmp.path(), &cancel)
                    .unwrap()
                    .staging_path()
                    .is_some(),
                "trace {i}"
            );
        }
    }
    assert_eq!(dup_channel_slot_witnesses, 1);
    drop((lc, sc, sl, ss));
    assert_eq!(staging_count(tmp.path()), 0);
}

#[test]
fn stage_key_order_unknown_keys_lossy_quick_replies_and_rejections() {
    let tmp = TempDir::new().unwrap();
    let cancel = AtomicBool::new(false);
    let base: Value =
        serde_json::from_slice(&fs::read(fixtures_dir().join("legacy-minimal.json")).unwrap())
            .unwrap();

    let obj = base.as_object().unwrap();
    let mut reordered = Map::new();
    reordered.insert("messages".to_owned(), obj["messages"].clone());
    reordered.insert("unknownTopLevel".to_owned(), Value::Bool(true));
    let mut devices = obj["devices"].as_array().unwrap().clone();
    if let Some(Value::Object(d)) = devices.first_mut() {
        d.insert(
            "unknownDeviceKey".to_owned(),
            Value::String("ignored".to_owned()),
        );
    }
    reordered.insert("devices".to_owned(), Value::Array(devices));
    for (k, v) in obj {
        reordered.entry(k.clone()).or_insert_with(|| v.clone());
    }
    let mut defaults_only = reordered.clone();
    reordered.insert(
        "userDefaults".to_owned(),
        json!({
            "quickRepliesPreferences": {
                "pathFormat": { "separator": "invalidSep", "uppercaseHex": "bad", "zeroHopStyle": "arrow" },
                "templates": [
                    { "id": "A1E0B4C2-1001-4D8E-9A11-000000000001", "segments": [{ "type": "text", "value": "ok" }] },
                    { "id": "not-a-uuid", "segments": [] }
                ]
            }
        }),
    );
    let qr = stage_val(&Value::Object(reordered), tmp.path(), &cancel)
        .unwrap()
        .user_defaults
        .clone()
        .unwrap()
        .quick_replies_preferences
        .unwrap();
    assert_eq!(qr.templates.len(), 1);
    assert!(qr.path_format.uppercase_hex);

    defaults_only.insert(
        "userDefaults".to_owned(),
        json!({ "quickRepliesPreferences": {} }),
    );
    let default_qr = stage_val(&Value::Object(defaults_only), tmp.path(), &cancel)
        .unwrap()
        .user_defaults
        .clone()
        .unwrap()
        .quick_replies_preferences
        .unwrap();
    assert_eq!(
        default_qr.templates,
        QuickRepliesPreferencesDto::default_templates()
    );

    let mut dup = serde_json::to_string(&base).unwrap();
    dup.insert_str(dup.rfind('}').unwrap(), r#","version":1"#);
    assert!(matches!(
        stage_bytes(
            deflate_bytes(dup.as_bytes()),
            tmp.path(),
            &cancel,
            BackupLimits::default()
        ),
        Err(BackupError::InvalidFile)
    ));

    let bin_path = fixtures_dir().join("full-envelope.mc1backup");
    let full = fs::read(&bin_path).unwrap();
    let small_in = BackupLimits {
        max_compressed_bytes: 32,
        max_uncompressed_bytes: 1_048_576,
    };
    let small_out = BackupLimits {
        max_compressed_bytes: 1_048_576,
        max_uncompressed_bytes: 64,
    };
    assert!(matches!(
        stage_backup_with_limits(BackupSource::Path(bin_path), tmp.path(), &cancel, small_in),
        Err(BackupError::CompressedTooLarge { .. })
    ));
    assert!(matches!(
        stage_bytes(full.clone(), tmp.path(), &cancel, small_in),
        Err(BackupError::CompressedTooLarge { .. })
    ));
    assert!(matches!(
        stage_bytes(full.clone(), tmp.path(), &cancel, small_out),
        Err(BackupError::DecompressedTooLarge { .. })
    ));

    let mut bad_ver = base.clone();
    bad_ver["version"] = Value::from(3);
    assert!(matches!(
        stage_val(&bad_ver, tmp.path(), &cancel),
        Err(BackupError::UnsupportedVersion {
            found: 3,
            max_supported: 2
        })
    ));
    let mut bad_manifest = base.clone();
    bad_manifest["manifest"]["messageCount"] = Value::from(999);
    assert!(matches!(
        stage_val(&bad_manifest, tmp.path(), &cancel),
        Err(BackupError::CorruptedManifest)
    ));
    let mut trailing_json = serde_json::to_vec(&base).unwrap();
    trailing_json.extend_from_slice(b" trailing");
    assert!(matches!(
        stage_bytes(
            deflate_bytes(&trailing_json),
            tmp.path(),
            &cancel,
            BackupLimits::default()
        ),
        Err(BackupError::Json(_))
    ));
    let mut trailing_deflate = full.clone();
    trailing_deflate.extend_from_slice(&[0xDE, 0xAD]);
    assert!(matches!(
        stage_bytes(
            trailing_deflate,
            tmp.path(),
            &cancel,
            BackupLimits::default()
        ),
        Err(BackupError::InvalidFile)
    ));
    assert!(
        stage_bytes(
            full[..full.len() / 2].to_vec(),
            tmp.path(),
            &cancel,
            BackupLimits::default()
        )
        .is_err()
    );
    assert!(matches!(
        stage_bytes(
            full,
            tmp.path(),
            &AtomicBool::new(true),
            BackupLimits::default()
        ),
        Err(BackupError::Cancelled)
    ));
    assert_eq!(staging_count(tmp.path()), 0);
}

#[test]
fn stage_reads_back_route_type_firmware_version_out_path_and_flood_scope_modes() {
    let tmp = TempDir::new().unwrap();
    let cancel = AtomicBool::new(false);
    let rid = "A1000000-0000-4000-8000-000000000001";
    let base_msg = |id: &str, text: &str, rt: Option<u8>| -> Value {
        let mut obj = json!({
            "id": id, "radioID": rid, "text": text, "timestamp": 100, "createdAt": 100.0,
            "sortDate": 100.0, "direction": 0, "status": 2, "textType": 0, "pathLength": 0,
            "isRead": true, "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0,
            "maxRetryAttempts": 0, "linkPreviewFetched": false, "containsSelfMention": false,
            "mentionSeen": false, "failureSeen": false, "timestampCorrected": false
        });
        if let Some(v) = rt {
            obj.as_object_mut()
                .unwrap()
                .insert("routeType".to_owned(), Value::from(v));
        }
        obj
    };
    let env = json!({
        "version": 2, "exportDate": 1_750_000_000.0, "appVersion": "1.0", "appBuild": "1",
        "manifest": {
            "blockedChannelSenderCount": 0, "channelCount": 3, "contactCount": 2, "deviceCount": 0,
            "discoveredNodeCount": 0, "messageCount": 5, "messageRepeatCount": 0,
            "nodeStatusSnapshotCount": 0, "reactionCount": 0, "remoteNodeSessionCount": 0,
            "roomMessageCount": 0, "savedTracePathCount": 0
        },
        "devices": [], "messageRepeats": [], "reactions": [], "remoteNodeSessions": [],
        "roomMessages": [], "savedTracePaths": [], "blockedChannelSenders": [],
        "nodeStatusSnapshots": [], "discoveredNodes": [],
        "contacts": [
            {
                "id": "C1000000-0000-4000-8000-000000000001", "radioID": rid,
                "publicKey": "ERERERERERERERERERERERERERERERERERERERERERE=",
                "name": "MyNode", "typeRawValue": 1, "flags": 0, "outPathLength": 255, "outPath": "",
                "lastAdvertTimestamp": 1, "latitude": 0.0, "longitude": 0.0, "lastModified": 1,
                "isBlocked": false, "isMuted": false, "isFavorite": false, "isMyNode": true,
                "myNodeFirmwareVersion": "", "unreadCount": 0
            },
            {
                "id": "C1000000-0000-4000-8000-000000000002", "radioID": rid,
                "publicKey": "IiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiI=",
                "name": "Peer", "typeRawValue": 1, "flags": 0, "outPathLength": 2, "outPath": "AQI=",
                "lastAdvertTimestamp": 1, "latitude": 0.0, "longitude": 0.0, "lastModified": 1,
                "isBlocked": false, "isMuted": false, "isFavorite": false, "isMyNode": false,
                "unreadCount": 0
            }
        ],
        "channels": [
            {
                "id": "B1000000-0000-4000-8000-000000000000", "radioID": rid, "index": 0,
                "name": "Public", "secret": "qqqqqqqqqqqqqqqqqqqqqg==", "isEnabled": true,
                "unreadCount": 0, "floodScopeModeRawValue": "inherit"
            },
            {
                "id": "B1000000-0000-4000-8000-000000000001", "radioID": rid, "index": 1,
                "name": "AllReg", "secret": "u7u7u7u7u7u7u7u7u7u7uw==", "isEnabled": true,
                "unreadCount": 0, "floodScopeModeRawValue": "allRegions"
            },
            {
                "id": "B1000000-0000-4000-8000-000000000002", "radioID": rid, "index": 2,
                "name": "Bay", "secret": "zMzMzMzMzMzMzMzMzMzMzA==", "isEnabled": true,
                "unreadCount": 0, "regionScope": "us-west", "floodScopeModeRawValue": "specific"
            }
        ],
        "messages": [
            base_msg("D1000000-0000-4000-8000-000000000000", "rt-none", None),
            base_msg("D1000000-0000-4000-8000-000000000001", "rt-0", Some(0)),
            base_msg("D1000000-0000-4000-8000-000000000002", "rt-1", Some(1)),
            base_msg("D1000000-0000-4000-8000-000000000003", "rt-2", Some(2)),
            base_msg("D1000000-0000-4000-8000-000000000004", "rt-3", Some(3))
        ]
    });

    let staged = stage_val(&env, tmp.path(), &cancel).unwrap();
    let conn = Connection::open(staged.staging_path().unwrap()).unwrap();
    assert_eq!(
        conn.query_row::<(i64, Option<String>), _, _>(
            "SELECT out_path_length, my_node_firmware_version FROM contacts WHERE name = 'MyNode'",
            [],
            |r| Ok((r.get(0)?, r.get(1)?))
        )
        .unwrap(),
        (255, Some(String::new()))
    );
    assert_eq!(
        conn.query_row::<(i64, Option<String>), _, _>(
            "SELECT out_path_length, my_node_firmware_version FROM contacts WHERE name = 'Peer'",
            [],
            |r| Ok((r.get(0)?, r.get(1)?))
        )
        .unwrap(),
        (2, None)
    );
    for (idx, expected_mode, expected_region) in [
        (0i64, "inherit", None),
        (1, "allRegions", None),
        (2, "specific", Some("us-west".to_owned())),
    ] {
        assert_eq!(
            conn.query_row::<(String, Option<String>), _, _>(
                "SELECT flood_scope_mode_raw_value, region_scope FROM channels WHERE channel_index = ?1",
                [idx],
                |r| Ok((r.get(0)?, r.get(1)?))
            )
            .unwrap(),
            (expected_mode.to_owned(), expected_region)
        );
    }
    for (text, expected_rt) in [
        ("rt-none", None),
        ("rt-0", Some(0i64)),
        ("rt-1", Some(1)),
        ("rt-2", Some(2)),
        ("rt-3", Some(3)),
    ] {
        assert_eq!(
            conn.query_row::<Option<i64>, _, _>(
                "SELECT route_type_raw_value FROM messages WHERE text = ?1",
                [text],
                |r| r.get(0)
            )
            .unwrap(),
            expected_rt
        );
    }

    let mut invalid_rt = env;
    invalid_rt["messages"][0]["routeType"] = Value::from(4);
    assert!(matches!(
        stage_val(&invalid_rt, tmp.path(), &cancel),
        Err(BackupError::Json(_))
    ));
}

#[test]
fn stage_preserves_reader_io_errors_and_forward_compat_quick_reply_path_format() {
    use mc1_store::backup::preferences::{
        BackupUserDefaultsDto, QuickReplyPathFormatDto, QuickReplyPathSeparator,
        QuickReplyZeroHopStyle,
    };
    use std::io::{self, ErrorKind, Read};

    struct FailingReader {
        prefix: Vec<u8>,
        pos: usize,
        kind: ErrorKind,
    }
    impl Read for FailingReader {
        fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
            if self.pos < self.prefix.len() {
                let n = (self.prefix.len() - self.pos).min(buf.len());
                buf[..n].copy_from_slice(&self.prefix[self.pos..self.pos + n]);
                self.pos += n;
                return Ok(n);
            }
            Err(io::Error::new(self.kind, "simulated disk read error"))
        }
    }

    let tmp = TempDir::new().unwrap();
    let cancel = AtomicBool::new(false);
    let full = fs::read(fixtures_dir().join("full-envelope.mc1backup")).unwrap();

    let err = stage_backup_reader_with_limits(
        FailingReader {
            prefix: full[..full.len() / 3].to_vec(),
            pos: 0,
            kind: ErrorKind::PermissionDenied,
        },
        tmp.path(),
        &cancel,
        BackupLimits::default(),
    )
    .unwrap_err();
    assert!(
        matches!(&err, BackupError::Io(io_err) if io_err.kind() == ErrorKind::PermissionDenied),
        "expected BackupError::Io(PermissionDenied), got {err:?}"
    );

    let bad_err = stage_bytes(
        b"definitely-not-a-deflate-stream".to_vec(),
        tmp.path(),
        &cancel,
        BackupLimits::default(),
    )
    .unwrap_err();
    assert!(
        matches!(bad_err, BackupError::InvalidFile),
        "got {bad_err:?}"
    );

    let mut base: Value =
        serde_json::from_slice(&fs::read(fixtures_dir().join("legacy-minimal.json")).unwrap())
            .unwrap();
    base["userDefaults"] = json!({
        "quickRepliesPreferences": {
            "pathFormat": {
                "separator": "pipe",
                "uppercaseHex": false,
                "zeroHopStyle": "tilde"
            },
            "templates": []
        }
    });
    let staged = stage_val(&base, tmp.path(), &cancel).unwrap();
    let ud = staged.user_defaults.as_ref().unwrap();
    let pf = &ud.quick_replies_preferences.as_ref().unwrap().path_format;
    assert_eq!(
        pf.separator,
        QuickReplyPathSeparator::Unknown("pipe".to_owned())
    );
    assert!(!pf.uppercase_hex);
    assert_eq!(
        pf.zero_hop_style,
        QuickReplyZeroHopStyle::Unknown("tilde".to_owned())
    );
    let roundtrip_json = serde_json::to_value(pf).unwrap();
    assert_eq!(
        roundtrip_json,
        json!({ "separator": "pipe", "uppercaseHex": false, "zeroHopStyle": "tilde" })
    );

    let mut local_existing = BackupUserDefaultsDto {
        quick_replies_preferences: Some(QuickRepliesPreferencesDto {
            path_format: QuickReplyPathFormatDto {
                separator: QuickReplyPathSeparator::Arrow,
                uppercase_hex: false,
                zero_hop_style: QuickReplyZeroHopStyle::ZeroHop,
            },
            templates: vec![],
        }),
        ..Default::default()
    };
    assert!(!ud.restore_missing_into(&mut local_existing));
    assert_eq!(
        local_existing
            .quick_replies_preferences
            .as_ref()
            .unwrap()
            .path_format
            .separator,
        QuickReplyPathSeparator::Arrow
    );

    let mut local_empty = BackupUserDefaultsDto::default();
    assert!(ud.restore_missing_into(&mut local_empty));
    assert_eq!(
        local_empty
            .quick_replies_preferences
            .as_ref()
            .unwrap()
            .path_format,
        *pf
    );

    let partial_bad: QuickReplyPathFormatDto = serde_json::from_value(json!({
        "separator": 123,
        "uppercaseHex": false,
        "zeroHopStyle": "tilde"
    }))
    .unwrap();
    assert_eq!(partial_bad.separator, QuickReplyPathSeparator::Comma);
    assert!(!partial_bad.uppercase_hex);
    assert_eq!(
        partial_bad.zero_hop_style,
        QuickReplyZeroHopStyle::Unknown("tilde".to_owned())
    );

    let future_token_prefs: QuickRepliesPreferencesDto = serde_json::from_value(json!({
        "pathFormat": { "separator": "comma", "uppercaseHex": true, "zeroHopStyle": "direct" },
        "templates": [
            {
                "id": "A1E0B4C2-1001-4D8E-9A11-000000000099",
                "segments": [
                    { "type": "text", "value": "sat=" },
                    { "type": "token", "value": "futureSatelliteSignal" }
                ]
            }
        ]
    }))
    .unwrap();
    assert_eq!(future_token_prefs.templates.len(), 1);
    assert_eq!(
        serde_json::to_value(&future_token_prefs.templates[0].segments).unwrap(),
        json!([
            { "type": "text", "value": "sat=" },
            { "type": "token", "value": "futureSatelliteSignal" }
        ])
    );
}
