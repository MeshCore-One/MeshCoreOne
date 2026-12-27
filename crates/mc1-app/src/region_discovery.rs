use crate::engine::{AppEngine, ConnectionLifecycle};
use crate::error::{AppRes, CmdOut, Cx, Fx, Lq, push_ok};
use crate::link_dispatch::CommandTag;
use crate::link_types::SessionError;
use crate::radio_link::{CommandHandle, CommandOutput};
use crate::secret_store::RemoteOpId;
use crate::types::{EngineClock, EngineEffect};
use mc1_codecs::MonotonicMillis;
use mc1_store::mc1_log;
use meshcore::{Command, ContactType, DiscoverResponse, ErrorCode, MeshPath};
use std::collections::{BTreeMap, BTreeSet, VecDeque};
use tracing::Level;

pub const DISCOVER_REPEATERS_FILTER: u8 = 0x04;
pub const REGION_DISCOVERY_LISTEN_MS: u64 = 15_000;
pub const AD_HOC_REGION_MIN_FIRMWARE_VERSION: u8 = 13;
pub const DISCOVER_RATE_LIMIT_MAX: u8 = 4;
pub const DISCOVER_RATE_LIMIT_WINDOW_MS: u64 = 120_000;
pub const ANON_RATE_LIMIT_MAX: u8 = 4;
pub const ANON_RATE_LIMIT_WINDOW_MS: u64 = 180_000;

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum RegionDiscoveryOutcome {
    SendFailed,
    NoRepeatersResponded,
    Completed {
        new_regions: Vec<String>,
        any_table_full: bool,
        all_repeaters_table_full: bool,
    },
    QueryFailed,
    RateLimited,
    Cancelled,
    NotConnected,
    Busy,
}

type RateSlot = (Option<MonotonicMillis>, u8);

fn in_win(slot: RateSlot, now: MonotonicMillis, win: u64) -> bool {
    slot.0.is_some_and(|s| now.0 < s.0.saturating_add(win))
}

#[derive(Debug, Default)]
pub(crate) struct RegionRateLimits {
    discover: RateSlot,
    anon: BTreeMap<[u8; 32], RateSlot>,
}

impl RegionRateLimits {
    fn allow_discover(&mut self, now: MonotonicMillis) -> bool {
        let win = DISCOVER_RATE_LIMIT_WINDOW_MS;
        if in_win(self.discover, now, win) {
            if self.discover.1 >= DISCOVER_RATE_LIMIT_MAX {
                return false;
            }
            self.discover.1 += 1;
        } else {
            self.discover = (Some(now), 1);
        }
        true
    }

    fn can_allow_anon(&self, pk: &[u8; 32], now: MonotonicMillis) -> bool {
        let win = ANON_RATE_LIMIT_WINDOW_MS;
        self.anon
            .get(pk)
            .is_none_or(|&s| !in_win(s, now, win) || s.1 < ANON_RATE_LIMIT_MAX)
    }

    fn record_anon(&mut self, pk: [u8; 32], now: MonotonicMillis) {
        let win = ANON_RATE_LIMIT_WINDOW_MS;
        self.anon.retain(|_, &mut s| in_win(s, now, win));
        let slot = self.anon.entry(pk).or_default();
        *slot = if in_win(*slot, now, win) {
            (slot.0, slot.1.saturating_add(1))
        } else {
            (Some(now), 1)
        };
    }
}

pub fn firmware_version_at_least(v: &str, min_major: u32, min_minor: u32) -> bool {
    let t = v.trim();
    let mut parts = t.strip_prefix(['v', 'V']).unwrap_or(t).split('.');
    let num = |s: &str| {
        s[..s.bytes().take_while(u8::is_ascii_digit).count()]
            .parse::<u32>()
            .ok()
    };
    matches!((parts.next().and_then(num), parts.next().and_then(num)), (Some(a), Some(b)) if (a, b) >= (min_major, min_minor))
}

pub fn supports_ad_hoc_repeater_request(fw: u8, fw_str: &str) -> bool {
    fw >= AD_HOC_REGION_MIN_FIRMWARE_VERSION || firmware_version_at_least(fw_str, 1, 16)
}

pub(crate) enum QueryStage {
    Snapshotting([u8; 32]),
    WritingZeroHop([u8; 32], Command),
    Querying(Option<Command>),
    CleaningUp,
}

pub(crate) struct RegionProbeRun {
    op_id: RemoteOpId,
    tag: u32,
    known: BTreeSet<String>,
    responses: BTreeSet<[u8; 32]>,
    handle: Option<CommandHandle>,
    deadline: Option<MonotonicMillis>,
}

