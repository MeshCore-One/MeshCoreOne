//! Dedicated secret-store worker thread + in-memory zeroizing secret cache.
//!
//! Ensures `run_engine_worker` never invokes foreign `FfiSecretStore` callbacks synchronously
//! (preventing Android `CompletableFuture.get()` / Apple Keychain IPC stalls and re-entrancy deadlocks).

use crate::error::lock_unpoisoned;
use crate::runtime::{FfiSecretStore, RuntimeControl};
use mc1_app::{SecretScope, SecretStore, SecretStoreError, SecretString, mc1_log};
use mc1_codecs::PublicKey;
use mc1_store::db::SqliteStore;
use mc1_store::store::PendingSecretOpKind;
use std::collections::{BTreeMap, VecDeque};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::{Arc, Condvar, Mutex, RwLock, mpsc};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tracing::Level;
use zeroize::Zeroize;

pub(crate) const DEFAULT_SECRET_LOAD_TIMEOUT: Duration = Duration::from_secs(5);
pub(crate) const DEFAULT_SECRET_FLUSH_WAIT_TIMEOUT: Duration = Duration::from_secs(2);
const SECRET_SHUTDOWN_JOIN_TIMEOUT: Duration = Duration::from_secs(2);

type SecretKey = (SecretScope, PublicKey);

enum CacheSlot {
    Present(SecretString),
    PendingDelete,
}

#[derive(Default)]
struct SecretCacheState {
    entries: BTreeMap<SecretKey, CacheSlot>,
    key_gens: BTreeMap<SecretKey, u64>,
    locked: bool,
    epoch: u64,
    next_write_seq: u64,
    attempted_write_seq: u64,
    last_write_error: Option<SecretStoreError>,
    closed: bool,
    worker_exited: bool,
}

impl SecretCacheState {
    fn bump_key_gen(&mut self, key: SecretKey) -> u64 {
        let entry = self.key_gens.entry(key).or_insert(0);
        *entry = entry.wrapping_add(1);
        *entry
    }

    fn current_key_gen(&self, key: SecretKey) -> u64 {
        self.key_gens.get(&key).copied().unwrap_or(0)
    }

    fn clear_and_zeroize(&mut self) {
        // Dropping SecretString values zeroizes their underlying buffers via ZeroizeOnDrop.
        self.entries.clear();
        self.epoch = self.epoch.wrapping_add(1);
    }
}

enum SecretWorkerCmd {
    FlushOutbox {
        target_seq: u64,
    },
    Load {
        scope: SecretScope,
        pk: PublicKey,
        epoch: u64,
        key_gen: u64,
        reply: mpsc::SyncSender<Result<Option<SecretString>, SecretStoreError>>,
    },
    Prefetch {
        scope: SecretScope,
        pk: PublicKey,
        epoch: u64,
        key_gen: u64,
    },
    PrewarmAndFlush {
        epoch: u64,
        target_seq: u64,
    },
}

struct SecretWorkerShared {
    cache: Mutex<SecretCacheState>,
    queue: Mutex<VecDeque<SecretWorkerCmd>>,
    worker_cv: Condvar,
    flush_cv: Condvar,
    exit_cv: Condvar,
}

pub(crate) struct DecoupledSecretStore {
    store: RwLock<Option<Arc<SqliteStore>>>,
    control: Arc<RuntimeControl>,
    shared: Arc<SecretWorkerShared>,
    load_timeout: Duration,
    thread: Mutex<Option<JoinHandle<()>>>,
}

fn call_secret_cb<T>(f: impl FnOnce() -> T) -> Result<T, SecretStoreError> {
    catch_unwind(AssertUnwindSafe(f))
        .map_err(|_| SecretStoreError::StorageUnavailable("secret store callback panicked".into()))
}

fn now_epoch_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .ok()
        .and_then(|d| i64::try_from(d.as_millis()).ok())
        .unwrap_or(1)
        .max(1)
}

impl DecoupledSecretStore {
    pub(crate) fn start(
        inner: Arc<dyn FfiSecretStore>,
        store: Arc<SqliteStore>,
        control: Arc<RuntimeControl>,
        initial_locked: bool,
    ) -> Arc<Self> {
        Self::start_with_timeout(
            inner,
            store,
            control,
            initial_locked,
            DEFAULT_SECRET_LOAD_TIMEOUT,
        )
    }

