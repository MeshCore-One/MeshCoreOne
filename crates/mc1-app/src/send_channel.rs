use crate::engine::AppEngine;
use crate::error::{AppRes, CmdOut, Cx};
use crate::link_dispatch::CommandTag;
use crate::link_types::SessionError;
use crate::radio_link::CommandHandle;
use crate::send_queue::{QueuedChannelItem, enqueue_err_to_session, is_transport_error};
use crate::types::{
    CHANNEL_DATA_MIN_FIRMWARE_VERSION, EngineEffect, FLOOD_SCOPE_MIN_FIRMWARE_VERSION,
    UNSCOPED_FLOOD_SEND_MIN_FIRMWARE_VERSION,
};
use mc1_codecs::MonotonicMillis;
use mc1_codecs::media::{
    MAXIMUM_CHANNEL_DATA_BYTES, MessageTransport, classify_channel_datagram_for_transport,
    max_channel_text_bytes,
};
use mc1_store::backup::dto::{ChannelDto, MessageDto};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::mc1_log;
use mc1_store::store::ChannelFloodScope;
use mc1_store::store::messages::{MESSAGE_STATUS_PENDING, MESSAGE_STATUS_SENT};
use meshcore::{Command, ErrorCode, FloodScopeKey, derive_scope_key};
use tracing::Level;

#[derive(Clone)]
pub(crate) enum ChannelPayload {
    Text { text: String, timestamp: u32 },
    Datagram { data_type: u16, payload: Vec<u8> },
}

pub(crate) struct ActiveChannelSend {
    pub(crate) item: QueuedChannelItem,
    pub(crate) channel_id: UuidBytes,
    pub(crate) payload: ChannelPayload,
    pub(crate) timestamp_updated: bool,
    pub(crate) flood_scope: Option<FloodScopeKey>,
    pub(crate) pool_backoff_retries: u8,
    pub(crate) pool_backoff_deadline: Option<MonotonicMillis>,
    pub(crate) handle: Option<CommandHandle>,
}

fn resolve_outgoing_channel_transport(
    channel_index: u8,
    msg: &MessageDto,
    local_node_name: Option<&str>,
) -> MessageTransport {
    let sender = msg.sender_node_name.as_deref().or(local_node_name);
    MessageTransport::resolve(
        msg.transport_raw_value,
        Some(channel_index),
        true,
        &msg.text,
        None,
        sender,
        msg.deduplication_key.as_deref(),
    )
}

pub(crate) fn classify_outgoing_channel_datagram(
    channel_index: u8,
    fw: u8,
    msg: &MessageDto,
    local_node_name: Option<&str>,
    wire_ts: u32,
) -> Option<(u16, Vec<u8>)> {
    let transport = resolve_outgoing_channel_transport(channel_index, msg, local_node_name);
    if transport == MessageTransport::Text || fw < CHANNEL_DATA_MIN_FIRMWARE_VERSION {
        return None;
    }
    let sender = msg.sender_node_name.as_deref().or(local_node_name);
    classify_channel_datagram_for_transport(transport, &msg.text, wire_ts, None, sender)
}

fn resolve_channel_flood_scope(channel: &ChannelDto, fw: u8) -> Option<FloodScopeKey> {
    if fw < FLOOD_SCOPE_MIN_FIRMWARE_VERSION {
        return None;
    }
    match ChannelFloodScope::recompose(
        &channel.flood_scope_mode_raw_value,
        channel.region_scope.as_deref(),
    ) {
        ChannelFloodScope::AllRegions if fw >= UNSCOPED_FLOOD_SEND_MIN_FIRMWARE_VERSION => {
            Some(FloodScopeKey::Unscoped)
        }
        ChannelFloodScope::Region(region) => derive_scope_key(&region).map(FloodScopeKey::Key),
        _ => None,
    }
}