pub(crate) struct RegionQueryRun {
    op_id: RemoteOpId,
    supports_ad_hoc: bool,
    known: BTreeSet<String>,
    remaining: VecDeque<[u8; 32]>,
    total: usize,
    counts: [usize; 4], // [ok, table_full, err, rate_limited]
    regions: BTreeSet<String>,
    stage: QueryStage,
    handle: CommandHandle,
}

#[derive(Default)]
pub(crate) enum RegionDiscoveryState {
    #[default]
    Idle,
    Probing(Box<RegionProbeRun>),
    Querying(Box<RegionQueryRun>),
}

impl RegionDiscoveryState {
    pub(crate) fn is_active(&self) -> bool {
        !matches!(self, Self::Idle)
    }
    pub(crate) fn op_id(&self) -> Option<RemoteOpId> {
        match self {
            Self::Idle => None,
            Self::Probing(p) => Some(p.op_id),
            Self::Querying(r) => Some(r.op_id),
        }
    }
    pub(crate) fn next_deadline(&self) -> Option<MonotonicMillis> {
        match self {
            Self::Probing(p) => p.deadline,
            _ => None,
        }
    }
}

fn is_link_drop(err: &SessionError) -> bool {
    matches!(
        err,
        SessionError::NotConnected | SessionError::ConnectionLost | SessionError::Cancelled
    )
}

impl AppEngine {
    fn finish_region(
        &mut self,
        op_id: RemoteOpId,
        out: RegionDiscoveryOutcome,
        fx: &mut Fx,
    ) -> AppRes {
        push_ok(
            fx,
            EngineEffect::Op(crate::types::OpCompletion::RegionDiscoveryCompleted {
                op_id,
                outcome: out,
            }),
        )
    }

    fn take_region_state(&mut self) -> Option<RegionDiscoveryState> {
        self.active
            .as_mut()
            .map(|a| std::mem::take(&mut a.settings.region_discovery))
    }

    pub(crate) fn handle_discover_regions(
        &mut self,
        op_id: RemoteOpId,
        known_regions: Vec<String>,
        tag: u32,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        use RegionDiscoveryOutcome as R;
        let ready = self
            .active
            .as_ref()
            .filter(|a| matches!(a.lifecycle, ConnectionLifecycle::Ready));
        let Some(busy) = ready.and_then(|a| {
            a.radio_id?;
            Some(a.settings.region_discovery.is_active())
        }) else {
            return push_ok(
                fx,
                EngineEffect::Op(crate::types::OpCompletion::RegionDiscoveryCompleted {
                    op_id,
                    outcome: R::NotConnected,
                }),
            );
        };
        let reject = if self.has_active_op(op_id) {
            Some(R::Cancelled)
        } else if busy {
            Some(R::Busy)
        } else if !self.region_rate_limits.allow_discover(clock.monotonic) {
            Some(R::RateLimited)
        } else {
            None
        };
        if let Some(r) = reject {
            return push_ok(
                fx,
                EngineEffect::Op(crate::types::OpCompletion::RegionDiscoveryCompleted {
                    op_id,
                    outcome: r,
                }),
            );
        }
        let mut q = VecDeque::new();
        let cmd = Command::SendNodeDiscoverRequest {
            filter: DISCOVER_REPEATERS_FILTER,
            prefix_only: false,
            tag,
            since_secs: None,
        };
        let tag_cmd = CommandTag::RegionDiscovery { query_step: false };
        let Ok(handle) = self.enqueue_command_into(tag_cmd, cmd, clock, &mut q) else {
            return push_ok(
                fx,
                EngineEffect::Op(crate::types::OpCompletion::RegionDiscoveryCompleted {
                    op_id,
                    outcome: R::SendFailed,
                }),
            );
        };
        if let Some(a) = self.active.as_mut() {
            let known = known_regions.into_iter().collect();
            let probe = RegionProbeRun {
                op_id,
                tag,
                known,
                responses: BTreeSet::new(),
                handle: Some(handle),
                deadline: None,
            };
            a.settings.region_discovery = RegionDiscoveryState::Probing(Box::new(probe));
        }
        self.drain_link_queue(q, clock, fx)
    }

    pub(crate) fn handle_cancel_region_discovery(
        &mut self,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let mut q = VecDeque::new();
        self.abort_region_discovery(RegionDiscoveryOutcome::Cancelled, Some((clock, &mut q)), fx);
        self.drain_link_queue(q, clock, fx)
    }

