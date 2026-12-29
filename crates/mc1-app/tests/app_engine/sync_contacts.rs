use crate::common::raw::{
    FIXED_EPOCH, ack_writes_collect, channel_info_frame, clock, complete_handshake, contact_frame,
    contacts_end_frame, contacts_start_frame, current_time_frame, device_info_frame, err_frame,
    mesh_contact_for, no_more_messages_frame, ok_frame, open_engine, rx, seed_device, seed_pubkey,
    seed_uuid, self_info_frame, tick,
};
use mc1_app::{AppEngine, EngineClock, EngineEffect, EngineInput, SyncPhaseStatus};
use mc1_codecs::{DeviceId, LinkGeneration, RadioId};
use mc1_store::db::SqliteStore;
use meshcore::{ContactType, MeshContact};
use std::sync::Arc;

fn parse_since(b: &[u8]) -> Option<u32> {
    assert_eq!(b.first(), Some(&0x04));
    (b.len() >= 5).then(|| u32::from_le_bytes([b[1], b[2], b[3], b[4]]))
}
fn chat_at(pk_b: u8, name: &str, lm: u32) -> MeshContact {
    let mut c = mesh_contact_for(seed_pubkey(pk_b), name, ContactType::Chat, 0, Vec::new(), 0);
    (c.last_advertisement_secs, c.last_modified_secs) = (lm, lm);
    c
}
fn trig_sync(e: &mut AppEngine, force_full_sync: bool, clk: EngineClock) -> Vec<EngineEffect> {
    e.step(EngineInput::TriggerFullSync { force_full_sync }, clk)
        .unwrap()
}

fn contact_pks(store: &SqliteStore, rid: [u8; 16]) -> std::collections::BTreeSet<Vec<u8>> {
    store
        .fetch_contacts_without_avatars(rid)
        .unwrap()
        .into_iter()
        .map(|c| c.public_key)
        .collect()
}

fn setup(
    id: u32,
    pk_b: u8,
    name: &str,
    wm: u32,
    max_c: u16,
) -> (
    tempfile::TempDir,
    Arc<SqliteStore>,
    AppEngine,
    DeviceId,
    RadioId,
    [u8; 32],
) {
    let (dir, store, e) = open_engine();
    let (dev, rid, pk) = (
        DeviceId(seed_uuid(id)),
        RadioId(seed_uuid(id + 1)),
        seed_pubkey(pk_b),
    );
    let mut d = seed_device(dev.0, rid.0, pk, name, false);
    (d.last_contact_sync, d.max_contacts) = (wm, max_c);
    store.save_device(&d).unwrap();
    (dir, store, e, dev, rid, pk)
}

fn drive_sync_since(
    e: &mut AppEngine,
    g: LinkGeneration,
    init: &[EngineEffect],
    mut clk: EngineClock,
    cs: &[MeshContact],
    total: Option<u32>,
) -> (Vec<Option<u32>>, Vec<EngineEffect>) {
    let (mut rec, mut all) = (Vec::new(), Vec::new());
    let mut pending = ack_writes_collect(e, init, clk, &mut all);
    for _ in 0..64 {
        if pending.is_empty() {
            let Some(dl) = e.next_deadline() else { break };
            clk.monotonic = dl;
            let effs = tick(e, clk);
            pending.extend(ack_writes_collect(e, &effs, clk, &mut all));
            all.extend(effs);
            continue;
        }
        let mut next = Vec::new();
        for (_, _, b) in pending {
            let replies = match b.first().copied() {
                Some(0x17) => vec![err_frame(0x01)],
                Some(0x04) => {
                    rec.push(parse_since(&b));
                    let mut r = vec![contacts_start_frame(total.unwrap_or(cs.len() as u32))];
                    r.extend(cs.iter().map(contact_frame));
                    r.push(contacts_end_frame(Some(
                        cs.iter().map(|c| c.last_modified_secs).max().unwrap_or(0),
                    )));
                    r
                }
                Some(0x1F) => vec![channel_info_frame(
                    b.get(1).copied().unwrap_or(0),
                    "",
                    &[0; 16],
                )],
                Some(0x0A) => vec![no_more_messages_frame()],
                Some(0x05) => vec![current_time_frame(clk.unix.0)],
                _ => vec![ok_frame()],
            };
            for r in replies {
                let effs = rx(e, g, r, clk);
                next.extend(ack_writes_collect(e, &effs, clk, &mut all));
                all.extend(effs);
            }
        }
        pending = next;
    }
    (rec, all)
}

