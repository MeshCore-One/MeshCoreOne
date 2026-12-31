use crate::engine::{
    ActiveConnection, AppEngine, EstablishedRadioSession, HandshakeState, HandshakeStep,
    TransportLink,
};
use crate::error::{AppEngineError, AppRes, Cx, Fx, Lq};
use crate::link_dispatch::CommandTag;
use crate::link_types::SessionError;
use crate::radio_link::{CommandOutput, RadioLink};
use crate::room_server::{ROOM_FALLBACK_SEND_ATTEMPTS, ROOM_INITIAL_SEND_ATTEMPTS, room_can_post};
use crate::send_dm::{ActiveDmSend, DmSendStage, SendTarget};
use crate::send_queue::{DmItemKind, QueuedDmItem, RecentAckTarget, RecentTimedOutAck};
use crate::types::{
    DirtyScopes, DmSendBudget, EngineClock, EngineConnectionState, EngineEffect,
    FLOOD_SCOPE_MIN_FIRMWARE_VERSION, LinkDropReason,
};
use mc1_codecs::{LinkGeneration, MonotonicMillis, PublicKey, RadioId};
use mc1_store::backup::dto::{
    BroadcastDeliveryStatus, DmDeliveryStatus, MessageDto, MessageStatus, RadioEndpoint,
    ReactionStatus, RoomMessageDto, RoomMessageStatus,
};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::codec::uuid_v5::unix_secs_to_ms;
use mc1_store::store::{PendingSendDestination, PendingSendDto, PendingSendTarget};
use meshcore::{Command, DeviceCapabilities, FLOOD_PATH_LEN_SENTINEL, SelfInfo, TextType};
use std::collections::VecDeque;

impl AppEngine {
    pub(crate) fn handle_transport_connected(
        &mut self,
        endpoint: Option<RadioEndpoint>,
        utc_offset_secs: Option<i32>,
        clock: EngineClock,
        effects: &mut Vec<EngineEffect>,
    ) -> Result<(), AppEngineError> {
        if self.active.is_some() {
            self.teardown_active_connection_inner(
                true,
                true,
                false,
                Some(LinkDropReason::LocalDisconnect),
                effects,
            )?;
        }

        let generation = LinkGeneration(self.next_generation);
        self.next_generation = self.next_generation.saturating_add(1);

        let mut link = RadioLink::new(crate::radio_link::RadioLinkConfig::default());
        link.on_transport_connected();

        let handshake_endpoint = endpoint.clone();
        self.active = Some(ActiveConnection::Handshaking(Box::new(TransportLink::new(
            generation,
            endpoint,
            utc_offset_secs,
            link,
        ))));

        effects.push(EngineEffect::Push(
            crate::types::PushEvent::ConnectionStateChanged(EngineConnectionState::Handshaking {
                generation,
                endpoint: handshake_endpoint,
            }),
        ));

        let mut queue = VecDeque::new();
        self.enqueue_command_into(
            CommandTag::Handshake(HandshakeStep::QueryDevice),
            Command::QueryDevice,
            clock,
            &mut queue,
        )?;
        self.drain_link_queue(queue, clock, effects)?;
        Ok(())
    }

    fn take_handshake_state(&mut self) -> Option<HandshakeState> {
        let tl = self.transport_link_mut()?;
        Some(std::mem::replace(
            &mut tl.handshake,
            HandshakeState::DeviceInfo,
        ))
    }

    pub(crate) fn on_handshake_step(
        &mut self,
        step: HandshakeStep,
        outcome: Result<CommandOutput, SessionError>,
        clock: EngineClock,
        queue: &mut Lq,
        effects: &mut Vec<EngineEffect>,
    ) -> Result<(), AppEngineError> {
        match step {
            HandshakeStep::QueryDevice => match outcome {
                Ok(CommandOutput::Packet(meshcore::InboundPacket::DeviceInfo(caps))) => {
                    let Some(HandshakeState::DeviceInfo) = self.take_handshake_state() else {
                        return Ok(());
                    };
                    if let Some(tl) = self.transport_link_mut() {
                        tl.handshake = HandshakeState::SelfInfo(caps);
                    }
                    self.enqueue_command_into(
                        CommandTag::Handshake(HandshakeStep::Start),
                        Command::Start { client_id: None },
                        clock,
                        queue,
                    )?;
                    Ok(())
                }
                Ok(_) | Err(_) => self.teardown_active_connection(true, false, None, effects),
            },
            HandshakeStep::Start => match outcome {
                Ok(CommandOutput::Packet(meshcore::InboundPacket::SelfInfo(self_info))) => {
                    let Some(HandshakeState::SelfInfo(caps)) = self.take_handshake_state() else {
                        return Ok(());
                    };
                    if caps.firmware_version >= FLOOD_SCOPE_MIN_FIRMWARE_VERSION {
                        if let Some(tl) = self.transport_link_mut() {
                            tl.handshake =
                                HandshakeState::FloodScopeReset(Box::new((caps, self_info)));
                        }
                        self.enqueue_command_into(
                            CommandTag::Handshake(HandshakeStep::FloodScopeReset),
                            Command::SetFloodScope { scope: None },
                            clock,
                            queue,
                        )?;
                        return Ok(());
                    }
                    if let Some(tl) = self.transport_link_mut() {
                        tl.link.confirm_baseline_flood_scope();
                    }
                    self.finalize_handshake_registration(caps, self_info, clock, queue, effects)
                }
                Ok(_) | Err(_) => self.teardown_active_connection(true, false, None, effects),
            },
            HandshakeStep::FloodScopeReset => match outcome {
                Ok(_)
                | Err(
                    SessionError::FeatureDisabled
                    | SessionError::DeviceError { .. }
                    | SessionError::Timeout,
                ) => {
                    let Some(HandshakeState::FloodScopeReset(state)) = self.take_handshake_state()
                    else {
                        return Ok(());
                    };
                    let (caps, self_info) = *state;
                    self.finalize_handshake_registration(caps, self_info, clock, queue, effects)
                }
                Err(_) => self.teardown_active_connection(true, false, None, effects),
            },
        }
    }

    fn finalize_handshake_registration(
        &mut self,
        caps: DeviceCapabilities,
        self_info: SelfInfo,
        clock: EngineClock,
        queue: &mut Lq,
        effects: &mut Vec<EngineEffect>,
    ) -> Result<(), AppEngineError> {
        let result = self.commit_handshake_registration(caps, self_info, clock, queue, effects);
        if result.is_err() {
            let _ = self.teardown_active_connection(true, false, None, effects);
        }
        result
    }

    fn commit_handshake_registration(
        &mut self,
        caps: DeviceCapabilities,
        self_info: SelfInfo,
        clock: EngineClock,
        queue: &mut Lq,
        effects: &mut Vec<EngineEffect>,
    ) -> Result<(), AppEngineError> {
        let Some(endpoint) = self.transport_link().map(|tl| tl.endpoint.clone()) else {
            return Ok(());
        };

        let outcome =
            self.store
                .connect_radio(endpoint, &self_info, &caps, unix_secs_to_ms(clock.unix.0))?;
        self.delete_orphaned_secrets(&outcome.orphaned_secrets);
        let selected = outcome.device;
        if let Some(prev_pk) = outcome.previous_public_key
            && prev_pk != self_info.public_key
        {
            self.cleanup_rotated_identity_side_effects(
                RadioId(outcome.previous_radio_id.unwrap_or(selected.radio_id)),
                RadioId(selected.radio_id),
                PublicKey(prev_pk),
                PublicKey(self_info.public_key),
            )?;
        }

        let radio_id = RadioId(selected.radio_id);
        let public_key = PublicKey(self_info.public_key);
        let erase_in_progress = self.store.is_radio_erase_pending(radio_id.0)?;

        let Some(ActiveConnection::Handshaking(transport)) = self.active.take() else {
            return Ok(());
        };
        let session = EstablishedRadioSession::from_transport_link(
            *transport,
            radio_id,
            public_key,
            &caps,
            erase_in_progress,
        );
        self.active = Some(ActiveConnection::Established(Box::new(session)));

        self.start_established_session(
            radio_id,
            &mut Cx {
                clock,
                sq: queue,
                fx: effects,
            },
        )
    }

    pub(crate) fn start_established_session(&mut self, radio_id: RadioId, cx: &mut Cx) -> AppRes {
        self.seed_rx_log_caches(radio_id)?;
        self.run_startup_hydration(radio_id, cx.clock, cx.fx)?;
        self.start_connection_established_sync(cx)
    }

    fn rehydrate_dm_waiting_for_ack(
        &self,
        row: &PendingSendDto,
        msg: &MessageDto,
        contact_id: UuidBytes,
        clock: EngineClock,
    ) -> Result<Option<ActiveDmSend>, AppEngineError> {
        let Some(contact) = self.store.fetch_contact_without_avatar_by_id(contact_id)? else {
            return Ok(None);
        };
        let Ok(pk) = <[u8; 32]>::try_from(contact.public_key.as_slice()) else {
            return Ok(None);
        };
        let budget = if row.is_single_attempt {
            DmSendBudget::single_attempt()
        } else {
            self.dm_send_budget
        };
        let attempt = row.next_wire_attempt.saturating_sub(1);
        let (last_send_was_flood, flood_attempts_used) = if attempt >= budget.direct_attempts {
            (
                true,
                attempt
                    .saturating_sub(budget.direct_attempts)
                    .saturating_add(1),
            )
        } else if row.ack_deadline_ms.is_some()
            && contact.out_path_length == FLOOD_PATH_LEN_SENTINEL
        {
            (true, 1)
        } else {
            (false, 0)
        };
        let text_type = TextType::from_byte(msg.text_type).unwrap_or(TextType::PlainText);
        Ok(Some(ActiveDmSend {
            message_id: msg.id,
            contact_public_key: pk,
            text: msg.text.clone(),
            text_type,
            wire_timestamp: msg.timestamp,
            budget,
            attempt,
            last_send_was_flood,
            flood_attempts_used,
            did_repush_contact: false,
            pool_backoff_retries: 0,
            ack_codes: decode_persisted_ack_codes(row.ack_codes.as_deref()),
            stage: DmSendStage::WaitingForAck(hydrated_ack_deadline_mono(row, clock)),
            handle: None,
            target: SendTarget::Dm {
                item: QueuedDmItem {
                    pending_send_id: row.id,
                    kind: DmItemKind::Message { message_id: msg.id },
                    contact_id,
                    is_resend: row.is_resend,
                    is_single_attempt: row.is_single_attempt,
                },
                uncommitted_initial_ts: None,
                timestamp_updated: false,
                wait_for_ack: true,
            },
        }))
    }

