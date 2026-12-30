use crate::engine::AppEngine;
use crate::error::{AppRes, CmdOut, Cx, Fx, Lq, OpError, push_ok};
use crate::link_dispatch::CommandTag;
use crate::link_types::{MeshRequestPriority, SessionError};
use crate::radio_link::{CommandHandle, CommandOutput, RouteRepairPolicy};
use crate::secret_store::RemoteOpId;
use crate::types::{AccessListEntry, EngineClock, EngineEffect, RemoteAdminOutput};
use crate::watchlist::WATCHLIST_SELF_TELEMETRY_CHANNEL;
use mc1_codecs::{PublicKey, RadioId};
use mc1_store::backup::dto::{LppSensorType, NeighborSnapshotEntryDto, TelemetrySnapshotEntryDto};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::codec::uuid_v5::unix_secs_to_ms;
use mc1_store::store::NodeStatusMetrics;
use meshcore::lpp::{LppDataPoint, LppValue, decode_lpp};
use meshcore::{
    Command, ContactType, ErrorCode, InboundPacket, Neighbour, PathInfo, StatusResponse,
};
use std::collections::BTreeSet;

#[derive(Debug, Clone)]
pub(crate) enum PathDiscoveryStage {
    Discovering,
    ReadingContact(PathInfo),
    UpdatingContact(PathInfo),
}

pub(crate) struct ActivePathDiscovery {
    pub(crate) handle: CommandHandle,
    pub(crate) stage: PathDiscoveryStage,
}

pub const REPEATER_NEIGHBOUR_BUFFER_BYTES: usize = 130;
const NEIGHBOUR_ENTRY_FIXED_BYTES: usize = 4 + 1;

pub const fn max_neighbours_per_page(prefix_len: usize) -> usize {
    REPEATER_NEIGHBOUR_BUFFER_BYTES / (prefix_len + NEIGHBOUR_ENTRY_FIXED_BYTES)
}

const _: () = assert!(max_neighbours_per_page(6) == 11);

pub const NEIGHBOUR_PAGE_SIZE: u8 = 255;
pub const MAX_NEIGHBOUR_PAGES: usize = 8;

fn emit_admin_done(
    fx: &mut Fx,
    op_id: RemoteOpId,
    public_key: PublicKey,
    result: Result<RemoteAdminOutput, OpError>,
) -> AppRes {
    push_ok(
        fx,
        EngineEffect::Op(crate::types::OpCompletion::RemoteAdminCompleted {
            op_id,
            public_key,
            result,
        }),
    )
}

pub(crate) struct ActiveRemoteAdminOp {
    pub(crate) op_id: RemoteOpId,
    pub(crate) radio_id: RadioId,
    pub(crate) public_key: PublicKey,
    pub(crate) kind: RemoteAdminOpKind,
}

pub(crate) enum RemoteAdminOpKind {
    Query(RemoteQueryOp),
    DiscoverPath(ActivePathDiscovery),
}

pub(crate) struct RemoteQueryOp {
    pub(crate) kind: RemoteQueryKind,
    pub(crate) allow_flood_fallback: bool,
    pub(crate) handle: CommandHandle,
}