    pub(crate) fn on_discover_response_for_region_discovery(&mut self, resp: &DiscoverResponse) {
        if let Some(a) = self.active.as_mut()
            && let RegionDiscoveryState::Probing(p) = &mut a.settings.region_discovery
            && p.tag == u32::from_le_bytes(resp.tag)
            && resp.node_type == ContactType::Repeater
            && let Ok(pk) = <[u8; 32]>::try_from(resp.public_key.as_slice())
        {
            p.responses.insert(pk);
        }
    }

    pub(crate) fn on_region_discovery_probe_finished(
        &mut self,
        out: CmdOut,
        clock: EngineClock,
        fx: &mut Fx,
    ) {
        let prev = self.take_region_state();
        let Some(RegionDiscoveryState::Probing(mut p)) = prev else {
            if let (Some(a), Some(s)) = (self.active.as_mut(), prev) {
                a.settings.region_discovery = s;
            }
            return;
        };
        if p.handle.is_none() {
            if let Some(a) = self.active.as_mut() {
                a.settings.region_discovery = RegionDiscoveryState::Probing(p);
            }
            return;
        }
        if !matches!(out, Ok(CommandOutput::Unit)) {
            let _ = self.finish_region(p.op_id, RegionDiscoveryOutcome::SendFailed, fx);
            return;
        }
        p.handle = None;
        p.deadline = Some(MonotonicMillis(
            clock.monotonic.0.saturating_add(REGION_DISCOVERY_LISTEN_MS),
        ));
        if let Some(a) = self.active.as_mut() {
            a.settings.region_discovery = RegionDiscoveryState::Probing(p);
        }
    }

    pub(crate) fn fire_due_region_discovery_timer(
        &mut self,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let due = self
            .active
            .as_ref()
            .and_then(|a| a.settings.region_discovery.next_deadline())
            .is_some_and(|d| clock.monotonic >= d);
        if !due {
            return Ok(());
        }
        let Some(RegionDiscoveryState::Probing(p)) = self.take_region_state() else {
            return Ok(());
        };
        let (ad_hoc, radio_id) = match self.active.as_ref() {
            Some(a) => (
                supports_ad_hoc_repeater_request(a.firmware_version, &a.firmware_version_string),
                a.radio_id,
            ),
            None => (false, None),
        };
        let targets: VecDeque<[u8; 32]> = if p.responses.is_empty() {
            VecDeque::new()
        } else if ad_hoc {
            p.responses.into_iter().collect()
        } else if let Some(rid) = radio_id {
            let rep = ContactType::Repeater.as_byte();
            let known_keys: BTreeSet<[u8; 32]> = self
                .store
                .fetch_repeater_contacts_without_avatars(rid.0)?
                .into_iter()
                .filter(|c| c.type_raw_value == rep)
                .filter_map(|c| <[u8; 32]>::try_from(c.public_key.as_slice()).ok())
                .collect();
            p.responses
                .into_iter()
                .filter(|pk| known_keys.contains(pk))
                .collect()
        } else {
            VecDeque::new()
        };
        if targets.is_empty() {
            return self.finish_region(p.op_id, RegionDiscoveryOutcome::NoRepeatersResponded, fx);
        }
        let total = targets.len();
        let run = Box::new(RegionQueryRun {
            op_id: p.op_id,
            supports_ad_hoc: ad_hoc,
            known: p.known,
            total,
            remaining: targets,
            counts: [0; 4],
            regions: BTreeSet::new(),
            stage: QueryStage::CleaningUp,
            handle: CommandHandle(0),
        });
        self.with_sq(clock, fx, |this, cx| this.advance_region_query(run, cx))
    }

    fn advance_region_query(&mut self, mut run: Box<RegionQueryRun>, cx: &mut Cx) -> AppRes {
        while let Some(pk) = run.remaining.pop_front() {
            if !self
                .region_rate_limits
                .can_allow_anon(&pk, cx.clock.monotonic)
            {
                run.counts[3] += 1;
                continue;
            }
            let cmd = Command::GetContactByKey { public_key: pk };
            return self.enqueue_region_step(run, QueryStage::Snapshotting(pk), cmd, cx);
        }
        let [ok, full, err, limited] = run.counts;
        let out = if ok > 0 || full > 0 {
            let new_regions = run.regions.difference(&run.known).cloned().collect();
            RegionDiscoveryOutcome::Completed {
                new_regions,
                any_table_full: full > 0,
                all_repeaters_table_full: full > 0 && full == run.total,
            }
        } else if limited > 0 && err == 0 {
            RegionDiscoveryOutcome::RateLimited
        } else {
            RegionDiscoveryOutcome::QueryFailed
        };
        self.finish_region(run.op_id, out, cx.fx)
    }

