use crate::engine::AppEngine;
use crate::error::{AppEngineError, AppRes, Cx, Fx, Lq};
use crate::link_types::SessionError;
use crate::radio_link::CommandHandle;
use crate::room_server::emit_room_status;
use crate::send_channel::{ActiveChannelSend, classify_outgoing_channel_datagram};
use crate::send_dm::{ActiveDmSend, DmSendStage, PendingAck};
use crate::types::{EngineClock, EngineEffect, POOL_BACKOFF_BASE_MS, POOL_BACKOFF_MAX_RETRIES};
use mc1_codecs::mcoimg::{V4_SUBTYPE, decode_v4_body};
use mc1_codecs::media::{
    ChannelMessagePreflightError, MAXIMUM_CHANNEL_DATA_BYTES, MCO_IMAGE_APP_DATA_TYPE,
    MESH_SEQ_APP_DATA_TYPE, MessageTransport, decode_channel_app_data_envelope,
    has_inline_media_text, is_mco_image_channel_data_text, parse_channel_mesh_seq,
    prepare_channel_message,
};
use mc1_codecs::meshseq::{FORMAT_BYTE as MESH_SEQ_FORMAT_BYTE, validate_payload};
use mc1_codecs::reactions::generate_message_hash;
use mc1_codecs::{ChannelSenderDisplayName, MonotonicMillis, RadioId, channel_datagram_dedup_key};
use mc1_store::backup::dto::{
    BroadcastDeliveryStatus, DmDeliveryStatus, MessageDto, MessagePayloadKind, MessageStatus,
    ReactionStatus, RoomMessageStatus,
};
use mc1_store::channel_slots::canonical_channel_secret;
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::codec::uuid_v5::unix_secs_to_ms;
use mc1_store::store::messages::{INITIAL_ATTEMPT_COUNT, MESSAGE_DIRECTION_OUTGOING};
use mc1_store::store::reactions::{OutgoingReactionInput, channel_reaction_target};
use mc1_store::store::{PendingSendDestination, PendingSendDto, PendingSendTarget};
use meshcore::protocol_limits::{MAX_DIRECT_MESSAGE_LENGTH, MAX_DM_TEXT_BYTES};
use std::collections::{BTreeMap, VecDeque};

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

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum DmItemKind {
    Message { message_id: UuidBytes },
    Reaction { reaction_id: UuidBytes },
}

impl DmItemKind {
    pub(crate) const fn key_id(self) -> UuidBytes {
        match self {
            Self::Message { message_id } => message_id,
            Self::Reaction { reaction_id } => reaction_id,
        }
    }
}

