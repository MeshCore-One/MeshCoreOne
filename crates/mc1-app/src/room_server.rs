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
    BroadcastDeliveryStatus, RoomMembershipDto, RoomMessageDto, RoomMessageStatus, RoomPostAuthor,
};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::codec::uuid_v5::{derive_room_message_id, ms_to_unix_secs_floor, unix_secs_to_ms};
use mc1_store::mc1_log;
use mc1_store::store::rooms::{ROOM_PERMISSION_GUEST, ROOM_PERMISSION_READ_WRITE};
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
    room_membership_id: UuidBytes,
    message_id: UuidBytes,
    status: RoomMessageStatus,
) {
    fx.push(EngineEffect::Push(
        crate::types::PushEvent::RoomMessageStatusUpdated {
            room_membership_id,
            message_id,
            status,
        },
    ));
}

pub(crate) fn emit_room_refresh(
    fx: &mut Fx,
    op_id: RemoteOpId,
    room_membership_id: UuidBytes,
    result: Result<(), OpError>,
) -> AppRes {
    push_ok(
        fx,
        EngineEffect::Op(crate::types::OpCompletion::RoomRefreshCompleted {
            op_id,
            room_membership_id,
            result,
        }),
    )
}

pub(crate) struct ActiveRoomKeepAlive {
    pub(crate) room_membership_id: UuidBytes,
    pub(crate) public_key: PublicKey,
    pub(crate) handle: Option<CommandHandle>,
    pub(crate) next_tick_mono: Option<MonotonicMillis>,
}

#[derive(Default)]
pub(crate) struct RoomServerState {
    pub(crate) active_room_membership: Option<UuidBytes>,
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

pub(crate) fn room_can_post(m: &RoomMembershipDto, rid: RadioId) -> Result<(), OpError> {
    if m.radio_id != rid.0 {
        Err(OpError::SessionNotFound)
    } else if m.permission_level < ROOM_PERMISSION_READ_WRITE {
        Err(OpError::PermissionDenied)
    } else {
        Ok(())
    }
}

pub fn prepare_room_post_text(text: &str) -> Result<String, OpError> {
    let cleaned = if parse_channel_mesh_seq(text).is_some() {
        clean_mesh_seq_text(text)
    } else {
        text.to_owned()
    };
    let filtered: String = cleaned
        .chars()
        .filter(|&c| u32::from(c) >= 0x20 || matches!(c, '\t' | '\n' | '\r'))
        .collect();
    let prepared = filtered.trim().to_owned();
    if prepared.is_empty() {
        return Err(OpError::InvalidInput);
    }
    if prepared.len() > ROOM_MAX_POST_TEXT_LEN {
        return Err(OpError::MessageTooLong);
    }
    Ok(prepared)
}

impl AppEngine {
    fn require_room_membership(
        &self,
        mid: UuidBytes,
        require_contact: bool,
    ) -> Result<(RadioId, RoomMembershipDto, PublicKey), LookupFailure> {
        let (rid, m) = self.require_active_room_membership(mid)?;
        let pk = <[u8; 32]>::try_from(m.public_key.as_slice())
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
        Ok((rid, m, pk))
    }

    pub(crate) fn self_author_dedup_prefix(&self) -> Vec<u8> {
        self.session()
            .map(|s| s.public_key.0[..ROOM_AUTHOR_PREFIX_LEN].to_vec())
            .unwrap_or_default()
    }

    fn schedule_keep_alive_after(&mut self, mid: UuidBytes, pk: PublicKey, base: MonotonicMillis) {
        if !self.is_in_foreground {
            return;
        }
        if let Some(s) = self.session_mut()
            && s.rooms.active_room_membership == Some(mid)
        {
            let next = MonotonicMillis(base.0.saturating_add(ROOM_KEEP_ALIVE_INTERVAL_MS));
            s.rooms.keep_alive = Some(ActiveRoomKeepAlive {
                room_membership_id: mid,
                public_key: pk,
                handle: None,
                next_tick_mono: Some(next),
            });
        }
    }

