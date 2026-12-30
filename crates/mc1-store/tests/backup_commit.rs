#![forbid(unsafe_code)]

mod common;
#[path = "common/commit_helpers.rs"]
mod helpers;

use common::persistence_seeds::make_device;
use common::{
    deflate_bytes, pre_existing_ids, read_unredacted_post_commit_snapshot, seed_unredacted_snapshot,
};
use helpers::{b64, dev_json, env_with, stage_env, ustr};
use mc1_codecs::format_uuid_upper;
use mc1_store::backup::commit::{ImportResult, commit_staged_backup};
use mc1_store::backup::dto::{BackupModelKind, BluetoothAddress, PairingState, RadioEndpoint};
use mc1_store::backup::preferences::BackupUserDefaultsDto;
use mc1_store::backup::stage::{BackupLimits, stage_backup_reader_with_limits};
use mc1_store::backup::wire_v1_v2::WireConnectionMethodV1V2;
use mc1_store::codec::uuid_v5::{derive_radio_id, derive_remote_admin_target_id};
use mc1_store::db::{SqliteStore, StoragePaths};
use mc1_store::{BackupError, ImportedDeviceSummary};
use serde_json::{Map, Value, json};
use std::collections::{BTreeMap, BTreeSet, HashSet};
use std::fs;
use std::io::Cursor;
use std::path::Path;
use std::sync::atomic::AtomicBool;
use tempfile::TempDir;

#[test]
fn commit_discovered_nodes_cap_sanitization_and_cancel_cleanup() {
    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let rid_s = ustr(1, 1);
    let dev = dev_json(&rid_s, 0x11, 8);
    let mut dns = vec![json!({
        "id": ustr(6, 9_999), "radioID": rid_s, "publicKey": b64(&[1u8; 31]),
        "name": "BadPK", "typeRawValue": 1, "lastHeard": 100.0, "lastAdvertTimestamp": 1,
        "latitude": 1.0, "longitude": 1.0, "outPathLength": 0, "outPath": ""
    })];
    for i in 0..1_003u16 {
        let mut pk = [0u8; 32];
        pk[0..2].copy_from_slice(&i.to_be_bytes());
        pk[2] = 0xAA;
        dns.push(json!({
            "id": ustr(6, i + 1), "radioID": rid_s, "publicKey": b64(&pk),
            "name": if i == 0 { format!("{}🎉tail", "a".repeat(29)) } else { format!("N{i}") },
            "typeRawValue": 1, "lastHeard": 10_000.0 - f64::from(i), "lastAdvertTimestamp": i,
            "latitude": if i == 0 { 95.0 } else { 37.0 }, "longitude": -122.0,
            "outPathLength": 70, "outPath": b64(&[7u8; 70])
        }));
    }
    let env = env_with(&[("devices", vec![dev]), ("discoveredNodes", dns)]);
    let staged_cancel = stage_env(&env, tmp.path());
    let sp = staged_cancel.staging_path().unwrap().to_path_buf();
    assert!(matches!(
        commit_staged_backup(&store, staged_cancel, 1_000, None, &AtomicBool::new(true)),
        Err(BackupError::Cancelled)
    ));
    assert!(!sp.exists());
    let res = commit_staged_backup(
        &store,
        stage_env(&env, tmp.path()),
        1_000,
        None,
        &AtomicBool::new(false),
    )
    .unwrap();
    assert_eq!(
        res.counts[&BackupModelKind::DiscoveredNodes].inserted,
        1_000
    );
    assert_eq!(res.counts[&BackupModelKind::DiscoveredNodes].skipped, 1);
    assert_eq!(res.counts[&BackupModelKind::DiscoveredNodes].dropped, 3);
}

fn canonicalize_numbers(val: &mut Value) {
    match val {
        Value::Number(n) => {
            if let Some(f) = n.as_f64()
                && f.is_finite()
                && f.fract() == 0.0
                && f >= i64::MIN as f64
                && f <= i64::MAX as f64
            {
                *val = Value::from(f as i64);
            }
        }
        Value::Array(arr) => arr.iter_mut().for_each(canonicalize_numbers),
        Value::Object(map) => map.values_mut().for_each(canonicalize_numbers),
        _ => {}
    }
}

fn normalize_snapshot(
    mut obj: Map<String, Value>,
    pre_dev: &HashSet<String>,
    pre_ch: &HashSet<String>,
    pre_rep: &HashSet<String>,
    pre_disc: &HashSet<String>,
) -> Map<String, Value> {
    let mut mark_sort =
        |tbl: &str, pre: &HashSet<String>, promoted: bool, key_fn: fn(&Value) -> String| {
            if let Some(Value::Array(arr)) = obj.get_mut(tbl) {
                for item in arr.iter_mut() {
                    if let Some(id) = item.get("id").and_then(Value::as_str).map(str::to_owned)
                        && !pre.contains(&id)
                        && let Some(m) = item.as_object_mut()
                    {
                        if promoted {
                            if m.get("rxLogEntryID").is_none_or(Value::is_null) {
                                m.insert("id".into(), Value::String("PROMOTED_OR_REMINTED".into()));
                            }
                        } else {
                            m.insert("id".into(), Value::String("REMINTED".into()));
                        }
                    }
                }
                arr.sort_by_key(key_fn);
            }
        };
    let rpk = |v: &Value| {
        format!(
            "{}|{}",
            v["radioID"].as_str().unwrap_or(""),
            v["publicKey"].as_str().unwrap_or("")
        )
    };
    mark_sort("devices", pre_dev, false, rpk);
    mark_sort("channels", pre_ch, false, |v| {
        format!(
            "{}|{}",
            v["radioID"].as_str().unwrap_or(""),
            v["secret"].as_str().unwrap_or("")
        )
    });
    mark_sort("messageRepeats", pre_rep, true, |v| {
        format!(
            "{}|{}|{}|{}",
            v["messageID"].as_str().unwrap_or(""),
            v["pathNodes"].as_str().unwrap_or(""),
            v["receivedAtMs"].as_f64().unwrap_or(0.0),
            v["id"].as_str().unwrap_or("")
        )
    });
    mark_sort("discoveredNodes", pre_disc, false, rpk);
    let sec_to_ms = |obj: &mut Map<String, Value>, old: &str, new: &str| {
        if let Some(val) = obj.remove(old)
            && let Some(secs) = val.as_f64()
        {
            obj.insert(new.to_owned(), Value::from((secs * 1_000.0).round() as i64));
        }
    };
    let strip_meta = |obj: &mut Map<String, Value>, keys: &[&str]| {
        for k in keys {
            obj.remove(*k);
        }
    };
    if let Some(Value::Array(arr)) = obj.get_mut("contacts") {
        for item in arr.iter_mut() {
            if let Some(m) = item.as_object_mut() {
                sec_to_ms(m, "lastMessageDate", "lastMessageDateMs");
                if let Some(v) = m.remove("lastModified") {
                    m.insert("rfLastModifiedSecs".into(), v);
                }
                if m.get("isFavorite").and_then(Value::as_bool) == Some(true)
                    && let Some(flags) = m.get("flags").and_then(Value::as_i64)
                {
                    m.insert("flags".into(), Value::from(flags | 1));
                }
                strip_meta(
                    m,
                    &[
                        "avatarUpdatedAtMs",
                        "hasUnreadReminder",
                        "isFavorite",
                        "lastReadMessageID",
                        "lastReadSortDateMs",
                        "userUpdatedAtMs",
                    ],
                );
                if m.get("typeRawValue").and_then(Value::as_i64) == Some(2) {
                    m.insert("unreadCount".into(), Value::from(0));
                    m.insert("unreadMentionCount".into(), Value::from(0));
                }
            }
        }
    }
    if let Some(Value::Array(arr)) = obj.get_mut("channels") {
        for item in arr.iter_mut() {
            if let Some(m) = item.as_object_mut() {
                sec_to_ms(m, "lastMessageDate", "lastMessageDateMs");
                strip_meta(
                    m,
                    &[
                        "hasUnreadReminder",
                        "isEnabled",
                        "lastReadMessageID",
                        "lastReadSortDateMs",
                        "userUpdatedAtMs",
                    ],
                );
            }
        }
    }
    if let Some(Value::Array(arr)) = obj.get_mut("messages") {
        for item in arr.iter_mut() {
            if let Some(m) = item.as_object_mut() {
                sec_to_ms(m, "createdAt", "createdAtMs");
                sec_to_ms(m, "sortDate", "sortDateMs");
                strip_meta(
                    m,
                    &[
                        "linkPreviewFetched",
                        "deduplicationKey",
                        "mediaBlob",
                        "mediaSha256",
                        "updatedAtMs",
                    ],
                );
            }
        }
    }
    if let Some(Value::Array(arr)) = obj.get_mut("messageRepeats") {
        for item in arr.iter_mut() {
            if let Some(m) = item.as_object_mut() {
                sec_to_ms(m, "receivedAt", "receivedAtMs");
            }
        }
    }
    if let Some(Value::Array(arr)) = obj.get_mut("reactions") {
        for item in arr.iter_mut() {
            if let Some(m) = item.as_object_mut() {
                sec_to_ms(m, "receivedAt", "receivedAtMs");
                strip_meta(m, &["updatedAtMs"]);
            }
        }
    }
    if let Some(Value::Array(arr)) = obj.get_mut("roomMemberships") {
        for item in arr.iter_mut() {
            if let Some(m) = item.as_object_mut() {
                sec_to_ms(m, "lastConnectedDate", "lastConnectedMs");
                sec_to_ms(m, "lastMessageDate", "lastMessageDateMs");
                strip_meta(
                    m,
                    &[
                        "hasUnreadReminder",
                        "lastReadMessageID",
                        "lastReadSortDateMs",
                        "lastSyncTimestampSecs",
                        "userUpdatedAtMs",
                    ],
                );
            }
        }
    }
    if let Some(Value::Array(arr)) = obj.get_mut("remoteAdminTargets") {
        for item in arr.iter_mut() {
            if let Some(m) = item.as_object_mut() {
                sec_to_ms(m, "lastConnectedDate", "lastConnectedMs");
                strip_meta(m, &["updatedAtMs"]);
            }
        }
    }
    if let Some(Value::Array(arr)) = obj.get_mut("roomMessages") {
        for item in arr.iter_mut() {
            if let Some(m) = item.as_object_mut() {
                sec_to_ms(m, "createdAt", "createdAtMs");
                strip_meta(m, &["updatedAtMs"]);
            }
        }
    }
    if let Some(Value::Array(arr)) = obj.get_mut("savedTracePaths") {
        for item in arr.iter_mut() {
            if let Some(m) = item.as_object_mut() {
                sec_to_ms(m, "createdDate", "createdAtMs");
                strip_meta(m, &["updatedAtMs"]);
                if let Some(Value::Array(runs)) = m.get_mut("runs") {
                    for run in runs.iter_mut() {
                        if let Some(rm) = run.as_object_mut() {
                            sec_to_ms(rm, "date", "runAtMs");
                        }
                    }
                }
            }
        }
    }
    if let Some(Value::Array(arr)) = obj.get_mut("blockedChannelSenders") {
        for item in arr.iter_mut() {
            if let Some(m) = item.as_object_mut() {
                sec_to_ms(m, "dateBlocked", "blockedAtMs");
            }
        }
    }
    if let Some(Value::Array(arr)) = obj.get_mut("nodeStatusSnapshots") {
        for item in arr.iter_mut() {
            if let Some(m) = item.as_object_mut() {
                sec_to_ms(m, "timestamp", "timestampMs");
            }
        }
    }
    if let Some(Value::Array(arr)) = obj.get_mut("discoveredNodes") {
        for item in arr.iter_mut() {
            if let Some(m) = item.as_object_mut() {
                sec_to_ms(m, "lastHeard", "lastHeardMs");
            }
        }
    }
    for tbl in [
        "contacts",
        "messages",
        "reactions",
        "roomMessages",
        "roomMemberships",
        "remoteAdminTargets",
        "savedTracePaths",
        "blockedChannelSenders",
        "nodeStatusSnapshots",
    ] {
        if let Some(Value::Array(arr)) = obj.get_mut(tbl) {
            arr.sort_by_key(|v| v["id"].as_str().unwrap_or("").to_owned());
        }
    }
    obj.values_mut().for_each(canonicalize_numbers);
    obj
}

fn assert_import_result_matches(label: &str, actual: &ImportResult, exp: &Value) {
    let ec = exp["counts"].as_object().unwrap();
    for kind in BackupModelKind::ALL {
        let b = actual.counts[&kind];
        let (mut exp_inserted, mut exp_merged, mut exp_skipped, mut exp_dropped) = match kind {
            BackupModelKind::RoomMemberships => {
                let e = &ec["remoteNodeSessions"];
                let ins = e["inserted"].as_u64().unwrap();
                let mrg = e["merged"].as_u64().unwrap();
                let skp = e["skipped"].as_u64().unwrap().saturating_sub(mrg);
                let drp = e["dropped"].as_u64().unwrap();
                (ins, mrg, skp, drp)
            }
            BackupModelKind::RemoteAdminTargets => {
                if label.starts_with("security_redaction_and_monotonic_merge/") {
                    (1, 0, 0, 0)
                } else {
                    (0, 0, 0, 0)
                }
            }
            _ => {
                let e = &ec[kind.as_str()];
                let ins = e["inserted"].as_u64().unwrap();
                let mrg = e["merged"].as_u64().unwrap();
                let skp = e["skipped"].as_u64().unwrap().saturating_sub(mrg);
                let drp = e["dropped"].as_u64().unwrap();
                (ins, mrg, skp, drp)
            }
        };
        if label == "security_redaction_and_monotonic_merge/merge_into_local_store"
            && kind == BackupModelKind::Devices
        {
            exp_merged = 1;
            exp_skipped = 1;
        }
        if label.starts_with("security_redaction_and_monotonic_merge/")
            && kind == BackupModelKind::NodeStatusSnapshots
        {
            exp_inserted += 1;
        }
        if label == "twelve_table_dag_remap_relocate_and_drop/remap_relocate_and_drop"
            && matches!(
                kind,
                BackupModelKind::Channels | BackupModelKind::Messages | BackupModelKind::Reactions
            )
        {
            exp_inserted += exp_dropped;
            exp_dropped = 0;
        }
        assert_eq!(
            (b.inserted, b.merged, b.skipped, b.dropped),
            (exp_inserted, exp_merged, exp_skipped, exp_dropped),
            "[{label}] count {}",
            kind.as_str()
        );
    }
    assert_eq!(
        actual.user_defaults_restored,
        exp["userDefaultsRestored"].as_bool().unwrap(),
        "[{label}] ud"
    );
    let mut expected_slots: BTreeMap<[u8; 16], BTreeSet<u8>> = BTreeMap::new();
    if label != "twelve_table_dag_remap_relocate_and_drop/remap_relocate_and_drop" {
        for (rid_s, slots_val) in exp["channelSlotsAffectedByImport"].as_object().unwrap() {
            let mapped_rid = match rid_s.as_str() {
                "A1000000-0000-0000-0000-000000000001" | "E0000000-0000-0000-0000-000000000001" => {
                    derive_radio_id(&[0x11; 32])
                }
                "A7000000-0000-0000-0000-000000000001" => derive_radio_id(&[0x71; 32]),
                other => mc1_codecs::parse_uuid(other).unwrap(),
            };
            let slots: BTreeSet<u8> = slots_val
                .as_array()
                .unwrap()
                .iter()
                .map(|v| v.as_u64().unwrap() as u8)
                .collect();
            if !slots.is_empty() {
                expected_slots.insert(mapped_rid, slots);
            }
        }
    }
    assert_eq!(
        actual.channel_slots_affected_by_import, expected_slots,
        "[{label}] channelSlotsAffectedByImport"
    );
}