    pub(crate) fn start_with_timeout(
        inner: Arc<dyn FfiSecretStore>,
        store: Arc<SqliteStore>,
        control: Arc<RuntimeControl>,
        initial_locked: bool,
        load_timeout: Duration,
    ) -> Arc<Self> {
        let shared = Arc::new(SecretWorkerShared {
            cache: Mutex::new(SecretCacheState {
                locked: initial_locked,
                ..SecretCacheState::default()
            }),
            queue: Mutex::new(VecDeque::new()),
            worker_cv: Condvar::new(),
            flush_cv: Condvar::new(),
            exit_cv: Condvar::new(),
        });
        let w_shared = Arc::clone(&shared);
        let w_store = Arc::clone(&store);
        let w_inner = Arc::clone(&inner);
        let handle = thread::spawn(move || run_secret_worker(w_inner, w_store, w_shared));

        let this = Arc::new(Self {
            store: RwLock::new(Some(store)),
            control,
            shared,
            load_timeout,
            thread: Mutex::new(Some(handle)),
        });
        if !initial_locked {
            this.schedule_prewarm_and_flush();
        }
        this
    }

    fn is_locked(&self) -> bool {
        lock_unpoisoned(&self.control.state).device_locked
            || lock_unpoisoned(&self.shared.cache).locked
    }

    pub(crate) fn current_write_seq(&self) -> u64 {
        lock_unpoisoned(&self.shared.cache).next_write_seq
    }

    pub(crate) fn on_device_locked(&self) {
        {
            let mut cache = lock_unpoisoned(&self.shared.cache);
            cache.locked = true;
            cache.clear_and_zeroize();
            // Advance attempted_write_seq so any flush waiter wakes immediately on lock.
            cache.attempted_write_seq = cache.next_write_seq;
        }
        {
            let mut q = lock_unpoisoned(&self.shared.queue);
            let mut kept = VecDeque::new();
            while let Some(cmd) = q.pop_front() {
                match cmd {
                    SecretWorkerCmd::Load { reply, .. } => {
                        let _ = reply.send(Err(SecretStoreError::DeviceLocked));
                    }
                    SecretWorkerCmd::Prefetch { .. } | SecretWorkerCmd::PrewarmAndFlush { .. } => {}
                    other @ SecretWorkerCmd::FlushOutbox { .. } => kept.push_back(other),
                }
            }
            *q = kept;
        }
        self.shared.flush_cv.notify_all();
    }

    pub(crate) fn on_device_unlocked(&self) {
        let (epoch, target_seq) = {
            let mut cache = lock_unpoisoned(&self.shared.cache);
            cache.locked = false;
            cache.epoch = cache.epoch.wrapping_add(1);
            cache.next_write_seq = cache.next_write_seq.wrapping_add(1);
            (cache.epoch, cache.next_write_seq)
        };
        self.push_cmd(SecretWorkerCmd::PrewarmAndFlush { epoch, target_seq });
    }

    pub(crate) fn schedule_prewarm_and_flush(&self) {
        let cmd = {
            let mut cache = lock_unpoisoned(&self.shared.cache);
            if cache.locked || cache.closed {
                return;
            }
            cache.next_write_seq = cache.next_write_seq.wrapping_add(1);
            SecretWorkerCmd::PrewarmAndFlush {
                epoch: cache.epoch,
                target_seq: cache.next_write_seq,
            }
        };
        self.push_cmd(cmd);
    }

    pub(crate) fn prefetch_secret(&self, scope: SecretScope, pk: PublicKey) {
        let key = (scope, pk);
        let cmd = {
            let cache = lock_unpoisoned(&self.shared.cache);
            if cache.locked || cache.closed || cache.entries.contains_key(&key) {
                return;
            }
            SecretWorkerCmd::Prefetch {
                scope,
                pk,
                epoch: cache.epoch,
                key_gen: cache.current_key_gen(key),
            }
        };
        self.push_cmd(cmd);
    }

