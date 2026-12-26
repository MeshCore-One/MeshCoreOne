use crate::contact_mutations::{ContactMutationOp, emit_cm_done};
use crate::engine::{AppEngine, ConnectionLifecycle};
use crate::error::{AppEngineError, AppRes, CmdOut, Cx, Fx, Lq, OpError};
use crate::link_dispatch::CommandTag;
use crate::link_types::{SessionError, WriteError};
use crate::node_config::NodeConfigOpsState;
use crate::radio_cli::{RadioCliKey, is_secret_cli_command};
use crate::radio_link::{CommandHandle, CommandOutput};
use crate::radio_presets::{
    RADIO_PRESETS, REPEAT_RADIO_PRESETS, is_valid_repeat_frequency, reconcile_catalog_preset_id,
};
use crate::radio_timezone::tz_cmd;
use crate::radio_wifi::{WIFI_DISABLED_VALUE, WIFI_ENABLED_VALUE, WifiOp};
use crate::region_discovery::{RegionDiscoveryOutcome, RegionDiscoveryState};
use crate::secret_store::RemoteOpId;
use crate::types::{DirtyScopes, EngineClock, EngineEffect, OtherParamsIntent, SecretString};
use mc1_codecs::{ChannelSlotIndex, DeviceId, MonotonicMillis, PublicKey, RadioId};
use mc1_store::backup::dto::DeviceDto;
use mc1_store::channel_slots::{ChannelBatchSyncPlan, diff_channel_slots};
use mc1_store::{LogRedaction, mc1_log};
use meshcore::lpp::{LppDataPoint, decode_lpp};
use meshcore::{
    AutoAddConfig, BatteryInfo, ChannelInfo, Command, DeviceCapabilities, ErrorCode, InboundPacket,
    MeshContact, MessageSentInfo, OtherParamsConfig, RadioStats, Secret, SelfInfo, StatsType,
    TelemetryResponse, protocol_limits, utf8_prefix,
};
use std::collections::{BTreeMap, VecDeque};
use tracing::Level;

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
                is_enabled: value == "1",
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

const PATH_HASH_MODE_MIN_FW: u8 = 10;
pub(crate) const CLIENT_REPEAT_MIN_FIRMWARE_VERSION: u8 = 9;
const AUTO_ADD_MAX_HOPS_LIMIT: u8 = 64;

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
    GetAutoAddConfig,
    SetAutoAddConfig {
        config: AutoAddConfig,
    },
    SetPathHashMode {
        mode: u8,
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

    pub(crate) fn emit_error(&self, op_id: RemoteOpId, err: OpError, fx: &mut Fx) {
        fx.push(match self {
            Self::ReadWiFiStatus => {
                EngineEffect::Op(crate::types::OpCompletion::RadioWiFiStatusRead {
                    op_id,
                    result: Err(err),
                })
            }
            Self::ReadWiFiCredentials => {
                EngineEffect::Op(crate::types::OpCompletion::RadioWiFiCredentialsRead {
                    op_id,
                    result: Err(err),
                })
            }
            Self::RunRadioCli { .. } => {
                EngineEffect::Op(crate::types::OpCompletion::RadioCliCompleted {
                    op_id,
                    result: Err(err),
                })
            }
            _ => EngineEffect::Op(crate::types::OpCompletion::SettingsOpCompleted {
                op_id,
                result: Err(err),
            }),
        });
    }
}

