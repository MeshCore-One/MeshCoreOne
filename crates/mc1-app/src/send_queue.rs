use crate::engine::{AppEngine, ConnectionLifecycle};
use crate::error::{AppEngineError, AppRes, Cx, Fx, Lq};
use crate::link_types::SessionError;
use crate::radio_link::CommandHandle;
use crate::room_server::emit_room_status;
use crate::send_channel::{ActiveChannelSend, classify_outgoing_channel_datagram};
use crate::send_dm::{ActiveDmSend, DmSendStage, PendingAck};
use crate::types::{EngineClock, EngineEffect, POOL_BACKOFF_BASE_MS, POOL_BACKOFF_MAX_RETRIES};
use mc1_codecs::media::{
    ChannelMessagePreflightError, MessageTransport, is_mco_image_channel_data_text,
    parse_channel_mesh_seq, prepare_channel_message,
};
use mc1_codecs::reactions::generate_message_hash;
use mc1_codecs::{MonotonicMillis, PublicKey, RadioId};
use mc1_store::backup::dto::MessageDto;
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::store::PendingSendDto;
use mc1_store::store::messages::{
    INITIAL_ATTEMPT_COUNT, MESSAGE_DIRECTION_OUTGOING, MESSAGE_STATUS_FAILED,
    MESSAGE_STATUS_PENDING, PENDING_SEND_KIND_CHANNEL, PENDING_SEND_KIND_DM,
};
use mc1_store::store::reactions::channel_reaction_target;
use meshcore::ContactType;
use meshcore::protocol_limits::{MAX_DIRECT_MESSAGE_LENGTH, MAX_DM_TEXT_BYTES};
use std::collections::{BTreeMap, BTreeSet, VecDeque};

fn emit_msg_enqueued(fx: &mut Fx, has_contact: bool, has_channel: bool) {
    let mut scopes = crate::types::DirtyScopes::MESSAGES;
    if has_contact {
        scopes |= crate::types::DirtyScopes::CONTACTS;
    }
    if has_channel {
        scopes |= crate::types::DirtyScopes::CHANNELS;
    }
    fx.push(EngineEffect::Dirty(scopes));
}

pub(crate) fn enqueue_err_to_session(err: AppEngineError) -> SessionError {
    match err {
        AppEngineError::Session(e) => e,
        _ => SessionError::NotConnected,
    }
}

#[derive(Debug, Clone)]
pub(crate) struct QueuedDmItem {
    pub(crate) pending_send_id: UuidBytes,
    pub(crate) message_id: UuidBytes,
    pub(crate) contact_id: UuidBytes,
    pub(crate) is_resend: bool,
    pub(crate) is_single_attempt: bool,
}

#[derive(Debug, Clone)]
pub(crate) struct QueuedChannelItem {
    pub(crate) pending_send_id: UuidBytes,
    pub(crate) message_id: UuidBytes,
    pub(crate) channel_index: u8,
    pub(crate) local_node_name: Option<String>,
    pub(crate) is_resend: bool,
}

#[derive(Debug, Clone)]
pub(crate) struct QueuedRoomSend {
    pub(crate) session_id: UuidBytes,
    pub(crate) message_id: UuidBytes,
    pub(crate) text: String,
    pub(crate) wire_timestamp: u32,
    pub(crate) wire_attempt_offset: u8,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SendPurgeFilter {
    Message {
        message_id: UuidBytes,
    },
    DirectConversation {
        contact_id: UuidBytes,
    },
    ChannelConversation {
        radio_id: RadioId,
        channel_index: u8,
    },
}

#[derive(Default)]
pub(crate) struct SendQueueState {
    pub(crate) dm_queue: VecDeque<QueuedDmItem>,
    pub(crate) active_dms: BTreeMap<UuidBytes, ActiveDmSend>,
    pub(crate) channel_queue: VecDeque<QueuedChannelItem>,
    pub(crate) active_channel: Option<Box<ActiveChannelSend>>,
    pub(crate) room_queue: VecDeque<QueuedRoomSend>,
    pub(crate) last_room_wire_ts: BTreeMap<PublicKey, u32>,
    pub(crate) seeded_room_wire_ts: BTreeSet<PublicKey>,
}

impl SendQueueState {
    pub(crate) fn advance_room_wire_ts(&mut self, pk: PublicKey, ts: u32) {
        self.last_room_wire_ts
            .entry(pk)
            .and_modify(|cur| *cur = (*cur).max(ts))
            .or_insert(ts);
    }
    pub(crate) fn next_deadline(&self) -> Option<MonotonicMillis> {
        let dm_dl = self
            .active_dms
            .values()
            .filter_map(|dm| match dm.stage {
                DmSendStage::PoolBackoffWait(dl) | DmSendStage::WaitingForAck(dl) => Some(dl),
                DmSendStage::InFlight => None,
            })
            .min();
        let ch_dl = self
            .active_channel
            .as_deref()
            .and_then(|ch| ch.pool_backoff_deadline);
        [dm_dl, ch_dl].into_iter().flatten().min()
    }

