use crate::engine::AppEngine;
use crate::error::{AppEngineError, AppRes, CmdOut, Cx, Fx, Lq, OpError, push_ok};
use crate::link_dispatch::CommandTag;
use crate::link_types::{MeshRequestPriority, SessionError};
use crate::radio_link::{CommandHandle, CommandOutput, RouteRepairPolicy};
use crate::remote_ops::LookupFailure;
use crate::secret_store::RemoteOpId;
use crate::send_queue::QueuedRoomSend;
use crate::types::{EngineClock, EngineEffect};
use mc1_codecs::media::{clean_mesh_seq_text, parse_channel_mesh_seq};
use mc1_codecs::{MonotonicMillis, PublicKey, RadioId, room_message_dedup_key};
use mc1_store::backup::dto::{
    BroadcastDeliveryStatus, RemoteNodeSessionDto, RoomMessageDto, RoomMessageStatus,
};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::mc1_log;
use mc1_store::store::rooms::{
    REMOTE_NODE_ROLE_ROOM_SERVER, ROOM_PERMISSION_GUEST, ROOM_PERMISSION_READ_WRITE,
};
use meshcore::{Command, ContactMessage, ContactType, StatusResponse};
use std::collections::BTreeMap;
use tracing::Level;

const ROOM_MAX_POST_FRAME_BYTES: usize = 160;
const ROOM_POST_HEADER_BYTES: usize = 9;
const NUL_BYTE_LEN: usize = 1;
pub const ROOM_MAX_POST_TEXT_LEN: usize =
    ROOM_MAX_POST_FRAME_BYTES - ROOM_POST_HEADER_BYTES - NUL_BYTE_LEN;
const _: () = assert!(ROOM_MAX_POST_TEXT_LEN == 150);

pub const ROOM_INITIAL_SEND_ATTEMPTS: u8 = 4;
pub const ROOM_FALLBACK_SEND_ATTEMPTS: u8 = 1;
pub const ROOM_TOTAL_SEND_ATTEMPTS: u8 = ROOM_INITIAL_SEND_ATTEMPTS + ROOM_FALLBACK_SEND_ATTEMPTS;
pub const ROOM_KEEP_ALIVE_INTERVAL_MS: u64 = 90_000;
pub const ROOM_VIEW_ENTRY_POKE_COOLDOWN_MS: u64 = 30_000;
const ROOM_AUTHOR_PREFIX_LEN: usize = 4;
const MAX_SAFE_WIRE_ATTEMPT_OFFSET: u8 = u8::MAX - 1 - ROOM_TOTAL_SEND_ATTEMPTS;

const fn next_retry_wire_attempt_offset(next_retry: i64) -> u8 {
    if next_retry <= 0 {
        return 0;
    }
    let product = (next_retry as u64).saturating_mul(ROOM_TOTAL_SEND_ATTEMPTS as u64);
    if product >= MAX_SAFE_WIRE_ATTEMPT_OFFSET as u64 {
        MAX_SAFE_WIRE_ATTEMPT_OFFSET
    } else {
        product as u8
    }
}

fn flood_safe_room_keep_alive(public_key: PublicKey) -> Command {
    Command::RequestStatus {
        public_key: public_key.0,
    }
}

pub(crate) fn emit_room_status(
    fx: &mut Fx,
    session_id: UuidBytes,
    message_id: UuidBytes,
    status: RoomMessageStatus,
) {
    fx.push(EngineEffect::Push(
        crate::types::PushEvent::RoomMessageStatusUpdated {
            session_id,
            message_id,
            status,
        },
    ));
}

pub(crate) fn emit_room_refresh(
    fx: &mut Fx,
    op_id: RemoteOpId,
    session_id: UuidBytes,
    result: Result<(), OpError>,
) -> AppRes {
    push_ok(
        fx,
        EngineEffect::Op(crate::types::OpCompletion::RoomRefreshCompleted {
            op_id,
            session_id,
            result,
        }),
    )
}

pub(crate) struct ActiveRoomKeepAlive {
    pub(crate) session_id: UuidBytes,
    pub(crate) public_key: PublicKey,
    pub(crate) handle: Option<CommandHandle>,
    pub(crate) next_tick_mono: Option<MonotonicMillis>,
}

