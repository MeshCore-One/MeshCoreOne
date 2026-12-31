use crate::common;
use crate::common::{
    BASE_UNIX, ack_all_writes, channel_data_frame, channel_info_frame, chat_contact, clk,
    contact_frame, contact_id_for, contact_msg_frame_typed, contacts_end_frame,
    contacts_start_frame, drive_to_get_contacts, enqueue_dm, err_frame, no_more_messages_frame,
    ok_frame, open_ready_engine, pk, rx, send_confirmed_frame, send_frames, sent_frame, uuid,
    write_completed,
};
use mc1_app::{
    AppEngine, ConfigImportPreview, ConfigSections, ContactMutationAction, EngineEffect,
    EngineInput, NodeConfig, NodeConfigChannel, OpCompletion, OpError, PushEvent, RemoteOpId,
    WriteOutcome,
};
use mc1_store::backup::dto::{BroadcastDeliveryStatus, DmDeliveryStatus, MessageStatus};
use mc1_store::db::StoragePaths;
use mc1_store::db::pool::SqliteStore;
use meshcore::{CommandCode, ErrorCode, MeshContact, TextType};
use std::sync::Arc;

#[test]
fn frame_too_large_write_rejection_fails_dm_and_channel_terminally() {
    let peer = chat_contact(0x41, "Bob", 0, vec![]);
    let (_dir, store, mut engine, _g, rid) =
        open_ready_engine(14, "v1.19.0", pk(0x11), "Me", &[peer]);
    let contact_id = contact_id_for(&store, rid, &pk(0x41));

    let dm_id = uuid(40);
    let fx1 = enqueue_dm(&mut engine, dm_id, contact_id, "dm", clk(1_000, 1)).unwrap();
    let (g1, wid1, _) = send_frames(&fx1)[0].clone();
    let fx2 = write_completed(
        &mut engine,
        g1,
        wid1,
        WriteOutcome::LinkRejectedBeforeSubmit,
        clk(1_005, 1),
    );
    assert!(fx2.iter().any(|e| matches!(
        e,
        EngineEffect::Push(PushEvent::MessageStatusResolved { message_id, status, .. })
            if *message_id == dm_id && *status == MessageStatus::DmOutgoing(DmDeliveryStatus::Failed)
    )));
    assert!(store.fetch_pending_sends(rid.0).unwrap().is_empty());

    let ch_id = uuid(41);
    let pub_ch_id = store.fetch_channel_by_index(rid.0, 0).unwrap().unwrap().id;
    let fx3 = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: ch_id,
                channel_id: pub_ch_id,
                text: "ch".into(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clk(2_000, 2),
        )
        .unwrap();
    let (g2, wid2, _) = send_frames(&fx3)[0].clone();
    let fx4 = write_completed(
        &mut engine,
        g2,
        wid2,
        WriteOutcome::LinkRejectedBeforeSubmit,
        clk(2_005, 2),
    );
    assert!(fx4.iter().any(|e| matches!(
        e,
        EngineEffect::Push(PushEvent::MessageStatusResolved { message_id, status, .. })
            if *message_id == ch_id && *status == MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Failed)
    )));
}

#[test]
fn favorite_completes_without_readback_preview_uses_sqlite_and_cli_command_dm_dropped() {
    let peer = chat_contact(0x71, "Alice", 0, vec![]);
    let (_dir, store, mut engine, g, rid) =
        open_ready_engine(14, "v1.19.0", pk(0x11), "Me", std::slice::from_ref(&peer));
    let contact_id = contact_id_for(&store, rid, &pk(0x71));

    let fx_fav1 = engine
        .step(
            EngineInput::ContactMutation {
                op_id: RemoteOpId(10),
                contact_id,
                action: ContactMutationAction::SetFavorite { is_favorite: true },
            },
            clk(1_000, 1),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_fav1)[0].2[0],
        CommandCode::GetContactByKey.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_fav1, clk(1_001, 1));
    let fx_fav2 = rx(&mut engine, g, contact_frame(&peer), clk(1_010, 1));
    assert_eq!(
        send_frames(&fx_fav2)[0].2[0],
        CommandCode::UpdateContact.as_byte()
    );
    let fx_fav3 = rx(&mut engine, g, ok_frame(), clk(1_020, 1));
    assert!(send_frames(&fx_fav3).is_empty());
    assert!(fx_fav3.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::ContactMutationCompleted {
            op_id: RemoteOpId(10),
            result: Ok(()),
            ..
        })
    )));
    assert!(
        store
            .fetch_contact_without_avatar_by_id(contact_id)
            .unwrap()
            .unwrap()
            .is_favorite
    );

    let fx_prev = engine
        .step(
            EngineInput::PreviewNodeConfigImport {
                op_id: RemoteOpId(11),
                config: Box::new(NodeConfig {
                    name: None,
                    public_key: None,
                    private_key: None,
                    radio_settings: None,
                    position_settings: None,
                    other_settings: None,
                    channels: Some(vec![NodeConfigChannel {
                        name: "RenamedPublic".into(),
                        secret: "11111111111111111111111111111111".into(),
                    }]),
                    contacts: None,
                    ..NodeConfig::default()
                }),
                sections: ConfigSections {
                    channels: true,
                    ..ConfigSections::default()
                },
            },
            clk(1_030, 1),
        )
        .unwrap();
    assert!(send_frames(&fx_prev).is_empty());
    assert!(fx_prev.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::NodeConfigImportPreviewed {
            op_id: RemoteOpId(11),
            result: Ok(ConfigImportPreview {
                channels_overwrite_existing: true,
            }),
        })
    )));

    let prefix: [u8; 6] = pk(0x71)[..6].try_into().unwrap();
    let fx_cli = rx(
        &mut engine,
        g,
        contact_msg_frame_typed(prefix, TextType::CliCommand, BASE_UNIX + 5, "ver"),
        clk(1_040, 5),
    );
    assert!(!fx_cli.iter().any(|e| matches!(
        e,
        EngineEffect::Push(PushEvent::InboundMessageCommitted { .. })
    )));
    assert!(
        store
            .fetch_dm_message_window(rid.0, contact_id, None, 10)
            .unwrap()
            .messages
            .is_empty()
    );

    let fx_sync = engine
        .step(
            EngineInput::TriggerFullSync {
                force_full_sync: false,
            },
            clk(1_050, 5),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_sync)[0].2[0],
        CommandCode::GetContacts.as_byte()
    );
    let fx_busy = engine
        .step(
            EngineInput::ContactMutation {
                op_id: RemoteOpId(12),
                contact_id,
                action: ContactMutationAction::SetFavorite { is_favorite: false },
            },
            clk(1_055, 5),
        )
        .unwrap();
    assert!(fx_busy.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::ContactMutationCompleted {
            op_id: RemoteOpId(12),
            result: Err(OpError::Busy),
            ..
        })
    )));
    let fx_add_blocked = engine
        .step(
            EngineInput::AddContact {
                op_id: RemoteOpId(13),
                contact: Box::new(chat_contact(0x72, "Carol", 0, vec![])),
            },
            clk(1_056, 5),
        )
        .unwrap();
    assert!(fx_add_blocked.iter().any(|e| matches!(
        e,
        EngineEffect::Op(OpCompletion::RadioCommandCompleted {
            op_id: RemoteOpId(13),
            result: Err(OpError::Busy),
        })
    )));
}