fn connect_sync_start(
    e: &mut AppEngine,
    dev: DeviceId,
    pk: [u8; 32],
    max_c: u16,
    clk: EngineClock,
) -> (LinkGeneration, Vec<EngineEffect>) {
    let e1 = e
        .step(
            EngineInput::TransportConnected {
                transport_id: dev,
                connection_method: None,
                utc_offset_secs: None,
            },
            clk,
        )
        .unwrap();
    let g = e.active().unwrap().generation();
    let mut ign = Vec::new();
    let _ = ack_writes_collect(e, &e1, clk, &mut ign);
    let e2 = rx(e, g, device_info_frame(7, max_c, 0), clk);
    let _ = ack_writes_collect(e, &e2, clk, &mut ign);
    let e3 = rx(e, g, self_info_frame(pk, "WatermarkRadio"), clk);
    let _ = ack_writes_collect(e, &e3, clk, &mut ign);
    (g, rx(e, g, current_time_frame(clk.unix.0), clk))
}

#[test]
fn contact_sync_watermark_incremental_fetch_and_orphan_pruning() {
    let (_d, _s, mut e, dev, _, pk) = setup(4001, 0x41, "AdvRadio", 0, 10);
    let (g, e3) = connect_sync_start(&mut e, dev, pk, 10, clock(0, 0));
    let mut ign = Vec::new();
    let _ = ack_writes_collect(&mut e, &e3, clock(0, 0), &mut ign);
    let a = rx(&mut e, g, err_frame(0x01), clock(10, 0));
    let _ = ack_writes_collect(&mut e, &a, clock(10, 0), &mut ign);
    let fail = rx(&mut e, g, err_frame(0x04), clock(20, 0));
    assert!(fail.iter().any(|x| matches!(x, EngineEffect::Push(mc1_app::PushEvent::SyncCompleted { result, .. }) if result.contacts == SyncPhaseStatus::Failed && !result.is_connection_usable())));

    let (_d, store, mut e, dev, rid, pk) = setup(4011, 0x42, "NoWmRadio", 0, 10);
    let (g, e3) = connect_sync_start(&mut e, dev, pk, 10, clock(0, 0));
    let (s, _) = drive_sync_since(
        &mut e,
        g,
        &e3,
        clock(0, 0),
        &[chat_at(0xA1, "Alice", FIXED_EPOCH - 10)],
        None,
    );
    assert_eq!(s, vec![None]);
    assert_eq!(
        store
            .fetch_device_by_radio_id(rid.0)
            .unwrap()
            .unwrap()
            .last_contact_sync,
        FIXED_EPOCH - 10
    );

    let (_d, _s, mut e, dev, rid, pk) = setup(4021, 0x43, "IncRadio", FIXED_EPOCH - 120, 10);
    let (g, e3) = connect_sync_start(&mut e, dev, pk, 10, clock(0, 0));
    let (s, init_fx) = drive_sync_since(
        &mut e,
        g,
        &e3,
        clock(0, 0),
        &[chat_at(0xA2, "Bob", FIXED_EPOCH - 120)],
        None,
    );
    assert_eq!(s, vec![None]);
    assert!(init_fx.iter().any(|x| matches!(
        x,
        EngineEffect::Push(mc1_app::PushEvent::ConnectionStateChanged(
            mc1_app::EngineConnectionState::Ready { radio_id, .. }
        )) if *radio_id == rid
    )));
    let mut adv = vec![meshcore::ResponseCode::Advertisement.as_byte()];
    adv.extend_from_slice(&seed_pubkey(0xFE));
    let _ = rx(&mut e, g, adv, clock(1_500, 2));
    let adv_dl = e.next_deadline().unwrap().0;
    let ef_inc = tick(&mut e, clock(adv_dl, 3));
    let (s_inc, _) = drive_sync_since(&mut e, g, &ef_inc, clock(adv_dl, 3), &[], None);
    assert_eq!(s_inc, vec![Some(FIXED_EPOCH - 121)]);

    let (_d, store, mut e, dev, rid, pk) = setup(4051, 0x46, "PruneRadio", 0, 10);
    let (g, _, _) = complete_handshake(&mut e, dev, pk, "PruneRadio", 7, None, clock(0, 0));
    let p1 = chat_at(0xC1, "Peer1", FIXED_EPOCH - 60);
    let orphan = chat_at(0xC3, "OrphanAdvert", FIXED_EPOCH - 40);
    let _ = store.save_contact_from_frame(rid.0, &p1).unwrap();
    let _ = store.save_contact_from_frame(rid.0, &orphan).unwrap();

    let ef_partial = trig_sync(&mut e, true, clock(1_500, 2));
    let (sf_partial, _) = drive_sync_since(
        &mut e,
        g,
        &ef_partial,
        clock(1_500, 2),
        std::slice::from_ref(&p1),
        Some(5),
    );
    assert_eq!(sf_partial, vec![None]);
    let pks_partial = contact_pks(&store, rid.0);
    assert!(
        pks_partial.contains(p1.public_key.as_slice())
            && pks_partial.contains(orphan.public_key.as_slice()),
        "orphan must be preserved when reported_total (5) != contacts.len() (1)"
    );

    let ef_full = trig_sync(&mut e, true, clock(2_000, 3));
    let (sf_full, ef_full_out) = drive_sync_since(
        &mut e,
        g,
        &ef_full,
        clock(2_000, 3),
        std::slice::from_ref(&p1),
        Some(1),
    );
    assert_eq!(sf_full, vec![None]);
    assert!(ef_full_out.iter().any(|x| matches!(
        x,
        EngineEffect::Push(mc1_app::PushEvent::ContactsDeleted {
            radio_id,
            contact_ids,
            clear_storage_full: false
        }) if *radio_id == rid && contact_ids.len() == 1
    )));
    let pks_after = contact_pks(&store, rid.0);
    assert!(pks_after.contains(p1.public_key.as_slice()));
    assert!(!pks_after.contains(orphan.public_key.as_slice()));
}