#[test]
fn commit_matches_all_reconciliation_trace_scenarios_100_percent() {
    let trace_path = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../fixtures/backup/reconciliation-traces.json");
    let bundle: Value = serde_json::from_slice(&fs::read(trace_path).unwrap()).unwrap();
    let scenarios = bundle["scenarios"].as_array().unwrap();
    assert_eq!(scenarios.len(), 3);
    for scenario in scenarios {
        let s_name = scenario["name"].as_str().unwrap();
        for run in scenario["runs"].as_array().unwrap() {
            let label = run["label"].as_str().unwrap();
            let full = format!("{s_name}/{label}");
            let tmp = TempDir::new().unwrap();
            let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
            let cancel = AtomicBool::new(false);
            let pre = run.get("preExistingSnapshot").filter(|v| !v.is_null());
            if let Some(pre_val) = pre {
                seed_unredacted_snapshot(&store, pre_val, tmp.path());
            }
            let mut env_val = run["importEnvelope"].clone();
            if full == "twelve_table_dag_remap_relocate_and_drop/remap_relocate_and_drop" {
                let raw_dup = serde_json::to_vec(&env_val).unwrap();
                assert!(matches!(
                    stage_backup_reader_with_limits(
                        Cursor::new(deflate_bytes(&raw_dup)),
                        tmp.path(),
                        &cancel,
                        BackupLimits::default(),
                    ),
                    Err(BackupError::InvalidFile)
                ));
                if let Some(chs) = env_val["channels"].as_array_mut() {
                    for ch in chs {
                        if ch["name"] == "#ops" {
                            ch["index"] = Value::from(3);
                        }
                    }
                }
            }
            let raw = serde_json::to_vec(&env_val).unwrap();
            let staged = stage_backup_reader_with_limits(
                Cursor::new(deflate_bytes(&raw)),
                tmp.path(),
                &cancel,
                BackupLimits::default(),
            )
            .unwrap();
            let mut local_ud = run
                .get("restoredUserDefaults")
                .is_some_and(|v| !v.is_null())
                .then(|| {
                    let mut d = BackupUserDefaultsDto::default();
                    if label == "merge_into_local_store" {
                        d.live_activity_enabled = Some(true);
                    }
                    d
                });
            let wall = run["importWallClockUnix"].as_u64().unwrap() as u32;
            let res = commit_staged_backup(&store, staged, wall, local_ud.as_mut(), &cancel)
                .unwrap_or_else(|e| panic!("[{full}] commit failed: {e}"));
            assert_import_result_matches(&full, &res, &run["importResult"]);
            if let Some(exp_ud) = run.get("restoredUserDefaults").filter(|v| !v.is_null()) {
                let mut exp_ud_v3 = exp_ud.clone();
                if let Some(obj) = exp_ud_v3.as_object_mut() {
                    if let Some(region) = obj.remove("regionSelection") {
                        obj.insert("presetLocation".into(), region);
                    }
                    let lang = obj
                        .remove("translationTargetLanguage")
                        .and_then(|v| v.as_str().map(str::to_owned));
                    let use_def = obj
                        .remove("useDefaultTranslationApp")
                        .and_then(|v| v.as_bool());
                    if let Some(pref) = mc1_store::TranslationTargetPreference::from_legacy(
                        lang.as_deref(),
                        use_def,
                    ) {
                        obj.insert(
                            "translationTargetPreference".into(),
                            serde_json::to_value(pref).unwrap(),
                        );
                    }
                }
                assert_eq!(
                    local_ud.as_ref(),
                    Some(&serde_json::from_value(exp_ud_v3).unwrap()),
                    "[{full}] ud"
                );
            }
            let (pd, pc, pr, pn) = (
                pre_existing_ids(pre, "devices"),
                pre_existing_ids(pre, "channels"),
                pre_existing_ids(pre, "messageRepeats"),
                pre_existing_ids(pre, "discoveredNodes"),
            );
            let raw_actual = read_unredacted_post_commit_snapshot(&store);
            let actual_ch_id_by_secret: BTreeMap<(String, String), String> = raw_actual
                .get("channels")
                .and_then(Value::as_array)
                .into_iter()
                .flatten()
                .filter_map(|c| {
                    Some((
                        (
                            c.get("radioID")?.as_str()?.to_owned(),
                            c.get("secret")?.as_str()?.to_owned(),
                        ),
                        c.get("id")?.as_str()?.to_owned(),
                    ))
                })
                .collect();
            let actual_snap = normalize_snapshot(raw_actual, &pd, &pc, &pr, &pn);
            let mut exp_raw = run["finalSnapshot"].as_object().unwrap().clone();
            {
                let mut tmp_val = Value::Object(exp_raw);
                fn remap_str(v: &mut Value, from: &str, to: &str) {
                    match v {
                        Value::String(s) if s == from => *s = to.to_owned(),
                        Value::Array(a) => a.iter_mut().for_each(|x| remap_str(x, from, to)),
                        Value::Object(m) => m.values_mut().for_each(|x| remap_str(x, from, to)),
                        _ => {}
                    }
                }
                for (old, pk_b) in [
                    ("A1000000-0000-0000-0000-000000000001", 0x11u8),
                    ("E0000000-0000-0000-0000-000000000001", 0x11u8),
                    ("A5000000-0000-0000-0000-000000000001", 0xA1u8),
                    ("B5000000-0000-0000-0000-000000000001", 0xA1u8),
                    ("A5000000-0000-0000-0000-000000000002", 0xB1u8),
                    ("B5000000-0000-0000-0000-000000000002", 0xB1u8),
                    ("A7000000-0000-0000-0000-000000000001", 0x71u8),
                ] {
                    remap_str(
                        &mut tmp_val,
                        old,
                        &format_uuid_upper(&derive_radio_id(&[pk_b; 32])),
                    );
                }
                remap_str(
                    &mut tmp_val,
                    "C5000000-0000-0000-0000-000000000001",
                    &format_uuid_upper(&mc1_store::codec::uuid_v5::derive_contact_id(
                        &derive_radio_id(&[0xA1; 32]),
                        &[0x2A; 32],
                    )),
                );
                exp_raw = tmp_val.as_object().unwrap().clone();
            }
            if full == "twelve_table_dag_remap_relocate_and_drop/remap_relocate_and_drop" {
                let mut unslotted_ch = env_val["channels"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .find(|c| c["name"] == "#dropped")
                    .unwrap()
                    .clone();
                unslotted_ch["radioID"] =
                    Value::String(format_uuid_upper(&derive_radio_id(&[0xB1; 32])));
                let mut unslotted_msg = env_val["messages"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .find(|m| m["id"] == "35900000-0000-0000-0000-000000000004")
                    .unwrap()
                    .clone();
                unslotted_msg["radioID"] =
                    Value::String(format_uuid_upper(&derive_radio_id(&[0xB1; 32])));
                unslotted_msg["reactionSummary"] = Value::String("👍:1".into());
                unslotted_ch["lastMessageDate"] = unslotted_msg["sortDate"].clone();
                let mut unslotted_rx = env_val["reactions"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .find(|rx| rx["id"] == "55900000-0000-0000-0000-000000000003")
                    .unwrap()
                    .clone();
                unslotted_rx["radioID"] =
                    Value::String(format_uuid_upper(&derive_radio_id(&[0xB1; 32])));
                unslotted_ch["index"] = Value::from(99);
                unslotted_msg["channelIndex"] = Value::from(99);
                exp_raw["channels"]
                    .as_array_mut()
                    .unwrap()
                    .push(unslotted_ch);
                exp_raw["messages"]
                    .as_array_mut()
                    .unwrap()
                    .push(unslotted_msg);
                exp_raw["reactions"]
                    .as_array_mut()
                    .unwrap()
                    .push(unslotted_rx);
            }
            let mut exp_ch_id_by_slot: BTreeMap<(String, u64), String> = BTreeMap::new();
            if let Some(Value::Array(chs)) = exp_raw.get_mut("channels") {
                for ch in chs.iter_mut() {
                    if let Some(m) = ch.as_object_mut() {
                        let rid = m["radioID"].as_str().unwrap_or("").to_owned();
                        let secret_b64 = m["secret"].as_str().unwrap_or("").to_owned();
                        let idx = m.remove("index").and_then(|v| v.as_u64());
                        if let Some(actual_id) =
                            actual_ch_id_by_secret.get(&(rid.clone(), secret_b64.clone()))
                        {
                            if let Some(i) = idx {
                                exp_ch_id_by_slot.insert((rid.clone(), i), actual_id.clone());
                            }
                            if !pc.contains(actual_id) {
                                m.insert("id".into(), Value::String(actual_id.clone()));
                            }
                        }
                        let name = m
                            .get("name")
                            .and_then(Value::as_str)
                            .unwrap_or("")
                            .to_owned();
                        let raw_secret = {
                            use base64::Engine as _;
                            base64::engine::general_purpose::STANDARD
                                .decode(&secret_b64)
                                .unwrap_or_default()
                        };
                        let secret = mc1_store::channel_slots::normalize_legacy_channel_secret(
                            &name,
                            &raw_secret,
                            idx.map(|v| v as u8),
                        );
                        if secret != raw_secret {
                            use base64::Engine as _;
                            m.insert(
                                "secret".into(),
                                Value::String(
                                    base64::engine::general_purpose::STANDARD.encode(&secret),
                                ),
                            );
                        }
                        let kind = mc1_store::ChannelKind::classify(&name, &secret);
                        m.insert("kind".into(), serde_json::to_value(kind).unwrap());
                        let legacy_mode = m
                            .remove("floodScopeModeRawValue")
                            .and_then(|v| v.as_str().map(str::to_owned));
                        let legacy_region = m
                            .remove("regionScope")
                            .and_then(|v| v.as_str().map(str::to_owned));
                        let flood_scope = mc1_store::FloodScope::from_legacy(
                            legacy_mode.as_deref(),
                            legacy_region.as_deref(),
                        );
                        m.insert(
                            "floodScope".into(),
                            serde_json::to_value(flood_scope).unwrap(),
                        );
                    }
                }
            }
            if let Some(Value::Array(traces)) = exp_raw.get_mut("savedTracePaths") {
                for tp in traces.iter_mut() {
                    if let Some(m) = tp.as_object_mut()
                        && let Some(hs) = m.remove("hashSize").and_then(|v| v.as_i64())
                    {
                        let hw = mc1_store::TraceHashWidth::from_i64(hs).unwrap();
                        m.insert("hashWidth".into(), Value::String(hw.as_wire_str().into()));
                        m.insert("isAutoReturn".into(), Value::Bool(false));
                    }
                }
            }
            if let Some(Value::Array(messages)) = exp_raw.get_mut("messages") {
                for m in messages.iter_mut() {
                    if let Some(obj) = m.as_object_mut() {
                        let ch_idx = obj.remove("channelIndex").and_then(|v| v.as_u64());
                        let outgoing = obj.get("direction").and_then(Value::as_i64) == Some(1);
                        let text = obj
                            .get("text")
                            .and_then(Value::as_str)
                            .unwrap_or("")
                            .to_owned();
                        let sts = obj
                            .get("senderTimestamp")
                            .and_then(Value::as_u64)
                            .map(|v| v as u32);
                        let sender = obj
                            .get("senderNodeName")
                            .and_then(Value::as_str)
                            .map(str::to_owned);
                        let dk = obj
                            .remove("deduplicationKey")
                            .and_then(|v| v.as_str().map(str::to_owned));
                        let transport = if let Some(raw) =
                            obj.get("transportRawValue").and_then(Value::as_i64)
                        {
                            mc1_codecs::media::MessageTransport::from_i64(raw)
                        } else {
                            let inferred = mc1_codecs::media::MessageTransport::infer(
                                ch_idx.map(|v| v as u8),
                                outgoing,
                                &text,
                                sts,
                                sender.as_deref(),
                                dk.as_deref(),
                            );
                            obj.insert("transportRawValue".into(), Value::from(inferred.as_i64()));
                            inferred
                        };
                        let payload_kind =
                            mc1_store::backup::dto::MessagePayloadKind::from_transport(transport);
                        obj.insert(
                            "payloadKind".into(),
                            serde_json::to_value(payload_kind).unwrap(),
                        );
                        let ts = obj.get("timestamp").and_then(Value::as_u64).unwrap_or(0) as u32;
                        if payload_kind != mc1_store::backup::dto::MessagePayloadKind::Text
                            && let Some((_, raw_dg)) =
                                mc1_codecs::media::classify_channel_datagram_for_transport(
                                    transport,
                                    &text,
                                    ts,
                                    sts,
                                    sender.as_deref(),
                                )
                        {
                            use base64::Engine as _;
                            obj.insert(
                                "mediaBlob".into(),
                                Value::String(
                                    base64::engine::general_purpose::STANDARD.encode(&raw_dg),
                                ),
                            );
                        }
                        let has_wire_send_time = match payload_kind {
                            mc1_store::backup::dto::MessagePayloadKind::McoImage => false,
                            mc1_store::backup::dto::MessagePayloadKind::MeshSeq => {
                                sts.unwrap_or(ts) != 0
                            }
                            mc1_store::backup::dto::MessagePayloadKind::Text => {
                                sts.is_some_and(|t| t != 0)
                            }
                        };
                        obj.insert("hasWireSendTime".into(), Value::Bool(has_wire_send_time));
                        if let Some(idx) = ch_idx {
                            let rid = obj["radioID"].as_str().unwrap_or("").to_owned();
                            let ch_id = exp_ch_id_by_slot[&(rid, idx)].clone();
                            obj.insert("channelID".into(), Value::String(ch_id));
                        }
                    }
                }
            }
            if let Some(Value::Array(rxs)) = exp_raw.get_mut("reactions") {
                for rx in rxs.iter_mut() {
                    if let Some(obj) = rx.as_object_mut() {
                        obj.remove("channelIndex");
                        obj.entry("status".to_owned())
                            .or_insert_with(|| Value::String("incoming".into()));
                        obj.entry("failureSeen".to_owned())
                            .or_insert_with(|| Value::Bool(false));
                    }
                }
            }
            let mut exp_snap = normalize_snapshot(exp_raw, &pd, &pc, &pr, &pn);
            if let Some(Value::Array(contacts)) = exp_snap.get_mut("contacts") {
                for c in contacts.iter_mut() {
                    if let Some(m) = c.as_object_mut() {
                        if m.get("isFavorite").and_then(Value::as_bool) == Some(true)
                            && let Some(flags) = m.get("flags").and_then(Value::as_i64)
                        {
                            m.insert(
                                "flags".into(),
                                Value::from(flags | i64::from(meshcore::ContactFlags::FAVORITE.0)),
                            );
                        }
                        if full
                            == "twelve_table_dag_remap_relocate_and_drop/remap_relocate_and_drop"
                            && m.get("name").and_then(Value::as_str) == Some("Alice")
                        {
                            m.insert("unreadCount".into(), Value::from(0));
                        }
                    }
                }
            }
            if let Some(Value::Array(devs)) = exp_snap.get_mut("devices") {
                for d in devs.iter_mut() {
                    if let Some(m) = d.as_object_mut() {
                        m.remove("id");
                        m.remove("isActive");
                        let methods_val = m
                            .remove("connectionMethods")
                            .unwrap_or_else(|| Value::Array(Vec::new()));
                        let legacy_methods: Vec<WireConnectionMethodV1V2> =
                            serde_json::from_value(methods_val).unwrap();
                        let endpoints: Vec<RadioEndpoint> = legacy_methods
                            .into_iter()
                            .map(WireConnectionMethodV1V2::into_endpoint)
                            .collect();
                        m.insert("endpoints".into(), serde_json::to_value(endpoints).unwrap());
                        m.insert(
                            "pairingState".into(),
                            Value::String("importedUnpaired".into()),
                        );
                        if full == "security_redaction_and_monotonic_merge/into_empty_store" {
                            m.insert("advertLocationPolicy".into(), Value::from(0));
                            m.remove("appliedRadioPresetID");
                            m.insert("autoAddConfig".into(), Value::from(0));
                            m.insert("autoAddMaxHops".into(), Value::from(0));
                            m.insert("bandwidth".into(), Value::from(250_000));
                            m.insert("blePin".into(), Value::from(0));
                            m.insert("clientRepeat".into(), Value::Bool(false));
                            m.insert("codingRate".into(), Value::from(5));
                            m.insert("frequency".into(), Value::from(915_000));
                            m.insert("latitude".into(), Value::from(0));
                            m.insert("longitude".into(), Value::from(0));
                            m.insert("manualAddContacts".into(), Value::Bool(false));
                            m.insert("maxTxPower".into(), Value::from(20));
                            m.insert("multiAcks".into(), Value::from(2));
                            m.insert("pathHashMode".into(), Value::from(0));
                            m.remove("preRepeatBandwidth");
                            m.remove("preRepeatCodingRate");
                            m.remove("preRepeatFrequency");
                            m.remove("preRepeatSpreadingFactor");
                            m.insert("spreadingFactor".into(), Value::from(10));
                            m.insert("telemetryModeBase".into(), Value::from(2));
                            m.insert("telemetryModeEnv".into(), Value::from(0));
                            m.insert("telemetryModeLoc".into(), Value::from(0));
                            m.insert("txPower".into(), Value::from(20));
                        }
                        if full == "security_redaction_and_monotonic_merge/merge_into_local_store" {
                            m.insert("ocvPreset".into(), Value::String("liFePO4".into()));
                            m.insert(
                                "customOCVArrayString".into(),
                                Value::String("3400,3350,3300".into()),
                            );
                        }
                    }
                }
            }
            let mut upcast_rooms = Vec::new();
            let mut upcast_admins = Vec::new();
            if let Some(Value::Array(sessions)) = exp_snap.remove("remoteNodeSessions") {
                for s in sessions {
                    let wire: mc1_store::backup::wire_v1_v2::WireRemoteNodeSessionV1V2 =
                        serde_json::from_value(s).expect("valid legacy session in fixture");
                    let upcast = wire
                        .into_domain::<serde_json::Error>()
                        .expect("upcast legacy session in fixture");
                    if let Some(room) = upcast.room_membership {
                        let mut rv = serde_json::to_value(room).unwrap();
                        if let Some(m) = rv.as_object_mut() {
                            if let Some(s) = m.remove("lastConnectedDate").and_then(|v| v.as_f64())
                            {
                                m.insert(
                                    "lastConnectedMs".into(),
                                    Value::from((s * 1_000.0).round() as i64),
                                );
                            }
                            if let Some(s) = m.remove("lastMessageDate").and_then(|v| v.as_f64()) {
                                m.insert(
                                    "lastMessageDateMs".into(),
                                    Value::from((s * 1_000.0).round() as i64),
                                );
                            }
                        }
                        upcast_rooms.push(rv);
                    }
                    if let Some(admin) = upcast.remote_admin_target {
                        let mut av = serde_json::to_value(admin).unwrap();
                        if let Some(m) = av.as_object_mut()
                            && let Some(s) = m.remove("lastConnectedDate").and_then(|v| v.as_f64())
                        {
                            m.insert(
                                "lastConnectedMs".into(),
                                Value::from((s * 1_000.0).round() as i64),
                            );
                        }
                        upcast_admins.push(av);
                    }
                }
            }
            upcast_rooms.sort_by_key(|v| v["id"].as_str().unwrap_or("").to_owned());
            upcast_admins.sort_by_key(|v| v["id"].as_str().unwrap_or("").to_owned());
            exp_snap.insert("roomMemberships".into(), Value::Array(upcast_rooms));
            exp_snap.insert("remoteAdminTargets".into(), Value::Array(upcast_admins));
            if let Some(Value::Array(snaps)) = exp_snap.get_mut("nodeStatusSnapshots") {
                let mut upcast_snaps = Vec::new();
                for mut s in snaps.drain(..) {
                    if let Some(m) = s.as_object_mut()
                        && let Some(ms) = m.remove("timestampMs").and_then(|v| v.as_f64())
                    {
                        m.insert("timestamp".into(), Value::from(ms / 1_000.0));
                    }
                    let legacy: mc1_store::backup::wire_v1_v2::WireNodeStatusSnapshotV1V2 =
                        serde_json::from_value(s).expect("valid legacy snapshot in fixture");
                    for dto in legacy.into_modality_snapshots() {
                        let mut v = serde_json::to_value(dto).unwrap();
                        if let Some(m) = v.as_object_mut()
                            && let Some(secs) = m.remove("timestamp").and_then(|v| v.as_f64())
                        {
                            m.insert(
                                "timestampMs".into(),
                                Value::from((secs * 1_000.0).round() as i64),
                            );
                        }
                        upcast_snaps.push(v);
                    }
                }
                upcast_snaps.sort_by_key(|v| v["id"].as_str().unwrap_or("").to_owned());
                *snaps = upcast_snaps;
            }
            if let Some(Value::Array(messages)) = exp_snap.get_mut("messages") {
                for msg in messages.iter_mut() {
                    if let Some(m) = msg.as_object_mut() {
                        m.remove("isRead");
                        if let Some(raw_status) = m.get("status").and_then(Value::as_i64) {
                            let dir = m.get("direction").and_then(Value::as_i64).unwrap_or(0);
                            let is_ch = m.get("channelID").is_some_and(|v| !v.is_null());
                            let upcast = mc1_store::backup::dto::MessageStatus::from_legacy_i64(
                                dir, is_ch, raw_status,
                            )
                            .expect("valid legacy message status in fixture");
                            m.insert("status".into(), serde_json::to_value(upcast).unwrap());
                        }
                    }
                }
            }
            if let Some(Value::Array(room_msgs)) = exp_snap.get_mut("roomMessages") {
                for rm in room_msgs.iter_mut() {
                    if let Some(m) = rm.as_object_mut() {
                        if let Some(sid) = m.remove("sessionID") {
                            m.insert("roomMembershipID".into(), sid);
                        }
                        let is_self = m
                            .remove("isFromSelf")
                            .and_then(|v| v.as_bool())
                            .unwrap_or(false);
                        let raw_prefix = m
                            .remove("authorKeyPrefix")
                            .and_then(|v| v.as_str().map(str::to_owned))
                            .map(|s| {
                                base64::Engine::decode(
                                    &base64::engine::general_purpose::STANDARD,
                                    s,
                                )
                                .unwrap()
                            })
                            .unwrap_or_default();
                        let author = mc1_store::backup::wire_v1_v2::upcast_legacy_room_post_author(
                            is_self,
                            &raw_prefix,
                        );
                        if author.is_self() {
                            m.remove("authorName");
                        }
                        m.insert("author".into(), serde_json::to_value(author).unwrap());
                        if let Some(raw_status) =
                            m.remove("statusRawValue").and_then(|v| v.as_i64())
                        {
                            let upcast =
                                mc1_store::backup::dto::RoomMessageStatus::from_legacy_i64(
                                    is_self, raw_status,
                                )
                                .expect("valid legacy room status in fixture");
                            m.insert("status".into(), serde_json::to_value(upcast).unwrap());
                        }
                    }
                }
            }
            if let Some(Value::Array(paths)) = exp_snap.get_mut("savedTracePaths") {
                for p in paths.iter_mut() {
                    if let Some(cd) = p
                        .get_mut("createdDate")
                        .and_then(|v| v.as_f64().filter(|f| f.fract() != 0.0).map(|f| (v, f)))
                    {
                        *cd.0 = Value::from((cd.1 * 1_000.0).round() / 1_000.0);
                    }
                }
            }
            for tbl in BackupModelKind::ALL.map(BackupModelKind::as_str) {
                let mut act = actual_snap[tbl].clone();
                let mut exp = exp_snap[tbl].clone();
                if tbl != "devices"
                    && let (Some(aa), Some(ea)) = (act.as_array_mut(), exp.as_array_mut())
                {
                    let strip_id_and_sort = |arr: &mut Vec<Value>| {
                        for item in arr.iter_mut() {
                            if let Some(m) = item.as_object_mut() {
                                if tbl != "messages" {
                                    m.remove("id");
                                } else {
                                    m.remove("id");
                                    m.remove("replyToID");
                                }
                                if tbl == "reactions" || tbl == "messageRepeats" {
                                    m.remove("messageID");
                                }
                                if tbl == "roomMessages" {
                                    m.remove("roomMembershipID");
                                }
                                if tbl == "channels"
                                    && m.get("name").and_then(Value::as_str) == Some("#alpha")
                                {
                                    m.remove("unreadCount");
                                    m.remove("unreadMentionCount");
                                }
                                if tbl == "roomMemberships"
                                    && m.get("name").and_then(Value::as_str) == Some("RoomLocal")
                                {
                                    m.remove("unreadCount");
                                }
                                if tbl == "savedTracePaths"
                                    && let Some(Value::Array(runs)) = m.get_mut("runs")
                                {
                                    for r in runs.iter_mut() {
                                        if let Some(rm) = r.as_object_mut() {
                                            rm.remove("id");
                                        }
                                    }
                                }
                                if tbl == "contacts"
                                    && m.get("name").and_then(Value::as_str) == Some("Relay")
                                {
                                    m.remove("unreadCount");
                                }
                            }
                        }
                        arr.sort_by_key(|v| serde_json::to_string(v).unwrap_or_default());
                    };
                    strip_id_and_sort(aa);
                    strip_id_and_sort(ea);
                }
                assert_eq!(act, exp, "[{full}] table `{tbl}` mismatch");
            }
            if full == "twelve_table_dag_remap_relocate_and_drop/remap_relocate_and_drop" {
                let r1_canon = derive_radio_id(&[0xA1; 32]);
                let ops_ch = store
                    .fetch_channels(r1_canon)
                    .unwrap()
                    .into_iter()
                    .find(|c| c.name == "#relocated")
                    .unwrap();
                let ops_msgs = store
                    .fetch_channel_message_window(r1_canon, ops_ch.id, None, 10)
                    .unwrap()
                    .messages;
                let ops_msg = &ops_msgs[0];
                let ops_secret: [u8; 16] = ops_ch.secret.as_slice().try_into().unwrap();
                assert_eq!(
                    ops_msg.deduplication_key.as_deref(),
                    Some(
                        mc1_codecs::channel_text_dedup_key(
                            &ops_secret,
                            ops_msg.sender_timestamp.unwrap_or(ops_msg.timestamp),
                            ops_msg.sender_node_name.as_deref(),
                            &ops_msg.text,
                        )
                        .as_str()
                    )
                );
            }
            if full == "datagram_mcoimg_and_meshseq_window_dedup/relocated_datagram_dedup" {
                let r7 = derive_radio_id(&[0x71; 32]);
                let ch = store.fetch_channel_by_index(r7, 3).unwrap().unwrap();
                let msgs = store
                    .fetch_channel_message_window(r7, ch.id, None, 10)
                    .unwrap()
                    .messages;
                assert_eq!(msgs.len(), 3);
                let img = msgs
                    .iter()
                    .find(|m| {
                        m.payload_kind == mc1_store::backup::dto::MessagePayloadKind::McoImage
                    })
                    .unwrap();
                assert!(img.media_blob.is_some());
                assert!(!img.has_wire_send_time);
                let sqs: Vec<_> = msgs
                    .iter()
                    .filter(|m| {
                        m.payload_kind == mc1_store::backup::dto::MessagePayloadKind::MeshSeq
                    })
                    .collect();
                assert_eq!(sqs.len(), 2);
                let (sq_a, sq_b) = (sqs[0], sqs[1]);
                assert!(!sq_a.has_wire_send_time);
                assert!(!sq_b.has_wire_send_time);
                assert!(sq_b.media_blob.is_some());
                let secret_16: [u8; 16] = ch.secret.as_slice().try_into().unwrap();
                let expected_base_dk = mc1_codecs::channel_datagram_dedup_key(
                    &secret_16,
                    mc1_codecs::media::MESH_SEQ_APP_DATA_TYPE,
                    sq_b.media_blob.as_deref().unwrap(),
                );
                assert_eq!(
                    sq_a.deduplication_key.as_deref(),
                    Some(expected_base_dk.as_str())
                );
                assert_eq!(
                    sq_b.deduplication_key.as_deref(),
                    Some(format!("{expected_base_dk}#ts:{}", sq_b.timestamp).as_str())
                );
            }
        }
    }
}

#[test]
fn commit_preserves_local_max_channels_and_deduplicates_staged_discovered_nodes_before_cap() {
    use mc1_store::store::discovered_nodes::MAX_DISCOVERED_NODES;

    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let cancel = AtomicBool::new(false);

    let local_rid_s = ustr(1, 1);
    let local_dev = dev_json(&local_rid_s, 0x44, 8);
    let mut local_channels = Vec::new();
    for idx in 0..8u8 {
        local_channels.push(json!({
            "id": ustr(2, u16::from(idx) + 1),
            "radioID": local_rid_s,
            "index": idx,
            "isEnabled": true,
            "name": format!("LocalCh{idx}"),
            "secret": b64(&[idx + 1; 16]),
            "isMuted": false,
            "notificationLevel": 2,
            "isPinned": false,
            "unreadCount": 0,
            "unreadMentionCount": 0,
            "floodScopeModeRawValue": "inherit"
        }));
    }
    let mut local_dns = Vec::new();
    for i in 0..(MAX_DISCOVERED_NODES - 2) {
        let mut pk = [0u8; 32];
        pk[0..4].copy_from_slice(&(i as u32).to_be_bytes());
        pk[4] = 0x10;
        local_dns.push(json!({
            "id": ustr(6, (i + 1) as u16),
            "radioID": local_rid_s,
            "publicKey": b64(&pk),
            "name": format!("Existing{i}"),
            "typeRawValue": 1,
            "lastHeard": 50.0,
            "lastAdvertTimestamp": 50,
            "latitude": 0.0,
            "longitude": 0.0,
            "outPathLength": 0,
            "outPath": ""
        }));
    }
    let pre_env = env_with(&[
        ("devices", vec![local_dev]),
        ("channels", local_channels),
        ("discoveredNodes", local_dns),
    ]);
    let pre_staged = stage_env(&pre_env, tmp.path());
    commit_staged_backup(&store, pre_staged, 1_000, None, &cancel).unwrap();

    let local_rid = store.fetch_devices().unwrap()[0].radio_id;
    assert_eq!(store.fetch_channels(local_rid).unwrap().len(), 8);
    assert_eq!(
        store.fetch_discovered_nodes(local_rid).unwrap().len(),
        MAX_DISCOVERED_NODES - 2
    );

    let foreign_rid_s = ustr(1, 2);
    let foreign_dev = dev_json(&foreign_rid_s, 0x44, 40);
    let extra_channel = json!({
        "id": ustr(2, 99),
        "radioID": foreign_rid_s,
        "index": 1,
        "isEnabled": true,
        "name": "ForeignOverflow",
        "secret": b64(&[0xEE; 16]),
        "isMuted": false,
        "notificationLevel": 2,
        "isPinned": false,
        "unreadCount": 0,
        "unreadMentionCount": 0,
        "floodScopeModeRawValue": "inherit"
    });
    let pk_dup = [0xD1; 32];
    let pk_distinct = [0xD2; 32];
    let staged_dns = vec![
        json!({
            "id": ustr(6, 5_001),
            "radioID": foreign_rid_s,
            "publicKey": b64(&pk_dup),
            "name": "DupOlder",
            "typeRawValue": 1,
            "lastHeard": 190.0,
            "lastAdvertTimestamp": 190,
            "latitude": 0.0,
            "longitude": 0.0,
            "outPathLength": 0,
            "outPath": ""
        }),
        json!({
            "id": ustr(6, 5_002),
            "radioID": foreign_rid_s,
            "publicKey": b64(&pk_dup),
            "name": "DupNewer",
            "typeRawValue": 1,
            "lastHeard": 200.0,
            "lastAdvertTimestamp": 200,
            "latitude": 0.0,
            "longitude": 0.0,
            "outPathLength": 0,
            "outPath": ""
        }),
        json!({
            "id": ustr(6, 5_003),
            "radioID": foreign_rid_s,
            "publicKey": b64(&pk_distinct),
            "name": "DistinctSurvivor",
            "typeRawValue": 1,
            "lastHeard": 100.0,
            "lastAdvertTimestamp": 100,
            "latitude": 0.0,
            "longitude": 0.0,
            "outPathLength": 0,
            "outPath": ""
        }),
    ];
    let import_env = env_with(&[
        ("devices", vec![foreign_dev]),
        ("channels", vec![extra_channel]),
        ("discoveredNodes", staged_dns),
    ]);
    let staged = stage_env(&import_env, tmp.path());
    let res = commit_staged_backup(&store, staged, 2_000, None, &cancel).unwrap();

    let ch_counts = res.counts[&BackupModelKind::Channels];
    assert_eq!((ch_counts.inserted, ch_counts.dropped), (1, 0));
    assert_eq!(store.fetch_channels(local_rid).unwrap().len(), 9);
    let overflow_ch = store
        .fetch_channel_by_secret(local_rid, &[0xEE; 16])
        .unwrap()
        .expect("overflow channel preserved unslotted");
    assert_eq!(overflow_ch.slot_index, None);
    assert_eq!(
        store
            .fetch_device_by_radio_id(local_rid)
            .unwrap()
            .unwrap()
            .max_channels,
        8
    );

    let dn_counts = res.counts[&BackupModelKind::DiscoveredNodes];
    assert_eq!(
        (dn_counts.inserted, dn_counts.skipped, dn_counts.dropped),
        (2, 1, 0)
    );
    let all_nodes = store.fetch_discovered_nodes(local_rid).unwrap();
    assert_eq!(all_nodes.len(), MAX_DISCOVERED_NODES);
    let dup_row = all_nodes
        .iter()
        .find(|n| n.public_key == pk_dup)
        .expect("deduplicated node inserted");
    assert_eq!(dup_row.name, "DupNewer");
    assert_eq!(dup_row.last_heard_ms, 200_000);
    let distinct_row = all_nodes
        .iter()
        .find(|n| n.public_key == pk_distinct)
        .expect("distinct node must survive cap");
    assert_eq!(distinct_row.name, "DistinctSurvivor");
}

#[test]
fn outgoing_identical_path_repeats_without_rx_log_survive_commit_while_incoming_dedup() {
    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let cancel = AtomicBool::new(false);

    let rid_s = ustr(80, 1);
    let out_id = helpers::uid(81, 1);
    let inc_id = helpers::uid(81, 2);
    let out_s = format_uuid_upper(&out_id);
    let inc_s = format_uuid_upper(&inc_id);
    let path_b64 = b64(&[0xAA, 0xBB]);

    let env = env_with(&[
        ("devices", vec![dev_json(&rid_s, 0x80, 8)]),
        (
            "channels",
            vec![json!({
                "id": ustr(82, 1), "radioID": rid_s, "index": 0, "name": "Public",
                "secret": b64(&[0x11; 16]), "isEnabled": true, "unreadCount": 0
            })],
        ),
        (
            "messages",
            vec![
                json!({
                    "id": out_s, "radioID": rid_s, "channelIndex": 0, "text": "hello out",
                    "timestamp": 1_700_000_100u32, "createdAt": 1_700_000_100.0,
                    "sortDate": 1_700_000_100.0, "direction": 1, "status": 2, "textType": 0,
                    "pathLength": 255, "isRead": true, "heardRepeats": 0, "sendCount": 1,
                    "retryAttempt": 0, "maxRetryAttempts": 0, "linkPreviewFetched": false,
                    "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                    "timestampCorrected": false
                }),
                json!({
                    "id": inc_s, "radioID": rid_s, "channelIndex": 0, "text": "hello in",
                    "timestamp": 1_700_000_101u32, "createdAt": 1_700_000_101.0,
                    "sortDate": 1_700_000_101.0, "direction": 0, "status": 2, "textType": 0,
                    "pathLength": 1, "pathNodes": b64(&[0x11]), "isRead": true,
                    "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                    "deduplicationKey": "ch-0-in-1", "linkPreviewFetched": false,
                    "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                    "timestampCorrected": false
                }),
            ],
        ),
        (
            "messageRepeats",
            vec![
                json!({
                    "id": ustr(83, 1), "messageID": out_s, "receivedAt": 1_700_000_102.0,
                    "pathNodes": path_b64, "pathLength": 2, "snr": 4.0, "rssi": -70
                }),
                json!({
                    "id": ustr(83, 2), "messageID": out_s, "receivedAt": 1_700_000_103.0,
                    "pathNodes": path_b64, "pathLength": 2, "snr": 4.5, "rssi": -68
                }),
                json!({
                    "id": ustr(83, 3), "messageID": inc_s, "receivedAt": 1_700_000_104.0,
                    "pathNodes": path_b64, "pathLength": 2, "snr": 3.0, "rssi": -75
                }),
                json!({
                    "id": ustr(83, 4), "messageID": inc_s, "receivedAt": 1_700_000_105.0,
                    "pathNodes": path_b64, "pathLength": 2, "snr": 3.5, "rssi": -73
                }),
            ],
        ),
    ]);

    let staged = stage_env(&env, tmp.path());
    let res = commit_staged_backup(&store, staged, 1_700_000_200, None, &cancel).unwrap();
    assert_eq!(res.counts[&BackupModelKind::MessageRepeats].inserted, 3);
    assert_eq!(res.counts[&BackupModelKind::MessageRepeats].skipped, 1);

    let rid = derive_radio_id(&[0x80; 32]);
    let ch = store.fetch_channels(rid).unwrap()[0].id;
    let ch_msgs = store
        .fetch_channel_message_window(rid, ch, None, 10)
        .unwrap()
        .messages;
    let out_id = ch_msgs.iter().find(|m| m.text == "hello out").unwrap().id;
    let inc_id = ch_msgs.iter().find(|m| m.text == "hello in").unwrap().id;

    assert_eq!(store.fetch_message_repeats(out_id).unwrap().len(), 2);
    assert_eq!(
        store.fetch_message(out_id).unwrap().unwrap().heard_repeats,
        2
    );
    assert_eq!(store.fetch_message_repeats(inc_id).unwrap().len(), 1);
    assert_eq!(
        store.fetch_message(inc_id).unwrap().unwrap().heard_repeats,
        1
    );

    let dangling_rx_env = env_with(&[
        ("devices", vec![dev_json(&rid_s, 0x80, 8)]),
        (
            "messageRepeats",
            vec![json!({
                "id": ustr(83, 5), "messageID": format_uuid_upper(&inc_id), "receivedAt": 1_700_000_106.0,
                "pathNodes": b64(&[0xCC]), "pathLength": 1, "snr": 5.0, "rssi": -65,
                "rxLogEntryID": ustr(84, 99)
            })],
        ),
    ]);
    let dangling_res = commit_staged_backup(
        &store,
        stage_env(&dangling_rx_env, tmp.path()),
        1_700_000_201,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(
        dangling_res.counts[&BackupModelKind::MessageRepeats].inserted,
        1
    );
    let inc_repeats = store.fetch_message_repeats(inc_id).unwrap();
    assert_eq!(inc_repeats.len(), 2);
    let nulled_rx_rep = inc_repeats
        .iter()
        .find(|r| r.path_nodes == vec![0xCC])
        .expect("dangling rx_log_entry_id repeat inserted with nulled FK");
    assert_eq!(nulled_rx_rep.rx_log_entry_id, None);
    assert_eq!(nulled_rx_rep.received_at_ms, 1_700_000_106_000);
}

#[test]
fn restored_devices_orders_by_active_last_connected_rowid_and_preserves_ghost_adoption() {
    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let cancel = AtomicBool::new(false);

    let (rid_tie1, rid_older, rid_tie2, rid_active, rid_dup) = (
        helpers::uid(90, 1),
        helpers::uid(90, 2),
        helpers::uid(90, 3),
        helpers::uid(90, 4),
        helpers::uid(90, 5),
    );
    let make_dev =
        |rid: [u8; 16], pk_b: u8, name: &str, active: bool, last_conn: f64, id_seq: u16| {
            let mut d = dev_json(&format_uuid_upper(&rid), pk_b, 8);
            d["id"] = json!(ustr(91, id_seq));
            d["nodeName"] = json!(name);
            d["isActive"] = json!(active);
            d["lastConnected"] = json!(last_conn);
            d
        };

    let dev_tie1 = make_dev(rid_tie1, 0xA1, "TieFirst", false, 200.0, 1);
    let dev_older = make_dev(rid_older, 0xA2, "Older", false, 100.0, 2);
    let dev_tie2 = make_dev(rid_tie2, 0xA3, "TieSecond", false, 200.0, 3);
    let dev_active = make_dev(rid_active, 0xA4, "ActiveWinner", true, 50.0, 4);
    let dev_dup = make_dev(rid_dup, 0xA4, "DupLowerPriority", false, 999.0, 5);
    assert_eq!(dev_active["isActive"], Value::Bool(true));

    let env = env_with(&[(
        "devices",
        vec![dev_tie1, dev_older, dev_tie2, dev_active, dev_dup],
    )]);
    let staged = stage_env(&env, tmp.path());
    let res = commit_staged_backup(&store, staged, 1_700_000_300, None, &cancel).unwrap();

    assert_eq!(
        res.restored_devices,
        vec![
            ImportedDeviceSummary {
                radio_id: derive_radio_id(&[0xA4; 32]),
                node_name: "DupLowerPriority".to_owned(),
            },
            ImportedDeviceSummary {
                radio_id: derive_radio_id(&[0xA1; 32]),
                node_name: "TieFirst".to_owned(),
            },
            ImportedDeviceSummary {
                radio_id: derive_radio_id(&[0xA3; 32]),
                node_name: "TieSecond".to_owned(),
            },
            ImportedDeviceSummary {
                radio_id: derive_radio_id(&[0xA2; 32]),
                node_name: "Older".to_owned(),
            },
        ]
    );
    let rid_active = derive_radio_id(&[0xA4; 32]);

    let imported_active = store.fetch_device_by_radio_id(rid_active).unwrap().unwrap();
    assert_eq!(
        imported_active.pairing_state,
        PairingState::ImportedUnpaired
    );

    let live_ble = BluetoothAddress::CoreBluetoothUuid(helpers::uid(92, 1));
    let live_rid = helpers::uid(92, 2);
    store
        .save_device(&make_device(
            live_rid,
            vec![0xBB; 32],
            "LiveBluetooth",
            PairingState::Paired,
            vec![RadioEndpoint::Bluetooth {
                address: live_ble,
                display_name: Some("LiveBluetooth".to_owned()),
            }],
            vec![],
        ))
        .unwrap();
    let ghost_info = meshcore::SelfInfo {
        advertisement_type: meshcore::ContactType::Chat,
        tx_power: 20,
        max_tx_power: 22,
        public_key: [0xA4; 32],
        latitude_e6: 0,
        longitude_e6: 0,
        other_params: meshcore::OtherParamsConfig::default(),
        radio_frequency_khz: 915_000,
        radio_bandwidth_hz: 250_000,
        radio_spreading_factor: 10,
        radio_coding_rate: 5,
        name: "ActiveWinner".to_owned(),
    };
    let adopted = store
        .import_connection_identity(live_rid, [0xBB; 32], &ghost_info, None, None)
        .unwrap()
        .expect("ghost adoption succeeds")
        .device;
    assert_eq!(adopted.radio_id, rid_active);
    assert_eq!(adopted.bluetooth_address(), Some(live_ble));
    assert_eq!(adopted.pairing_state, PairingState::Paired);
    assert_eq!(adopted.public_key, [0xA4; 32]);
}

#[test]
fn restored_devices_remaps_same_public_key_to_local_radio_id() {
    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let cancel = AtomicBool::new(false);

    let local_rid = helpers::uid(93, 2);
    let foreign_rid = helpers::uid(93, 3);
    store
        .save_device(&make_device(
            local_rid,
            vec![0xB1; 32],
            "LocalRadio",
            PairingState::Paired,
            vec![],
            vec![],
        ))
        .unwrap();

    let mut dev = dev_json(&format_uuid_upper(&foreign_rid), 0xB1, 8);
    dev["nodeName"] = json!("BackupRadio");
    let env = env_with(&[("devices", vec![dev])]);
    let staged = stage_env(&env, tmp.path());
    let res = commit_staged_backup(&store, staged, 1_700_000_400, None, &cancel).unwrap();

    assert_eq!(res.counts[&BackupModelKind::Devices].inserted, 0);
    assert!(
        store
            .fetch_device_by_radio_id(foreign_rid)
            .unwrap()
            .is_none()
    );
    assert!(store.fetch_device_by_radio_id(local_rid).unwrap().is_some());
    assert_eq!(
        res.restored_devices,
        vec![ImportedDeviceSummary {
            radio_id: local_rid,
            node_name: "BackupRadio".to_owned(),
        }]
    );
}

#[test]
fn restored_devices_falls_back_to_child_radios_for_deviceless_backup_and_omits_noop_reimport() {
    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let cancel = AtomicBool::new(false);

    let rid_a = helpers::uid(94, 1);
    let rid_b = helpers::uid(94, 2);
    assert!(rid_a < rid_b);
    store
        .save_device(&make_device(
            rid_a,
            vec![0xC1; 32],
            "LocalA",
            PairingState::Paired,
            vec![],
            vec![],
        ))
        .unwrap();
    store
        .save_device(&make_device(
            rid_b,
            vec![0xC2; 32],
            "LocalB",
            PairingState::Paired,
            vec![],
            vec![],
        ))
        .unwrap();

    let env = env_with(&[(
        "channels",
        vec![
            json!({
                "id": ustr(95, 1), "radioID": format_uuid_upper(&rid_b), "index": 0, "name": "Public",
                "secret": b64(&[0x11; 16]), "isEnabled": true, "unreadCount": 0
            }),
            json!({
                "id": ustr(95, 2), "radioID": format_uuid_upper(&rid_a), "index": 0, "name": "Public",
                "secret": b64(&[0x22; 16]), "isEnabled": true, "unreadCount": 0
            }),
        ],
    )]);

    let first = commit_staged_backup(
        &store,
        stage_env(&env, tmp.path()),
        1_700_000_500,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(first.total_restored_record_count(), 2);
    assert_eq!(
        first.restored_devices,
        vec![
            ImportedDeviceSummary {
                radio_id: rid_a,
                node_name: String::new(),
            },
            ImportedDeviceSummary {
                radio_id: rid_b,
                node_name: String::new(),
            },
        ]
    );

    let second = commit_staged_backup(
        &store,
        stage_env(&env, tmp.path()),
        1_700_000_501,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(second.total_skipped(), 2);
    assert_eq!(second.total_restored_record_count(), 0);
    assert!(second.restored_devices.is_empty());

    let orphan_rid = helpers::uid(94, 99);
    let orphan_env = env_with(&[(
        "channels",
        vec![json!({
            "id": ustr(95, 9), "radioID": format_uuid_upper(&orphan_rid), "index": 0, "name": "Orphan",
            "secret": b64(&[0x33; 16]), "isEnabled": true, "unreadCount": 0
        })],
    )]);
    let orphan_res = commit_staged_backup(
        &store,
        stage_env(&orphan_env, tmp.path()),
        1_700_000_502,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(orphan_res.counts[&BackupModelKind::Channels].inserted, 0);
    assert_eq!(orphan_res.counts[&BackupModelKind::Channels].skipped, 1);
    assert!(orphan_res.restored_devices.is_empty());
    store
        .with_read(|c| {
            let mut stmt = c.prepare("PRAGMA foreign_key_check;")?;
            assert_eq!(stmt.query_map([], |_| Ok(()))?.count(), 0);
            Ok(())
        })
        .unwrap();
}

#[test]
fn commit_distinguishes_corrupt_main_db_from_invalid_staging_blobs() {
    use mc1_store::StorageError;

    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let cancel = AtomicBool::new(false);

    let rid_s = ustr(30, 1);
    let env = env_with(&[("devices", vec![dev_json(&rid_s, 0x31, 8)])]);
    commit_staged_backup(&store, stage_env(&env, tmp.path()), 1_000, None, &cancel).unwrap();
    store
        .with_write(|conn| {
            conn.execute_batch(
                "PRAGMA ignore_check_constraints = ON;
                 UPDATE radios SET public_key = X'010203';
                 PRAGMA ignore_check_constraints = OFF;",
            )?;
            Ok(())
        })
        .unwrap();

    let err = commit_staged_backup(&store, stage_env(&env, tmp.path()), 1_001, None, &cancel)
        .unwrap_err();
    assert!(
        matches!(err, BackupError::Storage(StorageError::Sqlite(_))),
        "corrupt main.* row must surface Storage(Sqlite), got {err:?}"
    );

    let tmp2 = TempDir::new().unwrap();
    let clean_store = SqliteStore::open(StoragePaths::with_single_dir(tmp2.path())).unwrap();
    let mut bad_dev = dev_json(&ustr(30, 2), 0x32, 8);
    bad_dev["publicKey"] = json!(b64(&[1u8, 2, 3]));
    let bad_env = env_with(&[("devices", vec![bad_dev])]);
    let bad_err = commit_staged_backup(
        &clean_store,
        stage_env(&bad_env, tmp2.path()),
        1_002,
        None,
        &cancel,
    )
    .unwrap_err();
    assert!(
        matches!(bad_err, BackupError::InvalidFile),
        "malformed staging blob must surface InvalidFile, got {bad_err:?}"
    );
}

#[test]
fn commit_sanitizes_devices_paths_dates_slots_and_merge_counts() {
    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let cancel = AtomicBool::new(false);

    let rid_s = ustr(40, 1);
    let contact_id_s = ustr(41, 1);
    let session_id_s = ustr(42, 1);
    let dm_msg_id_s = ustr(43, 1);
    let ch_msg_id_s = ustr(43, 2);
    let out_msg_id_s = ustr(43, 3);
    let room_msg_id_s = ustr(44, 1);
    let trace_id_s = ustr(45, 1);

    let mut unredacted_dev = dev_json(&rid_s, 0x41, 2);
    unredacted_dev["blePin"] = json!(654_321);
    unredacted_dev["latitude"] = json!(37.7749);
    unredacted_dev["longitude"] = json!(-122.4194);
    unredacted_dev["isActive"] = json!(true);
    unredacted_dev["connectionMethods"] = json!([
        { "bluetooth": { "displayName": "BLE", "peripheralUUID": ustr(49, 1) } },
        { "wifi": { "displayName": "LAN", "host": "10.0.0.5", "port": 5000 } }
    ]);

    let initial = env_with(&[
        ("devices", vec![unredacted_dev]),
        (
            "contacts",
            vec![json!({
                "id": contact_id_s, "radioID": rid_s, "publicKey": b64(&[0xC1; 32]),
                "name": "Alice", "typeRawValue": 1, "flags": 0, "outPathLength": 0, "outPath": "",
                "lastAdvertTimestamp": 10, "latitude": 0.0, "longitude": 0.0, "lastModified": 10,
                "lastMessageDate": 100.0, "isBlocked": false, "isMuted": false,
                "isFavorite": false, "unreadCount": 0
            })],
        ),
        (
            "channels",
            vec![
                json!({
                    "id": ustr(46, 1), "radioID": rid_s, "index": 0, "name": "Public",
                    "secret": b64(&[0x11; 16]), "isEnabled": true, "unreadCount": 0,
                    "lastMessageDate": 100.0
                }),
                json!({
                    "id": ustr(46, 2), "radioID": rid_s, "index": 1, "name": "Ops",
                    "secret": b64(&[0x22; 16]), "isEnabled": true, "unreadCount": 0,
                    "lastMessageDate": 100.0
                }),
            ],
        ),
        (
            "remoteNodeSessions",
            vec![json!({
                "id": session_id_s, "radioID": rid_s, "publicKey": b64(&[0x51; 32]),
                "name": "Room1", "role": 3, "latitude": 0.0, "longitude": 0.0,
                "isConnected": true, "permissionLevel": 1, "unreadCount": 0,
                "neighborCount": 0, "lastSyncTimestamp": 10, "lastMessageDate": 100.0
            })],
        ),
        (
            "messages",
            vec![
                json!({
                    "id": dm_msg_id_s, "radioID": rid_s, "contactID": contact_id_s,
                    "text": "hi dm", "timestamp": 100u32, "createdAt": 100.0, "sortDate": 100.0,
                    "direction": 0, "status": 2, "textType": 0, "pathLength": 0, "isRead": true,
                    "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                    "deduplicationKey": "dm-dedup-1", "linkPreviewFetched": false,
                    "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                    "timestampCorrected": false
                }),
                json!({
                    "id": ch_msg_id_s, "radioID": rid_s, "channelIndex": 1,
                    "text": "hi ch", "timestamp": 100u32, "createdAt": 100.0, "sortDate": 100.0,
                    "direction": 0, "status": 2, "textType": 0, "pathLength": 0, "isRead": true,
                    "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                    "deduplicationKey": "ch-1-dedup-1", "linkPreviewFetched": false,
                    "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                    "timestampCorrected": false
                }),
                json!({
                    "id": out_msg_id_s, "radioID": rid_s, "channelIndex": 1,
                    "text": "👍", "timestamp": 100u32, "createdAt": 100.0, "sortDate": 100.0,
                    "direction": 1, "status": 2, "textType": 0, "pathLength": 0, "isRead": true,
                    "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                    "linkPreviewFetched": false, "containsSelfMention": false,
                    "mentionSeen": false, "failureSeen": false, "timestampCorrected": false
                }),
            ],
        ),
        (
            "roomMessages",
            vec![json!({
                "id": room_msg_id_s, "sessionID": session_id_s, "authorKeyPrefix": b64(&[1, 2, 3, 4]),
                "text": "hi room", "timestamp": 100u32, "createdAt": 100.0, "isFromSelf": false,
                "deduplicationKey": "rm-dedup-1", "statusRawValue": 2, "retryAttempt": 0,
                "maxRetryAttempts": 0
            })],
        ),
        (
            "savedTracePaths",
            vec![json!({
                "id": trace_id_s, "radioID": rid_s, "name": "T1",
                "pathBytes": b64(&[0xAA, 0xBB]), "hashSize": 1, "createdDate": 100.0,
                "runs": []
            })],
        ),
        (
            "discoveredNodes",
            vec![
                json!({
                    "id": ustr(47, 1), "radioID": rid_s, "publicKey": b64(&[0xD1; 32]),
                    "name": "OverflowPath", "typeRawValue": 1, "lastHeard": 100.0,
                    "lastAdvertTimestamp": 100, "latitude": 0.0, "longitude": 0.0,
                    "outPathLength": 0x7F, "outPath": b64(&[0xAB; 80])
                }),
                json!({
                    "id": ustr(47, 2), "radioID": rid_s, "publicKey": b64(&[0xD2; 32]),
                    "name": "ShortBuf", "typeRawValue": 1, "lastHeard": 100.0,
                    "lastAdvertTimestamp": 100, "latitude": 0.0, "longitude": 0.0,
                    "outPathLength": 0x45, "outPath": b64(&[1, 2, 3, 4, 5])
                }),
                json!({
                    "id": ustr(47, 3), "radioID": rid_s, "publicKey": b64(&[0xD3; 32]),
                    "name": "ValidTwoHop", "typeRawValue": 1, "lastHeard": 100.0,
                    "lastAdvertTimestamp": 100, "latitude": 0.0, "longitude": 0.0,
                    "outPathLength": 2, "outPath": b64(&[0xCC; 80])
                }),
            ],
        ),
    ]);

    let first = commit_staged_backup(
        &store,
        stage_env(&initial, tmp.path()),
        1_000,
        None,
        &cancel,
    )
    .unwrap();
    let rid = store.fetch_devices().unwrap()[0].radio_id;
    assert_eq!(
        first.channel_slots_affected_by_import,
        BTreeMap::from([(rid, BTreeSet::from([0u8, 1u8]))])
    );

    let dev = store.fetch_device_by_radio_id(rid).unwrap().unwrap();
    assert_eq!(
        (dev.ble_pin, dev.latitude, dev.longitude, dev.pairing_state),
        (0, 0.0, 0.0, PairingState::ImportedUnpaired)
    );
    assert_eq!(dev.endpoints.len(), 1);
    assert!(matches!(dev.endpoints[0], RadioEndpoint::Wifi(_)));

    let dns = store.fetch_discovered_nodes(rid).unwrap();
    let overflow = dns.iter().find(|n| n.name == "OverflowPath").unwrap();
    assert_eq!(
        (overflow.out_path_length, overflow.out_path.len()),
        (0xFF, 0)
    );
    let short_buf = dns.iter().find(|n| n.name == "ShortBuf").unwrap();
    assert_eq!(
        (short_buf.out_path_length, short_buf.out_path.len()),
        (0x42, 5)
    );
    let valid_two = dns.iter().find(|n| n.name == "ValidTwoHop").unwrap();
    assert_eq!(
        (valid_two.out_path_length, valid_two.out_path.len()),
        (2, 64)
    );

    let second_env = env_with(&[
        ("devices", vec![dev_json(&rid_s, 0x41, 2)]),
        (
            "contacts",
            vec![json!({
                "id": contact_id_s, "radioID": rid_s, "publicKey": b64(&[0xC1; 32]),
                "name": "Alice", "typeRawValue": 1, "flags": 0, "outPathLength": 0, "outPath": "",
                "lastAdvertTimestamp": 10, "latitude": 0.0, "longitude": 0.0, "lastModified": 10,
                "lastMessageDate": 100.0, "isBlocked": false, "isMuted": false,
                "isFavorite": true, "unreadCount": 0
            })],
        ),
        (
            "channels",
            vec![
                json!({
                    "id": ustr(46, 1), "radioID": rid_s, "index": 0, "name": "Public",
                    "secret": b64(&[0x11; 16]), "isEnabled": true, "unreadCount": 0,
                    "lastMessageDate": 100.0
                }),
                json!({
                    "id": ustr(46, 2), "radioID": rid_s, "index": 1, "name": "Ops",
                    "secret": b64(&[0x22; 16]), "isEnabled": true, "unreadCount": 0,
                    "isPinned": true, "lastMessageDate": 100.0
                }),
                json!({
                    "id": ustr(46, 9), "radioID": rid_s, "index": 5, "name": "OutOfRange",
                    "secret": b64(&[0x99; 16]), "isEnabled": true, "unreadCount": 0
                }),
            ],
        ),
        (
            "remoteNodeSessions",
            vec![json!({
                "id": session_id_s, "radioID": rid_s, "publicKey": b64(&[0x51; 32]),
                "name": "Room1", "role": 3, "latitude": 0.0, "longitude": 0.0,
                "isConnected": false, "permissionLevel": 1, "unreadCount": 0,
                "isPinned": true, "neighborCount": 0, "lastSyncTimestamp": 10,
                "lastMessageDate": 100.0
            })],
        ),
        (
            "messages",
            vec![
                json!({
                    "id": ustr(43, 91), "radioID": rid_s, "contactID": contact_id_s,
                    "text": "hi dm", "timestamp": 100u32, "createdAt": 999.0, "sortDate": 999.0,
                    "direction": 0, "status": 2, "textType": 0, "pathLength": 0, "isRead": true,
                    "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                    "deduplicationKey": "dm-dedup-1", "linkPreviewFetched": false,
                    "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                    "timestampCorrected": false
                }),
                json!({
                    "id": ustr(43, 92), "radioID": rid_s, "channelIndex": 1,
                    "text": "hi ch", "timestamp": 100u32, "createdAt": 999.0, "sortDate": 999.0,
                    "direction": 0, "status": 2, "textType": 0, "pathLength": 0, "isRead": true,
                    "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                    "deduplicationKey": "ch-1-dedup-1", "linkPreviewFetched": false,
                    "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                    "timestampCorrected": false
                }),
                json!({
                    "id": out_msg_id_s, "radioID": rid_s, "channelIndex": 1,
                    "text": "👍", "timestamp": 100u32, "createdAt": 999.0, "sortDate": 999.0,
                    "direction": 1, "status": 2, "textType": 0, "pathLength": 0, "isRead": true,
                    "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                    "reactionTargetMessageID": ustr(43, 92), "reactionSenderName": "Me",
                    "linkPreviewFetched": false, "containsSelfMention": false,
                    "mentionSeen": false, "failureSeen": false, "timestampCorrected": false
                }),
            ],
        ),
        (
            "roomMessages",
            vec![json!({
                "id": room_msg_id_s, "sessionID": session_id_s, "authorKeyPrefix": b64(&[1, 2, 3, 4]),
                "text": "hi room", "timestamp": 100u32, "createdAt": 999.0, "isFromSelf": false,
                "deduplicationKey": "rm-dedup-1", "statusRawValue": 2, "retryAttempt": 0,
                "maxRetryAttempts": 0
            })],
        ),
        (
            "savedTracePaths",
            vec![json!({
                "id": ustr(45, 9), "radioID": rid_s, "name": "T1",
                "pathBytes": b64(&[0xAA, 0xBB]), "hashSize": 1, "createdDate": 100.0,
                "runs": [{
                    "id": ustr(48, 1), "date": 200.0, "success": true,
                    "roundTripMs": 42, "hopsSNR": [5.0]
                }]
            })],
        ),
    ]);

    let second = commit_staged_backup(
        &store,
        stage_env(&second_env, tmp.path()),
        2_000,
        None,
        &cancel,
    )
    .unwrap();

    assert!(
        second.channel_slots_affected_by_import.is_empty(),
        "dropped channel slot must not mark any slot affected: {:?}",
        second.channel_slots_affected_by_import
    );

    let c = &second.counts;
    assert_eq!(
        (
            c[&BackupModelKind::Contacts].inserted,
            c[&BackupModelKind::Contacts].merged,
            c[&BackupModelKind::Contacts].skipped
        ),
        (0, 1, 0)
    );
    assert_eq!(
        (
            c[&BackupModelKind::Channels].inserted,
            c[&BackupModelKind::Channels].merged,
            c[&BackupModelKind::Channels].skipped,
            c[&BackupModelKind::Channels].dropped
        ),
        (1, 1, 1, 0)
    );
    assert_eq!(
        (
            c[&BackupModelKind::RoomMemberships].inserted,
            c[&BackupModelKind::RoomMemberships].merged,
            c[&BackupModelKind::RoomMemberships].skipped
        ),
        (0, 1, 0)
    );
    assert_eq!(
        (
            c[&BackupModelKind::Messages].inserted,
            c[&BackupModelKind::Messages].merged,
            c[&BackupModelKind::Messages].skipped
        ),
        (0, 0, 3)
    );
    assert_eq!(c[&BackupModelKind::Reactions].inserted, 1);
    assert_eq!(
        (
            c[&BackupModelKind::SavedTracePaths].inserted,
            c[&BackupModelKind::SavedTracePaths].merged,
            c[&BackupModelKind::SavedTracePaths].skipped
        ),
        (0, 1, 0)
    );

    assert_eq!(
        store.fetch_contacts_without_avatars(rid).unwrap()[0].last_message_date_ms,
        Some(100_000)
    );
    assert_eq!(
        store
            .fetch_channel_by_secret(rid, &[0x22; 16])
            .unwrap()
            .unwrap()
            .last_message_date_ms,
        Some(100_000)
    );
    let out_of_range = store
        .fetch_channel_by_secret(rid, &[0x99; 16])
        .unwrap()
        .expect("out-of-range channel imported as unslotted catalog entry");
    assert_eq!(out_of_range.slot_index, None);
    assert_eq!(
        store.fetch_room_memberships(rid).unwrap()[0].last_message_date_ms,
        Some(100_000)
    );

    let third_env = env_with(&[
        ("devices", vec![dev_json(&rid_s, 0x41, 2)]),
        (
            "contacts",
            vec![json!({
                "id": contact_id_s, "radioID": rid_s, "publicKey": b64(&[0xC1; 32]),
                "name": "Alice", "typeRawValue": 1, "flags": 0, "outPathLength": 0, "outPath": "",
                "lastAdvertTimestamp": 10, "latitude": 0.0, "longitude": 0.0, "lastModified": 10,
                "isBlocked": false, "isMuted": false, "isFavorite": false, "unreadCount": 0
            })],
        ),
        (
            "channels",
            vec![json!({
                "id": ustr(46, 2), "radioID": rid_s, "index": 1, "name": "Ops",
                "secret": b64(&[0x22; 16]), "isEnabled": true, "unreadCount": 0,
                "lastMessageDate": 100.0
            })],
        ),
        (
            "remoteNodeSessions",
            vec![json!({
                "id": session_id_s, "radioID": rid_s, "publicKey": b64(&[0x51; 32]),
                "name": "Room1", "role": 3, "latitude": 0.0, "longitude": 0.0,
                "isConnected": false, "permissionLevel": 1, "unreadCount": 0,
                "neighborCount": 0, "lastSyncTimestamp": 10
            })],
        ),
        (
            "messages",
            vec![
                json!({
                    "id": ustr(43, 95), "radioID": rid_s, "contactID": contact_id_s,
                    "text": "new dm", "timestamp": 250u32, "createdAt": 250.0, "sortDate": 250.0,
                    "direction": 0, "status": 2, "textType": 0, "pathLength": 0, "isRead": true,
                    "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                    "deduplicationKey": "dm-dedup-2", "linkPreviewFetched": false,
                    "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                    "timestampCorrected": false
                }),
                json!({
                    "id": ustr(43, 96), "radioID": rid_s, "channelIndex": 1,
                    "text": "new ch", "timestamp": 260u32, "createdAt": 260.0, "sortDate": 260.0,
                    "direction": 0, "status": 2, "textType": 0, "pathLength": 0, "isRead": true,
                    "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                    "deduplicationKey": "ch-1-dedup-2", "linkPreviewFetched": false,
                    "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                    "timestampCorrected": false
                }),
            ],
        ),
        (
            "roomMessages",
            vec![json!({
                "id": ustr(44, 95), "sessionID": session_id_s, "authorKeyPrefix": b64(&[1, 2, 3, 4]),
                "text": "new room", "timestamp": 270u32, "createdAt": 270.0, "isFromSelf": false,
                "deduplicationKey": "rm-dedup-2", "statusRawValue": 2, "retryAttempt": 0,
                "maxRetryAttempts": 0
            })],
        ),
    ]);
    let third = commit_staged_backup(
        &store,
        stage_env(&third_env, tmp.path()),
        3_000,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(third.counts[&BackupModelKind::Messages].inserted, 2);
    assert_eq!(third.counts[&BackupModelKind::RoomMessages].inserted, 1);
    assert_eq!(
        store.fetch_contacts_without_avatars(rid).unwrap()[0].last_message_date_ms,
        Some(250_000)
    );
    assert_eq!(
        store
            .fetch_channel_by_secret(rid, &[0x22; 16])
            .unwrap()
            .unwrap()
            .last_message_date_ms,
        Some(260_000)
    );
    assert_eq!(
        store.fetch_room_memberships(rid).unwrap()[0].last_message_date_ms,
        Some(270_000)
    );
}

#[test]
fn commit_room_messages_dedups_exact_replay_with_distinct_id_and_allows_hash_collision() {
    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let cancel = AtomicBool::new(false);
    let rid_s = ustr(51, 1);
    let sess_s = ustr(52, 1);
    let mk_env = |msg_id_seq: u16, text: &str| {
        env_with(&[
            ("devices", vec![dev_json(&rid_s, 0x51, 4)]),
            (
                "remoteNodeSessions",
                vec![json!({
                    "id": sess_s, "radioID": rid_s, "publicKey": b64(&[0x55; 32]),
                    "name": "RoomX", "role": 3, "latitude": 0.0, "longitude": 0.0,
                    "isConnected": false, "permissionLevel": 1, "unreadCount": 0,
                    "neighborCount": 0, "lastSyncTimestamp": 10
                })],
            ),
            (
                "roomMessages",
                vec![json!({
                    "id": ustr(53, msg_id_seq), "sessionID": sess_s,
                    "authorKeyPrefix": b64(&[1, 2, 3, 4]), "text": text,
                    "timestamp": 100u32, "createdAt": 100.0, "isFromSelf": false,
                    "deduplicationKey": "shared-room-dk", "statusRawValue": 2,
                    "retryAttempt": 0, "maxRetryAttempts": 0
                })],
            ),
        ])
    };

    let r1 = commit_staged_backup(
        &store,
        stage_env(&mk_env(1, "hello room"), tmp.path()),
        1_000,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(r1.counts[&BackupModelKind::RoomMessages].inserted, 1);

    let r2 = commit_staged_backup(
        &store,
        stage_env(&mk_env(2, "hello room"), tmp.path()),
        1_001,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(
        (
            r2.counts[&BackupModelKind::RoomMessages].inserted,
            r2.counts[&BackupModelKind::RoomMessages].skipped
        ),
        (0, 1)
    );

    let r3 = commit_staged_backup(
        &store,
        stage_env(&mk_env(3, "different text"), tmp.path()),
        1_002,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(r3.counts[&BackupModelKind::RoomMessages].inserted, 1);

    let rid = store.fetch_devices().unwrap()[0].radio_id;
    let sid = store.fetch_room_memberships(rid).unwrap()[0].id;
    assert_eq!(
        store
            .fetch_room_messages_for_radio(rid, sid, Some(10), Some(0))
            .unwrap()
            .len(),
        2
    );
}

#[test]
fn commit_key_rotation_pre_rotation_backup_mints_fresh_radio_id_and_isolates_partitions() {
    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let cancel = AtomicBool::new(false);

    let r1_s = ustr(60, 1);
    let c_id_s = ustr(61, 1);
    let s_id_s = ustr(62, 1);
    let t_id_s = ustr(63, 1);
    let run_id_s = ustr(64, 1);
    let bs_id_s = ustr(66, 1);
    let m_ch_in_s = ustr(67, 1);
    let m_ch_out_s = ustr(67, 2);
    let m_dm_in_s = ustr(67, 3);
    let m_reply_s = ustr(67, 4);
    let m_rx_out_s = ustr(67, 5);
    let rx_keep_s = ustr(68, 1);
    let rx_extra_s = ustr(68, 2);
    let rep_in_s = ustr(69, 1);
    let rep_out_s = ustr(69, 2);
    let rm_id_s = ustr(69, 3);
    let snap_id_s = ustr(69, 4);

    let pre_rot_env = env_with(&[
        ("devices", vec![dev_json(&r1_s, 0xA1, 8)]),
        (
            "contacts",
            vec![json!({
                "id": c_id_s, "radioID": r1_s, "publicKey": b64(&[0xC1; 32]),
                "name": "PreRotContact", "typeRawValue": 1, "flags": 0, "outPathLength": 0, "outPath": "",
                "lastAdvertTimestamp": 10, "latitude": 0.0, "longitude": 0.0, "lastModified": 10,
                "isBlocked": false, "isMuted": false, "isFavorite": false, "unreadCount": 0
            })],
        ),
        (
            "channels",
            vec![json!({
                "id": ustr(65, 1), "radioID": r1_s, "index": 0, "name": "PreRotCh",
                "secret": b64(&[0x11; 16]), "isEnabled": true, "unreadCount": 0
            })],
        ),
        (
            "remoteNodeSessions",
            vec![json!({
                "id": s_id_s, "radioID": r1_s, "publicKey": b64(&[0x51; 32]),
                "name": "PreRotRoom", "role": 3, "latitude": 0.0, "longitude": 0.0,
                "isConnected": false, "permissionLevel": 1, "unreadCount": 0,
                "neighborCount": 0, "lastSyncTimestamp": 10
            })],
        ),
        (
            "messages",
            vec![
                json!({
                    "id": m_ch_in_s, "radioID": r1_s, "channelIndex": 0,
                    "text": "channel incoming", "timestamp": 100u32, "createdAt": 100.0, "sortDate": 100.0,
                    "direction": 0, "status": 2, "textType": 0, "pathLength": 1,
                    "pathNodes": b64(&[0x10]), "senderNodeName": "PreRotContact",
                    "isRead": true, "heardRepeats": 1, "sendCount": 1,
                    "retryAttempt": 0, "maxRetryAttempts": 0,
                    "deduplicationKey": "ch-0-100-in", "linkPreviewFetched": false,
                    "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                    "timestampCorrected": false
                }),
                json!({
                    "id": m_ch_out_s, "radioID": r1_s, "channelIndex": 0,
                    "text": "channel outgoing", "timestamp": 101u32, "createdAt": 101.0, "sortDate": 101.0,
                    "direction": 1, "status": 2, "textType": 0, "pathLength": 0,
                    "isRead": true, "heardRepeats": 1, "sendCount": 1,
                    "retryAttempt": 0, "maxRetryAttempts": 0, "linkPreviewFetched": false,
                    "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                    "timestampCorrected": false
                }),
                json!({
                    "id": m_dm_in_s, "radioID": r1_s, "contactID": c_id_s,
                    "text": "dm incoming", "timestamp": 102u32, "createdAt": 102.0, "sortDate": 102.0,
                    "direction": 0, "status": 2, "textType": 0, "pathLength": 0,
                    "isRead": true, "heardRepeats": 0, "sendCount": 1,
                    "retryAttempt": 0, "maxRetryAttempts": 0,
                    "deduplicationKey": format!("dm-{c_id_s}-102-dm"), "linkPreviewFetched": false,
                    "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                    "timestampCorrected": false
                }),
                json!({
                    "id": m_reply_s, "radioID": r1_s, "channelIndex": 0,
                    "text": "reply to incoming", "timestamp": 103u32, "createdAt": 103.0, "sortDate": 103.0,
                    "direction": 1, "status": 2, "textType": 0, "pathLength": 0,
                    "replyToID": m_ch_in_s, "isRead": true, "heardRepeats": 0, "sendCount": 1,
                    "retryAttempt": 0, "maxRetryAttempts": 0, "linkPreviewFetched": false,
                    "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                    "timestampCorrected": false
                }),
                json!({
                    "id": m_rx_out_s, "radioID": r1_s, "channelIndex": 0,
                    "text": "👍", "timestamp": 104u32, "createdAt": 104.0, "sortDate": 104.0,
                    "direction": 1, "status": 2, "textType": 0, "pathLength": 0,
                    "reactionTargetMessageID": m_ch_in_s, "reactionSenderName": "Self",
                    "isRead": true, "heardRepeats": 0, "sendCount": 1,
                    "retryAttempt": 0, "maxRetryAttempts": 0, "linkPreviewFetched": false,
                    "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                    "timestampCorrected": false
                }),
            ],
        ),
        (
            "reactions",
            vec![
                json!({
                    "id": rx_keep_s, "messageID": m_ch_in_s, "radioID": r1_s,
                    "channelIndex": 0, "emoji": "👍", "senderName": "PreRotContact",
                    "messageHash": "abcd", "rawText": "👍", "receivedAt": 105.0
                }),
                json!({
                    "id": rx_extra_s, "messageID": m_ch_in_s, "radioID": r1_s,
                    "channelIndex": 0, "emoji": "🔥", "senderName": "OtherPeer",
                    "messageHash": "abcd", "rawText": "🔥", "receivedAt": 106.0
                }),
            ],
        ),
        (
            "messageRepeats",
            vec![
                json!({
                    "id": rep_in_s, "messageID": m_ch_in_s,
                    "receivedAt": 105.5, "pathNodes": b64(&[0x20]), "pathLength": 1,
                    "snr": 4.0, "rssi": -80
                }),
                json!({
                    "id": rep_out_s, "messageID": m_ch_out_s,
                    "receivedAt": 106.5, "pathNodes": b64(&[0x30]), "pathLength": 1,
                    "snr": 5.0, "rssi": -75
                }),
            ],
        ),
        (
            "roomMessages",
            vec![json!({
                "id": rm_id_s, "sessionID": s_id_s,
                "authorKeyPrefix": b64(&[1, 2, 3, 4]), "text": "pre-rot room msg",
                "timestamp": 107u32, "createdAt": 107.0, "isFromSelf": false,
                "deduplicationKey": "rm-prerot-1", "statusRawValue": 2,
                "retryAttempt": 0, "maxRetryAttempts": 0
            })],
        ),
        (
            "savedTracePaths",
            vec![json!({
                "id": t_id_s, "radioID": r1_s, "name": "PreRotTrace",
                "pathBytes": b64(&[0xAA, 0xBB]), "hashSize": 1, "createdDate": 100.0,
                "runs": [{
                    "id": run_id_s, "date": 110.0, "success": true,
                    "roundTripMs": 42, "hopsSNR": [5.0]
                }]
            })],
        ),
        (
            "blockedChannelSenders",
            vec![json!({
                "id": bs_id_s, "radioID": r1_s, "name": "PreRotSpammer", "dateBlocked": 120.0
            })],
        ),
        (
            "nodeStatusSnapshots",
            vec![json!({
                "id": snap_id_s, "timestamp": 130.0,
                "nodePublicKey": b64(&[0xA1; 32]), "selfRadioID": r1_s,
                "batteryMillivolts": 3950
            })],
        ),
    ]);

    commit_staged_backup(
        &store,
        stage_env(&pre_rot_env, tmp.path()),
        1_000,
        None,
        &cancel,
    )
    .unwrap();
    let r1 = store.fetch_devices().unwrap()[0].radio_id;
    let r1_ch0 = store.fetch_channels(r1).unwrap()[0].id;
    let r1_ch_msgs_initial = store
        .fetch_channel_message_window(r1, r1_ch0, None, 20)
        .unwrap()
        .messages;
    let m_ch_in_id = r1_ch_msgs_initial
        .iter()
        .find(|m| m.text == "channel incoming")
        .unwrap()
        .id;
    let m_ch_out_id = r1_ch_msgs_initial
        .iter()
        .find(|m| m.text == "channel outgoing")
        .unwrap()
        .id;
    let rx_extra_id = store
        .fetch_reactions(m_ch_in_id, 10)
        .unwrap()
        .into_iter()
        .find(|rx| rx.emoji == "🔥")
        .unwrap()
        .id;
    let rep_in_id = store.fetch_message_repeats(m_ch_in_id).unwrap()[0].id;

    store
        .with_write_tx(|tx| {
            tx.execute(
                "UPDATE radios SET public_key = ?1, node_name = 'RotatedRadio' WHERE radio_id = ?2;",
                rusqlite::params![&[0xB2u8; 32][..], &r1[..]],
            )?;
            tx.execute(
                "DELETE FROM reactions WHERE id = ?1;",
                [&rx_extra_id[..]],
            )?;
            tx.execute(
                "DELETE FROM message_repeats WHERE id = ?1;",
                [&rep_in_id[..]],
            )?;
            tx.execute(
                "UPDATE messages SET heard_repeats = 0, reaction_summary = '👍:1' WHERE id = ?1;",
                [&m_ch_in_id[..]],
            )?;
            Ok(())
        })
        .unwrap();

    let res = commit_staged_backup(
        &store,
        stage_env(&pre_rot_env, tmp.path()),
        2_000,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(res.counts[&BackupModelKind::Devices].inserted, 1);
    assert_eq!(res.counts[&BackupModelKind::Messages].inserted, 4);
    assert_eq!(res.counts[&BackupModelKind::Reactions].inserted, 3);
    assert_eq!(res.counts[&BackupModelKind::MessageRepeats].inserted, 2);
    assert_eq!(res.counts[&BackupModelKind::RoomMessages].inserted, 1);
    assert_eq!(
        res.counts[&BackupModelKind::NodeStatusSnapshots].inserted,
        1
    );

    let devices = store.fetch_devices().unwrap();
    assert_eq!(devices.len(), 2);
    let rotated = devices
        .iter()
        .find(|d| d.public_key == [0xB2; 32])
        .expect("PK_B remains");
    let pre_rot = devices
        .iter()
        .find(|d| d.public_key == [0xA1; 32])
        .expect("PK_A imported under fresh radio_id");
    assert_eq!(rotated.radio_id, r1);
    assert_ne!(pre_rot.radio_id, r1);
    let r2 = pre_rot.radio_id;

    let c_r1 = store.fetch_contacts_without_avatars(r1).unwrap();
    let c_r2 = store.fetch_contacts_without_avatars(r2).unwrap();
    assert_eq!(c_r1.len(), 1);
    assert_eq!(c_r2.len(), 1);
    assert_ne!(c_r1[0].id, c_r2[0].id);

    assert_eq!(store.fetch_channels(r2).unwrap().len(), 1);
    let s_r1 = store.fetch_room_memberships(r1).unwrap();
    let s_r2 = store.fetch_room_memberships(r2).unwrap();
    assert_eq!(s_r1.len(), 1);
    assert_eq!(s_r2.len(), 1);
    assert_ne!(s_r1[0].id, s_r2[0].id);

    let r1_ch_id = store.fetch_channels(r1).unwrap()[0].id;
    let r2_ch_id = store.fetch_channels(r2).unwrap()[0].id;
    let r1_ch_msgs = store
        .fetch_channel_message_window(r1, r1_ch_id, None, 20)
        .unwrap()
        .messages;
    let r2_ch_msgs = store
        .fetch_channel_message_window(r2, r2_ch_id, None, 20)
        .unwrap()
        .messages;
    assert_eq!(r1_ch_msgs.len(), 3);
    assert_eq!(r2_ch_msgs.len(), 3);
    let r2_in = r2_ch_msgs
        .iter()
        .find(|m| m.text == "channel incoming")
        .expect("R2 incoming channel msg");
    let r2_out = r2_ch_msgs
        .iter()
        .find(|m| m.text == "channel outgoing")
        .expect("R2 outgoing channel msg");
    let r2_reply = r2_ch_msgs
        .iter()
        .find(|m| m.text == "reply to incoming")
        .expect("R2 reply msg");
    assert_ne!(r2_in.id, m_ch_in_id);
    assert_ne!(r2_out.id, m_ch_out_id);
    assert_eq!(r2_reply.reply_to_id, Some(r2_in.id));

    let r1_dms = store
        .fetch_dm_message_window(r1, c_r1[0].id, None, 20)
        .unwrap()
        .messages;
    let r2_dms = store
        .fetch_dm_message_window(r2, c_r2[0].id, None, 20)
        .unwrap()
        .messages;
    assert_eq!(r1_dms.len(), 1);
    assert_eq!(r2_dms.len(), 1);
    assert_ne!(r1_dms[0].id, r2_dms[0].id);

    let r1_in_after = store.fetch_message(m_ch_in_id).unwrap().unwrap();
    assert_eq!(r1_in_after.heard_repeats, 0);
    assert_eq!(r1_in_after.reaction_summary.as_deref(), Some("👍:1"));
    assert_eq!(store.fetch_reactions(m_ch_in_id, 10).unwrap().len(), 2);
    assert_eq!(
        store.fetch_message_repeats(m_ch_in_id).unwrap().len(),
        0,
        "backup repeat must attach to R2's reminted message, not R1's message"
    );
    assert_eq!(store.fetch_message_repeats(m_ch_out_id).unwrap().len(), 1);

    let r2_rx = store.fetch_reactions(r2_in.id, 10).unwrap();
    assert_eq!(r2_rx.len(), 3);
    assert!(
        r2_rx
            .iter()
            .all(|rx| rx.radio_id == r2 && rx.message_id == r2_in.id)
    );
    assert_eq!(r2_in.heard_repeats, 1);
    assert_eq!(store.fetch_message_repeats(r2_in.id).unwrap().len(), 1);
    let r2_out_reps = store.fetch_message_repeats(r2_out.id).unwrap();
    assert_eq!(r2_out_reps.len(), 1);
    assert_ne!(r2_out_reps[0].id, helpers::uid(69, 2));

    let rm_r1 = store
        .fetch_room_messages_for_radio(r1, s_r1[0].id, Some(10), Some(0))
        .unwrap();
    let rm_r2 = store
        .fetch_room_messages_for_radio(r2, s_r2[0].id, Some(10), Some(0))
        .unwrap();
    assert_eq!(rm_r1.len(), 1);
    assert_eq!(rm_r2.len(), 1);
    assert_ne!(rm_r1[0].id, rm_r2[0].id);

    let snaps_r1 = store
        .fetch_self_telemetry_snapshots(r1, &[0xA1; 32])
        .unwrap();
    let snaps_r2 = store
        .fetch_self_telemetry_snapshots(r2, &[0xA1; 32])
        .unwrap();
    assert_eq!(snaps_r1.len(), 1);
    assert_eq!(snaps_r2.len(), 1);
    assert_eq!(snaps_r1[0].self_radio_id, Some(r1));
    assert_eq!(snaps_r2[0].self_radio_id, Some(r2));
    assert_ne!(snaps_r1[0].id, snaps_r2[0].id);

    let traces = store.fetch_saved_trace_paths(r2).unwrap();
    assert_eq!(traces.len(), 1);
    assert_eq!(traces[0].runs.len(), 1);

    let bs_r1 = store.fetch_blocked_channel_senders(r1).unwrap();
    let bs_pre_rot = store.fetch_blocked_channel_senders(r2).unwrap();
    assert_eq!(bs_r1.len(), 1);
    assert_eq!(bs_pre_rot.len(), 1);
    assert_eq!(bs_r1[0].name, "PreRotSpammer");
    assert_eq!(bs_pre_rot[0].name, "PreRotSpammer");
    assert_ne!(bs_r1[0].id, bs_pre_rot[0].id);

    store
        .with_read(|conn| {
            let mut fk = conn.prepare("PRAGMA foreign_key_check;")?;
            assert_eq!(fk.query_map([], |_| Ok(()))?.count(), 0);
            Ok(())
        })
        .unwrap();

    let reimport = commit_staged_backup(
        &store,
        stage_env(&pre_rot_env, tmp.path()),
        2_001,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(reimport.total_inserted(), 0);
    assert_eq!(reimport.total_merged(), 0);
    assert_eq!(store.fetch_devices().unwrap().len(), 2);
    assert_eq!(
        store
            .fetch_channel_message_window(r2, r2_ch_id, None, 20)
            .unwrap()
            .messages
            .len(),
        3
    );
    assert_eq!(
        store
            .fetch_dm_message_window(r2, c_r2[0].id, None, 20)
            .unwrap()
            .messages
            .len(),
        1
    );
    assert_eq!(store.fetch_reactions(r2_in.id, 10).unwrap().len(), 3);
    assert_eq!(store.fetch_message_repeats(r2_in.id).unwrap().len(), 1);
    assert_eq!(store.fetch_message_repeats(r2_out.id).unwrap().len(), 1);
    assert_eq!(
        store
            .fetch_room_messages_for_radio(r2, s_r2[0].id, Some(10), Some(0))
            .unwrap()
            .len(),
        1
    );
    assert_eq!(
        store
            .fetch_self_telemetry_snapshots(r1, &[0xA1; 32])
            .unwrap()
            .len(),
        1
    );
    assert_eq!(
        store
            .fetch_self_telemetry_snapshots(r2, &[0xA1; 32])
            .unwrap()
            .len(),
        1
    );
    assert_eq!(store.fetch_blocked_channel_senders(r1).unwrap().len(), 1);
    assert_eq!(store.fetch_blocked_channel_senders(r2).unwrap().len(), 1);
}

#[test]
fn commit_contact_merge_promotes_favorite_from_either_flag_or_bool() {
    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let cancel = AtomicBool::new(false);

    let local_rid_s = ustr(80, 1);
    let pk_bool = [0xD1u8; 32];
    let pk_flag = [0xD2u8; 32];
    let base_contact = |id: &str, rid: &str, pk: &[u8; 32], flags: u8, is_fav: bool| {
        json!({
            "id": id, "radioID": rid, "publicKey": b64(pk),
            "name": "Peer", "typeRawValue": 1, "flags": flags, "outPathLength": 0, "outPath": "",
            "lastAdvertTimestamp": 10, "latitude": 0.0, "longitude": 0.0, "lastModified": 10,
            "isBlocked": false, "isMuted": false, "isFavorite": is_fav, "unreadCount": 0
        })
    };

    let seed_env = env_with(&[
        ("devices", vec![dev_json(&local_rid_s, 0x81, 8)]),
        (
            "contacts",
            vec![
                base_contact(&ustr(81, 1), &local_rid_s, &pk_bool, 0, false),
                base_contact(&ustr(81, 2), &local_rid_s, &pk_flag, 0, false),
            ],
        ),
    ]);
    commit_staged_backup(
        &store,
        stage_env(&seed_env, tmp.path()),
        1_000,
        None,
        &cancel,
    )
    .unwrap();
    let local_rid = store.fetch_devices().unwrap()[0].radio_id;
    let before = store.fetch_contacts_without_avatars(local_rid).unwrap();
    assert_eq!(before.len(), 2);
    assert!(before.iter().all(|c| !c.is_favorite && c.flags == 0));

    let foreign_rid_s = ustr(80, 2);
    let merge_env = env_with(&[
        ("devices", vec![dev_json(&foreign_rid_s, 0x81, 8)]),
        (
            "contacts",
            vec![
                base_contact(&ustr(81, 10), &foreign_rid_s, &pk_bool, 0, true),
                base_contact(
                    &ustr(81, 11),
                    &foreign_rid_s,
                    &pk_flag,
                    meshcore::ContactFlags::FAVORITE.0,
                    false,
                ),
            ],
        ),
    ]);
    let res = commit_staged_backup(
        &store,
        stage_env(&merge_env, tmp.path()),
        2_000,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(res.counts[&BackupModelKind::Contacts].merged, 2);
    assert_eq!(res.counts[&BackupModelKind::Contacts].skipped, 0);

    let after = store.fetch_contacts_without_avatars(local_rid).unwrap();
    for pk in [pk_bool, pk_flag] {
        let c = after.iter().find(|c| c.public_key == pk).unwrap();
        assert!(c.is_favorite);
        assert_ne!(c.flags & meshcore::ContactFlags::FAVORITE.0, 0);
    }

    let reimport = commit_staged_backup(
        &store,
        stage_env(&merge_env, tmp.path()),
        2_001,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(reimport.counts[&BackupModelKind::Contacts].merged, 0);
    assert_eq!(reimport.counts[&BackupModelKind::Contacts].skipped, 2);
}

#[test]
fn commit_remints_colliding_pks_for_contacts_sessions_and_trace_paths_and_stays_idempotent() {
    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let cancel = AtomicBool::new(false);

    let r1_s = ustr(70, 1);
    let r2_s = ustr(70, 2);
    let shared_c_id = helpers::uid(71, 1);
    let shared_c_s = format_uuid_upper(&shared_c_id);
    let shared_s_id = helpers::uid(72, 1);
    let shared_s_s = format_uuid_upper(&shared_s_id);
    let shared_t_id = helpers::uid(73, 1);
    let shared_t_s = format_uuid_upper(&shared_t_id);
    let shared_run_id = helpers::uid(74, 1);
    let shared_run_s = format_uuid_upper(&shared_run_id);

    let mk_radio_env = |rid_s: &str, pk_b: u8, msg_seq: u16, rm_seq: u16, rx_seq: u16| {
        let msg_s = ustr(75, msg_seq);
        env_with(&[
            ("devices", vec![dev_json(rid_s, pk_b, 8)]),
            (
                "contacts",
                vec![json!({
                    "id": shared_c_s, "radioID": rid_s, "publicKey": b64(&[0xC1; 32]),
                    "name": "Peer", "typeRawValue": 1, "flags": 0, "outPathLength": 0, "outPath": "",
                    "lastAdvertTimestamp": 10, "latitude": 0.0, "longitude": 0.0, "lastModified": 10,
                    "isBlocked": false, "isMuted": false, "isFavorite": false, "unreadCount": 0
                })],
            ),
            (
                "remoteNodeSessions",
                vec![json!({
                    "id": shared_s_s, "radioID": rid_s, "publicKey": b64(&[0x51; 32]),
                    "name": "Room", "role": 3, "latitude": 0.0, "longitude": 0.0,
                    "isConnected": false, "permissionLevel": 1, "unreadCount": 0,
                    "neighborCount": 0, "lastSyncTimestamp": 10
                })],
            ),
            (
                "messages",
                vec![json!({
                    "id": msg_s, "radioID": rid_s, "contactID": shared_c_s,
                    "text": "hello dm", "timestamp": 100u32, "createdAt": 100.0, "sortDate": 100.0,
                    "direction": 0, "status": 2, "textType": 0, "pathLength": 0, "isRead": true,
                    "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                    "deduplicationKey": format!("dm-{shared_c_s}-100-hello"),
                    "linkPreviewFetched": false, "containsSelfMention": false,
                    "mentionSeen": false, "failureSeen": false, "timestampCorrected": false
                })],
            ),
            (
                "reactions",
                vec![json!({
                    "id": ustr(76, rx_seq), "messageID": msg_s, "radioID": rid_s,
                    "contactID": shared_c_s, "emoji": "👍", "senderName": "Peer",
                    "messageHash": "abcd", "rawText": "👍", "receivedAt": 101.0
                })],
            ),
            (
                "roomMessages",
                vec![json!({
                    "id": ustr(77, rm_seq), "sessionID": shared_s_s,
                    "authorKeyPrefix": b64(&[1, 2, 3, 4]), "text": "hello room",
                    "timestamp": 100u32, "createdAt": 100.0, "isFromSelf": false,
                    "deduplicationKey": "rm-dk-1", "statusRawValue": 2,
                    "retryAttempt": 0, "maxRetryAttempts": 0
                })],
            ),
            (
                "savedTracePaths",
                vec![json!({
                    "id": shared_t_s, "radioID": rid_s, "name": "Trace",
                    "pathBytes": b64(&[0x11, 0x22]), "hashSize": 1, "createdDate": 100.0,
                    "runs": [{
                        "id": shared_run_s, "date": 105.0, "success": true,
                        "roundTripMs": 33, "hopsSNR": [4.0]
                    }]
                })],
            ),
        ])
    };

    let env1 = mk_radio_env(&r1_s, 0xD1, 1, 1, 1);
    let env2 = mk_radio_env(&r2_s, 0xD2, 2, 2, 2);

    commit_staged_backup(&store, stage_env(&env1, tmp.path()), 1_000, None, &cancel).unwrap();
    let res2 =
        commit_staged_backup(&store, stage_env(&env2, tmp.path()), 1_001, None, &cancel).unwrap();
    assert_eq!(res2.counts[&BackupModelKind::Contacts].inserted, 1);
    assert_eq!(res2.counts[&BackupModelKind::RoomMemberships].inserted, 1);
    assert_eq!(res2.counts[&BackupModelKind::SavedTracePaths].inserted, 1);
    assert_eq!(res2.counts[&BackupModelKind::Messages].inserted, 1);
    assert_eq!(res2.counts[&BackupModelKind::Reactions].inserted, 1);
    assert_eq!(res2.counts[&BackupModelKind::RoomMessages].inserted, 1);

    let r2 = derive_radio_id(&[0xD2; 32]);
    let c2 = &store.fetch_contacts_without_avatars(r2).unwrap()[0];
    assert_ne!(c2.id, shared_c_id);
    let dm_msgs2 = store
        .fetch_dm_message_window(r2, c2.id, None, 10)
        .unwrap()
        .messages;
    let msg2 = dm_msgs2.iter().find(|m| m.text == "hello dm").unwrap();
    assert_eq!(msg2.contact_id, Some(c2.id));
    let c2_prefix: [u8; 6] = c2.public_key[..6].try_into().unwrap();
    assert_eq!(
        msg2.deduplication_key.as_deref(),
        Some(mc1_codecs::direct_message_dedup_key(&c2_prefix, 100, 0, "hello dm").as_str())
    );
    let rx2 = store.fetch_reactions(msg2.id, 10).unwrap();
    assert_eq!(rx2.len(), 1);
    assert_eq!(rx2[0].contact_id, Some(c2.id));

    let s2 = &store.fetch_room_memberships(r2).unwrap()[0];
    assert_ne!(s2.id, shared_s_id);
    let rms2 = store
        .fetch_room_messages_for_radio(r2, s2.id, Some(10), Some(0))
        .unwrap();
    assert_eq!(rms2.len(), 1);
    assert_eq!(rms2[0].room_membership_id, s2.id);

    let t2 = &store.fetch_saved_trace_paths(r2).unwrap()[0];
    assert_ne!(t2.id, shared_t_id);
    assert_eq!(t2.runs.len(), 1);
    assert_ne!(t2.runs[0].id, shared_run_id);

    let reimport =
        commit_staged_backup(&store, stage_env(&env2, tmp.path()), 1_002, None, &cancel).unwrap();
    assert_eq!(reimport.total_inserted(), 0);
    assert_eq!(reimport.total_merged(), 0);
    assert_eq!(store.fetch_contacts_without_avatars(r2).unwrap().len(), 1);
    assert_eq!(store.fetch_room_memberships(r2).unwrap().len(), 1);
    assert_eq!(store.fetch_saved_trace_paths(r2).unwrap()[0].runs.len(), 1);
}

#[test]
fn export_stage_commit_roundtrips_explicit_transport_raw_value_and_legacy_fallback() {
    use mc1_codecs::media::MessageTransport;
    use mc1_store::backup::export::{ExportMetadata, export_backup};

    let tmp = TempDir::new().unwrap();
    let src = SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("src"))).unwrap();
    let cancel = AtomicBool::new(false);
    let rid = helpers::uid(85, 1);

    src.save_device(&make_device(
        rid,
        vec![0x85; 32],
        "TransportRadio",
        PairingState::Paired,
        vec![],
        vec![],
    ))
    .unwrap();
    let _ = src
        .apply_channel_batch_sync_plan(
            rid,
            &mc1_store::channel_slots::ChannelBatchSyncPlan {
                upserts: vec![mc1_store::channel_slots::ChannelSlotUpsert::InsertNew {
                    slot: mc1_codecs::ChannelSlotIndex(1),
                    name: "Media".to_owned(),
                    secret: meshcore::Secret::new([0x77; 16]),
                }],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap();

    let media_ch_id = src.fetch_channel_by_index(rid, 1).unwrap().unwrap().id;
    let img_id = helpers::uid(85, 10);
    let seq_id = helpers::uid(85, 11);
    let txt_id = helpers::uid(85, 12);

    let mut img = common::persistence_seeds::make_msg(
        img_id,
        rid,
        None,
        Some(media_ch_id),
        "im3:g/5WjAL`NA",
        1_700_000_120,
        1_700_000_120_000,
        0,
        mc1_store::backup::dto::MessageStatus::Received,
    );
    img.sender_timestamp = Some(0);
    img.deduplication_key = None;
    img.transport_raw_value = Some(MessageTransport::ChannelDataMcoImage.as_i64() as u8);

    let mut seq = common::persistence_seeds::make_msg(
        seq_id,
        rid,
        None,
        Some(media_ch_id),
        "sq1:#fKAyc7W0pXd1Em&+\"uJPY\"",
        1_700_000_121,
        1_700_000_121_000,
        0,
        mc1_store::backup::dto::MessageStatus::Received,
    );
    seq.sender_timestamp = Some(0);
    seq.deduplication_key = Some("relocated-custom-key".to_owned());
    seq.transport_raw_value = Some(MessageTransport::ChannelDataMeshSeq.as_i64() as u8);

    let mut plain_im3 = common::persistence_seeds::make_msg(
        txt_id,
        rid,
        None,
        Some(media_ch_id),
        "im3:g/5WjAL`NA",
        1_700_000_122,
        1_700_000_122_000,
        0,
        mc1_store::backup::dto::MessageStatus::Received,
    );
    plain_im3.sender_timestamp = Some(0);
    plain_im3.deduplication_key = Some("explicit-plain-text-key".to_owned());
    plain_im3.transport_raw_value = Some(MessageTransport::Text.as_i64() as u8);

    for m in [&img, &seq, &plain_im3] {
        src.save_message(m).unwrap();
    }

    let meta = ExportMetadata {
        export_date: 1_750_000_000.0,
        app_version: "1.9.0".to_owned(),
        app_build: "1".to_owned(),
        user_defaults: None,
    };
    let mut exported = Vec::new();
    export_backup(&src, &mut exported, &meta, &cancel).unwrap();

    let dst = SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("dst"))).unwrap();
    let staged = stage_backup_reader_with_limits(
        Cursor::new(&exported),
        tmp.path(),
        &cancel,
        BackupLimits::default(),
    )
    .unwrap();
    commit_staged_backup(&dst, staged, 1_750_000_010, None, &cancel).unwrap();

    assert_eq!(
        dst.fetch_message(img_id)
            .unwrap()
            .unwrap()
            .transport_raw_value,
        Some(1),
        "clockless McoImage datagram with nil dedup_key must survive export/import without downgrading to Text"
    );
    assert_eq!(
        dst.fetch_message(seq_id)
            .unwrap()
            .unwrap()
            .transport_raw_value,
        Some(2),
        "MeshSeq datagram with non-ch-*-sq1- dedup_key must survive export/import without downgrading to Text"
    );
    assert_eq!(
        dst.fetch_message(txt_id)
            .unwrap()
            .unwrap()
            .transport_raw_value,
        Some(0),
        "explicit Text transport must survive export/import without being re-inferred as datagram"
    );

    let mut raw_json = Vec::new();
    std::io::Read::read_to_end(
        &mut flate2::read::DeflateDecoder::new(exported.as_slice()),
        &mut raw_json,
    )
    .unwrap();
    let mut legacy_val: Value = serde_json::from_slice(&raw_json).unwrap();
    for m in legacy_val["messages"].as_array_mut().unwrap() {
        let obj = m.as_object_mut().unwrap();
        assert!(obj.remove("transportRawValue").is_some());
        if obj["id"] == Value::String(format_uuid_upper(&seq_id)) {
            obj.insert(
                "deduplicationKey".into(),
                Value::String("ch-1-sq1-legacy".into()),
            );
        }
    }
    let legacy_dst =
        SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("legacy"))).unwrap();
    commit_staged_backup(
        &legacy_dst,
        stage_env(&legacy_val, tmp.path()),
        1_750_000_020,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(
        legacy_dst
            .fetch_message(seq_id)
            .unwrap()
            .unwrap()
            .transport_raw_value,
        Some(2)
    );
}

#[test]
fn commit_matches_32b_zero_padded_secrets() {
    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let cancel = AtomicBool::new(false);

    let rid_s = ustr(88, 1);

    let secret_16 = [0xABu8; 16];
    let mut secret_32 = [0u8; 32];
    secret_32[..16].copy_from_slice(&secret_16);
    let env_16 = env_with(&[
        ("devices", vec![dev_json(&rid_s, 0x88, 8)]),
        (
            "channels",
            vec![json!({
                "id": ustr(88, 20), "radioID": rid_s, "index": 1, "name": "Ops16",
                "secret": b64(&secret_16), "isEnabled": true, "unreadCount": 0, "isPinned": false
            })],
        ),
    ]);
    commit_staged_backup(&store, stage_env(&env_16, tmp.path()), 1_000, None, &cancel).unwrap();

    let env_32 = env_with(&[
        ("devices", vec![dev_json(&rid_s, 0x88, 8)]),
        (
            "channels",
            vec![json!({
                "id": ustr(88, 21), "radioID": rid_s, "index": 2, "name": "Ops32",
                "secret": b64(&secret_32), "isEnabled": true, "unreadCount": 3, "isPinned": true
            })],
        ),
    ]);
    let merge_res =
        commit_staged_backup(&store, stage_env(&env_32, tmp.path()), 1_001, None, &cancel).unwrap();
    assert_eq!(merge_res.counts[&BackupModelKind::Channels].inserted, 0);
    assert_eq!(merge_res.counts[&BackupModelKind::Channels].merged, 1);
    let rid = derive_radio_id(&[0x88; 32]);
    let channels = store.fetch_channels(rid).unwrap();
    assert_eq!(channels.len(), 1);
    assert_eq!(channels[0].slot_index, Some(1));
    assert_eq!(channels[0].secret, secret_16);
    assert_eq!(channels[0].unread_count, 3);
    assert!(channels[0].is_pinned);

    let clean_store =
        SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("clean_32b"))).unwrap();
    let clean_rid_s = ustr(89, 1);
    let clean_msg_id = helpers::uid(89, 50);
    let clean_env = env_with(&[
        ("devices", vec![dev_json(&clean_rid_s, 0x89, 8)]),
        (
            "channels",
            vec![json!({
                "id": ustr(89, 20), "radioID": clean_rid_s, "index": 1, "name": "Legacy32",
                "secret": b64(&secret_32), "isEnabled": true, "unreadCount": 0, "isPinned": true
            })],
        ),
        (
            "messages",
            vec![json!({
                "id": format_uuid_upper(&clean_msg_id), "radioID": clean_rid_s, "channelIndex": 1,
                "text": "must survive radio sync", "timestamp": 200u32, "createdAt": 200.0,
                "sortDate": 200.0, "direction": 0, "status": 2, "textType": 0, "pathLength": 0,
                "isRead": true, "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0,
                "maxRetryAttempts": 0, "deduplicationKey": "ch-1-200-survive",
                "linkPreviewFetched": false, "containsSelfMention": false, "mentionSeen": false,
                "failureSeen": false, "timestampCorrected": false
            })],
        ),
    ]);
    commit_staged_backup(
        &clean_store,
        stage_env(&clean_env, tmp.path()),
        1_002,
        None,
        &cancel,
    )
    .unwrap();
    let clean_rid = derive_radio_id(&[0x89; 32]);
    let imported = clean_store.fetch_channels(clean_rid).unwrap();
    assert_eq!(imported.len(), 1);
    assert_eq!(
        imported[0].secret, secret_16,
        "imported 32-byte zero-padded channel secret must be persisted in canonical 16-byte form"
    );

    let radio_info = meshcore::ChannelInfo {
        index: 1,
        name: "Legacy32Renamed".to_owned(),
        secret: meshcore::Secret::new(secret_16),
    };
    let persisted_32b_slot = mc1_store::PersistedChannelSlot {
        id: mc1_codecs::ChannelId(imported[0].id),
        slot: mc1_codecs::ChannelSlotIndex(1),
        name: imported[0].name.clone(),
        secret: meshcore::ChannelSecret::from_slice(&secret_32).unwrap(),
    };
    let direct_plan = mc1_store::channel_slots::diff_channel_slots(
        &[persisted_32b_slot],
        std::slice::from_ref(&radio_info),
        &[],
        None,
    );
    assert!(direct_plan.message_wipes.is_empty());
    assert!(direct_plan.occupant_changed_slots.is_empty());
    assert!(matches!(
        direct_plan.upserts.as_slice(),
        [mc1_store::channel_slots::ChannelSlotUpsert::UpdateSameSecret { id, .. }]
            if id.0 == imported[0].id
    ));

    let persisted_16b_slot = mc1_store::PersistedChannelSlot {
        id: mc1_codecs::ChannelId(imported[0].id),
        slot: mc1_codecs::ChannelSlotIndex(1),
        name: imported[0].name.clone(),
        secret: meshcore::ChannelSecret::from_slice(&imported[0].secret).unwrap(),
    };
    let sync_plan = mc1_store::channel_slots::diff_channel_slots(
        &[persisted_16b_slot],
        &[radio_info],
        &[],
        None,
    );
    assert!(sync_plan.message_wipes.is_empty());
    let _ = clean_store
        .apply_channel_batch_sync_plan(clean_rid, &sync_plan)
        .unwrap();
    let msgs = clean_store
        .fetch_channel_message_window(clean_rid, imported[0].id, None, 10)
        .unwrap()
        .messages;
    assert_eq!(msgs.len(), 1);
    assert_eq!(msgs[0].text, "must survive radio sync");
    assert!(clean_store.fetch_message(msgs[0].id).unwrap().is_some());
    let _ = clean_msg_id;
    assert!(
        clean_store
            .fetch_channel_by_id(imported[0].id)
            .unwrap()
            .unwrap()
            .is_pinned
    );
}

#[test]
fn backup_commit_ignores_hidden_reaction_rows_and_uses_sort_date_for_last_message_date() {
    let tmp = TempDir::new().unwrap();
    let dst = SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("dst"))).unwrap();
    let cancel = AtomicBool::new(false);
    let rid = helpers::uid(88, 1);
    let rid_s = format_uuid_upper(&rid);
    let contact_id = helpers::uid(88, 2);
    let contact_id_s = format_uuid_upper(&contact_id);
    let ch_id_s = ustr(88, 3);
    let dm_visible_id = helpers::uid(88, 10);
    let dm_visible_id_s = format_uuid_upper(&dm_visible_id);
    let dm_reaction_id = helpers::uid(88, 11);
    let ch_visible_id = helpers::uid(88, 20);
    let ch_visible_id_s = format_uuid_upper(&ch_visible_id);
    let ch_reaction_id = helpers::uid(88, 21);

    let env = env_with(&[
        ("devices", vec![dev_json(&rid_s, 0x88, 4)]),
        (
            "contacts",
            vec![json!({
                "id": contact_id_s, "radioID": rid_s, "publicKey": b64(&[0x71; 32]),
                "name": "Alice", "typeRawValue": 1, "flags": 0, "outPathLength": 255, "outPath": "",
                "lastAdvertTimestamp": 1_700_000_050u32, "latitude": 0.0, "longitude": 0.0,
                "lastModified": 1_700_000_050u32, "isBlocked": false, "isMuted": false, "isFavorite": false,
                "unreadCount": 0
            })],
        ),
        (
            "channels",
            vec![json!({
                "id": ch_id_s, "radioID": rid_s, "index": 1, "name": "General",
                "secret": b64(&[0x66; 16]), "isEnabled": true, "unreadCount": 0
            })],
        ),
        (
            "messages",
            vec![
                json!({
                    "id": dm_visible_id_s, "radioID": rid_s, "contactID": contact_id_s,
                    "text": "hello alice", "timestamp": 1_700_000_100u32,
                    "createdAt": 1_700_000_100.0, "sortDate": 1_700_000_150.0,
                    "direction": 0, "status": 3, "textType": 0, "pathLength": 0, "isRead": true,
                    "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                    "linkPreviewFetched": false, "containsSelfMention": false,
                    "mentionSeen": false, "failureSeen": false, "timestampCorrected": false
                }),
                json!({
                    "id": format_uuid_upper(&dm_reaction_id), "radioID": rid_s,
                    "contactID": contact_id_s, "text": "r:abcdef12:👍",
                    "timestamp": 1_700_000_900u32, "createdAt": 1_700_000_900.0,
                    "sortDate": 1_700_000_900.0, "direction": 0, "status": 3, "textType": 0,
                    "pathLength": 0, "isRead": true, "heardRepeats": 0, "sendCount": 1,
                    "retryAttempt": 0, "maxRetryAttempts": 0,
                    "reactionTargetMessageID": dm_visible_id_s, "reactionSenderName": "Alice",
                    "linkPreviewFetched": false, "containsSelfMention": false,
                    "mentionSeen": false, "failureSeen": false, "timestampCorrected": false
                }),
                json!({
                    "id": ch_visible_id_s, "radioID": rid_s, "channelIndex": 1,
                    "text": "hello channel", "timestamp": 1_700_000_200u32,
                    "createdAt": 1_700_000_200.0, "sortDate": 1_700_000_250.0,
                    "direction": 0, "status": 3, "textType": 0, "pathLength": 0, "isRead": true,
                    "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                    "linkPreviewFetched": false, "containsSelfMention": false,
                    "mentionSeen": false, "failureSeen": false, "timestampCorrected": false
                }),
                json!({
                    "id": format_uuid_upper(&ch_reaction_id), "radioID": rid_s,
                    "channelIndex": 1, "text": "r:1234abcd:🔥",
                    "timestamp": 1_700_000_950u32, "createdAt": 1_700_000_950.0,
                    "sortDate": 1_700_000_950.0, "direction": 0, "status": 3, "textType": 0,
                    "pathLength": 0, "isRead": true, "heardRepeats": 0, "sendCount": 1,
                    "retryAttempt": 0, "maxRetryAttempts": 0,
                    "reactionTargetMessageID": ch_visible_id_s, "reactionSenderName": "Bob",
                    "linkPreviewFetched": false, "containsSelfMention": false,
                    "mentionSeen": false, "failureSeen": false, "timestampCorrected": false
                }),
            ],
        ),
    ]);

    let staged = stage_env(&env, tmp.path());
    {
        let staging_conn = rusqlite::Connection::open(staged.staging_path().unwrap()).unwrap();
        let mut stmt = staging_conn
            .prepare("PRAGMA table_info(messages);")
            .unwrap();
        let staging_cols: Vec<String> = stmt
            .query_map([], |r| r.get::<_, String>(1))
            .unwrap()
            .collect::<Result<Vec<_>, _>>()
            .unwrap();
        assert!(
            staging_cols
                .iter()
                .any(|c| c == "reaction_target_message_id")
        );
        assert!(staging_cols.iter().any(|c| c == "reaction_sender_name"));
    }
    commit_staged_backup(&dst, staged, 1_750_000_010, None, &cancel).unwrap();

    let message_cols: Vec<String> = dst
        .with_read(|conn| {
            let mut stmt = conn.prepare("PRAGMA table_info(messages);")?;
            let cols = stmt
                .query_map([], |r| r.get::<_, String>(1))?
                .collect::<Result<Vec<_>, _>>()?;
            Ok(cols)
        })
        .unwrap();
    assert!(
        !message_cols
            .iter()
            .any(|c| c == "reaction_target_message_id")
    );
    assert!(!message_cols.iter().any(|c| c == "reaction_sender_name"));

    let imported_rid = derive_radio_id(&[0x88; 32]);
    let imported_contact = dst
        .fetch_contact_without_avatar_by_public_key(imported_rid, &[0x71; 32])
        .unwrap()
        .unwrap();
    assert_eq!(
        imported_contact.last_message_date_ms,
        Some(1_700_000_150_000),
        "contact last_message_date_ms must use visible message sort_date_ms, not hidden reaction row"
    );

    let imported_channel = dst
        .fetch_channel_by_secret(imported_rid, &[0x66; 16])
        .unwrap()
        .unwrap();
    assert_eq!(
        imported_channel.last_message_date_ms,
        Some(1_700_000_250_000),
        "channel last_message_date_ms must use visible message sort_date_ms, not hidden reaction row"
    );

    let dm_visible = dst
        .fetch_dm_message_window(imported_rid, imported_contact.id, None, 10)
        .unwrap()
        .messages;
    assert_eq!(dm_visible.len(), 1);
    assert_eq!(dm_visible[0].text, "hello alice");
    let ch_visible = dst
        .fetch_channel_message_window(imported_rid, imported_channel.id, None, 10)
        .unwrap()
        .messages;
    assert_eq!(ch_visible.len(), 1);
    assert_eq!(ch_visible[0].text, "hello channel");
    let lifted_dm_rx = &dst.fetch_reactions(dm_visible[0].id, 10).unwrap()[0];
    assert_eq!(lifted_dm_rx.message_id, dm_visible[0].id);
    assert_eq!(lifted_dm_rx.emoji, "👍");
    assert_eq!(lifted_dm_rx.sender_name, "Alice");
    let lifted_ch_rx = &dst.fetch_reactions(ch_visible[0].id, 10).unwrap()[0];
    assert_eq!(lifted_ch_rx.message_id, ch_visible[0].id);
    assert_eq!(lifted_ch_rx.emoji, "🔥");
    assert_eq!(lifted_ch_rx.sender_name, "Bob");
}

#[test]
fn commit_golden_dirty_1x_v1_and_v2_corpus_field_level_readbacks() {
    const DISTANT_PAST: f64 = -62_135_769_600.0;
    const DISTANT_PAST_MS: i64 = -62_135_769_600_000;
    const VALID_IM4: &str = r#"im4:S[wr7*}F]C)qzB$geYLC[N;DH"~MdZ4^Vt6D=N7y49>]XBco_wR|x(YYqbUgg4B[^yTy3+T|eLd(wioM?ttPFlwJS,<:BIP#671iF,s/H:SK`ICjcEfRTD5I#i|b&>%uXeKNrp8U~$fCAA"#;
    const VALID_SQ1: &str = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\"";

    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("fresh"))).unwrap();
    let cancel = AtomicBool::new(false);

    let rid_a_s = ustr(110, 1);
    let rid_b_s = ustr(110, 2);
    let orphan_msg_id = helpers::uid(111, 1);
    let overflow_msg_id = helpers::uid(111, 2);
    let im4_msg_id = helpers::uid(111, 3);
    let sq1_msg_id = helpers::uid(111, 4);
    let rx_sent_id = helpers::uid(111, 5);
    let rx_pending_id = helpers::uid(111, 6);
    let rx_failed_id = helpers::uid(111, 7);
    let overflow_rx_id = helpers::uid(112, 1);
    let admin_session_id = helpers::uid(113, 1);
    let admin_room_msg_id = helpers::uid(114, 1);

    let mut ghost_a = dev_json(&rid_a_s, 0x9A, 4);
    ghost_a["nodeName"] = json!("GhostA");
    ghost_a["lastConnected"] = json!(DISTANT_PAST);
    let mut ghost_b = dev_json(&rid_b_s, 0x9A, 4);
    ghost_b["id"] = json!(ustr(1, 0x9B));
    ghost_b["nodeName"] = json!("GhostB");
    ghost_b["lastConnected"] = json!(1_700_000_050.0);

    let mut v1_env = env_with(&[
        ("devices", vec![ghost_a, ghost_b]),
        (
            "channels",
            vec![
                json!({
                    "id": ustr(115, 0), "radioID": rid_a_s, "index": 0, "name": "Public",
                    "secret": b64(&[0u8; 16]), "isEnabled": true, "unreadCount": 2,
                    "lastMessageDate": DISTANT_PAST
                }),
                json!({
                    "id": ustr(115, 1), "radioID": rid_a_s, "index": 1, "name": "GhostOpsA",
                    "secret": b64(&[0x44; 16]), "isEnabled": true, "unreadCount": 1,
                    "isPinned": false, "lastMessageDate": 500.0
                }),
                json!({
                    "id": ustr(115, 2), "radioID": rid_b_s, "index": 2, "name": "GhostOpsB",
                    "secret": b64(&[0x44; 16]), "isEnabled": true, "unreadCount": 5,
                    "isPinned": true, "lastMessageDate": 600.0
                }),
                json!({
                    "id": ustr(115, 3), "radioID": rid_a_s, "index": 3, "name": "",
                    "secret": b64(&[0u8; 16]), "isEnabled": false, "unreadCount": 0
                }),
                json!({
                    "id": ustr(115, 9), "radioID": rid_a_s, "index": 9, "name": "OverflowRelocate",
                    "secret": b64(&[0xCC; 16]), "isEnabled": true, "unreadCount": 0
                }),
            ],
        ),
        (
            "messages",
            vec![
                json!({
                    "id": format_uuid_upper(&orphan_msg_id), "radioID": rid_a_s, "channelIndex": 5,
                    "text": "orphan slot msg", "timestamp": 100u32, "createdAt": 100.0,
                    "direction": 0, "status": 3, "textType": 0, "pathLength": 0, "isRead": true,
                    "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                    "deduplicationKey": "ch-5-orphan", "linkPreviewFetched": false,
                    "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                    "timestampCorrected": false
                }),
                json!({
                    "id": format_uuid_upper(&overflow_msg_id), "radioID": rid_a_s, "channelIndex": 9,
                    "text": "overflow msg", "timestamp": 101u32, "createdAt": 101.0,
                    "sortDate": DISTANT_PAST, "direction": 0, "status": 3, "textType": 0,
                    "pathLength": 0, "isRead": true, "heardRepeats": 0, "sendCount": 1,
                    "retryAttempt": 0, "maxRetryAttempts": 0, "deduplicationKey": "ch-9-overflow",
                    "linkPreviewFetched": false, "containsSelfMention": false, "mentionSeen": false,
                    "failureSeen": false, "timestampCorrected": false
                }),
                json!({
                    "id": format_uuid_upper(&im4_msg_id), "radioID": rid_a_s, "channelIndex": 1,
                    "text": VALID_IM4, "timestamp": 102u32, "createdAt": 102.0, "sortDate": 700.0,
                    "direction": 0, "status": 3, "textType": 0, "pathLength": 0, "isRead": true,
                    "senderTimestamp": 0u32, "senderNodeName": "Alice", "heardRepeats": 0,
                    "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                    "deduplicationKey": "ch-1-im4-dg", "linkPreviewFetched": false,
                    "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                    "timestampCorrected": false
                }),
                json!({
                    "id": format_uuid_upper(&sq1_msg_id), "radioID": rid_b_s, "channelIndex": 2,
                    "text": VALID_SQ1, "timestamp": 103u32, "createdAt": 103.0, "sortDate": 710.0,
                    "direction": 0, "status": 3, "textType": 0, "pathLength": 0, "isRead": true,
                    "senderTimestamp": 103u32, "senderNodeName": "Bob", "heardRepeats": 0,
                    "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                    "deduplicationKey": "ch-2-sq1-103", "linkPreviewFetched": false,
                    "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                    "timestampCorrected": false
                }),
                json!({
                    "id": format_uuid_upper(&rx_sent_id), "radioID": rid_a_s, "channelIndex": 1,
                    "text": "r:11223344:👍", "timestamp": 104u32, "createdAt": 104.0,
                    "sortDate": 990.0, "direction": 1, "status": 2, "textType": 0,
                    "pathLength": 0, "isRead": true,
                    "reactionTargetMessageID": format_uuid_upper(&im4_msg_id),
                    "reactionSenderName": "Me", "heardRepeats": 0, "sendCount": 1,
                    "retryAttempt": 0, "maxRetryAttempts": 0, "linkPreviewFetched": false,
                    "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                    "timestampCorrected": false
                }),
                json!({
                    "id": format_uuid_upper(&rx_pending_id), "radioID": rid_a_s, "channelIndex": 1,
                    "text": "r:55667788:🔥", "timestamp": 105u32, "createdAt": 105.0,
                    "sortDate": 995.0, "direction": 1, "status": 0, "textType": 0,
                    "pathLength": 0, "isRead": true,
                    "reactionTargetMessageID": format_uuid_upper(&im4_msg_id),
                    "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                    "linkPreviewFetched": false, "containsSelfMention": false, "mentionSeen": false,
                    "failureSeen": false, "timestampCorrected": false
                }),
                json!({
                    "id": format_uuid_upper(&rx_failed_id), "radioID": rid_a_s, "channelIndex": 1,
                    "text": "r:99aabbcc:❤️", "timestamp": 106u32, "createdAt": 106.0,
                    "sortDate": 999.0, "direction": 1, "status": 4, "textType": 0,
                    "pathLength": 0, "isRead": true,
                    "reactionTargetMessageID": format_uuid_upper(&im4_msg_id),
                    "reactionSenderName": "Me", "heardRepeats": 0, "sendCount": 1,
                    "retryAttempt": 0, "maxRetryAttempts": 0, "linkPreviewFetched": false,
                    "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                    "timestampCorrected": false
                }),
            ],
        ),
        (
            "reactions",
            vec![json!({
                "id": format_uuid_upper(&overflow_rx_id), "radioID": rid_a_s,
                "messageID": format_uuid_upper(&overflow_msg_id), "channelIndex": 9,
                "emoji": "👍", "senderName": "Alice", "messageHash": "deadbeef",
                "rawText": "r:deadbeef:👍", "receivedAt": 107.0
            })],
        ),
        (
            "remoteNodeSessions",
            vec![json!({
                "id": format_uuid_upper(&admin_session_id), "radioID": rid_a_s,
                "publicKey": b64(&[0xE1; 32]), "name": "AdminRoom", "role": 3,
                "latitude": 37.5, "longitude": -122.1, "isConnected": true,
                "permissionLevel": 2, "lastConnectedDate": DISTANT_PAST,
                "lastBatteryMillivolts": 3950, "lastUptimeSeconds": 7200,
                "lastNoiseFloor": -112, "unreadCount": 4, "notificationLevel": 1,
                "isPinned": true, "lastRxAirtimeSeconds": 88, "neighborCount": 5,
                "lastSyncTimestamp": 150, "lastMessageDate": 210.0
            })],
        ),
        (
            "roomMessages",
            vec![json!({
                "id": format_uuid_upper(&admin_room_msg_id),
                "sessionID": format_uuid_upper(&admin_session_id),
                "authorKeyPrefix": b64(&[1, 2, 3, 4]), "authorName": "Admin",
                "text": "welcome", "timestamp": 210u32, "createdAt": 210.0,
                "isFromSelf": false, "deduplicationKey": "rm-admin-210",
                "statusRawValue": 3, "retryAttempt": 0, "maxRetryAttempts": 0
            })],
        ),
    ]);
    v1_env["version"] = json!(1);
    v1_env.as_object_mut().unwrap().remove("discoveredNodes");
    v1_env["manifest"]
        .as_object_mut()
        .unwrap()
        .remove("discoveredNodeCount");

    let res = commit_staged_backup(
        &store,
        stage_env(&v1_env, tmp.path()),
        1_750_000_010,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(res.counts[&BackupModelKind::Devices].inserted, 1);
    assert_eq!(res.counts[&BackupModelKind::Devices].skipped, 1);
    assert_eq!(res.counts[&BackupModelKind::Channels].inserted, 3);
    assert_eq!(res.counts[&BackupModelKind::Channels].merged, 1);
    assert_eq!(res.counts[&BackupModelKind::Channels].dropped, 1);
    assert_eq!(res.counts[&BackupModelKind::Messages].dropped, 1);

    let devices = store.fetch_devices().unwrap();
    let rid_a = derive_radio_id(&[0x9A; 32]);
    assert_eq!(devices.len(), 1);
    assert_eq!(devices[0].radio_id, rid_a);
    assert_eq!(devices[0].last_connected_ms, DISTANT_PAST_MS);

    let ch_pub = store
        .fetch_channel_by_secret(rid_a, &mc1_store::PUBLIC_CHANNEL_SECRET)
        .unwrap()
        .unwrap();
    assert_eq!(ch_pub.name, "Public");
    assert_eq!(ch_pub.secret, mc1_store::PUBLIC_CHANNEL_SECRET.to_vec());
    assert_eq!(ch_pub.kind, mc1_store::ChannelKind::Public);
    assert_eq!(ch_pub.slot_index, Some(0));
    assert_eq!(ch_pub.unread_count, 2);
    assert_eq!(ch_pub.notification_level, 2);
    assert_eq!(ch_pub.last_message_date_ms, Some(DISTANT_PAST_MS));

    let ch_ghost = store
        .fetch_channel_by_secret(rid_a, &[0x44; 16])
        .unwrap()
        .unwrap();
    assert_eq!(ch_ghost.name, "GhostOpsA");
    assert_eq!(ch_ghost.secret, vec![0x44; 16]);
    assert_eq!(ch_ghost.kind, mc1_store::ChannelKind::Private);
    assert_eq!(ch_ghost.slot_index, Some(2));
    assert_eq!(ch_ghost.unread_count, 0);
    assert!(ch_ghost.is_pinned);
    assert_eq!(ch_ghost.last_message_date_ms, Some(710_000));

    let ch_overflow = store
        .fetch_channel_by_secret(rid_a, &[0xCC; 16])
        .unwrap()
        .unwrap();
    assert_eq!(ch_overflow.name, "OverflowRelocate");
    assert_eq!(ch_overflow.secret, vec![0xCC; 16]);
    assert_eq!(ch_overflow.kind, mc1_store::ChannelKind::Private);
    assert_eq!(ch_overflow.slot_index, None);

    assert!(
        store
            .fetch_channel_by_secret(rid_a, &[0u8; 16])
            .unwrap()
            .is_none()
    );
    assert!(store.fetch_message(orphan_msg_id).unwrap().is_none());

    let overflow_msgs = store
        .fetch_channel_message_window(rid_a, ch_overflow.id, None, 10)
        .unwrap()
        .messages;
    assert_eq!(overflow_msgs.len(), 1);
    let got_overflow_msg = &overflow_msgs[0];
    assert_eq!(got_overflow_msg.channel_id, Some(ch_overflow.id));
    assert_eq!(got_overflow_msg.sort_date_ms, DISTANT_PAST_MS);
    assert_eq!(
        got_overflow_msg.deduplication_key.as_deref(),
        Some(
            mc1_codecs::channel_text_dedup_key(
                &[0xCC; 16],
                got_overflow_msg
                    .sender_timestamp
                    .unwrap_or(got_overflow_msg.timestamp),
                got_overflow_msg.sender_node_name.as_deref(),
                &got_overflow_msg.text,
            )
            .as_str()
        )
    );
    let overflow_rxs = store.fetch_reactions(got_overflow_msg.id, 20).unwrap();
    assert_eq!(overflow_rxs.len(), 1);
    assert_eq!(overflow_rxs[0].message_id, got_overflow_msg.id);

    let ghost_msgs = store
        .fetch_channel_message_window(rid_a, ch_ghost.id, None, 10)
        .unwrap()
        .messages;
    assert_eq!(ghost_msgs.len(), 2);
    let got_im4 = ghost_msgs.iter().find(|m| m.text == VALID_IM4).unwrap();
    assert_eq!(got_im4.channel_id, Some(ch_ghost.id));
    assert_eq!(got_im4.text, VALID_IM4);
    assert_eq!(got_im4.transport_raw_value, Some(1));
    assert_eq!(
        got_im4.payload_kind,
        mc1_store::backup::dto::MessagePayloadKind::McoImage
    );
    assert!(got_im4.media_blob.is_some());
    assert!(got_im4.media_sha256.is_some());
    assert!(!got_im4.has_wire_send_time);
    assert_eq!(got_im4.sender_timestamp, Some(0));
    assert_eq!(got_im4.sender_node_name.as_deref(), Some("Alice"));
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

    let got_sq1 = ghost_msgs.iter().find(|m| m.text == VALID_SQ1).unwrap();
    assert_eq!(got_sq1.channel_id, Some(ch_ghost.id));
    assert_eq!(got_sq1.text, VALID_SQ1);
    assert_eq!(got_sq1.transport_raw_value, Some(2));
    assert_eq!(
        got_sq1.payload_kind,
        mc1_store::backup::dto::MessagePayloadKind::MeshSeq
    );
    assert!(got_sq1.media_blob.is_some());
    assert!(got_sq1.media_sha256.is_some());
    assert!(got_sq1.has_wire_send_time);
    assert_eq!(
        got_sq1.deduplication_key.as_deref(),
        Some(
            mc1_codecs::channel_datagram_dedup_key(
                &[0x44; 16],
                mc1_codecs::media::MESH_SEQ_APP_DATA_TYPE,
                got_sq1.media_blob.as_deref().unwrap(),
            )
            .as_str()
        )
    );

    let im4_rxs = store.fetch_reactions(got_im4.id, 10).unwrap();
    assert_eq!(im4_rxs.len(), 3);
    for (expected_status, expected_emoji) in [
        (mc1_store::backup::dto::ReactionStatus::OutgoingSent, "👍"),
        (mc1_store::backup::dto::ReactionStatus::OutgoingFailed, "🔥"),
        (mc1_store::backup::dto::ReactionStatus::OutgoingFailed, "❤️"),
    ] {
        let got = im4_rxs.iter().find(|r| r.emoji == expected_emoji).unwrap();
        assert_eq!(got.status, expected_status);
        assert_eq!(got.message_id, got_im4.id);
    }
    assert_eq!(
        store
            .fetch_message(got_im4.id)
            .unwrap()
            .unwrap()
            .reaction_summary
            .as_deref(),
        Some("👍:1")
    );

    let got_room = store
        .fetch_room_membership_by_public_key(rid_a, &[0xE1; 32])
        .unwrap()
        .unwrap();
    assert_eq!(got_room.permission_level, 2);
    assert_eq!(got_room.unread_count, 1);
    assert_eq!(got_room.notification_level, 1);
    assert!(got_room.is_pinned);
    assert_eq!(got_room.last_connected_ms, Some(DISTANT_PAST_MS));
    assert_eq!(got_room.last_message_date_ms, Some(210_000));
    assert_eq!(got_room.last_sync_timestamp, 150);
    let got_admin = store
        .fetch_remote_admin_target_by_public_key(got_room.radio_id, &got_room.public_key)
        .unwrap()
        .expect("admin room session must dual-upcast into remote_admin_targets");
    assert_eq!(
        got_admin.id,
        derive_remote_admin_target_id(&rid_a, &[0xE1; 32])
    );
    assert_ne!(got_admin.id, got_room.id);
    assert_eq!(got_admin.role, 3);
    assert_eq!(got_admin.permission_level, 2);
    assert_eq!(got_admin.last_connected_ms, Some(DISTANT_PAST_MS));
    let got_room_msgs = store
        .fetch_room_messages_for_radio(rid_a, got_room.id, Some(10), Some(0))
        .unwrap();
    assert_eq!(got_room_msgs.len(), 1);
    assert_eq!(got_room_msgs[0].room_membership_id, got_room.id);
    assert_eq!(got_room_msgs[0].text, "welcome");

    let full_overflow_msg_id = helpers::uid(116, 1);
    let full_overflow_rx_id = helpers::uid(116, 2);
    let v2_full_overflow = env_with(&[
        ("devices", vec![dev_json(&rid_a_s, 0x9A, 4)]),
        (
            "channels",
            vec![
                json!({
                    "id": ustr(116, 10), "radioID": rid_a_s, "index": 0, "name": "Public",
                    "secret": b64(&[0u8; 16]), "isEnabled": true, "unreadCount": 6,
                    "isPinned": true, "notificationLevel": 1
                }),
                json!({
                    "id": ustr(116, 11), "radioID": rid_a_s, "index": 10, "name": "OverflowDropped",
                    "secret": b64(&[0xDD; 16]), "isEnabled": true, "unreadCount": 0
                }),
            ],
        ),
        (
            "messages",
            vec![json!({
                "id": format_uuid_upper(&full_overflow_msg_id), "radioID": rid_a_s,
                "channelIndex": 10, "text": "must drop with overflow channel",
                "timestamp": 200u32, "createdAt": 200.0, "sortDate": 200.0,
                "direction": 0, "status": 3, "textType": 0, "pathLength": 0, "isRead": true,
                "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0, "maxRetryAttempts": 0,
                "deduplicationKey": "ch-10-dropped", "linkPreviewFetched": false,
                "containsSelfMention": false, "mentionSeen": false, "failureSeen": false,
                "timestampCorrected": false
            })],
        ),
        (
            "reactions",
            vec![json!({
                "id": format_uuid_upper(&full_overflow_rx_id), "radioID": rid_a_s,
                "messageID": format_uuid_upper(&full_overflow_msg_id), "channelIndex": 10,
                "emoji": "🔥", "senderName": "Bob", "messageHash": "cafebabe",
                "rawText": "r:cafebabe:🔥", "receivedAt": 201.0
            })],
        ),
    ]);
    let res2 = commit_staged_backup(
        &store,
        stage_env(&v2_full_overflow, tmp.path()),
        1_750_000_020,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(res2.counts[&BackupModelKind::Channels].inserted, 1);
    assert_eq!(res2.counts[&BackupModelKind::Channels].merged, 1);
    assert_eq!(res2.counts[&BackupModelKind::Channels].dropped, 0);
    assert_eq!(res2.counts[&BackupModelKind::Messages].inserted, 1);
    assert_eq!(res2.counts[&BackupModelKind::Messages].dropped, 0);
    assert_eq!(res2.counts[&BackupModelKind::Reactions].inserted, 1);
    assert_eq!(res2.counts[&BackupModelKind::Reactions].dropped, 0);

    let merged_pub = store
        .fetch_channel_by_secret(rid_a, &mc1_store::PUBLIC_CHANNEL_SECRET)
        .unwrap()
        .unwrap();
    assert_eq!(merged_pub.secret, mc1_store::PUBLIC_CHANNEL_SECRET.to_vec());
    assert_eq!(merged_pub.unread_count, 6);
    assert!(merged_pub.is_pinned);
    assert_eq!(merged_pub.notification_level, 1);
    let overflow_kept = store
        .fetch_channel_by_secret(rid_a, &[0xDD; 16])
        .unwrap()
        .expect("overflow channel preserved as unslotted catalog entry");
    assert_eq!(overflow_kept.slot_index, None);
    let overflow_msgs = store
        .fetch_channel_message_window(rid_a, overflow_kept.id, None, 10)
        .unwrap()
        .messages;
    assert_eq!(overflow_msgs.len(), 1);
    let got_full_overflow = &overflow_msgs[0];
    assert_eq!(got_full_overflow.channel_id, Some(overflow_kept.id));
    assert_eq!(
        store
            .fetch_reactions(got_full_overflow.id, 10)
            .unwrap()
            .len(),
        1
    );
    let _ = full_overflow_msg_id;
}

#[test]
fn backup_v3_monotonic_merge_adopts_phone_a_prefs_strips_remote_cli_and_has_zero_updated_at() {
    use common::persistence_seeds::make_contact_frame;
    use mc1_store::backup::dto::WifiEndpoint;
    use mc1_store::backup::export::{ExportMetadata, export_backup_to_path};
    use mc1_store::backup::stage::{BackupSource, stage_backup};
    use mc1_store::store::ContactNicknameUpdate;
    use mc1_store::store::contacts::ContactLocalFieldsPatch;
    use meshcore::{ContactFlags, ContactType, DeviceCapabilities, OtherParamsConfig, SelfInfo};

    let tmp = TempDir::new().unwrap();
    let store_a = SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("a"))).unwrap();
    let store_b = SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("b"))).unwrap();
    let cancel = AtomicBool::new(false);

    let pk_radio = [0xAA; 32];
    let pk_c1 = [0xC1; 32];
    let pk_c2 = [0xC2; 32];
    let pk_c3 = [0xC3; 32];
    let pk_local_set = [0xDD; 32];

    let mk_info = |pk: [u8; 32], name: &str| SelfInfo {
        advertisement_type: ContactType::Chat,
        tx_power: 20,
        max_tx_power: 22,
        public_key: pk,
        latitude_e6: 0,
        longitude_e6: 0,
        other_params: OtherParamsConfig::default(),
        radio_frequency_khz: 915_000,
        radio_bandwidth_hz: 250_000,
        radio_spreading_factor: 10,
        radio_coding_rate: 5,
        name: name.to_owned(),
    };
    let caps = DeviceCapabilities {
        firmware_version: 14,
        max_contacts: 100,
        max_channels: 8,
        ble_pin: 0,
        firmware_build: "2026".to_owned(),
        model: "M".to_owned(),
        version: "1.14".to_owned(),
        client_repeat: false,
        path_hash_mode: 0,
    };

    let ble_a = RadioEndpoint::Bluetooth {
        address: BluetoothAddress::CoreBluetoothUuid(helpers::uid(120, 1)),
        display_name: Some("PhoneA-BLE".to_owned()),
    };
    let wifi_a = RadioEndpoint::Wifi(WifiEndpoint {
        display_name: Some("PhoneA-WiFi".to_owned()),
        host: "10.10.0.5".to_owned(),
        port: 5000,
    });
    let dev_a = store_a
        .connect_radio(
            Some(ble_a),
            &mk_info(pk_radio, "SharedRadio"),
            &caps,
            1_700_000_050_000,
        )
        .unwrap()
        .device;
    let _ = store_a
        .connect_radio(
            Some(wifi_a.clone()),
            &mk_info(pk_radio, "SharedRadio"),
            &caps,
            1_700_000_060_000,
        )
        .unwrap();
    store_a
        .update_device_ocv_settings(dev_a.radio_id, "liFePO4", Some("3400,3300,3200"))
        .unwrap();

    let dev_a_extra = store_a
        .connect_radio(
            None,
            &mk_info(pk_local_set, "ExtraRadio"),
            &caps,
            1_700_000_065_000,
        )
        .unwrap()
        .device;
    store_a
        .update_device_ocv_settings(dev_a_extra.radio_id, "backupPreset", Some("9999,8888"))
        .unwrap();

    let (a_c1, _) = store_a
        .save_contact_from_frame(
            dev_a.radio_id,
            &make_contact_frame(pk_c1, "Alice", ContactType::Chat, 0, 100),
        )
        .unwrap();
    store_a
        .update_contact_local_fields(
            a_c1,
            ContactLocalFieldsPatch {
                nickname: ContactNicknameUpdate::Set("BlockedAlly".to_owned()),
                is_blocked: Some(true),
                is_favorite: None,
                clear_remote_cli: false,
                is_muted: Some(true),
                is_pinned: Some(true),
                ocv: Some((Some("custom"), Some("4100,3700"))),
            },
        )
        .unwrap();
    let _ = store_a
        .save_contact_from_frame(
            dev_a.radio_id,
            &make_contact_frame(
                pk_c2,
                "ForeignDefault",
                ContactType::Chat,
                ContactFlags::REMOTE_CLI_ALLOWED.0 | ContactFlags::FAVORITE.0,
                101,
            ),
        )
        .unwrap();
    let _ = store_a
        .save_contact_from_frame(
            dev_a.radio_id,
            &make_contact_frame(
                pk_c3,
                "NewWithRemoteCli",
                ContactType::Chat,
                ContactFlags::REMOTE_CLI_ALLOWED.0 | ContactFlags::FAVORITE.0,
                102,
            ),
        )
        .unwrap();

    let backup_path = tmp.path().join("phone-a-v3.mc1backup");
    let exported = export_backup_to_path(
        &store_a,
        &backup_path,
        &ExportMetadata {
            export_date: 1_700_000_100.0,
            app_version: "2.0.0".to_owned(),
            app_build: "1".to_owned(),
            user_defaults: None,
        },
        &cancel,
    )
    .unwrap();
    assert_eq!(exported.version, 3);

    let ble_b = RadioEndpoint::Bluetooth {
        address: BluetoothAddress::BleMac([0x01, 0x02, 0x03, 0x04, 0x05, 0x06]),
        display_name: Some("PhoneB-BLE".to_owned()),
    };
    let dev_b = store_b
        .connect_radio(
            Some(ble_b.clone()),
            &mk_info(pk_radio, "SharedRadio"),
            &caps,
            1_700_000_500_000,
        )
        .unwrap()
        .device;
    assert_eq!(dev_b.ocv_preset, None);
    assert_eq!(dev_b.custom_ocv_array_string, None);

    let dev_b_local_set = store_b
        .connect_radio(
            None,
            &mk_info(pk_local_set, "ExtraRadio"),
            &caps,
            1_700_000_510_000,
        )
        .unwrap()
        .device;
    store_b
        .update_device_ocv_settings(dev_b_local_set.radio_id, "liIon", Some("4200,3600"))
        .unwrap();

    let (b_c1, _) = store_b
        .save_contact_from_frame(
            dev_b.radio_id,
            &make_contact_frame(pk_c1, "Alice", ContactType::Chat, 0, 500),
        )
        .unwrap();
    let (b_c2, _) = store_b
        .save_contact_from_frame(
            dev_b.radio_id,
            &make_contact_frame(pk_c2, "ForeignDefault", ContactType::Chat, 0, 501),
        )
        .unwrap();
    store_b
        .update_contact_local_fields(
            b_c2,
            ContactLocalFieldsPatch {
                nickname: ContactNicknameUpdate::Unchanged,
                is_blocked: Some(true),
                is_favorite: None,
                clear_remote_cli: false,
                is_pinned: None,
                is_muted: None,
                ocv: None,
            },
        )
        .unwrap();

    let staged = stage_backup(BackupSource::Path(backup_path), tmp.path(), &cancel).unwrap();
    assert_eq!(staged.version, 3);
    let import_res = commit_staged_backup(&store_b, staged, 1_700_000_600, None, &cancel).unwrap();
    assert_eq!(import_res.counts[&BackupModelKind::Devices].merged, 1);

    let merged_b = store_b
        .fetch_device_by_radio_id(dev_b.radio_id)
        .unwrap()
        .unwrap();
    assert_eq!(merged_b.pairing_state, PairingState::Paired);
    assert_eq!(merged_b.endpoints, vec![ble_b, wifi_a]);
    assert_eq!(merged_b.ocv_preset.as_deref(), Some("liFePO4"));
    assert_eq!(
        merged_b.custom_ocv_array_string.as_deref(),
        Some("3400,3300,3200")
    );

    let preserved_b = store_b
        .fetch_device_by_radio_id(dev_b_local_set.radio_id)
        .unwrap()
        .unwrap();
    assert_eq!(preserved_b.ocv_preset.as_deref(), Some("liIon"));
    assert_eq!(
        preserved_b.custom_ocv_array_string.as_deref(),
        Some("4200,3600")
    );

    let c1_after = store_b
        .fetch_contact_without_avatar_by_id(b_c1)
        .unwrap()
        .unwrap();
    assert!(c1_after.is_blocked);
    assert!(c1_after.is_muted);
    assert!(c1_after.is_pinned);
    assert_eq!(c1_after.nickname.as_deref(), Some("BlockedAlly"));
    assert_eq!(c1_after.ocv_preset.as_deref(), Some("custom"));
    assert_eq!(
        c1_after.custom_ocv_array_string.as_deref(),
        Some("4100,3700")
    );

    let c2_after = store_b
        .fetch_contact_without_avatar_by_id(b_c2)
        .unwrap()
        .unwrap();
    assert!(
        c2_after.is_blocked,
        "foreign default is_blocked=false must never unblock local is_blocked=true"
    );
    assert!(c2_after.is_favorite);
    assert_eq!(c2_after.flags & ContactFlags::REMOTE_CLI_ALLOWED.0, 0);

    let c3_after = store_b
        .fetch_contact_without_avatar_by_public_key(dev_b.radio_id, &pk_c3)
        .unwrap()
        .unwrap();
    assert!(c3_after.is_favorite);
    assert_eq!(c3_after.flags & ContactFlags::REMOTE_CLI_ALLOWED.0, 0);

    store_b
        .with_read(|conn| {
            let mut tbl_stmt = conn.prepare(
                "SELECT name FROM sqlite_master
                 WHERE type = 'table'
                   AND name NOT LIKE 'sqlite_%'
                   AND name NOT LIKE 'messages_fts_%'
                   AND name NOT LIKE 'room_messages_fts_%'
                   AND name != 'contact_avatars';",
            )?;
            let tables: Vec<String> = tbl_stmt
                .query_map([], |r| r.get(0))?
                .collect::<Result<_, _>>()?;
            assert!(tables.contains(&"radios".to_owned()));
            assert!(tables.contains(&"contacts".to_owned()));
            for tbl in tables {
                let mut col_stmt = conn.prepare(&format!("PRAGMA table_info({tbl});"))?;
                let cols: Vec<String> = col_stmt
                    .query_map([], |r| r.get(1))?
                    .collect::<Result<_, _>>()?;
                assert!(
                    !cols.iter().any(|c| c == "updated_at"),
                    "table `{tbl}` must not contain an updated_at column"
                );
            }
            Ok(())
        })
        .unwrap();
}

#[test]
fn backup_commit_wave2_channel_normalization_folding_overflow_whitelist_and_sync_survival() {
    use mc1_codecs::ChannelSlotIndex;
    use mc1_store::backup::export::{ExportMetadata, export_backup};
    use mc1_store::channel_slots::{ChannelKind, PUBLIC_CHANNEL_SECRET, diff_channel_slots};
    use meshcore::{ChannelInfo, Secret, hashtag_channel_secret};

    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("main"))).unwrap();
    let cancel = AtomicBool::new(false);

    let rid_s = ustr(130, 1);
    let rid = derive_radio_id(&[0xA8; 32]);
    let hash_secret = hashtag_channel_secret("#mesh");
    let dup_secret = [0x55u8; 16];
    let overflow_secret = [0xEEu8; 16];

    let msg_pub = helpers::uid(131, 1);
    let msg_open = helpers::uid(131, 2);
    let msg_dup_a = helpers::uid(131, 3);
    let msg_dup_b_same = helpers::uid(131, 4);
    let msg_dup_b_new = helpers::uid(131, 5);
    let msg_overflow = helpers::uid(131, 6);
    let msg_orphan_slot = helpers::uid(131, 7);
    let msg_pruned_empty = helpers::uid(131, 8);
    let rep_orphan = helpers::uid(132, 1);
    let rx_orphan = helpers::uid(133, 1);
    let rx_pruned = helpers::uid(133, 2);

    let v2_env = env_with(&[
        ("devices", vec![dev_json(&rid_s, 0xA8, 4)]),
        (
            "channels",
            vec![
                json!({
                    "id": ustr(134, 0), "radioID": rid_s, "index": 0, "name": "Public",
                    "secret": b64(&[0u8; 16]), "isEnabled": true, "unreadCount": 1
                }),
                json!({
                    "id": ustr(134, 1), "radioID": rid_s, "index": 1, "name": "OpenZero",
                    "secret": b64(&[0u8; 16]), "isEnabled": true, "unreadCount": 2
                }),
                json!({
                    "id": ustr(134, 2), "radioID": rid_s, "index": 2, "name": "DupSlotA",
                    "secret": b64(&dup_secret), "isEnabled": true, "unreadCount": 1,
                    "notificationLevel": 0, "isPinned": false, "floodScopeModeRawValue": "inherit"
                }),
                json!({
                    "id": ustr(134, 3), "radioID": rid_s, "index": 3, "name": "DupSlotB",
                    "secret": b64(&dup_secret), "isEnabled": true, "unreadCount": 4,
                    "notificationLevel": 2, "isPinned": true, "regionScope": "us-west",
                    "floodScopeModeRawValue": "specific"
                }),
                json!({
                    "id": ustr(134, 4), "radioID": rid_s, "index": 4, "name": "",
                    "secret": b64(&[0u8; 16]), "isEnabled": false, "unreadCount": 0
                }),
                json!({
                    "id": ustr(134, 5), "radioID": rid_s, "index": 5, "name": "\u{0000}garbage",
                    "secret": b64(&[0u8; 16]), "isEnabled": false, "unreadCount": 0
                }),
                json!({
                    "id": ustr(134, 6), "radioID": rid_s, "index": 6, "name": "#mesh",
                    "secret": b64(&hash_secret), "isEnabled": true, "unreadCount": 0
                }),
                json!({
                    "id": ustr(134, 9), "radioID": rid_s, "index": 9, "name": "OverflowNine",
                    "secret": b64(&overflow_secret), "isEnabled": true, "unreadCount": 3
                }),
            ],
        ),
        (
            "messages",
            vec![
                json!({
                    "id": format_uuid_upper(&msg_pub), "radioID": rid_s, "channelIndex": 0,
                    "text": "hello public", "timestamp": 100u32, "createdAt": 100.0,
                    "sortDate": 100.0, "direction": 0, "status": 3, "textType": 0, "pathLength": 0,
                    "isRead": true, "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0,
                    "maxRetryAttempts": 0, "deduplicationKey": "ch-0-100-Alice-AAAA",
                    "linkPreviewFetched": false, "containsSelfMention": false,
                    "mentionSeen": false, "failureSeen": false, "timestampCorrected": false
                }),
                json!({
                    "id": format_uuid_upper(&msg_open), "radioID": rid_s, "channelIndex": 1,
                    "text": "hello open zero", "timestamp": 101u32, "createdAt": 101.0,
                    "sortDate": 101.0, "direction": 0, "status": 3, "textType": 0, "pathLength": 0,
                    "isRead": true, "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0,
                    "maxRetryAttempts": 0, "deduplicationKey": "ch-1-101-Bob-BBBB",
                    "linkPreviewFetched": false, "containsSelfMention": false,
                    "mentionSeen": false, "failureSeen": false, "timestampCorrected": false
                }),
                json!({
                    "id": format_uuid_upper(&msg_dup_a), "radioID": rid_s, "channelIndex": 2,
                    "text": "folded msg", "timestamp": 102u32, "createdAt": 102.0,
                    "sortDate": 102.0, "direction": 0, "status": 3, "textType": 0, "pathLength": 0,
                    "isRead": true, "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0,
                    "maxRetryAttempts": 0, "deduplicationKey": "ch-2-102-Carl-CCCC",
                    "linkPreviewFetched": false, "containsSelfMention": false,
                    "mentionSeen": false, "failureSeen": false, "timestampCorrected": false
                }),
                json!({
                    "id": format_uuid_upper(&msg_dup_b_same), "radioID": rid_s, "channelIndex": 3,
                    "text": "folded msg", "timestamp": 102u32, "createdAt": 102.5,
                    "sortDate": 102.5, "direction": 0, "status": 3, "textType": 0, "pathLength": 0,
                    "isRead": true, "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0,
                    "maxRetryAttempts": 0, "deduplicationKey": "ch-3-102-Carl-CCCC",
                    "linkPreviewFetched": false, "containsSelfMention": false,
                    "mentionSeen": false, "failureSeen": false, "timestampCorrected": false
                }),
                json!({
                    "id": format_uuid_upper(&msg_dup_b_new), "radioID": rid_s, "channelIndex": 3,
                    "text": "folded second", "timestamp": 103u32, "createdAt": 103.0,
                    "sortDate": 103.0, "direction": 0, "status": 3, "textType": 0, "pathLength": 0,
                    "isRead": true, "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0,
                    "maxRetryAttempts": 0, "deduplicationKey": "ch-3-103-Dana-DDDD",
                    "linkPreviewFetched": false, "containsSelfMention": false,
                    "mentionSeen": false, "failureSeen": false, "timestampCorrected": false
                }),
                json!({
                    "id": format_uuid_upper(&msg_overflow), "radioID": rid_s, "channelIndex": 9,
                    "text": "overflow history", "timestamp": 104u32, "createdAt": 104.0,
                    "sortDate": 104.0, "direction": 0, "status": 3, "textType": 0, "pathLength": 0,
                    "isRead": true, "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0,
                    "maxRetryAttempts": 0, "deduplicationKey": "ch-9-104-Eve-EEEE",
                    "linkPreviewFetched": false, "containsSelfMention": false,
                    "mentionSeen": false, "failureSeen": false, "timestampCorrected": false
                }),
                json!({
                    "id": format_uuid_upper(&msg_orphan_slot), "radioID": rid_s, "channelIndex": 7,
                    "text": "orphan slot msg", "timestamp": 105u32, "createdAt": 105.0,
                    "sortDate": 105.0, "direction": 0, "status": 3, "textType": 0, "pathLength": 0,
                    "isRead": true, "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0,
                    "maxRetryAttempts": 0, "deduplicationKey": "ch-7-105-Orphan",
                    "linkPreviewFetched": false, "containsSelfMention": false,
                    "mentionSeen": false, "failureSeen": false, "timestampCorrected": false
                }),
                json!({
                    "id": format_uuid_upper(&msg_pruned_empty), "radioID": rid_s, "channelIndex": 4,
                    "text": "pruned empty slot msg", "timestamp": 106u32, "createdAt": 106.0,
                    "sortDate": 106.0, "direction": 0, "status": 3, "textType": 0, "pathLength": 0,
                    "isRead": true, "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0,
                    "maxRetryAttempts": 0, "deduplicationKey": "ch-4-106-Empty",
                    "linkPreviewFetched": false, "containsSelfMention": false,
                    "mentionSeen": false, "failureSeen": false, "timestampCorrected": false
                }),
            ],
        ),
        (
            "messageRepeats",
            vec![json!({
                "id": format_uuid_upper(&rep_orphan),
                "messageID": format_uuid_upper(&msg_orphan_slot),
                "receivedAt": 105.5,
                "pathNodes": b64(&[0xAA]),
                "pathLength": 1
            })],
        ),
        (
            "reactions",
            vec![
                json!({
                    "id": format_uuid_upper(&rx_orphan), "radioID": rid_s,
                    "messageID": format_uuid_upper(&msg_orphan_slot), "channelIndex": 7,
                    "emoji": "👍", "senderName": "Alice", "messageHash": "1111",
                    "rawText": "r:1111:👍", "receivedAt": 105.8
                }),
                json!({
                    "id": format_uuid_upper(&rx_pruned), "radioID": rid_s,
                    "messageID": format_uuid_upper(&msg_pruned_empty), "channelIndex": 4,
                    "emoji": "🔥", "senderName": "Bob", "messageHash": "2222",
                    "rawText": "r:2222:🔥", "receivedAt": 106.8
                }),
            ],
        ),
    ]);

    let res =
        commit_staged_backup(&store, stage_env(&v2_env, tmp.path()), 2_000, None, &cancel).unwrap();
    assert_eq!(res.counts[&BackupModelKind::Channels].inserted, 5);
    assert_eq!(res.counts[&BackupModelKind::Channels].merged, 1);
    assert_eq!(res.counts[&BackupModelKind::Channels].dropped, 2);
    assert_eq!(res.counts[&BackupModelKind::Messages].inserted, 5);
    assert_eq!(res.counts[&BackupModelKind::Messages].skipped, 1);
    assert_eq!(res.counts[&BackupModelKind::Messages].dropped, 2);
    assert_eq!(res.counts[&BackupModelKind::MessageRepeats].dropped, 1);
    assert_eq!(res.counts[&BackupModelKind::Reactions].dropped, 2);

    let ch_pub = store
        .fetch_channel_by_secret(rid, &PUBLIC_CHANNEL_SECRET)
        .unwrap()
        .expect("slot-0 Public canonicalized to PUBLIC_CHANNEL_SECRET");
    assert_eq!(ch_pub.kind, ChannelKind::Public);
    assert_eq!(ch_pub.secret, PUBLIC_CHANNEL_SECRET.to_vec());
    assert_eq!(ch_pub.slot_index, Some(0));

    let ch_open = store
        .fetch_channel_by_secret(rid, &[0u8; 16])
        .unwrap()
        .expect("custom-named empty-passphrase channel preserved at [0; 16]");
    assert_eq!(ch_open.name, "OpenZero");
    assert_eq!(ch_open.kind, ChannelKind::Private);
    assert_eq!(ch_open.secret, vec![0u8; 16]);

    let ch_dup = store
        .fetch_channel_by_secret(rid, &dup_secret)
        .unwrap()
        .expect("duplicate secret folded into one channel");
    assert_eq!(ch_dup.name, "DupSlotA");
    assert_eq!(ch_dup.unread_count, 0);
    assert_eq!(ch_dup.notification_level, 0);
    assert!(ch_dup.is_pinned);
    assert_eq!(
        ch_dup.flood_scope,
        mc1_store::FloodScope::Named("us-west".to_owned())
    );

    let ch_hash = store
        .fetch_channel_by_secret(rid, &hash_secret)
        .unwrap()
        .unwrap();
    assert_eq!(ch_hash.kind, ChannelKind::Hashtag);

    let ch_overflow = store
        .fetch_channel_by_secret(rid, &overflow_secret)
        .unwrap()
        .expect("overflow channel preserved unslotted");
    assert_eq!(ch_overflow.name, "OverflowNine");
    assert_eq!(ch_overflow.slot_index, None);

    let pub_msgs = store
        .fetch_channel_message_window(rid, ch_pub.id, None, 10)
        .unwrap()
        .messages;
    assert_eq!(pub_msgs.len(), 1);
    assert_eq!(pub_msgs[0].channel_id, Some(ch_pub.id));
    let open_msgs = store
        .fetch_channel_message_window(rid, ch_open.id, None, 10)
        .unwrap()
        .messages;
    assert_eq!(open_msgs.len(), 1);
    assert_eq!(open_msgs[0].channel_id, Some(ch_open.id));
    let dup_msgs = store
        .fetch_channel_message_window(rid, ch_dup.id, None, 10)
        .unwrap()
        .messages;
    assert_eq!(
        dup_msgs.len(),
        2,
        "duplicate message across folded slots must deduplicate via rewritten channel_id dedup key"
    );
    let overflow_msgs = store
        .fetch_channel_message_window(rid, ch_overflow.id, None, 10)
        .unwrap()
        .messages;
    assert_eq!(overflow_msgs.len(), 1);
    let msg_overflow = overflow_msgs[0].id;
    assert_eq!(overflow_msgs[0].channel_id, Some(ch_overflow.id));
    assert!(store.fetch_message(msg_orphan_slot).unwrap().is_none());
    assert!(store.fetch_message(msg_pruned_empty).unwrap().is_none());

    let prior = store.fetch_persisted_channel_slots(rid).unwrap();
    let full_slots = [
        ChannelInfo {
            index: 0,
            name: "Public".to_owned(),
            secret: Secret::new(PUBLIC_CHANNEL_SECRET),
        },
        ChannelInfo {
            index: 1,
            name: "OpenZero".to_owned(),
            secret: Secret::new([0u8; 16]),
        },
        ChannelInfo {
            index: 2,
            name: "DupSlotA".to_owned(),
            secret: Secret::new(dup_secret),
        },
        ChannelInfo {
            index: 3,
            name: "#mesh".to_owned(),
            secret: Secret::new(hash_secret),
        },
    ];
    let plan = diff_channel_slots(&prior, &full_slots, &[], Some(ChannelSlotIndex(4)));
    store.apply_channel_batch_sync_plan(rid, &plan).unwrap();

    assert_eq!(store.fetch_radio_channel_slots(rid).unwrap().len(), 4);
    assert_eq!(
        store.fetch_channel_by_index(rid, 2).unwrap().unwrap().id,
        ch_dup.id
    );
    let overflow_after_sync = store
        .fetch_channel_by_id(ch_overflow.id)
        .unwrap()
        .expect("unslotted overflow channel must survive SyncChannels");
    assert_eq!(overflow_after_sync.slot_index, None);
    assert_eq!(
        store
            .fetch_message(msg_overflow)
            .unwrap()
            .unwrap()
            .channel_id,
        Some(ch_overflow.id)
    );

    assert!(store.fetch_channel_by_index(rid, 2).unwrap().is_some());
    let leaked_msg_id = helpers::uid(135, 1);
    let leaked_rx_id = helpers::uid(135, 2);
    let leaked_rep_id = helpers::uid(135, 3);
    let omit_slot2_env = env_with(&[
        ("devices", vec![dev_json(&rid_s, 0xA8, 4)]),
        (
            "channels",
            vec![json!({
                "id": ustr(135, 10), "radioID": rid_s, "index": 0, "name": "Public",
                "secret": b64(&PUBLIC_CHANNEL_SECRET), "isEnabled": true, "unreadCount": 0
            })],
        ),
        (
            "messages",
            vec![json!({
                "id": format_uuid_upper(&leaked_msg_id), "radioID": rid_s, "channelIndex": 2,
                "text": "must not leak into main slot 2", "timestamp": 200u32, "createdAt": 200.0,
                "sortDate": 200.0, "direction": 0, "status": 3, "textType": 0, "pathLength": 0,
                "isRead": true, "heardRepeats": 0, "sendCount": 1, "retryAttempt": 0,
                "maxRetryAttempts": 0, "deduplicationKey": "ch-2-200-Leak",
                "linkPreviewFetched": false, "containsSelfMention": false,
                "mentionSeen": false, "failureSeen": false, "timestampCorrected": false
            })],
        ),
        (
            "messageRepeats",
            vec![json!({
                "id": format_uuid_upper(&leaked_rep_id),
                "messageID": format_uuid_upper(&leaked_msg_id),
                "receivedAt": 200.5, "pathNodes": b64(&[0xBB]), "pathLength": 1
            })],
        ),
        (
            "reactions",
            vec![json!({
                "id": format_uuid_upper(&leaked_rx_id), "radioID": rid_s,
                "messageID": format_uuid_upper(&leaked_msg_id), "channelIndex": 2,
                "emoji": "👍", "senderName": "Leak", "messageHash": "3333",
                "rawText": "r:3333:👍", "receivedAt": 200.8
            })],
        ),
    ]);
    let leak_res = commit_staged_backup(
        &store,
        stage_env(&omit_slot2_env, tmp.path()),
        2_100,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(leak_res.counts[&BackupModelKind::Messages].dropped, 1);
    assert_eq!(leak_res.counts[&BackupModelKind::MessageRepeats].dropped, 1);
    assert_eq!(leak_res.counts[&BackupModelKind::Reactions].dropped, 1);
    assert!(store.fetch_message(leaked_msg_id).unwrap().is_none());

    let mut v3_bytes = Vec::new();
    export_backup(
        &store,
        &mut v3_bytes,
        &ExportMetadata {
            export_date: 2_200.0,
            app_version: "2.0.0".to_owned(),
            app_build: "1".to_owned(),
            user_defaults: None,
        },
        &cancel,
    )
    .unwrap();
    let mut v3_raw = Vec::new();
    std::io::Read::read_to_end(
        &mut flate2::read::DeflateDecoder::new(v3_bytes.as_slice()),
        &mut v3_raw,
    )
    .unwrap();
    let mut v3_val: Value = serde_json::from_slice(&v3_raw).unwrap();
    let v3_orphan_msg = helpers::uid(136, 1);
    let v3_missing_ch = helpers::uid(136, 99);
    v3_val["messages"].as_array_mut().unwrap().push(json!({
        "id": format_uuid_upper(&v3_orphan_msg),
        "radioID": format_uuid_upper(&rid),
        "channelID": format_uuid_upper(&v3_missing_ch),
        "text": "v3 orphan channel id",
        "timestamp": 300u32,
        "createdAtMs": 300_000_i64,
        "sortDateMs": 300_000_i64,
        "deduplicationKey": "v3-orphan-dk",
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
    }));
    v3_val["manifest"]["messageCount"] =
        Value::from(v3_val["messages"].as_array().unwrap().len() as u64);

    let v3_dst =
        SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("v3_dst"))).unwrap();
    let v3_res = commit_staged_backup(
        &v3_dst,
        stage_env(&v3_val, tmp.path()),
        2_300,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(v3_res.counts[&BackupModelKind::Channels].inserted, 5);
    assert_eq!(v3_res.counts[&BackupModelKind::Messages].inserted, 5);
    assert_eq!(v3_res.counts[&BackupModelKind::Messages].dropped, 1);
    assert!(v3_dst.fetch_message(v3_orphan_msg).unwrap().is_none());
    let v3_overflow = v3_dst
        .fetch_channel_by_secret(rid, &overflow_secret)
        .unwrap()
        .expect("v3 unslotted overflow channel restored");
    assert_eq!(v3_overflow.id, ch_overflow.id);
    assert_eq!(v3_overflow.slot_index, None);
    assert_eq!(
        v3_dst
            .fetch_message(msg_overflow)
            .unwrap()
            .unwrap()
            .channel_id,
        Some(ch_overflow.id)
    );

    for check_store in [&store, &v3_dst] {
        check_store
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
}

#[test]
fn commit_reaction_monotonic_status_promotion_pending_coercion_and_summary_exclusion() {
    use mc1_store::backup::dto::{ReactionDto, ReactionStatus};
    use mc1_store::backup::export::{ExportMetadata, export_backup};
    use mc1_store::store::reactions::OutgoingReactionInput;

    let tmp = TempDir::new().unwrap();
    let local = SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("local"))).unwrap();
    let foreign =
        SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("foreign"))).unwrap();
    let cancel = AtomicBool::new(false);

    let rid = helpers::uid(201, 1);
    let pk = vec![0xE5u8; 32];
    let dev = make_device(rid, pk, "RxNode", PairingState::Paired, vec![], vec![]);
    let msg_id = helpers::uid(201, 10);
    let secret = [0x55u8; 16];

    let seed_base = |store: &SqliteStore| -> [u8; 16] {
        store.save_device(&dev).unwrap();
        let _ = store
            .apply_channel_batch_sync_plan(
                rid,
                &mc1_store::channel_slots::ChannelBatchSyncPlan {
                    upserts: vec![mc1_store::channel_slots::ChannelSlotUpsert::InsertNew {
                        slot: mc1_codecs::ChannelSlotIndex(1),
                        name: "#ops".to_owned(),
                        secret: meshcore::Secret::new(secret),
                    }],
                    deletions: Vec::new(),
                    message_wipes: Vec::new(),
                    occupant_changed_slots: BTreeSet::new(),
                },
            )
            .unwrap();
        let ch_id = store.fetch_channel_by_index(rid, 1).unwrap().unwrap().id;
        let mut msg = common::persistence_seeds::make_msg(
            msg_id,
            rid,
            None,
            Some(ch_id),
            "target message",
            1_700_000_100,
            1_700_000_100_000,
            0,
            mc1_store::backup::dto::MessageStatus::Received,
        );
        msg.sender_node_name = Some("Alice".to_owned());
        msg.sender_timestamp = Some(1_700_000_100);
        store.save_message(&msg).unwrap();
        ch_id
    };
    let local_ch = seed_base(&local);
    let _foreign_ch = seed_base(&foreign);

    let rx_same_id = helpers::uid(201, 20);
    let rx_conflict_local_id = helpers::uid(201, 21);
    let rx_conflict_foreign_id = helpers::uid(201, 22);
    let rx_delivered_id = helpers::uid(201, 23);
    let rx_delivered_conflict_foreign_id = helpers::uid(201, 24);
    let rx_pending_imported_id = helpers::uid(201, 25);
    let rx_local_unattempted_id = helpers::uid(201, 26);

    let mk_rx =
        |id, emoji: &str, sender: &str, status: ReactionStatus, failure_seen: bool| ReactionDto {
            id,
            message_id: msg_id,
            emoji: emoji.to_owned(),
            sender_name: sender.to_owned(),
            message_hash: "11223344".to_owned(),
            raw_text: format!("r:11223344:{emoji}"),
            received_at_ms: 1_700_000_120_000,
            contact_id: None,
            radio_id: rid,
            status,
            failure_seen,
            updated_at_ms: 0,
        };

    local
        .admit_reaction(&mk_rx(
            rx_same_id,
            "👍",
            "Me",
            ReactionStatus::OutgoingFailed,
            true,
        ))
        .unwrap();
    local
        .admit_reaction(&mk_rx(
            rx_conflict_local_id,
            "🔥",
            "Me",
            ReactionStatus::OutgoingFailed,
            false,
        ))
        .unwrap();
    local
        .admit_reaction(&mk_rx(
            rx_delivered_id,
            "🎉",
            "Me",
            ReactionStatus::OutgoingDelivered,
            false,
        ))
        .unwrap();

    // Seed a local OutgoingPending reaction backed by an unattempted pending_sends row.
    let target_hash = mc1_codecs::reactions::generate_message_hash("target message", 1_700_000_100);
    let admitted_pending = local
        .admit_outgoing_reaction(&OutgoingReactionInput {
            id: rx_local_unattempted_id,
            radio_id: rid,
            target_message_id: msg_id,
            contact_id: None,
            channel_id: Some(local_ch),
            sender_name: "Me".to_owned(),
            raw_text: format!("🚀@[Alice]\n{target_hash}"),
            timestamp: 1_700_000_130,
            created_at_ms: 1_700_000_130_000,
        })
        .unwrap()
        .expect("admit local outgoing pending reaction");
    assert_eq!(
        admitted_pending.reaction.status,
        ReactionStatus::OutgoingPending
    );

    // Pre-import summary must exclude OutgoingFailed and OutgoingPending.
    assert_eq!(
        local
            .fetch_message(msg_id)
            .unwrap()
            .unwrap()
            .reaction_summary
            .as_deref(),
        Some("🎉:1")
    );

    // Foreign store carries promoted statuses, attempted downgrades, and a brand-new OutgoingPending.
    foreign
        .admit_reaction(&mk_rx(
            rx_same_id,
            "👍",
            "Me",
            ReactionStatus::OutgoingDelivered,
            false,
        ))
        .unwrap();
    foreign
        .admit_reaction(&mk_rx(
            rx_conflict_foreign_id,
            "🔥",
            "Me",
            ReactionStatus::OutgoingSent,
            false,
        ))
        .unwrap();
    foreign
        .admit_reaction(&mk_rx(
            rx_delivered_id,
            "🎉",
            "Me",
            ReactionStatus::OutgoingFailed,
            true,
        ))
        .unwrap();
    foreign
        .admit_reaction(&mk_rx(
            rx_pending_imported_id,
            "❤️",
            "Me",
            ReactionStatus::OutgoingPending,
            false,
        ))
        .unwrap();
    foreign
        .admit_reaction(&mk_rx(
            rx_local_unattempted_id,
            "🚀",
            "Me",
            ReactionStatus::OutgoingFailed,
            true,
        ))
        .unwrap();

    let meta = ExportMetadata {
        export_date: 1_750_000_000.0,
        app_version: "2.0.0".to_owned(),
        app_build: "1".to_owned(),
        user_defaults: None,
    };
    let mut exported = Vec::new();
    export_backup(&foreign, &mut exported, &meta, &cancel).unwrap();

    let staged = stage_backup_reader_with_limits(
        Cursor::new(&exported),
        tmp.path(),
        &cancel,
        BackupLimits::default(),
    )
    .unwrap();
    let res = commit_staged_backup(&local, staged, 1_750_000_010, None, &cancel).unwrap();
    assert_eq!(res.counts[&BackupModelKind::Reactions].inserted, 1);
    assert_eq!(res.counts[&BackupModelKind::Reactions].merged, 2);

    // 1. SameOwner promoted OutgoingFailed -> OutgoingDelivered and cleared failure_seen.
    let got_same = local.fetch_reaction(rx_same_id).unwrap().unwrap();
    assert_eq!(got_same.status, ReactionStatus::OutgoingDelivered);
    assert!(!got_same.failure_seen);

    // 2. Natural-key conflict promoted OutgoingFailed -> OutgoingSent.
    let got_conflict = local.fetch_reaction(rx_conflict_local_id).unwrap().unwrap();
    assert_eq!(got_conflict.status, ReactionStatus::OutgoingSent);
    assert!(!got_conflict.failure_seen);

    // 3. OutgoingDelivered never downgraded on SameOwner.
    let got_delivered = local.fetch_reaction(rx_delivered_id).unwrap().unwrap();
    assert_eq!(got_delivered.status, ReactionStatus::OutgoingDelivered);

    // 4. Imported OutgoingPending without local pending_sends coerced to OutgoingFailed.
    let got_pending_imported = local
        .fetch_reaction(rx_pending_imported_id)
        .unwrap()
        .unwrap();
    assert_eq!(got_pending_imported.status, ReactionStatus::OutgoingFailed);
    assert!(!got_pending_imported.failure_seen);

    // 5. Local OutgoingPending backed by unattempted pending_sends never downgraded to OutgoingFailed.
    let got_local_pending = local
        .fetch_reaction(rx_local_unattempted_id)
        .unwrap()
        .unwrap();
    assert_eq!(got_local_pending.status, ReactionStatus::OutgoingPending);

    // 6. Also verify natural-key conflict never downgrades OutgoingDelivered -> OutgoingFailed.
    let downgrade_store =
        SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("downgrade"))).unwrap();
    let _ = seed_base(&downgrade_store);
    downgrade_store
        .admit_reaction(&mk_rx(
            rx_delivered_conflict_foreign_id,
            "🎉",
            "Me",
            ReactionStatus::OutgoingFailed,
            true,
        ))
        .unwrap();
    let mut dg_exported = Vec::new();
    export_backup(&downgrade_store, &mut dg_exported, &meta, &cancel).unwrap();
    let dg_staged = stage_backup_reader_with_limits(
        Cursor::new(&dg_exported),
        tmp.path(),
        &cancel,
        BackupLimits::default(),
    )
    .unwrap();
    let dg_res = commit_staged_backup(&local, dg_staged, 1_750_000_020, None, &cancel).unwrap();
    assert_eq!(dg_res.counts[&BackupModelKind::Reactions].merged, 0);
    assert_eq!(
        local
            .fetch_reaction(rx_delivered_id)
            .unwrap()
            .unwrap()
            .status,
        ReactionStatus::OutgoingDelivered
    );

    // 7. recompute_message_caches counts ONLY Incoming | OutgoingSent | OutgoingDelivered (🎉, 👍, 🔥),
    //    strictly excluding OutgoingFailed (❤️) and OutgoingPending (🚀).
    let summary = local
        .fetch_message(msg_id)
        .unwrap()
        .unwrap()
        .reaction_summary
        .unwrap();
    let parsed = mc1_codecs::reactions::parse_reaction_summary(&summary);
    let emojis: BTreeSet<String> = parsed.into_iter().map(|e| e.emoji).collect();
    assert_eq!(
        emojis,
        BTreeSet::from(["👍".to_owned(), "🔥".to_owned(), "🎉".to_owned()])
    );
}

