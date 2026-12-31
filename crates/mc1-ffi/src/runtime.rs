use crate::custom_types::UuidBytes;
use crate::error::{FfiError, lock_unpoisoned};
use crate::mutations::{
    EngineStoreMutation, PureStoreMutation, ensure_not_active_bluetooth_method,
    execute_engine_store_mutation, execute_pure_store_mutation,
};
use crate::observer::{
    AtomicLockEpoch, EventDispatcher, InvalidationHint, LockEpoch, Mc1EventObserver,
    QueuedCompletion,
};
use crate::ops::{FfiConfigImportProgressObserver, FfiFloodRetryObserver};
use crate::secret_worker::{DEFAULT_SECRET_FLUSH_WAIT_TIMEOUT, DecoupledSecretStore};
use mc1_app::{
    AppEngine, DirtyScopes, EngineClock, EngineEffect, EngineInput, OpCompletion, PushEvent,
    RemoteOpId, SecretScope, SecretStore, SecretStoreError, SecretString, TransportDirective,
    is_secret_cli_command,
};
use mc1_codecs::{MonotonicMillis, PublicKey, RadioId, UnixSeconds};
use mc1_store::backup::dto::{BluetoothAddress, DeviceDto, RadioEndpoint};
use mc1_store::db::{CheckpointReport, SqliteStore, StoragePaths};
use std::collections::{BTreeMap, BTreeSet, VecDeque};
use std::future::Future;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicU8, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex, RwLock, Weak, mpsc};
use std::task::{Context, Poll, Waker};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};
use zeroize::Zeroize;

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiSecretLoadResult {
    Found { secret_utf8: Vec<u8> },
    NotFound,
    DeviceLocked,
    IoError { message: String },
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiSecretWriteResult {
    Ok,
    DeviceLocked,
    IoError { message: String },
}

impl From<FfiSecretWriteResult> for Result<(), SecretStoreError> {
    fn from(res: FfiSecretWriteResult) -> Self {
        match res {
            FfiSecretWriteResult::Ok => Ok(()),
            FfiSecretWriteResult::DeviceLocked => Err(SecretStoreError::DeviceLocked),
            FfiSecretWriteResult::IoError { message } => {
                Err(SecretStoreError::StorageUnavailable(message))
            }
        }
    }
}

fn utf8_secret(bytes: Vec<u8>, label: &str) -> Result<SecretString, FfiError> {
    String::from_utf8(bytes)
        .map(SecretString::new)
        .map_err(|err| {
            err.into_bytes().zeroize();
            FfiError::InvalidArgument {
                detail: format!("{label} must be valid UTF-8"),
            }
        })
}

impl From<FfiSecretLoadResult> for Result<Option<SecretString>, SecretStoreError> {
    fn from(res: FfiSecretLoadResult) -> Self {
        match res {
            FfiSecretLoadResult::Found { secret_utf8 } => utf8_secret(secret_utf8, "secret")
                .map(Some)
                .map_err(|_| SecretStoreError::StorageUnavailable("non-utf8 secret".to_owned())),
            FfiSecretLoadResult::NotFound => Ok(None),
            FfiSecretLoadResult::DeviceLocked => Err(SecretStoreError::DeviceLocked),
            FfiSecretLoadResult::IoError { message } => {
                Err(SecretStoreError::StorageUnavailable(message))
            }
        }
    }
}

#[uniffi::export(with_foreign)]
pub trait FfiSecretStore: Send + Sync {
    fn load_secret(&self, scope: SecretScope, public_key: PublicKey) -> FfiSecretLoadResult;
    fn save_secret(
        &self,
        scope: SecretScope,
        public_key: PublicKey,
        secret_utf8: Vec<u8>,
    ) -> FfiSecretWriteResult;
    fn delete_secret(&self, scope: SecretScope, public_key: PublicKey) -> FfiSecretWriteResult;
}

fn is_lock_gated_input(input: &EngineInput) -> bool {
    use EngineInput as I;
    match input {
        I::ImportIdentityKey { .. }
        | I::LoginRemoteNode { .. }
        | I::ConnectSensor { .. }
        | I::JoinRoom { .. }
        | I::ReconnectRoom { .. }
        | I::PreviewNodeConfigImport { .. }
        | I::ImportNodeConfig { .. } => true,
        I::Settings { command, .. } => command.is_secret(),
        I::ExportNodeConfig { sections, .. } => sections.node_identity || sections.channels,
        I::SendRemoteCliCommand { command, .. } | I::SendContactCliCommand { command, .. } => {
            is_secret_cli_command(command.as_str())
        }
        I::ExecuteRemoteCli { operation, .. } => operation.is_secret(),
        I::TransportConnected { .. }
        | I::TransportDisconnected { .. }
        | I::InboundFrame { .. }
        | I::WriteCompleted { .. }
        | I::Tick
        | I::AppDidEnterBackground
        | I::AppWillEnterForeground { .. }
        | I::DisconnectRequested { .. }
        | I::TriggerFullSync { .. }
        | I::SetActiveConversation { .. }
        | I::SetTextRulesPreference(_)
        | I::RefreshBlockedNames
        | I::UpdateKnownRegions { .. }
        | I::EnqueueDirectMessage { .. }
        | I::StageDirectMessageRetry { .. }
        | I::EnqueueChannelMessage { .. }
        | I::EnqueueChannelDatagram { .. }
        | I::EnqueueReaction { .. }
        | I::RetryReaction { .. }
        | I::DeleteReaction { .. }
        | I::BeginRadioErase { .. }
        | I::PairingRemoved { .. }
        | I::ResumePendingRadioErases { .. }
        | I::BackupImportCommitted
        | I::ProtectedDataWillBecomeUnavailable
        | I::ProtectedDataDidBecomeAvailable
        | I::SetRemoteFloodFallbackEnabled(_)
        | I::SetDmSendBudget { .. }
        | I::LogoutRemoteNode { .. }
        | I::RemoveRemoteAdminTarget { .. }
        | I::BinaryQuery { .. }
        | I::FetchAllRemoteNeighbours { .. }
        | I::DiscoverContactPath { .. }
        | I::ContactMutation { .. }
        | I::LeaveRoom { .. }
        | I::SendRoomMessage { .. }
        | I::RetryRoomMessage { .. }
        | I::SetActiveRoomMembership { .. }
        | I::RefreshRoomMessages { .. }
        | I::ClearWatchlistFailure { .. }
        | I::StartWatchlistRefresh { .. }
        | I::CancelWatchlistRefresh
        | I::DiscoverRegions { .. }
        | I::CancelRegionDiscovery
        | I::SetChannel { .. }
        | I::ClearChannel { .. }
        | I::DeleteChannel { .. }
        | I::AddContact { .. }
        | I::SimpleRadioCommand { .. }
        | I::ExecuteTrace { .. }
        | I::CancelEngineOp { .. } => false,
    }
}

fn is_secret_result_input(input: &EngineInput) -> bool {
    use EngineInput as I;
    match input {
        I::ExportNodeConfig { sections, .. } => sections.node_identity || sections.channels,
        I::Settings { command, .. } => command.is_secret(),
        I::SendRemoteCliCommand { command, .. } | I::SendContactCliCommand { command, .. } => {
            is_secret_cli_command(command.as_str())
        }
        I::ExecuteRemoteCli { operation, .. } => operation.is_secret(),
        I::TransportConnected { .. }
        | I::TransportDisconnected { .. }
        | I::InboundFrame { .. }
        | I::WriteCompleted { .. }
        | I::Tick
        | I::AppDidEnterBackground
        | I::AppWillEnterForeground { .. }
        | I::DisconnectRequested { .. }
        | I::ImportIdentityKey { .. }
        | I::TriggerFullSync { .. }
        | I::SetActiveConversation { .. }
        | I::SetTextRulesPreference(_)
        | I::RefreshBlockedNames
        | I::UpdateKnownRegions { .. }
        | I::EnqueueDirectMessage { .. }
        | I::StageDirectMessageRetry { .. }
        | I::EnqueueChannelMessage { .. }
        | I::EnqueueChannelDatagram { .. }
        | I::EnqueueReaction { .. }
        | I::RetryReaction { .. }
        | I::DeleteReaction { .. }
        | I::BeginRadioErase { .. }
        | I::PairingRemoved { .. }
        | I::ResumePendingRadioErases { .. }
        | I::BackupImportCommitted
        | I::ProtectedDataWillBecomeUnavailable
        | I::ProtectedDataDidBecomeAvailable
        | I::SetRemoteFloodFallbackEnabled(_)
        | I::SetDmSendBudget { .. }
        | I::LoginRemoteNode { .. }
        | I::ConnectSensor { .. }
        | I::LogoutRemoteNode { .. }
        | I::RemoveRemoteAdminTarget { .. }
        | I::BinaryQuery { .. }
        | I::FetchAllRemoteNeighbours { .. }
        | I::DiscoverContactPath { .. }
        | I::ContactMutation { .. }
        | I::JoinRoom { .. }
        | I::ReconnectRoom { .. }
        | I::LeaveRoom { .. }
        | I::SendRoomMessage { .. }
        | I::RetryRoomMessage { .. }
        | I::SetActiveRoomMembership { .. }
        | I::RefreshRoomMessages { .. }
        | I::ClearWatchlistFailure { .. }
        | I::StartWatchlistRefresh { .. }
        | I::CancelWatchlistRefresh
        | I::PreviewNodeConfigImport { .. }
        | I::ImportNodeConfig { .. }
        | I::DiscoverRegions { .. }
        | I::CancelRegionDiscovery
        | I::SetChannel { .. }
        | I::ClearChannel { .. }
        | I::DeleteChannel { .. }
        | I::AddContact { .. }
        | I::SimpleRadioCommand { .. }
        | I::ExecuteTrace { .. }
        | I::CancelEngineOp { .. } => false,
    }
}

pub(crate) fn zeroize_secret_completion(op: &mut OpCompletion) {
    use mc1_app::{RemoteCliOutput, SettingsOutput};
    match op {
        OpCompletion::SettingsOpCompleted { result, .. } => {
            if let Ok(output) = result {
                match output {
                    SettingsOutput::CliReply(s) => s.zeroize(),
                    SettingsOutput::WiFiCredentials(creds) => {
                        creds.ssid.zeroize();
                        creds.password.zeroize();
                    }
                    SettingsOutput::Unit
                    | SettingsOutput::SelfInfo(_)
                    | SettingsOutput::DeviceGpsState(_)
                    | SettingsOutput::AutoAddConfig(_)
                    | SettingsOutput::PathHashMode(_)
                    | SettingsOutput::DefaultFloodScope(_)
                    | SettingsOutput::WiFiStatus(_)
                    | SettingsOutput::TelemetryBaseGrantsRepaired(_) => {}
                }
            }
        }
        OpCompletion::RemoteCliCompleted { result, .. } => {
            if let Ok(s) = result {
                s.zeroize();
            }
        }
        OpCompletion::TypedRemoteCliCompleted { result, .. } => {
            if let Ok(output) = result {
                match output {
                    RemoteCliOutput::GuestPassword(secret) => secret.zeroize(),
                    RemoteCliOutput::Unit
                    | RemoteCliOutput::SensorSettings(_)
                    | RemoteCliOutput::SensorSetting(_)
                    | RemoteCliOutput::Regions(_)
                    | RemoteCliOutput::DefaultScope(_)
                    | RemoteCliOutput::RegionMutated(_)
                    | RemoteCliOutput::RegionRemoved(_)
                    | RemoteCliOutput::AllowReadOnly(_)
                    | RemoteCliOutput::Clock(_)
                    | RemoteCliOutput::ClockSync(_)
                    | RemoteCliOutput::Advert(_) => {}
                }
            }
        }
        OpCompletion::NodeConfigExported { result, .. } => {
            if let Ok(cfg) = result {
                if let Some(private_key) = &mut cfg.private_key {
                    private_key.zeroize();
                }
                if let Some(channels) = &mut cfg.channels {
                    for ch in channels {
                        ch.secret.zeroize();
                    }
                }
            }
        }
        OpCompletion::RemoteOpRetryingViaFlood { .. }
        | OpCompletion::RemoteLoginCompleted { .. }
        | OpCompletion::RemoteAdminCompleted { .. }
        | OpCompletion::ContactMutationCompleted { .. }
        | OpCompletion::RoomSendAccepted { .. }
        | OpCompletion::RoomSendRejected { .. }
        | OpCompletion::RoomRefreshCompleted { .. }
        | OpCompletion::RoomLeft { .. }
        | OpCompletion::RadioCommandCompleted { .. }
        | OpCompletion::NodeConfigImportPreviewed { .. }
        | OpCompletion::NodeConfigImportProgress { .. }
        | OpCompletion::NodeConfigImported { .. }
        | OpCompletion::RegionDiscoveryCompleted { .. }
        | OpCompletion::TraceCompleted { .. } => {}
    }
}

struct OpSlot<T> {
    result: Option<Result<T, FfiError>>,
    completed: bool,
    waker: Option<Waker>,
}

impl<T> OpSlot<T> {
    fn resolve(slot: &Mutex<Self>, val: Result<T, FfiError>) {
        let waker = {
            let mut g = lock_unpoisoned(slot);
            if g.completed {
                return;
            }
            g.completed = true;
            g.result = Some(val);
            g.waker.take()
        };
        if let Some(w) = waker {
            w.wake();
        }
    }
}

pub(crate) struct OpFuture<T> {
    op_id: u64,
    slot: Arc<Mutex<OpSlot<T>>>,
    control: Arc<RuntimeControl>,
    cancel_on_drop: bool,
}

impl<T> Unpin for OpFuture<T> {}

impl<T> Future for OpFuture<T> {
    type Output = Result<T, FfiError>;
    fn poll(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Self::Output> {
        let mut g = lock_unpoisoned(&self.slot);
        if let Some(res) = g.result.take() {
            drop(g);
            self.cancel_on_drop = false;
            return Poll::Ready(res);
        }
        g.waker = Some(cx.waker().clone());
        Poll::Pending
    }
}

impl<T> Drop for OpFuture<T> {
    fn drop(&mut self) {
        if self.cancel_on_drop && !lock_unpoisoned(&self.slot).completed {
            self.control.cancel_pending_op(self.op_id);
        }
    }
}

struct PendingOp {
    secret_sensitive: bool,
    on_flood_retry: Option<Arc<dyn FfiFloodRetryObserver>>,
    on_config_progress: Option<Arc<dyn FfiConfigImportProgressObserver>>,
    complete: Box<dyn FnOnce(Result<OpCompletion, FfiError>) + Send>,
}

#[derive(uniffi::Object)]
pub struct FfiCancelToken {
    flag: Arc<AtomicBool>,
    on_cancel: Mutex<Vec<Box<dyn FnOnce() + Send>>>,
}

#[uniffi::export]
impl FfiCancelToken {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            flag: Arc::new(AtomicBool::new(false)),
            on_cancel: Mutex::new(Vec::new()),
        })
    }
    pub fn cancel(&self) {
        let cbs = {
            let mut g = lock_unpoisoned(&self.on_cancel);
            self.flag.store(true, Ordering::Release);
            std::mem::take(&mut *g)
        };
        for f in cbs {
            f();
        }
    }
    pub fn is_cancelled(&self) -> bool {
        self.flag.load(Ordering::Acquire)
    }
}