    /// Waits off `run_engine_worker` (with a strict bounded timeout) until the Secret Worker has
    /// attempted flushing outbox writes up through `target_seq`.
    pub(crate) fn wait_flushed_up_to(&self, target_seq: u64, timeout: Duration) {
        if target_seq == 0 {
            return;
        }
        let deadline = Instant::now() + timeout;
        let mut cache = lock_unpoisoned(&self.shared.cache);
        while !cache.closed
            && !cache.locked
            && !cache.worker_exited
            && cache.attempted_write_seq < target_seq
        {
            let Some(rem) = deadline.checked_duration_since(Instant::now()) else {
                break;
            };
            let (next, wait_res) = self
                .shared
                .flush_cv
                .wait_timeout(cache, rem)
                .unwrap_or_else(|p| p.into_inner());
            cache = next;
            if wait_res.timed_out() {
                break;
            }
        }
    }

    pub(crate) fn delete_secret_or_enqueue(&self, scope: SecretScope, pk: PublicKey) {
        match self.delete_secret(scope, pk) {
            Ok(()) => {}
            Err(SecretStoreError::DeviceLocked) => {
                let guard = self.store.read().unwrap_or_else(|e| e.into_inner());
                if let Some(store) = guard.as_ref()
                    && let Err(err) = store.enqueue_pending_secret_op(
                        PendingSecretOpKind::Delete,
                        scope,
                        &pk.0,
                        None,
                        now_epoch_ms(),
                    )
                {
                    mc1_log!(
                        Level::WARN,
                        "failed to enqueue locked orphan secret delete",
                        pub error = %err
                    );
                }
            }
            Err(SecretStoreError::StorageUnavailable(msg)) => {
                mc1_log!(
                    Level::WARN,
                    "failed to schedule orphan secret delete",
                    pub error = %msg
                );
            }
        }
    }

    pub(crate) fn shutdown(&self) {
        {
            let mut cache = lock_unpoisoned(&self.shared.cache);
            cache.closed = true;
            cache.locked = true;
            cache.clear_and_zeroize();
            cache.attempted_write_seq = cache.next_write_seq;
        }
        {
            let mut q = lock_unpoisoned(&self.shared.queue);
            while let Some(cmd) = q.pop_front() {
                if let SecretWorkerCmd::Load { reply, .. } = cmd {
                    let _ = reply.send(Err(SecretStoreError::StorageUnavailable(
                        "secret worker closed".into(),
                    )));
                }
            }
        }
        self.shared.worker_cv.notify_all();
        self.shared.flush_cv.notify_all();

        // Wait boundedly for clean worker exit so a wedged foreign callback cannot hang shutdown forever.
        let exited = {
            let deadline = Instant::now() + SECRET_SHUTDOWN_JOIN_TIMEOUT;
            let mut cache = lock_unpoisoned(&self.shared.cache);
            while !cache.worker_exited {
                let Some(rem) = deadline.checked_duration_since(Instant::now()) else {
                    break;
                };
                let (next, wait_res) = self
                    .shared
                    .exit_cv
                    .wait_timeout(cache, rem)
                    .unwrap_or_else(|p| p.into_inner());
                cache = next;
                if wait_res.timed_out() {
                    break;
                }
            }
            cache.worker_exited
        };

        let mut handle = lock_unpoisoned(&self.thread);
        if exited
            && handle
                .as_ref()
                .is_some_and(|t| t.thread().id() != thread::current().id())
            && let Some(t) = handle.take()
        {
            let _ = t.join();
        } else {
            // Detach wedged handle rather than blocking shutdown indefinitely.
            drop(handle.take());
        }
        drop(self.store.write().unwrap_or_else(|e| e.into_inner()).take());
    }

    fn push_cmd(&self, cmd: SecretWorkerCmd) {
        let mut q = lock_unpoisoned(&self.shared.queue);
        q.push_back(cmd);
        self.shared.worker_cv.notify_one();
    }

    #[cfg(test)]
    pub(crate) fn cached_entry_count(&self) -> usize {
        lock_unpoisoned(&self.shared.cache).entries.len()
    }

    #[cfg(test)]
    pub(crate) fn last_write_error(&self) -> Option<SecretStoreError> {
        lock_unpoisoned(&self.shared.cache).last_write_error.clone()
    }
}

impl Drop for DecoupledSecretStore {
    fn drop(&mut self) {
        let mut cache = lock_unpoisoned(&self.shared.cache);
        cache.clear_and_zeroize();
    }
}

