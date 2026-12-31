use crate::engine::AppEngine;
use crate::error::{AppRes, CmdOut, Cx, Fx, OpError};
use crate::link_dispatch::CommandTag;
use crate::local_radio_ops::LocalRadioOp;
use crate::radio_link::CommandOutput;
use crate::secret_store::RemoteOpId;
use crate::settings::map_enqueue_err;
use crate::types::{EngineClock, EngineEffect, TraceExecutionMode, TraceExecutionOutput};
use mc1_codecs::{MonotonicMillis, RadioId};
use meshcore::{Command, InboundPacket, TraceHashWidth, TraceInfo};
use std::collections::VecDeque;

pub(crate) enum PendingTraceStage {
    Submitting,
    WaitingReply(MonotonicMillis),
}

pub(crate) struct PendingTrace {
    pub(crate) radio_id: RadioId,
    pub(crate) tag: u32,
    pub(crate) mode: TraceExecutionMode,
    pub(crate) started_mono: MonotonicMillis,
    pub(crate) stage: PendingTraceStage,
}

const TRACE_PATH_FALLBACK_TIMEOUT_MS: u64 = 30_000;
const TRACE_PATH_MIN_TIMEOUT_MS: u64 = 5_000;
const TRACE_PATH_MAX_TIMEOUT_MS: u64 = 60_000;
const TRACE_PATH_GRACE_MS: u64 = 8_000;
const TRACE_PING_FALLBACK_TIMEOUT_MS: u64 = 5_000;
const TRACE_PING_MIN_TIMEOUT_MS: u64 = 1_000;
const TRACE_PING_MAX_TIMEOUT_MS: u64 = 30_000;

pub const fn trace_response_timeout_ms(mode: TraceExecutionMode, suggested_timeout_ms: u32) -> u64 {
    let suggested = suggested_timeout_ms as u64;
    match mode {
        TraceExecutionMode::PathTrace => {
            if suggested == 0 {
                return TRACE_PATH_FALLBACK_TIMEOUT_MS;
            }
            let scaled = (suggested * 12) / 10 + TRACE_PATH_GRACE_MS;
            if scaled < TRACE_PATH_MIN_TIMEOUT_MS {
                TRACE_PATH_MIN_TIMEOUT_MS
            } else if scaled > TRACE_PATH_MAX_TIMEOUT_MS {
                TRACE_PATH_MAX_TIMEOUT_MS
            } else {
                scaled
            }
        }
        TraceExecutionMode::ZeroHopPing => {
            if suggested == 0 {
                return TRACE_PING_FALLBACK_TIMEOUT_MS;
            }
            let scaled = (suggested * 12) / 10;
            if scaled < TRACE_PING_MIN_TIMEOUT_MS {
                TRACE_PING_MIN_TIMEOUT_MS
            } else if scaled > TRACE_PING_MAX_TIMEOUT_MS {
                TRACE_PING_MAX_TIMEOUT_MS
            } else {
                scaled
            }
        }
    }
}

pub(crate) fn emit_trace_done(
    fx: &mut Fx,
    op_id: RemoteOpId,
    result: Result<TraceExecutionOutput, OpError>,
) {
    fx.push(EngineEffect::Op(
        crate::types::OpCompletion::TraceCompleted { op_id, result },
    ));
}

impl AppEngine {
    #[allow(clippy::too_many_arguments)]
    pub(crate) fn handle_execute_trace(
        &mut self,
        op_id: RemoteOpId,
        radio_id: RadioId,
        tag: u32,
        auth_code: u32,
        hash_width: TraceHashWidth,
        path: Vec<u8>,
        mode: TraceExecutionMode,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Some((active_radio_id, _)) = self.ready_radio_id_and_max_channels() else {
            emit_trace_done(fx, op_id, Err(OpError::NotConnected));
            return Ok(());
        };
        if active_radio_id != radio_id {
            emit_trace_done(fx, op_id, Err(OpError::NotConnected));
            return Ok(());
        }
        if self.has_active_op(op_id) {
            emit_trace_done(fx, op_id, Err(OpError::Cancelled));
            return Ok(());
        }
        let mut lq = VecDeque::new();
        let handle = match self.enqueue_command_into(
            CommandTag::LocalRadioOp(op_id),
            Command::SendTrace {
                tag,
                auth_code,
                hash_width,
                path,
            },
            clock,
            &mut lq,
        ) {
            Ok(h) => h,
            Err(err) => {
                emit_trace_done(fx, op_id, Err(map_enqueue_err(err)));
                return Ok(());
            }
        };
        if let Some(s) = self.session_mut() {
            if !s.active_trace_tags.contains(&tag) {
                crate::sync_inbound_extras::bounded_push_back(&mut s.active_trace_tags, 16, tag);
            }
            s.settings.pending_traces.insert(
                op_id,
                PendingTrace {
                    radio_id,
                    tag,
                    mode,
                    started_mono: clock.monotonic,
                    stage: PendingTraceStage::Submitting,
                },
            );
            s.settings
                .local_ops
                .insert(op_id, (handle, LocalRadioOp::TraceExecute));
        }
        self.drain_link_queue(lq, clock, fx)
    }