#[derive(Default)]
pub(crate) struct RoomServerState {
    pub(crate) active_room_session: Option<UuidBytes>,
    pub(crate) keep_alive: Option<ActiveRoomKeepAlive>,
    pub(crate) last_status_poke_mono: BTreeMap<UuidBytes, MonotonicMillis>,
    pub(crate) manual_refreshes: BTreeMap<RemoteOpId, (UuidBytes, CommandHandle)>,
}

impl RoomServerState {
    pub(crate) fn next_deadline(&self, is_in_foreground: bool) -> Option<MonotonicMillis> {
        is_in_foreground
            .then(|| self.keep_alive.as_ref().and_then(|k| k.next_tick_mono))
            .flatten()
    }
}

pub(crate) fn room_can_post(s: &RemoteNodeSessionDto, rid: RadioId) -> Result<(), OpError> {
    if s.radio_id != rid.0 || s.role != REMOTE_NODE_ROLE_ROOM_SERVER {
        Err(OpError::SessionNotFound)
    } else if s.permission_level < ROOM_PERMISSION_READ_WRITE {
        Err(OpError::PermissionDenied)
    } else {
        Ok(())
    }
}

pub fn prepare_room_post_text(text: &str) -> Result<String, OpError> {
    let prepared = if parse_channel_mesh_seq(text).is_some() {
        clean_mesh_seq_text(text)
    } else {
        text.to_owned()
    };
    if prepared.len() > ROOM_MAX_POST_TEXT_LEN {
        return Err(OpError::MessageTooLong);
    }
    Ok(prepared)
}

pub fn next_monotonic_room_wire_timestamp(now_unix: u32, previous: Option<u32>) -> u32 {
    previous.map_or(now_unix, |prev| now_unix.max(prev.saturating_add(1)))
}

impl AppEngine {
    fn require_room_session(
        &self,
        sid: UuidBytes,
        require_contact: bool,
    ) -> Result<(RadioId, RemoteNodeSessionDto, PublicKey), LookupFailure> {
        let (rid, s) = self.require_active_session(sid)?;
        if s.role != REMOTE_NODE_ROLE_ROOM_SERVER {
            return Err(LookupFailure::Op(OpError::InvalidResponse));
        }
        let pk = <[u8; 32]>::try_from(s.public_key.as_slice())
            .map(PublicKey)
            .map_err(|_| LookupFailure::Op(OpError::SessionNotFound))?;
        if require_contact {
            let missing = self
                .store
                .fetch_contact_without_avatar_by_public_key(rid.0, &pk.0)
                .map_err(|e| LookupFailure::Fatal(AppEngineError::Storage(e)))?
                .is_none();
            if missing {
                return Err(LookupFailure::Op(OpError::ContactNotFound));
            }
        }
        Ok((rid, s, pk))
    }

    pub(crate) fn self_author_prefix(&self) -> Vec<u8> {
        self.active.as_ref().and_then(|a| a.public_key).map_or_else(
            || vec![0u8; ROOM_AUTHOR_PREFIX_LEN],
            |pk| pk.0[..ROOM_AUTHOR_PREFIX_LEN].to_vec(),
        )
    }

    fn schedule_keep_alive_after(&mut self, sid: UuidBytes, pk: PublicKey, base: MonotonicMillis) {
        if !self.is_in_foreground {
            return;
        }
        if let Some(a) = self.active.as_mut()
            && a.rooms.active_room_session == Some(sid)
        {
            let next = MonotonicMillis(base.0.saturating_add(ROOM_KEEP_ALIVE_INTERVAL_MS));
            a.rooms.keep_alive = Some(ActiveRoomKeepAlive {
                session_id: sid,
                public_key: pk,
                handle: None,
                next_tick_mono: Some(next),
            });
        }
    }

    pub(crate) fn persist_room_status(
        &self,
        sid: UuidBytes,
        public_key: &[u8],
        status: &StatusResponse,
        now_secs: f64,
    ) -> AppRes {
        let _ = self.store.update_room_activity(sid, None, now_secs);
        let metrics = crate::remote_admin::status_to_metrics(status);
        let _ = self.store.record_node_status_snapshot(
            public_key,
            Some(&metrics),
            None,
            None,
            None,
            now_secs,
        )?;
        Ok(())
    }