impl SecretStore for DecoupledSecretStore {
    fn load_secret(
        &self,
        scope: SecretScope,
        pk: PublicKey,
    ) -> Result<Option<SecretString>, SecretStoreError> {
        if self.is_locked() {
            return Err(SecretStoreError::DeviceLocked);
        }
        let key = (scope, pk);
        let (epoch, key_gen) = {
            let cache = lock_unpoisoned(&self.shared.cache);
            if cache.locked {
                return Err(SecretStoreError::DeviceLocked);
            }
            if cache.closed {
                return Err(SecretStoreError::StorageUnavailable(
                    "secret worker closed".into(),
                ));
            }
            match cache.entries.get(&key) {
                Some(CacheSlot::Present(secret)) => return Ok(Some(secret.clone())),
                Some(CacheSlot::PendingDelete) => return Ok(None),
                None => (cache.epoch, cache.current_key_gen(key)),
            }
        };

        let (tx, rx) = mpsc::sync_channel(1);
        self.push_cmd(SecretWorkerCmd::Load {
            scope,
            pk,
            epoch,
            key_gen,
            reply: tx,
        });
        match rx.recv_timeout(self.load_timeout) {
            Ok(res) => res,
            Err(mpsc::RecvTimeoutError::Timeout) => Err(SecretStoreError::StorageUnavailable(
                "secret store load timed out".into(),
            )),
            Err(mpsc::RecvTimeoutError::Disconnected) => Err(SecretStoreError::StorageUnavailable(
                "secret worker stopped".into(),
            )),
        }
    }

    fn save_secret(
        &self,
        scope: SecretScope,
        pk: PublicKey,
        secret: &SecretString,
    ) -> Result<(), SecretStoreError> {
        if self.is_locked() {
            return Err(SecretStoreError::DeviceLocked);
        }
        {
            let guard = self.store.read().unwrap_or_else(|e| e.into_inner());
            let store = guard.as_ref().ok_or_else(|| {
                SecretStoreError::StorageUnavailable("secret worker closed".into())
            })?;
            store
                .enqueue_pending_secret_op(
                    PendingSecretOpKind::Save,
                    scope,
                    &pk.0,
                    Some(secret.as_str().as_bytes()),
                    now_epoch_ms(),
                )
                .map_err(|e| SecretStoreError::StorageUnavailable(e.to_string()))?;
        }

        let target_seq = {
            let mut cache = lock_unpoisoned(&self.shared.cache);
            if cache.locked {
                return Err(SecretStoreError::DeviceLocked);
            }
            let key = (scope, pk);
            cache.bump_key_gen(key);
            cache
                .entries
                .insert(key, CacheSlot::Present(secret.clone()));
            cache.next_write_seq = cache.next_write_seq.wrapping_add(1);
            cache.next_write_seq
        };
        self.push_cmd(SecretWorkerCmd::FlushOutbox { target_seq });
        Ok(())
    }

    fn delete_secret(&self, scope: SecretScope, pk: PublicKey) -> Result<(), SecretStoreError> {
        if self.is_locked() {
            return Err(SecretStoreError::DeviceLocked);
        }
        {
            let guard = self.store.read().unwrap_or_else(|e| e.into_inner());
            let store = guard.as_ref().ok_or_else(|| {
                SecretStoreError::StorageUnavailable("secret worker closed".into())
            })?;
            store
                .enqueue_pending_secret_op(
                    PendingSecretOpKind::Delete,
                    scope,
                    &pk.0,
                    None,
                    now_epoch_ms(),
                )
                .map_err(|e| SecretStoreError::StorageUnavailable(e.to_string()))?;
        }

        let target_seq = {
            let mut cache = lock_unpoisoned(&self.shared.cache);
            if cache.locked {
                return Err(SecretStoreError::DeviceLocked);
            }
            let key = (scope, pk);
            cache.bump_key_gen(key);
            cache.entries.insert(key, CacheSlot::PendingDelete);
            cache.next_write_seq = cache.next_write_seq.wrapping_add(1);
            cache.next_write_seq
        };
        self.push_cmd(SecretWorkerCmd::FlushOutbox { target_seq });
        Ok(())
    }

    fn manages_pending_secret_outbox(&self) -> bool {
        true
    }

