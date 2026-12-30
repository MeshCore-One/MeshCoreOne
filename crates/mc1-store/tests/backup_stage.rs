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
use std::fs;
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
fn stage_all_repo_backup_fixtures() {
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
            "SELECT notification_level, flood_scope FROM channels LIMIT 1",
            [],
            |r| Ok((r.get(0)?, r.get(1)?))
        )
        .unwrap(),
        (2, "named:Germany".to_owned())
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
        .query_row("SELECT endpoints_json FROM devices LIMIT 1", [], |r| {
            r.get(0)
        })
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
    bad_ver["version"] = Value::from(4);
    assert!(matches!(
        stage_val(&bad_ver, tmp.path(), &cancel),
        Err(BackupError::UnsupportedVersion {
            found: 4,
            max_supported: 3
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
    for (idx, expected_scope) in [(0i64, "inherit"), (1, "unscoped"), (2, "named:us-west")] {
        assert_eq!(
            conn.query_row::<String, _, _>(
                "SELECT flood_scope FROM channels WHERE legacy_channel_index = ?1",
                [idx],
                |r| r.get(0)
            )
            .unwrap(),
            expected_scope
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

#[test]
fn stage_golden_dirty_1x_v1_and_v2_corpus_field_level_readbacks() {
    use base64::Engine as _;
    use base64::engine::general_purpose::STANDARD as B64;

    const DISTANT_PAST: f64 = -62_135_769_600.0;
    const DISTANT_PAST_MS: i64 = -62_135_769_600_000;
    const VALID_IM4: &str = r#"im4:S[wr7*}F]C)qzB$geYLC[N;DH"~MdZ4^Vt6D=N7y49>]XBco_wR|x(YYqbUgg4B[^yTy3+T|eLd(wioM?ttPFlwJS,<:BIP#671iF,s/H:SK`ICjcEfRTD5I#i|b&>%uXeKNrp8U~$fCAA"#;
    const VALID_SQ1: &str = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\"";

    let tmp = TempDir::new().unwrap();
    let cancel = AtomicBool::new(false);

    let rid_a = "A1000000-0000-4000-8000-000000000001";
    let rid_b = "A1000000-0000-4000-8000-000000000002";
    let shared_pk = B64.encode([0x42u8; 32]);
    let zero_secret = B64.encode([0u8; 16]);
    let dup_secret = B64.encode([0x44u8; 16]);
    let overflow_secret = B64.encode([0xCCu8; 16]);
    let im4_msg_id = "D1000000-0000-4000-8000-000000000010";
    let session_id = "E1000000-0000-4000-8000-000000000001";

    let v1_dirty = json!({
        "version": 1,
        "exportDate": 1_750_000_000.0,
        "appVersion": "1.9.0",
        "appBuild": "190",
        "manifest": {
            "blockedChannelSenderCount": 0,
            "channelCount": 5,
            "contactCount": 0,
            "deviceCount": 2,
            "messageCount": 7,
            "messageRepeatCount": 0,
            "nodeStatusSnapshotCount": 0,
            "reactionCount": 1,
            "remoteNodeSessionCount": 1,
            "roomMessageCount": 0,
            "savedTracePathCount": 0
        },
        "devices": [
            {
                "id": "11000000-0000-4000-8000-000000000001", "radioID": rid_a,
                "publicKey": shared_pk, "nodeName": "GhostA",
                "firmwareVersion": 11, "firmwareVersionString": "1.11",
                "manufacturerName": "M", "buildDate": "2026", "maxContacts": 100, "maxChannels": 4,
                "frequency": 915000, "bandwidth": 250000, "spreadingFactor": 10, "codingRate": 5,
                "txPower": 20, "maxTxPower": 20, "latitude": 0.0, "longitude": 0.0, "blePin": 0,
                "manualAddContacts": false, "multiAcks": 2, "telemetryModeBase": 2,
                "telemetryModeLoc": 0, "telemetryModeEnv": 0, "advertLocationPolicy": 0,
                "lastConnected": DISTANT_PAST, "lastContactSync": 0, "isActive": false,
                "connectionMethods": [], "knownRegions": []
            },
            {
                "id": "11000000-0000-4000-8000-000000000002", "radioID": rid_b,
                "publicKey": shared_pk, "nodeName": "GhostB",
                "firmwareVersion": 11, "firmwareVersionString": "1.11",
                "manufacturerName": "M", "buildDate": "2026", "maxContacts": 100, "maxChannels": 4,
                "frequency": 915000, "bandwidth": 250000, "spreadingFactor": 10, "codingRate": 5,
                "txPower": 20, "maxTxPower": 20, "latitude": 0.0, "longitude": 0.0, "blePin": 0,
                "manualAddContacts": false, "multiAcks": 2, "telemetryModeBase": 2,
                "telemetryModeLoc": 0, "telemetryModeEnv": 0, "advertLocationPolicy": 0,
                "lastConnected": 1_700_000_000.0, "lastContactSync": 0, "isActive": false,
                "connectionMethods": [], "knownRegions": []
            }
        ],
        "contacts": [],
        "channels": [
            {
                "id": "B1000000-0000-4000-8000-000000000000", "radioID": rid_a, "index": 0,
                "name": "Public", "secret": zero_secret, "isEnabled": true, "unreadCount": 2,
                "lastMessageDate": DISTANT_PAST
            },
            {
                "id": "B1000000-0000-4000-8000-000000000001", "radioID": rid_a, "index": 1,
                "name": "GhostOpsA", "secret": dup_secret, "isEnabled": true, "unreadCount": 1
            },
            {
                "id": "B1000000-0000-4000-8000-000000000002", "radioID": rid_b, "index": 2,
                "name": "GhostOpsB", "secret": dup_secret, "isEnabled": true, "unreadCount": 3
            },
            {
                "id": "B1000000-0000-4000-8000-000000000003", "radioID": rid_a, "index": 3,
                "name": "", "secret": zero_secret, "isEnabled": false, "unreadCount": 0
            },
            {
                "id": "B1000000-0000-4000-8000-000000000009", "radioID": rid_a, "index": 9,
                "name": "Overflow9", "secret": overflow_secret, "isEnabled": true, "unreadCount": 0
            }
        ],
        "messages": [
            {
                "id": "D1000000-0000-4000-8000-000000000001", "radioID": rid_a, "channelIndex": 5,
                "text": "orphan slot msg", "timestamp": 100, "createdAt": 100.0,
                "direction": 0, "status": 3, "textType": 0, "pathLength": 0, "isRead": true,
                "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                "deduplicationKey": "ch-5-orphan", "linkPreviewFetched": false,
                "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                "timestampCorrected": false
            },
            {
                "id": "D1000000-0000-4000-8000-000000000002", "radioID": rid_a, "channelIndex": 9,
                "text": "overflow msg", "timestamp": 101, "createdAt": 101.0,
                "sortDate": DISTANT_PAST,
                "direction": 0, "status": 3, "textType": 0, "pathLength": 0, "isRead": true,
                "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                "deduplicationKey": "ch-9-overflow", "linkPreviewFetched": false,
                "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                "timestampCorrected": false
            },
            {
                "id": im4_msg_id, "radioID": rid_a, "channelIndex": 1,
                "text": VALID_IM4, "timestamp": 102, "createdAt": 102.0, "sortDate": 102.0,
                "direction": 0, "status": 3, "textType": 0, "pathLength": 0, "isRead": true,
                "senderTimestamp": 0, "senderNodeName": "Alice",
                "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                "deduplicationKey": "ch-1-im4-dg", "linkPreviewFetched": false,
                "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                "timestampCorrected": false
            },
            {
                "id": "D1000000-0000-4000-8000-000000000011", "radioID": rid_b, "channelIndex": 2,
                "text": VALID_SQ1, "timestamp": 103, "createdAt": 103.0, "sortDate": 103.0,
                "direction": 0, "status": 3, "textType": 0, "pathLength": 0, "isRead": true,
                "senderTimestamp": 103, "senderNodeName": "Bob",
                "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                "deduplicationKey": "ch-2-sq1-103", "linkPreviewFetched": false,
                "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                "timestampCorrected": false
            },
            {
                "id": "D1000000-0000-4000-8000-000000000012", "radioID": rid_a, "channelIndex": 1,
                "text": "r:11223344:👍", "timestamp": 104, "createdAt": 104.0, "sortDate": 104.0,
                "direction": 1, "status": 2, "textType": 0, "pathLength": 0, "isRead": true,
                "reactionTargetMessageID": im4_msg_id, "reactionSenderName": "Me",
                "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                "linkPreviewFetched": false, "containsSelfMention": false, "mentionSeen": false,
                "failureSeen": false, "timestampCorrected": false
            },
            {
                "id": "D1000000-0000-4000-8000-000000000013", "radioID": rid_a, "channelIndex": 1,
                "text": "r:55667788:🔥", "timestamp": 105, "createdAt": 105.0, "sortDate": 105.0,
                "direction": 1, "status": 0, "textType": 0, "pathLength": 0, "isRead": true,
                "reactionTargetMessageID": im4_msg_id,
                "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                "linkPreviewFetched": false, "containsSelfMention": false, "mentionSeen": false,
                "failureSeen": false, "timestampCorrected": false
            },
            {
                "id": "D1000000-0000-4000-8000-000000000014", "radioID": rid_a, "channelIndex": 1,
                "text": "r:99aabbcc:❤️", "timestamp": 106, "createdAt": 106.0, "sortDate": 106.0,
                "direction": 1, "status": 4, "textType": 0, "pathLength": 0, "isRead": true,
                "reactionTargetMessageID": im4_msg_id, "reactionSenderName": "Me",
                "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                "linkPreviewFetched": false, "containsSelfMention": false, "mentionSeen": false,
                "failureSeen": false, "timestampCorrected": false
            }
        ],
        "messageRepeats": [],
        "reactions": [
            {
                "id": "F1000000-0000-4000-8000-000000000001", "radioID": rid_a,
                "messageID": "D1000000-0000-4000-8000-000000000002", "channelIndex": 9,
                "emoji": "👍", "senderName": "Alice", "messageHash": "deadbeef",
                "rawText": "r:deadbeef:👍", "receivedAt": 107.0
            }
        ],
        "remoteNodeSessions": [
            {
                "id": session_id, "radioID": rid_a,
                "publicKey": B64.encode([0xE1u8; 32]),
                "name": "AdminRoom", "role": 3, "latitude": 37.5, "longitude": -122.1,
                "isConnected": true, "permissionLevel": 2,
                "lastConnectedDate": DISTANT_PAST, "lastBatteryMillivolts": 3950,
                "lastUptimeSeconds": 7200, "lastNoiseFloor": -112,
                "unreadCount": 4, "isPinned": true, "lastRxAirtimeSeconds": 88,
                "neighborCount": 5, "lastSyncTimestamp": 150, "lastMessageDate": 210.0
            }
        ],
        "roomMessages": [],
        "savedTracePaths": [],
        "blockedChannelSenders": [],
        "nodeStatusSnapshots": []
    });

    let staged = stage_val(&v1_dirty, tmp.path(), &cancel).unwrap();
    assert_eq!(staged.version, 1);
    let conn = Connection::open(staged.staging_path().unwrap()).unwrap();

    assert_eq!(
        conn.query_row::<i64, _, _>(
            "SELECT last_connected_ms FROM devices WHERE node_name = 'GhostA'",
            [],
            |r| r.get(0)
        )
        .unwrap(),
        DISTANT_PAST_MS
    );
    assert_eq!(
        conn.query_row::<(String, Vec<u8>, i64, i64, Option<i64>), _, _>(
            "SELECT name, secret, is_enabled, notification_level, last_message_date_ms FROM channels WHERE legacy_channel_index = 0",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?))
        )
        .unwrap(),
        (
            "Public".to_owned(),
            mc1_store::PUBLIC_CHANNEL_SECRET.to_vec(),
            1,
            2,
            Some(DISTANT_PAST_MS)
        )
    );
    assert_eq!(
        conn.query_row::<(String, Vec<u8>, i64), _, _>(
            "SELECT name, secret, is_enabled FROM channels WHERE legacy_channel_index = 3",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?))
        )
        .unwrap(),
        (String::new(), vec![0u8; 16], 0)
    );
    assert_eq!(
        conn.query_row::<(i64, Vec<u8>), _, _>(
            "SELECT legacy_channel_index, secret FROM channels WHERE name = 'Overflow9'",
            [],
            |r| Ok((r.get(0)?, r.get(1)?))
        )
        .unwrap(),
        (9, vec![0xCC; 16])
    );

    assert_eq!(
        conn.query_row::<(Option<Vec<u8>>, Option<Vec<u8>>, Option<i64>, i64, i64), _, _>(
            "SELECT contact_id, channel_id, legacy_channel_index, sort_date_ms, transport_raw_value FROM messages WHERE text = 'orphan slot msg'",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?))
        )
        .unwrap(),
        (None, None, Some(5), 100_000, 0)
    );
    assert_eq!(
        conn.query_row::<i64, _, _>(
            "SELECT sort_date_ms FROM messages WHERE text = 'overflow msg'",
            [],
            |r| r.get(0)
        )
        .unwrap(),
        DISTANT_PAST_MS
    );
    assert_eq!(
        conn.query_row::<(String, i64, String, bool, bool, bool, bool, Option<String>), _, _>(
            "SELECT text, transport_raw_value, payload_kind, media_sha256 IS NOT NULL, has_wire_send_time, has_inline_media, deduplication_key IS NOT NULL, searchable_text_override FROM messages WHERE text = ?1",
            [VALID_IM4],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?, r.get(7)?))
        )
        .unwrap(),
        (VALID_IM4.to_owned(), 1, "mco_image".to_owned(), true, false, false, true, Some(String::new()))
    );
    assert_eq!(
        conn.query_row::<(String, i64, String, bool, bool, bool, bool, Option<String>), _, _>(
            "SELECT text, transport_raw_value, payload_kind, media_sha256 IS NOT NULL, has_wire_send_time, has_inline_media, deduplication_key IS NOT NULL, searchable_text_override FROM messages WHERE text = ?1",
            [VALID_SQ1],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?, r.get(7)?))
        )
        .unwrap(),
        (VALID_SQ1.to_owned(), 2, "mesh_seq".to_owned(), true, true, false, true, Some(String::new()))
    );
    for (text, expected_status, expected_sender) in [
        ("r:11223344:👍", "sent", Some("Me".to_owned())),
        ("r:55667788:🔥", "pending", None),
        ("r:99aabbcc:❤️", "failed", Some("Me".to_owned())),
    ] {
        let (status, target_is_some, sender): (String, bool, Option<String>) = conn
            .query_row(
                "SELECT status, reaction_target_message_id IS NOT NULL, reaction_sender_name FROM messages WHERE text = ?1",
                [text],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .unwrap();
        assert_eq!(
            (status.as_str(), target_is_some, sender),
            (expected_status, true, expected_sender)
        );
    }

    assert_eq!(
        conn.query_row::<(i64, i64, i64, Option<i64>, bool), _, _>(
            "SELECT permission_level_raw_value, unread_count, notification_level, last_connected_ms, is_pinned FROM room_memberships LIMIT 1",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?))
        )
        .unwrap(),
        (2, 4, 2, Some(DISTANT_PAST_MS), true)
    );
    assert_eq!(
        conn.query_row::<(i64, i64, Option<i64>, String), _, _>(
            "SELECT role_raw_value, permission_level_raw_value, last_connected_ms, name FROM remote_admin_targets LIMIT 1",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?))
        )
        .unwrap(),
        (3, 2, Some(DISTANT_PAST_MS), "AdminRoom".to_owned())
    );

    let mut neg_notif_ch = v1_dirty.clone();
    neg_notif_ch["channels"][0]["notificationLevel"] = json!(-1);
    assert!(matches!(
        stage_val(&neg_notif_ch, tmp.path(), &cancel),
        Err(BackupError::Json(_))
    ));

    let mut neg_notif_session = v1_dirty;
    neg_notif_session["remoteNodeSessions"][0]["notificationLevel"] = json!(-1);
    assert!(matches!(
        stage_val(&neg_notif_session, tmp.path(), &cancel),
        Err(BackupError::Json(_))
    ));
}

