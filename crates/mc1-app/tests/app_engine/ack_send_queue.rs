use crate::common::raw::{
    FIXED_EPOCH, clock, drive_to_ready_with, make_test_message_dto, mesh_contact_for, open_engine,
    seed_device, seed_pubkey, seed_uuid,
};
use mc1_app::EngineInput;
use mc1_codecs::RadioId;
use mc1_store::backup::dto::MessageStatus;
use mc1_store::store::messages::MESSAGE_DIRECTION_INCOMING;
use meshcore::ContactType;

#[test]
fn dm_reaction_admission_dedups_and_enforces_radio_partition() {
    let (_d, store, mut e) = open_engine();
    let (rid, frid, self_pk) = (
        RadioId(seed_uuid(9202)),
        RadioId(seed_uuid(9203)),
        seed_pubkey(0x11),
    );
    store
        .save_device(&seed_device(rid.0, self_pk, "QueueRadio"))
        .unwrap();
    store
        .save_device(&seed_device(frid.0, seed_pubkey(0x33), "OtherRadio"))
        .unwrap();
    let peer = mesh_contact_for(
        seed_pubkey(0x22),
        "Bob",
        ContactType::Chat,
        0xFF,
        Vec::new(),
        0,
    );
    let pid = store.save_contact_from_frame(rid.0, &peer).unwrap().0;
    let (tgt, ftgt) = (seed_uuid(9222), seed_uuid(9223));
    store
        .save_message(&make_test_message_dto(
            tgt,
            rid,
            Some(pid),
            None,
            "react to me",
            FIXED_EPOCH,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();
    store
        .save_message(&make_test_message_dto(
            ftgt,
            frid,
            None,
            None,
            "foreign target",
            FIXED_EPOCH,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();

    let (_, clk, _, _) = drive_to_ready_with(
        &mut e,
        self_pk,
        "SendRadio",
        12,
        "RAK 4631",
        None,
        &[peer],
        &[],
        clock(1_000, 10),
    );

    let mut enq = |target: [u8; 16]| {
        e.step(
            EngineInput::EnqueueReaction {
                reaction_id: None,
                target_message_id: target,
                emoji: "👍".into(),
                contact_id: Some(pid),
                channel_id: None,
                sender_name: "SendRadio".into(),
            },
            clk,
        )
        .unwrap()
    };

    let _ = enq(tgt);
    let rows = store.fetch_pending_sends(rid.0).unwrap();
    assert_eq!(rows.len(), 1);
    assert!(rows[0].is_single_attempt);

    let _ = enq(tgt);
    assert_eq!(
        store.fetch_pending_sends(rid.0).unwrap().len(),
        1,
        "duplicate reaction on same target must be suppressed"
    );

    let _ = enq(ftgt);
    assert!(
        store.fetch_pending_sends(frid.0).unwrap().is_empty(),
        "cross-radio reaction target must be rejected"
    );
}

#[test]
fn reaction_send_reconnect_hydration_retry_and_delete_lifecycle() {
    use crate::common::raw::{
        ack_writes, assert_engine_invariants, channel_data_frame, complete_handshake_with_state,
        message_sent_frame, ok_frame, rx,
    };
    use mc1_app::{EngineEffect, PushEvent};
    use mc1_codecs::media::{MCO_IMAGE_APP_DATA_TYPE, encode_channel_app_data_envelope};
    use mc1_store::backup::dto::ReactionStatus;
    use mc1_store::store::{PendingSendDestination, PendingSendTarget};
    use meshcore::{CommandCode, ErrorCode, ResponseCode};

    let (_d, store, mut e) = open_engine();
    let self_pk = seed_pubkey(0x55);
    let peer = mesh_contact_for(
        seed_pubkey(0x66),
        "Bob",
        ContactType::Chat,
        0xFF,
        Vec::new(),
        0,
    );
    let ch_secret = [0x99u8; 16];
    let (g1, _, _) = complete_handshake_with_state(
        &mut e,
        self_pk,
        "ReactRadio",
        14,
        None,
        std::slice::from_ref(&peer),
        &[(0, "Public".into(), ch_secret)],
        clock(1_000, 10),
    );
    let rid = e.active().unwrap().radio_id().unwrap();
    let pid = store
        .fetch_contact_without_avatar_by_public_key(rid.0, &peer.public_key)
        .unwrap()
        .unwrap()
        .id;
    let pub_ch_id = store.fetch_channel_by_index(rid.0, 0).unwrap().unwrap().id;

    // Seed a DM target message and receive a binary McoImage channel target message.
    let dm_tgt = seed_uuid(9301);
    store
        .save_message(&make_test_message_dto(
            dm_tgt,
            rid,
            Some(pid),
            None,
            "dm target",
            FIXED_EPOCH + 5,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();
    let img_dg = encode_channel_app_data_envelope(&[0x14, 0x07, 0, 0, 0, 1, 0x8F], "Bob");
    let fx_dg = rx(
        &mut e,
        g1,
        channel_data_frame(12, 0, 0, MCO_IMAGE_APP_DATA_TYPE, &img_dg),
        clock(1_100, 11),
    );
    let ch_tgt = fx_dg
        .iter()
        .find_map(|ev| match ev {
            EngineEffect::Push(PushEvent::InboundMessageCommitted { message_id, .. }) => {
                Some(*message_id)
            }
            _ => None,
        })
        .expect("binary McoImage channel target must commit");

    // Enqueue two channel reactions against the binary McoImage target:
    // r1 starts in flight (attempt_count = 1), r2 remains queued behind it (attempt_count = 0).
    let r1_id = seed_uuid(9311);
    let r2_id = seed_uuid(9312);
    let fx_r1 = e
        .step(
            EngineInput::EnqueueReaction {
                reaction_id: Some(r1_id),
                target_message_id: ch_tgt,
                emoji: "👍".into(),
                contact_id: None,
                channel_id: Some(pub_ch_id),
                sender_name: "ReactRadio".into(),
            },
            clock(1_200, 12),
        )
        .unwrap();
    let _ = ack_writes(&mut e, &fx_r1, clock(1_205, 12));
    let fx_r2 = e
        .step(
            EngineInput::EnqueueReaction {
                reaction_id: Some(r2_id),
                target_message_id: ch_tgt,
                emoji: "🔥".into(),
                contact_id: None,
                channel_id: Some(pub_ch_id),
                sender_name: "ReactRadio".into(),
            },
            clock(1_210, 12),
        )
        .unwrap();
    assert!(
        !fx_r2
            .iter()
            .any(|ev| matches!(ev, EngineEffect::Transport(_))),
        "second channel reaction must stay queued while first is in flight"
    );

    // Zero hidden Message carrier rows created!
    assert_eq!(
        store
            .fetch_channel_message_window(rid.0, pub_ch_id, None, 20)
            .unwrap()
            .messages
            .len(),
        1
    );
    let r1_ps = store.fetch_pending_sends_for_reaction(r1_id).unwrap();
    let r2_ps = store.fetch_pending_sends_for_reaction(r2_id).unwrap();
    assert_eq!(r1_ps.len(), 1);
    assert_eq!(r1_ps[0].attempt_count, Some(1));
    assert_eq!(
        r1_ps[0].target,
        PendingSendTarget::ReactionSend {
            reaction_id: r1_id,
            destination: PendingSendDestination::Channel(pub_ch_id),
        }
    );
    assert_eq!(r2_ps.len(), 1);
    assert_eq!(r2_ps[0].attempt_count, Some(0));

    // Disconnect while r1 is in flight and r2 is queued, then reconnect.
    let _ = e
        .step(
            EngineInput::TransportDisconnected {
                generation: g1,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clock(1_300, 13),
        )
        .unwrap();
    assert_engine_invariants(&e, &store, None, "after reaction disconnect");

    let (g2, fx_reconn, _) = complete_handshake_with_state(
        &mut e,
        self_pk,
        "ReactRadio",
        14,
        None,
        std::slice::from_ref(&peer),
        &[(0, "Public".into(), ch_secret)],
        clock(2_000, 20),
    );
    assert_engine_invariants(&e, &store, None, "after reaction reconnect");

    // r1 (attempt_count > 0) must fail to OutgoingFailed with failure_seen = false.
    let r1_after = store.fetch_reaction(r1_id).unwrap().unwrap();
    assert_eq!(r1_after.status, ReactionStatus::OutgoingFailed);
    assert!(!r1_after.failure_seen);
    assert!(
        store
            .fetch_pending_sends_for_reaction(r1_id)
            .unwrap()
            .is_empty()
    );
    assert!(fx_reconn.iter().any(|ev| matches!(
        ev,
        EngineEffect::Push(PushEvent::ReactionStatusResolved {
            reaction_id,
            status: ReactionStatus::OutgoingFailed,
            ..
        }) if *reaction_id == r1_id
    )));
    assert!(
        store
            .fetch_failed_send_conversation_keys(rid.0)
            .unwrap()
            .channel_ids
            .contains(&pub_ch_id)
    );

    // r2 (attempt_count == 0) must have been preserved and auto-submitted on Ready!
    let r2_sent_on_reconn = fx_reconn.iter().any(|ev| {
        matches!(
            ev,
            EngineEffect::Transport(mc1_app::TransportDirective::SendFrame { bytes, .. })
                if bytes.first() == Some(&CommandCode::SendChannelMessage.as_byte())
        )
    });
    assert!(
        r2_sent_on_reconn,
        "queued attempt_count == 0 ReactionSend must auto-send on reconnect"
    );
    let fx_r2_ok =
        if store.fetch_reaction(r2_id).unwrap().unwrap().status == ReactionStatus::OutgoingSent {
            fx_reconn
        } else {
            let _ = ack_writes(&mut e, &fx_reconn, clock(2_005, 20));
            rx(&mut e, g2, ok_frame(), clock(2_010, 20))
        };
    assert_eq!(
        store.fetch_reaction(r2_id).unwrap().unwrap().status,
        ReactionStatus::OutgoingSent
    );
    assert!(fx_r2_ok.iter().any(|ev| matches!(
        ev,
        EngineEffect::Push(PushEvent::ReactionStatusResolved {
            reaction_id,
            status: ReactionStatus::OutgoingSent,
            summary: Some(s),
            ..
        }) if *reaction_id == r2_id && s == "🔥:1"
    )));

    // Retry failed reaction r1 -> transitions to OutgoingPending, transmits, resolves to OutgoingSent.
    let fx_retry = e
        .step(
            EngineInput::RetryReaction { reaction_id: r1_id },
            clock(2_100, 21),
        )
        .unwrap();
    assert_eq!(
        store.fetch_reaction(r1_id).unwrap().unwrap().status,
        ReactionStatus::OutgoingPending
    );
    let _ = ack_writes(&mut e, &fx_retry, clock(2_105, 21));
    let fx_r1_ok = rx(&mut e, g2, ok_frame(), clock(2_110, 21));
    assert_eq!(
        store.fetch_reaction(r1_id).unwrap().unwrap().status,
        ReactionStatus::OutgoingSent
    );
    assert!(fx_r1_ok.iter().any(|ev| matches!(
        ev,
        EngineEffect::Push(PushEvent::ReactionStatusResolved {
            reaction_id,
            status: ReactionStatus::OutgoingSent,
            ..
        }) if *reaction_id == r1_id
    )));
    assert_eq!(
        store.fetch_reaction_summary(ch_tgt).unwrap().len(),
        2,
        "both reactions must count in summary once sent"
    );

    let fx_terminal_rxn = e
        .step(
            EngineInput::RetryReaction { reaction_id: r1_id },
            clock(2_150, 21),
        )
        .unwrap();
    assert!(fx_terminal_rxn.is_empty());
    assert_eq!(
        store.fetch_reaction(r1_id).unwrap().unwrap().status,
        ReactionStatus::OutgoingSent
    );
    assert!(!store.has_pending_reaction_send(r1_id).unwrap());

    let sent_ch_msg_id = seed_uuid(9399);
    store
        .save_message(&make_test_message_dto(
            sent_ch_msg_id,
            rid,
            None,
            Some(pub_ch_id),
            "ReactRadio: already sent",
            FIXED_EPOCH + 21,
            mc1_store::store::messages::MESSAGE_DIRECTION_OUTGOING,
            MessageStatus::ChannelOutgoing(mc1_store::backup::dto::BroadcastDeliveryStatus::Sent),
        ))
        .unwrap();
    let fx_terminal_msg = e
        .step(
            EngineInput::EnqueueChannelMessage {
                message_id: sent_ch_msg_id,
                channel_id: pub_ch_id,
                text: "already sent".into(),
                text_type: 0,
                is_resend: false,
                force_group_text: false,
            },
            clock(2_160, 21),
        )
        .unwrap();
    assert!(fx_terminal_msg.is_empty());
    assert_eq!(
        store.fetch_message(sent_ch_msg_id).unwrap().unwrap().status,
        MessageStatus::ChannelOutgoing(mc1_store::backup::dto::BroadcastDeliveryStatus::Sent)
    );
    assert!(!store.has_pending_send(sent_ch_msg_id).unwrap());

    // Enqueue a DM reaction, fail it via radio error, then delete it cleanly.
    let dm_rxn_id = seed_uuid(9313);
    let fx_dm_rxn = e
        .step(
            EngineInput::EnqueueReaction {
                reaction_id: Some(dm_rxn_id),
                target_message_id: dm_tgt,
                emoji: "❤️".into(),
                contact_id: Some(pid),
                channel_id: None,
                sender_name: "ReactRadio".into(),
            },
            clock(2_200, 22),
        )
        .unwrap();
    let _ = ack_writes(&mut e, &fx_dm_rxn, clock(2_205, 22));
    let err_frame = vec![
        ResponseCode::Error.as_byte(),
        ErrorCode::IllegalArgument.as_byte(),
    ];
    let fx_dm_err = rx(&mut e, g2, err_frame, clock(2_210, 22));
    let dm_rxn_row = store.fetch_reaction(dm_rxn_id).unwrap().unwrap();
    assert_eq!(dm_rxn_row.status, ReactionStatus::OutgoingFailed);
    assert!(!dm_rxn_row.failure_seen);
    assert!(fx_dm_err.iter().any(|ev| matches!(
        ev,
        EngineEffect::Push(PushEvent::ReactionStatusResolved {
            reaction_id,
            status: ReactionStatus::OutgoingFailed,
            contact_id: Some(cid),
            ..
        }) if *reaction_id == dm_rxn_id && *cid == pid
    )));

    let fx_del = e
        .step(
            EngineInput::DeleteReaction {
                reaction_id: dm_rxn_id,
            },
            clock(2_300, 23),
        )
        .unwrap();
    assert!(store.fetch_reaction(dm_rxn_id).unwrap().is_none());
    assert!(
        store
            .fetch_pending_sends_for_reaction(dm_rxn_id)
            .unwrap()
            .is_empty()
    );
    assert!(fx_del.iter().any(|ev| matches!(
        ev,
        EngineEffect::Push(PushEvent::ReactionDeleted {
            reaction_id,
            message_id,
            contact_id: Some(cid),
            ..
        }) if *reaction_id == dm_rxn_id && *message_id == dm_tgt && *cid == pid
    )));

    // Also verify a successful DM reaction resolves to OutgoingSent without creating a Message carrier row.
    let dm_rxn_ok_id = seed_uuid(9314);
    let fx_dm_ok_enq = e
        .step(
            EngineInput::EnqueueReaction {
                reaction_id: Some(dm_rxn_ok_id),
                target_message_id: dm_tgt,
                emoji: "🎉".into(),
                contact_id: Some(pid),
                channel_id: None,
                sender_name: "ReactRadio".into(),
            },
            clock(2_400, 24),
        )
        .unwrap();
    let _ = ack_writes(&mut e, &fx_dm_ok_enq, clock(2_405, 24));
    let _ = rx(
        &mut e,
        g2,
        message_sent_frame(0, [1, 2, 3, 4], 5_000),
        clock(2_410, 24),
    );
    assert_eq!(
        store.fetch_reaction(dm_rxn_ok_id).unwrap().unwrap().status,
        ReactionStatus::OutgoingSent
    );
    assert_eq!(
        store
            .fetch_dm_message_window(rid.0, pid, None, 20)
            .unwrap()
            .messages
            .len(),
        1,
        "DM reactions must not create hidden Message carrier rows"
    );
    assert_engine_invariants(&e, &store, None, "end of reaction lifecycle");
}
