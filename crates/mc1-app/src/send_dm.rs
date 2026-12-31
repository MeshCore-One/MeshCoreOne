use crate::engine::AppEngine;
use crate::error::{AppRes, CmdOut, Cx, Fx};
use crate::link_dispatch::{CommandTag, DmCommandStep};
use crate::link_types::{MeshRequestPriority, SessionError};
use crate::radio_link::{CommandHandle, CommandOutput, OutboundRoomPeer, RouteRepairPolicy};
use crate::remote_timeout::suggested_ack_timeout_ms;
use crate::room_server::{
    ROOM_FALLBACK_SEND_ATTEMPTS, ROOM_INITIAL_SEND_ATTEMPTS, emit_room_status, room_can_post,
};
use crate::send_queue::{
    DmItemKind, QueuedDmItem, RecentAckTarget, RecentTimedOutAck, enqueue_err_to_session,
};
use crate::types::{DirtyScopes, DmSendBudget, EngineEffect};
use mc1_codecs::{MonotonicMillis, PublicKey};
use mc1_store::backup::dto::{
    BroadcastDeliveryStatus, DmDeliveryStatus, MessageStatus, ReactionStatus, RoomMessageStatus,
};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::codec::uuid_v5::unix_secs_to_ms;
use mc1_store::mc1_log;
use meshcore::{Command, ContactType, ErrorCode, FLOOD_PATH_LEN_SENTINEL, InboundPacket, TextType};
use tracing::Level;

pub const fn dm_ack_timeout_ms(suggested_timeout_ms: u32) -> u64 {
    suggested_ack_timeout_ms(suggested_timeout_ms)
}

#[derive(Debug, Clone, Copy)]
pub(crate) struct PendingAck {
    pub(crate) message_id: UuidBytes,
    pub(crate) pending_send_id: UuidBytes,
}

const COMPANION_EXPECTED_ACK_TABLE_SLOTS: usize = 8;
const ACK_SLOTS_BUDGET_PER_CONCURRENT_SEND: usize = 4;
pub(crate) const MAX_CONCURRENT_UNACKED_SENDS: usize =
    COMPANION_EXPECTED_ACK_TABLE_SLOTS / ACK_SLOTS_BUDGET_PER_CONCURRENT_SEND;
const _: () = assert!(MAX_CONCURRENT_UNACKED_SENDS == 2);
const MAX_WIRE_ATTEMPTS: u8 = 8;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum DmSendStage {
    Submitting { transmitted: bool },
    Preparing,
    PoolBackoffWait(MonotonicMillis),
    WaitingForAck(MonotonicMillis),
}

pub(crate) enum SendTarget {
    Dm {
        item: QueuedDmItem,
        uncommitted_initial_ts: Option<u32>,
        timestamp_updated: bool,
        wait_for_ack: bool,
    },
    Room {
        pending_send_id: Option<UuidBytes>,
        room_membership_id: UuidBytes,
        submitted_mono: MonotonicMillis,
        did_route_repair: bool,
        wire_attempt_offset: u8,
        is_manual_retry: bool,
    },
}

pub(crate) struct ActiveDmSend {
    pub(crate) message_id: UuidBytes,
    pub(crate) contact_public_key: [u8; 32],
    pub(crate) text: String,
    pub(crate) text_type: TextType,
    pub(crate) wire_timestamp: u32,
    pub(crate) budget: DmSendBudget,
    pub(crate) attempt: u8,
    pub(crate) last_send_was_flood: bool,
    pub(crate) flood_attempts_used: u8,
    pub(crate) did_repush_contact: bool,
    pub(crate) pool_backoff_retries: u8,
    pub(crate) ack_codes: Vec<[u8; 4]>,
    pub(crate) stage: DmSendStage,
    pub(crate) handle: Option<CommandHandle>,
    pub(crate) target: SendTarget,
}

impl ActiveDmSend {
    pub(crate) fn is_room(&self) -> bool {
        matches!(self.target, SendTarget::Room { .. })
    }

    pub(crate) fn pending_send_id(&self) -> Option<UuidBytes> {
        match &self.target {
            SendTarget::Dm { item, .. } => Some(item.pending_send_id),
            SendTarget::Room {
                pending_send_id, ..
            } => *pending_send_id,
        }
    }

    pub(crate) fn room_membership_id(&self) -> Option<UuidBytes> {
        match &self.target {
            SendTarget::Room {
                room_membership_id, ..
            } => Some(*room_membership_id),
            SendTarget::Dm { .. } => None,
        }
    }
}

impl AppEngine {
    fn put_active_dm(&mut self, dm: ActiveDmSend) {
        if let Some(s) = self.session_mut() {
            if s.is_ready() {
                s.send_queue.timers_armed = true;
            }
            s.send_queue.active_dms.insert(dm.message_id, dm);
        }
    }