#[test]
fn initial_connect_always_syncs_full_contacts_reconciling_reset_path_and_rtc_regression() {
    let mut peer_reset = chat_contact(0x81, "ResetPeer", 1, vec![0xAA]);
    peer_reset.last_modified_secs = BASE_UNIX;
    let mut peer_evicted = chat_contact(0x82, "EvictedPeer", 0, vec![]);
    peer_evicted.last_modified_secs = BASE_UNIX + 50;
    let mut peer_regressed = chat_contact(0x83, "PostRebootPeer", 0, vec![]);
    peer_regressed.last_modified_secs = BASE_UNIX - 20;

    let dir = tempfile::tempdir().unwrap();
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
    let mut engine = AppEngine::new(Arc::clone(&store));
    let connect = |e: &mut AppEngine, t0: u64, u0: u32| {
        drive_to_get_contacts(e, 14, 10, 1, "v1.19.0", pk(0x31), "FullRadio", t0, u0)
    };

    let (g1, gc1) = connect(&mut engine, 0, 0);
    assert_eq!(gc1, vec![CommandCode::GetContacts.as_byte()]);
    let _ = rx(&mut engine, g1, contacts_start_frame(2), clk(25, 0));
    let _ = rx(&mut engine, g1, contact_frame(&peer_reset), clk(26, 0));
    let _ = rx(&mut engine, g1, contact_frame(&peer_evicted), clk(27, 0));
    let _ = rx(
        &mut engine,
        g1,
        contacts_end_frame(Some(BASE_UNIX + 50)),
        clk(30, 0),
    );
    let _ = rx(
        &mut engine,
        g1,
        channel_info_frame(0, "Public", [0x11; 16]),
        clk(35, 0),
    );
    let _ = rx(&mut engine, g1, no_more_messages_frame(), clk(40, 0));
    let rid = engine.active().unwrap().radio_id().unwrap();
    assert_eq!(
        store
            .fetch_device_by_radio_id(rid.0)
            .unwrap()
            .unwrap()
            .last_contact_sync,
        BASE_UNIX + 50
    );

    let mut adv_frame = vec![meshcore::ResponseCode::Advertisement.as_byte()];
    adv_frame.extend_from_slice(&pk(0x99));
    let _ = rx(&mut engine, g1, adv_frame, clk(60, 1));
    let adv_dl = engine.next_deadline().unwrap().0;
    let fx_adv = engine.step(EngineInput::Tick, clk(adv_dl, 2)).unwrap();
    let adv_gc = send_frames(&fx_adv)[0].2.clone();
    assert_eq!(
        adv_gc.len(),
        5,
        "in-session advert delta sync must remain incremental using seeded watermark"
    );
    let _ = ack_all_writes(&mut engine, &fx_adv, clk(adv_dl + 1, 2));
    let _ = rx(&mut engine, g1, contacts_start_frame(2), clk(adv_dl + 5, 2));
    let _ = rx(
        &mut engine,
        g1,
        contacts_end_frame(Some(BASE_UNIX + 50)),
        clk(adv_dl + 10, 2),
    );

    let _ = engine
        .step(
            EngineInput::TransportDisconnected {
                generation: g1,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clk(adv_dl + 100, 2),
        )
        .unwrap();

    peer_reset.out_path = meshcore::MeshPath::flood();
    let (g2, gc2) = connect(&mut engine, adv_dl + 200, 3);
    assert_eq!(
        gc2,
        vec![CommandCode::GetContacts.as_byte()],
        "reconnect must issue full CMD_GET_CONTACTS(None) even when watermark exists"
    );
    let _ = rx(&mut engine, g2, contacts_start_frame(2), clk(225, 2));
    let _ = rx(&mut engine, g2, contact_frame(&peer_reset), clk(226, 2));
    let _ = rx(&mut engine, g2, contact_frame(&peer_regressed), clk(227, 2));
    let fx_done2 = rx(
        &mut engine,
        g2,
        contacts_end_frame(Some(BASE_UNIX)),
        clk(230, 2),
    );
    assert_eq!(
        send_frames(&fx_done2)[0].2[0],
        CommandCode::GetChannel.as_byte(),
        "single full fetch proceeds directly to channels with no double-fetch fallback"
    );
    let _ = rx(
        &mut engine,
        g2,
        channel_info_frame(0, "Public", [0x11; 16]),
        clk(235, 2),
    );
    let _ = rx(&mut engine, g2, no_more_messages_frame(), clk(240, 2));

    let reset_row = store
        .fetch_contact_without_avatar_by_public_key(rid.0, &peer_reset.public_key)
        .unwrap()
        .unwrap();
    assert_eq!(
        reset_row.out_path_length,
        meshcore::FLOOD_PATH_LEN_SENTINEL,
        "external CMD_RESET_PATH with unchanged lastmod must be reconciled on connect"
    );
    assert!(
        store
            .fetch_contact_without_avatar_by_public_key(rid.0, &peer_regressed.public_key)
            .unwrap()
            .is_some(),
        "post-reboot contact with regressed lastmod must be discovered on connect"
    );
    assert!(
        store
            .fetch_contact_without_avatar_by_public_key(rid.0, &peer_evicted.public_key)
            .unwrap()
            .is_none(),
        "evicted contact must be pruned on connect"
    );
    assert_eq!(
        store
            .fetch_device_by_radio_id(rid.0)
            .unwrap()
            .unwrap()
            .last_contact_sync,
        BASE_UNIX,
        "full sync keeps watermark in the radio RTC domain"
    );
}

#[test]
fn lagging_radio_rtc_contact_sync_watermark_discovers_advert_stamped_below_phone_unix() {
    let dir = tempfile::tempdir().unwrap();
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
    let mut engine = AppEngine::new(Arc::clone(&store));
    let phone_unix = BASE_UNIX + 100;
    let g = send_frames(&common::connect_bt(&mut engine, "LagRtc", clk(0, 100)))[0].0;
    for (t, frame, expect_cmd) in [
        (5, common::device_info_frame(14, 100, 1, "v1.19.0"), None),
        (10, common::self_info_frame(pk(0x19), "LagRtc"), None),
        (12, ok_frame(), Some(CommandCode::GetTime)),
        (
            15,
            common::current_time_frame(phone_unix - 4),
            Some(CommandCode::GetAutoAddConfig),
        ),
        (
            18,
            vec![meshcore::ResponseCode::AutoAddConfig.as_byte(), 0, 0],
            None,
        ),
        (20, common::disabled_frame(), Some(CommandCode::GetContacts)),
        (22, contacts_start_frame(0), None),
        (24, contacts_end_frame(Some(0)), None),
        (26, channel_info_frame(0, "Public", [0x11; 16]), None),
        (28, no_more_messages_frame(), None),
    ] {
        let fx = rx(&mut engine, g, frame, clk(t, 100));
        if let Some(cmd) = expect_cmd {
            assert_eq!(send_frames(&fx)[0].2[0], cmd.as_byte());
        }
    }
    let rid = engine.active().unwrap().radio_id().unwrap();
    assert_eq!(
        store
            .fetch_device_by_radio_id(rid.0)
            .unwrap()
            .unwrap()
            .last_contact_sync,
        0
    );

    let mut peer = chat_contact(0x7E, "LagPeer", 0xFF, vec![]);
    (peer.last_advertisement_secs, peer.last_modified_secs) = (phone_unix - 2, phone_unix - 2);
    let mut adv = vec![meshcore::ResponseCode::Advertisement.as_byte()];
    adv.extend_from_slice(&peer.public_key);
    let _ = rx(&mut engine, g, adv, clk(1_000, 101));
    let dl = engine.next_deadline().expect("advert debounce deadline");
    let fx_delta = engine.step(EngineInput::Tick, clk(dl.0 + 1, 103)).unwrap();
    assert_eq!(
        send_frames(&fx_delta)
            .into_iter()
            .find(|(_, _, b)| b.first() == Some(&CommandCode::GetContacts.as_byte()))
            .unwrap()
            .2,
        vec![CommandCode::GetContacts.as_byte()]
    );
    let _ = ack_all_writes(&mut engine, &fx_delta, clk(dl.0 + 2, 103));
    for (dt, f) in [
        (5, contacts_start_frame(1)),
        (6, contact_frame(&peer)),
        (7, contacts_end_frame(Some(peer.last_modified_secs))),
    ] {
        let _ = rx(&mut engine, g, f, clk(dl.0 + dt, 103));
    }
    assert!(
        store
            .fetch_contact_without_avatar_by_public_key(rid.0, &peer.public_key)
            .unwrap()
            .is_some()
    );
    assert_eq!(
        store
            .fetch_device_by_radio_id(rid.0)
            .unwrap()
            .unwrap()
            .last_contact_sync,
        peer.last_modified_secs
    );
}

#[test]
fn two_slot_dm_concurrency_flood_single_attempt_and_repush_table_full() {
    let contacts: Vec<MeshContact> = (0u8..10)
        .map(|i| {
            let (path_len, path) = if i == 9 {
                (0xFF, Vec::new())
            } else {
                (1, vec![0xA0 + i])
            };
            chat_contact(0x30 + i, &format!("Peer{i}"), path_len, path)
        })
        .collect();
    let (_dir, store, mut engine, g, rid) =
        open_ready_engine(14, "v1.19.0", pk(0x11), "Me", &contacts);
    let cid = |i: u8| contact_id_for(&store, rid, &pk(0x30 + i));

    let mut t = 2_000u64;
    for i in 0u8..3 {
        let fx = enqueue_dm(
            &mut engine,
            uuid(0x40 + i),
            cid(i),
            &format!("hi-{i}"),
            clk(t, 2),
        )
        .unwrap();
        let frames = send_frames(&fx);
        if i < 2 {
            assert_eq!(frames.len(), 1);
            assert_eq!(frames[0].2[0], CommandCode::SendMessage.as_byte());
            let _ = ack_all_writes(&mut engine, &fx, clk(t + 3, 2));
            let fx_sent = rx(
                &mut engine,
                g,
                sent_frame(0, [0xAA, 0xBB, 0xCC, i + 1], 2_000),
                clk(t + 5, 2),
            );
            assert!(fx_sent.iter().any(|e| matches!(
                e,
                EngineEffect::Push(PushEvent::MessageStatusResolved { message_id, status, .. })
                    if *message_id == uuid(0x40 + i) && *status == MessageStatus::DmOutgoing(DmDeliveryStatus::Sent)
            )));
            assert_eq!(
                store.fetch_message(uuid(0x40 + i)).unwrap().unwrap().status,
                MessageStatus::DmOutgoing(DmDeliveryStatus::Sent)
            );
        } else {
            assert!(frames.is_empty());
        }
        t += 10;
    }

    let fx_deliv = rx(
        &mut engine,
        g,
        send_confirmed_frame([0xAA, 0xBB, 0xCC, 1], 120),
        clk(t + 10, 3),
    );
    assert!(fx_deliv.iter().any(|e| matches!(
        e,
        EngineEffect::Push(PushEvent::MessageStatusResolved { message_id, status, .. })
            if *message_id == uuid(0x40) && *status == MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered)
    )));
    let frames_3 = send_frames(&fx_deliv);
    assert_eq!(frames_3.len(), 1);
    assert_eq!(frames_3[0].2[0], CommandCode::SendMessage.as_byte());
    let _ = ack_all_writes(&mut engine, &fx_deliv, clk(t + 11, 3));
    let _ = rx(
        &mut engine,
        g,
        sent_frame(0, [0xAA, 0xBB, 0xCC, 3], 2_000),
        clk(t + 15, 3),
    );
    for i in 1u8..3 {
        let _ = rx(
            &mut engine,
            g,
            send_confirmed_frame([0xAA, 0xBB, 0xCC, i + 1], 100),
            clk(t + 20 + u64::from(i), 3),
        );
    }

    let flood_mid = uuid(0x70);
    let fx_fl = enqueue_dm(&mut engine, flood_mid, cid(9), "flood-once", clk(3_000, 10)).unwrap();
    assert_eq!(
        send_frames(&fx_fl)[0].2[0],
        CommandCode::SendMessage.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_fl, clk(3_001, 10));
    let _ = rx(
        &mut engine,
        g,
        sent_frame(1, [0xDE, 0xAD, 0x00, 0x01], 400),
        clk(3_005, 10),
    );
    assert_eq!(
        store.fetch_message(flood_mid).unwrap().unwrap().status,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Sent)
    );
    let dl = engine.next_deadline().unwrap();
    let fx_fl_exp = engine.step(EngineInput::Tick, clk(dl.0 + 1, 20)).unwrap();
    assert!(send_frames(&fx_fl_exp).is_empty());
    assert!(
        !fx_fl_exp
            .iter()
            .any(|e| matches!(e, EngineEffect::Push(PushEvent::MessageRetrying { .. })))
    );
    assert_eq!(
        store.fetch_message(flood_mid).unwrap().unwrap().status,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Failed)
    );

    let repush_mid = uuid(0x71);
    let fx_rp = enqueue_dm(
        &mut engine,
        repush_mid,
        cid(0),
        "repush-table-full",
        clk(dl.0 + 100, 21),
    )
    .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_rp, clk(dl.0 + 101, 21));
    let fx_nf = rx(
        &mut engine,
        g,
        err_frame(ErrorCode::NotFound),
        clk(dl.0 + 105, 21),
    );
    assert_eq!(
        send_frames(&fx_nf)[0].2[0],
        CommandCode::UpdateContact.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_nf, clk(dl.0 + 106, 21));
    let fx_tf = rx(
        &mut engine,
        g,
        err_frame(ErrorCode::TableFull),
        clk(dl.0 + 110, 21),
    );
    assert!(send_frames(&fx_tf).is_empty());
    assert_eq!(
        store.fetch_message(repush_mid).unwrap().unwrap().status,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Failed)
    );
}