    fn schedule_outbox_flush(&self) {
        let target_seq = {
            let mut cache = lock_unpoisoned(&self.shared.cache);
            if cache.locked || cache.closed {
                return;
            }
            cache.next_write_seq = cache.next_write_seq.wrapping_add(1);
            cache.next_write_seq
        };
        self.push_cmd(SecretWorkerCmd::FlushOutbox { target_seq });
    }
}

struct SecretWorkerExitGuard {
    shared: Arc<SecretWorkerShared>,
}

impl Drop for SecretWorkerExitGuard {
    fn drop(&mut self) {
        {
            let mut cache = lock_unpoisoned(&self.shared.cache);
            cache.worker_exited = true;
            cache.clear_and_zeroize();
            cache.attempted_write_seq = cache.next_write_seq;
        }
        self.shared.flush_cv.notify_all();
        self.shared.exit_cv.notify_all();
    }
}

fn drain_outbox_on_worker(
    inner: &dyn FfiSecretStore,
    store: &SqliteStore,
    shared: &SecretWorkerShared,
) {
    let rows = match store.fetch_pending_secret_ops() {
        Ok(rows) => rows,
        Err(err) => {
            mc1_log!(
                Level::WARN,
                "secret worker failed to read pending secret ops",
                pub error = %err
            );
            return;
        }
    };
    for row in rows {
        {
            let cache = lock_unpoisoned(&shared.cache);
            if cache.locked || cache.closed {
                return;
            }
        }
        let pk = PublicKey(row.public_key);
        let key = (row.scope, pk);
        let pre_gen = lock_unpoisoned(&shared.cache).current_key_gen(key);
        let res: Result<(), SecretStoreError> = match row.op_kind {
            PendingSecretOpKind::Save => {
                let Some(mut bytes) = row.secret_utf8 else {
                    let _ = store.delete_pending_secret_op(row.id);
                    continue;
                };
                let write_res = call_secret_cb(|| {
                    let payload = bytes.clone();
                    inner.save_secret(row.scope, pk, payload)
                });
                bytes.zeroize();
                write_res.and_then(Into::into)
            }
            PendingSecretOpKind::Delete => {
                call_secret_cb(|| inner.delete_secret(row.scope, pk)).and_then(Into::into)
            }
        };
        match res {
            Ok(()) => {
                if let Err(err) = store.delete_pending_secret_op(row.id) {
                    mc1_log!(
                        Level::WARN,
                        "secret worker failed to delete flushed pending secret op",
                        pub error = %err
                    );
                    return;
                }
                let mut cache = lock_unpoisoned(&shared.cache);
                cache.last_write_error = None;
                if row.op_kind == PendingSecretOpKind::Delete
                    && cache.current_key_gen(key) == pre_gen
                    && matches!(cache.entries.get(&key), Some(CacheSlot::PendingDelete))
                {
                    cache.entries.remove(&key);
                }
            }
            Err(SecretStoreError::DeviceLocked) => {
                let mut cache = lock_unpoisoned(&shared.cache);
                cache.last_write_error = Some(SecretStoreError::DeviceLocked);
                return;
            }
            Err(err @ SecretStoreError::StorageUnavailable(_)) => {
                if let SecretStoreError::StorageUnavailable(ref msg) = err {
                    mc1_log!(
                        Level::WARN,
                        "secret worker failed to flush secret op",
                        pub error = %msg
                    );
                }
                let mut cache = lock_unpoisoned(&shared.cache);
                cache.last_write_error = Some(err);
                return;
            }
        }
    }
}

fn load_and_cache_on_worker(
    inner: &dyn FfiSecretStore,
    shared: &SecretWorkerShared,
    scope: SecretScope,
    pk: PublicKey,
    epoch: u64,
    key_gen: u64,
) -> Result<Option<SecretString>, SecretStoreError> {
    {
        let cache = lock_unpoisoned(&shared.cache);
        if cache.locked || cache.epoch != epoch {
            return Err(SecretStoreError::DeviceLocked);
        }
        if cache.closed {
            return Err(SecretStoreError::StorageUnavailable(
                "secret worker closed".into(),
            ));
        }
    }
    let res: Result<Option<SecretString>, SecretStoreError> =
        call_secret_cb(|| inner.load_secret(scope, pk)).and_then(Into::into);
    if let Ok(Some(ref secret)) = res {
        let mut cache = lock_unpoisoned(&shared.cache);
        let key = (scope, pk);
        if !cache.locked
            && !cache.closed
            && cache.epoch == epoch
            && cache.current_key_gen(key) == key_gen
        {
            cache
                .entries
                .insert(key, CacheSlot::Present(secret.clone()));
        }
    }
    res
}