pub(crate) enum RemoteQueryKind {
    Single(BinaryQueryRequest),
    AllNeighbours {
        order_by: u8,
        pubkey_prefix_length: u8,
        priority: MeshRequestPriority,
        pages_fetched: usize,
        raw_received: usize,
        next_offset: u16,
        total_count: i16,
        accumulated: Vec<Neighbour>,
    },
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum BinaryQueryRequest {
    Status {
        contact_type: Option<ContactType>,
        priority: MeshRequestPriority,
    },
    Telemetry {
        priority: MeshRequestPriority,
    },
    AvgMinMax {
        start_secs_ago: u32,
        end_secs_ago: u32,
        priority: MeshRequestPriority,
    },
    AccessList {
        priority: MeshRequestPriority,
    },
    OwnerInfo {
        priority: MeshRequestPriority,
    },
    Neighbours {
        count: u8,
        offset: u16,
        order_by: u8,
        pubkey_prefix_length: u8,
        priority: MeshRequestPriority,
    },
}

fn is_query_allowed_for_contact_type(ct: ContactType, kind: &RemoteQueryKind) -> bool {
    use BinaryQueryRequest as B;
    match kind {
        RemoteQueryKind::Single(B::Status { .. }) => {
            matches!(ct, ContactType::Repeater | ContactType::Room)
        }
        RemoteQueryKind::Single(B::Telemetry { .. }) => matches!(
            ct,
            ContactType::Chat | ContactType::Repeater | ContactType::Room | ContactType::Sensor
        ),
        RemoteQueryKind::Single(B::AvgMinMax { .. }) => ct == ContactType::Sensor,
        RemoteQueryKind::Single(B::AccessList { .. }) => matches!(
            ct,
            ContactType::Repeater | ContactType::Room | ContactType::Sensor
        ),
        RemoteQueryKind::Single(B::OwnerInfo { .. } | B::Neighbours { .. })
        | RemoteQueryKind::AllNeighbours { .. } => ct == ContactType::Repeater,
    }
}

fn parse_access_list(data: &[u8]) -> Vec<AccessListEntry> {
    let mut entries = Vec::new();
    for chunk in data.as_chunks::<7>().0 {
        let permissions = chunk[6];
        if permissions == 0 {
            break;
        }
        let mut public_key_prefix = [0u8; 6];
        public_key_prefix.copy_from_slice(&chunk[..6]);
        entries.push(AccessListEntry {
            public_key_prefix,
            permissions,
        });
    }
    entries
}

impl RemoteQueryKind {
    fn mesh_command(
        &self,
        public_key: [u8; 32],
        tag: u32,
        resolved_contact_type: Option<ContactType>,
    ) -> (Command, MeshRequestPriority, Option<ContactType>) {
        use BinaryQueryRequest as B;
        match self {
            Self::Single(B::Status {
                contact_type,
                priority,
            }) => (
                Command::RequestStatus { public_key },
                *priority,
                resolved_contact_type.or(*contact_type),
            ),
            Self::Single(B::Telemetry { priority }) => {
                (Command::RequestTelemetry { public_key }, *priority, None)
            }
            Self::Single(B::AvgMinMax {
                start_secs_ago,
                end_secs_ago,
                priority,
            }) => (
                Command::RequestAvgMinMax {
                    public_key,
                    start_secs_ago: *start_secs_ago,
                    end_secs_ago: *end_secs_ago,
                },
                *priority,
                None,
            ),
            Self::Single(B::AccessList { priority }) => {
                (Command::RequestAccessList { public_key }, *priority, None)
            }
            Self::Single(B::OwnerInfo { priority }) => {
                (Command::RequestOwnerInfo { public_key }, *priority, None)
            }
            Self::Single(B::Neighbours {
                count,
                offset,
                order_by,
                pubkey_prefix_length,
                priority,
            }) => (
                Command::RequestNeighbours {
                    public_key,
                    count: *count,
                    offset: *offset,
                    order_by: *order_by,
                    pubkey_prefix_length: *pubkey_prefix_length,
                    tag,
                },
                *priority,
                None,
            ),
            Self::AllNeighbours {
                order_by,
                pubkey_prefix_length,
                priority,
                next_offset,
                ..
            } => (
                Command::RequestNeighbours {
                    public_key,
                    count: NEIGHBOUR_PAGE_SIZE,
                    offset: *next_offset,
                    order_by: *order_by,
                    pubkey_prefix_length: *pubkey_prefix_length,
                    tag,
                },
                *priority,
                None,
            ),
        }
    }
}

impl ActiveRemoteAdminOp {
    pub(crate) fn active_session_handle(&self) -> Option<CommandHandle> {
        match &self.kind {
            RemoteAdminOpKind::Query(q) => Some(q.handle),
            RemoteAdminOpKind::DiscoverPath(d) => Some(d.handle),
        }
    }
}

pub(crate) fn emit_admin_abort(fx: &mut Fx, op: &ActiveRemoteAdminOp, reason: OpError) {
    let _ = emit_admin_done(fx, op.op_id, op.public_key, Err(reason));
}

type TelemetrySnapshotParts = (
    Vec<TelemetrySnapshotEntryDto>,
    Option<(f64, f64, Option<f64>)>,
);

pub(crate) fn lpp_points_to_snapshot_entries(points: &[LppDataPoint]) -> TelemetrySnapshotParts {
    let (mut entries, mut location) = (Vec::new(), None);
    let mut seen_temp_channels = BTreeSet::new();
    for pt in points {
        let channel = i64::from(pt.channel);
        let val = match pt.value {
            LppValue::Digital(v) => Some(if v { 1.0 } else { 0.0 }),
            LppValue::Integer(v) => Some(v as f64),
            LppValue::Float(v) => v.is_finite().then_some(v),
            LppValue::Timestamp(v) => Some(f64::from(v)),
            LppValue::Gps {
                latitude,
                longitude,
                altitude,
            } => {
                if latitude.is_finite() && longitude.is_finite() {
                    location = Some((
                        latitude,
                        longitude,
                        altitude.is_finite().then_some(altitude),
                    ));
                }
                None
            }
            LppValue::Vector3 { .. } | LppValue::Rgb { .. } | LppValue::Polyline(_) => None,
        };
        if let Some(value) = val {
            let is_mcu_temperature =
                pt.sensor_type == LppSensorType::Temperature && !seen_temp_channels.insert(channel);
            entries.push(TelemetrySnapshotEntryDto {
                channel,
                is_mcu_temperature,
                sensor_type: pt.sensor_type,
                value,
            });
        }
    }
    (entries, location)
}

pub(crate) fn status_to_metrics(s: &StatusResponse) -> NodeStatusMetrics {
    let (rx_airtime_seconds, receive_errors) = match s.tail {
        meshcore::StatusTail::Repeater56 {
            rx_airtime,
            receive_errors,
        } => (Some(rx_airtime), Some(receive_errors)),
        _ => (None, None),
    };
    NodeStatusMetrics {
        battery_millivolts: Some(s.battery_mv),
        last_snr: Some(s.last_snr()),
        last_rssi: Some(s.last_rssi),
        noise_floor: Some(s.noise_floor),
        uptime_seconds: Some(s.uptime),
        rx_airtime_seconds,
        packets_sent: Some(s.packets_sent),
        packets_received: Some(s.packets_received),
        receive_errors,
        sent_direct: Some(s.sent_direct),
        sent_flood: Some(s.sent_flood),
        received_direct: Some(s.received_direct),
        received_flood: Some(s.received_flood),
        direct_duplicates: Some(u32::from(s.direct_duplicates)),
        flood_duplicates: Some(u32::from(s.flood_duplicates)),
        posted_count: s.room_server_posted_count(),
        post_push_count: s.room_server_post_push_count(),
    }
}

impl AppEngine {
    pub(crate) fn take_admin(&mut self, op_id: RemoteOpId) -> Option<ActiveRemoteAdminOp> {
        self.session_mut()
            .and_then(|s| s.remote_ops.active_admins.remove(&op_id))
    }