    pub(crate) fn persist_room_status(
        &self,
        mid: UuidBytes,
        public_key: &[u8],
        status: &StatusResponse,
        now_ms: i64,
    ) -> AppRes {
        let _ = self.store.update_room_activity(mid, None, now_ms);
        let metrics = crate::remote_admin::status_to_metrics(status);
        let _ = self.store.record_node_status_snapshot(
            public_key,
            Some(&metrics),
            None,
            None,
            None,
            now_ms,
        )?;
        Ok(())
    }

    fn enqueue_room_status(
        &mut self,
        mid: UuidBytes,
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
            room_membership_id: mid,
            manual,
        };
        let cmd = flood_safe_room_keep_alive(pk);
        let repair_policy = if manual.is_some() {
            RouteRepairPolicy::FallbackOnTimeout
        } else {
            RouteRepairPolicy::None
        };
        let h = self
            .enqueue_mesh_command_into(
                tag,
                cmd,
                prio,
                Some(ContactType::Room),
                repair_policy,
                cx.clock,
                cx.sq,
            )
            .map_err(|_| OpError::NotConnected)?;
        if let Some(s) = self.session_mut() {
            s.rooms
                .last_status_poke_mono
                .insert(mid, cx.clock.monotonic);
        }
        Ok(h)
    }

    pub(crate) fn handle_leave_room(
        &mut self,
        op_id: RemoteOpId,
        mid: UuidBytes,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let (rid, m, pk) = match self.require_room_membership(mid, false) {
            Ok(v) => v,
            Err(e) => {
                return e.handle(|err| {
                    fx.push(EngineEffect::Op(crate::types::OpCompletion::RoomLeft {
                        op_id,
                        room_membership_id: mid,
                        result: Err(err),
                    }));
                });
            }
        };
        self.mark_room_membership_disconnected(rid, mid);
        fx.push(EngineEffect::Push(
            crate::types::PushEvent::RoomMembershipUpdated {
                room_membership_id: mid,
                is_connected: false,
                permission_level: m.permission_level,
            },
        ));
        self.with_sq(clock, fx, |this, cx| {
            let cmd = Command::SendLogout { destination: pk.0 };
            if let Err(err) =
                this.enqueue_command_into(CommandTag::FireAndForget(None), cmd, cx.clock, cx.sq)
            {
                mc1_log!(Level::WARN, "failed to enqueue room logout frame", pub error = %err);
            }
            this.remove_room_membership_internal(mid, cx)
        })?;
        fx.push(EngineEffect::Op(crate::types::OpCompletion::RoomLeft {
            op_id,
            room_membership_id: mid,
            result: Ok(()),
        }));
        Ok(())
    }

    pub(crate) fn activate_room_keep_alive_into(&mut self, mid: UuidBytes, cx: &mut Cx) -> AppRes {
        if !self.is_in_foreground {
            return Ok(());
        }
        let pk = match self.require_room_membership(mid, false) {
            Ok((_, _, pk)) => pk,
            Err(e) => return e.handle(|_| {}),
        };
        let recent = self.session().and_then(|s| {
            s.rooms
                .last_status_poke_mono
                .get(&mid)
                .copied()
                .filter(|t| {
                    cx.clock.monotonic.0.saturating_sub(t.0) < ROOM_VIEW_ENTRY_POKE_COOLDOWN_MS
                })
        });
        if let Some(last) = recent {
            self.schedule_keep_alive_after(mid, pk, last);
            Ok(())
        } else {
            self.start_keep_alive_tick(mid, pk, cx)
        }
    }

    pub(crate) fn handle_set_active_room_membership(
        &mut self,
        room_membership_id: Option<UuidBytes>,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        self.with_sq(clock, fx, |this, cx| {
            this.stop_active_keep_alive_into(cx);
            if let Some(s) = this.session_mut() {
                s.rooms.active_room_membership = None;
            }
            let Some(mid) = room_membership_id else {
                return Ok(());
            };
            if let Err(e) = this.require_room_membership(mid, false) {
                return e.handle(|_| {});
            }
            if let Some(s) = this.session_mut() {
                s.rooms.active_room_membership = Some(mid);
            }
            this.activate_room_keep_alive_into(mid, cx)
        })
    }

