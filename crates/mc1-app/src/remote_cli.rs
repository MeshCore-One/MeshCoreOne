use crate::engine::AppEngine;
use crate::error::{AppRes, CmdOut, Cx, Fx, OpError, push_ok};
use crate::link_dispatch::{CommandTag, RemoteCliStep};
use crate::link_types::MeshRequestPriority;
use crate::radio_cli::is_secret_cli_command;
use crate::radio_link::{CommandHandle, CommandOutput, RouteRepairPolicy};
use crate::remote_parsers::{
    classify_no_reply_command, is_admin_password_change_command, is_password_change_successful,
    rewrite_remote_cli_command, strip_leading_cli_spaces, validate_sensor_command,
};
use crate::remote_timeout::{
    DEFAULT_CLI_TIMEOUT_MS, FIRE_AND_FORGET_CLI_MS, RECIPROCAL_PATH_SETTLE_DELAY_MS, cli_timeout_ms,
};
use crate::secret_store::RemoteOpId;
use crate::types::{EngineClock, EngineEffect, SecretString};
use mc1_codecs::{MonotonicMillis, PublicKey, RadioId};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::store::rooms::{REMOTE_NODE_ROLE_SENSOR, ROOM_PERMISSION_ADMIN};
use mc1_store::{LogRedaction, mc1_log};
use meshcore::protocol_limits::MAX_DIRECT_MESSAGE_LENGTH;
use meshcore::{
    CliResponse, Command, InboundPacket, TextType, is_plausible_response, is_read_only_query,
    split_echoed_prefix,
};
use std::collections::VecDeque;
use tracing::Level;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum RegionLoadPeerState {
    Active,
    Dirty,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum RegionLoadPhase {
    None,
    Starting,
    BodyLine,
    Terminating,
}

fn is_region_load_start_command(command: &str) -> bool {
    let s = strip_leading_cli_spaces(command);
    s == "region load" || s.starts_with("region load ")
}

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

pub(crate) struct QueuedCliOp {
    pub(crate) op_id: RemoteOpId,
    pub(crate) radio_id: RadioId,
    pub(crate) public_key: PublicKey,
    pub(crate) is_chat_contact: bool,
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
    pub(crate) region_load_phase: RegionLoadPhase,
    pub(crate) retried_untagged: bool,
    pub(crate) stage: CliExchangeStage,
}

pub(crate) enum CliExchangeStage {
    FlushingRegionLoadSend {
        handle: CommandHandle,
        attempted_flood_recovery: bool,
        retried_untagged: bool,
    },
    FlushingRegionLoadWait {
        deadline: MonotonicMillis,
        attempted_flood_recovery: bool,
        retried_untagged: bool,
    },
    WaitingSendAck {
        handle: CommandHandle,
        silent_on_sent: bool,
        attempted_flood_recovery: bool,
    },
    WaitingReply {
        deadline: MonotonicMillis,
        attempted_flood_recovery: bool,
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
            CliExchangeStage::FlushingRegionLoadWait { deadline, .. }
            | CliExchangeStage::WaitingReply { deadline, .. }
            | CliExchangeStage::FireAndForgetWait(deadline) => Some(deadline),
            CliExchangeStage::Settling { settle_until } => Some(settle_until),
            _ => None,
        }
    }

    pub(crate) fn active_session_handle(&self) -> Option<CommandHandle> {
        match &self.stage {
            CliExchangeStage::FlushingRegionLoadSend { handle, .. }
            | CliExchangeStage::WaitingSendAck { handle, .. }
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

    pub(crate) fn clear_region_load_if_active(&mut self, prefix6: [u8; 6], phase: RegionLoadPhase) {
        if phase != RegionLoadPhase::None
            && let Some(a) = self.active.as_mut()
        {
            a.remote_ops
                .region_load_peers
                .insert(prefix6, RegionLoadPeerState::Dirty);
        }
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
        session_id: UuidBytes,
        raw_command: SecretString,
        timeout_ms: Option<u64>,
        accepts_any_response: bool,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let (radio_id, session) = match self.require_active_session(session_id) {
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
            &session.public_key,
            OpError::SessionNotFound,
            fx,
        )?
        else {
            return Ok(());
        };
        if session.permission_level != ROOM_PERMISSION_ADMIN {
            return emit_cli_done(fx, op_id, public_key, Err(OpError::PermissionDenied));
        }
        let is_sensor = session.role == REMOTE_NODE_ROLE_SENSOR;
        let prefix6: [u8; 6] = public_key.0[..6].try_into().unwrap_or([0u8; 6]);
        let region_load_pending = self.active.as_ref().is_some_and(|a| {
            a.remote_ops.region_load_peers.contains_key(&prefix6)
                || a.remote_ops.cli.get(&prefix6).is_some_and(|p| {
                    p.active
                        .as_ref()
                        .is_some_and(|ex| ex.region_load_phase == RegionLoadPhase::Starting)
                        || p.queued
                            .iter()
                            .any(|q| is_region_load_start_command(q.raw_command.as_str()))
                })
        });
        let rewritten = SecretString::from(rewrite_remote_cli_command(
            raw_command.as_str(),
            i64::from(clock.unix.0),
        ));
        if is_sensor
            && !(region_load_pending && raw_command.as_str().trim().is_empty())
            && let Err(err) = validate_sensor_command(rewritten.as_str())
        {
            return emit_cli_done(fx, op_id, public_key, Err(err));
        }
        let is_no_reply = classify_no_reply_command(rewritten.as_str()).is_some();
        let is_secret = is_secret_cli_command(raw_command.as_str())
            || is_secret_cli_command(rewritten.as_str());
        let op = QueuedCliOp {
            op_id,
            radio_id,
            public_key,
            is_chat_contact: false,
            command: rewritten,
            raw_command,
            is_secret,
            timeout_ms: if is_no_reply {
                FIRE_AND_FORGET_CLI_MS
            } else {
                timeout_ms.unwrap_or(DEFAULT_CLI_TIMEOUT_MS)
            },
            accepts_any_response: is_sensor || accepts_any_response,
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
        let is_no_reply = classify_no_reply_command(command.as_str()).is_some();
        let is_secret = is_secret_cli_command(raw_command.as_str());
        let op = QueuedCliOp {
            op_id,
            radio_id,
            public_key,
            is_chat_contact: true,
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
        let peer_region_state = self
            .active
            .as_ref()
            .and_then(|a| a.remote_ops.region_load_peers.get(&prefix6).copied());
        if !op.is_chat_contact
            && !op.raw_command.as_str().trim().is_empty()
            && peer_region_state == Some(RegionLoadPeerState::Dirty)
        {
            let Some(active) = self.active.as_mut() else {
                return emit_cli_done(cx.fx, op.op_id, op.public_key, Err(OpError::NotConnected));
            };
            let request_id = active.remote_ops.next_cli_request_id();
            let cmd = Command::SendText {
                destination_prefix: prefix6,
                text: meshcore::Secret::new(" ".to_owned()),
                timestamp_secs: cx.clock.unix.0,
                text_type: TextType::CliData,
                attempt: 0,
            };
            let tag = CommandTag::RemoteCli {
                prefix6,
                step: RemoteCliStep::Send(request_id),
            };
            return match self.enqueue_command_into(tag, cmd, cx.clock, cx.sq) {
                Ok(handle) => {
                    self.advance_room_wire_ts(op.public_key, cx.clock.unix.0);
                    self.reinsert_cli(ActiveCliExchange {
                        op,
                        request_id,
                        wire_prefix: String::new(),
                        region_load_phase: RegionLoadPhase::None,
                        retried_untagged,
                        stage: CliExchangeStage::FlushingRegionLoadSend {
                            handle,
                            attempted_flood_recovery,
                            retried_untagged,
                        },
                    });
                    Ok(())
                }
                Err(_) => self.fail_cli(&op, OpError::NotConnected, cx),
            };
        }
        let region_load_phase = if op.is_chat_contact {
            RegionLoadPhase::None
        } else if peer_region_state.is_some() {
            if op.raw_command.as_str().trim().is_empty() {
                RegionLoadPhase::Terminating
            } else {
                RegionLoadPhase::BodyLine
            }
        } else if is_region_load_start_command(op.raw_command.as_str()) {
            RegionLoadPhase::Starting
        } else {
            RegionLoadPhase::None
        };
        let stripped = strip_leading_cli_spaces(op.command.as_str());
        mc1_log!(Level::INFO, "sending remote CLI command", pub cmd = %LogRedaction::cli_command(stripped));
        let Some(active) = self.active.as_mut() else {
            return emit_cli_done(cx.fx, op.op_id, op.public_key, Err(OpError::NotConnected));
        };
        let request_id = active.remote_ops.next_cli_request_id();
        // Firmware parses `region_load_active` before `XX|` prefix stripping and preserves leading
        // spaces as tree indent; legacy pre-`XX|` peers are marked untagged on first fallback.
        let use_prefix = matches!(
            region_load_phase,
            RegionLoadPhase::None | RegionLoadPhase::Starting
        ) && !retried_untagged
            && active.remote_ops.cli_peer_tagged.get(&prefix6) != Some(&false)
            && stripped.len() >= 2
            && stripped.len() + 3 <= MAX_DIRECT_MESSAGE_LENGTH;
        let (wire_prefix, wire_command) = match region_load_phase {
            RegionLoadPhase::BodyLine => (String::new(), op.raw_command.as_str().to_owned()),
            RegionLoadPhase::Terminating => {
                // `CMD_SEND_TXT_MSG` requires at least 1 text byte (`len >= 14`).
                let raw = op.raw_command.as_str();
                (
                    String::new(),
                    if raw.is_empty() { " " } else { raw }.to_owned(),
                )
            }
            RegionLoadPhase::None | RegionLoadPhase::Starting if use_prefix => {
                let pfx = active.link.next_cli_wire_prefix();
                let cmd = format!("{pfx}{stripped}");
                (pfx, cmd)
            }
            RegionLoadPhase::None | RegionLoadPhase::Starting => {
                (String::new(), stripped.to_owned())
            }
        };
        let silent_on_sent = region_load_phase == RegionLoadPhase::BodyLine
            || (region_load_phase == RegionLoadPhase::Starting && wire_prefix.is_empty());
        op.accepts_any_response |= region_load_phase == RegionLoadPhase::Terminating;
        let cmd = Command::SendText {
            destination_prefix: prefix6,
            text: meshcore::Secret::new(wire_command),
            timestamp_secs: cx.clock.unix.0,
            text_type: if op.is_chat_contact {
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
                if !op.is_chat_contact {
                    self.advance_room_wire_ts(op.public_key, cx.clock.unix.0);
                }
                self.reinsert_cli(ActiveCliExchange {
                    op,
                    request_id,
                    wire_prefix,
                    region_load_phase,
                    retried_untagged,
                    stage: CliExchangeStage::WaitingSendAck {
                        handle,
                        silent_on_sent,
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
            CliExchangeStage::FlushingRegionLoadSend {
                attempted_flood_recovery,
                retried_untagged,
                ..
            } => {
                let sent_info = match out {
                    Ok(CommandOutput::Packet(InboundPacket::MessageSent(info))) => info,
                    Ok(_) => return self.fail_cli(&ex.op, OpError::InvalidResponse, cx),
                    Err(err) => {
                        return self.fail_cli(&ex.op, OpError::from_session_error(err), cx);
                    }
                };
                let deadline = MonotonicMillis(cx.clock.monotonic.0.saturating_add(
                    cli_timeout_ms(sent_info.suggested_timeout_ms, DEFAULT_CLI_TIMEOUT_MS, true),
                ));
                ex.stage = CliExchangeStage::FlushingRegionLoadWait {
                    deadline,
                    attempted_flood_recovery,
                    retried_untagged,
                };
                self.reinsert_cli(ex);
                Ok(())
            }
            CliExchangeStage::WaitingSendAck {
                silent_on_sent,
                attempted_flood_recovery,
                ..
            } => {
                let sent_info = match out {
                    Ok(CommandOutput::Packet(InboundPacket::MessageSent(info))) => info,
                    Ok(_) => {
                        if matches!(
                            ex.region_load_phase,
                            RegionLoadPhase::BodyLine | RegionLoadPhase::Terminating
                        ) {
                            self.clear_region_load_if_active(prefix6, ex.region_load_phase);
                        }
                        return self.fail_cli(&ex.op, OpError::InvalidResponse, cx);
                    }
                    Err(err) => {
                        if matches!(
                            ex.region_load_phase,
                            RegionLoadPhase::BodyLine | RegionLoadPhase::Terminating
                        ) {
                            self.clear_region_load_if_active(prefix6, ex.region_load_phase);
                        }
                        return self.fail_cli(&ex.op, OpError::from_session_error(err), cx);
                    }
                };
                if silent_on_sent {
                    if ex.region_load_phase == RegionLoadPhase::Starting
                        && let Some(active) = self.active.as_mut()
                    {
                        active
                            .remote_ops
                            .region_load_peers
                            .insert(prefix6, RegionLoadPeerState::Active);
                    }
                    return self.finish_cli_slot_and_advance(&ex.op, Ok(String::new()), cx);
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
        if self.active.as_ref().is_some_and(|a| {
            a.remote_ops
                .cli
                .get(&sender_prefix)
                .and_then(|p| p.active.as_ref())
                .is_some_and(|ex| {
                    matches!(ex.stage, CliExchangeStage::FlushingRegionLoadWait { .. })
                })
        }) && let Some(ex) = self.take_cli(sender_prefix)
            && let CliExchangeStage::FlushingRegionLoadWait {
                attempted_flood_recovery,
                retried_untagged,
                ..
            } = ex.stage
        {
            if let Some(active) = self.active.as_mut() {
                active.remote_ops.region_load_peers.remove(&sender_prefix);
            }
            return self.start_owned_cli_op(ex.op, attempted_flood_recovery, retried_untagged, cx);
        }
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
        // Log response byte length only; replies can contain secrets (e.g. get guest.password).
        mc1_log!(Level::INFO, "received remote CLI response", pub len = response_body.len());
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
        if let Some(active) = self.active.as_mut() {
            match ex.region_load_phase {
                RegionLoadPhase::Starting => {
                    active
                        .remote_ops
                        .region_load_peers
                        .insert(sender_prefix, RegionLoadPeerState::Active);
                }
                RegionLoadPhase::Terminating => {
                    active.remote_ops.region_load_peers.remove(&sender_prefix);
                }
                RegionLoadPhase::None | RegionLoadPhase::BodyLine => {}
            }
        }
        if !ex.op.is_chat_contact
            && is_admin_password_change_command(ex.op.raw_command.as_str())
            && is_password_change_successful(&response_body)
        {
            self.delete_secret(ex.op.public_key);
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
        if !ex.op.is_chat_contact
            && allow_flood
            && self.remote_flood_fallback_enabled
            && !self.has_active_failed_route_repair(
                ex.op.radio_id,
                ex.op.public_key,
                cx.clock.monotonic,
            )
        {
            let password = match self.secret_store.load_secret(ex.op.public_key) {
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
                RouteRepairPolicy::FloodOverride {
                    require_direct: true,
                },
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
                CliExchangeStage::FlushingRegionLoadWait {
                    attempted_flood_recovery,
                    ..
                } => {
                    if attempted_flood_recovery {
                        if let Some(active) = self.active.as_mut() {
                            active.remote_ops.region_load_peers.remove(&prefix6);
                        }
                        self.record_failed_route_repair(
                            ex.op.radio_id,
                            ex.op.public_key,
                            cx.clock.monotonic,
                        );
                        self.fail_cli(&ex.op, OpError::Timeout, cx)?;
                    } else {
                        self.try_cli_flood_recovery(ex, prefix6, true, cx)?;
                    }
                }
                CliExchangeStage::FireAndForgetWait(_) => {
                    self.finish_cli_slot_and_advance(&ex.op, Ok(String::new()), cx)?;
                }
                CliExchangeStage::WaitingReply {
                    attempted_flood_recovery,
                    ..
                } => {
                    self.clear_region_load_if_active(prefix6, ex.region_load_phase);
                    if attempted_flood_recovery {
                        self.record_failed_route_repair(
                            ex.op.radio_id,
                            ex.op.public_key,
                            cx.clock.monotonic,
                        );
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
            Err(err) => self.fail_cli(&ex.op, OpError::from_session_error(err), cx),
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
            self.clear_region_load_if_active(ex.op.prefix6(), ex.region_load_phase);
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
    use mc1_store::store::rooms::{REMOTE_NODE_ROLE_REPEATER, RoomSessionPresentation};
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
        let session = store
            .reuse_or_create_remote_node_session(&RoomSessionPresentation {
                radio_id: rid.0,
                public_key: peer_pk.to_vec(),
                name: "Rep1".to_owned(),
                role: REMOTE_NODE_ROLE_REPEATER,
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        store
            .update_remote_node_session_login(session.id, ROOM_PERMISSION_ADMIN, Some(1.0))
            .unwrap();

        let op1 = RemoteOpId(500);
        let fx = e
            .step(
                EngineInput::SendRemoteCliCommand {
                    op_id: op1,
                    session_id: session.id,
                    command: SecretString::new("get name"),
                    timeout_ms: Some(1_000),
                    accepts_any_response: false,
                },
                clk(1_000),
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

        e.save_secret(PublicKey(peer_pk), &SecretString::new("adm123"));
        let op2 = RemoteOpId(501);
        let fx2 = e
            .step(
                EngineInput::SendRemoteCliCommand {
                    op_id: op2,
                    session_id: session.id,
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
    fn region_load_timeout_retains_dirty_state_and_flushes_blank_line_before_next_cli() {
        let (_dir, store, mut e, g, rid) = ready_engine();
        let peer_pk = pk(0x62);
        let prefix6: [u8; 6] = peer_pk[..6].try_into().unwrap();
        let session = store
            .reuse_or_create_remote_node_session(&RoomSessionPresentation {
                radio_id: rid.0,
                public_key: peer_pk.to_vec(),
                name: "RepRegion".to_owned(),
                role: REMOTE_NODE_ROLE_REPEATER,
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        store
            .update_remote_node_session_login(session.id, ROOM_PERMISSION_ADMIN, Some(1.0))
            .unwrap();

        let op1 = RemoteOpId(600);
        let fx1 = e
            .step(
                EngineInput::SendRemoteCliCommand {
                    op_id: op1,
                    session_id: session.id,
                    command: SecretString::new("region load"),
                    timeout_ms: Some(1_000),
                    accepts_any_response: false,
                },
                clk(1_000),
            )
            .unwrap();
        ack_writes(&mut e, &fx1, 1_005);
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
        assert!(fx_to.iter().any(|x| matches!(
            x,
            EngineEffect::Op(crate::types::OpCompletion::RemoteCliCompleted {
                op_id,
                result: Err(OpError::Timeout),
                ..
            }) if *op_id == op1
        )));

        let op2 = RemoteOpId(601);
        let fx2 = e
            .step(
                EngineInput::SendRemoteCliCommand {
                    op_id: op2,
                    session_id: session.id,
                    command: SecretString::new("get name"),
                    timeout_ms: Some(2_000),
                    accepts_any_response: false,
                },
                clk(6_000),
            )
            .unwrap();
        let flush_frames = send_frames(&fx2);
        assert_eq!(flush_frames.len(), 1);
        let (tt, body) = send_text_payload(&flush_frames[0].2);
        assert_eq!(tt, TextType::CliData);
        assert_eq!(body, " ");
        ack_writes(&mut e, &fx2, 6_005);
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: sent.clone(),
            },
            clk(6_010),
        )
        .unwrap();

        let fx_flushed = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: cli_reply_frame(&prefix6, "OK - loaded 0 regions"),
                },
                clk(6_020),
            )
            .unwrap();
        assert!(
            !fx_flushed.iter().any(|x| matches!(
                x,
                EngineEffect::Op(crate::types::OpCompletion::RemoteCliCompleted { op_id, .. })
                    if *op_id == op2
            )),
            "blank-line reply must not complete the queued non-region command"
        );
        let cmd_frames = send_frames(&fx_flushed);
        assert_eq!(cmd_frames.len(), 1);
        let (_, sent_cmd) = send_text_payload(&cmd_frames[0].2);
        let (wire_prefix, stripped) = split_echoed_prefix(sent_cmd).expect("prefixed get name");
        assert_eq!(stripped, "get name");
        ack_writes(&mut e, &fx_flushed, 6_025);
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: sent,
            },
            clk(6_030),
        )
        .unwrap();

        let fx_done = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: cli_reply_frame(&prefix6, &format!("{wire_prefix}> RepeaterAlpha")),
                },
                clk(6_040),
            )
            .unwrap();
        assert!(fx_done.iter().any(|x| matches!(
            x,
            EngineEffect::Op(crate::types::OpCompletion::RemoteCliCompleted {
                op_id,
                result: Ok(reply),
                ..
            }) if *op_id == op2 && reply == "> RepeaterAlpha"
        )));
    }

    #[test]
    fn region_load_flush_timeout_attempts_flood_recovery_and_clears_dirty_on_terminal_timeout() {
        let (_dir, store, mut e, g, rid) = ready_engine();
        let peer_pk = pk(0x63);
        let prefix6: [u8; 6] = peer_pk[..6].try_into().unwrap();
        let session = store
            .reuse_or_create_remote_node_session(&RoomSessionPresentation {
                radio_id: rid.0,
                public_key: peer_pk.to_vec(),
                name: "RepFlushFlood".to_owned(),
                role: REMOTE_NODE_ROLE_REPEATER,
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        store
            .update_remote_node_session_login(session.id, ROOM_PERMISSION_ADMIN, Some(1.0))
            .unwrap();
        e.save_secret(PublicKey(peer_pk), &SecretString::new("adm123"));

        let mut sent = vec![ResponseCode::MessageSent.as_byte(), 0, 1, 2, 3, 4];
        sent.extend_from_slice(&500u32.to_le_bytes());

        let mut contact_frame = vec![ResponseCode::Contact.as_byte()];
        contact_frame.extend_from_slice(&peer_pk);
        contact_frame.push(meshcore::ContactType::Repeater.as_byte());
        contact_frame.push(0);
        contact_frame.push(1);
        let mut path_buf = [0u8; 64];
        path_buf[0] = 0xAB;
        contact_frame.extend_from_slice(&path_buf);
        let mut name_buf = [0u8; 32];
        name_buf[..4].copy_from_slice(b"RepF");
        contact_frame.extend_from_slice(&name_buf);
        contact_frame.extend_from_slice(&1_700_000_000u32.to_le_bytes());
        contact_frame.extend_from_slice(&0i32.to_le_bytes());
        contact_frame.extend_from_slice(&0i32.to_le_bytes());
        contact_frame.extend_from_slice(&1_700_000_000u32.to_le_bytes());

        let mut login_ok = vec![ResponseCode::LoginSuccess.as_byte(), 1];
        login_ok.extend_from_slice(&prefix6);

        let drive_flood_login =
            |e: &mut AppEngine, fx_to: &[EngineEffect], t: u64| -> (u64, Vec<EngineEffect>) {
                let get_contact = send_frames(fx_to);
                assert_eq!(get_contact.len(), 1);
                assert_eq!(get_contact[0].2[0], CommandCode::GetContactByKey.as_byte());
                ack_writes(e, fx_to, t + 5);
                let fx_reset = e
                    .step(
                        EngineInput::InboundFrame {
                            generation: g,
                            bytes: contact_frame.clone(),
                        },
                        clk(t + 10),
                    )
                    .unwrap();
                assert_eq!(
                    send_frames(&fx_reset)[0].2[0],
                    CommandCode::ResetPath.as_byte()
                );
                ack_writes(e, &fx_reset, t + 15);
                let fx_login = e
                    .step(
                        EngineInput::InboundFrame {
                            generation: g,
                            bytes: vec![ResponseCode::Ok.as_byte()],
                        },
                        clk(t + 20),
                    )
                    .unwrap();
                assert!(
                    send_frames(&fx_login)
                        .iter()
                        .any(|(_, _, b)| b[0] == CommandCode::SendLogin.as_byte()),
                    "flush timeout must trigger flood-recovery SendLogin"
                );
                ack_writes(e, &fx_login, t + 25);
                e.step(
                    EngineInput::InboundFrame {
                        generation: g,
                        bytes: sent.clone(),
                    },
                    clk(t + 30),
                )
                .unwrap();
                e.step(
                    EngineInput::InboundFrame {
                        generation: g,
                        bytes: login_ok.clone(),
                    },
                    clk(t + 35),
                )
                .unwrap();
                let settle_at = e.next_deadline().expect("settling deadline").0;
                let fx_retry = e.step(EngineInput::Tick, clk(settle_at)).unwrap();
                (settle_at, fx_retry)
            };

        let op1 = RemoteOpId(700);
        let fx1 = e
            .step(
                EngineInput::SendRemoteCliCommand {
                    op_id: op1,
                    session_id: session.id,
                    command: SecretString::new("region load"),
                    timeout_ms: Some(1_000),
                    accepts_any_response: false,
                },
                clk(1_000),
            )
            .unwrap();
        ack_writes(&mut e, &fx1, 1_005);
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: sent.clone(),
            },
            clk(1_010),
        )
        .unwrap();
        let d1 = e.next_deadline().unwrap().0;
        let fx_to1 = e.step(EngineInput::Tick, clk(d1)).unwrap();
        assert!(fx_to1.iter().any(|x| matches!(
            x,
            EngineEffect::Op(crate::types::OpCompletion::RemoteCliCompleted {
                op_id,
                result: Err(OpError::Timeout),
                ..
            }) if *op_id == op1
        )));

        let op2 = RemoteOpId(701);
        let fx2 = e
            .step(
                EngineInput::SendRemoteCliCommand {
                    op_id: op2,
                    session_id: session.id,
                    command: SecretString::new("get name"),
                    timeout_ms: Some(1_000),
                    accepts_any_response: false,
                },
                clk(d1 + 100),
            )
            .unwrap();
        assert_eq!(send_text_payload(&send_frames(&fx2)[0].2).1, " ");
        ack_writes(&mut e, &fx2, d1 + 105);
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: sent.clone(),
            },
            clk(d1 + 110),
        )
        .unwrap();

        let d_flush1 = e.next_deadline().unwrap().0;
        let fx_flush_to1 = e.step(EngineInput::Tick, clk(d_flush1)).unwrap();
        let (t_retry, fx_retry_flush) = drive_flood_login(&mut e, &fx_flush_to1, d_flush1);
        assert_eq!(
            send_text_payload(&send_frames(&fx_retry_flush)[0].2).1,
            " ",
            "settling after flood recovery retries the blank-line flush"
        );
        ack_writes(&mut e, &fx_retry_flush, t_retry + 5);
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: sent.clone(),
            },
            clk(t_retry + 10),
        )
        .unwrap();

        let d_flush2 = e.next_deadline().unwrap().0;
        let fx_terminal = e.step(EngineInput::Tick, clk(d_flush2)).unwrap();
        assert!(fx_terminal.iter().any(|x| matches!(
            x,
            EngineEffect::Op(crate::types::OpCompletion::RemoteCliCompleted {
                op_id,
                result: Err(OpError::Timeout),
                ..
            }) if *op_id == op2
        )));

        let op3 = RemoteOpId(702);
        let fx3 = e
            .step(
                EngineInput::SendRemoteCliCommand {
                    op_id: op3,
                    session_id: session.id,
                    command: SecretString::new("get name"),
                    timeout_ms: Some(1_000),
                    accepts_any_response: false,
                },
                clk(d_flush2 + 100),
            )
            .unwrap();
        let op3_frames = send_frames(&fx3);
        assert_eq!(op3_frames.len(), 1);
        let (_, sent_cmd) = send_text_payload(&op3_frames[0].2);
        let (wire_prefix, stripped) = split_echoed_prefix(sent_cmd)
            .expect("Dirty state must be cleared after terminal flush timeout");
        assert_eq!(stripped, "get name");
        ack_writes(&mut e, &fx3, d_flush2 + 105);
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: sent,
            },
            clk(d_flush2 + 110),
        )
        .unwrap();
        let fx_done = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: cli_reply_frame(&prefix6, &format!("{wire_prefix}> RepRecovered")),
                },
                clk(d_flush2 + 120),
            )
            .unwrap();
        assert!(fx_done.iter().any(|x| matches!(
            x,
            EngineEffect::Op(crate::types::OpCompletion::RemoteCliCompleted {
                op_id,
                result: Ok(reply),
                ..
            }) if *op_id == op3 && reply == "> RepRecovered"
        )));
    }
}