    pub(crate) fn has_in_flight_room_message(&self, message_id: UuidBytes) -> bool {
        self.active_dms
            .get(&message_id)
            .is_some_and(ActiveDmSend::is_room)
            || self.room_queue.iter().any(|i| i.message_id == message_id)
    }

    pub(crate) fn tracked_acks(&self) -> Vec<PendingAck> {
        self.active_dms
            .iter()
            .filter(|(_, dm)| !dm.ack_codes.is_empty())
            .filter_map(|(&message_id, dm)| {
                Some(PendingAck {
                    message_id,
                    pending_send_id: dm.pending_send_id()?,
                })
            })
            .collect()
    }

    pub(crate) fn clear_for_hydration(&mut self) {
        *self = Self::default();
    }

    pub(crate) fn push_pending_send_row(
        &mut self,
        row: &PendingSendDto,
        message_id: UuidBytes,
        channel_is_resend: bool,
    ) -> bool {
        match row.kind_raw_value {
            PENDING_SEND_KIND_DM => row.contact_id.is_some_and(|contact_id| {
                self.dm_queue.push_back(QueuedDmItem {
                    pending_send_id: row.id,
                    message_id,
                    contact_id,
                    is_resend: row.is_resend,
                    is_single_attempt: row.is_single_attempt,
                });
                true
            }),
            PENDING_SEND_KIND_CHANNEL => {
                if let Some(channel_index) = row.channel_index {
                    self.channel_queue.push_back(QueuedChannelItem {
                        pending_send_id: row.id,
                        message_id,
                        channel_index,
                        local_node_name: row.local_node_name.clone(),
                        is_resend: channel_is_resend,
                    });
                }
                false
            }
            _ => false,
        }
    }
}

pub(crate) fn outgoing_message_dto(
    id: UuidBytes,
    radio_id: RadioId,
    text: String,
    timestamp: u32,
) -> MessageDto {
    let ts = f64::from(timestamp);
    MessageDto {
        ack_code: None,
        channel_index: None,
        contact_id: None,
        contains_self_mention: false,
        created_at: ts,
        deduplication_key: None,
        direction: MESSAGE_DIRECTION_OUTGOING,
        failure_seen: false,
        heard_repeats: 0,
        id,
        is_read: true,
        link_preview_fetched: false,
        link_preview_icon_data: None,
        link_preview_image_data: None,
        link_preview_title: None,
        link_preview_url: None,
        max_retry_attempts: 0,
        mention_seen: false,
        path_length: 0,
        path_nodes: None,
        radio_id: radio_id.0,
        reaction_sender_name: None,
        reaction_summary: None,
        reaction_target_message_id: None,
        region_scope: None,
        region_scope_matches: Vec::new(),
        reply_to_id: None,
        retry_attempt: 0,
        round_trip_time: None,
        route_type: None,
        rssi: None,
        send_count: 1,
        sender_key_prefix: None,
        sender_node_name: None,
        sender_timestamp: None,
        snr: None,
        sort_date: ts,
        status: MESSAGE_STATUS_PENDING,
        text,
        text_type: 0,
        timestamp,
        timestamp_corrected: false,
        transport_raw_value: Some(MessageTransport::Text.as_i64() as u8),
    }
}

pub(crate) enum DmStageMode {
    Enqueue {
        text: String,
        text_type: u8,
        reply_to_id: Option<UuidBytes>,
    },
    Retry {
        refreshed_text: Option<String>,
    },
}

pub(crate) struct DmStageRequest {
    pub message_id: UuidBytes,
    pub contact_id: UuidBytes,
    pub is_resend: bool,
    pub is_single_attempt: bool,
    pub mode: DmStageMode,
}

pub(crate) struct EnqueueChannelMessageRequest {
    pub message_id: UuidBytes,
    pub channel_index: u8,
    pub text: String,
    pub text_type: u8,
    pub is_resend: bool,
    pub force_group_text: bool,
}

fn reject_repeater_or_sensor(type_raw_value: u8) -> Result<(), AppEngineError> {
    if type_raw_value == ContactType::Repeater.as_byte()
        || type_raw_value == ContactType::Sensor.as_byte()
    {
        return Err(AppEngineError::InvalidState(
            "direct message recipient cannot be repeater or sensor",
        ));
    }
    Ok(())
}

impl AppEngine {
    pub(crate) fn effective_max_dm_bytes(&self, is_single_attempt: bool) -> usize {
        if !is_single_attempt && self.dm_send_budget.total_attempts() > 4 {
            MAX_DM_TEXT_BYTES
        } else {
            MAX_DIRECT_MESSAGE_LENGTH
        }
    }

