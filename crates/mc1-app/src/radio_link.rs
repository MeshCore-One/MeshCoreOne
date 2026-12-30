use std::collections::{BTreeMap, BTreeSet, VecDeque};

use crate::link_types::{MeshRequestPriority, SessionError, WriteError, WriteId};
use crate::remote_timeout::{
    BINARY_REQUEST_OVERALL_TIMEOUT_MS, REQUEST_DIRECT_FLOOR_MS, REQUEST_FLOOD_FLOOR_MS,
    login_timeout_ms, mesh_retransmit_wait_ms,
};
use crate::types::{EngineClock, RADIO_ERASE_REBOOT_GRACE_MS};
use mc1_codecs::MonotonicMillis;
use meshcore::{
    Command, ContactType, ErrorCode, ExpectedReply, FLOOD_PATH_LEN_SENTINEL, FloodScopeKey,
    InboundPacket, LocalReplyMatch, LoginInfo, MeshContact, NeighboursResponse, OwnerInfoResponse,
    ResponseCode, SelfInfo, StatusResponse, TelemetryResponse, TextType, cli_wire_prefix,
    encode_command, match_local_reply, parse_neighbours, parse_owner_info, parse_packet,
    parse_regions, parse_status_body,
};
use zeroize::{Zeroize, Zeroizing};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum RouteRepairPolicy {
    #[default]
    None,
    FallbackOnTimeout,
    FloodOverride,
    ZeroHopDirect,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct CommandHandle(pub u64);

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ContactFetchResult {
    pub contacts: Vec<MeshContact>,
    pub reported_total: Option<u32>,
    pub most_recent_lastmod: Option<u32>,
    pub is_complete_snapshot: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CommandOutput {
    Unit,
    Packet(InboundPacket),
    Contacts(ContactFetchResult),
    Contact(Option<MeshContact>),
    CliReply(String),
    Login(Option<LoginInfo>),
    Status(StatusResponse),
    OwnerInfo(OwnerInfoResponse),
    Neighbours(NeighboursResponse),
    Regions(Vec<String>),
    Binary { tag: [u8; 4], data: Vec<u8> },
}

const MESH_MAX_SENDS: u8 = 2;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RadioLinkConfig {
    pub default_timeout_ms: u64,
    pub contact_stream_inactivity_timeout_ms: u64,
    pub contact_stream_hard_timeout_ms: u64,
    pub mesh_retransmit_min_ms: u64,
}

impl Default for RadioLinkConfig {
    fn default() -> Self {
        Self {
            default_timeout_ms: 8_000,
            contact_stream_inactivity_timeout_ms: 15_000,
            contact_stream_hard_timeout_ms: 180_000,
            mesh_retransmit_min_ms: 1_000,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum LinkEffect<T> {
    SendFrame {
        write_id: WriteId,
        bytes: Zeroizing<Vec<u8>>,
    },
    CommandFinished {
        owner: T,
        outcome: Result<CommandOutput, SessionError>,
    },
    InboundPacket(InboundPacket),
    MeshRetryingViaFlood {
        owner: T,
    },
    RouteChanged {
        public_key: [u8; 32],
        out_path_length: u8,
        out_path: Vec<u8>,
    },
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum Expect {
    Simple(ExpectedReply),
    SetScope(Option<FloodScopeKey>),
    ApplyFloodScopeThenSend {
        scope: Option<FloodScopeKey>,
        next_frame: Zeroizing<Vec<u8>>,
        next_reply: ExpectedReply,
    },
    Contacts {
        is_full: bool,
        total: Option<u32>,
        list: Vec<MeshContact>,
        saw_parse_error: bool,
    },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ScopeRequirement {
    Unchanged,
    Ensure(Option<FloodScopeKey>),
    ResetToBaseline,
}

fn normalize_flood_scope(scope: Option<FloodScopeKey>) -> Option<FloodScopeKey> {
    match scope {
        Some(FloodScopeKey::Key(k)) if k == [0u8; 16] => None,
        other => other,
    }
}

impl Expect {
    fn from_command_reply(cmd: &Command, reply: ExpectedReply) -> Self {
        match (cmd, reply) {
            (Command::GetContacts { since_secs }, ExpectedReply::Contacts) => Self::Contacts {
                is_full: since_secs.is_none(),
                total: None,
                list: Vec::new(),
                saw_parse_error: false,
            },
            (Command::SetFloodScope { scope }, ExpectedReply::Ok) => {
                Self::SetScope(normalize_flood_scope(scope.as_deref().copied()))
            }
            (_, other) => Self::Simple(other),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum SlotOwner<T> {
    Caller(T),
    Internal,
    Detached,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum LocalRtcEffect {
    None,
    SetTime(u32),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum OutboundRoomPeer {
    Post {
        public_key: [u8; 32],
        message_id: [u8; 16],
        is_retry: bool,
    },
    Cli {
        public_key: [u8; 32],
    },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum RoomClockOwner {
    Control,
    SeededPost,
    LivePost([u8; 16]),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct RoomPeerClock {
    last_wire_ts: u32,
    owner: RoomClockOwner,
}

#[derive(Debug, Default, Clone, Copy)]
struct CompanionRtcMirror {
    rtc_floor: u32,
    updated_mono: Option<MonotonicMillis>,
    last_unique: u32,
}

impl CompanionRtcMirror {
    fn projected_rtc(&self, now: MonotonicMillis, ceil: bool) -> u32 {
        let Some(updated) = self.updated_mono else {
            return self.rtc_floor;
        };
        let delta = now.0.saturating_sub(updated.0);
        let elapsed_secs = (if ceil {
            delta.saturating_add(999)
        } else {
            delta
        } / 1_000)
            .min(u64::from(u32::MAX)) as u32;
        self.rtc_floor.saturating_add(elapsed_secs)
    }

    fn observe_rtc(&mut self, secs: u32, now: MonotonicMillis) {
        let projected = self.projected_rtc(now, false);
        self.rtc_floor = projected.max(secs);
        self.updated_mono = Some(now);
    }

    fn observe_unique(&mut self, tag_secs: u32, now: MonotonicMillis) {
        self.observe_rtc(tag_secs, now);
        self.last_unique = self.last_unique.max(tag_secs);
    }

    fn bump_unique(&mut self, clock: EngineClock) -> u32 {
        let t = self.projected_rtc(clock.monotonic, true).max(clock.unix.0);
        if t <= self.last_unique {
            self.last_unique = self.last_unique.saturating_add(1);
        } else {
            self.last_unique = t;
        }
        self.last_unique
    }

    fn effective_room_wire_now(&self, clock: EngineClock) -> u32 {
        self.projected_rtc(clock.monotonic, false)
            .max(self.last_unique)
            .max(clock.unix.0)
    }
}

pub fn next_monotonic_room_wire_timestamp(now_unix: u32, previous: Option<u32>) -> u32 {
    previous.map_or(now_unix, |prev| now_unix.max(prev.saturating_add(1)))
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct LocalEntry<T> {
    handle: CommandHandle,
    owner: SlotOwner<T>,
    frame: Zeroizing<Vec<u8>>,
    expect: Expect,
    scope: ScopeRequirement,
    rtc_effect: LocalRtcEffect,
    timeout_ms: u64,
    pending_write: Option<WriteId>,
    deadline: Option<MonotonicMillis>,
    hard_deadline: Option<MonotonicMillis>,
}

impl<T> LocalEntry<T> {
    fn new(
        handle: CommandHandle,
        owner: SlotOwner<T>,
        expect: Expect,
        frame: Zeroizing<Vec<u8>>,
        scope: ScopeRequirement,
        rtc_effect: LocalRtcEffect,
        timeout_ms: u64,
    ) -> Self {
        Self {
            handle,
            owner,
            frame,
            expect,
            scope,
            rtc_effect,
            timeout_ms,
            pending_write: None,
            deadline: None,
            hard_deadline: None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum MeshRepairPhase {
    Initial,
    Lookup {
        after_direct_timeout: bool,
    },
    Resetting {
        saved: Box<MeshContact>,
        after_direct_timeout: bool,
    },
    FloodAttempt {
        saved: Box<MeshContact>,
        saw_path_update: bool,
    },
    WritingZeroHop {
        saved: Box<MeshContact>,
    },
    ZeroHopAttempt {
        saved: Box<MeshContact>,
    },
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct MeshEntry<T> {
    handle: CommandHandle,
    owner: T,
    cmd: Command,
    priority: MeshRequestPriority,
    contact_type: Option<ContactType>,
    route_repair: RouteRepairPolicy,
    repair: MeshRepairPhase,
    sent_tags: Vec<[u8; 4]>,
    sends: u8,
    last_send_was_flood: bool,
    last_wait_ms: u64,
    slot_handle: Option<CommandHandle>,
    deadline: Option<MonotonicMillis>,
    overall_deadline: Option<MonotonicMillis>,
}

fn command_public_key(cmd: &Command) -> Option<[u8; 32]> {
    match cmd {
        Command::RequestStatus { public_key }
        | Command::RequestTelemetry { public_key }
        | Command::RequestAvgMinMax { public_key, .. }
        | Command::RequestAccessList { public_key }
        | Command::RequestOwnerInfo { public_key }
        | Command::RequestNeighbours { public_key, .. }
        | Command::RequestRegions { public_key, .. } => Some(*public_key),
        Command::SendLogin { destination, .. } | Command::DiscoverPath { destination } => {
            Some(*destination)
        }
        _ => None,
    }
}

fn command_prefix6(cmd: &Command) -> [u8; 6] {
    let Some(k) = command_public_key(cmd) else {
        return [0u8; 6];
    };
    [k[0], k[1], k[2], k[3], k[4], k[5]]
}

fn command_prefix4(cmd: &Command) -> [u8; 4] {
    let p6 = command_prefix6(cmd);
    [p6[0], p6[1], p6[2], p6[3]]
}

const fn uses_untagged_4byte_pubkey_prefix_matching(cmd: &Command) -> bool {
    matches!(
        cmd,
        Command::SendLogin { .. } | Command::RequestStatus { .. }
    )
}

fn has_same_peer_prefix_hazard<T>(
    active: &MeshEntry<T>,
    incoming: &Command,
    after_hand_off: bool,
) -> bool {
    after_hand_off
        && uses_untagged_4byte_pubkey_prefix_matching(incoming)
        && command_prefix4(&active.cmd) == command_prefix4(incoming)
}

fn mesh_command_wait_ms(cmd: &Command, route: u8, suggested_timeout_ms: u32, min_ms: u64) -> u64 {
    if matches!(cmd, Command::SendLogin { .. }) {
        login_timeout_ms(route, suggested_timeout_ms).max(min_ms)
    } else {
        let floor = if route == 1 {
            REQUEST_FLOOD_FLOOR_MS
        } else {
            REQUEST_DIRECT_FLOOR_MS
        };
        mesh_retransmit_wait_ms(floor.max(min_ms), suggested_timeout_ms)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum MeshSendBudget {
    SingleSend,
    MaxSends(u8),
    OverallCeilingMs(u64),
}

fn mesh_send_budget(
    cmd: &Command,
    priority: MeshRequestPriority,
    last_send_was_flood: bool,
) -> MeshSendBudget {
    if matches!(
        cmd,
        Command::RequestRegions { .. } | Command::DiscoverPath { .. }
    ) {
        MeshSendBudget::SingleSend
    } else if last_send_was_flood
        || priority == MeshRequestPriority::Background
        || matches!(cmd, Command::SendLogin { .. })
    {
        MeshSendBudget::MaxSends(MESH_MAX_SENDS)
    } else {
        MeshSendBudget::OverallCeilingMs(BINARY_REQUEST_OVERALL_TIMEOUT_MS)
    }
}

impl<T> MeshEntry<T> {
    fn prefix6(&self) -> [u8; 6] {
        command_prefix6(&self.cmd)
    }

    fn accepts_mesh_inbound(&self) -> bool {
        !self.sent_tags.is_empty()
            && matches!(
                self.repair,
                MeshRepairPhase::Initial
                    | MeshRepairPhase::FloodAttempt { .. }
                    | MeshRepairPhase::ZeroHopAttempt { .. }
            )
    }

    fn record_sent(
        &mut self,
        info: meshcore::MessageSentInfo,
        force_flood: bool,
        min_ms: u64,
        now: MonotonicMillis,
    ) {
        self.sent_tags.push(info.expected_ack);
        self.sends = self.sends.saturating_add(1);
        let route = if force_flood { 1 } else { info.route };
        self.last_send_was_flood = route == 1;
        let wait = mesh_command_wait_ms(&self.cmd, route, info.suggested_timeout_ms, min_ms);
        self.last_wait_ms = wait;
        if self.sends == 1
            && let MeshSendBudget::OverallCeilingMs(ceiling_ms) =
                mesh_send_budget(&self.cmd, self.priority, self.last_send_was_flood)
        {
            self.overall_deadline = Some(plus(now, ceiling_ms));
        }
        let next_deadline = plus(now, wait);
        self.deadline = Some(if self.sends > 1 {
            self.overall_deadline
                .map_or(next_deadline, |overall| next_deadline.min(overall))
        } else {
            next_deadline
        });
    }

    fn match_inbound(&self, pkt: &InboundPacket) -> Option<Result<CommandOutput, SessionError>> {
        use {Command as C, CommandOutput as O, InboundPacket as P};
        let p6 = self.prefix6();
        if let P::BinaryResponse { tag, data } = pkt
            && !matches!(self.cmd, C::SendLogin { .. } | C::DiscoverPath { .. })
            && self.sent_tags.contains(tag)
        {
            return Some(match &self.cmd {
                C::RequestStatus { .. } => parse_status_body(data, p6, self.contact_type)
                    .map(O::Status)
                    .map_err(|_| SessionError::ParseError),
                C::RequestTelemetry { .. } => {
                    Ok(O::Packet(P::TelemetryResponse(TelemetryResponse {
                        public_key_prefix: p6,
                        tag: Some(*tag),
                        raw_data: data.to_vec(),
                    })))
                }
                C::RequestAvgMinMax { .. } | C::RequestAccessList { .. } => Ok(O::Binary {
                    tag: *tag,
                    data: data.to_vec(),
                }),
                C::RequestOwnerInfo { .. } => Ok(O::OwnerInfo(parse_owner_info(data))),
                C::RequestNeighbours {
                    pubkey_prefix_length,
                    ..
                } => parse_neighbours(data, p6, *tag, usize::from(*pubkey_prefix_length))
                    .map(O::Neighbours)
                    .map_err(|_| SessionError::ParseError),
                C::RequestRegions { .. } => parse_regions(data)
                    .map(O::Regions)
                    .map_err(|_| SessionError::ParseError),
                _ => Err(SessionError::ParseError),
            });
        }
        Some(Ok(match (&self.cmd, pkt) {
            (C::RequestStatus { .. }, P::StatusResponse(s)) if s.public_key_prefix == p6 => {
                O::Status(s.resolve_tail(self.contact_type))
            }
            (C::RequestTelemetry { .. }, P::TelemetryResponse(t)) if t.public_key_prefix == p6 => {
                O::Packet(pkt.clone())
            }
            (C::SendLogin { .. }, P::LoginSuccess(i)) if i.public_key_prefix == p6 => {
                O::Login(Some(*i))
            }
            (C::SendLogin { .. }, P::LoginFailed { public_key_prefix })
                if public_key_prefix.is_none_or(|p| p == p6) =>
            {
                O::Login(None)
            }
            (C::DiscoverPath { .. }, P::PathResponse(i)) if i.public_key_prefix == p6 => {
                O::Packet(pkt.clone())
            }
            _ => return None,
        }))
    }
}

fn min_dl(a: Option<MonotonicMillis>, b: Option<MonotonicMillis>) -> Option<MonotonicMillis> {
    a.zip(b).map(|(x, y)| x.min(y)).or(a).or(b)
}

fn plus(base: MonotonicMillis, ms: u64) -> MonotonicMillis {
    MonotonicMillis(base.0.saturating_add(ms))
}

fn next_id(c: &mut u64) -> u64 {
    *c = c.saturating_add(1);
    *c
}

fn is_msg(p: &InboundPacket) -> bool {
    matches!(
        p,
        InboundPacket::ContactMessageReceived(_)
            | InboundPacket::ChannelMessageReceived(_)
            | InboundPacket::ChannelDataReceived(_)
    )
}

fn is_mesh_command(cmd: &Command) -> bool {
    matches!(
        cmd,
        Command::RequestStatus { .. }
            | Command::RequestTelemetry { .. }
            | Command::RequestAvgMinMax { .. }
            | Command::RequestAccessList { .. }
            | Command::RequestOwnerInfo { .. }
            | Command::RequestNeighbours { .. }
            | Command::SendLogin { .. }
            | Command::DiscoverPath { .. }
            | Command::RequestRegions { .. }
    )
}

fn is_non_channel_rf_send(cmd: &Command) -> bool {
    is_mesh_command(cmd)
        || matches!(
            cmd,
            Command::SendText { .. }
                | Command::SendTrace { .. }
                | Command::SendNodeDiscoverRequest { .. }
        )
}

pub(crate) fn is_reboot_cli_verb(trimmed: &str) -> bool {
    matches!(
        meshcore::split_cli_wire_prefix(trimmed).1,
        "poweroff" | "shutdown" | "reboot"
    )
}

fn get_message_frame() -> Zeroizing<Vec<u8>> {
    Zeroizing::new(vec![meshcore::CommandCode::GetMessage.as_byte()])
}

fn push_fin<T>(
    effects: &mut Vec<LinkEffect<T>>,
    owner: T,
    out: Result<CommandOutput, SessionError>,
) {
    effects.push(LinkEffect::CommandFinished {
        owner,
        outcome: out,
    });
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum ConfirmedRadioFloodScope {
    Unconfirmed,
    Confirmed(Option<FloodScopeKey>),
}

#[derive(Debug, Clone)]
pub(crate) struct RadioLink<T: Copy> {
    config: RadioLinkConfig,
    connected: bool,
    active_flood_scope: ConfirmedRadioFloodScope,
    auto_fetch: bool,
    pending_messages_waiting: bool,
    self_info: Option<SelfInfo>,
    cli_tag: u8,
    active_local: Option<LocalEntry<T>>,
    local_queue: VecDeque<LocalEntry<T>>,
    active_mesh: Option<MeshEntry<T>>,
    mesh_queue: VecDeque<MeshEntry<T>>,
    in_flight_writes: BTreeSet<WriteId>,
    pending_cancel_writes: Vec<WriteId>,
    companion_rtc: CompanionRtcMirror,
    room_wire_clocks: BTreeMap<[u8; 32], RoomPeerClock>,
    seeded_room_wire_clocks: BTreeSet<[u8; 32]>,
    next_handle: u64,
    next_write_id: u64,
}

impl<T: Copy> Default for RadioLink<T> {
    fn default() -> Self {
        Self::new(RadioLinkConfig::default())
    }
}

impl<T: Copy> RadioLink<T> {
    pub fn new(config: RadioLinkConfig) -> Self {
        Self {
            config,
            connected: false,
            active_flood_scope: ConfirmedRadioFloodScope::Unconfirmed,
            auto_fetch: false,
            pending_messages_waiting: false,
            self_info: None,
            cli_tag: 0,
            active_local: None,
            local_queue: VecDeque::new(),
            active_mesh: None,
            mesh_queue: VecDeque::new(),
            in_flight_writes: BTreeSet::new(),
            pending_cancel_writes: Vec::new(),
            companion_rtc: CompanionRtcMirror::default(),
            room_wire_clocks: BTreeMap::new(),
            seeded_room_wire_clocks: BTreeSet::new(),
            next_handle: 0,
            next_write_id: 0,
        }
    }

    pub(crate) fn is_room_wire_clock_seeded(&self, public_key: [u8; 32]) -> bool {
        self.seeded_room_wire_clocks.contains(&public_key)
    }

    pub(crate) fn seed_room_wire_clock(
        &mut self,
        public_key: [u8; 32],
        persisted_post_ts: Option<u32>,
        login_ts: Option<u32>,
    ) {
        self.seeded_room_wire_clocks.insert(public_key);
        let seeded = match (persisted_post_ts, login_ts) {
            (Some(p), Some(l)) if p > l => Some((p, RoomClockOwner::SeededPost)),
            (Some(_), Some(l)) => Some((l, RoomClockOwner::Control)),
            (Some(p), None) => Some((p, RoomClockOwner::SeededPost)),
            (None, Some(l)) => Some((l, RoomClockOwner::Control)),
            (None, None) => None,
        };
        if let Some((ts, owner)) = seeded {
            match self.room_wire_clocks.get_mut(&public_key) {
                Some(cur) if ts > cur.last_wire_ts => {
                    cur.last_wire_ts = ts;
                    cur.owner = owner;
                }
                Some(_) => {}
                None => {
                    self.room_wire_clocks.insert(
                        public_key,
                        RoomPeerClock {
                            last_wire_ts: ts,
                            owner,
                        },
                    );
                }
            }
        }
    }

    fn advance_room_wire_ts(&mut self, public_key: [u8; 32], ts: u32, owner: RoomClockOwner) {
        self.room_wire_clocks
            .entry(public_key)
            .and_modify(|cur| {
                if ts >= cur.last_wire_ts {
                    cur.last_wire_ts = ts;
                    cur.owner = owner;
                }
            })
            .or_insert(RoomPeerClock {
                last_wire_ts: ts,
                owner,
            });
    }

    fn encode_outbound_command(
        &mut self,
        cmd: &mut Command,
        room_peer: Option<OutboundRoomPeer>,
        contact_type: Option<ContactType>,
        clock: EngineClock,
    ) -> Result<(Vec<u8>, ExpectedReply), SessionError> {
        match cmd {
            Command::SendLogin { .. } => {
                let encoded = encode_command(cmd).map_err(SessionError::Wire)?;
                let unique_ts = self.companion_rtc.bump_unique(clock);
                if contact_type == Some(ContactType::Room)
                    && let Command::SendLogin { destination, .. } = cmd
                {
                    self.advance_room_wire_ts(*destination, unique_ts, RoomClockOwner::Control);
                }
                Ok(encoded)
            }
            Command::SendText {
                text_type: TextType::CliData | TextType::CliCommand,
                ..
            } => {
                let encoded = encode_command(cmd).map_err(SessionError::Wire)?;
                let unique_ts = self.companion_rtc.bump_unique(clock);
                if let Some(OutboundRoomPeer::Cli { public_key }) = room_peer {
                    self.advance_room_wire_ts(public_key, unique_ts, RoomClockOwner::Control);
                }
                Ok(encoded)
            }
            Command::SendText {
                timestamp_secs,
                text_type: TextType::PlainText,
                attempt,
                ..
            } if matches!(room_peer, Some(OutboundRoomPeer::Post { .. })) => {
                let Some(OutboundRoomPeer::Post {
                    public_key,
                    message_id,
                    is_retry,
                }) = room_peer
                else {
                    unreachable!();
                };
                let effective_now = self.companion_rtc.effective_room_wire_now(clock);
                let current = self.room_wire_clocks.get(&public_key).copied();
                let wire_ts = if is_retry {
                    match current {
                        Some(RoomPeerClock {
                            last_wire_ts,
                            owner: RoomClockOwner::LivePost(owner_id),
                        }) if owner_id == message_id => last_wire_ts,
                        Some(RoomPeerClock {
                            last_wire_ts,
                            owner: RoomClockOwner::SeededPost,
                        }) if *timestamp_secs == last_wire_ts => last_wire_ts,
                        Some(RoomPeerClock { last_wire_ts, .. }) => {
                            *attempt = 0;
                            next_monotonic_room_wire_timestamp(
                                effective_now.max(*timestamp_secs),
                                Some(last_wire_ts),
                            )
                        }
                        None => {
                            *attempt = 0;
                            next_monotonic_room_wire_timestamp(
                                effective_now.max(*timestamp_secs),
                                None,
                            )
                        }
                    }
                } else {
                    *attempt = 0;
                    next_monotonic_room_wire_timestamp(
                        effective_now,
                        current.map(|c| c.last_wire_ts),
                    )
                };
                *timestamp_secs = wire_ts;
                let encoded = encode_command(cmd).map_err(SessionError::Wire)?;
                self.advance_room_wire_ts(
                    public_key,
                    wire_ts,
                    RoomClockOwner::LivePost(message_id),
                );
                Ok(encoded)
            }
            _ => encode_command(cmd).map_err(|e| match cmd {
                Command::SetPathHashMode { .. } | Command::RunCli { .. } => {
                    SessionError::InvalidParameter
                }
                _ => SessionError::Wire(e),
            }),
        }
    }

    pub fn on_transport_connected(&mut self) {
        self.connected = true;
        self.active_flood_scope = ConfirmedRadioFloodScope::Unconfirmed;
        self.pending_messages_waiting = false;
        self.companion_rtc = CompanionRtcMirror::default();
        self.room_wire_clocks.clear();
        self.seeded_room_wire_clocks.clear();
        self.cli_tag = 0;
    }

    pub(crate) fn confirm_baseline_flood_scope(&mut self) {
        self.active_flood_scope = ConfirmedRadioFloodScope::Confirmed(None);
    }

    fn clear_session_queues(&mut self) {
        self.auto_fetch = false;
        self.pending_messages_waiting = false;
        self.active_local = None;
        self.local_queue.clear();
        self.active_mesh = None;
        self.mesh_queue.clear();
    }

    pub(crate) fn confirmed_flood_scope(&self) -> ConfirmedRadioFloodScope {
        self.active_flood_scope
    }

    pub fn reset_for_switchover(
        &mut self,
        new_info: SelfInfo,
        retained_ram_flood_scope: ConfirmedRadioFloodScope,
    ) {
        self.connected = true;
        self.active_flood_scope = retained_ram_flood_scope;
        self.clear_session_queues();
        self.self_info = Some(new_info);
        self.room_wire_clocks.clear();
        self.seeded_room_wire_clocks.clear();
        self.cli_tag = 0;
        self.in_flight_writes.clear();
    }

    pub fn on_transport_disconnected_observing<R>(
        &mut self,
        observe: impl FnOnce(&Self) -> R,
    ) -> (R, Vec<WriteId>) {
        let observed = observe(self);
        self.connected = false;
        self.active_flood_scope = ConfirmedRadioFloodScope::Unconfirmed;
        self.companion_rtc = CompanionRtcMirror::default();
        self.room_wire_clocks.clear();
        self.seeded_room_wire_clocks.clear();
        self.clear_session_queues();
        let mut cancels = std::mem::take(&mut self.pending_cancel_writes);
        for wid in std::mem::take(&mut self.in_flight_writes) {
            if !cancels.contains(&wid) {
                cancels.push(wid);
            }
        }
        (observed, cancels)
    }

    pub fn drain_pending_cancels(&mut self) -> Vec<WriteId> {
        std::mem::take(&mut self.pending_cancel_writes)
    }

    pub fn self_info(&self) -> Option<&SelfInfo> {
        self.self_info.as_ref()
    }

    pub fn update_self_info(&mut self, f: impl FnOnce(&mut SelfInfo)) {
        if let Some(info) = self.self_info.as_mut() {
            f(info);
        }
    }

    pub fn auto_fetch(&self) -> bool {
        self.auto_fetch
    }

    pub fn set_auto_fetch(&mut self, enabled: bool, now: MonotonicMillis) -> Vec<LinkEffect<T>> {
        self.auto_fetch = enabled;
        let mut effects = Vec::new();
        if enabled
            && self.connected
            && std::mem::take(&mut self.pending_messages_waiting)
            && !self.has_get_message()
        {
            self.push_internal(
                Expect::Simple(ExpectedReply::GetMessage),
                get_message_frame(),
                ScopeRequirement::Unchanged,
                now,
                &mut effects,
            );
        }
        effects
    }

    pub fn next_cli_wire_prefix(&mut self) -> String {
        let current = self.cli_tag;
        self.cli_tag = current.wrapping_add(1);
        format!("{current:02X}|")
    }

    pub fn is_handle_dispatched(&self, handle: CommandHandle) -> bool {
        let target = self
            .active_mesh
            .as_ref()
            .filter(|j| j.handle == handle)
            .and_then(|j| j.slot_handle)
            .unwrap_or(handle);
        self.active_local
            .as_ref()
            .is_some_and(|s| s.handle == target)
    }

    fn is_mesh_in_flight(&self, job: &MeshEntry<T>) -> bool {
        matches!(
            job.repair,
            MeshRepairPhase::Initial
                | MeshRepairPhase::FloodAttempt { .. }
                | MeshRepairPhase::ZeroHopAttempt { .. }
        ) && (!job.sent_tags.is_empty()
            || job
                .slot_handle
                .is_some_and(|sh| self.active_local.as_ref().is_some_and(|s| s.handle == sh)))
    }

    pub fn handles_matching(&self, pred: impl Fn(T) -> bool) -> Vec<CommandHandle> {
        self.active_local
            .iter()
            .chain(&self.local_queue)
            .filter_map(|s| match s.owner {
                SlotOwner::Caller(tag) if pred(tag) => Some(s.handle),
                _ => None,
            })
            .chain(
                self.active_mesh
                    .iter()
                    .chain(&self.mesh_queue)
                    .filter(|j| pred(j.owner))
                    .map(|j| j.handle),
            )
            .collect()
    }

    pub fn cancel_matching(
        &mut self,
        pred: impl Fn(T) -> bool,
        clock: EngineClock,
    ) -> Vec<LinkEffect<T>> {
        self.handles_matching(pred)
            .into_iter()
            .flat_map(|h| self.cancel(h, clock))
            .collect()
    }

    fn local_deadline(&self) -> Option<MonotonicMillis> {
        self.active_local
            .as_ref()
            .and_then(|s| min_dl(s.deadline, s.hard_deadline))
    }

    pub fn next_deadline(&self) -> Option<MonotonicMillis> {
        min_dl(
            self.local_deadline(),
            self.active_mesh.as_ref().and_then(|j| j.deadline),
        )
    }

    pub fn enqueue(
        &mut self,
        owner: T,
        cmd: Command,
        flood_scope: Option<FloodScopeKey>,
        room_peer: Option<OutboundRoomPeer>,
        clock: EngineClock,
    ) -> Result<(CommandHandle, Vec<LinkEffect<T>>), SessionError> {
        if !self.connected {
            return Err(SessionError::NotConnected);
        }
        if is_mesh_command(&cmd) {
            return self.enqueue_mesh(
                owner,
                cmd,
                MeshRequestPriority::Interactive,
                None,
                RouteRepairPolicy::None,
                clock,
            );
        }
        let handle = CommandHandle(next_id(&mut self.next_handle));
        let entry = self.plan_local(
            handle,
            SlotOwner::Caller(owner),
            cmd,
            flood_scope,
            room_peer,
            clock,
        )?;
        let mut effects = Vec::new();
        self.push_local(entry, clock.monotonic, &mut effects);
        Ok((handle, effects))
    }

    fn queue_mesh_entry(&mut self, entry: MeshEntry<T>) {
        let pos = if entry.priority == MeshRequestPriority::Interactive {
            self.mesh_queue
                .iter()
                .position(|e| e.priority == MeshRequestPriority::Background)
                .unwrap_or(self.mesh_queue.len())
        } else {
            self.mesh_queue.len()
        };
        self.mesh_queue.insert(pos, entry);
    }

    pub fn enqueue_mesh(
        &mut self,
        owner: T,
        cmd: Command,
        priority: MeshRequestPriority,
        contact_type: Option<ContactType>,
        route_repair: RouteRepairPolicy,
        clock: EngineClock,
    ) -> Result<(CommandHandle, Vec<LinkEffect<T>>), SessionError> {
        if !self.connected {
            return Err(SessionError::NotConnected);
        }
        if !is_mesh_command(&cmd) {
            return Err(SessionError::InvalidParameter);
        }
        let _ = encode_command(&cmd).map_err(SessionError::Wire)?;
        let handle = CommandHandle(next_id(&mut self.next_handle));
        let mut effects = Vec::new();
        let entry = MeshEntry {
            handle,
            owner,
            cmd,
            priority,
            contact_type,
            route_repair,
            repair: MeshRepairPhase::Initial,
            sent_tags: Vec::new(),
            sends: 0,
            last_send_was_flood: false,
            last_wait_ms: 0,
            slot_handle: None,
            deadline: None,
            overall_deadline: None,
        };
        if self.active_mesh.is_none() {
            self.start_mesh(entry, clock, &mut effects)?;
        } else if priority == MeshRequestPriority::Interactive
            && self
                .active_mesh
                .as_ref()
                .is_some_and(|a| a.priority == MeshRequestPriority::Background)
        {
            let defer = self.active_mesh.as_ref().is_some_and(|active| {
                has_same_peer_prefix_hazard(active, &entry.cmd, self.is_mesh_in_flight(active))
            });
            if defer {
                self.queue_mesh_entry(entry);
            } else if let Some(preempted) = self.active_mesh.take() {
                let preempted_owner = preempted.owner;
                self.cleanup_aborted_mesh(preempted, clock, &mut effects);
                let _ = self.start_mesh(entry, clock, &mut effects);
                push_fin(&mut effects, preempted_owner, Err(SessionError::Preempted));
            }
        } else {
            self.queue_mesh_entry(entry);
        }
        Ok((handle, effects))
    }

    pub fn cancel(&mut self, handle: CommandHandle, clock: EngineClock) -> Vec<LinkEffect<T>> {
        let mut effects = Vec::new();
        if let Some(pos) = self.mesh_queue.iter().position(|e| e.handle == handle) {
            self.mesh_queue.remove(pos);
        } else if let Some(job) = self.active_mesh.take_if(|j| j.handle == handle) {
            self.cleanup_aborted_mesh(job, clock, &mut effects);
            self.promote_local(clock.monotonic, &mut effects);
            self.promote_mesh(clock, &mut effects);
        } else {
            self.cancel_local(handle);
        }
        effects
    }

    pub fn handle_write_completed(
        &mut self,
        write_id: WriteId,
        result: Result<(), WriteError>,
        clock: EngineClock,
    ) -> Vec<LinkEffect<T>> {
        self.in_flight_writes.remove(&write_id);
        let mut effects = Vec::new();
        let mut finish_outcome = None;
        if let Some(s) = self
            .active_local
            .as_mut()
            .filter(|s| s.pending_write == Some(write_id))
        {
            s.pending_write = None;
            match result {
                Ok(()) => {
                    if matches!(s.expect, Expect::Simple(ExpectedReply::Reboot)) {
                        self.active_flood_scope = ConfirmedRadioFloodScope::Unconfirmed;
                        s.deadline = Some(plus(clock.monotonic, RADIO_ERASE_REBOOT_GRACE_MS));
                    }
                }
                Err(e) => {
                    finish_outcome = Some(Err(SessionError::WriteFailed(e)));
                }
            }
        }
        if let Some(outcome) = finish_outcome {
            self.finish_local(outcome, clock, &mut effects);
        }
        effects
    }

    pub fn handle_inbound_frame(&mut self, raw: &[u8], clock: EngineClock) -> Vec<LinkEffect<T>> {
        let mut effects = Vec::new();
        let Ok(pkt) = parse_packet(raw) else {
            if let Some(slot) = self.active_local.as_mut()
                && let Expect::Contacts {
                    saw_parse_error, ..
                } = &mut slot.expect
            {
                *saw_parse_error = true;
            }
            return effects;
        };
        if let InboundPacket::SelfInfo(info) = &pkt {
            self.self_info = Some(info.clone());
        }
        if let InboundPacket::PathUpdate(pk) = &pkt
            && let Some(job) = self.active_mesh.as_mut()
            && command_public_key(&job.cmd) == Some(*pk)
            && let MeshRepairPhase::FloodAttempt {
                saw_path_update, ..
            } = &mut job.repair
        {
            *saw_path_update = true;
        }
        if matches!(
            pkt,
            InboundPacket::Advertisement(_)
                | InboundPacket::NewContact(_)
                | InboundPacket::PathUpdate(_)
                | InboundPacket::ContactDeleted(_)
                | InboundPacket::ContactsFull
                | InboundPacket::MessagesWaiting
                | InboundPacket::ContactMessageReceived(_)
                | InboundPacket::ChannelMessageReceived(_)
                | InboundPacket::ChannelDataReceived(_)
                | InboundPacket::RxLogData(_)
                | InboundPacket::Battery(_)
                | InboundPacket::TraceData(_)
                | InboundPacket::DiscoverResponse(_)
                | InboundPacket::Acknowledgement { .. }
        ) {
            effects.push(LinkEffect::InboundPacket(pkt.clone()));
        }
        if !self.match_local(&pkt, clock, &mut effects)
            && let Some(out) = self
                .active_mesh
                .as_ref()
                .filter(|j| j.accepts_mesh_inbound())
                .and_then(|j| j.match_inbound(&pkt))
        {
            self.on_mesh_inbound_matched(out, clock, &mut effects);
        }
        if matches!(pkt, InboundPacket::MessagesWaiting) {
            if self.auto_fetch && !self.has_get_message() {
                self.push_internal(
                    Expect::Simple(ExpectedReply::GetMessage),
                    get_message_frame(),
                    ScopeRequirement::Unchanged,
                    clock.monotonic,
                    &mut effects,
                );
            } else {
                self.pending_messages_waiting = true;
            }
        }
        effects
    }

    pub fn handle_deadline_elapsed(&mut self, clock: EngineClock) -> Vec<LinkEffect<T>> {
        let elapsed = clock.monotonic;
        let mut effects = Vec::new();
        if self.local_deadline().is_some_and(|d| elapsed.0 >= d.0) {
            let reboot_grace_elapsed = self.active_local.as_ref().is_some_and(|s| {
                s.pending_write.is_none()
                    && matches!(s.expect, Expect::Simple(ExpectedReply::Reboot))
            });
            if !reboot_grace_elapsed
                && self.active_local.as_ref().is_some_and(|s| {
                    matches!(
                        s.expect,
                        Expect::SetScope(_) | Expect::ApplyFloodScopeThenSend { .. }
                    )
                })
            {
                self.active_flood_scope = ConfirmedRadioFloodScope::Unconfirmed;
            }
            let outcome = if reboot_grace_elapsed {
                Ok(CommandOutput::Unit)
            } else {
                Err(SessionError::Timeout)
            };
            self.finish_local(outcome, clock, &mut effects);
        }
        if let Some(job) = self
            .active_mesh
            .as_mut()
            .filter(|j| j.deadline.is_some_and(|d| elapsed.0 >= d.0))
        {
            job.deadline = None;
            match mesh_send_budget(&job.cmd, job.priority, job.last_send_was_flood) {
                MeshSendBudget::SingleSend => self.on_mesh_timeout(clock, &mut effects),
                MeshSendBudget::MaxSends(max_sends) => {
                    if job.sends < max_sends {
                        self.resend_active_mesh(clock, &mut effects);
                    } else {
                        self.on_mesh_timeout(clock, &mut effects);
                    }
                }
                MeshSendBudget::OverallCeilingMs(_) => {
                    let remaining = job
                        .overall_deadline
                        .map_or(0, |od| od.0.saturating_sub(elapsed.0));
                    if remaining == 0 {
                        self.on_mesh_timeout(clock, &mut effects);
                    } else if remaining >= job.last_wait_ms / 2 {
                        self.resend_active_mesh(clock, &mut effects);
                    } else {
                        job.deadline = job.overall_deadline;
                    }
                }
            }
        }
        effects
    }

    fn resend_active_mesh(&mut self, clock: EngineClock, effects: &mut Vec<LinkEffect<T>>) {
        let Some((mut cmd, contact_type)) = self
            .active_mesh
            .as_ref()
            .map(|j| (j.cmd.clone(), j.contact_type))
        else {
            return;
        };
        if let Ok((frame, _)) = self.encode_outbound_command(&mut cmd, None, contact_type, clock) {
            let sh = self.push_internal(
                Expect::Simple(ExpectedReply::Response(ResponseCode::MessageSent)),
                Zeroizing::new(frame),
                ScopeRequirement::ResetToBaseline,
                clock.monotonic,
                effects,
            );
            if let Some(j) = self.active_mesh.as_mut() {
                j.slot_handle = Some(sh);
            }
        } else {
            self.finish_mesh(Err(SessionError::InvalidParameter), clock, effects);
        }
    }

    fn plan_local(
        &mut self,
        handle: CommandHandle,
        owner: SlotOwner<T>,
        mut cmd: Command,
        flood_scope: Option<FloodScopeKey>,
        room_peer: Option<OutboundRoomPeer>,
        clock: EngineClock,
    ) -> Result<LocalEntry<T>, SessionError> {
        match &mut cmd {
            Command::SendChannelData { path, .. } if flood_scope.is_some() => {
                *path = meshcore::MeshPath::flood();
            }
            Command::RunCli { command } => {
                let s = command.trim_start_matches(' ');
                if s.len() < 2 {
                    return Err(SessionError::InvalidParameter);
                }
                *command = if is_reboot_cli_verb(s) || cli_wire_prefix(s).is_some() {
                    meshcore::Secret::new(s.to_owned())
                } else {
                    meshcore::Secret::new(format!("{}{s}", self.next_cli_wire_prefix()))
                };
            }
            _ => {}
        }
        let rtc_effect = match &cmd {
            Command::SetTime { timestamp_secs } => LocalRtcEffect::SetTime(*timestamp_secs),
            _ => LocalRtcEffect::None,
        };
        let timeout = if matches!(cmd, Command::GetContacts { .. }) {
            self.config.contact_stream_inactivity_timeout_ms
        } else {
            self.config.default_timeout_ms
        };
        let scope = if matches!(
            cmd,
            Command::SendChannelMessage { .. } | Command::SendChannelData { .. }
        ) {
            ScopeRequirement::Ensure(normalize_flood_scope(flood_scope))
        } else if is_non_channel_rf_send(&cmd) {
            ScopeRequirement::ResetToBaseline
        } else {
            ScopeRequirement::Unchanged
        };
        let (frame, reply) = self.encode_outbound_command(&mut cmd, room_peer, None, clock)?;
        let reply = match &cmd {
            Command::RunCli { command } if is_reboot_cli_verb(command.as_str()) => {
                ExpectedReply::Reboot
            }
            _ => reply,
        };
        let expect = Expect::from_command_reply(&cmd, reply);
        Ok(LocalEntry::new(
            handle,
            owner,
            expect,
            Zeroizing::new(frame),
            scope,
            rtc_effect,
            timeout,
        ))
    }

    fn match_local(
        &mut self,
        pkt: &InboundPacket,
        clock: EngineClock,
        effects: &mut Vec<LinkEffect<T>>,
    ) -> bool {
        let now = clock.monotonic;
        use {CommandOutput as O, Expect as E, InboundPacket as P, LocalReplyMatch as M};
        let self_p6 = self
            .self_info
            .as_ref()
            .and_then(|i| i.public_key.first_chunk::<6>().copied());
        let Some(s) = self.active_local.as_mut() else {
            return false;
        };
        let outcome = match (&mut s.expect, pkt) {
            (E::ApplyFloodScopeThenSend { scope, .. }, P::Disabled) if scope.is_some() => {
                Err(SessionError::FeatureDisabled)
            }
            (E::ApplyFloodScopeThenSend { scope, .. }, P::Error(code))
                if scope.is_some() || *code != Some(ErrorCode::UnsupportedCommand) =>
            {
                Err(SessionError::DeviceError {
                    code: code.map_or(0, ErrorCode::as_byte),
                })
            }
            (
                E::ApplyFloodScopeThenSend {
                    scope,
                    next_frame,
                    next_reply,
                },
                p,
            ) => {
                match p {
                    P::Ok => {
                        self.active_flood_scope = ConfirmedRadioFloodScope::Confirmed(*scope);
                    }
                    P::Disabled | P::Error(_) => {
                        if scope.is_none() {
                            self.active_flood_scope = ConfirmedRadioFloodScope::Confirmed(None);
                        }
                    }
                    _ => return false,
                }
                if matches!(s.owner, SlotOwner::Detached) {
                    self.finish_local(Err(SessionError::Cancelled), clock, effects);
                    return true;
                }
                let bytes = std::mem::take(next_frame);
                let next_reply = *next_reply;
                s.expect = E::Simple(next_reply);
                let wid = WriteId(next_id(&mut self.next_write_id));
                s.pending_write = Some(wid);
                s.deadline = Some(plus(now, self.config.default_timeout_ms));
                self.in_flight_writes.insert(wid);
                effects.push(LinkEffect::SendFrame {
                    write_id: wid,
                    bytes,
                });
                return true;
            }
            (E::Contacts { total, list, .. }, p @ (P::ContactsStart { .. } | P::Contact(_))) => {
                match p {
                    P::ContactsStart { count } => *total = Some(*count),
                    P::Contact(c) => list.push(c.clone()),
                    _ => {}
                }
                s.deadline = Some(plus(now, self.config.contact_stream_inactivity_timeout_ms));
                return true;
            }
            (
                E::Contacts {
                    is_full,
                    total,
                    list,
                    saw_parse_error,
                },
                P::ContactsEnd { last_modified_secs },
            ) => Ok(O::Contacts(ContactFetchResult {
                is_complete_snapshot: *is_full && total.is_some() && !*saw_parse_error,
                contacts: std::mem::take(list),
                reported_total: *total,
                most_recent_lastmod: *last_modified_secs,
            })),
            (E::Contacts { .. }, P::Error(code)) => Err(SessionError::DeviceError {
                code: code.map_or(0, ErrorCode::as_byte),
            }),
            (E::SetScope(sc), _) => {
                let Some(matched) = match_local_reply(&ExpectedReply::Ok, self_p6, pkt) else {
                    return false;
                };
                match matched {
                    M::Unit => {
                        self.active_flood_scope = ConfirmedRadioFloodScope::Confirmed(*sc);
                        Ok(O::Unit)
                    }
                    M::DeviceError { code } => {
                        if sc.is_none() && code == Some(ErrorCode::UnsupportedCommand) {
                            self.active_flood_scope = ConfirmedRadioFloodScope::Confirmed(None);
                        }
                        Err(SessionError::DeviceError {
                            code: code.map_or(0, ErrorCode::as_byte),
                        })
                    }
                    M::FeatureDisabled => {
                        if sc.is_none() {
                            self.active_flood_scope = ConfirmedRadioFloodScope::Confirmed(None);
                        }
                        Err(SessionError::FeatureDisabled)
                    }
                    _ => return false,
                }
            }
            (E::Simple(ExpectedReply::Reboot), P::Error(code)) => Err(SessionError::DeviceError {
                code: code.map_or(0, ErrorCode::as_byte),
            }),
            (E::Simple(ExpectedReply::Reboot), P::Disabled) => Err(SessionError::FeatureDisabled),
            (E::Simple(ExpectedReply::Reboot), P::Ok) => Ok(O::Unit),
            (E::Simple(ExpectedReply::Reboot), P::CliReply(text)) => Ok(O::CliReply(text.clone())),
            (E::Simple(reply), _) => match match_local_reply(reply, self_p6, pkt) {
                Some(M::Unit) => Ok(O::Unit),
                Some(M::Packet(p)) => Ok(O::Packet(p)),
                Some(M::Contact(c)) => Ok(O::Contact(c)),
                Some(M::CliReply(text)) => Ok(O::CliReply(text)),
                Some(M::DeviceError { code }) => Err(SessionError::DeviceError {
                    code: code.map_or(0, ErrorCode::as_byte),
                }),
                Some(M::FeatureDisabled) => Err(SessionError::FeatureDisabled),
                None => return false,
            },
            _ => return false,
        };
        self.finish_local(outcome, clock, effects);
        true
    }

    fn on_mesh_timeout(&mut self, clock: EngineClock, effects: &mut Vec<LinkEffect<T>>) {
        let Some(job) = self.active_mesh.as_mut() else {
            return;
        };
        let pk = command_public_key(&job.cmd);
        match job.repair {
            MeshRepairPhase::Initial => {
                let can_repair = job.route_repair == RouteRepairPolicy::FallbackOnTimeout
                    && !job.last_send_was_flood
                    && pk.is_some();
                if can_repair && let Some(pk) = pk {
                    self.start_mesh_lookup(pk, true, clock, effects);
                    return;
                }
                self.finish_mesh(Err(SessionError::Timeout), clock, effects);
            }
            MeshRepairPhase::FloodAttempt { .. } => {
                self.finish_flood_attempt(Err(SessionError::Timeout), clock, effects);
            }
            MeshRepairPhase::ZeroHopAttempt { .. } => {
                self.finish_zero_hop_attempt(Err(SessionError::Timeout), clock, effects);
            }
            _ => self.finish_mesh(Err(SessionError::Timeout), clock, effects),
        }
    }

    fn on_mesh_inbound_matched(
        &mut self,
        outcome: Result<CommandOutput, SessionError>,
        clock: EngineClock,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
        if let Some(job) = self.active_mesh.as_ref() {
            match &job.repair {
                MeshRepairPhase::FloodAttempt {
                    saved,
                    saw_path_update,
                } => {
                    if matches!(&outcome, Ok(CommandOutput::Login(None)) | Err(_)) {
                        self.finish_flood_attempt(outcome, clock, effects);
                        return;
                    }
                    if !*saw_path_update {
                        effects.push(LinkEffect::RouteChanged {
                            public_key: saved.public_key,
                            out_path_length: FLOOD_PATH_LEN_SENTINEL,
                            out_path: Vec::new(),
                        });
                    }
                }
                MeshRepairPhase::ZeroHopAttempt { .. } => {
                    self.finish_zero_hop_attempt(outcome, clock, effects);
                    return;
                }
                _ => {}
            }
        }
        self.finish_mesh(outcome, clock, effects);
    }

    fn push_internal_cmd(
        &mut self,
        cmd: &Command,
        contact_type: Option<ContactType>,
        scope: ScopeRequirement,
        clock: EngineClock,
        effects: &mut Vec<LinkEffect<T>>,
    ) -> Result<CommandHandle, SessionError> {
        let mut owned = cmd.clone();
        let (frame, reply) = self.encode_outbound_command(&mut owned, None, contact_type, clock)?;
        Ok(self.push_internal(
            Expect::Simple(reply),
            Zeroizing::new(frame),
            scope,
            clock.monotonic,
            effects,
        ))
    }

    fn start_mesh_lookup(
        &mut self,
        public_key: [u8; 32],
        after_direct_timeout: bool,
        clock: EngineClock,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
        let Ok(sh) = self.push_internal_cmd(
            &Command::GetContactByKey { public_key },
            None,
            ScopeRequirement::Unchanged,
            clock,
            effects,
        ) else {
            self.finish_mesh(Err(SessionError::Timeout), clock, effects);
            return;
        };
        if let Some(job) = self.active_mesh.as_mut() {
            job.repair = MeshRepairPhase::Lookup {
                after_direct_timeout,
            };
            job.slot_handle = Some(sh);
            job.deadline = None;
        }
    }

    fn enqueue_contact_rollback(
        &mut self,
        saved: MeshContact,
        clock: EngineClock,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
        let cmd = if saved.out_path.is_flood() {
            Command::ResetPath {
                public_key: saved.public_key,
            }
        } else {
            Command::UpdateContact(saved)
        };
        let _ = self.push_internal_cmd(&cmd, None, ScopeRequirement::Unchanged, clock, effects);
    }

    fn finish_zero_hop_attempt(
        &mut self,
        outcome: Result<CommandOutput, SessionError>,
        clock: EngineClock,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
        if let Some(job) = self.active_mesh.as_mut()
            && let MeshRepairPhase::ZeroHopAttempt { saved } =
                std::mem::replace(&mut job.repair, MeshRepairPhase::Initial)
        {
            if let Some(sh) = job.slot_handle.take() {
                self.cancel_local(sh);
            }
            self.enqueue_contact_rollback(*saved, clock, effects);
        }
        self.finish_mesh(outcome, clock, effects);
    }

    fn finish_flood_attempt(
        &mut self,
        outcome: Result<CommandOutput, SessionError>,
        clock: EngineClock,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
        if let Some(job) = self.active_mesh.as_mut()
            && let MeshRepairPhase::FloodAttempt {
                saved,
                saw_path_update,
            } = std::mem::replace(&mut job.repair, MeshRepairPhase::Initial)
        {
            if let Some(sh) = job.slot_handle.take() {
                self.cancel_local(sh);
            }
            if !saw_path_update {
                self.enqueue_contact_rollback(*saved, clock, effects);
            }
        }
        self.finish_mesh(outcome, clock, effects);
    }

    fn cleanup_aborted_mesh(
        &mut self,
        job: MeshEntry<T>,
        clock: EngineClock,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
        match job.repair {
            MeshRepairPhase::Initial | MeshRepairPhase::Lookup { .. } => {
                if let Some(sh) = job.slot_handle {
                    self.cancel_local(sh);
                }
            }
            MeshRepairPhase::Resetting { saved, .. }
            | MeshRepairPhase::WritingZeroHop { saved } => {
                let mut write_was_dispatched = false;
                if let Some(sh) = job.slot_handle {
                    if let Some(pos) = self.local_queue.iter().position(|q| q.handle == sh) {
                        self.local_queue.remove(pos);
                    } else {
                        write_was_dispatched = true;
                        self.cancel_local(sh);
                    }
                }
                if write_was_dispatched {
                    self.enqueue_contact_rollback(*saved, clock, effects);
                }
            }
            MeshRepairPhase::FloodAttempt {
                saved,
                saw_path_update,
            } => {
                if let Some(sh) = job.slot_handle {
                    self.cancel_local(sh);
                }
                if !saw_path_update {
                    self.enqueue_contact_rollback(*saved, clock, effects);
                }
            }
            MeshRepairPhase::ZeroHopAttempt { saved } => {
                if let Some(sh) = job.slot_handle {
                    self.cancel_local(sh);
                }
                self.enqueue_contact_rollback(*saved, clock, effects);
            }
        }
    }

    fn record_mesh_sent_rtc(
        &mut self,
        is_login: bool,
        expected_ack: [u8; 4],
        now: MonotonicMillis,
    ) {
        if !is_login {
            self.companion_rtc
                .observe_unique(u32::from_le_bytes(expected_ack), now);
        }
    }

    fn direct_contact_to_reset(
        outcome: Result<CommandOutput, SessionError>,
    ) -> Option<MeshContact> {
        match outcome {
            Ok(CommandOutput::Contact(Some(c)))
                if c.out_path.encoded_len() != FLOOD_PATH_LEN_SENTINEL =>
            {
                Some(c)
            }
            _ => None,
        }
    }

    fn reset_failure_error(after_direct_timeout: bool, err: SessionError) -> SessionError {
        if after_direct_timeout
            && matches!(
                err,
                SessionError::DeviceError { .. } | SessionError::Timeout
            )
        {
            SessionError::Timeout
        } else {
            err
        }
    }

    fn on_internal_finished(
        &mut self,
        handle: CommandHandle,
        outcome: Result<CommandOutput, SessionError>,
        clock: EngineClock,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
        let now = clock.monotonic;
        let Some(job) = self
            .active_mesh
            .as_mut()
            .filter(|j| j.slot_handle == Some(handle))
        else {
            return;
        };
        job.slot_handle = None;
        let phase = std::mem::replace(&mut job.repair, MeshRepairPhase::Initial);
        match phase {
            MeshRepairPhase::Initial
            | MeshRepairPhase::ZeroHopAttempt { .. }
            | MeshRepairPhase::FloodAttempt { .. } => {
                let is_flood = matches!(phase, MeshRepairPhase::FloodAttempt { .. });
                let is_zero_hop = matches!(phase, MeshRepairPhase::ZeroHopAttempt { .. });
                job.repair = phase;
                match outcome {
                    Ok(CommandOutput::Packet(InboundPacket::MessageSent(info))) => {
                        let is_login = !is_zero_hop && matches!(job.cmd, Command::SendLogin { .. });
                        job.record_sent(info, is_flood, self.config.mesh_retransmit_min_ms, now);
                        self.record_mesh_sent_rtc(is_login, info.expected_ack, now);
                    }
                    Err(err) if is_zero_hop => {
                        self.finish_zero_hop_attempt(Err(err), clock, effects);
                    }
                    Err(err) if is_flood => self.finish_flood_attempt(Err(err), clock, effects),
                    Err(err) => self.finish_mesh(Err(err), clock, effects),
                    Ok(_) => {}
                }
            }
            MeshRepairPhase::Lookup {
                after_direct_timeout,
            } => {
                if job.route_repair == RouteRepairPolicy::ZeroHopDirect {
                    self.on_zero_hop_lookup_finished(outcome, clock, effects);
                    return;
                }
                if let Some(saved) = Self::direct_contact_to_reset(outcome) {
                    let public_key = saved.public_key;
                    let Ok(sh) = self.push_internal_cmd(
                        &Command::ResetPath { public_key },
                        None,
                        ScopeRequirement::Unchanged,
                        clock,
                        effects,
                    ) else {
                        self.finish_mesh(Err(SessionError::Timeout), clock, effects);
                        return;
                    };
                    if let Some(job) = self.active_mesh.as_mut() {
                        job.repair = MeshRepairPhase::Resetting {
                            saved: Box::new(saved),
                            after_direct_timeout,
                        };
                        job.slot_handle = Some(sh);
                    }
                    return;
                }
                if after_direct_timeout {
                    self.finish_mesh(Err(SessionError::Timeout), clock, effects);
                    return;
                }
                let cmd = job.cmd.clone();
                let contact_type = job.contact_type;
                match self.push_internal_cmd(
                    &cmd,
                    contact_type,
                    ScopeRequirement::ResetToBaseline,
                    clock,
                    effects,
                ) {
                    Ok(sh) => {
                        if let Some(job) = self.active_mesh.as_mut() {
                            job.slot_handle = Some(sh);
                        }
                    }
                    Err(err) => self.finish_mesh(Err(err), clock, effects),
                }
            }
            MeshRepairPhase::WritingZeroHop { saved } => {
                self.on_zero_hop_write_finished(saved, outcome, clock, effects);
            }
            MeshRepairPhase::Resetting {
                saved,
                after_direct_timeout,
            } => {
                if let Err(err) = outcome {
                    let out_err = Self::reset_failure_error(after_direct_timeout, err);
                    self.finish_mesh(Err(out_err), clock, effects);
                    return;
                }
                let (owner, cmd, contact_type) = {
                    job.sent_tags.clear();
                    job.sends = 0;
                    job.last_send_was_flood = true;
                    job.last_wait_ms = 0;
                    job.deadline = None;
                    job.overall_deadline = None;
                    (job.owner, job.cmd.clone(), job.contact_type)
                };
                if after_direct_timeout {
                    effects.push(LinkEffect::MeshRetryingViaFlood { owner });
                }
                let flood_phase = MeshRepairPhase::FloodAttempt {
                    saved,
                    saw_path_update: false,
                };
                match self.push_internal_cmd(
                    &cmd,
                    contact_type,
                    ScopeRequirement::ResetToBaseline,
                    clock,
                    effects,
                ) {
                    Ok(sh) => {
                        if let Some(job) = self.active_mesh.as_mut() {
                            job.repair = flood_phase;
                            job.slot_handle = Some(sh);
                        }
                    }
                    Err(err) => {
                        if let Some(job) = self.active_mesh.as_mut() {
                            job.repair = flood_phase;
                        }
                        self.finish_flood_attempt(Err(err), clock, effects);
                    }
                }
            }
        }
    }

    fn on_zero_hop_lookup_finished(
        &mut self,
        outcome: Result<CommandOutput, SessionError>,
        clock: EngineClock,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
        match outcome {
            Ok(CommandOutput::Contact(Some(mut base))) if base.out_path.hop_count() != Some(0) => {
                let saved = base.clone();
                let Ok(zero_hop) = meshcore::MeshPath::direct(1, Vec::new()) else {
                    self.finish_mesh(Err(SessionError::InvalidParameter), clock, effects);
                    return;
                };
                base.out_path = zero_hop;
                match self.push_internal_cmd(
                    &Command::UpdateContact(base),
                    None,
                    ScopeRequirement::Unchanged,
                    clock,
                    effects,
                ) {
                    Ok(sh) => {
                        if let Some(job) = self.active_mesh.as_mut() {
                            job.repair = MeshRepairPhase::WritingZeroHop {
                                saved: Box::new(saved),
                            };
                            job.slot_handle = Some(sh);
                        }
                    }
                    Err(err) => self.finish_mesh(Err(err), clock, effects),
                }
            }
            Ok(CommandOutput::Contact(_)) => {
                if let Some((cmd, contact_type)) = self
                    .active_mesh
                    .as_ref()
                    .map(|j| (j.cmd.clone(), j.contact_type))
                {
                    match self.push_internal_cmd(
                        &cmd,
                        contact_type,
                        ScopeRequirement::ResetToBaseline,
                        clock,
                        effects,
                    ) {
                        Ok(sh) => {
                            if let Some(job) = self.active_mesh.as_mut() {
                                job.slot_handle = Some(sh);
                            }
                        }
                        Err(err) => self.finish_mesh(Err(err), clock, effects),
                    }
                }
            }
            Err(err) => self.finish_mesh(Err(err), clock, effects),
            Ok(_) => self.finish_mesh(Err(SessionError::ParseError), clock, effects),
        }
    }

    fn on_zero_hop_write_finished(
        &mut self,
        saved: Box<MeshContact>,
        outcome: Result<CommandOutput, SessionError>,
        clock: EngineClock,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
        if let Err(err) = outcome {
            self.finish_mesh(Err(err), clock, effects);
            return;
        }
        let Some((cmd, contact_type)) = self
            .active_mesh
            .as_ref()
            .map(|j| (j.cmd.clone(), j.contact_type))
        else {
            return;
        };
        let phase = MeshRepairPhase::ZeroHopAttempt { saved };
        match self.push_internal_cmd(
            &cmd,
            contact_type,
            ScopeRequirement::ResetToBaseline,
            clock,
            effects,
        ) {
            Ok(sh) => {
                if let Some(job) = self.active_mesh.as_mut() {
                    job.repair = phase;
                    job.slot_handle = Some(sh);
                }
            }
            Err(err) => {
                if let Some(job) = self.active_mesh.as_mut() {
                    job.repair = phase;
                }
                self.finish_zero_hop_attempt(Err(err), clock, effects);
            }
        }
    }

    fn has_get_message(&self) -> bool {
        self.active_local
            .iter()
            .chain(&self.local_queue)
            .any(|s| matches!(s.expect, Expect::Simple(ExpectedReply::GetMessage)))
    }

    fn push_internal(
        &mut self,
        expect: Expect,
        frame: Zeroizing<Vec<u8>>,
        scope: ScopeRequirement,
        now: MonotonicMillis,
        effects: &mut Vec<LinkEffect<T>>,
    ) -> CommandHandle {
        let h = CommandHandle(next_id(&mut self.next_handle));
        self.push_local(
            LocalEntry::new(
                h,
                SlotOwner::Internal,
                expect,
                frame,
                scope,
                LocalRtcEffect::None,
                self.config.default_timeout_ms,
            ),
            now,
            effects,
        );
        h
    }

    fn push_local(
        &mut self,
        entry: LocalEntry<T>,
        now: MonotonicMillis,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
        self.local_queue.push_back(entry);
        self.promote_local(now, effects);
    }

    fn promote_local(&mut self, now: MonotonicMillis, effects: &mut Vec<LinkEffect<T>>) {
        if self.active_local.is_some() {
            return;
        }
        let Some(mut next) = self.local_queue.pop_front() else {
            return;
        };
        let target_scope = match next.scope {
            ScopeRequirement::Unchanged => None,
            ScopeRequirement::Ensure(target)
                if self.active_flood_scope != ConfirmedRadioFloodScope::Confirmed(target) =>
            {
                Some(target)
            }
            ScopeRequirement::Ensure(_) => None,
            ScopeRequirement::ResetToBaseline
                if self.active_flood_scope != ConfirmedRadioFloodScope::Confirmed(None) =>
            {
                Some(None)
            }
            ScopeRequirement::ResetToBaseline => None,
        };
        if let Some(target_scope) = target_scope
            && let Expect::Simple(next_reply) = next.expect
        {
            let scope_frame = encode_command(&Command::SetFloodScope {
                scope: target_scope.map(meshcore::Secret::new),
            })
            .map(|(f, _)| f)
            .unwrap_or_default();
            let orig_frame = std::mem::replace(&mut next.frame, Zeroizing::new(scope_frame));
            next.expect = Expect::ApplyFloodScopeThenSend {
                scope: target_scope,
                next_frame: orig_frame,
                next_reply,
            };
        }
        let wid = WriteId(next_id(&mut self.next_write_id));
        let bytes = std::mem::take(&mut next.frame);
        next.pending_write = Some(wid);
        next.deadline = Some(plus(now, next.timeout_ms));
        next.hard_deadline = matches!(next.expect, Expect::Contacts { .. })
            .then(|| plus(now, self.config.contact_stream_hard_timeout_ms));
        if matches!(next.expect, Expect::Simple(ExpectedReply::GetMessage)) {
            self.pending_messages_waiting = false;
        }
        self.in_flight_writes.insert(wid);
        self.active_local = Some(next);
        effects.push(LinkEffect::SendFrame {
            write_id: wid,
            bytes,
        });
    }

    fn queue_cancel_write(&mut self, write_id: Option<WriteId>) {
        if let Some(wid) = write_id
            && !self.pending_cancel_writes.contains(&wid)
        {
            self.pending_cancel_writes.push(wid);
        }
    }

    fn finish_local(
        &mut self,
        outcome: Result<CommandOutput, SessionError>,
        clock: EngineClock,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
        let now = clock.monotonic;
        let Some(s) = self.active_local.take() else {
            return;
        };
        if matches!(outcome, Err(SessionError::Timeout)) {
            self.queue_cancel_write(s.pending_write);
        }
        match (&outcome, s.rtc_effect) {
            (Ok(CommandOutput::Packet(InboundPacket::CurrentTime(secs))), _) => {
                self.companion_rtc.observe_rtc(*secs, now);
            }
            (Ok(CommandOutput::Unit), LocalRtcEffect::SetTime(secs)) => {
                self.companion_rtc.observe_rtc(secs, now);
            }
            _ => {}
        }
        let was_get_message = matches!(s.expect, Expect::Simple(ExpectedReply::GetMessage));
        let is_internal = matches!(s.owner, SlotOwner::Internal);
        match s.owner {
            SlotOwner::Caller(owner) => push_fin(effects, owner, outcome.clone()),
            SlotOwner::Internal | SlotOwner::Detached => {}
        }
        self.promote_local(now, effects);
        if self.auto_fetch
            && self.connected
            && !self.has_get_message()
            && (matches!(&outcome, Ok(CommandOutput::Packet(p)) if is_msg(p))
                || (was_get_message && std::mem::take(&mut self.pending_messages_waiting)))
        {
            self.push_internal(
                Expect::Simple(ExpectedReply::GetMessage),
                get_message_frame(),
                ScopeRequirement::Unchanged,
                now,
                effects,
            );
        }
        if is_internal {
            self.on_internal_finished(s.handle, outcome, clock, effects);
        }
    }

    fn cancel_local(&mut self, handle: CommandHandle) {
        if let Some(pos) = self.local_queue.iter().position(|q| q.handle == handle) {
            let _ = self.local_queue.remove(pos);
        } else if let Some(s) = self.active_local.as_mut().filter(|s| s.handle == handle) {
            if matches!(s.owner, SlotOwner::Detached) {
                return;
            }
            if let Expect::ApplyFloodScopeThenSend { next_frame, .. } = &mut s.expect {
                next_frame.zeroize();
                next_frame.clear();
            }
            s.owner = SlotOwner::Detached;
            let pending = s.pending_write;
            self.queue_cancel_write(pending);
        }
    }

    fn start_mesh(
        &mut self,
        entry: MeshEntry<T>,
        clock: EngineClock,
        effects: &mut Vec<LinkEffect<T>>,
    ) -> Result<(), SessionError> {
        if matches!(
            entry.route_repair,
            RouteRepairPolicy::FloodOverride | RouteRepairPolicy::ZeroHopDirect
        ) && let Some(pk) = command_public_key(&entry.cmd)
        {
            self.active_mesh = Some(entry);
            self.start_mesh_lookup(pk, false, clock, effects);
            return Ok(());
        }
        let mut cmd = entry.cmd.clone();
        let (frame, _) = self.encode_outbound_command(&mut cmd, None, entry.contact_type, clock)?;
        let sh = self.push_internal(
            Expect::Simple(ExpectedReply::Response(ResponseCode::MessageSent)),
            Zeroizing::new(frame),
            ScopeRequirement::ResetToBaseline,
            clock.monotonic,
            effects,
        );
        self.active_mesh = Some(MeshEntry {
            slot_handle: Some(sh),
            ..entry
        });
        Ok(())
    }

    fn promote_mesh(&mut self, clock: EngineClock, effects: &mut Vec<LinkEffect<T>>) {
        while self.active_mesh.is_none() {
            let Some(next) = self.mesh_queue.pop_front() else {
                break;
            };
            let owner = next.owner;
            if let Err(err) = self.start_mesh(next, clock, effects) {
                push_fin(effects, owner, Err(err));
            }
        }
    }

    fn finish_mesh(
        &mut self,
        outcome: Result<CommandOutput, SessionError>,
        clock: EngineClock,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
        let Some(job) = self.active_mesh.take() else {
            return;
        };
        if let Some(sh) = job.slot_handle
            && matches!(
                job.repair,
                MeshRepairPhase::Initial
                    | MeshRepairPhase::FloodAttempt { .. }
                    | MeshRepairPhase::ZeroHopAttempt { .. }
            )
        {
            self.cancel_local(sh);
        }
        push_fin(effects, job.owner, outcome);
        self.promote_local(clock.monotonic, effects);
        self.promote_mesh(clock, effects);
    }
}

#[cfg(test)]
#[path = "radio_link_tests.rs"]
mod tests;
