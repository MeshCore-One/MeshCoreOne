use crate::engine::AppEngine;
use crate::error::{AppRes, CmdOut, Cx, Fx, Lq, push_ok};
use crate::link_dispatch::CommandTag;
use crate::link_types::{MeshRequestPriority, SessionError};
use crate::radio_link::{CommandHandle, CommandOutput, RouteRepairPolicy};
use crate::secret_store::RemoteOpId;
use crate::types::{EngineClock, EngineEffect};
use mc1_codecs::{MonotonicMillis, RadioId};
use meshcore::{Command, ContactType, DiscoverResponse, ErrorCode, MeshPath};
use std::collections::{BTreeMap, BTreeSet, VecDeque};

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
struct RadioRegionRateLimits {
    discover: RateSlot,
    anon: BTreeMap<[u8; 32], RateSlot>,
}

impl RadioRegionRateLimits {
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

#[derive(Debug, Default)]
pub(crate) struct RegionRateLimits {
    per_radio: BTreeMap<RadioId, RadioRegionRateLimits>,
}

impl RegionRateLimits {
    fn allow_discover(&mut self, radio_id: RadioId, now: MonotonicMillis) -> bool {
        self.per_radio
            .entry(radio_id)
            .or_default()
            .allow_discover(now)
    }

    fn can_allow_anon(&self, radio_id: RadioId, pk: &[u8; 32], now: MonotonicMillis) -> bool {
        self.per_radio
            .get(&radio_id)
            .is_none_or(|r| r.can_allow_anon(pk, now))
    }

    fn record_anon(&mut self, radio_id: RadioId, pk: [u8; 32], now: MonotonicMillis) {
        self.per_radio
            .entry(radio_id)
            .or_default()
            .record_anon(pk, now);
    }

    pub(crate) fn remove_radio(&mut self, radio_id: RadioId) {
        self.per_radio.remove(&radio_id);
    }