    pub(crate) fn is_connection_ready(&self) -> bool {
        self.active.as_ref().is_some_and(|a| {
            matches!(a.lifecycle, ConnectionLifecycle::Ready) && !a.erase_in_progress
        })
    }

    pub(crate) fn next_pool_backoff(
        &self,
        retries: &mut u8,
        now: MonotonicMillis,
    ) -> Option<MonotonicMillis> {
        if *retries >= POOL_BACKOFF_MAX_RETRIES {
            return None;
        }
        let delay = POOL_BACKOFF_BASE_MS.saturating_mul(1u64 << u32::from(*retries));
        *retries = retries.saturating_add(1);
        Some(MonotonicMillis(now.0.saturating_add(delay)))
    }

    #[allow(clippy::too_many_arguments)]
    fn stage_pending_send(
        &mut self,
        radio_id: RadioId,
        message_id: UuidBytes,
        kind_raw_value: i64,
        contact_id: Option<UuidBytes>,
        channel_index: Option<u8>,
        local_node_name: Option<String>,
        is_resend: bool,
        is_single_attempt: bool,
        is_replacement: bool,
        refreshed_text: Option<&str>,
        now_unix: u32,
        fx: &mut Fx,
    ) -> AppRes<UuidBytes> {
        let id = mc1_store::codec::uuid_v4::new_uuid_v4()?;
        let pending = PendingSendDto {
            id,
            radio_id: radio_id.0,
            message_id,
            kind_raw_value,
            contact_id,
            channel_index,
            is_resend,
            is_single_attempt,
            message_text: String::new(),
            message_timestamp: 0,
            local_node_name,
            sequence: 0,
            enqueued_at: f64::from(now_unix),
            attempt_count: Some(INITIAL_ATTEMPT_COUNT),
            next_wire_attempt: 0,
            ack_codes: None,
            ack_sent_at: None,
            ack_deadline: None,
        };
        if is_replacement {
            let (_, cleared_repeats) =
                self.store
                    .stage_pending_send_for_retry(message_id, refreshed_text, &pending)?;
            if cleared_repeats {
                fx.push(EngineEffect::Push(
                    crate::types::PushEvent::HeardRepeatRecorded {
                        message_id,
                        count: 0,
                    },
                ));
            }
        } else {
            self.store
                .insert_pending_send_assigning_sequence(&pending)?;
        }
        Ok(id)
    }

    fn cancel_and_wake_send_lane(
        &mut self,
        replaced_handle: Option<CommandHandle>,
        is_dm: bool,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        if replaced_handle.is_none() && !self.is_connection_ready() {
            return Ok(());
        }
        self.with_sq(clock, fx, |this, cx| {
            if let Some(h) = replaced_handle {
                this.cancel_session_handle_into(h, cx.clock, cx.sq);
            }
            if !this.is_connection_ready() {
                return Ok(());
            }
            if is_dm {
                this.pump_unacked_sends(cx)
            } else {
                this.try_start_next_channel_send(cx)
            }
        })
    }