    fn rehydrate_room_waiting_for_ack(
        &mut self,
        radio_id: RadioId,
        row: &PendingSendDto,
        room_msg: &RoomMessageDto,
        clock: EngineClock,
    ) -> Result<Option<ActiveDmSend>, AppEngineError> {
        let Some(membership) = self
            .store
            .fetch_room_membership_by_id(room_msg.room_membership_id)?
        else {
            return Ok(None);
        };
        if room_can_post(&membership, radio_id).is_err() {
            return Ok(None);
        }
        let Ok(pk) = <[u8; 32]>::try_from(membership.public_key.as_slice()) else {
            return Ok(None);
        };
        self.ensure_room_wire_clock_seeded(radio_id, &membership, PublicKey(pk))?;
        let budget = DmSendBudget {
            direct_attempts: ROOM_INITIAL_SEND_ATTEMPTS,
            flood_attempts: ROOM_FALLBACK_SEND_ATTEMPTS,
        };
        let attempt = row.next_wire_attempt.saturating_sub(1);
        let contact_flood = self
            .store
            .fetch_contact_without_avatar_by_public_key(radio_id.0, &pk)?
            .is_some_and(|c| c.out_path_length == FLOOD_PATH_LEN_SENTINEL);
        let (last_send_was_flood, flood_attempts_used) = if attempt >= budget.direct_attempts {
            (
                true,
                attempt
                    .saturating_sub(budget.direct_attempts)
                    .saturating_add(1),
            )
        } else if row.ack_deadline_ms.is_some() && contact_flood {
            (true, 1)
        } else {
            (false, 0)
        };
        Ok(Some(ActiveDmSend {
            message_id: room_msg.id,
            contact_public_key: pk,
            text: room_msg.text.clone(),
            text_type: TextType::PlainText,
            wire_timestamp: room_msg.timestamp,
            budget,
            attempt,
            last_send_was_flood,
            flood_attempts_used,
            did_repush_contact: false,
            pool_backoff_retries: 0,
            ack_codes: decode_persisted_ack_codes(row.ack_codes.as_deref()),
            stage: DmSendStage::WaitingForAck(hydrated_ack_deadline_mono(row, clock)),
            handle: None,
            target: SendTarget::Room {
                pending_send_id: Some(row.id),
                room_membership_id: room_msg.room_membership_id,
                submitted_mono: clock.monotonic,
                did_route_repair: attempt > 0,
                wire_attempt_offset: 0,
                is_manual_retry: false,
            },
        }))
    }

    fn fail_hydrated_message(
        &self,
        message_id: UuidBytes,
        is_sent: bool,
        failed_status: MessageStatus,
        fx: &mut Fx,
    ) -> Result<bool, AppEngineError> {
        if is_sent || self.store.has_pending_send(message_id)? {
            return Ok(false);
        }
        let updated = self
            .store
            .update_message_status_unless_delivered_with_reaction(message_id, failed_status)?
            .updated;
        if updated {
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::MessageStatusResolved {
                    message_id,
                    status: failed_status,
                    round_trip_time: None,
                    timestamp_updated: false,
                },
            ));
        }
        Ok(updated)
    }

    fn fail_hydrated_room_post(
        &self,
        room_msg: &RoomMessageDto,
        fx: &mut Fx,
    ) -> Result<(), AppEngineError> {
        if room_msg.status.is_sent() || self.store.has_pending_room_post_send(room_msg.id)? {
            return Ok(());
        }
        self.store.update_room_message_status(
            room_msg.id,
            BroadcastDeliveryStatus::Failed,
            None,
            None,
        )?;
        crate::room_server::emit_room_status(
            fx,
            room_msg.room_membership_id,
            room_msg.id,
            RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Failed),
        );
        Ok(())
    }

    pub(crate) fn run_startup_hydration(
        &mut self,
        radio_id: RadioId,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> Result<(), AppEngineError> {
        let mut queued_rows = Vec::new();
        let mut queued_room_posts = Vec::new();
        let mut rehydrated_active_dms = Vec::new();
        let mut rehydrated_recent_acks = Vec::new();
        let mut mutated = false;
        for row in self.store.fetch_pending_sends(radio_id.0)? {
            match row.target {
                PendingSendTarget::TextSend {
                    message_id,
                    destination,
                } => {
                    let Some(msg) = self.store.fetch_message(message_id)? else {
                        self.store.delete_pending_send(row.id)?;
                        continue;
                    };
                    let failed_status = if msg.channel_id.is_some() {
                        MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Failed)
                    } else {
                        MessageStatus::DmOutgoing(DmDeliveryStatus::Failed)
                    };
                    let action = classify_pending_send_hydration(
                        &row,
                        msg.status.is_delivered()
                            || msg.status.is_failed()
                            || matches!(msg.status, MessageStatus::Received),
                        msg.status.is_sent(),
                        destination.contact_id().is_some(),
                        destination.channel_id().is_some(),
                    );
                    match action {
                        HydrationAction::DeleteOnly => {
                            self.store.delete_pending_send(row.id)?;
                        }
                        HydrationAction::RehydrateActive => {
                            let contact_id = destination.contact_id();
                            let active = match contact_id {
                                Some(cid) => {
                                    self.rehydrate_dm_waiting_for_ack(&row, &msg, cid, clock)?
                                }
                                None => None,
                            };
                            if let Some(dm) = active {
                                rehydrated_active_dms.push(dm);
                            } else {
                                self.store.delete_pending_send(row.id)?;
                                mutated |= self.fail_hydrated_message(
                                    message_id,
                                    msg.status.is_sent(),
                                    failed_status,
                                    fx,
                                )?;
                            }
                        }
                        HydrationAction::FailInterrupted => {
                            self.store.delete_pending_send(row.id)?;
                            if let PendingSendDestination::Direct(contact_id) = destination {
                                let ack_codes =
                                    decode_persisted_ack_codes(row.ack_codes.as_deref());
                                if !ack_codes.is_empty() {
                                    rehydrated_recent_acks.push(RecentTimedOutAck {
                                        ack_codes,
                                        target: RecentAckTarget::Dm {
                                            message_id,
                                            contact_id,
                                            is_resend: row.is_resend,
                                            timestamp_updated: false,
                                        },
                                    });
                                }
                            }
                            mutated |= self.fail_hydrated_message(
                                message_id,
                                msg.status.is_sent(),
                                failed_status,
                                fx,
                            )?;
                        }
                        HydrationAction::ResetAndRequeue => {
                            let _ = self
                                .store
                                .reset_untransmitted_pending_send_attempt(row.id)?;
                            queued_rows.push(row);
                        }
                        HydrationAction::Requeue => queued_rows.push(row),
                    }
                }
                PendingSendTarget::DatagramSend { message_id, .. } => {
                    let Some(msg) = self.store.fetch_message(message_id)? else {
                        self.store.delete_pending_send(row.id)?;
                        continue;
                    };
                    let action = classify_pending_send_hydration(
                        &row,
                        msg.status.is_delivered()
                            || msg.status.is_failed()
                            || matches!(msg.status, MessageStatus::Received),
                        msg.status.is_sent(),
                        false,
                        true,
                    );
                    match action {
                        HydrationAction::DeleteOnly => {
                            self.store.delete_pending_send(row.id)?;
                        }
                        HydrationAction::FailInterrupted | HydrationAction::RehydrateActive => {
                            self.store.delete_pending_send(row.id)?;
                            mutated |= self.fail_hydrated_message(
                                message_id,
                                msg.status.is_sent(),
                                MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Failed),
                                fx,
                            )?;
                        }
                        HydrationAction::ResetAndRequeue => {
                            let _ = self
                                .store
                                .reset_untransmitted_pending_send_attempt(row.id)?;
                            queued_rows.push(row);
                        }
                        HydrationAction::Requeue => queued_rows.push(row),
                    }
                }
                PendingSendTarget::ReactionSend {
                    reaction_id,
                    destination,
                } => {
                    let Some(reaction) = self.store.fetch_reaction(reaction_id)? else {
                        self.store.delete_pending_send(row.id)?;
                        continue;
                    };
                    let action = classify_pending_send_hydration(
                        &row,
                        matches!(
                            reaction.status,
                            ReactionStatus::Incoming
                                | ReactionStatus::OutgoingDelivered
                                | ReactionStatus::OutgoingFailed
                        ),
                        reaction.status == ReactionStatus::OutgoingSent,
                        false,
                        false,
                    );
                    match action {
                        HydrationAction::DeleteOnly => {
                            self.store.delete_pending_send(row.id)?;
                        }
                        HydrationAction::FailInterrupted | HydrationAction::RehydrateActive => {
                            self.store.delete_pending_send(row.id)?;
                            if reaction.status != ReactionStatus::OutgoingSent
                                && !self.store.has_pending_reaction_send(reaction_id)?
                                && let Some(update) = self.store.update_reaction_status(
                                    reaction_id,
                                    ReactionStatus::OutgoingFailed,
                                )?
                                && update.updated
                            {
                                mutated = true;
                                fx.push(EngineEffect::Push(
                                    crate::types::PushEvent::ReactionStatusResolved {
                                        radio_id,
                                        reaction_id,
                                        message_id: update.message_id,
                                        status: ReactionStatus::OutgoingFailed,
                                        summary: update.summary,
                                        contact_id: destination.contact_id(),
                                        channel_id: destination.channel_id(),
                                    },
                                ));
                            }
                        }
                        HydrationAction::ResetAndRequeue => {
                            let _ = self
                                .store
                                .reset_untransmitted_pending_send_attempt(row.id)?;
                            queued_rows.push(row);
                        }
                        HydrationAction::Requeue => queued_rows.push(row),
                    }
                }
                PendingSendTarget::RoomPostSend { room_message_id } => {
                    let Some(room_msg) = self.store.fetch_room_message(room_message_id)? else {
                        self.store.delete_pending_send(row.id)?;
                        continue;
                    };
                    let action = classify_pending_send_hydration(
                        &row,
                        room_msg.status.is_failed()
                            || matches!(room_msg.status, RoomMessageStatus::Received)
                            || (room_msg.status.is_sent() && room_msg.ack_code.is_some()),
                        room_msg.status.is_sent(),
                        true,
                        false,
                    );
                    match action {
                        HydrationAction::DeleteOnly => {
                            self.store.delete_pending_send(row.id)?;
                        }
                        HydrationAction::RehydrateActive => {
                            if let Some(active) = self
                                .rehydrate_room_waiting_for_ack(radio_id, &row, &room_msg, clock)?
                            {
                                rehydrated_active_dms.push(active);
                            } else {
                                self.store.delete_pending_send(row.id)?;
                                self.fail_hydrated_room_post(&room_msg, fx)?;
                            }
                        }
                        HydrationAction::FailInterrupted => {
                            self.store.delete_pending_send(row.id)?;
                            let ack_codes = decode_persisted_ack_codes(row.ack_codes.as_deref());
                            if !ack_codes.is_empty() {
                                rehydrated_recent_acks.push(RecentTimedOutAck {
                                    ack_codes,
                                    target: RecentAckTarget::Room {
                                        message_id: room_message_id,
                                        room_membership_id: room_msg.room_membership_id,
                                        submitted_mono: clock.monotonic,
                                    },
                                });
                            }
                            self.fail_hydrated_room_post(&room_msg, fx)?;
                        }
                        HydrationAction::ResetAndRequeue | HydrationAction::Requeue => {
                            if action == HydrationAction::ResetAndRequeue {
                                let _ = self
                                    .store
                                    .reset_untransmitted_pending_send_attempt(row.id)?;
                            }
                            queued_room_posts.push(crate::send_queue::QueuedRoomSend {
                                pending_send_id: Some(row.id),
                                room_membership_id: room_msg.room_membership_id,
                                message_id: room_message_id,
                                text: room_msg.text,
                                wire_timestamp: room_msg.timestamp,
                                wire_attempt_offset: 0,
                                is_retry: false,
                            });
                        }
                    }
                }
            }
        }
        if mutated {
            fx.push(EngineEffect::Dirty(DirtyScopes::MESSAGES));
        }

        if let Some(session) = self.session_mut() {
            session.send_queue.clear_for_hydration();
            for dm in rehydrated_active_dms {
                session.send_queue.active_dms.insert(dm.message_id, dm);
            }
            for recent in rehydrated_recent_acks {
                session.send_queue.record_recent_timed_out_ack(recent);
            }
            for row in &queued_rows {
                session.send_queue.push_pending_send_row(row);
            }
            for post in queued_room_posts {
                session.send_queue.room_queue.push_back(post);
            }
        }
        Ok(())
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum HydrationAction {
    DeleteOnly,
    RehydrateActive,
    FailInterrupted,
    ResetAndRequeue,
    Requeue,
}

