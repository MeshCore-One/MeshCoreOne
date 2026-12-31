use crate::contact_mutations::{ContactMutationOp, emit_cm_done};
use crate::engine::AppEngine;
use crate::error::{AppEngineError, AppRes, CmdOut, Cx, Fx, Lq, OpError};
use crate::link_dispatch::CommandTag;
use crate::link_types::{SessionError, WriteError};
use crate::node_config::NodeConfigOpsState;
use crate::radio_cli::{RadioCliKey, is_secret_cli_command};
use crate::radio_link::{CommandHandle, CommandOutput};
use crate::radio_presets::{
    RADIO_PRESETS, REPEAT_RADIO_PRESETS, is_valid_repeat_frequency_with_ranges,
    reconcile_catalog_preset_id_with_path_hash_mode,
};
use crate::radio_timezone::tz_cmd;
use crate::radio_wifi::{
    RadioWiFiCredentials, RadioWiFiStatus, WIFI_DISABLED_VALUE, WIFI_ENABLED_VALUE, WifiOp,
};
use crate::region_discovery::{RegionDiscoveryOutcome, RegionDiscoveryState};
use crate::secret_store::RemoteOpId;
use crate::types::{
    DirtyScopes, EngineClock, EngineEffect, OtherParamsIntent, SecretString, TraceExecutionMode,
    TraceExecutionOutput,
};
use mc1_codecs::{ChannelSlotIndex, MonotonicMillis, PublicKey, RadioId};
use mc1_store::backup::dto::DeviceDto;
use mc1_store::channel_slots::{ChannelBatchSyncPlan, diff_channel_slots};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::{log_redaction, mc1_log};
use meshcore::lpp::{LppDataPoint, decode_lpp};
use meshcore::{
    AutoAddConfig, BatteryInfo, ChannelInfo, Command, DeviceCapabilities, ErrorCode, InboundPacket,
    MeshContact, MessageSentInfo, OtherParamsConfig, RadioStats, RoutingHashWidth, Secret,
    SelfInfo, StatsType, TelemetryResponse, TraceHashWidth, protocol_limits, utf8_prefix,
};
use std::collections::{BTreeMap, VecDeque};
use tracing::Level;

enum RunCliReplyDecision {
    RefreshSelfInfo(String),
    Done(SettingsOutput),
}

fn decode_gps_state_reply(out: CmdOut) -> Result<DeviceGpsState, OpError> {
    match out {
        Err(SessionError::DeviceError { code })
            if code == ErrorCode::UnsupportedCommand.as_byte() =>
        {
            Ok(DeviceGpsState {
                is_supported: false,
                is_enabled: false,
            })
        }
        other => expect_packet(other, |p| match p {
            InboundPacket::CustomVars(v) => Some(v),
            _ => None,
        })
        .map(|v| DeviceGpsState::from_custom_vars(&v)),
    }
}

fn classify_run_cli_reply(
    out: CmdOut,
    refresh_self_info: bool,
) -> Result<RunCliReplyDecision, OpError> {
    let reply = match out {
        Ok(CommandOutput::CliReply(r)) => r,
        Ok(CommandOutput::Unit) => String::new(),
        Ok(_) => return Err(OpError::InvalidResponse),
        Err(e) => return Err(OpError::from_session_error(e)),
    };
    let rejected = matches!(
        meshcore::CliResponse::parse(&reply, None),
        meshcore::CliResponse::Error(_) | meshcore::CliResponse::UnknownCommand(_)
    );
    if refresh_self_info && !rejected {
        Ok(RunCliReplyDecision::RefreshSelfInfo(reply))
    } else {
        Ok(RunCliReplyDecision::Done(SettingsOutput::CliReply(reply)))
    }
}

fn classify_power_off_reply(out: CmdOut) -> Result<SettingsOutput, OpError> {
    match out {
        Ok(CommandOutput::Unit) => Ok(SettingsOutput::Unit),
        Ok(CommandOutput::CliReply(_)) => Err(OpError::PowerOffUnsupported),
        Ok(_) => Err(OpError::InvalidResponse),
        Err(e) => Err(OpError::from_session_error(e)),
    }
}

pub const LATITUDE_MIN_DEG: f64 = -90.0;
pub const LATITUDE_MAX_DEG: f64 = 90.0;
pub const LONGITUDE_MIN_DEG: f64 = -180.0;
pub const LONGITUDE_MAX_DEG: f64 = 180.0;
pub const COORDINATE_SCALE_E6: f64 = 1_000_000.0;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct DeviceGpsState {
    pub is_supported: bool,
    pub is_enabled: bool,
}

impl DeviceGpsState {
    pub fn from_custom_vars(vars: &BTreeMap<String, String>) -> Self {
        match vars.get("gps") {
            Some(value) => Self {
                is_supported: true,
                is_enabled: value.trim() == "1",
            },
            None => Self {
                is_supported: false,
                is_enabled: false,
            },
        }
    }
}

pub fn scaled_coordinate_e6(degrees: f64, min_deg: f64, max_deg: f64) -> Option<i32> {
    if !degrees.is_finite() {
        return None;
    }
    let clamped = degrees.clamp(min_deg, max_deg);
    Some((clamped * COORDINATE_SCALE_E6).round() as i32)
}

pub fn scaled_latitude_e6(latitude: f64) -> Option<i32> {
    scaled_coordinate_e6(latitude, LATITUDE_MIN_DEG, LATITUDE_MAX_DEG)
}

pub fn scaled_longitude_e6(longitude: f64) -> Option<i32> {
    scaled_coordinate_e6(longitude, LONGITUDE_MIN_DEG, LONGITUDE_MAX_DEG)
}

pub(crate) const PATH_HASH_MODE_MIN_FW: u8 = 10;
pub(crate) const CLIENT_REPEAT_MIN_FIRMWARE_VERSION: u8 = 9;
pub(crate) const AUTO_ADD_MAX_HOPS_LIMIT: u8 = 64;

#[derive(Debug, Clone, PartialEq)]
pub enum SettingsCommand {
    ReadWiFiStatus,
    ReadWiFiCredentials,
    SaveWiFiCredentials {
        ssid: Option<String>,
        password: Option<SecretString>,
    },
    SetWiFiEnabled {
        enabled: bool,
    },
    ClearWiFi,
    RunRadioCli {
        command: SecretString,
    },
    RebootRadio,
    SetNodeName {
        name: String,
    },
    SetLocation {
        latitude: Option<f64>,
        longitude: Option<f64>,
        disable_gps: bool,
    },
    GetDeviceGpsState,
    SetDeviceGpsEnabled {
        enabled: bool,
    },
    SetRadioParams {
        frequency_khz: u32,
        bandwidth_hz: Option<u32>,
        spreading_factor: Option<u8>,
        coding_rate: Option<u8>,
        client_repeat: Option<bool>,
        applied_radio_preset_id: Option<String>,
        preserve_live_repeat: bool,
    },
    ApplyRadioPreset {
        preset_id: String,
    },
    RefreshDeviceInfo,
    SetTxPower {
        power: i8,
    },
    ApplyOtherParams {
        intent: OtherParamsIntent,
    },
    RepairTelemetryBaseGrants,
    GetAutoAddConfig,
    SetAutoAddConfig {
        config: AutoAddConfig,
    },
    SetPathHashMode {
        width: RoutingHashWidth,
    },
    GetDefaultFloodScope,
    SetDefaultFloodScope {
        name: Option<String>,
    },
    PowerOffRadio,
}