    pub(crate) fn handle_refresh_room_messages(
        &mut self,
        op_id: RemoteOpId,
        mid: UuidBytes,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let (_, _, pk) = match self.require_room_membership(mid, true) {
            Ok(v) => v,
            Err(e) => {
                return e.handle(|err| {
                    let _ = emit_room_refresh(fx, op_id, mid, Err(err));
                });
            }
        };
        if self.has_active_op(op_id) {
            return emit_room_refresh(fx, op_id, mid, Err(OpError::Busy));
        }
        self.with_sq(clock, fx, |this, cx| {
            match this.enqueue_room_status(mid, Some(op_id), pk, cx) {
                Ok(handle) => {
                    if let Some(s) = this.session_mut() {
                        s.rooms.manual_refreshes.insert(op_id, (mid, handle));
                    }
                    Ok(())
                }
                Err(err) => emit_room_refresh(cx.fx, op_id, mid, Err(err)),
            }
        })
    }

    fn start_keep_alive_tick(&mut self, mid: UuidBytes, pk: PublicKey, cx: &mut Cx) -> AppRes {
        let pk = match self.require_room_membership(mid, true) {
            Ok((_, _, k)) => k,
            Err(LookupFailure::Op(err)) => {
                return self.handle_keep_alive_error(mid, pk, err, cx.clock, cx.fx);
            }
            Err(LookupFailure::Fatal(e)) => return Err(e),
        };
        if self
            .session()
            .is_some_and(|s| s.rooms.manual_refreshes.values().any(|&(m, _)| m == mid))
        {
            self.schedule_keep_alive_after(mid, pk, cx.clock.monotonic);
            return Ok(());
        }
        match self.enqueue_room_status(mid, None, pk, cx) {
            Ok(handle) => {
                if let Some(s) = self.session_mut() {
                    s.rooms.keep_alive = Some(ActiveRoomKeepAlive {
                        room_membership_id: mid,
                        public_key: pk,
                        handle: Some(handle),
                        next_tick_mono: None,
                    });
                }
                Ok(())
            }
            Err(err) => self.handle_keep_alive_error(mid, pk, err, cx.clock, cx.fx),
        }
    }

    pub(crate) fn on_room_status_finished(
        &mut self,
        mid: UuidBytes,
        manual: Option<RemoteOpId>,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        let res = match out {
            Ok(CommandOutput::Status(status)) => {
                if let Some(s) = self.session_mut() {
                    s.rooms
                        .last_status_poke_mono
                        .insert(mid, cx.clock.monotonic);
                }
                let now_ms = unix_secs_to_ms(cx.clock.unix.0);
                if let Some(membership) = self.store.fetch_room_membership_by_id(mid)? {
                    self.persist_room_status(mid, &membership.public_key, &status, now_ms)?;
                } else {
                    let _ = self.store.update_room_activity(mid, None, now_ms);
                }
                Ok(())
            }
            Ok(_) => Err(OpError::InvalidResponse),
            Err(SessionError::Cancelled) if manual.is_none() => {
                if let Some(s) = self.session_mut() {
                    let _ = s
                        .rooms
                        .keep_alive
                        .take_if(|k| k.room_membership_id == mid && k.handle.is_some());
                }
                return Ok(());
            }
            Err(err) => Err(OpError::from_session_error(err)),
        };
        if let Some(op_id) = manual {
            let Some((mid, _)) = self
                .session_mut()
                .and_then(|s| s.rooms.manual_refreshes.remove(&op_id))
            else {
                return Ok(());
            };
            return emit_room_refresh(cx.fx, op_id, mid, res);
        }
        let Some(ka) = self.session_mut().and_then(|s| {
            s.rooms
                .keep_alive
                .take_if(|k| k.room_membership_id == mid && k.handle.is_some())
        }) else {
            return Ok(());
        };
        match res {
            Ok(()) => {
                self.schedule_keep_alive_after(mid, ka.public_key, cx.clock.monotonic);
                Ok(())
            }
            Err(err) => self.handle_keep_alive_error(mid, ka.public_key, err, cx.clock, cx.fx),
        }
    }