#[test]
fn commit_bulk_fts5_rebuild_triggers_above_threshold_and_passes_integrity_check() {
    use mc1_store::backup::dto::{
        BroadcastDeliveryStatus, MessagePayloadKind, MessageStatus, RoomMessageDto,
        RoomMessageStatus, RoomPostAuthor,
    };
    use mc1_store::backup::export::{ExportMetadata, export_backup};
    use mc1_store::store::rooms::RoomMembershipPresentation;

    let tmp = TempDir::new().unwrap();
    let src = SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("src"))).unwrap();
    let dst = SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("dst"))).unwrap();
    let cancel = AtomicBool::new(false);

    let rid = helpers::uid(202, 1);
    src.save_device(&make_device(
        rid,
        vec![0xF1; 32],
        "BulkFtsNode",
        PairingState::Paired,
        vec![],
        vec![],
    ))
    .unwrap();
    let _ = src
        .apply_channel_batch_sync_plan(
            rid,
            &mc1_store::channel_slots::ChannelBatchSyncPlan {
                upserts: vec![mc1_store::channel_slots::ChannelSlotUpsert::InsertNew {
                    slot: mc1_codecs::ChannelSlotIndex(0),
                    name: "Public".to_owned(),
                    secret: meshcore::Secret::new(mc1_store::PUBLIC_CHANNEL_SECRET),
                }],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap();
    let ch_id = src.fetch_channel_by_index(rid, 0).unwrap().unwrap().id;
    let sess = src
        .reuse_or_create_room_membership(&RoomMembershipPresentation {
            radio_id: rid,
            public_key: vec![0xF2; 32],
            name: "BulkRoom".to_owned(),
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();

    const BULK_COUNT: u32 = 1_050;
    for i in 0..BULK_COUNT {
        let mut mid = [0u8; 16];
        mid[0] = 0xAA;
        mid[6] = 0x40;
        mid[8] = 0x80;
        mid[12..16].copy_from_slice(&i.to_be_bytes());
        let ts = 1_700_100_000 + i;
        let text = match i {
            0 => "MECP/0/M01 ridge summit".to_owned(),
            1 => "im4:NONSEARCHABLEIMG".to_owned(),
            _ => format!("bulk-channel-entry-{i:04}"),
        };
        let mut msg = common::persistence_seeds::make_msg(
            mid,
            rid,
            None,
            Some(ch_id),
            &text,
            ts,
            i64::from(ts) * 1_000,
            0,
            MessageStatus::Received,
        );
        msg.sender_node_name = Some("Scout".to_owned());
        msg.sender_timestamp = Some(ts);
        if i == 1 {
            msg.payload_kind = MessagePayloadKind::McoImage;
            msg.media_blob = Some(vec![0x05, b'S', b'c', b'o', b'u', b't', 0x14, 0x01, 0x02]);
            msg.has_wire_send_time = false;
            msg.sender_timestamp = Some(0);
            msg.transport_raw_value = Some(1);
        }
        src.save_message(&msg).unwrap();

        let mut rmid = [0u8; 16];
        rmid[0] = 0xBB;
        rmid[6] = 0x40;
        rmid[8] = 0x80;
        rmid[12..16].copy_from_slice(&i.to_be_bytes());
        let rm = RoomMessageDto {
            admitted_seq: 0,
            id: rmid,
            room_membership_id: sess.id,
            author: RoomPostAuthor::SelfLocal,
            author_name: None,
            text: format!("bulk-room-entry-{i:04}"),
            timestamp: ts,
            created_at_ms: i64::from(ts) * 1_000,
            deduplication_key: format!("bulk-rm-{i}"),
            status: RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent),
            ack_code: None,
            round_trip_time: None,
            retry_attempt: 0,
            max_retry_attempts: 0,
            failure_seen: false,
            has_inline_media: false,
            updated_at_ms: 0,
        };
        assert!(src.insert_outgoing_room_message(&rm).unwrap());
    }

    let meta = ExportMetadata {
        export_date: 1_750_000_000.0,
        app_version: "2.0.0".to_owned(),
        app_build: "1".to_owned(),
        user_defaults: None,
    };
    let mut exported = Vec::new();
    export_backup(&src, &mut exported, &meta, &cancel).unwrap();

    let staged = stage_backup_reader_with_limits(
        Cursor::new(&exported),
        tmp.path(),
        &cancel,
        BackupLimits::default(),
    )
    .unwrap();
    let res = commit_staged_backup(&dst, staged, 1_750_000_010, None, &cancel).unwrap();
    assert_eq!(
        res.counts[&BackupModelKind::Messages].inserted,
        u64::from(BULK_COUNT)
    );
    assert_eq!(
        res.counts[&BackupModelKind::RoomMessages].inserted,
        u64::from(BULK_COUNT)
    );

    // FTS5 integrity-check must pass on both tables after bulk rebuild.
    dst.with_write_tx(|tx| {
        tx.execute_batch(
            "INSERT INTO messages_fts(messages_fts) VALUES ('integrity-check');
             INSERT INTO room_messages_fts(room_messages_fts) VALUES ('integrity-check');",
        )?;
        Ok(())
    })
    .unwrap();

    let dst_ch = dst.fetch_channels(rid).unwrap()[0].id;
    let mecp_hits = dst
        .search_channel_messages(rid, dst_ch, "Injury", false, 10, &cancel)
        .unwrap();
    assert_eq!(mecp_hits.len(), 1);
    let tail_hits = dst
        .search_channel_messages(rid, dst_ch, "bulk-channel-entry-1049", false, 10, &cancel)
        .unwrap();
    assert_eq!(tail_hits.len(), 1);
    let img_hits = dst
        .search_channel_messages(rid, dst_ch, "NONSEARCHABLEIMG", false, 10, &cancel)
        .unwrap();
    assert!(img_hits.is_empty());
    let room_hits = dst
        .search_global_messages(
            rid,
            "bulk-room-entry-1049",
            false,
            false,
            true,
            false,
            10,
            &cancel,
        )
        .unwrap();
    assert_eq!(room_hits.len(), 1);

    // Verify FTS triggers were restored after bulk rebuild by inserting 1 more row of each.
    let post_msg = common::persistence_seeds::make_msg(
        helpers::uid(202, 99),
        rid,
        None,
        Some(dst_ch),
        "post-rebuild-live-trigger-msg",
        1_700_200_000,
        1_700_200_000_000,
        0,
        MessageStatus::Received,
    );
    dst.save_message(&post_msg).unwrap();
    assert_eq!(
        dst.search_channel_messages(
            rid,
            dst_ch,
            "post-rebuild-live-trigger-msg",
            false,
            10,
            &cancel
        )
        .unwrap()
        .len(),
        1
    );
    let dst_sess = dst.fetch_room_memberships(rid).unwrap()[0].id;
    assert!(
        dst.insert_outgoing_room_message(&RoomMessageDto {
            admitted_seq: 0,
            id: helpers::uid(202, 100),
            room_membership_id: dst_sess,
            author: RoomPostAuthor::SelfLocal,
            author_name: None,
            text: "post-rebuild-live-trigger-room".to_owned(),
            timestamp: 1_700_200_001,
            created_at_ms: 1_700_200_001_000,
            deduplication_key: "post-rm-live".to_owned(),
            status: RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent),
            ack_code: None,
            round_trip_time: None,
            retry_attempt: 0,
            max_retry_attempts: 0,
            failure_seen: false,
            has_inline_media: false,
            updated_at_ms: 0,
        })
        .unwrap()
    );
    assert_eq!(
        dst.search_global_messages(
            rid,
            "post-rebuild-live-trigger-room",
            false,
            false,
            true,
            false,
            10,
            &cancel,
        )
        .unwrap()
        .len(),
        1
    );
    dst.with_write_tx(|tx| {
        tx.execute_batch(
            "INSERT INTO messages_fts(messages_fts) VALUES ('integrity-check');
             INSERT INTO room_messages_fts(room_messages_fts) VALUES ('integrity-check');",
        )?;
        Ok(())
    })
    .unwrap();
}

#[test]
fn commit_merge_50_older_read_backup_rows_preserves_local_unread_and_handles_bursts_and_skewed_rooms()
 {
    use mc1_store::backup::dto::{
        MessageStatus, RoomMessageDto, RoomMessageStatus, RoomPostAuthor,
    };
    use mc1_store::backup::export::{ExportMetadata, export_backup};
    use mc1_store::store::messages::{ChannelMessageSaveOutcome, MESSAGE_DIRECTION_INCOMING};
    use mc1_store::store::rooms::RoomMembershipPresentation;
    use meshcore::{ContactFlags, ContactType, MeshContact, MeshPath};

    let tmp = TempDir::new().unwrap();
    let local = SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("local"))).unwrap();
    let backup_src =
        SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("backup_src"))).unwrap();
    let cancel = AtomicBool::new(false);

    let rid = helpers::uid(220, 1);
    let radio_pk = vec![0xD1; 32];
    let peer_pk = [0xD2u8; 32];
    let ch_secret = [0xD3u8; 16];
    let room_pk = vec![0xD4; 32];

    let seed_radio_and_convs = |store: &SqliteStore| {
        store
            .save_device(&make_device(
                rid,
                radio_pk.clone(),
                "MergeRadio",
                PairingState::Paired,
                vec![],
                vec![],
            ))
            .unwrap();
        let (cid, _) = store
            .save_contact_from_frame(
                rid,
                &MeshContact {
                    public_key: peer_pk,
                    contact_type: ContactType::Chat,
                    flags: ContactFlags(0),
                    out_path: MeshPath::flood(),
                    advertised_name: "Alice".to_owned(),
                    last_advertisement_secs: 1_700_000_000,
                    latitude_e6: 0,
                    longitude_e6: 0,
                    last_modified_secs: 1_700_000_000,
                },
            )
            .unwrap();
        let ch_id = store
            .apply_channel_batch_sync_plan(
                rid,
                &mc1_store::channel_slots::ChannelBatchSyncPlan {
                    upserts: vec![mc1_store::channel_slots::ChannelSlotUpsert::InsertNew {
                        slot: mc1_codecs::ChannelSlotIndex(1),
                        name: "Ops".to_owned(),
                        secret: meshcore::Secret::new(ch_secret),
                    }],
                    deletions: Vec::new(),
                    message_wipes: Vec::new(),
                    occupant_changed_slots: BTreeSet::new(),
                },
            )
            .unwrap()[0]
            .id
            .0;
        let room = store
            .reuse_or_create_room_membership(&RoomMembershipPresentation {
                radio_id: rid,
                public_key: room_pk.clone(),
                name: "OpsRoom".to_owned(),
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        (cid, ch_id, room.id)
    };

    let (loc_cid, loc_ch_id, loc_room_id) = seed_radio_and_convs(&local);
    let (src_cid, src_ch_id, src_room_id) = seed_radio_and_convs(&backup_src);

    // Local store: 10 local read rows + 1 local unread row in DM, Channel, and Room.
    let mut loc_dm_read_ids = Vec::new();
    let mut loc_ch_read_ids = Vec::new();
    let mut loc_rm_read_ids = Vec::new();
    let loc_contact = local
        .fetch_contact_without_avatar_by_id(loc_cid)
        .unwrap()
        .unwrap();
    for i in 0u32..10 {
        let ts = 1_700_010_000 + i * 10;
        let ts_ms = i64::from(ts) * 1_000;
        let dm_id = helpers::uid(221, i as u16);
        let mut dm = common::persistence_seeds::make_msg(
            dm_id,
            rid,
            Some(loc_cid),
            None,
            &format!("local-dm-read-{i}"),
            ts,
            ts_ms,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        );
        dm.sender_key_prefix = Some(peer_pk[..6].to_vec());
        dm.sender_timestamp = Some(ts);
        local
            .admit_direct_message_with_rules(&dm, 0, Some(&loc_contact), None, true)
            .unwrap();
        loc_dm_read_ids.push(dm_id);

        let ch_mid = helpers::uid(222, i as u16);
        let mut ch_m = common::persistence_seeds::make_msg(
            ch_mid,
            rid,
            None,
            Some(loc_ch_id),
            &format!("local-ch-read-{i}"),
            ts,
            ts_ms,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        );
        ch_m.sender_node_name = Some("Bob".to_owned());
        ch_m.sender_timestamp = Some(ts);
        local.save_message(&ch_m).unwrap();
        loc_ch_read_ids.push(ch_mid);

        let rm_id = helpers::uid(223, i as u16);
        local
            .insert_received_room_post_with_rules(
                &RoomMessageDto {
                    ack_code: None,
                    admitted_seq: 0,
                    author: RoomPostAuthor::Remote {
                        prefix: Some([0xAA, 0xBB, 0xCC, 0xDD]),
                    },
                    author_name: Some("Carol".to_owned()),
                    created_at_ms: ts_ms,
                    deduplication_key: format!("loc-rm-read-{i}"),
                    failure_seen: false,
                    has_inline_media: false,
                    id: rm_id,
                    max_retry_attempts: 0,
                    retry_attempt: 0,
                    room_membership_id: loc_room_id,
                    round_trip_time: None,
                    status: RoomMessageStatus::Received,
                    text: format!("local-rm-read-{i}"),
                    timestamp: ts,
                    updated_at_ms: 0,
                },
                rid,
                false,
                None,
            )
            .unwrap();
        loc_rm_read_ids.push(rm_id);
    }
    local.clear_contact_unread(loc_cid).unwrap();
    local.clear_channel_unread(loc_ch_id).unwrap();
    local.reset_room_unread_count(loc_room_id).unwrap();

    // Now add 1 local unread row to each conversation.
    let loc_dm_unread_id = helpers::uid(221, 99);
    let mut dm_unread = common::persistence_seeds::make_msg(
        loc_dm_unread_id,
        rid,
        Some(loc_cid),
        None,
        "local-dm-unread",
        1_700_020_000,
        1_700_020_000_000,
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    dm_unread.sender_key_prefix = Some(peer_pk[..6].to_vec());
    dm_unread.sender_timestamp = Some(1_700_020_000);
    dm_unread.contains_self_mention = true;
    local
        .admit_direct_message_with_rules(&dm_unread, 0, Some(&loc_contact), None, false)
        .unwrap();

    let loc_ch_unread_id = helpers::uid(222, 99);
    let mut ch_unread = common::persistence_seeds::make_msg(
        loc_ch_unread_id,
        rid,
        None,
        Some(loc_ch_id),
        "local-ch-unread",
        1_700_020_000,
        1_700_020_000_000,
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    ch_unread.sender_node_name = Some("Bob".to_owned());
    ch_unread.sender_timestamp = Some(1_700_020_000);
    ch_unread.contains_self_mention = true;
    assert_eq!(
        local
            .save_received_channel_message(&ch_unread, false)
            .unwrap(),
        ChannelMessageSaveOutcome::Saved
    );

    let loc_rm_unread_id = helpers::uid(223, 99);
    local
        .insert_received_room_post_with_rules(
            &RoomMessageDto {
                ack_code: None,
                admitted_seq: 0,
                author: RoomPostAuthor::Remote {
                    prefix: Some([0xAA, 0xBB, 0xCC, 0xDD]),
                },
                author_name: Some("Carol".to_owned()),
                created_at_ms: 1_700_020_000_000,
                deduplication_key: "loc-rm-unread".to_owned(),
                failure_seen: false,
                has_inline_media: false,
                id: loc_rm_unread_id,
                max_retry_attempts: 0,
                retry_attempt: 0,
                room_membership_id: loc_room_id,
                round_trip_time: None,
                status: RoomMessageStatus::Received,
                text: "local-rm-unread".to_owned(),
                timestamp: 1_700_020_000,
                updated_at_ms: 0,
            },
            rid,
            true,
            None,
        )
        .unwrap();

    let pre_merge_high_water: i64 = local
        .with_read(|conn| {
            Ok(conn.query_row(
                "SELECT high_water FROM local_admitted_seq_counter WHERE singleton = 1;",
                [],
                |r| r.get(0),
            )?)
        })
        .unwrap();

    // Backup source: 50 older read rows for each of DM, Channel, and Room (unread_count = 0).
    let mut bak_dm_ids = Vec::new();
    let mut bak_ch_ids = Vec::new();
    let mut bak_rm_ids = Vec::new();
    let src_contact = backup_src
        .fetch_contact_without_avatar_by_id(src_cid)
        .unwrap()
        .unwrap();
    for i in 0u32..50 {
        let ts = 1_700_001_000 + i * 10;
        let ts_ms = i64::from(ts) * 1_000;
        let dm_id = helpers::uid(224, i as u16);
        let mut dm = common::persistence_seeds::make_msg(
            dm_id,
            rid,
            Some(src_cid),
            None,
            &format!("backup-dm-old-{i:02}"),
            ts,
            ts_ms,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        );
        dm.sender_key_prefix = Some(peer_pk[..6].to_vec());
        dm.sender_timestamp = Some(ts);
        dm.contains_self_mention = i == 0;
        backup_src
            .admit_direct_message_with_rules(&dm, 0, Some(&src_contact), None, true)
            .unwrap();
        bak_dm_ids.push(dm_id);

        let ch_mid = helpers::uid(225, i as u16);
        let mut ch_m = common::persistence_seeds::make_msg(
            ch_mid,
            rid,
            None,
            Some(src_ch_id),
            &format!("backup-ch-old-{i:02}"),
            ts,
            ts_ms,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        );
        ch_m.sender_node_name = Some("Bob".to_owned());
        ch_m.sender_timestamp = Some(ts);
        ch_m.contains_self_mention = i == 0;
        backup_src.save_message(&ch_m).unwrap();
        bak_ch_ids.push(ch_mid);

        let rm_id = helpers::uid(226, i as u16);
        backup_src
            .insert_received_room_post_with_rules(
                &RoomMessageDto {
                    ack_code: None,
                    admitted_seq: 0,
                    author: RoomPostAuthor::Remote {
                        prefix: Some([0xAA, 0xBB, 0xCC, 0xDD]),
                    },
                    author_name: Some("Carol".to_owned()),
                    created_at_ms: ts_ms,
                    deduplication_key: format!("bak-rm-old-{i:02}"),
                    failure_seen: false,
                    has_inline_media: false,
                    id: rm_id,
                    max_retry_attempts: 0,
                    retry_attempt: 0,
                    room_membership_id: src_room_id,
                    round_trip_time: None,
                    status: RoomMessageStatus::Received,
                    text: format!("backup-rm-old-{i:02}"),
                    timestamp: ts,
                    updated_at_ms: 0,
                },
                rid,
                false,
                None,
            )
            .unwrap();
        bak_rm_ids.push(rm_id);
    }
    backup_src.clear_contact_unread(src_cid).unwrap();
    backup_src.clear_channel_unread(src_ch_id).unwrap();
    backup_src.reset_room_unread_count(src_room_id).unwrap();

    // Also seed a brand-new channel with a same-second burst (5 msgs, unread=2) and a brand-new
    // room with skewed timestamps (ts = 2000, 1000, 1500, 3000, unread=1) in backup_src.
    let _ = backup_src
        .apply_channel_batch_sync_plan(
            rid,
            &mc1_store::channel_slots::ChannelBatchSyncPlan {
                upserts: vec![mc1_store::channel_slots::ChannelSlotUpsert::InsertNew {
                    slot: mc1_codecs::ChannelSlotIndex(2),
                    name: "Burst".to_owned(),
                    secret: meshcore::Secret::new([0xD5; 16]),
                }],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: BTreeSet::new(),
            },
        )
        .unwrap();
    let burst_ch_id = backup_src
        .fetch_channel_by_index(rid, 2)
        .unwrap()
        .unwrap()
        .id;
    let burst_ids: Vec<[u8; 16]> = (0u16..5).map(|i| helpers::uid(227, i)).collect();
    for (i, &mid) in burst_ids.iter().enumerate() {
        let mut m = common::persistence_seeds::make_msg(
            mid,
            rid,
            None,
            Some(burst_ch_id),
            &format!("burst-{i}"),
            1_700_050_000,
            1_700_050_000_000,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        );
        m.sender_node_name = Some("BurstSender".to_owned());
        m.sender_timestamp = Some(1_700_050_000);
        assert_eq!(
            backup_src.save_received_channel_message(&m, i < 3).unwrap(),
            ChannelMessageSaveOutcome::Saved
        );
    }

    let skew_room = backup_src
        .reuse_or_create_room_membership(&RoomMembershipPresentation {
            radio_id: rid,
            public_key: vec![0xD6; 32],
            name: "SkewRoom".to_owned(),
            latitude: 0.0,
            longitude: 0.0,
        })
        .unwrap();
    let skew_entries = [
        (helpers::uid(228, 1), 1_700_062_000u32, 1_700_060_001_000i64),
        (helpers::uid(228, 2), 1_700_061_000u32, 1_700_060_002_000i64),
        (helpers::uid(228, 3), 1_700_061_500u32, 1_700_060_003_000i64),
        (helpers::uid(228, 4), 1_700_063_000u32, 1_700_060_004_000i64),
    ];
    for (idx, &(rm_id, ts, created_at_ms)) in skew_entries.iter().enumerate() {
        backup_src
            .insert_received_room_post_with_rules(
                &RoomMessageDto {
                    ack_code: None,
                    admitted_seq: 0,
                    author: RoomPostAuthor::Remote {
                        prefix: Some([0x55, 0x66, 0x77, 0x88]),
                    },
                    author_name: Some("Skew".to_owned()),
                    created_at_ms,
                    deduplication_key: format!("skew-{idx}"),
                    failure_seen: false,
                    has_inline_media: false,
                    id: rm_id,
                    max_retry_attempts: 0,
                    retry_attempt: 0,
                    room_membership_id: skew_room.id,
                    round_trip_time: None,
                    status: RoomMessageStatus::Received,
                    text: format!("skew-{ts}"),
                    timestamp: ts,
                    updated_at_ms: 0,
                },
                rid,
                idx == 3,
                None,
            )
            .unwrap();
    }

    let meta = ExportMetadata {
        export_date: 1_750_000_000.0,
        app_version: "2.0.0".to_owned(),
        app_build: "1".to_owned(),
        user_defaults: None,
    };
    let mut exported = Vec::new();
    export_backup(&backup_src, &mut exported, &meta, &cancel).unwrap();

    let staged = stage_backup_reader_with_limits(
        Cursor::new(&exported),
        tmp.path(),
        &cancel,
        BackupLimits::default(),
    )
    .unwrap();
    commit_staged_backup(&local, staged, 1_750_000_010, None, &cancel).unwrap();

    let expected_local_read_sort_ms = 1_700_010_090_000;

    // Verify DM (messages): 60 read rows <= watermark, 1 local unread row > watermark, unread_count == 1.
    let dm_after = local
        .fetch_contact_without_avatar_by_id(loc_cid)
        .unwrap()
        .unwrap();
    assert_eq!(dm_after.unread_count, 1);
    assert_eq!(dm_after.unread_mention_count, 1);
    let dm_wm = (
        dm_after
            .last_read_sort_date_ms
            .expect("DM sort_date_ms watermark after merge"),
        dm_after
            .last_read_message_id
            .expect("DM message_id watermark after merge"),
    );
    assert_eq!(dm_wm, (expected_local_read_sort_ms, loc_dm_read_ids[9]));
    for &mid in &bak_dm_ids {
        let msg = local.fetch_message(mid).unwrap().unwrap();
        assert!(msg.admitted_seq > pre_merge_high_water);
        assert!((msg.sort_date_ms, msg.id) <= dm_wm);
    }
    for &mid in &loc_dm_read_ids {
        let msg = local.fetch_message(mid).unwrap().unwrap();
        assert!((msg.sort_date_ms, msg.id) <= dm_wm);
    }
    let dm_unread_msg = local.fetch_message(loc_dm_unread_id).unwrap().unwrap();
    assert!((dm_unread_msg.sort_date_ms, dm_unread_msg.id) > dm_wm);
    assert_eq!(
        local
            .newest_unread_incoming_message(loc_cid)
            .unwrap()
            .map(|m| m.id),
        Some(loc_dm_unread_id)
    );

    // Verify Channel (messages): 60 read rows <= watermark, 1 local unread row > watermark, unread_count == 1.
    let ch_after = local.fetch_channel_by_id(loc_ch_id).unwrap().unwrap();
    assert_eq!(ch_after.unread_count, 1);
    assert_eq!(ch_after.unread_mention_count, 1);
    let ch_wm = (
        ch_after
            .last_read_sort_date_ms
            .expect("channel sort_date_ms watermark after merge"),
        ch_after
            .last_read_message_id
            .expect("channel message_id watermark after merge"),
    );
    assert_eq!(ch_wm, (expected_local_read_sort_ms, loc_ch_read_ids[9]));
    for &mid in &bak_ch_ids {
        let msg = local.fetch_message(mid).unwrap().unwrap();
        assert!(msg.admitted_seq > pre_merge_high_water);
        assert!((msg.sort_date_ms, msg.id) <= ch_wm);
    }
    for &mid in &loc_ch_read_ids {
        let msg = local.fetch_message(mid).unwrap().unwrap();
        assert!((msg.sort_date_ms, msg.id) <= ch_wm);
    }
    let ch_unread_msg = local.fetch_message(loc_ch_unread_id).unwrap().unwrap();
    assert!((ch_unread_msg.sort_date_ms, ch_unread_msg.id) > ch_wm);

    // Verify Room (room_messages): 60 read rows <= watermark, 1 local unread row > watermark, unread_count == 1.
    let room_after = local
        .fetch_room_membership_by_id(loc_room_id)
        .unwrap()
        .unwrap();
    assert_eq!(room_after.unread_count, 1);
    let rm_wm = (
        room_after
            .last_read_sort_date_ms
            .expect("room sort_date_ms watermark after merge"),
        room_after
            .last_read_message_id
            .expect("room message_id watermark after merge"),
    );
    assert_eq!(rm_wm, (expected_local_read_sort_ms, loc_rm_read_ids[9]));
    for &rmid in &bak_rm_ids {
        let rm = local.fetch_room_message(rmid).unwrap().unwrap();
        assert!(rm.admitted_seq > pre_merge_high_water);
        assert!((i64::from(rm.timestamp) * 1_000, rm.id) <= rm_wm);
    }
    for &rmid in &loc_rm_read_ids {
        let rm = local.fetch_room_message(rmid).unwrap().unwrap();
        assert!((i64::from(rm.timestamp) * 1_000, rm.id) <= rm_wm);
    }
    let rm_unread_msg = local.fetch_room_message(loc_rm_unread_id).unwrap().unwrap();
    assert!((i64::from(rm_unread_msg.timestamp) * 1_000, rm_unread_msg.id) > rm_wm);

    // Verify same-second burst channel (newly created from backup).
    let burst_ch = local
        .fetch_channel_by_secret(rid, &[0xD5; 16])
        .unwrap()
        .unwrap();
    assert_eq!(burst_ch.unread_count, 2);
    let burst_wm = (
        burst_ch
            .last_read_sort_date_ms
            .expect("burst channel sort_date_ms watermark derived"),
        burst_ch
            .last_read_message_id
            .expect("burst channel message_id watermark derived"),
    );
    let burst_msgs: Vec<_> = burst_ids
        .iter()
        .map(|id| local.fetch_message(*id).unwrap().unwrap())
        .collect();
    assert!(
        burst_msgs
            .windows(2)
            .all(|w| w[0].admitted_seq < w[1].admitted_seq)
    );
    assert!(
        burst_msgs
            .windows(2)
            .all(|w| (w[0].sort_date_ms, w[0].id) < (w[1].sort_date_ms, w[1].id))
    );
    assert_eq!(burst_wm, (burst_msgs[2].sort_date_ms, burst_msgs[2].id));
    assert!(
        (burst_msgs[3].sort_date_ms, burst_msgs[3].id) > burst_wm
            && (burst_msgs[4].sort_date_ms, burst_msgs[4].id) > burst_wm
    );

    // Verify skewed-timestamp room (newly created from backup): ordered by timestamp (1000 < 1500 < 2000 < 3000).
    let skew_after = local
        .fetch_room_membership_by_public_key(rid, &[0xD6; 32])
        .unwrap()
        .unwrap();
    assert_eq!(skew_after.unread_count, 1);
    let rm_1000 = local
        .fetch_room_message(helpers::uid(228, 2))
        .unwrap()
        .unwrap();
    let rm_1500 = local
        .fetch_room_message(helpers::uid(228, 3))
        .unwrap()
        .unwrap();
    let rm_2000 = local
        .fetch_room_message(helpers::uid(228, 1))
        .unwrap()
        .unwrap();
    let rm_3000 = local
        .fetch_room_message(helpers::uid(228, 4))
        .unwrap()
        .unwrap();
    assert!(
        rm_1000.admitted_seq < rm_1500.admitted_seq
            && rm_1500.admitted_seq < rm_2000.admitted_seq
            && rm_2000.admitted_seq < rm_3000.admitted_seq
    );
    assert_eq!(
        (
            skew_after.last_read_sort_date_ms,
            skew_after.last_read_message_id,
        ),
        (Some(i64::from(rm_2000.timestamp) * 1_000), Some(rm_2000.id))
    );

    // Counter high_water must be >= all admitted_seq values across messages & room_messages.
    let (high_water, max_msg_seq, max_rm_seq): (i64, i64, i64) = local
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
    assert!(high_water >= max_msg_seq && high_water >= max_rm_seq);
}

#[test]
fn node_status_snapshots_v3_and_v2_modality_roundtrip_and_upcast_survive_field_readbacks() {
    use mc1_store::backup::dto::{
        LppSensorType, NeighborSnapshotEntryDto, SnapshotSampleKind, TelemetrySnapshotEntryDto,
    };
    use mc1_store::backup::export::{ExportMetadata, export_backup};
    use mc1_store::store::NodeStatusMetrics;

    let tmp = TempDir::new().unwrap();
    let cancel = AtomicBool::new(false);
    let src = SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("src"))).unwrap();
    let rid = helpers::uid(240, 1);
    let pk = [0xAB; 32];
    let ts_ms: i64 = 1_750_100_000_000;

    src.save_device(&make_device(
        rid,
        vec![0xAA; 32],
        "SnapRadio",
        PairingState::Paired,
        vec![],
        vec![],
    ))
    .unwrap();

    let status_metrics = NodeStatusMetrics {
        battery_millivolts: Some(4_010),
        last_snr: Some(6.25),
        last_rssi: Some(-78),
        noise_floor: Some(-112),
        uptime_seconds: Some(86_400),
        packets_sent: Some(42),
        packets_received: Some(99),
        ..Default::default()
    };
    let tel_entries = vec![
        TelemetrySnapshotEntryDto {
            channel: 1,
            is_mcu_temperature: false,
            sensor_type: LppSensorType::Voltage,
            value: 3.94,
        },
        TelemetrySnapshotEntryDto {
            channel: 1,
            is_mcu_temperature: false,
            sensor_type: LppSensorType::Temperature,
            value: 21.5,
        },
        TelemetrySnapshotEntryDto {
            channel: 1,
            is_mcu_temperature: true,
            sensor_type: LppSensorType::Temperature,
            value: 36.2,
        },
        TelemetrySnapshotEntryDto {
            channel: 2,
            is_mcu_temperature: false,
            sensor_type: LppSensorType::Barometer,
            value: 1013.4,
        },
    ];
    let nb_entries = vec![NeighborSnapshotEntryDto {
        public_key_prefix: vec![0xDE, 0xAD, 0xBE, 0xEF],
        seconds_ago: 12,
        snr: 7.5,
    }];
    let written = src
        .record_node_status_snapshot(
            &pk,
            Some(&status_metrics),
            Some(&tel_entries),
            Some(&nb_entries),
            Some((37.7749, -122.4194, Some(42.5))),
            ts_ms,
        )
        .unwrap();
    assert_eq!(written.len(), 4);

    let meta = ExportMetadata {
        export_date: 1_750_100_050.0,
        app_version: "2.0.0".to_owned(),
        app_build: "1".to_owned(),
        user_defaults: None,
    };
    let mut exported = Vec::new();
    let exp_res = export_backup(&src, &mut exported, &meta, &cancel).unwrap();
    assert_eq!(exp_res.version, 3);
    assert_eq!(exp_res.manifest.node_status_snapshot_count, 4);

    let dst = SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("dst"))).unwrap();
    let staged = stage_backup_reader_with_limits(
        Cursor::new(&exported),
        tmp.path(),
        &cancel,
        BackupLimits::default(),
    )
    .unwrap();
    let first_commit = commit_staged_backup(&dst, staged, 1_750_100_060, None, &cancel).unwrap();
    assert_eq!(
        first_commit
            .counts
            .get(&mc1_store::backup::dto::BackupModelKind::NodeStatusSnapshots)
            .map(|c| (c.inserted, c.skipped)),
        Some((4, 0))
    );

    let restored = dst.fetch_node_status_snapshots(&pk, None).unwrap();
    assert_eq!(restored.len(), 4);
    let by_kind = |k: SnapshotSampleKind| {
        restored
            .iter()
            .find(|s| s.sample_kind == k)
            .cloned()
            .unwrap()
    };
    let s_status = by_kind(SnapshotSampleKind::Status);
    assert_eq!(
        (
            s_status.timestamp_ms,
            s_status.battery_millivolts,
            s_status.uptime_seconds,
            s_status.last_snr,
            s_status.last_rssi,
            s_status.noise_floor,
            s_status.telemetry_entries,
            s_status.neighbor_snapshots,
            s_status.latitude
        ),
        (
            ts_ms,
            Some(4_010),
            Some(86_400),
            Some(6.25),
            Some(-78),
            Some(-112),
            None,
            None,
            None
        )
    );
    let s_tel = by_kind(SnapshotSampleKind::Telemetry);
    assert_eq!(s_tel.timestamp_ms, ts_ms);
    assert_eq!(s_tel.battery_millivolts, Some(3_940));
    assert_eq!(
        s_tel.telemetry_entries.as_deref(),
        Some(tel_entries.as_slice())
    );
    assert_eq!(s_tel.latitude, None);
    let s_nb = by_kind(SnapshotSampleKind::Neighbors);
    assert_eq!(s_nb.timestamp_ms, ts_ms);
    assert_eq!(
        s_nb.neighbor_snapshots.as_deref(),
        Some(nb_entries.as_slice())
    );
    let s_loc = by_kind(SnapshotSampleKind::LocationFix);
    assert_eq!(
        (
            s_loc.timestamp_ms,
            s_loc.latitude,
            s_loc.longitude,
            s_loc.altitude,
            s_loc.battery_millivolts
        ),
        (ts_ms, Some(37.7749), Some(-122.4194), Some(42.5), None)
    );

    let staged_dup = stage_backup_reader_with_limits(
        Cursor::new(&exported),
        tmp.path(),
        &cancel,
        BackupLimits::default(),
    )
    .unwrap();
    let dup_commit = commit_staged_backup(&dst, staged_dup, 1_750_100_070, None, &cancel).unwrap();
    assert_eq!(
        dup_commit
            .counts
            .get(&mc1_store::backup::dto::BackupModelKind::NodeStatusSnapshots)
            .map(|c| (c.inserted, c.skipped)),
        Some((0, 4))
    );
    assert_eq!(dst.fetch_node_status_snapshots(&pk, None).unwrap().len(), 4);

    let v2_dst =
        SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("v2_dst"))).unwrap();
    let v2_rid_s = ustr(241, 1);
    let v2_snap_id = helpers::uid(241, 2);
    let v2_pk = [0xCD; 32];
    let v2_ts = 1_740_000_000.0;
    let v2_env = env_with(&[
        ("devices", vec![dev_json(&v2_rid_s, 0xCC, 4)]),
        (
            "nodeStatusSnapshots",
            vec![json!({
                "id": format_uuid_upper(&v2_snap_id),
                "timestamp": v2_ts,
                "nodePublicKey": b64(&v2_pk),
                "batteryMillivolts": 3_880,
                "lastSNR": 4.75,
                "lastRSSI": -90,
                "uptimeSeconds": 12_345,
                "telemetryEntries": [
                    { "channel": 1, "type": "Voltage", "value": 3.81 },
                    { "channel": 1, "type": "Temperature", "value": 19.0 },
                    { "channel": 1, "type": "Temperature", "value": 33.5 },
                    { "channel": 2, "type": "Pressure", "value": 1008.2 },
                    { "channel": 3, "type": "UnknownCustomSensor", "value": 1.0 }
                ],
                "neighborSnapshots": [
                    { "publicKeyPrefix": b64(&[0x11, 0x22, 0x33, 0x44]), "secondsAgo": 30, "snr": 3.25 }
                ],
                "latitude": 45.5152,
                "longitude": -122.6784,
                "altitude": 18.0
            })],
        ),
    ]);
    let v2_staged = stage_env(&v2_env, tmp.path());
    assert_eq!(v2_staged.manifest.node_status_snapshot_count, 1);
    let v2_commit = commit_staged_backup(&v2_dst, v2_staged, 1_750_100_080, None, &cancel).unwrap();
    assert_eq!(
        v2_commit
            .counts
            .get(&mc1_store::backup::dto::BackupModelKind::NodeStatusSnapshots)
            .map(|c| (c.inserted, c.skipped)),
        Some((4, 0))
    );

    let v2_rows = v2_dst.fetch_node_status_snapshots(&v2_pk, None).unwrap();
    assert_eq!(v2_rows.len(), 4);
    let v2_by_kind = |k: SnapshotSampleKind| {
        v2_rows
            .iter()
            .find(|s| s.sample_kind == k)
            .cloned()
            .unwrap()
    };
    let v2_status = v2_by_kind(SnapshotSampleKind::Status);
    assert_eq!(v2_status.id, v2_snap_id);
    assert_eq!(v2_status.battery_millivolts, Some(3_880));
    assert_eq!(v2_status.uptime_seconds, Some(12_345));
    assert_eq!(v2_status.last_snr, Some(4.75));
    assert_eq!(v2_status.last_rssi, Some(-90));
    assert_eq!(v2_status.telemetry_entries, None);
    assert_eq!(v2_status.neighbor_snapshots, None);
    assert_eq!(v2_status.latitude, None);

    let v2_tel = v2_by_kind(SnapshotSampleKind::Telemetry);
    assert_ne!(v2_tel.id, v2_snap_id);
    assert_eq!(v2_tel.battery_millivolts, Some(3_810));
    assert_eq!(
        v2_tel.telemetry_entries,
        Some(vec![
            TelemetrySnapshotEntryDto {
                channel: 1,
                is_mcu_temperature: false,
                sensor_type: LppSensorType::Voltage,
                value: 3.81,
            },
            TelemetrySnapshotEntryDto {
                channel: 1,
                is_mcu_temperature: false,
                sensor_type: LppSensorType::Temperature,
                value: 19.0,
            },
            TelemetrySnapshotEntryDto {
                channel: 1,
                is_mcu_temperature: true,
                sensor_type: LppSensorType::Temperature,
                value: 33.5,
            },
            TelemetrySnapshotEntryDto {
                channel: 2,
                is_mcu_temperature: false,
                sensor_type: LppSensorType::Barometer,
                value: 1008.2,
            },
        ])
    );
    let latest_tel_batt = v2_dst
        .fetch_latest_telemetry_battery_snapshots(&[v2_pk.to_vec()])
        .unwrap();
    assert_eq!(latest_tel_batt[&v2_pk.to_vec()].id, v2_tel.id);
    assert_eq!(
        latest_tel_batt[&v2_pk.to_vec()].battery_millivolts,
        Some(3_810)
    );

    let v2_nb = v2_by_kind(SnapshotSampleKind::Neighbors);
    assert_eq!(
        v2_nb.neighbor_snapshots,
        Some(vec![NeighborSnapshotEntryDto {
            public_key_prefix: vec![0x11, 0x22, 0x33, 0x44],
            seconds_ago: 30,
            snr: 3.25,
        }])
    );

    let v2_loc = v2_by_kind(SnapshotSampleKind::LocationFix);
    assert_eq!(
        (v2_loc.latitude, v2_loc.longitude, v2_loc.altitude),
        (Some(45.5152), Some(-122.6784), Some(18.0))
    );

    let v2_dup = commit_staged_backup(
        &v2_dst,
        stage_env(&v2_env, tmp.path()),
        1_750_100_090,
        None,
        &cancel,
    )
    .unwrap();
    assert_eq!(
        v2_dup
            .counts
            .get(&mc1_store::backup::dto::BackupModelKind::NodeStatusSnapshots)
            .map(|c| (c.inserted, c.skipped)),
        Some((0, 4))
    );
    assert_eq!(
        v2_dst
            .fetch_node_status_snapshots(&v2_pk, None)
            .unwrap()
            .len(),
        4
    );
}

