use crate::custom_types::{MeshContact, PathInfo, UuidBytes};
use crate::error::{FfiError, parse_key64};
use crate::runtime::{FfiCancelToken, Mc1Runtime, OpFuture, WorkerFlags};
use crate::v2_types::{FfiContactRecordV2, FfiMessageRecordV2, FfiRoomMessageRecordV2};
use mc1_app::{
    BinaryQueryRequest as Bq, ClockSyncOutcome, ConfigImportStep, ConfigSections,
    ContactMutationAction, DecodedTelemetry, DeviceGpsState, EngineClock, EngineInput as Ei,
    LinkDropReason, LoginPasswordPersistence, LoginPasswordSource, MeshRequestPriority, NodeConfig,
    OpCompletion as Ef, OpError, OtherParamsIntent, PairingOutcome, ParsedDefaultScope,
    PrivateKeyBytes, RadioCommandOutput as Ro, RadioWiFiCredentials, RadioWiFiStatus,
    RegionDiscoveryOutcome, RegionMutationOutcome, RegionRemoveOutcome, RemoteAdminOutput as Ao,
    RemoteAdvertOutcome, RemoteCliOperation as Rco, RemoteCliOutput as Rcout, RemoteClockReading,
    RemoteLoginOutcome, RemoteNeighboursResult, RemoteOpId, RepeaterRegionEntry, SecretScope,
    SecretString, SensorSetting, SettingsCommand as Sc, SettingsOutput as So, SimpleRadioOp as Sr,
    TraceExecutionMode, TraceExecutionOutput, WatchlistRefreshScope, WriteId, WriteOutcome,
};
use mc1_codecs::{ChannelId, ChannelSecret16, ContactId, LinkGeneration, PublicKey, RadioId};
use mc1_store::backup::dto::MessagePayloadKind;
use meshcore::{
    AutoAddConfig, BatteryInfo, ContactType, DeviceCapabilities, MessageSentInfo,
    OwnerInfoResponse, RadioStats, RoutingHashWidth, SelfInfo, StatusResponse, TraceHashWidth,
};
use std::collections::HashMap;
use std::sync::Arc;
use zeroize::{Zeroize, Zeroizing};

#[uniffi::export(with_foreign)]
pub trait FfiFloodRetryObserver: Send + Sync {
    fn on_retrying_via_flood(&self);
}

