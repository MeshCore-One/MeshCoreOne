use crate::codec::uuid_v4::UuidBytes;
pub use crate::db::ro_pool::{CheckpointReport, WalCheckpointMode, checkpoint_wal};
use crate::db::{
    OpenStoreGuard, StoragePaths, acquire_open_store_guard_with_vfs, acquire_staging_shared_locks,
    ro_pool::{DrainGuard, RoPool, RoPoolInner, RoSlotGuard},
    schema::migrate_schema,
    sweep_orphan_staging_files,
};
use crate::error::StorageError;
use crate::store::discovered_nodes::PreAdvertLogRxHops;
use rusqlite::{
    Connection, OpenFlags, Params, Transaction, TransactionBehavior, functions::FunctionFlags,
};
use std::collections::HashMap;
use std::ops::{Deref, DerefMut};
use std::path::Path;
use std::sync::{
    Arc, Condvar, Mutex, Weak,
    atomic::{AtomicBool, AtomicU64, Ordering},
};
use std::time::{Duration, Instant};

pub const RO_POOL_SLOTS: usize = 4;
pub const BUSY_TIMEOUT_MS: u64 = 5_000;
pub const JOURNAL_SIZE_LIMIT_BYTES: i64 = 67_108_864;

pub(crate) struct WriterState {
    pub(crate) conn: Connection,
    pub(crate) pre_advert_log_rx_hops: PreAdvertLogRxHops,
    pub(crate) rx_log_inserts: HashMap<UuidBytes, usize>,
}

struct WriterPool {
    slot: Mutex<Option<WriterState>>,
    cv: Condvar,
}

pub(crate) struct WriterGuard<'a> {
    pool: &'a WriterPool,
    state: Option<WriterState>,
}

impl Deref for WriterGuard<'_> {
    type Target = WriterState;

    fn deref(&self) -> &Self::Target {
        self.state.as_ref().expect("writer guard holds state")
    }
}

impl DerefMut for WriterGuard<'_> {
    fn deref_mut(&mut self) -> &mut Self::Target {
        self.state.as_mut().expect("writer guard holds state")
    }
}

impl Drop for WriterGuard<'_> {
    fn drop(&mut self) {
        if let Some(state) = self.state.take()
            && let Ok(mut slot) = self.pool.slot.lock()
        {
            *slot = Some(state);
            self.pool.cv.notify_one();
        }
    }
}

pub struct SqliteStore {
    paths: StoragePaths,
    vfs_name: Option<String>,
    ro_pool: Option<Arc<RoPool>>,
    writer: Option<WriterPool>,
    next_token_id: AtomicU64,
    cancel_tokens: Mutex<Vec<(u64, Weak<AtomicBool>)>>,
    open_guard: Option<OpenStoreGuard>,
}

impl Drop for SqliteStore {
    fn drop(&mut self) {
        if let Some(ro_pool) = self.ro_pool.take() {
            if let Ok(mut inner) = ro_pool.state.lock() {
                inner.available.clear();
            }
            drop(ro_pool);
        }
        drop(self.writer.take());
        drop(self.open_guard.take());
    }
}

pub struct CancelTokenGuard<'a> {
    store: &'a SqliteStore,
    token_id: u64,
}

impl Drop for CancelTokenGuard<'_> {
    fn drop(&mut self) {
        if let Ok(mut tokens) = self.store.cancel_tokens.lock() {
            tokens.retain(|(id, weak)| *id != self.token_id && weak.strong_count() > 0);
        }
    }
}

fn open_connection(
    path: &Path,
    flags: OpenFlags,
    vfs_name: Option<&str>,
) -> Result<Connection, StorageError> {
    let conn = match vfs_name {
        Some(vfs) => Connection::open_with_flags_and_vfs(path, flags, vfs)?,
        None => Connection::open_with_flags(path, flags)?,
    };
    conn.create_scalar_function(
        "unicode_lower",
        1,
        FunctionFlags::SQLITE_UTF8 | FunctionFlags::SQLITE_DETERMINISTIC,
        |ctx| {
            let val: Option<String> = ctx.get(0)?;
            Ok(val.map(|s| s.to_lowercase()))
        },
    )?;
    Ok(conn)
}

impl SqliteStore {
    pub fn open(paths: StoragePaths) -> Result<Self, StorageError> {
        Self::open_with_vfs(paths, None)
    }