#[test]
fn channel_text_not_found_retries_valid_slot_only_and_stops_after_3_retries() {
    let (_dir, store, mut engine, g, rid) = open_ready_engine(14, "v1.19.0", pk(0x11), "Me", &[]);
    let pub_ch_id = store.fetch_channel_by_index(rid.0, 0).unwrap().unwrap().id;
    let mid = uuid(0x88);
    let fx0 = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: mid,
                channel_id: pub_ch_id,
                text: "retry-cap".into(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clk(5_000, 5),
        )
        .unwrap();
    let mut sent_codes = vec![send_frames(&fx0)[0].2[0]];
    let _ = ack_all_writes(&mut engine, &fx0, clk(5_003, 5));
    let mut t = 5_005u64;
    for attempt in 0..4 {
        let fx_err = rx(&mut engine, g, err_frame(ErrorCode::NotFound), clk(t, 5));
        assert!(
            !send_frames(&fx_err)
                .iter()
                .any(|(_, _, b)| b.first() == Some(&CommandCode::GetChannel.as_byte()))
        );
        if attempt < 3 {
            t = engine.next_deadline().unwrap().0 + 1;
            let fx_retry = engine.step(EngineInput::Tick, clk(t, 6)).unwrap();
            let frames = send_frames(&fx_retry);
            assert_eq!(frames.len(), 1);
            sent_codes.push(frames[0].2[0]);
            let _ = ack_all_writes(&mut engine, &fx_retry, clk(t + 1, 6));
            t += 5;
        }
    }
    assert_eq!(
        sent_codes,
        vec![CommandCode::SendChannelMessage.as_byte(); 4]
    );
    assert_eq!(
        store.fetch_message(mid).unwrap().unwrap().status,
        MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Failed)
    );

    store
        .apply_channel_batch_sync_plan(
            rid.0,
            &mc1_store::channel_slots::ChannelBatchSyncPlan {
                upserts: vec![mc1_store::channel_slots::ChannelSlotUpsert::InsertNew {
                    slot: mc1_codecs::ChannelSlotIndex(1),
                    name: "OutOfBounds".into(),
                    secret: meshcore::Secret::new([0x22; 16]),
                }],
                deletions: Vec::new(),
                message_wipes: Vec::new(),
                occupant_changed_slots: std::collections::BTreeSet::new(),
            },
        )
        .unwrap();
    let oob_ch_id = store.fetch_channel_by_index(rid.0, 1).unwrap().unwrap().id;
    let oob_mid = uuid(0x8A);
    let fx_oob = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: oob_mid,
                channel_id: oob_ch_id,
                text: "oob-slot".into(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clk(t + 100, 7),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_oob)[0].2[0],
        CommandCode::SendChannelMessage.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_oob, clk(t + 101, 7));
    let fx_oob_err = rx(
        &mut engine,
        g,
        err_frame(ErrorCode::NotFound),
        clk(t + 105, 7),
    );
    assert!(send_frames(&fx_oob_err).is_empty());
    assert_eq!(
        engine.next_deadline(),
        None,
        "NotFound on channel_index >= max_channels must not schedule pool backoff"
    );
    assert_eq!(
        store.fetch_message(oob_mid).unwrap().unwrap().status,
        MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Failed)
    );
}