impl SettingsCommand {
    pub fn is_secret(&self) -> bool {
        match self {
            Self::ReadWiFiCredentials => true,
            Self::SaveWiFiCredentials { password, .. } => password.is_some(),
            Self::RunRadioCli { command } => is_secret_cli_command(command.as_str()),
            _ => false,
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub enum SettingsOutput {
    Unit,
    SelfInfo(SelfInfo),
    DeviceGpsState(DeviceGpsState),
    AutoAddConfig(AutoAddConfig),
    PathHashMode(RoutingHashWidth),
    DefaultFloodScope(Option<String>),
    WiFiStatus(RadioWiFiStatus),
    WiFiCredentials(RadioWiFiCredentials),
    CliReply(String),
    TelemetryBaseGrantsRepaired(Vec<UuidBytes>),
}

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
        cleared_slots: std::collections::BTreeSet<ChannelSlotIndex>,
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

#[derive(Debug, Default, Clone)]
pub(crate) struct RadioWritePlan {
    pub(crate) frequency_khz: u32,
    pub(crate) bandwidth_hz: u32,
    pub(crate) spreading_factor: u8,
    pub(crate) coding_rate: u8,
    pub(crate) client_repeat: Option<bool>,
    pub(crate) applied_preset_id: Option<String>,
    pub(crate) preset_path_hash_width: Option<RoutingHashWidth>,
}

pub(crate) enum LaneTask {
    Settings(SettingsCommand),
    Timezone {
        offset_secs: i32,
        quarter_hours: i32,
    },
    FetchAllowedRepeatFreq,
}

impl LaneTask {
    pub(crate) fn is_secret(&self) -> bool {
        matches!(self, Self::Settings(cmd) if cmd.is_secret())
    }
}

pub(crate) enum LaneState {
    CoordReadingGps {
        lat: Option<f64>,
        lon: Option<f64>,
    },
    CoordDisablingGps {
        lat: Option<f64>,
        lon: Option<f64>,
    },
    CoordWriting {
        latitude_e6: i32,
        longitude_e6: i32,
    },
    RadioReadingRepeatFreq(RadioWritePlan),
    RadioWriting(RadioWritePlan),
    RadioWritingPathHash {
        plan: RadioWritePlan,
        width: RoutingHashWidth,
    },
    FetchingAllowedRepeatFreq,
    OtherParams(OtherParamsIntent),
    ReadingGpsState,
    RepairingTelemetryBaseGrants {
        expected_modes: OtherParamsConfig,
        current: (UuidBytes, [u8; 32]),
        remaining: VecDeque<(UuidBytes, [u8; 32])>,
        writing_flags: Option<u8>,
        repaired: Vec<UuidBytes>,
    },
    Wifi(WifiOp),
    Timezone {
        offset_secs: i32,
        quarter_hours: i32,
        writing: bool,
    },
    Single(Box<Command>),
    RunCli {
        is_secret: bool,
        is_reboot: bool,
        refresh_self_info: bool,
    },
    RunCliRefreshingSelfInfo {
        reply: String,
        is_secret: bool,
    },
    PowerOff,
}

impl LaneState {
    pub(crate) fn is_secret(&self) -> bool {
        matches!(self, Self::Wifi(w) if w.is_secret())
            || matches!(
                self,
                Self::RunCli {
                    is_secret: true,
                    ..
                } | Self::RunCliRefreshingSelfInfo {
                    is_secret: true,
                    ..
                }
            )
    }
}

pub(crate) struct ActiveLaneOp {
    pub(crate) op_id: Option<RemoteOpId>,
    pub(crate) state: LaneState,
    pub(crate) handle: CommandHandle,
}

#[derive(Default)]
pub(crate) struct SettingsOpsState {
    pub(crate) auto_synced_offset_secs: Option<i32>,
    pub(crate) allowed_repeat_freq_ranges: Option<Vec<(u32, u32)>>,
    pub(crate) allowed_repeat_freq_queried: bool,
    pub(crate) node_config: NodeConfigOpsState,
    pub(crate) region_discovery: RegionDiscoveryState,
    pub(crate) active: Option<ActiveLaneOp>,
    pub(crate) queue: VecDeque<(Option<RemoteOpId>, LaneTask)>,
    pub(crate) local_ops: BTreeMap<RemoteOpId, (CommandHandle, LocalRadioOp)>,
    pub(crate) pending_traces: BTreeMap<RemoteOpId, PendingTrace>,
}

impl SettingsOpsState {
    pub(crate) fn next_deadline(&self) -> Option<MonotonicMillis> {
        let trace_dl = self
            .pending_traces
            .values()
            .filter_map(|t| match t.stage {
                PendingTraceStage::WaitingReply(dl) => Some(dl),
                PendingTraceStage::Submitting => None,
            })
            .min();
        [self.region_discovery.next_deadline(), trace_dl]
            .into_iter()
            .flatten()
            .min()
    }
}

pub fn truncate_node_name(name: &str) -> String {
    utf8_prefix(name, protocol_limits::MAX_USABLE_NAME_BYTES).to_owned()
}

pub fn truncate_default_flood_scope_name(name: Option<&str>) -> Option<String> {
    let raw = name?;
    if raw.is_empty() || raw.trim() == "*" {
        return None;
    }
    let t = utf8_prefix(raw, protocol_limits::MAX_DEFAULT_FLOOD_SCOPE_NAME_BYTES);
    (!t.is_empty()).then(|| t.to_owned())
}

pub(crate) fn dto_other_params(d: &DeviceDto) -> OtherParamsConfig {
    OtherParamsConfig {
        manual_add_contacts: d.manual_add_contacts,
        telemetry_mode_base: d.telemetry_mode_base,
        telemetry_mode_location: d.telemetry_mode_loc,
        telemetry_mode_environment: d.telemetry_mode_env,
        advertisement_location_policy: d.advert_location_policy,
        multi_acks: d.multi_acks,
    }
}

pub(crate) fn parse_cmd_out<T>(
    out: CmdOut,
    f: impl FnOnce(CommandOutput) -> Option<T>,
) -> Result<T, OpError> {
    match out {
        Ok(o) => f(o).ok_or(OpError::InvalidResponse),
        Err(e) => Err(OpError::from_session_error(e)),
    }
}

fn expect_unit(out: CmdOut) -> Result<(), OpError> {
    parse_cmd_out(out, |o| matches!(o, CommandOutput::Unit).then_some(()))
}

fn expect_packet<T>(out: CmdOut, f: impl FnOnce(InboundPacket) -> Option<T>) -> Result<T, OpError> {
    parse_cmd_out(out, |o| match o {
        CommandOutput::Packet(pkt) => f(pkt),
        _ => None,
    })
}

fn set_gps_cmd(enabled: bool) -> Command {
    Command::SetCustomVar {
        key: String::from("gps"),
        value: Secret::new(String::from(if enabled { "1" } else { "0" })),
    }
}

fn set_radio_cmd(plan: &RadioWritePlan) -> Command {
    Command::SetRadio {
        frequency_khz: plan.frequency_khz,
        bandwidth_hz: plan.bandwidth_hz,
        spreading_factor: plan.spreading_factor,
        coding_rate: plan.coding_rate,
        client_repeat: plan.client_repeat,
    }
}

pub(crate) fn emit_settings_done(
    fx: &mut Fx,
    op_id: RemoteOpId,
    result: Result<SettingsOutput, OpError>,
) {
    fx.push(EngineEffect::Op(
        crate::types::OpCompletion::SettingsOpCompleted { op_id, result },
    ));
}

fn emit_rc_err(fx: &mut Fx, op_id: RemoteOpId, err: OpError) -> AppRes {
    fx.push(EngineEffect::Op(
        crate::types::OpCompletion::RadioCommandCompleted {
            op_id,
            result: Err(err),
        },
    ));
    Ok(())
}

fn map_enqueue_err(err: AppEngineError) -> OpError {
    match err {
        AppEngineError::Session(e) => OpError::from_session_error(e),
        AppEngineError::NotConnected => OpError::NotConnected,
        _ => OpError::InvalidResponse,
    }
}

fn apply_radio_plan_to_dto(
    d: &mut DeviceDto,
    plan: &RadioWritePlan,
    update_repeat: bool,
    path_hash_width: Option<RoutingHashWidth>,
) {
    if update_repeat && let Some(rep) = plan.client_repeat {
        let pre = (rep && !d.client_repeat).then_some((
            d.frequency,
            d.bandwidth,
            d.spreading_factor,
            d.coding_rate,
        ));
        if pre.is_some() || !rep {
            d.pre_repeat_frequency = pre.map(|p| p.0);
            d.pre_repeat_bandwidth = pre.map(|p| p.1);
            d.pre_repeat_spreading_factor = pre.map(|p| p.2);
            d.pre_repeat_coding_rate = pre.map(|p| p.3);
        }
        d.client_repeat = rep;
    }
    if let Some(w) = path_hash_width {
        d.path_hash_mode = w.wire_mode();
    }
    d.applied_radio_preset_id = match &plan.applied_preset_id {
        Some(id) => Some(id.clone()),
        None if plan.preset_path_hash_width.is_some() => None,
        None => reconcile_catalog_preset_id_with_path_hash_mode(
            d.applied_radio_preset_id.as_deref(),
            d.client_repeat,
            plan.frequency_khz,
            plan.bandwidth_hz,
            plan.spreading_factor,
            plan.coding_rate,
            d.path_hash_mode,
        ),
    };
    d.frequency = plan.frequency_khz;
    d.bandwidth = plan.bandwidth_hz;
    d.spreading_factor = plan.spreading_factor;
    d.coding_rate = plan.coding_rate;
}

impl AppEngine {
    fn active_device_identity(&self) -> Option<(RadioId, PublicKey)> {
        let s = self.session()?;
        Some((s.radio_id, s.public_key))
    }

    pub(crate) fn is_settings_lane_ready(&self) -> bool {
        self.session().is_some_and(|s| s.is_ready())
    }

    fn ready_radio_id_and_max_channels(&self) -> Option<(RadioId, u8)> {
        let s = self.session()?;
        s.is_syncing_or_ready()
            .then_some((s.radio_id, s.max_channels))
    }

    pub(crate) fn current_active_device(&self) -> Option<DeviceDto> {
        let (radio_id, pk) = self.active_device_identity()?;
        self.store
            .fetch_device_by_radio_id(radio_id.0)
            .ok()
            .flatten()
            .filter(|d| d.radio_id == radio_id.0 && d.public_key.as_slice() == pk.0.as_slice())
    }

    pub(crate) fn persist_active_device_update(
        &self,
        update: impl FnOnce(DeviceDto) -> DeviceDto,
    ) -> Result<Option<DeviceDto>, AppEngineError> {
        let Some((radio_id, pk)) = self.active_device_identity() else {
            return Ok(None);
        };
        let mut saved = None;
        let _ = self.store.update_connection_device(radio_id.0, |cur| {
            if cur.radio_id != radio_id.0 || cur.public_key.as_slice() != pk.0.as_slice() {
                return None;
            }
            let next = update(cur);
            saved = Some(next.clone());
            Some(next)
        })?;
        Ok(saved)
    }

    fn commit_active_device(&mut self, fx: &mut Fx, update: impl FnOnce(&mut DeviceDto)) -> AppRes {
        let _ = self.persist_active_device_update(|mut d| {
            update(&mut d);
            d
        })?;
        if self.session().is_some() {
            fx.push(EngineEffect::Dirty(
                DirtyScopes::DEVICES | DirtyScopes::SETTINGS,
            ));
        }
        Ok(())
    }

    pub(crate) fn allowed_repeat_freq_ranges(&self) -> Option<&[(u32, u32)]> {
        self.session()
            .and_then(|s| s.settings.allowed_repeat_freq_ranges.as_deref())
    }

    pub(crate) fn resolved_live_client_repeat(&self) -> Option<bool> {
        let s = self.session()?;
        (s.firmware_version >= CLIENT_REPEAT_MIN_FIRMWARE_VERSION).then_some(s.client_repeat)
    }

    pub(crate) fn resolved_live_client_repeat_for_freq(&self, frequency_khz: u32) -> Option<bool> {
        let ranges = self.allowed_repeat_freq_ranges();
        self.resolved_live_client_repeat()
            .map(|live| live && is_valid_repeat_frequency_with_ranges(frequency_khz, ranges))
    }

    pub(crate) fn maybe_query_allowed_repeat_freq(
        &mut self,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let should_query = self.session().is_some_and(|s| {
            s.is_ready()
                && s.firmware_version >= CLIENT_REPEAT_MIN_FIRMWARE_VERSION
                && s.client_repeat
                && !s.settings.allowed_repeat_freq_queried
                && !matches!(
                    s.settings.active.as_ref().map(|o| &o.state),
                    Some(
                        LaneState::FetchingAllowedRepeatFreq | LaneState::RadioReadingRepeatFreq(_)
                    )
                )
                && !s
                    .settings
                    .queue
                    .iter()
                    .any(|(_, t)| matches!(t, LaneTask::FetchAllowedRepeatFreq))
        });
        if !should_query {
            return Ok(());
        }
        if let Some(s) = self.session_mut() {
            s.settings
                .queue
                .push_back((None, LaneTask::FetchAllowedRepeatFreq));
        }
        self.with_sq(clock, fx, |this, cx| this.pump_radio_lane(cx))
    }

    pub(crate) fn cache_allowed_repeat_freq_reply(&mut self, out: CmdOut) {
        let ranges = match out {
            Ok(CommandOutput::Packet(InboundPacket::AllowedRepeatFreq(list))) => Some(
                list.into_iter()
                    .map(|r| (r.lower_freq_khz, r.upper_freq_khz))
                    .collect(),
            ),
            _ => None,
        };
        if let Some(s) = self.session_mut() {
            s.settings.allowed_repeat_freq_queried = true;
            if let Some(ranges) = ranges {
                s.settings.allowed_repeat_freq_ranges = Some(ranges);
            }
        }
    }

    pub(crate) fn commit_node_name(&mut self, name: String, fx: &mut Fx) -> AppRes {
        if let Some(s) = self.session_mut() {
            s.link.update_self_info(|i| i.name = name.clone());
        }
        self.commit_active_device(fx, |d| d.node_name = name)
    }

    pub(crate) fn commit_coordinates(&mut self, lat_e6: i32, lon_e6: i32, fx: &mut Fx) -> AppRes {
        if let Some(s) = self.session_mut() {
            s.link.update_self_info(|i| {
                (i.latitude_e6, i.longitude_e6) = (lat_e6, lon_e6);
            });
        }
        self.commit_active_device(fx, |d| {
            d.latitude = f64::from(lat_e6) / COORDINATE_SCALE_E6;
            d.longitude = f64::from(lon_e6) / COORDINATE_SCALE_E6;
        })
    }

    pub(crate) fn commit_tx_power(&mut self, power: i8, fx: &mut Fx) -> AppRes {
        if let Some(s) = self.session_mut() {
            s.link.update_self_info(|i| i.tx_power = power);
        }
        self.commit_active_device(fx, |d| d.tx_power = power)
    }

    pub(crate) fn commit_other_params(&mut self, intent: OtherParamsIntent, fx: &mut Fx) -> AppRes {
        let intent = intent.normalized();
        if let Some(s) = self.session_mut() {
            s.link
                .update_self_info(|i| i.other_params = intent.apply_to(i.other_params));
        }
        self.commit_active_device(fx, |d| {
            let next = intent.apply_to(dto_other_params(d));
            d.manual_add_contacts = next.manual_add_contacts;
            d.telemetry_mode_base = next.telemetry_mode_base;
            d.telemetry_mode_loc = next.telemetry_mode_location;
            d.telemetry_mode_env = next.telemetry_mode_environment;
            d.advert_location_policy = next.advertisement_location_policy;
            d.multi_acks = next.multi_acks;
        })
    }

    pub(crate) fn commit_radio_plan(
        &mut self,
        plan: RadioWritePlan,
        path_hash_width: Option<RoutingHashWidth>,
        update_repeat: bool,
        fx: &mut Fx,
    ) -> AppRes {
        if let Some(s) = self.session_mut() {
            if update_repeat && let Some(rep) = plan.client_repeat {
                s.client_repeat = rep;
            }
            s.link.update_self_info(|i| {
                i.radio_frequency_khz = plan.frequency_khz;
                i.radio_bandwidth_hz = plan.bandwidth_hz;
                i.radio_spreading_factor = plan.spreading_factor;
                i.radio_coding_rate = plan.coding_rate;
            });
        }
        self.commit_active_device(fx, |d| {
            apply_radio_plan_to_dto(d, &plan, update_repeat, path_hash_width)
        })
    }

    fn commit_self_info(&mut self, info: &SelfInfo, fx: &mut Fx) -> AppRes {
        let live_client_repeat = self.session_mut().map(|s| {
            s.link.update_self_info(|i| *i = info.clone());
            s.client_repeat
        });
        self.commit_active_device(fx, |d| {
            d.node_name = info.name.clone();
            d.latitude = info.latitude();
            d.longitude = info.longitude();
            d.tx_power = info.tx_power;
            d.max_tx_power = info.max_tx_power;
            d.frequency = info.radio_frequency_khz;
            d.bandwidth = info.radio_bandwidth_hz;
            d.spreading_factor = info.radio_spreading_factor;
            d.coding_rate = info.radio_coding_rate;
            d.manual_add_contacts = info.other_params.manual_add_contacts;
            d.telemetry_mode_base = info.other_params.telemetry_mode_base;
            d.telemetry_mode_loc = info.other_params.telemetry_mode_location;
            d.telemetry_mode_env = info.other_params.telemetry_mode_environment;
            d.advert_location_policy = info.other_params.advertisement_location_policy;
            d.multi_acks = info.other_params.multi_acks;
            let client_repeat = live_client_repeat.unwrap_or(d.client_repeat);
            d.applied_radio_preset_id = reconcile_catalog_preset_id_with_path_hash_mode(
                d.applied_radio_preset_id.as_deref(),
                client_repeat,
                info.radio_frequency_khz,
                info.radio_bandwidth_hz,
                info.radio_spreading_factor,
                info.radio_coding_rate,
                d.path_hash_mode,
            );
        })
    }

    fn enqueue_local_radio_op(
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

    pub(crate) fn complete_pending_trace_data(
        &mut self,
        trace: &meshcore::TraceInfo,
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

    pub(crate) fn handle_channel_write(
        &mut self,
        op_id: RemoteOpId,
        index: u8,
        set: Option<(String, Secret<[u8; 16]>)>,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Some((radio_id, max_ch)) = self.ready_radio_id_and_max_channels() else {
            return emit_rc_err(fx, op_id, OpError::NotConnected);
        };
        if max_ch > 0 && index >= max_ch {
            return emit_rc_err(fx, op_id, OpError::InvalidInput);
        }
        let (name, secret, op) = match set {
            Some((name, secret)) => {
                let name = truncate_node_name(&name);
                if name.is_empty() {
                    return emit_rc_err(fx, op_id, OpError::InvalidInput);
                }
                (
                    name.clone(),
                    secret.clone(),
                    LocalRadioOp::SetChannel {
                        radio_id,
                        index,
                        name,
                        secret,
                    },
                )
            }
            None => (
                String::new(),
                Secret::new([0u8; 16]),
                LocalRadioOp::ClearChannel { radio_id, index },
            ),
        };
        self.enqueue_local_radio_op(
            op_id,
            Command::SetChannel {
                index,
                name,
                secret,
            },
            op,
            clock,
            fx,
        )
    }

    pub(crate) fn handle_delete_channel(
        &mut self,
        op_id: RemoteOpId,
        radio_id: RadioId,
        channel_id: UuidBytes,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        if self.has_active_op(op_id) {
            return emit_rc_err(fx, op_id, OpError::Cancelled);
        }
        let Some(_) = self
            .store
            .fetch_channel_by_id(channel_id)?
            .filter(|c| c.radio_id == radio_id.0)
        else {
            fx.push(EngineEffect::Op(
                crate::types::OpCompletion::RadioCommandCompleted {
                    op_id,
                    result: Ok(RadioCommandOutput::Unit),
                },
            ));
            return Ok(());
        };
        let mut slots: VecDeque<u8> = self
            .store
            .fetch_slots_for_channel(radio_id.0, channel_id)?
            .into();
        let Some(current_slot) = slots.pop_front() else {
            if self.session().is_some() {
                let purge_fx = self.purge_sends(
                    crate::send_queue::SendPurgeFilter::ChannelConversation {
                        radio_id,
                        channel_id,
                    },
                    clock,
                )?;
                fx.extend(purge_fx);
            }
            let _ = self.store.delete_channel(channel_id)?;
            if self.session_for(radio_id).is_some() {
                let updated = self.store.fetch_persisted_channel_slots(radio_id.0)?;
                if let Some(s) = self.session_for_mut(radio_id) {
                    s.rx_log.set_channels_from_slots(&updated);
                }
            }
            fx.push(EngineEffect::Dirty(
                DirtyScopes::MESSAGES | DirtyScopes::CHANNELS | DirtyScopes::RX_LOG,
            ));
            fx.push(EngineEffect::Op(
                crate::types::OpCompletion::RadioCommandCompleted {
                    op_id,
                    result: Ok(RadioCommandOutput::Unit),
                },
            ));
            return Ok(());
        };
        let Some((active_radio_id, _)) = self.ready_radio_id_and_max_channels() else {
            return emit_rc_err(fx, op_id, OpError::NotConnected);
        };
        if active_radio_id != radio_id {
            return emit_rc_err(fx, op_id, OpError::NotConnected);
        }
        self.enqueue_local_radio_op(
            op_id,
            Command::SetChannel {
                index: current_slot,
                name: String::new(),
                secret: Secret::new([0u8; 16]),
            },
            LocalRadioOp::DeleteChannel {
                radio_id,
                channel_id,
                current_slot,
                remaining_slots: slots,
                cleared_slots: std::collections::BTreeSet::new(),
            },
            clock,
            fx,
        )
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
            let Some(s) = self.session_mut() else {
                return Ok(());
            };
            let err = match out {
                Ok(O::Packet(InboundPacket::MessageSent(sent))) => {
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
            return Ok(());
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
            ) => {
                self.commit_written_channel_slot(
                    radio_id,
                    ChannelInfo {
                        index,
                        name,
                        secret,
                    },
                    true,
                    cx.fx,
                )?;
                self.try_start_next_channel_send(cx)?;
                Ok(R::Unit)
            }
            (L::ClearChannel { radio_id, index }, O::Unit) => {
                self.store
                    .clear_unassigned_channel_messages(radio_id.0, index)?;
                let prior_channel_id = self.store.fetch_channel_id_for_slot(radio_id.0, index)?;
                let prior = self.store.fetch_persisted_channel_slots(radio_id.0)?;
                let batch = diff_channel_slots(&prior, &[], &[ChannelSlotIndex(index)], None);
                self.apply_channel_slot_batch(radio_id, &batch, true, cx.fx)?;
                if let Some(s) = self.session_for_mut(radio_id) {
                    s.verified_slots.insert(index);
                }
                if let Some(channel_id) = prior_channel_id
                    && self
                        .store
                        .fetch_slots_for_channel(radio_id.0, channel_id)?
                        .is_empty()
                {
                    self.purge_sends_into(
                        crate::send_queue::SendPurgeFilter::ChannelConversation {
                            radio_id,
                            channel_id,
                        },
                        cx,
                    )?;
                    let _ = self.store.delete_channel(channel_id)?;
                    let updated = self.store.fetch_persisted_channel_slots(radio_id.0)?;
                    if let Some(s) = self.session_for_mut(radio_id) {
                        s.rx_log.set_channels_from_slots(&updated);
                    }
                    cx.fx.push(EngineEffect::Dirty(
                        DirtyScopes::MESSAGES | DirtyScopes::CHANNELS | DirtyScopes::RX_LOG,
                    ));
                }
                self.try_start_next_channel_send(cx)?;
                Ok(R::Unit)
            }
            (
                L::DeleteChannel {
                    radio_id,
                    channel_id,
                    current_slot,
                    mut remaining_slots,
                    mut cleared_slots,
                },
                O::Unit,
            ) => {
                self.store
                    .clear_unassigned_channel_messages(radio_id.0, current_slot)?;
                let prior = self.store.fetch_persisted_channel_slots(radio_id.0)?;
                let batch =
                    diff_channel_slots(&prior, &[], &[ChannelSlotIndex(current_slot)], None);
                let updated = self
                    .store
                    .apply_channel_batch_sync_plan(radio_id.0, &batch)?;
                if let Some(s) = self.session_for_mut(radio_id) {
                    s.verified_slots.insert(current_slot);
                    s.rx_log.set_channels_from_slots(&updated);
                }
                cleared_slots.insert(ChannelSlotIndex(current_slot));
                if let Some(next_slot) = remaining_slots.pop_front() {
                    match self.enqueue_command_into(
                        CommandTag::LocalRadioOp(op_id),
                        Command::SetChannel {
                            index: next_slot,
                            name: String::new(),
                            secret: Secret::new([0u8; 16]),
                        },
                        cx.clock,
                        cx.sq,
                    ) {
                        Ok(handle) => {
                            if let Some(s) = self.session_mut() {
                                s.settings.local_ops.insert(
                                    op_id,
                                    (
                                        handle,
                                        L::DeleteChannel {
                                            radio_id,
                                            channel_id,
                                            current_slot: next_slot,
                                            remaining_slots,
                                            cleared_slots,
                                        },
                                    ),
                                );
                            }
                            return Ok(());
                        }
                        Err(err) => {
                            cx.fx.push(EngineEffect::Push(
                                crate::types::PushEvent::ChannelSlotOccupantsChanged {
                                    radio_id,
                                    changed_slots: cleared_slots,
                                },
                            ));
                            return emit_rc_err(cx.fx, op_id, map_enqueue_err(err));
                        }
                    }
                }
                self.purge_sends_into(
                    crate::send_queue::SendPurgeFilter::ChannelConversation {
                        radio_id,
                        channel_id,
                    },
                    cx,
                )?;
                let _ = self.store.delete_channel(channel_id)?;
                let updated = self.store.fetch_persisted_channel_slots(radio_id.0)?;
                if let Some(s) = self.session_for_mut(radio_id) {
                    s.rx_log.set_channels_from_slots(&updated);
                }
                cx.fx.push(EngineEffect::Push(
                    crate::types::PushEvent::ChannelSlotOccupantsChanged {
                        radio_id,
                        changed_slots: cleared_slots,
                    },
                ));
                cx.fx.push(EngineEffect::Dirty(
                    DirtyScopes::MESSAGES | DirtyScopes::CHANNELS | DirtyScopes::RX_LOG,
                ));
                self.try_start_next_channel_send(cx)?;
                Ok(R::Unit)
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

    fn apply_channel_slot_batch(
        &mut self,
        radio_id: RadioId,
        batch: &ChannelBatchSyncPlan,
        refresh_rx_log: bool,
        fx: &mut Fx,
    ) -> AppRes {
        let updated = self
            .store
            .apply_channel_batch_sync_plan(radio_id.0, batch)?;
        if refresh_rx_log {
            self.refresh_rx_log_channels_and_reprocess(radio_id, &updated, fx)?;
        }
        if !batch.occupant_changed_slots.is_empty() {
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::ChannelSlotOccupantsChanged {
                    radio_id,
                    changed_slots: batch.occupant_changed_slots.clone(),
                },
            ));
        } else if !batch.deletions.is_empty() || !batch.upserts.is_empty() {
            fx.push(EngineEffect::Dirty(DirtyScopes::CHANNELS));
        }
        Ok(())
    }

    pub(crate) fn commit_written_channel_slot(
        &mut self,
        radio_id: RadioId,
        info: ChannelInfo,
        refresh_rx_log: bool,
        fx: &mut Fx,
    ) -> AppRes {
        let slot_index = info.index;
        self.store
            .clear_unassigned_channel_messages(radio_id.0, slot_index)?;
        let prior = self.store.fetch_persisted_channel_slots(radio_id.0)?;
        let batch = diff_channel_slots(&prior, &[info], &[], None);
        self.apply_channel_slot_batch(radio_id, &batch, refresh_rx_log, fx)?;
        if let Some(s) = self.session_for_mut(radio_id) {
            s.verified_slots.insert(slot_index);
        }
        Ok(())
    }

    fn finish_single_settings_command(
        &mut self,
        cmd: Command,
        out: CmdOut,
        fx: &mut Fx,
    ) -> AppRes<Result<SettingsOutput, OpError>> {
        let res = match cmd {
            Command::Start { .. } => match expect_packet(out, |p| match p {
                InboundPacket::SelfInfo(info) => Some(info),
                _ => None,
            }) {
                Ok(info) => {
                    self.commit_self_info(&info, fx)?;
                    Ok(SettingsOutput::SelfInfo(info))
                }
                Err(err) => Err(err),
            },
            Command::GetAutoAddConfig => match expect_packet(out, |p| match p {
                InboundPacket::AutoAddConfig(c) => Some(c),
                _ => None,
            }) {
                Ok(cfg) => {
                    let out_cfg = AutoAddConfig {
                        bitmask: cfg.bitmask,
                        max_hops: cfg.max_hops.min(AUTO_ADD_MAX_HOPS_LIMIT),
                    };
                    self.commit_active_device(fx, |d| {
                        d.auto_add_config = out_cfg.bitmask;
                        d.auto_add_max_hops = out_cfg.max_hops;
                    })?;
                    Ok(SettingsOutput::AutoAddConfig(out_cfg))
                }
                Err(err) => Err(err),
            },
            Command::GetDefaultFloodScope => match expect_packet(out, |p| match p {
                InboundPacket::DefaultFloodScope(s) => Some(s.map(|x| x.name)),
                _ => None,
            }) {
                Ok(actual) => {
                    self.commit_active_device(fx, |d| d.default_flood_scope_name = actual.clone())?;
                    Ok(SettingsOutput::DefaultFloodScope(actual))
                }
                Err(err) => Err(err),
            },
            Command::Reboot => match out {
                Ok(CommandOutput::Unit) | Err(SessionError::WriteFailed(WriteError::Failed)) => {
                    Ok(SettingsOutput::Unit)
                }
                Ok(_) => Err(OpError::InvalidResponse),
                Err(err) => Err(OpError::from_session_error(err)),
            },
            other => match expect_unit(out) {
                Err(err) => Err(err),
                Ok(()) => Ok(match other {
                    Command::SetName { name } => {
                        self.commit_node_name(name, fx)?;
                        SettingsOutput::Unit
                    }
                    Command::SetTxPower { power } => {
                        self.commit_tx_power(power, fx)?;
                        SettingsOutput::Unit
                    }
                    Command::SetAutoAddConfig(cfg) => {
                        let out_cfg = AutoAddConfig {
                            bitmask: cfg.bitmask,
                            max_hops: cfg.max_hops.min(AUTO_ADD_MAX_HOPS_LIMIT),
                        };
                        self.commit_active_device(fx, |d| {
                            d.auto_add_config = out_cfg.bitmask;
                            d.auto_add_max_hops = out_cfg.max_hops;
                        })?;
                        SettingsOutput::AutoAddConfig(out_cfg)
                    }
                    Command::SetPathHashMode { width } => {
                        self.commit_active_device(fx, |d| d.path_hash_mode = width.wire_mode())?;
                        SettingsOutput::PathHashMode(width)
                    }
                    Command::SetDefaultFloodScope { name, scope_key } => {
                        let saved = scope_key.is_some().then_some(name);
                        self.commit_active_device(fx, |d| {
                            d.default_flood_scope_name = saved.clone()
                        })?;
                        SettingsOutput::DefaultFloodScope(saved)
                    }
                    Command::SetCustomVar { value, .. } => {
                        SettingsOutput::DeviceGpsState(DeviceGpsState {
                            is_supported: true,
                            is_enabled: value.as_str() == "1",
                        })
                    }
                    _ => unreachable!(),
                }),
            },
        };
        Ok(res)
    }

    pub(crate) fn handle_settings_command(
        &mut self,
        op_id: RemoteOpId,
        command: SettingsCommand,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        if !self.is_settings_lane_ready() {
            emit_settings_done(fx, op_id, Err(OpError::NotConnected));
            return Ok(());
        }
        if self.has_active_op(op_id) {
            emit_settings_done(fx, op_id, Err(OpError::Cancelled));
            return Ok(());
        }
        if let Some(s) = self.session_mut() {
            s.settings
                .queue
                .push_back((Some(op_id), LaneTask::Settings(command)));
        }
        self.with_sq(clock, fx, |this, cx| this.pump_radio_lane(cx))
    }

    fn finish_lane_enqueue(
        &mut self,
        op_id: Option<RemoteOpId>,
        state: LaneState,
        res: AppRes<CommandHandle>,
        fx: &mut Fx,
    ) -> bool {
        match res {
            Ok(handle) => {
                if let Some(s) = self.session_mut() {
                    s.settings.active = Some(ActiveLaneOp {
                        op_id,
                        state,
                        handle,
                    });
                    true
                } else {
                    if let Some(id) = op_id {
                        emit_settings_done(fx, id, Err(OpError::NotConnected));
                    }
                    false
                }
            }
            Err(err) => {
                if let Some(id) = op_id {
                    emit_settings_done(fx, id, Err(map_enqueue_err(err)));
                }
                false
            }
        }
    }

    fn enqueue_lane_step(
        &mut self,
        op_id: Option<RemoteOpId>,
        state: LaneState,
        cmd: Command,
        cx: &mut Cx,
    ) -> bool {
        let res = self.enqueue_command_into(CommandTag::SettingsLane, cmd, cx.clock, cx.sq);
        self.finish_lane_enqueue(op_id, state, res, cx.fx)
    }

    pub(crate) fn pump_radio_lane(&mut self, cx: &mut Cx) -> AppRes {
        while let Some((op_id, task)) = self.session_mut().and_then(|s| {
            s.settings
                .active
                .is_none()
                .then(|| s.settings.queue.pop_front())
                .flatten()
        }) {
            if self.start_lane_task(op_id, task, cx)? {
                return Ok(());
            }
        }
        Ok(())
    }

    fn start_lane_task(
        &mut self,
        op_id: Option<RemoteOpId>,
        task: LaneTask,
        cx: &mut Cx,
    ) -> AppRes<bool> {
        use SettingsCommand as C;
        let cmd = match task {
            LaneTask::Timezone {
                offset_secs,
                quarter_hours,
            } => {
                return Ok(self.enqueue_lane_step(
                    None,
                    LaneState::Timezone {
                        offset_secs,
                        quarter_hours,
                        writing: false,
                    },
                    tz_cmd(None),
                    cx,
                ));
            }
            LaneTask::FetchAllowedRepeatFreq => {
                return Ok(self.enqueue_lane_step(
                    None,
                    LaneState::FetchingAllowedRepeatFreq,
                    Command::GetAllowedRepeatFreq,
                    cx,
                ));
            }
            LaneTask::Settings(cmd) => cmd,
        };
        let planned: Result<Option<(LaneState, Command)>, OpError> = match cmd {
            C::ReadWiFiStatus => return Ok(self.start_wifi_op(op_id, WifiOp::read(false), cx)),
            C::ReadWiFiCredentials => return Ok(self.start_wifi_op(op_id, WifiOp::read(true), cx)),
            C::SaveWiFiCredentials { ssid, password } => {
                return Ok(self.start_wifi_op(
                    op_id,
                    WifiOp::SaveCredentials { ssid, password },
                    cx,
                ));
            }
            C::SetWiFiEnabled { enabled } => {
                let val = if enabled {
                    WIFI_ENABLED_VALUE
                } else {
                    WIFI_DISABLED_VALUE
                };
                let wifi = WifiOp::single_write(format!("set {} {val}", RadioCliKey::WIFI_ENABLED));
                return Ok(self.start_wifi_op(op_id, wifi, cx));
            }
            C::ClearWiFi => {
                let wifi = WifiOp::single_write(format!("set {}", RadioCliKey::WIFI_CLEAR));
                return Ok(self.start_wifi_op(op_id, wifi, cx));
            }
            C::SetLocation {
                latitude,
                longitude,
                disable_gps,
            } => return Ok(self.start_coord(op_id, latitude, longitude, disable_gps, cx)),
            C::SetRadioParams {
                frequency_khz,
                bandwidth_hz,
                spreading_factor,
                coding_rate,
                client_repeat,
                applied_radio_preset_id,
                preserve_live_repeat,
            } => {
                let resolved_radio = match (bandwidth_hz, spreading_factor, coding_rate) {
                    (Some(bw), Some(sf), Some(cr)) => Ok((bw, sf, cr)),
                    (bw, sf, cr) => self
                        .session()
                        .and_then(|s| s.self_info())
                        .map(|i| {
                            (
                                i.radio_bandwidth_hz,
                                i.radio_spreading_factor,
                                i.radio_coding_rate,
                            )
                        })
                        .or_else(|| {
                            self.current_active_device()
                                .map(|d| (d.bandwidth, d.spreading_factor, d.coding_rate))
                        })
                        .map(|(cur_bw, cur_sf, cur_cr)| {
                            (
                                bw.unwrap_or(cur_bw),
                                sf.unwrap_or(cur_sf),
                                cr.unwrap_or(cur_cr),
                            )
                        })
                        .ok_or(OpError::NotConnected),
                };
                resolved_radio.map(|(bandwidth_hz, spreading_factor, coding_rate)| {
                    let needs_repeat_query = !preserve_live_repeat
                        && client_repeat == Some(true)
                        && self.session().is_some_and(|s| {
                            s.firmware_version >= CLIENT_REPEAT_MIN_FIRMWARE_VERSION
                                && !s.settings.allowed_repeat_freq_queried
                        });
                    if needs_repeat_query {
                        let plan = RadioWritePlan {
                            frequency_khz,
                            bandwidth_hz,
                            spreading_factor,
                            coding_rate,
                            client_repeat: Some(true),
                            applied_preset_id: applied_radio_preset_id,
                            preset_path_hash_width: None,
                        };
                        return Some((
                            LaneState::RadioReadingRepeatFreq(plan),
                            Command::GetAllowedRepeatFreq,
                        ));
                    }
                    let resolved_repeat = if preserve_live_repeat {
                        self.resolved_live_client_repeat_for_freq(frequency_khz)
                    } else {
                        match client_repeat {
                            Some(true) => Some(is_valid_repeat_frequency_with_ranges(
                                frequency_khz,
                                self.allowed_repeat_freq_ranges(),
                            )),
                            Some(false) => Some(false),
                            None => self.resolved_live_client_repeat_for_freq(frequency_khz),
                        }
                    };
                    let plan = RadioWritePlan {
                        frequency_khz,
                        bandwidth_hz,
                        spreading_factor,
                        coding_rate,
                        client_repeat: resolved_repeat,
                        applied_preset_id: applied_radio_preset_id,
                        preset_path_hash_width: None,
                    };
                    let cmd = set_radio_cmd(&plan);
                    Some((LaneState::RadioWriting(plan), cmd))
                })
            }
            C::ApplyRadioPreset { preset_id } => RADIO_PRESETS
                .iter()
                .chain(REPEAT_RADIO_PRESETS)
                .find(|p| p.id == preset_id)
                .ok_or(OpError::InvalidInput)
                .and_then(|preset| {
                    let preset_path_hash_width =
                        match (preset.path_hash_size, preset.routing_hash_width()) {
                            (None, _) => None,
                            (Some(_), Some(width)) => Some(width),
                            (Some(_), None) => return Err(OpError::InvalidInput),
                        };
                    let client_repeat = self
                        .resolved_live_client_repeat()
                        .map(|_| preset.repeat_section_header.is_some());
                    let plan = RadioWritePlan {
                        frequency_khz: preset.frequency_khz,
                        bandwidth_hz: preset.bandwidth_hz,
                        spreading_factor: preset.spreading_factor,
                        coding_rate: preset.coding_rate,
                        client_repeat,
                        applied_preset_id: Some(preset.id.to_owned()),
                        preset_path_hash_width,
                    };
                    let cmd = set_radio_cmd(&plan);
                    Ok(Some((LaneState::RadioWriting(plan), cmd)))
                }),
            C::ApplyOtherParams { intent } => {
                let intent = intent.normalized();
                if intent.is_empty() {
                    Ok(None)
                } else {
                    self.live_other_params()
                        .ok_or(OpError::NotConnected)
                        .map(|cur| {
                            let expected = intent.apply_to(cur);
                            (expected != cur).then_some((
                                LaneState::OtherParams(intent),
                                Command::SetOtherParams { config: expected },
                            ))
                        })
                }
            }
            C::GetDeviceGpsState => Ok(Some((LaneState::ReadingGpsState, Command::GetCustomVars))),
            C::RepairTelemetryBaseGrants => {
                return self.start_telemetry_base_grant_repair(op_id, cx);
            }
            C::RunRadioCli { command } => {
                let is_secret = is_secret_cli_command(command.as_str());
                let is_reboot =
                    crate::radio_link::is_reboot_cli_verb(command.as_str().trim_start_matches(' '));
                let refresh_self_info =
                    !is_reboot && !meshcore::is_read_only_query(command.as_str());
                mc1_log!(Level::DEBUG, "enqueue radio CLI command", pub cmd = %log_redaction::cli_command(command.as_str()));
                Ok(Some((
                    LaneState::RunCli {
                        is_secret,
                        is_reboot,
                        refresh_self_info,
                    },
                    Command::RunCli {
                        command: Secret::new(command.as_str().to_owned()),
                    },
                )))
            }
            C::PowerOffRadio => Ok(Some((
                LaneState::PowerOff,
                Command::RunCli {
                    command: Secret::new("poweroff".to_owned()),
                },
            ))),
            single_cmd => {
                let single =
                    |wire: Command| Ok(Some((LaneState::Single(Box::new(wire.clone())), wire)));
                match single_cmd {
                    C::RebootRadio => single(Command::Reboot),
                    C::SetNodeName { name } => single(Command::SetName {
                        name: truncate_node_name(&name),
                    }),
                    C::SetDeviceGpsEnabled { enabled } => single(set_gps_cmd(enabled)),
                    C::RefreshDeviceInfo => single(Command::Start { client_id: None }),
                    C::SetTxPower { power } => single(Command::SetTxPower { power }),
                    C::GetAutoAddConfig => single(Command::GetAutoAddConfig),
                    C::SetAutoAddConfig { config } => single(Command::SetAutoAddConfig(config)),
                    C::SetPathHashMode { width } => single(Command::SetPathHashMode { width }),
                    C::GetDefaultFloodScope => single(Command::GetDefaultFloodScope),
                    C::SetDefaultFloodScope { name } => {
                        match truncate_default_flood_scope_name(name.as_deref()) {
                            Some(s) => match meshcore::derive_scope_key(&s) {
                                Some(k) => single(Command::SetDefaultFloodScope {
                                    name: s,
                                    scope_key: Some(Secret::new(k)),
                                }),
                                None => Err(OpError::InvalidInput),
                            },
                            None => single(Command::SetDefaultFloodScope {
                                name: String::new(),
                                scope_key: None,
                            }),
                        }
                    }
                    _ => unreachable!(),
                }
            }
        };
        match planned {
            Ok(Some((state, wire))) => Ok(self.enqueue_lane_step(op_id, state, wire, cx)),
            Ok(None) => {
                if let Some(id) = op_id {
                    emit_settings_done(cx.fx, id, Ok(SettingsOutput::Unit));
                }
                Ok(false)
            }
            Err(err) => {
                if let Some(id) = op_id {
                    emit_settings_done(cx.fx, id, Err(err));
                }
                Ok(false)
            }
        }
    }

    fn start_wifi_op(&mut self, op_id: Option<RemoteOpId>, mut wifi: WifiOp, cx: &mut Cx) -> bool {
        match wifi.start_or_next() {
            Ok(Some(cmd)) => self.enqueue_lane_step(op_id, LaneState::Wifi(wifi), cmd, cx),
            Ok(None) => {
                if let Some(id) = op_id {
                    emit_settings_done(cx.fx, id, Ok(SettingsOutput::Unit));
                }
                false
            }
            Err(err) => {
                if let Some(id) = op_id {
                    emit_settings_done(cx.fx, id, Err(err));
                }
                false
            }
        }
    }

    fn start_coord(
        &mut self,
        op_id: Option<RemoteOpId>,
        lat: Option<f64>,
        lon: Option<f64>,
        disable_gps: bool,
        cx: &mut Cx,
    ) -> bool {
        if lat.is_some_and(|v| scaled_latitude_e6(v).is_none())
            || lon.is_some_and(|v| scaled_longitude_e6(v).is_none())
        {
            if let Some(id) = op_id {
                emit_settings_done(cx.fx, id, Err(OpError::InvalidInput));
            }
            return false;
        }
        if disable_gps {
            return self.enqueue_lane_step(
                op_id,
                LaneState::CoordReadingGps { lat, lon },
                Command::GetCustomVars,
                cx,
            );
        }
        self.enqueue_coord_write(op_id, lat, lon, cx)
    }

    fn enqueue_coord_write(
        &mut self,
        op_id: Option<RemoteOpId>,
        lat: Option<f64>,
        lon: Option<f64>,
        cx: &mut Cx,
    ) -> bool {
        let fb = self
            .session()
            .and_then(|s| s.self_info().map(|i| (i.latitude_e6, i.longitude_e6)))
            .or_else(|| {
                self.current_active_device().and_then(|d| {
                    Some((
                        scaled_latitude_e6(d.latitude)?,
                        scaled_longitude_e6(d.longitude)?,
                    ))
                })
            });
        let resolved = match (
            lat.and_then(scaled_latitude_e6),
            lon.and_then(scaled_longitude_e6),
        ) {
            (Some(la), Some(lo)) => Ok((la, lo)),
            (Some(la), None) => fb.map(|(_, lo)| (la, lo)).ok_or(OpError::NotConnected),
            (None, Some(lo)) => fb.map(|(la, _)| (la, lo)).ok_or(OpError::NotConnected),
            (None, None) => Err(OpError::NotConnected),
        };
        match resolved {
            Ok((latitude_e6, longitude_e6)) => self.enqueue_lane_step(
                op_id,
                LaneState::CoordWriting {
                    latitude_e6,
                    longitude_e6,
                },
                Command::SetCoordinates {
                    latitude_e6,
                    longitude_e6,
                },
                cx,
            ),
            Err(err) => {
                if let Some(id) = op_id {
                    emit_settings_done(cx.fx, id, Err(err));
                }
                false
            }
        }
    }

    pub(crate) fn on_settings_lane_finished(&mut self, out: CmdOut, cx: &mut Cx) -> AppRes {
        let Some(ActiveLaneOp { op_id, state, .. }) =
            self.session_mut().and_then(|s| s.settings.active.take())
        else {
            return Ok(());
        };
        let done: Result<Option<SettingsOutput>, OpError> = match state {
            LaneState::Wifi(w) => {
                if let Some((w, cmd)) = op_id.and_then(|id| self.advance_wifi_op(id, w, out, cx.fx))
                    && self.enqueue_lane_step(op_id, LaneState::Wifi(w), cmd, cx)
                {
                    return Ok(());
                }
                Ok(None)
            }
            LaneState::Timezone {
                offset_secs,
                quarter_hours,
                writing,
            } => {
                if let Some((next, cmd)) =
                    self.advance_timezone_op(offset_secs, quarter_hours, writing, out)
                    && self.enqueue_lane_step(None, next, cmd, cx)
                {
                    return Ok(());
                }
                Ok(None)
            }
            LaneState::CoordReadingGps { lat, lon } => match decode_gps_state_reply(out) {
                Ok(g) if g.is_supported && g.is_enabled => {
                    if self.enqueue_lane_step(
                        op_id,
                        LaneState::CoordDisablingGps { lat, lon },
                        set_gps_cmd(false),
                        cx,
                    ) {
                        return Ok(());
                    }
                    Ok(None)
                }
                Ok(_) => {
                    if self.enqueue_coord_write(op_id, lat, lon, cx) {
                        return Ok(());
                    }
                    Ok(None)
                }
                Err(err) => Err(err),
            },
            LaneState::CoordDisablingGps { lat, lon } => match expect_unit(out) {
                Ok(()) => {
                    if self.enqueue_coord_write(op_id, lat, lon, cx) {
                        return Ok(());
                    }
                    Ok(None)
                }
                Err(err) => Err(err),
            },
            LaneState::CoordWriting {
                latitude_e6,
                longitude_e6,
            } => match expect_unit(out) {
                Ok(()) => {
                    self.commit_coordinates(latitude_e6, longitude_e6, cx.fx)?;
                    Ok(Some(SettingsOutput::Unit))
                }
                Err(err) => Err(err),
            },
            LaneState::FetchingAllowedRepeatFreq => {
                self.cache_allowed_repeat_freq_reply(out);
                Ok(None)
            }
            LaneState::RadioReadingRepeatFreq(mut plan) => {
                self.cache_allowed_repeat_freq_reply(out);
                plan.client_repeat = Some(is_valid_repeat_frequency_with_ranges(
                    plan.frequency_khz,
                    self.allowed_repeat_freq_ranges(),
                ));
                let cmd = set_radio_cmd(&plan);
                if self.enqueue_lane_step(op_id, LaneState::RadioWriting(plan), cmd, cx) {
                    return Ok(());
                }
                Ok(None)
            }
            LaneState::RadioWriting(mut plan) => match expect_unit(out) {
                Ok(()) => {
                    if let Some(width) = plan.preset_path_hash_width {
                        if self
                            .session()
                            .is_some_and(|s| s.firmware_version >= PATH_HASH_MODE_MIN_FW)
                        {
                            let mut fallback = plan.clone();
                            if self.enqueue_lane_step(
                                op_id,
                                LaneState::RadioWritingPathHash { plan, width },
                                Command::SetPathHashMode { width },
                                cx,
                            ) {
                                return Ok(());
                            }
                            fallback.applied_preset_id = None;
                            self.commit_radio_plan(fallback, None, true, cx.fx)?;
                            Ok(None)
                        } else {
                            let effective_mode =
                                self.current_active_device().map_or(0, |d| d.path_hash_mode);
                            if effective_mode != width.wire_mode() {
                                plan.applied_preset_id = None;
                            }
                            self.commit_radio_plan(plan, None, true, cx.fx)?;
                            Ok(Some(SettingsOutput::Unit))
                        }
                    } else {
                        self.commit_radio_plan(plan, None, true, cx.fx)?;
                        Ok(Some(SettingsOutput::Unit))
                    }
                }
                Err(err) => Err(err),
            },
            LaneState::RadioWritingPathHash { mut plan, width } => match expect_unit(out) {
                Ok(()) => {
                    self.commit_radio_plan(plan, Some(width), true, cx.fx)?;
                    Ok(Some(SettingsOutput::Unit))
                }
                Err(err) => {
                    plan.applied_preset_id = None;
                    self.commit_radio_plan(plan, None, true, cx.fx)?;
                    Err(err)
                }
            },
            LaneState::OtherParams(intent) => match expect_unit(out) {
                Ok(()) => {
                    self.commit_other_params(intent, cx.fx)?;
                    Ok(Some(SettingsOutput::Unit))
                }
                Err(err) => Err(err),
            },
            LaneState::ReadingGpsState => match expect_packet(out, |p| match p {
                InboundPacket::CustomVars(vars) => Some(vars),
                _ => None,
            }) {
                Ok(vars) => Ok(Some(SettingsOutput::DeviceGpsState(
                    DeviceGpsState::from_custom_vars(&vars),
                ))),
                Err(err) => Err(err),
            },
            LaneState::RepairingTelemetryBaseGrants {
                expected_modes,
                current,
                remaining,
                writing_flags,
                repaired,
            } => self.step_telemetry_base_grant_repair(
                op_id,
                expected_modes,
                current,
                remaining,
                writing_flags,
                repaired,
                out,
                cx,
            )?,
            LaneState::Single(cmd) => self
                .finish_single_settings_command(*cmd, out, cx.fx)?
                .map(Some),
            LaneState::RunCli {
                is_secret,
                refresh_self_info,
                ..
            } => match classify_run_cli_reply(out, refresh_self_info) {
                Ok(RunCliReplyDecision::RefreshSelfInfo(reply)) => {
                    if self.enqueue_lane_step(
                        op_id,
                        LaneState::RunCliRefreshingSelfInfo { reply, is_secret },
                        Command::Start { client_id: None },
                        cx,
                    ) {
                        return Ok(());
                    }
                    Ok(None)
                }
                Ok(RunCliReplyDecision::Done(output)) => Ok(Some(output)),
                Err(err) => Err(err),
            },
            LaneState::RunCliRefreshingSelfInfo { reply, .. } => {
                if let Ok(CommandOutput::Packet(InboundPacket::SelfInfo(info))) = out {
                    self.commit_self_info(&info, cx.fx)?;
                }
                Ok(Some(SettingsOutput::CliReply(reply)))
            }
            LaneState::PowerOff => classify_power_off_reply(out).map(Some),
        };
        if let Some(id) = op_id {
            match done {
                Ok(Some(output)) => emit_settings_done(cx.fx, id, Ok(output)),
                Err(err) => emit_settings_done(cx.fx, id, Err(err)),
                Ok(None) => {}
            }
        }
        self.pump_radio_lane(cx)
    }

    fn live_other_params(&self) -> Option<OtherParamsConfig> {
        self.session()
            .and_then(|s| s.self_info().map(|i| i.other_params))
            .or_else(|| self.current_active_device().map(|d| dto_other_params(&d)))
    }

    fn start_telemetry_base_grant_repair(
        &mut self,
        op_id: Option<RemoteOpId>,
        cx: &mut Cx,
    ) -> AppRes<bool> {
        let Some(radio_id) = self.session().map(|s| s.radio_id) else {
            if let Some(id) = op_id {
                emit_settings_done(cx.fx, id, Err(OpError::NotConnected));
            }
            return Ok(false);
        };
        if self
            .session()
            .is_some_and(|s| s.sync.is_contact_sync_in_flight())
        {
            if let Some(id) = op_id {
                emit_settings_done(cx.fx, id, Err(OpError::Busy));
            }
            return Ok(false);
        }
        let Some(expected_modes) = self.live_other_params() else {
            if let Some(id) = op_id {
                emit_settings_done(cx.fx, id, Err(OpError::NotConnected));
            }
            return Ok(false);
        };
        if expected_modes.telemetry_mode_base != crate::remote_parsers::TELEMETRY_AUDIENCE_CONTACTS
        {
            if let Some(id) = op_id {
                emit_settings_done(
                    cx.fx,
                    id,
                    Ok(SettingsOutput::TelemetryBaseGrantsRepaired(Vec::new())),
                );
            }
            return Ok(false);
        }
        let mut candidates: Vec<(UuidBytes, [u8; 32])> = self
            .store
            .fetch_contacts_without_avatars(radio_id.0)?
            .into_iter()
            .filter(|c| c.node_type == mc1_store::backup::dto::ContactNodeType::Chat)
            .filter_map(|c| {
                let pk = <[u8; 32]>::try_from(c.public_key.as_slice()).ok()?;
                if self.is_virtual_local_cli_contact(&c, &pk) {
                    return None;
                }
                crate::remote_parsers::contact_needs_telemetry_base_grant(c.flags, &expected_modes)
                    .then_some((c.id, pk))
            })
            .collect();
        candidates.sort_by_key(|(id, _)| *id);
        let mut remaining: VecDeque<(UuidBytes, [u8; 32])> = candidates.into();
        let Some(current) = remaining.pop_front() else {
            if let Some(id) = op_id {
                emit_settings_done(
                    cx.fx,
                    id,
                    Ok(SettingsOutput::TelemetryBaseGrantsRepaired(Vec::new())),
                );
            }
            return Ok(false);
        };
        let cmd = Command::GetContactByKey {
            public_key: current.1,
        };
        Ok(self.enqueue_lane_step(
            op_id,
            LaneState::RepairingTelemetryBaseGrants {
                expected_modes,
                current,
                remaining,
                writing_flags: None,
                repaired: Vec::new(),
            },
            cmd,
            cx,
        ))
    }

    #[allow(clippy::too_many_arguments)]
    fn step_telemetry_base_grant_repair(
        &mut self,
        op_id: Option<RemoteOpId>,
        expected_modes: OtherParamsConfig,
        current: (UuidBytes, [u8; 32]),
        mut remaining: VecDeque<(UuidBytes, [u8; 32])>,
        writing_flags: Option<u8>,
        mut repaired: Vec<UuidBytes>,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes<Result<Option<SettingsOutput>, OpError>> {
        if self.live_other_params() != Some(expected_modes) {
            return Ok(Ok(Some(SettingsOutput::TelemetryBaseGrantsRepaired(
                repaired,
            ))));
        }
        if let Some(flags) = writing_flags {
            if let Err(err) = expect_unit(out) {
                if !repaired.is_empty() {
                    cx.fx.push(EngineEffect::Dirty(DirtyScopes::CONTACTS));
                }
                return Ok(Err(err));
            }
            let mask = meshcore::ContactFlags::TELEMETRY_BASE.0
                | meshcore::ContactFlags::TELEMETRY_LOCATION.0
                | meshcore::ContactFlags::TELEMETRY_ENVIRONMENT.0;
            self.store.update_contact_telemetry_permissions(
                current.0,
                meshcore::ContactFlags(flags & mask),
            )?;
            repaired.push(current.0);
            if self.live_other_params() != Some(expected_modes) {
                return Ok(Ok(Some(SettingsOutput::TelemetryBaseGrantsRepaired(
                    repaired,
                ))));
            }
            if let Some(next) = remaining.pop_front() {
                let cmd = Command::GetContactByKey { public_key: next.1 };
                self.enqueue_lane_step(
                    op_id,
                    LaneState::RepairingTelemetryBaseGrants {
                        expected_modes,
                        current: next,
                        remaining,
                        writing_flags: None,
                        repaired,
                    },
                    cmd,
                    cx,
                );
                return Ok(Ok(None));
            }
            return Ok(Ok(Some(SettingsOutput::TelemetryBaseGrantsRepaired(
                repaired,
            ))));
        }
        match out {
            Ok(CommandOutput::Contact(Some(mut live))) => {
                live.flags =
                    meshcore::ContactFlags(live.flags.0 | meshcore::ContactFlags::TELEMETRY_BASE.0);
                let next_flags = live.flags.0;
                self.enqueue_lane_step(
                    op_id,
                    LaneState::RepairingTelemetryBaseGrants {
                        expected_modes,
                        current,
                        remaining,
                        writing_flags: Some(next_flags),
                        repaired,
                    },
                    Command::UpdateContact(live),
                    cx,
                );
                Ok(Ok(None))
            }
            Ok(CommandOutput::Contact(None)) => {
                if !repaired.is_empty() {
                    cx.fx.push(EngineEffect::Dirty(DirtyScopes::CONTACTS));
                }
                Ok(Err(OpError::ContactNotFound))
            }
            Ok(_) => {
                if !repaired.is_empty() {
                    cx.fx.push(EngineEffect::Dirty(DirtyScopes::CONTACTS));
                }
                Ok(Err(OpError::InvalidResponse))
            }
            Err(err) => {
                if !repaired.is_empty() {
                    cx.fx.push(EngineEffect::Dirty(DirtyScopes::CONTACTS));
                }
                Ok(Err(OpError::from_session_error(err)))
            }
        }
    }

    pub(crate) fn fire_due_settings_timers(&mut self, clock: EngineClock, fx: &mut Fx) -> AppRes {
        self.fire_due_region_discovery_timer(clock, fx)?;
        self.fire_due_trace_timers(clock, fx);
        Ok(())
    }

    pub(crate) fn purge_radio_lane_secrets_on_lock(&mut self, cx: &mut Cx) {
        let (mut cancel, mut active_purged, mut queued_purged) = (None, None, Vec::new());
        if let Some(s) = self.session_mut() {
            if let Some(op) = s.settings.active.take_if(|o| o.state.is_secret()) {
                cancel = Some(op.handle);
                active_purged = Some(op);
            }
            for item in std::mem::take(&mut s.settings.queue) {
                if item.1.is_secret() {
                    queued_purged.push(item);
                } else {
                    s.settings.queue.push_back(item);
                }
            }
        }
        if let Some(h) = cancel {
            self.cancel_session_handle_into(h, cx.clock, cx.sq);
        }
        if let Some(op) = active_purged {
            if let Some(id) = op.op_id {
                emit_settings_done(cx.fx, id, Err(OpError::DeviceLocked));
            }
            let _ = self.pump_radio_lane(cx);
        }
        for (op_id, _) in queued_purged {
            if let Some(id) = op_id {
                emit_settings_done(cx.fx, id, Err(OpError::DeviceLocked));
            }
        }
    }

    pub(crate) fn abort_settings_for_switchover_or_erase(
        &mut self,
        preserve_node_config_import: bool,
        for_erase: bool,
        cx: &mut Cx,
    ) -> AppRes {
        self.abort_radio_lane(OpError::Cancelled, Some((cx.clock, cx.sq)), false, cx.fx);
        self.abort_region_discovery(
            RegionDiscoveryOutcome::Cancelled,
            Some((cx.clock, cx.sq)),
            cx.fx,
        );
        if !preserve_node_config_import {
            self.abort_node_config_ops_and_recover(OpError::Cancelled, !for_erase, cx)?;
        }
        Ok(())
    }

    pub(crate) fn teardown_settings_on_disconnect(
        &mut self,
        active_op_dispatched: bool,
        fx: &mut Fx,
    ) {
        self.abort_radio_lane(OpError::NotConnected, None, active_op_dispatched, fx);
        self.abort_node_config_ops(OpError::NotConnected, fx);
        self.abort_region_discovery(RegionDiscoveryOutcome::NotConnected, None, fx);
    }

    fn abort_radio_lane(
        &mut self,
        err: OpError,
        mut live_cancel: Option<(EngineClock, &mut Lq)>,
        active_op_dispatched: bool,
        fx: &mut Fx,
    ) {
        let Some(s) = self.session_mut() else {
            return;
        };
        let is_disconnect = live_cancel.is_none();
        let active_op = s.settings.active.take().map(|op| {
            let disconnect_out = (is_disconnect && active_op_dispatched)
                .then(|| match &op.state {
                    LaneState::PowerOff => Some(SettingsOutput::Unit),
                    LaneState::Single(cmd) if matches!(cmd.as_ref(), Command::Reboot) => {
                        Some(SettingsOutput::Unit)
                    }
                    LaneState::RunCli {
                        is_reboot: true, ..
                    } => Some(SettingsOutput::CliReply(String::new())),
                    _ => None,
                })
                .flatten();
            (op, disconnect_out)
        });
        let queued = std::mem::take(&mut s.settings.queue);
        let local_ops: Vec<_> = std::mem::take(&mut s.settings.local_ops)
            .into_iter()
            .collect();
        let pending_traces: Vec<_> = std::mem::take(&mut s.settings.pending_traces)
            .into_iter()
            .collect();
        if let Some((op, disconnect_out)) = active_op {
            if let Some((clock, queue)) = live_cancel.as_mut() {
                self.cancel_session_handle_into(op.handle, *clock, queue);
            }
            if let LaneState::RepairingTelemetryBaseGrants { repaired, .. } = &op.state
                && !repaired.is_empty()
            {
                fx.push(EngineEffect::Dirty(DirtyScopes::CONTACTS));
            }
            if let Some(op_id) = op.op_id {
                emit_settings_done(fx, op_id, disconnect_out.ok_or_else(|| err.clone()));
            }
        }
        for (op_id, _) in queued {
            if let Some(id) = op_id {
                emit_settings_done(fx, id, Err(err.clone()));
            }
        }
        let mut emitted_trace_ops = std::collections::BTreeSet::new();
        for (op_id, (handle, op)) in local_ops {
            if let Some((clock, queue)) = live_cancel.as_mut() {
                self.cancel_session_handle_into(handle, *clock, queue);
            }
            if matches!(op, LocalRadioOp::TraceExecute) {
                emitted_trace_ops.insert(op_id);
            }
            op.emit_error(op_id, err.clone(), fx);
        }
        for (op_id, _) in pending_traces {
            if !emitted_trace_ops.contains(&op_id) {
                emit_trace_done(fx, op_id, Err(err.clone()));
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::connection::tests::{
        ack_writes, clk, ready_engine_with_other_params, rx, send_frames,
    };
    use crate::types::EngineInput;
    use meshcore::{CommandCode, ResponseCode};

    #[test]
    fn truncate_node_name_respects_utf8_boundaries_and_31_byte_limit() {
        assert_eq!(truncate_node_name("Alice"), "Alice");
        let exact = "a".repeat(31);
        assert_eq!(truncate_node_name(&exact), exact);
        assert_eq!(truncate_node_name(&"a".repeat(40)), exact);
        let multi = format!("{}{}", "a".repeat(29), "😀");
        assert_eq!(truncate_node_name(&multi), "a".repeat(29));
    }

    #[test]
    fn apply_other_params_masks_two_bit_telemetry_modes_across_wire_and_storage() {
        let (_dir, store, mut engine, g, rid) =
            ready_engine_with_other_params([0x42; 32], [0, 0, 0b01_01_10, 0], false);
        let mut ms = 500u64;

        for (op_base, raw, expected) in [(100u64, 4u8, 0u8), (200u64, 255u8, 3u8)] {
            let intent = OtherParamsIntent {
                telemetry_mode_base: Some(raw),
                telemetry_mode_location: Some(raw),
                telemetry_mode_environment: Some(raw),
                ..OtherParamsIntent::default()
            };
            ms += 20;
            let fx_write = engine
                .step(
                    EngineInput::Settings {
                        op_id: RemoteOpId(op_base),
                        command: SettingsCommand::ApplyOtherParams { intent },
                    },
                    clk(ms),
                )
                .unwrap();
            let sent = send_frames(&fx_write);
            assert_eq!(sent.len(), 1);
            assert_eq!(sent[0].2[0], CommandCode::SetOtherParams.as_byte());
            let packed = (expected << 4) | (expected << 2) | expected;
            assert_eq!(sent[0].2[2], packed);
            ack_writes(&mut engine, &fx_write, ms + 1);
            let _ = rx(&mut engine, g, vec![ResponseCode::Ok.as_byte()], ms + 2);

            let live = engine.session().unwrap().self_info().unwrap().other_params;
            assert_eq!(live.telemetry_mode_base, expected);
            assert_eq!(live.telemetry_mode_location, expected);
            assert_eq!(live.telemetry_mode_environment, expected);

            let row = store.fetch_device_by_radio_id(rid.0).unwrap().unwrap();
            assert_eq!(row.telemetry_mode_base, expected);
            assert_eq!(row.telemetry_mode_loc, expected);
            assert_eq!(row.telemetry_mode_env, expected);

            ms += 10;
            let fx_noop = engine
                .step(
                    EngineInput::Settings {
                        op_id: RemoteOpId(op_base + 1),
                        command: SettingsCommand::ApplyOtherParams { intent },
                    },
                    clk(ms),
                )
                .unwrap();
            assert!(send_frames(&fx_noop).is_empty());
        }
    }

    #[test]
    fn set_radio_params_queries_allowed_repeat_freq_dynamically_and_allows_custom_range() {
        let (_dir, store, mut engine, g, rid) =
            ready_engine_with_other_params([0x43; 32], [0; 4], false);

        let fx0 = engine
            .step(
                EngineInput::Settings {
                    op_id: RemoteOpId(301),
                    command: SettingsCommand::SetRadioParams {
                        frequency_khz: 869_525,
                        bandwidth_hz: Some(62_500),
                        spreading_factor: Some(7),
                        coding_rate: Some(8),
                        client_repeat: Some(true),
                        applied_radio_preset_id: None,
                        preserve_live_repeat: false,
                    },
                },
                clk(500),
            )
            .unwrap();
        let sent0 = send_frames(&fx0);
        assert_eq!(sent0.len(), 1);
        assert_eq!(sent0[0].2[0], CommandCode::GetAllowedRepeatFreq.as_byte());
        ack_writes(&mut engine, &fx0, 505);

        let mut freq_reply = vec![ResponseCode::AllowedRepeatFreq.as_byte()];
        freq_reply.extend_from_slice(&869_500u32.to_le_bytes());
        freq_reply.extend_from_slice(&869_550u32.to_le_bytes());
        let fx1 = rx(&mut engine, g, freq_reply, 510);
        let sent1 = send_frames(&fx1);
        assert_eq!(sent1.len(), 1);
        assert_eq!(sent1[0].2[0], CommandCode::SetRadio.as_byte());
        assert_eq!(sent1[0].2.get(11).copied(), Some(1));
        ack_writes(&mut engine, &fx1, 515);
        let _ = rx(&mut engine, g, vec![ResponseCode::Ok.as_byte()], 520);

        let dev = store.fetch_device_by_radio_id(rid.0).unwrap().unwrap();
        assert!(dev.client_repeat);
        assert_eq!(dev.frequency, 869_525);
    }

    #[test]
    fn run_radio_cli_mutating_command_chains_self_info_refresh_and_returns_cli_reply() {
        let (_dir, store, mut engine, g, rid) =
            ready_engine_with_other_params([0x44; 32], [0; 4], false);

        let fx0 = engine
            .step(
                EngineInput::Settings {
                    op_id: RemoteOpId(302),
                    command: SettingsCommand::RunRadioCli {
                        command: SecretString::new("set name UpdatedRadio"),
                    },
                },
                clk(600),
            )
            .unwrap();
        let sent0 = send_frames(&fx0);
        assert_eq!(sent0.len(), 1);
        assert_eq!(sent0[0].2[0], CommandCode::RunCliCommand.as_byte());
        ack_writes(&mut engine, &fx0, 605);

        let mut cli_reply = vec![ResponseCode::CliReply.as_byte()];
        if sent0[0].2.len() >= 4 && sent0[0].2[3] == b'|' {
            cli_reply.extend_from_slice(&sent0[0].2[1..4]);
        }
        cli_reply.extend_from_slice(b"OK");
        let fx1 = rx(&mut engine, g, cli_reply, 610);
        let sent1 = send_frames(&fx1);
        assert_eq!(sent1.len(), 1);
        assert_eq!(sent1[0].2[0], CommandCode::AppStart.as_byte());
        ack_writes(&mut engine, &fx1, 615);

        let mut si = vec![ResponseCode::SelfInfo.as_byte(), 1, 18, 22];
        si.extend_from_slice(&[0x44; 32]);
        si.extend_from_slice(&[0u8; 8]);
        si.extend_from_slice(&[0u8; 4]);
        si.extend_from_slice(&910_525u32.to_le_bytes());
        si.extend_from_slice(&62_500u32.to_le_bytes());
        si.extend_from_slice(&[11, 5]);
        si.extend_from_slice(b"UpdatedRadio");
        let fx_done = rx(&mut engine, g, si, 620);

        assert!(fx_done.iter().any(|x| matches!(
            x,
            EngineEffect::Op(crate::types::OpCompletion::SettingsOpCompleted {
                op_id: RemoteOpId(302),
                result: Ok(SettingsOutput::CliReply(r)),
            }) if r == "OK"
        )));
        assert_eq!(
            engine.session().unwrap().self_info().unwrap().name,
            "UpdatedRadio"
        );
        let dev = store.fetch_device_by_radio_id(rid.0).unwrap().unwrap();
        assert_eq!(dev.node_name, "UpdatedRadio");
        assert_eq!(dev.tx_power, 18);
    }
}