    pub fn open_with_vfs(
        paths: StoragePaths,
        vfs_name: Option<&str>,
    ) -> Result<Self, StorageError> {
        let mut open_guard = acquire_open_store_guard_with_vfs(&paths, vfs_name)?;
        if vfs_name.is_none() {
            sweep_orphan_staging_files(&paths)?;
            open_guard.attach_staging_locks(acquire_staging_shared_locks(&paths)?);
        }

        let writer_flags = OpenFlags::SQLITE_OPEN_READ_WRITE
            | OpenFlags::SQLITE_OPEN_CREATE
            | OpenFlags::SQLITE_OPEN_NO_MUTEX;
        let mut writer = open_connection(&paths.db_path(), writer_flags, vfs_name)?;
        writer.busy_timeout(Duration::from_millis(BUSY_TIMEOUT_MS))?;
        writer.execute_batch(
            "PRAGMA journal_mode = WAL;\nPRAGMA synchronous = NORMAL;\nPRAGMA foreign_keys = ON;\nPRAGMA journal_size_limit = 67108864;",
        )?;
        migrate_schema(&mut writer)?;

        // RO connections open only after writer WAL initialization and migration succeed.
        let ro_flags = OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX;
        let mut ro_conns = Vec::with_capacity(RO_POOL_SLOTS);
        for _ in 0..RO_POOL_SLOTS {
            let ro = open_connection(&paths.db_path(), ro_flags, vfs_name)?;
            ro.busy_timeout(Duration::from_millis(BUSY_TIMEOUT_MS))?;
            ro.execute_batch("PRAGMA query_only = ON;\nPRAGMA foreign_keys = ON;")?;
            ro_conns.push(ro);
        }

        Ok(Self {
            paths,
            vfs_name: vfs_name.map(ToOwned::to_owned),
            ro_pool: Some(Arc::new(RoPool {
                state: Mutex::new(RoPoolInner {
                    available: ro_conns,
                    checked_out: 0,
                    draining: false,
                }),
                slot_cv: Condvar::new(),
                idle_cv: Condvar::new(),
            })),
            writer: Some(WriterPool {
                slot: Mutex::new(Some(WriterState {
                    conn: writer,
                    pre_advert_log_rx_hops: PreAdvertLogRxHops::default(),
                    rx_log_inserts: HashMap::new(),
                })),
                cv: Condvar::new(),
            }),
            next_token_id: AtomicU64::new(1),
            cancel_tokens: Mutex::new(Vec::new()),
            open_guard: Some(open_guard),
        })
    }