#[derive(Debug, Clone, PartialEq)]
pub enum SettingsOutput {
    Unit,
    SelfInfo(SelfInfo),
    DeviceGpsState(DeviceGpsState),
    AutoAddConfig(AutoAddConfig),
    PathHashMode(u8),
    DefaultFloodScope(Option<String>),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SimpleRadioOp {
    GetBattery,
    SendTrace {
        tag: u32,
        auth_code: u32,
        flags: u8,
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
    AddContact {
        radio_id: RadioId,
        contact: Box<MeshContact>,
    },
    ContactMutation(Box<ContactMutationOp>),
    RunCli {
        is_secret: bool,
    },
    PowerOff {
        dispatched: bool,
    },
}

impl LocalRadioOp {
    pub(crate) fn is_secret(&self) -> bool {
        matches!(self, Self::RunCli { is_secret: true })
    }

    pub(crate) fn emit_error(&self, op_id: RemoteOpId, err: OpError, fx: &mut Fx) {
        match self {
            Self::ContactMutation(m) => {
                let _ = emit_cm_done(fx, op_id, m.contact_id, Err(err));
            }
            Self::RunCli { .. } => fx.push(EngineEffect::Op(
                crate::types::OpCompletion::RadioCliCompleted {
                    op_id,
                    result: Err(err),
                },
            )),
            Self::PowerOff { .. } => emit_settings_done(fx, op_id, Err(err)),
            _ => {
                let _ = emit_rc_err(fx, op_id, err);
            }
        }
    }
}

#[derive(Debug, Default, Clone)]
pub(crate) struct RadioWritePlan {
    pub(crate) frequency_khz: u32,
    pub(crate) bandwidth_hz: u32,
    pub(crate) spreading_factor: u8,
    pub(crate) coding_rate: u8,
    pub(crate) client_repeat: Option<bool>,
    pub(crate) applied_preset_id: Option<String>,
    pub(crate) preset_path_hash_mode: Option<u8>,
}

pub(crate) enum LaneTask {
    Settings(SettingsCommand),
    Timezone {
        offset_secs: i32,
        quarter_hours: i32,
    },
}

impl LaneTask {
    pub(crate) fn is_secret(&self) -> bool {
        matches!(self, Self::Settings(cmd) if cmd.is_secret())
    }

    pub(crate) fn emit_error(&self, op_id: Option<RemoteOpId>, err: OpError, fx: &mut Fx) {
        if let (Some(id), Self::Settings(cmd)) = (op_id, self) {
            cmd.emit_error(id, err, fx);
        }
    }
}

pub(crate) enum LaneState {
    Command(Box<Command>),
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
    RadioWriting(RadioWritePlan),
    RadioWritingPathHash {
        plan: RadioWritePlan,
        mode: u8,
    },
    OtherParams(OtherParamsIntent),
    Wifi(WifiOp),
    Timezone {
        offset_secs: i32,
        quarter_hours: i32,
        writing: bool,
    },
}

impl LaneState {
    pub(crate) fn is_secret(&self) -> bool {
        matches!(self, Self::Wifi(w) if w.is_secret())
    }

    pub(crate) fn emit_error(&self, op_id: Option<RemoteOpId>, err: OpError, fx: &mut Fx) {
        let Some(op_id) = op_id else { return };
        match self {
            Self::Wifi(w) => w.emit_error(op_id, err, fx),
            Self::Timezone { .. } => {}
            _ => emit_settings_done(fx, op_id, Err(err)),
        }
    }
}

pub(crate) struct ActiveLaneOp {
    pub(crate) op_id: Option<RemoteOpId>,
    pub(crate) state: LaneState,
    pub(crate) handle: CommandHandle,
    pub(crate) dispatched: bool,
}

#[derive(Default)]
pub(crate) struct SettingsOpsState {
    pub(crate) auto_synced_offset_secs: Option<i32>,
    pub(crate) node_config: NodeConfigOpsState,
    pub(crate) region_discovery: RegionDiscoveryState,
    pub(crate) active: Option<ActiveLaneOp>,
    pub(crate) queue: VecDeque<(Option<RemoteOpId>, LaneTask)>,
    pub(crate) local_ops: BTreeMap<RemoteOpId, (CommandHandle, LocalRadioOp)>,
}

impl SettingsOpsState {
    pub(crate) fn next_deadline(&self) -> Option<MonotonicMillis> {
        self.region_discovery.next_deadline()
    }
}

pub fn truncate_node_name(name: &str) -> String {
    utf8_prefix(name, protocol_limits::MAX_USABLE_NAME_BYTES).to_owned()
}

pub fn truncate_default_flood_scope_name(name: Option<&str>) -> Option<String> {
    let raw = name?;
    let t = (!raw.is_empty())
        .then(|| utf8_prefix(raw, protocol_limits::MAX_DEFAULT_FLOOD_SCOPE_NAME_BYTES))?;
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

fn emit_settings_done(fx: &mut Fx, op_id: RemoteOpId, result: Result<SettingsOutput, OpError>) {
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
    path_hash_mode: Option<u8>,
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
    if let Some(m) = path_hash_mode {
        d.path_hash_mode = m;
    }
    d.applied_radio_preset_id = match &plan.applied_preset_id {
        Some(id) => Some(id.clone()),
        None => reconcile_catalog_preset_id(
            d.applied_radio_preset_id.as_deref(),
            d.client_repeat,
            plan.frequency_khz,
            plan.bandwidth_hz,
            plan.spreading_factor,
            plan.coding_rate,
        ),
    };
    d.frequency = plan.frequency_khz;
    d.bandwidth = plan.bandwidth_hz;
    d.spreading_factor = plan.spreading_factor;
    d.coding_rate = plan.coding_rate;
}

impl AppEngine {
    fn active_device_identity(&self) -> Option<(DeviceId, RadioId, PublicKey)> {
        let a = self.active.as_ref()?;
        Some((a.device_id?, a.radio_id?, a.public_key?))
    }

    pub(crate) fn is_settings_lane_ready(&self) -> bool {
        self.active.as_ref().is_some_and(|a| {
            matches!(a.lifecycle, ConnectionLifecycle::Ready) && a.radio_id.is_some()
        })
    }

    fn ready_radio_id_and_max_channels(&self) -> Option<(RadioId, u8)> {
        let a = self.active.as_ref()?;
        matches!(
            a.lifecycle,
            ConnectionLifecycle::Syncing | ConnectionLifecycle::Ready
        )
        .then_some((a.radio_id?, a.max_channels))
    }

    pub(crate) fn current_active_device(&self) -> Option<DeviceDto> {
        let (device_id, radio_id, pk) = self.active_device_identity()?;
        self.store
            .fetch_device_by_id(device_id.0)
            .ok()
            .flatten()
            .filter(|d| {
                d.id == device_id.0
                    && d.radio_id == radio_id.0
                    && d.public_key.as_slice() == pk.0.as_slice()
            })
    }

    pub(crate) fn persist_active_device_update(
        &self,
        update: impl FnOnce(DeviceDto) -> DeviceDto,
    ) -> Result<Option<DeviceDto>, AppEngineError> {
        let Some((device_id, radio_id, pk)) = self.active_device_identity() else {
            return Ok(None);
        };
        let mut saved = None;
        let _ = self.store.update_connection_device(device_id.0, |cur| {
            if cur.id != device_id.0
                || cur.radio_id != radio_id.0
                || cur.public_key.as_slice() != pk.0.as_slice()
            {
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
        if self.active.as_ref().and_then(|a| a.radio_id).is_some() {
            fx.push(EngineEffect::Push(crate::types::PushEvent::DirtyScopes(
                DirtyScopes::DEVICES | DirtyScopes::SETTINGS,
            )));
        }
        Ok(())
    }

    pub(crate) fn resolved_live_client_repeat(&self) -> Option<bool> {
        let a = self.active.as_ref()?;
        (a.firmware_version >= CLIENT_REPEAT_MIN_FIRMWARE_VERSION).then(|| {
            self.current_active_device()
                .map_or(a.client_repeat, |d| d.client_repeat)
        })
    }

    pub(crate) fn resolved_live_client_repeat_for_freq(&self, frequency_khz: u32) -> Option<bool> {
        self.resolved_live_client_repeat()
            .map(|live| live && is_valid_repeat_frequency(frequency_khz))
    }

    pub(crate) fn commit_node_name(&mut self, name: String, fx: &mut Fx) -> AppRes {
        if let Some(a) = self.active.as_mut() {
            a.link.update_self_info(|i| i.name = name.clone());
        }
        self.commit_active_device(fx, |d| d.node_name = name)
    }

    pub(crate) fn commit_coordinates(&mut self, lat_e6: i32, lon_e6: i32, fx: &mut Fx) -> AppRes {
        if let Some(a) = self.active.as_mut() {
            a.link.update_self_info(|i| {
                (i.latitude_e6, i.longitude_e6) = (lat_e6, lon_e6);
            });
        }
        self.commit_active_device(fx, |d| {
            d.latitude = f64::from(lat_e6) / COORDINATE_SCALE_E6;
            d.longitude = f64::from(lon_e6) / COORDINATE_SCALE_E6;
        })
    }

    pub(crate) fn commit_tx_power(&mut self, power: i8, fx: &mut Fx) -> AppRes {
        if let Some(a) = self.active.as_mut() {
            a.link.update_self_info(|i| i.tx_power = power);
        }
        self.commit_active_device(fx, |d| d.tx_power = power)
    }

    pub(crate) fn commit_other_params(&mut self, intent: OtherParamsIntent, fx: &mut Fx) -> AppRes {
        let intent = intent.normalized();
        if let Some(a) = self.active.as_mut() {
            a.link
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
        path_hash_mode: Option<u8>,
        update_repeat: bool,
        fx: &mut Fx,
    ) -> AppRes {
        if let Some(a) = self.active.as_mut() {
            if update_repeat && let Some(rep) = plan.client_repeat {
                a.client_repeat = rep;
            }
            a.link.update_self_info(|i| {
                i.radio_frequency_khz = plan.frequency_khz;
                i.radio_bandwidth_hz = plan.bandwidth_hz;
                i.radio_spreading_factor = plan.spreading_factor;
                i.radio_coding_rate = plan.coding_rate;
            });
        }
        self.commit_active_device(fx, |d| {
            apply_radio_plan_to_dto(d, &plan, update_repeat, path_hash_mode)
        })
    }

    fn commit_self_info(&mut self, info: &SelfInfo, fx: &mut Fx) -> AppRes {
        if let Some(a) = self.active.as_mut() {
            a.link.update_self_info(|i| *i = info.clone());
        }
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
            d.applied_radio_preset_id = reconcile_catalog_preset_id(
                d.applied_radio_preset_id.as_deref(),
                d.client_repeat,
                info.radio_frequency_khz,
                info.radio_bandwidth_hz,
                info.radio_spreading_factor,
                info.radio_coding_rate,
            );
        })
    }

    fn enqueue_local_with(
        &mut self,
        op_id: RemoteOpId,
        op: LocalRadioOp,
        clock: EngineClock,
        fx: &mut Fx,
        enqueue: impl FnOnce(&mut Self, CommandTag, EngineClock, &mut Lq) -> AppRes<CommandHandle>,
    ) -> AppRes {
        let mut lq = VecDeque::new();
        let handle = match enqueue(self, CommandTag::LocalRadioOp(op_id), clock, &mut lq) {
            Ok(h) => h,
            Err(err) => {
                op.emit_error(op_id, map_enqueue_err(err), fx);
                return Ok(());
            }
        };
        if let Some(a) = self.active.as_mut() {
            a.settings.local_ops.insert(op_id, (handle, op));
        }
        self.drain_link_queue(lq, clock, fx)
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
        self.enqueue_local_with(op_id, op, clock, fx, |this, tag, clk, lq| {
            this.enqueue_command_into(tag, cmd, clk, lq)
        })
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
            && let Some(a) = self.active.as_mut()
            && !a.active_trace_tags.contains(tag)
        {
            crate::sync_inbound_extras::bounded_push_back(&mut a.active_trace_tags, 16, *tag);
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
                flags,
                path,
            } => (
                C::SendTrace {
                    tag,
                    auth_code,
                    flags,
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

    pub(crate) fn handle_add_contact(
        &mut self,
        op_id: RemoteOpId,
        contact: MeshContact,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Some((radio_id, syncing_contacts)) = self.active.as_ref().and_then(|a| {
            matches!(a.lifecycle, ConnectionLifecycle::Ready)
                .then_some((a.radio_id?, a.sync.is_contact_sync_in_flight()))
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
            .active
            .as_mut()
            .and_then(|a| a.settings.local_ops.remove(&op_id))
        else {
            return Ok(());
        };
        use {CommandOutput as O, LocalRadioOp as L, RadioCommandOutput as R};
        match op {
            L::ContactMutation(m) => return self.on_contact_mutation_finished(op_id, *m, out, cx),
            L::RunCli { .. } => {
                let result = match out {
                    Ok(O::CliReply(r)) => Ok(r),
                    Ok(_) => Err(OpError::InvalidResponse),
                    Err(e) => Err(OpError::from_session_error(e)),
                };
                cx.fx.push(EngineEffect::Op(
                    crate::types::OpCompletion::RadioCliCompleted { op_id, result },
                ));
                return Ok(());
            }
            L::PowerOff { .. } => {
                let result = match out {
                    Ok(O::Unit) => Ok(SettingsOutput::Unit),
                    Ok(O::CliReply(_)) => Err(OpError::PowerOffUnsupported),
                    Ok(_) => Err(OpError::InvalidResponse),
                    Err(e) => Err(OpError::from_session_error(e)),
                };
                emit_settings_done(cx.fx, op_id, result);
                return Ok(());
            }
            _ => {}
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
                Ok(R::Unit)
            }
            (L::ClearChannel { radio_id, index }, O::Unit) => {
                let prior = self.store.fetch_persisted_channel_slots(radio_id.0)?;
                let batch = diff_channel_slots(&prior, &[], &[ChannelSlotIndex(index)], None);
                self.apply_channel_slot_batch(radio_id, &batch, true, cx.fx)?;
                Ok(R::Unit)
            }
            (L::AddContact { radio_id, contact }, O::Unit) => {
                self.store.save_contact_from_frame(radio_id.0, &contact)?;
                let keys = self.store.fetch_contact_public_keys_by_prefix(radio_id.0)?;
                if let Some(a) = self.active.as_mut() {
                    a.live_discovery
                        .arm_contact_quiet_window(cx.clock.monotonic);
                    a.rx_log
                        .set_contact_keys_from_raw(keys, a.radio_private_key.as_ref());
                }
                cx.fx.push(EngineEffect::Push(
                    crate::types::PushEvent::ContactsChanged { radio_id },
                ));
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
            fx.push(EngineEffect::Push(crate::types::PushEvent::DirtyScopes(
                DirtyScopes::CHANNELS,
            )));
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
        let prior = self.store.fetch_persisted_channel_slots(radio_id.0)?;
        let batch = diff_channel_slots(&prior, &[info], &[], None);
        self.apply_channel_slot_batch(radio_id, &batch, refresh_rx_log, fx)
    }

    pub(crate) fn handle_settings_command(
        &mut self,
        op_id: RemoteOpId,
        command: SettingsCommand,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        if !self.is_settings_lane_ready() {
            command.emit_error(op_id, OpError::NotConnected, fx);
            return Ok(());
        }
        if self.has_active_op(op_id) {
            command.emit_error(op_id, OpError::Cancelled, fx);
            return Ok(());
        }
        match command {
            SettingsCommand::RunRadioCli { command } => {
                let is_secret = is_secret_cli_command(command.as_str());
                mc1_log!(Level::DEBUG, "enqueue radio CLI command", pub cmd = %LogRedaction::cli_command(command.as_str()));
                return self.enqueue_local_with(
                    op_id,
                    LocalRadioOp::RunCli { is_secret },
                    clock,
                    fx,
                    |this, tag, clk, lq| {
                        this.enqueue_raw_cli_command_into(tag, command.as_str(), clk, lq)
                    },
                );
            }
            SettingsCommand::PowerOffRadio => {
                return self.enqueue_local_with(
                    op_id,
                    LocalRadioOp::PowerOff { dispatched: false },
                    clock,
                    fx,
                    |this, tag, clk, lq| this.enqueue_poweroff_cli_into(tag, clk, lq),
                );
            }
            cmd => {
                if let Some(a) = self.active.as_mut() {
                    a.settings
                        .queue
                        .push_back((Some(op_id), LaneTask::Settings(cmd)));
                }
            }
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
                if let Some(a) = self.active.as_mut() {
                    a.settings.active = Some(ActiveLaneOp {
                        op_id,
                        state,
                        handle,
                        dispatched: false,
                    });
                    true
                } else {
                    state.emit_error(op_id, OpError::NotConnected, fx);
                    false
                }
            }
            Err(err) => {
                state.emit_error(op_id, map_enqueue_err(err), fx);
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
        while let Some((op_id, task)) = self.active.as_mut().and_then(|a| {
            a.settings
                .active
                .is_none()
                .then(|| a.settings.queue.pop_front())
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
        use {Command as W, SettingsCommand as C};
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
            LaneTask::Settings(cmd) => cmd,
        };
        let simple = |wire: W| Ok(Some((LaneState::Command(Box::new(wire.clone())), wire)));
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
            C::RebootRadio => simple(W::Reboot),
            C::SetNodeName { name } => simple(W::SetName {
                name: truncate_node_name(&name),
            }),
            C::SetDeviceGpsEnabled { enabled } => simple(set_gps_cmd(enabled)),
            C::RefreshDeviceInfo => simple(W::Start { client_id: None }),
            C::SetTxPower { power } => simple(W::SetTxPower { power }),
            C::GetAutoAddConfig => simple(W::GetAutoAddConfig),
            C::SetAutoAddConfig { config } => simple(W::SetAutoAddConfig(config)),
            C::SetPathHashMode { mode } => simple(W::SetPathHashMode { mode }),
            C::GetDefaultFloodScope => simple(W::GetDefaultFloodScope),
            C::SetDefaultFloodScope { name } => {
                match truncate_default_flood_scope_name(name.as_deref()) {
                    Some(s) => match meshcore::derive_scope_key(&s) {
                        Some(k) => simple(W::SetDefaultFloodScope {
                            name: s,
                            scope_key: Some(Secret::new(k)),
                        }),
                        None => Err(OpError::InvalidInput),
                    },
                    None => simple(W::SetDefaultFloodScope {
                        name: String::new(),
                        scope_key: None,
                    }),
                }
            }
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
                        .current_active_device()
                        .map(|d| (d.bandwidth, d.spreading_factor, d.coding_rate))
                        .or_else(|| {
                            let i = self.active.as_ref()?.link.self_info()?;
                            Some((
                                i.radio_bandwidth_hz,
                                i.radio_spreading_factor,
                                i.radio_coding_rate,
                            ))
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
                    let resolved_repeat = if preserve_live_repeat {
                        self.resolved_live_client_repeat_for_freq(frequency_khz)
                    } else {
                        client_repeat
                            .or_else(|| self.resolved_live_client_repeat_for_freq(frequency_khz))
                    };
                    let plan = RadioWritePlan {
                        frequency_khz,
                        bandwidth_hz,
                        spreading_factor,
                        coding_rate,
                        client_repeat: resolved_repeat,
                        applied_preset_id: applied_radio_preset_id,
                        preset_path_hash_mode: None,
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
                    let preset_path_hash_mode = match preset.path_hash_size {
                        Some(size @ 1..=3) => Some(size - 1),
                        None => None,
                        Some(_) => return Err(OpError::InvalidInput),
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
                        preset_path_hash_mode,
                    };
                    let cmd = set_radio_cmd(&plan);
                    Ok(Some((LaneState::RadioWriting(plan), cmd)))
                }),
            C::ApplyOtherParams { intent } => {
                let intent = intent.normalized();
                if intent.is_empty() {
                    Ok(None)
                } else {
                    self.current_active_device()
                        .map(|d| dto_other_params(&d))
                        .or_else(|| {
                            self.active
                                .as_ref()?
                                .link
                                .self_info()
                                .map(|i| i.other_params)
                        })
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
            C::RunRadioCli { .. } | C::PowerOffRadio => unreachable!(),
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
                    wifi.emit_error(id, err, cx.fx);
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
            .current_active_device()
            .and_then(|d| {
                Some((
                    scaled_latitude_e6(d.latitude)?,
                    scaled_longitude_e6(d.longitude)?,
                ))
            })
            .or_else(|| {
                self.active
                    .as_ref()?
                    .link
                    .self_info()
                    .map(|i| (i.latitude_e6, i.longitude_e6))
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
            self.active.as_mut().and_then(|a| a.settings.active.take())
        else {
            return Ok(());
        };
        let done: Result<Option<SettingsOutput>, OpError> = match state {
            LaneState::Command(cmd) => match *cmd {
                Command::Start { .. } => match expect_packet(out, |p| match p {
                    InboundPacket::SelfInfo(info) => Some(info),
                    _ => None,
                }) {
                    Ok(info) => {
                        self.commit_self_info(&info, cx.fx)?;
                        Ok(Some(SettingsOutput::SelfInfo(info)))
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
                        self.commit_active_device(cx.fx, |d| {
                            d.auto_add_config = out_cfg.bitmask;
                            d.auto_add_max_hops = out_cfg.max_hops;
                        })?;
                        Ok(Some(SettingsOutput::AutoAddConfig(out_cfg)))
                    }
                    Err(err) => Err(err),
                },
                Command::GetDefaultFloodScope => match expect_packet(out, |p| match p {
                    InboundPacket::DefaultFloodScope(s) => Some(s.map(|x| x.name)),
                    _ => None,
                }) {
                    Ok(actual) => {
                        self.commit_active_device(cx.fx, |d| {
                            d.default_flood_scope_name = actual.clone()
                        })?;
                        Ok(Some(SettingsOutput::DefaultFloodScope(actual)))
                    }
                    Err(err) => Err(err),
                },
                Command::Reboot => match out {
                    Ok(CommandOutput::Unit)
                    | Err(SessionError::WriteFailed(WriteError::Failed)) => {
                        Ok(Some(SettingsOutput::Unit))
                    }
                    Ok(_) => Err(OpError::InvalidResponse),
                    Err(err) => Err(OpError::from_session_error(err)),
                },
                other => match expect_unit(out) {
                    Err(err) => Err(err),
                    Ok(()) => Ok(Some(match other {
                        Command::SetName { name } => {
                            self.commit_node_name(name, cx.fx)?;
                            SettingsOutput::Unit
                        }
                        Command::SetTxPower { power } => {
                            self.commit_tx_power(power, cx.fx)?;
                            SettingsOutput::Unit
                        }
                        Command::SetAutoAddConfig(cfg) => {
                            let out_cfg = AutoAddConfig {
                                bitmask: cfg.bitmask,
                                max_hops: cfg.max_hops.min(AUTO_ADD_MAX_HOPS_LIMIT),
                            };
                            self.commit_active_device(cx.fx, |d| {
                                d.auto_add_config = out_cfg.bitmask;
                                d.auto_add_max_hops = out_cfg.max_hops;
                            })?;
                            SettingsOutput::AutoAddConfig(out_cfg)
                        }
                        Command::SetPathHashMode { mode } => {
                            self.commit_active_device(cx.fx, |d| d.path_hash_mode = mode)?;
                            SettingsOutput::PathHashMode(mode)
                        }
                        Command::SetDefaultFloodScope { name, scope_key } => {
                            let saved = scope_key.is_some().then_some(name);
                            self.commit_active_device(cx.fx, |d| {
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
                    })),
                },
            },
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
            LaneState::CoordReadingGps { lat, lon } => {
                let gps = match out {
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
                };
                match gps {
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
                }
            }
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
            LaneState::RadioWriting(plan) => match expect_unit(out) {
                Ok(()) => {
                    if let Some(mode) = plan.preset_path_hash_mode
                        && self
                            .active
                            .as_ref()
                            .is_some_and(|a| a.firmware_version >= PATH_HASH_MODE_MIN_FW)
                    {
                        let mut fallback = plan.clone();
                        if self.enqueue_lane_step(
                            op_id,
                            LaneState::RadioWritingPathHash { plan, mode },
                            Command::SetPathHashMode { mode },
                            cx,
                        ) {
                            return Ok(());
                        }
                        fallback.applied_preset_id = None;
                        self.commit_radio_plan(fallback, None, true, cx.fx)?;
                        Ok(None)
                    } else {
                        self.commit_radio_plan(plan, None, true, cx.fx)?;
                        Ok(Some(SettingsOutput::Unit))
                    }
                }
                Err(err) => Err(err),
            },
            LaneState::RadioWritingPathHash { mut plan, mode } => match expect_unit(out) {
                Ok(()) => {
                    self.commit_radio_plan(plan, Some(mode), true, cx.fx)?;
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

    pub(crate) fn fire_due_settings_timers(&mut self, clock: EngineClock, fx: &mut Fx) -> AppRes {
        self.fire_due_region_discovery_timer(clock, fx)
    }

    pub(crate) fn purge_radio_lane_secrets_on_lock(&mut self, cx: &mut Cx) {
        let (mut cancel, mut active_purged, mut queued_purged, mut local_purged) =
            (None, None, Vec::new(), Vec::new());
        if let Some(a) = self.active.as_mut() {
            if let Some(op) = a.settings.active.take_if(|o| o.state.is_secret()) {
                cancel = Some(op.handle);
                active_purged = Some(op);
            }
            for item in std::mem::take(&mut a.settings.queue) {
                if item.1.is_secret() {
                    queued_purged.push(item);
                } else {
                    a.settings.queue.push_back(item);
                }
            }
            let secret_ids: Vec<RemoteOpId> = a
                .settings
                .local_ops
                .iter()
                .filter_map(|(&id, (_, op))| op.is_secret().then_some(id))
                .collect();
            for id in secret_ids {
                if let Some((handle, op)) = a.settings.local_ops.remove(&id) {
                    local_purged.push((id, handle, op));
                }
            }
        }
        if let Some(h) = cancel {
            self.cancel_session_handle_into(h, cx.clock, cx.sq);
        }
        if let Some(op) = active_purged {
            op.state.emit_error(op.op_id, OpError::DeviceLocked, cx.fx);
            let _ = self.pump_radio_lane(cx);
        }
        for (op_id, task) in queued_purged {
            task.emit_error(op_id, OpError::DeviceLocked, cx.fx);
        }
        for (op_id, handle, op) in local_purged {
            self.cancel_session_handle_into(handle, cx.clock, cx.sq);
            op.emit_error(op_id, OpError::DeviceLocked, cx.fx);
        }
    }

    pub(crate) fn abort_settings_for_switchover_or_erase(
        &mut self,
        preserve_node_config_import: bool,
        for_erase: bool,
        cx: &mut Cx,
    ) -> AppRes {
        self.abort_radio_lane(OpError::Cancelled, Some((cx.clock, cx.sq)), cx.fx);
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

    pub(crate) fn teardown_settings_on_disconnect(&mut self, fx: &mut Fx) {
        self.abort_radio_lane(OpError::NotConnected, None, fx);
        self.abort_node_config_ops(OpError::NotConnected, fx);
        self.abort_region_discovery(RegionDiscoveryOutcome::NotConnected, None, fx);
    }

    fn abort_radio_lane(
        &mut self,
        err: OpError,
        mut live_cancel: Option<(EngineClock, &mut Lq)>,
        fx: &mut Fx,
    ) {
        let Some(a) = self.active.as_mut() else {
            return;
        };
        let is_disconnect = live_cancel.is_none();
        let active_op = a.settings.active.take().map(|op| {
            let is_reboot = matches!(
                &op.state,
                LaneState::Command(cmd) if matches!(cmd.as_ref(), Command::Reboot)
            );
            let reboot_ok = is_disconnect
                && is_reboot
                && (op.dispatched || a.link.is_handle_dispatched(op.handle));
            (op, reboot_ok)
        });
        let queued = std::mem::take(&mut a.settings.queue);
        let local_ops: Vec<_> = std::mem::take(&mut a.settings.local_ops)
            .into_iter()
            .map(|(op_id, (handle, op))| {
                let poweroff_ok = is_disconnect
                    && matches!(
                        op,
                        LocalRadioOp::PowerOff { dispatched }
                            if dispatched || a.link.is_handle_dispatched(handle)
                    );
                (op_id, handle, op, poweroff_ok)
            })
            .collect();
        if let Some((op, reboot_ok)) = active_op {
            if let Some((clock, queue)) = live_cancel.as_mut() {
                self.cancel_session_handle_into(op.handle, *clock, queue);
            }
            if reboot_ok {
                if let Some(op_id) = op.op_id {
                    emit_settings_done(fx, op_id, Ok(SettingsOutput::Unit));
                }
            } else {
                op.state.emit_error(op.op_id, err.clone(), fx);
            }
        }
        for (op_id, task) in queued {
            task.emit_error(op_id, err.clone(), fx);
        }
        for (op_id, handle, op, poweroff_ok) in local_ops {
            if let Some((clock, queue)) = live_cancel.as_mut() {
                self.cancel_session_handle_into(handle, *clock, queue);
            }
            if poweroff_ok {
                emit_settings_done(fx, op_id, Ok(SettingsOutput::Unit));
            } else {
                op.emit_error(op_id, err.clone(), fx);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::types::{ConnectionPhase, EngineInput, TransportDirective, WriteOutcome};
    use mc1_codecs::{DeviceId, LinkGeneration, MonotonicMillis, UnixSeconds};
    use mc1_store::backup::dto::ConnectionMethodDto;
    use mc1_store::db::{SqliteStore, StoragePaths};
    use meshcore::{CommandCode, ResponseCode};
    use std::collections::VecDeque;
    use std::sync::Arc;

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
        let clk = |ms: u64| EngineClock {
            monotonic: MonotonicMillis(ms),
            unix: UnixSeconds(1_700_000_000 + (ms / 1_000) as u32),
        };
        let frames = |fx: &[EngineEffect]| -> Vec<(LinkGeneration, crate::WriteId, Vec<u8>)> {
            fx.iter()
                .filter_map(|e| match e {
                    EngineEffect::Transport(TransportDirective::SendFrame {
                        generation,
                        write_id,
                        bytes,
                    }) => Some((*generation, *write_id, bytes.as_slice().to_vec())),
                    _ => None,
                })
                .collect()
        };
        let ack = |e: &mut AppEngine, fx: &[EngineEffect], ms: u64| {
            for (generation, write_id, _) in frames(fx) {
                let _ = e.step(
                    EngineInput::WriteCompleted {
                        generation,
                        write_id,
                        outcome: WriteOutcome::Acked,
                    },
                    clk(ms),
                );
            }
        };
        let rx = |e: &mut AppEngine, generation: LinkGeneration, bytes: Vec<u8>, ms: u64| {
            e.step(EngineInput::InboundFrame { generation, bytes }, clk(ms))
                .unwrap()
        };

        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
        let mut engine = AppEngine::new(Arc::clone(&store));
        let fx0 = engine
            .step(
                EngineInput::TransportConnected {
                    transport_id: DeviceId([7; 16]),
                    connection_method: Some(ConnectionMethodDto::Bluetooth {
                        display_name: None,
                        peripheral_uuid: [7; 16],
                    }),
                    utc_offset_secs: None,
                    force_full_sync: false,
                },
                clk(0),
            )
            .unwrap();
        let g = frames(&fx0)[0].0;
        ack(&mut engine, &fx0, 1);

        let mut dev_info = vec![ResponseCode::DeviceInfo.as_byte(), 14, 50, 1, 0, 0, 0, 0];
        dev_info.extend_from_slice(b"2026        ");
        dev_info.extend_from_slice(b"Test                                    ");
        dev_info.extend_from_slice(b"v1.19.0             ");
        let fx_dev = rx(&mut engine, g, dev_info, 10);
        ack(&mut engine, &fx_dev, 11);

        let mut si = vec![ResponseCode::SelfInfo.as_byte(), 1, 20, 22];
        si.extend_from_slice(&[0x42; 32]);
        si.extend_from_slice(&[0u8; 8]);
        si.extend_from_slice(&[0, 0, 0b01_01_10, 0]);
        si.extend_from_slice(&910_525u32.to_le_bytes());
        si.extend_from_slice(&62_500u32.to_le_bytes());
        si.extend_from_slice(&[11, 5]);
        si.extend_from_slice(b"Radio");
        let fx_si = rx(&mut engine, g, si, 20);
        ack(&mut engine, &fx_si, 21);

        let mut pending: VecDeque<_> = frames(&fx_si).into();
        let mut ms = 30u64;
        while engine
            .active()
            .is_some_and(|a| a.phase() != ConnectionPhase::Ready)
        {
            let (_, _, bytes) = pending.pop_front().expect("sync stalled");
            let replies = match CommandCode::from_byte(bytes[0]).unwrap() {
                CommandCode::GetTime => {
                    let mut f = vec![ResponseCode::CurrentTime.as_byte()];
                    f.extend_from_slice(&1_700_000_000u32.to_le_bytes());
                    vec![f]
                }
                CommandCode::GetAutoAddConfig => {
                    vec![vec![ResponseCode::AutoAddConfig.as_byte(), 0, 0]]
                }
                CommandCode::GetContacts => {
                    let mut end = vec![ResponseCode::ContactEnd.as_byte()];
                    end.extend_from_slice(&1_700_000_000u32.to_le_bytes());
                    vec![vec![ResponseCode::ContactStart.as_byte(), 0, 0, 0, 0], end]
                }
                CommandCode::GetChannel => {
                    let mut f = vec![ResponseCode::ChannelInfo.as_byte(), 0];
                    let mut name = [0u8; 32];
                    name[..6].copy_from_slice(b"Public");
                    f.extend_from_slice(&name);
                    f.extend_from_slice(&[0x11; 16]);
                    vec![f]
                }
                CommandCode::ExportPrivateKey => vec![vec![ResponseCode::Disabled.as_byte()]],
                CommandCode::GetMessage => vec![vec![ResponseCode::NoMoreMessages.as_byte()]],
                _ => vec![vec![ResponseCode::Ok.as_byte()]],
            };
            for reply in replies {
                ms += 10;
                let fx = rx(&mut engine, g, reply, ms);
                ack(&mut engine, &fx, ms + 1);
                pending.extend(frames(&fx));
            }
        }
        let rid = engine.active().unwrap().radio_id().unwrap();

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
            let sent = frames(&fx_write);
            assert_eq!(sent.len(), 1);
            assert_eq!(sent[0].2[0], CommandCode::SetOtherParams.as_byte());
            let packed = (expected << 4) | (expected << 2) | expected;
            assert_eq!(sent[0].2[2], packed);
            ack(&mut engine, &fx_write, ms + 1);
            let _ = rx(&mut engine, g, vec![ResponseCode::Ok.as_byte()], ms + 2);

            let live = engine
                .active()
                .unwrap()
                .link
                .self_info()
                .unwrap()
                .other_params;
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
            assert!(frames(&fx_noop).is_empty());
        }
    }
}