    pub(crate) fn reinsert_admin(&mut self, op: ActiveRemoteAdminOp) {
        if let Some(s) = self.session_mut() {
            s.remote_ops.active_admins.insert(op.op_id, op);
        }
    }

    pub(crate) fn handle_binary_query_request(
        &mut self,
        op_id: RemoteOpId,
        public_key: PublicKey,
        request: BinaryQueryRequest,
        allow_flood_fallback: bool,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        self.start_remote_query(
            op_id,
            public_key,
            RemoteQueryKind::Single(request),
            allow_flood_fallback,
            clock,
            fx,
        )
    }

    #[allow(clippy::too_many_arguments)]
    pub(crate) fn handle_fetch_all_remote_neighbours(
        &mut self,
        op_id: RemoteOpId,
        public_key: PublicKey,
        order_by: u8,
        pubkey_prefix_length: u8,
        priority: MeshRequestPriority,
        allow_flood_fallback: bool,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        self.start_remote_query(
            op_id,
            public_key,
            RemoteQueryKind::AllNeighbours {
                order_by,
                pubkey_prefix_length,
                priority,
                pages_fetched: 0,
                raw_received: 0,
                next_offset: 0,
                total_count: 0,
                accumulated: Vec::new(),
            },
            allow_flood_fallback,
            clock,
            fx,
        )
    }