#[test]
fn dm_attempt0_table_full_fails_after_max_retries_and_retry_sent_restores_sent_status() {
    let peer = chat_contact(0x52, "TableFullPeer", 1, vec![0xBB]);
    let (_dir, store, mut engine, g, rid) =
        open_ready_engine(14, "v1.19.0", pk(0x11), "Me", &[peer]);
    let cid = contact_id_for(&store, rid, &pk(0x52));

    let mid_tf = uuid(0x8B);
    let fx0 = enqueue_dm(&mut engine, mid_tf, cid, "pool-full", clk(1_000, 1)).unwrap();
    assert_eq!(
        send_frames(&fx0)[0].2[0],
        CommandCode::SendMessage.as_byte()
    );
    let mut sends = 1usize;
    let _ = ack_all_writes(&mut engine, &fx0, clk(1_003, 1));
    let mut t = 1_005u64;
    for attempt in 0..4 {
        let _ = rx(&mut engine, g, err_frame(ErrorCode::TableFull), clk(t, 1));
        if attempt < 3 {
            let dl = engine
                .next_deadline()
                .expect("pool backoff deadline must be armed");
            t = dl.0 + 1;
            let fx_retry = engine.step(EngineInput::Tick, clk(t, 2)).unwrap();
            assert_eq!(
                send_frames(&fx_retry)[0].2[0],
                CommandCode::SendMessage.as_byte()
            );
            sends += 1;
            let _ = ack_all_writes(&mut engine, &fx_retry, clk(t + 1, 2));
            t += 5;
        }
    }
    assert_eq!(sends, 4);
    assert_eq!(
        engine.next_deadline(),
        None,
        "attempt == 0 TableFull must terminate after POOL_BACKOFF_MAX_RETRIES without parking"
    );
    assert_eq!(
        store.fetch_message(mid_tf).unwrap().unwrap().status,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Failed)
    );
    assert!(store.fetch_pending_sends(rid.0).unwrap().is_empty());

    let mid_retry = uuid(0x8C);
    let fx_r0 = enqueue_dm(&mut engine, mid_retry, cid, "retry-status", clk(t + 100, 5)).unwrap();
    let _ = ack_all_writes(&mut engine, &fx_r0, clk(t + 101, 5));
    let _ = rx(
        &mut engine,
        g,
        sent_frame(0, [0x11, 0x22, 0x33, 0x44], 400),
        clk(t + 105, 5),
    );
    assert_eq!(
        store.fetch_message(mid_retry).unwrap().unwrap().status,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Sent)
    );
    let dl_ack = engine.next_deadline().unwrap();
    let fx_r1 = engine
        .step(EngineInput::Tick, clk(dl_ack.0 + 1, 10))
        .unwrap();
    assert_eq!(
        send_frames(&fx_r1)[0].2[0],
        CommandCode::SendMessage.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_r1, clk(dl_ack.0 + 2, 10));
    let fx_r1_sent = rx(
        &mut engine,
        g,
        sent_frame(0, [0x55, 0x66, 0x77, 0x88], 400),
        clk(dl_ack.0 + 5, 10),
    );
    assert!(fx_r1_sent.iter().any(|e| matches!(
        e,
        EngineEffect::Push(PushEvent::MessageStatusResolved { message_id, status, .. })
            if *message_id == mid_retry && *status == MessageStatus::DmOutgoing(DmDeliveryStatus::Sent)
    )));
    assert_eq!(
        store.fetch_message(mid_retry).unwrap().unwrap().status,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Sent),
        "RESP_CODE_SENT on attempt >= 1 must transition status back from RETRYING to SENT"
    );
}