#[uniffi::export(with_foreign)]
pub trait FfiConfigImportProgressObserver: Send + Sync {
    fn on_progress(&self, step: ConfigImportStep, current: u32, total: u32);
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiSessionAction {
    RequestDisconnect {
        fail_pending_acks: bool,
    },
    SetRemoteFloodFallbackEnabled {
        enabled: bool,
    },
    SetDmSendBudget {
        direct_attempts: u8,
        flood_attempts: u8,
    },
    ResumePendingRadioErases {
        pairing_ready: bool,
    },
    TriggerFullSync {
        force_full_sync: bool,
    },
    SetActiveConversation {
        contact_id: Option<UuidBytes>,
        channel_id: Option<ChannelId>,
    },
    SetActiveRoomMembership {
        room_membership_id: Option<UuidBytes>,
    },
    BeginRadioErase {
        radio_id: RadioId,
        is_factory_reset: bool,
    },
    ReportPairingRemoved {
        radio_id: RadioId,
        outcome: PairingOutcome,
    },
    LogoutRemoteNode {
        target_id: UuidBytes,
    },
    RemoveRemoteAdminTarget {
        target_id: UuidBytes,
    },
    ClearWatchlistFailure {
        radio_id: RadioId,
        contact_id: UuidBytes,
    },
    StartWatchlistRefresh {
        scope: WatchlistRefreshScope,
    },
    CancelWatchlistRefresh,
    EnqueueDirectMessage {
        message_id: UuidBytes,
        contact_id: UuidBytes,
        text: String,
        text_type: u8,
        reply_to_id: Option<UuidBytes>,
        is_resend: bool,
        is_single_attempt: bool,
    },
    StageDirectMessageRetry {
        message_id: UuidBytes,
        contact_id: UuidBytes,
        is_resend: bool,
        is_single_attempt: bool,
        refreshed_text: Option<String>,
    },
    EnqueueChannelMessage {
        message_id: UuidBytes,
        channel_id: ChannelId,
        text: String,
        text_type: u8,
        is_resend: bool,
        force_group_text: bool,
    },
    EnqueueChannelDatagram {
        message_id: UuidBytes,
        channel_id: ChannelId,
        payload_kind: MessagePayloadKind,
        media_blob: Vec<u8>,
        is_resend: bool,
    },
    EnqueueReaction {
        reaction_id: Option<UuidBytes>,
        target_message_id: UuidBytes,
        emoji: String,
        contact_id: Option<UuidBytes>,
        channel_id: Option<ChannelId>,
        sender_name: String,
    },
    RetryReaction {
        reaction_id: UuidBytes,
    },
    DeleteReaction {
        reaction_id: UuidBytes,
    },
}

#[derive(Debug, Clone, PartialEq, uniffi::Enum)]
pub enum FfiRadioWrite {
    PowerOff,
    SetTime {
        unix_secs: u32,
    },
    SetDevicePin {
        pin: u32,
    },
    SetTxPower {
        power: i8,
    },
    SendAdvertisement {
        flood: bool,
    },
    SetNodeName {
        name: String,
    },
    SetCustomVar {
        key: String,
        value: String,
    },
    SetChannel {
        channel_index: u8,
        name: String,
        secret_16: ChannelSecret16,
    },
    ClearChannel {
        channel_index: u8,
    },
    DeleteChannel {
        radio_id: RadioId,
        channel_id: ChannelId,
    },
    AddContact {
        contact: MeshContact,
    },
    ShareContact {
        public_key: PublicKey,
    },
    SetLocation {
        latitude: Option<f64>,
        longitude: Option<f64>,
        manual: bool,
    },
    ApplyRadioPreset {
        preset_id: String,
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
    ApplyOtherParams {
        intent: OtherParamsIntent,
    },
    SetWiFiEnabled {
        enabled: bool,
    },
    ClearWiFi,
    Reboot,
    SaveWiFiCredentials {
        ssid: Option<String>,
        password: Option<SecretString>,
    },
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiRemoteLoginTarget {
    Node {
        public_key: PublicKey,
        role: u8,
        name: String,
        password: LoginPasswordSource,
        password_persistence: LoginPasswordPersistence,
        require_admin: bool,
        is_background: bool,
        use_flood_override: bool,
    },
    Sensor {
        contact_id: UuidBytes,
        password: LoginPasswordSource,
        password_persistence: LoginPasswordPersistence,
        require_admin: bool,
        use_flood_override: bool,
    },
    JoinRoom {
        contact_id: UuidBytes,
        password: LoginPasswordSource,
        password_persistence: LoginPasswordPersistence,
        use_flood_override: bool,
    },
    ReconnectRoom {
        room_membership_id: UuidBytes,
        use_flood_override: bool,
    },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiRemoteTarget {
    pub public_key: PublicKey,
    pub is_background: bool,
    pub allow_flood_fallback: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiNeighboursPage {
    pub count: u8,
    pub offset: u16,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiCliTarget {
    RemoteAdminTarget {
        target_id: UuidBytes,
        accepts_any_response: bool,
    },
    Contact {
        contact_id: UuidBytes,
    },
}

fn bad_arg(msg: impl Into<String>) -> FfiError {
    FfiError::InvalidArgument { detail: msg.into() }
}

fn bad_resp() -> FfiError {
    FfiError::Op {
        error: OpError::InvalidResponse,
    }
}

fn prio(bg: bool) -> MeshRequestPriority {
    if bg {
        MeshRequestPriority::Background
    } else {
        MeshRequestPriority::Interactive
    }
}

fn parse_cfg(json: String) -> Result<Box<NodeConfig>, FfiError> {
    serde_json::from_str(&Zeroizing::new(json))
        .map(Box::new)
        .map_err(|e| bad_arg(format!("invalid node config json: {e}")))
}

fn out_unit(e: Ef) -> Result<(), FfiError> {
    match e {
        Ef::RadioCommandCompleted { result, .. } => result.map(|_| ()).map_err(Into::into),
        Ef::SettingsOpCompleted { result, .. } => result.map(|_| ()).map_err(Into::into),
        Ef::ContactMutationCompleted { result, .. }
        | Ef::RoomLeft { result, .. }
        | Ef::RoomRefreshCompleted { result, .. }
        | Ef::NodeConfigImported { result, .. } => Ok(result?),
        Ef::RoomSendAccepted { .. } => Ok(()),
        Ef::RoomSendRejected { error, .. } => Err(error.into()),
        _ => Err(bad_resp()),
    }
}

fn out_cli(e: Ef) -> Result<String, FfiError> {
    match e {
        Ef::SettingsOpCompleted {
            result: Ok(So::CliReply(s)),
            ..
        } => Ok(s),
        Ef::SettingsOpCompleted { result: Err(e), .. } => Err(e.into()),
        Ef::RemoteCliCompleted { result, .. } => Ok(result?),
        _ => Err(bad_resp()),
    }
}

impl FfiSessionAction {
    fn into_input(self) -> Ei {
        match self {
            Self::RequestDisconnect { fail_pending_acks } => {
                Ei::DisconnectRequested { fail_pending_acks }
            }
            Self::SetRemoteFloodFallbackEnabled { enabled } => {
                Ei::SetRemoteFloodFallbackEnabled(enabled)
            }
            Self::SetDmSendBudget {
                direct_attempts,
                flood_attempts,
            } => Ei::SetDmSendBudget {
                direct_attempts,
                flood_attempts,
            },
            Self::ResumePendingRadioErases { pairing_ready } => {
                Ei::ResumePendingRadioErases { pairing_ready }
            }
            Self::TriggerFullSync { force_full_sync } => Ei::TriggerFullSync { force_full_sync },
            Self::SetActiveConversation {
                contact_id,
                channel_id,
            } => Ei::SetActiveConversation {
                contact_id,
                channel_id: channel_id.map(|c| c.0),
            },
            Self::SetActiveRoomMembership { room_membership_id } => {
                Ei::SetActiveRoomMembership { room_membership_id }
            }
            Self::BeginRadioErase {
                radio_id,
                is_factory_reset,
            } => Ei::BeginRadioErase {
                radio_id,
                is_factory_reset,
            },
            Self::ReportPairingRemoved { radio_id, outcome } => {
                Ei::PairingRemoved { radio_id, outcome }
            }
            Self::LogoutRemoteNode { target_id } => Ei::LogoutRemoteNode { target_id },
            Self::RemoveRemoteAdminTarget { target_id } => {
                Ei::RemoveRemoteAdminTarget { target_id }
            }
            Self::ClearWatchlistFailure {
                radio_id,
                contact_id,
            } => Ei::ClearWatchlistFailure {
                radio_id,
                contact_id,
            },
            Self::StartWatchlistRefresh { scope } => Ei::StartWatchlistRefresh { scope },
            Self::CancelWatchlistRefresh => Ei::CancelWatchlistRefresh,
            Self::EnqueueDirectMessage {
                message_id,
                contact_id,
                text,
                text_type,
                reply_to_id,
                is_resend,
                is_single_attempt,
            } => Ei::EnqueueDirectMessage {
                message_id,
                contact_id,
                text,
                text_type,
                reply_to_id,
                is_resend,
                is_single_attempt,
            },
            Self::StageDirectMessageRetry {
                message_id,
                contact_id,
                is_resend,
                is_single_attempt,
                refreshed_text,
            } => Ei::StageDirectMessageRetry {
                message_id,
                contact_id,
                is_resend,
                is_single_attempt,
                refreshed_text,
            },
            Self::EnqueueChannelMessage {
                message_id,
                channel_id,
                text,
                text_type,
                is_resend,
                force_group_text,
            } => Ei::EnqueueChannelMessage {
                message_id,
                channel_id: channel_id.0,
                text,
                text_type,
                is_resend,
                force_group_text,
            },
            Self::EnqueueChannelDatagram {
                message_id,
                channel_id,
                payload_kind,
                media_blob,
                is_resend,
            } => Ei::EnqueueChannelDatagram {
                message_id,
                channel_id: channel_id.0,
                payload_kind,
                media_blob,
                is_resend,
            },
            Self::EnqueueReaction {
                reaction_id,
                target_message_id,
                emoji,
                contact_id,
                channel_id,
                sender_name,
            } => Ei::EnqueueReaction {
                reaction_id,
                target_message_id,
                emoji,
                contact_id,
                channel_id: channel_id.map(|c| c.0),
                sender_name,
            },
            Self::RetryReaction { reaction_id } => Ei::RetryReaction { reaction_id },
            Self::DeleteReaction { reaction_id } => Ei::DeleteReaction { reaction_id },
        }
    }
}

impl FfiRadioWrite {
    fn into_input(self, op_id: RemoteOpId) -> Result<Ei, FfiError> {
        let simple = |op| Ok(Ei::SimpleRadioCommand { op_id, op });
        let command = match self {
            Self::PowerOff => Sc::PowerOffRadio,
            Self::Reboot => Sc::RebootRadio,
            Self::SetTxPower { power } => Sc::SetTxPower { power },
            Self::SetNodeName { name } => Sc::SetNodeName { name },
            Self::ApplyRadioPreset { preset_id } => Sc::ApplyRadioPreset { preset_id },
            Self::SetRadioParams {
                frequency_khz,
                bandwidth_hz,
                spreading_factor,
                coding_rate,
                client_repeat,
                applied_radio_preset_id,
                preserve_live_repeat,
            } => Sc::SetRadioParams {
                frequency_khz,
                bandwidth_hz,
                spreading_factor,
                coding_rate,
                client_repeat,
                applied_radio_preset_id,
                preserve_live_repeat,
            },
            Self::ApplyOtherParams { intent } => Sc::ApplyOtherParams { intent },
            Self::SetWiFiEnabled { enabled } => Sc::SetWiFiEnabled { enabled },
            Self::ClearWiFi => Sc::ClearWiFi,
            Self::SetLocation {
                latitude,
                longitude,
                manual,
            } => Sc::SetLocation {
                latitude,
                longitude,
                disable_gps: manual,
            },
            Self::SaveWiFiCredentials { ssid, password } => {
                Sc::SaveWiFiCredentials { ssid, password }
            }
            Self::SetTime { unix_secs } => return simple(Sr::SetTime { unix_secs }),
            Self::SetDevicePin { pin } => {
                return simple(Sr::SetDevicePin {
                    pin: meshcore::Secret::new(pin),
                });
            }
            Self::SendAdvertisement { flood } => return simple(Sr::SendAdvertisement { flood }),
            Self::SetCustomVar { key, value } => {
                return simple(Sr::SetCustomVar {
                    key,
                    value: meshcore::Secret::new(value),
                });
            }
            Self::ShareContact { public_key } => {
                return simple(Sr::ShareContact { public_key });
            }
            Self::SetChannel {
                channel_index,
                name,
                secret_16,
            } => {
                return Ok(Ei::SetChannel {
                    op_id,
                    channel_index,
                    name,
                    secret: secret_16.into_secret(),
                });
            }
            Self::ClearChannel { channel_index } => {
                return Ok(Ei::ClearChannel {
                    op_id,
                    channel_index,
                });
            }
            Self::DeleteChannel {
                radio_id,
                channel_id,
            } => {
                return Ok(Ei::DeleteChannel {
                    op_id,
                    radio_id,
                    channel_id: channel_id.0,
                });
            }
            Self::AddContact { contact } => {
                if matches!(
                    contact.contact_type,
                    ContactType::None | ContactType::Unknown(_)
                ) {
                    return Err(bad_arg(format!(
                        "invalid contact type raw value: {}",
                        contact.contact_type.as_byte()
                    )));
                }
                let contact =
                    meshcore::MeshContact::try_from(contact).map_err(|e| bad_arg(e.to_string()))?;
                return Ok(Ei::AddContact {
                    op_id,
                    contact: Box::new(contact),
                });
            }
        };
        Ok(Ei::Settings { op_id, command })
    }
}

impl FfiRemoteLoginTarget {
    fn into_input(self, op_id: RemoteOpId) -> Ei {
        match self {
            Self::ReconnectRoom {
                room_membership_id,
                use_flood_override,
            } => Ei::ReconnectRoom {
                op_id,
                room_membership_id,
                use_flood_override,
            },
            Self::Node {
                public_key,
                role,
                name,
                password,
                password_persistence,
                require_admin,
                is_background,
                use_flood_override,
            } => Ei::LoginRemoteNode {
                op_id,
                public_key,
                role,
                name,
                password,
                password_persistence,
                require_admin,
                priority: prio(is_background),
                use_flood_override,
            },
            Self::Sensor {
                contact_id,
                password,
                password_persistence,
                require_admin,
                use_flood_override,
            } => Ei::ConnectSensor {
                op_id,
                contact_id,
                password,
                password_persistence,
                require_admin,
                use_flood_override,
            },
            Self::JoinRoom {
                contact_id,
                password,
                password_persistence,
                use_flood_override,
            } => Ei::JoinRoom {
                op_id,
                contact_id,
                password,
                password_persistence,
                use_flood_override,
            },
        }
    }
}

impl Mc1Runtime {
    fn run_op<T: Send + 'static>(
        &self,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
        mk: impl FnOnce(RemoteOpId) -> Ei,
        extract: impl FnOnce(Ef) -> Result<T, FfiError> + Send + 'static,
    ) -> OpFuture<T> {
        let id = self.alloc_op_id();
        self.start_op(id, mk(id), clock, cancel, None, None, extract)
    }

    fn run_radio<T: Send + 'static>(
        &self,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
        op: Sr,
        extract: impl FnOnce(Ro) -> Result<T, FfiError> + Send + 'static,
    ) -> OpFuture<T> {
        self.run_op(
            clock,
            cancel,
            |op_id| Ei::SimpleRadioCommand { op_id, op },
            move |e| match e {
                Ef::RadioCommandCompleted { result, .. } => extract(result?),
                _ => Err(bad_resp()),
            },
        )
    }

    fn run_settings<T: Send + 'static>(
        &self,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
        command: Sc,
        extract: impl FnOnce(So) -> Result<T, FfiError> + Send + 'static,
    ) -> OpFuture<T> {
        self.run_op(
            clock,
            cancel,
            |op_id| Ei::Settings { op_id, command },
            move |e| match e {
                Ef::SettingsOpCompleted { result, .. } => extract(result?),
                _ => Err(bad_resp()),
            },
        )
    }

    fn run_remote_admin<T: Send + 'static>(
        &self,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
        mk: impl FnOnce(RemoteOpId) -> Ei,
        extract: impl FnOnce(Ao) -> Result<T, FfiError> + Send + 'static,
    ) -> OpFuture<T> {
        self.run_op(clock, cancel, mk, move |e| match e {
            Ef::RemoteAdminCompleted { result, .. } => extract(result?),
            _ => Err(bad_resp()),
        })
    }

    fn run_typed_remote_cli<T: Send + 'static>(
        &self,
        target_id: UuidBytes,
        operation: Rco,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
        extract: impl FnOnce(Rcout) -> Result<T, FfiError> + Send + 'static,
    ) -> OpFuture<T> {
        self.run_op(
            clock,
            cancel,
            |op_id| Ei::ExecuteRemoteCli {
                op_id,
                target_id,
                operation,
            },
            move |e| match e {
                Ef::TypedRemoteCliCompleted { result, .. } => extract(result?),
                _ => Err(bad_resp()),
            },
        )
    }
}

#[allow(clippy::too_many_arguments)]
#[uniffi::export]
impl Mc1Runtime {
    pub fn transport_disconnected(
        &self,
        generation: u64,
        reason: LinkDropReason,
        clock: EngineClock,
    ) -> Result<(), FfiError> {
        self.step_sync(
            Ei::TransportDisconnected {
                generation: LinkGeneration(generation),
                reason,
            },
            clock,
        )
    }

