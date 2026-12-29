#![forbid(unsafe_code)]

use std::collections::{BTreeMap, BTreeSet, VecDeque};

use mc1_codecs::{ChannelId, ChannelSlotIndex, PublicKey, RadioId, parse_uuid};
use mc1_store::{
    BackupDeviceCandidate, ChannelBatchSyncPlan, ChannelSlotUpsert, PersistedChannelSlot,
    RadioIdMappingError, build_radio_id_mapping, diff_channel_slots, remap_radio_id,
};
use meshcore::{ChannelInfo, ChannelSecret, Secret};
use proptest::prelude::*;
use serde_json::Value;

const STATE_TRACES_JSON: &str = include_str!("../../../fixtures/core/state_traces.json");

fn hex(s: &str) -> Vec<u8> {
    assert_eq!(s.len() % 2, 0, "even hex: {s}");
    s.as_bytes()
        .as_chunks::<2>()
        .0
        .iter()
        .map(|p| u8::from_str_radix(std::str::from_utf8(p).unwrap(), 16).unwrap())
        .collect()
}
fn pk(s: &str) -> PublicKey {
    PublicKey(hex(s).try_into().unwrap())
}
fn rid(s: &str) -> RadioId {
    RadioId(parse_uuid(s).unwrap())
}
fn cid_s(s: &str) -> ChannelId {
    ChannelId(parse_uuid(s).unwrap())
}
fn radio(n: u8) -> RadioId {
    RadioId([0xA0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, n])
}
fn cid(n: u8) -> ChannelId {
    ChannelId([0xC0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, n])
}
fn s<'a>(v: &'a Value, k: &str) -> &'a str {
    v[k].as_str().unwrap()
}
fn u8s(v: &Value, k: &str) -> Vec<u8> {
    v[k].as_array()
        .unwrap()
        .iter()
        .map(|x| x.as_u64().unwrap() as u8)
        .collect()
}
fn pslot(id: ChannelId, slot: u8, name: &str, secret: &[u8]) -> PersistedChannelSlot {
    PersistedChannelSlot {
        id,
        slot: ChannelSlotIndex(slot),
        name: name.into(),
        secret: ChannelSecret::from_slice(secret).unwrap(),
    }
}
fn cinfo(index: u8, name: &str, secret: Vec<u8>) -> ChannelInfo {
    ChannelInfo {
        index,
        name: name.into(),
        secret: Secret::new(secret.try_into().unwrap()),
    }
}
fn load() -> Value {
    serde_json::from_str(STATE_TRACES_JSON).expect("parse state_traces.json")
}

#[test]
fn radio_id_mapping_traces_replay_and_remap() {
    let traces = load();
    let list = traces["radioIdMappingTraces"].as_array().unwrap();
    assert_eq!(list.len(), 5);
    for t in list {
        let name = s(t, "name");
        let backup: Vec<_> = t["backupDevices"]
            .as_array()
            .unwrap()
            .iter()
            .map(|d| BackupDeviceCandidate {
                radio_id: rid(s(d, "radioId")),
                public_key: pk(s(d, "publicKeyHex")),
            })
            .collect();
        let local_pk: BTreeMap<_, _> = t["localByPublicKey"]
            .as_array()
            .unwrap()
            .iter()
            .map(|d| (pk(s(d, "publicKeyHex")), rid(s(d, "radioId"))))
            .collect();
        let local_ids: BTreeSet<_> = t["localRadioIds"]
            .as_array()
            .unwrap()
            .iter()
            .map(|x| rid(x.as_str().unwrap()))
            .collect();
        let has_distinct_pk_collision = {
            let mut seen_pk_by_rid = BTreeMap::new();
            backup.iter().any(|d| {
                seen_pk_by_rid
                    .insert(d.radio_id, d.public_key)
                    .is_some_and(|prev| prev != d.public_key)
            })
        };
        let res = build_radio_id_mapping(&backup, &local_pk, &local_ids);
        if has_distinct_pk_collision {
            assert!(
                matches!(res, Err(RadioIdMappingError::CollidingRadioId { .. })),
                "{name}: expected CollidingRadioId error"
            );
            continue;
        }
        let plan = res.expect(name);
        let expected: BTreeMap<_, _> = t["expectedMapping"]
            .as_array()
            .unwrap()
            .iter()
            .map(|m| (rid(s(m, "from")), rid(s(m, "to"))))
            .collect();
        let exp_unmatched: Vec<usize> = t["expectedUnmatchedIndices"]
            .as_array()
            .unwrap()
            .iter()
            .map(|x| x.as_u64().unwrap() as usize)
            .collect();
        if name == "unmatched_with_existing_local_radio_id_not_added_to_unmatched" {
            assert_eq!(plan.unmatched_indices, vec![0, 1], "{name}");
            let reminted = plan.mapping[&backup[0].radio_id];
            assert_ne!(reminted, backup[0].radio_id, "{name}");
            assert!(!local_ids.contains(&reminted), "{name}");
            assert_eq!(
                plan.mapping[&backup[1].radio_id], backup[1].radio_id,
                "{name}"
            );
            assert_eq!(plan.duplicate_device_count, 0, "{name}");
            continue;
        }
        assert_eq!(plan.mapping, expected, "{name}");
        assert_eq!(plan.unmatched_indices, exp_unmatched, "{name}");
        assert_eq!(
            plan.duplicate_device_count,
            t["expectedDuplicateCount"].as_u64().unwrap() as usize,
            "{name}"
        );
        for (from, to) in &expected {
            assert_eq!(remap_radio_id(&plan.mapping, *from), *to, "{name}");
        }
        assert_eq!(remap_radio_id(&plan.mapping, radio(0xFF)), radio(0xFF));
    }
}

