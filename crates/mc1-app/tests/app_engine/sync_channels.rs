use crate::common::raw::{
    FIXED_EPOCH, ack_writes_collect, channel_data_frame, channel_info_frame, channel_message_frame,
    clock, contacts_end_frame, contacts_start_frame, current_time_frame,
    device_info_frame_with_model, err_frame, make_clamped_key64, make_test_message_dto,
    no_more_messages_frame, ok_frame, open_engine, private_key_frame, rx, seed_device, seed_pubkey,
    seed_uuid, self_info_frame, tick,
};
use mc1_app::{
    AppEngine, AppEngineError, ConnectionPhase, EngineClock, EngineEffect, EngineInput,
    OpCompletion, OpError, PushEvent, RadioCommandOutput, RemoteOpId, StepError, SyncPhaseStatus,
    SyncResult, WriteId, WriteOutcome,
};
use mc1_codecs::media::{MCO_IMAGE_APP_DATA_TYPE, encode_channel_app_data_envelope};
use mc1_codecs::{LinkGeneration, MonotonicMillis, RadioId, UnixSeconds};
use mc1_store::backup::dto::{BroadcastDeliveryStatus, MessageStatus};
use mc1_store::db::SqliteStore;
use mc1_store::store::messages::MESSAGE_DIRECTION_INCOMING;
use meshcore::CommandCode;

fn empty_ch(i: u8) -> Vec<Vec<u8>> {
    vec![channel_info_frame(i, "", &[0; 16])]
}
fn ch_frame(i: u8, n: &str, fill: u8) -> Vec<Vec<u8>> {
    vec![channel_info_frame(i, n, &[fill; 16])]
}