#[test]
fn explicit_transport_raw_value_preserved_and_invalid_mesh_seq_datagram_rejected() {
    use mc1_codecs::media::{
        MESH_SEQ_APP_DATA_TYPE, MessageTransport, decode_base91, encode_channel_app_data_envelope,
    };
    use mc1_codecs::reactions::generate_message_hash;
    use mc1_store::store::reactions::channel_reaction_target;

    let (_dir, store, mut engine, g, rid) = open_ready_engine(14, "v1.19.0", pk(0x11), "Me", &[]);
    let pub_ch_id = store.fetch_channel_by_index(rid.0, 0).unwrap().unwrap().id;

    let mid_forced = uuid(0x8D);
    let valid_im4 = format!("im4:{}", mc1_codecs::media::encode_base91(&[0u8; 4]));
    let fx_forced = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: mid_forced,
                channel_id: pub_ch_id,
                text: valid_im4,
                text_type: 0,
                is_resend: false,
                force_group_text: true,
            },
            clk(1_000, 1),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_forced)[0].2[0],
        CommandCode::SendChannelMessage.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_forced, clk(1_003, 1));
    let _ = rx(&mut engine, g, ok_frame(), clk(1_005, 1));
    let saved = store.fetch_message(mid_forced).unwrap().unwrap();
    assert_eq!(saved.sender_node_name.as_deref(), Some("Me"));
    assert_eq!(
        saved.transport_raw_value,
        Some(MessageTransport::Text.as_i64() as u8)
    );
    let target = channel_reaction_target(&saved, Some("Me")).unwrap();
    assert_eq!(target.sender_name, "Me");
    assert_eq!(
        target.message_hash,
        generate_message_hash(&saved.text, saved.timestamp),
        "forced-text im4 must use timed text reaction hash from explicit transport_raw_value"
    );

    let mut valid_app_payload = vec![0x44];
    valid_app_payload.extend_from_slice(&(BASE_UNIX + 4).to_le_bytes());
    valid_app_payload.extend_from_slice(&decode_base91("#fKAyc7W0pXd1Em&+\"uJPY\"").unwrap());
    let valid_envelope = encode_channel_app_data_envelope(&valid_app_payload, "Peer");
    let valid_dgram = channel_data_frame(8, 0, 0, MESH_SEQ_APP_DATA_TYPE, &valid_envelope);
    let fx_valid = rx(&mut engine, g, valid_dgram, clk(1_050, 4));
    assert!(
        fx_valid.iter().any(|e| matches!(
            e,
            EngineEffect::Push(PushEvent::InboundMessageCommitted { .. })
        )),
        "valid 0x0180 MeshSeq wire frame must decode and commit"
    );
    assert_eq!(
        store
            .fetch_channel_message_window(rid.0, pub_ch_id, None, 20)
            .unwrap()
            .messages
            .len(),
        2
    );

    let mut bad_app_payload = vec![0x44];
    bad_app_payload.extend_from_slice(&(BASE_UNIX + 5).to_le_bytes());
    bad_app_payload.extend_from_slice(&[0xFF, 0xFF, 0xFF]);
    let bad_envelope = encode_channel_app_data_envelope(&bad_app_payload, "Peer");
    let bad_dgram = channel_data_frame(8, 0, 0, MESH_SEQ_APP_DATA_TYPE, &bad_envelope);
    let fx_bad = rx(&mut engine, g, bad_dgram, clk(1_100, 5));
    assert!(!fx_bad.iter().any(|e| matches!(
        e,
        EngineEffect::Push(PushEvent::InboundMessageCommitted { .. })
    )));
    assert_eq!(
        store
            .fetch_channel_message_window(rid.0, pub_ch_id, None, 20)
            .unwrap()
            .messages
            .len(),
        2,
        "malformed 0x0180 MeshSeq datagram must be rejected"
    );
}

#[test]
fn set_dm_send_budget_clamps_bounds_drives_reset_path_and_updates_max_dm_bytes() {
    use mc1_app::{AppEngineError, DmSendBudget};
    use meshcore::protocol_limits::{MAX_DIRECT_MESSAGE_LENGTH, MAX_DM_TEXT_BYTES};

    let peer = chat_contact(0x31, "DirectPeer", 1, vec![0xAA]);
    let (_dir, store, mut engine, g, rid) =
        open_ready_engine(14, "v1.19.0", pk(0x11), "Me", &[peer]);
    let cid = contact_id_for(&store, rid, &pk(0x31));

    assert_eq!(engine.dm_send_budget(), DmSendBudget::default());
    let long_body = "x".repeat(MAX_DIRECT_MESSAGE_LENGTH);
    assert!(long_body.len() > MAX_DM_TEXT_BYTES);
    let too_long = enqueue_dm(&mut engine, uuid(0x80), cid, &long_body, clk(1_000, 1));
    assert!(matches!(
        too_long,
        Err(err) if matches!(err.error, AppEngineError::InvalidState("direct message exceeds maximum length"))
    ));

    engine
        .step(
            EngineInput::SetDmSendBudget {
                direct_attempts: 0,
                flood_attempts: 0,
            },
            clk(1_010, 1),
        )
        .unwrap();
    assert_eq!(
        engine.dm_send_budget(),
        DmSendBudget {
            direct_attempts: 1,
            flood_attempts: 0,
        }
    );

    engine
        .step(
            EngineInput::SetDmSendBudget {
                direct_attempts: 10,
                flood_attempts: 10,
            },
            clk(1_020, 1),
        )
        .unwrap();
    assert_eq!(
        engine.dm_send_budget(),
        DmSendBudget {
            direct_attempts: 4,
            flood_attempts: 4,
        }
    );

    engine
        .step(
            EngineInput::SetDmSendBudget {
                direct_attempts: 0,
                flood_attempts: 1,
            },
            clk(1_030, 1),
        )
        .unwrap();
    assert_eq!(
        engine.dm_send_budget(),
        DmSendBudget {
            direct_attempts: 1,
            flood_attempts: 1,
        }
    );

    let mid = uuid(0x81);
    let fx_send0 = enqueue_dm(&mut engine, mid, cid, &long_body, clk(2_000, 2)).unwrap();
    assert_eq!(
        send_frames(&fx_send0)[0].2[0],
        CommandCode::SendMessage.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_send0, clk(2_003, 2));
    let _ = rx(
        &mut engine,
        g,
        sent_frame(0, [0x11, 0x22, 0x33, 0x44], 500),
        clk(2_005, 2),
    );
    assert_eq!(
        store.fetch_message(mid).unwrap().unwrap().status,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Sent)
    );

    let dl1 = engine.next_deadline().unwrap();
    let fx_to1 = engine.step(EngineInput::Tick, clk(dl1.0 + 1, 10)).unwrap();
    assert_eq!(
        send_frames(&fx_to1)[0].2[0],
        CommandCode::ResetPath.as_byte(),
        "clamped direct_attempts = 1 must emit ResetPath before flood fallback"
    );
    let _ = ack_all_writes(&mut engine, &fx_to1, clk(dl1.0 + 2, 10));
    let fx_reset_ok = rx(&mut engine, g, ok_frame(), clk(dl1.0 + 5, 10));
    assert_eq!(
        send_frames(&fx_reset_ok)[0].2[0],
        CommandCode::SendMessage.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_reset_ok, clk(dl1.0 + 6, 10));
    let _ = rx(
        &mut engine,
        g,
        sent_frame(1, [0x55, 0x66, 0x77, 0x88], 500),
        clk(dl1.0 + 10, 10),
    );

    let dl2 = engine.next_deadline().unwrap();
    let fx_to2 = engine.step(EngineInput::Tick, clk(dl2.0 + 1, 20)).unwrap();
    assert!(send_frames(&fx_to2).is_empty());
    assert_eq!(
        store.fetch_message(mid).unwrap().unwrap().status,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Failed)
    );
}