impl FfiCancelToken {
    pub(crate) fn flag(&self) -> &Arc<AtomicBool> {
        &self.flag
    }
    pub(crate) fn register_on_cancel(&self, cb: impl FnOnce() + Send + 'static) {
        let immediate = {
            let mut g = lock_unpoisoned(&self.on_cancel);
            if self.flag.load(Ordering::Acquire) {
                Some(Box::new(cb) as Box<dyn FnOnce() + Send>)
            } else {
                g.push(Box::new(cb));
                None
            }
        };
        if let Some(f) = immediate {
            f();
        }
    }
}

type CompletedOp = (PendingOp, Result<OpCompletion, FfiError>);
type ProgressCb = Box<dyn FnOnce() + Send>;
type WorkerCall = Box<dyn FnOnce(Result<(&SqliteStore, &mut WorkerState), FfiError>) + Send>;

#[derive(Clone, Copy, Default, PartialEq, Eq)]
pub(crate) struct WorkerFlags(u8);

impl WorkerFlags {
    pub(crate) const NONE: Self = Self(0);
    pub(crate) const PRIORITY: Self = Self(1 << 0);
    pub(crate) const LOCK_GATED: Self = Self(1 << 1);

    const fn contains(self, other: Self) -> bool {
        (self.0 & other.0) == other.0
    }
}

enum EngineCommand {
    Call {
        flags: WorkerFlags,
        run: WorkerCall,
    },
    StartOp {
        op_id: u64,
        input: EngineInput,
        clock: EngineClock,
    },
    CancelPendingOp {
        op_id: u64,
        clock: EngineClock,
    },
}

const BG_PENDING: u8 = 0;
const BG_CLAIMED: u8 = 1;
const BG_TIMED_OUT: u8 = 2;

pub(crate) struct RuntimeState {
    priority: VecDeque<EngineCommand>,
    normal: VecDeque<EngineCommand>,
    closed: bool,
    pub(crate) device_locked: bool,
    active_backup_commit_cancel: Option<Weak<AtomicBool>>,
    pending_bg_states: Vec<Weak<AtomicU8>>,
    pending_ops: BTreeMap<u64, PendingOp>,
    pub(crate) last_clock: EngineClock,
}

impl Default for RuntimeState {
    fn default() -> Self {
        Self {
            priority: VecDeque::new(),
            normal: VecDeque::new(),
            closed: false,
            device_locked: false,
            active_backup_commit_cancel: None,
            pending_bg_states: Vec::new(),
            pending_ops: BTreeMap::new(),
            last_clock: make_clock(1, 0),
        }
    }
}

impl RuntimeState {
    fn pop_next(&mut self) -> Option<EngineCommand> {
        self.priority
            .pop_front()
            .or_else(|| self.normal.pop_front())
    }

    fn has_pending_bg_prepare(&mut self) -> bool {
        self.pending_bg_states.retain(|weak| {
            weak.upgrade()
                .is_some_and(|state| state.load(Ordering::Acquire) == BG_PENDING)
        });
        !self.pending_bg_states.is_empty()
    }
}

struct ActiveBackupCommitGuard {
    control: Arc<RuntimeControl>,
}

impl Drop for ActiveBackupCommitGuard {
    fn drop(&mut self) {
        lock_unpoisoned(&self.control.state).active_backup_commit_cancel = None;
    }
}

#[derive(Default)]
pub(crate) struct RuntimeControl {
    pub(crate) state: Mutex<RuntimeState>,
    worker_cv: Condvar,
    lock_epoch: Arc<AtomicLockEpoch>,
}

impl RuntimeControl {
    fn close_and_drain(&self) {
        let (closed_calls, closed_ops): (Vec<WorkerCall>, Vec<CompletedOp>) = {
            let mut g = lock_unpoisoned(&self.state);
            g.closed = true;
            let mut calls = Vec::new();
            while let Some(cmd) = g.pop_next() {
                if let EngineCommand::Call { run, .. } = cmd {
                    calls.push(run);
                }
            }
            let ops = std::mem::take(&mut g.pending_ops)
                .into_values()
                .map(|p| (p, Err(FfiError::Closed)))
                .collect();
            self.worker_cv.notify_all();
            (calls, ops)
        };
        for run in closed_calls {
            run(Err(FfiError::Closed));
        }
        deliver_completed(closed_ops);
    }

