mod common;

use common::{
    BASE_UNIX, ack_all_writes, channel_info_frame, chat_contact, clk, contact_frame,
    contact_id_for, contact_msg_frame_typed, contacts_end_frame, contacts_start_frame,
    drive_to_get_contacts, enqueue_dm, err_frame, no_more_messages_frame, ok_frame,
    open_ready_engine, pk, rx, send_confirmed_frame, send_frames, sent_frame, uuid,
    write_completed,
};
use mc1_app::{
    AppEngine, ConfigImportPreview, ConfigSections, ContactMutationAction, EngineEffect,
    EngineInput, NodeConfig, NodeConfigChannel, OpCompletion, OpError, PushEvent, RemoteOpId,
    SessionError, WriteOutcome, is_transient_channel_session_error,
};
use mc1_codecs::DeviceId;
use mc1_store::db::StoragePaths;
use mc1_store::db::pool::SqliteStore;
use mc1_store::store::messages::{
    MESSAGE_STATUS_DELIVERED, MESSAGE_STATUS_FAILED, MESSAGE_STATUS_SENT,
};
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
            if *message_id == dm_id && *status == MESSAGE_STATUS_FAILED
    )));
    assert!(store.fetch_pending_sends(rid.0).unwrap().is_empty());

    let ch_id = uuid(41);
    let fx3 = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: ch_id,
                channel_index: 0,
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
            if *message_id == ch_id && *status == MESSAGE_STATUS_FAILED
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
            .fetch_messages_for_contact(contact_id, 10, 0)
            .unwrap()
            .is_empty()
    );

    let fx_sync = engine
        .step(
            EngineInput::TriggerAdvertContactSync {
                full_refetch: false,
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
fn full_100_contact_radio_stays_incremental_and_reconciles_only_on_eviction() {
    let (peer1, peer2, peer3) = (
        chat_contact(0x81, "P1", 0, vec![]),
        chat_contact(0x82, "P2", 0, vec![]),
        chat_contact(0x83, "P3", 0, vec![]),
    );
    let dir = tempfile::tempdir().unwrap();
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
    let mut engine = AppEngine::new(Arc::clone(&store));
    let connect = |e: &mut AppEngine, t0: u64, u0: u32| {
        drive_to_get_contacts(
            e,
            DeviceId(uuid(2)),
            14,
            2,
            1,
            "v1.19.0",
            pk(0x31),
            "FullRadio",
            false,
            t0,
            u0,
        )
    };

    let (g1, gc1) = connect(&mut engine, 0, 0);
    assert_eq!(gc1, vec![CommandCode::GetContacts.as_byte()]);
    let _ = rx(&mut engine, g1, contacts_start_frame(2), clk(25, 0));
    let _ = rx(&mut engine, g1, contact_frame(&peer1), clk(26, 0));
    let _ = rx(&mut engine, g1, contact_frame(&peer2), clk(27, 0));
    let forward_lastmod = BASE_UNIX + 864_000;
    let _ = rx(
        &mut engine,
        g1,
        contacts_end_frame(Some(forward_lastmod)),
        clk(30, 0),
    );
    let _ = rx(
        &mut engine,
        g1,
        channel_info_frame(0, "Public", [0x11; 16]),
        clk(35, 0),
    );
    let _ = rx(&mut engine, g1, no_more_messages_frame(), clk(40, 0));
    let _ = engine
        .step(
            EngineInput::TransportDisconnected { generation: g1 },
            clk(100, 1),
        )
        .unwrap();

    let (g2, gc2) = connect(&mut engine, 200, 2);
    assert_eq!(gc2.len(), 5);
    let _ = rx(&mut engine, g2, contacts_start_frame(2), clk(225, 2));
    let fx_done2 = rx(
        &mut engine,
        g2,
        contacts_end_frame(Some(forward_lastmod)),
        clk(230, 2),
    );
    assert_eq!(
        send_frames(&fx_done2)[0].2[0],
        CommandCode::GetChannel.as_byte()
    );
    let _ = rx(
        &mut engine,
        g2,
        channel_info_frame(0, "Public", [0x11; 16]),
        clk(235, 2),
    );
    let _ = rx(&mut engine, g2, no_more_messages_frame(), clk(240, 2));
    let _ = engine
        .step(
            EngineInput::TransportDisconnected { generation: g2 },
            clk(300, 3),
        )
        .unwrap();

    let (g3, gc3) = connect(&mut engine, 400, 4);
    assert_eq!(gc3.len(), 5);
    let _ = rx(&mut engine, g3, contacts_start_frame(2), clk(425, 4));
    let _ = rx(&mut engine, g3, contact_frame(&peer3), clk(426, 4));
    let fx_reconcile = rx(
        &mut engine,
        g3,
        contacts_end_frame(Some(forward_lastmod + 10)),
        clk(430, 4),
    );
    assert_eq!(
        send_frames(&fx_reconcile)[0].2,
        vec![CommandCode::GetContacts.as_byte()]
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
            let _ = ack_all_writes(&mut engine, &fx, clk(t + 1, 2));
            let fx_sent = rx(
                &mut engine,
                g,
                sent_frame(0, [0xAA, 0xBB, 0xCC, i + 1], 2_000),
                clk(t + 5, 2),
            );
            assert!(fx_sent.iter().any(|e| matches!(
                e,
                EngineEffect::Push(PushEvent::MessageStatusResolved { message_id, status, .. })
                    if *message_id == uuid(0x40 + i) && *status == MESSAGE_STATUS_SENT
            )));
            assert_eq!(
                store.fetch_message(uuid(0x40 + i)).unwrap().unwrap().status,
                MESSAGE_STATUS_SENT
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
            if *message_id == uuid(0x40) && *status == MESSAGE_STATUS_DELIVERED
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
        MESSAGE_STATUS_SENT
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
        MESSAGE_STATUS_FAILED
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
        MESSAGE_STATUS_FAILED
    );
}

#[test]
fn channel_datagram_not_found_is_terminal_and_text_not_found_stops_after_3_retries() {
    let nf = SessionError::DeviceError {
        code: ErrorCode::NotFound.as_byte(),
    };
    let tf = SessionError::DeviceError {
        code: ErrorCode::TableFull.as_byte(),
    };
    assert!(!is_transient_channel_session_error(&nf, true));
    assert!(is_transient_channel_session_error(&tf, true));
    assert!(is_transient_channel_session_error(&nf, false));

    let (_dir, store, mut engine, g, _rid) = open_ready_engine(14, "v1.19.0", pk(0x11), "Me", &[]);
    let mid = uuid(0x88);
    let fx0 = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: mid,
                channel_index: 0,
                text: "retry-cap".into(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clk(5_000, 5),
        )
        .unwrap();
    let mut sent_codes = vec![send_frames(&fx0)[0].2[0]];
    let _ = ack_all_writes(&mut engine, &fx0, clk(5_001, 5));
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
        MESSAGE_STATUS_FAILED
    );
}

#[test]
fn transport_connected_force_full_sync_omits_since_in_single_pass() {
    let dir = tempfile::TempDir::new().unwrap();
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
    let mut engine = AppEngine::new(Arc::clone(&store));
    let run = |e: &mut AppEngine, force: bool, t0: u64| {
        drive_to_get_contacts(
            e,
            DeviceId(uuid(0x41)),
            10,
            50,
            4,
            "1.14.0",
            [0x41; 32],
            "SyncNode",
            force,
            t0,
            100,
        )
    };

    let (g1, first_gc) = run(&mut engine, false, 1_000);
    assert_eq!(first_gc.len(), 1);
    let _ = rx(&mut engine, g1, vec![0x02, 0, 0, 0, 0], clk(1_010, 100));
    let mut end_contacts = vec![0x04];
    end_contacts.extend_from_slice(&1_700_000_050u32.to_le_bytes());
    let _ = rx(&mut engine, g1, end_contacts, clk(1_011, 100));
    let _ = engine
        .step(
            EngineInput::TransportDisconnected { generation: g1 },
            clk(2_000, 101),
        )
        .unwrap();

    let (g2, incr_gc) = run(&mut engine, false, 3_000);
    assert_eq!(incr_gc.len(), 5);
    let _ = engine
        .step(
            EngineInput::TransportDisconnected { generation: g2 },
            clk(4_000, 102),
        )
        .unwrap();

    let (_, forced_gc) = run(&mut engine, true, 5_000);
    assert_eq!(forced_gc.len(), 1);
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
    let _ = ack_all_writes(&mut engine, &fx_send0, clk(2_001, 2));
    let _ = rx(
        &mut engine,
        g,
        sent_frame(0, [0x11, 0x22, 0x33, 0x44], 500),
        clk(2_005, 2),
    );
    assert_eq!(
        store.fetch_message(mid).unwrap().unwrap().status,
        MESSAGE_STATUS_SENT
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
        MESSAGE_STATUS_FAILED
    );
}

#[test]
fn channel_datagram_resend_admits_against_stored_sender_node_name_after_rename() {
    use mc1_app::{AppEngineError, RemoteOpId, SettingsCommand};
    use mc1_codecs::media::{decode_base91, encode_base91, max_channel_text_bytes};

    let (_dir, store, mut engine, g, _rid) = open_ready_engine(14, "v1.19.0", pk(0x11), "Al", &[]);

    let im4_orig = format!("im4:{}", encode_base91(&[0x11; 150]));
    let im4_mid = uuid(0x91);
    let fx_im4 = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: im4_mid,
                channel_index: 0,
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
                channel_index: 0,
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

    let plain_text = "p".repeat(max_channel_text_bytes("Al"));
    let plain_mid = uuid(0x93);
    let fx_plain = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: plain_mid,
                channel_index: 0,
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

    let im4_refreshed = format!("im4:{}", encode_base91(&[0x22; 150]));
    let new_im4_err = engine
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: uuid(0x94),
                channel_index: 0,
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
                channel_index: 0,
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
                channel_index: 0,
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
                channel_index: 0,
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
                channel_index: 0,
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