impl AppEngine {
    pub(crate) fn try_start_next_channel_send(&mut self, cx: &mut Cx) -> AppRes {
        if !self.is_connection_ready() {
            return Ok(());
        }
        loop {
            let Some((radio_id, fw, self_name, mut item)) = self.active.as_mut().and_then(|a| {
                let name = a.node_name().to_owned();
                let q = &mut a.send_queue;
                if q.active_channel.is_some() || q.channel_park_until.is_some() {
                    return None;
                }
                Some((
                    a.radio_id?,
                    a.firmware_version,
                    name,
                    q.channel_queue.pop_front()?,
                ))
            }) else {
                return Ok(());
            };
            if !self.store.has_pending_send(item.message_id)? {
                continue;
            }
            let Some(channel) = self
                .store
                .fetch_channel_by_index(radio_id.0, item.channel_index)?
            else {
                self.delete_pending_send_and_fail_if_orphaned(
                    item.pending_send_id,
                    item.message_id,
                    false,
                    cx.fx,
                )?;
                continue;
            };
            let Some((ps_id, bumps)) = self.store.prepare_pending_send_attempt(item.message_id)?
            else {
                continue;
            };
            item.pending_send_id = ps_id;
            let Some(msg) = self.store.fetch_message(item.message_id)? else {
                self.store.delete_pending_send(ps_id)?;
                continue;
            };
            let initial_ts = msg.timestamp;
            let transport = resolve_outgoing_channel_transport(
                item.channel_index,
                &msg,
                item.local_node_name.as_deref(),
            );
            let is_mesh_seq = transport == MessageTransport::ChannelDataMeshSeq
                && fw >= CHANNEL_DATA_MIN_FIRMWARE_VERSION;
            let wire_ts = if bumps > 1 {
                initial_ts
            } else if item.is_resend && is_mesh_seq && cx.clock.unix.0 == initial_ts {
                cx.clock.unix.0.wrapping_add(1)
            } else {
                cx.clock.unix.0
            };
            let datagram = classify_outgoing_channel_datagram(
                item.channel_index,
                fw,
                &msg,
                item.local_node_name.as_deref(),
                wire_ts,
            );
            let invalid = match &datagram {
                Some((_, p)) => {
                    fw < CHANNEL_DATA_MIN_FIRMWARE_VERSION || p.len() > MAXIMUM_CHANNEL_DATA_BYTES
                }
                None => {
                    (transport == MessageTransport::ChannelDataMcoImage
                        && fw < CHANNEL_DATA_MIN_FIRMWARE_VERSION)
                        || msg.text.len() > max_channel_text_bytes(&self_name)
                }
            };
            if invalid {
                self.delete_pending_send_and_fail_if_orphaned(
                    ps_id,
                    item.message_id,
                    false,
                    cx.fx,
                )?;
                continue;
            }
            if let Some((dt, ref df)) = datagram
                && let Some(dedup_key) = crate::sync_inbound_extras::channel_datagram_dedup_key(
                    item.channel_index,
                    dt,
                    df,
                )
                && msg.deduplication_key.as_deref() != Some(dedup_key.as_str())
            {
                self.store
                    .update_message_deduplication_key(item.message_id, &dedup_key)?;
            }
            if bumps == 1 {
                if item.is_resend {
                    self.store
                        .prepare_channel_message_resend(item.message_id, wire_ts)?;
                    cx.fx.push(EngineEffect::Push(
                        crate::types::PushEvent::HeardRepeatRecorded {
                            message_id: item.message_id,
                            count: 0,
                        },
                    ));
                } else {
                    self.store
                        .update_message_timestamp(item.message_id, wire_ts)?;
                    if wire_ts != initial_ts
                        && let Some((dt, ref df)) = datagram
                    {
                        let mut updated = msg.clone();
                        updated.timestamp = wire_ts;
                        self.harvest_datagram_paths(
                            radio_id,
                            &updated,
                            dt,
                            df,
                            f64::from(wire_ts),
                            cx.fx,
                        )?;
                    }
                }
            }
            let ch = ActiveChannelSend {
                timestamp_updated: wire_ts != initial_ts || (bumps > 1 && datagram.is_some()),
                payload: match datagram {
                    Some((data_type, payload)) => ChannelPayload::Datagram { data_type, payload },
                    None => ChannelPayload::Text {
                        text: msg.text,
                        timestamp: wire_ts,
                    },
                },
                item,
                channel_id: channel.id,
                flood_scope: resolve_channel_flood_scope(&channel, fw),
                pool_backoff_retries: 0,
                pool_backoff_deadline: None,
                handle: None,
            };
            return self.submit_channel_send(ch, cx);
        }
    }

