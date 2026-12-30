use crate::engine::AppEngine;
use crate::error::{AppRes, CmdOut, Cx, Fx, OpError, push_ok};
use crate::link_dispatch::{CommandTag, RemoteCliStep};
use crate::link_types::{MeshRequestPriority, SessionError};
use crate::radio_cli::is_secret_cli_command;
use crate::radio_link::{CommandHandle, CommandOutput, RouteRepairPolicy};
use crate::remote_ops::LookupFailure;
use crate::remote_parsers::{
    classify_no_reply_command, is_admin_password_change_command, is_password_change_successful,
    is_remote_region_load_command, rewrite_remote_cli_command, strip_leading_cli_spaces,
    validate_sensor_command,
};
use crate::remote_timeout::{
    DEFAULT_CLI_TIMEOUT_MS, FIRE_AND_FORGET_CLI_MS, RECIPROCAL_PATH_SETTLE_DELAY_MS, cli_timeout_ms,
};
use crate::secret_store::{RemoteOpId, SecretScope};
use crate::types::{EngineClock, EngineEffect, SecretString};
use mc1_codecs::{MonotonicMillis, PublicKey, RadioId};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::store::rooms::{REMOTE_NODE_ROLE_SENSOR, ROOM_PERMISSION_ADMIN};
use mc1_store::{log_redaction, mc1_log};
use meshcore::protocol_limits::MAX_DIRECT_MESSAGE_LENGTH;
use meshcore::{
    CliResponse, Command, InboundPacket, TextType, is_plausible_response, is_read_only_query,
    split_echoed_prefix,
};
use std::collections::VecDeque;
use tracing::Level;

