use crate::contact_mutations::ContactMutationAction;
use crate::error::OpError;
use crate::link_types::{MeshRequestPriority, WriteError, WriteId};
use crate::local_radio_ops::{RadioCommandOutput, SimpleRadioOp};
use crate::node_config_planner::{
    ConfigImportPreview, ConfigImportStep, ConfigSections, NodeConfig,
};
use crate::region_discovery::RegionDiscoveryOutcome;
use crate::remote_admin::BinaryQueryRequest;
use crate::remote_login::LoginPasswordPersistence;
use crate::secret_store::{LoginPasswordSource, RemoteOpId};
use crate::settings::{SettingsCommand, SettingsOutput};
use crate::watchlist::{
    WatchlistFailureEntry, WatchlistPhase, WatchlistRefreshScope, WatchlistTargetOutcome,
};
use mc1_codecs::{
    ChannelSlotIndex, LinkGeneration, MonotonicMillis, PublicKey, RadioId, UnixSeconds,
};
use mc1_store::backup::dto::{BluetoothAddress, RadioEndpoint};
use mc1_store::codec::uuid_v4::UuidBytes;
use meshcore::OtherParamsConfig;
use meshcore::lpp::LppDataPoint;
use meshcore::{
    BatteryInfo, DiscoverResponse, MeshContact, Neighbour, NeighboursResponse, OwnerInfoResponse,
    PathInfo, StatusResponse, TelemetryResponse, TraceHashWidth, TraceInfo,
};
use zeroize::Zeroizing;

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Hash)]
pub struct DirtyScopes(u8);

impl DirtyScopes {
    pub const NONE: Self = Self(0);
    pub const MESSAGES: Self = Self(1 << 0);
    pub const CONTACTS: Self = Self(1 << 1);
    pub const CHANNELS: Self = Self(1 << 2);
    pub const ROOMS: Self = Self(1 << 3);
    pub const WATCHLIST: Self = Self(1 << 4);
    pub const DEVICES: Self = Self(1 << 5);
    pub const RX_LOG: Self = Self(1 << 6);
    pub const SETTINGS: Self = Self(1 << 7);
    pub const ALL: Self = Self(u8::MAX);

    pub const fn from_bits(bits: u8) -> Self {
        Self(bits)
    }

    pub const fn bits(self) -> u8 {
        self.0
    }

    pub const fn union(self, other: Self) -> Self {
        Self(self.0 | other.0)
    }

    pub const fn contains(self, other: Self) -> bool {
        (self.0 & other.0) == other.0
    }

    pub const fn is_empty(self) -> bool {
        self.0 == 0
    }
}

impl std::ops::BitOr for DirtyScopes {
    type Output = Self;

    fn bitor(self, rhs: Self) -> Self::Output {
        Self(self.0 | rhs.0)
    }
}

impl std::ops::BitOrAssign for DirtyScopes {
    fn bitor_assign(&mut self, rhs: Self) {
        self.0 |= rhs.0;
    }
}

#[derive(Clone, PartialEq, Eq, zeroize::Zeroize, zeroize::ZeroizeOnDrop)]
pub struct SecretString(String);

impl SecretString {
    pub fn new(value: impl Into<String>) -> Self {
        Self(value.into())
    }

    pub fn as_str(&self) -> &str {
        &self.0
    }

    pub fn is_empty(&self) -> bool {
        self.0.is_empty()
    }

    pub fn len(&self) -> usize {
        self.0.len()
    }
}

impl From<String> for SecretString {
    fn from(value: String) -> Self {
        Self(value)
    }
}

impl From<&str> for SecretString {
    fn from(value: &str) -> Self {
        Self(value.to_owned())
    }
}

impl std::fmt::Debug for SecretString {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("[REDACTED]")
    }
}

#[derive(Clone, PartialEq, Eq, zeroize::Zeroize, zeroize::ZeroizeOnDrop)]
pub struct PrivateKeyBytes(pub [u8; 64]);