#[test]
fn auto_resync_budget_retries_3_times_at_2s_and_emits_sync_exhausted() {
    use mc1_app::{RESYNC_MAX_RETRY_ATTEMPTS, RESYNC_RETRY_INTERVAL_MS};

    let (_d, _s, mut e, dev, rid, pk) = setup(4201, 0x51, "ResyncFail", 0, 10);
    let (g, e3) = connect_sync_start(&mut e, dev, pk, 10, clock(0, 0));
    let mut ign = Vec::new();
    let _ = ack_writes_collect(&mut e, &e3, clock(0, 0), &mut ign);
    let a = rx(&mut e, g, err_frame(0x01), clock(10, 0));
    let _ = ack_writes_collect(&mut e, &a, clock(10, 0), &mut ign);
    let fail0 = rx(&mut e, g, err_frame(0x04), clock(20, 0));
    assert!(fail0.iter().any(|x| matches!(
        x,
        EngineEffect::Push(mc1_app::PushEvent::SyncCompleted { result, .. }) if result.contacts == SyncPhaseStatus::Failed
    )));
    assert!(!fail0.iter().any(|x| matches!(
        x,
        EngineEffect::Push(mc1_app::PushEvent::SyncExhausted { .. })
    )));

    let mut t = 20u64;
    let mut exhausted = false;
    for retry_idx in 1..=RESYNC_MAX_RETRY_ATTEMPTS {
        let dl = e.next_deadline().expect("2s resync retry deadline");
        assert_eq!(dl.0 - t, RESYNC_RETRY_INTERVAL_MS);
        t = dl.0;
        let start_fx = e.step(EngineInput::Tick, clock(t, 1)).unwrap();
        assert!(start_fx.contains(&EngineEffect::Push(mc1_app::PushEvent::SyncActivityStarted)));
        let mut sent = ack_writes_collect(&mut e, &start_fx, clock(t, 1), &mut ign);
        if sent.iter().any(|(_, _, b)| b.first() == Some(&0x01)) {
            let reset_fx = rx(&mut e, g, self_info_frame(pk, "ResyncFail"), clock(t, 1));
            sent = ack_writes_collect(&mut e, &reset_fx, clock(t, 1), &mut ign);
        }
        assert!(
            sent.iter().any(|(_, _, b)| b.first() == Some(&0x04)),
            "retry #{retry_idx} must issue GetContacts"
        );
        t += 10;
        let fail_fx = rx(&mut e, g, err_frame(0x04), clock(t, 1));
        assert!(fail_fx.contains(&EngineEffect::Push(mc1_app::PushEvent::SyncActivityEnded)));
        assert!(fail_fx.iter().any(|x| matches!(
            x,
            EngineEffect::Push(mc1_app::PushEvent::SyncCompleted { result, .. }) if result.contacts == SyncPhaseStatus::Failed
        )));
        let saw_ex = fail_fx.contains(&EngineEffect::Push(mc1_app::PushEvent::SyncExhausted {
            radio_id: rid,
            generation: g,
        }));
        if retry_idx < RESYNC_MAX_RETRY_ATTEMPTS {
            assert!(
                !saw_ex,
                "must not exhaust before attempt {RESYNC_MAX_RETRY_ATTEMPTS}"
            );
        } else {
            assert!(saw_ex, "must emit SyncExhausted after 3 failed retries");
            exhausted = true;
        }
    }
    assert!(exhausted);
    assert!(
        e.next_deadline().is_none(),
        "no 4th resync retry after SyncExhausted"
    );

    let (_d2, _s2, mut e2, dev2, rid2, pk2) = setup(4211, 0x52, "ResyncRecover", 0, 10);
    let (g2, e3_2) = connect_sync_start(&mut e2, dev2, pk2, 10, clock(0, 0));
    let _ = ack_writes_collect(&mut e2, &e3_2, clock(0, 0), &mut ign);
    let a2 = rx(&mut e2, g2, err_frame(0x01), clock(10, 0));
    let _ = ack_writes_collect(&mut e2, &a2, clock(10, 0), &mut ign);
    let _ = rx(&mut e2, g2, err_frame(0x04), clock(20, 0));

    let t1 = e2.next_deadline().unwrap().0;
    let r1 = e2.step(EngineInput::Tick, clock(t1, 1)).unwrap();
    let s1 = ack_writes_collect(&mut e2, &r1, clock(t1, 1), &mut ign);
    if s1.iter().any(|(_, _, b)| b.first() == Some(&0x01)) {
        let reset_fx = rx(
            &mut e2,
            g2,
            self_info_frame(pk2, "ResyncRecover"),
            clock(t1, 1),
        );
        let _ = ack_writes_collect(&mut e2, &reset_fx, clock(t1, 1), &mut ign);
    }
    let _ = rx(&mut e2, g2, err_frame(0x04), clock(t1 + 10, 1));

    let t2 = e2.next_deadline().unwrap().0;
    let mut r2 = e2.step(EngineInput::Tick, clock(t2, 2)).unwrap();
    let s2 = ack_writes_collect(&mut e2, &r2, clock(t2, 2), &mut ign);
    if s2.iter().any(|(_, _, b)| b.first() == Some(&0x01)) {
        r2 = rx(
            &mut e2,
            g2,
            self_info_frame(pk2, "ResyncRecover"),
            clock(t2, 2),
        );
    }
    let (_, all_fx) = drive_sync_since(&mut e2, g2, &r2, clock(t2, 2), &[], Some(0));
    assert!(all_fx.iter().any(|x| matches!(
        x,
        EngineEffect::Push(mc1_app::PushEvent::ConnectionStateChanged(mc1_app::EngineConnectionState::Ready { radio_id, .. }))
            if *radio_id == rid2
    )));
    assert!(!all_fx.iter().any(|x| matches!(
        x,
        EngineEffect::Push(mc1_app::PushEvent::SyncExhausted { .. })
    )));
}