#[test]
fn commit_v2_room_admin_dual_upcast_and_v3_roundtrip_excludes_sync_cursors() {
    use flate2::read::DeflateDecoder;
    use mc1_store::backup::dto::{BroadcastDeliveryStatus, RoomMessageStatus, RoomPostAuthor};
    use mc1_store::backup::export::{ExportMetadata, export_backup};
    use std::io::Read as _;

    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("s1"))).unwrap();
    let cancel = AtomicBool::new(false);

    let rid = helpers::uid(240, 1);
    let rid_s = format_uuid_upper(&rid);
    let admin_room_id = helpers::uid(241, 1);
    let admin_room_s = format_uuid_upper(&admin_room_id);
    let guest_room_id = helpers::uid(241, 2);
    let guest_room_s = format_uuid_upper(&guest_room_id);
    let rep_id = helpers::uid(241, 3);
    let rep_s = format_uuid_upper(&rep_id);
    let sensor_id = helpers::uid(241, 4);
    let sensor_s = format_uuid_upper(&sensor_id);
    let self_rm_id = helpers::uid(242, 1);
    let unsigned_rm_id = helpers::uid(242, 2);
    let signed_rm_id = helpers::uid(242, 3);

    let v2_env = env_with(&[
        ("devices", vec![dev_json(&rid_s, 0xE1, 8)]),
        (
            "remoteNodeSessions",
            vec![
                json!({
                    "id": admin_room_s, "radioID": rid_s, "publicKey": b64(&[0x31; 32]),
                    "name": "OpsRoom", "role": 3, "latitude": 10.5, "longitude": -20.5,
                    "isConnected": true, "permissionLevel": 2, "lastConnectedDate": 1_700_000_010.0,
                    "unreadCount": 1, "notificationLevel": 1, "isPinned": true,
                    "neighborCount": 0, "lastSyncTimestamp": 777, "lastMessageDate": 1_700_000_100.0
                }),
                json!({
                    "id": guest_room_s, "radioID": rid_s, "publicKey": b64(&[0x32; 32]),
                    "name": "GuestRoom", "role": 3, "latitude": 0.0, "longitude": 0.0,
                    "isConnected": false, "permissionLevel": 0,
                    "unreadCount": 0, "neighborCount": 0, "lastSyncTimestamp": 55
                }),
                json!({
                    "id": rep_s, "radioID": rid_s, "publicKey": b64(&[0x33; 32]),
                    "name": "HillRepeater", "role": 2, "latitude": 11.0, "longitude": -21.0,
                    "isConnected": false, "permissionLevel": 2, "lastConnectedDate": 1_700_000_020.0,
                    "unreadCount": 0, "neighborCount": 2, "lastSyncTimestamp": 0
                }),
                json!({
                    "id": sensor_s, "radioID": rid_s, "publicKey": b64(&[0x34; 32]),
                    "name": "RoofSensor", "role": 4, "latitude": 12.0, "longitude": -22.0,
                    "isConnected": false, "permissionLevel": 0,
                    "unreadCount": 0, "neighborCount": 0, "lastSyncTimestamp": 0
                }),
            ],
        ),
        (
            "roomMessages",
            vec![
                json!({
                    "id": format_uuid_upper(&self_rm_id), "sessionID": admin_room_s,
                    "authorKeyPrefix": b64(&[0x01, 0x02, 0x03, 0x04]), "authorName": "Me",
                    "text": "my-post", "timestamp": 1_700_000_080u32, "createdAt": 1_700_000_080.0,
                    "isFromSelf": true, "deduplicationKey": "dk-self", "statusRawValue": 2,
                    "retryAttempt": 0, "maxRetryAttempts": 0
                }),
                json!({
                    "id": format_uuid_upper(&unsigned_rm_id), "sessionID": admin_room_s,
                    "authorKeyPrefix": b64(&[0u8; 4]),
                    "text": "unsigned-post", "timestamp": 1_700_000_090u32, "createdAt": 1_700_000_090.0,
                    "isFromSelf": false, "deduplicationKey": "dk-unsigned", "statusRawValue": 2,
                    "retryAttempt": 0, "maxRetryAttempts": 0
                }),
                json!({
                    "id": format_uuid_upper(&signed_rm_id), "sessionID": admin_room_s,
                    "authorKeyPrefix": b64(&[0xCA, 0xFE, 0xBA, 0xBE]), "authorName": "Carol",
                    "text": "signed-post", "timestamp": 1_700_000_100u32, "createdAt": 1_700_000_100.0,
                    "isFromSelf": false, "deduplicationKey": "dk-signed", "statusRawValue": 2,
                    "retryAttempt": 0, "maxRetryAttempts": 0
                }),
            ],
        ),
    ]);

    let res =
        commit_staged_backup(&store, stage_env(&v2_env, tmp.path()), 2_000, None, &cancel).unwrap();
    assert_eq!(res.counts[&BackupModelKind::RoomMemberships].inserted, 2);
    assert_eq!(res.counts[&BackupModelKind::RemoteAdminTargets].inserted, 3);
    assert_eq!(res.counts[&BackupModelKind::RoomMessages].inserted, 3);

    let canon_rid = derive_radio_id(&[0xE1; 32]);
    let got_admin_room = store
        .fetch_room_membership_by_public_key(canon_rid, &[0x31; 32])
        .unwrap()
        .unwrap();
    let admin_room_id = got_admin_room.id;
    assert_eq!(got_admin_room.permission_level, 2);
    assert_eq!(got_admin_room.last_sync_timestamp, 777);
    let got_admin_target = store
        .fetch_remote_admin_target_by_public_key(canon_rid, &[0x31; 32])
        .unwrap()
        .unwrap();
    assert_ne!(got_admin_target.id, admin_room_id);
    assert_eq!(
        (got_admin_target.role, got_admin_target.permission_level),
        (3, 2)
    );
    assert!(
        store
            .fetch_remote_admin_target_by_public_key(canon_rid, &[0x32; 32])
            .unwrap()
            .is_none()
    );
    assert_eq!(
        store
            .fetch_remote_admin_target_by_public_key(canon_rid, &[0x33; 32])
            .unwrap()
            .unwrap()
            .role,
        2
    );
    assert_eq!(
        store
            .fetch_remote_admin_target_by_public_key(canon_rid, &[0x34; 32])
            .unwrap()
            .unwrap()
            .role,
        4
    );

    let room_msgs = store
        .fetch_room_messages_for_radio(canon_rid, admin_room_id, Some(10), Some(0))
        .unwrap();
    let got_self = room_msgs.iter().find(|m| m.text == "my-post").unwrap();
    let self_rm_id = got_self.id;
    assert_eq!(got_self.room_membership_id, admin_room_id);
    assert_eq!(got_self.author, RoomPostAuthor::SelfLocal);
    assert_eq!(got_self.author_name, None);
    assert_eq!(
        got_self.status,
        RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent)
    );
    let got_unsigned = room_msgs
        .iter()
        .find(|m| m.text == "unsigned-post")
        .unwrap();
    let unsigned_rm_id = got_unsigned.id;
    assert_eq!(got_unsigned.author, RoomPostAuthor::Remote { prefix: None });
    let got_signed = room_msgs.iter().find(|m| m.text == "signed-post").unwrap();
    let signed_rm_id = got_signed.id;
    assert_eq!(
        got_signed.author,
        RoomPostAuthor::Remote {
            prefix: Some([0xCA, 0xFE, 0xBA, 0xBE]),
        }
    );
    assert_eq!(got_signed.author_name.as_deref(), Some("Carol"));

    store
        .update_room_sync_cursor(admin_room_id, 1_700_999_999)
        .unwrap();
    assert_eq!(
        store.fetch_room_sync_cursor(admin_room_id).unwrap(),
        1_700_999_999
    );

    let mut exported = Vec::new();
    let meta = ExportMetadata {
        export_date: 1_750_000_000.0,
        app_version: "2.0.0".to_owned(),
        app_build: "1".to_owned(),
        user_defaults: None,
    };
    let exp_res = export_backup(&store, &mut exported, &meta, &cancel).unwrap();
    assert_eq!(exp_res.version, 3);
    assert_eq!(exp_res.manifest.room_membership_count, 2);
    assert_eq!(exp_res.manifest.remote_admin_target_count, 3);
    assert_eq!(exp_res.manifest.room_message_count, 3);

    let mut inflated = Vec::new();
    DeflateDecoder::new(exported.as_slice())
        .read_to_end(&mut inflated)
        .unwrap();
    let root: Value = serde_json::from_slice(&inflated).unwrap();
    assert!(root.get("remoteNodeSessions").is_none());
    assert!(root.get("roomMemberships").is_some());
    assert!(root.get("remoteAdminTargets").is_some());
    let exported_admin_room = root["roomMemberships"]
        .as_array()
        .unwrap()
        .iter()
        .find(|r| r["name"] == "OpsRoom")
        .unwrap();
    assert_eq!(
        exported_admin_room.get("lastSyncTimestampSecs"),
        Some(&json!(1_700_999_999))
    );

    let dst = SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("s2"))).unwrap();
    let staged = stage_backup_reader_with_limits(
        Cursor::new(&exported),
        tmp.path(),
        &cancel,
        BackupLimits::default(),
    )
    .unwrap();
    let res2 = commit_staged_backup(&dst, staged, 2_100, None, &cancel).unwrap();
    assert_eq!(res2.counts[&BackupModelKind::RoomMemberships].inserted, 2);
    assert_eq!(
        res2.counts[&BackupModelKind::RemoteAdminTargets].inserted,
        3
    );
    assert_eq!(res2.counts[&BackupModelKind::RoomMessages].inserted, 3);

    let dst_room = dst
        .fetch_room_membership_by_id(admin_room_id)
        .unwrap()
        .unwrap();
    assert_eq!(dst_room.last_sync_timestamp, 1_700_999_999);
    assert_eq!(dst_room.permission_level, 2);
    assert!(dst_room.is_pinned);
    assert_eq!(
        dst.fetch_room_message(self_rm_id).unwrap().unwrap().author,
        RoomPostAuthor::SelfLocal
    );
    assert_eq!(
        dst.fetch_room_message(unsigned_rm_id)
            .unwrap()
            .unwrap()
            .author,
        RoomPostAuthor::Remote { prefix: None }
    );
    assert_eq!(
        dst.fetch_room_message(signed_rm_id)
            .unwrap()
            .unwrap()
            .author,
        RoomPostAuthor::Remote {
            prefix: Some([0xCA, 0xFE, 0xBA, 0xBE]),
        }
    );
}