#[test]
fn channel_datagram_resend_admits_against_stored_sender_node_name_after_rename() {
    use mc1_app::{AppEngineError, RemoteOpId, SettingsCommand};
    use mc1_codecs::media::{
        decode_base91, encode_base91, max_composed_channel_text_bytes_for_name,
    };

    let (_dir, store, mut engine, g, rid) = open_ready_engine(14, "v1.19.0", pk(0x11), "Al", &[]);
    let pub_ch_id = store.fetch_channel_by_index(rid.0, 0).unwrap().unwrap().id;

    let mut im4_orig_body = vec![0x11u8, 0, 0, 0, 1, 0x8F, 0x01];
    im4_orig_body.extend(std::iter::repeat_n(b't', 143));
    let im4_orig = format!("im4:{}", encode_base91(&im4_orig_body));
    let im4_mid = uuid(0x91);
    let fx_im4 = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: im4_mid,
                channel_id: pub_ch_id,
                text: im4_orig.clone(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clk(1_000, 1),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_im4)[0].2[0],
        CommandCode::SendChannelData.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_im4, clk(1_005, 1));
    let _ = rx(&mut engine, g, ok_frame(), clk(1_010, 1));

    let mut sq_raw = decode_base91("#fKAyc7W0pXd1Em&+\"uJPY\"").unwrap();
    sq_raw[2] |= 0x10;
    let sq_title = vec![b'T'; 125];
    sq_raw.push(7);
    sq_raw.push(sq_title.len() as u8);
    sq_raw.extend_from_slice(&sq_title);
    let sq_text = format!("sq1:{}", encode_base91(&sq_raw));
    let sq_mid = uuid(0x92);
    let fx_sq = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: sq_mid,
                channel_id: pub_ch_id,
                text: sq_text.clone(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clk(1_100, 2),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_sq)[0].2[0],
        CommandCode::SendChannelData.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_sq, clk(1_105, 2));
    let _ = rx(&mut engine, g, ok_frame(), clk(1_110, 2));

    let plain_text = "p".repeat(max_composed_channel_text_bytes_for_name("Al"));
    let plain_mid = uuid(0x93);
    let fx_plain = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: plain_mid,
                channel_id: pub_ch_id,
                text: plain_text.clone(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clk(1_200, 3),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_plain)[0].2[0],
        CommandCode::SendChannelMessage.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_plain, clk(1_205, 3));
    let _ = rx(&mut engine, g, ok_frame(), clk(1_210, 3));

    let long_name = "VeryLongRadioNodeName12345";
    let fx_rename = engine
        .step(
            EngineInput::Settings {
                op_id: RemoteOpId(1),
                command: SettingsCommand::SetNodeName {
                    name: long_name.to_owned(),
                },
            },
            clk(2_000, 4),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_rename, clk(2_005, 4));
    let _ = rx(&mut engine, g, ok_frame(), clk(2_010, 4));

    let mut im4_refreshed_body = vec![0x22u8, 0, 0, 0, 1, 0x8F, 0x01];
    im4_refreshed_body.extend(std::iter::repeat_n(b't', 143));
    let im4_refreshed = format!("im4:{}", encode_base91(&im4_refreshed_body));
    let new_im4_err = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: uuid(0x94),
                channel_id: pub_ch_id,
                text: im4_refreshed.clone(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clk(2_100, 5),
        )
        .unwrap_err();
    assert!(matches!(
        new_im4_err.error,
        AppEngineError::InvalidState("channel message exceeds maximum length")
    ));

    let fx_im4_resend = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: im4_mid,
                channel_id: pub_ch_id,
                text: im4_refreshed.clone(),
                text_type: 0,
                is_resend: true,
                force_group_text: false,
            },
            clk(2_200, 6),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_im4_resend)[0].2[0],
        CommandCode::SendChannelData.as_byte()
    );
    assert_eq!(
        store.fetch_message(im4_mid).unwrap().unwrap().text,
        im4_refreshed
    );
    let _ = ack_all_writes(&mut engine, &fx_im4_resend, clk(2_205, 6));
    let _ = rx(&mut engine, g, ok_frame(), clk(2_210, 6));

    let new_sq_err = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: uuid(0x95),
                channel_id: pub_ch_id,
                text: sq_text.clone(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clk(2_300, 7),
        )
        .unwrap_err();
    assert!(matches!(
        new_sq_err.error,
        AppEngineError::InvalidState("channel message exceeds maximum length")
    ));

    let fx_sq_resend = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: sq_mid,
                channel_id: pub_ch_id,
                text: sq_text,
                text_type: 0,
                is_resend: true,
                force_group_text: false,
            },
            clk(2_400, 8),
        )
        .unwrap();
    assert_eq!(
        send_frames(&fx_sq_resend)[0].2[0],
        CommandCode::SendChannelData.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_sq_resend, clk(2_405, 8));
    let _ = rx(&mut engine, g, ok_frame(), clk(2_410, 8));

    let plain_resend_err = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: plain_mid,
                channel_id: pub_ch_id,
                text: plain_text,
                text_type: 0,
                is_resend: true,
                force_group_text: false,
            },
            clk(2_500, 9),
        )
        .unwrap_err();
    assert!(matches!(
        plain_resend_err.error,
        AppEngineError::InvalidState("channel message exceeds maximum length")
    ));
}

#[test]
fn full_snapshot_contact_sync_preserves_lastmod_zero_contacts_omitted_by_firmware_filter() {
    let mut kept_active = chat_contact(0x41, "ActivePeer", 0, vec![]);
    kept_active.last_modified_secs = BASE_UNIX + 10;
    let mut omitted_zero = chat_contact(0x42, "ZeroLastmodPeer", 0, vec![]);
    omitted_zero.last_modified_secs = 0;
    let mut removed_nonzero = chat_contact(0x43, "DeletedPeer", 0, vec![]);
    removed_nonzero.last_modified_secs = BASE_UNIX + 20;

    let (_dir, store, mut engine, g, rid) = open_ready_engine(
        14,
        "v1.19.0",
        pk(0x31),
        "OrphanFilterRadio",
        &[
            kept_active.clone(),
            omitted_zero.clone(),
            removed_nonzero.clone(),
        ],
    );

    let zero_id = contact_id_for(&store, rid, &omitted_zero.public_key);
    let removed_id = contact_id_for(&store, rid, &removed_nonzero.public_key);
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_id(zero_id)
            .unwrap()
            .unwrap()
            .rf_last_modified_secs,
        0
    );

    let mut pending = std::collections::VecDeque::from(send_frames(
        &engine
            .step(
                EngineInput::TriggerFullSync {
                    force_full_sync: true,
                },
                clk(5_000, 10),
            )
            .unwrap(),
    ));
    let mut t = 5_001;
    loop {
        let (_, wid, bytes) = pending.pop_front().expect("pending sync command");
        let _ = write_completed(&mut engine, g, wid, WriteOutcome::Acked, clk(t, 10));
        t += 1;
        let code = CommandCode::from_byte(bytes[0]).unwrap();
        if code == CommandCode::GetContacts {
            assert_eq!(bytes, vec![CommandCode::GetContacts.as_byte()]);
            break;
        }
        let reply = match code {
            CommandCode::GetTime => common::current_time_frame(BASE_UNIX + 10),
            CommandCode::GetAutoAddConfig => {
                vec![meshcore::ResponseCode::AutoAddConfig.as_byte(), 0, 0]
            }
            CommandCode::ExportPrivateKey => vec![meshcore::ResponseCode::Disabled.as_byte()],
            other => panic!("unexpected pre-contacts sync command: {other:?}"),
        };
        pending.extend(send_frames(&rx(&mut engine, g, reply, clk(t, 10))));
        t += 1;
    }
    let _ = rx(&mut engine, g, contacts_start_frame(2), clk(t, 10));
    let _ = rx(&mut engine, g, contact_frame(&kept_active), clk(t + 1, 10));
    let fx_end = rx(
        &mut engine,
        g,
        contacts_end_frame(Some(BASE_UNIX + 10)),
        clk(t + 5, 10),
    );
    assert!(
        fx_end.iter().any(|e| matches!(
            e,
            EngineEffect::Push(PushEvent::ContactsDeleted { contact_ids, .. })
                if contact_ids == &vec![removed_id]
        )),
        "absent lastmod > 0 contact must be pruned while omitted lastmod == 0 contact survives"
    );
    assert!(
        store
            .fetch_contact_without_avatar_by_id(zero_id)
            .unwrap()
            .is_some(),
        "lastmod == 0 contact omitted by firmware lastmod > 0 filter must survive full-snapshot orphan pruning"
    );
    assert!(
        store
            .fetch_contact_without_avatar_by_id(removed_id)
            .unwrap()
            .is_none()
    );
    assert!(
        store
            .fetch_contact_without_avatar_by_public_key(rid.0, &kept_active.public_key)
            .unwrap()
            .is_some()
    );
}

