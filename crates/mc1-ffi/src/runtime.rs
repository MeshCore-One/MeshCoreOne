use crate::custom_types::{PublicKey32, UuidBytes};
use crate::error::{FfiError, lock_unpoisoned};
use crate::mutations::{
    FfiConversationMutationKey, FfiStoreMutation, execute_engine_store_mutation,
    try_execute_pure_store_mutation,
};
use crate::observer::{EventDispatcher, Mc1EventObserver, QueuedCompletion};
use crate::ops::{FfiConfigImportProgressObserver, FfiFloodRetryObserver};
use mc1_app::{
    AppEngine, DirtyScopes, EngineClock, EngineEffect, EngineInput, OpCompletion, PushEvent,
    RemoteOpId, SecretStore, SecretStoreError, SecretString, TransportDirective,
    is_secret_cli_command,
};
use mc1_codecs::{DeviceId, MonotonicMillis, PublicKey, UnixSeconds};
use mc1_store::backup::dto::{ConnectionMethodDto, DeviceDto};
use mc1_store::db::{CheckpointReport, SqliteStore, StoragePaths};
use mc1_store::store::messages::MESSAGE_STATUS_FAILED;
use std::collections::{BTreeMap, BTreeSet, VecDeque};
use std::future::Future;
use std::panic::{AssertUnwindSafe, catch_unwind};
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
    fn load_secret(&self, public_key: PublicKey32) -> FfiSecretLoadResult;
    fn save_secret(&self, public_key: PublicKey32, secret_utf8: Vec<u8>) -> FfiSecretWriteResult;
    fn delete_secret(&self, public_key: PublicKey32) -> FfiSecretWriteResult;
}

struct FfiSecretStoreAdapter {
    inner: Arc<dyn FfiSecretStore>,
    control: Arc<RuntimeControl>,
}

fn call_cb<T>(f: impl FnOnce() -> T) -> Result<T, SecretStoreError> {
    catch_unwind(AssertUnwindSafe(f))
        .map_err(|_| SecretStoreError::StorageUnavailable("secret store callback panicked".into()))
}

impl SecretStore for FfiSecretStoreAdapter {
    fn load_secret(&self, pk: PublicKey) -> Result<Option<SecretString>, SecretStoreError> {
        if lock_unpoisoned(&self.control.state).device_locked {
            return Err(SecretStoreError::DeviceLocked);
        }
        call_cb(|| self.inner.load_secret(pk.0))?.into()
    }
    fn save_secret(&self, pk: PublicKey, secret: &SecretString) -> Result<(), SecretStoreError> {
        if lock_unpoisoned(&self.control.state).device_locked {
            return Err(SecretStoreError::DeviceLocked);
        }
        let bytes = secret.as_str().as_bytes().to_vec();
        call_cb(|| self.inner.save_secret(pk.0, bytes))?.into()
    }
    fn delete_secret(&self, pk: PublicKey) -> Result<(), SecretStoreError> {
        if lock_unpoisoned(&self.control.state).device_locked {
            return Err(SecretStoreError::DeviceLocked);
        }
        call_cb(|| self.inner.delete_secret(pk.0))?.into()
    }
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
        _ => false,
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
        _ => false,
    }
}