    pub(crate) fn on_region_discovery_query_step_finished(
        &mut self,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        let prev = self.take_region_state();
        let Some(RegionDiscoveryState::Querying(mut run)) = prev else {
            if let (Some(a), Some(s)) = (self.active.as_mut(), prev) {
                a.settings.region_discovery = s;
            }
            return Ok(());
        };
        let stage = std::mem::replace(&mut run.stage, QueryStage::CleaningUp);
        if matches!(&out, Err(e) if is_link_drop(e)) && !matches!(stage, QueryStage::CleaningUp) {
            return self.finish_region(run.op_id, RegionDiscoveryOutcome::NotConnected, cx.fx);
        }
        let table_full = matches!(&out, Err(SessionError::DeviceError { code }) if *code == ErrorCode::TableFull.as_byte());
        match stage {
            QueryStage::Snapshotting(pk) => {
                let Ok(CommandOutput::Contact(rc)) = out else {
                    run.counts[2] += 1;
                    return self.advance_region_query(run, cx);
                };
                match rc {
                    Some(mut base) => {
                        // Repeaters answer ANON_REQ_TYPE_REGIONS only when packet->isRouteDirect().
                        if base.out_path.hop_count() != Some(0) {
                            let cleanup = if !base.out_path.is_flood() {
                                Command::UpdateContact(base.clone())
                            } else {
                                Command::ResetPath { public_key: pk }
                            };
                            base.out_path = MeshPath::direct(1, Vec::new()).expect("0-hop");
                            let cmd = Command::UpdateContact(base);
                            return self.enqueue_region_step(
                                run,
                                QueryStage::WritingZeroHop(pk, cleanup),
                                cmd,
                                cx,
                            );
                        }
                        self.send_region_req(run, pk, base.out_path, None, cx)
                    }
                    None if run.supports_ad_hoc => {
                        let zero_hop = MeshPath::direct(1, Vec::new()).expect("0-hop");
                        self.send_region_req(run, pk, zero_hop, None, cx)
                    }
                    None => {
                        run.counts[2] += 1;
                        self.advance_region_query(run, cx)
                    }
                }
            }
            QueryStage::WritingZeroHop(pk, cleanup) => {
                if matches!(out, Ok(CommandOutput::Unit)) {
                    let zero_hop = MeshPath::direct(1, Vec::new()).expect("0-hop");
                    return self.send_region_req(run, pk, zero_hop, Some(cleanup), cx);
                }
                run.counts[if table_full { 1 } else { 2 }] += 1;
                self.advance_region_query(run, cx)
            }
            QueryStage::Querying(cleanup) => {
                match out {
                    Ok(CommandOutput::Regions(r)) => {
                        run.counts[0] += 1;
                        run.regions.extend(r);
                    }
                    _ => run.counts[if table_full { 1 } else { 2 }] += 1,
                }
                match cleanup {
                    Some(cmd) => self.enqueue_region_step(run, QueryStage::CleaningUp, cmd, cx),
                    None => self.advance_region_query(run, cx),
                }
            }
            QueryStage::CleaningUp => {
                if let Err(err) = out {
                    mc1_log!(Level::DEBUG, "region discovery temp contact cleanup failed", pub error = %err);
                }
                self.advance_region_query(run, cx)
            }
        }
    }

    fn send_region_req(
        &mut self,
        run: Box<RegionQueryRun>,
        public_key: [u8; 32],
        path: MeshPath,
        cleanup: Option<Command>,
        cx: &mut Cx,
    ) -> AppRes {
        self.region_rate_limits
            .record_anon(public_key, cx.clock.monotonic);
        let cmd = Command::RequestRegions { public_key, path };
        self.enqueue_region_step(run, QueryStage::Querying(cleanup), cmd, cx)
    }

    fn enqueue_region_step(
        &mut self,
        mut run: Box<RegionQueryRun>,
        stage: QueryStage,
        cmd: Command,
        cx: &mut Cx,
    ) -> AppRes {
        let tag = CommandTag::RegionDiscovery { query_step: true };
        let Ok(h) = self.enqueue_command_into(tag, cmd, cx.clock, cx.sq) else {
            return self.finish_region(run.op_id, RegionDiscoveryOutcome::NotConnected, cx.fx);
        };
        (run.stage, run.handle) = (stage, h);
        if let Some(a) = self.active.as_mut() {
            a.settings.region_discovery = RegionDiscoveryState::Querying(run);
        }
        Ok(())
    }