#[test]
fn stage_v3_channels_without_index_and_messages_with_channel_id() {
    use base64::Engine as _;
    use base64::engine::general_purpose::STANDARD as B64;

    let tmp = TempDir::new().unwrap();
    let cancel = AtomicBool::new(false);
    let rid = "A3000000-0000-4000-8000-000000000001";
    let ch1 = "B3000000-0000-4000-8000-000000000001";
    let ch2 = "B3000000-0000-4000-8000-000000000002";
    let msg_id = "D3000000-0000-4000-8000-000000000001";
    let v3_env = json!({
        "version": 3,
        "exportDateMs": 1_750_000_000_000_i64,
        "appVersion": "2.0.0",
        "appBuild": "200",
        "manifest": {
            "blockedChannelSenderCount": 0,
            "channelCount": 2,
            "contactCount": 0,
            "deviceCount": 0,
            "discoveredNodeCount": 0,
            "mediaBlobCount": 0,
            "messageCount": 1,
            "messageRepeatCount": 0,
            "nodeStatusSnapshotCount": 0,
            "radioChannelSlotCount": 0,
            "radioKeyAliasCount": 0,
            "radioWifiEndpointCount": 0,
            "reactionCount": 1,
            "remoteAdminTargetCount": 0,
            "roomMembershipCount": 0,
            "roomMessageCount": 0,
            "savedTracePathCount": 0,
            "textRuleCount": 0,
            "userPreferenceCount": 0
        },
        "devices": [],
        "radioKeyAliases": [],
        "radioWifiEndpoints": [],
        "radioChannelSlots": [],
        "mediaBlobs": [],
        "textRules": [],
        "userPreferences": [],
        "contacts": [],
        "channels": [
            {
                "id": ch1,
                "radioID": rid,
                "name": "Public",
                "secret": B64.encode(mc1_store::PUBLIC_CHANNEL_SECRET),
                "kind": "public",
                "floodScope": { "mode": "inherit" },
                "isPinned": false,
                "notificationLevel": 2,
                "unreadCount": 0
            },
            {
                "id": ch2,
                "radioID": rid,
                "name": "Ops",
                "secret": B64.encode([0x44u8; 16]),
                "kind": "private",
                "floodScope": { "mode": "inherit" },
                "isPinned": false,
                "notificationLevel": 2,
                "unreadCount": 1
            }
        ],
        "messages": [
            {
                "id": msg_id,
                "radioID": rid,
                "channelID": ch2,
                "text": "v3 channel msg",
                "timestamp": 500,
                "createdAtMs": 500_000_i64,
                "sortDateMs": 500_000_i64,
                "deduplicationKey": "ch-dk-v3-1",
                "direction": 0,
                "status": "received",
                "textType": 0,
                "pathLength": 0,
                "heardRepeats": 0,
                "sendCount": 1,
                "retryAttempt": 0,
                "maxRetryAttempts": 0,
                "containsSelfMention": false,
                "mentionSeen": false,
                "failureSeen": false,
                "timestampCorrected": false
            }
        ],
        "messageRepeats": [],
        "reactions": [
            {
                "id": "F3000000-0000-4000-8000-000000000001",
                "radioID": rid,
                "messageID": msg_id,
                "emoji": "👍",
                "senderName": "Alice",
                "messageHash": "deadbeef",
                "rawText": "r:deadbeef:👍",
                "receivedAtMs": 501_000_i64
            }
        ],
        "remoteAdminTargets": [],
        "roomMemberships": [],
        "roomMessages": [],
        "savedTracePaths": [],
        "blockedChannelSenders": [],
        "nodeStatusSnapshots": [],
        "discoveredNodes": []
    });

    let staged = stage_val(&v3_env, tmp.path(), &cancel).unwrap();
    assert_eq!(staged.version, 3);
    let conn = Connection::open(staged.staging_path().unwrap()).unwrap();
    let ch_count: i64 = conn
        .query_row(
            "SELECT COUNT(*) FROM channels WHERE legacy_channel_index IS NULL;",
            [],
            |r| r.get(0),
        )
        .unwrap();
    assert_eq!(ch_count, 2);
    let (has_ch_id, legacy_idx): (bool, Option<i64>) = conn
        .query_row(
            "SELECT channel_id IS NOT NULL, legacy_channel_index FROM messages WHERE text = 'v3 channel msg';",
            [],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .unwrap();
    assert_eq!((has_ch_id, legacy_idx), (true, None));

    let mut v3_with_legacy_idx = v3_env.clone();
    v3_with_legacy_idx["channels"][0]["index"] = json!(0);
    assert!(matches!(
        stage_val(&v3_with_legacy_idx, tmp.path(), &cancel),
        Err(BackupError::Json(_))
    ));

    let mut mixed_msg = v3_env;
    mixed_msg["messages"][0]["channelIndex"] = json!(1);
    assert!(matches!(
        stage_val(&mixed_msg, tmp.path(), &cancel),
        Err(BackupError::Json(_))
    ));
}

#[test]
fn v3_message_json_omits_deduplication_key_and_preserves_media_and_reaction_status() {
    use mc1_store::backup::dto::{
        MessageDto, MessagePayloadKind, MessageStatus, ReactionDto, ReactionStatus,
    };

    let msg = MessageDto {
        ack_code: None,
        admitted_seq: 42,
        channel_id: Some([0x22; 16]),
        contact_id: None,
        contains_self_mention: false,
        created_at_ms: 1_750_000_000_000,
        deduplication_key: Some("internal-sha256-never-exported".to_owned()),
        direction: 0,
        failure_seen: false,
        has_inline_media: false,
        has_wire_send_time: false,
        heard_repeats: 0,
        id: [0x11; 16],
        link_preview_fetched: false,
        link_preview_icon_data: None,
        link_preview_image_data: None,
        link_preview_title: None,
        link_preview_url: None,
        max_retry_attempts: 0,
        media_blob: Some(vec![0x01, 0x02, 0x03, 0x04]),
        media_sha256: None,
        mention_seen: false,
        path_length: 0,
        path_nodes: None,
        payload_kind: MessagePayloadKind::McoImage,
        radio_id: [0x33; 16],
        reaction_summary: None,
        region_scope: None,
        region_scope_matches: Vec::new(),
        reply_to_id: None,
        retry_attempt: 0,
        round_trip_time: None,
        route_type: None,
        rssi: None,
        send_count: 1,
        sender_key_prefix: None,
        sender_node_name: Some("Alice".to_owned()),
        sender_timestamp: Some(0),
        snr: None,
        sort_date_ms: 1_750_000_000_000,
        status: MessageStatus::Received,
        text: "im4:ABCD".to_owned(),
        text_type: 0,
        timestamp: 1_750_000_000,
        timestamp_corrected: false,
        transport_raw_value: Some(1),
        updated_at_ms: 0,
    };

    let v3_json = serde_json::to_value(&msg).unwrap();
    let obj = v3_json.as_object().unwrap();
    assert!(!obj.contains_key("deduplicationKey"));
    assert!(!obj.contains_key("isRead"));
    assert!(!obj.contains_key("admittedSeq"));
    assert_eq!(obj.get("status"), Some(&json!("received")));
    assert_eq!(obj.get("payloadKind"), Some(&json!("mcoImage")));
    assert_eq!(obj.get("hasWireSendTime"), Some(&json!(false)));
    assert_eq!(obj.get("mediaBlob"), Some(&json!("AQIDBA==")));

    let decoded: MessageDto = serde_json::from_value(v3_json).unwrap();
    assert_eq!(decoded.deduplication_key, None);
    assert_eq!(decoded.admitted_seq, 0);
    assert_eq!(decoded.created_at_ms, 1_750_000_000_000);
    assert_eq!(decoded.sort_date_ms, 1_750_000_000_000);
    assert_eq!(decoded.status, MessageStatus::Received);
    assert_eq!(decoded.payload_kind, MessagePayloadKind::McoImage);
    assert_eq!(decoded.media_blob, Some(vec![0x01, 0x02, 0x03, 0x04]));
    assert_eq!(decoded.media_sha256, None);
    assert_eq!(decoded.updated_at_ms, 0);
    assert!(!decoded.has_wire_send_time);

    let legacy_rx_json = json!({
        "id": "F3000000-0000-4000-8000-000000000009",
        "radioID": "A3000000-0000-4000-8000-000000000001",
        "messageID": "D3000000-0000-4000-8000-000000000001",
        "emoji": "🔥",
        "senderName": "Bob",
        "messageHash": "deadbeef",
        "rawText": "🔥@[Alice]\ndeadbeef",
        "receivedAt": 1_750_000_001.0
    });
    let legacy_rx: ReactionDto = serde_json::from_value(legacy_rx_json).unwrap();
    assert_eq!(legacy_rx.received_at_ms, 1_750_000_001_000);
    assert_eq!(legacy_rx.status, ReactionStatus::Incoming);
    assert!(!legacy_rx.failure_seen);
}

#[test]
fn stage_upcasts_v1_v2_split_delivery_statuses_and_rejects_v3_contradictions() {
    use base64::{Engine as _, engine::general_purpose::STANDARD as B64};
    use mc1_store::backup::dto::{
        BroadcastDeliveryStatus, DmDeliveryStatus, MessageDto, MessageStatus, RoomMessageDto,
        RoomMessageStatus,
    };

    let tmp = TempDir::new().unwrap();
    let cancel = AtomicBool::new(false);
    let rid = "A4000000-0000-4000-8000-000000000001";
    let cid = "C4000000-0000-4000-8000-000000000001";
    let sess_id = "E4000000-0000-4000-8000-000000000001";

    let mk_v2_msg = |id: &str, ch_idx: Option<u8>, dir: i64, status: i64, is_read: bool| {
        let mut obj = json!({
            "id": id,
            "radioID": rid,
            "text": id,
            "timestamp": 100,
            "createdAt": 100.0,
            "sortDate": 100.0,
            "direction": dir,
            "status": status,
            "textType": 0,
            "pathLength": 0,
            "isRead": is_read,
            "heardRepeats": 0,
            "sendCount": 1,
            "retryAttempt": 0,
            "maxRetryAttempts": 0,
            "linkPreviewFetched": false,
            "containsSelfMention": false,
            "mentionSeen": false,
            "failureSeen": false,
            "timestampCorrected": false
        });
        if let Some(idx) = ch_idx {
            obj["channelIndex"] = json!(idx);
        } else {
            obj["contactID"] = json!(cid);
        }
        obj
    };
    let mk_v2_rm = |id: &str, from_self: bool, status_raw: i64| {
        json!({
            "id": id,
            "sessionID": sess_id,
            "authorKeyPrefix": "AQIDBA==",
            "text": id,
            "timestamp": 200,
            "createdAt": 200.0,
            "isFromSelf": from_self,
            "deduplicationKey": id,
            "statusRawValue": status_raw,
            "retryAttempt": 0,
            "maxRetryAttempts": 3,
            "failureSeen": false
        })
    };

    let v2_env = json!({
        "version": 2,
        "exportDate": 1_750_000_000.0,
        "appVersion": "1.0",
        "appBuild": "1",
        "manifest": {
            "blockedChannelSenderCount": 0,
            "channelCount": 1,
            "contactCount": 0,
            "deviceCount": 0,
            "discoveredNodeCount": 0,
            "messageCount": 6,
            "messageRepeatCount": 0,
            "nodeStatusSnapshotCount": 0,
            "reactionCount": 0,
            "remoteNodeSessionCount": 0,
            "roomMessageCount": 4,
            "savedTracePathCount": 0
        },
        "devices": [],
        "contacts": [],
        "channels": [{
            "id": "B4000000-0000-4000-8000-000000000001",
            "radioID": rid,
            "index": 0,
            "name": "Public",
            "secret": B64.encode(mc1_store::PUBLIC_CHANNEL_SECRET),
            "isEnabled": true,
            "unreadCount": 2
        }],
        "messages": [
            mk_v2_msg("D4000000-0000-4000-8000-000000000001", None, 0, 3, false),
            mk_v2_msg("D4000000-0000-4000-8000-000000000002", Some(0), 0, 2, true),
            mk_v2_msg("D4000000-0000-4000-8000-000000000003", None, 1, 3, true),
            mk_v2_msg("D4000000-0000-4000-8000-000000000004", None, 1, 5, true),
            mk_v2_msg("D4000000-0000-4000-8000-000000000005", Some(0), 1, 3, true),
            mk_v2_msg("D4000000-0000-4000-8000-000000000006", Some(0), 1, 5, true)
        ],
        "messageRepeats": [],
        "reactions": [],
        "remoteNodeSessions": [],
        "roomMessages": [
            mk_v2_rm("F4000000-0000-4000-8000-000000000001", false, 3),
            mk_v2_rm("F4000000-0000-4000-8000-000000000002", true, 3),
            mk_v2_rm("F4000000-0000-4000-8000-000000000003", true, 5),
            mk_v2_rm("F4000000-0000-4000-8000-000000000004", true, 4)
        ],
        "savedTracePaths": [],
        "blockedChannelSenders": [],
        "nodeStatusSnapshots": [],
        "discoveredNodes": []
    });

    let staged = stage_val(&v2_env, tmp.path(), &cancel).unwrap();
    let conn = Connection::open(staged.staging_path().unwrap()).unwrap();
    for (text, exp_status, exp_read) in [
        (
            "D4000000-0000-4000-8000-000000000001",
            "received",
            Some(false),
        ),
        (
            "D4000000-0000-4000-8000-000000000002",
            "received",
            Some(true),
        ),
        (
            "D4000000-0000-4000-8000-000000000003",
            "delivered",
            Some(true),
        ),
        (
            "D4000000-0000-4000-8000-000000000004",
            "pending",
            Some(true),
        ),
        ("D4000000-0000-4000-8000-000000000005", "sent", Some(true)),
        (
            "D4000000-0000-4000-8000-000000000006",
            "pending",
            Some(true),
        ),
    ] {
        let (status, is_read): (String, Option<bool>) = conn
            .query_row(
                "SELECT status, is_read FROM messages WHERE text = ?1;",
                [text],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .unwrap();
        assert_eq!((status.as_str(), is_read), (exp_status, exp_read));
    }
    for (text, exp_status) in [
        ("F4000000-0000-4000-8000-000000000001", "received"),
        ("F4000000-0000-4000-8000-000000000002", "sent"),
        ("F4000000-0000-4000-8000-000000000003", "pending"),
        ("F4000000-0000-4000-8000-000000000004", "failed"),
    ] {
        let status: String = conn
            .query_row(
                "SELECT status FROM room_messages WHERE text = ?1;",
                [text],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(status, exp_status);
    }

    let mut v3_bad_in = json!({
        "id": "D4000000-0000-4000-8000-000000000010",
        "radioID": rid,
        "contactID": cid,
        "text": "bad",
        "timestamp": 100,
        "createdAt": 100.0,
        "sortDate": 100.0,
        "direction": 0,
        "status": { "dmOutgoing": "delivered" },
        "textType": 0,
        "pathLength": 0,
        "heardRepeats": 0,
        "sendCount": 1,
        "retryAttempt": 0,
        "maxRetryAttempts": 0,
        "linkPreviewFetched": false,
        "containsSelfMention": false,
        "mentionSeen": false,
        "failureSeen": false,
        "timestampCorrected": false
    });
    assert!(serde_json::from_value::<MessageDto>(v3_bad_in.clone()).is_err());

    v3_bad_in["direction"] = json!(1);
    v3_bad_in["channelID"] = json!("B4000000-0000-4000-8000-000000000001");
    assert!(serde_json::from_value::<MessageDto>(v3_bad_in.clone()).is_err());

    v3_bad_in["status"] = json!({ "channelOutgoing": "sent" });
    let ch_ok: MessageDto = serde_json::from_value(v3_bad_in).unwrap();
    assert_eq!(
        ch_ok.status,
        MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent)
    );

    let dm_out_json =
        serde_json::to_value(MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered)).unwrap();
    assert_eq!(dm_out_json, json!({ "dmOutgoing": "delivered" }));

    let v3_bad_rm = json!({
        "id": "F4000000-0000-4000-8000-000000000010",
        "roomMembershipID": sess_id,
        "author": { "remote": { "prefix": "AQIDBA==" } },
        "text": "bad",
        "timestamp": 200,
        "createdAt": 200.0,
        "deduplicationKey": "rm-bad",
        "status": { "outgoing": "sent" },
        "retryAttempt": 0,
        "maxRetryAttempts": 0,
        "failureSeen": false
    });
    assert!(serde_json::from_value::<RoomMessageDto>(v3_bad_rm).is_err());

    let v3_ok_rm = json!({
        "id": "F4000000-0000-4000-8000-000000000011",
        "roomMembershipID": sess_id,
        "author": "selfLocal",
        "text": "ok",
        "timestamp": 200,
        "createdAt": 200.0,
        "deduplicationKey": "rm-ok",
        "status": { "outgoing": "sent" },
        "retryAttempt": 0,
        "maxRetryAttempts": 0,
        "failureSeen": false
    });
    let rm_ok: RoomMessageDto = serde_json::from_value(v3_ok_rm).unwrap();
    assert_eq!(
        rm_ok.status,
        RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent)
    );
    assert_eq!(
        rm_ok.author,
        mc1_store::backup::dto::RoomPostAuthor::SelfLocal
    );
}