    fn enqueue_room_status(
        &mut self,
        sid: UuidBytes,
        manual: Option<RemoteOpId>,
        pk: PublicKey,
        cx: &mut Cx,
    ) -> Result<CommandHandle, OpError> {
        let prio = if manual.is_some() {
            MeshRequestPriority::Interactive
        } else {
            MeshRequestPriority::Background
        };
        let tag = CommandTag::RoomStatus {
            session_id: sid,
            manual,
        };
        let cmd = flood_safe_room_keep_alive(pk);
        let h = self
            .enqueue_mesh_command_into(
                tag,
                cmd,
                prio,
                Some(ContactType::Room),
                RouteRepairPolicy::None,
                cx.clock,
                cx.sq,
            )
            .map_err(|_| OpError::NotConnected)?;
        if let Some(a) = self.active.as_mut() {
            a.rooms
                .last_status_poke_mono
                .insert(sid, cx.clock.monotonic);
        }
        Ok(h)
    }

    pub(crate) fn handle_leave_room(
        &mut self,
        op_id: RemoteOpId,
        sid: UuidBytes,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let (_, s, pk) = match self.require_room_session(sid, false) {
            Ok(v) => v,
            Err(e) => {
                return e.handle(|err| {
                    fx.push(EngineEffect::Op(crate::types::OpCompletion::RoomLeft {
                        op_id,
                        session_id: sid,
                        result: Err(err),
                    }));
                });
            }
        };
        self.mark_session_disconnected(sid);
        fx.push(EngineEffect::Push(
            crate::types::PushEvent::RemoteSessionUpdated {
                session_id: sid,
                is_connected: false,
                permission_level: s.permission_level,
            },
        ));
        self.with_sq(clock, fx, |this, cx| {
            let cmd = Command::SendLogout { destination: pk.0 };
            if let Err(err) =
                this.enqueue_command_into(CommandTag::FireAndForget(None), cmd, cx.clock, cx.sq)
            {
                mc1_log!(Level::WARN, "failed to enqueue room logout frame", pub error = %err);
            }
            this.remove_remote_node_session_internal(sid, cx)
        })?;
        fx.push(EngineEffect::Op(crate::types::OpCompletion::RoomLeft {
            op_id,
            session_id: sid,
            result: Ok(()),
        }));
        Ok(())
    }

    pub(crate) fn activate_room_keep_alive_into(&mut self, sid: UuidBytes, cx: &mut Cx) -> AppRes {
        if !self.is_in_foreground {
            return Ok(());
        }
        let pk = match self.require_room_session(sid, false) {
            Ok((_, _, pk)) => pk,
            Err(e) => return e.handle(|_| {}),
        };
        let recent = self.active.as_ref().and_then(|a| {
            a.rooms
                .last_status_poke_mono
                .get(&sid)
                .copied()
                .filter(|t| {
                    cx.clock.monotonic.0.saturating_sub(t.0) < ROOM_VIEW_ENTRY_POKE_COOLDOWN_MS
                })
        });
        if let Some(last) = recent {
            self.schedule_keep_alive_after(sid, pk, last);
            Ok(())
        } else {
            self.start_keep_alive_tick(sid, pk, cx)
        }
    }

    pub(crate) fn handle_set_active_room_session(
        &mut self,
        session_id: Option<UuidBytes>,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        self.with_sq(clock, fx, |this, cx| {
            this.stop_active_keep_alive_into(cx);
            if let Some(a) = this.active.as_mut() {
                a.rooms.active_room_session = None;
            }
            let Some(sid) = session_id else {
                return Ok(());
            };
            if let Err(e) = this.require_room_session(sid, false) {
                return e.handle(|_| {});
            }
            if let Some(a) = this.active.as_mut() {
                a.rooms.active_room_session = Some(sid);
            }
            this.activate_room_keep_alive_into(sid, cx)
        })
    }

    pub(crate) fn handle_refresh_room_messages(
        &mut self,
        op_id: RemoteOpId,
        sid: UuidBytes,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let (_, _, pk) = match self.require_room_session(sid, true) {
            Ok(v) => v,
            Err(e) => {
                return e.handle(|err| {
                    let _ = emit_room_refresh(fx, op_id, sid, Err(err));
                });
            }
        };
        if self.has_active_op(op_id) {
            return emit_room_refresh(fx, op_id, sid, Err(OpError::Busy));
        }
        self.with_sq(clock, fx, |this, cx| {
            match this.enqueue_room_status(sid, Some(op_id), pk, cx) {
                Ok(handle) => {
                    if let Some(a) = this.active.as_mut() {
                        a.rooms.manual_refreshes.insert(op_id, (sid, handle));
                    }
                    Ok(())
                }
                Err(err) => emit_room_refresh(cx.fx, op_id, sid, Err(err)),
            }
        })
    }

