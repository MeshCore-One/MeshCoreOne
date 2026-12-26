use std::collections::{BTreeMap, BTreeSet, VecDeque};

use crate::link_types::{MeshRequestPriority, SessionError, WriteError, WriteId};
use crate::remote_timeout::{
    FAILED_REPAIR_WINDOW_MS, REQUEST_DIRECT_FLOOR_MS, REQUEST_FLOOD_FLOOR_MS, login_timeout_ms,
    mesh_retransmit_wait_ms,
};
use crate::types::RADIO_ERASE_REBOOT_GRACE_MS;
use mc1_codecs::MonotonicMillis;
use meshcore::{
    Command, CommandCode, ContactType, ErrorCode, ExpectedReply, FLOOD_PATH_LEN_SENTINEL,
    FloodScopeKey, InboundPacket, LocalReplyMatch, LoginInfo, MAX_FRAME_PAYLOAD_LEN, MeshContact,
    NeighboursResponse, OwnerInfoResponse, ResponseCode, SelfInfo, StatusResponse,
    TelemetryResponse, cli_wire_prefix, encode_command, match_local_reply, parse_neighbours,
    parse_owner_info, parse_packet, parse_regions, parse_status_body,
};
use zeroize::Zeroizing;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum RouteRepairPolicy {
    #[default]
    None,
    FallbackOnTimeout,
    FloodOverride {
        require_direct: bool,
    },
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
    ThenSend {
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
    Rollback,
    Detached,
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct LocalEntry<T> {
    handle: CommandHandle,
    owner: SlotOwner<T>,
    frame: Zeroizing<Vec<u8>>,
    expect: Expect,
    scope: ScopeRequirement,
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
        timeout_ms: u64,
    ) -> Self {
        Self {
            handle,
            owner,
            frame,
            expect,
            scope,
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
        require_direct: bool,
    },
    Resetting {
        saved: Box<MeshContact>,
        after_direct_timeout: bool,
    },
    FloodAttempt {
        saved: Box<MeshContact>,
        saw_path_update: bool,
    },
    RollingBack {
        outcome: Result<CommandOutput, SessionError>,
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
    slot_handle: Option<CommandHandle>,
    deadline: Option<MonotonicMillis>,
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

// Companion matches pending_login and pending_status solely by 4-byte pubkey prefix with no tag check.
fn has_same_peer_prefix_hazard<T>(
    active: &MeshEntry<T>,
    incoming: &Command,
    after_hand_off: bool,
) -> bool {
    after_hand_off
        && matches!(
            incoming,
            Command::SendLogin { .. } | Command::RequestStatus { .. }
        )
        && command_prefix4(&active.cmd) == command_prefix4(incoming)
}

fn mesh_command_wait_ms(cmd: &Command, route: u8, suggested_timeout_ms: u32, min_ms: u64) -> u64 {
    if matches!(cmd, Command::SendLogin { .. }) {
        login_timeout_ms(route, suggested_timeout_ms, 0).max(min_ms)
    } else {
        let floor = if route == 1 {
            REQUEST_FLOOD_FLOOR_MS
        } else {
            REQUEST_DIRECT_FLOOR_MS
        };
        mesh_retransmit_wait_ms(floor.max(min_ms), suggested_timeout_ms)
    }
}

fn mesh_max_sends(cmd: &Command, priority: MeshRequestPriority, last_send_was_flood: bool) -> u8 {
    if last_send_was_flood
        || priority == MeshRequestPriority::Background
        || matches!(
            cmd,
            Command::RequestRegions { .. } | Command::DiscoverPath { .. }
        )
    {
        1
    } else {
        MESH_MAX_SENDS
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
                MeshRepairPhase::Initial | MeshRepairPhase::FloodAttempt { .. }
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
        self.deadline = Some(plus(now, wait));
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

#[derive(Debug, Clone)]
pub(crate) struct RadioLink<T: Copy> {
    config: RadioLinkConfig,
    connected: bool,
    // None = unconfirmed on connect or after scope-write timeout; Some(scope) = confirmed by OK.
    active_flood_scope: Option<Option<FloodScopeKey>>,
    auto_fetch: bool,
    pending_messages_waiting: bool,
    self_info: Option<SelfInfo>,
    cli_tag: u8,
    active_local: Option<LocalEntry<T>>,
    local_queue: VecDeque<LocalEntry<T>>,
    active_mesh: Option<MeshEntry<T>>,
    mesh_queue: VecDeque<MeshEntry<T>>,
    failed_repair_deadlines: BTreeMap<[u8; 32], MonotonicMillis>,
    in_flight_writes: BTreeSet<WriteId>,
    pending_cancel_writes: Vec<WriteId>,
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
            active_flood_scope: None,
            auto_fetch: false,
            pending_messages_waiting: false,
            self_info: None,
            cli_tag: 0,
            active_local: None,
            local_queue: VecDeque::new(),
            active_mesh: None,
            mesh_queue: VecDeque::new(),
            failed_repair_deadlines: BTreeMap::new(),
            in_flight_writes: BTreeSet::new(),
            pending_cancel_writes: Vec::new(),
            next_handle: 0,
            next_write_id: 0,
        }
    }

    pub fn on_transport_connected(&mut self) {
        self.connected = true;
        self.active_flood_scope = None;
        self.pending_messages_waiting = false;
        self.cli_tag = 0;
    }

    pub(crate) fn confirm_baseline_flood_scope(&mut self) {
        self.active_flood_scope = Some(None);
    }

    fn clear_session_queues(&mut self) {
        self.auto_fetch = false;
        self.pending_messages_waiting = false;
        self.active_local = None;
        self.local_queue.clear();
        self.active_mesh = None;
        self.mesh_queue.clear();
    }

    // Companion firmware retains send_scope / send_unscoped in RAM across CMD_IMPORT_PRIVATE_KEY + CMD_APP_START.
    pub fn reset_for_switchover(&mut self, new_info: SelfInfo) {
        self.connected = true;
        self.clear_session_queues();
        self.self_info = Some(new_info);
        self.cli_tag = 0;
        self.in_flight_writes.clear();
    }

    pub fn on_transport_disconnected(&mut self) -> Vec<WriteId> {
        self.connected = false;
        self.active_flood_scope = None;
        self.clear_session_queues();
        let mut cancels = std::mem::take(&mut self.pending_cancel_writes);
        for wid in std::mem::take(&mut self.in_flight_writes) {
            if !cancels.contains(&wid) {
                cancels.push(wid);
            }
        }
        cancels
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

    pub fn record_failed_repair(&mut self, public_key: [u8; 32], now: MonotonicMillis) {
        self.failed_repair_deadlines
            .insert(public_key, plus(now, FAILED_REPAIR_WINDOW_MS));
    }

    pub fn has_active_failed_repair(&mut self, public_key: [u8; 32], now: MonotonicMillis) -> bool {
        if self
            .failed_repair_deadlines
            .get(&public_key)
            .is_some_and(|d| d.0 > now.0)
        {
            return true;
        }
        self.failed_repair_deadlines.remove(&public_key);
        false
    }

    fn is_mesh_slot_active_local(&self, job: &MeshEntry<T>) -> bool {
        matches!(
            job.repair,
            MeshRepairPhase::Initial | MeshRepairPhase::FloodAttempt { .. }
        ) && job
            .slot_handle
            .is_some_and(|sh| self.active_local.as_ref().is_some_and(|s| s.handle == sh))
    }

    fn is_mesh_handed_off(&self, job: &MeshEntry<T>) -> bool {
        matches!(
            job.repair,
            MeshRepairPhase::Initial | MeshRepairPhase::FloodAttempt { .. }
        ) && (!job.sent_tags.is_empty()
            || job.slot_handle.is_some_and(|sh| {
                self.active_local
                    .as_ref()
                    .is_some_and(|s| s.handle == sh && s.pending_write.is_none())
            }))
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
        now: MonotonicMillis,
    ) -> Vec<LinkEffect<T>> {
        self.handles_matching(pred)
            .into_iter()
            .flat_map(|h| self.cancel(h, now))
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
        now: MonotonicMillis,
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
                now,
            );
        }
        let handle = CommandHandle(next_id(&mut self.next_handle));
        let entry = self.plan_local(handle, SlotOwner::Caller(owner), cmd, flood_scope)?;
        let mut effects = Vec::new();
        self.push_local(entry, now, &mut effects);
        Ok((handle, effects))
    }

    pub fn enqueue_raw_cli(
        &mut self,
        owner: T,
        command: &str,
        now: MonotonicMillis,
    ) -> Result<(CommandHandle, Vec<LinkEffect<T>>), SessionError> {
        self.enqueue_raw_cli_inner(owner, command, None, now)
    }

    pub fn enqueue_poweroff_cli(
        &mut self,
        owner: T,
        now: MonotonicMillis,
    ) -> Result<(CommandHandle, Vec<LinkEffect<T>>), SessionError> {
        self.enqueue_raw_cli_inner(owner, "poweroff", Some(ExpectedReply::Reboot), now)
    }

    fn enqueue_raw_cli_inner(
        &mut self,
        owner: T,
        command: &str,
        reply_override: Option<ExpectedReply>,
        now: MonotonicMillis,
    ) -> Result<(CommandHandle, Vec<LinkEffect<T>>), SessionError> {
        if !self.connected {
            return Err(SessionError::NotConnected);
        }
        let b = command.as_bytes();
        if !(2..=MAX_FRAME_PAYLOAD_LEN - 1).contains(&b.len()) {
            return Err(SessionError::InvalidParameter);
        }
        let handle = CommandHandle(next_id(&mut self.next_handle));
        let mut frame = Zeroizing::new(Vec::with_capacity(1 + b.len()));
        frame.push(CommandCode::RunCliCommand.as_byte());
        frame.extend_from_slice(b);
        let reply = ExpectedReply::Cli {
            prefix: cli_wire_prefix(command),
        };
        let mut effects = Vec::new();
        self.push_local(
            LocalEntry::new(
                handle,
                SlotOwner::Caller(owner),
                Expect::Simple(reply_override.unwrap_or(reply)),
                frame,
                ScopeRequirement::Unchanged,
                self.config.default_timeout_ms,
            ),
            now,
            &mut effects,
        );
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
        now: MonotonicMillis,
    ) -> Result<(CommandHandle, Vec<LinkEffect<T>>), SessionError> {
        if !self.connected {
            return Err(SessionError::NotConnected);
        }
        if !is_mesh_command(&cmd) {
            return Err(SessionError::InvalidParameter);
        }
        let (frame, _) = encode_command(&cmd).map_err(SessionError::Wire)?;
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
            slot_handle: None,
            deadline: None,
        };
        if self.active_mesh.is_none() {
            self.start_mesh(entry, Some(frame), now, &mut effects)?;
        } else if priority == MeshRequestPriority::Interactive
            && self
                .active_mesh
                .as_ref()
                .is_some_and(|a| a.priority == MeshRequestPriority::Background)
        {
            let decision = self.active_mesh.as_ref().map(|active| {
                let after_hand_off = self.is_mesh_handed_off(active);
                let may_be_in_flight = after_hand_off || self.is_mesh_slot_active_local(active);
                let defer = has_same_peer_prefix_hazard(active, &entry.cmd, may_be_in_flight)
                    || matches!(active.repair, MeshRepairPhase::RollingBack { .. });
                (after_hand_off, defer)
            });
            if let Some((after_hand_off, defer)) = decision {
                if defer {
                    if let Some(active) = self.active_mesh.as_mut() {
                        active.sends = MESH_MAX_SENDS;
                    }
                    self.queue_mesh_entry(entry);
                } else if let Some(preempted) = self.active_mesh.take() {
                    let preempted_owner = preempted.owner;
                    self.cleanup_aborted_mesh(preempted, now, &mut effects);
                    let _ = self.start_mesh(entry, Some(frame), now, &mut effects);
                    push_fin(
                        &mut effects,
                        preempted_owner,
                        Err(SessionError::Preempted { after_hand_off }),
                    );
                }
            }
        } else {
            self.queue_mesh_entry(entry);
        }
        Ok((handle, effects))
    }

    pub fn cancel(&mut self, handle: CommandHandle, now: MonotonicMillis) -> Vec<LinkEffect<T>> {
        let mut effects = Vec::new();
        if let Some(pos) = self.mesh_queue.iter().position(|e| e.handle == handle) {
            self.mesh_queue.remove(pos);
        } else if let Some(job) = self.active_mesh.take_if(|j| j.handle == handle) {
            self.cleanup_aborted_mesh(job, now, &mut effects);
            self.promote_local(now, &mut effects);
            self.promote_mesh(now, &mut effects);
        } else {
            self.cancel_local(handle);
        }
        effects
    }

    pub fn handle_write_completed(
        &mut self,
        write_id: WriteId,
        result: Result<(), WriteError>,
        now: MonotonicMillis,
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
                        self.active_flood_scope = None;
                        s.deadline = Some(plus(now, RADIO_ERASE_REBOOT_GRACE_MS));
                    }
                }
                Err(e) => {
                    finish_outcome = Some(Err(SessionError::WriteFailed(e)));
                }
            }
        }
        if let Some(outcome) = finish_outcome {
            self.finish_local(outcome, now, &mut effects);
        }
        effects
    }

    pub fn handle_inbound_frame(&mut self, raw: &[u8], now: MonotonicMillis) -> Vec<LinkEffect<T>> {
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
        if !self.match_local(&pkt, now, &mut effects)
            && let Some(out) = self
                .active_mesh
                .as_ref()
                .filter(|j| j.accepts_mesh_inbound())
                .and_then(|j| j.match_inbound(&pkt))
        {
            self.on_mesh_inbound_matched(out, now, &mut effects);
        }
        if matches!(pkt, InboundPacket::MessagesWaiting) {
            if self.auto_fetch && !self.has_get_message() {
                self.push_internal(
                    Expect::Simple(ExpectedReply::GetMessage),
                    get_message_frame(),
                    ScopeRequirement::Unchanged,
                    now,
                    &mut effects,
                );
            } else {
                self.pending_messages_waiting = true;
            }
        }
        effects
    }

    pub fn handle_deadline_elapsed(&mut self, elapsed: MonotonicMillis) -> Vec<LinkEffect<T>> {
        let mut effects = Vec::new();
        if self.local_deadline().is_some_and(|d| elapsed.0 >= d.0) {
            let reboot_grace_elapsed = self.active_local.as_ref().is_some_and(|s| {
                s.pending_write.is_none()
                    && matches!(s.expect, Expect::Simple(ExpectedReply::Reboot))
            });
            if !reboot_grace_elapsed
                && self.active_local.as_ref().is_some_and(|s| {
                    matches!(s.expect, Expect::SetScope(_) | Expect::ThenSend { .. })
                })
            {
                self.active_flood_scope = None;
            }
            let outcome = if reboot_grace_elapsed {
                Ok(CommandOutput::Unit)
            } else {
                Err(SessionError::Timeout)
            };
            self.finish_local(outcome, elapsed, &mut effects);
        }
        if let Some(job) = self
            .active_mesh
            .as_mut()
            .filter(|j| j.deadline.is_some_and(|d| elapsed.0 >= d.0))
        {
            job.deadline = None;
            let max_sends = mesh_max_sends(&job.cmd, job.priority, job.last_send_was_flood);
            if job.sends < max_sends {
                if let Ok((frame, _)) = encode_command(&job.cmd) {
                    let sh = self.push_internal(
                        Expect::Simple(ExpectedReply::Response(ResponseCode::MessageSent)),
                        Zeroizing::new(frame),
                        ScopeRequirement::ResetToBaseline,
                        elapsed,
                        &mut effects,
                    );
                    if let Some(j) = self.active_mesh.as_mut() {
                        j.slot_handle = Some(sh);
                    }
                } else {
                    self.finish_mesh(Err(SessionError::InvalidParameter), elapsed, &mut effects);
                }
            } else {
                self.on_mesh_timeout(elapsed, &mut effects);
            }
        }
        effects
    }

    fn plan_local(
        &mut self,
        handle: CommandHandle,
        owner: SlotOwner<T>,
        mut cmd: Command,
        flood_scope: Option<FloodScopeKey>,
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
                *command = if cli_wire_prefix(s).is_some() {
                    meshcore::Secret::new(s.to_owned())
                } else {
                    meshcore::Secret::new(format!("{}{s}", self.next_cli_wire_prefix()))
                };
            }
            _ => {}
        }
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
        let (frame, reply) = encode_command(&cmd).map_err(|e| match cmd {
            Command::SetPathHashMode { .. } | Command::RunCli { .. } => {
                SessionError::InvalidParameter
            }
            _ => SessionError::Wire(e),
        })?;
        let expect = Expect::from_command_reply(&cmd, reply);
        Ok(LocalEntry::new(
            handle,
            owner,
            expect,
            Zeroizing::new(frame),
            scope,
            timeout,
        ))
    }

    fn match_local(
        &mut self,
        pkt: &InboundPacket,
        now: MonotonicMillis,
        effects: &mut Vec<LinkEffect<T>>,
    ) -> bool {
        use {CommandOutput as O, Expect as E, InboundPacket as P, LocalReplyMatch as M};
        let self_p6 = self
            .self_info
            .as_ref()
            .and_then(|i| i.public_key.first_chunk::<6>().copied());
        let Some(s) = self.active_local.as_mut() else {
            return false;
        };
        let outcome = match (&mut s.expect, pkt) {
            (E::ThenSend { scope, .. }, P::Disabled) if scope.is_some() => {
                Err(SessionError::FeatureDisabled)
            }
            (E::ThenSend { .. }, P::Error(code))
                if *code != Some(ErrorCode::UnsupportedCommand) =>
            {
                Err(SessionError::DeviceError {
                    code: code.map_or(0, ErrorCode::as_byte),
                })
            }
            (
                E::ThenSend {
                    scope,
                    next_frame,
                    next_reply,
                },
                p,
            ) => {
                match p {
                    P::Ok => {
                        self.active_flood_scope = Some(*scope);
                    }
                    P::Disabled | P::Error(_) => {
                        if scope.is_none() {
                            self.active_flood_scope = Some(None);
                        }
                    }
                    _ => return false,
                }
                if matches!(s.owner, SlotOwner::Detached) {
                    self.finish_local(Err(SessionError::Cancelled), now, effects);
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
                        self.active_flood_scope = Some(*sc);
                        Ok(O::Unit)
                    }
                    M::DeviceError { code } => {
                        if sc.is_none() && code == ErrorCode::UnsupportedCommand.as_byte() {
                            self.active_flood_scope = Some(None);
                        }
                        Err(SessionError::DeviceError { code })
                    }
                    M::FeatureDisabled => {
                        if sc.is_none() {
                            self.active_flood_scope = Some(None);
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
                Some(M::DeviceError { code }) => Err(SessionError::DeviceError { code }),
                Some(M::FeatureDisabled) => Err(SessionError::FeatureDisabled),
                None => return false,
            },
            _ => return false,
        };
        self.finish_local(outcome, now, effects);
        true
    }

    fn on_mesh_timeout(&mut self, now: MonotonicMillis, effects: &mut Vec<LinkEffect<T>>) {
        let Some(job) = self.active_mesh.as_mut() else {
            return;
        };
        let pk = command_public_key(&job.cmd);
        match job.repair {
            MeshRepairPhase::Initial => {
                let can_repair = job.route_repair == RouteRepairPolicy::FallbackOnTimeout
                    && !job.last_send_was_flood
                    && pk.is_some();
                if can_repair
                    && let Some(pk) = pk
                    && !self.has_active_failed_repair(pk, now)
                {
                    self.start_mesh_lookup(pk, true, true, now, effects);
                    return;
                }
                self.finish_mesh(Err(SessionError::Timeout), now, effects);
            }
            MeshRepairPhase::FloodAttempt { .. } => {
                if let Some(pk) = pk {
                    self.record_failed_repair(pk, now);
                }
                self.start_mesh_rollback(Err(SessionError::Timeout), now, effects);
            }
            _ => self.finish_mesh(Err(SessionError::Timeout), now, effects),
        }
    }

    fn on_mesh_inbound_matched(
        &mut self,
        outcome: Result<CommandOutput, SessionError>,
        now: MonotonicMillis,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
        if let Some(job) = self.active_mesh.as_ref()
            && let MeshRepairPhase::FloodAttempt {
                saved,
                saw_path_update,
            } = &job.repair
        {
            let should_rollback = match &outcome {
                Ok(CommandOutput::Login(None)) => !*saw_path_update,
                Err(_) => true,
                Ok(_) => false,
            };
            if should_rollback {
                self.start_mesh_rollback(outcome, now, effects);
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
        self.finish_mesh(outcome, now, effects);
    }

    fn push_internal_cmd(
        &mut self,
        cmd: &Command,
        scope: ScopeRequirement,
        now: MonotonicMillis,
        effects: &mut Vec<LinkEffect<T>>,
    ) -> Result<CommandHandle, SessionError> {
        let (frame, reply) = encode_command(cmd).map_err(SessionError::Wire)?;
        Ok(self.push_internal(
            Expect::Simple(reply),
            Zeroizing::new(frame),
            scope,
            now,
            effects,
        ))
    }

    fn start_mesh_lookup(
        &mut self,
        public_key: [u8; 32],
        after_direct_timeout: bool,
        require_direct: bool,
        now: MonotonicMillis,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
        let Ok(sh) = self.push_internal_cmd(
            &Command::GetContactByKey { public_key },
            ScopeRequirement::Unchanged,
            now,
            effects,
        ) else {
            self.finish_mesh(Err(SessionError::Timeout), now, effects);
            return;
        };
        if let Some(job) = self.active_mesh.as_mut() {
            job.repair = MeshRepairPhase::Lookup {
                after_direct_timeout,
                require_direct,
            };
            job.slot_handle = Some(sh);
            job.deadline = None;
        }
    }

    fn start_mesh_rollback(
        &mut self,
        outcome: Result<CommandOutput, SessionError>,
        now: MonotonicMillis,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
        let Some(job) = self.active_mesh.as_mut() else {
            return;
        };
        let MeshRepairPhase::FloodAttempt { saved, .. } =
            std::mem::replace(&mut job.repair, MeshRepairPhase::Initial)
        else {
            self.finish_mesh(outcome, now, effects);
            return;
        };
        let Ok(sh) = self.push_internal_cmd(
            &Command::UpdateContact(*saved),
            ScopeRequirement::Unchanged,
            now,
            effects,
        ) else {
            self.finish_mesh(outcome, now, effects);
            return;
        };
        if let Some(job) = self.active_mesh.as_mut() {
            job.repair = MeshRepairPhase::RollingBack { outcome };
            job.slot_handle = Some(sh);
            job.deadline = None;
        }
    }

    fn push_rollback(
        &mut self,
        saved: MeshContact,
        now: MonotonicMillis,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
        let Ok((frame, reply)) = encode_command(&Command::UpdateContact(saved)) else {
            return;
        };
        let h = CommandHandle(next_id(&mut self.next_handle));
        self.push_local(
            LocalEntry::new(
                h,
                SlotOwner::Rollback,
                Expect::Simple(reply),
                Zeroizing::new(frame),
                ScopeRequirement::Unchanged,
                self.config.default_timeout_ms,
            ),
            now,
            effects,
        );
    }

    fn reown_slot_as_rollback(&mut self, handle: CommandHandle) {
        if let Some(s) = self.active_local.as_mut().filter(|s| s.handle == handle) {
            s.owner = SlotOwner::Rollback;
        } else if let Some(s) = self.local_queue.iter_mut().find(|s| s.handle == handle) {
            s.owner = SlotOwner::Rollback;
        }
    }

    fn cleanup_aborted_mesh(
        &mut self,
        job: MeshEntry<T>,
        now: MonotonicMillis,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
        match job.repair {
            MeshRepairPhase::Initial | MeshRepairPhase::Lookup { .. } => {
                if let Some(sh) = job.slot_handle {
                    self.cancel_local(sh);
                }
            }
            MeshRepairPhase::Resetting { saved, .. } => {
                let mut reset_was_dispatched = false;
                if let Some(sh) = job.slot_handle {
                    if let Some(pos) = self.local_queue.iter().position(|q| q.handle == sh) {
                        self.local_queue.remove(pos);
                    } else {
                        reset_was_dispatched = true;
                        self.cancel_local(sh);
                    }
                }
                if reset_was_dispatched {
                    self.push_rollback(*saved, now, effects);
                }
            }
            MeshRepairPhase::FloodAttempt { saved, .. } => {
                if let Some(sh) = job.slot_handle {
                    self.cancel_local(sh);
                }
                self.push_rollback(*saved, now, effects);
            }
            MeshRepairPhase::RollingBack { .. } => {
                if let Some(sh) = job.slot_handle {
                    self.reown_slot_as_rollback(sh);
                }
            }
        }
    }

    fn on_internal_finished(
        &mut self,
        handle: CommandHandle,
        outcome: Result<CommandOutput, SessionError>,
        now: MonotonicMillis,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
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
            MeshRepairPhase::Initial => match outcome {
                Ok(CommandOutput::Packet(InboundPacket::MessageSent(info))) => {
                    job.record_sent(info, false, self.config.mesh_retransmit_min_ms, now);
                }
                Err(err) => self.finish_mesh(Err(err), now, effects),
                Ok(_) => {}
            },
            MeshRepairPhase::Lookup {
                after_direct_timeout,
                require_direct,
            } => {
                let saved = match outcome {
                    Ok(CommandOutput::Contact(Some(c)))
                        if c.out_path.encoded_len() != FLOOD_PATH_LEN_SENTINEL =>
                    {
                        Some(c)
                    }
                    _ => None,
                };
                if let Some(saved) = saved {
                    let public_key = saved.public_key;
                    let Ok(sh) = self.push_internal_cmd(
                        &Command::ResetPath { public_key },
                        ScopeRequirement::Unchanged,
                        now,
                        effects,
                    ) else {
                        self.finish_mesh(Err(SessionError::Timeout), now, effects);
                        return;
                    };
                    if let Some(job) = self.active_mesh.as_mut() {
                        job.repair = MeshRepairPhase::Resetting {
                            saved: Box::new(saved),
                            after_direct_timeout,
                        };
                        job.slot_handle = Some(sh);
                    }
                } else if require_direct {
                    self.finish_mesh(Err(SessionError::Timeout), now, effects);
                } else if let Some(cmd) = self.active_mesh.as_ref().map(|j| j.cmd.clone()) {
                    match self.push_internal_cmd(
                        &cmd,
                        ScopeRequirement::ResetToBaseline,
                        now,
                        effects,
                    ) {
                        Ok(sh) => {
                            if let Some(job) = self.active_mesh.as_mut() {
                                job.slot_handle = Some(sh);
                            }
                        }
                        Err(err) => self.finish_mesh(Err(err), now, effects),
                    }
                }
            }
            MeshRepairPhase::Resetting {
                saved,
                after_direct_timeout,
            } => match outcome {
                Ok(_) => {
                    let (owner, cmd) = {
                        let Some(job) = self.active_mesh.as_mut() else {
                            return;
                        };
                        job.sent_tags.clear();
                        job.sends = 0;
                        job.last_send_was_flood = true;
                        job.deadline = None;
                        (job.owner, job.cmd.clone())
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
                        ScopeRequirement::ResetToBaseline,
                        now,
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
                            self.start_mesh_rollback(Err(err), now, effects);
                        }
                    }
                }
                Err(err) => {
                    let out_err = if after_direct_timeout
                        && matches!(
                            err,
                            SessionError::DeviceError { .. } | SessionError::Timeout
                        ) {
                        SessionError::Timeout
                    } else {
                        err
                    };
                    self.finish_mesh(Err(out_err), now, effects);
                }
            },
            MeshRepairPhase::FloodAttempt {
                saved,
                saw_path_update,
            } => {
                job.repair = MeshRepairPhase::FloodAttempt {
                    saved,
                    saw_path_update,
                };
                match outcome {
                    Ok(CommandOutput::Packet(InboundPacket::MessageSent(info))) => {
                        job.record_sent(info, true, self.config.mesh_retransmit_min_ms, now);
                    }
                    Err(err) => self.start_mesh_rollback(Err(err), now, effects),
                    Ok(_) => {}
                }
            }
            MeshRepairPhase::RollingBack {
                outcome: final_outcome,
            } => {
                self.finish_mesh(final_outcome, now, effects);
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
            ScopeRequirement::Ensure(target) if self.active_flood_scope != Some(target) => {
                Some(target)
            }
            ScopeRequirement::Ensure(_) => None,
            ScopeRequirement::ResetToBaseline if self.active_flood_scope != Some(None) => {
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
            next.expect = Expect::ThenSend {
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
        now: MonotonicMillis,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
        let Some(s) = self.active_local.take() else {
            return;
        };
        if matches!(outcome, Err(SessionError::Timeout)) {
            self.queue_cancel_write(s.pending_write);
        }
        let was_get_message = matches!(s.expect, Expect::Simple(ExpectedReply::GetMessage));
        let is_internal = matches!(s.owner, SlotOwner::Internal);
        match s.owner {
            SlotOwner::Caller(owner) => push_fin(effects, owner, outcome.clone()),
            SlotOwner::Internal | SlotOwner::Rollback | SlotOwner::Detached => {}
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
            self.on_internal_finished(s.handle, outcome, now, effects);
        }
    }

    fn cancel_local(&mut self, handle: CommandHandle) {
        if let Some(pos) = self.local_queue.iter().position(|q| q.handle == handle) {
            let _ = self.local_queue.remove(pos);
        } else if let Some(s) = self.active_local.as_mut().filter(|s| s.handle == handle) {
            if matches!(s.owner, SlotOwner::Detached) {
                return;
            }
            s.owner = SlotOwner::Detached;
            let pending = s.pending_write;
            self.queue_cancel_write(pending);
        }
    }

    fn start_mesh(
        &mut self,
        entry: MeshEntry<T>,
        frame: Option<Vec<u8>>,
        now: MonotonicMillis,
        effects: &mut Vec<LinkEffect<T>>,
    ) -> Result<(), SessionError> {
        if let RouteRepairPolicy::FloodOverride { require_direct } = entry.route_repair
            && let Some(pk) = command_public_key(&entry.cmd)
        {
            if require_direct && self.has_active_failed_repair(pk, now) {
                push_fin(effects, entry.owner, Err(SessionError::Timeout));
                return Ok(());
            }
            self.active_mesh = Some(entry);
            self.start_mesh_lookup(pk, false, require_direct, now, effects);
            return Ok(());
        }
        let frame = match frame {
            Some(f) => f,
            None => encode_command(&entry.cmd).map_err(SessionError::Wire)?.0,
        };
        let sh = self.push_internal(
            Expect::Simple(ExpectedReply::Response(ResponseCode::MessageSent)),
            Zeroizing::new(frame),
            ScopeRequirement::ResetToBaseline,
            now,
            effects,
        );
        self.active_mesh = Some(MeshEntry {
            slot_handle: Some(sh),
            ..entry
        });
        Ok(())
    }

    fn promote_mesh(&mut self, now: MonotonicMillis, effects: &mut Vec<LinkEffect<T>>) {
        while self.active_mesh.is_none() {
            let Some(next) = self.mesh_queue.pop_front() else {
                break;
            };
            let owner = next.owner;
            if let Err(err) = self.start_mesh(next, None, now, effects) {
                push_fin(effects, owner, Err(err));
            }
        }
    }

    fn finish_mesh(
        &mut self,
        outcome: Result<CommandOutput, SessionError>,
        now: MonotonicMillis,
        effects: &mut Vec<LinkEffect<T>>,
    ) {
        let Some(job) = self.active_mesh.take() else {
            return;
        };
        if let Some(sh) = job.slot_handle
            && matches!(
                job.repair,
                MeshRepairPhase::Initial | MeshRepairPhase::FloodAttempt { .. }
            )
        {
            self.cancel_local(sh);
        }
        push_fin(effects, job.owner, outcome);
        self.promote_local(now, effects);
        self.promote_mesh(now, effects);
    }
}

#[cfg(test)]
#[path = "radio_link_tests.rs"]
mod tests;

#[cfg(test)]
mod raw_cli_tests {
    use super::*;

    #[test]
    fn enqueue_raw_cli_preserves_embedded_nul_bytes_and_enforces_length_bounds() {
        let mut link = RadioLink::<u32>::default();
        link.on_transport_connected();
        let now = MonotonicMillis(1_000);

        assert_eq!(
            link.enqueue_raw_cli(1, "x", now),
            Err(SessionError::InvalidParameter)
        );
        let too_long = "a".repeat(MAX_FRAME_PAYLOAD_LEN);
        assert_eq!(
            link.enqueue_raw_cli(2, &too_long, now),
            Err(SessionError::InvalidParameter)
        );

        let raw = "  n0|set wifi.ssid raw-network\0ignored";
        let (_handle, effects) = link
            .enqueue_raw_cli(3, raw, now)
            .expect("raw CLI should accept embedded NUL bytes within frame bounds");
        let Some(LinkEffect::SendFrame { write_id, bytes }) = effects.first() else {
            panic!("expected SendFrame effect");
        };
        let mut expected = vec![CommandCode::RunCliCommand.as_byte()];
        expected.extend_from_slice(raw.as_bytes());
        assert_eq!(bytes.as_slice(), expected.as_slice());

        assert!(
            link.handle_write_completed(*write_id, Ok(()), now)
                .is_empty()
        );
        let mut stray = vec![ResponseCode::CliReply.as_byte()];
        stray.extend_from_slice(b"zz|NOPE");
        assert!(
            link.handle_inbound_frame(&stray, MonotonicMillis(1_005))
                .is_empty()
        );

        let mut reply = vec![ResponseCode::CliReply.as_byte()];
        reply.extend_from_slice(b"n0|OK");
        let done = link.handle_inbound_frame(&reply, MonotonicMillis(1_010));
        assert_eq!(
            done,
            vec![LinkEffect::CommandFinished {
                owner: 3,
                outcome: Ok(CommandOutput::CliReply("OK".into())),
            }]
        );
    }
}