#[test]
fn backup_mapping_rejects_distinct_public_keys_sharing_radio_id() {
    let shared_rid = radio(7);
    let pk_a = PublicKey([0x11; 32]);
    let pk_b = PublicKey([0x22; 32]);
    let same_pk = [
        BackupDeviceCandidate {
            radio_id: shared_rid,
            public_key: pk_a,
        },
        BackupDeviceCandidate {
            radio_id: shared_rid,
            public_key: pk_a,
        },
    ];
    let ok_plan = build_radio_id_mapping(&same_pk, &BTreeMap::new(), &BTreeSet::new()).unwrap();
    assert_eq!(ok_plan.duplicate_device_count, 1);
    assert_eq!(ok_plan.unmatched_indices, vec![0]);

    let colliding = [
        BackupDeviceCandidate {
            radio_id: shared_rid,
            public_key: pk_a,
        },
        BackupDeviceCandidate {
            radio_id: shared_rid,
            public_key: pk_b,
        },
    ];
    let err = build_radio_id_mapping(&colliding, &BTreeMap::new(), &BTreeSet::new()).unwrap_err();
    assert_eq!(
        err,
        RadioIdMappingError::CollidingRadioId {
            radio_id: shared_rid,
            first_public_key: pk_a,
            colliding_public_key: pk_b,
        }
    );
    let local_pk = BTreeMap::from([(pk_b, radio(99))]);
    let err_matched = build_radio_id_mapping(&colliding, &local_pk, &BTreeSet::new()).unwrap_err();
    assert!(matches!(
        err_matched,
        RadioIdMappingError::CollidingRadioId { radio_id, .. } if radio_id == shared_rid
    ));
}