fn classify_pending_send_hydration(
    row: &PendingSendDto,
    is_terminal: bool,
    is_sent: bool,
    supports_ack_rehydration: bool,
    keep_sent_if_resend: bool,
) -> HydrationAction {
    if is_terminal {
        return HydrationAction::DeleteOnly;
    }
    if supports_ack_rehydration
        && (row.ack_deadline_ms.is_some() || (!row.is_transmitted && row.next_wire_attempt > 0))
    {
        return HydrationAction::RehydrateActive;
    }
    if was_interrupted_in_flight(row) {
        return HydrationAction::FailInterrupted;
    }
    if is_sent && !(keep_sent_if_resend && row.is_resend) {
        return HydrationAction::DeleteOnly;
    }
    if row.attempt_count.unwrap_or(0) > 0 {
        HydrationAction::ResetAndRequeue
    } else {
        HydrationAction::Requeue
    }
}

fn decode_persisted_ack_codes(raw: Option<&[Vec<u8>]>) -> Vec<[u8; 4]> {
    raw.unwrap_or(&[])
        .iter()
        .filter_map(|b| <[u8; 4]>::try_from(b.as_slice()).ok())
        .filter(|c| *c != [0; 4])
        .collect()
}

fn hydrated_ack_deadline_mono(row: &PendingSendDto, clock: EngineClock) -> MonotonicMillis {
    let Some(deadline_ms) = row.ack_deadline_ms else {
        return clock.monotonic;
    };
    let now_unix_ms = unix_secs_to_ms(clock.unix.0);
    let raw_remaining = deadline_ms.saturating_sub(now_unix_ms);
    let remaining_ms = if raw_remaining <= 0 {
        0u64
    } else {
        let max_span = row
            .ack_sent_at_ms
            .map(|sent| deadline_ms.saturating_sub(sent).max(0))
            .unwrap_or(raw_remaining);
        u64::try_from(raw_remaining.min(max_span)).unwrap_or(0)
    };
    MonotonicMillis(clock.monotonic.0.saturating_add(remaining_ms))
}