    fn start_remote_query(
        &mut self,
        op_id: RemoteOpId,
        public_key: PublicKey,
        kind: RemoteQueryKind,
        allow_flood_fallback: bool,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let radio_id = match self.require_ready_radio_id() {
            Ok(rid) => rid,
            Err(err) => return emit_admin_done(fx, op_id, public_key, Err(err)),
        };
        if self.has_active_op(op_id) {
            return emit_admin_done(fx, op_id, public_key, Err(OpError::Busy));
        }
        let store_ct = self
            .store
            .fetch_contact_without_avatar_by_public_key(radio_id.0, &public_key.0)?
            .and_then(|c| ContactType::from_known_byte(c.node_type.as_byte()));
        let effective_ct = store_ct.or(match &kind {
            RemoteQueryKind::Single(BinaryQueryRequest::Status { contact_type, .. }) => {
                *contact_type
            }
            _ => None,
        });
        if let Some(ct) = effective_ct
            && !is_query_allowed_for_contact_type(ct, &kind)
        {
            return emit_admin_done(fx, op_id, public_key, Err(OpError::InvalidInput));
        }
        self.with_sq(clock, fx, |this, cx| {
            this.enqueue_remote_query(
                op_id,
                radio_id,
                public_key,
                kind,
                effective_ct,
                allow_flood_fallback,
                cx,
            )
        })
    }

    #[allow(clippy::too_many_arguments)]
    fn enqueue_remote_query(
        &mut self,
        op_id: RemoteOpId,
        radio_id: RadioId,
        public_key: PublicKey,
        kind: RemoteQueryKind,
        resolved_contact_type: Option<ContactType>,
        allow_flood_fallback: bool,
        cx: &mut Cx,
    ) -> AppRes {
        let tag = self.session_mut().map_or(1, |s| s.remote_ops.next_tag());
        let (cmd, priority, contact_type) =
            kind.mesh_command(public_key.0, tag, resolved_contact_type);
        let cmd_tag = CommandTag::RemoteAdminQuery(op_id);
        let repair = if allow_flood_fallback && self.remote_flood_fallback_enabled {
            RouteRepairPolicy::FallbackOnTimeout
        } else {
            RouteRepairPolicy::None
        };
        match self.enqueue_mesh_command_into(
            cmd_tag,
            cmd,
            priority,
            contact_type,
            repair,
            cx.clock,
            cx.sq,
        ) {
            Ok(handle) => {
                self.reinsert_admin(ActiveRemoteAdminOp {
                    op_id,
                    radio_id,
                    public_key,
                    kind: RemoteAdminOpKind::Query(RemoteQueryOp {
                        kind,
                        allow_flood_fallback,
                        handle,
                    }),
                });
                Ok(())
            }
            Err(_) => emit_admin_done(cx.fx, op_id, public_key, Err(OpError::NotConnected)),
        }
    }