#[test]
fn stage_version_conditional_session_keys_dual_upcast_and_room_post_author_rejections() {
    use base64::Engine as _;
    use base64::engine::general_purpose::STANDARD as B64;

    let tmp = TempDir::new().unwrap();
    let cancel = AtomicBool::new(false);
    let rid = "A5000000-0000-4000-8000-000000000001";
    let admin_room_id = "E5000000-0000-4000-8000-000000000001";
    let guest_room_id = "E5000000-0000-4000-8000-000000000002";
    let rep_id = "E5000000-0000-4000-8000-000000000003";
    let sensor_id = "E5000000-0000-4000-8000-000000000004";

    let v2_env = json!({
        "version": 2,
        "exportDate": 1_750_000_000.0,
        "appVersion": "1.9.0",
        "appBuild": "90",
        "manifest": {
            "blockedChannelSenderCount": 0,
            "channelCount": 0,
            "contactCount": 0,
            "deviceCount": 0,
            "discoveredNodeCount": 0,
            "messageCount": 0,
            "messageRepeatCount": 0,
            "nodeStatusSnapshotCount": 0,
            "reactionCount": 0,
            "remoteNodeSessionCount": 4,
            "roomMessageCount": 3,
            "savedTracePathCount": 0
        },
        "devices": [],
        "contacts": [],
        "channels": [],
        "messages": [],
        "messageRepeats": [],
        "reactions": [],
        "remoteNodeSessions": [
            {
                "id": admin_room_id, "radioID": rid, "publicKey": B64.encode([0x11u8; 32]),
                "name": "AdminRoom", "role": 3, "latitude": 1.0, "longitude": 2.0,
                "isConnected": false, "permissionLevel": 2, "lastConnectedDate": 500.0,
                "unreadCount": 2, "isPinned": true, "neighborCount": 0, "lastSyncTimestamp": 42
            },
            {
                "id": guest_room_id, "radioID": rid, "publicKey": B64.encode([0x22u8; 32]),
                "name": "GuestRoom", "role": 3, "latitude": 0.0, "longitude": 0.0,
                "isConnected": false, "permissionLevel": 0,
                "unreadCount": 0, "neighborCount": 0, "lastSyncTimestamp": 0
            },
            {
                "id": rep_id, "radioID": rid, "publicKey": B64.encode([0x33u8; 32]),
                "name": "Repeater", "role": 2, "latitude": 3.0, "longitude": 4.0,
                "isConnected": false, "permissionLevel": 2, "lastConnectedDate": 600.0,
                "unreadCount": 0, "neighborCount": 1, "lastSyncTimestamp": 0
            },
            {
                "id": sensor_id, "radioID": rid, "publicKey": B64.encode([0x44u8; 32]),
                "name": "Sensor", "role": 4, "latitude": 5.0, "longitude": 6.0,
                "isConnected": false, "permissionLevel": 0,
                "unreadCount": 0, "neighborCount": 0, "lastSyncTimestamp": 0
            }
        ],
        "roomMessages": [
            {
                "id": "F5000000-0000-4000-8000-000000000001",
                "sessionID": admin_room_id,
                "authorKeyPrefix": B64.encode([0x01u8, 0x02, 0x03, 0x04]),
                "authorName": "Me",
                "text": "self-legacy",
                "timestamp": 100,
                "createdAt": 100.0,
                "isFromSelf": true,
                "deduplicationKey": "dk-1",
                "statusRawValue": 2,
                "retryAttempt": 0,
                "maxRetryAttempts": 0
            },
            {
                "id": "F5000000-0000-4000-8000-000000000002",
                "sessionID": admin_room_id,
                "authorKeyPrefix": B64.encode([0u8; 4]),
                "text": "unsigned-legacy",
                "timestamp": 101,
                "createdAt": 101.0,
                "isFromSelf": false,
                "deduplicationKey": "dk-2",
                "statusRawValue": 2,
                "retryAttempt": 0,
                "maxRetryAttempts": 0
            },
            {
                "id": "F5000000-0000-4000-8000-000000000003",
                "sessionID": admin_room_id,
                "authorKeyPrefix": B64.encode([0xDEu8, 0xAD, 0xBE, 0xEF]),
                "authorName": "Bob",
                "text": "signed-legacy",
                "timestamp": 102,
                "createdAt": 102.0,
                "isFromSelf": false,
                "deduplicationKey": "dk-3",
                "statusRawValue": 2,
                "retryAttempt": 0,
                "maxRetryAttempts": 0
            }
        ],
        "savedTracePaths": [],
        "blockedChannelSenders": [],
        "nodeStatusSnapshots": [],
        "discoveredNodes": []
    });

    let staged = stage_val(&v2_env, tmp.path(), &cancel).unwrap();
    assert_eq!(staged.manifest.room_membership_count, 2);
    assert_eq!(staged.manifest.remote_admin_target_count, 3);
    let conn = Connection::open(staged.staging_path().unwrap()).unwrap();
    let self_row: (String, Option<Vec<u8>>, Option<String>, String) = conn
        .query_row(
            "SELECT author_kind, author_key_prefix, author_name, status FROM room_messages WHERE text = 'self-legacy';",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .unwrap();
    assert_eq!(self_row, ("self_local".into(), None, None, "sent".into()));
    let unsigned_row: (String, Option<Vec<u8>>, Option<String>) = conn
        .query_row(
            "SELECT author_kind, author_key_prefix, author_name FROM room_messages WHERE text = 'unsigned-legacy';",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .unwrap();
    assert_eq!(unsigned_row, ("remote".into(), None, None));
    let signed_row: (String, Option<Vec<u8>>, Option<String>) = conn
        .query_row(
            "SELECT author_kind, author_key_prefix, author_name FROM room_messages WHERE text = 'signed-legacy';",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .unwrap();
    assert_eq!(
        signed_row,
        (
            "remote".into(),
            Some(vec![0xDE, 0xAD, 0xBE, 0xEF]),
            Some("Bob".into())
        )
    );

    let mut v2_with_v3_key = v2_env.clone();
    v2_with_v3_key
        .as_object_mut()
        .unwrap()
        .insert("roomMemberships".into(), json!([]));
    assert!(matches!(
        stage_val(&v2_with_v3_key, tmp.path(), &cancel),
        Err(BackupError::InvalidFile)
    ));

    let v3_base = json!({
        "version": 3,
        "exportDateMs": 1_750_000_000_000_i64,
        "appVersion": "2.0.0",
        "appBuild": "200",
        "manifest": {
            "blockedChannelSenderCount": 0,
            "channelCount": 0,
            "contactCount": 0,
            "deviceCount": 0,
            "discoveredNodeCount": 0,
            "mediaBlobCount": 0,
            "messageCount": 0,
            "messageRepeatCount": 0,
            "nodeStatusSnapshotCount": 0,
            "radioChannelSlotCount": 0,
            "radioKeyAliasCount": 0,
            "radioWifiEndpointCount": 0,
            "reactionCount": 0,
            "remoteAdminTargetCount": 0,
            "roomMembershipCount": 0,
            "roomMessageCount": 0,
            "savedTracePathCount": 0,
            "textRuleCount": 0,
            "userPreferenceCount": 0
        },
        "devices": [],
        "radioKeyAliases": [],
        "radioWifiEndpoints": [],
        "radioChannelSlots": [],
        "mediaBlobs": [],
        "textRules": [],
        "userPreferences": [],
        "contacts": [],
        "channels": [],
        "messages": [],
        "messageRepeats": [],
        "reactions": [],
        "remoteAdminTargets": [],
        "roomMemberships": [],
        "roomMessages": [],
        "savedTracePaths": [],
        "blockedChannelSenders": [],
        "nodeStatusSnapshots": [],
        "discoveredNodes": []
    });
    assert!(stage_val(&v3_base, tmp.path(), &cancel).is_ok());

    let mut v3_with_legacy_key = v3_base.clone();
    v3_with_legacy_key
        .as_object_mut()
        .unwrap()
        .insert("remoteNodeSessions".into(), json!([]));
    assert!(matches!(
        stage_val(&v3_with_legacy_key, tmp.path(), &cancel),
        Err(BackupError::InvalidFile)
    ));

    let mut v3_missing_admin_key = v3_base.clone();
    v3_missing_admin_key
        .as_object_mut()
        .unwrap()
        .remove("remoteAdminTargets");
    assert!(matches!(
        stage_val(&v3_missing_admin_key, tmp.path(), &cancel),
        Err(BackupError::InvalidFile)
    ));

    let mut v3_mixed_manifest = v3_base.clone();
    v3_mixed_manifest["manifest"]
        .as_object_mut()
        .unwrap()
        .insert("remoteNodeSessionCount".into(), json!(0));
    assert!(matches!(
        stage_val(&v3_mixed_manifest, tmp.path(), &cancel),
        Err(BackupError::Json(_))
    ));

    let mut v3_self_me = v3_base.clone();
    v3_self_me["manifest"]["roomMessageCount"] = json!(1);
    v3_self_me["roomMessages"] = json!([{
        "id": "F5000000-0000-4000-8000-000000000010",
        "roomMembershipID": admin_room_id,
        "author": "selfLocal",
        "authorName": "Me",
        "text": "bad",
        "timestamp": 100,
        "createdAtMs": 100_000_i64,
        "deduplicationKey": "dk-bad-me",
        "status": { "outgoing": "sent" },
        "retryAttempt": 0,
        "maxRetryAttempts": 0
    }]);
    assert!(matches!(
        stage_val(&v3_self_me, tmp.path(), &cancel),
        Err(BackupError::Json(_))
    ));

    let mut v3_zero_prefix = v3_base;
    v3_zero_prefix["manifest"]["roomMessageCount"] = json!(1);
    v3_zero_prefix["roomMessages"] = json!([{
        "id": "F5000000-0000-4000-8000-000000000011",
        "roomMembershipID": admin_room_id,
        "author": { "remote": { "prefix": B64.encode([0u8; 4]) } },
        "text": "bad",
        "timestamp": 100,
        "createdAtMs": 100_000_i64,
        "deduplicationKey": "dk-bad-zero",
        "status": "received",
        "retryAttempt": 0,
        "maxRetryAttempts": 0
    }]);
    assert!(matches!(
        stage_val(&v3_zero_prefix, tmp.path(), &cancel),
        Err(BackupError::Json(_))
    ));
}

#[test]
fn stage_upcasts_v1_v2_trace_paths_flood_scopes_and_preferences_and_enforces_version_gates() {
    use base64::Engine as _;
    use base64::engine::general_purpose::STANDARD as B64;
    use mc1_store::{PresetLocation, PresetLocationSource, TranslationTargetPreference};

    let tmp = TempDir::new().unwrap();
    let cancel = AtomicBool::new(false);
    let rid = "A2000000-0000-4000-8000-000000000001";

    let v2_env = |user_defaults: Value, hash_size: i64| -> Value {
        json!({
            "version": 2,
            "exportDate": 1_750_000_000.0,
            "appVersion": "1.9",
            "appBuild": "90",
            "manifest": {
                "blockedChannelSenderCount": 0,
                "channelCount": 3,
                "contactCount": 0,
                "deviceCount": 1,
                "discoveredNodeCount": 0,
                "messageCount": 0,
                "messageRepeatCount": 0,
                "nodeStatusSnapshotCount": 0,
                "reactionCount": 0,
                "remoteNodeSessionCount": 0,
                "roomMessageCount": 0,
                "savedTracePathCount": 1
            },
            "devices": [{
                "id": "A2000000-0000-4000-8000-000000000002",
                "radioID": rid,
                "publicKey": B64.encode([0x12u8; 32]),
                "nodeName": "LegacyRadio",
                "firmwareVersion": 10,
                "firmwareVersionString": "1.19.0",
                "manufacturerName": "M",
                "buildDate": "2026-01-01",
                "maxContacts": 100,
                "maxChannels": 8,
                "frequency": 915000,
                "bandwidth": 250000,
                "spreadingFactor": 10,
                "codingRate": 5,
                "txPower": 20,
                "maxTxPower": 20,
                "latitude": 0.0,
                "longitude": 0.0,
                "blePin": 0,
                "defaultFloodScopeName": "*",
                "manualAddContacts": false,
                "multiAcks": 2,
                "telemetryModeBase": 2,
                "telemetryModeLoc": 0,
                "telemetryModeEnv": 0,
                "advertLocationPolicy": 0,
                "lastConnected": 100.0,
                "lastContactSync": 100,
                "isActive": false,
                "connectionMethods": [],
                "knownRegions": []
            }],
            "contacts": [],
            "channels": [
                {
                    "id": "B2000000-0000-4000-8000-000000000001",
                    "radioID": rid,
                    "index": 0,
                    "name": "StarScope",
                    "secret": B64.encode([0x11u8; 16]),
                    "isEnabled": true,
                    "unreadCount": 0,
                    "regionScope": "*",
                    "floodScopeModeRawValue": "specific"
                },
                {
                    "id": "B2000000-0000-4000-8000-000000000002",
                    "radioID": rid,
                    "index": 1,
                    "name": "NullScope",
                    "secret": B64.encode([0x22u8; 16]),
                    "isEnabled": true,
                    "unreadCount": 0,
                    "regionScope": "<null>",
                    "floodScopeModeRawValue": "specific"
                },
                {
                    "id": "B2000000-0000-4000-8000-000000000003",
                    "radioID": rid,
                    "index": 2,
                    "name": "NamedScope",
                    "secret": B64.encode([0x33u8; 16]),
                    "isEnabled": true,
                    "unreadCount": 0,
                    "regionScope": "Pacific",
                    "floodScopeModeRawValue": "specific"
                }
            ],
            "messages": [],
            "messageRepeats": [],
            "reactions": [],
            "remoteNodeSessions": [],
            "roomMessages": [],
            "savedTracePaths": [{
                "id": "C2000000-0000-4000-8000-000000000001",
                "radioID": rid,
                "name": "PalindromeLegacy",
                "pathBytes": B64.encode([0xAAu8, 0xBB, 0xAA]),
                "hashSize": hash_size,
                "createdDate": 123.0,
                "runs": []
            }],
            "blockedChannelSenders": [],
            "nodeStatusSnapshots": [],
            "discoveredNodes": [],
            "userDefaults": user_defaults
        })
    };

    let staged_ok = stage_val(
        &v2_env(
            json!({
                "regionSelection": {
                    "countryCode": "US",
                    "administrativeAreaCode": "US-WA",
                    "countyKey": "king",
                    "source": "location"
                },
                "translationTargetLanguage": "es",
                "useDefaultTranslationApp": true
            }),
            2,
        ),
        tmp.path(),
        &cancel,
    )
    .unwrap();
    let ud = staged_ok.user_defaults.as_ref().unwrap();
    assert_eq!(
        ud.preset_location,
        Some(PresetLocation {
            administrative_area_code: Some("US-WA".to_owned()),
            country_code: "US".to_owned(),
            county_key: Some("king".to_owned()),
            source: PresetLocationSource::Location,
        })
    );
    assert_eq!(
        ud.translation_target_preference,
        Some(TranslationTargetPreference::SystemOverlay)
    );

    let conn = Connection::open(staged_ok.staging_path().unwrap()).unwrap();
    assert_eq!(
        conn.query_row::<Option<String>, _, _>(
            "SELECT default_flood_scope_name FROM devices LIMIT 1",
            [],
            |r| r.get(0)
        )
        .unwrap(),
        None
    );
    for (idx, expected) in [(0i64, "unscoped"), (1, "inherit"), (2, "named:Pacific")] {
        assert_eq!(
            conn.query_row::<String, _, _>(
                "SELECT flood_scope FROM channels WHERE legacy_channel_index = ?1",
                [idx],
                |r| r.get(0)
            )
            .unwrap(),
            expected
        );
    }
    assert_eq!(
        conn.query_row::<(i64, bool), _, _>(
            "SELECT hash_width, is_auto_return FROM saved_trace_paths LIMIT 1",
            [],
            |r| Ok((r.get(0)?, r.get(1)?))
        )
        .unwrap(),
        (2, false)
    );

    for (ud_json, expected_pref) in [
        (
            json!({ "translationTargetLanguage": "overlay", "useDefaultTranslationApp": false }),
            Some(TranslationTargetPreference::SystemOverlay),
        ),
        (
            json!({ "translationTargetLanguage": "app", "useDefaultTranslationApp": false }),
            Some(TranslationTargetPreference::MatchAppLanguage),
        ),
        (
            json!({ "translationTargetLanguage": "fr", "useDefaultTranslationApp": false }),
            Some(TranslationTargetPreference::Language("fr".to_owned())),
        ),
        (
            json!({ "useDefaultTranslationApp": false }),
            Some(TranslationTargetPreference::MatchAppLanguage),
        ),
    ] {
        let staged = stage_val(&v2_env(ud_json, 1), tmp.path(), &cancel).unwrap();
        assert_eq!(
            staged
                .user_defaults
                .as_ref()
                .unwrap()
                .translation_target_preference,
            expected_pref
        );
    }

    let staged_eight = stage_val(&v2_env(json!({}), 8), tmp.path(), &cancel).unwrap();
    let conn_eight = Connection::open(staged_eight.staging_path().unwrap()).unwrap();
    assert_eq!(
        conn_eight
            .query_row::<(i64, bool), _, _>(
                "SELECT hash_width, is_auto_return FROM saved_trace_paths LIMIT 1",
                [],
                |r| Ok((r.get(0)?, r.get(1)?))
            )
            .unwrap(),
        (8, false)
    );

    assert!(matches!(
        stage_val(&v2_env(json!({}), 3), tmp.path(), &cancel),
        Err(BackupError::Json(_))
    ));

    let v2_with_v3_ud = v2_env(
        json!({
            "presetLocation": { "countryCode": "US", "source": "manual" }
        }),
        1,
    );
    assert!(matches!(
        stage_val(&v2_with_v3_ud, tmp.path(), &cancel),
        Err(BackupError::InvalidFile)
    ));

    let v3_base = |ud_val: Value, trace_val: Value| -> Value {
        json!({
            "version": 3,
            "exportDateMs": 1_750_000_000_000_i64,
            "appVersion": "2.0",
            "appBuild": "200",
            "manifest": {
                "blockedChannelSenderCount": 0,
                "channelCount": 0,
                "contactCount": 0,
                "deviceCount": 0,
                "discoveredNodeCount": 0,
                "mediaBlobCount": 0,
                "messageCount": 0,
                "messageRepeatCount": 0,
                "nodeStatusSnapshotCount": 0,
                "radioChannelSlotCount": 0,
                "radioKeyAliasCount": 0,
                "radioWifiEndpointCount": 0,
                "reactionCount": 0,
                "remoteAdminTargetCount": 0,
                "roomMembershipCount": 0,
                "roomMessageCount": 0,
                "savedTracePathCount": 1,
                "textRuleCount": 0,
                "userPreferenceCount": 0
            },
            "devices": [],
            "radioKeyAliases": [],
            "radioWifiEndpoints": [],
            "radioChannelSlots": [],
            "mediaBlobs": [],
            "textRules": [],
            "userPreferences": [],
            "contacts": [],
            "channels": [],
            "messages": [],
            "messageRepeats": [],
            "reactions": [],
            "roomMemberships": [],
            "remoteAdminTargets": [],
            "roomMessages": [],
            "savedTracePaths": [trace_val],
            "blockedChannelSenders": [],
            "nodeStatusSnapshots": [],
            "discoveredNodes": [],
            "userDefaults": ud_val
        })
    };

    let valid_v3_trace = json!({
        "id": "C2000000-0000-4000-8000-000000000009",
        "radioID": rid,
        "name": "ValidV3",
        "pathBytes": B64.encode([0xAAu8, 0xBB]),
        "hashWidth": "fourByte",
        "isAutoReturn": true,
        "createdAtMs": 200_000_i64,
        "runs": []
    });

    assert!(matches!(
        stage_val(
            &v3_base(
                json!({ "regionSelection": { "countryCode": "US", "source": "manual" } }),
                valid_v3_trace.clone()
            ),
            tmp.path(),
            &cancel
        ),
        Err(BackupError::InvalidFile)
    ));
    assert!(matches!(
        stage_val(
            &v3_base(
                json!({ "translationTargetLanguage": "es" }),
                valid_v3_trace.clone()
            ),
            tmp.path(),
            &cancel
        ),
        Err(BackupError::InvalidFile)
    ));
    assert!(matches!(
        stage_val(
            &v3_base(
                json!({}),
                json!({
                    "id": "C2000000-0000-4000-8000-000000000010",
                    "radioID": rid,
                    "name": "LegacyInV3",
                    "pathBytes": B64.encode([0xAAu8]),
                    "hashSize": 1,
                    "createdDate": 200.0,
                    "runs": []
                })
            ),
            tmp.path(),
            &cancel
        ),
        Err(BackupError::InvalidFile)
    ));
}
