use crate::error::StorageError;
use rusqlite::Connection;
use std::sync::Condvar;
use std::sync::Mutex;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct CheckpointReport {
    pub busy: i64,
    pub log_frames: i64,
    pub checkpointed_frames: i64,
}

pub(crate) struct RoPoolInner {
    pub(crate) available: Vec<Connection>,
    pub(crate) checked_out: usize,
    pub(crate) draining: bool,
}

pub(crate) struct RoPool {
    pub(crate) state: Mutex<RoPoolInner>,
    pub(crate) slot_cv: Condvar,
    pub(crate) idle_cv: Condvar,
}

pub(crate) struct RoSlotGuard<'a> {
    pub(crate) pool: &'a RoPool,
    pub(crate) conn: Option<Connection>,
}

impl Drop for RoSlotGuard<'_> {
    fn drop(&mut self) {
        let Some(conn) = self.conn.take() else {
            return;
        };
        if !conn.is_autocommit() {
            let _ = conn.execute_batch("ROLLBACK;");
        }
        let Ok(mut inner) = self.pool.state.lock() else {
            return;
        };
        inner.available.push(conn);
        inner.checked_out = inner.checked_out.saturating_sub(1);
        if inner.checked_out == 0 {
            self.pool.idle_cv.notify_all();
        }
        self.pool.slot_cv.notify_one();
    }
}

pub(crate) struct DrainGuard<'a> {
    pub(crate) pool: &'a RoPool,
}

impl Drop for DrainGuard<'_> {
    fn drop(&mut self) {
        if let Ok(mut inner) = self.pool.state.lock() {
            inner.draining = false;
            self.pool.slot_cv.notify_all();
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WalCheckpointMode {
    Passive,
    Full,
    Restart,
    Truncate,
}

impl WalCheckpointMode {
    const fn as_pragma_sql(self) -> &'static str {
        match self {
            Self::Passive => "PRAGMA wal_checkpoint(PASSIVE);",
            Self::Full => "PRAGMA wal_checkpoint(FULL);",
            Self::Restart => "PRAGMA wal_checkpoint(RESTART);",
            Self::Truncate => "PRAGMA wal_checkpoint(TRUNCATE);",
        }
    }
}

pub fn checkpoint_wal(
    conn: &Connection,
    mode: WalCheckpointMode,
) -> Result<CheckpointReport, StorageError> {
    let report = conn.query_row(mode.as_pragma_sql(), [], |row| {
        Ok(CheckpointReport {
            busy: row.get(0)?,
            log_frames: row.get(1)?,
            checkpointed_frames: row.get(2)?,
        })
    })?;
    Ok(report)
}
