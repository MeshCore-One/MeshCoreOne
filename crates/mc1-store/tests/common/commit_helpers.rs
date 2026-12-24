#![allow(dead_code)]

use base64::Engine as _;
use base64::engine::general_purpose::STANDARD as BASE64_STANDARD;
use flate2::Compression;
use flate2::write::DeflateEncoder;
use mc1_codecs::format_uuid_upper;
use mc1_store::BackupError;
use mc1_store::backup::commit::{ImportResult, commit_staged_backup};
use mc1_store::backup::stage::{BackupLimits, StagedBackup, stage_backup_reader_with_limits};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::db::SqliteStore;
use serde_json::{Value, json};
use std::io::{Cursor, Write};
use std::path::Path;
use std::sync::atomic::AtomicBool;

pub fn b64(data: &[u8]) -> String {
    BASE64_STANDARD.encode(data)
}

pub fn uid(tag: u8, seq: u16) -> UuidBytes {
    let mut b = [0u8; 16];
    b[0] = tag;
    b[6] = 0x40;
    b[8] = 0x80;
    b[14..16].copy_from_slice(&seq.to_be_bytes());
    b
}

pub fn ustr(tag: u8, seq: u16) -> String {
    format_uuid_upper(&uid(tag, seq))
}

pub fn dev_json(rid_s: &str, pk_b: u8, max_ch: u8) -> Value {
    json!({
        "id": ustr(1, u16::from(pk_b)), "radioID": rid_s, "publicKey": b64(&[pk_b; 32]),
        "nodeName": "R", "firmwareVersion": 10, "firmwareVersionString": "1",
        "manufacturerName": "M", "buildDate": "2026", "maxContacts": 100, "maxChannels": max_ch,
        "frequency": 915_000, "bandwidth": 250_000, "spreadingFactor": 10, "codingRate": 5,
        "txPower": 20, "maxTxPower": 20, "latitude": 0.0, "longitude": 0.0, "blePin": 0,
        "manualAddContacts": false, "multiAcks": 2, "telemetryModeBase": 2, "telemetryModeLoc": 0,
        "telemetryModeEnv": 0, "advertLocationPolicy": 0, "lastConnected": 1.0, "lastContactSync": 0,
        "isActive": false, "connectionMethods": [], "knownRegions": []
    })
}

pub fn env_with(fields: &[(&str, Vec<Value>)]) -> Value {
    let mut map = serde_json::Map::new();
    let mut manifest = serde_json::Map::new();
    for (field, count_key) in [
        ("devices", "deviceCount"),
        ("contacts", "contactCount"),
        ("channels", "channelCount"),
        ("messages", "messageCount"),
        ("messageRepeats", "messageRepeatCount"),
        ("reactions", "reactionCount"),
        ("roomMessages", "roomMessageCount"),
        ("remoteNodeSessions", "remoteNodeSessionCount"),
        ("savedTracePaths", "savedTracePathCount"),
        ("blockedChannelSenders", "blockedChannelSenderCount"),
        ("nodeStatusSnapshots", "nodeStatusSnapshotCount"),
        ("discoveredNodes", "discoveredNodeCount"),
    ] {
        let items = fields
            .iter()
            .find(|(k, _)| *k == field)
            .map(|(_, v)| v.clone())
            .unwrap_or_default();
        manifest.insert(count_key.to_owned(), Value::from(items.len()));
        map.insert(field.to_owned(), Value::Array(items));
    }
    map.insert("version".to_owned(), Value::from(2));
    map.insert("exportDate".to_owned(), Value::from(1_750_000_000));
    map.insert("appVersion".to_owned(), Value::from("1.0"));
    map.insert("appBuild".to_owned(), Value::from("1"));
    map.insert("manifest".to_owned(), Value::Object(manifest));
    Value::Object(map)
}

pub fn try_stage_env(
    env: &Value,
    dir: &Path,
    cancel: &AtomicBool,
    limits: BackupLimits,
) -> Result<StagedBackup, BackupError> {
    let raw = serde_json::to_vec(env).expect("ser");
    let mut enc = DeflateEncoder::new(Vec::new(), Compression::default());
    enc.write_all(&raw).expect("deflate");
    stage_backup_reader_with_limits(Cursor::new(enc.finish().expect("fin")), dir, cancel, limits)
}

pub fn stage_env(env: &Value, dir: &Path) -> StagedBackup {
    try_stage_env(env, dir, &AtomicBool::new(false), BackupLimits::default()).expect("stage")
}

pub fn run_backup_commit(store: &SqliteStore, dir: &Path, env: Value) -> ImportResult {
    let staged = stage_env(&env, dir);
    commit_staged_backup(store, staged, 1_000, None, &AtomicBool::new(false)).expect("commit")
}