    pub(crate) fn lock_writer(&self) -> Result<WriterGuard<'_>, StorageError> {
        let pool = self.writer.as_ref().ok_or(StorageError::PoisonedLock)?;
        let mut slot = pool.slot.lock().map_err(|_| StorageError::PoisonedLock)?;
        loop {
            if let Some(state) = slot.take() {
                return Ok(WriterGuard {
                    pool,
                    state: Some(state),
                });
            }
            slot = pool.cv.wait(slot).map_err(|_| StorageError::PoisonedLock)?;
        }
    }

    fn lock_writer_until(&self, deadline: Instant) -> Result<WriterGuard<'_>, StorageError> {
        let pool = self.writer.as_ref().ok_or(StorageError::PoisonedLock)?;
        let mut slot = pool.slot.lock().map_err(|_| StorageError::PoisonedLock)?;
        loop {
            if let Some(state) = slot.take() {
                return Ok(WriterGuard {
                    pool,
                    state: Some(state),
                });
            }
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                return Err(StorageError::BackgroundDrainTimeout { active_readers: 0 });
            }
            let (next_slot, wait_res) = pool
                .cv
                .wait_timeout(slot, remaining)
                .map_err(|_| StorageError::PoisonedLock)?;
            slot = next_slot;
            if wait_res.timed_out() && slot.is_none() {
                return Err(StorageError::BackgroundDrainTimeout { active_readers: 0 });
            }
        }
    }

    fn ro_pool(&self) -> Result<&Arc<RoPool>, StorageError> {
        self.ro_pool.as_ref().ok_or(StorageError::PoisonedLock)
    }

    pub fn paths(&self) -> &StoragePaths {
        &self.paths
    }

    pub fn vfs_name(&self) -> Option<&str> {
        self.vfs_name.as_deref()
    }

    pub fn register_cancel_token(
        &self,
        token: &Arc<AtomicBool>,
    ) -> Result<CancelTokenGuard<'_>, StorageError> {
        let token_id = self.next_token_id.fetch_add(1, Ordering::Relaxed);
        let mut tokens = self
            .cancel_tokens
            .lock()
            .map_err(|_| StorageError::PoisonedLock)?;
        tokens.retain(|(_, weak)| weak.strong_count() > 0);
        tokens.push((token_id, Arc::downgrade(token)));
        Ok(CancelTokenGuard {
            store: self,
            token_id,
        })
    }

    pub fn try_with_write<T, E, F>(&self, f: F) -> Result<T, E>
    where
        E: From<StorageError>,
        F: FnOnce(&mut Connection) -> Result<T, E>,
    {
        let mut writer = self.lock_writer()?;
        let result = f(&mut writer.conn);
        if !writer.conn.is_autocommit() {
            let _ = writer.conn.execute_batch("ROLLBACK;");
        }
        result
    }

    pub fn with_write<T, F>(&self, f: F) -> Result<T, StorageError>
    where
        F: FnOnce(&mut Connection) -> Result<T, StorageError>,
    {
        self.try_with_write(f)
    }

    pub fn with_write_tx<T, F>(&self, f: F) -> Result<T, StorageError>
    where
        F: FnOnce(&Transaction<'_>) -> Result<T, StorageError>,
    {
        let mut writer = self.lock_writer()?;
        let tx = writer
            .conn
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        let value = f(&tx)?;
        tx.commit()?;
        Ok(value)
    }

    pub(crate) fn exec_write(&self, sql: &str, params: impl Params) -> Result<usize, StorageError> {
        self.with_write_tx(|tx| Ok(tx.execute(sql, params)?))
    }

    pub(crate) fn exec_write_checked(
        &self,
        sql: &str,
        params: impl Params,
        missing: StorageError,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            if tx.execute(sql, params)? == 0 {
                return Err(missing);
            }
            Ok(())
        })
    }

    pub fn with_read<T, F>(&self, f: F) -> Result<T, StorageError>
    where
        F: FnOnce(&Connection) -> Result<T, StorageError>,
    {
        let mut slot = self.checkout_ro()?;
        let conn = slot.conn.as_mut().ok_or(StorageError::PoisonedLock)?;
        f(conn)
    }

    pub fn try_with_read_tx<T, E, F>(&self, f: F) -> Result<T, E>
    where
        E: From<StorageError>,
        F: FnOnce(&Transaction<'_>) -> Result<T, E>,
    {
        let mut slot = self.checkout_ro()?;
        let conn = slot.conn.as_mut().ok_or(StorageError::PoisonedLock)?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Deferred)
            .map_err(StorageError::from)?;
        let out = f(&tx)?;
        tx.commit().map_err(StorageError::from)?;
        Ok(out)
    }

    pub fn with_read_tx<T, F>(&self, f: F) -> Result<T, StorageError>
    where
        F: FnOnce(&Transaction<'_>) -> Result<T, StorageError>,
    {
        self.try_with_read_tx(f)
    }

    pub fn prepare_for_background(
        &self,
        timeout: Duration,
    ) -> Result<CheckpointReport, StorageError> {
        self.signal_cancel_tokens()?;

        let deadline = Instant::now() + timeout;
        let ro_pool = self.ro_pool()?;
        let _drain_guard = {
            let mut inner = ro_pool
                .state
                .lock()
                .map_err(|_| StorageError::PoisonedLock)?;
            inner.draining = true;
            while inner.checked_out > 0 {
                let remaining = deadline.saturating_duration_since(Instant::now());
                if remaining.is_zero() {
                    let active_readers = inner.checked_out;
                    inner.draining = false;
                    ro_pool.slot_cv.notify_all();
                    return Err(StorageError::BackgroundDrainTimeout { active_readers });
                }
                let (next_inner, wait_result) = ro_pool
                    .idle_cv
                    .wait_timeout(inner, remaining)
                    .map_err(|_| StorageError::PoisonedLock)?;
                inner = next_inner;
                if wait_result.timed_out() && inner.checked_out > 0 {
                    let active_readers = inner.checked_out;
                    inner.draining = false;
                    ro_pool.slot_cv.notify_all();
                    return Err(StorageError::BackgroundDrainTimeout { active_readers });
                }
            }
            DrainGuard { pool: ro_pool }
        };

        let writer = self.lock_writer_until(deadline)?;
        if !writer.conn.is_autocommit() {
            return Err(StorageError::ActiveWriteTransaction);
        }
        let ckpt_budget = deadline
            .saturating_duration_since(Instant::now())
            .max(Duration::from_millis(1));
        writer.conn.busy_timeout(ckpt_budget)?;
        let report_res = checkpoint_wal(&writer.conn, WalCheckpointMode::Truncate);
        let _ = writer
            .conn
            .busy_timeout(Duration::from_millis(BUSY_TIMEOUT_MS));
        let report = report_res?;
        if report.busy != 0 {
            checkpoint_wal(&writer.conn, WalCheckpointMode::Passive)
        } else {
            Ok(report)
        }
    }

    fn checkout_ro(&self) -> Result<RoSlotGuard<'_>, StorageError> {
        let ro_pool = self.ro_pool()?;
        let mut inner = ro_pool
            .state
            .lock()
            .map_err(|_| StorageError::PoisonedLock)?;
        loop {
            if !inner.draining
                && let Some(conn) = inner.available.pop()
            {
                inner.checked_out += 1;
                return Ok(RoSlotGuard {
                    pool: ro_pool,
                    conn: Some(conn),
                });
            }
            inner = ro_pool
                .slot_cv
                .wait(inner)
                .map_err(|_| StorageError::PoisonedLock)?;
        }
    }

    pub fn signal_cancel_tokens(&self) -> Result<(), StorageError> {
        let mut tokens = self
            .cancel_tokens
            .lock()
            .map_err(|_| StorageError::PoisonedLock)?;
        tokens.retain(|(_, weak)| {
            if let Some(flag) = weak.upgrade() {
                flag.store(true, Ordering::Release);
                true
            } else {
                false
            }
        });
        Ok(())
    }
}