fn was_interrupted_in_flight(row: &PendingSendDto) -> bool {
    row.is_transmitted
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use crate::send_channel::{ActiveChannelSend, ChannelPayload};
    use crate::send_queue::QueuedChannelItem;
    use crate::types::{
        ConnectionPhase, EngineInput, PrivateKeyBytes, PushEvent, TransportDirective, WriteOutcome,
    };
    use mc1_codecs::{MonotonicMillis, UnixSeconds};
    use mc1_store::codec::uuid_v4::UuidBytes;
    use mc1_store::db::{SqliteStore, StoragePaths};
    use mc1_store::store::rooms::ROOM_PERMISSION_READ_WRITE;
    use meshcore::{
        CommandCode, ContactFlags, ContactType, MeshContact, MeshPath, ResponseCode, encode_command,
    };
    use std::sync::Arc;

    pub(crate) fn clk(ms: u64) -> EngineClock {
        EngineClock {
            monotonic: MonotonicMillis(ms),
            unix: UnixSeconds(1_700_000_000 + (ms / 1_000) as u32),
        }
    }

    fn pk(seed: u8) -> [u8; 32] {
        let mut b = [seed; 32];
        b[0] = seed;
        b[1] = seed.wrapping_add(1);
        b
    }

    fn uid(seed: u8) -> UuidBytes {
        [seed; 16]
    }

    pub(crate) fn send_frames(
        fx: &[EngineEffect],
    ) -> Vec<(LinkGeneration, crate::WriteId, Vec<u8>)> {
        fx.iter()
            .filter_map(|e| match e {
                EngineEffect::Transport(TransportDirective::SendFrame {
                    generation,
                    write_id,
                    bytes,
                }) => Some((*generation, *write_id, bytes.as_slice().to_vec())),
                _ => None,
            })
            .collect()
    }

    fn self_info_frame(public_key: [u8; 32], name: &str) -> Vec<u8> {
        self_info_frame_with_other_params(public_key, name, [0u8; 4])
    }

    fn self_info_frame_with_other_params(
        public_key: [u8; 32],
        name: &str,
        other_params: [u8; 4],
    ) -> Vec<u8> {
        let mut f = vec![ResponseCode::SelfInfo.as_byte(), 1, 20, 22];
        f.extend_from_slice(&public_key);
        f.extend_from_slice(&[0u8; 8]);
        f.extend_from_slice(&other_params);
        f.extend_from_slice(&910_525u32.to_le_bytes());
        f.extend_from_slice(&62_500u32.to_le_bytes());
        f.extend_from_slice(&[11, 5]);
        f.extend_from_slice(name.as_bytes());
        f
    }

    fn device_info_frame(fw: u8, max_channels: u8) -> Vec<u8> {
        let mut dev = vec![
            ResponseCode::DeviceInfo.as_byte(),
            fw,
            50,
            max_channels,
            0,
            0,
            0,
            0,
        ];
        dev.extend_from_slice(b"2026        ");
        dev.extend_from_slice(b"Test                                    ");
        dev.extend_from_slice(b"v1.19.0             ");
        dev
    }

    fn channel_info_frame(index: u8, name: &str, secret: [u8; 16]) -> Vec<u8> {
        let mut f = vec![ResponseCode::ChannelInfo.as_byte(), index];
        let mut name_buf = [0u8; 32];
        let bytes = name.as_bytes();
        name_buf[..bytes.len()].copy_from_slice(bytes);
        f.extend_from_slice(&name_buf);
        f.extend_from_slice(&secret);
        f
    }

    fn sent_frame(is_flood: u8, ack: [u8; 4], est_timeout_ms: u32) -> Vec<u8> {
        let mut f = vec![ResponseCode::MessageSent.as_byte(), is_flood];
        f.extend_from_slice(&ack);
        f.extend_from_slice(&est_timeout_ms.to_le_bytes());
        f
    }

    pub(crate) fn ack_writes(e: &mut AppEngine, fx: &[EngineEffect], ms: u64) {
        for (generation, write_id, _) in send_frames(fx) {
            let _ = e.step(
                EngineInput::WriteCompleted {
                    generation,
                    write_id,
                    outcome: WriteOutcome::Acked,
                },
                clk(ms),
            );
        }
    }

    pub(crate) fn rx(
        e: &mut AppEngine,
        g: LinkGeneration,
        bytes: Vec<u8>,
        ms: u64,
    ) -> Vec<EngineEffect> {
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes,
            },
            clk(ms),
        )
        .unwrap()
    }

    fn drive_until_ready(
        e: &mut AppEngine,
        g: LinkGeneration,
        initial: Vec<EngineEffect>,
        flood_scope_disabled: bool,
        start_ms: u64,
    ) -> u64 {
        let mut pending: VecDeque<_> = send_frames(&initial).into();
        let mut ms = start_ms;
        while e
            .active()
            .is_some_and(|a| a.phase() != ConnectionPhase::Ready)
        {
            let (_, _, bytes) = pending.pop_front().expect("sync stalled");
            let cmd = CommandCode::from_byte(bytes[0]).unwrap();
            let replies = match cmd {
                CommandCode::SetFloodScope if flood_scope_disabled => {
                    vec![vec![ResponseCode::Disabled.as_byte()]]
                }
                CommandCode::GetTime => {
                    let mut f = vec![ResponseCode::CurrentTime.as_byte()];
                    f.extend_from_slice(&1_700_000_000u32.to_le_bytes());
                    vec![f]
                }
                CommandCode::GetAutoAddConfig => {
                    vec![vec![ResponseCode::AutoAddConfig.as_byte(), 0, 0]]
                }
                CommandCode::GetContacts => {
                    vec![vec![ResponseCode::ContactStart.as_byte(), 0, 0, 0, 0], {
                        let mut f = vec![ResponseCode::ContactEnd.as_byte()];
                        f.extend_from_slice(&1_700_000_000u32.to_le_bytes());
                        f
                    }]
                }
                CommandCode::GetChannel => vec![channel_info_frame(0, "Public", [0x11; 16])],
                CommandCode::ExportPrivateKey => vec![vec![ResponseCode::Disabled.as_byte()]],
                CommandCode::GetMessage => vec![vec![ResponseCode::NoMoreMessages.as_byte()]],
                _ => vec![vec![ResponseCode::Ok.as_byte()]],
            };
            for r in replies {
                ms += 10;
                let fx = rx(e, g, r, ms);
                ack_writes(e, &fx, ms + 1);
                pending.extend(send_frames(&fx));
            }
        }
        ms
    }

    fn ready_engine(
        self_pk: [u8; 32],
        flood_scope_disabled: bool,
    ) -> (
        tempfile::TempDir,
        Arc<SqliteStore>,
        AppEngine,
        LinkGeneration,
        RadioId,
    ) {
        ready_engine_with_other_params(self_pk, [0u8; 4], flood_scope_disabled)
    }

    pub(crate) fn ready_engine_with_other_params(
        self_pk: [u8; 32],
        other_params: [u8; 4],
        flood_scope_disabled: bool,
    ) -> (
        tempfile::TempDir,
        Arc<SqliteStore>,
        AppEngine,
        LinkGeneration,
        RadioId,
    ) {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
        let mut e = AppEngine::new(Arc::clone(&store));
        let fx0 = e
            .step(
                EngineInput::TransportConnected {
                    endpoint: Some(RadioEndpoint::Bluetooth {
                        address: mc1_store::backup::dto::BluetoothAddress::CoreBluetoothUuid(
                            [1; 16],
                        ),
                        display_name: None,
                    }),
                    utc_offset_secs: None,
                },
                clk(0),
            )
            .unwrap();
        let g = send_frames(&fx0)[0].0;
        ack_writes(&mut e, &fx0, 1);
        let fx_dev = rx(&mut e, g, device_info_frame(14, 1), 10);
        ack_writes(&mut e, &fx_dev, 11);
        let fx_si = rx(
            &mut e,
            g,
            self_info_frame_with_other_params(self_pk, "Radio", other_params),
            20,
        );
        ack_writes(&mut e, &fx_si, 21);
        let _ = drive_until_ready(&mut e, g, fx_si, flood_scope_disabled, 30);
        let rid = e.active().unwrap().radio_id().unwrap();
        (dir, store, e, g, rid)
    }

    fn save_contact(
        store: &SqliteStore,
        rid: RadioId,
        peer_pk: [u8; 32],
        kind: ContactType,
    ) -> UuidBytes {
        let contact = MeshContact {
            public_key: peer_pk,
            contact_type: kind,
            flags: ContactFlags(0),
            out_path: MeshPath::flood(),
            advertised_name: "Peer".into(),
            last_advertisement_secs: 100,
            latitude_e6: 0,
            longitude_e6: 0,
            last_modified_secs: 100,
        };
        store.save_contact_from_frame(rid.0, &contact).unwrap();
        store
            .fetch_contact_without_avatar_by_public_key(rid.0, &peer_pk)
            .unwrap()
            .unwrap()
            .id
    }

    #[test]
    fn handshake_flood_scope_disabled_allows_dm_and_unscoped_channel_tx() {
        let (_dir, store, mut e, g, rid) = ready_engine(pk(0x11), true);
        let peer_id = save_contact(&store, rid, pk(0x22), ContactType::Chat);

        let dm_id = uid(0x31);
        let fx_dm = e
            .step(
                EngineInput::EnqueueDirectMessage {
                    message_id: dm_id,
                    contact_id: peer_id,
                    text: "hello-dm".into(),
                    text_type: 0,
                    reply_to_id: None,
                    is_resend: false,
                    is_single_attempt: false,
                },
                clk(2_000),
            )
            .unwrap();
        let dm_tx = send_frames(&fx_dm);
        assert_eq!(dm_tx.len(), 1);
        assert_eq!(dm_tx[0].2[0], CommandCode::SendMessage.as_byte());
        ack_writes(&mut e, &fx_dm, 2_001);
        let _ = rx(&mut e, g, sent_frame(0, [1, 2, 3, 4], 500), 2_005);
        assert_eq!(
            store.fetch_message(dm_id).unwrap().unwrap().status,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Sent)
        );

        let ch_id = uid(0x32);
        let public_channel_id = store.fetch_channel_by_index(rid.0, 0).unwrap().unwrap().id;
        let fx_ch = e
            .step(
                EngineInput::EnqueueChannelMessage {
                    message_id: ch_id,
                    channel_id: public_channel_id,
                    text: "hello-channel".into(),
                    text_type: 0,
                    is_resend: false,
                    force_group_text: false,
                },
                clk(2_100),
            )
            .unwrap();
        let ch_tx = send_frames(&fx_ch);
        assert_eq!(ch_tx.len(), 1);
        assert_eq!(ch_tx[0].2[0], CommandCode::SendChannelMessage.as_byte());
        ack_writes(&mut e, &fx_ch, 2_101);
        let _ = rx(&mut e, g, vec![ResponseCode::Ok.as_byte()], 2_105);
        assert_eq!(
            store.fetch_message(ch_id).unwrap().unwrap().status,
            MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent)
        );
    }

    #[test]
    fn switchover_isolates_live_discovery_re_enables_path_updates_and_gates_enqueues() {
        let (_dir, store, mut e, g, rid1) = ready_engine(pk(0x11), false);
        let peer_bg = pk(0x41);
        let peer_path = pk(0x42);
        let peer_sw = pk(0x43);
        let c1 = save_contact(&store, rid1, pk(0x44), ContactType::Chat);

        let mut adv_pkt = vec![ResponseCode::Advertisement.as_byte()];
        adv_pkt.extend_from_slice(&peer_path);
        let _ = rx(&mut e, g, adv_pkt, 900);
        assert!(
            e.session()
                .unwrap()
                .live_discovery
                .next_deadline(true, true)
                .is_some()
        );

        let _ = e
            .step(EngineInput::AppDidEnterBackground, clk(1_000))
            .unwrap();
        let new_advert = |p: [u8; 32], name: &str| {
            let mut f = vec![ResponseCode::NewAdvertisement.as_byte()];
            let raw = encode_command(&Command::UpdateContact(MeshContact {
                public_key: p,
                contact_type: ContactType::Chat,
                flags: ContactFlags(0),
                out_path: MeshPath::flood(),
                advertised_name: name.into(),
                last_advertisement_secs: 100,
                latitude_e6: 0,
                longitude_e6: 0,
                last_modified_secs: 100,
            }))
            .unwrap()
            .0;
            f.extend_from_slice(&raw[1..]);
            f
        };
        let _ = rx(&mut e, g, new_advert(peer_bg, "BgPeer"), 1_100);
        assert_eq!(store.fetch_discovered_nodes(rid1.0).unwrap().len(), 1);

        let new_priv = [0x5Au8; 64];
        let mut scalar = [0u8; 32];
        scalar.copy_from_slice(&new_priv[..32]);
        let new_pk = curve25519_dalek::edwards::EdwardsPoint::mul_base_clamped(scalar)
            .compress()
            .to_bytes();
        let mut ghost = store.fetch_device_by_radio_id(rid1.0).unwrap().unwrap();
        ghost.radio_id = uid(0x99);
        ghost.public_key = new_pk.to_vec();
        ghost.node_name = "Ghost".into();
        ghost.endpoints.clear();
        ghost.pairing_state = mc1_store::backup::dto::PairingState::Ghost;
        store.save_device(&ghost).unwrap();
        let ghost_rid = RadioId(ghost.radio_id);
        assert_ne!(ghost_rid, rid1);
        let fx_sw = e
            .step(
                EngineInput::ImportIdentityKey {
                    private_key: PrivateKeyBytes(new_priv),
                },
                clk(2_000),
            )
            .unwrap();
        ack_writes(&mut e, &fx_sw, 2_001);

        let fx_drop = rx(&mut e, g, new_advert(peer_sw, "StaleSw"), 2_050);
        assert!(send_frames(&fx_drop).is_empty());
        let mut path_pkt = vec![ResponseCode::PathUpdate.as_byte()];
        path_pkt.extend_from_slice(&peer_path);
        let fx_drop_path = rx(&mut e, g, path_pkt.clone(), 2_055);
        assert!(send_frames(&fx_drop_path).is_empty());
        assert_eq!(store.fetch_discovered_nodes(rid1.0).unwrap().len(), 1);
        assert!(matches!(
            e.step(
                EngineInput::EnqueueDirectMessage {
                    message_id: uid(0x51),
                    contact_id: c1,
                    text: "blocked".into(),
                    text_type: 0,
                    reply_to_id: None,
                    is_resend: false,
                    is_single_attempt: false,
                },
                clk(2_060),
            ),
            Err(crate::StepError {
                error: AppEngineError::NotConnected,
                ..
            })
        ));
        let public_channel_id = store.fetch_channel_by_index(rid1.0, 0).unwrap().unwrap().id;
        assert!(matches!(
            e.step(
                EngineInput::EnqueueChannelMessage {
                    message_id: uid(0x52),
                    channel_id: public_channel_id,
                    text: "blocked-ch".into(),
                    text_type: 0,
                    is_resend: false,
                    force_group_text: false,
                },
                clk(2_070),
            ),
            Err(crate::StepError {
                error: AppEngineError::NotConnected,
                ..
            })
        ));

        let fx_flush = rx(
            &mut e,
            g,
            vec![ResponseCode::NoMoreMessages.as_byte()],
            2_090,
        );
        ack_writes(&mut e, &fx_flush, 2_091);
        let fx_ok = rx(&mut e, g, vec![ResponseCode::Ok.as_byte()], 2_100);
        ack_writes(&mut e, &fx_ok, 2_101);
        let fx_si2 = rx(&mut e, g, self_info_frame(new_pk, "NewName"), 2_110);
        ack_writes(&mut e, &fx_si2, 2_111);
        let ms = drive_until_ready(&mut e, g, fx_si2, false, 2_130);

        let rid2 = e.active().unwrap().radio_id().unwrap();
        assert_ne!(rid1, rid2);
        assert!(store.fetch_discovered_nodes(rid2.0).unwrap().is_empty());
        assert!(
            e.session()
                .unwrap()
                .live_discovery
                .next_deadline(true, true)
                .is_none()
        );
        assert_eq!(e.session().unwrap().node_name(), "NewName");

        let fx_path2 = rx(&mut e, g, path_pkt, ms + 50);
        assert!(
            send_frames(&fx_path2)
                .iter()
                .any(|(_, _, b)| b[0] == CommandCode::GetContactByKey.as_byte())
        );

        let _ = rx(&mut e, g, self_info_frame(new_pk, "Renamed"), ms + 80);
        assert_eq!(e.session().unwrap().node_name(), "Renamed");

        e.session_mut().unwrap().erase_in_progress = true;
        let rx_log_pkt = vec![
            ResponseCode::LogData.as_byte(),
            20,
            (-70i8) as u8,
            0x15,
            0x00,
            0x01,
            0x02,
            0x03,
        ];
        let fx_rx = rx(&mut e, g, rx_log_pkt, ms + 100);
        assert!(
            !fx_rx
                .iter()
                .any(|ev| matches!(ev, EngineEffect::Push(PushEvent::RxLogEntryRecorded { .. })))
        );
    }

    #[test]
    fn channel_send_permanent_wire_error_fails_terminally_without_parking() {
        let (_dir, store, mut e, g, rid) = ready_engine(pk(0x11), false);
        let bad_mid = uid(0x61);
        let good_mid = uid(0x62);
        let bad_ps = uid(0x63);
        let good_ps = uid(0x64);
        let public_channel_id = store.fetch_channel_by_index(rid.0, 0).unwrap().unwrap().id;
        for (mid, ps, text) in [(bad_mid, bad_ps, "bad"), (good_mid, good_ps, "after-bad")] {
            let mut msg = crate::send_queue::outgoing_message_dto(
                mid,
                rid,
                text.into(),
                100,
                MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Pending),
            );
            msg.channel_id = Some(public_channel_id);
            store.save_message(&msg).unwrap();
            store
                .insert_pending_send_assigning_sequence(&mc1_store::store::PendingSendDto {
                    id: ps,
                    radio_id: rid.0,
                    target: PendingSendTarget::TextSend {
                        message_id: mid,
                        destination: mc1_store::store::PendingSendDestination::Channel(
                            public_channel_id,
                        ),
                    },
                    is_resend: false,
                    is_single_attempt: false,
                    is_transmitted: false,
                    message_text: String::new(),
                    message_timestamp: 0,
                    local_node_name: Some("Radio".into()),
                    sequence: 0,
                    enqueued_at_ms: 100_000,
                    attempt_count: Some(0),
                    next_wire_attempt: 0,
                    ack_codes: None,
                    ack_sent_at_ms: None,
                    ack_deadline_ms: None,
                })
                .unwrap();
        }
        e.session_mut()
            .unwrap()
            .send_queue
            .channel_queue
            .push_back(QueuedChannelItem {
                pending_send_id: good_ps,
                kind: crate::send_queue::ChannelItemKind::Message {
                    message_id: good_mid,
                },
                channel_id: public_channel_id,
                local_node_name: Some("Radio".into()),
                is_resend: false,
                refresh_mco_nonce: false,
            });
        let ch = ActiveChannelSend {
            item: QueuedChannelItem {
                pending_send_id: bad_ps,
                kind: crate::send_queue::ChannelItemKind::Message {
                    message_id: bad_mid,
                },
                channel_id: public_channel_id,
                local_node_name: Some("Radio".into()),
                is_resend: false,
                refresh_mco_nonce: false,
            },
            slot_index: 0,
            payload: ChannelPayload::Datagram {
                data_type: 1,
                payload: vec![0xAA; 300],
            },
            timestamp_updated: false,
            flood_scope: None,
            pool_backoff_retries: 0,
            pool_backoff_deadline: None,
            handle: None,
            transmitted: false,
        };
        let mut fx = Vec::new();
        e.with_sq(clk(2_000), &mut fx, |this, cx| {
            this.submit_channel_send(ch, cx)
        })
        .unwrap();
        assert_eq!(
            store.fetch_message(bad_mid).unwrap().unwrap().status,
            MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Failed)
        );
        let sent = send_frames(&fx);
        assert_eq!(sent.len(), 1);
        assert_eq!(sent[0].2[0], CommandCode::SendChannelMessage.as_byte());
        ack_writes(&mut e, &fx, 2_001);
        let _ = rx(&mut e, g, vec![ResponseCode::Ok.as_byte()], 2_005);
        assert_eq!(
            store.fetch_message(good_mid).unwrap().unwrap().status,
            MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent)
        );
    }

    #[test]
    fn flood_started_room_post_avoids_double_flood_and_keeps_direct_retries() {
        let (_dir, store, mut e, g, rid) = ready_engine(pk(0x11), false);
        let room_pk = pk(0x77);
        let _ = save_contact(&store, rid, room_pk, ContactType::Room);
        let membership = store
            .reuse_or_create_room_membership(&mc1_store::store::rooms::RoomMembershipPresentation {
                radio_id: rid.0,
                public_key: room_pk.to_vec(),
                name: "Room".into(),
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        let mid = membership.id;
        store
            .update_room_membership_login(mid, ROOM_PERMISSION_READ_WRITE, Some(1_700_000_000_000))
            .unwrap();
        e.mark_room_membership_connected(rid, mid);

        let m_fail = uid(0x81);
        let fx_a0 = e
            .step(
                EngineInput::SendRoomMessage {
                    op_id: crate::RemoteOpId(1),
                    room_membership_id: mid,
                    message_id: m_fail,
                    text: "flood-fail".into(),
                },
                clk(3_000),
            )
            .unwrap();
        assert_eq!(
            send_frames(&fx_a0)[0].2[0],
            CommandCode::SendMessage.as_byte()
        );
        ack_writes(&mut e, &fx_a0, 3_003);
        let _ = rx(&mut e, g, sent_frame(1, [0xA1; 4], 400), 3_005);
        let dl = e.next_deadline().unwrap();
        let fx_repair = e.step(EngineInput::Tick, clk(dl.0 + 1)).unwrap();
        assert_eq!(
            send_frames(&fx_repair)[0].2[0],
            CommandCode::SendStatusRequest.as_byte()
        );
        ack_writes(&mut e, &fx_repair, dl.0 + 2);
        let _ = rx(&mut e, g, sent_frame(1, [0xA2; 4], 400), dl.0 + 5);
        let dl2 = e.next_deadline().unwrap();
        let fx_repair_retry = e.step(EngineInput::Tick, clk(dl2.0 + 1)).unwrap();
        assert_eq!(
            send_frames(&fx_repair_retry)[0].2[0],
            CommandCode::SendStatusRequest.as_byte()
        );
        ack_writes(&mut e, &fx_repair_retry, dl2.0 + 2);
        let _ = rx(&mut e, g, sent_frame(1, [0xA3; 4], 400), dl2.0 + 5);
        let dl3 = e.next_deadline().unwrap();
        let fx_timeout = e.step(EngineInput::Tick, clk(dl3.0 + 1)).unwrap();
        assert!(
            send_frames(&fx_timeout).is_empty(),
            "flood-started room post must not send a second flood after failed RequestStatus"
        );
        assert_eq!(
            store.fetch_room_message(m_fail).unwrap().unwrap().status,
            RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Failed)
        );

        let m_ok = uid(0x82);
        let mut t = dl3.0 + 1_000;
        let fx_b0 = e
            .step(
                EngineInput::SendRoomMessage {
                    op_id: crate::RemoteOpId(2),
                    room_membership_id: mid,
                    message_id: m_ok,
                    text: "flood-then-direct".into(),
                },
                clk(t),
            )
            .unwrap();
        assert_eq!(
            send_frames(&fx_b0)[0].2[0],
            CommandCode::SendMessage.as_byte()
        );
        ack_writes(&mut e, &fx_b0, t + 1);
        let _ = rx(&mut e, g, sent_frame(1, [0xB0; 4], 400), t + 5);

        let dl = e.next_deadline().unwrap();
        t = dl.0 + 1;
        let fx_req = e.step(EngineInput::Tick, clk(t)).unwrap();
        assert_eq!(
            send_frames(&fx_req)[0].2[0],
            CommandCode::SendStatusRequest.as_byte()
        );
        ack_writes(&mut e, &fx_req, t + 1);
        let _ = rx(&mut e, g, sent_frame(1, [0xB1; 4], 400), t + 5);
        let mut status_frame = vec![ResponseCode::StatusResponse.as_byte(), 0];
        status_frame.extend_from_slice(&room_pk[..6]);
        status_frame.extend_from_slice(&[0u8; 60]);
        let fx_st = rx(&mut e, g, status_frame, t + 10);
        assert_eq!(
            send_frames(&fx_st)[0].2[0],
            CommandCode::SendMessage.as_byte()
        );
        ack_writes(&mut e, &fx_st, t + 11);
        let _ = rx(&mut e, g, sent_frame(0, [0xC1; 4], 400), t + 15);

        for attempt_tag in [0xC2u8, 0xC3, 0xC4] {
            let dl = e.next_deadline().unwrap();
            t = dl.0 + 1;
            let fx_retry = e.step(EngineInput::Tick, clk(t)).unwrap();
            let frames = send_frames(&fx_retry);
            assert_eq!(frames.len(), 1);
            assert_eq!(frames[0].2[0], CommandCode::SendMessage.as_byte());
            ack_writes(&mut e, &fx_retry, t + 1);
            let _ = rx(&mut e, g, sent_frame(0, [attempt_tag; 4], 400), t + 5);
        }

        let mut ack_pkt = vec![ResponseCode::Ack.as_byte()];
        ack_pkt.extend_from_slice(&[0xC4; 4]);
        ack_pkt.extend_from_slice(&120u32.to_le_bytes());
        let _ = rx(&mut e, g, ack_pkt, t + 20);
        let ok_room = store.fetch_room_message(m_ok).unwrap().unwrap();
        assert_eq!(
            ok_room.status,
            RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent)
        );
        assert_eq!(ok_room.ack_code, Some(u32::from_le_bytes([0xC4; 4])));
    }

    type TestChannelSlot<'a> = (u8, Option<(&'a str, [u8; 16])>);

    fn reconnect_ready(
        e: &mut AppEngine,
        self_pk: [u8; 32],
        contacts: &[MeshContact],
        channels: &[TestChannelSlot<'_>],
        start_ms: u64,
    ) -> (LinkGeneration, u64, Vec<EngineEffect>) {
        let fx0 = e
            .step(
                EngineInput::TransportConnected {
                    endpoint: Some(RadioEndpoint::Bluetooth {
                        address: mc1_store::backup::dto::BluetoothAddress::CoreBluetoothUuid(
                            [1; 16],
                        ),
                        display_name: None,
                    }),
                    utc_offset_secs: None,
                },
                clk(start_ms),
            )
            .unwrap();
        let g = send_frames(&fx0)[0].0;
        ack_writes(e, &fx0, start_ms + 1);
        let max_ch = u8::try_from(channels.len()).unwrap();
        let fx_dev = rx(e, g, device_info_frame(14, max_ch), start_ms + 10);
        ack_writes(e, &fx_dev, start_ms + 11);
        let fx_si = rx(e, g, self_info_frame(self_pk, "Radio"), start_ms + 20);
        ack_writes(e, &fx_si, start_ms + 21);
        let mut pending: VecDeque<_> = send_frames(&fx_si).into();
        let mut all_fx = fx_si;
        let mut ms = start_ms + 30;
        while e
            .active()
            .is_some_and(|a| a.phase() != ConnectionPhase::Ready)
        {
            let (_, _, bytes) = pending.pop_front().expect("reconnect sync stalled");
            let cmd = CommandCode::from_byte(bytes[0]).unwrap();
            let replies = match cmd {
                CommandCode::GetTime => {
                    let mut f = vec![ResponseCode::CurrentTime.as_byte()];
                    f.extend_from_slice(&clk(ms).unix.0.to_le_bytes());
                    vec![f]
                }
                CommandCode::GetAutoAddConfig => {
                    vec![vec![ResponseCode::AutoAddConfig.as_byte(), 0, 0]]
                }
                CommandCode::GetContacts => {
                    let mut out = Vec::new();
                    let mut start = vec![ResponseCode::ContactStart.as_byte()];
                    start.extend_from_slice(&(contacts.len() as u32).to_le_bytes());
                    out.push(start);
                    for c in contacts {
                        let raw = encode_command(&Command::UpdateContact(c.clone()))
                            .unwrap()
                            .0;
                        let mut frame = vec![ResponseCode::Contact.as_byte()];
                        frame.extend_from_slice(&raw[1..]);
                        out.push(frame);
                    }
                    let max_mod = contacts
                        .iter()
                        .map(|c| c.last_modified_secs)
                        .max()
                        .unwrap_or(1_700_000_000);
                    let mut end = vec![ResponseCode::ContactEnd.as_byte()];
                    end.extend_from_slice(&max_mod.to_le_bytes());
                    out.push(end);
                    out
                }
                CommandCode::GetChannel => {
                    let idx = bytes[1];
                    match channels
                        .iter()
                        .find(|(i, _)| *i == idx)
                        .and_then(|(_, c)| *c)
                    {
                        Some((name, secret)) => vec![channel_info_frame(idx, name, secret)],
                        None => vec![vec![
                            ResponseCode::Error.as_byte(),
                            meshcore::ErrorCode::NotFound.as_byte(),
                        ]],
                    }
                }
                CommandCode::ExportPrivateKey => vec![vec![ResponseCode::Disabled.as_byte()]],
                CommandCode::GetMessage => vec![vec![ResponseCode::NoMoreMessages.as_byte()]],
                _ => vec![vec![ResponseCode::Ok.as_byte()]],
            };
            for r in replies {
                ms += 10;
                let fx = rx(e, g, r, ms);
                ack_writes(e, &fx, ms + 1);
                pending.extend(send_frames(&fx));
                all_fx.extend(fx);
            }
        }
        (g, ms, all_fx)
    }

    fn ack_frame(code: [u8; 4], rtt_ms: u32) -> Vec<u8> {
        let mut f = vec![ResponseCode::Ack.as_byte()];
        f.extend_from_slice(&code);
        f.extend_from_slice(&rtt_ms.to_le_bytes());
        f
    }

    fn contact_resp_frame(c: &MeshContact) -> Vec<u8> {
        let raw = encode_command(&Command::UpdateContact(c.clone()))
            .unwrap()
            .0;
        let mut frame = vec![ResponseCode::Contact.as_byte()];
        frame.extend_from_slice(&raw[1..]);
        frame
    }

    #[test]
    fn untransmitted_local_queue_dm_survives_flap_while_transmitted_fails() {
        let self_pk = pk(0x12);
        let (_dir, store, mut e, g1, rid) = ready_engine(self_pk, false);
        let alice_pk = pk(0x21);
        let alice = MeshContact {
            public_key: alice_pk,
            contact_type: ContactType::Chat,
            flags: ContactFlags(0),
            out_path: MeshPath::direct(1, vec![0xAA]).unwrap(),
            advertised_name: "Alice".into(),
            last_advertisement_secs: 100,
            latitude_e6: 0,
            longitude_e6: 0,
            last_modified_secs: 100,
        };
        let (alice_id, _) = store.save_contact_from_frame(rid.0, &alice).unwrap();

        let dm1 = uid(0xA1);
        let fx1 = e
            .step(
                EngineInput::EnqueueDirectMessage {
                    message_id: dm1,
                    contact_id: alice_id,
                    text: "dispatched-first".into(),
                    text_type: 0,
                    reply_to_id: None,
                    is_resend: false,
                    is_single_attempt: false,
                },
                clk(2_000),
            )
            .unwrap();
        assert_eq!(send_frames(&fx1).len(), 1);
        ack_writes(&mut e, &fx1, 2_001);

        let dm2 = uid(0xA2);
        let fx2 = e
            .step(
                EngineInput::EnqueueDirectMessage {
                    message_id: dm2,
                    contact_id: alice_id,
                    text: "queued-in-local-queue".into(),
                    text_type: 0,
                    reply_to_id: None,
                    is_resend: false,
                    is_single_attempt: false,
                },
                clk(2_005),
            )
            .unwrap();
        assert!(send_frames(&fx2).is_empty());

        let row1 = &store.fetch_pending_sends_for_message(dm1).unwrap()[0];
        let row2 = &store.fetch_pending_sends_for_message(dm2).unwrap()[0];
        assert!(row1.is_transmitted);
        assert_eq!(row1.attempt_count, Some(1));
        assert!(!row2.is_transmitted);
        assert_eq!(row2.attempt_count, Some(1));

        let _ = e
            .step(
                EngineInput::TransportDisconnected {
                    generation: g1,
                    reason: LinkDropReason::ConnectionLost,
                },
                clk(2_050),
            )
            .unwrap();

        let (g2, ms, reconn_fx) = reconnect_ready(
            &mut e,
            self_pk,
            std::slice::from_ref(&alice),
            &[(0, Some(("Public", [0x11; 16])))],
            3_000,
        );
        assert_eq!(
            store.fetch_message(dm1).unwrap().unwrap().status,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Failed)
        );
        assert!(
            store
                .fetch_pending_sends_for_message(dm1)
                .unwrap()
                .is_empty()
        );
        assert!(
            send_frames(&reconn_fx)
                .iter()
                .any(|(_, _, b)| b[0] == CommandCode::SendMessage.as_byte())
        );
        let _ = rx(&mut e, g2, sent_frame(0, [0x71; 4], 400), ms + 20);
        assert_eq!(
            store.fetch_message(dm2).unwrap().unwrap().status,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Sent)
        );
        let _ = rx(&mut e, g2, ack_frame([0x71; 4], 55), ms + 40);
        assert_eq!(
            store.fetch_message(dm2).unwrap().unwrap().status,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered)
        );
        assert!(
            store
                .fetch_pending_sends_for_message(dm2)
                .unwrap()
                .is_empty()
        );
    }

    #[test]
    fn waiting_for_ack_dm_persists_across_flap_retries_flood_and_accepts_late_ack() {
        let self_pk = pk(0x13);
        let (_dir, store, mut e, g1, rid) = ready_engine(self_pk, false);
        let alice_pk = pk(0x22);
        let alice = MeshContact {
            public_key: alice_pk,
            contact_type: ContactType::Chat,
            flags: ContactFlags(0),
            out_path: MeshPath::direct(1, vec![0xBB]).unwrap(),
            advertised_name: "Alice".into(),
            last_advertisement_secs: 100,
            latitude_e6: 0,
            longitude_e6: 0,
            last_modified_secs: 100,
        };
        let (alice_id, _) = store.save_contact_from_frame(rid.0, &alice).unwrap();

        let dm1 = uid(0xB1);
        let fx1 = e
            .step(
                EngineInput::EnqueueDirectMessage {
                    message_id: dm1,
                    contact_id: alice_id,
                    text: "flap-ack".into(),
                    text_type: 0,
                    reply_to_id: None,
                    is_resend: false,
                    is_single_attempt: false,
                },
                clk(2_000),
            )
            .unwrap();
        ack_writes(&mut e, &fx1, 2_001);
        let _ = rx(&mut e, g1, sent_frame(0, [0x41; 4], 5_000), 2_010);

        let ps1 = &store.fetch_pending_sends_for_message(dm1).unwrap()[0];
        assert!(ps1.is_transmitted);
        assert_eq!(ps1.next_wire_attempt, 1);
        assert_eq!(ps1.ack_codes.as_deref(), Some(&[vec![0x41; 4]][..]));
        assert!(ps1.ack_sent_at_ms.is_some());
        assert!(ps1.ack_deadline_ms.is_some());

        let _ = e
            .step(
                EngineInput::TransportDisconnected {
                    generation: g1,
                    reason: LinkDropReason::ConnectionLost,
                },
                clk(2_200),
            )
            .unwrap();
        let (g2, ms, _) = reconnect_ready(
            &mut e,
            self_pk,
            std::slice::from_ref(&alice),
            &[(0, Some(("Public", [0x11; 16])))],
            2_500,
        );
        assert_eq!(
            store.fetch_message(dm1).unwrap().unwrap().status,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Sent)
        );
        let _ = rx(&mut e, g2, ack_frame([0x41; 4], 120), ms + 20);
        assert_eq!(
            store.fetch_message(dm1).unwrap().unwrap().status,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered)
        );
        assert!(
            store
                .fetch_pending_sends_for_message(dm1)
                .unwrap()
                .is_empty()
        );

        let dm2 = uid(0xB2);
        let mut t = ms + 500;
        let fx2 = e
            .step(
                EngineInput::EnqueueDirectMessage {
                    message_id: dm2,
                    contact_id: alice_id,
                    text: "flap-to-flood".into(),
                    text_type: 0,
                    reply_to_id: None,
                    is_resend: false,
                    is_single_attempt: false,
                },
                clk(t),
            )
            .unwrap();
        ack_writes(&mut e, &fx2, t + 1);
        let _ = rx(&mut e, g2, sent_frame(0, [0x51; 4], 400), t + 5);
        for tag in [0x52u8, 0x53, 0x54] {
            let dl = e.next_deadline().unwrap().0 + 1;
            t = dl;
            let fx_retry = e.step(EngineInput::Tick, clk(t)).unwrap();
            assert_eq!(
                send_frames(&fx_retry)[0].2[0],
                CommandCode::SendMessage.as_byte()
            );
            ack_writes(&mut e, &fx_retry, t + 1);
            let _ = rx(&mut e, g2, sent_frame(0, [tag; 4], 400), t + 5);
        }
        let ps2 = &store.fetch_pending_sends_for_message(dm2).unwrap()[0];
        assert_eq!(ps2.next_wire_attempt, 4);
        assert_eq!(ps2.ack_codes.as_ref().unwrap().len(), 4);

        let _ = e
            .step(
                EngineInput::TransportDisconnected {
                    generation: g2,
                    reason: LinkDropReason::ConnectionLost,
                },
                clk(t + 100),
            )
            .unwrap();
        let (g3, ms3, reconn3_fx) = reconnect_ready(
            &mut e,
            self_pk,
            std::slice::from_ref(&alice),
            &[(0, Some(("Public", [0x11; 16])))],
            t + 60_000,
        );
        assert!(
            send_frames(&reconn3_fx)
                .iter()
                .any(|(_, _, b)| b[0] == CommandCode::ResetPath.as_byte())
        );
        let ps2_retry = &store.fetch_pending_sends_for_message(dm2).unwrap()[0];
        assert_eq!(ps2_retry.ack_deadline_ms, None);
        assert!(!ps2_retry.is_transmitted);

        let fx_flood = rx(&mut e, g3, vec![ResponseCode::Ok.as_byte()], ms3 + 10);
        assert_eq!(
            send_frames(&fx_flood)[0].2[0],
            CommandCode::SendMessage.as_byte()
        );
        ack_writes(&mut e, &fx_flood, ms3 + 11);
        let _ = rx(&mut e, g3, sent_frame(1, [0x55; 4], 400), ms3 + 15);

        let final_dl = e.next_deadline().unwrap().0 + 1;
        let _ = e.step(EngineInput::Tick, clk(final_dl)).unwrap();
        assert_eq!(
            store.fetch_message(dm2).unwrap().unwrap().status,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Failed)
        );
        assert!(
            store
                .fetch_pending_sends_for_message(dm2)
                .unwrap()
                .is_empty()
        );

        let fx_late = rx(&mut e, g3, ack_frame([0x55; 4], 310), final_dl + 200);
        assert_eq!(
            store.fetch_message(dm2).unwrap().unwrap().status,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered)
        );
        assert!(fx_late.iter().any(|ev| matches!(
            ev,
            EngineEffect::Push(PushEvent::MessageStatusResolved {
                message_id,
                status: MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered),
                ..
            }) if *message_id == dm2
        )));

        let dm3 = uid(0xB3);
        let fx3 = e
            .step(
                EngineInput::EnqueueDirectMessage {
                    message_id: dm3,
                    contact_id: alice_id,
                    text: "intentional-disconnect".into(),
                    text_type: 0,
                    reply_to_id: None,
                    is_resend: false,
                    is_single_attempt: false,
                },
                clk(final_dl + 500),
            )
            .unwrap();
        ack_writes(&mut e, &fx3, final_dl + 501);
        let _ = rx(&mut e, g3, sent_frame(0, [0x61; 4], 5_000), final_dl + 510);
        let _ = e
            .step(
                EngineInput::DisconnectRequested {
                    fail_pending_acks: true,
                },
                clk(final_dl + 600),
            )
            .unwrap();
        assert_eq!(
            store.fetch_message(dm3).unwrap().unwrap().status,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Failed)
        );
        assert!(
            store
                .fetch_pending_sends_for_message(dm3)
                .unwrap()
                .is_empty()
        );
    }

    #[test]
    fn unverified_channel_slot_fails_queued_sends_once_channel_sync_retries_exhaust() {
        let self_pk = pk(0x14);
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
        let mut e = AppEngine::new(Arc::clone(&store));
        let (g1, ms1, _) = reconnect_ready(
            &mut e,
            self_pk,
            &[],
            &[
                (0, Some(("Public", [0x11; 16]))),
                (1, Some(("Ops", [0x22; 16]))),
            ],
            0,
        );
        let rid = e.active().unwrap().radio_id().unwrap();
        let ops_ch_id = store.fetch_channel_by_index(rid.0, 1).unwrap().unwrap().id;
        let _ = e
            .step(
                EngineInput::TransportDisconnected {
                    generation: g1,
                    reason: LinkDropReason::ConnectionLost,
                },
                clk(ms1 + 50),
            )
            .unwrap();

        let (g2, mut ms, _) = reconnect_ready(
            &mut e,
            self_pk,
            &[],
            &[(0, Some(("Public", [0x11; 16]))), (1, None)],
            ms1 + 500,
        );
        assert!(e.session().unwrap().sync.channel_sync_retry.is_some());

        let mid1 = uid(0xC1);
        let fx_q = e
            .step(
                EngineInput::EnqueueChannelMessage {
                    message_id: mid1,
                    channel_id: ops_ch_id,
                    text: "wait-for-verify".into(),
                    text_type: 0,
                    is_resend: false,
                    force_group_text: true,
                },
                clk(ms + 50),
            )
            .unwrap();
        assert!(send_frames(&fx_q).is_empty());
        assert_eq!(
            store.fetch_message(mid1).unwrap().unwrap().status,
            MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Pending)
        );

        let mut last_fx = Vec::new();
        for _ in 0..crate::types::RESYNC_MAX_RETRY_ATTEMPTS {
            let dl = e.next_deadline().expect("channel retry deadline").0;
            ms = dl;
            let fx_tick = e.step(EngineInput::Tick, clk(ms)).unwrap();
            assert_eq!(
                send_frames(&fx_tick)[0].2[0],
                CommandCode::GetChannel.as_byte()
            );
            ack_writes(&mut e, &fx_tick, ms + 1);
            ms += 10;
            last_fx = rx(
                &mut e,
                g2,
                vec![
                    ResponseCode::Error.as_byte(),
                    meshcore::ErrorCode::NotFound.as_byte(),
                ],
                ms,
            );
        }
        assert!(e.session().unwrap().sync.channel_sync_retry.is_none());
        assert_eq!(
            store.fetch_message(mid1).unwrap().unwrap().status,
            MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Failed)
        );
        assert!(
            store
                .fetch_pending_sends_for_message(mid1)
                .unwrap()
                .is_empty()
        );
        assert!(last_fx.iter().any(|ev| matches!(
            ev,
            EngineEffect::Push(PushEvent::MessageStatusResolved {
                message_id,
                status: MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Failed),
                ..
            }) if *message_id == mid1
        )));

        let mid2 = uid(0xC2);
        let fx_after = e
            .step(
                EngineInput::EnqueueChannelMessage {
                    message_id: mid2,
                    channel_id: ops_ch_id,
                    text: "after-exhaustion".into(),
                    text_type: 0,
                    is_resend: false,
                    force_group_text: true,
                },
                clk(ms + 50),
            )
            .unwrap();
        assert!(send_frames(&fx_after).is_empty());
        assert_eq!(
            store.fetch_message(mid2).unwrap().unwrap().status,
            MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Failed)
        );
        assert!(
            store
                .fetch_pending_sends_for_message(mid2)
                .unwrap()
                .is_empty()
        );
    }

    #[test]
    fn concurrent_contact_mutations_serialize_per_contact_preserving_radio_flags() {
        use crate::{ContactMutationAction, OpCompletion, RemoteOpId};

        let self_pk = pk(0x15);
        let (_dir, store, mut e, g, rid) = ready_engine(self_pk, false);
        let alice_pk = pk(0x31);
        let bob_pk = pk(0x32);
        let alice_id = save_contact(&store, rid, alice_pk, ContactType::Chat);
        let bob_id = save_contact(&store, rid, bob_pk, ContactType::Chat);
        let mut live_alice = MeshContact {
            public_key: alice_pk,
            contact_type: ContactType::Chat,
            flags: ContactFlags(0),
            out_path: MeshPath::flood(),
            advertised_name: "Alice".into(),
            last_advertisement_secs: 100,
            latitude_e6: 0,
            longitude_e6: 0,
            last_modified_secs: 100,
        };

        let fx1 = e
            .step(
                EngineInput::ContactMutation {
                    op_id: RemoteOpId(1),
                    contact_id: alice_id,
                    action: ContactMutationAction::SetFavorite { is_favorite: true },
                },
                clk(2_000),
            )
            .unwrap();
        assert_eq!(
            send_frames(&fx1)[0].2[0],
            CommandCode::GetContactByKey.as_byte()
        );
        ack_writes(&mut e, &fx1, 2_001);

        let fx2 = e
            .step(
                EngineInput::ContactMutation {
                    op_id: RemoteOpId(2),
                    contact_id: alice_id,
                    action: ContactMutationAction::SetTelemetryPermissions {
                        share_location: false,
                        share_environment: false,
                        share_base: true,
                    },
                },
                clk(2_002),
            )
            .unwrap();
        let fx3 = e
            .step(
                EngineInput::ContactMutation {
                    op_id: RemoteOpId(3),
                    contact_id: alice_id,
                    action: ContactMutationAction::SetRemoteCliAllowed { allowed: true },
                },
                clk(2_003),
            )
            .unwrap();
        let fx4 = e
            .step(
                EngineInput::ContactMutation {
                    op_id: RemoteOpId(4),
                    contact_id: alice_id,
                    action: ContactMutationAction::SetBlocked { is_blocked: true },
                },
                clk(2_004),
            )
            .unwrap();
        assert!(send_frames(&fx2).is_empty());
        assert!(send_frames(&fx3).is_empty());
        assert!(send_frames(&fx4).is_empty());

        let fx_bob = e
            .step(
                EngineInput::ContactMutation {
                    op_id: RemoteOpId(5),
                    contact_id: bob_id,
                    action: ContactMutationAction::ResetPath,
                },
                clk(2_005),
            )
            .unwrap();
        assert!(send_frames(&fx_bob).is_empty());
        assert!(e.has_active_op(RemoteOpId(5)));

        let fx_op1_w = rx(&mut e, g, contact_resp_frame(&live_alice), 2_010);
        let upd1 = send_frames(&fx_op1_w);
        assert_eq!(upd1[0].2[0], CommandCode::ResetPath.as_byte());
        ack_writes(&mut e, &fx_op1_w, 2_011);

        let fx_bob_done = rx(&mut e, g, vec![ResponseCode::Ok.as_byte()], 2_020);
        assert!(fx_bob_done.iter().any(|ev| matches!(
            ev,
            EngineEffect::Op(OpCompletion::ContactMutationCompleted {
                op_id: RemoteOpId(5),
                result: Ok(()),
                ..
            })
        )));
        let upd1_frame = send_frames(&fx_bob_done);
        assert_eq!(upd1_frame[0].2[0], CommandCode::UpdateContact.as_byte());
        assert_eq!(upd1_frame[0].2[34], ContactFlags::FAVORITE.0);
        live_alice.flags = ContactFlags(upd1_frame[0].2[34]);
        ack_writes(&mut e, &fx_bob_done, 2_021);

        let fx_op1_done = rx(&mut e, g, vec![ResponseCode::Ok.as_byte()], 2_030);
        assert!(fx_op1_done.iter().any(|ev| matches!(
            ev,
            EngineEffect::Op(OpCompletion::ContactMutationCompleted {
                op_id: RemoteOpId(1),
                result: Ok(()),
                ..
            })
        )));
        assert_eq!(
            send_frames(&fx_op1_done)[0].2[0],
            CommandCode::GetContactByKey.as_byte()
        );
        ack_writes(&mut e, &fx_op1_done, 2_031);

        let fx_op2_w = rx(&mut e, g, contact_resp_frame(&live_alice), 2_040);
        let upd2 = send_frames(&fx_op2_w);
        assert_eq!(upd2[0].2[0], CommandCode::UpdateContact.as_byte());
        assert_eq!(
            upd2[0].2[34],
            ContactFlags::FAVORITE.0 | ContactFlags::TELEMETRY_BASE.0
        );
        live_alice.flags = ContactFlags(upd2[0].2[34]);
        ack_writes(&mut e, &fx_op2_w, 2_041);

        let fx_op2_done = rx(&mut e, g, vec![ResponseCode::Ok.as_byte()], 2_050);
        assert!(fx_op2_done.iter().any(|ev| matches!(
            ev,
            EngineEffect::Op(OpCompletion::ContactMutationCompleted {
                op_id: RemoteOpId(2),
                result: Ok(()),
                ..
            })
        )));
        assert_eq!(
            send_frames(&fx_op2_done)[0].2[0],
            CommandCode::GetContactByKey.as_byte()
        );
        ack_writes(&mut e, &fx_op2_done, 2_051);

        let fx_op3_w = rx(&mut e, g, contact_resp_frame(&live_alice), 2_060);
        let upd3 = send_frames(&fx_op3_w);
        assert_eq!(
            upd3[0].2[34],
            ContactFlags::FAVORITE.0
                | ContactFlags::TELEMETRY_BASE.0
                | ContactFlags::REMOTE_CLI_ALLOWED.0
        );
        live_alice.flags = ContactFlags(upd3[0].2[34]);
        ack_writes(&mut e, &fx_op3_w, 2_061);

        let fx_op3_done = rx(&mut e, g, vec![ResponseCode::Ok.as_byte()], 2_070);
        assert_eq!(
            send_frames(&fx_op3_done)[0].2[0],
            CommandCode::GetContactByKey.as_byte()
        );
        ack_writes(&mut e, &fx_op3_done, 2_071);

        let fx_op4_w = rx(&mut e, g, contact_resp_frame(&live_alice), 2_080);
        let upd4 = send_frames(&fx_op4_w);
        assert_eq!(
            upd4[0].2[34],
            ContactFlags::FAVORITE.0 | ContactFlags::TELEMETRY_BASE.0
        );
        ack_writes(&mut e, &fx_op4_w, 2_081);

        let fx_op4_done = rx(&mut e, g, vec![ResponseCode::Ok.as_byte()], 2_090);
        assert!(fx_op4_done.iter().any(|ev| matches!(
            ev,
            EngineEffect::Op(OpCompletion::ContactMutationCompleted {
                op_id: RemoteOpId(4),
                result: Ok(()),
                ..
            })
        )));
        let stored = store
            .fetch_contact_without_avatar_by_id(alice_id)
            .unwrap()
            .unwrap();
        assert!(stored.is_favorite);
        assert!(stored.is_blocked);
        assert_eq!(
            stored.flags,
            ContactFlags::FAVORITE.0 | ContactFlags::TELEMETRY_BASE.0
        );
    }

    #[test]
    fn mid_sync_advert_and_path_update_suppress_redundant_sync_and_cap_bursts() {
        let self_pk = pk(0x16);
        let alice_pk = pk(0x41);
        let alice = MeshContact {
            public_key: alice_pk,
            contact_type: ContactType::Chat,
            flags: ContactFlags(0),
            out_path: MeshPath::flood(),
            advertised_name: "Alice".into(),
            last_advertisement_secs: 1_700_000_000,
            latitude_e6: 0,
            longitude_e6: 0,
            last_modified_secs: 1_700_000_000,
        };
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
        let mut e = AppEngine::new(Arc::clone(&store));

        let fx0 = e
            .step(
                EngineInput::TransportConnected {
                    endpoint: None,
                    utc_offset_secs: None,
                },
                clk(0),
            )
            .unwrap();
        let g = send_frames(&fx0)[0].0;
        ack_writes(&mut e, &fx0, 1);
        let fx_dev = rx(&mut e, g, device_info_frame(14, 1), 10);
        ack_writes(&mut e, &fx_dev, 11);
        let fx_si = rx(&mut e, g, self_info_frame(self_pk, "Radio"), 20);
        ack_writes(&mut e, &fx_si, 21);
        let fx_scope = rx(&mut e, g, vec![ResponseCode::Ok.as_byte()], 30);
        ack_writes(&mut e, &fx_scope, 31);

        let mut adv_pkt = vec![ResponseCode::Advertisement.as_byte()];
        adv_pkt.extend_from_slice(&alice_pk);
        let _ = rx(&mut e, g, adv_pkt, 35);
        let mut path_pkt = vec![ResponseCode::PathUpdate.as_byte()];
        path_pkt.extend_from_slice(&alice_pk);
        let fx_pu_mid = rx(&mut e, g, path_pkt, 36);
        assert!(send_frames(&fx_pu_mid).is_empty());

        let mut ms = 40u64;
        let mut pending: VecDeque<_> = send_frames(&fx_scope).into();
        let mut sync_fx = Vec::new();
        while e
            .active()
            .is_some_and(|a| a.phase() != ConnectionPhase::Ready)
        {
            let (_, _, bytes) = pending.pop_front().expect("sync stalled");
            let cmd = CommandCode::from_byte(bytes[0]).unwrap();
            assert_ne!(cmd, CommandCode::GetContactByKey);
            let replies = match cmd {
                CommandCode::GetTime => {
                    let mut f = vec![ResponseCode::CurrentTime.as_byte()];
                    f.extend_from_slice(&1_700_000_000u32.to_le_bytes());
                    vec![f]
                }
                CommandCode::GetAutoAddConfig => {
                    vec![vec![ResponseCode::AutoAddConfig.as_byte(), 0, 0]]
                }
                CommandCode::GetContacts => vec![
                    vec![ResponseCode::ContactStart.as_byte(), 1, 0, 0, 0],
                    contact_resp_frame(&alice),
                    {
                        let mut f = vec![ResponseCode::ContactEnd.as_byte()];
                        f.extend_from_slice(&1_700_000_000u32.to_le_bytes());
                        f
                    },
                ],
                CommandCode::GetChannel => vec![channel_info_frame(0, "Public", [0x11; 16])],
                CommandCode::ExportPrivateKey => vec![vec![ResponseCode::Disabled.as_byte()]],
                CommandCode::GetMessage => vec![vec![ResponseCode::NoMoreMessages.as_byte()]],
                _ => vec![vec![ResponseCode::Ok.as_byte()]],
            };
            for r in replies {
                ms += 10;
                let fx = rx(&mut e, g, r, ms);
                ack_writes(&mut e, &fx, ms + 1);
                pending.extend(send_frames(&fx));
                sync_fx.extend(fx);
            }
        }

        assert!(
            e.session()
                .unwrap()
                .live_discovery
                .next_deadline(true, true)
                .is_none()
        );
        assert!(!sync_fx.iter().any(|ev| matches!(
            ev,
            EngineEffect::Push(PushEvent::NewContactDiscovered { .. })
        )));
        let fx_later = e.step(EngineInput::Tick, clk(ms + 60_000)).unwrap();
        assert!(send_frames(&fx_later).is_empty());

        let mut get_contact_emitted = 0usize;
        for i in 0..10u8 {
            let mut p = vec![ResponseCode::PathUpdate.as_byte()];
            p.extend_from_slice(&pk(0x70 + i));
            let fx = rx(&mut e, g, p, ms + 60_100 + u64::from(i));
            get_contact_emitted += send_frames(&fx)
                .iter()
                .filter(|(_, _, b)| b[0] == CommandCode::GetContactByKey.as_byte())
                .count();
        }
        assert_eq!(get_contact_emitted, 1);
        assert!(
            e.session()
                .unwrap()
                .live_discovery
                .next_deadline(true, true)
                .is_some()
        );
    }
}