    fn clear_pending_ack_deadline_for_retry(&mut self, dm: &ActiveDmSend) -> AppRes {
        let Some(ps_id) = dm.pending_send_id() else {
            return Ok(());
        };
        let ack_vecs: Vec<Vec<u8>> = dm.ack_codes.iter().map(|c| c.to_vec()).collect();
        let ack_slice = (!ack_vecs.is_empty()).then_some(ack_vecs.as_slice());
        let _ = self
            .store
            .clear_pending_send_ack_deadline_for_retry(ps_id, dm.attempt, ack_slice)?;
        Ok(())
    }

    fn fail_active_dm(&mut self, dm: ActiveDmSend, cx: &mut Cx) -> AppRes {
        if !dm.ack_codes.is_empty() {
            let recent_target = match &dm.target {
                SendTarget::Dm {
                    item,
                    timestamp_updated,
                    ..
                } => match item.kind {
                    DmItemKind::Message { message_id } => Some(RecentAckTarget::Dm {
                        message_id,
                        contact_id: item.contact_id,
                        is_resend: item.is_resend,
                        timestamp_updated: *timestamp_updated,
                    }),
                    DmItemKind::Reaction { .. } => None,
                },
                SendTarget::Room {
                    room_membership_id,
                    submitted_mono,
                    ..
                } => Some(RecentAckTarget::Room {
                    message_id: dm.message_id,
                    room_membership_id: *room_membership_id,
                    submitted_mono: *submitted_mono,
                }),
            };
            if let (Some(target), Some(s)) = (recent_target, self.session_mut()) {
                s.send_queue.record_recent_timed_out_ack(RecentTimedOutAck {
                    ack_codes: dm.ack_codes.clone(),
                    target,
                });
            }
        }
        match dm.target {
            SendTarget::Dm {
                item,
                timestamp_updated,
                ..
            } => match item.kind {
                DmItemKind::Message { message_id } => {
                    self.delete_pending_send_and_fail_if_orphaned(
                        item.pending_send_id,
                        message_id,
                        MessageStatus::DmOutgoing(DmDeliveryStatus::Failed),
                        timestamp_updated,
                        cx.fx,
                    )?;
                }
                DmItemKind::Reaction { reaction_id } => {
                    self.delete_pending_send_and_fail_reaction_if_orphaned(
                        item.pending_send_id,
                        reaction_id,
                        Some(item.contact_id),
                        None,
                        cx.fx,
                    )?;
                }
            },
            SendTarget::Room {
                pending_send_id,
                room_membership_id,
                ..
            } => {
                if let Some(ps_id) = pending_send_id {
                    let _ = self.store.delete_pending_send(ps_id);
                }
                if let Err(err) = self.store.update_room_message_status(
                    dm.message_id,
                    BroadcastDeliveryStatus::Failed,
                    None,
                    None,
                ) {
                    mc1_log!(Level::ERROR, "failed updating room message status", pub error = %err);
                }
                emit_room_status(
                    cx.fx,
                    room_membership_id,
                    dm.message_id,
                    RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Failed),
                );
            }
        }
        self.pump_unacked_sends(cx)
    }

    pub(crate) fn pump_unacked_sends(&mut self, cx: &mut Cx) -> AppRes {
        self.try_start_one_room_send(cx)?;
        self.try_start_dm_sends(cx)
    }

    fn take_matching_dm(
        &mut self,
        mid: UuidBytes,
        ps_id: Option<UuidBytes>,
    ) -> Option<ActiveDmSend> {
        let s = self.session_mut()?;
        let dms = &mut s.send_queue.active_dms;
        dms.get(&mid)
            .is_some_and(|d| d.pending_send_id() == ps_id)
            .then(|| dms.remove(&mid))
            .flatten()
    }

    fn enqueue_dm_cmd(
        &mut self,
        dm: &ActiveDmSend,
        step: DmCommandStep,
        cmd: Command,
        cx: &mut Cx,
    ) -> Result<CommandHandle, crate::error::AppEngineError> {
        let tag = CommandTag::SendDm {
            message_id: dm.message_id,
            pending_send_id: dm.pending_send_id(),
            step,
        };
        self.enqueue_command_into(tag, cmd, cx.clock, cx.sq)
    }

    pub(crate) fn try_start_dm_sends(&mut self, cx: &mut Cx) -> AppRes {
        if !self.is_connection_ready() {
            return Ok(());
        }
        loop {
            let Some(mut item) = self.session_mut().and_then(|s| {
                let q = &mut s.send_queue;
                (q.active_dms.len() < MAX_CONCURRENT_UNACKED_SENDS)
                    .then(|| q.dm_queue.pop_front())
                    .flatten()
            }) else {
                return Ok(());
            };
            let key_id = item.kind.key_id();
            if self
                .session()
                .is_some_and(|s| s.send_queue.active_dms.contains_key(&key_id))
            {
                continue;
            }
            let Some(pk) = self
                .store
                .fetch_contact_without_avatar_by_id(item.contact_id)?
                .and_then(|c| <[u8; 32]>::try_from(c.public_key.as_slice()).ok())
            else {
                match item.kind {
                    DmItemKind::Message { message_id } => {
                        self.delete_pending_send_and_fail_if_orphaned(
                            item.pending_send_id,
                            message_id,
                            MessageStatus::DmOutgoing(DmDeliveryStatus::Failed),
                            false,
                            cx.fx,
                        )?;
                    }
                    DmItemKind::Reaction { reaction_id } => {
                        self.delete_pending_send_and_fail_reaction_if_orphaned(
                            item.pending_send_id,
                            reaction_id,
                            Some(item.contact_id),
                            None,
                            cx.fx,
                        )?;
                    }
                }
                continue;
            };
            let dm = match item.kind {
                DmItemKind::Message { message_id } => {
                    let Some((ps_id, bumps)) =
                        self.store.prepare_pending_send_attempt(message_id)?
                    else {
                        continue;
                    };
                    item.pending_send_id = ps_id;
                    let Some(msg) = self.store.fetch_message(message_id)? else {
                        self.store.delete_pending_send(ps_id)?;
                        continue;
                    };
                    if bumps > 1 && (msg.status.is_delivered() || msg.status.is_failed()) {
                        self.store.delete_pending_send(ps_id)?;
                        continue;
                    }
                    let text_type =
                        TextType::from_byte(msg.text_type).unwrap_or(TextType::PlainText);
                    if msg.text.len() > self.effective_max_dm_bytes(item.is_single_attempt) {
                        self.delete_pending_send_and_fail_if_orphaned(
                            ps_id,
                            message_id,
                            MessageStatus::DmOutgoing(DmDeliveryStatus::Failed),
                            false,
                            cx.fx,
                        )?;
                        continue;
                    }
                    ActiveDmSend {
                        message_id,
                        budget: if item.is_single_attempt {
                            DmSendBudget::single_attempt()
                        } else {
                            self.dm_send_budget
                        },
                        wire_timestamp: if bumps > 1 {
                            msg.timestamp
                        } else {
                            cx.clock.unix.0
                        },
                        contact_public_key: pk,
                        text: msg.text,
                        text_type,
                        attempt: 0,
                        last_send_was_flood: false,
                        flood_attempts_used: 0,
                        did_repush_contact: false,
                        pool_backoff_retries: 0,
                        ack_codes: Vec::with_capacity(4),
                        stage: DmSendStage::Submitting { transmitted: false },
                        handle: None,
                        target: SendTarget::Dm {
                            item,
                            uncommitted_initial_ts: Some(msg.timestamp),
                            timestamp_updated: false,
                            wait_for_ack: text_type == TextType::PlainText,
                        },
                    }
                }
                DmItemKind::Reaction { reaction_id } => {
                    let Some((ps_id, bumps)) =
                        self.store.prepare_pending_reaction_attempt(reaction_id)?
                    else {
                        continue;
                    };
                    item.pending_send_id = ps_id;
                    item.is_single_attempt = true;
                    let Some(reaction) = self.store.fetch_reaction(reaction_id)? else {
                        self.store.delete_pending_send(ps_id)?;
                        continue;
                    };
                    if bumps > 1
                        && matches!(
                            reaction.status,
                            ReactionStatus::Incoming
                                | ReactionStatus::OutgoingDelivered
                                | ReactionStatus::OutgoingFailed
                        )
                    {
                        self.store.delete_pending_send(ps_id)?;
                        continue;
                    }
                    if reaction.raw_text.len() > self.effective_max_dm_bytes(true) {
                        self.delete_pending_send_and_fail_reaction_if_orphaned(
                            ps_id,
                            reaction_id,
                            Some(item.contact_id),
                            None,
                            cx.fx,
                        )?;
                        continue;
                    }
                    ActiveDmSend {
                        message_id: reaction_id,
                        budget: DmSendBudget::single_attempt(),
                        wire_timestamp: cx.clock.unix.0,
                        contact_public_key: pk,
                        text: reaction.raw_text,
                        text_type: TextType::PlainText,
                        attempt: 0,
                        last_send_was_flood: false,
                        flood_attempts_used: 0,
                        did_repush_contact: false,
                        pool_backoff_retries: 0,
                        ack_codes: Vec::with_capacity(4),
                        stage: DmSendStage::Submitting { transmitted: false },
                        handle: None,
                        target: SendTarget::Dm {
                            item,
                            uncommitted_initial_ts: None,
                            timestamp_updated: false,
                            wait_for_ack: false,
                        },
                    }
                }
            };
            self.submit_dm_attempt(dm, cx)?;
        }
    }

    pub(crate) fn try_start_one_room_send(&mut self, cx: &mut Cx) -> AppRes {
        loop {
            if !self.is_connection_ready()
                || self.session().is_some_and(|s| {
                    s.send_queue.active_dms.len() >= MAX_CONCURRENT_UNACKED_SENDS
                        || s.send_queue.active_dms.values().any(ActiveDmSend::is_room)
                })
            {
                return Ok(());
            }
            let Some((rid, item)) = self
                .session_mut()
                .and_then(|s| Some((s.radio_id, s.send_queue.room_queue.pop_front()?)))
            else {
                return Ok(());
            };
            let membership_and_pk = self
                .store
                .fetch_room_membership_by_id(item.room_membership_id)?
                .and_then(|m| {
                    room_can_post(&m, rid).ok()?;
                    let pk = <[u8; 32]>::try_from(m.public_key.as_slice())
                        .ok()
                        .map(PublicKey)?;
                    Some((m, pk))
                });
            let Some((membership, pk)) = membership_and_pk else {
                if let Some(ps_id) = item.pending_send_id {
                    let _ = self.store.delete_pending_send(ps_id);
                }
                let _ = self.store.update_room_message_status(
                    item.message_id,
                    BroadcastDeliveryStatus::Failed,
                    None,
                    None,
                );
                emit_room_status(
                    cx.fx,
                    item.room_membership_id,
                    item.message_id,
                    RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Failed),
                );
                continue;
            };
            self.ensure_room_wire_clock_seeded(rid, &membership, pk)?;
            let pending_send_id = if item.pending_send_id.is_some() {
                let Some((ps_id, _)) = self
                    .store
                    .prepare_pending_room_post_attempt(item.message_id)?
                else {
                    continue;
                };
                Some(ps_id)
            } else {
                None
            };
            mc1_log!(Level::INFO, "submitting room post", pub bytes = item.text.len());
            let dm = ActiveDmSend {
                message_id: item.message_id,
                contact_public_key: pk.0,
                text: item.text,
                text_type: TextType::PlainText,
                wire_timestamp: item.wire_timestamp,
                budget: DmSendBudget {
                    direct_attempts: ROOM_INITIAL_SEND_ATTEMPTS,
                    flood_attempts: ROOM_FALLBACK_SEND_ATTEMPTS,
                },
                attempt: 0,
                last_send_was_flood: false,
                flood_attempts_used: 0,
                did_repush_contact: false,
                pool_backoff_retries: 0,
                ack_codes: Vec::with_capacity(4),
                stage: DmSendStage::Submitting { transmitted: false },
                handle: None,
                target: SendTarget::Room {
                    pending_send_id,
                    room_membership_id: item.room_membership_id,
                    submitted_mono: cx.clock.monotonic,
                    did_route_repair: false,
                    wire_attempt_offset: item.wire_attempt_offset,
                    is_manual_retry: item.is_retry,
                },
            };
            return self.submit_dm_attempt(dm, cx);
        }
    }

    fn submit_dm_attempt(&mut self, mut dm: ActiveDmSend, cx: &mut Cx) -> AppRes {
        dm.stage = DmSendStage::Submitting { transmitted: false };
        let (wire_attempt, room_peer) = match dm.target {
            SendTarget::Room {
                wire_attempt_offset,
                is_manual_retry,
                ..
            } => (
                wire_attempt_offset.saturating_add(dm.attempt).min(254),
                Some(OutboundRoomPeer::Post {
                    public_key: dm.contact_public_key,
                    message_id: dm.message_id,
                    is_retry: is_manual_retry || dm.attempt > 0,
                }),
            ),
            SendTarget::Dm { .. } => (dm.attempt, None),
        };
        let cmd = Command::SendText {
            destination_prefix: dm.contact_public_key[..6].try_into().unwrap_or([0u8; 6]),
            text: meshcore::Secret::new(dm.text.clone()),
            timestamp_secs: dm.wire_timestamp,
            text_type: dm.text_type,
            attempt: wire_attempt,
        };
        let enqueue_res = if let Some(peer) = room_peer {
            let tag = CommandTag::SendDm {
                message_id: dm.message_id,
                pending_send_id: dm.pending_send_id(),
                step: DmCommandStep::Submit,
            };
            self.enqueue_room_command_into(tag, cmd, peer, cx.clock, cx.sq)
        } else {
            self.enqueue_dm_cmd(&dm, DmCommandStep::Submit, cmd, cx)
        };
        match enqueue_res {
            Ok(h) => {
                dm.handle = Some(h);
                self.put_active_dm(dm);
                self.mark_dispatched_pending_sends()
            }
            Err(err) => {
                mc1_log!(Level::WARN, "failed to enqueue SendMessage", pub error = %err);
                self.handle_dm_submit_error(dm, enqueue_err_to_session(err), false, cx)
            }
        }
    }

    fn start_room_route_repair(&mut self, mut dm: ActiveDmSend, cx: &mut Cx) -> AppRes {
        if let SendTarget::Room {
            did_route_repair, ..
        } = &mut dm.target
        {
            *did_route_repair = true;
        }
        dm.stage = DmSendStage::Preparing;
        let tag = CommandTag::SendDm {
            message_id: dm.message_id,
            pending_send_id: dm.pending_send_id(),
            step: DmCommandStep::RoomRouteRepair,
        };
        let cmd = Command::RequestStatus {
            public_key: dm.contact_public_key,
        };
        match self.enqueue_mesh_command_into(
            tag,
            cmd,
            MeshRequestPriority::Interactive,
            Some(ContactType::Room),
            RouteRepairPolicy::None,
            cx.clock,
            cx.sq,
        ) {
            Ok(h) => {
                dm.handle = Some(h);
                self.put_active_dm(dm);
                Ok(())
            }
            Err(err) => self.handle_dm_submit_error(dm, enqueue_err_to_session(err), false, cx),
        }
    }

    pub(crate) fn on_send_dm_step_finished(
        &mut self,
        mid: UuidBytes,
        ps_id: Option<UuidBytes>,
        step: DmCommandStep,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        let Some(mut dm) = self.take_matching_dm(mid, ps_id) else {
            return Ok(());
        };
        dm.handle = None;
        self.mark_dispatched_pending_sends()?;
        match step {
            DmCommandStep::Submit => self.on_send_dm_submit_finished(dm, out, cx),
            DmCommandStep::ResetPath => match out {
                Ok(_) => {
                    if let Some(rid) = self.session().map(|s| s.radio_id) {
                        self.persist_contact_route_and_notify(
                            rid,
                            PublicKey(dm.contact_public_key),
                            FLOOD_PATH_LEN_SENTINEL,
                            &[],
                            cx.fx,
                        )?;
                    }
                    if dm.is_room() {
                        self.start_room_route_repair(dm, cx)
                    } else {
                        self.submit_dm_attempt(dm, cx)
                    }
                }
                Err(err) => self.handle_dm_submit_error(dm, err, false, cx),
            },
            DmCommandStep::RoomRouteRepair => match out {
                Ok(CommandOutput::Status(status)) => {
                    if let Some(rmid) = dm.room_membership_id() {
                        let now_ms = unix_secs_to_ms(cx.clock.unix.0);
                        if let Some(s) = self.session_mut() {
                            s.rooms
                                .last_status_poke_mono
                                .insert(rmid, cx.clock.monotonic);
                        }
                        self.persist_room_status(rmid, &dm.contact_public_key, &status, now_ms)?;
                    }
                    self.submit_dm_attempt(dm, cx)
                }
                Ok(_) => self.submit_dm_attempt(dm, cx),
                Err(err) if matches!(err, SessionError::DeviceError { code } if code == ErrorCode::NotFound.as_byte()) => {
                    self.handle_dm_submit_error(dm, err, false, cx)
                }
                Err(
                    SessionError::Cancelled
                    | SessionError::Preempted
                    | SessionError::NotConnected
                    | SessionError::ConnectionLost,
                ) => self.fail_active_dm(dm, cx),
                Err(_) if dm.flood_attempts_used >= dm.budget.flood_attempts => {
                    self.fail_active_dm(dm, cx)
                }
                Err(_) => self.submit_dm_attempt(dm, cx),
            },
            DmCommandStep::RepushContact => match out {
                Ok(_) => {
                    if dm.attempt >= dm.budget.direct_attempts
                        && let Some(rid) = self.session().map(|s| s.radio_id)
                    {
                        self.persist_contact_route_and_notify(
                            rid,
                            PublicKey(dm.contact_public_key),
                            FLOOD_PATH_LEN_SENTINEL,
                            &[],
                            cx.fx,
                        )?;
                    }
                    self.submit_dm_attempt(dm, cx)
                }
                Err(err) => self.handle_dm_submit_error(dm, err, true, cx),
            },
        }
    }

    fn on_send_dm_submit_finished(
        &mut self,
        mut dm: ActiveDmSend,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        let mid = dm.message_id;
        let info = match out {
            Ok(CommandOutput::Packet(InboundPacket::MessageSent(info))) => info,
            Ok(_) => {
                return self.handle_dm_submit_error(dm, SessionError::InvalidParameter, false, cx);
            }
            Err(err) => return self.handle_dm_submit_error(dm, err, false, cx),
        };
        dm.pool_backoff_retries = 0;
        dm.last_send_was_flood = info.is_flood_route();
        if info.is_flood_route() {
            dm.flood_attempts_used = dm.flood_attempts_used.saturating_add(1);
        }
        match &mut dm.target {
            SendTarget::Dm {
                item,
                uncommitted_initial_ts,
                timestamp_updated,
                wait_for_ack,
            } => match item.kind {
                DmItemKind::Message { .. } => {
                    let ts_updated = if let Some(initial_ts) = uncommitted_initial_ts.take() {
                        let _ = self
                            .store
                            .commit_outgoing_direct_message_timestamp(mid, dm.wire_timestamp)?;
                        let updated = dm.wire_timestamp != initial_ts;
                        *timestamp_updated |= updated;
                        updated
                    } else {
                        false
                    };
                    let sent_status = MessageStatus::DmOutgoing(DmDeliveryStatus::Sent);
                    let status_update = self
                        .store
                        .update_message_status_unless_delivered_with_reaction(mid, sent_status)?;
                    if status_update.updated {
                        cx.fx.push(EngineEffect::Push(
                            crate::types::PushEvent::MessageStatusResolved {
                                message_id: mid,
                                status: sent_status,
                                round_trip_time: None,
                                timestamp_updated: ts_updated,
                            },
                        ));
                        if let (Some(radio_id), Some(admission)) =
                            (self.session().map(|s| s.radio_id), status_update.reaction)
                        {
                            crate::sync_inbound_extras::emit_reaction_committed(
                                cx.fx,
                                radio_id,
                                admission,
                                Some(item.contact_id),
                                None,
                            );
                        }
                    }
                    if !*wait_for_ack {
                        self.store.delete_pending_send(item.pending_send_id)?;
                        if item.is_resend {
                            let _ = self.store.increment_message_send_count(mid)?;
                            cx.fx.push(EngineEffect::Push(
                                crate::types::PushEvent::MessageResent { message_id: mid },
                            ));
                        }
                        return self.pump_unacked_sends(cx);
                    }
                }
                DmItemKind::Reaction { reaction_id } => {
                    self.store.delete_pending_send(item.pending_send_id)?;
                    if !self.store.has_pending_reaction_send(reaction_id)?
                        && let Some(update) = self
                            .store
                            .update_reaction_status(reaction_id, ReactionStatus::OutgoingSent)?
                        && update.updated
                        && let Some(radio_id) = self.session().map(|s| s.radio_id)
                    {
                        cx.fx.push(EngineEffect::Push(
                            crate::types::PushEvent::ReactionStatusResolved {
                                radio_id,
                                reaction_id,
                                message_id: update.message_id,
                                status: ReactionStatus::OutgoingSent,
                                summary: update.summary,
                                contact_id: Some(item.contact_id),
                                channel_id: None,
                            },
                        ));
                    }
                    return self.pump_unacked_sends(cx);
                }
            },
            SendTarget::Room {
                room_membership_id, ..
            } => {
                if dm.attempt == 0 {
                    let _ = self.store.update_room_message_status(
                        mid,
                        BroadcastDeliveryStatus::Sent,
                        None,
                        None,
                    );
                    emit_room_status(
                        cx.fx,
                        *room_membership_id,
                        mid,
                        RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent),
                    );
                }
            }
        }
        if info.expected_ack != [0; 4] && !dm.ack_codes.contains(&info.expected_ack) {
            dm.ack_codes.push(info.expected_ack);
        }
        let timeout_ms = dm_ack_timeout_ms(info.suggested_timeout_ms);
        let dl = cx.clock.monotonic.0.saturating_add(timeout_ms);
        if let Some(ps_id) = dm.pending_send_id() {
            let ack_vecs: Vec<Vec<u8>> = dm.ack_codes.iter().map(|c| c.to_vec()).collect();
            let ack_slice = (!ack_vecs.is_empty()).then_some(ack_vecs.as_slice());
            let sent_at_ms = unix_secs_to_ms(cx.clock.unix.0);
            let deadline_ms =
                sent_at_ms.saturating_add(i64::try_from(timeout_ms).unwrap_or(i64::MAX));
            let next_wire_attempt = dm.attempt.saturating_add(1);
            let _ = self.store.update_pending_send_ack_state(
                ps_id,
                next_wire_attempt,
                ack_slice,
                Some(sent_at_ms),
                Some(deadline_ms),
            )?;
        }
        dm.stage = DmSendStage::WaitingForAck(MonotonicMillis(dl));
        self.put_active_dm(dm);
        Ok(())
    }

    fn advance_active_dm(&mut self, mut dm: ActiveDmSend, cx: &mut Cx) -> AppRes {
        let mid = dm.message_id;
        dm.attempt = dm.attempt.saturating_add(1);
        dm.pool_backoff_retries = 0;
        let total = dm.budget.total_attempts();
        let needs_room_flood_repair = matches!(
            dm.target,
            SendTarget::Room {
                did_route_repair: false,
                ..
            }
        ) && dm.last_send_was_flood
            && dm.budget.flood_attempts > 0
            && dm.attempt < total
            && dm.attempt < MAX_WIRE_ATTEMPTS;
        let flood_exhausted =
            dm.last_send_was_flood && dm.flood_attempts_used >= dm.budget.flood_attempts;
        if !needs_room_flood_repair
            && (flood_exhausted || dm.attempt >= total || dm.attempt >= MAX_WIRE_ATTEMPTS)
        {
            return self.fail_active_dm(dm, cx);
        }
        self.clear_pending_ack_deadline_for_retry(&dm)?;
        if needs_room_flood_repair {
            return self.start_room_route_repair(dm, cx);
        }
        if !dm.is_room() {
            let max_attempts = total.saturating_sub(1);
            self.store.update_message_retry_status(
                mid,
                MessageStatus::DmOutgoing(DmDeliveryStatus::Pending),
                i64::from(dm.attempt),
                i64::from(max_attempts),
            )?;
            cx.fx.push(EngineEffect::Push(
                crate::types::PushEvent::MessageRetrying {
                    message_id: mid,
                    attempt: dm.attempt,
                    max_attempts,
                },
            ));
        }
        if dm.budget.flood_attempts > 0
            && dm.attempt == dm.budget.direct_attempts
            && dm.flood_attempts_used == 0
        {
            dm.stage = DmSendStage::Preparing;
            let cmd = Command::ResetPath {
                public_key: dm.contact_public_key,
            };
            return match self.enqueue_dm_cmd(&dm, DmCommandStep::ResetPath, cmd, cx) {
                Ok(h) => {
                    dm.handle = Some(h);
                    self.put_active_dm(dm);
                    Ok(())
                }
                Err(err) => self.handle_dm_submit_error(dm, enqueue_err_to_session(err), false, cx),
            };
        }
        self.submit_dm_attempt(dm, cx)
    }

    fn handle_dm_submit_error(
        &mut self,
        mut dm: ActiveDmSend,
        err: SessionError,
        from_repush: bool,
        cx: &mut Cx,
    ) -> AppRes {
        if !from_repush
            && matches!(err, SessionError::DeviceError { code } if code == ErrorCode::NotFound.as_byte())
            && !dm.did_repush_contact
        {
            let dto = match &dm.target {
                SendTarget::Dm { item, .. } => self
                    .store
                    .fetch_contact_without_avatar_by_id(item.contact_id)?,
                SendTarget::Room { .. } => self
                    .session()
                    .map(|s| {
                        self.store.fetch_contact_without_avatar_by_public_key(
                            s.radio_id.0,
                            &dm.contact_public_key,
                        )
                    })
                    .transpose()?
                    .flatten(),
            };
            if let Some(dto) = dto {
                let (out_path_length, out_path) = if dm.attempt >= dm.budget.direct_attempts {
                    (FLOOD_PATH_LEN_SENTINEL, Vec::new())
                } else {
                    (dto.out_path_length, dto.out_path.clone())
                };
                if let Some(mc) = crate::contact_mutations::contact_dto_to_mesh_contact(
                    &dto,
                    out_path_length,
                    out_path,
                    dto.flags,
                    dto.rf_last_modified_secs,
                ) {
                    dm.did_repush_contact = true;
                    dm.stage = DmSendStage::Preparing;
                    self.clear_pending_ack_deadline_for_retry(&dm)?;
                    if let Ok(h) = self.enqueue_dm_cmd(
                        &dm,
                        DmCommandStep::RepushContact,
                        Command::UpdateContact(mc),
                        cx,
                    ) {
                        dm.handle = Some(h);
                        self.put_active_dm(dm);
                        return Ok(());
                    }
                }
            }
        } else if !from_repush
            && matches!(err, SessionError::DeviceError { code } if code == ErrorCode::TableFull.as_byte())
        {
            if let Some(dl) =
                self.next_pool_backoff(&mut dm.pool_backoff_retries, cx.clock.monotonic)
            {
                dm.stage = DmSendStage::PoolBackoffWait(dl);
                self.clear_pending_ack_deadline_for_retry(&dm)?;
                self.put_active_dm(dm);
                return Ok(());
            }
            return self.fail_active_dm(dm, cx);
        }
        self.fail_active_dm(dm, cx)
    }

    pub(crate) fn fire_due_dm_timers(&mut self, cx: &mut Cx) -> AppRes {
        if !self.is_connection_ready() {
            return Ok(());
        }
        let due: Vec<(UuidBytes, bool)> = self
            .session()
            .map(|s| {
                s.send_queue
                    .active_dms
                    .iter()
                    .filter_map(|(&mid, dm)| match dm.stage {
                        DmSendStage::PoolBackoffWait(dl) if cx.clock.monotonic >= dl => {
                            Some((mid, true))
                        }
                        DmSendStage::WaitingForAck(dl) if cx.clock.monotonic >= dl => {
                            Some((mid, false))
                        }
                        _ => None,
                    })
                    .collect()
            })
            .unwrap_or_default();
        for (mid, is_pool) in due {
            let Some(dm) = self
                .session_mut()
                .and_then(|s| s.send_queue.active_dms.remove(&mid))
            else {
                continue;
            };
            if is_pool {
                self.submit_dm_attempt(dm, cx)?;
            } else {
                self.advance_active_dm(dm, cx)?;
            }
        }
        Ok(())
    }

    #[allow(clippy::too_many_arguments)]
    fn complete_dm_delivery_ack(
        &mut self,
        radio_id: mc1_codecs::RadioId,
        mid: UuidBytes,
        contact_id: UuidBytes,
        is_resend: bool,
        timestamp_updated: bool,
        code: [u8; 4],
        trip_time_ms: Option<u32>,
        cx: &mut Cx,
    ) -> AppRes {
        let already_delivered = self
            .store
            .fetch_message(mid)?
            .is_none_or(|m| m.status.is_delivered());
        if already_delivered {
            return Ok(());
        }
        let reaction = self.store.update_message_ack(
            mid,
            u32::from_le_bytes(code),
            DmDeliveryStatus::Delivered,
            trip_time_ms,
        )?;
        if is_resend {
            let _ = self.store.increment_message_send_count(mid)?;
        }
        if let Err(err) = self
            .store
            .update_contact_last_message(contact_id, Some(unix_secs_to_ms(cx.clock.unix.0)))
        {
            mc1_log!(Level::WARN, "failed updating contact last_message_date", pub error = %err);
        }
        cx.fx.push(EngineEffect::Push(
            crate::types::PushEvent::MessageStatusResolved {
                message_id: mid,
                status: MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered),
                round_trip_time: trip_time_ms,
                timestamp_updated,
            },
        ));
        if let Some(admission) = reaction {
            crate::sync_inbound_extras::emit_reaction_committed(
                cx.fx,
                radio_id,
                admission,
                Some(contact_id),
                None,
            );
        }
        if is_resend {
            cx.fx
                .push(EngineEffect::Push(crate::types::PushEvent::MessageResent {
                    message_id: mid,
                }));
        }
        Ok(())
    }

    fn complete_room_delivery_ack(
        &mut self,
        mid: UuidBytes,
        room_membership_id: UuidBytes,
        submitted_mono: MonotonicMillis,
        code: [u8; 4],
        trip_time_ms: Option<u32>,
        cx: &mut Cx,
    ) -> AppRes {
        let already_acked = self
            .store
            .fetch_room_message(mid)?
            .is_none_or(|rm| rm.status.is_sent() && rm.ack_code.is_some());
        if already_acked {
            return Ok(());
        }
        let rtt = trip_time_ms.unwrap_or_else(|| {
            u32::try_from(cx.clock.monotonic.0.saturating_sub(submitted_mono.0)).unwrap_or(u32::MAX)
        });
        if let Err(err) = self.store.update_room_message_status(
            mid,
            BroadcastDeliveryStatus::Sent,
            Some(u32::from_le_bytes(code)),
            Some(rtt),
        ) {
            mc1_log!(Level::ERROR, "failed updating room message status", pub error = %err);
        }
        let _ = self.store.update_room_activity(
            room_membership_id,
            None,
            unix_secs_to_ms(cx.clock.unix.0),
        );
        emit_room_status(
            cx.fx,
            room_membership_id,
            mid,
            RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent),
        );
        Ok(())
    }

    pub(crate) fn handle_inbound_acknowledgement(
        &mut self,
        code: [u8; 4],
        trip_time_ms: Option<u32>,
        cx: &mut Cx,
    ) -> AppRes {
        if code == [0; 4] {
            return Ok(());
        }
        let active_match = self.session_mut().and_then(|s| {
            let mid = *s
                .send_queue
                .active_dms
                .iter()
                .find(|(_, dm)| dm.ack_codes.contains(&code))?
                .0;
            Some((s.radio_id, mid, s.send_queue.active_dms.remove(&mid)?))
        });
        if let Some((radio_id, mid, dm)) = active_match {
            if let Some(h) = dm.handle {
                self.cancel_session_handle_into(h, cx.clock, cx.sq);
            }
            match dm.target {
                SendTarget::Room {
                    pending_send_id,
                    room_membership_id,
                    submitted_mono,
                    ..
                } => {
                    if let Some(ps_id) = pending_send_id {
                        let _ = self.store.delete_pending_send(ps_id);
                    }
                    self.complete_room_delivery_ack(
                        mid,
                        room_membership_id,
                        submitted_mono,
                        code,
                        trip_time_ms,
                        cx,
                    )?;
                }
                SendTarget::Dm {
                    item,
                    timestamp_updated,
                    ..
                } => {
                    self.store.delete_pending_send(item.pending_send_id)?;
                    self.complete_dm_delivery_ack(
                        radio_id,
                        mid,
                        item.contact_id,
                        item.is_resend,
                        timestamp_updated,
                        code,
                        trip_time_ms,
                        cx,
                    )?;
                }
            }
            return self.pump_unacked_sends(cx);
        }
        let recent_match = self
            .session_mut()
            .and_then(|s| Some((s.radio_id, s.send_queue.take_recent_timed_out_ack(code)?)));
        let Some((radio_id, recent)) = recent_match else {
            return Ok(());
        };
        match recent.target {
            RecentAckTarget::Dm {
                message_id,
                contact_id,
                is_resend,
                timestamp_updated,
            } => {
                for ps in self.store.fetch_pending_sends_for_message(message_id)? {
                    self.store.delete_pending_send(ps.id)?;
                }
                self.complete_dm_delivery_ack(
                    radio_id,
                    message_id,
                    contact_id,
                    is_resend,
                    timestamp_updated,
                    code,
                    trip_time_ms,
                    cx,
                )
            }
            RecentAckTarget::Room {
                message_id,
                room_membership_id,
                submitted_mono,
            } => {
                for ps in self
                    .store
                    .fetch_pending_sends_for_room_message(message_id)?
                {
                    let _ = self.store.delete_pending_send(ps.id);
                }
                self.complete_room_delivery_ack(
                    message_id,
                    room_membership_id,
                    submitted_mono,
                    code,
                    trip_time_ms,
                    cx,
                )
            }
        }
    }

    pub(crate) fn fail_all_tracked_acks(&mut self, acks: Vec<PendingAck>, fx: &mut Fx) -> AppRes {
        let mut mutated = false;
        for a in acks {
            mutated |= self.delete_pending_send_and_fail_if_orphaned(
                a.pending_send_id,
                a.message_id,
                MessageStatus::DmOutgoing(DmDeliveryStatus::Failed),
                false,
                fx,
            )?;
        }
        if mutated {
            fx.push(EngineEffect::Dirty(DirtyScopes::MESSAGES));
        }
        Ok(())
    }
}