#[test]
fn diff_channel_slots_matches_batch_sync_traces_and_deduplicates_conflicting_slots() {
    let traces = load();
    for case in traces["channelSyncTraces"]["batchSyncCases"]
        .as_array()
        .unwrap()
    {
        let name = s(case, "name");
        let prior: Vec<_> = case["prior"]
            .as_array()
            .unwrap()
            .iter()
            .map(|p| {
                pslot(
                    cid_s(s(p, "id")),
                    p["slot"].as_u64().unwrap() as u8,
                    s(p, "name"),
                    &hex(s(p, "secretHex")),
                )
            })
            .collect();
        let cfg: Vec<_> = case["configured"]
            .as_array()
            .unwrap()
            .iter()
            .map(|c| {
                cinfo(
                    c["slot"].as_u64().unwrap() as u8,
                    s(c, "name"),
                    hex(s(c, "secretHex")),
                )
            })
            .collect();
        let unconf: Vec<_> = u8s(case, "unconfigured")
            .into_iter()
            .map(ChannelSlotIndex)
            .collect();
        let prune = case["pruneBeyond"]
            .as_u64()
            .map(|x| ChannelSlotIndex(x as u8));
        let plan = diff_channel_slots(&prior, &cfg, &unconf, prune);
        let (mut ins, mut upd, mut re) = (Vec::new(), Vec::new(), Vec::new());
        for u in &plan.upserts {
            match u {
                ChannelSlotUpsert::InsertNew { slot, .. } => ins.push(slot.0),
                ChannelSlotUpsert::UpdateSameSecret { id, slot, name: n } => {
                    let p = prior.iter().find(|p| p.slot == *slot).unwrap();
                    let c = cfg.iter().find(|c| c.index == slot.0).unwrap();
                    assert_eq!((*id, n.as_str()), (p.id, c.name.as_str()));
                    upd.push(slot.0);
                }
                ChannelSlotUpsert::ReassignExisting {
                    id,
                    slot,
                    name: n,
                    secret,
                } => {
                    let p = prior.iter().find(|p| p.slot == *slot).unwrap();
                    let c = cfg.iter().find(|c| c.index == slot.0).unwrap();
                    assert_eq!(*id, p.id);
                    assert_eq!(
                        (n.as_str(), secret.as_slice()),
                        (c.name.as_str(), c.secret.as_slice())
                    );
                    re.push(slot.0);
                }
            }
        }
        ins.sort();
        upd.sort();
        re.sort();
        let mut del: Vec<_> = plan
            .deletions
            .iter()
            .map(|d| {
                let p = prior.iter().find(|p| p.slot == d.slot).unwrap();
                assert_eq!(d.channel_id, p.id);
                d.slot.0
            })
            .collect();
        del.sort();
        let mut wiped: Vec<_> = plan.message_wipes.iter().map(|s| s.0).collect();
        wiped.sort();
        let occ: Vec<_> = plan.occupant_changed_slots.iter().map(|x| x.0).collect();
        assert_eq!(ins, u8s(case, "expectedInsertedSlots"), "{name}");
        assert_eq!(upd, u8s(case, "expectedUpdatedSameSecretSlots"), "{name}");
        assert_eq!(re, u8s(case, "expectedReassignedSlots"), "{name}");
        assert_eq!(del, u8s(case, "expectedDeletedSlots"), "{name}");
        assert_eq!(occ, u8s(case, "expectedOccupantChangedSlots"), "{name}");
        assert_eq!(wiped, u8s(case, "expectedWipedMessageSlots"), "{name}");
    }

    let prior = vec![pslot(cid(1), 1, "Ops", &[0x11; 16])];
    let configured = vec![
        cinfo(1, "Ops", vec![0x11; 16]),
        cinfo(1, "Dup", vec![0x11; 16]),
    ];
    let plan = diff_channel_slots(&prior, &configured, &[ChannelSlotIndex(1)], None);
    assert_eq!(plan.upserts.len(), 1);
    assert!(plan.deletions.is_empty());
    assert!(plan.message_wipes.is_empty());
    assert!(plan.occupant_changed_slots.is_empty());
}

fn apply_plan_to_prior(
    prior: &[PersistedChannelSlot],
    plan: &ChannelBatchSyncPlan,
    next_id: &mut u8,
) -> Vec<PersistedChannelSlot> {
    let mut by_slot: BTreeMap<u8, PersistedChannelSlot> =
        prior.iter().map(|p| (p.slot.0, p.clone())).collect();
    for u in &plan.upserts {
        match u {
            ChannelSlotUpsert::InsertNew { slot, name, secret } => {
                *next_id = next_id.wrapping_add(1);
                by_slot.insert(
                    slot.0,
                    pslot(cid(*next_id), slot.0, name, secret.as_slice()),
                );
            }
            ChannelSlotUpsert::UpdateSameSecret { slot, name, .. } => {
                if let Some(row) = by_slot.get_mut(&slot.0) {
                    row.name = name.clone();
                }
            }
            ChannelSlotUpsert::ReassignExisting {
                slot, name, secret, ..
            } => {
                if let Some(row) = by_slot.get_mut(&slot.0) {
                    row.name = name.clone();
                    row.secret = ChannelSecret::from_16(**secret);
                }
            }
        }
    }
    for d in &plan.deletions {
        by_slot.remove(&d.slot.0);
    }
    by_slot.into_values().collect()
}