    pub(crate) fn on_trace_execute_finished(
        &mut self,
        op_id: RemoteOpId,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        let Some(s) = self.session_mut() else {
            return Ok(());
        };
        let err = match out {
            Ok(CommandOutput::Packet(InboundPacket::MessageSent(sent))) => {
                if let Some(t) = s.settings.pending_traces.get_mut(&op_id) {
                    let timeout = trace_response_timeout_ms(t.mode, sent.suggested_timeout_ms);
                    t.stage = PendingTraceStage::WaitingReply(MonotonicMillis(
                        cx.clock.monotonic.0.saturating_add(timeout),
                    ));
                }
                return Ok(());
            }
            Ok(_) => OpError::InvalidResponse,
            Err(err) => OpError::from_session_error(err),
        };
        if let Some(t) = s.settings.pending_traces.remove(&op_id) {
            s.active_trace_tags.retain(|&x| x != t.tag);
            emit_trace_done(cx.fx, op_id, Err(err));
        }
        Ok(())
    }

    pub(crate) fn complete_pending_trace_data(
        &mut self,
        trace: &TraceInfo,
        clock: EngineClock,
        fx: &mut Fx,
    ) {
        let Some((op_id, started_mono)) = self.session_mut().and_then(|s| {
            let active_radio = s.radio_id;
            let op_id = *s
                .settings
                .pending_traces
                .iter()
                .find(|(_, t)| t.tag == trace.tag && t.radio_id == active_radio)?
                .0;
            let t = s.settings.pending_traces.remove(&op_id)?;
            Some((op_id, t.started_mono))
        }) else {
            return;
        };
        let round_trip_ms =
            u32::try_from(clock.monotonic.0.saturating_sub(started_mono.0)).unwrap_or(u32::MAX);
        emit_trace_done(
            fx,
            op_id,
            Ok(TraceExecutionOutput::TraceData {
                trace: trace.clone(),
                round_trip_ms,
            }),
        );
    }

    pub(crate) fn complete_pending_trace_snr(
        &mut self,
        radio_id: RadioId,
        tag: u32,
        local_snr: f64,
        remote_snr: Option<f64>,
        clock: EngineClock,
        fx: &mut Fx,
    ) {
        let Some((op_id, started_mono)) = self.session_for_mut(radio_id).and_then(|s| {
            let op_id = *s
                .settings
                .pending_traces
                .iter()
                .find(|(_, t)| {
                    t.mode == TraceExecutionMode::ZeroHopPing
                        && t.tag == tag
                        && t.radio_id == radio_id
                })?
                .0;
            let t = s.settings.pending_traces.remove(&op_id)?;
            s.active_trace_tags.retain(|&x| x != tag);
            Some((op_id, t.started_mono))
        }) else {
            return;
        };
        let round_trip_ms =
            u32::try_from(clock.monotonic.0.saturating_sub(started_mono.0)).unwrap_or(u32::MAX);
        emit_trace_done(
            fx,
            op_id,
            Ok(TraceExecutionOutput::SnrObserved {
                tag,
                local_snr,
                remote_snr,
                round_trip_ms,
            }),
        );
    }

    pub(crate) fn fire_due_trace_timers(&mut self, clock: EngineClock, fx: &mut Fx) {
        let expired: Vec<(RemoteOpId, u32)> = self
            .session_mut()
            .map(|s| {
                let ids: Vec<RemoteOpId> = s
                    .settings
                    .pending_traces
                    .iter()
                    .filter_map(|(&id, t)| match t.stage {
                        PendingTraceStage::WaitingReply(dl) if clock.monotonic >= dl => Some(id),
                        _ => None,
                    })
                    .collect();
                ids.into_iter()
                    .filter_map(|id| s.settings.pending_traces.remove(&id).map(|t| (id, t.tag)))
                    .collect()
            })
            .unwrap_or_default();
        for (op_id, tag) in expired {
            if let Some(s) = self.session_mut()
                && !s.settings.pending_traces.values().any(|t| t.tag == tag)
            {
                s.active_trace_tags.retain(|&x| x != tag);
            }
            emit_trace_done(fx, op_id, Err(OpError::Timeout));
        }
    }
}