    pub(crate) fn on_connection_ready_wake_send_queue(&mut self, cx: &mut Cx) -> AppRes {
        self.pump_unacked_sends(cx)?;
        self.try_start_next_channel_send(cx)
    }

    pub(crate) fn handle_dm_stage_request(
        &mut self,
        req: DmStageRequest,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let max_bytes = self.effective_max_dm_bytes(req.is_single_attempt);
        let (radio_id, is_replacement, refreshed_text) = match req.mode {
            DmStageMode::Enqueue {
                text,
                text_type,
                reply_to_id,
            } => {
                let radio_id = self
                    .active
                    .as_ref()
                    .filter(|a| !a.is_retiring())
                    .and_then(|a| a.radio_id)
                    .ok_or(AppEngineError::NotConnected)?;
                if text.len() > max_bytes {
                    return Err(AppEngineError::InvalidState(
                        "direct message exceeds maximum length",
                    ));
                }
                if let Some(c) = self
                    .store
                    .fetch_contact_without_avatar_by_id(req.contact_id)?
                {
                    if c.radio_id != radio_id.0 {
                        return Ok(());
                    }
                    reject_repeater_or_sensor(c.type_raw_value)?;
                }
                let existed = self.store.fetch_message(req.message_id)?.is_some();
                if !existed {
                    let mut msg =
                        outgoing_message_dto(req.message_id, radio_id, text.clone(), clock.unix.0);
                    msg.contact_id = Some(req.contact_id);
                    msg.text_type = text_type;
                    msg.reply_to_id = reply_to_id;
                    self.store.save_message(&msg)?;
                }
                let repl = existed || req.is_resend;
                (radio_id, repl, repl.then_some(text))
            }
            DmStageMode::Retry { refreshed_text } => {
                let contact = self
                    .store
                    .fetch_contact_without_avatar_by_id(req.contact_id)?
                    .ok_or(AppEngineError::InvalidState("contact not found"))?;
                reject_repeater_or_sensor(contact.type_raw_value)?;
                let existing = self
                    .store
                    .fetch_message(req.message_id)?
                    .ok_or(AppEngineError::InvalidState("message not found"))?;
                if existing.direction != MESSAGE_DIRECTION_OUTGOING
                    || existing.contact_id != Some(req.contact_id)
                    || existing.radio_id != contact.radio_id
                {
                    return Err(AppEngineError::InvalidState(
                        "direct message retry target does not match outgoing contact conversation",
                    ));
                }
                if refreshed_text.as_deref().unwrap_or(&existing.text).len() > max_bytes {
                    return Err(AppEngineError::InvalidState(
                        "direct message exceeds maximum length",
                    ));
                }
                let target_radio = RadioId(contact.radio_id);
                if self
                    .active
                    .as_ref()
                    .is_some_and(|a| a.is_retiring() || a.radio_id != Some(target_radio))
                {
                    return Err(AppEngineError::NotConnected);
                }
                (target_radio, true, refreshed_text)
            }
        };
        let pending_id = self.stage_pending_send(
            radio_id,
            req.message_id,
            PENDING_SEND_KIND_DM,
            Some(req.contact_id),
            None,
            None,
            req.is_resend,
            req.is_single_attempt,
            is_replacement,
            refreshed_text.as_deref(),
            clock.unix.0,
            fx,
        )?;
        emit_msg_enqueued(fx, true, false);
        let mut replaced_handle = None;
        if let Some(a) = self.active.as_mut() {
            if is_replacement {
                a.send_queue
                    .dm_queue
                    .retain(|i| i.message_id != req.message_id);
                replaced_handle = a
                    .send_queue
                    .active_dms
                    .remove(&req.message_id)
                    .and_then(|dm| dm.handle);
            }
            a.send_queue.dm_queue.push_back(QueuedDmItem {
                pending_send_id: pending_id,
                message_id: req.message_id,
                contact_id: req.contact_id,
                is_resend: req.is_resend,
                is_single_attempt: req.is_single_attempt,
            });
        }
        self.cancel_and_wake_send_lane(replaced_handle, true, clock, fx)
    }