    pub(crate) fn abort_region_discovery(
        &mut self,
        outcome: RegionDiscoveryOutcome,
        mut live_cancel: Option<(EngineClock, &mut Lq)>,
        effects: &mut Fx,
    ) {
        let Some(prev) = self.take_region_state() else {
            return;
        };
        let (op_id, handle, cleanup) = match prev {
            RegionDiscoveryState::Idle => return,
            RegionDiscoveryState::Probing(p) => (p.op_id, p.handle, None),
            RegionDiscoveryState::Querying(run) => {
                let cmd = match run.stage {
                    QueryStage::WritingZeroHop(_, c) | QueryStage::Querying(Some(c)) => Some(c),
                    _ => None,
                };
                (run.op_id, Some(run.handle), cmd)
            }
        };
        if let (Some((clock, q)), Some(h)) = (&mut live_cancel, handle) {
            self.cancel_session_handle_into(h, *clock, q);
        }
        if let (Some((clock, q)), Some(cmd)) = (live_cancel, cleanup) {
            let tag = CommandTag::FireAndForget(Some("region discovery temp contact cleanup"));
            let _ = self.enqueue_command_into(tag, cmd, clock, q);
        }
        let _ = self.finish_region(op_id, outcome, effects);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::remote_login::tests::{ack_writes, clk, pk, ready_engine_with_fw, send_frames};
    use crate::types::EngineInput;
    use meshcore::{CommandCode, ResponseCode};

    fn discover_resp_frame(node_type: ContactType, tag: u32, pubkey: &[u8; 32]) -> Vec<u8> {
        let mut f = vec![
            ResponseCode::ControlData.as_byte(),
            8,
            -70i8 as u8,
            0,
            0x90 | node_type.as_byte(),
            8,
        ];
        f.extend_from_slice(&tag.to_le_bytes());
        f.extend_from_slice(pubkey);
        f
    }

    #[test]
    fn ad_hoc_region_discovery_rejects_non_repeater_responses() {
        let (_dir, _store, mut e, g, _rid) = ready_engine_with_fw(13, "v1.16.0");
        let tag = 0x1122_3344u32;
        let chat_pk = pk(0x71);
        let room_pk = pk(0x72);
        let rep_pk = pk(0x73);

        let op1 = RemoteOpId(700);
        let fx1 = e
            .step(
                EngineInput::DiscoverRegions {
                    op_id: op1,
                    known_regions: Vec::new(),
                    tag,
                },
                clk(1_000),
            )
            .unwrap();
        ack_writes(&mut e, &fx1, 1_002);
        let fx_disc = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: vec![ResponseCode::Ok.as_byte()],
                },
                clk(1_004),
            )
            .unwrap();
        ack_writes(&mut e, &fx_disc, 1_006);
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: vec![ResponseCode::Ok.as_byte()],
            },
            clk(1_010),
        )
        .unwrap();

        for frame in [
            discover_resp_frame(ContactType::Chat, tag, &chat_pk),
            discover_resp_frame(ContactType::Room, tag, &room_pk),
        ] {
            e.step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: frame,
                },
                clk(1_020),
            )
            .unwrap();
        }
        let fx_done = e
            .step(EngineInput::Tick, clk(1_010 + REGION_DISCOVERY_LISTEN_MS))
            .unwrap();
        assert!(fx_done.iter().any(|x| matches!(
            x,
            EngineEffect::Op(crate::types::OpCompletion::RegionDiscoveryCompleted {
                op_id,
                outcome: RegionDiscoveryOutcome::NoRepeatersResponded,
            }) if *op_id == op1
        )));

        let op2 = RemoteOpId(701);
        let tag2 = 0x5566_7788u32;
        let fx2 = e
            .step(
                EngineInput::DiscoverRegions {
                    op_id: op2,
                    known_regions: Vec::new(),
                    tag: tag2,
                },
                clk(20_000),
            )
            .unwrap();
        ack_writes(&mut e, &fx2, 20_005);
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: vec![ResponseCode::Ok.as_byte()],
            },
            clk(20_010),
        )
        .unwrap();
        for frame in [
            discover_resp_frame(ContactType::Chat, tag2, &chat_pk),
            discover_resp_frame(ContactType::Repeater, tag2, &rep_pk),
        ] {
            e.step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: frame,
                },
                clk(20_020),
            )
            .unwrap();
        }
        let fx_query = e
            .step(EngineInput::Tick, clk(20_010 + REGION_DISCOVERY_LISTEN_MS))
            .unwrap();
        let frames = send_frames(&fx_query);
        assert_eq!(frames.len(), 1);
        assert_eq!(frames[0].2[0], CommandCode::GetContactByKey.as_byte());
        assert_eq!(&frames[0].2[1..33], &rep_pk);
    }
}