    pub(crate) fn on_remote_admin_query_finished(
        &mut self,
        op_id: RemoteOpId,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        let Some(mut op) = self.take_admin(op_id) else {
            return Ok(());
        };
        let RemoteAdminOpKind::Query(ref mut q) = op.kind else {
            return Ok(());
        };
        match out {
            Ok(output) => match &mut q.kind {
                RemoteQueryKind::Single(req) => {
                    let now_ms = unix_secs_to_ms(cx.clock.unix.0);
                    let mapped = match (req, output) {
                        (_, CommandOutput::Status(status)) => {
                            let metrics = status_to_metrics(&status);
                            let _ = self.store.record_node_status_snapshot(
                                &op.public_key.0,
                                Some(&metrics),
                                None,
                                None,
                                None,
                                now_ms,
                            )?;
                            self.clear_watchlist_failure_for_public_key(
                                op.radio_id,
                                op.public_key,
                                cx.fx,
                            )?;
                            Ok(RemoteAdminOutput::Status(status))
                        }
                        (_, CommandOutput::Packet(InboundPacket::TelemetryResponse(raw))) => {
                            let points = decode_lpp(&raw.raw_data);
                            let (entries, location) = lpp_points_to_snapshot_entries(&points);
                            let has_battery = entries.iter().any(|e| {
                                e.channel == WATCHLIST_SELF_TELEMETRY_CHANNEL
                                    && e.sensor_type == LppSensorType::Voltage
                            });
                            let slice = (!entries.is_empty()).then_some(entries.as_slice());
                            if slice.is_some() || location.is_some() {
                                let _ = self.store.record_node_status_snapshot(
                                    &op.public_key.0,
                                    None,
                                    slice,
                                    None,
                                    location,
                                    now_ms,
                                )?;
                            }
                            if has_battery {
                                self.clear_watchlist_failure_for_public_key(
                                    op.radio_id,
                                    op.public_key,
                                    cx.fx,
                                )?;
                            }
                            Ok(RemoteAdminOutput::Telemetry { raw, points })
                        }
                        (
                            BinaryQueryRequest::AvgMinMax { .. },
                            CommandOutput::Binary { tag, data },
                        ) => Ok(RemoteAdminOutput::AvgMinMax {
                            tag,
                            raw_data: data,
                        }),
                        (
                            BinaryQueryRequest::AccessList { .. },
                            CommandOutput::Binary { tag, data },
                        ) => Ok(RemoteAdminOutput::AccessList {
                            tag,
                            entries: parse_access_list(&data),
                        }),
                        (_, CommandOutput::OwnerInfo(info)) => {
                            Ok(RemoteAdminOutput::OwnerInfo(info))
                        }
                        (_, CommandOutput::Neighbours(nb)) => Ok(RemoteAdminOutput::Neighbours(nb)),
                        _ => Err(OpError::InvalidResponse),
                    };
                    emit_admin_done(cx.fx, op.op_id, op.public_key, mapped)
                }
                RemoteQueryKind::AllNeighbours {
                    pages_fetched,
                    raw_received,
                    next_offset,
                    total_count,
                    accumulated,
                    ..
                } => {
                    let CommandOutput::Neighbours(page) = output else {
                        return emit_admin_done(
                            cx.fx,
                            op.op_id,
                            op.public_key,
                            Err(OpError::InvalidResponse),
                        );
                    };
                    let raw_count = page.neighbours.len();
                    *pages_fetched = pages_fetched.saturating_add(1);
                    *total_count = page.total_count;
                    *raw_received = raw_received.saturating_add(raw_count);
                    *next_offset =
                        next_offset.saturating_add(u16::try_from(raw_count).unwrap_or(u16::MAX));
                    accumulated.extend(page.neighbours);
                    if raw_count == 0
                        || *raw_received >= usize::try_from(page.total_count).unwrap_or(0)
                        || *pages_fetched >= MAX_NEIGHBOUR_PAGES
                        || *next_offset == u16::MAX
                    {
                        let (total_count, pages_fetched) = (*total_count, *pages_fetched);
                        let deduped = std::mem::take(accumulated);
                        return self.finish_all_neighbours(
                            op.op_id,
                            op.public_key,
                            total_count,
                            pages_fetched,
                            deduped,
                            cx,
                        );
                    }
                    let RemoteAdminOpKind::Query(RemoteQueryOp {
                        kind,
                        allow_flood_fallback,
                        ..
                    }) = op.kind
                    else {
                        return Ok(());
                    };
                    self.enqueue_remote_query(
                        op.op_id,
                        op.radio_id,
                        op.public_key,
                        kind,
                        Some(ContactType::Repeater),
                        allow_flood_fallback,
                        cx,
                    )
                }
            },
            Err(err) => emit_admin_done(
                cx.fx,
                op.op_id,
                op.public_key,
                Err(OpError::from_session_error(err)),
            ),
        }
    }