    pub(crate) fn handle_enqueue_channel_message(
        &mut self,
        req: EnqueueChannelMessageRequest,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let (radio_id, self_name, fw) = self
            .active
            .as_ref()
            .filter(|a| !a.is_retiring())
            .and_then(|a| Some((a.radio_id?, a.node_name().to_owned(), a.firmware_version)))
            .ok_or(AppEngineError::NotConnected)?;
        let local_node_name = (!self_name.is_empty()).then_some(self_name.clone());
        let existing = self.store.fetch_message(req.message_id)?;
        let preflight_name = if req.is_resend
            && !req.force_group_text
            && fw >= crate::types::CHANNEL_DATA_MIN_FIRMWARE_VERSION
            && (mc1_codecs::media::is_mco_image_text(&req.text)
                || parse_channel_mesh_seq(&req.text).is_some())
        {
            existing
                .as_ref()
                .and_then(|m| m.sender_node_name.as_deref())
                .filter(|name| !name.is_empty())
                .unwrap_or(&self_name)
        } else {
            &self_name
        };
        let prepared = prepare_channel_message(&req.text, preflight_name, fw, req.force_group_text)
            .map_err(|err| match err {
                ChannelMessagePreflightError::MessageTooLong { .. } => {
                    AppEngineError::InvalidState("channel message exceeds maximum length")
                }
                ChannelMessagePreflightError::ChannelDataUnsupported => {
                    AppEngineError::InvalidState("channel data requires firmware version 11+")
                }
                ChannelMessagePreflightError::InvalidDatagramPayload => {
                    AppEngineError::InvalidState("invalid channel datagram payload")
                }
                ChannelMessagePreflightError::NotConnected => AppEngineError::NotConnected,
            })?;
        let text = prepared.canonical_text;
        let transport = if prepared.force_group_text {
            MessageTransport::Text
        } else if is_mco_image_channel_data_text(&text) {
            MessageTransport::ChannelDataMcoImage
        } else if parse_channel_mesh_seq(&text).is_some() {
            MessageTransport::ChannelDataMeshSeq
        } else {
            MessageTransport::Text
        };
        let sender_name = prepared
            .sender_node_name
            .or_else(|| local_node_name.clone());
        let existed = existing.is_some();
        let is_replacement = existed || req.is_resend;
        if !existed {
            let mut msg =
                outgoing_message_dto(req.message_id, radio_id, text.clone(), clock.unix.0);
            msg.channel_index = Some(req.channel_index);
            msg.text_type = req.text_type;
            msg.sender_node_name = sender_name;
            msg.transport_raw_value = Some(transport.as_i64() as u8);
            let datagram = classify_outgoing_channel_datagram(
                req.channel_index,
                fw,
                &msg,
                local_node_name.as_deref(),
                msg.timestamp,
            );
            if let Some((dt, ref df)) = datagram {
                msg.deduplication_key = crate::sync_inbound_extras::channel_datagram_dedup_key(
                    req.channel_index,
                    dt,
                    df,
                );
            }
            self.store.save_message(&msg)?;
        }
        let pending_id = self.stage_pending_send(
            radio_id,
            req.message_id,
            PENDING_SEND_KIND_CHANNEL,
            None,
            Some(req.channel_index),
            local_node_name.clone(),
            req.is_resend,
            false,
            is_replacement,
            is_replacement.then_some(text.as_str()),
            clock.unix.0,
            fx,
        )?;
        emit_msg_enqueued(fx, false, true);
        let mut replaced_handle = None;
        if let Some(a) = self.active.as_mut() {
            if is_replacement {
                a.send_queue
                    .channel_queue
                    .retain(|i| i.message_id != req.message_id);
                replaced_handle = a
                    .send_queue
                    .active_channel
                    .take_if(|ch| ch.item.message_id == req.message_id)
                    .and_then(|ch| ch.handle);
            }
            a.send_queue.channel_queue.push_back(QueuedChannelItem {
                pending_send_id: pending_id,
                message_id: req.message_id,
                channel_index: req.channel_index,
                local_node_name,
                is_resend: req.is_resend,
            });
        }
        self.cancel_and_wake_send_lane(replaced_handle, false, clock, fx)
    }