    fn cancel_pending_op(&self, op_id: u64) {
        let removed =
            {
                let mut g = lock_unpoisoned(&self.state);
                let removed = g.pending_ops.remove(&op_id);
                if let Some(pos) = g.normal.iter().position(
                    |c| matches!(c, EngineCommand::StartOp { op_id: id, .. } if *id == op_id),
                ) {
                    g.normal.remove(pos);
                } else if !g.closed {
                    let clock = g.last_clock;
                    g.priority
                        .push_back(EngineCommand::CancelPendingOp { op_id, clock });
                    self.worker_cv.notify_one();
                }
                removed
            };
        if let Some(p) = removed {
            (p.complete)(Err(FfiError::Cancelled));
        }
    }
}

struct WorkerExitGuard {
    control: Arc<RuntimeControl>,
}

impl Drop for WorkerExitGuard {
    fn drop(&mut self) {
        self.control.close_and_drain();
    }
}

#[derive(uniffi::Object)]
pub struct Mc1Runtime {
    pub(crate) store: RwLock<Option<Arc<SqliteStore>>>,
    pub(crate) paths: StoragePaths,
    next_op_id: AtomicU64,
    connected_room_memberships: Arc<RwLock<BTreeMap<mc1_codecs::RadioId, BTreeSet<UuidBytes>>>>,
    connected_remote_admin_targets: Arc<RwLock<BTreeMap<mc1_codecs::RadioId, BTreeSet<UuidBytes>>>>,
    pub(crate) control: Arc<RuntimeControl>,
    pub(crate) dispatcher: Arc<EventDispatcher>,
    pub(crate) secret_worker: Arc<DecoupledSecretStore>,
    worker: Mutex<Option<JoinHandle<()>>>,
}

fn background_timeout_err() -> FfiError {
    FfiError::Storage {
        detail: "background preparation timed out waiting for engine worker".into(),
    }
}
fn make_clock(monotonic_ms: u64, unix_secs: u32) -> EngineClock {
    EngineClock {
        monotonic: MonotonicMillis(monotonic_ms),
        unix: UnixSeconds(unix_secs),
    }
}

fn partition_effects(
    effects: Vec<EngineEffect>,
    pending_ops: &mut BTreeMap<u64, PendingOp>,
    redact: bool,
    lock_epoch: LockEpoch,
) -> (
    Vec<TransportDirective>,
    Vec<PushEvent>,
    Vec<QueuedCompletion>,
    Vec<ProgressCb>,
    DirtyScopes,
) {
    let (mut transport, mut push, mut done, mut cbs, mut dirty) = (
        Vec::new(),
        Vec::with_capacity(effects.len()),
        Vec::new(),
        Vec::<ProgressCb>::new(),
        DirtyScopes::NONE,
    );
    for eff in effects {
        match eff {
            EngineEffect::Transport(dir) => transport.push(dir),
            EngineEffect::Push(ev) => push.push(ev),
            EngineEffect::Dirty(scopes) => dirty |= scopes,
            EngineEffect::Op(mut op) => match op {
                OpCompletion::RemoteOpRetryingViaFlood { op_id } => {
                    if let Some(cb) = pending_ops
                        .get(&op_id.0)
                        .and_then(|p| p.on_flood_retry.clone())
                    {
                        cbs.push(Box::new(move || cb.on_retrying_via_flood()));
                    }
                }
                OpCompletion::NodeConfigImportProgress {
                    op_id,
                    step,
                    current,
                    total,
                } => {
                    if let Some(cb) = pending_ops
                        .get(&op_id.0)
                        .and_then(|p| p.on_config_progress.clone())
                    {
                        let (cur, tot) = (
                            u32::try_from(current).unwrap_or(u32::MAX),
                            u32::try_from(total).unwrap_or(u32::MAX),
                        );
                        cbs.push(Box::new(move || cb.on_progress(step, cur, tot)));
                    }
                }
                _ => {
                    let op_id = op.op_id();
                    dirty |= op.dirty_scopes();
                    match pending_ops.remove(&op_id.0) {
                        Some(p) if p.secret_sensitive && redact => {
                            zeroize_secret_completion(&mut op);
                            done.push(QueuedCompletion::public(
                                p.complete,
                                Err(FfiError::DeviceLocked),
                            ));
                        }
                        Some(p) if p.secret_sensitive => {
                            done.push(QueuedCompletion::secret(p.complete, op, lock_epoch));
                        }
                        Some(p) => done.push(QueuedCompletion::public(p.complete, Ok(op))),
                        None => zeroize_secret_completion(&mut op),
                    }
                }
            },
        }
    }
    (transport, push, done, cbs, dirty)
}

fn deliver_completed(completed: Vec<CompletedOp>) {
    for (p, res) in completed {
        (p.complete)(res);
    }
}

pub(crate) struct WorkerState {
    pub(crate) engine: AppEngine,
    pub(crate) secret_worker: Arc<DecoupledSecretStore>,
    last_deadline: Option<u64>,
    connected_room_memberships: Arc<RwLock<BTreeMap<mc1_codecs::RadioId, BTreeSet<UuidBytes>>>>,
    connected_remote_admin_targets: Arc<RwLock<BTreeMap<mc1_codecs::RadioId, BTreeSet<UuidBytes>>>>,
    pub(crate) control: Arc<RuntimeControl>,
    pub(crate) dispatcher: Arc<EventDispatcher>,
}

impl WorkerState {
    fn sync_sessions(&self) {
        self.connected_room_memberships
            .write()
            .unwrap_or_else(|e| e.into_inner())
            .clone_from(self.engine.connected_room_memberships());
        self.connected_remote_admin_targets
            .write()
            .unwrap_or_else(|e| e.into_inner())
            .clone_from(self.engine.connected_remote_admin_targets());
    }

    pub(crate) fn finish_with_invalidations(
        &mut self,
        effects: Vec<EngineEffect>,
        mut extra_invalidations: Vec<InvalidationHint>,
        secret_wait_seq: u64,
    ) {
        self.sync_sessions();
        let active_radio_id = self.engine.active().and_then(|a| a.radio_id());
        let next = self.engine.next_deadline().map(|d| d.0);
        let (transport, push, completed, cbs, dirty) = {
            let mut g = lock_unpoisoned(&self.control.state);
            let redact = g.device_locked;
            let lock_epoch = self.control.lock_epoch.load();
            partition_effects(effects, &mut g.pending_ops, redact, lock_epoch)
        };
        if !dirty.is_empty() {
            extra_invalidations.push(InvalidationHint::new(active_radio_id, dirty));
        }
        let dl = if next != self.last_deadline {
            self.last_deadline = next;
            match next {
                Some(monotonic_ms) => crate::events::FfiDeadlineUpdate::At { monotonic_ms },
                None => crate::events::FfiDeadlineUpdate::Cleared,
            }
        } else {
            crate::events::FfiDeadlineUpdate::Unchanged
        };
        self.dispatcher.push_effects_scoped(
            transport,
            push,
            cbs,
            completed,
            extra_invalidations,
            dl,
            active_radio_id,
            secret_wait_seq,
        );
    }

    pub(crate) fn run_step(
        &mut self,
        input: EngineInput,
        clock: EngineClock,
    ) -> Result<(), FfiError> {
        let before_seq = self.secret_worker.current_write_seq();
        match self.engine.step(input, clock) {
            Ok(effects) => {
                let after_seq = self.secret_worker.current_write_seq();
                let wait_seq = if after_seq > before_seq { after_seq } else { 0 };
                self.finish_with_invalidations(effects, Vec::new(), wait_seq);
                Ok(())
            }
            Err(e) => {
                let after_seq = self.secret_worker.current_write_seq();
                let wait_seq = if after_seq > before_seq { after_seq } else { 0 };
                self.finish_with_invalidations(e.effects, Vec::new(), wait_seq);
                Err(e.error.into())
            }
        }
    }

    fn run_device_locked(&mut self, clock: EngineClock) -> Result<(), FfiError> {
        let (effects, res) = match self
            .engine
            .step(EngineInput::ProtectedDataWillBecomeUnavailable, clock)
        {
            Ok(effects) => (effects, Ok(())),
            Err(e) => (e.effects, Err(e.error.into())),
        };
        self.sync_sessions();
        let active_radio_id = self.engine.active().and_then(|a| a.radio_id());
        let next = self.engine.next_deadline().map(|d| d.0);
        self.last_deadline = next;
        let (transport, push, completed, _, dirty) = {
            let mut g = lock_unpoisoned(&self.control.state);
            let lock_epoch = self.control.lock_epoch.load();
            partition_effects(effects, &mut g.pending_ops, true, lock_epoch)
        };
        let invalidations = if dirty.is_empty() {
            Vec::new()
        } else {
            vec![InvalidationHint::new(active_radio_id, dirty)]
        };
        let dl = match next {
            Some(monotonic_ms) => crate::events::FfiDeadlineUpdate::At { monotonic_ms },
            None => crate::events::FfiDeadlineUpdate::Cleared,
        };
        self.dispatcher.push_effects_scoped(
            transport,
            push,
            Vec::new(),
            completed,
            invalidations,
            dl,
            active_radio_id,
            0,
        );
        res
    }
}