    fn finish_all_neighbours(
        &mut self,
        op_id: RemoteOpId,
        public_key: PublicKey,
        total_count: i16,
        pages_fetched: usize,
        raw: Vec<Neighbour>,
        cx: &mut Cx,
    ) -> AppRes {
        let mut seen = BTreeSet::new();
        let deduped: Vec<_> = raw
            .into_iter()
            .filter(|nb| seen.insert(nb.public_key_prefix.clone()))
            .collect();
        let entries: Vec<_> = deduped
            .iter()
            .map(|n| NeighborSnapshotEntryDto {
                public_key_prefix: n.public_key_prefix.clone(),
                snr: n.snr(),
                seconds_ago: i64::from(n.seconds_ago),
            })
            .collect();
        let _ = self.store.record_node_status_snapshot(
            &public_key.0,
            None,
            None,
            Some(&entries),
            None,
            unix_secs_to_ms(cx.clock.unix.0),
        )?;
        emit_admin_done(
            cx.fx,
            op_id,
            public_key,
            Ok(RemoteAdminOutput::AllNeighbours {
                total_count,
                neighbours: deduped,
                pages_fetched,
            }),
        )
    }

    fn start_path_discovery(
        &mut self,
        op_id: RemoteOpId,
        public_key: PublicKey,
        priority: MeshRequestPriority,
        clock: EngineClock,
        queue: &mut Lq,
    ) -> Result<ActivePathDiscovery, OpError> {
        let cmd = Command::DiscoverPath {
            destination: public_key.0,
        };
        let handle = self
            .enqueue_mesh_command_into(
                CommandTag::DiscoverPath(op_id),
                cmd,
                priority,
                None,
                RouteRepairPolicy::None,
                clock,
                queue,
            )
            .map_err(|_| OpError::NotConnected)?;
        Ok(ActivePathDiscovery {
            handle,
            stage: PathDiscoveryStage::Discovering,
        })
    }

    pub(crate) fn handle_discover_contact_path(
        &mut self,
        op_id: RemoteOpId,
        contact_id: UuidBytes,
        priority: MeshRequestPriority,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let (radio_id, contact) = match self.require_active_contact(contact_id) {
            Ok(p) => p,
            Err(e) => {
                return e.handle(|err| {
                    let _ = emit_admin_done(fx, op_id, PublicKey([0u8; 32]), Err(err));
                });
            }
        };
        let Ok(pk) = <[u8; 32]>::try_from(contact.public_key.as_slice()) else {
            return emit_admin_done(
                fx,
                op_id,
                PublicKey([0u8; 32]),
                Err(OpError::ContactNotFound),
            );
        };
        let public_key = PublicKey(pk);
        if self.has_active_op(op_id) {
            return emit_admin_done(fx, op_id, public_key, Err(OpError::Busy));
        }
        self.with_sq(clock, fx, |this, cx| {
            match this.start_path_discovery(op_id, public_key, priority, cx.clock, cx.sq) {
                Ok(d) => {
                    this.reinsert_admin(ActiveRemoteAdminOp {
                        op_id,
                        radio_id,
                        public_key,
                        kind: RemoteAdminOpKind::DiscoverPath(d),
                    });
                    Ok(())
                }
                Err(err) => emit_admin_done(cx.fx, op_id, public_key, Err(err)),
            }
        })
    }