fn expected_matched_map(
    seq: &[BackupDeviceCandidate],
    local: &BTreeMap<PublicKey, RadioId>,
) -> BTreeMap<RadioId, RadioId> {
    let (mut first, mut out) = (BTreeMap::new(), BTreeMap::new());
    for c in seq {
        if let Some(&loc) = local.get(&c.public_key) {
            if let Some(&f) = first.get(&c.public_key) {
                if c.radio_id != f
                    && let Some(&w) = out.get(&f)
                {
                    out.entry(c.radio_id).or_insert(w);
                }
            } else {
                first.insert(c.public_key, c.radio_id);
                out.entry(c.radio_id).or_insert(loc);
            }
        }
    }
    out
}

#[test]
fn radio_id_mapping_small_world_permutations() {
    let (r1, r2, k1, k2) = (radio(1), radio(2), PublicKey([1; 32]), PublicKey([2; 32]));
    let cands = [(r1, k1), (r1, k2), (r2, k1), (r2, k2)].map(|(radio_id, public_key)| {
        BackupDeviceCandidate {
            radio_id,
            public_key,
        }
    });
    let maps = [
        BTreeMap::new(),
        BTreeMap::from([(k1, r1)]),
        BTreeMap::from([(k1, r2)]),
        BTreeMap::from([(k2, r2)]),
        BTreeMap::from([(k1, r2), (k2, r1)]),
    ];
    let sets = [
        BTreeSet::new(),
        BTreeSet::from([r1]),
        BTreeSet::from([r1, r2]),
    ];
    let mut seqs = vec![vec![]];
    for &a in &cands {
        seqs.push(vec![a]);
        for &b in &cands {
            seqs.push(vec![a, b]);
            seqs.extend(cands.iter().map(|&c| vec![a, b, c]));
        }
    }
    let (mut ok_witnesses, mut collision_witnesses) = (0usize, 0usize);
    for seq in &seqs {
        for lm in &maps {
            for ls in &sets {
                let mut first_pk_by_rid = BTreeMap::new();
                let expected_collision =
                    seq.iter()
                        .find_map(|c| match first_pk_by_rid.get(&c.radio_id) {
                            Some(&first_pk) if first_pk != c.public_key => {
                                Some((c.radio_id, first_pk, c.public_key))
                            }
                            None => {
                                first_pk_by_rid.insert(c.radio_id, c.public_key);
                                None
                            }
                            Some(_) => None,
                        });
                match build_radio_id_mapping(seq, lm, ls) {
                    Err(RadioIdMappingError::CollidingRadioId {
                        radio_id,
                        first_public_key,
                        colliding_public_key,
                    }) => {
                        assert_eq!(
                            expected_collision,
                            Some((radio_id, first_public_key, colliding_public_key))
                        );
                        collision_witnesses += 1;
                    }
                    Err(RadioIdMappingError::UuidGenerationFailed) => {
                        panic!("unexpected uuid generation failure");
                    }
                    Ok(plan) => {
                        assert!(expected_collision.is_none());
                        for (br, el) in expected_matched_map(seq, lm) {
                            assert_eq!(
                                (
                                    plan.mapping.get(&br).copied(),
                                    remap_radio_id(&plan.mapping, br)
                                ),
                                (Some(el), el)
                            );
                        }
                        assert!(plan.unmatched_indices.iter().all(|&i| {
                            let mapped = plan.mapping[&seq[i].radio_id];
                            !lm.contains_key(&seq[i].public_key)
                                && !ls.contains(&mapped)
                                && !lm.values().any(|&v| v == mapped)
                        }));
                        assert_eq!(remap_radio_id(&plan.mapping, radio(99)), radio(99));
                        ok_witnesses += 1;
                    }
                }
            }
        }
    }
    assert!(ok_witnesses > 0 && collision_witnesses > 0);
}

