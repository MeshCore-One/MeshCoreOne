use crate::common::raw::{
    FIXED_EPOCH, ack_writes_collect, channel_info_frame, clock, contacts_end_frame,
    contacts_start_frame, current_time_frame, device_info_frame_with_model, err_frame,
    make_clamped_key64, make_test_message_dto, no_more_messages_frame, ok_frame, open_engine,
    private_key_frame, rx, seed_device, seed_pubkey, seed_uuid, self_info_frame, tick,
};
use mc1_app::WriteId;
use mc1_app::{
    AppEngine, EngineClock, EngineEffect, EngineInput, SyncPhaseStatus, SyncResult, WriteOutcome,
};
use mc1_codecs::{DeviceId, LinkGeneration, RadioId};
use mc1_store::db::SqliteStore;
use mc1_store::store::messages::{MESSAGE_DIRECTION_INCOMING, MESSAGE_STATUS_DELIVERED};

fn empty_ch(i: u8) -> Vec<Vec<u8>> {
    vec![channel_info_frame(i, "", &[0; 16])]
}
fn ch_frame(i: u8, n: &str, fill: u8) -> Vec<Vec<u8>> {
    vec![channel_info_frame(i, n, &[fill; 16])]
}

fn seed_ch_msg(store: &SqliteStore, id: [u8; 16], rid: RadioId, ch: u8, text: &str, ts: u32) {
    let mut m = make_test_message_dto(
        id,
        rid,
        None,
        Some(ch),
        text,
        ts,
        MESSAGE_DIRECTION_INCOMING,
        MESSAGE_STATUS_DELIVERED,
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
    dev: DeviceId,
    pk: [u8; 32],
    name: &str,
    max_ch: u8,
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
    let (dev, rid, pk) = (
        DeviceId(seed_uuid(5001)),
        RadioId(seed_uuid(5002)),
        seed_pubkey(0x61),
    );
    store
        .save_device(&seed_device(dev.0, rid.0, pk, "PipeRadio", false))
        .unwrap();
    let (g, seed) = connect_sync(&mut e, dev, pk, "PipeRadio", 8, clock(0, 0));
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
            .map(|c| (c.index, c.name.as_str()))
            .collect::<Vec<_>>(),
        vec![(0, "Public"), (2, "Ops"), (5, "Med")]
    );

    seed_ch_msg(&store, seed_uuid(5125), rid, 2, "ops-old-msg", FIXED_EPOCH);
    let slot2_before = store.fetch_channel_by_index(rid.0, 2).unwrap().unwrap();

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
            .map(|c| (c.index, c.name.as_str()))
            .collect::<Vec<_>>(),
        vec![(0, "Public"), (2, "OpsV2")]
    );
    let slot2_after = store.fetch_channel_by_index(rid.0, 2).unwrap().unwrap();
    assert_ne!(slot2_after.id, slot2_before.id);
    assert!(
        store
            .fetch_channel_message_window(rid.0, 2, None, 50)
            .unwrap()
            .messages
            .is_empty()
    );
}