fn run_engine_worker(store: Arc<SqliteStore>, mut state: WorkerState) {
    use EngineCommand as C;
    let control = Arc::clone(&state.control);
    let _exit_guard = WorkerExitGuard {
        control: Arc::clone(&control),
    };
    loop {
        let (cmd, locked) = {
            let mut g = lock_unpoisoned(&control.state);
            while g.priority.is_empty() && g.normal.is_empty() && !g.closed {
                g = control.worker_cv.wait(g).unwrap_or_else(|p| p.into_inner());
            }
            let Some(c) = g.pop_next() else { break };
            (c, g.device_locked)
        };
        match cmd {
            C::Call { flags, run } => {
                if flags.contains(WorkerFlags::LOCK_GATED) && locked {
                    run(Err(FfiError::DeviceLocked));
                } else {
                    run(Ok((&store, &mut state)));
                }
            }
            C::StartOp {
                op_id,
                input,
                clock,
            } => {
                let err = if is_lock_gated_input(&input) && locked {
                    Some(FfiError::DeviceLocked)
                } else {
                    state.run_step(input, clock).err()
                };
                if let Some(err) = err
                    && let Some(p) = lock_unpoisoned(&control.state).pending_ops.remove(&op_id)
                {
                    state
                        .dispatcher
                        .push_completions(vec![QueuedCompletion::public(p.complete, Err(err))]);
                }
            }
            C::CancelPendingOp { op_id, clock } => {
                let _ = state.run_step(
                    EngineInput::CancelEngineOp {
                        op_id: RemoteOpId(op_id),
                    },
                    clock,
                );
            }
        }
    }
}

impl Mc1Runtime {
    pub(crate) fn ensure_open(&self) -> Result<(), FfiError> {
        if lock_unpoisoned(&self.control.state).closed {
            return Err(FfiError::Closed);
        }
        Ok(())
    }
    pub(crate) fn with_store<T>(
        &self,
        f: impl FnOnce(&SqliteStore) -> Result<T, FfiError>,
    ) -> Result<T, FfiError> {
        self.ensure_open()?;
        let guard = self.store.read().unwrap_or_else(|e| e.into_inner());
        let store = guard.as_ref().ok_or(FfiError::Closed)?;
        f(store)
    }
    pub(crate) fn with_registered_cancel_token<T>(
        &self,
        cancel: &Arc<FfiCancelToken>,
        f: impl FnOnce(&SqliteStore, &Arc<AtomicBool>) -> Result<T, FfiError>,
    ) -> Result<T, FfiError> {
        self.with_store(|store| {
            if cancel.is_cancelled() {
                return Err(FfiError::Cancelled);
            }
            let _cancel_guard = store.register_cancel_token(cancel.flag())?;
            self.ensure_open()?;
            f(store, cancel.flag())
        })
    }
    pub(crate) fn store_write_scoped<T>(
        &self,
        invalidation: impl FnOnce(&T) -> InvalidationHint,
        f: impl FnOnce(&SqliteStore) -> Result<T, FfiError>,
    ) -> Result<T, FfiError> {
        let out = self.with_store(f)?;
        let hint = invalidation(&out);
        if !hint.is_empty() {
            self.dispatcher.push_invalidation(hint);
        }
        Ok(out)
    }
    pub(crate) fn remove_bluetooth_method_on_worker(
        &self,
        address: BluetoothAddress,
    ) -> Result<Option<DeviceDto>, FfiError> {
        self.call_worker(WorkerFlags::NONE, None, move |store, state| {
            ensure_not_active_bluetooth_method(&state.engine, address)?;
            let updated = store.remove_bluetooth_method(address)?;
            if let Some(ref dev) = updated {
                state.dispatcher.push_invalidation(InvalidationHint::new(
                    Some(RadioId(dev.radio_id)),
                    DirtyScopes::DEVICES | DirtyScopes::SETTINGS,
                ));
            }
            Ok(updated)
        })
    }
    pub(crate) fn mutate_text_rules_on_worker<T: Send + 'static>(
        &self,
        f: impl FnOnce(&SqliteStore) -> Result<(T, bool), FfiError> + Send + 'static,
    ) -> Result<T, FfiError> {
        self.call_worker(WorkerFlags::NONE, None, move |store, state| {
            let (out, changed) = f(store)?;
            if changed {
                let clock = lock_unpoisoned(&state.control.state).last_clock;
                let pref = store.fetch_text_rules_preference()?;
                state.run_step(EngineInput::SetTextRulesPreference(Some(pref)), clock)?;
                state.dispatcher.push_dirty_scopes(DirtyScopes::SETTINGS);
            }
            Ok(out)
        })
    }
    pub(crate) fn call_worker<T: Send + 'static>(
        &self,
        flags: WorkerFlags,
        clock: Option<EngineClock>,
        f: impl FnOnce(&SqliteStore, &mut WorkerState) -> Result<T, FfiError> + Send + 'static,
    ) -> Result<T, FfiError> {
        let (tx, rx) = mpsc::sync_channel(1);
        {
            let mut g = lock_unpoisoned(&self.control.state);
            if let Some(c) = clock {
                g.last_clock = c;
            }
            if g.closed {
                return Err(FfiError::Closed);
            }
            if flags.contains(WorkerFlags::LOCK_GATED) && g.device_locked {
                return Err(FfiError::DeviceLocked);
            }
            let cmd = EngineCommand::Call {
                flags,
                run: Box::new(move |r| {
                    let _ = tx.send(r.and_then(|(s, w)| f(s, w)));
                }),
            };
            if flags.contains(WorkerFlags::PRIORITY) {
                g.priority.push_back(cmd);
            } else {
                g.normal.push_back(cmd);
            }
            self.control.worker_cv.notify_one();
        }
        rx.recv().map_err(|_| FfiError::Closed)?
    }

    pub(crate) fn run_backup_commit_on_worker<T: Send + 'static>(
        &self,
        now_unix: u32,
        cancel: &Arc<FfiCancelToken>,
        f: impl FnOnce(&SqliteStore) -> Result<T, FfiError> + Send + 'static,
    ) -> Result<T, FfiError> {
        {
            let g = lock_unpoisoned(&self.control.state);
            if g.closed {
                return Err(FfiError::Closed);
            }
            if g.device_locked {
                return Err(FfiError::DeviceLocked);
            }
        }
        if cancel.is_cancelled() {
            return Err(FfiError::Cancelled);
        }
        let cancel = Arc::clone(cancel);
        self.call_worker(WorkerFlags::LOCK_GATED, None, move |store, state| {
            // Register before re-checking closed/device_locked so concurrent lock or shutdown always cancels or is observed here.
            let _cancel_guard = store.register_cancel_token(cancel.flag())?;
            let _active_backup_guard = {
                let mut g = lock_unpoisoned(&state.control.state);
                if g.closed {
                    return Err(FfiError::Closed);
                }
                if g.device_locked {
                    return Err(FfiError::DeviceLocked);
                }
                if g.has_pending_bg_prepare() {
                    cancel.flag().store(true, Ordering::Release);
                    return Err(FfiError::Cancelled);
                }
                g.active_backup_commit_cancel = Some(Arc::downgrade(cancel.flag()));
                ActiveBackupCommitGuard {
                    control: Arc::clone(&state.control),
                }
            };
            if cancel.is_cancelled() {
                return Err(FfiError::Cancelled);
            }
            if state.engine.active().is_some() {
                return Err(FfiError::RadioConnected);
            }
            let out = match f(store) {
                Ok(out) => out,
                Err(FfiError::Cancelled) => {
                    let g = lock_unpoisoned(&state.control.state);
                    if g.closed {
                        return Err(FfiError::Closed);
                    }
                    if g.device_locked {
                        return Err(FfiError::DeviceLocked);
                    }
                    return Err(FfiError::Cancelled);
                }
                Err(err) => return Err(err),
            };
            let clock = make_clock(
                lock_unpoisoned(&state.control.state).last_clock.monotonic.0,
                now_unix,
            );
            state.run_step(EngineInput::BackupImportCommitted, clock)?;
            let pref = store.fetch_text_rules_preference()?;
            state.run_step(EngineInput::SetTextRulesPreference(Some(pref)), clock)?;
            state.dispatcher.push_dirty_scopes(DirtyScopes::ALL);
            Ok(out)
        })
    }

    pub(crate) fn alloc_op_id(&self) -> RemoteOpId {
        RemoteOpId(self.next_op_id.fetch_add(1, Ordering::Relaxed))
    }
    pub(crate) fn step_sync(&self, input: EngineInput, clock: EngineClock) -> Result<(), FfiError> {
        let flags = if is_lock_gated_input(&input) {
            WorkerFlags::LOCK_GATED
        } else {
            WorkerFlags::NONE
        };
        self.call_worker(flags, Some(clock), move |_, s| s.run_step(input, clock))
    }
    #[allow(clippy::too_many_arguments)]
    pub(crate) fn start_op<T: Send + 'static>(
        &self,
        op_id: RemoteOpId,
        input: EngineInput,
        clock: EngineClock,
        cancel: Option<Arc<FfiCancelToken>>,
        on_flood_retry: Option<Arc<dyn FfiFloodRetryObserver>>,
        on_config_progress: Option<Arc<dyn FfiConfigImportProgressObserver>>,
        extract: impl FnOnce(OpCompletion) -> Result<T, FfiError> + Send + 'static,
    ) -> OpFuture<T> {
        let (lock_gated, secret_sensitive) =
            (is_lock_gated_input(&input), is_secret_result_input(&input));
        let slot = Arc::new(Mutex::new(OpSlot {
            result: None,
            completed: false,
            waker: None,
        }));
        let mut cancel_on_drop = false;
        {
            let mut g = lock_unpoisoned(&self.control.state);
            g.last_clock = clock;
            if g.closed {
                OpSlot::resolve(&slot, Err(FfiError::Closed));
            } else if lock_gated && g.device_locked {
                OpSlot::resolve(&slot, Err(FfiError::DeviceLocked));
            } else if cancel.as_ref().is_some_and(|c| c.is_cancelled()) {
                OpSlot::resolve(&slot, Err(FfiError::Cancelled));
            } else {
                let slot_c = Arc::clone(&slot);
                g.pending_ops.insert(
                    op_id.0,
                    PendingOp {
                        secret_sensitive,
                        on_flood_retry,
                        on_config_progress,
                        complete: Box::new(move |r| OpSlot::resolve(&slot_c, r.and_then(extract))),
                    },
                );
                g.normal.push_back(EngineCommand::StartOp {
                    op_id: op_id.0,
                    input,
                    clock,
                });
                self.control.worker_cv.notify_one();
                cancel_on_drop = true;
            }
        }
        if cancel_on_drop && let Some(token) = cancel {
            let weak_ctrl = Arc::downgrade(&self.control);
            let id = op_id.0;
            token.register_on_cancel(move || {
                if let Some(ctrl) = weak_ctrl.upgrade() {
                    ctrl.cancel_pending_op(id);
                }
            });
        }
        OpFuture {
            op_id: op_id.0,
            slot,
            control: Arc::clone(&self.control),
            cancel_on_drop,
        }
    }
    pub(crate) fn connected_room_memberships_snapshot(
        &self,
    ) -> BTreeMap<mc1_codecs::RadioId, BTreeSet<UuidBytes>> {
        self.connected_room_memberships
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
    }
    pub(crate) fn connected_remote_admin_targets_snapshot(
        &self,
    ) -> BTreeMap<mc1_codecs::RadioId, BTreeSet<UuidBytes>> {
        self.connected_remote_admin_targets
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
    }
    pub(crate) fn from_store(
        store: Arc<SqliteStore>,
        paths: StoragePaths,
        observer: Arc<dyn Mc1EventObserver>,
        secret_store: Arc<dyn FfiSecretStore>,
        initial_device_locked: bool,
    ) -> Arc<Self> {
        let control = Arc::new(RuntimeControl {
            state: Mutex::new(RuntimeState {
                device_locked: initial_device_locked,
                ..RuntimeState::default()
            }),
            ..RuntimeControl::default()
        });
        let secret_worker = DecoupledSecretStore::start(
            secret_store,
            Arc::clone(&store),
            Arc::clone(&control),
            initial_device_locked,
        );
        let secret_adapter: Arc<dyn SecretStore> =
            Arc::clone(&secret_worker) as Arc<dyn SecretStore>;
        let mut engine = AppEngine::with_secret_store(Arc::clone(&store), secret_adapter);
        if let Ok(pref) = store.fetch_text_rules_preference() {
            let _ = engine.step(
                EngineInput::SetTextRulesPreference(Some(pref)),
                make_clock(0, 0),
            );
        }
        let last_deadline = engine.next_deadline().map(|d| d.0);
        let connected_room_memberships = Arc::new(RwLock::new(BTreeMap::new()));
        let connected_remote_admin_targets = Arc::new(RwLock::new(BTreeMap::new()));
        let dispatcher = Arc::new(EventDispatcher::start_with_secret_worker(
            observer,
            Arc::clone(&control.lock_epoch),
            Some(Arc::clone(&secret_worker)),
        ));
        let ws = WorkerState {
            engine,
            secret_worker: Arc::clone(&secret_worker),
            last_deadline,
            connected_room_memberships: Arc::clone(&connected_room_memberships),
            connected_remote_admin_targets: Arc::clone(&connected_remote_admin_targets),
            control: Arc::clone(&control),
            dispatcher: Arc::clone(&dispatcher),
        };
        let wstore = Arc::clone(&store);
        let handle = thread::spawn(move || run_engine_worker(wstore, ws));
        Arc::new(Self {
            store: RwLock::new(Some(store)),
            paths,
            next_op_id: AtomicU64::new(1),
            connected_room_memberships,
            connected_remote_admin_targets,
            control,
            dispatcher,
            secret_worker,
            worker: Mutex::new(Some(handle)),
        })
    }
}

