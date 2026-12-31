use crate::engine::AppEngine;
use crate::error::{AppRes, CmdOut, Cx};
use crate::link_dispatch::CommandTag;
use crate::link_types::SessionError;
use crate::radio_link::CommandHandle;
use crate::send_queue::{ChannelItemKind, QueuedChannelItem, enqueue_err_to_session};
use crate::types::{
    CHANNEL_DATA_MIN_FIRMWARE_VERSION, EngineEffect, FLOOD_SCOPE_MIN_FIRMWARE_VERSION,
    UNSCOPED_FLOOD_SEND_MIN_FIRMWARE_VERSION,
};
use mc1_codecs::mcoimg::V4_SUBTYPE;
use mc1_codecs::media::{
    MAXIMUM_CHANNEL_DATA_BYTES, MCO_IMAGE_APP_DATA_TYPE, MESH_SEQ_APP_DATA_TYPE, MessageTransport,
    classify_channel_datagram_for_transport, decode_channel_app_data_envelope,
    encode_channel_app_data_envelope, max_channel_text_bytes,
};
use mc1_codecs::meshseq::FORMAT_BYTE as MESH_SEQ_FORMAT_BYTE;
use mc1_codecs::{MonotonicMillis, channel_datagram_dedup_key};
use mc1_store::FloodScope;
use mc1_store::backup::dto::{
    BroadcastDeliveryStatus, ChannelDto, MessageDto, MessagePayloadKind, MessageStatus,
    ReactionStatus,
};
use mc1_store::channel_slots::canonical_channel_secret;
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::codec::uuid_v5::unix_secs_to_ms;
use mc1_store::mc1_log;
use meshcore::{Command, ErrorCode, FloodScopeKey, derive_scope_key};
use tracing::Level;

#[derive(Clone)]
pub(crate) enum ChannelPayload {
    Text { text: String, timestamp: u32 },
    Datagram { data_type: u16, payload: Vec<u8> },
}

pub(crate) struct ActiveChannelSend {
    pub(crate) item: QueuedChannelItem,
    pub(crate) slot_index: u8,
    pub(crate) payload: ChannelPayload,
    pub(crate) timestamp_updated: bool,
    pub(crate) flood_scope: Option<FloodScopeKey>,
    pub(crate) pool_backoff_retries: u8,
    pub(crate) pool_backoff_deadline: Option<MonotonicMillis>,
    pub(crate) handle: Option<CommandHandle>,
    pub(crate) transmitted: bool,
}

fn resolve_outgoing_channel_transport(
    msg: &MessageDto,
    local_node_name: Option<&str>,
) -> MessageTransport {
    if msg.payload_kind != MessagePayloadKind::Text {
        return msg.payload_kind.to_transport();
    }
    let sender = msg.sender_node_name.as_deref().or(local_node_name);
    MessageTransport::resolve(
        msg.transport_raw_value,
        msg.channel_id.map(|_| 0u8),
        true,
        &msg.text,
        None,
        sender,
        msg.deduplication_key.as_deref(),
    )
}

fn rewrite_mesh_seq_datagram_wire_ts(blob: &[u8], wire_ts: u32) -> Option<Vec<u8>> {
    let (sender, app_payload) = decode_channel_app_data_envelope(blob)?;
    if app_payload.len() <= 5 || app_payload[0] != MESH_SEQ_FORMAT_BYTE {
        return None;
    }
    let mut next_app = app_payload.to_vec();
    next_app[1..5].copy_from_slice(&wire_ts.to_le_bytes());
    Some(encode_channel_app_data_envelope(&next_app, &sender))
}

fn refresh_mco_image_datagram_nonce(blob: &[u8], candidate_nonce: u8) -> Option<Vec<u8>> {
    let (sender, app_payload) = decode_channel_app_data_envelope(blob)?;
    if app_payload.len() <= 1 || app_payload[0] != V4_SUBTYPE {
        return None;
    }
    let mut next_app = app_payload.to_vec();
    let previous = next_app[1];
    next_app[1] = if candidate_nonce == previous {
        candidate_nonce.wrapping_add(1)
    } else {
        candidate_nonce
    };
    Some(encode_channel_app_data_envelope(&next_app, &sender))
}