    #[allow(clippy::too_many_arguments)]
    pub(crate) fn handle_enqueue_reaction(
        &mut self,
        message_id: Option<UuidBytes>,
        target_message_id: UuidBytes,
        emoji: String,
        contact_id: Option<UuidBytes>,
        channel_index: Option<u8>,
        sender_name: String,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let radio_id = self
            .active
            .as_ref()
            .filter(|a| !a.is_retiring())
            .and_then(|a| a.radio_id)
            .ok_or(AppEngineError::NotConnected)?;
        let Some(target) = self
            .store
            .fetch_message(target_message_id)?
            .filter(|t| t.radio_id == radio_id.0)
        else {
            return Ok(());
        };
        let wire_text = if channel_index.is_some() {
            let Some(ch) = channel_reaction_target(&target, Some(&sender_name)) else {
                return Ok(());
            };
            format!("@[{}]{}\n{}", ch.sender_name, emoji, ch.message_hash)
        } else if contact_id.is_some() {
            let hash = generate_message_hash(
                &target.text,
                target.sender_timestamp.unwrap_or(target.timestamp),
            );
            format!("{emoji}\n{hash}")
        } else {
            return Ok(());
        };
        let reaction_msg_id = match message_id {
            Some(id) => id,
            None => mc1_store::codec::uuid_v4::new_uuid_v4()?,
        };
        let mut msg = outgoing_message_dto(reaction_msg_id, radio_id, wire_text, clock.unix.0);
        msg.contact_id = contact_id;
        msg.channel_index = channel_index;
        msg.sender_node_name = channel_index.map(|_| sender_name.clone());
        msg.reaction_target_message_id = Some(target_message_id);
        msg.reaction_sender_name = Some(sender_name);
        let Some(admitted) = self.store.admit_outgoing_reaction(&msg)? else {
            return Ok(());
        };
        emit_msg_enqueued(fx, contact_id.is_some(), channel_index.is_some());
        let Some(row) = self
            .store
            .fetch_pending_sends_for_message(admitted.id)?
            .into_iter()
            .next()
        else {
            return Ok(());
        };
        let is_dm = self
            .active
            .as_mut()
            .is_some_and(|a| a.send_queue.push_pending_send_row(&row, admitted.id, false));
        self.cancel_and_wake_send_lane(None, is_dm, clock, fx)
    }

    pub fn purge_sends(&mut self, filter: SendPurgeFilter, clock: EngineClock) -> AppRes<Fx> {
        let mut fx = Vec::new();
        self.with_sq(clock, &mut fx, |this, cx| {
            let mut cancel_handles = Vec::new();
            let mut pump_dm = false;
            let mut pump_channel = false;
            if let Some(a) = this.active.as_mut() {
                match filter {
                    SendPurgeFilter::Message { message_id } => {
                        a.send_queue.dm_queue.retain(|i| i.message_id != message_id);
                        if a.send_queue
                            .active_dms
                            .get(&message_id)
                            .is_some_and(|dm| !dm.is_room())
                            && let Some(dm) = a.send_queue.active_dms.remove(&message_id)
                        {
                            cancel_handles.extend(dm.handle);
                            pump_dm = true;
                        }
                        a.send_queue
                            .channel_queue
                            .retain(|i| i.message_id != message_id);
                        if a.send_queue
                            .active_channel
                            .as_ref()
                            .is_some_and(|ch| ch.item.message_id == message_id)
                            && let Some(ch) = a.send_queue.active_channel.take()
                        {
                            cancel_handles.extend(ch.handle);
                            pump_channel = true;
                        }
                    }
                    SendPurgeFilter::DirectConversation { contact_id } => {
                        a.send_queue.dm_queue.retain(|i| i.contact_id != contact_id);
                        let active_ids: Vec<UuidBytes> = a
                            .send_queue
                            .active_dms
                            .iter()
                            .filter_map(|(&mid, dm)| {
                                matches!(
                                    &dm.target,
                                    crate::send_dm::SendTarget::Dm { item, .. }
                                        if item.contact_id == contact_id
                                )
                                .then_some(mid)
                            })
                            .collect();
                        for mid in active_ids {
                            if let Some(dm) = a.send_queue.active_dms.remove(&mid) {
                                cancel_handles.extend(dm.handle);
                                pump_dm = true;
                            }
                        }
                    }
                    SendPurgeFilter::ChannelConversation {
                        radio_id,
                        channel_index,
                    } => {
                        if a.radio_id == Some(radio_id) {
                            a.send_queue
                                .channel_queue
                                .retain(|i| i.channel_index != channel_index);
                            if a.send_queue
                                .active_channel
                                .as_ref()
                                .is_some_and(|ch| ch.item.channel_index == channel_index)
                                && let Some(ch) = a.send_queue.active_channel.take()
                            {
                                cancel_handles.extend(ch.handle);
                                pump_channel = true;
                            }
                        }
                    }
                }
            }
            for h in cancel_handles {
                this.cancel_session_handle_into(h, cx.clock, cx.sq);
            }
            if pump_dm {
                this.pump_unacked_sends(cx)?;
            }
            if pump_channel {
                this.try_start_next_channel_send(cx)?;
            }
            Ok(())
        })?;
        Ok(fx)
    }