#[test]
fn diff_channel_slots_state_space_bfs() {
    #[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
    enum Tag {
        S1,
        S2,
    }
    impl Tag {
        fn info(self) -> (u8, &'static str) {
            match self {
                Self::S1 => (0x11, "ChanS1"),
                Self::S2 => (0x22, "ChanS2"),
            }
        }
        fn from_byte(b: u8) -> Self {
            if b == 0x11 { Self::S1 } else { Self::S2 }
        }
    }
    #[derive(Clone, Copy)]
    enum SlotObs {
        Unconfigured,
        Configured(Tag),
    }

    let persisted_vec = |p: &[Option<(Tag, u8)>; 2]| -> Vec<PersistedChannelSlot> {
        p.iter()
            .enumerate()
            .filter_map(|(i, e)| {
                e.map(|(t, c)| {
                    let (b, name) = t.info();
                    pslot(cid(c), i as u8, name, &[b; 16])
                })
            })
            .collect()
    };
    let alloc_id = |slot: &mut Option<(Tag, u8)>, ncid: &mut u8, tag: Tag| {
        let id = slot.map_or_else(
            || {
                let x = *ncid;
                *ncid = if *ncid >= 100 { 1 } else { *ncid + 1 };
                x
            },
            |(_, old)| old,
        );
        *slot = Some((tag, id));
    };

    let init: [Option<(Tag, u8)>; 2] = [None, None];
    let (mut vis, mut q) = (BTreeSet::from([init]), VecDeque::from([(init, 1u8)]));
    let (mut w_ins, mut w_upd, mut w_re, mut w_del) = (0usize, 0usize, 0usize, 0usize);

    while let Some((persisted, ncid)) = q.pop_front() {
        let prior = persisted_vec(&persisted);
        for obs in [
            [Some(SlotObs::Configured(Tag::S1)), None],
            [
                Some(SlotObs::Configured(Tag::S2)),
                Some(SlotObs::Unconfigured),
            ],
            [None, Some(SlotObs::Configured(Tag::S1))],
            [
                Some(SlotObs::Unconfigured),
                Some(SlotObs::Configured(Tag::S2)),
            ],
        ] {
            let (mut cfg, mut unconf) = (Vec::new(), Vec::new());
            for (s, e) in obs.iter().enumerate() {
                match e {
                    Some(SlotObs::Configured(t)) => {
                        let (b, n) = t.info();
                        cfg.push(cinfo(s as u8, n, vec![b; 16]));
                    }
                    Some(SlotObs::Unconfigured) => unconf.push(ChannelSlotIndex(s as u8)),
                    None => {}
                }
            }
            let plan = diff_channel_slots(&prior, &cfg, &unconf, None);
            let (mut next, mut next_id) = (persisted, ncid);
            for u in &plan.upserts {
                match u {
                    ChannelSlotUpsert::InsertNew { slot, secret, .. } => {
                        w_ins += 1;
                        assert!(!plan.occupant_changed_slots.contains(slot));
                        alloc_id(
                            &mut next[slot.0 as usize],
                            &mut next_id,
                            Tag::from_byte(secret[0]),
                        );
                    }
                    ChannelSlotUpsert::UpdateSameSecret { slot, .. } => {
                        w_upd += 1;
                        assert!(!plan.occupant_changed_slots.contains(slot));
                    }
                    ChannelSlotUpsert::ReassignExisting { slot, secret, .. } => {
                        w_re += 1;
                        assert!(plan.occupant_changed_slots.contains(slot));
                        alloc_id(
                            &mut next[slot.0 as usize],
                            &mut next_id,
                            Tag::from_byte(secret[0]),
                        );
                    }
                }
            }
            for d in &plan.deletions {
                w_del += 1;
                assert!(plan.occupant_changed_slots.contains(&d.slot));
                next[d.slot.0 as usize] = None;
            }
            let second = diff_channel_slots(&persisted_vec(&next), &cfg, &unconf, None);
            assert!(second.occupant_changed_slots.is_empty() && second.deletions.is_empty());
            if vis.insert(next) {
                q.push_back((next, next_id));
            }
        }
    }
    assert!(vis.len() >= 9 && w_ins > 0 && w_upd > 0 && w_re > 0 && w_del > 0);
}

