use crate::contact_mutations::{ContactMutationOp, emit_cm_done};
use crate::engine::AppEngine;
use crate::error::{AppRes, CmdOut, Cx, Fx, OpError};
use crate::link_dispatch::CommandTag;
use crate::link_types::SessionError;
use crate::radio_link::CommandOutput;
use crate::secret_store::RemoteOpId;
use crate::settings::map_enqueue_err;
use crate::trace::emit_trace_done;
use crate::types::{DirtyScopes, EngineClock, EngineEffect};
use mc1_codecs::{ChannelSlotIndex, PublicKey, RadioId};
use mc1_store::codec::uuid_v4::UuidBytes;
use meshcore::lpp::{LppDataPoint, decode_lpp};
use meshcore::{
    BatteryInfo, Command, DeviceCapabilities, ErrorCode, InboundPacket, MeshContact,
    MessageSentInfo, RadioStats, Secret, StatsType, TelemetryResponse, TraceHashWidth,
};
use std::collections::{BTreeMap, BTreeSet, VecDeque};

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SimpleRadioOp {
    GetBattery,
    SendTrace {
        tag: u32,
        auth_code: u32,
        hash_width: TraceHashWidth,
        path: Vec<u8>,
    },
    SendNodeDiscoverRequest {
        filter: u8,
        prefix_only: bool,
        tag: u32,
        since_secs: Option<u32>,
    },
    SendAdvertisement {
        flood: bool,
    },
    ShareContact {
        public_key: PublicKey,
    },
    SetDevicePin {
        pin: Secret<u32>,
    },
    GetStatsRadio,
    GetTime,
    SetTime {
        unix_secs: u32,
    },
    QueryDevice,
    GetSelfTelemetry,
    GetCustomVars,
    SetCustomVar {
        key: String,
        value: Secret<String>,
    },
}

#[derive(Debug, Clone, PartialEq)]
pub enum RadioCommandOutput {
    Unit,
    Battery(BatteryInfo),
    TraceQueued(MessageSentInfo),
    NodeDiscoverTag(u32),
    RadioStats(RadioStats),
    CurrentTime(u32),
    DeviceCapabilities(DeviceCapabilities),
    Telemetry {
        raw: TelemetryResponse,
        points: Vec<LppDataPoint>,
    },
    CustomVars(BTreeMap<String, String>),
}

pub(crate) enum LocalRadioOp {
    Direct(fn(CommandOutput) -> Option<RadioCommandOutput>),
    NodeDiscover(u32),
    SetDevicePin {
        radio_id: RadioId,
        pin: u32,
    },
    SetChannel {
        radio_id: RadioId,
        index: u8,
        name: String,
        secret: Secret<[u8; 16]>,
    },
    ClearChannel {
        radio_id: RadioId,
        index: u8,
    },
    DeleteChannel {
        radio_id: RadioId,
        channel_id: UuidBytes,
        current_slot: u8,
        remaining_slots: VecDeque<u8>,
        cleared_slots: BTreeSet<ChannelSlotIndex>,
    },
    AddContact {
        radio_id: RadioId,
        contact: Box<MeshContact>,
    },
    ContactMutation(Box<ContactMutationOp>),
    TraceExecute,
}

impl LocalRadioOp {
    pub(crate) fn emit_error(&self, op_id: RemoteOpId, err: OpError, fx: &mut Fx) {
        match self {
            Self::ContactMutation(m) => {
                let _ = emit_cm_done(fx, op_id, m.contact_id, Err(err));
            }
            Self::TraceExecute => emit_trace_done(fx, op_id, Err(err)),
            _ => {
                let _ = emit_rc_err(fx, op_id, err);
            }
        }
    }
}

pub(crate) fn emit_rc_err(fx: &mut Fx, op_id: RemoteOpId, err: OpError) -> AppRes {
    fx.push(EngineEffect::Op(
        crate::types::OpCompletion::RadioCommandCompleted {
            op_id,
            result: Err(err),
        },
    ));
    Ok(())
}