#[derive(Debug, Clone)]
pub(crate) struct QueuedDmItem {
    pub(crate) pending_send_id: UuidBytes,
    pub(crate) kind: DmItemKind,
    pub(crate) contact_id: UuidBytes,
    pub(crate) is_resend: bool,
    pub(crate) is_single_attempt: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum ChannelItemKind {
    Message { message_id: UuidBytes },
    Reaction { reaction_id: UuidBytes },
}

#[derive(Debug, Clone)]
pub(crate) struct QueuedChannelItem {
    pub(crate) pending_send_id: UuidBytes,
    pub(crate) kind: ChannelItemKind,
    pub(crate) channel_id: UuidBytes,
    pub(crate) local_node_name: Option<String>,
    pub(crate) is_resend: bool,
    pub(crate) refresh_mco_nonce: bool,
}

#[derive(Debug, Clone)]
pub(crate) struct QueuedRoomSend {
    pub(crate) pending_send_id: Option<UuidBytes>,
    pub(crate) room_membership_id: UuidBytes,
    pub(crate) message_id: UuidBytes,
    pub(crate) text: String,
    pub(crate) wire_timestamp: u32,
    pub(crate) wire_attempt_offset: u8,
    pub(crate) is_retry: bool,
}

#[derive(Debug, Clone, Copy)]
pub(crate) struct InFlightReaction {
    pub(crate) pending_send_id: UuidBytes,
    pub(crate) reaction_id: UuidBytes,
    pub(crate) contact_id: Option<UuidBytes>,
    pub(crate) channel_id: Option<UuidBytes>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SendPurgeFilter {
    Message {
        message_id: UuidBytes,
    },
    Reaction {
        reaction_id: UuidBytes,
    },
    DirectConversation {
        contact_id: UuidBytes,
    },
    ChannelConversation {
        radio_id: RadioId,
        channel_id: UuidBytes,
    },
    RoomConversation {
        room_membership_id: UuidBytes,
    },
}

const RECENT_TIMED_OUT_ACKS_CAP: usize = 32;

#[derive(Debug, Clone)]
pub(crate) enum RecentAckTarget {
    Dm {
        message_id: UuidBytes,
        contact_id: UuidBytes,
        is_resend: bool,
        timestamp_updated: bool,
    },
    Room {
        message_id: UuidBytes,
        room_membership_id: UuidBytes,
        submitted_mono: MonotonicMillis,
    },
}

impl RecentAckTarget {
    const fn message_id(&self) -> UuidBytes {
        match self {
            Self::Dm { message_id, .. } | Self::Room { message_id, .. } => *message_id,
        }
    }
}

#[derive(Debug, Clone)]
pub(crate) struct RecentTimedOutAck {
    pub(crate) ack_codes: Vec<[u8; 4]>,
    pub(crate) target: RecentAckTarget,
}

#[derive(Default)]
pub(crate) struct SendQueueState {
    pub(crate) dm_queue: VecDeque<QueuedDmItem>,
    pub(crate) active_dms: BTreeMap<UuidBytes, ActiveDmSend>,
    pub(crate) channel_queue: VecDeque<QueuedChannelItem>,
    pub(crate) active_channel: Option<Box<ActiveChannelSend>>,
    pub(crate) room_queue: VecDeque<QueuedRoomSend>,
    pub(crate) recent_timed_out_acks: VecDeque<RecentTimedOutAck>,
    pub(crate) timers_armed: bool,
}

impl SendQueueState {
    pub(crate) fn next_deadline(&self) -> Option<MonotonicMillis> {
        if !self.timers_armed {
            return None;
        }
        let dm_dl = self
            .active_dms
            .values()
            .filter_map(|dm| match dm.stage {
                DmSendStage::PoolBackoffWait(dl) | DmSendStage::WaitingForAck(dl) => Some(dl),
                DmSendStage::Submitting { .. } | DmSendStage::Preparing => None,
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
            .filter(|(_, dm)| {
                !dm.ack_codes.is_empty() || matches!(dm.stage, DmSendStage::WaitingForAck(_))
            })
            .filter_map(|(&message_id, dm)| {
                let crate::send_dm::SendTarget::Dm { item, .. } = &dm.target else {
                    return None;
                };
                matches!(item.kind, DmItemKind::Message { .. }).then_some(PendingAck {
                    message_id,
                    pending_send_id: item.pending_send_id,
                })
            })
            .collect()
    }

    pub(crate) fn record_recent_timed_out_ack(&mut self, entry: RecentTimedOutAck) {
        if entry.ack_codes.is_empty() {
            return;
        }
        let mid = entry.target.message_id();
        self.recent_timed_out_acks
            .retain(|existing| existing.target.message_id() != mid);
        self.recent_timed_out_acks.push_back(entry);
        while self.recent_timed_out_acks.len() > RECENT_TIMED_OUT_ACKS_CAP {
            let _ = self.recent_timed_out_acks.pop_front();
        }
    }

    pub(crate) fn take_recent_timed_out_ack(&mut self, code: [u8; 4]) -> Option<RecentTimedOutAck> {
        let pos = self
            .recent_timed_out_acks
            .iter()
            .rposition(|entry| entry.ack_codes.contains(&code))?;
        self.recent_timed_out_acks.remove(pos)
    }

    pub(crate) fn remove_recent_timed_out_ack_by_message(&mut self, message_id: UuidBytes) {
        self.recent_timed_out_acks
            .retain(|entry| entry.target.message_id() != message_id);
    }

    pub(crate) fn remove_recent_timed_out_ack_by_contact(&mut self, contact_id: UuidBytes) {
        self.recent_timed_out_acks.retain(|entry| {
            !matches!(
                entry.target,
                RecentAckTarget::Dm {
                    contact_id: cid,
                    ..
                } if cid == contact_id
            )
        });
    }

    pub(crate) fn remove_recent_timed_out_ack_by_room(&mut self, room_membership_id: UuidBytes) {
        self.recent_timed_out_acks.retain(|entry| {
            !matches!(
                entry.target,
                RecentAckTarget::Room {
                    room_membership_id: rmid,
                    ..
                } if rmid == room_membership_id
            )
        });
    }

    pub(crate) fn in_flight_reactions(&self) -> Vec<InFlightReaction> {
        let mut out = Vec::new();
        for dm in self.active_dms.values() {
            if let crate::send_dm::SendTarget::Dm { item, .. } = &dm.target
                && let DmItemKind::Reaction { reaction_id } = item.kind
            {
                out.push(InFlightReaction {
                    pending_send_id: item.pending_send_id,
                    reaction_id,
                    contact_id: Some(item.contact_id),
                    channel_id: None,
                });
            }
        }
        if let Some(ch) = self.active_channel.as_deref()
            && let ChannelItemKind::Reaction { reaction_id } = ch.item.kind
        {
            out.push(InFlightReaction {
                pending_send_id: ch.item.pending_send_id,
                reaction_id,
                contact_id: None,
                channel_id: Some(ch.item.channel_id),
            });
        }
        out
    }

    pub(crate) fn clear_for_hydration(&mut self) {
        *self = Self::default();
    }

    pub(crate) fn push_pending_send_row(&mut self, row: &PendingSendDto) -> bool {
        match row.target {
            PendingSendTarget::TextSend {
                message_id,
                destination: PendingSendDestination::Direct(contact_id),
            } => {
                self.dm_queue.push_back(QueuedDmItem {
                    pending_send_id: row.id,
                    kind: DmItemKind::Message { message_id },
                    contact_id,
                    is_resend: row.is_resend,
                    is_single_attempt: row.is_single_attempt,
                });
                true
            }
            PendingSendTarget::TextSend {
                message_id,
                destination: PendingSendDestination::Channel(channel_id),
            }
            | PendingSendTarget::DatagramSend {
                message_id,
                channel_id,
            } => {
                self.channel_queue.push_back(QueuedChannelItem {
                    pending_send_id: row.id,
                    kind: ChannelItemKind::Message { message_id },
                    channel_id,
                    local_node_name: row.local_node_name.clone(),
                    is_resend: row.is_resend,
                    refresh_mco_nonce: false,
                });
                false
            }
            PendingSendTarget::ReactionSend {
                reaction_id,
                destination: PendingSendDestination::Direct(contact_id),
            } => {
                self.dm_queue.push_back(QueuedDmItem {
                    pending_send_id: row.id,
                    kind: DmItemKind::Reaction { reaction_id },
                    contact_id,
                    is_resend: row.is_resend,
                    is_single_attempt: true,
                });
                true
            }
            PendingSendTarget::ReactionSend {
                reaction_id,
                destination: PendingSendDestination::Channel(channel_id),
            } => {
                self.channel_queue.push_back(QueuedChannelItem {
                    pending_send_id: row.id,
                    kind: ChannelItemKind::Reaction { reaction_id },
                    channel_id,
                    local_node_name: row.local_node_name.clone(),
                    is_resend: row.is_resend,
                    refresh_mco_nonce: false,
                });
                false
            }
            PendingSendTarget::RoomPostSend { .. } => false,
        }
    }
}

pub(crate) fn outgoing_message_dto(
    id: UuidBytes,
    radio_id: RadioId,
    text: String,
    timestamp: u32,
    status: MessageStatus,
) -> MessageDto {
    let ts_ms = unix_secs_to_ms(timestamp);
    let has_inline_media = has_inline_media_text(&text);
    MessageDto {
        ack_code: None,
        admitted_seq: 0,
        channel_id: None,
        contact_id: None,
        contains_self_mention: false,
        created_at_ms: ts_ms,
        deduplication_key: None,
        direction: MESSAGE_DIRECTION_OUTGOING,
        failure_seen: false,
        has_inline_media,
        has_wire_send_time: true,
        heard_repeats: 0,
        id,
        link_preview_fetched: false,
        link_preview_icon_data: None,
        link_preview_image_data: None,
        link_preview_title: None,
        link_preview_url: None,
        max_retry_attempts: 0,
        media_blob: None,
        media_sha256: None,
        mention_seen: false,
        path_length: 0,
        path_nodes: None,
        payload_kind: MessagePayloadKind::Text,
        radio_id: radio_id.0,
        reaction_summary: None,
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
        sort_date_ms: ts_ms,
        status,
        text,
        text_type: 0,
        timestamp,
        timestamp_corrected: false,
        transport_raw_value: Some(MessageTransport::Text.as_i64() as u8),
        updated_at_ms: 0,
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
    pub channel_id: UuidBytes,
    pub text: String,
    pub text_type: u8,
    pub is_resend: bool,
    pub force_group_text: bool,
}

pub(crate) struct EnqueueChannelDatagramRequest {
    pub message_id: UuidBytes,
    pub channel_id: UuidBytes,
    pub payload_kind: MessagePayloadKind,
    pub media_blob: Vec<u8>,
    pub is_resend: bool,
}

fn validate_outgoing_datagram_blob(
    payload_kind: MessagePayloadKind,
    blob: &[u8],
) -> Result<(u16, String, bool), AppEngineError> {
    if blob.len() > MAXIMUM_CHANNEL_DATA_BYTES {
        return Err(AppEngineError::InvalidState(
            "channel message exceeds maximum length",
        ));
    }
    let Some((sender, app_payload)) = decode_channel_app_data_envelope(blob) else {
        return Err(AppEngineError::InvalidState(
            "invalid channel datagram payload",
        ));
    };
    match payload_kind {
        MessagePayloadKind::McoImage => {
            if sender.is_empty()
                || app_payload.first() != Some(&V4_SUBTYPE)
                || decode_v4_body(&app_payload[1..]).is_err()
            {
                return Err(AppEngineError::InvalidState(
                    "invalid channel datagram payload",
                ));
            }
            Ok((MCO_IMAGE_APP_DATA_TYPE, sender, false))
        }
        MessagePayloadKind::MeshSeq => {
            if app_payload.len() <= 5
                || app_payload[0] != MESH_SEQ_FORMAT_BYTE
                || validate_payload(&app_payload[5..]).is_err()
            {
                return Err(AppEngineError::InvalidState(
                    "invalid channel datagram payload",
                ));
            }
            Ok((MESH_SEQ_APP_DATA_TYPE, sender, true))
        }
        MessagePayloadKind::Text => Err(AppEngineError::InvalidState(
            "invalid channel datagram payload",
        )),
    }
}

fn reject_repeater_or_sensor(node_type: mc1_store::ContactNodeType) -> Result<(), AppEngineError> {
    if matches!(
        node_type,
        mc1_store::ContactNodeType::Repeater | mc1_store::ContactNodeType::Sensor
    ) {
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
        self.session()
            .is_some_and(|s| s.is_ready() && !s.erase_in_progress)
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
        target: PendingSendTarget,
        local_node_name: Option<String>,
        is_resend: bool,
        is_single_attempt: bool,
        is_replacement: bool,
        refreshed_text: Option<&str>,
        now_unix: u32,
        fx: &mut Fx,
    ) -> AppRes<Option<UuidBytes>> {
        let id = mc1_store::codec::uuid_v4::new_uuid_v4()?;
        let pending = PendingSendDto {
            id,
            radio_id: radio_id.0,
            target,
            is_resend,
            is_single_attempt,
            is_transmitted: false,
            message_text: String::new(),
            message_timestamp: 0,
            local_node_name,
            sequence: 0,
            enqueued_at_ms: unix_secs_to_ms(now_unix),
            attempt_count: Some(INITIAL_ATTEMPT_COUNT),
            next_wire_attempt: 0,
            ack_codes: None,
            ack_sent_at_ms: None,
            ack_deadline_ms: None,
        };
        if is_replacement && let Some(message_id) = target.message_id() {
            let staged = if is_resend {
                self.store
                    .stage_pending_send_for_resend(message_id, refreshed_text, &pending)?
            } else {
                self.store
                    .stage_pending_send_for_retry(message_id, refreshed_text, &pending)?
            };
            let Some((_, cleared_repeats)) = staged else {
                return Ok(None);
            };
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
        Ok(Some(id))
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

    pub(crate) fn mark_dispatched_pending_sends(&mut self) -> AppRes {
        let mut to_mark = Vec::new();
        if let Some(s) = self.session_mut() {
            for dm in s.send_queue.active_dms.values_mut() {
                if let DmSendStage::Submitting { transmitted } = &mut dm.stage
                    && !*transmitted
                    && let Some(handle) = dm.handle
                    && s.link.is_handle_dispatched(handle)
                {
                    *transmitted = true;
                    if let Some(ps_id) = dm.pending_send_id() {
                        to_mark.push(ps_id);
                    }
                }
            }
            if let Some(ch) = s.send_queue.active_channel.as_deref_mut()
                && !ch.transmitted
                && let Some(handle) = ch.handle
                && s.link.is_handle_dispatched(handle)
            {
                ch.transmitted = true;
                to_mark.push(ch.item.pending_send_id);
            }
        }
        for ps_id in to_mark {
            let _ = self.store.mark_pending_send_transmitted(ps_id)?;
        }
        Ok(())
    }

    pub(crate) fn on_connection_ready_wake_send_queue(&mut self, cx: &mut Cx) -> AppRes {
        if let Some(s) = self.session_mut() {
            s.send_queue.timers_armed = true;
        }
        self.fire_due_dm_timers(cx)?;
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
                    .session()
                    .filter(|s| !s.is_retiring())
                    .map(|s| s.radio_id)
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
                    reject_repeater_or_sensor(c.node_type)?;
                }
                let existed = self.store.fetch_message(req.message_id)?.is_some();
                if !existed {
                    let mut msg = outgoing_message_dto(
                        req.message_id,
                        radio_id,
                        text.clone(),
                        clock.unix.0,
                        MessageStatus::DmOutgoing(DmDeliveryStatus::Pending),
                    );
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
                reject_repeater_or_sensor(contact.node_type)?;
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
                if self.has_active_link()
                    && !self
                        .session_for(target_radio)
                        .is_some_and(|s| !s.is_retiring())
                {
                    return Err(AppEngineError::NotConnected);
                }
                (target_radio, true, refreshed_text)
            }
        };
        let Some(pending_id) = self.stage_pending_send(
            radio_id,
            PendingSendTarget::TextSend {
                message_id: req.message_id,
                destination: PendingSendDestination::Direct(req.contact_id),
            },
            None,
            req.is_resend,
            req.is_single_attempt,
            is_replacement,
            refreshed_text.as_deref(),
            clock.unix.0,
            fx,
        )?
        else {
            return Ok(());
        };
        emit_msg_enqueued(fx, true, false);
        let mut replaced_handle = None;
        if let Some(s) = self.session_for_mut(radio_id) {
            if is_replacement {
                s.send_queue.dm_queue.retain(|i| {
                    i.kind
                        != DmItemKind::Message {
                            message_id: req.message_id,
                        }
                });
                replaced_handle = s
                    .send_queue
                    .active_dms
                    .remove(&req.message_id)
                    .and_then(|dm| dm.handle);
                s.send_queue
                    .remove_recent_timed_out_ack_by_message(req.message_id);
            }
            s.send_queue.dm_queue.push_back(QueuedDmItem {
                pending_send_id: pending_id,
                kind: DmItemKind::Message {
                    message_id: req.message_id,
                },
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
            .session()
            .filter(|s| !s.is_retiring())
            .map(|s| (s.radio_id, s.node_name().to_owned(), s.firmware_version))
            .ok_or(AppEngineError::NotConnected)?;
        let channel = self
            .store
            .fetch_channel_by_id(req.channel_id)?
            .filter(|c| c.radio_id == radio_id.0)
            .ok_or(AppEngineError::Op(crate::error::OpError::ChannelNotSlotted))?;
        if channel.slot_index.is_none() {
            return Err(AppEngineError::Op(crate::error::OpError::ChannelNotSlotted));
        }
        let canonical_secret: [u8; 16] = canonical_channel_secret(&channel.secret)
            .try_into()
            .map_err(|_| AppEngineError::InvalidState("invalid channel secret length"))?;
        let local_node_name = ChannelSenderDisplayName::normalize(&self_name).map(|n| n.display);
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
        let payload_kind = MessagePayloadKind::from_transport(transport);
        let sender_name = prepared
            .sender_node_name
            .or_else(|| local_node_name.clone());
        let existed = existing.is_some();
        let is_replacement = existed || req.is_resend;
        let mut msg_probe = outgoing_message_dto(
            req.message_id,
            radio_id,
            text.clone(),
            clock.unix.0,
            MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Pending),
        );
        msg_probe.channel_id = Some(req.channel_id);
        msg_probe.text_type = req.text_type;
        msg_probe.sender_node_name = sender_name;
        msg_probe.payload_kind = payload_kind;
        msg_probe.has_wire_send_time = payload_kind != MessagePayloadKind::McoImage;
        msg_probe.has_inline_media =
            payload_kind == MessagePayloadKind::Text && has_inline_media_text(&text);
        msg_probe.transport_raw_value = Some(transport.as_i64() as u8);
        let datagram = classify_outgoing_channel_datagram(
            fw,
            &msg_probe,
            local_node_name.as_deref(),
            msg_probe.timestamp,
        );
        let mut refresh_mco_nonce = false;
        let updated_datagram = datagram.as_ref().map(|(dt, df)| {
            let dk = channel_datagram_dedup_key(&canonical_secret, *dt, df);
            (df.clone(), dk)
        });
        if !existed {
            if let Some((ref df, ref dk)) = updated_datagram {
                msg_probe.media_blob = Some(df.clone());
                msg_probe.deduplication_key = Some(dk.clone());
            }
            self.store.save_message(&msg_probe)?;
        } else if let (Some(ex), Some((df, dk))) = (existing.as_ref(), updated_datagram.as_ref()) {
            if payload_kind == MessagePayloadKind::McoImage
                && req.is_resend
                && ex.media_blob.as_deref() == Some(df.as_slice())
            {
                refresh_mco_nonce = true;
            } else if ex.media_blob.as_deref() != Some(df.as_slice())
                || ex.deduplication_key.as_deref() != Some(dk.as_str())
            {
                self.store
                    .update_message_media_blob_and_dedup_key(req.message_id, df, dk)?;
            }
        }
        let target = if payload_kind != MessagePayloadKind::Text {
            PendingSendTarget::DatagramSend {
                message_id: req.message_id,
                channel_id: req.channel_id,
            }
        } else {
            PendingSendTarget::TextSend {
                message_id: req.message_id,
                destination: PendingSendDestination::Channel(req.channel_id),
            }
        };
        let Some(pending_id) = self.stage_pending_send(
            radio_id,
            target,
            local_node_name.clone(),
            req.is_resend,
            false,
            is_replacement,
            is_replacement.then_some(text.as_str()),
            clock.unix.0,
            fx,
        )?
        else {
            return Ok(());
        };
        emit_msg_enqueued(fx, false, true);
        let mut replaced_handle = None;
        if let Some(s) = self.session_for_mut(radio_id) {
            if is_replacement {
                s.send_queue.channel_queue.retain(|i| {
                    i.kind
                        != ChannelItemKind::Message {
                            message_id: req.message_id,
                        }
                });
                replaced_handle = s
                    .send_queue
                    .active_channel
                    .take_if(|ch| {
                        ch.item.kind
                            == ChannelItemKind::Message {
                                message_id: req.message_id,
                            }
                    })
                    .and_then(|ch| ch.handle);
            }
            s.send_queue.channel_queue.push_back(QueuedChannelItem {
                pending_send_id: pending_id,
                kind: ChannelItemKind::Message {
                    message_id: req.message_id,
                },
                channel_id: req.channel_id,
                local_node_name,
                is_resend: req.is_resend,
                refresh_mco_nonce,
            });
        }
        self.cancel_and_wake_send_lane(replaced_handle, false, clock, fx)
    }

    pub(crate) fn handle_enqueue_channel_datagram(
        &mut self,
        req: EnqueueChannelDatagramRequest,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let (radio_id, self_name, fw) = self
            .session()
            .filter(|s| !s.is_retiring())
            .map(|s| (s.radio_id, s.node_name().to_owned(), s.firmware_version))
            .ok_or(AppEngineError::NotConnected)?;
        if fw < crate::types::CHANNEL_DATA_MIN_FIRMWARE_VERSION {
            return Err(AppEngineError::InvalidState(
                "channel data requires firmware version 11+",
            ));
        }
        let channel = self
            .store
            .fetch_channel_by_id(req.channel_id)?
            .filter(|c| c.radio_id == radio_id.0)
            .ok_or(AppEngineError::Op(crate::error::OpError::ChannelNotSlotted))?;
        if channel.slot_index.is_none() {
            return Err(AppEngineError::Op(crate::error::OpError::ChannelNotSlotted));
        }
        let canonical_secret: [u8; 16] = canonical_channel_secret(&channel.secret)
            .try_into()
            .map_err(|_| AppEngineError::InvalidState("invalid channel secret length"))?;
        let existing = self.store.fetch_message(req.message_id)?;
        let blob = if req.is_resend && req.media_blob.is_empty() {
            existing.as_ref().and_then(|m| m.media_blob.clone()).ok_or(
                AppEngineError::InvalidState("invalid channel datagram payload"),
            )?
        } else {
            req.media_blob
        };
        let (data_type, sender, has_wire_send_time) =
            validate_outgoing_datagram_blob(req.payload_kind, &blob)?;
        let dedup_key = channel_datagram_dedup_key(&canonical_secret, data_type, &blob);
        let local_node_name = ChannelSenderDisplayName::normalize(&self_name).map(|n| n.display);
        let existed = existing.is_some();
        let is_replacement = existed || req.is_resend;
        let mut refresh_mco_nonce = false;
        if let Some(ex) = existing.as_ref() {
            if ex.radio_id != radio_id.0
                || ex.channel_id != Some(req.channel_id)
                || ex.direction != MESSAGE_DIRECTION_OUTGOING
                || ex.payload_kind != req.payload_kind
            {
                return Err(AppEngineError::InvalidState(
                    "channel datagram resend target does not match outgoing channel datagram",
                ));
            }
            if req.payload_kind == MessagePayloadKind::McoImage
                && req.is_resend
                && ex.media_blob.as_deref() == Some(blob.as_slice())
            {
                refresh_mco_nonce = true;
            } else if ex.media_blob.as_deref() != Some(blob.as_slice())
                || ex.deduplication_key.as_deref() != Some(dedup_key.as_str())
            {
                self.store.update_message_media_blob_and_dedup_key(
                    req.message_id,
                    &blob,
                    &dedup_key,
                )?;
            }
        } else {
            let mut msg = outgoing_message_dto(
                req.message_id,
                radio_id,
                String::new(),
                clock.unix.0,
                MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Pending),
            );
            msg.channel_id = Some(req.channel_id);
            msg.sender_node_name =
                if req.payload_kind == MessagePayloadKind::MeshSeq || !sender.is_empty() {
                    Some(sender)
                } else {
                    None
                };
            msg.payload_kind = req.payload_kind;
            msg.media_blob = Some(blob);
            msg.has_wire_send_time = has_wire_send_time;
            msg.has_inline_media = false;
            msg.transport_raw_value = Some(req.payload_kind.to_transport().as_i64() as u8);
            msg.deduplication_key = Some(dedup_key);
            self.store.save_message(&msg)?;
        }
        let Some(pending_id) = self.stage_pending_send(
            radio_id,
            PendingSendTarget::DatagramSend {
                message_id: req.message_id,
                channel_id: req.channel_id,
            },
            local_node_name.clone(),
            req.is_resend,
            false,
            is_replacement,
            None,
            clock.unix.0,
            fx,
        )?
        else {
            return Ok(());
        };
        emit_msg_enqueued(fx, false, true);
        let mut replaced_handle = None;
        if let Some(s) = self.session_for_mut(radio_id) {
            if is_replacement {
                s.send_queue.channel_queue.retain(|i| {
                    i.kind
                        != ChannelItemKind::Message {
                            message_id: req.message_id,
                        }
                });
                replaced_handle = s
                    .send_queue
                    .active_channel
                    .take_if(|ch| {
                        ch.item.kind
                            == ChannelItemKind::Message {
                                message_id: req.message_id,
                            }
                    })
                    .and_then(|ch| ch.handle);
            }
            s.send_queue.channel_queue.push_back(QueuedChannelItem {
                pending_send_id: pending_id,
                kind: ChannelItemKind::Message {
                    message_id: req.message_id,
                },
                channel_id: req.channel_id,
                local_node_name,
                is_resend: req.is_resend,
                refresh_mco_nonce,
            });
        }
        self.cancel_and_wake_send_lane(replaced_handle, false, clock, fx)
    }

    #[allow(clippy::too_many_arguments)]
    pub(crate) fn handle_enqueue_reaction(
        &mut self,
        reaction_id: Option<UuidBytes>,
        target_message_id: UuidBytes,
        emoji: String,
        contact_id: Option<UuidBytes>,
        channel_id: Option<UuidBytes>,
        sender_name: String,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let radio_id = self
            .session()
            .filter(|s| !s.is_retiring())
            .map(|s| s.radio_id)
            .ok_or(AppEngineError::NotConnected)?;
        if let Some(cid) = channel_id
            && self
                .store
                .fetch_slots_for_channel(radio_id.0, cid)?
                .is_empty()
        {
            return Err(AppEngineError::Op(crate::error::OpError::ChannelNotSlotted));
        }
        let Some(target) = self
            .store
            .fetch_message(target_message_id)?
            .filter(|t| t.radio_id == radio_id.0)
        else {
            return Ok(());
        };
        let wire_text = if channel_id.is_some() {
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
        let id = match reaction_id {
            Some(id) => id,
            None => mc1_store::codec::uuid_v4::new_uuid_v4()?,
        };
        let Some(admitted) = self.store.admit_outgoing_reaction(&OutgoingReactionInput {
            id,
            radio_id: radio_id.0,
            target_message_id,
            contact_id,
            channel_id,
            sender_name,
            raw_text: wire_text,
            timestamp: clock.unix.0,
            created_at_ms: unix_secs_to_ms(clock.unix.0),
        })?
        else {
            return Ok(());
        };
        fx.push(EngineEffect::Push(
            crate::types::PushEvent::ReactionStatusResolved {
                radio_id,
                reaction_id: admitted.reaction.id,
                message_id: admitted.reaction.message_id,
                status: ReactionStatus::OutgoingPending,
                summary: target.reaction_summary,
                contact_id,
                channel_id,
            },
        ));
        let is_dm = self
            .session_for_mut(radio_id)
            .is_some_and(|s| s.send_queue.push_pending_send_row(&admitted.pending_send));
        self.cancel_and_wake_send_lane(None, is_dm, clock, fx)
    }

    pub(crate) fn handle_retry_reaction(
        &mut self,
        reaction_id: UuidBytes,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let reaction = self
            .store
            .fetch_reaction(reaction_id)?
            .ok_or(AppEngineError::InvalidState("reaction not found"))?;
        if reaction.status == ReactionStatus::Incoming
            || reaction.status == ReactionStatus::OutgoingDelivered
            || (reaction.contact_id.is_none() && reaction.status == ReactionStatus::OutgoingSent)
        {
            return Ok(());
        }
        if reaction.status != ReactionStatus::OutgoingFailed {
            return Err(AppEngineError::InvalidState(
                "only failed outgoing reactions can be retried",
            ));
        }
        let radio_id = RadioId(reaction.radio_id);
        if !self.session_for(radio_id).is_some_and(|s| !s.is_retiring()) {
            return Err(AppEngineError::NotConnected);
        }
        let target = self
            .store
            .fetch_message(reaction.message_id)?
            .filter(|m| m.radio_id == reaction.radio_id)
            .ok_or(AppEngineError::InvalidState(
                "reaction target message not found",
            ))?;
        let destination = if let Some(contact_id) = reaction.contact_id {
            let contact = self
                .store
                .fetch_contact_without_avatar_by_id(contact_id)?
                .filter(|c| c.radio_id == reaction.radio_id)
                .ok_or(AppEngineError::InvalidState("contact not found"))?;
            reject_repeater_or_sensor(contact.node_type)?;
            PendingSendDestination::Direct(contact_id)
        } else {
            let channel_id = target
                .channel_id
                .ok_or(AppEngineError::InvalidState("reaction missing destination"))?;
            if self
                .store
                .fetch_slots_for_channel(reaction.radio_id, channel_id)?
                .is_empty()
            {
                return Err(AppEngineError::Op(crate::error::OpError::ChannelNotSlotted));
            }
            PendingSendDestination::Channel(channel_id)
        };
        let is_dm = matches!(destination, PendingSendDestination::Direct(_));
        let mut pending = PendingSendDto {
            id: mc1_store::codec::uuid_v4::new_uuid_v4()?,
            radio_id: reaction.radio_id,
            target: PendingSendTarget::ReactionSend {
                reaction_id,
                destination,
            },
            is_resend: true,
            is_single_attempt: is_dm,
            is_transmitted: false,
            message_text: reaction.raw_text.clone(),
            message_timestamp: clock.unix.0,
            local_node_name: (!is_dm).then(|| reaction.sender_name.clone()),
            sequence: 0,
            enqueued_at_ms: unix_secs_to_ms(clock.unix.0),
            attempt_count: Some(INITIAL_ATTEMPT_COUNT),
            next_wire_attempt: 0,
            ack_codes: None,
            ack_sent_at_ms: None,
            ack_deadline_ms: None,
        };
        let Some(seq) = self
            .store
            .stage_pending_reaction_send_for_retry(reaction_id, &pending)?
        else {
            return Ok(());
        };
        pending.sequence = seq;
        fx.push(EngineEffect::Push(
            crate::types::PushEvent::ReactionStatusResolved {
                radio_id,
                reaction_id,
                message_id: reaction.message_id,
                status: ReactionStatus::OutgoingPending,
                summary: target.reaction_summary,
                contact_id: destination.contact_id(),
                channel_id: destination.channel_id(),
            },
        ));
        let mut replaced_handle = None;
        if let Some(s) = self.session_for_mut(radio_id) {
            s.send_queue
                .dm_queue
                .retain(|i| i.kind != DmItemKind::Reaction { reaction_id });
            if s.send_queue.active_dms.get(&reaction_id).is_some_and(|dm| {
                matches!(
                    &dm.target,
                    crate::send_dm::SendTarget::Dm { item, .. }
                        if item.kind == DmItemKind::Reaction { reaction_id }
                )
            }) {
                replaced_handle = s
                    .send_queue
                    .active_dms
                    .remove(&reaction_id)
                    .and_then(|dm| dm.handle);
            }
            s.send_queue
                .channel_queue
                .retain(|i| i.kind != ChannelItemKind::Reaction { reaction_id });
            if s.send_queue
                .active_channel
                .as_ref()
                .is_some_and(|ch| ch.item.kind == ChannelItemKind::Reaction { reaction_id })
            {
                replaced_handle = replaced_handle
                    .or_else(|| s.send_queue.active_channel.take().and_then(|ch| ch.handle));
            }
            let _ = s.send_queue.push_pending_send_row(&pending);
        }
        self.cancel_and_wake_send_lane(replaced_handle, is_dm, clock, fx)
    }

    pub(crate) fn handle_delete_reaction(
        &mut self,
        reaction_id: UuidBytes,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Some(reaction) = self.store.fetch_reaction(reaction_id)? else {
            return Ok(());
        };
        let channel_id = if reaction.contact_id.is_none() {
            self.store
                .fetch_message(reaction.message_id)?
                .and_then(|m| m.channel_id)
        } else {
            None
        };
        self.with_sq(clock, fx, |this, cx| {
            this.purge_sends_into(SendPurgeFilter::Reaction { reaction_id }, cx)
        })?;
        for row in self.store.fetch_pending_sends_for_reaction(reaction_id)? {
            self.store.delete_pending_send(row.id)?;
        }
        if let Some(update) = self.store.delete_reaction(reaction_id)? {
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::ReactionDeleted {
                    radio_id: RadioId(reaction.radio_id),
                    reaction_id,
                    message_id: update.message_id,
                    summary: update.summary,
                    contact_id: reaction.contact_id,
                    channel_id,
                },
            ));
        }
        Ok(())
    }

    pub fn purge_sends(&mut self, filter: SendPurgeFilter, clock: EngineClock) -> AppRes<Fx> {
        let mut fx = Vec::new();
        self.with_sq(clock, &mut fx, |this, cx| this.purge_sends_into(filter, cx))?;
        Ok(fx)
    }

    pub(crate) fn purge_sends_into(&mut self, filter: SendPurgeFilter, cx: &mut Cx) -> AppRes {
        if let SendPurgeFilter::RoomConversation { room_membership_id } = filter {
            if let Some(s) = self.session_mut() {
                s.send_queue
                    .remove_recent_timed_out_ack_by_room(room_membership_id);
            }
            let had_active = self.session().is_some_and(|s| {
                s.send_queue
                    .active_dms
                    .values()
                    .any(|dm| dm.room_membership_id() == Some(room_membership_id))
            });
            let _ = self.drain_room_sends(
                Some(room_membership_id),
                false,
                Some((cx.clock, cx.sq)),
                cx.fx,
            );
            if had_active {
                self.pump_unacked_sends(cx)?;
            }
            return Ok(());
        }
        let mut cancel_handles = Vec::new();
        let mut pump_dm = false;
        let mut pump_channel = false;
        if let Some(s) = self.session_mut() {
            match filter {
                SendPurgeFilter::Message { message_id } => {
                    s.send_queue
                        .remove_recent_timed_out_ack_by_message(message_id);
                    s.send_queue
                        .dm_queue
                        .retain(|i| i.kind != DmItemKind::Message { message_id });
                    if s.send_queue.active_dms.get(&message_id).is_some_and(|dm| {
                        matches!(
                            &dm.target,
                            crate::send_dm::SendTarget::Dm { item, .. }
                                if item.kind == DmItemKind::Message { message_id }
                        )
                    }) && let Some(dm) = s.send_queue.active_dms.remove(&message_id)
                    {
                        cancel_handles.extend(dm.handle);
                        pump_dm = true;
                    }
                    s.send_queue
                        .channel_queue
                        .retain(|i| i.kind != ChannelItemKind::Message { message_id });
                    if s.send_queue
                        .active_channel
                        .as_ref()
                        .is_some_and(|ch| ch.item.kind == ChannelItemKind::Message { message_id })
                        && let Some(ch) = s.send_queue.active_channel.take()
                    {
                        cancel_handles.extend(ch.handle);
                        pump_channel = true;
                    }
                }
                SendPurgeFilter::Reaction { reaction_id } => {
                    s.send_queue
                        .dm_queue
                        .retain(|i| i.kind != DmItemKind::Reaction { reaction_id });
                    if s.send_queue.active_dms.get(&reaction_id).is_some_and(|dm| {
                        matches!(
                            &dm.target,
                            crate::send_dm::SendTarget::Dm { item, .. }
                                if item.kind == DmItemKind::Reaction { reaction_id }
                        )
                    }) && let Some(dm) = s.send_queue.active_dms.remove(&reaction_id)
                    {
                        cancel_handles.extend(dm.handle);
                        pump_dm = true;
                    }
                    s.send_queue
                        .channel_queue
                        .retain(|i| i.kind != ChannelItemKind::Reaction { reaction_id });
                    if s.send_queue
                        .active_channel
                        .as_ref()
                        .is_some_and(|ch| ch.item.kind == ChannelItemKind::Reaction { reaction_id })
                        && let Some(ch) = s.send_queue.active_channel.take()
                    {
                        cancel_handles.extend(ch.handle);
                        pump_channel = true;
                    }
                }
                SendPurgeFilter::DirectConversation { contact_id } => {
                    s.send_queue
                        .remove_recent_timed_out_ack_by_contact(contact_id);
                    s.send_queue.dm_queue.retain(|i| i.contact_id != contact_id);
                    let active_ids: Vec<UuidBytes> = s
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
                        if let Some(dm) = s.send_queue.active_dms.remove(&mid) {
                            cancel_handles.extend(dm.handle);
                            pump_dm = true;
                        }
                    }
                }
                SendPurgeFilter::ChannelConversation {
                    radio_id,
                    channel_id,
                } => {
                    if s.radio_id == radio_id {
                        s.send_queue
                            .channel_queue
                            .retain(|i| i.channel_id != channel_id);
                        if s.send_queue
                            .active_channel
                            .as_ref()
                            .is_some_and(|ch| ch.item.channel_id == channel_id)
                            && let Some(ch) = s.send_queue.active_channel.take()
                        {
                            cancel_handles.extend(ch.handle);
                            pump_channel = true;
                        }
                    }
                }
                SendPurgeFilter::RoomConversation { .. } => {}
            }
        }
        for h in cancel_handles {
            self.cancel_session_handle_into(h, cx.clock, cx.sq);
        }
        if pump_dm {
            self.pump_unacked_sends(cx)?;
        }
        if pump_channel {
            self.try_start_next_channel_send(cx)?;
        }
        Ok(())
    }

    pub(crate) fn fire_due_send_queue_timers(&mut self, clock: EngineClock, fx: &mut Fx) -> AppRes {
        self.with_sq(clock, fx, |this, cx| {
            this.fire_due_dm_timers(cx)?;
            this.fire_due_channel_send_timers(cx)
        })
    }

    pub(crate) fn drain_room_sends(
        &mut self,
        filter_mid: Option<UuidBytes>,
        emit_failed: bool,
        mut live_cancel: Option<(EngineClock, &mut Lq)>,
        fx: &mut Fx,
    ) -> Vec<UuidBytes> {
        let Some((active, queued)) = self.session_mut().map(|s| {
            let mut removed = Vec::new();
            s.send_queue.room_queue.retain(|item| {
                let drop = filter_mid.is_none_or(|mid| item.room_membership_id == mid);
                if drop {
                    removed.push((
                        item.room_membership_id,
                        item.message_id,
                        item.pending_send_id,
                    ));
                }
                !drop
            });
            let active_ids: Vec<UuidBytes> = s
                .send_queue
                .active_dms
                .iter()
                .filter_map(|(&mid, dm)| {
                    dm.room_membership_id()
                        .filter(|id| filter_mid.is_none_or(|f| *id == f))
                        .map(|_| mid)
                })
                .collect();
            let active: Vec<_> = active_ids
                .into_iter()
                .filter_map(|mid| s.send_queue.active_dms.remove(&mid))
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
            if let Some(rmid) = dm.room_membership_id() {
                out.push((rmid, dm.message_id, dm.pending_send_id()));
            }
        }
        out.into_iter()
            .map(|(sid, mid, ps_id)| {
                if let Some(ps_id) = ps_id {
                    let _ = self.store.delete_pending_send(ps_id);
                }
                if emit_failed {
                    emit_room_status(
                        fx,
                        sid,
                        mid,
                        RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Failed),
                    );
                }
                mid
            })
            .collect()
    }

    pub(crate) fn delete_pending_send_and_fail_if_orphaned(
        &mut self,
        pending_send_id: UuidBytes,
        message_id: UuidBytes,
        failed_status: MessageStatus,
        timestamp_updated: bool,
        fx: &mut Fx,
    ) -> AppRes<bool> {
        self.store.delete_pending_send(pending_send_id)?;
        if self.store.has_pending_send(message_id)? {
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
                    timestamp_updated,
                },
            ));
        }
        Ok(updated)
    }