    fn start_keep_alive_tick(&mut self, sid: UuidBytes, pk: PublicKey, cx: &mut Cx) -> AppRes {
        let pk = match self.require_room_session(sid, true) {
            Ok((_, _, k)) => k,
            Err(LookupFailure::Op(err)) => {
                return self.handle_keep_alive_error(sid, pk, err, cx.clock, cx.fx);
            }
            Err(LookupFailure::Fatal(e)) => return Err(e),
        };
        if self
            .active
            .as_ref()
            .is_some_and(|a| a.rooms.manual_refreshes.values().any(|&(s, _)| s == sid))
        {
            self.schedule_keep_alive_after(sid, pk, cx.clock.monotonic);
            return Ok(());
        }
        match self.enqueue_room_status(sid, None, pk, cx) {
            Ok(handle) => {
                if let Some(a) = self.active.as_mut() {
                    a.rooms.keep_alive = Some(ActiveRoomKeepAlive {
                        session_id: sid,
                        public_key: pk,
                        handle: Some(handle),
                        next_tick_mono: None,
                    });
                }
                Ok(())
            }
            Err(err) => self.handle_keep_alive_error(sid, pk, err, cx.clock, cx.fx),
        }
    }

    pub(crate) fn on_room_status_finished(
        &mut self,
        sid: UuidBytes,
        manual: Option<RemoteOpId>,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        let res = match out {
            Ok(CommandOutput::Status(status)) => {
                if let Some(a) = self.active.as_mut() {
                    a.rooms
                        .last_status_poke_mono
                        .insert(sid, cx.clock.monotonic);
                }
                let now_secs = f64::from(cx.clock.unix.0);
                if let Some(session) = self.store.fetch_remote_node_session_by_id(sid)? {
                    self.persist_room_status(sid, &session.public_key, &status, now_secs)?;
                } else {
                    let _ = self.store.update_room_activity(sid, None, now_secs);
                }
                Ok(())
            }
            Ok(_) => Err(OpError::InvalidResponse),
            Err(SessionError::Cancelled) if manual.is_none() => {
                if let Some(a) = self.active.as_mut() {
                    let _ = a
                        .rooms
                        .keep_alive
                        .take_if(|k| k.session_id == sid && k.handle.is_some());
                }
                return Ok(());
            }
            Err(err) => Err(OpError::from_session_error(err)),
        };
        if let Some(op_id) = manual {
            let Some((sid, _)) = self
                .active
                .as_mut()
                .and_then(|a| a.rooms.manual_refreshes.remove(&op_id))
            else {
                return Ok(());
            };
            return emit_room_refresh(cx.fx, op_id, sid, res);
        }
        let Some(ka) = self.active.as_mut().and_then(|a| {
            a.rooms
                .keep_alive
                .take_if(|k| k.session_id == sid && k.handle.is_some())
        }) else {
            return Ok(());
        };
        match res {
            Ok(()) => {
                self.schedule_keep_alive_after(sid, ka.public_key, cx.clock.monotonic);
                Ok(())
            }
            Err(err) => self.handle_keep_alive_error(sid, ka.public_key, err, cx.clock, cx.fx),
        }
    }

    fn handle_keep_alive_error(
        &mut self,
        sid: UuidBytes,
        pk: PublicKey,
        error: OpError,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        match error {
            OpError::Cancelled | OpError::SessionNotFound => {}
            OpError::ContactNotFound | OpError::PermissionDenied => {
                let perm = self
                    .store
                    .fetch_remote_node_session_by_id(sid)?
                    .map_or(ROOM_PERMISSION_GUEST, |s| s.permission_level);
                self.mark_session_disconnected(sid);
                fx.push(EngineEffect::Push(
                    crate::types::PushEvent::RemoteSessionUpdated {
                        session_id: sid,
                        is_connected: false,
                        permission_level: perm,
                    },
                ));
            }
            _ => self.schedule_keep_alive_after(sid, pk, clock.monotonic),
        }
        Ok(())
    }