#[test]
fn startup_hydration_fails_interrupted_in_flight_attempt_and_queues_unsubmitted_row() {
    let alice = chat_contact(0x56, "Alice", 0, vec![]);
    let (_dir, store, mut engine, g, rid) = open_ready_engine(
        14,
        "v1.19.0",
        pk(0x32),
        "HydrateRadio",
        std::slice::from_ref(&alice),
    );
    let alice_id = contact_id_for(&store, rid, &alice.public_key);

    let interrupted_mid1 = uuid(0x91);
    let fx_send1 = enqueue_dm(
        &mut engine,
        interrupted_mid1,
        alice_id,
        "in-flight-1",
        clk(2_000, 2),
    )
    .unwrap();
    assert_eq!(
        send_frames(&fx_send1)[0].2[0],
        CommandCode::SendMessage.as_byte()
    );
    let _ = ack_all_writes(&mut engine, &fx_send1, clk(2_001, 2));

    let interrupted_mid2 = uuid(0x92);
    let fx_send2 = enqueue_dm(
        &mut engine,
        interrupted_mid2,
        alice_id,
        "in-flight-2",
        clk(2_005, 2),
    )
    .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_send2, clk(2_006, 2));

    let queued_mid = uuid(0x93);
    let fx_queued = enqueue_dm(
        &mut engine,
        queued_mid,
        alice_id,
        "never-dispatched",
        clk(2_010, 2),
    )
    .unwrap();
    assert!(
        send_frames(&fx_queued).is_empty(),
        "3rd concurrent DM must stay queued behind MAX_CONCURRENT_UNACKED_SENDS == 2"
    );

    let ps1 = &store
        .fetch_pending_sends_for_message(interrupted_mid1)
        .unwrap()[0];
    assert_eq!(ps1.attempt_count, Some(1));
    assert!(ps1.is_transmitted);
    let ps2 = &store
        .fetch_pending_sends_for_message(interrupted_mid2)
        .unwrap()[0];
    assert_eq!(ps2.attempt_count, Some(1));
    assert!(!ps2.is_transmitted);
    assert_eq!(
        store.fetch_pending_sends_for_message(queued_mid).unwrap()[0].attempt_count,
        Some(0)
    );
    assert_eq!(
        store
            .fetch_message(interrupted_mid1)
            .unwrap()
            .unwrap()
            .status,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Pending)
    );

    let _ = engine
        .step(
            EngineInput::TransportDisconnected {
                generation: g,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clk(2_050, 2),
        )
        .unwrap();

    let (g2, gc) = drive_to_get_contacts(
        &mut engine,
        14,
        10,
        1,
        "v1.19.0",
        pk(0x32),
        "HydrateRadio",
        3_000,
        10,
    );
    assert_eq!(gc, vec![CommandCode::GetContacts.as_byte()]);
    assert_eq!(
        store
            .fetch_message(interrupted_mid1)
            .unwrap()
            .unwrap()
            .status,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Failed),
        "attempt_count > 0 row interrupted before RESP_CODE_SENT must fail terminally on hydration"
    );
    assert_eq!(
        store
            .fetch_message(interrupted_mid2)
            .unwrap()
            .unwrap()
            .status,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Pending),
        "un-transmitted row sitting in local_queue must re-queue cleanly on reconnect"
    );
    assert!(
        store
            .fetch_pending_sends_for_message(interrupted_mid1)
            .unwrap()
            .is_empty()
    );
    assert_eq!(
        store
            .fetch_pending_sends_for_message(interrupted_mid2)
            .unwrap()[0]
            .attempt_count,
        Some(0)
    );
    assert_eq!(
        store.fetch_message(queued_mid).unwrap().unwrap().status,
        MessageStatus::DmOutgoing(DmDeliveryStatus::Pending)
    );

    let _ = rx(&mut engine, g2, contacts_start_frame(1), clk(3_050, 10));
    let _ = rx(&mut engine, g2, contact_frame(&alice), clk(3_051, 10));
    let _ = rx(
        &mut engine,
        g2,
        contacts_end_frame(Some(BASE_UNIX)),
        clk(3_055, 10),
    );
    let _ = rx(
        &mut engine,
        g2,
        channel_info_frame(0, "Public", [0x11; 16]),
        clk(3_060, 10),
    );
    let fx_ready = rx(&mut engine, g2, no_more_messages_frame(), clk(3_065, 10));
    let dm_frames: Vec<_> = send_frames(&fx_ready)
        .into_iter()
        .filter(|(_, _, b)| b.first() == Some(&CommandCode::SendMessage.as_byte()))
        .collect();
    assert_eq!(
        dm_frames.len(),
        1,
        "interrupted_mid2 (is_transmitted == false) must transmit first on reconnect"
    );
    assert!(
        dm_frames[0]
            .2
            .windows(b"in-flight-2".len())
            .any(|w| w == b"in-flight-2")
    );
    let _ = ack_all_writes(&mut engine, &fx_ready, clk(3_066, 10));
    let fx_next = rx(
        &mut engine,
        g2,
        sent_frame(0, [0x42, 0x42, 0x42, 0x42], 5_000),
        clk(3_070, 10),
    );
    let next_dm_frames: Vec<_> = send_frames(&fx_next)
        .into_iter()
        .filter(|(_, _, b)| b.first() == Some(&CommandCode::SendMessage.as_byte()))
        .collect();
    assert_eq!(
        next_dm_frames.len(),
        1,
        "queued_mid must auto-send right behind interrupted_mid2"
    );
    assert!(
        next_dm_frames[0]
            .2
            .windows(b"never-dispatched".len())
            .any(|w| w == b"never-dispatched")
    );
}