    pub fn inbound_frame(
        &self,
        generation: u64,
        bytes: Vec<u8>,
        clock: EngineClock,
    ) -> Result<(), FfiError> {
        self.step_sync(
            Ei::InboundFrame {
                generation: LinkGeneration(generation),
                bytes,
            },
            clock,
        )
    }

    pub fn write_completed(
        &self,
        generation: u64,
        write_id: u64,
        outcome: WriteOutcome,
        clock: EngineClock,
    ) -> Result<(), FfiError> {
        self.step_sync(
            Ei::WriteCompleted {
                generation: LinkGeneration(generation),
                write_id: WriteId(write_id),
                outcome,
            },
            clock,
        )
    }

    pub fn tick(&self, clock: EngineClock) -> Result<(), FfiError> {
        self.step_sync(Ei::Tick, clock)
    }

    pub fn app_will_enter_foreground(
        &self,
        utc_offset_secs: Option<i32>,
        clock: EngineClock,
    ) -> Result<(), FfiError> {
        self.secret_worker.schedule_prewarm_and_flush();
        self.step_sync(Ei::AppWillEnterForeground { utc_offset_secs }, clock)
    }

    pub fn import_identity_key(
        &self,
        mut private_key_64: Vec<u8>,
        clock: EngineClock,
    ) -> Result<(), FfiError> {
        let parsed = parse_key64(&private_key_64, "private_key_64");
        private_key_64.zeroize();
        self.step_sync(
            Ei::ImportIdentityKey {
                private_key: PrivateKeyBytes(parsed?),
            },
            clock,
        )
    }