impl AppEngine {
    pub(crate) fn enqueue_local_radio_op(
        &mut self,
        op_id: RemoteOpId,
        cmd: Command,
        op: LocalRadioOp,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        if self.ready_radio_id_and_max_channels().is_none() {
            op.emit_error(op_id, OpError::NotConnected, fx);
            return Ok(());
        }
        if self.has_active_op(op_id) {
            op.emit_error(op_id, OpError::Cancelled, fx);
            return Ok(());
        }
        let mut lq = VecDeque::new();
        let handle =
            match self.enqueue_command_into(CommandTag::LocalRadioOp(op_id), cmd, clock, &mut lq) {
                Ok(h) => h,
                Err(err) => {
                    op.emit_error(op_id, map_enqueue_err(err), fx);
                    return Ok(());
                }
            };
        if let Some(s) = self.session_mut() {
            s.settings.local_ops.insert(op_id, (handle, op));
        }
        self.drain_link_queue(lq, clock, fx)
    }

    pub(crate) fn handle_simple_radio_command(
        &mut self,
        op_id: RemoteOpId,
        op: SimpleRadioOp,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Some((radio_id, _)) = self.ready_radio_id_and_max_channels() else {
            return emit_rc_err(fx, op_id, OpError::NotConnected);
        };
        if let SimpleRadioOp::SendTrace { tag, .. } = &op
            && let Some(s) = self.session_mut()
            && !s.active_trace_tags.contains(tag)
        {
            crate::sync_inbound_extras::bounded_push_back(&mut s.active_trace_tags, 16, *tag);
        }
        use {
            Command as C, CommandOutput as O, InboundPacket as P, LocalRadioOp as L,
            RadioCommandOutput as R, SimpleRadioOp as S,
        };
        let unit: fn(O) -> Option<R> = |o| matches!(o, O::Unit).then_some(R::Unit);
        let (cmd, state) = match op {
            S::GetBattery => (
                C::GetBattery,
                L::Direct(|o| match o {
                    O::Packet(P::Battery(i)) => Some(R::Battery(i)),
                    _ => None,
                }),
            ),
            S::SendTrace {
                tag,
                auth_code,
                hash_width,
                path,
            } => (
                C::SendTrace {
                    tag,
                    auth_code,
                    hash_width,
                    path,
                },
                L::Direct(|o| match o {
                    O::Packet(P::MessageSent(i)) => Some(R::TraceQueued(i)),
                    _ => None,
                }),
            ),
            S::SendNodeDiscoverRequest {
                filter,
                prefix_only,
                tag,
                since_secs,
            } => (
                C::SendNodeDiscoverRequest {
                    filter,
                    prefix_only,
                    tag,
                    since_secs,
                },
                L::NodeDiscover(tag),
            ),
            S::SendAdvertisement { flood } => (C::SendAdvertisement { flood }, L::Direct(unit)),
            S::ShareContact { public_key } => (
                C::ShareContact {
                    public_key: public_key.0,
                },
                L::Direct(unit),
            ),
            S::SetDevicePin { pin } => {
                let raw = *pin;
                (
                    C::SetDevicePin { pin },
                    L::SetDevicePin { radio_id, pin: raw },
                )
            }
            S::GetStatsRadio => (
                C::GetStats(StatsType::Radio),
                L::Direct(|o| match o {
                    O::Packet(P::StatsRadio(s)) => Some(R::RadioStats(s)),
                    _ => None,
                }),
            ),
            S::GetTime => (
                C::GetTime,
                L::Direct(|o| match o {
                    O::Packet(P::CurrentTime(t)) => Some(R::CurrentTime(t)),
                    _ => None,
                }),
            ),
            S::SetTime { unix_secs } => (
                C::SetTime {
                    timestamp_secs: unix_secs,
                },
                L::Direct(unit),
            ),
            S::QueryDevice => (
                C::QueryDevice,
                L::Direct(|o| match o {
                    O::Packet(P::DeviceInfo(c)) => Some(R::DeviceCapabilities(c)),
                    _ => None,
                }),
            ),
            S::GetSelfTelemetry => (
                C::GetSelfTelemetry,
                L::Direct(|o| match o {
                    O::Packet(P::TelemetryResponse(raw)) => {
                        let points = decode_lpp(&raw.raw_data);
                        Some(R::Telemetry { raw, points })
                    }
                    _ => None,
                }),
            ),
            S::GetCustomVars => (
                C::GetCustomVars,
                L::Direct(|o| match o {
                    O::Packet(P::CustomVars(v)) => Some(R::CustomVars(v)),
                    _ => None,
                }),
            ),
            S::SetCustomVar { key, value } => (C::SetCustomVar { key, value }, L::Direct(unit)),
        };
        self.enqueue_local_radio_op(op_id, cmd, state, clock, fx)
    }