#[test]
fn outgoing_mco_image_and_dequeue_retimed_mesh_seq_emit_heard_repeat_recorded() {
    use crate::common::raw::{rx_log_frame, test_encrypt_group_data};
    use mc1_codecs::channel_datagram_dedup_key;
    use mc1_codecs::media::{
        MCO_IMAGE_APP_DATA_TYPE, MESH_SEQ_APP_DATA_TYPE, decode_base91,
        encode_channel_app_data_envelope,
    };
    use mc1_store::backup::dto::MessagePayloadKind;
    use mc1_store::store::PendingSendTarget;
    use meshcore::{PayloadType, RouteType};

    let (_dir, store, mut engine, g, rid) = open_ready_engine(14, "v1.19.0", pk(0x51), "Me", &[]);
    let pub_ch = store.fetch_channel_by_index(rid.0, 0).unwrap().unwrap();
    let pub_ch_id = pub_ch.id;
    let secret: [u8; 16] = pub_ch.secret.as_slice().try_into().unwrap();

    let make_flood_log = |data_type: u16, dg: &[u8], path: &[u8]| {
        let pkt = test_encrypt_group_data(&secret, data_type, dg);
        let hdr =
            (RouteType::Flood.as_byte() & 0x03) | ((PayloadType::GroupData.as_byte() & 0x0F) << 2);
        let mut raw = vec![hdr, path.len() as u8];
        raw.extend_from_slice(path);
        raw.extend_from_slice(&pkt);
        rx_log_frame(20, -70, &raw)
    };

    // 1. Outgoing binary McoImage enqueue, send, repeat correlation, and nonce-refreshed resend.
    let img_app = vec![0x14, 0x33, 0, 0, 0];
    let img_blob = encode_channel_app_data_envelope(&img_app, "Me");
    let img_mid = uuid(0xA1);
    let fx_img = engine
        .step(
            EngineInput::EnqueueChannelDatagram {
                message_id: img_mid,
                channel_id: pub_ch_id,
                payload_kind: MessagePayloadKind::McoImage,
                media_blob: img_blob.clone(),
                is_resend: false,
            },
            clk(1_000, 10),
        )
        .unwrap();
    let img_frames = send_frames(&fx_img);
    assert_eq!(img_frames.len(), 1);
    assert_eq!(img_frames[0].2[0], CommandCode::SendChannelData.as_byte());
    assert_eq!(
        store.fetch_pending_sends_for_message(img_mid).unwrap()[0].target,
        PendingSendTarget::DatagramSend {
            message_id: img_mid,
            channel_id: pub_ch_id,
        }
    );
    let _ = ack_all_writes(&mut engine, &fx_img, clk(1_005, 10));
    let _ = rx(&mut engine, g, ok_frame(), clk(1_010, 10));

    let img_row = store.fetch_message(img_mid).unwrap().unwrap();
    assert_eq!(img_row.payload_kind, MessagePayloadKind::McoImage);
    assert!(img_row.text.is_empty());
    assert_eq!(img_row.media_blob.as_deref(), Some(img_blob.as_slice()));
    assert_eq!(
        img_row.deduplication_key.as_deref(),
        Some(channel_datagram_dedup_key(&secret, MCO_IMAGE_APP_DATA_TYPE, &img_blob).as_str())
    );

    let fx_img_echo = rx(
        &mut engine,
        g,
        make_flood_log(MCO_IMAGE_APP_DATA_TYPE, &img_blob, &[0x21]),
        clk(1_100, 11),
    );
    assert!(fx_img_echo.iter().any(|e| matches!(
        e,
        EngineEffect::Push(PushEvent::HeardRepeatRecorded { message_id, count })
            if *message_id == img_mid && *count == 1
    )));

    // Resend McoImage with the same media_blob so dequeue refreshes the nonce + dedup key.
    let fx_img_resend = engine
        .step(
            EngineInput::EnqueueChannelDatagram {
                message_id: img_mid,
                channel_id: pub_ch_id,
                payload_kind: MessagePayloadKind::McoImage,
                media_blob: img_blob.clone(),
                is_resend: true,
            },
            clk(1_500, 15),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_img_resend, clk(1_505, 15));
    let _ = rx(&mut engine, g, ok_frame(), clk(1_510, 15));
    let img_resent_row = store.fetch_message(img_mid).unwrap().unwrap();
    let refreshed_blob = img_resent_row.media_blob.clone().unwrap();
    assert_ne!(
        refreshed_blob, img_blob,
        "McoImage resend must refresh the wire nonce"
    );
    assert_eq!(
        img_resent_row.deduplication_key.as_deref(),
        Some(
            channel_datagram_dedup_key(&secret, MCO_IMAGE_APP_DATA_TYPE, &refreshed_blob).as_str()
        )
    );
    let fx_old_echo = rx(
        &mut engine,
        g,
        make_flood_log(MCO_IMAGE_APP_DATA_TYPE, &img_blob, &[0x22]),
        clk(1_600, 16),
    );
    assert!(
        !fx_old_echo
            .iter()
            .any(|e| matches!(e, EngineEffect::Push(PushEvent::HeardRepeatRecorded { .. })))
    );
    let fx_new_echo = rx(
        &mut engine,
        g,
        make_flood_log(MCO_IMAGE_APP_DATA_TYPE, &refreshed_blob, &[0x23]),
        clk(1_700, 17),
    );
    assert!(fx_new_echo.iter().any(|e| matches!(
        e,
        EngineEffect::Push(PushEvent::HeardRepeatRecorded { message_id, count })
            if *message_id == img_mid && *count == 1
    )));

    // 2. Outgoing binary MeshSeq queued behind a busy channel send, re-timestamped at dequeue.
    let blocker_mid = uuid(0xA2);
    let fx_block = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: blocker_mid,
                channel_id: pub_ch_id,
                text: "blocking channel lane".into(),
                text_type: 0,
                is_resend: false,
                force_group_text: true,
            },
            clk(2_000, 20),
        )
        .unwrap();
    let _ = ack_all_writes(&mut engine, &fx_block, clk(2_005, 20));

    let song_raw = decode_base91("#fKAyc7W0pXd1Em&+\"uJPY\"").unwrap();
    let mut seq_app_t1 = vec![0x44];
    seq_app_t1.extend_from_slice(&(BASE_UNIX + 20).to_le_bytes());
    seq_app_t1.extend_from_slice(&song_raw);
    let seq_blob_t1 = encode_channel_app_data_envelope(&seq_app_t1, "Me");
    let seq_mid = uuid(0xA3);
    let fx_seq_q = engine
        .step(
            EngineInput::EnqueueChannelDatagram {
                message_id: seq_mid,
                channel_id: pub_ch_id,
                payload_kind: MessagePayloadKind::MeshSeq,
                media_blob: seq_blob_t1.clone(),
                is_resend: false,
            },
            clk(2_010, 20),
        )
        .unwrap();
    assert!(
        send_frames(&fx_seq_q).is_empty(),
        "MeshSeq must wait queued while blocker channel send is in flight"
    );

    // Finish blocker at t = BASE_UNIX + 35 so MeshSeq dequeues and re-timestamps to BASE_UNIX + 35.
    let fx_dequeue = rx(&mut engine, g, ok_frame(), clk(15_000, 35));
    let seq_frames = send_frames(&fx_dequeue);
    assert_eq!(seq_frames.len(), 1);
    assert_eq!(seq_frames[0].2[0], CommandCode::SendChannelData.as_byte());
    let _ = ack_all_writes(&mut engine, &fx_dequeue, clk(15_005, 35));
    let _ = rx(&mut engine, g, ok_frame(), clk(15_010, 35));

    let mut seq_app_t2 = vec![0x44];
    seq_app_t2.extend_from_slice(&(BASE_UNIX + 35).to_le_bytes());
    seq_app_t2.extend_from_slice(&song_raw);
    let seq_blob_t2 = encode_channel_app_data_envelope(&seq_app_t2, "Me");

    let seq_row = store.fetch_message(seq_mid).unwrap().unwrap();
    assert_eq!(seq_row.payload_kind, MessagePayloadKind::MeshSeq);
    assert_eq!(seq_row.timestamp, BASE_UNIX + 35);
    assert_eq!(seq_row.media_blob.as_deref(), Some(seq_blob_t2.as_slice()));
    assert_eq!(
        seq_row.deduplication_key.as_deref(),
        Some(channel_datagram_dedup_key(&secret, MESH_SEQ_APP_DATA_TYPE, &seq_blob_t2).as_str())
    );

    let fx_seq_echo = rx(
        &mut engine,
        g,
        make_flood_log(MESH_SEQ_APP_DATA_TYPE, &seq_blob_t2, &[0x31]),
        clk(15_500, 36),
    );
    assert!(fx_seq_echo.iter().any(|e| matches!(
        e,
        EngineEffect::Push(PushEvent::HeardRepeatRecorded { message_id, count })
            if *message_id == seq_mid && *count == 1
    )));
}