fn seed_ch_msg(
    store: &SqliteStore,
    id: [u8; 16],
    rid: RadioId,
    channel_id: [u8; 16],
    text: &str,
    ts: u32,
) {
    let mut m = make_test_message_dto(
        id,
        rid,
        None,
        Some(channel_id),
        text,
        ts,
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    (m.sender_node_name, m.sender_timestamp, m.send_count) = (Some("Peer".into()), None, 1);
    store.save_message(&m).unwrap();
}

fn push_sends(dst: &mut Vec<(LinkGeneration, WriteId, Vec<u8>)>, effs: &[EngineEffect]) {
    for e in effs {
        if let EngineEffect::Transport(mc1_app::TransportDirective::SendFrame {
            generation,
            write_id,
            bytes,
        }) = e
        {
            dst.push((*generation, *write_id, bytes.to_vec()));
        }
    }
}

fn drive_sync(
    e: &mut AppEngine,
    g: LinkGeneration,
    init: &[EngineEffect],
    mut clk: EngineClock,
    mut on_frame: impl FnMut(&[u8], EngineClock) -> Vec<Vec<u8>>,
) -> Vec<EngineEffect> {
    let (mut all, mut pending) = (init.to_vec(), Vec::new());
    push_sends(&mut pending, init);
    for _ in 0..256 {
        if pending.is_empty() {
            let done = all.iter().any(|x| {
                matches!(
                    x,
                    EngineEffect::Push(mc1_app::PushEvent::SyncCompleted { .. })
                )
            });
            if done && e.next_deadline().is_none() {
                break;
            }
            let Some(dl) = e.next_deadline().filter(|d| d.0 >= clk.monotonic.0) else {
                break;
            };
            clk.monotonic = dl;
            let effs = tick(e, clk);
            push_sends(&mut pending, &effs);
            all.extend(effs);
            continue;
        }
        let mut batch = Vec::new();
        for (lg, wid, b) in std::mem::take(&mut pending) {
            let comp = e
                .step(
                    EngineInput::WriteCompleted {
                        generation: lg,
                        write_id: wid,
                        outcome: WriteOutcome::Acked,
                    },
                    clk,
                )
                .expect("comp");
            push_sends(&mut pending, &comp);
            all.extend(comp);
            batch.push(b);
        }
        for b in batch {
            for r in on_frame(&b, clk) {
                let effs = rx(e, g, r, clk);
                push_sends(&mut pending, &effs);
                all.extend(effs);
            }
        }
    }
    all
}

fn std_replies(
    b: &[u8],
    clk: EngineClock,
    pk: Option<[u8; 64]>,
    on_ch: &mut impl FnMut(u8, EngineClock) -> Vec<Vec<u8>>,
) -> Vec<Vec<u8>> {
    match b.first().copied() {
        Some(0x17) => vec![pk.map_or_else(|| err_frame(0x01), private_key_frame)],
        Some(0x04) => vec![contacts_start_frame(0), contacts_end_frame(Some(0))],
        Some(0x1F) => on_ch(b[1], clk),
        Some(0x0A) => vec![no_more_messages_frame()],
        Some(0x05) => vec![current_time_frame(clk.unix.0)],
        _ => vec![ok_frame()],
    }
}

fn connect_sync(
    e: &mut AppEngine,
    pk: [u8; 32],
    name: &str,
    max_ch: u8,
    clk: EngineClock,
) -> (LinkGeneration, Vec<EngineEffect>) {
    let e1 = e
        .step(
            EngineInput::TransportConnected {
                endpoint: None,
                utc_offset_secs: None,
            },
            clk,
        )
        .unwrap();
    let g = e.active().unwrap().generation();
    let mut ign = Vec::new();
    let _ = ack_writes_collect(e, &e1, clk, &mut ign);
    let e2 = rx(
        e,
        g,
        device_info_frame_with_model(7, 100, max_ch, "RAK 4631"),
        clk,
    );
    let _ = ack_writes_collect(e, &e2, clk, &mut ign);
    (g, rx(e, g, self_info_frame(pk, name), clk))
}

fn sync_res(effs: &[EngineEffect]) -> SyncResult {
    effs.iter()
        .find_map(|e| {
            if let EngineEffect::Push(mc1_app::PushEvent::SyncCompleted { result, .. }) = e {
                Some(result.clone())
            } else {
                None
            }
        })
        .expect("SyncCompleted")
}

#[test]
fn channel_sync_reconciles_slots_and_wipes_messages_on_secret_change() {
    let (_d, store, mut e) = open_engine();
    let (rid, pk) = (RadioId(seed_uuid(5002)), seed_pubkey(0x61));
    store
        .save_device(&seed_device(rid.0, pk, "PipeRadio"))
        .unwrap();
    let (g, seed) = connect_sync(&mut e, pk, "PipeRadio", 8, clock(0, 0));
    let mut on_ch1 = |i, _| match i {
        0 => ch_frame(0, "Public", 0x01),
        2 => ch_frame(2, "Ops", 0x22),
        5 => ch_frame(5, "Med", 0x55),
        _ => empty_ch(i),
    };
    let mut exported_key = false;
    let effs1 = drive_sync(&mut e, g, &seed, clock(0, 0), |b, c| {
        if b.first() == Some(&meshcore::CommandCode::ExportPrivateKey.as_byte()) {
            exported_key = true;
        }
        std_replies(b, c, Some(make_clamped_key64(0x61)), &mut on_ch1)
    });
    let res1 = sync_res(&effs1);
    assert!(
        res1.contacts == SyncPhaseStatus::Clean
            && res1.channels == SyncPhaseStatus::Clean
            && exported_key
    );
    let saved1 = store.fetch_channels(rid.0).unwrap();
    assert_eq!(
        saved1
            .iter()
            .map(|c| (c.slot_index, c.name.as_str()))
            .collect::<Vec<_>>(),
        vec![(Some(0), "Public"), (Some(2), "Ops"), (Some(5), "Med")]
    );

    let slot2_before = store.fetch_channel_by_index(rid.0, 2).unwrap().unwrap();
    seed_ch_msg(
        &store,
        seed_uuid(5125),
        rid,
        slot2_before.id,
        "ops-old-msg",
        FIXED_EPOCH,
    );

    let e_re = e
        .step(
            EngineInput::TriggerFullSync {
                force_full_sync: true,
            },
            clock(15_000, 15),
        )
        .unwrap();
    let mut on_ch2 = |i, _| match i {
        0 => ch_frame(0, "Public", 0x01),
        2 => ch_frame(2, "OpsV2", 0x23),
        _ => empty_ch(i),
    };
    let effs2 = drive_sync(&mut e, g, &e_re, clock(15_000, 15), |b, c| {
        std_replies(b, c, None, &mut on_ch2)
    });
    assert_eq!(sync_res(&effs2).channels, SyncPhaseStatus::Clean);
    let changed = effs2
        .iter()
        .find_map(|x| {
            if let EngineEffect::Push(mc1_app::PushEvent::ChannelSlotOccupantsChanged {
                changed_slots,
                ..
            }) = x
            {
                Some(changed_slots.iter().map(|s| s.0).collect::<Vec<_>>())
            } else {
                None
            }
        })
        .expect("occupant change effect");
    assert_eq!(changed, vec![2, 5]);
    let saved2 = store.fetch_channels(rid.0).unwrap();
    assert_eq!(
        saved2
            .iter()
            .filter(|c| c.slot_index.is_some())
            .map(|c| (c.slot_index, c.name.as_str()))
            .collect::<Vec<_>>(),
        vec![(Some(0), "Public"), (Some(2), "OpsV2")]
    );
    let slot2_after = store.fetch_channel_by_index(rid.0, 2).unwrap().unwrap();
    assert_ne!(slot2_after.id, slot2_before.id);
    assert!(
        store
            .fetch_channel_message_window(rid.0, slot2_after.id, None, 50)
            .unwrap()
            .messages
            .is_empty()
    );
    assert_eq!(
        store
            .fetch_channel_message_window(rid.0, slot2_before.id, None, 50)
            .unwrap()
            .messages
            .len(),
        1
    );
}

fn drive_until_sync_completed(
    e: &mut AppEngine,
    g: LinkGeneration,
    init: &[EngineEffect],
    mut clk: EngineClock,
    mut on_frame: impl FnMut(&[u8], EngineClock) -> Vec<Vec<u8>>,
) -> (EngineClock, Vec<EngineEffect>) {
    let (mut all, mut pending) = (init.to_vec(), Vec::new());
    push_sends(&mut pending, init);
    for _ in 0..256 {
        let done = all
            .iter()
            .any(|x| matches!(x, EngineEffect::Push(PushEvent::SyncCompleted { .. })));
        if done && pending.is_empty() {
            break;
        }
        if pending.is_empty() {
            let Some(dl) = e.next_deadline() else {
                break;
            };
            clk.monotonic = MonotonicMillis(dl.0.max(clk.monotonic.0));
            clk.unix = UnixSeconds(FIXED_EPOCH + (clk.monotonic.0 / 1_000) as u32);
            let effs = tick(e, clk);
            push_sends(&mut pending, &effs);
            all.extend(effs);
            continue;
        }
        let mut batch = Vec::new();
        for (lg, wid, b) in std::mem::take(&mut pending) {
            let comp = e
                .step(
                    EngineInput::WriteCompleted {
                        generation: lg,
                        write_id: wid,
                        outcome: WriteOutcome::Acked,
                    },
                    clk,
                )
                .expect("comp");
            push_sends(&mut pending, &comp);
            all.extend(comp);
            batch.push(b);
        }
        for b in batch {
            for r in on_frame(&b, clk) {
                let effs = rx(e, g, r, clk);
                push_sends(&mut pending, &effs);
                all.extend(effs);
            }
        }
    }
    (clk, all)
}

fn drive_pending_until_idle(
    e: &mut AppEngine,
    g: LinkGeneration,
    init: &[EngineEffect],
    clk: EngineClock,
    mut on_frame: impl FnMut(&[u8], EngineClock) -> Vec<Vec<u8>>,
) -> (EngineClock, Vec<EngineEffect>) {
    let (mut all, mut pending) = (init.to_vec(), Vec::new());
    push_sends(&mut pending, init);
    for _ in 0..128 {
        if pending.is_empty() {
            break;
        }
        let mut batch = Vec::new();
        for (lg, wid, b) in std::mem::take(&mut pending) {
            let comp = e
                .step(
                    EngineInput::WriteCompleted {
                        generation: lg,
                        write_id: wid,
                        outcome: WriteOutcome::Acked,
                    },
                    clk,
                )
                .expect("comp");
            push_sends(&mut pending, &comp);
            all.extend(comp);
            batch.push(b);
        }
        for b in batch {
            for r in on_frame(&b, clk) {
                let effs = rx(e, g, r, clk);
                push_sends(&mut pending, &effs);
                all.extend(effs);
            }
        }
    }
    (clk, all)
}

#[test]
fn vacated_slot_externally_populated_promotes_unassigned_catchup_on_retry_and_across_disconnect() {
    let (_d, store, mut e) = open_engine();
    let (rid, pk) = (RadioId(seed_uuid(5201)), seed_pubkey(0x71));
    store
        .save_device(&seed_device(rid.0, pk, "VacateRadio"))
        .unwrap();

    let (g1, seed1) = connect_sync(&mut e, pk, "VacateRadio", 4, clock(0, 0));
    let mut on_ch1 = |i, _| match i {
        0 => ch_frame(0, "Public", 0x01),
        1 => ch_frame(1, "OldSlot1", 0xAA),
        _ => empty_ch(i),
    };
    let effs1 = drive_sync(&mut e, g1, &seed1, clock(0, 0), |b, c| {
        std_replies(b, c, None, &mut on_ch1)
    });
    assert_eq!(sync_res(&effs1).channels, SyncPhaseStatus::Clean);
    assert!(store.fetch_channel_by_index(rid.0, 1).unwrap().is_some());

    let clear_fx = e
        .step(
            EngineInput::ClearChannel {
                op_id: RemoteOpId(10),
                channel_index: 1,
            },
            clock(1_000, 1),
        )
        .unwrap();
    let (_, clear_done) =
        drive_pending_until_idle(&mut e, g1, &clear_fx, clock(1_000, 1), |_, _| {
            vec![ok_frame()]
        });
    assert!(clear_done.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::RadioCommandCompleted {
            op_id: RemoteOpId(10),
            result: Ok(RadioCommandOutput::Unit),
        })
    )));
    assert!(store.fetch_channel_by_index(rid.0, 1).unwrap().is_none());
    assert_eq!(store.fetch_channels(rid.0).unwrap().len(), 1);

    let _ = e
        .step(
            EngineInput::TransportDisconnected {
                generation: g1,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clock(2_000, 2),
        )
        .unwrap();

    let dg_env = encode_channel_app_data_envelope(&[0x14, 1, 2, 3, 4], "Bob");
    let mut catchup_frames = std::collections::VecDeque::from(vec![
        channel_message_frame(1, 0, 0, FIXED_EPOCH + 10, "Bob: hello after vacate"),
        channel_data_frame(12, 1, 0, MCO_IMAGE_APP_DATA_TYPE, &dg_env),
    ]);
    let (g2, seed2) = connect_sync(&mut e, pk, "VacateRadio", 4, clock(5_000, 5));
    let (clk2, effs2) = drive_until_sync_completed(&mut e, g2, &seed2, clock(5_000, 5), |b, c| {
        match b.first().copied() {
            Some(0x17) => vec![err_frame(0x01)],
            Some(0x04) => vec![contacts_start_frame(0), contacts_end_frame(Some(0))],
            Some(0x1F) => match b[1] {
                0 => ch_frame(0, "Public", 0x01),
                1 => Vec::new(),
                i => empty_ch(i),
            },
            Some(0x0A) => vec![
                catchup_frames
                    .pop_front()
                    .unwrap_or_else(no_more_messages_frame),
            ],
            Some(0x05) => vec![current_time_frame(c.unix.0)],
            _ => vec![ok_frame()],
        }
    });
    let res2 = sync_res(&effs2);
    assert_eq!(res2.contacts, SyncPhaseStatus::Clean);
    assert_eq!(res2.channels, SyncPhaseStatus::Failed);
    assert_eq!(res2.messages, SyncPhaseStatus::Clean);
    assert_eq!(res2.failed_channel_indices, vec![1, 2, 3]);
    assert_eq!(e.active().unwrap().phase(), ConnectionPhase::Ready);
    assert!(e.next_deadline().is_some());
    assert_eq!(
        store
            .fetch_unassigned_channel_messages(rid.0, 1)
            .unwrap()
            .len(),
        2,
        "positive witness: catch-up text and datagram buffered in unassigned_channel_messages"
    );
    assert!(store.fetch_channel_by_index(rid.0, 1).unwrap().is_none());

    let _ = e
        .step(
            EngineInput::TransportDisconnected {
                generation: g2,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clock(clk2.monotonic.0 + 100, 20),
        )
        .unwrap();
    assert_eq!(
        store
            .fetch_unassigned_channel_messages(rid.0, 1)
            .unwrap()
            .len(),
        2,
        "unassigned catch-up frames must survive intervening disconnect"
    );

    let (g3, seed3) = connect_sync(
        &mut e,
        pk,
        "VacateRadio",
        4,
        clock(clk2.monotonic.0 + 500, 21),
    );
    let mut on_ch3 = |i, _| match i {
        0 => ch_frame(0, "Public", 0x01),
        1 => ch_frame(1, "ChannelB", 0xBB),
        _ => empty_ch(i),
    };
    let effs3 = drive_sync(
        &mut e,
        g3,
        &seed3,
        clock(clk2.monotonic.0 + 500, 21),
        |b, c| std_replies(b, c, None, &mut on_ch3),
    );
    assert_eq!(sync_res(&effs3).channels, SyncPhaseStatus::Clean);
    assert!(
        store
            .fetch_unassigned_channel_messages(rid.0, 1)
            .unwrap()
            .is_empty()
    );
    let ch_b = store.fetch_channel_by_index(rid.0, 1).unwrap().unwrap();
    assert_eq!(ch_b.name, "ChannelB");
    let msgs_b = store
        .fetch_channel_message_window(rid.0, ch_b.id, None, 20)
        .unwrap()
        .messages;
    assert_eq!(msgs_b.len(), 2);
    assert!(msgs_b.iter().any(|m| m.text == "hello after vacate"));
    assert!(msgs_b.iter().any(|m| {
        m.payload_kind == mc1_store::backup::dto::MessagePayloadKind::McoImage
            && m.text.is_empty()
            && m.media_blob.as_deref() == Some(dg_env.as_slice())
            && !m.has_wire_send_time
    }));

    let _ = e
        .step(
            EngineInput::TransportDisconnected {
                generation: g3,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clock(clk2.monotonic.0 + 2_000, 25),
        )
        .unwrap();
    let mut slot2_catchup = std::collections::VecDeque::from(vec![channel_message_frame(
        2,
        0,
        0,
        FIXED_EPOCH + 26,
        "Carol: retry timer catchup",
    )]);
    let t4 = clk2.monotonic.0 + 3_000;
    let (g4, seed4) = connect_sync(&mut e, pk, "VacateRadio", 4, clock(t4, 26));
    let (clk4, effs4) =
        drive_until_sync_completed(&mut e, g4, &seed4, clock(t4, 26), |b, c| {
            match b.first().copied() {
                Some(0x17) => vec![err_frame(0x01)],
                Some(0x04) => vec![contacts_start_frame(0), contacts_end_frame(Some(0))],
                Some(0x1F) => match b[1] {
                    0 => ch_frame(0, "Public", 0x01),
                    1 => ch_frame(1, "ChannelB", 0xBB),
                    2 => Vec::new(),
                    i => empty_ch(i),
                },
                Some(0x0A) => vec![
                    slot2_catchup
                        .pop_front()
                        .unwrap_or_else(no_more_messages_frame),
                ],
                Some(0x05) => vec![current_time_frame(c.unix.0)],
                _ => vec![ok_frame()],
            }
        });
    assert_eq!(sync_res(&effs4).channels, SyncPhaseStatus::Failed);
    assert_eq!(e.active().unwrap().generation(), g4);
    assert_eq!(
        store
            .fetch_unassigned_channel_messages(rid.0, 2)
            .unwrap()
            .len(),
        1
    );
    let retry_dl = e.next_deadline().expect("channel-sync retry deadline");
    let retry_clk = EngineClock {
        monotonic: retry_dl,
        unix: UnixSeconds(clk4.unix.0 + 3),
    };
    let retry_fx = tick(&mut e, retry_clk);
    let (_, _) = drive_pending_until_idle(&mut e, g4, &retry_fx, retry_clk, |b, _| {
        assert_eq!(b.first().copied(), Some(CommandCode::GetChannel.as_byte()));
        match b[1] {
            2 => ch_frame(2, "ChannelC", 0xCC),
            i => empty_ch(i),
        }
    });
    assert_eq!(e.active().unwrap().generation(), g4);
    assert_eq!(e.active().unwrap().phase(), ConnectionPhase::Ready);
    assert_eq!(e.next_deadline(), None);
    assert!(
        store
            .fetch_unassigned_channel_messages(rid.0, 2)
            .unwrap()
            .is_empty()
    );
    let ch_c = store.fetch_channel_by_index(rid.0, 2).unwrap().unwrap();
    let msgs_c = store
        .fetch_channel_message_window(rid.0, ch_c.id, None, 20)
        .unwrap()
        .messages;
    assert_eq!(msgs_c.len(), 1);
    assert_eq!(msgs_c[0].text, "retry timer catchup");
}

#[test]
fn occupied_slot_reassigned_isolates_catchup_and_deferred_sends_without_leaking_to_prior_occupant()
{
    let (_d, store, mut e) = open_engine();
    let (rid, pk) = (RadioId(seed_uuid(5202)), seed_pubkey(0x72));
    store
        .save_device(&seed_device(rid.0, pk, "ReassignRadio"))
        .unwrap();

    let (g1, seed1) = connect_sync(&mut e, pk, "ReassignRadio", 4, clock(0, 0));
    let mut on_ch1 = |i, _| match i {
        0 => ch_frame(0, "Public", 0x01),
        1 => ch_frame(1, "ChannelA", 0xAA),
        _ => empty_ch(i),
    };
    let effs1 = drive_sync(&mut e, g1, &seed1, clock(0, 0), |b, c| {
        std_replies(b, c, None, &mut on_ch1)
    });
    assert_eq!(sync_res(&effs1).channels, SyncPhaseStatus::Clean);
    let pub_ch = store.fetch_channel_by_index(rid.0, 0).unwrap().unwrap();
    let ch_a = store.fetch_channel_by_index(rid.0, 1).unwrap().unwrap();
    seed_ch_msg(
        &store,
        seed_uuid(5210),
        rid,
        ch_a.id,
        "channel-a-history",
        FIXED_EPOCH,
    );

    let _ = e
        .step(
            EngineInput::TransportDisconnected {
                generation: g1,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clock(2_000, 2),
        )
        .unwrap();

    let mut secret_b_catchup = std::collections::VecDeque::from(vec![
        channel_message_frame(1, 0, 0, FIXED_EPOCH + 10, "Bob: secret-b-msg-1"),
        channel_message_frame(1, 0, 0, FIXED_EPOCH + 11, "Bob: secret-b-msg-2"),
    ]);
    let (g2, seed2) = connect_sync(&mut e, pk, "ReassignRadio", 4, clock(5_000, 5));
    let (clk2, effs2) = drive_until_sync_completed(&mut e, g2, &seed2, clock(5_000, 5), |b, c| {
        match b.first().copied() {
            Some(0x17) => vec![err_frame(0x01)],
            Some(0x04) => vec![contacts_start_frame(0), contacts_end_frame(Some(0))],
            Some(0x1F) => match b[1] {
                0 => ch_frame(0, "Public", 0x01),
                1 => Vec::new(),
                i => empty_ch(i),
            },
            Some(0x0A) => vec![
                secret_b_catchup
                    .pop_front()
                    .unwrap_or_else(no_more_messages_frame),
            ],
            Some(0x05) => vec![current_time_frame(c.unix.0)],
            _ => vec![ok_frame()],
        }
    });
    assert_eq!(sync_res(&effs2).channels, SyncPhaseStatus::Failed);
    assert_eq!(e.active().unwrap().phase(), ConnectionPhase::Ready);
    assert_eq!(
        store
            .fetch_unassigned_channel_messages(rid.0, 1)
            .unwrap()
            .len(),
        2
    );
    let ch_a_pre = store
        .fetch_channel_message_window(rid.0, ch_a.id, None, 20)
        .unwrap()
        .messages;
    assert_eq!(
        ch_a_pre.iter().map(|m| m.text.as_str()).collect::<Vec<_>>(),
        vec!["channel-a-history"],
        "unverified slot 1 catch-up must not leak into Channel_A before verification"
    );

    let deferred_a_mid = seed_uuid(5211);
    let fx_defer = e
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: deferred_a_mid,
                channel_id: ch_a.id,
                text: "must-not-send-to-secret-b".into(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clock(clk2.monotonic.0 + 10, 15),
        )
        .unwrap();
    assert!(
        !fx_defer.iter().any(|x| matches!(
            x,
            EngineEffect::Transport(mc1_app::TransportDirective::SendFrame { .. })
        )),
        "outbound send to unverified slot 1 must be deferred"
    );

    let pub_mid = seed_uuid(5212);
    let fx_pub = e
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: pub_mid,
                channel_id: pub_ch.id,
                text: "verified-slot-0-proceeds".into(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clock(clk2.monotonic.0 + 20, 15),
        )
        .unwrap();
    let (_, _) = drive_pending_until_idle(
        &mut e,
        g2,
        &fx_pub,
        clock(clk2.monotonic.0 + 20, 15),
        |b, _| {
            assert_eq!(
                b.first().copied(),
                Some(CommandCode::SendChannelMessage.as_byte())
            );
            assert_eq!(b[2], 0);
            vec![ok_frame()]
        },
    );

    let retry_dl = e.next_deadline().expect("channel-sync retry deadline");
    let retry_clk = EngineClock {
        monotonic: retry_dl,
        unix: UnixSeconds(clk2.unix.0 + 3),
    };
    let retry_fx = tick(&mut e, retry_clk);
    let (_, retry_all) = drive_pending_until_idle(&mut e, g2, &retry_fx, retry_clk, |b, _| {
        assert_ne!(
            b.first().copied(),
            Some(CommandCode::SendChannelMessage.as_byte()),
            "deferred Channel_A send must never transmit onto reassigned slot 1"
        );
        match b[1] {
            1 => ch_frame(1, "ChannelB", 0xBB),
            i => empty_ch(i),
        }
    });
    assert!(retry_all.iter().any(|x| matches!(
        x,
        EngineEffect::Push(PushEvent::ChannelSlotOccupantsChanged { changed_slots, .. })
            if changed_slots.contains(&mc1_codecs::ChannelSlotIndex(1))
    )));
    assert!(
        store
            .fetch_unassigned_channel_messages(rid.0, 1)
            .unwrap()
            .is_empty()
    );

    let ch_b = store.fetch_channel_by_index(rid.0, 1).unwrap().unwrap();
    assert_ne!(ch_b.id, ch_a.id);
    let mut msgs_b: Vec<String> = store
        .fetch_channel_message_window(rid.0, ch_b.id, None, 20)
        .unwrap()
        .messages
        .into_iter()
        .map(|m| m.text)
        .collect();
    msgs_b.sort();
    assert_eq!(
        msgs_b,
        vec!["secret-b-msg-1", "secret-b-msg-2"],
        "positive witness: 100% of catch-up messages landed in Channel_B"
    );

    let ch_a_after = store.fetch_channel_by_id(ch_a.id).unwrap().unwrap();
    assert_eq!(ch_a_after.slot_index, None);
    let msgs_a: Vec<String> = store
        .fetch_channel_message_window(rid.0, ch_a.id, None, 20)
        .unwrap()
        .messages
        .into_iter()
        .map(|m| m.text)
        .collect();
    assert!(
        !msgs_a.iter().any(|t| t.starts_with("secret-b-")),
        "zero Secret_B catch-up rows may leak into Channel_A"
    );
    assert_eq!(
        store.fetch_message(deferred_a_mid).unwrap().unwrap().status,
        MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Failed)
    );
}

#[test]
fn unslotted_channel_rejects_send_with_channel_not_slotted_and_delete_channel_cascades() {
    let (_d, store, mut e) = open_engine();
    let (rid, pk) = (RadioId(seed_uuid(5203)), seed_pubkey(0x73));
    store
        .save_device(&seed_device(rid.0, pk, "UnslottedRadio"))
        .unwrap();

    let (g1, seed1) = connect_sync(&mut e, pk, "UnslottedRadio", 4, clock(0, 0));
    let mut on_ch1 = |i, _| match i {
        0 => ch_frame(0, "Public", 0x01),
        1 => ch_frame(1, "ArchiveMe", 0xAA),
        2 => ch_frame(2, "LeaveMe", 0xBB),
        _ => empty_ch(i),
    };
    let _ = drive_sync(&mut e, g1, &seed1, clock(0, 0), |b, c| {
        std_replies(b, c, None, &mut on_ch1)
    });
    let archived = store.fetch_channel_by_index(rid.0, 1).unwrap().unwrap();
    let slotted_leave = store.fetch_channel_by_index(rid.0, 2).unwrap().unwrap();
    let archived_msg_id = seed_uuid(5220);
    let leave_msg_id = seed_uuid(5221);
    seed_ch_msg(
        &store,
        archived_msg_id,
        rid,
        archived.id,
        "archived-history",
        FIXED_EPOCH,
    );
    seed_ch_msg(
        &store,
        leave_msg_id,
        rid,
        slotted_leave.id,
        "leave-history",
        FIXED_EPOCH + 1,
    );

    let re_fx = e
        .step(
            EngineInput::TriggerFullSync {
                force_full_sync: true,
            },
            clock(5_000, 5),
        )
        .unwrap();
    let mut on_ch2 = |i, _| match i {
        0 => ch_frame(0, "Public", 0x01),
        2 => ch_frame(2, "LeaveMe", 0xBB),
        _ => empty_ch(i),
    };
    let _ = drive_sync(&mut e, g1, &re_fx, clock(5_000, 5), |b, c| {
        std_replies(b, c, None, &mut on_ch2)
    });
    assert_eq!(
        store
            .fetch_channel_by_id(archived.id)
            .unwrap()
            .unwrap()
            .slot_index,
        None
    );

    let send_err = e
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: seed_uuid(5222),
                channel_id: archived.id,
                text: "cannot-send-unslotted".into(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clock(6_000, 6),
        )
        .unwrap_err();
    assert!(matches!(
        send_err,
        StepError {
            error: AppEngineError::Op(OpError::ChannelNotSlotted),
            ..
        }
    ));

    let rxn_err = e
        .step(
            EngineInput::EnqueueReaction {
                reaction_id: None,
                target_message_id: archived_msg_id,
                emoji: "👍".into(),
                contact_id: None,
                channel_id: Some(archived.id),
                sender_name: "UnslottedRadio".into(),
            },
            clock(6_010, 6),
        )
        .unwrap_err();
    assert!(matches!(
        rxn_err,
        StepError {
            error: AppEngineError::Op(OpError::ChannelNotSlotted),
            ..
        }
    ));

    let leave_fx = e
        .step(
            EngineInput::DeleteChannel {
                op_id: RemoteOpId(20),
                radio_id: rid,
                channel_id: slotted_leave.id,
            },
            clock(7_000, 7),
        )
        .unwrap();
    let mut cleared_slot = None;
    let (_, leave_all) =
        drive_pending_until_idle(&mut e, g1, &leave_fx, clock(7_000, 7), |b, _| {
            if b.first().copied() == Some(CommandCode::SetChannel.as_byte()) {
                cleared_slot = Some(b[1]);
            }
            vec![ok_frame()]
        });
    assert_eq!(cleared_slot, Some(2));
    assert!(leave_all.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::RadioCommandCompleted {
            op_id: RemoteOpId(20),
            result: Ok(RadioCommandOutput::Unit),
        })
    )));
    assert!(
        store
            .fetch_channel_by_id(slotted_leave.id)
            .unwrap()
            .is_none()
    );
    assert!(store.fetch_message(leave_msg_id).unwrap().is_none());

    let _ = e
        .step(
            EngineInput::TransportDisconnected {
                generation: g1,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clock(8_000, 8),
        )
        .unwrap();
    assert_eq!(
        store
            .fetch_channel_message_window(rid.0, archived.id, None, 20)
            .unwrap()
            .messages
            .len(),
        1
    );
    let del_fx = e
        .step(
            EngineInput::DeleteChannel {
                op_id: RemoteOpId(21),
                radio_id: rid,
                channel_id: archived.id,
            },
            clock(9_000, 9),
        )
        .unwrap();
    assert!(del_fx.iter().any(|x| matches!(
        x,
        EngineEffect::Op(OpCompletion::RadioCommandCompleted {
            op_id: RemoteOpId(21),
            result: Ok(RadioCommandOutput::Unit),
        })
    )));
    assert!(!del_fx.iter().any(|x| matches!(
        x,
        EngineEffect::Transport(mc1_app::TransportDirective::SendFrame { .. })
    )));
    assert!(store.fetch_channel_by_id(archived.id).unwrap().is_none());
    assert!(store.fetch_message(archived_msg_id).unwrap().is_none());
    assert!(
        store
            .fetch_channel_message_window(rid.0, archived.id, None, 20)
            .unwrap()
            .messages
            .is_empty()
    );
}