pub(crate) fn zeroize_secret_completion(op: &mut OpCompletion) {
    match op {
        OpCompletion::RadioCliCompleted { result: Ok(s), .. }
        | OpCompletion::RemoteCliCompleted { result: Ok(s), .. } => {
            s.zeroize();
        }
        OpCompletion::RadioWiFiCredentialsRead {
            result: Ok(creds), ..
        } => {
            creds.ssid.zeroize();
            creds.password.zeroize();
        }
        OpCompletion::NodeConfigExported {
            result: Ok(cfg), ..
        } => {
            if let Some(channels) = &mut cfg.channels {
                for ch in channels {
                    ch.secret.zeroize();
                }
            }
        }
        _ => {}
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

const MSG: u8 = DirtyScopes::MESSAGES.bits();
const CONTACT: u8 = DirtyScopes::CONTACTS.bits();
const DEV: u8 = DirtyScopes::DEVICES.bits();
const SET: u8 = DirtyScopes::SETTINGS.bits();
const DEVICE_LOCK_BACKUP_WAIT: Duration = Duration::from_secs(2);

#[derive(uniffi::Object)]
pub struct FfiCancelToken {
    flag: Arc<AtomicBool>,
    on_cancel: Mutex<Option<Box<dyn FnOnce() + Send>>>,
}

#[uniffi::export]
impl FfiCancelToken {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            flag: Arc::new(AtomicBool::new(false)),
            on_cancel: Mutex::new(None),
        })
    }
    pub fn cancel(&self) {
        let cb = {
            let mut g = lock_unpoisoned(&self.on_cancel);
            self.flag.store(true, Ordering::Release);
            g.take()
        };
        if let Some(f) = cb {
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
                *g = Some(Box::new(cb));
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
struct WorkerFlags(u8);

impl WorkerFlags {
    #[cfg(test)]
    const NONE: Self = Self(0);
    const PRIORITY: Self = Self(1 << 0);
    const REJECT_BACKUP: Self = Self(1 << 1);
    const START_BACKUP: Self = Self(1 << 2);
    const LOCK_GATED: Self = Self(1 << 3);

    const fn contains(self, other: Self) -> bool {
        (self.0 & other.0) == other.0
    }
}

impl std::ops::BitOr for WorkerFlags {
    type Output = Self;
    fn bitor(self, rhs: Self) -> Self {
        Self(self.0 | rhs.0)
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

struct RuntimeState {
    priority: VecDeque<EngineCommand>,
    normal: VecDeque<EngineCommand>,
    deferred_cancels: VecDeque<(u64, EngineClock)>,
    closed: bool,
    backup_starting: bool,
    backup_committing: bool,
    active_store_writes: usize,
    device_locked: bool,
    pending_device_lock: Option<(u64, EngineClock)>,
    pending_ops: BTreeMap<u64, PendingOp>,
    last_clock: EngineClock,
    next_backup_cancel_id: u64,
    backup_commit_cancels: Vec<(u64, Weak<AtomicBool>)>,
}

impl Default for RuntimeState {
    fn default() -> Self {
        Self {
            priority: VecDeque::new(),
            normal: VecDeque::new(),
            deferred_cancels: VecDeque::new(),
            closed: false,
            backup_starting: false,
            backup_committing: false,
            active_store_writes: 0,
            device_locked: false,
            pending_device_lock: None,
            pending_ops: BTreeMap::new(),
            last_clock: make_clock(1, 0),
            next_backup_cancel_id: 0,
            backup_commit_cancels: Vec::new(),
        }
    }
}

impl RuntimeState {
    fn pop_next(&mut self) -> Option<EngineCommand> {
        self.priority
            .pop_front()
            .or_else(|| self.normal.pop_front())
    }
}

#[derive(Default)]
struct RuntimeControl {
    state: Mutex<RuntimeState>,
    worker_cv: Condvar,
    backup_cv: Condvar,
    lock_epoch: Arc<AtomicU64>,
}

fn signal_backup_commit_cancels_locked(g: &mut RuntimeState) {
    g.backup_commit_cancels.retain(|(_, weak)| {
        if let Some(flag) = weak.upgrade() {
            flag.store(true, Ordering::Release);
            true
        } else {
            false
        }
    });
}

impl RuntimeControl {
    fn register_backup_commit_cancel(&self, flag: &Arc<AtomicBool>) -> BackupCancelGuard<'_> {
        let mut g = lock_unpoisoned(&self.state);
        g.next_backup_cancel_id = g.next_backup_cancel_id.wrapping_add(1);
        let id = g.next_backup_cancel_id;
        g.backup_commit_cancels
            .retain(|(_, weak)| weak.strong_count() > 0);
        g.backup_commit_cancels.push((id, Arc::downgrade(flag)));
        BackupCancelGuard { control: self, id }
    }

    fn signal_backup_commit_cancels(&self) {
        let mut g = lock_unpoisoned(&self.state);
        signal_backup_commit_cancels_locked(&mut g);
    }

    fn close_and_drain(&self) {
        let (closed_calls, closed_ops): (Vec<WorkerCall>, Vec<CompletedOp>) = {
            let mut g = lock_unpoisoned(&self.state);
            g.closed = true;
            signal_backup_commit_cancels_locked(&mut g);
            g.backup_starting = false;
            g.backup_committing = false;
            g.pending_device_lock = None;
            g.deferred_cancels.clear();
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
            self.backup_cv.notify_all();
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
                    if g.backup_committing {
                        g.deferred_cancels.push_back((op_id, clock));
                    } else {
                        g.normal
                            .push_back(EngineCommand::CancelPendingOp { op_id, clock });
                        self.worker_cv.notify_one();
                    }
                }
                removed
            };
        if let Some(p) = removed {
            (p.complete)(Err(FfiError::Cancelled));
        }
    }
}

struct BackupCancelGuard<'a> {
    control: &'a RuntimeControl,
    id: u64,
}

impl Drop for BackupCancelGuard<'_> {
    fn drop(&mut self) {
        let mut g = lock_unpoisoned(&self.control.state);
        g.backup_commit_cancels
            .retain(|(id, weak)| *id != self.id && weak.strong_count() > 0);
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

struct StoreWriteGuard<'a>(&'a RuntimeControl);
impl Drop for StoreWriteGuard<'_> {
    fn drop(&mut self) {
        let mut g = lock_unpoisoned(&self.0.state);
        g.active_store_writes = g.active_store_writes.saturating_sub(1);
        if g.active_store_writes == 0 {
            self.0.backup_cv.notify_all();
        }
    }
}

#[derive(uniffi::Object)]
pub struct Mc1Runtime {
    pub(crate) store: RwLock<Option<Arc<SqliteStore>>>,
    pub(crate) paths: StoragePaths,
    next_op_id: AtomicU64,
    connected_sessions: Arc<RwLock<BTreeSet<UuidBytes>>>,
    control: Arc<RuntimeControl>,
    dispatcher: Arc<EventDispatcher>,
    worker: Mutex<Option<JoinHandle<()>>>,
}

fn backup_busy_err() -> FfiError {
    FfiError::InvalidState {
        detail: "backup commit in progress".into(),
    }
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
    lock_epoch: u64,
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
                            done.push(QueuedCompletion {
                                complete: p.complete,
                                result: Err(FfiError::DeviceLocked),
                                secret_sensitive: true,
                                lock_epoch,
                            });
                        }
                        Some(p) => done.push(QueuedCompletion {
                            complete: p.complete,
                            result: Ok(op),
                            secret_sensitive: p.secret_sensitive,
                            lock_epoch,
                        }),
                        None if redact => zeroize_secret_completion(&mut op),
                        None => {}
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

struct WorkerState {
    engine: AppEngine,
    last_deadline: Option<u64>,
    connected_sessions: Arc<RwLock<BTreeSet<UuidBytes>>>,
    control: Arc<RuntimeControl>,
    dispatcher: Arc<EventDispatcher>,
}

impl WorkerState {
    fn sync_sessions(&self) {
        self.connected_sessions
            .write()
            .unwrap_or_else(|e| e.into_inner())
            .clone_from(self.engine.connected_sessions());
    }

    fn finish(&mut self, effects: Vec<EngineEffect>) {
        self.sync_sessions();
        let next = self.engine.next_deadline().map(|d| d.0);
        let (transport, push, completed, cbs, dirty) = {
            let mut g = lock_unpoisoned(&self.control.state);
            let redact = g.device_locked;
            let lock_epoch = self.control.lock_epoch.load(Ordering::Acquire);
            partition_effects(effects, &mut g.pending_ops, redact, lock_epoch)
        };
        let dl = (next != self.last_deadline).then(|| {
            self.last_deadline = next;
            next
        });
        self.dispatcher
            .push_effects(transport, push, cbs, completed, dirty, dl);
    }