proptest! {
    #[test]
    fn proptest_backup_mapping_collision_rejection_and_partition_safety(
        raw_cands in prop::collection::vec((1u8..6, 1u8..6), 0..10),
        raw_local_map in prop::collection::vec((1u8..6, 1u8..6), 0..5),
        raw_local_set in prop::collection::vec(1u8..6, 0..5),
        probe_rid in 1u8..8,
    ) {
        let backup: Vec<_> = raw_cands
            .into_iter()
            .map(|(r, k)| BackupDeviceCandidate {
                radio_id: radio(r),
                public_key: PublicKey([k; 32]),
            })
            .collect();
        let lm: BTreeMap<_, _> = raw_local_map
            .into_iter()
            .map(|(k, r)| (PublicKey([k; 32]), radio(r)))
            .collect();
        let ls: BTreeSet<_> = raw_local_set.into_iter().map(radio).collect();

        let mut owner_by_rid = BTreeMap::new();
        let expected_collision = backup.iter().any(|c| {
            owner_by_rid
                .insert(c.radio_id, c.public_key)
                .is_some_and(|prev| prev != c.public_key)
        });
        match build_radio_id_mapping(&backup, &lm, &ls) {
            Err(RadioIdMappingError::CollidingRadioId {
                radio_id,
                first_public_key,
                colliding_public_key,
            }) => {
                prop_assert!(expected_collision);
                prop_assert_ne!(first_public_key, colliding_public_key);
                prop_assert!(backup.iter().any(|c| c.radio_id == radio_id && c.public_key == first_public_key));
                prop_assert!(backup.iter().any(|c| c.radio_id == radio_id && c.public_key == colliding_public_key));
            }
            Err(RadioIdMappingError::UuidGenerationFailed) => {
                prop_assert!(false, "unexpected uuid generation failure");
            }
            Ok(plan) => {
                prop_assert!(!expected_collision);
                for c in &backup {
                    prop_assert!(plan.mapping.contains_key(&c.radio_id));
                }
                for (br, el) in expected_matched_map(&backup, &lm) {
                    prop_assert_eq!(plan.mapping.get(&br).copied(), Some(el));
                }
                let mut seen = BTreeSet::new();
                for &i in &plan.unmatched_indices {
                    let mapped = plan.mapping[&backup[i].radio_id];
                    prop_assert!(
                        !lm.contains_key(&backup[i].public_key)
                            && !ls.contains(&mapped)
                            && !lm.values().any(|&v| v == mapped)
                            && seen.insert(mapped)
                    );
                }
                let p = radio(probe_rid);
                prop_assert_eq!(
                    remap_radio_id(&plan.mapping, p),
                    plan.mapping.get(&p).copied().unwrap_or(p)
                );
            }
        }
    }

    #[test]
    fn proptest_diff_channel_slots_idempotence_and_occupant_change(
        prior_spec in prop::collection::btree_map(0u8..12, (1u8..6, any::<bool>()), 0..8),
        obs_spec in prop::collection::btree_map(0u8..12, prop::option::of((1u8..6, any::<bool>())), 0..10),
        prune_beyond in prop::option::of(1u8..12),
    ) {
        let mut next_id = 1u8;
        let prior: Vec<PersistedChannelSlot> = prior_spec
            .iter()
            .map(|(&slot, &(sec, renamed))| {
                let id = cid(next_id);
                next_id = next_id.wrapping_add(1);
                pslot(
                    id,
                    slot,
                    if renamed { "OldA" } else { "OldB" },
                    &[sec; 16],
                )
            })
            .collect();
        let mut configured = Vec::new();
        let mut unconfigured = Vec::new();
        for (&slot, entry) in &obs_spec {
            match entry {
                Some((sec, renamed)) => {
                    configured.push(cinfo(slot, if *renamed { "NewA" } else { "NewB" }, vec![*sec; 16]));
                }
                None => unconfigured.push(ChannelSlotIndex(slot)),
            }
        }
        let prune = prune_beyond.map(ChannelSlotIndex);
        let plan = diff_channel_slots(&prior, &configured, &unconfigured, prune);

        for (&slot, &(prior_sec, _)) in &prior_spec {
            let slot_idx = ChannelSlotIndex(slot);
            let pruned = prune.is_some_and(|limit| slot >= limit.0);
            let expected_change = match obs_spec.get(&slot) {
                _ if pruned => true,
                Some(Some((obs_sec, _))) => *obs_sec != prior_sec,
                Some(None) => true,
                None => false,
            };
            prop_assert_eq!(plan.occupant_changed_slots.contains(&slot_idx), expected_change);
            if expected_change {
                prop_assert!(plan.message_wipes.contains(&slot_idx));
            }
        }

        let after = apply_plan_to_prior(&prior, &plan, &mut next_id);
        let second = diff_channel_slots(&after, &configured, &unconfigured, prune);
        prop_assert!(second.occupant_changed_slots.is_empty());
        prop_assert!(second.deletions.is_empty());
        let all_same_secret = second
            .upserts
            .iter()
            .all(|u| matches!(u, ChannelSlotUpsert::UpdateSameSecret { .. }));
        prop_assert!(all_same_secret);
    }
}