pub(crate) fn emit_cli_done(
    fx: &mut Fx,
    op_id: RemoteOpId,
    public_key: PublicKey,
    result: Result<String, OpError>,
) -> AppRes {
    push_ok(
        fx,
        EngineEffect::Op(crate::types::OpCompletion::RemoteCliCompleted {
            op_id,
            public_key,
            result,
        }),
    )
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub(crate) struct CliRequestId(pub(crate) u64);

#[derive(Default)]
pub(crate) struct PeerCliQueue {
    pub(crate) active: Option<ActiveCliExchange>,
    pub(crate) queued: VecDeque<QueuedCliOp>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum CliTargetKind {
    RemoteAdmin,
    RoomMembership,
    ChatContact,
}

impl CliTargetKind {
    const fn is_chat_contact(self) -> bool {
        matches!(self, Self::ChatContact)
    }

    const fn secret_scope(self) -> Option<SecretScope> {
        match self {
            Self::RemoteAdmin => Some(SecretScope::RemoteAdmin),
            Self::RoomMembership => Some(SecretScope::RoomMember),
            Self::ChatContact => None,
        }
    }
}

pub(crate) struct QueuedCliOp {
    pub(crate) op_id: RemoteOpId,
    pub(crate) radio_id: RadioId,
    pub(crate) public_key: PublicKey,
    pub(crate) target_kind: CliTargetKind,
    pub(crate) command: SecretString,
    pub(crate) raw_command: SecretString,
    pub(crate) is_secret: bool,
    pub(crate) timeout_ms: u64,
    pub(crate) accepts_any_response: bool,
    pub(crate) is_no_reply: bool,
}

impl QueuedCliOp {
    pub(crate) fn prefix6(&self) -> [u8; 6] {
        self.public_key.0[..6].try_into().unwrap_or([0u8; 6])
    }
}

pub(crate) struct ActiveCliExchange {
    pub(crate) op: QueuedCliOp,
    pub(crate) request_id: CliRequestId,
    pub(crate) wire_prefix: String,
    pub(crate) retried_untagged: bool,
    pub(crate) stage: CliExchangeStage,
}

pub(crate) enum CliExchangeStage {
    WaitingSendAck {
        handle: CommandHandle,
        attempted_flood_recovery: bool,
    },
    WaitingReply {
        deadline: MonotonicMillis,
        attempted_flood_recovery: bool,
        was_flood: bool,
    },
    FireAndForgetWait(MonotonicMillis),
    FloodRecovery(CommandHandle),
    Settling {
        settle_until: MonotonicMillis,
    },
}

impl ActiveCliExchange {
    pub(crate) fn next_deadline(&self) -> Option<MonotonicMillis> {
        match self.stage {
            CliExchangeStage::WaitingReply { deadline, .. }
            | CliExchangeStage::FireAndForgetWait(deadline) => Some(deadline),
            CliExchangeStage::Settling { settle_until } => Some(settle_until),
            _ => None,
        }
    }

    pub(crate) fn active_session_handle(&self) -> Option<CommandHandle> {
        match &self.stage {
            CliExchangeStage::WaitingSendAck { handle, .. }
            | CliExchangeStage::FloodRecovery(handle) => Some(*handle),
            _ => None,
        }
    }

    pub(crate) fn match_inbound_response(&self, text: &str) -> Option<String> {
        if !matches!(
            self.stage,
            CliExchangeStage::WaitingReply { .. } | CliExchangeStage::FireAndForgetWait(_)
        ) {
            return None;
        }
        if let Some((prefix, body)) = split_echoed_prefix(text) {
            (prefix == self.wire_prefix).then(|| body.to_owned())
        } else {
            let stripped = strip_leading_cli_spaces(self.op.command.as_str());
            (self.op.accepts_any_response || is_plausible_response(text, stripped))
                .then(|| text.to_owned())
        }
    }
}

impl AppEngine {
    fn reinsert_cli(&mut self, ex: ActiveCliExchange) {
        if let Some(a) = self.active.as_mut() {
            let p6 = ex.op.prefix6();
            a.remote_ops.cli.entry(p6).or_default().active = Some(ex);
        }
    }

    fn take_cli(&mut self, prefix6: [u8; 6]) -> Option<ActiveCliExchange> {
        self.active
            .as_mut()
            .and_then(|a| a.remote_ops.cli.get_mut(&prefix6)?.active.take())
    }

    fn fail_cli(&mut self, op: &QueuedCliOp, err: OpError, cx: &mut Cx) -> AppRes {
        self.finish_cli_slot_and_advance(op, Err(err), cx)
    }

    fn admit_cli_op(
        &mut self,
        op_id: RemoteOpId,
        radio_id: RadioId,
        pk_slice: &[u8],
        missing_err: OpError,
        fx: &mut Fx,
    ) -> AppRes<Option<PublicKey>> {
        let Ok(pk_bytes) = <[u8; 32]>::try_from(pk_slice) else {
            emit_cli_done(fx, op_id, PublicKey([0u8; 32]), Err(missing_err))?;
            return Ok(None);
        };
        let pk = PublicKey(pk_bytes);
        if let Err(err) = self.require_cli_ready(radio_id)? {
            emit_cli_done(fx, op_id, pk, Err(err))?;
            return Ok(None);
        }
        if self.has_active_op(op_id) {
            emit_cli_done(fx, op_id, pk, Err(OpError::Busy))?;
            return Ok(None);
        }
        Ok(Some(pk))
    }

    #[allow(clippy::too_many_arguments)]
    pub(crate) fn handle_send_remote_cli_command(
        &mut self,
        op_id: RemoteOpId,
        target_id: UuidBytes,
        raw_command: SecretString,
        timeout_ms: Option<u64>,
        accepts_any_response: bool,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let (radio_id, target_kind, public_key_bytes, permission_level, is_sensor) =
            match self.require_active_remote_admin_target(target_id) {
                Ok((rid, target)) => (
                    rid,
                    CliTargetKind::RemoteAdmin,
                    target.public_key,
                    target.permission_level,
                    target.role == REMOTE_NODE_ROLE_SENSOR,
                ),
                Err(LookupFailure::Op(OpError::SessionNotFound)) => {
                    match self.require_active_room_membership(target_id) {
                        Ok((rid, membership)) => (
                            rid,
                            CliTargetKind::RoomMembership,
                            membership.public_key,
                            membership.permission_level,
                            false,
                        ),
                        Err(e) => {
                            return e.handle(|err| {
                                let _ = emit_cli_done(fx, op_id, PublicKey([0u8; 32]), Err(err));
                            });
                        }
                    }
                }
                Err(e) => {
                    return e.handle(|err| {
                        let _ = emit_cli_done(fx, op_id, PublicKey([0u8; 32]), Err(err));
                    });
                }
            };
        let Some(public_key) = self.admit_cli_op(
            op_id,
            radio_id,
            &public_key_bytes,
            OpError::SessionNotFound,
            fx,
        )?
        else {
            return Ok(());
        };
        if permission_level != ROOM_PERMISSION_ADMIN {
            return emit_cli_done(fx, op_id, public_key, Err(OpError::PermissionDenied));
        }
        let rewritten = SecretString::from(rewrite_remote_cli_command(
            raw_command.as_str(),
            i64::from(clock.unix.0),
        ));
        if is_remote_region_load_command(raw_command.as_str()) {
            return emit_cli_done(fx, op_id, public_key, Err(OpError::InvalidInput));
        }
        if is_sensor && let Err(err) = validate_sensor_command(raw_command.as_str()) {
            return emit_cli_done(fx, op_id, public_key, Err(err));
        }
        let is_no_reply = classify_no_reply_command(rewritten.as_str()).is_some();
        let is_secret = is_secret_cli_command(raw_command.as_str());
        let op = QueuedCliOp {
            op_id,
            radio_id,
            public_key,
            target_kind,
            command: rewritten,
            raw_command,
            is_secret,
            timeout_ms: if is_no_reply {
                FIRE_AND_FORGET_CLI_MS
            } else {
                timeout_ms.unwrap_or(DEFAULT_CLI_TIMEOUT_MS)
            },
            accepts_any_response,
            is_no_reply,
        };
        self.with_sq(clock, fx, |this, cx| this.enqueue_or_start_cli_op(op, cx))
    }

    pub(crate) fn handle_send_contact_cli_command(
        &mut self,
        op_id: RemoteOpId,
        contact_id: UuidBytes,
        raw_command: SecretString,
        timeout_ms: Option<u64>,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let (radio_id, contact) = match self.require_active_contact(contact_id) {
            Ok(p) => p,
            Err(e) => {
                return e.handle(|err| {
                    let _ = emit_cli_done(fx, op_id, PublicKey([0u8; 32]), Err(err));
                });
            }
        };
        let Some(public_key) = self.admit_cli_op(
            op_id,
            radio_id,
            &contact.public_key,
            OpError::ContactNotFound,
            fx,
        )?
        else {
            return Ok(());
        };
        let command = SecretString::from(strip_leading_cli_spaces(raw_command.as_str()));
        if is_remote_region_load_command(raw_command.as_str()) {
            return emit_cli_done(fx, op_id, public_key, Err(OpError::InvalidInput));
        }
        let is_no_reply = classify_no_reply_command(command.as_str()).is_some();
        let is_secret = is_secret_cli_command(raw_command.as_str());
        let op = QueuedCliOp {
            op_id,
            radio_id,
            public_key,
            target_kind: CliTargetKind::ChatContact,
            command,
            raw_command,
            is_secret,
            timeout_ms: if is_no_reply {
                FIRE_AND_FORGET_CLI_MS
            } else {
                timeout_ms.unwrap_or(DEFAULT_CLI_TIMEOUT_MS)
            },
            accepts_any_response: false,
            is_no_reply,
        };
        self.with_sq(clock, fx, |this, cx| this.enqueue_or_start_cli_op(op, cx))
    }

    pub(crate) fn enqueue_or_start_cli_op(&mut self, op: QueuedCliOp, cx: &mut Cx) -> AppRes {
        let Some(active) = self.active.as_mut() else {
            return emit_cli_done(cx.fx, op.op_id, op.public_key, Err(OpError::NotConnected));
        };
        let prefix6 = op.prefix6();
        if let Some(peer) = active.remote_ops.cli.get_mut(&prefix6)
            && peer.active.is_some()
        {
            peer.queued.push_back(op);
            return Ok(());
        }
        self.start_owned_cli_op(op, false, false, cx)
    }

    fn start_owned_cli_op(
        &mut self,
        mut op: QueuedCliOp,
        attempted_flood_recovery: bool,
        retried_untagged: bool,
        cx: &mut Cx,
    ) -> AppRes {
        if let Err(err) = self.require_cli_ready(op.radio_id)? {
            return self.fail_cli(&op, err, cx);
        }
        let prefix6 = op.prefix6();
        let stripped = strip_leading_cli_spaces(op.command.as_str());
        let is_blank = op.raw_command.as_str().trim().is_empty();
        mc1_log!(Level::INFO, "sending remote CLI command", pub cmd = %log_redaction::cli_command(stripped));
        let Some(active) = self.active.as_mut() else {
            return emit_cli_done(cx.fx, op.op_id, op.public_key, Err(OpError::NotConnected));
        };
        let request_id = active.remote_ops.next_cli_request_id();
        let use_prefix = !is_blank
            && !retried_untagged
            && active.remote_ops.cli_peer_tagged.get(&prefix6) != Some(&false)
            && stripped.len() >= 2
            && stripped.len() + 3 <= MAX_DIRECT_MESSAGE_LENGTH;
        let (wire_prefix, wire_command) = if is_blank {
            // CMD_SEND_TXT_MSG requires at least one text byte (len >= 14).
            op.accepts_any_response = true;
            (String::new(), " ".to_owned())
        } else if use_prefix {
            let pfx = active.link.next_cli_wire_prefix();
            let cmd = format!("{pfx}{stripped}");
            (pfx, cmd)
        } else {
            (String::new(), stripped.to_owned())
        };
        let cmd = Command::SendText {
            destination_prefix: prefix6,
            text: meshcore::Secret::new(wire_command),
            timestamp_secs: cx.clock.unix.0,
            text_type: if op.target_kind.is_chat_contact() {
                TextType::CliCommand
            } else {
                TextType::CliData
            },
            attempt: 0,
        };
        let tag = CommandTag::RemoteCli {
            prefix6,
            step: RemoteCliStep::Send(request_id),
        };
        match self.enqueue_command_into(tag, cmd, cx.clock, cx.sq) {
            Ok(handle) => {
                if !op.target_kind.is_chat_contact() {
                    let ts = self.effective_room_wire_now(cx.clock).saturating_add(1);
                    self.advance_room_wire_ts(op.public_key, ts);
                }
                self.reinsert_cli(ActiveCliExchange {
                    op,
                    request_id,
                    wire_prefix,
                    retried_untagged,
                    stage: CliExchangeStage::WaitingSendAck {
                        handle,
                        attempted_flood_recovery,
                    },
                });
                Ok(())
            }
            Err(_) => self.fail_cli(&op, OpError::NotConnected, cx),
        }
    }

    pub(crate) fn on_remote_cli_send_finished(
        &mut self,
        prefix6: [u8; 6],
        request_id: CliRequestId,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        let Some(mut ex) = self.take_cli(prefix6) else {
            return Ok(());
        };
        if ex.request_id != request_id {
            self.reinsert_cli(ex);
            return Ok(());
        }
        match ex.stage {
            CliExchangeStage::WaitingSendAck {
                attempted_flood_recovery,
                ..
            } => {
                let sent_info = match out {
                    Ok(CommandOutput::Packet(InboundPacket::MessageSent(info))) => info,
                    Ok(_) => return self.fail_cli(&ex.op, OpError::InvalidResponse, cx),
                    Err(err) => {
                        return self.fail_cli(&ex.op, OpError::from_session_error(err), cx);
                    }
                };
                if !ex.op.target_kind.is_chat_contact() {
                    let ts = self.effective_room_wire_now(cx.clock);
                    self.advance_room_wire_ts(ex.op.public_key, ts);
                }
                let deadline =
                    MonotonicMillis(cx.clock.monotonic.0.saturating_add(cli_timeout_ms(
                        sent_info.suggested_timeout_ms,
                        ex.op.timeout_ms,
                        !ex.op.is_no_reply,
                    )));
                ex.stage = if ex.op.is_no_reply {
                    CliExchangeStage::FireAndForgetWait(deadline)
                } else {
                    CliExchangeStage::WaitingReply {
                        deadline,
                        attempted_flood_recovery,
                        was_flood: sent_info.is_flood_route(),
                    }
                };
                self.reinsert_cli(ex);
                Ok(())
            }
            _ => self.fail_cli(&ex.op, OpError::InvalidResponse, cx),
        }
    }

    pub(crate) fn handle_inbound_cli_response(
        &mut self,
        radio_id: RadioId,
        sender_prefix: [u8; 6],
        text: String,
        cx: &mut Cx,
    ) -> AppRes {
        let matched = self
            .active
            .as_ref()
            .and_then(|a| a.remote_ops.cli.get(&sender_prefix)?.active.as_ref())
            .and_then(|ex| ex.match_inbound_response(&text));
        let Some(response_body) = matched else {
            cx.fx.push(EngineEffect::Push(
                crate::types::PushEvent::InboundCliResponse {
                    radio_id,
                    sender_prefix,
                    text,
                },
            ));
            return Ok(());
        };
        let Some(ex) = self.take_cli(sender_prefix) else {
            return Ok(());
        };
        mc1_log!(
            Level::INFO,
            "received remote CLI response",
            pub len = response_body.len(),
            pub reply = %log_redaction::cli_response(
                &response_body,
                Some(ex.op.raw_command.as_str()),
                log_redaction::MAX_UNREDACTED_CMD_GRAPHEMES,
            )
        );
        let attempted_flood_recovery = match ex.stage {
            CliExchangeStage::WaitingReply {
                attempted_flood_recovery,
                ..
            } => attempted_flood_recovery,
            _ => false,
        };
        let echoed_prefix = split_echoed_prefix(&text).is_some();
        if echoed_prefix && let Some(active) = self.active.as_mut() {
            active
                .remote_ops
                .cli_peer_tagged
                .insert(sender_prefix, true);
        }
        let known_tagged = self
            .active
            .as_ref()
            .is_some_and(|a| a.remote_ops.cli_peer_tagged.get(&sender_prefix) == Some(&true));
        if !ex.wire_prefix.is_empty()
            && !echoed_prefix
            && !ex.retried_untagged
            && !known_tagged
            && is_read_only_query(ex.op.command.as_str())
            && matches!(
                CliResponse::parse(&response_body, None),
                CliResponse::UnknownCommand(_)
            )
        {
            if let Some(active) = self.active.as_mut() {
                active
                    .remote_ops
                    .cli_peer_tagged
                    .insert(sender_prefix, false);
            }
            return self.start_owned_cli_op(ex.op, attempted_flood_recovery, true, cx);
        }
        if !ex.op.target_kind.is_chat_contact()
            && is_admin_password_change_command(ex.op.raw_command.as_str())
            && is_password_change_successful(&response_body)
        {
            self.delete_secret(SecretScope::RemoteAdmin, ex.op.public_key);
        }
        self.finish_cli_slot_and_advance(&ex.op, Ok(response_body), cx)
    }

    fn try_cli_flood_recovery(
        &mut self,
        mut ex: ActiveCliExchange,
        prefix6: [u8; 6],
        allow_flood: bool,
        cx: &mut Cx,
    ) -> AppRes {
        if let Some(scope) = ex.op.target_kind.secret_scope()
            && allow_flood
            && self.remote_flood_fallback_enabled
        {
            let password = match self.secret_store.load_secret(scope, ex.op.public_key) {
                Ok(Some(secret)) => secret.as_str().to_owned(),
                Ok(None) => return self.fail_cli(&ex.op, OpError::Timeout, cx),
                Err(err) => return self.fail_cli(&ex.op, OpError::from(err), cx),
            };
            let cmd = Command::SendLogin {
                destination: ex.op.public_key.0,
                password: meshcore::Secret::new(password),
            };
            match self.enqueue_mesh_command_into(
                CommandTag::RemoteCli {
                    prefix6,
                    step: RemoteCliStep::FloodLogin,
                },
                cmd,
                MeshRequestPriority::Interactive,
                None,
                RouteRepairPolicy::FloodOverride,
                cx.clock,
                cx.sq,
            ) {
                Ok(handle) => {
                    ex.stage = CliExchangeStage::FloodRecovery(handle);
                    self.reinsert_cli(ex);
                    Ok(())
                }
                Err(_) => self.fail_cli(&ex.op, OpError::Timeout, cx),
            }
        } else {
            self.fail_cli(&ex.op, OpError::Timeout, cx)
        }
    }

    pub(crate) fn fire_due_cli_timers(&mut self, cx: &mut Cx) -> AppRes {
        let due_prefixes: Vec<[u8; 6]> = self
            .active
            .as_ref()
            .map(|a| {
                a.remote_ops
                    .cli
                    .iter()
                    .filter(|(_, q)| {
                        q.active
                            .as_ref()
                            .and_then(ActiveCliExchange::next_deadline)
                            .is_some_and(|d| cx.clock.monotonic >= d)
                    })
                    .map(|(&p, _)| p)
                    .collect()
            })
            .unwrap_or_default();
        for prefix6 in due_prefixes {
            let Some(mut ex) = self.take_cli(prefix6) else {
                continue;
            };
            match ex.stage {
                CliExchangeStage::FireAndForgetWait(_) => {
                    self.finish_cli_slot_and_advance(&ex.op, Ok(String::new()), cx)?;
                }
                CliExchangeStage::WaitingReply {
                    attempted_flood_recovery,
                    was_flood,
                    ..
                } => {
                    if attempted_flood_recovery || was_flood {
                        self.fail_cli(&ex.op, OpError::Timeout, cx)?;
                    } else {
                        let allow_flood = is_read_only_query(ex.op.command.as_str());
                        self.try_cli_flood_recovery(ex, prefix6, allow_flood, cx)?;
                    }
                }
                CliExchangeStage::Settling { .. } => {
                    self.start_owned_cli_op(ex.op, true, false, cx)?;
                }
                stage => {
                    ex.stage = stage;
                    self.reinsert_cli(ex);
                }
            }
        }
        Ok(())
    }

    pub(crate) fn on_remote_cli_flood_login_finished(
        &mut self,
        prefix6: [u8; 6],
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        let Some(mut ex) = self.take_cli(prefix6) else {
            return Ok(());
        };
        let CliExchangeStage::FloodRecovery(_) = ex.stage else {
            return self.fail_cli(&ex.op, OpError::Timeout, cx);
        };
        match out {
            Ok(CommandOutput::Login(Some(info))) => {
                if !ex.op.target_kind.is_chat_contact() {
                    let ts = self.effective_room_wire_now(cx.clock);
                    self.advance_room_wire_ts(ex.op.public_key, ts);
                }
                if !info.is_admin() {
                    return self.fail_cli(&ex.op, OpError::PermissionDenied, cx);
                }
                ex.stage = CliExchangeStage::Settling {
                    settle_until: MonotonicMillis(
                        cx.clock
                            .monotonic
                            .0
                            .saturating_add(RECIPROCAL_PATH_SETTLE_DELAY_MS),
                    ),
                };
                self.reinsert_cli(ex);
                Ok(())
            }
            Ok(CommandOutput::Login(None)) => self.fail_cli(&ex.op, OpError::PermissionDenied, cx),
            Ok(_) => self.fail_cli(&ex.op, OpError::InvalidResponse, cx),
            Err(err) => {
                if !ex.op.target_kind.is_chat_contact() && matches!(err, SessionError::Timeout) {
                    let ts = self.effective_room_wire_now(cx.clock);
                    self.advance_room_wire_ts(ex.op.public_key, ts);
                }
                self.fail_cli(&ex.op, OpError::from_session_error(err), cx)
            }
        }
    }

    pub(crate) fn finish_cli_slot_and_advance(
        &mut self,
        op: &QueuedCliOp,
        result: Result<String, OpError>,
        cx: &mut Cx,
    ) -> AppRes {
        let _ = emit_cli_done(cx.fx, op.op_id, op.public_key, result);
        let prefix6 = op.prefix6();
        let next_queued = self.active.as_mut().and_then(|active| {
            let peer = active.remote_ops.cli.get_mut(&prefix6)?;
            if let Some(next_op) = peer.queued.pop_front() {
                Some(next_op)
            } else {
                if peer.active.is_none() {
                    active.remote_ops.cli.remove(&prefix6);
                }
                None
            }
        });
        if let Some(next_op) = next_queued {
            self.start_owned_cli_op(next_op, false, false, cx)?;
        }
        Ok(())
    }

    pub(crate) fn cancel_secret_cli_ops_on_lock(&mut self, cx: &mut Cx) -> AppRes {
        let Some(active) = self.active.as_mut() else {
            return Ok(());
        };
        let mut cancelled_active = Vec::new();
        for peer in active.remote_ops.cli.values_mut() {
            let mut kept = VecDeque::new();
            for q in std::mem::take(&mut peer.queued) {
                if q.is_secret {
                    let _ = emit_cli_done(cx.fx, q.op_id, q.public_key, Err(OpError::DeviceLocked));
                } else {
                    kept.push_back(q);
                }
            }
            peer.queued = kept;
            if peer.active.as_ref().is_some_and(|ex| {
                ex.op.is_secret || matches!(ex.stage, CliExchangeStage::FloodRecovery(_))
            }) && let Some(ex) = peer.active.take()
            {
                cancelled_active.push(ex);
            }
        }
        for ex in cancelled_active {
            if let Some(h) = ex.active_session_handle() {
                self.cancel_session_handle_into(h, cx.clock, cx.sq);
            }
            self.finish_cli_slot_and_advance(&ex.op, Err(OpError::DeviceLocked), cx)?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::remote_login::tests::{ack_writes, clk, pk, ready_engine, send_frames};
    use crate::types::EngineInput;
    use mc1_store::store::rooms::{REMOTE_NODE_ROLE_REPEATER, RemoteAdminTargetPresentation};
    use meshcore::{CommandCode, ResponseCode};

    fn cli_reply_frame(prefix6: &[u8; 6], text: &str) -> Vec<u8> {
        let mut f = vec![ResponseCode::ContactMessageReceivedV3.as_byte(), 12, 0, 0];
        f.extend_from_slice(prefix6);
        f.push(0x01);
        f.push(TextType::CliData.as_byte());
        f.extend_from_slice(&1_700_000_050u32.to_le_bytes());
        f.extend_from_slice(text.as_bytes());
        f
    }

    fn send_text_payload(frame: &[u8]) -> (TextType, &str) {
        assert_eq!(frame[0], CommandCode::SendMessage.as_byte());
        let tt = TextType::from_byte(frame[1]).unwrap();
        let text = std::str::from_utf8(&frame[13..]).unwrap();
        (tt, text)
    }

    #[test]
    fn cli_flood_recovery_returns_timeout_without_blank_login_and_uses_stored_secret() {
        let (_dir, store, mut e, g, rid) = ready_engine();
        let peer_pk = pk(0x61);
        let target = store
            .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
                radio_id: rid.0,
                public_key: peer_pk.to_vec(),
                name: "Rep1".to_owned(),
                role: REMOTE_NODE_ROLE_REPEATER,
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        store
            .update_remote_admin_target_login(target.id, ROOM_PERMISSION_ADMIN, Some(1.0))
            .unwrap();

        let op1 = RemoteOpId(500);
        let fx_scope = e
            .step(
                EngineInput::SendRemoteCliCommand {
                    op_id: op1,
                    target_id: target.id,
                    command: SecretString::new("get name"),
                    timeout_ms: Some(1_000),
                    accepts_any_response: false,
                },
                clk(1_000),
            )
            .unwrap();
        ack_writes(&mut e, &fx_scope, 1_002);
        let fx = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: vec![ResponseCode::Ok.as_byte()],
                },
                clk(1_004),
            )
            .unwrap();
        ack_writes(&mut e, &fx, 1_005);
        let mut sent = vec![ResponseCode::MessageSent.as_byte(), 0, 1, 2, 3, 4];
        sent.extend_from_slice(&500u32.to_le_bytes());
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: sent.clone(),
            },
            clk(1_010),
        )
        .unwrap();

        let fx_to = e.step(EngineInput::Tick, clk(5_000)).unwrap();
        assert!(
            send_frames(&fx_to).is_empty(),
            "missing stored secret must not start flood recovery or send blank SendLogin"
        );
        assert!(fx_to.iter().any(|x| matches!(
            x,
            EngineEffect::Op(crate::types::OpCompletion::RemoteCliCompleted {
                op_id,
                result: Err(OpError::Timeout),
                ..
            }) if *op_id == op1
        )));

        e.save_secret(
            SecretScope::RemoteAdmin,
            PublicKey(peer_pk),
            &SecretString::new("adm123"),
        );
        let op2 = RemoteOpId(501);
        let fx2 = e
            .step(
                EngineInput::SendRemoteCliCommand {
                    op_id: op2,
                    target_id: target.id,
                    command: SecretString::new("get name"),
                    timeout_ms: Some(1_000),
                    accepts_any_response: false,
                },
                clk(6_000),
            )
            .unwrap();
        ack_writes(&mut e, &fx2, 6_005);
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: sent,
            },
            clk(6_010),
        )
        .unwrap();
        let fx_to2 = e.step(EngineInput::Tick, clk(10_000)).unwrap();
        let get_contact = send_frames(&fx_to2);
        assert_eq!(get_contact.len(), 1);
        assert_eq!(get_contact[0].2[0], CommandCode::GetContactByKey.as_byte());
        ack_writes(&mut e, &fx_to2, 10_005);
        let mut contact_frame = vec![ResponseCode::Contact.as_byte()];
        contact_frame.extend_from_slice(&peer_pk);
        contact_frame.push(meshcore::ContactType::Repeater.as_byte());
        contact_frame.push(0);
        contact_frame.push(1);
        let mut path_buf = [0u8; 64];
        path_buf[0] = 0xAA;
        contact_frame.extend_from_slice(&path_buf);
        let mut name_buf = [0u8; 32];
        name_buf[..4].copy_from_slice(b"Rep1");
        contact_frame.extend_from_slice(&name_buf);
        contact_frame.extend_from_slice(&1_700_000_000u32.to_le_bytes());
        contact_frame.extend_from_slice(&0i32.to_le_bytes());
        contact_frame.extend_from_slice(&0i32.to_le_bytes());
        contact_frame.extend_from_slice(&1_700_000_000u32.to_le_bytes());
        let fx_reset = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: contact_frame,
                },
                clk(10_010),
            )
            .unwrap();
        assert_eq!(
            send_frames(&fx_reset)[0].2[0],
            CommandCode::ResetPath.as_byte()
        );
        ack_writes(&mut e, &fx_reset, 10_015);
        let fx_login = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: vec![ResponseCode::Ok.as_byte()],
                },
                clk(10_020),
            )
            .unwrap();
        let login_frame = send_frames(&fx_login)
            .into_iter()
            .find(|(_, _, b)| b[0] == CommandCode::SendLogin.as_byte())
            .expect("stored secret should trigger flood-recovery SendLogin");
        assert_eq!(&login_frame.2[33..], b"adm123");
    }

    #[test]
    fn empty_or_whitespace_remote_cli_line_encodes_as_single_space() {
        let (_dir, store, mut e, g, rid) = ready_engine();
        let peer_pk = pk(0x62);
        let prefix6: [u8; 6] = peer_pk[..6].try_into().unwrap();
        let target = store
            .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
                radio_id: rid.0,
                public_key: peer_pk.to_vec(),
                name: "RepBlank".to_owned(),
                role: REMOTE_NODE_ROLE_REPEATER,
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        store
            .update_remote_admin_target_login(target.id, ROOM_PERMISSION_ADMIN, Some(1.0))
            .unwrap();

        let op = RemoteOpId(600);
        let fx = e
            .step(
                EngineInput::SendRemoteCliCommand {
                    op_id: op,
                    target_id: target.id,
                    command: SecretString::new("   "),
                    timeout_ms: Some(1_000),
                    accepts_any_response: false,
                },
                clk(1_000),
            )
            .unwrap();
        let frames = send_frames(&fx);
        assert_eq!(frames.len(), 1);
        assert_eq!(send_text_payload(&frames[0].2), (TextType::CliData, " "));
        ack_writes(&mut e, &fx, 1_005);
        let mut sent = vec![ResponseCode::MessageSent.as_byte(), 0, 1, 2, 3, 4];
        sent.extend_from_slice(&500u32.to_le_bytes());
        let _ = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: sent,
                },
                clk(1_010),
            )
            .unwrap();
        let fx_done = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: cli_reply_frame(&prefix6, "OK - loaded 0 regions"),
                },
                clk(1_020),
            )
            .unwrap();
        assert!(fx_done.iter().any(|x| matches!(
            x,
            EngineEffect::Op(crate::types::OpCompletion::RemoteCliCompleted {
                op_id,
                result: Ok(reply),
                ..
            }) if *op_id == op && reply == "OK - loaded 0 regions"
        )));
    }
}