    fn handle_keep_alive_error(
        &mut self,
        mid: UuidBytes,
        pk: PublicKey,
        error: OpError,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        match error {
            OpError::Cancelled | OpError::SessionNotFound => {}
            OpError::ContactNotFound | OpError::PermissionDenied => {
                let membership = self.store.fetch_room_membership_by_id(mid)?;
                let perm = membership
                    .as_ref()
                    .map_or(ROOM_PERMISSION_GUEST, |m| m.permission_level);
                if let Some(rid) = membership
                    .map(|m| RadioId(m.radio_id))
                    .or_else(|| self.session().map(|s| s.radio_id))
                {
                    self.mark_room_membership_disconnected(rid, mid);
                }
                fx.push(EngineEffect::Push(
                    crate::types::PushEvent::RoomMembershipUpdated {
                        room_membership_id: mid,
                        is_connected: false,
                        permission_level: perm,
                    },
                ));
            }
            _ => self.schedule_keep_alive_after(mid, pk, clock.monotonic),
        }
        Ok(())
    }

    pub(crate) fn stop_active_keep_alive_into(&mut self, cx: &mut Cx) {
        if let Some(h) = self
            .session_mut()
            .and_then(|s| s.rooms.keep_alive.take().and_then(|k| k.handle))
        {
            self.cancel_session_handle_into(h, cx.clock, cx.sq);
        }
    }

    pub(crate) fn ensure_room_wire_clock_seeded(
        &mut self,
        rid: RadioId,
        membership: &RoomMembershipDto,
        pk: PublicKey,
    ) -> AppRes {
        let needs_seed = self
            .session_for(rid)
            .is_some_and(|s| !s.link.is_room_wire_clock_seeded(pk.0));
        if needs_seed {
            let persisted_msg_ts = self.store.fetch_room_max_wire_timestamp(rid.0, &pk.0)?;
            let login_ts = membership
                .last_connected_ms
                .filter(|&ms| ms >= 0)
                .map(ms_to_unix_secs_floor);
            if let Some(s) = self.session_for_mut(rid) {
                s.link
                    .seed_room_wire_clock(pk.0, persisted_msg_ts, login_ts);
            }
        }
        Ok(())
    }