    pub(crate) fn stop_active_keep_alive_into(&mut self, cx: &mut Cx) {
        if let Some(h) = self
            .active
            .as_mut()
            .and_then(|a| a.rooms.keep_alive.take().and_then(|k| k.handle))
        {
            self.cancel_session_handle_into(h, cx.clock, cx.sq);
        }
    }

    pub(crate) fn advance_room_wire_ts(&mut self, pk: PublicKey, ts: u32) {
        if let Some(a) = self.active.as_mut() {
            a.send_queue.advance_room_wire_ts(pk, ts);
        }
    }

    fn resolve_room_wire_ts_watermark(
        &mut self,
        rid: RadioId,
        session: &RemoteNodeSessionDto,
        pk: PublicKey,
    ) -> AppRes<Option<u32>> {
        let needs_seed = self
            .active
            .as_ref()
            .is_some_and(|a| !a.send_queue.seeded_room_wire_ts.contains(&pk));
        if needs_seed {
            let persisted_msg_ts = self.store.fetch_room_max_wire_timestamp(rid.0, &pk.0)?;
            let login_ts = session
                .last_connected_date
                .filter(|d| d.is_finite() && *d >= 0.0 && *d <= f64::from(u32::MAX))
                .map(|d| d as u32);
            let seeded = match (persisted_msg_ts, login_ts) {
                (Some(a), Some(b)) => Some(a.max(b)),
                (Some(a), None) | (None, Some(a)) => Some(a),
                (None, None) => None,
            };
            if let Some(a) = self.active.as_mut() {
                if let Some(ts) = seeded {
                    a.send_queue.advance_room_wire_ts(pk, ts);
                }
                a.send_queue.seeded_room_wire_ts.insert(pk);
            }
        }
        Ok(self
            .active
            .as_ref()
            .and_then(|a| a.send_queue.last_room_wire_ts.get(&pk).copied()))
    }