#[doc(hidden)]
pub fn open_runtime_with_store(
    store: Arc<SqliteStore>,
    paths: StoragePaths,
    observer: Arc<dyn Mc1EventObserver>,
    secret_store: Arc<dyn FfiSecretStore>,
) -> Arc<Mc1Runtime> {
    Mc1Runtime::from_store(store, paths, observer, secret_store, false)
}

#[uniffi::export]
impl Mc1Runtime {
    #[uniffi::constructor(default(initial_device_locked = false))]
    pub fn open(
        db_dir: String,
        staging_dir: String,
        observer: Arc<dyn Mc1EventObserver>,
        secret_store: Arc<dyn FfiSecretStore>,
        initial_device_locked: bool,
    ) -> Result<Arc<Self>, FfiError> {
        let paths = StoragePaths::new(db_dir, staging_dir);
        let store = Arc::new(SqliteStore::open(paths.clone())?);
        Ok(Self::from_store(
            store,
            paths,
            observer,
            secret_store,
            initial_device_locked,
        ))
    }
    pub fn transport_connected(
        &self,
        endpoint: Option<RadioEndpoint>,
        utc_offset_secs: Option<i32>,
        monotonic_ms: u64,
        unix_secs: u32,
    ) -> Result<u64, FfiError> {
        let input = EngineInput::TransportConnected {
            endpoint,
            utc_offset_secs,
        };
        let clock = make_clock(monotonic_ms, unix_secs);
        self.call_worker(WorkerFlags::NONE, Some(clock), move |_, s| {
            s.run_step(input, clock)?;
            s.engine
                .active()
                .map(|a| a.generation().0)
                .ok_or_else(|| FfiError::InvalidState {
                    detail: "missing active generation after transport connect".into(),
                })
        })
    }
    pub fn apply_pure_store_mutation(&self, mutation: PureStoreMutation) -> Result<(), FfiError> {
        let hint = self.with_store(|s| execute_pure_store_mutation(s, mutation))?;
        self.dispatcher.push_invalidation(hint);
        Ok(())
    }
    pub fn apply_engine_mutation(
        &self,
        mutation: EngineStoreMutation,
        monotonic_ms: u64,
        unix_secs: u32,
    ) -> Result<(), FfiError> {
        let clock = make_clock(monotonic_ms, unix_secs);
        let wait_seq = self.call_worker(WorkerFlags::NONE, Some(clock), move |store, state| {
            let before_seq = state.secret_worker.current_write_seq();
            let (hint, effects) = execute_engine_store_mutation(
                store,
                &mut state.engine,
                &state.secret_worker,
                mutation,
                clock,
            )?;
            let after_seq = state.secret_worker.current_write_seq();
            let wait_seq = if after_seq > before_seq { after_seq } else { 0 };
            let extra = if hint.is_empty() {
                Vec::new()
            } else {
                vec![hint]
            };
            state.finish_with_invalidations(effects, extra, wait_seq);
            Ok(wait_seq)
        })?;
        if wait_seq > 0 {
            self.secret_worker
                .wait_flushed_up_to(wait_seq, DEFAULT_SECRET_FLUSH_WAIT_TIMEOUT);
        }
        Ok(())
    }
    pub fn clear_diagnostics_log_ring(&self) {
        crate::logging::clear_diagnostics_log_ring_lines();
    }
    pub fn set_rx_log_streaming_enabled(&self, enabled: bool) {
        self.dispatcher.set_rx_log_streaming_enabled(enabled);
    }
    pub fn cancel_background_work(&self) -> Result<(), FfiError> {
        let guard = match self.store.try_read() {
            Ok(guard) => guard,
            Err(std::sync::TryLockError::WouldBlock) => return Ok(()),
            Err(std::sync::TryLockError::Poisoned(err)) => err.into_inner(),
        };
        let store = guard.as_ref().ok_or(FfiError::Closed)?;
        Ok(store.signal_cancel_tokens()?)
    }
    pub fn prepare_for_background(
        &self,
        timeout_ms: u32,
        monotonic_ms: u64,
        unix_secs: u32,
    ) -> Result<CheckpointReport, FfiError> {
        let deadline = Instant::now() + Duration::from_millis(u64::from(timeout_ms));
        let clock = make_clock(monotonic_ms, unix_secs);
        let bg_state = Arc::new(AtomicU8::new(BG_PENDING));
        let worker_bg_state = Arc::clone(&bg_state);
        let (tx, rx) = mpsc::sync_channel(1);
        {
            let mut g = lock_unpoisoned(&self.control.state);
            g.last_clock = clock;
            if g.closed {
                return Err(FfiError::Closed);
            }
            if Instant::now() >= deadline {
                return Err(background_timeout_err());
            }
            // Interrupt an active worker-thread backup commit so this priority call does not stall until timeout.
            if let Some(flag) = g
                .active_backup_commit_cancel
                .as_ref()
                .and_then(Weak::upgrade)
            {
                flag.store(true, Ordering::Release);
            }
            let _ = g.has_pending_bg_prepare();
            g.pending_bg_states.push(Arc::downgrade(&bg_state));
            g.priority.push_back(EngineCommand::Call {
                flags: WorkerFlags::PRIORITY,
                run: Box::new(move |r| {
                    let res = r.and_then(|(store, s)| {
                        if Instant::now() >= deadline {
                            let _ = worker_bg_state.compare_exchange(
                                BG_PENDING,
                                BG_TIMED_OUT,
                                Ordering::AcqRel,
                                Ordering::Acquire,
                            );
                            return Err(background_timeout_err());
                        }
                        if worker_bg_state
                            .compare_exchange(
                                BG_PENDING,
                                BG_CLAIMED,
                                Ordering::AcqRel,
                                Ordering::Acquire,
                            )
                            .is_err()
                        {
                            return Err(background_timeout_err());
                        }
                        store.signal_cancel_tokens()?;
                        s.run_step(EngineInput::AppDidEnterBackground, clock)?;
                        let rem = deadline.saturating_duration_since(Instant::now());
                        Ok(store.prepare_for_background(rem)?)
                    });
                    let _ = tx.send(res);
                }),
            });
            self.control.worker_cv.notify_one();
        }
        match rx.recv_timeout(deadline.saturating_duration_since(Instant::now())) {
            Ok(res) => res,
            Err(mpsc::RecvTimeoutError::Timeout) => {
                if bg_state
                    .compare_exchange(
                        BG_PENDING,
                        BG_TIMED_OUT,
                        Ordering::AcqRel,
                        Ordering::Acquire,
                    )
                    .is_ok()
                {
                    Err(background_timeout_err())
                } else {
                    rx.recv().map_err(|_| FfiError::Closed)?
                }
            }
            Err(mpsc::RecvTimeoutError::Disconnected) => Err(FfiError::Closed),
        }
    }
    pub fn handle_device_locked(&self, monotonic_ms: u64, unix_secs: u32) -> Result<(), FfiError> {
        let clock = make_clock(monotonic_ms, unix_secs);
        let (tx, rx) = mpsc::sync_channel(1);
        let (rejected_calls, rejected_ops, closed) = {
            let mut g = lock_unpoisoned(&self.control.state);
            g.last_clock = clock;
            g.device_locked = true;
            self.control.lock_epoch.advance();
            if g.closed {
                (Vec::new(), Vec::new(), true)
            } else {
                let (mut kept, mut rej_calls, mut rej_ops) = (
                    VecDeque::with_capacity(g.normal.len()),
                    Vec::new(),
                    Vec::new(),
                );
                while let Some(cmd) = g.normal.pop_front() {
                    match cmd {
                        EngineCommand::Call { flags, run }
                            if flags.contains(WorkerFlags::LOCK_GATED) =>
                        {
                            rej_calls.push(run);
                        }
                        EngineCommand::StartOp { op_id, input, .. }
                            if is_lock_gated_input(&input) =>
                        {
                            if let Some(p) = g.pending_ops.remove(&op_id) {
                                rej_ops.push((p, Err(FfiError::DeviceLocked)));
                            }
                        }
                        other => kept.push_back(other),
                    }
                }
                g.normal = kept;
                g.priority.push_back(EngineCommand::Call {
                    flags: WorkerFlags::PRIORITY,
                    run: Box::new(move |r| {
                        let _ = tx.send(r.and_then(|(_, w)| {
                            lock_unpoisoned(&w.control.state).device_locked = true;
                            w.run_device_locked(clock)
                        }));
                    }),
                });
                self.control.worker_cv.notify_one();
                (rej_calls, rej_ops, false)
            }
        };
        // Signal cancel tokens before waiting on the worker so an active backup commit aborts instead of deadlocking.
        if let Some(s) = self
            .store
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
        {
            let _ = s.signal_cancel_tokens();
        }
        self.secret_worker.on_device_locked();
        self.dispatcher.scrub_secret_completions_on_lock();
        for run in rejected_calls {
            run(Err(FfiError::DeviceLocked));
        }
        deliver_completed(rejected_ops);
        if closed {
            return Err(FfiError::Closed);
        }
        rx.recv().map_err(|_| FfiError::Closed)?
    }
    pub fn notify_protected_data_available(&self) {
        let _ = self.call_worker(WorkerFlags::PRIORITY, None, |_, state| {
            let clock = {
                let mut g = lock_unpoisoned(&state.control.state);
                g.device_locked = false;
                state.control.lock_epoch.advance();
                g.last_clock
            };
            state.secret_worker.on_device_unlocked();
            let _ = state.run_step(EngineInput::ProtectedDataDidBecomeAvailable, clock);
            Ok(())
        });
    }
    pub fn shutdown(&self) {
        self.control.close_and_drain();
        if let Some(s) = self
            .store
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
        {
            let _ = s.signal_cancel_tokens();
        }
        {
            let mut worker = lock_unpoisoned(&self.worker);
            if worker
                .as_ref()
                .is_some_and(|t| t.thread().id() != thread::current().id())
                && let Some(t) = worker.take()
            {
                let _ = t.join();
            }
        }
        self.secret_worker.shutdown();
        self.dispatcher.shutdown();
        drop(self.store.write().unwrap_or_else(|e| e.into_inner()).take());
    }
}