pub(crate) fn classify_outgoing_channel_datagram(
    fw: u8,
    msg: &MessageDto,
    local_node_name: Option<&str>,
    wire_ts: u32,
) -> Option<(u16, Vec<u8>)> {
    let transport = resolve_outgoing_channel_transport(msg, local_node_name);
    if transport == MessageTransport::Text || fw < CHANNEL_DATA_MIN_FIRMWARE_VERSION {
        return None;
    }
    if let Some(blob) = msg.media_blob.as_deref() {
        return match transport {
            MessageTransport::ChannelDataMcoImage => Some((MCO_IMAGE_APP_DATA_TYPE, blob.to_vec())),
            MessageTransport::ChannelDataMeshSeq => Some((
                MESH_SEQ_APP_DATA_TYPE,
                rewrite_mesh_seq_datagram_wire_ts(blob, wire_ts)?,
            )),
            MessageTransport::Text => None,
        };
    }
    let sender = msg.sender_node_name.as_deref().or(local_node_name);
    classify_channel_datagram_for_transport(transport, &msg.text, wire_ts, None, sender)
}

fn resolve_channel_flood_scope(channel: &ChannelDto, fw: u8) -> Option<FloodScopeKey> {
    if fw < FLOOD_SCOPE_MIN_FIRMWARE_VERSION {
        return None;
    }
    match &channel.flood_scope {
        FloodScope::Unscoped if fw >= UNSCOPED_FLOOD_SEND_MIN_FIRMWARE_VERSION => {
            Some(FloodScopeKey::Unscoped)
        }
        FloodScope::Named(region) => derive_scope_key(region).map(FloodScopeKey::Key),
        _ => None,
    }
}

struct PreparedChannelPayload {
    wire_ts: u32,
    timestamp_updated: bool,
    payload: ChannelPayload,
    updated_media_blob: Option<Vec<u8>>,
    updated_dedup_key: Option<String>,
}