#[test]
fn live_discovery_1s_last_modified_tie_avoids_full_contact_dump() {
    use crate::common::raw::{ack_writes, complete_handshake_with_contacts};
    use meshcore::{CommandCode, ResponseCode};

    let (_d, store, mut e) = open_engine();
    let (dev, self_pk, alice_pk) = (
        DeviceId(seed_uuid(715_201)),
        seed_pubkey(0x71),
        seed_pubkey(0x72),
    );
    let mut alice = mesh_contact_for(alice_pk, "Alice", ContactType::Chat, 1, vec![0xAA], 1);
    alice.last_modified_secs = FIXED_EPOCH;
    let (g, _, _) = complete_handshake_with_contacts(
        &mut e,
        dev,
        self_pk,
        "TestRadio",
        14,
        None,
        std::slice::from_ref(&alice),
        clock(1_000, 0),
    );
    let rid = e.active().unwrap().radio_id().unwrap();
    store
        .update_device_last_contact_sync(rid.0, FIXED_EPOCH)
        .unwrap();

    let mut adv_push = vec![ResponseCode::Advertisement.as_byte()];
    adv_push.extend_from_slice(&alice_pk);
    let _ = rx(&mut e, g, adv_push, clock(2_000, 0));
    let dl = e.next_deadline().expect("witness: debounce deadline armed");
    let fx_delta = tick(&mut e, clock(dl.0, 12));
    let delta_writes = ack_writes(&mut e, &fx_delta, clock(dl.0, 12));
    let get_contacts: Vec<_> = delta_writes
        .iter()
        .filter(|(_, _, b)| b.first() == Some(&CommandCode::GetContacts.as_byte()))
        .collect();
    assert_eq!(
        get_contacts.len(),
        1,
        "witness: incremental GetContacts emitted"
    );
    assert_eq!(
        get_contacts[0].2.len(),
        5,
        "incremental GetContacts carries 4-byte since_secs"
    );

    let _ = rx(&mut e, g, contacts_start_frame(1), clock(dl.0 + 10, 12));
    let _ = rx(&mut e, g, contact_frame(&alice), clock(dl.0 + 20, 12));
    let fx_end = rx(
        &mut e,
        g,
        contacts_end_frame(Some(FIXED_EPOCH)),
        clock(dl.0 + 30, 12),
    );
    assert!(fx_end.contains(&EngineEffect::Dirty(mc1_app::DirtyScopes::CONTACTS)));
    let mut full_dumps = 0usize;
    let mut t = dl.0 + 30;
    for _ in 0..6 {
        t += 15_000;
        let fx = tick(&mut e, clock(t, (t / 1_000) as u32));
        for (_, _, b) in ack_writes(&mut e, &fx, clock(t, (t / 1_000) as u32)) {
            if b.first() == Some(&CommandCode::GetContacts.as_byte()) && b.len() == 1 {
                full_dumps += 1;
            }
        }
    }
    assert_eq!(
        full_dumps, 0,
        "1s last_modified tie must NOT escalate to full GetContacts dump"
    );
}