    pub fn dispatch_session_action(
        &self,
        action: FfiSessionAction,
        clock: EngineClock,
    ) -> Result<(), FfiError> {
        self.step_sync(action.into_input(), clock)
    }

    pub async fn get_battery(&self, clock: EngineClock) -> Result<BatteryInfo, FfiError> {
        self.run_radio(clock, None, Sr::GetBattery, |r| match r {
            Ro::Battery(b) => Ok(b),
            _ => Err(bad_resp()),
        })
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn get_stats_radio(
        &self,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<RadioStats, FfiError> {
        self.run_radio(clock, cancel, Sr::GetStatsRadio, |r| match r {
            Ro::RadioStats(s) => Ok(s),
            _ => Err(bad_resp()),
        })
        .await
    }

    pub async fn get_time(&self, clock: EngineClock) -> Result<u32, FfiError> {
        self.run_radio(clock, None, Sr::GetTime, |r| match r {
            Ro::CurrentTime(t) => Ok(t),
            _ => Err(bad_resp()),
        })
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn query_device(
        &self,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<DeviceCapabilities, FfiError> {
        self.run_radio(clock, cancel, Sr::QueryDevice, |r| match r {
            Ro::DeviceCapabilities(c) => Ok(c),
            _ => Err(bad_resp()),
        })
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn get_self_telemetry(
        &self,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<DecodedTelemetry, FfiError> {
        self.run_radio(clock, cancel, Sr::GetSelfTelemetry, |r| match r {
            Ro::Telemetry { raw, points } => Ok(DecodedTelemetry { raw, points }),
            _ => Err(bad_resp()),
        })
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn get_custom_vars(
        &self,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<HashMap<String, String>, FfiError> {
        self.run_radio(clock, cancel, Sr::GetCustomVars, |r| match r {
            Ro::CustomVars(v) => Ok(v.into_iter().collect()),
            _ => Err(bad_resp()),
        })
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn refresh_device_info(
        &self,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<SelfInfo, FfiError> {
        self.run_settings(clock, cancel, Sc::RefreshDeviceInfo, |r| match r {
            So::SelfInfo(i) => Ok(i),
            _ => Err(bad_resp()),
        })
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn get_default_flood_scope(
        &self,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<Option<String>, FfiError> {
        self.run_settings(clock, cancel, Sc::GetDefaultFloodScope, |r| match r {
            So::DefaultFloodScope(n) => Ok(n),
            _ => Err(bad_resp()),
        })
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn set_default_flood_scope(
        &self,
        name: Option<String>,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<Option<String>, FfiError> {
        self.run_settings(
            clock,
            cancel,
            Sc::SetDefaultFloodScope { name },
            |r| match r {
                So::DefaultFloodScope(n) => Ok(n),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn set_path_hash_mode(
        &self,
        width: RoutingHashWidth,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<RoutingHashWidth, FfiError> {
        self.run_settings(clock, cancel, Sc::SetPathHashMode { width }, |r| match r {
            So::PathHashMode(m) => Ok(m),
            _ => Err(bad_resp()),
        })
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn get_device_gps_state(
        &self,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<DeviceGpsState, FfiError> {
        self.run_settings(clock, cancel, Sc::GetDeviceGpsState, |r| match r {
            So::DeviceGpsState(s) => Ok(s),
            _ => Err(bad_resp()),
        })
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn set_device_gps_enabled(
        &self,
        enabled: bool,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<DeviceGpsState, FfiError> {
        self.run_settings(
            clock,
            cancel,
            Sc::SetDeviceGpsEnabled { enabled },
            |r| match r {
                So::DeviceGpsState(s) => Ok(s),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn repair_telemetry_base_grants(
        &self,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<Vec<UuidBytes>, FfiError> {
        self.run_settings(clock, cancel, Sc::RepairTelemetryBaseGrants, |r| match r {
            So::TelemetryBaseGrantsRepaired(ids) => Ok(ids),
            _ => Err(bad_resp()),
        })
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn get_auto_add_config(
        &self,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<AutoAddConfig, FfiError> {
        self.run_settings(clock, cancel, Sc::GetAutoAddConfig, |r| match r {
            So::AutoAddConfig(c) => Ok(c),
            _ => Err(bad_resp()),
        })
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn set_auto_add_config(
        &self,
        config: AutoAddConfig,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<AutoAddConfig, FfiError> {
        self.run_settings(
            clock,
            cancel,
            Sc::SetAutoAddConfig { config },
            |r| match r {
                So::AutoAddConfig(c) => Ok(c),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn run_radio_cli_command(
        &self,
        command: String,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<String, FfiError> {
        self.run_op(
            clock,
            cancel,
            |op_id| Ei::Settings {
                op_id,
                command: Sc::RunRadioCli {
                    command: SecretString::new(command),
                },
            },
            out_cli,
        )
        .await
    }

    #[uniffi::method(default(auth_code = 0, cancel = None))]
    pub async fn execute_trace(
        &self,
        radio_id: RadioId,
        tag: u32,
        hash_width: TraceHashWidth,
        path: Vec<u8>,
        mode: TraceExecutionMode,
        clock: EngineClock,
        auth_code: u32,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<TraceExecutionOutput, FfiError> {
        self.run_op(
            clock,
            cancel,
            |op_id| Ei::ExecuteTrace {
                op_id,
                radio_id,
                tag,
                auth_code,
                hash_width,
                path,
                mode,
            },
            |e| match e {
                Ef::TraceCompleted { result, .. } => Ok(result?),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn send_trace(
        &self,
        tag: u32,
        auth_code: u32,
        hash_width: TraceHashWidth,
        path: Vec<u8>,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<MessageSentInfo, FfiError> {
        self.run_radio(
            clock,
            cancel,
            Sr::SendTrace {
                tag,
                auth_code,
                hash_width,
                path,
            },
            |r| match r {
                Ro::TraceQueued(i) => Ok(i),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn send_node_discover_request(
        &self,
        filter: u8,
        prefix_only: bool,
        tag: u32,
        since_secs: Option<u32>,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<u32, FfiError> {
        self.run_radio(
            clock,
            cancel,
            Sr::SendNodeDiscoverRequest {
                filter,
                prefix_only,
                tag,
                since_secs,
            },
            |r| match r {
                Ro::NodeDiscoverTag(t) => Ok(t),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    pub async fn apply_radio_write(
        &self,
        write: FfiRadioWrite,
        clock: EngineClock,
    ) -> Result<(), FfiError> {
        let id = self.alloc_op_id();
        self.start_op(id, write.into_input(id)?, clock, None, None, None, out_unit)
            .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn read_radio_wifi_status(
        &self,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<RadioWiFiStatus, FfiError> {
        self.run_settings(clock, cancel, Sc::ReadWiFiStatus, |o| match o {
            So::WiFiStatus(status) => Ok(status),
            _ => Err(bad_resp()),
        })
        .await
    }

    pub async fn read_radio_wifi_credentials(
        &self,
        clock: EngineClock,
    ) -> Result<RadioWiFiCredentials, FfiError> {
        self.run_settings(clock, None, Sc::ReadWiFiCredentials, |o| match o {
            So::WiFiCredentials(creds) => Ok(creds),
            _ => Err(bad_resp()),
        })
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn export_node_config(
        &self,
        sections: ConfigSections,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<String, FfiError> {
        self.run_op(
            clock,
            cancel,
            |op_id| Ei::ExportNodeConfig { op_id, sections },
            |e| match e {
                Ef::NodeConfigExported { result, .. } => {
                    serde_json::to_string(&result?).map_err(|_| bad_resp())
                }
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn preview_node_config_import(
        &self,
        node_config_json: String,
        sections: ConfigSections,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<bool, FfiError> {
        let config = parse_cfg(node_config_json)?;
        self.run_op(
            clock,
            cancel,
            |op_id| Ei::PreviewNodeConfigImport {
                op_id,
                config,
                sections,
            },
            |e| match e {
                Ef::NodeConfigImportPreviewed { result, .. } => {
                    Ok(result?.channels_overwrite_existing)
                }
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn import_node_config(
        &self,
        node_config_json: String,
        sections: ConfigSections,
        progress: Option<Arc<dyn FfiConfigImportProgressObserver>>,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<(), FfiError> {
        let (op_id, config) = (self.alloc_op_id(), parse_cfg(node_config_json)?);
        self.start_op(
            op_id,
            Ei::ImportNodeConfig {
                op_id,
                config,
                sections,
            },
            clock,
            cancel,
            None,
            progress,
            out_unit,
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn discover_regions(
        &self,
        known_regions: Vec<String>,
        tag: u32,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<RegionDiscoveryOutcome, FfiError> {
        self.run_op(
            clock,
            cancel,
            |op_id| Ei::DiscoverRegions {
                op_id,
                known_regions,
                tag,
            },
            |e| match e {
                Ef::RegionDiscoveryCompleted { outcome, .. } => Ok(outcome),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn login_remote(
        &self,
        target: FfiRemoteLoginTarget,
        on_flood_retry: Option<Arc<dyn FfiFloodRetryObserver>>,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<RemoteLoginOutcome, FfiError> {
        // Non-blocking prefetch off run_engine_worker so stored passwords are hot in the zeroizing cache.
        match &target {
            FfiRemoteLoginTarget::Node { public_key, .. } => {
                self.secret_worker
                    .prefetch_secret(SecretScope::RemoteAdmin, *public_key);
            }
            FfiRemoteLoginTarget::Sensor { contact_id, .. } => {
                if let Ok(Some(c)) =
                    self.with_store(|s| Ok(s.fetch_contact_without_avatar_by_id(*contact_id)?))
                    && let Ok(pk) = <[u8; 32]>::try_from(c.public_key.as_slice())
                {
                    self.secret_worker
                        .prefetch_secret(SecretScope::RemoteAdmin, PublicKey(pk));
                }
            }
            FfiRemoteLoginTarget::JoinRoom { contact_id, .. } => {
                if let Ok(Some(c)) =
                    self.with_store(|s| Ok(s.fetch_contact_without_avatar_by_id(*contact_id)?))
                    && let Ok(pk) = <[u8; 32]>::try_from(c.public_key.as_slice())
                {
                    self.secret_worker
                        .prefetch_secret(SecretScope::RoomMember, PublicKey(pk));
                }
            }
            FfiRemoteLoginTarget::ReconnectRoom {
                room_membership_id, ..
            } => {
                if let Ok(Some(rm)) =
                    self.with_store(|s| Ok(s.fetch_room_membership_by_id(*room_membership_id)?))
                    && let Ok(pk) = <[u8; 32]>::try_from(rm.public_key.as_slice())
                {
                    self.secret_worker
                        .prefetch_secret(SecretScope::RoomMember, PublicKey(pk));
                }
            }
        }
        let id = self.alloc_op_id();
        self.start_op(
            id,
            target.into_input(id),
            clock,
            cancel,
            on_flood_retry,
            None,
            |e| match e {
                Ef::RemoteLoginCompleted { result, .. } => Ok(result?),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn send_remote_cli(
        &self,
        target: FfiCliTarget,
        command: String,
        timeout_ms: Option<u64>,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<String, FfiError> {
        match &target {
            FfiCliTarget::RemoteAdminTarget { target_id, .. } => {
                if let Ok(Some(t)) =
                    self.with_store(|s| Ok(s.fetch_remote_admin_target_by_id(*target_id)?))
                    && let Ok(pk) = <[u8; 32]>::try_from(t.public_key.as_slice())
                {
                    self.secret_worker
                        .prefetch_secret(SecretScope::RemoteAdmin, PublicKey(pk));
                }
            }
            FfiCliTarget::Contact { contact_id } => {
                if let Ok(Some(c)) =
                    self.with_store(|s| Ok(s.fetch_contact_without_avatar_by_id(*contact_id)?))
                    && let Ok(pk) = <[u8; 32]>::try_from(c.public_key.as_slice())
                {
                    self.secret_worker
                        .prefetch_secret(SecretScope::RemoteAdmin, PublicKey(pk));
                }
            }
        }
        let command = SecretString::new(command);
        self.run_op(
            clock,
            cancel,
            |op_id| match target {
                FfiCliTarget::RemoteAdminTarget {
                    target_id,
                    accepts_any_response,
                } => Ei::SendRemoteCliCommand {
                    op_id,
                    target_id,
                    command,
                    timeout_ms,
                    accepts_any_response,
                },
                FfiCliTarget::Contact { contact_id } => Ei::SendContactCliCommand {
                    op_id,
                    contact_id,
                    command,
                    timeout_ms,
                },
            },
            out_cli,
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn request_remote_status(
        &self,
        target: FfiRemoteTarget,
        contact_type_raw: Option<u8>,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<StatusResponse, FfiError> {
        let ct = contact_type_raw
            .map(|r| {
                ContactType::from_known_byte(r)
                    .ok_or_else(|| bad_arg(format!("invalid contact type raw value: {r}")))
            })
            .transpose()?;
        self.run_remote_admin(
            clock,
            cancel,
            |op_id| Ei::BinaryQuery {
                op_id,
                public_key: target.public_key,
                request: Bq::Status {
                    contact_type: ct,
                    priority: prio(target.is_background),
                },
                allow_flood_fallback: target.allow_flood_fallback,
            },
            |r| match r {
                Ao::Status(s) => Ok(s),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn request_remote_telemetry(
        &self,
        target: FfiRemoteTarget,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<DecodedTelemetry, FfiError> {
        self.run_remote_admin(
            clock,
            cancel,
            |op_id| Ei::BinaryQuery {
                op_id,
                public_key: target.public_key,
                request: Bq::Telemetry {
                    priority: prio(target.is_background),
                },
                allow_flood_fallback: target.allow_flood_fallback,
            },
            |r| match r {
                Ao::Telemetry { raw, points } => Ok(DecodedTelemetry { raw, points }),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn request_remote_owner_info(
        &self,
        target: FfiRemoteTarget,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<OwnerInfoResponse, FfiError> {
        self.run_remote_admin(
            clock,
            cancel,
            |op_id| Ei::BinaryQuery {
                op_id,
                public_key: target.public_key,
                request: Bq::OwnerInfo {
                    priority: prio(target.is_background),
                },
                allow_flood_fallback: target.allow_flood_fallback,
            },
            |r| match r {
                Ao::OwnerInfo(i) => Ok(i),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn request_remote_neighbours(
        &self,
        target: FfiRemoteTarget,
        page: Option<FfiNeighboursPage>,
        order_by: u8,
        pubkey_prefix_length: u8,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<RemoteNeighboursResult, FfiError> {
        let (public_key, priority, allow_flood_fallback) = (
            target.public_key,
            prio(target.is_background),
            target.allow_flood_fallback,
        );
        self.run_remote_admin(
            clock,
            cancel,
            |op_id| match page {
                Some(p) => Ei::BinaryQuery {
                    op_id,
                    public_key,
                    request: Bq::Neighbours {
                        count: p.count,
                        offset: p.offset,
                        order_by,
                        pubkey_prefix_length,
                        priority,
                    },
                    allow_flood_fallback,
                },
                None => Ei::FetchAllRemoteNeighbours {
                    op_id,
                    public_key,
                    order_by,
                    pubkey_prefix_length,
                    priority,
                    allow_flood_fallback,
                },
            },
            |r| match r {
                Ao::Neighbours(n) => Ok(RemoteNeighboursResult {
                    public_key_prefix: n.public_key_prefix.to_vec(),
                    tag: n.tag.to_vec(),
                    total_count: n.total_count,
                    neighbours: n.neighbours,
                    pages_fetched: 1,
                }),
                Ao::AllNeighbours {
                    total_count,
                    neighbours,
                    pages_fetched,
                } => Ok(RemoteNeighboursResult {
                    public_key_prefix: Vec::new(),
                    tag: Vec::new(),
                    total_count,
                    neighbours,
                    pages_fetched: u32::try_from(pages_fetched).unwrap_or(u32::MAX),
                }),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    pub async fn leave_room(
        &self,
        room_membership_id: UuidBytes,
        clock: EngineClock,
    ) -> Result<(), FfiError> {
        self.run_op(
            clock,
            None,
            |op_id| Ei::LeaveRoom {
                op_id,
                room_membership_id,
            },
            out_unit,
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn refresh_room_messages(
        &self,
        room_membership_id: UuidBytes,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<(), FfiError> {
        self.run_op(
            clock,
            cancel,
            |op_id| Ei::RefreshRoomMessages {
                op_id,
                room_membership_id,
            },
            out_unit,
        )
        .await
    }

    pub async fn send_room_message(
        &self,
        room_membership_id: UuidBytes,
        message_id: UuidBytes,
        text: String,
        clock: EngineClock,
    ) -> Result<(), FfiError> {
        self.run_op(
            clock,
            None,
            |op_id| Ei::SendRoomMessage {
                op_id,
                room_membership_id,
                message_id,
                text,
            },
            out_unit,
        )
        .await
    }

    pub async fn retry_room_message(
        &self,
        message_id: UuidBytes,
        clock: EngineClock,
    ) -> Result<(), FfiError> {
        self.run_op(
            clock,
            None,
            |op_id| Ei::RetryRoomMessage { op_id, message_id },
            out_unit,
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn discover_contact_path(
        &self,
        contact_id: UuidBytes,
        is_background: bool,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<PathInfo, FfiError> {
        self.run_remote_admin(
            clock,
            cancel,
            |op_id| Ei::DiscoverContactPath {
                op_id,
                contact_id,
                priority: prio(is_background),
            },
            |r| match r {
                Ao::PathDiscovered(p) => Ok(p.into()),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn mutate_contact(
        &self,
        contact_id: UuidBytes,
        action: ContactMutationAction,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<(), FfiError> {
        self.run_op(
            clock,
            cancel,
            |op_id| Ei::ContactMutation {
                op_id,
                contact_id,
                action,
            },
            out_unit,
        )
        .await
    }

    // -----------------------------------------------------------------------
    // Wave 5: Committed-DTO Returning Outbound Sends & Contact Mutations
    // -----------------------------------------------------------------------

    #[allow(clippy::too_many_arguments)]
    pub fn send_direct_message_returning(
        &self,
        message_id: UuidBytes,
        contact_id: ContactId,
        text: String,
        text_type: u8,
        reply_to_id: Option<UuidBytes>,
        is_resend: bool,
        is_single_attempt: bool,
        clock: EngineClock,
    ) -> Result<FfiMessageRecordV2, FfiError> {
        let input = Ei::EnqueueDirectMessage {
            message_id,
            contact_id: contact_id.0,
            text,
            text_type,
            reply_to_id,
            is_resend,
            is_single_attempt,
        };
        self.call_worker(WorkerFlags::NONE, Some(clock), move |store, state| {
            state.run_step(input, clock)?;
            let dto = store
                .fetch_message(message_id)?
                .ok_or_else(|| FfiError::NotFound {
                    detail: "committed direct message not found".into(),
                })?;
            Ok(dto.into())
        })
    }

    #[allow(clippy::too_many_arguments)]
    pub fn send_channel_message_returning(
        &self,
        message_id: UuidBytes,
        channel_id: ChannelId,
        text: String,
        text_type: u8,
        is_resend: bool,
        force_group_text: bool,
        clock: EngineClock,
    ) -> Result<FfiMessageRecordV2, FfiError> {
        let input = Ei::EnqueueChannelMessage {
            message_id,
            channel_id: channel_id.0,
            text,
            text_type,
            is_resend,
            force_group_text,
        };
        self.call_worker(WorkerFlags::NONE, Some(clock), move |store, state| {
            state.run_step(input, clock)?;
            let dto = store
                .fetch_message(message_id)?
                .ok_or_else(|| FfiError::NotFound {
                    detail: "committed channel message not found".into(),
                })?;
            Ok(dto.into())
        })
    }

    #[allow(clippy::too_many_arguments)]
    pub fn send_channel_datagram_returning(
        &self,
        message_id: UuidBytes,
        channel_id: ChannelId,
        payload_kind: MessagePayloadKind,
        media_blob: Vec<u8>,
        is_resend: bool,
        clock: EngineClock,
    ) -> Result<FfiMessageRecordV2, FfiError> {
        let input = Ei::EnqueueChannelDatagram {
            message_id,
            channel_id: channel_id.0,
            payload_kind,
            media_blob,
            is_resend,
        };
        self.call_worker(WorkerFlags::NONE, Some(clock), move |store, state| {
            state.run_step(input, clock)?;
            let dto = store
                .fetch_message(message_id)?
                .ok_or_else(|| FfiError::NotFound {
                    detail: "committed channel datagram message not found".into(),
                })?;
            Ok(dto.into())
        })
    }

    pub async fn post_room_message_returning(
        &self,
        room_membership_id: UuidBytes,
        message_id: UuidBytes,
        text: String,
        clock: EngineClock,
    ) -> Result<FfiRoomMessageRecordV2, FfiError> {
        self.run_op(
            clock,
            None,
            |op_id| Ei::SendRoomMessage {
                op_id,
                room_membership_id,
                message_id,
                text,
            },
            out_unit,
        )
        .await?;
        let dto = self
            .with_store(|s| Ok(s.fetch_room_message(message_id)?))?
            .ok_or_else(|| FfiError::NotFound {
                detail: "committed room message not found".into(),
            })?;
        Ok(dto.into())
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn mutate_contact_returning(
        &self,
        contact_id: ContactId,
        action: ContactMutationAction,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<Option<FfiContactRecordV2>, FfiError> {
        self.run_op(
            clock,
            cancel,
            |op_id| Ei::ContactMutation {
                op_id,
                contact_id: contact_id.0,
                action,
            },
            out_unit,
        )
        .await?;
        self.with_store(|s| {
            Ok(s.fetch_contact_without_avatar_by_id(contact_id.0)?
                .map(Into::into))
        })
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn fetch_sensor_settings(
        &self,
        target_id: UuidBytes,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<Vec<SensorSetting>, FfiError> {
        self.run_typed_remote_cli(target_id, Rco::FetchSensorSettings, clock, cancel, |out| {
            match out {
                Rcout::SensorSettings(settings) => Ok(settings),
                _ => Err(bad_resp()),
            }
        })
        .await
    }

    #[uniffi::method(default(verify_readback = true, cancel = None))]
    pub async fn set_sensor_setting(
        &self,
        target_id: UuidBytes,
        key: String,
        value: String,
        verify_readback: bool,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<SensorSetting, FfiError> {
        self.run_typed_remote_cli(
            target_id,
            Rco::SetSensorSetting {
                key,
                value,
                verify_readback,
            },
            clock,
            cancel,
            |out| match out {
                Rcout::SensorSetting(setting) => Ok(setting),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn fetch_remote_regions(
        &self,
        target_id: UuidBytes,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<Vec<RepeaterRegionEntry>, FfiError> {
        self.run_typed_remote_cli(
            target_id,
            Rco::FetchRegions,
            clock,
            cancel,
            |out| match out {
                Rcout::Regions(regions) => Ok(regions),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn fetch_remote_region_default_scope(
        &self,
        target_id: UuidBytes,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<ParsedDefaultScope, FfiError> {
        self.run_typed_remote_cli(
            target_id,
            Rco::FetchRegionDefaultScope,
            clock,
            cancel,
            |out| match out {
                Rcout::DefaultScope(scope) => Ok(scope),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn set_remote_region_flood(
        &self,
        target_id: UuidBytes,
        name: String,
        allow_flood: bool,
        save_to_flash: bool,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<RegionMutationOutcome, FfiError> {
        self.run_typed_remote_cli(
            target_id,
            Rco::SetRegionFlood {
                name,
                allow_flood,
                save_to_flash,
            },
            clock,
            cancel,
            |out| match out {
                Rcout::RegionMutated(outcome) => Ok(outcome),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn set_remote_region_default_scope(
        &self,
        target_id: UuidBytes,
        name: Option<String>,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<ParsedDefaultScope, FfiError> {
        self.run_typed_remote_cli(
            target_id,
            Rco::SetRegionDefaultScope { name },
            clock,
            cancel,
            |out| match out {
                Rcout::DefaultScope(scope) => Ok(scope),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn put_remote_region(
        &self,
        target_id: UuidBytes,
        name: String,
        parent_name: Option<String>,
        save_to_flash: bool,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<RegionMutationOutcome, FfiError> {
        self.run_typed_remote_cli(
            target_id,
            Rco::PutRegion {
                name,
                parent_name,
                save_to_flash,
            },
            clock,
            cancel,
            |out| match out {
                Rcout::RegionMutated(outcome) => Ok(outcome),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn remove_remote_region(
        &self,
        target_id: UuidBytes,
        name: String,
        clear_default_scope: bool,
        save_to_flash: bool,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<RegionRemoveOutcome, FfiError> {
        self.run_typed_remote_cli(
            target_id,
            Rco::RemoveRegion {
                name,
                clear_default_scope,
                save_to_flash,
            },
            clock,
            cancel,
            |out| match out {
                Rcout::RegionRemoved(outcome) => Ok(outcome),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn save_remote_regions(
        &self,
        target_id: UuidBytes,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<RegionMutationOutcome, FfiError> {
        self.run_typed_remote_cli(
            target_id,
            Rco::SaveRegions,
            clock,
            cancel,
            |out| match out {
                Rcout::RegionMutated(outcome) => Ok(outcome),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn get_room_guest_password(
        &self,
        target_id: UuidBytes,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<SecretString, FfiError> {
        self.run_typed_remote_cli(target_id, Rco::GetRoomGuestPassword, clock, cancel, |out| {
            match out {
                Rcout::GuestPassword(password) => Ok(password),
                _ => Err(bad_resp()),
            }
        })
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn set_room_guest_password(
        &self,
        target_id: UuidBytes,
        password: SecretString,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<(), FfiError> {
        self.run_typed_remote_cli(
            target_id,
            Rco::SetRoomGuestPassword { password },
            clock,
            cancel,
            |out| match out {
                Rcout::Unit => Ok(()),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn get_room_allow_read_only(
        &self,
        target_id: UuidBytes,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<bool, FfiError> {
        self.run_typed_remote_cli(target_id, Rco::GetRoomAllowReadOnly, clock, cancel, |out| {
            match out {
                Rcout::AllowReadOnly(allow) => Ok(allow),
                _ => Err(bad_resp()),
            }
        })
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn set_room_allow_read_only(
        &self,
        target_id: UuidBytes,
        allow: bool,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<(), FfiError> {
        self.run_typed_remote_cli(
            target_id,
            Rco::SetRoomAllowReadOnly { allow },
            clock,
            cancel,
            |out| match out {
                Rcout::Unit => Ok(()),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn change_remote_admin_password(
        &self,
        target_id: UuidBytes,
        new_password: SecretString,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<(), FfiError> {
        self.run_typed_remote_cli(
            target_id,
            Rco::ChangeAdminPassword { new_password },
            clock,
            cancel,
            |out| match out {
                Rcout::Unit => Ok(()),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn fetch_remote_clock(
        &self,
        target_id: UuidBytes,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<RemoteClockReading, FfiError> {
        self.run_typed_remote_cli(
            target_id,
            Rco::FetchRemoteClock,
            clock,
            cancel,
            |out| match out {
                Rcout::Clock(reading) => Ok(reading),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn sync_remote_clock(
        &self,
        target_id: UuidBytes,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<ClockSyncOutcome, FfiError> {
        self.run_typed_remote_cli(
            target_id,
            Rco::SyncRemoteClock,
            clock,
            cancel,
            |out| match out {
                Rcout::ClockSync(outcome) => Ok(outcome),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn force_remote_advert(
        &self,
        target_id: UuidBytes,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<RemoteAdvertOutcome, FfiError> {
        self.run_typed_remote_cli(
            target_id,
            Rco::ForceRemoteAdvert,
            clock,
            cancel,
            |out| match out {
                Rcout::Advert(outcome) => Ok(outcome),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn reboot_remote_node(
        &self,
        target_id: UuidBytes,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<(), FfiError> {
        self.run_typed_remote_cli(
            target_id,
            Rco::RebootRemoteNode,
            clock,
            cancel,
            |out| match out {
                Rcout::Unit => Ok(()),
                _ => Err(bad_resp()),
            },
        )
        .await
    }

    #[uniffi::method(default(cancel = None))]
    pub async fn power_off_remote_node(
        &self,
        target_id: UuidBytes,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<(), FfiError> {
        self.run_typed_remote_cli(
            target_id,
            Rco::PowerOffRemoteNode,
            clock,
            cancel,
            |out| match out {
                Rcout::Unit => Ok(()),
                _ => Err(bad_resp()),
            },
        )
        .await
    }
}