impl Drop for Mc1Runtime {
    fn drop(&mut self) {
        self.shutdown();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn zeroize_secret_completion_scrubs_wifi_credentials() {
        let mut wifi_op = OpCompletion::SettingsOpCompleted {
            op_id: RemoteOpId(1),
            result: Ok(mc1_app::SettingsOutput::WiFiCredentials(
                mc1_app::RadioWiFiCredentials {
                    ssid: "MyHomeNet".into(),
                    password: SecretString::new("s3cr3t"),
                },
            )),
        };
        zeroize_secret_completion(&mut wifi_op);
        assert!(matches!(
            wifi_op,
            OpCompletion::SettingsOpCompleted {
                result: Ok(mc1_app::SettingsOutput::WiFiCredentials(ref c)),
                ..
            } if c.ssid.is_empty() && c.password.is_empty()
        ));

        let mut guest_pw_op = OpCompletion::TypedRemoteCliCompleted {
            op_id: RemoteOpId(2),
            public_key: PublicKey([0x33; 32]),
            result: Ok(mc1_app::RemoteCliOutput::GuestPassword(SecretString::new(
                "room-guest-secret",
            ))),
        };
        zeroize_secret_completion(&mut guest_pw_op);
        assert!(matches!(
            guest_pw_op,
            OpCompletion::TypedRemoteCliCompleted {
                result: Ok(mc1_app::RemoteCliOutput::GuestPassword(ref s)),
                ..
            } if s.is_empty()
        ));

        let mut cfg_op = OpCompletion::NodeConfigExported {
            op_id: RemoteOpId(3),
            result: Ok(mc1_app::NodeConfig {
                name: Some("Node".into()),
                private_key: Some(SecretString::new("deadbeef")),
                channels: Some(vec![mc1_app::NodeConfigChannel {
                    name: "Priv".into(),
                    secret: "00112233".into(),
                }]),
                ..mc1_app::NodeConfig::default()
            }),
        };
        zeroize_secret_completion(&mut cfg_op);
        assert!(matches!(
            cfg_op,
            OpCompletion::NodeConfigExported { result: Ok(ref c), .. }
                if c.private_key.as_ref().is_some_and(SecretString::is_empty)
                    && c.channels.as_ref().is_some_and(|chs| chs[0].secret.is_empty())
        ));

        for secret_op in [
            mc1_app::RemoteCliOperation::GetRoomGuestPassword,
            mc1_app::RemoteCliOperation::SetRoomGuestPassword {
                password: SecretString::new("g"),
            },
            mc1_app::RemoteCliOperation::ChangeAdminPassword {
                new_password: SecretString::new("a"),
            },
        ] {
            let input = EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(4),
                target_id: [0x44; 16],
                operation: secret_op,
            };
            assert!(is_lock_gated_input(&input));
            assert!(is_secret_result_input(&input));
        }
        for public_op in [
            mc1_app::RemoteCliOperation::FetchRegions,
            mc1_app::RemoteCliOperation::FetchSensorSettings,
            mc1_app::RemoteCliOperation::FetchRemoteClock,
        ] {
            let input = EngineInput::ExecuteRemoteCli {
                op_id: RemoteOpId(5),
                target_id: [0x44; 16],
                operation: public_op,
            };
            assert!(!is_lock_gated_input(&input));
            assert!(!is_secret_result_input(&input));
        }
    }

    struct NoopObserver;
    impl Mc1EventObserver for NoopObserver {
        fn on_events(&self, _batch: crate::observer::FfiEventBatch) {}
    }

    struct StubSecretStore {
        save_res: Mutex<FfiSecretWriteResult>,
        delete_res: Mutex<FfiSecretWriteResult>,
        delete_calls: AtomicU64,
        deleted_scopes: Mutex<Vec<(SecretScope, PublicKey)>>,
    }

    impl StubSecretStore {
        fn ok() -> Arc<Self> {
            Arc::new(Self {
                save_res: Mutex::new(FfiSecretWriteResult::Ok),
                delete_res: Mutex::new(FfiSecretWriteResult::Ok),
                delete_calls: AtomicU64::new(0),
                deleted_scopes: Mutex::new(Vec::new()),
            })
        }
    }

    impl FfiSecretStore for StubSecretStore {
        fn load_secret(&self, _scope: SecretScope, _public_key: PublicKey) -> FfiSecretLoadResult {
            FfiSecretLoadResult::NotFound
        }
        fn save_secret(
            &self,
            _scope: SecretScope,
            _public_key: PublicKey,
            mut secret_utf8: Vec<u8>,
        ) -> FfiSecretWriteResult {
            secret_utf8.zeroize();
            lock_unpoisoned(&self.save_res).clone()
        }
        fn delete_secret(&self, scope: SecretScope, public_key: PublicKey) -> FfiSecretWriteResult {
            self.delete_calls.fetch_add(1, Ordering::AcqRel);
            lock_unpoisoned(&self.deleted_scopes).push((scope, public_key));
            lock_unpoisoned(&self.delete_res).clone()
        }
    }

    fn open_test_runtime() -> (tempfile::TempDir, Arc<Mc1Runtime>) {
        let tmp = tempfile::tempdir().expect("tempdir");
        let db = tmp.path().join("db").to_string_lossy().into_owned();
        let st = tmp.path().join("staging").to_string_lossy().into_owned();
        let rt = Mc1Runtime::open(db, st, Arc::new(NoopObserver), StubSecretStore::ok(), false)
            .expect("open runtime");
        (tmp, rt)
    }