    pub(crate) fn stage_room_post(
        &mut self,
        op_id: RemoteOpId,
        mid: UuidBytes,
        new_post: Option<(UuidBytes, String)>,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let rej = |fx: &mut Fx, session_id, error| {
            fx.push(EngineEffect::Op(
                crate::types::OpCompletion::RoomSendRejected {
                    op_id,
                    session_id,
                    message_id: mid,
                    error,
                },
            ));
            Ok(())
        };
        let busy = self
            .active
            .as_ref()
            .is_some_and(|a| a.send_queue.has_in_flight_room_message(mid));
        let item = if let Some((sid, text)) = new_post {
            let (rid, s, pk) = match self.require_room_session(sid, false) {
                Ok(v) => v,
                Err(e) => {
                    return e.handle(|err| {
                        let _ = rej(fx, sid, err);
                    });
                }
            };
            if let Err(e) = room_can_post(&s, rid) {
                return rej(fx, sid, e);
            }
            let prepared = match prepare_room_post_text(&text) {
                Ok(p) => p,
                Err(e) => return rej(fx, sid, e),
            };
            if busy || self.store.fetch_room_message(mid)?.is_some() {
                return rej(fx, sid, OpError::Busy);
            }
            let prefix = self.self_author_prefix();
            let prev = self.resolve_room_wire_ts_watermark(rid, &s, pk)?;
            let now_unix = self.effective_room_wire_now(clock);
            let ts = next_monotonic_room_wire_timestamp(now_unix, prev);
            self.advance_room_wire_ts(pk, ts);
            let dto = RoomMessageDto {
                admitted_seq: 0,
                id: mid,
                session_id: sid,
                author_key_prefix: prefix.clone(),
                author_name: Some("Me".to_owned()),
                text: prepared.clone(),
                timestamp: ts,
                created_at: f64::from(ts),
                is_from_self: true,
                deduplication_key: room_message_dedup_key(ts, &prefix, &prepared),
                status: RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Pending),
                ack_code: None,
                round_trip_time: None,
                retry_attempt: 0,
                max_retry_attempts: i64::from(ROOM_TOTAL_SEND_ATTEMPTS),
                failure_seen: false,
                has_inline_media: mc1_codecs::media::has_inline_media_text(&prepared),
            };
            let _ = self.store.insert_outgoing_room_message(&dto)?;
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::RoomMessageCommitted {
                    radio_id: rid,
                    session_id: sid,
                    message_id: mid,
                    is_from_self: true,
                },
            ));
            QueuedRoomSend {
                pending_send_id: None,
                session_id: sid,
                message_id: mid,
                text: prepared,
                wire_timestamp: ts,
                wire_attempt_offset: 0,
            }
        } else {
            let rid = match self.require_ready_radio_id() {
                Ok(r) => r,
                Err(e) => return rej(fx, [0; 16], e),
            };
            if busy {
                return rej(fx, [0; 16], OpError::Busy);
            }
            let Some(ex) = self.store.fetch_room_message(mid)? else {
                return rej(fx, [0; 16], OpError::SessionNotFound);
            };
            if !ex.status.is_failed() {
                return rej(fx, ex.session_id, OpError::InvalidResponse);
            }
            let Some(s) = self.store.fetch_remote_node_session_by_id(ex.session_id)? else {
                return rej(fx, ex.session_id, OpError::SessionNotFound);
            };
            if let Err(e) = room_can_post(&s, rid) {
                return rej(fx, ex.session_id, e);
            }
            let Ok(pk) = <[u8; 32]>::try_from(s.public_key.as_slice()).map(PublicKey) else {
                return rej(fx, ex.session_id, OpError::SessionNotFound);
            };
            let prev = self.resolve_room_wire_ts_watermark(rid, &s, pk)?;
            let next_retry = ex.retry_attempt.saturating_add(1);
            let (wire_ts, wire_attempt_offset) = if prev.is_some_and(|p| ex.timestamp < p) {
                let now_unix = self.effective_room_wire_now(clock);
                let ts = next_monotonic_room_wire_timestamp(now_unix, prev);
                let prefix = self.self_author_prefix();
                let dedup = room_message_dedup_key(ts, &prefix, &ex.text);
                self.store
                    .update_room_message_wire_timestamp(mid, ts, &dedup)?;
                (ts, 0)
            } else {
                (ex.timestamp, next_retry_wire_attempt_offset(next_retry))
            };
            self.advance_room_wire_ts(pk, wire_ts);
            self.store.update_room_message_retry_status(
                mid,
                BroadcastDeliveryStatus::Pending,
                next_retry,
                i64::from(ROOM_TOTAL_SEND_ATTEMPTS),
            )?;
            emit_room_status(
                fx,
                ex.session_id,
                mid,
                RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Pending),
            );
            QueuedRoomSend {
                pending_send_id: None,
                session_id: ex.session_id,
                message_id: mid,
                text: ex.text,
                wire_timestamp: wire_ts,
                wire_attempt_offset,
            }
        };
        let session_id = item.session_id;
        if let Some(a) = self.active.as_mut() {
            a.send_queue.room_queue.push_back(item);
        }
        fx.push(EngineEffect::Op(
            crate::types::OpCompletion::RoomSendAccepted {
                op_id,
                session_id,
                message_id: mid,
            },
        ));
        self.with_sq(clock, fx, |this, cx| this.try_start_one_room_send(cx))
    }

    pub(crate) fn handle_inbound_room_message(
        &mut self,
        radio_id: RadioId,
        msg: ContactMessage,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Some(s) = self
            .store
            .fetch_room_session_for_radio_by_prefix(radio_id.0, &msg.sender_public_key_prefix)?
        else {
            return Ok(());
        };
        let author = msg.signature.unwrap_or([0u8; ROOM_AUTHOR_PREFIX_LEN]);
        let (is_from_self, is_viewing) = self.active.as_ref().map_or((false, false), |a| {
            (
                a.public_key.is_some_and(|pk| pk.0.starts_with(&author)),
                self.is_in_foreground && a.rooms.active_room_session == Some(s.id),
            )
        });
        let post_len = msg.text.len();
        let has_inline_media = mc1_codecs::media::has_inline_media_text(&msg.text);
        let post = RoomMessageDto {
            admitted_seq: 0,
            id: mc1_store::codec::uuid_v4::new_uuid_v4()?,
            session_id: s.id,
            author_key_prefix: author.to_vec(),
            author_name: None,
            deduplication_key: room_message_dedup_key(
                msg.sender_timestamp_secs,
                &author,
                &msg.text,
            ),
            text: msg.text,
            timestamp: msg.sender_timestamp_secs,
            created_at: f64::from(clock.unix.0),
            is_from_self,
            status: if is_from_self {
                RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent)
            } else {
                RoomMessageStatus::Received
            },
            ack_code: None,
            round_trip_time: None,
            retry_attempt: 0,
            max_retry_attempts: 0,
            failure_seen: false,
            has_inline_media,
        };
        let adm = self.store.insert_received_room_post_with_rules(
            &post,
            radio_id.0,
            !is_from_self && !is_viewing,
            self.text_rules_preference.as_ref(),
        )?;
        if self.mark_session_connected(s.id) {
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::RoomConnectionRecovered { session_id: s.id },
            ));
        }
        if adm.recorded_blocked {
            fx.push(EngineEffect::Dirty(crate::types::DirtyScopes::SETTINGS));
        }
        if let Some(saved) = adm.saved {
            mc1_log!(Level::INFO, "received room post", pub bytes = post_len);
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::RoomMessageCommitted {
                    radio_id,
                    session_id: s.id,
                    message_id: saved.id,
                    is_from_self,
                },
            ));
        }
        Ok(())
    }

    pub(crate) fn fire_due_room_timers(&mut self, clock: EngineClock, fx: &mut Fx) -> AppRes {
        if !self.is_in_foreground {
            return Ok(());
        }
        let Some(ka) = self.active.as_mut().and_then(|a| {
            a.rooms
                .keep_alive
                .take_if(|k| k.next_tick_mono.is_some_and(|dl| clock.monotonic >= dl))
        }) else {
            return Ok(());
        };
        self.with_sq(clock, fx, |this, cx| {
            this.start_keep_alive_tick(ka.session_id, ka.public_key, cx)
        })
    }

    fn drain_room_refreshes(
        &mut self,
        filter_sid: Option<UuidBytes>,
        reason: OpError,
        mut live_cancel: Option<(EngineClock, &mut Lq)>,
        fx: &mut Fx,
    ) {
        let removed: Vec<_> = self.active.as_mut().map_or_default(|a| {
            let ids: Vec<_> = a
                .rooms
                .manual_refreshes
                .iter()
                .filter_map(|(&id, &(s, _))| filter_sid.is_none_or(|f| s == f).then_some(id))
                .collect();
            ids.into_iter()
                .filter_map(|id| a.rooms.manual_refreshes.remove(&id).map(|v| (id, v)))
                .collect()
        });
        for (op_id, (sid, handle)) in removed {
            if let Some((clock, queue)) = live_cancel.as_mut() {
                self.cancel_session_handle_into(handle, *clock, queue);
            }
            let _ = emit_room_refresh(fx, op_id, sid, Err(reason.clone()));
        }
    }

    pub(crate) fn teardown_rooms(
        &mut self,
        reason: OpError,
        mut live_cancel: Option<(EngineClock, &mut Lq)>,
        fx: &mut Fx,
    ) -> Vec<UuidBytes> {
        if let Some((clock, sq)) = live_cancel.as_mut() {
            if let Some(h) = self
                .active
                .as_mut()
                .and_then(|a| a.rooms.keep_alive.take().and_then(|k| k.handle))
            {
                self.cancel_session_handle_into(h, *clock, sq);
            }
        } else if let Some(a) = self.active.as_mut() {
            a.rooms.keep_alive = None;
            a.rooms.active_room_session = None;
            a.rooms.last_status_poke_mono.clear();
        }
        let failed = self.drain_room_sends(
            None,
            true,
            live_cancel.as_mut().map(|(c, sq)| (*c, &mut **sq)),
            fx,
        );
        self.drain_room_refreshes(None, reason, live_cancel, fx);
        failed
    }

    pub(crate) fn on_room_session_removed(&mut self, sid: UuidBytes, cx: &mut Cx) -> AppRes {
        self.drain_room_refreshes(
            Some(sid),
            OpError::SessionNotFound,
            Some((cx.clock, cx.sq)),
            cx.fx,
        );
        let stop_ka = self.active.as_mut().is_some_and(|a| {
            a.rooms.last_status_poke_mono.remove(&sid);
            if a.rooms.active_room_session == Some(sid) {
                a.rooms.active_room_session = None;
            }
            a.rooms
                .keep_alive
                .as_ref()
                .is_some_and(|k| k.session_id == sid)
        });
        if stop_ka {
            self.stop_active_keep_alive_into(cx);
        }
        if !self
            .drain_room_sends(Some(sid), false, Some((cx.clock, cx.sq)), cx.fx)
            .is_empty()
        {
            self.pump_unacked_sends(cx)?;
        }
        Ok(())
    }
}