    pub(crate) fn handle_add_contact(
        &mut self,
        op_id: RemoteOpId,
        contact: MeshContact,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Some((radio_id, syncing_contacts)) = self.session().and_then(|s| {
            s.is_ready()
                .then_some((s.radio_id, s.sync.is_contact_sync_in_flight()))
        }) else {
            return emit_rc_err(fx, op_id, OpError::NotConnected);
        };
        if syncing_contacts {
            return emit_rc_err(fx, op_id, OpError::Busy);
        }
        self.enqueue_local_radio_op(
            op_id,
            Command::UpdateContact(contact.clone()),
            LocalRadioOp::AddContact {
                radio_id,
                contact: Box::new(contact),
            },
            clock,
            fx,
        )
    }

    pub(crate) fn on_local_radio_op_finished(
        &mut self,
        op_id: RemoteOpId,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        let Some((_, op)) = self
            .session_mut()
            .and_then(|s| s.settings.local_ops.remove(&op_id))
        else {
            return Ok(());
        };
        use {CommandOutput as O, LocalRadioOp as L, RadioCommandOutput as R};
        if let L::ContactMutation(m) = op {
            return self.on_contact_mutation_finished(op_id, *m, out, cx);
        }
        if matches!(op, L::TraceExecute) {
            return self.on_trace_execute_finished(op_id, out, cx);
        }
        let output = match out {
            Ok(out) => out,
            Err(SessionError::DeviceError { code })
                if matches!(op, L::AddContact { .. }) && code == ErrorCode::TableFull.as_byte() =>
            {
                return emit_rc_err(cx.fx, op_id, OpError::RadioContactsFull);
            }
            Err(err) => return emit_rc_err(cx.fx, op_id, OpError::from_session_error(err)),
        };
        let result = match (op, output) {
            (L::Direct(parse), out) => parse(out).ok_or(OpError::InvalidResponse),
            (L::NodeDiscover(tag), O::Unit) => Ok(R::NodeDiscoverTag(tag)),
            (L::SetDevicePin { radio_id, pin }, O::Unit) => {
                self.store.update_device_ble_pin(radio_id.0, pin)?;
                cx.fx.push(EngineEffect::Dirty(
                    DirtyScopes::DEVICES | DirtyScopes::SETTINGS,
                ));
                Ok(R::Unit)
            }
            (
                L::SetChannel {
                    radio_id,
                    index,
                    name,
                    secret,
                },
                O::Unit,
            ) => self.finish_set_channel(radio_id, index, name, secret, cx)?,
            (L::ClearChannel { radio_id, index }, O::Unit) => {
                self.finish_clear_channel(radio_id, index, cx)?
            }
            (
                L::DeleteChannel {
                    radio_id,
                    channel_id,
                    current_slot,
                    remaining_slots,
                    cleared_slots,
                },
                O::Unit,
            ) => {
                return self.finish_delete_channel_step(
                    op_id,
                    radio_id,
                    channel_id,
                    current_slot,
                    remaining_slots,
                    cleared_slots,
                    cx,
                );
            }
            (L::AddContact { radio_id, contact }, O::Unit) => {
                self.store.save_contact_from_frame(radio_id.0, &contact)?;
                let keys = self.store.fetch_contact_public_keys_by_prefix(radio_id.0)?;
                if let Some(s) = self.session_for_mut(radio_id) {
                    s.set_rx_log_contact_keys(keys);
                }
                cx.fx.push(EngineEffect::Dirty(DirtyScopes::CONTACTS));
                Ok(R::Unit)
            }
            _ => Err(OpError::InvalidResponse),
        };
        cx.fx.push(EngineEffect::Op(
            crate::types::OpCompletion::RadioCommandCompleted { op_id, result },
        ));
        Ok(())
    }
}