#[allow(clippy::too_many_arguments)]
fn prepare_outgoing_channel_payload(
    item: &QueuedChannelItem,
    msg: MessageDto,
    canonical_secret: &[u8; 16],
    fw: u8,
    self_name: &str,
    bumps: i64,
    now_unix: u32,
) -> Option<PreparedChannelPayload> {
    let initial_ts = msg.timestamp;
    let transport = resolve_outgoing_channel_transport(&msg, item.local_node_name.as_deref());
    let is_mesh_seq = transport == MessageTransport::ChannelDataMeshSeq
        && fw >= CHANNEL_DATA_MIN_FIRMWARE_VERSION;
    let wire_ts = if bumps > 1 {
        initial_ts
    } else if item.is_resend && is_mesh_seq && now_unix == initial_ts {
        now_unix.wrapping_add(1)
    } else {
        now_unix
    };
    let sender = msg
        .sender_node_name
        .as_deref()
        .or(item.local_node_name.as_deref());
    let datagram = if transport != MessageTransport::Text && fw >= CHANNEL_DATA_MIN_FIRMWARE_VERSION
    {
        match transport {
            MessageTransport::ChannelDataMcoImage => {
                let base_blob = if let Some(blob) = msg.media_blob.as_deref() {
                    blob.to_vec()
                } else {
                    classify_channel_datagram_for_transport(
                        transport, &msg.text, wire_ts, None, sender,
                    )?
                    .1
                };
                let payload = if item.refresh_mco_nonce && bumps == 1 {
                    refresh_mco_image_datagram_nonce(&base_blob, (now_unix & 0xFF) as u8)?
                } else {
                    base_blob
                };
                Some((MCO_IMAGE_APP_DATA_TYPE, payload))
            }
            MessageTransport::ChannelDataMeshSeq => {
                let payload = if let Some(blob) = msg.media_blob.as_deref() {
                    rewrite_mesh_seq_datagram_wire_ts(blob, wire_ts)?
                } else {
                    classify_channel_datagram_for_transport(
                        transport, &msg.text, wire_ts, None, sender,
                    )?
                    .1
                };
                Some((MESH_SEQ_APP_DATA_TYPE, payload))
            }
            MessageTransport::Text => None,
        }
    } else {
        None
    };
    let (payload, updated_media_blob, updated_dedup_key, is_datagram) = match datagram {
        Some((data_type, payload)) => {
            if payload.len() > MAXIMUM_CHANNEL_DATA_BYTES {
                return None;
            }
            let next_dedup = channel_datagram_dedup_key(canonical_secret, data_type, &payload);
            let updated_media_blob =
                (msg.media_blob.as_deref() != Some(payload.as_slice())).then(|| payload.clone());
            let updated_dedup_key = (msg.deduplication_key.as_deref() != Some(next_dedup.as_str()))
                .then_some(next_dedup);
            (
                ChannelPayload::Datagram { data_type, payload },
                updated_media_blob,
                updated_dedup_key,
                true,
            )
        }
        None => {
            if (transport != MessageTransport::Text
                && (fw < CHANNEL_DATA_MIN_FIRMWARE_VERSION && msg.text.is_empty()
                    || transport == MessageTransport::ChannelDataMcoImage))
                || msg.text.len() > max_channel_text_bytes(self_name)
            {
                return None;
            }
            (
                ChannelPayload::Text {
                    text: msg.text,
                    timestamp: wire_ts,
                },
                None,
                None,
                false,
            )
        }
    };
    Some(PreparedChannelPayload {
        wire_ts,
        timestamp_updated: wire_ts != initial_ts || (bumps > 1 && is_datagram),
        payload,
        updated_media_blob,
        updated_dedup_key,
    })
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ChannelSlotReadiness {
    SendNow,
    Defer,
    FailUnverified,
}

fn classify_channel_slot_readiness(
    slot_index: u8,
    max_channels: u8,
    slot_verified: bool,
    channel_verification_pending: bool,
    active_busy: bool,
) -> ChannelSlotReadiness {
    if slot_index < max_channels && !slot_verified {
        if channel_verification_pending {
            ChannelSlotReadiness::Defer
        } else {
            ChannelSlotReadiness::FailUnverified
        }
    } else if active_busy {
        ChannelSlotReadiness::Defer
    } else {
        ChannelSlotReadiness::SendNow
    }
}

impl AppEngine {
    pub(crate) fn try_start_next_channel_send(&mut self, cx: &mut Cx) -> AppRes {
        if !self.is_connection_ready() {
            return Ok(());
        }
        let mut scan_idx = 0usize;
        loop {
            let Some((
                radio_id,
                fw,
                max_channels,
                self_name,
                item,
                verified,
                channel_verification_pending,
                active_busy,
            )) = self.session().and_then(|s| {
                let item = s.send_queue.channel_queue.get(scan_idx)?.clone();
                Some((
                    s.radio_id,
                    s.firmware_version,
                    s.max_channels,
                    s.node_name().to_owned(),
                    item,
                    s.verified_slots.clone(),
                    s.sync.is_channel_sync_in_flight() || s.sync.channel_sync_retry.is_some(),
                    s.send_queue.active_channel.is_some(),
                ))
            })
            else {
                return Ok(());
            };
            let has_pending = match item.kind {
                ChannelItemKind::Message { message_id } => {
                    self.store.has_pending_send(message_id)?
                }
                ChannelItemKind::Reaction { reaction_id } => {
                    self.store.has_pending_reaction_send(reaction_id)?
                }
            };
            if !has_pending {
                if let Some(s) = self.session_for_mut(radio_id) {
                    let _ = s.send_queue.channel_queue.remove(scan_idx);
                }
                continue;
            }
            let channel = self
                .store
                .fetch_channel_by_id(item.channel_id)?
                .filter(|c| c.radio_id == radio_id.0);
            let Some((channel, slot_index)) = channel.and_then(|c| {
                let slot = c.slot_index?;
                Some((c, slot))
            }) else {
                if let Some(s) = self.session_for_mut(radio_id) {
                    let _ = s.send_queue.channel_queue.remove(scan_idx);
                }
                self.fail_queued_channel_item(&item, item.pending_send_id, false, cx.fx)?;
                continue;
            };
            match classify_channel_slot_readiness(
                slot_index,
                max_channels,
                verified.contains(&slot_index),
                channel_verification_pending,
                active_busy,
            ) {
                ChannelSlotReadiness::Defer => {
                    scan_idx += 1;
                    continue;
                }
                ChannelSlotReadiness::FailUnverified => {
                    if let Some(s) = self.session_for_mut(radio_id) {
                        let _ = s.send_queue.channel_queue.remove(scan_idx);
                    }
                    self.fail_queued_channel_item(&item, item.pending_send_id, false, cx.fx)?;
                    continue;
                }
                ChannelSlotReadiness::SendNow => {}
            }
            let Some(mut item) = self
                .session_for_mut(radio_id)
                .and_then(|s| s.send_queue.channel_queue.remove(scan_idx))
            else {
                return Ok(());
            };
            let flood_scope = resolve_channel_flood_scope(&channel, fw);
            match item.kind {
                ChannelItemKind::Message { message_id } => {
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
                    let Ok(canonical_secret) =
                        <[u8; 16]>::try_from(canonical_channel_secret(&channel.secret))
                    else {
                        self.delete_pending_send_and_fail_if_orphaned(
                            ps_id,
                            message_id,
                            MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Failed),
                            false,
                            cx.fx,
                        )?;
                        continue;
                    };
                    let Some(prepared) = prepare_outgoing_channel_payload(
                        &item,
                        msg,
                        &canonical_secret,
                        fw,
                        &self_name,
                        bumps,
                        cx.clock.unix.0,
                    ) else {
                        self.delete_pending_send_and_fail_if_orphaned(
                            ps_id,
                            message_id,
                            MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Failed),
                            false,
                            cx.fx,
                        )?;
                        continue;
                    };
                    match (
                        prepared.updated_media_blob.as_deref(),
                        prepared.updated_dedup_key.as_deref(),
                    ) {
                        (Some(blob), Some(dedup_key)) => {
                            self.store.update_message_media_blob_and_dedup_key(
                                message_id, blob, dedup_key,
                            )?;
                        }
                        (Some(blob), None) => {
                            let dedup_key = match &prepared.payload {
                                ChannelPayload::Datagram { data_type, .. } => {
                                    channel_datagram_dedup_key(&canonical_secret, *data_type, blob)
                                }
                                ChannelPayload::Text { .. } => String::new(),
                            };
                            if !dedup_key.is_empty() {
                                self.store.update_message_media_blob_and_dedup_key(
                                    message_id, blob, &dedup_key,
                                )?;
                            }
                        }
                        (None, Some(dedup_key)) => {
                            self.store
                                .update_message_deduplication_key(message_id, dedup_key)?;
                        }
                        (None, None) => {}
                    }
                    if bumps == 1 {
                        if item.is_resend {
                            self.store
                                .prepare_channel_message_resend(message_id, prepared.wire_ts)?;
                            cx.fx.push(EngineEffect::Push(
                                crate::types::PushEvent::HeardRepeatRecorded {
                                    message_id,
                                    count: 0,
                                },
                            ));
                        } else {
                            self.store
                                .update_message_timestamp(message_id, prepared.wire_ts)?;
                        }
                    }
                    let ch = ActiveChannelSend {
                        timestamp_updated: prepared.timestamp_updated,
                        payload: prepared.payload,
                        item,
                        slot_index,
                        flood_scope,
                        pool_backoff_retries: 0,
                        pool_backoff_deadline: None,
                        handle: None,
                        transmitted: false,
                    };
                    return self.submit_channel_send(ch, cx);
                }
                ChannelItemKind::Reaction { reaction_id } => {
                    let Some((ps_id, bumps)) =
                        self.store.prepare_pending_reaction_attempt(reaction_id)?
                    else {
                        continue;
                    };
                    item.pending_send_id = ps_id;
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
                    if reaction.raw_text.len() > max_channel_text_bytes(&self_name) {
                        self.delete_pending_send_and_fail_reaction_if_orphaned(
                            ps_id,
                            reaction_id,
                            None,
                            Some(item.channel_id),
                            cx.fx,
                        )?;
                        continue;
                    }
                    let ch = ActiveChannelSend {
                        timestamp_updated: false,
                        payload: ChannelPayload::Text {
                            text: reaction.raw_text,
                            timestamp: cx.clock.unix.0,
                        },
                        item,
                        slot_index,
                        flood_scope,
                        pool_backoff_retries: 0,
                        pool_backoff_deadline: None,
                        handle: None,
                        transmitted: false,
                    };
                    return self.submit_channel_send(ch, cx);
                }
            }
        }
    }

    fn fail_queued_channel_item(
        &mut self,
        item: &QueuedChannelItem,
        pending_send_id: UuidBytes,
        timestamp_updated: bool,
        fx: &mut crate::error::Fx,
    ) -> AppRes {
        match item.kind {
            ChannelItemKind::Message { message_id } => {
                let _ = self.delete_pending_send_and_fail_if_orphaned(
                    pending_send_id,
                    message_id,
                    MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Failed),
                    timestamp_updated,
                    fx,
                )?;
            }
            ChannelItemKind::Reaction { reaction_id } => {
                let _ = self.delete_pending_send_and_fail_reaction_if_orphaned(
                    pending_send_id,
                    reaction_id,
                    None,
                    Some(item.channel_id),
                    fx,
                )?;
            }
        }
        Ok(())
    }

    pub(crate) fn submit_channel_send(&mut self, mut ch: ActiveChannelSend, cx: &mut Cx) -> AppRes {
        ch.pool_backoff_deadline = None;
        ch.transmitted = false;
        let cmd = match ch.payload.clone() {
            ChannelPayload::Datagram { data_type, payload } => Command::SendChannelData {
                channel_index: ch.slot_index,
                data_type,
                payload: meshcore::Secret::new(payload),
                path: meshcore::MeshPath::flood(),
            },
            ChannelPayload::Text { text, timestamp } => Command::SendChannelMessage {
                channel: ch.slot_index,
                text: meshcore::Secret::new(text),
                timestamp_secs: timestamp,
            },
        };
        let tag = CommandTag::SendChannel {
            pending_send_id: ch.item.pending_send_id,
        };
        match self.enqueue_scoped_command_into(tag, cmd, ch.flood_scope, cx.clock, cx.sq) {
            Ok(handle) => {
                ch.handle = Some(handle);
                if let Some(s) = self.session_mut() {
                    if s.is_ready() {
                        s.send_queue.timers_armed = true;
                    }
                    s.send_queue.active_channel = Some(Box::new(ch));
                }
                self.mark_dispatched_pending_sends()
            }
            Err(err) => {
                mc1_log!(Level::WARN, "failed to enqueue channel send command", pub error = %err);
                self.handle_channel_submit_error(ch, enqueue_err_to_session(err), cx)
            }
        }
    }

    pub(crate) fn on_send_channel_submit_finished(
        &mut self,
        ps_id: UuidBytes,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        let Some((radio_id, mut ch)) = self.session_mut().and_then(|s| {
            let ch = s
                .send_queue
                .active_channel
                .take_if(|ch| ch.item.pending_send_id == ps_id)?;
            Some((s.radio_id, *ch))
        }) else {
            return Ok(());
        };
        ch.handle = None;
        self.mark_dispatched_pending_sends()?;
        if let Err(err) = out {
            return self.handle_channel_submit_error(ch, err, cx);
        }
        self.store.delete_pending_send(ch.item.pending_send_id)?;
        match ch.item.kind {
            ChannelItemKind::Message { message_id: mid } => {
                let sent_status = MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent);
                let status_update = if !self.store.has_pending_send(mid)? {
                    Some(
                        self.store
                            .update_message_status_unless_delivered_with_reaction(
                                mid,
                                sent_status,
                            )?,
                    )
                } else {
                    None
                };
                if ch.item.is_resend {
                    let _ = self.store.increment_message_send_count(mid)?;
                }
                let _ = self.store.update_channel_last_message(
                    ch.item.channel_id,
                    Some(unix_secs_to_ms(cx.clock.unix.0)),
                );
                if let Some(status_update) = status_update
                    && status_update.updated
                {
                    cx.fx.push(EngineEffect::Push(
                        crate::types::PushEvent::MessageStatusResolved {
                            message_id: mid,
                            status: sent_status,
                            round_trip_time: None,
                            timestamp_updated: ch.timestamp_updated,
                        },
                    ));
                    if let Some(admission) = status_update.reaction {
                        crate::sync_inbound_extras::emit_reaction_committed(
                            cx.fx,
                            radio_id,
                            admission,
                            None,
                            Some(ch.item.channel_id),
                        );
                    }
                }
                if ch.item.is_resend {
                    cx.fx
                        .push(EngineEffect::Push(crate::types::PushEvent::MessageResent {
                            message_id: mid,
                        }));
                }
            }
            ChannelItemKind::Reaction { reaction_id } => {
                if !self.store.has_pending_reaction_send(reaction_id)?
                    && let Some(update) = self
                        .store
                        .update_reaction_status(reaction_id, ReactionStatus::OutgoingSent)?
                    && update.updated
                {
                    cx.fx.push(EngineEffect::Push(
                        crate::types::PushEvent::ReactionStatusResolved {
                            radio_id,
                            reaction_id,
                            message_id: update.message_id,
                            status: ReactionStatus::OutgoingSent,
                            summary: update.summary,
                            contact_id: None,
                            channel_id: Some(ch.item.channel_id),
                        },
                    ));
                }
            }
        }
        self.try_start_next_channel_send(cx)
    }
}