    fn block_on_future<F: Future>(fut: F) -> F::Output {
        struct Wake(Mutex<bool>, Condvar);
        impl std::task::Wake for Wake {
            fn wake(self: Arc<Self>) {
                *self.0.lock().unwrap() = true;
                self.1.notify_all();
            }
        }
        let wake = Arc::new(Wake(Mutex::new(false), Condvar::new()));
        let waker = Waker::from(Arc::clone(&wake));
        let mut cx = Context::from_waker(&waker);
        let mut pinned = std::pin::pin!(fut);
        loop {
            match pinned.as_mut().poll(&mut cx) {
                Poll::Ready(v) => return v,
                Poll::Pending => {
                    let mut ready = wake.0.lock().unwrap();
                    while !*ready {
                        ready = wake.1.wait(ready).unwrap();
                    }
                    *ready = false;
                }
            }
        }
    }

    #[test]
    fn secret_store_adapter_propagates_write_results_and_gates_delete_on_lock() {
        let tmp = tempfile::tempdir().expect("tempdir");
        let store = Arc::new(
            SqliteStore::open(StoragePaths::new(
                tmp.path().join("db"),
                tmp.path().join("staging"),
            ))
            .expect("open store"),
        );
        let stub = StubSecretStore::ok();
        let control = Arc::new(RuntimeControl::default());
        let adapter = DecoupledSecretStore::start_with_timeout(
            Arc::clone(&stub) as _,
            Arc::clone(&store),
            Arc::clone(&control),
            false,
            Duration::from_millis(200),
        );
        let pk = PublicKey([0x22; 32]);
        let secret = SecretString::new("admin-secret");

        // Save updates zeroizing cache immediately and flushes asynchronously via Secret Worker.
        assert!(
            adapter
                .save_secret(SecretScope::RemoteAdmin, pk, &secret)
                .is_ok()
        );
        assert_eq!(
            adapter
                .load_secret(SecretScope::RemoteAdmin, pk)
                .unwrap()
                .map(|s| s.as_str().to_owned()),
            Some("admin-secret".to_owned())
        );
        adapter.wait_flushed_up_to(adapter.current_write_seq(), Duration::from_secs(2));
        assert!(store.fetch_pending_secret_ops().unwrap().is_empty());

        // Delete removes from cache immediately and flushes asynchronously to host secret store.
        assert!(adapter.delete_secret(SecretScope::RoomMember, pk).is_ok());
        adapter.wait_flushed_up_to(adapter.current_write_seq(), Duration::from_secs(2));
        assert_eq!(stub.delete_calls.load(Ordering::Acquire), 1);
        assert_eq!(
            *lock_unpoisoned(&stub.deleted_scopes),
            vec![(SecretScope::RoomMember, pk)]
        );

        // Host DeviceLocked / IoError leaves op durably queued in local_pending_secret_ops for retry.
        *lock_unpoisoned(&stub.save_res) = FfiSecretWriteResult::DeviceLocked;
        assert!(
            adapter
                .save_secret(SecretScope::RemoteAdmin, pk, &secret)
                .is_ok()
        );
        adapter.wait_flushed_up_to(adapter.current_write_seq(), Duration::from_secs(2));
        assert_eq!(
            adapter.last_write_error(),
            Some(SecretStoreError::DeviceLocked)
        );
        assert_eq!(store.fetch_pending_secret_ops().unwrap().len(), 1);

        *lock_unpoisoned(&stub.save_res) = FfiSecretWriteResult::IoError {
            message: "keystore full".into(),
        };
        adapter.schedule_outbox_flush();
        adapter.wait_flushed_up_to(adapter.current_write_seq(), Duration::from_secs(2));
        assert_eq!(store.fetch_pending_secret_ops().unwrap().len(), 1);

        // Recover host writes and verify queued op drains.
        *lock_unpoisoned(&stub.save_res) = FfiSecretWriteResult::Ok;
        adapter.on_device_unlocked();
        adapter.wait_flushed_up_to(adapter.current_write_seq(), Duration::from_secs(2));
        assert!(store.fetch_pending_secret_ops().unwrap().is_empty());

        // Lock immediately zeroizes/clears cache and blocks both load and delete with zero foreign calls.
        let calls_before_lock = stub.delete_calls.load(Ordering::Acquire);
        lock_unpoisoned(&control.state).device_locked = true;
        adapter.on_device_locked();
        assert_eq!(adapter.cached_entry_count(), 0);
        assert!(matches!(
            adapter.load_secret(SecretScope::RemoteAdmin, pk),
            Err(SecretStoreError::DeviceLocked)
        ));
        assert!(matches!(
            adapter.delete_secret(SecretScope::RemoteAdmin, pk),
            Err(SecretStoreError::DeviceLocked)
        ));
        assert_eq!(stub.delete_calls.load(Ordering::Acquire), calls_before_lock);
        adapter.shutdown();
    }

    #[test]
    fn worker_exit_guard_drains_queued_calls_ops_and_wakes_backup_waiters_on_panic() {
        let (_tmp, rt) = open_test_runtime();
        let entered = Arc::new(std::sync::Barrier::new(2));
        let release = Arc::new(std::sync::Barrier::new(2));
        let (e2, r2) = (Arc::clone(&entered), Arc::clone(&release));
        let rt_panic = Arc::clone(&rt);
        let panic_thread = thread::spawn(move || {
            rt_panic.call_worker(
                WorkerFlags::NONE,
                Some(make_clock(10, 1_700_000_000)),
                move |_, _| -> Result<(), FfiError> {
                    e2.wait();
                    r2.wait();
                    panic!("simulated worker panic");
                },
            )
        });
        entered.wait();

        let rt_queued = Arc::clone(&rt);
        let queued_thread = thread::spawn(move || {
            rt_queued.call_worker(
                WorkerFlags::NONE,
                Some(make_clock(20, 1_700_000_000)),
                |_, _| Ok(()),
            )
        });

        let op_fut = rt.start_op(
            rt.alloc_op_id(),
            EngineInput::SimpleRadioCommand {
                op_id: RemoteOpId(99),
                op: mc1_app::SimpleRadioOp::GetBattery,
            },
            make_clock(25, 1_700_000_000),
            None,
            None,
            None,
            |_| Ok(()),
        );

        let rt_bg = Arc::clone(&rt);
        let bg_thread =
            thread::spawn(move || rt_bg.prepare_for_background(5_000, 30, 1_700_000_000));

        let dl = Instant::now() + Duration::from_secs(2);
        while (lock_unpoisoned(&rt.control.state).normal.len() < 2
            || lock_unpoisoned(&rt.control.state).priority.is_empty())
            && Instant::now() < dl
        {
            thread::yield_now();
        }
        assert!(lock_unpoisoned(&rt.control.state).normal.len() >= 2);
        assert!(!lock_unpoisoned(&rt.control.state).priority.is_empty());

        release.wait();

        assert!(matches!(
            panic_thread.join().unwrap(),
            Err(FfiError::Closed)
        ));
        assert!(matches!(
            queued_thread.join().unwrap(),
            Err(FfiError::Closed)
        ));
        assert!(matches!(block_on_future(op_fut), Err(FfiError::Closed)));
        assert!(matches!(bg_thread.join().unwrap(), Err(FfiError::Closed)));
        assert!(matches!(
            rt.call_worker(
                WorkerFlags::NONE,
                Some(make_clock(40, 1_700_000_000)),
                |_, _| Ok(())
            ),
            Err(FfiError::Closed)
        ));
        rt.shutdown();
    }

    #[test]
    fn prepare_for_background_bounds_worker_wait() {
        let (_tmp, rt) = open_test_runtime();

        let entered = Arc::new(std::sync::Barrier::new(2));
        let release = Arc::new((Mutex::new(false), Condvar::new()));
        let (e2, r2) = (Arc::clone(&entered), Arc::clone(&release));
        let rt_block = Arc::clone(&rt);
        let blocker = thread::spawn(move || {
            rt_block.call_worker(
                WorkerFlags::NONE,
                Some(make_clock(10, 1_700_000_000)),
                move |_, _| {
                    e2.wait();
                    let mut done = lock_unpoisoned(&r2.0);
                    while !*done {
                        done = r2.1.wait(done).unwrap_or_else(|p| p.into_inner());
                    }
                    Ok(())
                },
            )
        });
        entered.wait();

        let t0 = Instant::now();
        let err = rt.prepare_for_background(60, 20, 1_700_000_000);
        let elapsed = t0.elapsed();
        assert!(matches!(err, Err(FfiError::Storage { .. })));
        assert!(elapsed < Duration::from_millis(400));

        *lock_unpoisoned(&release.0) = true;
        release.1.notify_all();
        assert!(blocker.join().unwrap().is_ok());
        rt.shutdown();
    }

    #[test]
    fn pure_store_mutation_bypasses_blocked_engine_worker() {
        let (_tmp, rt) = open_test_runtime();
        let entered = Arc::new(std::sync::Barrier::new(2));
        let release = Arc::new((Mutex::new(false), Condvar::new()));
        let (e2, r2) = (Arc::clone(&entered), Arc::clone(&release));
        let rt_block = Arc::clone(&rt);
        let blocker = thread::spawn(move || {
            rt_block.call_worker(
                WorkerFlags::NONE,
                Some(make_clock(10, 1_700_000_000)),
                move |_, _| {
                    e2.wait();
                    let mut done = lock_unpoisoned(&r2.0);
                    while !*done {
                        done = r2.1.wait(done).unwrap_or_else(|p| p.into_inner());
                    }
                    Ok(())
                },
            )
        });
        entered.wait();

        rt.apply_pure_store_mutation(PureStoreMutation::SaveDebugLogEntries {
            entries: vec![mc1_store::uniffi_legacy::DebugLogEntryDto {
                id: [0xAB; 16],
                timestamp: 1_700_000_001.0,
                level: 1,
                subsystem: "test".into(),
                category: "direct".into(),
                message: "bypassed worker".into(),
            }],
        })
        .expect("pure SQLite mutation must complete while engine worker is blocked");
        assert_eq!(rt.count_debug_log_entries().unwrap(), 1);

        *lock_unpoisoned(&release.0) = true;
        release.1.notify_all();
        assert!(blocker.join().unwrap().is_ok());
        rt.shutdown();
    }

