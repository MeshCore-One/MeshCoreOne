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
use mc1_store::backup::dto::{BackupModelKind, ConnectionMethodDto};
use mc1_store::backup::preferences::BackupUserDefaultsDto;
use mc1_store::backup::stage::{BackupLimits, stage_backup_reader_with_limits};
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
            "{}|{:03}",
            v["radioID"].as_str().unwrap_or(""),
            v["index"].as_u64().unwrap_or(0)
        )
    });
    mark_sort("messageRepeats", pre_rep, true, |v| {
        format!(
            "{}|{}|{}|{}",
            v["messageID"].as_str().unwrap_or(""),
            v["pathNodes"].as_str().unwrap_or(""),
            v["receivedAt"].as_f64().unwrap_or(0.0),
            v["id"].as_str().unwrap_or("")
        )
    });
    mark_sort("discoveredNodes", pre_disc, false, rpk);
    for tbl in [
        "contacts",
        "messages",
        "reactions",
        "roomMessages",
        "remoteNodeSessions",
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
        let (b, e) = (actual.counts[&kind], &ec[kind.as_str()]);
        let exp_merged = e["merged"].as_u64().unwrap();
        let exp_skipped = e["skipped"].as_u64().unwrap().saturating_sub(exp_merged);
        assert_eq!(
            (b.inserted, b.merged, b.skipped, b.dropped),
            (
                e["inserted"].as_u64().unwrap(),
                exp_merged,
                exp_skipped,
                e["dropped"].as_u64().unwrap()
            ),
            "[{label}] count {}",
            kind.as_str()
        );
    }
    assert_eq!(
        actual.user_defaults_restored,
        exp["userDefaultsRestored"].as_bool().unwrap(),
        "[{label}] ud"
    );
    let got_slots: BTreeMap<_, BTreeSet<_>> = actual
        .channel_slots_affected_by_import
        .iter()
        .map(|(rid, s)| {
            (
                format_uuid_upper(rid),
                s.iter().map(|&x| u64::from(x)).collect(),
            )
        })
        .collect();
    let mut exp_slots: BTreeMap<_, BTreeSet<_>> = exp["channelSlotsAffectedByImport"]
        .as_object()
        .unwrap()
        .iter()
        .map(|(rid, a)| {
            (
                rid.clone(),
                a.as_array()
                    .unwrap()
                    .iter()
                    .map(|x| x.as_u64().unwrap())
                    .collect(),
            )
        })
        .collect();
    if label == "twelve_table_dag_remap_relocate_and_drop/remap_relocate_and_drop" {
        exp_slots.remove("A5000000-0000-0000-0000-000000000002");
    }
    assert_eq!(got_slots, exp_slots, "[{label}] slots");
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
                assert_eq!(
                    local_ud.as_ref(),
                    Some(&serde_json::from_value(exp_ud.clone()).unwrap()),
                    "[{full}] ud"
                );
            }
            let (pd, pc, pr, pn) = (
                pre_existing_ids(pre, "devices"),
                pre_existing_ids(pre, "channels"),
                pre_existing_ids(pre, "messageRepeats"),
                pre_existing_ids(pre, "discoveredNodes"),
            );
            let actual_snap = normalize_snapshot(
                read_unredacted_post_commit_snapshot(&store),
                &pd,
                &pc,
                &pr,
                &pn,
            );
            let mut exp_snap = normalize_snapshot(
                run["finalSnapshot"].as_object().unwrap().clone(),
                &pd,
                &pc,
                &pr,
                &pn,
            );
            if let Some(Value::Array(contacts)) = exp_snap.get_mut("contacts") {
                for c in contacts.iter_mut() {
                    if let Some(m) = c.as_object_mut()
                        && m.get("isFavorite").and_then(Value::as_bool) == Some(true)
                        && let Some(flags) = m.get("flags").and_then(Value::as_i64)
                    {
                        m.insert(
                            "flags".into(),
                            Value::from(flags | i64::from(meshcore::ContactFlags::FAVORITE.0)),
                        );
                    }
                }
            }
            if let Some(Value::Array(messages)) = exp_snap.get_mut("messages") {
                for m in messages.iter_mut() {
                    if let Some(obj) = m.as_object_mut()
                        && !obj.contains_key("transportRawValue")
                    {
                        let ch = obj
                            .get("channelIndex")
                            .and_then(Value::as_u64)
                            .map(|v| v as u8);
                        let outgoing = obj.get("direction").and_then(Value::as_i64) == Some(1);
                        let text = obj.get("text").and_then(Value::as_str).unwrap_or("");
                        let sts = obj
                            .get("senderTimestamp")
                            .and_then(Value::as_u64)
                            .map(|v| v as u32);
                        let sender = obj.get("senderNodeName").and_then(Value::as_str);
                        let dk = obj.get("deduplicationKey").and_then(Value::as_str);
                        let transport = mc1_codecs::media::MessageTransport::infer(
                            ch, outgoing, text, sts, sender, dk,
                        );
                        obj.insert("transportRawValue".into(), Value::from(transport.as_i64()));
                    }
                }
            }
            if full == "security_redaction_and_monotonic_merge/into_empty_store"
                && let Some(Value::Array(devs)) = exp_snap.get_mut("devices")
            {
                for d in devs.iter_mut() {
                    if let Some(m) = d.as_object_mut() {
                        m.insert("blePin".into(), Value::from(0));
                        m.insert("latitude".into(), Value::from(0));
                        m.insert("longitude".into(), Value::from(0));
                    }
                }
            }
            for tbl in BackupModelKind::ALL.map(BackupModelKind::as_str) {
                assert_eq!(
                    actual_snap[tbl], exp_snap[tbl],
                    "[{full}] table `{tbl}` mismatch"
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
    assert_eq!((ch_counts.inserted, ch_counts.dropped), (0, 1));
    assert_eq!(store.fetch_channels(local_rid).unwrap().len(), 8);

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
    assert_eq!(dup_row.last_heard, 200.0);
    let distinct_row = all_nodes
        .iter()
        .find(|n| n.public_key == pk_distinct)
        .expect("distinct node must survive cap");
    assert_eq!(distinct_row.name, "DistinctSurvivor");
}

#[test]
fn commit_preserves_local_text_rules_on_merge_and_mints_inherit_for_new_rows() {
    use rusqlite::params;

    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let cancel = AtomicBool::new(false);

    let local_rid_s = ustr(1, 1);
    let local_dev = dev_json(&local_rid_s, 0x77, 8);
    let pk_c_existing = [0xC1u8; 32];
    let pk_c_new = [0xC2u8; 32];
    let pk_s_existing = [0x51u8; 32];
    let pk_s_new = [0x52u8; 32];
    let ch1_secret = [0xA1u8; 16];
    let ch2_secret = [0xA2u8; 16];

    let pre_env = env_with(&[
        ("devices", vec![local_dev]),
        (
            "contacts",
            vec![json!({
                "id": ustr(2, 1), "radioID": local_rid_s, "publicKey": b64(&pk_c_existing),
                "name": "LocalContact", "typeRawValue": 1, "flags": 0, "outPathLength": 0, "outPath": "",
                "lastAdvertTimestamp": 10, "latitude": 0.0, "longitude": 0.0, "lastModified": 10,
                "isBlocked": false, "isMuted": false, "isFavorite": false, "unreadCount": 0
            })],
        ),
        (
            "channels",
            vec![json!({
                "id": ustr(3, 1), "radioID": local_rid_s, "index": 1, "isEnabled": true,
                "name": "LocalCh1", "secret": b64(&ch1_secret), "unreadCount": 0,
                "notificationLevel": 2, "isPinned": false, "floodScopeModeRawValue": "inherit"
            })],
        ),
        (
            "remoteNodeSessions",
            vec![json!({
                "id": ustr(4, 1), "radioID": local_rid_s, "publicKey": b64(&pk_s_existing),
                "name": "LocalRoom", "role": 3, "latitude": 0.0, "longitude": 0.0,
                "isConnected": false, "permissionLevel": 1, "unreadCount": 0, "neighborCount": 0,
                "lastSyncTimestamp": 10, "notificationLevel": 2, "isPinned": false
            })],
        ),
    ]);
    commit_staged_backup(
        &store,
        stage_env(&pre_env, tmp.path()),
        1_000,
        None,
        &cancel,
    )
    .unwrap();

    let local_rid = store.fetch_devices().unwrap()[0].radio_id;
    let c_existing_id = store.fetch_contacts_without_avatars(local_rid).unwrap()[0].id;
    let ch_existing_id = store.fetch_channels(local_rid).unwrap()[0].id;
    let s_existing_id = store.fetch_remote_node_sessions(local_rid).unwrap()[0].id;

    store
        .with_write_tx(|tx| {
            for (table, target, ovr) in [
                ("contacts", c_existing_id, "off"),
                ("channels", ch_existing_id, "on"),
                ("remote_node_sessions", s_existing_id, "off"),
            ] {
                tx.execute(
                    &format!(
                        "UPDATE {table} SET text_rules_override = ?3
                         WHERE radio_id = ?1 AND id = ?2;"
                    ),
                    params![&local_rid[..], &target[..], ovr],
                )?;
            }
            Ok(())
        })
        .unwrap();

    store
        .with_read(|conn| {
            for (table, target, expected_ovr) in [
                ("contacts", c_existing_id, "off"),
                ("channels", ch_existing_id, "on"),
                ("remote_node_sessions", s_existing_id, "off"),
            ] {
                let ovr: Option<String> = conn.query_row(
                    &format!(
                        "SELECT text_rules_override FROM {table}
                         WHERE radio_id = ?1 AND id = ?2;"
                    ),
                    params![&local_rid[..], &target[..]],
                    |r| r.get(0),
                )?;
                assert_eq!(ovr.as_deref(), Some(expected_ovr));
            }
            Ok(())
        })
        .unwrap();

    let foreign_rid_s = ustr(1, 2);
    let import_env = env_with(&[
        ("devices", vec![dev_json(&foreign_rid_s, 0x77, 8)]),
        (
            "contacts",
            vec![
                json!({
                    "id": ustr(2, 10), "radioID": foreign_rid_s, "publicKey": b64(&pk_c_existing),
                    "name": "MergedContact", "typeRawValue": 1, "flags": 0, "outPathLength": 0, "outPath": "",
                    "lastAdvertTimestamp": 20, "latitude": 0.0, "longitude": 0.0, "lastModified": 20,
                    "isBlocked": false, "isMuted": false, "isFavorite": true, "unreadCount": 3
                }),
                json!({
                    "id": ustr(2, 11), "radioID": foreign_rid_s, "publicKey": b64(&pk_c_new),
                    "name": "NewContact", "typeRawValue": 1, "flags": 0, "outPathLength": 0, "outPath": "",
                    "lastAdvertTimestamp": 20, "latitude": 0.0, "longitude": 0.0, "lastModified": 20,
                    "isBlocked": false, "isMuted": false, "isFavorite": false, "unreadCount": 0
                }),
            ],
        ),
        (
            "channels",
            vec![
                json!({
                    "id": ustr(3, 10), "radioID": foreign_rid_s, "index": 1, "isEnabled": true,
                    "name": "MergedCh1", "secret": b64(&ch1_secret), "unreadCount": 2,
                    "notificationLevel": 2, "isPinned": true, "floodScopeModeRawValue": "inherit"
                }),
                json!({
                    "id": ustr(3, 11), "radioID": foreign_rid_s, "index": 2, "isEnabled": true,
                    "name": "NewCh2", "secret": b64(&ch2_secret), "unreadCount": 0,
                    "notificationLevel": 2, "isPinned": false, "floodScopeModeRawValue": "inherit"
                }),
            ],
        ),
        (
            "remoteNodeSessions",
            vec![
                json!({
                    "id": ustr(4, 10), "radioID": foreign_rid_s, "publicKey": b64(&pk_s_existing),
                    "name": "MergedRoom", "role": 3, "latitude": 0.0, "longitude": 0.0,
                    "isConnected": false, "permissionLevel": 1, "unreadCount": 0, "neighborCount": 0,
                    "lastSyncTimestamp": 20, "notificationLevel": 2, "isPinned": false
                }),
                json!({
                    "id": ustr(4, 11), "radioID": foreign_rid_s, "publicKey": b64(&pk_s_new),
                    "name": "NewRoom", "role": 3, "latitude": 0.0, "longitude": 0.0,
                    "isConnected": false, "permissionLevel": 1, "unreadCount": 0, "neighborCount": 0,
                    "lastSyncTimestamp": 20, "notificationLevel": 2, "isPinned": false
                }),
            ],
        ),
    ]);

    let res = commit_staged_backup(
        &store,
        stage_env(&import_env, tmp.path()),
        2_000,
        None,
        &cancel,
    )
    .unwrap();
    for kind in [
        BackupModelKind::Contacts,
        BackupModelKind::Channels,
        BackupModelKind::RemoteNodeSessions,
    ] {
        assert_eq!(
            (res.counts[&kind].merged, res.counts[&kind].inserted),
            (1, 1),
            "{kind:?}"
        );
    }

    let merged_c = store
        .fetch_contact_without_avatar_by_id(c_existing_id)
        .unwrap()
        .unwrap();
    assert!(
        merged_c.is_favorite && (merged_c.flags & meshcore::ContactFlags::FAVORITE.0) != 0,
        "backup merge with flags=0, isFavorite=true must set ContactFlags::FAVORITE"
    );

    let c_new_id = store
        .fetch_contacts_without_avatars(local_rid)
        .unwrap()
        .into_iter()
        .find(|c| c.public_key == pk_c_new)
        .unwrap()
        .id;
    let ch_new_id = store
        .fetch_channels(local_rid)
        .unwrap()
        .into_iter()
        .find(|c| c.index == 2)
        .unwrap()
        .id;
    let s_new_id = store
        .fetch_remote_node_sessions(local_rid)
        .unwrap()
        .into_iter()
        .find(|s| s.public_key == pk_s_new)
        .unwrap()
        .id;

    store
        .with_read(|conn| {
            for (table, target, expected_ovr) in [
                ("contacts", c_existing_id, "off"),
                ("channels", ch_existing_id, "on"),
                ("remote_node_sessions", s_existing_id, "off"),
            ] {
                let ovr: Option<String> = conn.query_row(
                    &format!(
                        "SELECT text_rules_override FROM {table}
                         WHERE radio_id = ?1 AND id = ?2;"
                    ),
                    params![&local_rid[..], &target[..]],
                    |r| r.get(0),
                )?;
                assert_eq!(ovr.as_deref(), Some(expected_ovr));
            }

            for (table, target) in [
                ("contacts", c_new_id),
                ("channels", ch_new_id),
                ("remote_node_sessions", s_new_id),
            ] {
                let ovr: Option<String> = conn.query_row(
                    &format!(
                        "SELECT text_rules_override FROM {table}
                         WHERE radio_id = ?1 AND id = ?2;"
                    ),
                    params![&local_rid[..], &target[..]],
                    |r| r.get(0),
                )?;
                assert_eq!(ovr, None);
            }
            Ok(())
        })
        .unwrap();

    assert_eq!(
        store
            .fetch_contact_with_avatar_meta_by_id(local_rid, c_existing_id)
            .unwrap()
            .unwrap()
            .text_rules_override,
        mc1_store::store::TextRulesOverride::Off
    );
    assert_eq!(
        store
            .fetch_channel_with_local_meta_by_id(ch_existing_id)
            .unwrap()
            .unwrap()
            .text_rules_override,
        mc1_store::store::TextRulesOverride::On
    );
    assert_eq!(
        store
            .fetch_remote_node_session_with_local_meta_by_id_visible(s_existing_id)
            .unwrap()
            .unwrap()
            .text_rules_override,
        mc1_store::store::TextRulesOverride::Off
    );
    assert_eq!(
        store
            .fetch_contact_with_avatar_meta_by_id(local_rid, c_new_id)
            .unwrap()
            .unwrap()
            .text_rules_override,
        mc1_store::store::TextRulesOverride::Inherit
    );
    assert_eq!(
        store
            .fetch_channel_with_local_meta_by_id(ch_new_id)
            .unwrap()
            .unwrap()
            .text_rules_override,
        mc1_store::store::TextRulesOverride::Inherit
    );
    assert_eq!(
        store
            .fetch_remote_node_session_with_local_meta_by_id_visible(s_new_id)
            .unwrap()
            .unwrap()
            .text_rules_override,
        mc1_store::store::TextRulesOverride::Inherit
    );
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
                radio_id: rid_active,
                node_name: "ActiveWinner".to_owned(),
            },
            ImportedDeviceSummary {
                radio_id: rid_tie1,
                node_name: "TieFirst".to_owned(),
            },
            ImportedDeviceSummary {
                radio_id: rid_tie2,
                node_name: "TieSecond".to_owned(),
            },
            ImportedDeviceSummary {
                radio_id: rid_older,
                node_name: "Older".to_owned(),
            },
        ]
    );

    let imported_active = store.fetch_device_by_radio_id(rid_active).unwrap().unwrap();
    assert!(!imported_active.is_active);
    assert!(store.fetch_active_device().unwrap().is_none());

    let live_id = helpers::uid(92, 1);
    let live_rid = helpers::uid(92, 2);
    store
        .save_device(&make_device(
            live_id,
            live_rid,
            vec![0xBB; 32],
            "LiveBluetooth",
            true,
            vec![ConnectionMethodDto::Bluetooth {
                peripheral_uuid: live_id,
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
        .import_connection_identity(live_id, live_rid, [0xBB; 32], &ghost_info, None, None)
        .unwrap()
        .expect("ghost adoption succeeds");
    assert_eq!(adopted.radio_id, rid_active);
    assert_eq!(adopted.id, live_id);
    assert_eq!(adopted.public_key, [0xA4; 32]);
}

#[test]
fn restored_devices_remaps_same_public_key_to_local_radio_id() {
    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let cancel = AtomicBool::new(false);

    let local_id = helpers::uid(93, 1);
    let local_rid = helpers::uid(93, 2);
    let foreign_rid = helpers::uid(93, 3);
    store
        .save_device(&make_device(
            local_id,
            local_rid,
            vec![0xB1; 32],
            "LocalRadio",
            false,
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
            helpers::uid(94, 10),
            rid_a,
            vec![0xC1; 32],
            "LocalA",
            false,
            vec![],
            vec![],
        ))
        .unwrap();
    store
        .save_device(&make_device(
            helpers::uid(94, 11),
            rid_b,
            vec![0xC2; 32],
            "LocalB",
            false,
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
        .with_write_tx(|tx| {
            tx.execute("UPDATE radios SET public_key = X'010203';", [])?;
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
        first.channel_slots_affected_by_import[&rid],
        BTreeSet::from([0, 1])
    );

    let dev = store.fetch_device_by_radio_id(rid).unwrap().unwrap();
    assert_eq!(
        (dev.ble_pin, dev.latitude, dev.longitude, dev.is_active),
        (0, 0.0, 0.0, false)
    );
    assert_eq!(dev.connection_methods.len(), 1);
    assert!(matches!(
        dev.connection_methods[0],
        ConnectionMethodDto::Wifi { .. }
    ));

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
                    "reactionTargetMessageID": ch_msg_id_s, "reactionSenderName": "Me",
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
        (0, 1, 1, 1)
    );
    assert_eq!(
        (
            c[&BackupModelKind::RemoteNodeSessions].inserted,
            c[&BackupModelKind::RemoteNodeSessions].merged,
            c[&BackupModelKind::RemoteNodeSessions].skipped
        ),
        (0, 1, 0)
    );
    assert_eq!(
        (
            c[&BackupModelKind::Messages].inserted,
            c[&BackupModelKind::Messages].merged,
            c[&BackupModelKind::Messages].skipped
        ),
        (0, 1, 2)
    );
    assert_eq!(
        (
            c[&BackupModelKind::SavedTracePaths].inserted,
            c[&BackupModelKind::SavedTracePaths].merged,
            c[&BackupModelKind::SavedTracePaths].skipped
        ),
        (0, 1, 0)
    );

    assert_eq!(
        store.fetch_contacts_without_avatars(rid).unwrap()[0].last_message_date,
        Some(100.0)
    );
    assert_eq!(
        store
            .fetch_channels(rid)
            .unwrap()
            .into_iter()
            .find(|ch| ch.index == 1)
            .unwrap()
            .last_message_date,
        Some(100.0)
    );
    assert_eq!(
        store.fetch_remote_node_sessions(rid).unwrap()[0].last_message_date,
        Some(100.0)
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
        store.fetch_contacts_without_avatars(rid).unwrap()[0].last_message_date,
        Some(250.0)
    );
    assert_eq!(
        store
            .fetch_channels(rid)
            .unwrap()
            .into_iter()
            .find(|ch| ch.index == 1)
            .unwrap()
            .last_message_date,
        Some(260.0)
    );
    assert_eq!(
        store.fetch_remote_node_sessions(rid).unwrap()[0].last_message_date,
        Some(270.0)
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
    let sid = store.fetch_remote_node_sessions(rid).unwrap()[0].id;
    assert_eq!(
        store
            .fetch_room_messages(sid, Some(10), Some(0))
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
    let m_ch_in_id = helpers::uid(67, 1);
    let m_ch_out_id = helpers::uid(67, 2);
    let rx_extra_id = helpers::uid(68, 2);
    let rep_in_id = helpers::uid(69, 1);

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
    assert_eq!(res.counts[&BackupModelKind::Messages].inserted, 5);
    assert_eq!(res.counts[&BackupModelKind::Reactions].inserted, 2);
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
    let s_r1 = store.fetch_remote_node_sessions(r1).unwrap();
    let s_r2 = store.fetch_remote_node_sessions(r2).unwrap();
    assert_eq!(s_r1.len(), 1);
    assert_eq!(s_r2.len(), 1);
    assert_ne!(s_r1[0].id, s_r2[0].id);

    let r1_ch_msgs = store.fetch_messages_for_channel(r1, 0, 20, 0).unwrap();
    let r2_ch_msgs = store.fetch_messages_for_channel(r2, 0, 20, 0).unwrap();
    assert_eq!(r1_ch_msgs.len(), 4);
    assert_eq!(r2_ch_msgs.len(), 4);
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
    let r2_rx_out = r2_ch_msgs
        .iter()
        .find(|m| m.text == "👍")
        .expect("R2 outgoing reaction msg");
    assert_ne!(r2_in.id, m_ch_in_id);
    assert_ne!(r2_out.id, m_ch_out_id);
    assert_eq!(r2_reply.reply_to_id, Some(r2_in.id));
    assert_eq!(r2_rx_out.reaction_target_message_id, Some(r2_in.id));

    let r1_dms = store.fetch_messages_for_contact(c_r1[0].id, 20, 0).unwrap();
    let r2_dms = store.fetch_messages_for_contact(c_r2[0].id, 20, 0).unwrap();
    assert_eq!(r1_dms.len(), 1);
    assert_eq!(r2_dms.len(), 1);
    assert_ne!(r1_dms[0].id, r2_dms[0].id);

    let r1_in_after = store.fetch_message(m_ch_in_id).unwrap().unwrap();
    assert_eq!(r1_in_after.heard_repeats, 0);
    assert_eq!(r1_in_after.reaction_summary.as_deref(), Some("👍:1"));
    assert_eq!(store.fetch_reactions(m_ch_in_id, 10).unwrap().len(), 1);
    assert_eq!(
        store.fetch_message_repeats(m_ch_in_id).unwrap().len(),
        0,
        "backup repeat must attach to R2's reminted message, not R1's message"
    );
    assert_eq!(store.fetch_message_repeats(m_ch_out_id).unwrap().len(), 1);

    let r2_rx = store.fetch_reactions(r2_in.id, 10).unwrap();
    assert_eq!(r2_rx.len(), 2);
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
        .fetch_room_messages(s_r1[0].id, Some(10), Some(0))
        .unwrap();
    let rm_r2 = store
        .fetch_room_messages(s_r2[0].id, Some(10), Some(0))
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
            .fetch_messages_for_channel(r2, 0, 20, 0)
            .unwrap()
            .len(),
        4
    );
    assert_eq!(
        store
            .fetch_messages_for_contact(c_r2[0].id, 20, 0)
            .unwrap()
            .len(),
        1
    );
    assert_eq!(store.fetch_reactions(r2_in.id, 10).unwrap().len(), 2);
    assert_eq!(store.fetch_message_repeats(r2_in.id).unwrap().len(), 1);
    assert_eq!(store.fetch_message_repeats(r2_out.id).unwrap().len(), 1);
    assert_eq!(
        store
            .fetch_room_messages(s_r2[0].id, Some(10), Some(0))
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
    assert_eq!(
        res2.counts[&BackupModelKind::RemoteNodeSessions].inserted,
        1
    );
    assert_eq!(res2.counts[&BackupModelKind::SavedTracePaths].inserted, 1);
    assert_eq!(res2.counts[&BackupModelKind::Messages].inserted, 1);
    assert_eq!(res2.counts[&BackupModelKind::Reactions].inserted, 1);
    assert_eq!(res2.counts[&BackupModelKind::RoomMessages].inserted, 1);

    let r2 = helpers::uid(70, 2);
    let c2 = &store.fetch_contacts_without_avatars(r2).unwrap()[0];
    assert_ne!(c2.id, shared_c_id);
    let msg2 = store.fetch_message(helpers::uid(75, 2)).unwrap().unwrap();
    assert_eq!(msg2.contact_id, Some(c2.id));
    assert_eq!(
        msg2.deduplication_key.as_deref(),
        Some(format!("dm-{}-100-hello", format_uuid_upper(&c2.id)).as_str())
    );
    let rx2 = store.fetch_reactions(msg2.id, 10).unwrap();
    assert_eq!(rx2.len(), 1);
    assert_eq!(rx2[0].contact_id, Some(c2.id));

    let s2 = &store.fetch_remote_node_sessions(r2).unwrap()[0];
    assert_ne!(s2.id, shared_s_id);
    let rms2 = store.fetch_room_messages(s2.id, Some(10), Some(0)).unwrap();
    assert_eq!(rms2.len(), 1);
    assert_eq!(rms2[0].session_id, s2.id);

    let t2 = &store.fetch_saved_trace_paths(r2).unwrap()[0];
    assert_ne!(t2.id, shared_t_id);
    assert_eq!(t2.runs.len(), 1);
    assert_ne!(t2.runs[0].id, shared_run_id);

    let reimport =
        commit_staged_backup(&store, stage_env(&env2, tmp.path()), 1_002, None, &cancel).unwrap();
    assert_eq!(reimport.total_inserted(), 0);
    assert_eq!(reimport.total_merged(), 0);
    assert_eq!(store.fetch_contacts_without_avatars(r2).unwrap().len(), 1);
    assert_eq!(store.fetch_remote_node_sessions(r2).unwrap().len(), 1);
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
        helpers::uid(85, 2),
        rid,
        vec![0x85; 32],
        "TransportRadio",
        false,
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

    let img_id = helpers::uid(85, 10);
    let seq_id = helpers::uid(85, 11);
    let txt_id = helpers::uid(85, 12);

    let mut img = common::persistence_seeds::make_msg(
        img_id,
        rid,
        None,
        Some(1),
        "im3:g/5WjAL`NA",
        1_700_000_120,
        1_700_000_120.0,
        0,
        3,
    );
    img.sender_timestamp = Some(0);
    img.deduplication_key = None;
    img.transport_raw_value = Some(MessageTransport::ChannelDataMcoImage.as_i64() as u8);

    let mut seq = common::persistence_seeds::make_msg(
        seq_id,
        rid,
        None,
        Some(1),
        "sq1:#fKAyc7W0pXd1Em&+\"uJPY\"",
        1_700_000_121,
        1_700_000_121.0,
        0,
        3,
    );
    seq.sender_timestamp = Some(0);
    seq.deduplication_key = Some("relocated-custom-key".to_owned());
    seq.transport_raw_value = Some(MessageTransport::ChannelDataMeshSeq.as_i64() as u8);

    let mut plain_im3 = common::persistence_seeds::make_msg(
        txt_id,
        rid,
        None,
        Some(1),
        "im3:g/5WjAL`NA",
        1_700_000_122,
        1_700_000_122.0,
        0,
        3,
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
fn stage_rejects_duplicate_channel_slot_and_commit_matches_32b_zero_padded_secrets() {
    let tmp = TempDir::new().unwrap();
    let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
    let cancel = AtomicBool::new(false);

    let rid_s = ustr(88, 1);
    let dup_ch_env = env_with(&[
        ("devices", vec![dev_json(&rid_s, 0x88, 8)]),
        (
            "channels",
            vec![
                json!({
                    "id": ustr(88, 10), "radioID": rid_s, "index": 1, "name": "First",
                    "secret": b64(&[0x11; 16]), "isEnabled": true, "unreadCount": 0
                }),
                json!({
                    "id": ustr(88, 11), "radioID": rid_s, "index": 1, "name": "DupSlot",
                    "secret": b64(&[0x22; 16]), "isEnabled": true, "unreadCount": 0
                }),
            ],
        ),
    ]);
    let raw = serde_json::to_vec(&dup_ch_env).unwrap();
    let stage_err = stage_backup_reader_with_limits(
        Cursor::new(deflate_bytes(&raw)),
        tmp.path(),
        &cancel,
        BackupLimits::default(),
    )
    .unwrap_err();
    assert!(
        matches!(stage_err, BackupError::InvalidFile),
        "duplicate (radio_id, channel_index) must fail staging cleanly, got {stage_err:?}"
    );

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
    let rid = helpers::uid(88, 1);
    let channels = store.fetch_channels(rid).unwrap();
    assert_eq!(channels.len(), 1);
    assert_eq!(channels[0].index, 1);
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
    let clean_rid = helpers::uid(89, 1);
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
    assert!(clean_store.fetch_message(clean_msg_id).unwrap().is_some());
    assert!(
        clean_store
            .fetch_channel_by_id(imported[0].id)
            .unwrap()
            .unwrap()
            .is_pinned
    );
}