fn prewarm_on_worker(
    inner: &dyn FfiSecretStore,
    store: &SqliteStore,
    shared: &SecretWorkerShared,
    epoch: u64,
) {
    drain_outbox_on_worker(inner, store, shared);

    let known_keys = match store.fetch_known_secret_keys() {
        Ok(k) => k,
        Err(_) => return,
    };
    for (scope, pk_bytes) in known_keys {
        let pk = PublicKey(pk_bytes);
        let key = (scope, pk);
        let key_gen = {
            let cache = lock_unpoisoned(&shared.cache);
            if cache.locked || cache.closed || cache.epoch != epoch {
                return;
            }
            if cache.entries.contains_key(&key) {
                continue;
            }
            cache.current_key_gen(key)
        };
        if matches!(
            load_and_cache_on_worker(inner, shared, scope, pk, epoch, key_gen),
            Err(SecretStoreError::DeviceLocked)
        ) {
            return;
        }
    }

    // Overlay any remaining queued outbox rows onto the cache in FIFO order.
    if let Ok(pending) = store.fetch_pending_secret_ops() {
        let mut cache = lock_unpoisoned(&shared.cache);
        if cache.locked || cache.closed || cache.epoch != epoch {
            return;
        }
        for row in pending {
            let key = (row.scope, PublicKey(row.public_key));
            match row.op_kind {
                PendingSecretOpKind::Save => {
                    if let Some(bytes) = row.secret_utf8 {
                        match String::from_utf8(bytes) {
                            Ok(s) => {
                                cache
                                    .entries
                                    .insert(key, CacheSlot::Present(SecretString::new(s)));
                            }
                            Err(err) => {
                                err.into_bytes().zeroize();
                            }
                        }
                    }
                }
                PendingSecretOpKind::Delete => {
                    cache.entries.insert(key, CacheSlot::PendingDelete);
                }
            }
        }
    }
}

fn run_secret_worker(
    inner: Arc<dyn FfiSecretStore>,
    store: Arc<SqliteStore>,
    shared: Arc<SecretWorkerShared>,
) {
    let _exit_guard = SecretWorkerExitGuard {
        shared: Arc::clone(&shared),
    };
    loop {
        let cmd = {
            let mut q = lock_unpoisoned(&shared.queue);
            loop {
                if let Some(c) = q.pop_front() {
                    break Some(c);
                }
                if lock_unpoisoned(&shared.cache).closed {
                    break None;
                }
                q = shared.worker_cv.wait(q).unwrap_or_else(|p| p.into_inner());
            }
        };
        let Some(cmd) = cmd else {
            break;
        };
        match cmd {
            SecretWorkerCmd::FlushOutbox { target_seq } => {
                drain_outbox_on_worker(&*inner, &store, &shared);
                {
                    let mut cache = lock_unpoisoned(&shared.cache);
                    if target_seq > cache.attempted_write_seq {
                        cache.attempted_write_seq = target_seq;
                    }
                }
                shared.flush_cv.notify_all();
            }
            SecretWorkerCmd::Load {
                scope,
                pk,
                epoch,
                key_gen,
                reply,
            } => {
                let res = load_and_cache_on_worker(&*inner, &shared, scope, pk, epoch, key_gen);
                let _ = reply.send(res);
            }
            SecretWorkerCmd::Prefetch {
                scope,
                pk,
                epoch,
                key_gen,
            } => {
                let _ = load_and_cache_on_worker(&*inner, &shared, scope, pk, epoch, key_gen);
            }
            SecretWorkerCmd::PrewarmAndFlush { epoch, target_seq } => {
                prewarm_on_worker(&*inner, &store, &shared, epoch);
                {
                    let mut cache = lock_unpoisoned(&shared.cache);
                    if target_seq > cache.attempted_write_seq {
                        cache.attempted_write_seq = target_seq;
                    }
                }
                shared.flush_cv.notify_all();
            }
        }
    }
}