    #[test]
    fn runtime_shutdown_from_worker_thread_does_not_self_join() {
        let (_tmp, rt) = open_test_runtime();
        let rt_in_worker = Arc::clone(&rt);
        let res = rt.call_worker(
            WorkerFlags::NONE,
            Some(make_clock(10, 1_700_000_000)),
            move |_, _| {
                rt_in_worker.shutdown();
                Ok(())
            },
        );
        assert!(res.is_ok());
        assert!(lock_unpoisoned(&rt.control.state).closed);
        rt.shutdown();
    }

    #[test]
    fn apply_mutation_emits_single_observer_batch() {
        struct CountingObserver {
            batches: Mutex<Vec<crate::observer::FfiEventBatch>>,
            cv: Condvar,
        }
        impl Mc1EventObserver for CountingObserver {
            fn on_events(&self, batch: crate::observer::FfiEventBatch) {
                lock_unpoisoned(&self.batches).push(batch);
                self.cv.notify_all();
            }
        }
        let obs = Arc::new(CountingObserver {
            batches: Mutex::new(Vec::new()),
            cv: Condvar::new(),
        });
        let tmp = tempfile::tempdir().expect("tempdir");
        let db = tmp.path().join("db").to_string_lossy().into_owned();
        let st = tmp.path().join("staging").to_string_lossy().into_owned();
        let rt = Mc1Runtime::open(db, st, Arc::clone(&obs) as _, StubSecretStore::ok(), false)
            .expect("open runtime");
        let radio_id = mc1_codecs::RadioId([0x11; 16]);
        let contact_id = rt
            .with_store(|s| {
                s.save_device(&mc1_store::backup::dto::DeviceDto {
                    radio_id: radio_id.0,
                    public_key: vec![0xAA; 32],
                    node_name: "BatchRadio".into(),
                    firmware_version: 10,
                    firmware_version_string: "1.11.0".into(),
                    manufacturer_name: "MC".into(),
                    build_date: "2026-01-01".into(),
                    max_contacts: 100,
                    max_channels: 8,
                    frequency: 915_000,
                    bandwidth: 250_000,
                    spreading_factor: 10,
                    coding_rate: 5,
                    tx_power: 20,
                    max_tx_power: 22,
                    latitude: 0.0,
                    longitude: 0.0,
                    ble_pin: 123_456,
                    client_repeat: false,
                    path_hash_mode: 0,
                    default_flood_scope_name: None,
                    pre_repeat_frequency: None,
                    pre_repeat_bandwidth: None,
                    pre_repeat_spreading_factor: None,
                    pre_repeat_coding_rate: None,
                    manual_add_contacts: false,
                    auto_add_config: 0,
                    auto_add_max_hops: 0,
                    multi_acks: 0,
                    telemetry_mode_base: 0,
                    telemetry_mode_loc: 0,
                    telemetry_mode_env: 0,
                    advert_location_policy: 0,
                    last_connected_ms: 1_700_000_000_000,
                    last_contact_sync: 0,
                    pairing_state: mc1_store::backup::dto::PairingState::Paired,
                    ocv_preset: None,
                    applied_radio_preset_id: None,
                    custom_ocv_array_string: None,
                    endpoints: vec![],
                    known_regions: vec![],
                    config_updated_at_ms: 0,
                    user_updated_at_ms: 0,
                })?;
                let cid = s
                    .save_contact_from_frame(
                        radio_id.0,
                        &meshcore::MeshContact {
                            public_key: [0xBB; 32],
                            contact_type: meshcore::ContactType::Repeater,
                            flags: meshcore::ContactFlags(0),
                            out_path: meshcore::MeshPath::flood(),
                            advertised_name: "Hilltop".into(),
                            last_advertisement_secs: 0,
                            latitude_e6: 0,
                            longitude_e6: 0,
                            last_modified_secs: 0,
                        },
                    )?
                    .0;
                s.save_watchlist_failure(
                    radio_id.0,
                    cid,
                    mc1_store::store::WatchlistFailureKind::NoReply,
                    1_700_000_000,
                )?;
                Ok(cid)
            })
            .expect("seed store");

        rt.apply_engine_mutation(
            EngineStoreMutation::RemoveContactFromWatchlist {
                radio_id,
                contact_id,
            },
            100,
            1_700_000_000,
        )
        .expect("engine-coupled mutation");

        let wait_until = |pred: &dyn Fn(&[crate::observer::FfiEventBatch]) -> bool| {
            let dl = Instant::now() + Duration::from_secs(2);
            let mut g = lock_unpoisoned(&obs.batches);
            while !pred(&g) && Instant::now() < dl {
                let (ng, _) = obs
                    .cv
                    .wait_timeout(g, Duration::from_millis(50))
                    .unwrap_or_else(|p| p.into_inner());
                g = ng;
            }
            assert!(pred(&g), "timed out waiting for observer batch");
        };
        wait_until(&|bs| !bs.is_empty());

        rt.apply_pure_store_mutation(PureStoreMutation::ClearRxLogEntries { radio_id })
            .expect("sentinel mutation");
        wait_until(&|bs| {
            bs.iter()
                .any(|b| (b.dirty_scopes_bits & DirtyScopes::RX_LOG.bits()) != 0)
        });

        let g = lock_unpoisoned(&obs.batches);
        let sentinel_idx = g
            .iter()
            .position(|b| (b.dirty_scopes_bits & DirtyScopes::RX_LOG.bits()) != 0)
            .expect("sentinel batch");
        assert_eq!(sentinel_idx, 1);
        let want_dirty = (DirtyScopes::CONTACTS | DirtyScopes::WATCHLIST).bits();
        assert!(g[0].events.iter().any(|e| matches!(
            e,
            PushEvent::WatchlistFailuresUpdated { radio_id: rid, .. } if *rid == radio_id
        )));
        assert_eq!(g[0].dirty_scopes_bits & want_dirty, want_dirty);
        drop(g);
        rt.shutdown();
    }

    #[test]
    fn prepare_for_background_timeout_neither_cancels_tokens_nor_mutates_post_timeout() {
        let (_tmp, rt) = open_test_runtime();

        let store_cancel = Arc::new(AtomicBool::new(false));
        let store_arc = rt.store.read().unwrap().as_ref().cloned().unwrap();
        let _store_guard = store_arc.register_cancel_token(&store_cancel).unwrap();

        let entered = Arc::new(std::sync::Barrier::new(2));
        let release = Arc::new((Mutex::new(false), Condvar::new()));
        let (e2, r2) = (Arc::clone(&entered), Arc::clone(&release));
        let rt_block = Arc::clone(&rt);
        let blocker = thread::spawn(move || {
            rt_block.call_worker(
                WorkerFlags::NONE,
                Some(make_clock(10, 1_700_000_000)),
                move |_, _| {
                    e2.wait();
                    let mut done = lock_unpoisoned(&r2.0);
                    while !*done {
                        done = r2.1.wait(done).unwrap_or_else(|p| p.into_inner());
                    }
                    Ok(())
                },
            )
        });
        entered.wait();

        let err = rt.prepare_for_background(40, 20, 1_700_000_001);
        assert!(matches!(err, Err(FfiError::Storage { .. })));

        *lock_unpoisoned(&release.0) = true;
        release.1.notify_all();
        assert!(blocker.join().unwrap().is_ok());
        rt.call_worker(WorkerFlags::NONE, None, |_, _| Ok(()))
            .unwrap();
        assert!(
            !store_cancel.load(Ordering::Acquire),
            "timed-out prepare_for_background must not signal store cancel tokens"
        );

        assert_eq!(
            rt.prepare_for_background(500, 30, 1_700_000_002)
                .unwrap()
                .busy,
            0
        );
        assert!(store_cancel.load(Ordering::Acquire));
        drop(_store_guard);
        drop(store_arc);
        rt.shutdown();
    }

    #[test]
    fn shutdown_dekker_linearizability_closes_before_store_cancel_recheck() {
        let (_tmp, rt) = open_test_runtime();

        let pre = FfiCancelToken::new();
        pre.cancel();
        let fired = Arc::new(AtomicBool::new(false));
        let f2 = Arc::clone(&fired);
        pre.register_on_cancel(move || f2.store(true, Ordering::Release));
        assert!(fired.load(Ordering::Acquire));

        let entered_reader = Arc::new(std::sync::Barrier::new(2));
        let entered_reader_bg = Arc::clone(&entered_reader);
        let rt_shutdown = Arc::clone(&rt);

        let reader_guard = rt.store.read().unwrap_or_else(|e| e.into_inner());
        let shutdown_thread = thread::spawn(move || {
            entered_reader_bg.wait();
            rt_shutdown.shutdown();
        });
        entered_reader.wait();

        while !lock_unpoisoned(&rt.control.state).closed {
            thread::yield_now();
        }

        let late_cancel = FfiCancelToken::new();
        let store = reader_guard.as_ref().expect("store still held by reader");
        let late_guard = store.register_cancel_token(late_cancel.flag()).unwrap();
        assert!(
            matches!(rt.ensure_open(), Err(FfiError::Closed)),
            "post-registration ensure_open must observe closed even when store read lock was acquired pre-shutdown"
        );
        drop(late_guard);
        drop(reader_guard);
        shutdown_thread.join().unwrap();

        assert!(matches!(rt.cancel_background_work(), Err(FfiError::Closed)));
        let search_res = rt.search_global_messages(
            mc1_codecs::RadioId([1u8; 16]),
            "probe".to_owned(),
            crate::queries::FfiGlobalSearchScope {
                include_direct: true,
                include_channels: true,
                include_rooms: true,
            },
            10,
            FfiCancelToken::new(),
        );
        assert!(matches!(search_res, Err(FfiError::Closed)));
    }
}