    pub(crate) fn stage_room_post(
        &mut self,
        op_id: RemoteOpId,
        mid: UuidBytes,
        new_post: Option<(UuidBytes, String)>,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let rej = |fx: &mut Fx, room_membership_id, error| {
            fx.push(EngineEffect::Op(
                crate::types::OpCompletion::RoomSendRejected {
                    op_id,
                    room_membership_id,
                    message_id: mid,
                    error,
                },
            ));
            Ok(())
        };
        let busy = self
            .session()
            .is_some_and(|s| s.send_queue.has_in_flight_room_message(mid));
        let item = if let Some((rmid, text)) = new_post {
            let (rid, m, pk) = match self.require_room_membership(rmid, false) {
                Ok(v) => v,
                Err(e) => {
                    return e.handle(|err| {
                        let _ = rej(fx, rmid, err);
                    });
                }
            };
            if let Err(e) = room_can_post(&m, rid) {
                return rej(fx, rmid, e);
            }
            let prepared = match prepare_room_post_text(&text) {
                Ok(p) => p,
                Err(e) => return rej(fx, rmid, e),
            };
            if busy || self.store.fetch_room_message(mid)?.is_some() {
                return rej(fx, rmid, OpError::Busy);
            }
            self.ensure_room_wire_clock_seeded(rid, &m, pk)?;
            let dedup_prefix = self.self_author_dedup_prefix();
            let ts = clock.unix.0;
            let dto = RoomMessageDto {
                admitted_seq: 0,
                id: mid,
                room_membership_id: rmid,
                author: RoomPostAuthor::SelfLocal,
                author_name: None,
                text: prepared.clone(),
                timestamp: ts,
                created_at_ms: unix_secs_to_ms(ts),
                deduplication_key: room_message_dedup_key(ts, &dedup_prefix, &prepared),
                status: RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Pending),
                ack_code: None,
                round_trip_time: None,
                retry_attempt: 0,
                max_retry_attempts: i64::from(ROOM_TOTAL_SEND_ATTEMPTS),
                failure_seen: false,
                has_inline_media: mc1_codecs::media::has_inline_media_text(&prepared),
                updated_at_ms: 0,
            };
            let _ = self.store.insert_outgoing_room_message(&dto)?;
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::RoomMessageCommitted {
                    radio_id: rid,
                    room_membership_id: rmid,
                    message_id: mid,
                    is_from_self: true,
                },
            ));
            QueuedRoomSend {
                pending_send_id: None,
                room_membership_id: rmid,
                message_id: mid,
                text: prepared,
                wire_timestamp: ts,
                wire_attempt_offset: 0,
                is_retry: false,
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
                return rej(fx, ex.room_membership_id, OpError::InvalidResponse);
            }
            let Some(m) = self
                .store
                .fetch_room_membership_by_id(ex.room_membership_id)?
            else {
                return rej(fx, ex.room_membership_id, OpError::SessionNotFound);
            };
            if let Err(e) = room_can_post(&m, rid) {
                return rej(fx, ex.room_membership_id, e);
            }
            if <[u8; 32]>::try_from(m.public_key.as_slice()).is_err() {
                return rej(fx, ex.room_membership_id, OpError::SessionNotFound);
            }
            let next_retry = ex.retry_attempt.saturating_add(1);
            let wire_attempt_offset = next_retry_wire_attempt_offset(next_retry);
            self.store.update_room_message_retry_status(
                mid,
                BroadcastDeliveryStatus::Pending,
                next_retry,
                i64::from(ROOM_TOTAL_SEND_ATTEMPTS),
            )?;
            emit_room_status(
                fx,
                ex.room_membership_id,
                mid,
                RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Pending),
            );
            QueuedRoomSend {
                pending_send_id: None,
                room_membership_id: ex.room_membership_id,
                message_id: mid,
                text: ex.text,
                wire_timestamp: ex.timestamp,
                wire_attempt_offset,
                is_retry: true,
            }
        };
        let room_membership_id = item.room_membership_id;
        if let Some(s) = self.session_mut() {
            s.send_queue.room_queue.push_back(item);
        }
        fx.push(EngineEffect::Op(
            crate::types::OpCompletion::RoomSendAccepted {
                op_id,
                room_membership_id,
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
        let Some(m) = self
            .store
            .fetch_room_membership_by_prefix(radio_id.0, &msg.sender_public_key_prefix)?
        else {
            return Ok(());
        };
        let sig = msg.signature.filter(|s| *s != [0; ROOM_AUTHOR_PREFIX_LEN]);
        let (is_from_self, is_viewing) = self.session_for(radio_id).map_or((false, false), |s| {
            (
                sig.is_some_and(|sig_bytes| s.public_key.0.starts_with(&sig_bytes)),
                self.is_in_foreground && s.rooms.active_room_membership == Some(m.id),
            )
        });
        let author = if is_from_self {
            RoomPostAuthor::SelfLocal
        } else {
            RoomPostAuthor::Remote { prefix: sig }
        };
        let dedup_prefix = sig.as_ref().map_or(&[][..], |s| &s[..]);
        let post_len = msg.text.len();
        let has_inline_media = mc1_codecs::media::has_inline_media_text(&msg.text);
        let deduplication_key =
            room_message_dedup_key(msg.sender_timestamp_secs, dedup_prefix, &msg.text);
        let id = derive_room_message_id(&m.id, &deduplication_key);
        let post = RoomMessageDto {
            admitted_seq: 0,
            id,
            room_membership_id: m.id,
            author,
            author_name: None,
            deduplication_key,
            text: msg.text,
            timestamp: msg.sender_timestamp_secs,
            created_at_ms: unix_secs_to_ms(clock.unix.0),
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
            updated_at_ms: 0,
        };
        let adm = self.store.insert_received_room_post_with_rules(
            &post,
            radio_id.0,
            !is_from_self && !is_viewing,
            self.text_rules_preference.as_ref(),
        )?;
        if self.mark_room_membership_connected(radio_id, m.id) {
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::RoomConnectionRecovered {
                    room_membership_id: m.id,
                },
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
                    room_membership_id: m.id,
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
        let Some(ka) = self.session_mut().and_then(|s| {
            s.rooms
                .keep_alive
                .take_if(|k| k.next_tick_mono.is_some_and(|dl| clock.monotonic >= dl))
        }) else {
            return Ok(());
        };
        self.with_sq(clock, fx, |this, cx| {
            this.start_keep_alive_tick(ka.room_membership_id, ka.public_key, cx)
        })
    }

    fn drain_room_refreshes(
        &mut self,
        filter_mid: Option<UuidBytes>,
        reason: OpError,
        mut live_cancel: Option<(EngineClock, &mut Lq)>,
        fx: &mut Fx,
    ) {
        let removed: Vec<_> = self.session_mut().map_or_default(|s| {
            let ids: Vec<_> = s
                .rooms
                .manual_refreshes
                .iter()
                .filter_map(|(&id, &(m, _))| filter_mid.is_none_or(|f| m == f).then_some(id))
                .collect();
            ids.into_iter()
                .filter_map(|id| s.rooms.manual_refreshes.remove(&id).map(|v| (id, v)))
                .collect()
        });
        for (op_id, (mid, handle)) in removed {
            if let Some((clock, queue)) = live_cancel.as_mut() {
                self.cancel_session_handle_into(handle, *clock, queue);
            }
            let _ = emit_room_refresh(fx, op_id, mid, Err(reason.clone()));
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
                .session_mut()
                .and_then(|s| s.rooms.keep_alive.take().and_then(|k| k.handle))
            {
                self.cancel_session_handle_into(h, *clock, sq);
            }
        } else if let Some(s) = self.session_mut() {
            s.rooms.keep_alive = None;
            s.rooms.active_room_membership = None;
            s.rooms.last_status_poke_mono.clear();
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

    pub(crate) fn on_room_membership_disconnected(&mut self, mid: UuidBytes, cx: &mut Cx) {
        self.drain_room_refreshes(
            Some(mid),
            OpError::Cancelled,
            Some((cx.clock, cx.sq)),
            cx.fx,
        );
        let stop_ka = self.session_mut().is_some_and(|s| {
            s.rooms.last_status_poke_mono.remove(&mid);
            if s.rooms.active_room_membership == Some(mid) {
                s.rooms.active_room_membership = None;
            }
            s.rooms
                .keep_alive
                .as_ref()
                .is_some_and(|k| k.room_membership_id == mid)
        });
        if stop_ka {
            self.stop_active_keep_alive_into(cx);
        }
    }

    pub(crate) fn on_room_membership_removed(&mut self, mid: UuidBytes, cx: &mut Cx) -> AppRes {
        self.drain_room_refreshes(
            Some(mid),
            OpError::SessionNotFound,
            Some((cx.clock, cx.sq)),
            cx.fx,
        );
        let stop_ka = self.session_mut().is_some_and(|s| {
            s.rooms.last_status_poke_mono.remove(&mid);
            if s.rooms.active_room_membership == Some(mid) {
                s.rooms.active_room_membership = None;
            }
            s.rooms
                .keep_alive
                .as_ref()
                .is_some_and(|k| k.room_membership_id == mid)
        });
        if stop_ka {
            self.stop_active_keep_alive_into(cx);
        }
        if !self
            .drain_room_sends(Some(mid), false, Some((cx.clock, cx.sq)), cx.fx)
            .is_empty()
        {
            self.pump_unacked_sends(cx)?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::remote_login::tests::{ack_writes, clk, pk, ready_engine, send_frames};
    use crate::types::EngineInput;
    use meshcore::{CommandCode, ContactFlags, ContactType, MeshContact, MeshPath, ResponseCode};

    #[test]
    fn prepare_room_post_text_strips_disallowed_control_bytes_and_keeps_tab_newline_cr() {
        assert_eq!(
            prepare_room_post_text("hi\x00\x07\x1b\tthere\r\nline2"),
            Ok("hi\tthere\r\nline2".to_owned())
        );
        assert_eq!(
            prepare_room_post_text(" \x00\x01\x1f "),
            Err(OpError::InvalidInput)
        );
    }

    #[test]
    fn manual_room_refresh_uses_flood_fallback_on_direct_timeout() {
        let (_dir, store, mut e, g, rid) = ready_engine();
        let room_pk = pk(0x71);
        let contact = MeshContact {
            public_key: room_pk,
            contact_type: ContactType::Room,
            flags: ContactFlags(0),
            out_path: MeshPath::direct(1, vec![0xAA]).unwrap(),
            advertised_name: "RoomRefresh".into(),
            last_advertisement_secs: 1_700_000_000,
            latitude_e6: 0,
            longitude_e6: 0,
            last_modified_secs: 1_700_000_000,
        };
        store.save_contact_from_frame(rid.0, &contact).unwrap();
        let membership = store
            .reuse_or_create_room_membership(&mc1_store::store::rooms::RoomMembershipPresentation {
                radio_id: rid.0,
                public_key: room_pk.to_vec(),
                name: "RoomRefresh".to_owned(),
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        store
            .update_room_membership_login(membership.id, ROOM_PERMISSION_READ_WRITE, Some(1_000))
            .unwrap();

        let fx = e
            .step(
                EngineInput::RefreshRoomMessages {
                    op_id: RemoteOpId(701),
                    room_membership_id: membership.id,
                },
                clk(2_000),
            )
            .unwrap();
        let sent_frames = send_frames(&fx);
        assert_eq!(
            sent_frames[0].2[0],
            CommandCode::SendStatusRequest.as_byte()
        );
        ack_writes(&mut e, &fx, 2_005);

        let mut sent = vec![ResponseCode::MessageSent.as_byte(), 0, 1, 2, 3, 4];
        sent.extend_from_slice(&12_000u32.to_le_bytes());
        let _ = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: sent,
                },
                clk(2_010),
            )
            .unwrap();

        let mut saw_get_contact = false;
        let mut t = 2_010u64;
        for _ in 0..16 {
            let Some(dl) = e.next_deadline() else {
                break;
            };
            t = dl.0.max(t + 1);
            let fx_tick = e
                .step(
                    EngineInput::Tick,
                    EngineClock {
                        monotonic: MonotonicMillis(t),
                        unix: mc1_codecs::UnixSeconds(1_700_000_030),
                    },
                )
                .unwrap();
            let frames = send_frames(&fx_tick);
            if frames
                .iter()
                .any(|(_, _, b)| b[0] == CommandCode::GetContactByKey.as_byte())
            {
                saw_get_contact = true;
                break;
            }
            if frames
                .iter()
                .any(|(_, _, b)| b[0] == CommandCode::SendStatusRequest.as_byte())
            {
                t += 1;
                ack_writes(&mut e, &fx_tick, t);
                let mut retry_sent = vec![ResponseCode::MessageSent.as_byte(), 0, 5, 6, 7, 8];
                retry_sent.extend_from_slice(&12_000u32.to_le_bytes());
                t += 1;
                let _ = e
                    .step(
                        EngineInput::InboundFrame {
                            generation: g,
                            bytes: retry_sent,
                        },
                        clk(t),
                    )
                    .unwrap();
            }
        }
        assert!(
            saw_get_contact,
            "manual room refresh should trigger FallbackOnTimeout route repair"
        );
    }
}