enum ChannelSubmitErrorKind {
    TxPacketPoolExhausted,
    Terminal,
}

fn classify_channel_submit_error(
    is_datagram: bool,
    slot_index: u8,
    max_channels: Option<u8>,
    err: &SessionError,
) -> ChannelSubmitErrorKind {
    let pool_exhausted = if is_datagram {
        matches!(err, SessionError::DeviceError { code } if *code == ErrorCode::TableFull.as_byte())
    } else {
        max_channels.is_some_and(|max| slot_index < max)
            && matches!(err, SessionError::DeviceError { code } if *code == ErrorCode::NotFound.as_byte())
    };
    if pool_exhausted {
        ChannelSubmitErrorKind::TxPacketPoolExhausted
    } else {
        ChannelSubmitErrorKind::Terminal
    }
}

impl AppEngine {
    fn handle_channel_submit_error(
        &mut self,
        mut ch: ActiveChannelSend,
        err: SessionError,
        cx: &mut Cx,
    ) -> AppRes {
        let is_datagram = matches!(ch.payload, ChannelPayload::Datagram { .. });
        let max_channels = self.session().map(|s| s.max_channels);
        match classify_channel_submit_error(is_datagram, ch.slot_index, max_channels, &err) {
            ChannelSubmitErrorKind::TxPacketPoolExhausted => {
                if let Some(dl) =
                    self.next_pool_backoff(&mut ch.pool_backoff_retries, cx.clock.monotonic)
                {
                    ch.pool_backoff_deadline = Some(dl);
                    ch.transmitted = false;
                    let _ = self
                        .store
                        .reset_pending_send_transmitted(ch.item.pending_send_id)?;
                    if let Some(s) = self.session_mut() {
                        s.send_queue.active_channel = Some(Box::new(ch));
                    }
                    return Ok(());
                }
            }
            ChannelSubmitErrorKind::Terminal => {}
        }
        self.fail_queued_channel_item(&ch.item, ch.item.pending_send_id, false, cx.fx)?;
        self.try_start_next_channel_send(cx)
    }

    pub(crate) fn fire_due_channel_send_timers(&mut self, cx: &mut Cx) -> AppRes {
        if !self.is_connection_ready() {
            return Ok(());
        }
        if let Some(ch) = self.session_mut().and_then(|s| {
            s.send_queue
                .active_channel
                .take_if(|ch| {
                    ch.pool_backoff_deadline
                        .is_some_and(|dl| cx.clock.monotonic >= dl)
                })
                .map(|b| *b)
        }) {
            return self.submit_channel_send(ch, cx);
        }
        Ok(())
    }
}