    pub(crate) fn submit_channel_send(&mut self, mut ch: ActiveChannelSend, cx: &mut Cx) -> AppRes {
        ch.pool_backoff_deadline = None;
        let cmd = match ch.payload.clone() {
            ChannelPayload::Datagram { data_type, payload } => Command::SendChannelData {
                channel_index: ch.item.channel_index,
                data_type,
                payload: meshcore::Secret::new(payload),
                path: meshcore::MeshPath::flood(),
            },
            ChannelPayload::Text { text, timestamp } => Command::SendChannelMessage {
                channel: ch.item.channel_index,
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
                if let Some(a) = self.active.as_mut() {
                    a.send_queue.active_channel = Some(Box::new(ch));
                }
                Ok(())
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
        let Some((radio_id, mut ch)) = self.active.as_mut().and_then(|a| {
            let ch = a
                .send_queue
                .active_channel
                .take_if(|ch| ch.item.pending_send_id == ps_id)?;
            Some((a.radio_id, *ch))
        }) else {
            return Ok(());
        };
        ch.handle = None;
        if let Err(err) = out {
            return self.handle_channel_submit_error(ch, err, cx);
        }
        let mid = ch.item.message_id;
        self.store.delete_pending_send(ch.item.pending_send_id)?;
        let status_update = if !self.store.has_pending_send(mid)? {
            Some(
                self.store
                    .update_message_status_unless_delivered_with_reaction(
                        mid,
                        MESSAGE_STATUS_SENT,
                    )?,
            )
        } else {
            None
        };
        if ch.item.is_resend {
            let _ = self.store.increment_message_send_count(mid)?;
        }
        let _ = self
            .store
            .update_channel_last_message(ch.channel_id, Some(f64::from(cx.clock.unix.0)));
        if let Some(status_update) = status_update
            && status_update.updated
        {
            cx.fx.push(EngineEffect::Push(
                crate::types::PushEvent::MessageStatusResolved {
                    message_id: mid,
                    status: MESSAGE_STATUS_SENT,
                    round_trip_time: None,
                    timestamp_updated: ch.timestamp_updated,
                },
            ));
            if let (Some(radio_id), Some(admission)) = (radio_id, status_update.reaction) {
                crate::sync_inbound_extras::emit_reaction_committed(
                    cx.fx,
                    radio_id,
                    admission,
                    None,
                    Some(ch.item.channel_index),
                );
            }
        }
        if ch.item.is_resend {
            cx.fx
                .push(EngineEffect::Push(crate::types::PushEvent::MessageResent {
                    message_id: mid,
                }));
        }
        self.try_start_next_channel_send(cx)
    }

    fn handle_channel_submit_error(
        &mut self,
        mut ch: ActiveChannelSend,
        err: SessionError,
        cx: &mut Cx,
    ) -> AppRes {
        let is_datagram = matches!(ch.payload, ChannelPayload::Datagram { .. });
        let retryable_pool_err = if is_datagram {
            matches!(err, SessionError::DeviceError { code } if code == ErrorCode::TableFull.as_byte())
        } else {
            let valid_slot = self
                .active
                .as_ref()
                .is_some_and(|a| ch.item.channel_index < a.max_channels);
            valid_slot
                && matches!(err, SessionError::DeviceError { code } if code == ErrorCode::NotFound.as_byte())
        };
        if retryable_pool_err {
            if let Some(dl) =
                self.next_pool_backoff(&mut ch.pool_backoff_retries, cx.clock.monotonic)
            {
                ch.pool_backoff_deadline = Some(dl);
                if let Some(a) = self.active.as_mut() {
                    a.send_queue.active_channel = Some(Box::new(ch));
                }
                return Ok(());
            }
        } else if is_transport_error(&err) {
            if self
                .store
                .fetch_pending_sends_for_message(ch.item.message_id)?
                .iter()
                .any(|r| r.id == ch.item.pending_send_id)
            {
                let _ = self
                    .store
                    .update_message_status_unless_delivered_with_reaction(
                        ch.item.message_id,
                        MESSAGE_STATUS_PENDING,
                    )?;
                if let Some(a) = self.active.as_mut() {
                    a.send_queue.channel_queue.push_front(ch.item);
                    a.send_queue.channel_park_until = Some(Self::park_deadline_from(cx.clock));
                }
            }
            return Ok(());
        }
        self.delete_pending_send_and_fail_if_orphaned(
            ch.item.pending_send_id,
            ch.item.message_id,
            false,
            cx.fx,
        )?;
        self.try_start_next_channel_send(cx)
    }

    pub(crate) fn fire_due_channel_send_timers(&mut self, cx: &mut Cx) -> AppRes {
        if !self.is_connection_ready() {
            return Ok(());
        }
        if let Some(ch) = self.active.as_mut().and_then(|a| {
            a.send_queue
                .active_channel
                .take_if(|ch| {
                    ch.pool_backoff_deadline
                        .is_some_and(|dl| cx.clock.monotonic >= dl)
                })
                .map(|b| *b)
        }) {
            return self.submit_channel_send(ch, cx);
        }
        if self.active.as_mut().is_some_and(|a| {
            a.send_queue
                .channel_park_until
                .take_if(|dl| cx.clock.monotonic >= *dl)
                .is_some()
        }) {
            self.try_start_next_channel_send(cx)?;
        }
        Ok(())
    }
}