    pub(crate) fn on_remote_admin_discover_path_finished(
        &mut self,
        op_id: RemoteOpId,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        let Some(mut op) = self.take_admin(op_id) else {
            return Ok(());
        };
        let RemoteAdminOpKind::DiscoverPath(discovery) = op.kind else {
            return Ok(());
        };
        use {OpError as E, PathDiscoveryStage as S};
        let (radio_id, public_key) = (op.radio_id, op.public_key);
        let next = match (discovery.stage, out) {
            (S::Discovering, Ok(CommandOutput::Packet(InboundPacket::PathResponse(path_info)))) => {
                let now = f64::from(cx.clock.unix.0);
                let _ = self
                    .store
                    .touch_contact_heard(radio_id.0, &public_key.0, now, now)?;
                if path_info.out_hop_count().is_none() {
                    return emit_admin_done(
                        cx.fx,
                        op_id,
                        public_key,
                        Ok(RemoteAdminOutput::PathDiscovered(path_info)),
                    );
                }
                if self
                    .store
                    .fetch_contact_without_avatar_by_public_key(radio_id.0, &public_key.0)?
                    .is_none()
                {
                    return emit_admin_done(cx.fx, op_id, public_key, Err(E::ContactNotFound));
                }
                Some((
                    Command::GetContactByKey {
                        public_key: public_key.0,
                    },
                    S::ReadingContact(path_info),
                ))
            }
            (S::ReadingContact(pi), Ok(CommandOutput::Contact(Some(mut live)))) => {
                live.out_path = meshcore::MeshPath::from_wire_lossy(
                    pi.out_path.encoded_len(),
                    pi.out_path.bytes(),
                );
                Some((Command::UpdateContact(live), S::UpdatingContact(pi)))
            }
            (S::ReadingContact(_), Ok(CommandOutput::Contact(None))) => {
                return emit_admin_done(cx.fx, op_id, public_key, Err(E::ContactNotFound));
            }
            (S::UpdatingContact(path_info), Ok(_)) => {
                let Some(u) = self.store.update_contact_route(
                    radio_id.0,
                    &public_key.0,
                    path_info.out_path.encoded_len(),
                    path_info.out_path.bytes(),
                )?
                else {
                    return emit_admin_done(cx.fx, op_id, public_key, Err(E::ContactNotFound));
                };
                cx.fx.push(EngineEffect::Push(
                    crate::types::PushEvent::RoutingChanged { contact_id: u.id },
                ));
                return emit_admin_done(
                    cx.fx,
                    op_id,
                    public_key,
                    Ok(RemoteAdminOutput::PathDiscovered(path_info)),
                );
            }
            (_, Ok(_)) => {
                return emit_admin_done(cx.fx, op_id, public_key, Err(E::InvalidResponse));
            }
            (_, Err(SessionError::DeviceError { code }))
                if code == ErrorCode::NotFound.as_byte() =>
            {
                return emit_admin_done(cx.fx, op_id, public_key, Err(E::ContactNotFound));
            }
            (S::UpdatingContact(_), Err(SessionError::DeviceError { code }))
                if code == ErrorCode::TableFull.as_byte() =>
            {
                return emit_admin_done(cx.fx, op_id, public_key, Err(E::RadioContactsFull));
            }
            (_, Err(err)) => {
                return emit_admin_done(cx.fx, op_id, public_key, Err(E::from_session_error(err)));
            }
        };
        if let Some((cmd, stage)) = next {
            match self.enqueue_command_into(CommandTag::DiscoverPath(op_id), cmd, cx.clock, cx.sq) {
                Ok(handle) => {
                    op.kind =
                        RemoteAdminOpKind::DiscoverPath(ActivePathDiscovery { handle, stage });
                    self.reinsert_admin(op);
                }
                Err(_) => {
                    return emit_admin_done(cx.fx, op_id, public_key, Err(E::NotConnected));
                }
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lpp_points_to_snapshot_entries_marks_second_same_channel_temperature_as_mcu() {
        let points = vec![
            LppDataPoint {
                channel: 1,
                sensor_type: LppSensorType::Voltage,
                value: LppValue::Float(3.85),
            },
            LppDataPoint {
                channel: 1,
                sensor_type: LppSensorType::Temperature,
                value: LppValue::Float(21.5),
            },
            LppDataPoint {
                channel: 1,
                sensor_type: LppSensorType::Temperature,
                value: LppValue::Float(34.2),
            },
            LppDataPoint {
                channel: 2,
                sensor_type: LppSensorType::Temperature,
                value: LppValue::Float(18.0),
            },
        ];
        let (entries, location) = lpp_points_to_snapshot_entries(&points);
        assert!(location.is_none());
        assert_eq!(entries.len(), 4);
        assert_eq!(entries[0].sensor_type, LppSensorType::Voltage);
        assert!(!entries[0].is_mcu_temperature);
        assert_eq!(entries[1].sensor_type, LppSensorType::Temperature);
        assert!(!entries[1].is_mcu_temperature);
        assert_eq!(entries[2].sensor_type, LppSensorType::Temperature);
        assert!(entries[2].is_mcu_temperature);
        assert_eq!(entries[3].channel, 2);
        assert!(!entries[3].is_mcu_temperature);
    }
}