impl std::fmt::Debug for PrivateKeyBytes {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("[REDACTED]")
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum WriteOutcome {
    Acked,
    CancelledBeforeSubmit,
    LinkRejectedBeforeSubmit,
    FailedAfterPossibleSubmit,
}

impl WriteOutcome {
    pub const fn to_write_result(self) -> Result<(), WriteError> {
        match self {
            Self::Acked => Ok(()),
            Self::CancelledBeforeSubmit | Self::LinkRejectedBeforeSubmit => {
                Err(WriteError::Rejected)
            }
            Self::FailedAfterPossibleSubmit => Err(WriteError::Failed),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct OtherParamsIntent {
    pub manual_add_contacts: Option<bool>,
    pub telemetry_mode_base: Option<u8>,
    pub telemetry_mode_location: Option<u8>,
    pub telemetry_mode_environment: Option<u8>,
    pub advertisement_location_policy: Option<u8>,
    pub multi_acks: Option<u8>,
}

impl OtherParamsIntent {
    pub const TELEMETRY_MODE_MASK: u8 = 0b11;

    pub const fn is_empty(&self) -> bool {
        self.manual_add_contacts.is_none()
            && self.telemetry_mode_base.is_none()
            && self.telemetry_mode_location.is_none()
            && self.telemetry_mode_environment.is_none()
            && self.advertisement_location_policy.is_none()
            && self.multi_acks.is_none()
    }

    #[must_use]
    pub fn normalized(self) -> Self {
        Self {
            manual_add_contacts: self.manual_add_contacts,
            telemetry_mode_base: self
                .telemetry_mode_base
                .map(|m| m & Self::TELEMETRY_MODE_MASK),
            telemetry_mode_location: self
                .telemetry_mode_location
                .map(|m| m & Self::TELEMETRY_MODE_MASK),
            telemetry_mode_environment: self
                .telemetry_mode_environment
                .map(|m| m & Self::TELEMETRY_MODE_MASK),
            advertisement_location_policy: self.advertisement_location_policy,
            multi_acks: self.multi_acks,
        }
    }

    pub fn apply_to(&self, current: OtherParamsConfig) -> OtherParamsConfig {
        let intent = self.normalized();
        OtherParamsConfig {
            manual_add_contacts: intent
                .manual_add_contacts
                .unwrap_or(current.manual_add_contacts),
            telemetry_mode_base: intent
                .telemetry_mode_base
                .unwrap_or(current.telemetry_mode_base),
            telemetry_mode_location: intent
                .telemetry_mode_location
                .unwrap_or(current.telemetry_mode_location),
            telemetry_mode_environment: intent
                .telemetry_mode_environment
                .unwrap_or(current.telemetry_mode_environment),
            advertisement_location_policy: intent
                .advertisement_location_policy
                .unwrap_or(current.advertisement_location_policy),
            multi_acks: intent.multi_acks.unwrap_or(current.multi_acks),
        }
    }
}
use std::collections::BTreeSet;

pub const RADIO_ERASE_REBOOT_GRACE_MS: u64 = 1_000;
pub(crate) const FLOOD_SCOPE_MIN_FIRMWARE_VERSION: u8 = 8;
pub(crate) const AUTO_ADD_MIN_FIRMWARE_VERSION: u8 = 9;
pub(crate) const CHANNEL_DATA_MIN_FIRMWARE_VERSION: u8 =
    mc1_codecs::media::CHANNEL_DATA_MIN_FIRMWARE_VERSION;
pub(crate) const UNSCOPED_FLOOD_SEND_MIN_FIRMWARE_VERSION: u8 = 12;
pub(crate) const RADIO_CLI_MIN_FIRMWARE_VERSION: u8 = 14;
pub const RESYNC_MAX_RETRY_ATTEMPTS: u8 = 3;
pub const RESYNC_RETRY_INTERVAL_MS: u64 = 2_000;
pub(crate) const POOL_BACKOFF_BASE_MS: u64 = 500;
pub(crate) const POOL_BACKOFF_MAX_RETRIES: u8 = 3;

pub(crate) const ADVERT_SYNC_DEBOUNCE_MS: u64 = 12_000;
pub(crate) const NO_CONTACT_WATERMARK: u32 = 0;
pub(crate) const INCREMENTAL_SINCE_OVERLAP_SECS: u32 = 1;
pub(crate) const CLOCK_DRIFT_SYNC_THRESHOLD_SECS: u32 = 5;
pub const CLOCK_SYNC_COOLDOWN_MS: u64 = 3_600_000;
pub(crate) const INBOUND_FUTURE_TIMESTAMP_TOLERANCE_SECS: u32 = 300;
pub(crate) const INBOUND_PAST_TIMESTAMP_TOLERANCE_SECS: u32 = 15_552_000;
pub(crate) const PENDING_REACTIONS_CAP: usize = 100;
pub(crate) const REACTION_CANDIDATE_QUERY_LIMIT: usize = 200;
pub(crate) const DATAGRAM_RX_CORRELATION_WINDOW_MS: i64 = 300_000;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct EngineClock {
    pub monotonic: MonotonicMillis,
    pub unix: UnixSeconds,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ConnectionPhase {
    Handshaking,
    Syncing,
    Ready,
    Retiring,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum FieldPatch<T> {
    #[default]
    Unchanged,
    Clear,
    Set(T),
}

impl<T> FieldPatch<T> {
    pub const fn is_unchanged(&self) -> bool {
        matches!(self, Self::Unchanged)
    }

    pub fn map<U>(self, f: impl FnOnce(T) -> U) -> FieldPatch<U> {
        match self {
            Self::Unchanged => FieldPatch::Unchanged,
            Self::Clear => FieldPatch::Clear,
            Self::Set(v) => FieldPatch::Set(f(v)),
        }
    }

    pub fn as_deref(&self) -> FieldPatch<&T::Target>
    where
        T: std::ops::Deref,
    {
        match self {
            Self::Unchanged => FieldPatch::Unchanged,
            Self::Clear => FieldPatch::Clear,
            Self::Set(v) => FieldPatch::Set(v.deref()),
        }
    }

    pub fn apply_to(self, current: Option<T>) -> Option<T> {
        match self {
            Self::Unchanged => current,
            Self::Clear => None,
            Self::Set(v) => Some(v),
        }
    }
}

impl From<FieldPatch<String>> for mc1_store::store::ContactNicknameUpdate {
    fn from(patch: FieldPatch<String>) -> Self {
        match patch {
            FieldPatch::Unchanged => Self::Unchanged,
            FieldPatch::Clear => Self::Clear,
            FieldPatch::Set(v) => Self::Set(v),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum LinkDropReason {
    ConnectionLost,
    AutoReconnecting,
    BondLost,
    PeerRemoved,
    LocalDisconnect,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RadioCapabilities {
    pub firmware_version: u8,
    pub firmware_version_string: String,
    pub manufacturer_name: String,
    pub max_contacts: u16,
    pub max_channels: u8,
    pub client_repeat: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum EngineConnectionState {
    Disconnected {
        generation: Option<LinkGeneration>,
        reason: Option<LinkDropReason>,
    },
    Handshaking {
        generation: LinkGeneration,
        endpoint: Option<RadioEndpoint>,
    },
    Syncing {
        generation: LinkGeneration,
        radio_id: RadioId,
        public_key: PublicKey,
        endpoint: Option<RadioEndpoint>,
        capabilities: RadioCapabilities,
    },
    Ready {
        generation: LinkGeneration,
        radio_id: RadioId,
        public_key: PublicKey,
        endpoint: Option<RadioEndpoint>,
        capabilities: RadioCapabilities,
    },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum PairingOutcome {
    Removed,
    Cancelled,
    Failed,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum SyncPhaseStatus {
    Clean,
    Skipped,
    Failed,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct SyncResult {
    pub contacts: SyncPhaseStatus,
    pub channels: SyncPhaseStatus,
    pub messages: SyncPhaseStatus,
    pub failed_channel_indices: Vec<u8>,
}

impl SyncResult {
    pub const fn is_connection_usable(&self) -> bool {
        matches!(self.contacts, SyncPhaseStatus::Clean)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct AdoptedContactMessages {
    pub contact_id: UuidBytes,
    pub newest_unread_message_id: Option<UuidBytes>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ContactWatermarkKind {
    None,
    Incremental(u32),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum IdentityReceiptFailure {
    StaleSource,
    DeviceError { code: u8 },
    FeatureDisabled,
    IdentityImportFailed,
}

impl std::fmt::Display for IdentityReceiptFailure {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::StaleSource => f.write_str("stale source"),
            Self::DeviceError { code } => write!(f, "device returned error code {code}"),
            Self::FeatureDisabled => f.write_str("feature disabled"),
            Self::IdentityImportFailed => f.write_str("identity import failed"),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DmSendBudget {
    pub direct_attempts: u8,
    pub flood_attempts: u8,
}

impl Default for DmSendBudget {
    fn default() -> Self {
        Self {
            direct_attempts: 4,
            flood_attempts: 1,
        }
    }
}

impl DmSendBudget {
    pub fn clamped(direct_attempts: u8, flood_attempts: u8) -> Self {
        Self {
            direct_attempts: direct_attempts.clamp(1, 4),
            flood_attempts: flood_attempts.min(4),
        }
    }

    pub const fn single_attempt() -> Self {
        Self {
            direct_attempts: 1,
            flood_attempts: 0,
        }
    }

    pub const fn total_attempts(self) -> u8 {
        self.direct_attempts.saturating_add(self.flood_attempts)
    }
}

#[derive(Debug, Clone, PartialEq)]
pub enum EngineInput {
    TransportConnected {
        endpoint: Option<RadioEndpoint>,
        utc_offset_secs: Option<i32>,
    },
    TransportDisconnected {
        generation: LinkGeneration,
        reason: LinkDropReason,
    },
    InboundFrame {
        generation: LinkGeneration,
        bytes: Vec<u8>,
    },
    WriteCompleted {
        generation: LinkGeneration,
        write_id: WriteId,
        outcome: WriteOutcome,
    },
    Tick,
    AppDidEnterBackground,
    AppWillEnterForeground {
        utc_offset_secs: Option<i32>,
    },
    DisconnectRequested {
        fail_pending_acks: bool,
    },
    ImportIdentityKey {
        private_key: PrivateKeyBytes,
    },
    TriggerFullSync {
        force_full_sync: bool,
    },
    SetActiveConversation {
        contact_id: Option<UuidBytes>,
        channel_id: Option<UuidBytes>,
    },
    SetTextRulesPreference(Option<mc1_store::store::TextRulesPreference>),
    RefreshBlockedNames,
    UpdateKnownRegions {
        regions: Vec<String>,
    },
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
        channel_id: UuidBytes,
        text: String,
        text_type: u8,
        is_resend: bool,
        force_group_text: bool,
    },
    EnqueueChannelDatagram {
        message_id: UuidBytes,
        channel_id: UuidBytes,
        payload_kind: mc1_store::backup::dto::MessagePayloadKind,
        media_blob: Vec<u8>,
        is_resend: bool,
    },
    EnqueueReaction {
        reaction_id: Option<UuidBytes>,
        target_message_id: UuidBytes,
        emoji: String,
        contact_id: Option<UuidBytes>,
        channel_id: Option<UuidBytes>,
        sender_name: String,
    },
    RetryReaction {
        reaction_id: UuidBytes,
    },
    DeleteReaction {
        reaction_id: UuidBytes,
    },
    BeginRadioErase {
        radio_id: RadioId,
        is_factory_reset: bool,
    },
    PairingRemoved {
        radio_id: RadioId,
        outcome: PairingOutcome,
    },
    ResumePendingRadioErases {
        pairing_ready: bool,
    },
    BackupImportCommitted,
    ProtectedDataWillBecomeUnavailable,
    ProtectedDataDidBecomeAvailable,
    SetRemoteFloodFallbackEnabled(bool),
    SetDmSendBudget {
        direct_attempts: u8,
        flood_attempts: u8,
    },
    LoginRemoteNode {
        op_id: RemoteOpId,
        public_key: PublicKey,
        role: u8,
        name: String,
        password: LoginPasswordSource,
        password_persistence: LoginPasswordPersistence,
        require_admin: bool,
        priority: MeshRequestPriority,
        use_flood_override: bool,
    },
    ConnectSensor {
        op_id: RemoteOpId,
        contact_id: UuidBytes,
        password: LoginPasswordSource,
        password_persistence: LoginPasswordPersistence,
        require_admin: bool,
        use_flood_override: bool,
    },
    LogoutRemoteNode {
        target_id: UuidBytes,
    },
    RemoveRemoteAdminTarget {
        target_id: UuidBytes,
    },
    SendRemoteCliCommand {
        op_id: RemoteOpId,
        target_id: UuidBytes,
        command: SecretString,
        timeout_ms: Option<u64>,
        accepts_any_response: bool,
    },
    SendContactCliCommand {
        op_id: RemoteOpId,
        contact_id: UuidBytes,
        command: SecretString,
        timeout_ms: Option<u64>,
    },
    ExecuteRemoteCli {
        op_id: RemoteOpId,
        target_id: UuidBytes,
        operation: RemoteCliOperation,
    },
    BinaryQuery {
        op_id: RemoteOpId,
        public_key: PublicKey,
        request: BinaryQueryRequest,
        allow_flood_fallback: bool,
    },
    FetchAllRemoteNeighbours {
        op_id: RemoteOpId,
        public_key: PublicKey,
        order_by: u8,
        pubkey_prefix_length: u8,
        priority: MeshRequestPriority,
        allow_flood_fallback: bool,
    },
    DiscoverContactPath {
        op_id: RemoteOpId,
        contact_id: UuidBytes,
        priority: MeshRequestPriority,
    },
    ContactMutation {
        op_id: RemoteOpId,
        contact_id: UuidBytes,
        action: ContactMutationAction,
    },
    JoinRoom {
        op_id: RemoteOpId,
        contact_id: UuidBytes,
        password: LoginPasswordSource,
        password_persistence: LoginPasswordPersistence,
        use_flood_override: bool,
    },
    ReconnectRoom {
        op_id: RemoteOpId,
        room_membership_id: UuidBytes,
        use_flood_override: bool,
    },
    LeaveRoom {
        op_id: RemoteOpId,
        room_membership_id: UuidBytes,
    },
    SendRoomMessage {
        op_id: RemoteOpId,
        room_membership_id: UuidBytes,
        message_id: UuidBytes,
        text: String,
    },
    RetryRoomMessage {
        op_id: RemoteOpId,
        message_id: UuidBytes,
    },
    SetActiveRoomMembership {
        room_membership_id: Option<UuidBytes>,
    },
    RefreshRoomMessages {
        op_id: RemoteOpId,
        room_membership_id: UuidBytes,
    },
    ClearWatchlistFailure {
        radio_id: RadioId,
        contact_id: UuidBytes,
    },
    StartWatchlistRefresh {
        scope: WatchlistRefreshScope,
    },
    CancelWatchlistRefresh,
    Settings {
        op_id: RemoteOpId,
        command: SettingsCommand,
    },
    ExportNodeConfig {
        op_id: RemoteOpId,
        sections: ConfigSections,
    },
    PreviewNodeConfigImport {
        op_id: RemoteOpId,
        config: Box<NodeConfig>,
        sections: ConfigSections,
    },
    ImportNodeConfig {
        op_id: RemoteOpId,
        config: Box<NodeConfig>,
        sections: ConfigSections,
    },
    DiscoverRegions {
        op_id: RemoteOpId,
        known_regions: Vec<String>,
        tag: u32,
    },
    CancelRegionDiscovery,
    SetChannel {
        op_id: RemoteOpId,
        channel_index: u8,
        name: String,
        secret: meshcore::Secret<[u8; 16]>,
    },
    ClearChannel {
        op_id: RemoteOpId,
        channel_index: u8,
    },
    DeleteChannel {
        op_id: RemoteOpId,
        radio_id: RadioId,
        channel_id: UuidBytes,
    },
    AddContact {
        op_id: RemoteOpId,
        contact: Box<MeshContact>,
    },
    SimpleRadioCommand {
        op_id: RemoteOpId,
        op: SimpleRadioOp,
    },
    ExecuteTrace {
        op_id: RemoteOpId,
        radio_id: RadioId,
        tag: u32,
        auth_code: u32,
        hash_width: TraceHashWidth,
        path: Vec<u8>,
        mode: TraceExecutionMode,
    },
    CancelEngineOp {
        op_id: RemoteOpId,
    },
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RemoteCliOperation {
    FetchSensorSettings,
    SetSensorSetting {
        key: String,
        value: String,
        verify_readback: bool,
    },
    FetchRegions,
    FetchRegionDefaultScope,
    SetRegionFlood {
        name: String,
        allow_flood: bool,
        save_to_flash: bool,
    },
    SetRegionDefaultScope {
        name: Option<String>,
    },
    PutRegion {
        name: String,
        parent_name: Option<String>,
        save_to_flash: bool,
    },
    RemoveRegion {
        name: String,
        clear_default_scope: bool,
        save_to_flash: bool,
    },
    SaveRegions,
    GetRoomGuestPassword,
    SetRoomGuestPassword {
        password: SecretString,
    },
    GetRoomAllowReadOnly,
    SetRoomAllowReadOnly {
        allow: bool,
    },
    ChangeAdminPassword {
        new_password: SecretString,
    },
    FetchRemoteClock,
    SyncRemoteClock,
    ForceRemoteAdvert,
    RebootRemoteNode,
    PowerOffRemoteNode,
}

impl RemoteCliOperation {
    pub const fn is_secret(&self) -> bool {
        matches!(
            self,
            Self::GetRoomGuestPassword
                | Self::SetRoomGuestPassword { .. }
                | Self::ChangeAdminPassword { .. }
        )
    }

    pub const fn returns_secret(&self) -> bool {
        matches!(self, Self::GetRoomGuestPassword)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RemoteCliOutput {
    Unit,
    SensorSettings(Vec<crate::remote_parsers::SensorSetting>),
    SensorSetting(crate::remote_parsers::SensorSetting),
    Regions(Vec<crate::remote_parsers::RepeaterRegionEntry>),
    DefaultScope(crate::remote_parsers::ParsedDefaultScope),
    RegionMutated(crate::remote_parsers::RegionMutationOutcome),
    RegionRemoved(crate::remote_parsers::RegionRemoveOutcome),
    GuestPassword(SecretString),
    AllowReadOnly(bool),
    Clock(crate::remote_parsers::RemoteClockReading),
    ClockSync(crate::remote_parsers::ClockSyncOutcome),
    Advert(crate::remote_parsers::RemoteAdvertOutcome),
}

impl RemoteCliOutput {
    pub fn zeroize_secrets(&mut self) {
        if let Self::GuestPassword(secret) = self {
            use zeroize::Zeroize;
            secret.zeroize();
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum TraceExecutionMode {
    PathTrace,
    ZeroHopPing,
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum TraceExecutionOutput {
    TraceData {
        trace: TraceInfo,
        round_trip_ms: u32,
    },
    SnrObserved {
        tag: u32,
        local_snr: f64,
        remote_snr: Option<f64>,
        round_trip_ms: u32,
    },
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RemoteLoginOutcome {
    pub id: UuidBytes,
    pub scope: mc1_store::SecretScope,
    pub is_admin: bool,
    pub permission_level: u8,
    pub acl_permissions: u8,
    pub firmware_level: Option<u8>,
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct DecodedTelemetry {
    pub raw: TelemetryResponse,
    pub points: Vec<LppDataPoint>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RemoteNeighboursResult {
    pub public_key_prefix: Vec<u8>,
    pub tag: Vec<u8>,
    pub total_count: i16,
    pub neighbours: Vec<Neighbour>,
    pub pages_fetched: u32,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct AccessListEntry {
    pub public_key_prefix: [u8; 6],
    pub permissions: u8,
}

#[derive(Debug, Clone, PartialEq)]
pub enum RemoteAdminOutput {
    Status(StatusResponse),
    Telemetry {
        raw: TelemetryResponse,
        points: Vec<LppDataPoint>,
    },
    AvgMinMax {
        tag: [u8; 4],
        raw_data: Vec<u8>,
    },
    AccessList {
        tag: [u8; 4],
        entries: Vec<AccessListEntry>,
    },
    OwnerInfo(OwnerInfoResponse),
    Neighbours(NeighboursResponse),
    AllNeighbours {
        total_count: i16,
        neighbours: Vec<Neighbour>,
        pages_fetched: usize,
    },
    PathDiscovered(PathInfo),
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum TransportDirective {
    SendFrame {
        generation: LinkGeneration,
        write_id: WriteId,
        bytes: Zeroizing<Vec<u8>>,
    },
    CancelWrite {
        generation: LinkGeneration,
        write_id: WriteId,
    },
    TransportClose {
        generation: LinkGeneration,
    },
    PrepareForBackground,
    RemovePairing {
        radio_id: RadioId,
        bluetooth_address: Option<BluetoothAddress>,
    },
}

impl TransportDirective {
    pub const fn dirty_scopes(&self) -> DirtyScopes {
        DirtyScopes::NONE
    }
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum PushEvent {
    ConnectionStateChanged(EngineConnectionState),
    IdentityImportSucceeded {
        radio_id: RadioId,
        public_key: PublicKey,
    },
    IdentityImportFailed(IdentityReceiptFailure),
    ChannelSlotOccupantsChanged {
        radio_id: RadioId,
        changed_slots: BTreeSet<ChannelSlotIndex>,
    },
    MessagesRegionUpdated(Vec<UuidBytes>),
    HeardRepeatRecorded {
        message_id: UuidBytes,
        count: i64,
    },
    MessageStatusResolved {
        message_id: UuidBytes,
        status: mc1_store::backup::dto::MessageStatus,
        round_trip_time: Option<u32>,
        timestamp_updated: bool,
    },
    MessageRetrying {
        message_id: UuidBytes,
        attempt: u8,
        max_attempts: u8,
    },
    MessageResent {
        message_id: UuidBytes,
    },
    RoutingChanged {
        contact_id: UuidBytes,
    },
    RadioEraseDeferred {
        radio_id: RadioId,
    },
    SyncActivityStarted,
    SyncActivityEnded,
    SyncCompleted {
        radio_id: RadioId,
        result: SyncResult,
    },
    SyncExhausted {
        radio_id: RadioId,
        generation: LinkGeneration,
    },
    NewContactDiscovered {
        radio_id: RadioId,
        contact_id: UuidBytes,
        public_key: PublicKey,
        name: String,
        contact_type: u8,
        suppress_notification: bool,
    },
    ContactAdvertisementApplied {
        radio_id: RadioId,
        public_key: PublicKey,
    },
    OrphanDirectMessagesAdopted {
        radio_id: RadioId,
        adopted: Vec<AdoptedContactMessages>,
    },
    ContactsDeleted {
        radio_id: RadioId,
        contact_ids: Vec<UuidBytes>,
        clear_storage_full: bool,
    },
    NodeStorageFullChanged {
        radio_id: RadioId,
        is_full: bool,
    },
    InboundMessageCommitted {
        radio_id: RadioId,
        message_id: UuidBytes,
        contact_id: Option<UuidBytes>,
        channel_id: Option<UuidBytes>,
        suppress_notification: bool,
    },
    ReactionCommitted {
        radio_id: RadioId,
        message_id: UuidBytes,
        summary: String,
        contact_id: Option<UuidBytes>,
        channel_id: Option<UuidBytes>,
    },
    ReactionStatusResolved {
        radio_id: RadioId,
        reaction_id: UuidBytes,
        message_id: UuidBytes,
        status: mc1_store::backup::dto::ReactionStatus,
        summary: Option<String>,
        contact_id: Option<UuidBytes>,
        channel_id: Option<UuidBytes>,
    },
    ReactionDeleted {
        radio_id: RadioId,
        reaction_id: UuidBytes,
        message_id: UuidBytes,
        summary: Option<String>,
        contact_id: Option<UuidBytes>,
        channel_id: Option<UuidBytes>,
    },
    InboundCliResponse {
        radio_id: RadioId,
        sender_prefix: [u8; 6],
        text: String,
    },
    RoomMembershipUpdated {
        room_membership_id: UuidBytes,
        is_connected: bool,
        permission_level: u8,
    },
    RemoteAdminTargetUpdated {
        target_id: UuidBytes,
        is_connected: bool,
        permission_level: u8,
    },
    RoomMessageCommitted {
        radio_id: RadioId,
        room_membership_id: UuidBytes,
        message_id: UuidBytes,
        is_from_self: bool,
    },
    RoomMessageStatusUpdated {
        room_membership_id: UuidBytes,
        message_id: UuidBytes,
        status: mc1_store::backup::dto::RoomMessageStatus,
    },
    RoomConnectionRecovered {
        room_membership_id: UuidBytes,
    },
    WatchlistRefreshStarted {
        radio_id: RadioId,
        total: usize,
    },
    WatchlistPhaseChanged {
        radio_id: RadioId,
        contact_id: UuidBytes,
        phase: WatchlistPhase,
    },
    WatchlistTargetCompleted {
        radio_id: RadioId,
        contact_id: UuidBytes,
        outcome: WatchlistTargetOutcome,
        completed: usize,
        total: usize,
    },
    WatchlistFailuresUpdated {
        radio_id: RadioId,
        failures: Vec<WatchlistFailureEntry>,
    },
    WatchlistRefreshFinished {
        radio_id: RadioId,
        cancelled: bool,
        completed: usize,
        total: usize,
    },
    RadioWiFiChanged {
        radio_id: RadioId,
        reboot_pending: bool,
    },
    RoomMembershipRemoved {
        room_membership_id: UuidBytes,
    },
    RemoteAdminTargetRemoved {
        target_id: UuidBytes,
    },
    TraceSnrObserved {
        tag: u32,
        local_snr: f64,
        remote_snr: Option<f64>,
        radio_id: RadioId,
    },
    RxLogEntryRecorded {
        entry: Box<mc1_store::store::RxLogEntryDto>,
    },
    MeshBattery(BatteryInfo),
    MeshTraceData(TraceInfo),
    MeshDiscoverResponse(DiscoverResponse),
}

impl PushEvent {
    pub fn dirty_scopes(&self) -> DirtyScopes {
        match self {
            Self::SyncCompleted { .. } => {
                DirtyScopes::MESSAGES
                    | DirtyScopes::CONTACTS
                    | DirtyScopes::CHANNELS
                    | DirtyScopes::DEVICES
            }
            Self::NewContactDiscovered { .. }
            | Self::RoutingChanged { .. }
            | Self::ContactAdvertisementApplied { .. } => DirtyScopes::CONTACTS,
            Self::IdentityImportSucceeded { .. } | Self::RadioWiFiChanged { .. } => {
                DirtyScopes::DEVICES | DirtyScopes::SETTINGS
            }
            Self::ChannelSlotOccupantsChanged { .. } => {
                DirtyScopes::MESSAGES | DirtyScopes::CHANNELS | DirtyScopes::SETTINGS
            }
            Self::RadioEraseDeferred { .. } => DirtyScopes::ALL,
            Self::OrphanDirectMessagesAdopted { .. } => {
                DirtyScopes::MESSAGES | DirtyScopes::CONTACTS
            }
            Self::ContactsDeleted { .. } => {
                DirtyScopes::MESSAGES
                    | DirtyScopes::CONTACTS
                    | DirtyScopes::WATCHLIST
                    | DirtyScopes::ROOMS
                    | DirtyScopes::SETTINGS
            }
            Self::InboundMessageCommitted {
                contact_id,
                channel_id,
                ..
            }
            | Self::ReactionStatusResolved {
                contact_id,
                channel_id,
                ..
            }
            | Self::ReactionDeleted {
                contact_id,
                channel_id,
                ..
            } => {
                let mut scopes = DirtyScopes::MESSAGES;
                if contact_id.is_some() {
                    scopes |= DirtyScopes::CONTACTS;
                }
                if channel_id.is_some() {
                    scopes |= DirtyScopes::CHANNELS;
                }
                scopes
            }
            Self::ReactionCommitted { .. }
            | Self::MessagesRegionUpdated(_)
            | Self::HeardRepeatRecorded { .. }
            | Self::MessageStatusResolved { .. }
            | Self::MessageRetrying { .. }
            | Self::MessageResent { .. } => DirtyScopes::MESSAGES,
            Self::RoomMessageCommitted { .. }
            | Self::RoomMessageStatusUpdated { .. }
            | Self::RoomConnectionRecovered { .. }
            | Self::RoomMembershipUpdated { .. } => DirtyScopes::ROOMS,
            Self::RemoteAdminTargetUpdated { .. } => {
                DirtyScopes::ROOMS | DirtyScopes::WATCHLIST | DirtyScopes::SETTINGS
            }
            Self::WatchlistRefreshStarted { .. }
            | Self::WatchlistFailuresUpdated { .. }
            | Self::WatchlistRefreshFinished { .. } => DirtyScopes::WATCHLIST,
            Self::WatchlistTargetCompleted { .. } => DirtyScopes::CONTACTS | DirtyScopes::WATCHLIST,
            Self::RxLogEntryRecorded { .. } => DirtyScopes::RX_LOG,
            Self::RoomMembershipRemoved { .. } => DirtyScopes::ROOMS | DirtyScopes::SETTINGS,
            Self::RemoteAdminTargetRemoved { .. } => {
                DirtyScopes::ROOMS | DirtyScopes::WATCHLIST | DirtyScopes::SETTINGS
            }
            Self::ConnectionStateChanged(_)
            | Self::IdentityImportFailed(_)
            | Self::SyncActivityStarted
            | Self::SyncActivityEnded
            | Self::SyncExhausted { .. }
            | Self::NodeStorageFullChanged { .. }
            | Self::InboundCliResponse { .. }
            | Self::WatchlistPhaseChanged { .. }
            | Self::TraceSnrObserved { .. }
            | Self::MeshBattery(_)
            | Self::MeshTraceData(_)
            | Self::MeshDiscoverResponse(_) => DirtyScopes::NONE,
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub enum OpCompletion {
    RemoteOpRetryingViaFlood {
        op_id: RemoteOpId,
    },
    RemoteLoginCompleted {
        op_id: RemoteOpId,
        scope: mc1_store::SecretScope,
        record_id: Option<UuidBytes>,
        result: Result<RemoteLoginOutcome, OpError>,
    },
    RemoteCliCompleted {
        op_id: RemoteOpId,
        public_key: PublicKey,
        result: Result<String, OpError>,
    },
    TypedRemoteCliCompleted {
        op_id: RemoteOpId,
        public_key: PublicKey,
        result: Result<RemoteCliOutput, OpError>,
    },
    RemoteAdminCompleted {
        op_id: RemoteOpId,
        public_key: PublicKey,
        result: Result<RemoteAdminOutput, OpError>,
    },
    ContactMutationCompleted {
        op_id: RemoteOpId,
        contact_id: UuidBytes,
        result: Result<(), OpError>,
    },
    RoomSendAccepted {
        op_id: RemoteOpId,
        room_membership_id: UuidBytes,
        message_id: UuidBytes,
    },
    RoomSendRejected {
        op_id: RemoteOpId,
        room_membership_id: UuidBytes,
        message_id: UuidBytes,
        error: OpError,
    },
    RoomRefreshCompleted {
        op_id: RemoteOpId,
        room_membership_id: UuidBytes,
        result: Result<(), OpError>,
    },
    RoomLeft {
        op_id: RemoteOpId,
        room_membership_id: UuidBytes,
        result: Result<(), OpError>,
    },
    SettingsOpCompleted {
        op_id: RemoteOpId,
        result: Result<SettingsOutput, OpError>,
    },
    RadioCommandCompleted {
        op_id: RemoteOpId,
        result: Result<RadioCommandOutput, OpError>,
    },
    NodeConfigExported {
        op_id: RemoteOpId,
        result: Result<NodeConfig, OpError>,
    },
    NodeConfigImportPreviewed {
        op_id: RemoteOpId,
        result: Result<ConfigImportPreview, OpError>,
    },
    NodeConfigImportProgress {
        op_id: RemoteOpId,
        step: ConfigImportStep,
        current: usize,
        total: usize,
    },
    NodeConfigImported {
        op_id: RemoteOpId,
        result: Result<(), OpError>,
    },
    RegionDiscoveryCompleted {
        op_id: RemoteOpId,
        outcome: RegionDiscoveryOutcome,
    },
    TraceCompleted {
        op_id: RemoteOpId,
        result: Result<TraceExecutionOutput, OpError>,
    },
}

impl OpCompletion {
    pub fn op_id(&self) -> RemoteOpId {
        match self {
            Self::RemoteOpRetryingViaFlood { op_id }
            | Self::RemoteLoginCompleted { op_id, .. }
            | Self::RemoteCliCompleted { op_id, .. }
            | Self::TypedRemoteCliCompleted { op_id, .. }
            | Self::RemoteAdminCompleted { op_id, .. }
            | Self::ContactMutationCompleted { op_id, .. }
            | Self::RoomSendAccepted { op_id, .. }
            | Self::RoomSendRejected { op_id, .. }
            | Self::RoomRefreshCompleted { op_id, .. }
            | Self::RoomLeft { op_id, .. }
            | Self::SettingsOpCompleted { op_id, .. }
            | Self::RadioCommandCompleted { op_id, .. }
            | Self::NodeConfigExported { op_id, .. }
            | Self::NodeConfigImportPreviewed { op_id, .. }
            | Self::NodeConfigImportProgress { op_id, .. }
            | Self::NodeConfigImported { op_id, .. }
            | Self::RegionDiscoveryCompleted { op_id, .. }
            | Self::TraceCompleted { op_id, .. } => *op_id,
        }
    }

    pub fn completion_op_id(&self) -> Option<RemoteOpId> {
        match self {
            Self::RemoteOpRetryingViaFlood { .. } | Self::NodeConfigImportProgress { .. } => None,
            _ => Some(self.op_id()),
        }
    }

    pub fn dirty_scopes(&self) -> DirtyScopes {
        match self {
            Self::RoomRefreshCompleted { .. } | Self::RoomLeft { .. } => DirtyScopes::ROOMS,
            Self::RemoteAdminCompleted { result, .. } => {
                if result.is_ok() {
                    DirtyScopes::CONTACTS | DirtyScopes::WATCHLIST
                } else {
                    DirtyScopes::NONE
                }
            }
            Self::ContactMutationCompleted { result, .. } => {
                if result.is_ok() {
                    DirtyScopes::MESSAGES
                        | DirtyScopes::CONTACTS
                        | DirtyScopes::WATCHLIST
                        | DirtyScopes::ROOMS
                        | DirtyScopes::SETTINGS
                } else {
                    DirtyScopes::NONE
                }
            }
            Self::SettingsOpCompleted {
                result: Ok(SettingsOutput::TelemetryBaseGrantsRepaired(ids)),
                ..
            } if !ids.is_empty() => DirtyScopes::CONTACTS,
            Self::NodeConfigImported { .. } => {
                DirtyScopes::CONTACTS
                    | DirtyScopes::CHANNELS
                    | DirtyScopes::DEVICES
                    | DirtyScopes::SETTINGS
            }
            _ => DirtyScopes::NONE,
        }
    }
}

#[allow(clippy::large_enum_variant)]
#[derive(Debug, Clone, PartialEq)]
pub enum EngineEffect {
    Transport(TransportDirective),
    Push(PushEvent),
    Op(OpCompletion),
    Dirty(DirtyScopes),
}

impl From<TransportDirective> for EngineEffect {
    fn from(directive: TransportDirective) -> Self {
        Self::Transport(directive)
    }
}

impl From<PushEvent> for EngineEffect {
    fn from(event: PushEvent) -> Self {
        Self::Push(event)
    }
}

impl From<OpCompletion> for EngineEffect {
    fn from(completion: OpCompletion) -> Self {
        Self::Op(completion)
    }
}

impl EngineEffect {
    pub fn completion_op_id(&self) -> Option<RemoteOpId> {
        match self {
            Self::Op(op) => op.completion_op_id(),
            Self::Transport(_) | Self::Push(_) | Self::Dirty(_) => None,
        }
    }

    pub fn dirty_scopes(&self) -> DirtyScopes {
        match self {
            Self::Transport(d) => d.dirty_scopes(),
            Self::Push(e) => e.dirty_scopes(),
            Self::Op(o) => o.dirty_scopes(),
            Self::Dirty(scopes) => *scopes,
        }
    }
}