    pub(crate) fn delete_pending_send_and_fail_reaction_if_orphaned(
        &mut self,
        pending_send_id: UuidBytes,
        reaction_id: UuidBytes,
        contact_id: Option<UuidBytes>,
        channel_id: Option<UuidBytes>,
        fx: &mut Fx,
    ) -> AppRes<bool> {
        self.store.delete_pending_send(pending_send_id)?;
        if self.store.has_pending_reaction_send(reaction_id)? {
            return Ok(false);
        }
        let Some(reaction) = self.store.fetch_reaction(reaction_id)? else {
            return Ok(false);
        };
        let Some(update) = self
            .store
            .update_reaction_status(reaction_id, ReactionStatus::OutgoingFailed)?
        else {
            return Ok(false);
        };
        if update.updated {
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::ReactionStatusResolved {
                    radio_id: RadioId(reaction.radio_id),
                    reaction_id,
                    message_id: update.message_id,
                    status: ReactionStatus::OutgoingFailed,
                    summary: update.summary,
                    contact_id,
                    channel_id,
                },
            ));
        }
        Ok(update.updated)
    }

    pub(crate) fn fail_all_in_flight_reactions(
        &mut self,
        reactions: Vec<InFlightReaction>,
        fx: &mut Fx,
    ) -> AppRes {
        for r in reactions {
            let _ = self.delete_pending_send_and_fail_reaction_if_orphaned(
                r.pending_send_id,
                r.reaction_id,
                r.contact_id,
                r.channel_id,
                fx,
            )?;
        }
        Ok(())
    }
}