    pub(crate) fn fire_due_send_queue_timers(&mut self, clock: EngineClock, fx: &mut Fx) -> AppRes {
        self.with_sq(clock, fx, |this, cx| {
            this.fire_due_dm_timers(cx)?;
            this.fire_due_channel_send_timers(cx)
        })
    }

    pub(crate) fn drain_room_sends(
        &mut self,
        filter_sid: Option<UuidBytes>,
        emit_failed: bool,
        mut live_cancel: Option<(EngineClock, &mut Lq)>,
        fx: &mut Fx,
    ) -> Vec<UuidBytes> {
        let Some((active, queued)) = self.active.as_mut().map(|a| {
            let mut removed = Vec::new();
            a.send_queue.room_queue.retain(|item| {
                let drop = filter_sid.is_none_or(|s| item.session_id == s);
                if drop {
                    removed.push((item.session_id, item.message_id));
                }
                !drop
            });
            let active_ids: Vec<UuidBytes> = a
                .send_queue
                .active_dms
                .iter()
                .filter_map(|(&mid, dm)| {
                    dm.room_session_id()
                        .filter(|s| filter_sid.is_none_or(|f| *s == f))
                        .map(|_| mid)
                })
                .collect();
            let active: Vec<_> = active_ids
                .into_iter()
                .filter_map(|mid| a.send_queue.active_dms.remove(&mid))
                .collect();
            (active, removed)
        }) else {
            return Vec::new();
        };
        let mut out = queued;
        for dm in active {
            if let Some((clock, queue)) = live_cancel.as_mut()
                && let Some(h) = dm.handle
            {
                self.cancel_session_handle_into(h, *clock, queue);
            }
            if let Some(sid) = dm.room_session_id() {
                out.push((sid, dm.message_id));
            }
        }
        out.into_iter()
            .map(|(sid, mid)| {
                if emit_failed {
                    emit_room_status(fx, sid, mid, MESSAGE_STATUS_FAILED);
                }
                mid
            })
            .collect()
    }

    pub(crate) fn delete_pending_send_and_fail_if_orphaned(
        &mut self,
        pending_send_id: UuidBytes,
        message_id: UuidBytes,
        timestamp_updated: bool,
        fx: &mut Fx,
    ) -> AppRes<bool> {
        self.store.delete_pending_send(pending_send_id)?;
        if self.store.has_pending_send(message_id)? {
            return Ok(false);
        }
        let updated = self
            .store
            .update_message_status_unless_delivered_with_reaction(
                message_id,
                MESSAGE_STATUS_FAILED,
            )?
            .updated;
        if updated {
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::MessageStatusResolved {
                    message_id,
                    status: MESSAGE_STATUS_FAILED,
                    round_trip_time: None,
                    timestamp_updated,
                },
            ));
        }
        Ok(updated)
    }
}