    fn run_step(&mut self, input: EngineInput, clock: EngineClock) -> Result<(), FfiError> {
        match self.engine.step(input, clock) {
            Ok(effects) => {
                self.finish(effects);
                Ok(())
            }
            Err(e) => {
                self.finish(e.effects);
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
        let next = self.engine.next_deadline().map(|d| d.0);
        self.last_deadline = next;
        let (transport, push, completed, _, dirty) = {
            let mut g = lock_unpoisoned(&self.control.state);
            let lock_epoch = self.control.lock_epoch.load(Ordering::Acquire);
            partition_effects(effects, &mut g.pending_ops, true, lock_epoch)
        };
        self.dispatcher
            .push_effects(transport, push, Vec::new(), completed, dirty, Some(next));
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
        let (cmd, busy, locked) = {
            let mut g = lock_unpoisoned(&control.state);
            while g.priority.is_empty() && g.normal.is_empty() && !g.closed {
                g = control.worker_cv.wait(g).unwrap_or_else(|p| p.into_inner());
            }
            let Some(c) = g.pop_next() else { break };
            let (busy, locked) = (g.backup_committing, g.device_locked);
            if matches!(
                c,
                C::Call { flags, .. }
                    if flags.contains(WorkerFlags::START_BACKUP)
                        && !(flags.contains(WorkerFlags::LOCK_GATED) && locked)
            ) && !busy
            {
                g.backup_starting = true;
            }
            (c, busy, locked)
        };
        match cmd {
            C::Call { flags, run } => {
                if flags.contains(WorkerFlags::REJECT_BACKUP) && busy {
                    run(Err(backup_busy_err()));
                } else if flags.contains(WorkerFlags::LOCK_GATED) && locked {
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
                let err = if busy {
                    Some(backup_busy_err())
                } else if is_lock_gated_input(&input) && locked {
                    Some(FfiError::DeviceLocked)
                } else {
                    state.run_step(input, clock).err()
                };
                if let Some(err) = err
                    && let Some(p) = lock_unpoisoned(&control.state).pending_ops.remove(&op_id)
                {
                    let lock_epoch = control.lock_epoch.load(Ordering::Acquire);
                    state.dispatcher.push_completions(vec![QueuedCompletion {
                        complete: p.complete,
                        result: Err(err),
                        secret_sensitive: p.secret_sensitive,
                        lock_epoch,
                    }]);
                }
            }
            C::CancelPendingOp { op_id, clock } if !busy => {
                let _ = state.run_step(
                    EngineInput::CancelEngineOp {
                        op_id: RemoteOpId(op_id),
                    },
                    clock,
                );
            }
            C::CancelPendingOp { op_id, clock } => {
                let mut g = lock_unpoisoned(&control.state);
                if !g.closed {
                    if g.backup_committing {
                        g.deferred_cancels.push_back((op_id, clock));
                    } else {
                        g.normal.push_back(C::CancelPendingOp { op_id, clock });
                        control.worker_cv.notify_one();
                    }
                }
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
    fn with_backup_gate<T>(&self, f: impl FnOnce() -> Result<T, FfiError>) -> Result<T, FfiError> {
        let _guard = {
            let mut g = lock_unpoisoned(&self.control.state);
            if g.closed {
                return Err(FfiError::Closed);
            }
            if g.backup_starting || g.backup_committing {
                return Err(backup_busy_err());
            }
            g.active_store_writes += 1;
            StoreWriteGuard(&self.control)
        };
        f()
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
    fn store_write<T>(
        &self,
        dirty_bits: u8,
        changed: impl FnOnce(&T) -> bool,
        f: impl FnOnce(&SqliteStore) -> Result<T, FfiError>,
    ) -> Result<T, FfiError> {
        self.with_backup_gate(|| {
            let out = self.with_store(f)?;
            if changed(&out) {
                self.dispatcher
                    .push_dirty_scopes(DirtyScopes::from_bits(dirty_bits));
            }
            Ok(out)
        })
    }
    fn call_worker<T: Send + 'static>(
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

    pub(crate) fn with_backup_commit_cancel<R>(
        &self,
        cancel: &Arc<FfiCancelToken>,
        f: impl FnOnce() -> Result<R, FfiError>,
    ) -> Result<R, FfiError> {
        if cancel.is_cancelled() {
            return Err(FfiError::Cancelled);
        }
        let _guard = self.control.register_backup_commit_cancel(cancel.flag());
        self.ensure_open()?;
        f()
    }

    fn enqueue_device_lock(
        &self,
        g: &mut RuntimeState,
        clock: EngineClock,
        tx: mpsc::SyncSender<Result<(), FfiError>>,
    ) {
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
    }

    pub(crate) fn handle_device_locked_with_wait(
        &self,
        monotonic_ms: u64,
        unix_secs: u32,
        backup_wait: Duration,
    ) -> Result<(), FfiError> {
        let clock = make_clock(monotonic_ms, unix_secs);
        let (tx, rx) = mpsc::sync_channel(1);
        let (my_epoch, enqueued, rejected_calls, rejected_ops, closed) = {
            let mut g = lock_unpoisoned(&self.control.state);
            g.last_clock = clock;
            g.device_locked = true;
            let my_epoch = self.control.lock_epoch.fetch_add(1, Ordering::AcqRel) + 1;
            signal_backup_commit_cancels_locked(&mut g);
            if g.closed {
                (my_epoch, false, Vec::new(), Vec::new(), true)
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
                let enqueued = if !g.backup_committing && !g.backup_starting {
                    self.enqueue_device_lock(&mut g, clock, tx.clone());
                    true
                } else {
                    false
                };
                (my_epoch, enqueued, rej_calls, rej_ops, false)
            }
        };
        if let Some(s) = self
            .store
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
        {
            let _ = s.signal_cancel_tokens();
        }
        self.dispatcher.scrub_secret_completions_on_lock();
        for run in rejected_calls {
            run(Err(FfiError::DeviceLocked));
        }
        deliver_completed(rejected_ops);
        if closed {
            return Err(FfiError::Closed);
        }
        if enqueued {
            return rx.recv().map_err(|_| FfiError::Closed)?;
        }
        let deadline = Instant::now() + backup_wait;
        {
            let mut g = lock_unpoisoned(&self.control.state);
            while (g.backup_committing || g.backup_starting) && !g.closed {
                signal_backup_commit_cancels_locked(&mut g);
                let rem = deadline.saturating_duration_since(Instant::now());
                if rem.is_zero() {
                    break;
                }
                let (ng, res) = self
                    .control
                    .backup_cv
                    .wait_timeout(g, rem)
                    .unwrap_or_else(|p| p.into_inner());
                g = ng;
                if res.timed_out() {
                    break;
                }
            }
            if g.closed {
                return Err(FfiError::Closed);
            }
            if g.backup_committing || g.backup_starting {
                if g.device_locked && self.control.lock_epoch.load(Ordering::Acquire) == my_epoch {
                    g.pending_device_lock = Some((my_epoch, clock));
                }
                return Ok(());
            }
            if !g.device_locked || self.control.lock_epoch.load(Ordering::Acquire) != my_epoch {
                return Ok(());
            }
            self.enqueue_device_lock(&mut g, clock, tx);
        }
        rx.recv().map_err(|_| FfiError::Closed)?
    }
    pub(crate) fn alloc_op_id(&self) -> RemoteOpId {
        RemoteOpId(self.next_op_id.fetch_add(1, Ordering::Relaxed))
    }
    pub(crate) fn begin_backup_commit(&self) -> Result<(), FfiError> {
        self.call_worker(
            WorkerFlags::REJECT_BACKUP | WorkerFlags::START_BACKUP | WorkerFlags::LOCK_GATED,
            None,
            |_store, state| {
                let set_done = |committing: bool| {
                    let mut g = lock_unpoisoned(&state.control.state);
                    g.backup_starting = false;
                    if committing {
                        g.backup_committing = true;
                    } else {
                        state.control.backup_cv.notify_all();
                    }
                };
                if state.engine.active().is_some() {
                    set_done(false);
                    return Err(FfiError::RadioConnected);
                }
                let closed = {
                    let mut g = lock_unpoisoned(&state.control.state);
                    while g.active_store_writes > 0 && !g.closed {
                        g = state
                            .control
                            .backup_cv
                            .wait(g)
                            .unwrap_or_else(|p| p.into_inner());
                    }
                    g.closed
                };
                if closed {
                    set_done(false);
                    return Err(FfiError::Closed);
                }
                set_done(true);
                Ok(())
            },
        )
    }
    pub(crate) fn finish_backup_commit(
        &self,
        committed: bool,
        now_unix: u32,
    ) -> Result<(), FfiError> {
        let clock = make_clock(
            lock_unpoisoned(&self.control.state).last_clock.monotonic.0,
            now_unix,
        );
        self.call_worker(WorkerFlags::PRIORITY, None, move |_, state| {
            let res = if committed {
                state.run_step(EngineInput::BackupImportCommitted, clock)
            } else {
                Ok(())
            };
            let pending_lock = {
                let mut g = lock_unpoisoned(&state.control.state);
                let cur_epoch = state.control.lock_epoch.load(Ordering::Acquire);
                g.pending_device_lock
                    .take()
                    .filter(|(ep, _)| g.device_locked && cur_epoch == *ep)
            };
            if let Some((_, lock_clock)) = pending_lock {
                let _ = state.run_device_locked(lock_clock);
            }
            {
                let mut g = lock_unpoisoned(&state.control.state);
                g.backup_committing = false;
                g.backup_starting = false;
                while let Some((op_id, cancel_clock)) = g.deferred_cancels.pop_front() {
                    g.normal.push_back(EngineCommand::CancelPendingOp {
                        op_id,
                        clock: cancel_clock,
                    });
                }
                if !g.normal.is_empty() {
                    state.control.worker_cv.notify_one();
                }
                state.control.backup_cv.notify_all();
            }
            if committed {
                state.dispatcher.push_dirty_scopes(DirtyScopes::ALL);
            }
            res
        })
    }
    pub(crate) fn step_sync(&self, input: EngineInput, clock: EngineClock) -> Result<(), FfiError> {
        let mut flags = WorkerFlags::REJECT_BACKUP;
        if is_lock_gated_input(&input) {
            flags = flags | WorkerFlags::LOCK_GATED;
        }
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
    pub(crate) fn connected_sessions_snapshot(&self) -> BTreeSet<UuidBytes> {
        self.connected_sessions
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
        let engine = AppEngine::with_secret_store(
            Arc::clone(&store),
            Arc::new(FfiSecretStoreAdapter {
                inner: secret_store,
                control: Arc::clone(&control),
            }),
        );
        let last_deadline = engine.next_deadline().map(|d| d.0);
        let connected_sessions = Arc::new(RwLock::new(BTreeSet::new()));
        let dispatcher = Arc::new(EventDispatcher::start(
            observer,
            Arc::clone(&control.lock_epoch),
        ));
        let ws = WorkerState {
            engine,
            last_deadline,
            connected_sessions: Arc::clone(&connected_sessions),
            control: Arc::clone(&control),
            dispatcher: Arc::clone(&dispatcher),
        };
        let wstore = Arc::clone(&store);
        let handle = thread::spawn(move || run_engine_worker(wstore, ws));
        Arc::new(Self {
            store: RwLock::new(Some(store)),
            paths,
            next_op_id: AtomicU64::new(1),
            connected_sessions,
            control,
            dispatcher,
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
        transport_id: UuidBytes,
        connection_method: Option<ConnectionMethodDto>,
        utc_offset_secs: Option<i32>,
        force_full_sync: bool,
        monotonic_ms: u64,
        unix_secs: u32,
    ) -> Result<u64, FfiError> {
        let input = EngineInput::TransportConnected {
            transport_id: DeviceId(transport_id),
            connection_method,
            utc_offset_secs,
            force_full_sync,
        };
        let clock = make_clock(monotonic_ms, unix_secs);
        self.call_worker(WorkerFlags::REJECT_BACKUP, Some(clock), move |_, s| {
            s.run_step(input, clock)?;
            s.engine
                .active()
                .map(|a| a.generation().0)
                .ok_or_else(|| FfiError::InvalidState {
                    detail: "missing active generation after transport connect".into(),
                })
        })
    }
    pub fn apply_mutation(
        &self,
        mutation: FfiStoreMutation,
        monotonic_ms: u64,
        unix_secs: u32,
    ) -> Result<(), FfiError> {
        let remaining = self.with_backup_gate(|| {
            match self.with_store(|s| try_execute_pure_store_mutation(s, mutation))? {
                Ok(dirty) => {
                    self.dispatcher.push_dirty_scopes(dirty);
                    Ok(None)
                }
                Err(engine_mutation) => Ok(Some(engine_mutation)),
            }
        })?;
        let Some(mutation) = remaining else {
            return Ok(());
        };
        let clock = make_clock(monotonic_ms, unix_secs);
        self.call_worker(
            WorkerFlags::REJECT_BACKUP,
            Some(clock),
            move |store, state| {
                let (dirty, mut effects) =
                    execute_engine_store_mutation(store, &mut state.engine, mutation, clock)?;
                if !dirty.is_empty() {
                    effects.push(EngineEffect::Push(PushEvent::DirtyScopes(dirty)));
                }
                state.finish(effects);
                Ok(())
            },
        )
    }
    pub fn clear_diagnostics_log_ring(&self) {
        crate::logging::clear_diagnostics_log_ring_lines();
    }
    pub fn cancel_background_work(&self) -> Result<(), FfiError> {
        self.control.signal_backup_commit_cancels();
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
        const BG_PENDING: u8 = 0;
        const BG_CLAIMED: u8 = 1;
        const BG_TIMED_OUT: u8 = 2;

        let deadline = Instant::now() + Duration::from_millis(u64::from(timeout_ms));
        let clock = make_clock(monotonic_ms, unix_secs);
        let bg_state = Arc::new(AtomicU8::new(BG_PENDING));
        let worker_bg_state = Arc::clone(&bg_state);
        let (tx, rx) = mpsc::sync_channel(1);
        {
            let mut g = lock_unpoisoned(&self.control.state);
            g.last_clock = clock;
            while (g.backup_committing || g.backup_starting) && !g.closed {
                let rem = deadline.saturating_duration_since(Instant::now());
                if rem.is_zero() {
                    return Err(backup_busy_err());
                }
                let (ng, res) = self
                    .control
                    .backup_cv
                    .wait_timeout(g, rem)
                    .unwrap_or_else(|p| p.into_inner());
                g = ng;
                if res.timed_out() && (g.backup_committing || g.backup_starting) && !g.closed {
                    return Err(backup_busy_err());
                }
            }
            if g.closed {
                return Err(FfiError::Closed);
            }
            if Instant::now() >= deadline {
                return Err(background_timeout_err());
            }
            // Enqueue under the same lock that observed !backup_committing so no backup commit can interleave.
            g.priority.push_back(EngineCommand::Call {
                flags: WorkerFlags::PRIORITY | WorkerFlags::REJECT_BACKUP,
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
        self.handle_device_locked_with_wait(monotonic_ms, unix_secs, DEVICE_LOCK_BACKUP_WAIT)
    }
    pub fn notify_protected_data_available(&self) {
        let _ = self.call_worker(WorkerFlags::PRIORITY, None, |_, state| {
            let mut g = lock_unpoisoned(&state.control.state);
            g.device_locked = false;
            g.pending_device_lock = None;
            state.control.lock_epoch.fetch_add(1, Ordering::AcqRel);
            Ok(())
        });
    }
    pub fn mark_mentions_seen(
        &self,
        target: FfiConversationMutationKey,
    ) -> Result<Vec<UuidBytes>, FfiError> {
        self.store_write(
            MSG,
            |ids: &Vec<UuidBytes>| !ids.is_empty(),
            |s| match target {
                FfiConversationMutationKey::Direct { contact_id } => {
                    Ok(s.mark_direct_mentions_seen_returning_ids(contact_id)?)
                }
                FfiConversationMutationKey::Channel {
                    radio_id,
                    channel_index,
                } => Ok(s.mark_channel_mentions_seen_returning_ids(radio_id, channel_index)?),
                FfiConversationMutationKey::Room { .. } => Err(FfiError::InvalidArgument {
                    detail: "MarkMentionsSeen does not support Room targets".into(),
                }),
            },
        )
    }
    pub fn mark_message_failed_unless_delivered(
        &self,
        message_id: UuidBytes,
    ) -> Result<bool, FfiError> {
        self.store_write(
            MSG,
            |u| *u,
            |s| Ok(s.update_message_status_unless_delivered(message_id, MESSAGE_STATUS_FAILED)?),
        )
    }
    pub fn touch_contact_heard(
        &self,
        radio_id: UuidBytes,
        public_key: PublicKey32,
        at_epoch_secs: f64,
        unix_secs: u32,
    ) -> Result<bool, FfiError> {
        self.store_write(
            CONTACT,
            |u| *u,
            |s| {
                Ok(s.touch_contact_heard(
                    radio_id,
                    &public_key,
                    at_epoch_secs,
                    f64::from(unix_secs),
                )?)
            },
        )
    }
    pub fn remove_bluetooth_method(
        &self,
        peripheral_id: UuidBytes,
    ) -> Result<Option<DeviceDto>, FfiError> {
        self.store_write(DEV | SET, Option::is_some, |s| {
            Ok(s.remove_bluetooth_method(peripheral_id)?)
        })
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
        let mut wifi_op = OpCompletion::RadioWiFiCredentialsRead {
            op_id: RemoteOpId(1),
            result: Ok(mc1_app::RadioWiFiCredentials {
                ssid: "MyHomeNet".into(),
                password: SecretString::new("s3cr3t"),
            }),
        };
        zeroize_secret_completion(&mut wifi_op);
        assert!(matches!(
            wifi_op,
            OpCompletion::RadioWiFiCredentialsRead { result: Ok(ref c), .. }
                if c.ssid.is_empty() && c.password.is_empty()
        ));
    }

    struct NoopObserver;
    impl Mc1EventObserver for NoopObserver {
        fn on_events(&self, _batch: crate::observer::FfiEventBatch) {}
    }

    struct StubSecretStore {
        save_res: Mutex<FfiSecretWriteResult>,
        delete_res: Mutex<FfiSecretWriteResult>,
        delete_calls: AtomicU64,
    }

    impl StubSecretStore {
        fn ok() -> Arc<Self> {
            Arc::new(Self {
                save_res: Mutex::new(FfiSecretWriteResult::Ok),
                delete_res: Mutex::new(FfiSecretWriteResult::Ok),
                delete_calls: AtomicU64::new(0),
            })
        }
    }

    impl FfiSecretStore for StubSecretStore {
        fn load_secret(&self, _public_key: PublicKey32) -> FfiSecretLoadResult {
            FfiSecretLoadResult::NotFound
        }
        fn save_secret(
            &self,
            _public_key: PublicKey32,
            mut secret_utf8: Vec<u8>,
        ) -> FfiSecretWriteResult {
            secret_utf8.zeroize();
            lock_unpoisoned(&self.save_res).clone()
        }
        fn delete_secret(&self, _public_key: PublicKey32) -> FfiSecretWriteResult {
            self.delete_calls.fetch_add(1, Ordering::AcqRel);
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
        let stub = StubSecretStore::ok();
        let control = Arc::new(RuntimeControl::default());
        let adapter = FfiSecretStoreAdapter {
            inner: Arc::clone(&stub) as _,
            control: Arc::clone(&control),
        };
        let pk = PublicKey([0x22; 32]);
        let secret = SecretString::new("admin-secret");

        assert!(adapter.save_secret(pk, &secret).is_ok());
        assert!(adapter.delete_secret(pk).is_ok());
        assert_eq!(stub.delete_calls.load(Ordering::Acquire), 1);

        *lock_unpoisoned(&stub.save_res) = FfiSecretWriteResult::DeviceLocked;
        assert!(matches!(
            adapter.save_secret(pk, &secret),
            Err(SecretStoreError::DeviceLocked)
        ));

        *lock_unpoisoned(&stub.save_res) = FfiSecretWriteResult::IoError {
            message: "keystore full".into(),
        };
        assert!(matches!(
            adapter.save_secret(pk, &secret),
            Err(SecretStoreError::StorageUnavailable(ref msg)) if msg == "keystore full"
        ));

        *lock_unpoisoned(&stub.delete_res) = FfiSecretWriteResult::IoError {
            message: "delete io".into(),
        };
        assert!(matches!(
            adapter.delete_secret(pk),
            Err(SecretStoreError::StorageUnavailable(ref msg)) if msg == "delete io"
        ));

        let calls_before_lock = stub.delete_calls.load(Ordering::Acquire);
        lock_unpoisoned(&control.state).device_locked = true;
        assert!(matches!(
            adapter.delete_secret(pk),
            Err(SecretStoreError::DeviceLocked)
        ));
        assert_eq!(stub.delete_calls.load(Ordering::Acquire), calls_before_lock);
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

        lock_unpoisoned(&rt.control.state).backup_committing = true;
        let rt_bg = Arc::clone(&rt);
        let bg_thread =
            thread::spawn(move || rt_bg.prepare_for_background(5_000, 30, 1_700_000_000));

        let dl = Instant::now() + Duration::from_secs(2);
        while lock_unpoisoned(&rt.control.state).normal.len() < 2 && Instant::now() < dl {
            thread::yield_now();
        }
        assert!(lock_unpoisoned(&rt.control.state).normal.len() >= 2);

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
        assert!(!lock_unpoisoned(&rt.control.state).backup_committing);
        rt.shutdown();
    }

    #[test]
    fn prepare_for_background_bounds_worker_wait_without_cancelling_backup_commit() {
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

        let commit_cancel = FfiCancelToken::new();
        let commit_entered = Arc::new(std::sync::Barrier::new(2));
        let ce2 = Arc::clone(&commit_entered);
        let rt_commit = Arc::clone(&rt);
        let cc2 = Arc::clone(&commit_cancel);
        let commit_thread = thread::spawn(move || {
            rt_commit.with_backup_commit_cancel(&cc2, || {
                rt_commit.begin_backup_commit()?;
                ce2.wait();
                thread::sleep(Duration::from_millis(60));
                assert!(!cc2.is_cancelled());
                rt_commit.finish_backup_commit(false, 1_700_000_005)?;
                Ok(())
            })
        });
        commit_entered.wait();

        let report = rt
            .prepare_for_background(500, 30, 1_700_000_006)
            .expect("prepare_for_background succeeds after backup commit finishes");
        assert_eq!(report.busy, 0);
        assert!(commit_thread.join().unwrap().is_ok());
        assert!(!commit_cancel.is_cancelled());

        let commit_cancel2 = FfiCancelToken::new();
        let entered2 = Arc::new(std::sync::Barrier::new(2));
        let release2 = Arc::new((Mutex::new(false), Condvar::new()));
        let (e3, r3) = (Arc::clone(&entered2), Arc::clone(&release2));
        let rt_commit2 = Arc::clone(&rt);
        let cc3 = Arc::clone(&commit_cancel2);
        let commit_thread2 = thread::spawn(move || {
            rt_commit2.with_backup_commit_cancel(&cc3, || {
                rt_commit2.begin_backup_commit()?;
                e3.wait();
                let mut done = lock_unpoisoned(&r3.0);
                while !*done {
                    done = r3.1.wait(done).unwrap_or_else(|p| p.into_inner());
                }
                assert!(!cc3.is_cancelled());
                rt_commit2.finish_backup_commit(false, 1_700_000_007)?;
                Ok(())
            })
        });
        entered2.wait();

        let busy_err = rt.prepare_for_background(40, 40, 1_700_000_008);
        assert!(matches!(busy_err, Err(FfiError::InvalidState { .. })));
        assert!(!commit_cancel2.is_cancelled());

        *lock_unpoisoned(&release2.0) = true;
        release2.1.notify_all();
        assert!(commit_thread2.join().unwrap().is_ok());
        rt.shutdown();
    }

    #[test]
    fn cancel_pending_op_uses_last_clock_and_defers_during_backup_commit() {
        let (_tmp, rt) = open_test_runtime();
        {
            let mut g = lock_unpoisoned(&rt.control.state);
            g.last_clock = make_clock(5_000, 1_700_000_123);
            g.backup_committing = true;
        }
        rt.control.cancel_pending_op(42);
        {
            let g = lock_unpoisoned(&rt.control.state);
            assert_eq!(g.deferred_cancels.len(), 1);
            let (op_id, clock) = g.deferred_cancels[0];
            assert_eq!(op_id, 42);
            assert_eq!(clock, make_clock(5_000, 1_700_000_123));
        }
        rt.finish_backup_commit(false, 1_700_000_125).unwrap();
        rt.call_worker(WorkerFlags::NONE, None, |_, _| Ok(()))
            .unwrap();
        assert!(
            lock_unpoisoned(&rt.control.state)
                .deferred_cancels
                .is_empty()
        );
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

        rt.apply_mutation(
            FfiStoreMutation::SaveDebugLogEntries {
                entries: vec![mc1_store::store::DebugLogEntryDto {
                    id: [0xAB; 16],
                    timestamp: 1_700_000_001.0,
                    level: 1,
                    subsystem: "test".into(),
                    category: "direct".into(),
                    message: "bypassed worker".into(),
                }],
            },
            20,
            1_700_000_001,
        )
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
        let radio_id = [0x11; 16];
        let contact_id = rt
            .with_store(|s| {
                s.save_device(&DeviceDto {
                    id: [0x10; 16],
                    radio_id,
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
                    last_connected: 1_700_000_000.0,
                    last_contact_sync: 0,
                    is_active: true,
                    ocv_preset: None,
                    applied_radio_preset_id: None,
                    custom_ocv_array_string: None,
                    connection_methods: vec![],
                    known_regions: vec![],
                })?;
                let cid = s
                    .save_contact_from_frame(
                        radio_id,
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
                    radio_id,
                    cid,
                    mc1_store::store::WatchlistFailureKind::NoReply,
                    1_700_000_000,
                )?;
                Ok(cid)
            })
            .expect("seed store");

        rt.apply_mutation(
            FfiStoreMutation::RemoveContactFromWatchlist {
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

        rt.apply_mutation(
            FfiStoreMutation::ClearRxLogEntries { radio_id },
            101,
            1_700_000_001,
        )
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
            PushEvent::WatchlistFailuresUpdated { radio_id: rid, .. } if rid.0 == radio_id
        )));
        assert_eq!(g[0].dirty_scopes_bits & want_dirty, want_dirty);
        drop(g);
        rt.shutdown();
    }

    #[test]
    fn handle_device_locked_cancels_and_waits_for_active_backup_commit() {
        let (_tmp, rt) = open_test_runtime();
        let commit_cancel = FfiCancelToken::new();
        let commit_entered = Arc::new(std::sync::Barrier::new(2));
        let commit_finished = Arc::new(AtomicBool::new(false));
        let lock_ran_during_commit = Arc::new(AtomicBool::new(false));

        let ce = Arc::clone(&commit_entered);
        let cf = Arc::clone(&commit_finished);
        let rt_commit = Arc::clone(&rt);
        let cc = Arc::clone(&commit_cancel);
        let commit_thread = thread::spawn(move || {
            rt_commit.with_backup_commit_cancel(&cc, || {
                rt_commit.begin_backup_commit()?;
                ce.wait();
                let dl = Instant::now() + Duration::from_secs(2);
                while !cc.is_cancelled() && Instant::now() < dl {
                    thread::sleep(Duration::from_millis(5));
                }
                assert!(
                    cc.is_cancelled(),
                    "positive witness: handle_device_locked must signal backup commit cancel token"
                );
                thread::sleep(Duration::from_millis(40));
                cf.store(true, Ordering::Release);
                rt_commit.finish_backup_commit(false, 1_700_000_010)?;
                Ok(())
            })
        });
        commit_entered.wait();
        assert!(lock_unpoisoned(&rt.control.state).backup_committing);

        let rt_lock = Arc::clone(&rt);
        let cf_check = Arc::clone(&commit_finished);
        let lrdc = Arc::clone(&lock_ran_during_commit);
        let lock_thread = thread::spawn(move || {
            let res = rt_lock.handle_device_locked(100, 1_700_000_011);
            if !cf_check.load(Ordering::Acquire) {
                lrdc.store(true, Ordering::Release);
            }
            res
        });

        assert!(lock_thread.join().unwrap().is_ok());
        assert!(commit_thread.join().unwrap().is_ok());
        assert!(commit_finished.load(Ordering::Acquire));
        assert!(
            !lock_ran_during_commit.load(Ordering::Acquire),
            "handle_device_locked must not complete while backup_committing is active"
        );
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
    fn pending_device_lock_bounds_backup_wait_and_respects_unlock_epoch() {
        use crate::events::FfiDeadlineUpdate;

        struct DeadlineObserver {
            updates: Mutex<Vec<FfiDeadlineUpdate>>,
            cv: Condvar,
        }
        impl Mc1EventObserver for DeadlineObserver {
            fn on_events(&self, batch: crate::observer::FfiEventBatch) {
                if batch.deadline_update != FfiDeadlineUpdate::Unchanged {
                    lock_unpoisoned(&self.updates).push(batch.deadline_update);
                    self.cv.notify_all();
                }
            }
        }

        let obs = Arc::new(DeadlineObserver {
            updates: Mutex::new(Vec::new()),
            cv: Condvar::new(),
        });
        let tmp = tempfile::tempdir().expect("tempdir");
        let db = tmp.path().join("db").to_string_lossy().into_owned();
        let st = tmp.path().join("staging").to_string_lossy().into_owned();
        let rt = Mc1Runtime::open(
            db,
            st,
            Arc::clone(&obs) as Arc<dyn Mc1EventObserver>,
            StubSecretStore::ok(),
            false,
        )
        .expect("open runtime");

        rt.begin_backup_commit().unwrap();

        rt.handle_device_locked_with_wait(200, 1_700_000_020, Duration::from_millis(20))
            .unwrap();
        assert!(
            lock_unpoisoned(&rt.control.state)
                .pending_device_lock
                .is_some()
        );
        assert!(
            !lock_unpoisoned(&obs.updates).contains(&FfiDeadlineUpdate::Cleared),
            "deferred device lock must not emit Cleared before backup commit drains"
        );

        rt.finish_backup_commit(false, 1_700_000_025).unwrap();
        {
            let g = lock_unpoisoned(&rt.control.state);
            assert!(g.pending_device_lock.is_none());
            assert!(g.device_locked);
        }
        {
            let deadline = Instant::now() + Duration::from_secs(2);
            let mut updates = lock_unpoisoned(&obs.updates);
            while !updates.contains(&FfiDeadlineUpdate::Cleared) {
                let rem = deadline.saturating_duration_since(Instant::now());
                assert!(
                    !rem.is_zero(),
                    "timed out waiting for deferred FfiDeadlineUpdate::Cleared"
                );
                let (ng, _) = obs
                    .cv
                    .wait_timeout(updates, rem)
                    .unwrap_or_else(|e| e.into_inner());
                updates = ng;
            }
            assert_eq!(
                updates
                    .iter()
                    .filter(|u| **u == FfiDeadlineUpdate::Cleared)
                    .count(),
                1
            );
        }

        rt.notify_protected_data_available();
        assert!(!lock_unpoisoned(&rt.control.state).device_locked);

        rt.begin_backup_commit().unwrap();
        {
            let mut g = lock_unpoisoned(&rt.control.state);
            let stale_ep = rt.control.lock_epoch.fetch_add(1, Ordering::AcqRel);
            g.device_locked = true;
            g.pending_device_lock = Some((stale_ep, make_clock(300, 1_700_000_030)));
        }
        rt.finish_backup_commit(false, 1_700_000_035).unwrap();
        assert!(
            lock_unpoisoned(&rt.control.state)
                .pending_device_lock
                .is_none()
        );

        rt.notify_protected_data_available();
        rt.begin_backup_commit().unwrap();
        {
            let mut g = lock_unpoisoned(&rt.control.state);
            let ep = rt.control.lock_epoch.fetch_add(1, Ordering::AcqRel) + 1;
            g.device_locked = true;
            g.pending_device_lock = Some((ep, make_clock(310, 1_700_000_036)));
        }
        rt.notify_protected_data_available();
        rt.finish_backup_commit(false, 1_700_000_037).unwrap();
        {
            let g = lock_unpoisoned(&rt.control.state);
            assert!(!g.device_locked);
            assert!(g.pending_device_lock.is_none());
        }

        let pre = FfiCancelToken::new();
        pre.cancel();
        let fired = Arc::new(AtomicBool::new(false));
        let f2 = Arc::clone(&fired);
        pre.register_on_cancel(move || f2.store(true, Ordering::Release));
        assert!(fired.load(Ordering::Acquire));

        let backup_cancel = FfiCancelToken::new();
        let _backup_guard = rt
            .control
            .register_backup_commit_cancel(backup_cancel.flag());
        {
            let _write_lock = rt.store.write().unwrap_or_else(|e| e.into_inner());
            rt.cancel_background_work()
                .expect("cancel_background_work must not block on store write lock");
            assert!(backup_cancel.is_cancelled());
        }

        rt.shutdown();
        assert_eq!(
            lock_unpoisoned(&obs.updates)
                .iter()
                .filter(|u| **u == FfiDeadlineUpdate::Cleared)
                .count(),
            1,
            "stale lock_epoch and unlocked pending_device_lock must not emit extra Cleared updates"
        );
        assert!(matches!(rt.cancel_background_work(), Err(FfiError::Closed)));
    }

    #[test]
    fn shutdown_dekker_linearizability_closes_before_store_cancel_recheck() {
        let (_tmp, rt) = open_test_runtime();

        let pre_cancel = FfiCancelToken::new();
        let _pre_guard = rt.control.register_backup_commit_cancel(pre_cancel.flag());
        assert!(!pre_cancel.is_cancelled());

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
        assert!(
            pre_cancel.is_cancelled(),
            "positive witness: close_and_drain signals registered backup commit cancel under closed lock"
        );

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

        let post_cancel = FfiCancelToken::new();
        let body_ran = Arc::new(AtomicBool::new(false));
        let body_ran_ref = Arc::clone(&body_ran);
        let res = rt.with_backup_commit_cancel(&post_cancel, move || {
            body_ran_ref.store(true, Ordering::Release);
            Ok(())
        });
        assert!(matches!(res, Err(FfiError::Closed)));
        assert!(!body_ran.load(Ordering::Acquire));

        let search_res = rt.search_global_messages(
            [1u8; 16],
            "probe".to_owned(),
            crate::queries::FfiGlobalSearchScope {
                include_direct: true,
                include_channels: true,
                include_rooms: true,
            },
            false,
            10,
            FfiCancelToken::new(),
        );
        assert!(matches!(search_res, Err(FfiError::Closed)));
    }
}