    pub(crate) fn clear(&mut self) {
        self.per_radio.clear();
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

#[derive(Debug, Default)]
struct RegionQueryCounts {
    succeeded: usize,
    table_full: usize,
    failed: usize,
    rate_limited: usize,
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
    radio_id: RadioId,
    ad_hoc: bool,
    known: BTreeSet<String>,
    remaining: VecDeque<[u8; 32]>,
    total: usize,
    counts: RegionQueryCounts,
    regions: BTreeSet<String>,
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
        self.session_mut()
            .map(|s| std::mem::take(&mut s.settings.region_discovery))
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
        let Some((radio_id, busy)) = self.session().and_then(|s| {
            s.is_ready()
                .then_some((s.radio_id, s.settings.region_discovery.is_active()))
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
        } else if !self
            .region_rate_limits
            .allow_discover(radio_id, clock.monotonic)
        {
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
        if let Some(s) = self.session_mut() {
            let known = known_regions.into_iter().collect();
            let probe = RegionProbeRun {
                op_id,
                tag,
                known,
                responses: BTreeSet::new(),
                handle: Some(handle),
                deadline: None,
            };
            s.settings.region_discovery = RegionDiscoveryState::Probing(Box::new(probe));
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
        if let Some(s) = self.session_mut()
            && let RegionDiscoveryState::Probing(p) = &mut s.settings.region_discovery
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
            if let (Some(s), Some(prev)) = (self.session_mut(), prev) {
                s.settings.region_discovery = prev;
            }
            return;
        };
        if p.handle.is_none() {
            if let Some(s) = self.session_mut() {
                s.settings.region_discovery = RegionDiscoveryState::Probing(p);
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
        if let Some(s) = self.session_mut() {
            s.settings.region_discovery = RegionDiscoveryState::Probing(p);
        }
    }

    pub(crate) fn fire_due_region_discovery_timer(
        &mut self,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let due = self
            .session()
            .and_then(|s| s.settings.region_discovery.next_deadline())
            .is_some_and(|d| clock.monotonic >= d);
        if !due {
            return Ok(());
        }
        let Some(RegionDiscoveryState::Probing(p)) = self.take_region_state() else {
            return Ok(());
        };
        let Some((ad_hoc, radio_id)) = self.session().map(|s| {
            (
                supports_ad_hoc_repeater_request(s.firmware_version, &s.firmware_version_string),
                s.radio_id,
            )
        }) else {
            return self.finish_region(p.op_id, RegionDiscoveryOutcome::NoRepeatersResponded, fx);
        };
        let targets: VecDeque<[u8; 32]> = if p.responses.is_empty() {
            VecDeque::new()
        } else if ad_hoc {
            p.responses.into_iter().collect()
        } else {
            let known_keys: BTreeSet<[u8; 32]> = self
                .store
                .fetch_repeater_contacts_without_avatars(radio_id.0)?
                .into_iter()
                .filter(|c| c.node_type == mc1_store::ContactNodeType::Repeater)
                .filter_map(|c| <[u8; 32]>::try_from(c.public_key.as_slice()).ok())
                .collect();
            p.responses
                .into_iter()
                .filter(|pk| known_keys.contains(pk))
                .collect()
        };
        if targets.is_empty() {
            return self.finish_region(p.op_id, RegionDiscoveryOutcome::NoRepeatersResponded, fx);
        }
        let total = targets.len();
        let run = Box::new(RegionQueryRun {
            op_id: p.op_id,
            radio_id,
            ad_hoc,
            known: p.known,
            total,
            remaining: targets,
            counts: RegionQueryCounts::default(),
            regions: BTreeSet::new(),
            handle: CommandHandle(0),
        });
        self.with_sq(clock, fx, |this, cx| this.advance_region_query(run, cx))
    }

    fn advance_region_query(&mut self, mut run: Box<RegionQueryRun>, cx: &mut Cx) -> AppRes {
        while let Some(pk) = run.remaining.pop_front() {
            if !self
                .region_rate_limits
                .can_allow_anon(run.radio_id, &pk, cx.clock.monotonic)
            {
                run.counts.rate_limited += 1;
                continue;
            }
            self.region_rate_limits
                .record_anon(run.radio_id, pk, cx.clock.monotonic);
            let policy = if !run.ad_hoc
                || self
                    .store
                    .fetch_contact_without_avatar_by_public_key(run.radio_id.0, &pk)?
                    .is_some_and(|c| !c.is_virtual_local_cli)
            {
                RouteRepairPolicy::ZeroHopDirect
            } else {
                RouteRepairPolicy::None
            };
            let zero_hop = MeshPath::direct(1, Vec::new()).expect("0-hop");
            let cmd = Command::RequestRegions {
                public_key: pk,
                path: zero_hop,
            };
            let tag = CommandTag::RegionDiscovery { query_step: true };
            let Ok(h) = self.enqueue_mesh_command_into(
                tag,
                cmd,
                MeshRequestPriority::Interactive,
                None,
                policy,
                cx.clock,
                cx.sq,
            ) else {
                return self.finish_region(run.op_id, RegionDiscoveryOutcome::NotConnected, cx.fx);
            };
            run.handle = h;
            if let Some(s) = self.session_mut() {
                s.settings.region_discovery = RegionDiscoveryState::Querying(run);
            }
            return Ok(());
        }
        let RegionQueryCounts {
            succeeded,
            table_full,
            failed,
            rate_limited,
        } = run.counts;
        let out = if succeeded > 0 || table_full > 0 {
            let new_regions = run.regions.difference(&run.known).cloned().collect();
            RegionDiscoveryOutcome::Completed {
                new_regions,
                any_table_full: table_full > 0,
                all_repeaters_table_full: table_full > 0 && table_full == run.total,
            }
        } else if rate_limited > 0 && failed == 0 {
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
            if let (Some(s), Some(prev)) = (self.session_mut(), prev) {
                s.settings.region_discovery = prev;
            }
            return Ok(());
        };
        if matches!(&out, Err(e) if is_link_drop(e)) {
            return self.finish_region(run.op_id, RegionDiscoveryOutcome::NotConnected, cx.fx);
        }
        match out {
            Ok(CommandOutput::Regions(r)) => {
                run.counts.succeeded += 1;
                run.regions.extend(r);
            }
            Err(SessionError::DeviceError { code }) if code == ErrorCode::TableFull.as_byte() => {
                run.counts.table_full += 1;
            }
            _ => {
                run.counts.failed += 1;
            }
        }
        self.advance_region_query(run, cx)
    }

    pub(crate) fn abort_region_discovery(
        &mut self,
        outcome: RegionDiscoveryOutcome,
        live_cancel: Option<(EngineClock, &mut Lq)>,
        effects: &mut Fx,
    ) {
        let Some(prev) = self.take_region_state() else {
            return;
        };
        let (op_id, handle) = match prev {
            RegionDiscoveryState::Idle => return,
            RegionDiscoveryState::Probing(p) => (p.op_id, p.handle),
            RegionDiscoveryState::Querying(run) => (run.op_id, Some(run.handle)),
        };
        if let (Some((clock, q)), Some(h)) = (live_cancel, handle) {
            self.cancel_session_handle_into(h, clock, q);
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
        assert_eq!(frames[0].2[0], CommandCode::SendAnonReq.as_byte());
        assert_eq!(&frames[0].2[1..33], &rep_pk);
    }

    #[test]
    fn ad_hoc_region_discovery_uses_zero_hop_direct_only_for_synced_contacts() {
        let (_dir, store, mut e, g, rid) = ready_engine_with_fw(13, "v1.16.0");
        let synced_rep_pk = pk(0x81);
        let uncached_rep_pk = pk(0x82);
        let synced_contact = meshcore::MeshContact {
            public_key: synced_rep_pk,
            contact_type: ContactType::Repeater,
            flags: meshcore::ContactFlags(0),
            out_path: MeshPath::direct(1, vec![0xAA, 0xBB]).unwrap(),
            advertised_name: "SyncedRepeater".to_owned(),
            last_advertisement_secs: 1_700_000_000,
            latitude_e6: 0,
            longitude_e6: 0,
            last_modified_secs: 1_700_000_000,
        };
        store
            .save_contact_from_frame(rid.0, &synced_contact)
            .unwrap();

        let tag = 0x2233_4455u32;
        let fx1 = e
            .step(
                EngineInput::DiscoverRegions {
                    op_id: RemoteOpId(710),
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

        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: discover_resp_frame(ContactType::Repeater, tag, &synced_rep_pk),
            },
            clk(1_020),
        )
        .unwrap();
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: discover_resp_frame(ContactType::Repeater, tag, &uncached_rep_pk),
            },
            clk(1_025),
        )
        .unwrap();

        let fx_synced = e
            .step(EngineInput::Tick, clk(1_010 + REGION_DISCOVERY_LISTEN_MS))
            .unwrap();
        let synced_frames = send_frames(&fx_synced);
        assert_eq!(synced_frames.len(), 1);
        assert_eq!(
            synced_frames[0].2[0],
            CommandCode::GetContactByKey.as_byte()
        );
        assert_eq!(&synced_frames[0].2[1..33], &synced_rep_pk);
        ack_writes(&mut e, &fx_synced, 1_012 + REGION_DISCOVERY_LISTEN_MS);

        let fx_uncached = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: vec![
                        ResponseCode::Error.as_byte(),
                        ErrorCode::TableFull.as_byte(),
                    ],
                },
                clk(1_015 + REGION_DISCOVERY_LISTEN_MS),
            )
            .unwrap();
        let uncached_frames = send_frames(&fx_uncached);
        assert_eq!(uncached_frames.len(), 1);
        assert_eq!(uncached_frames[0].2[0], CommandCode::SendAnonReq.as_byte());
        assert_eq!(&uncached_frames[0].2[1..33], &uncached_rep_pk);
    }
}
