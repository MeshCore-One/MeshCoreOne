pub mod pool;
pub mod ro_pool;
pub mod schema;
pub mod schema_indexes;
pub mod schema_local;

use crate::codec::uuid_v4::UuidBytes;
use crate::error::StorageError;
use rusqlite::{Connection, OptionalExtension, Params, Row, types::Type};
use std::collections::{BTreeMap, HashSet};
use std::fs::{self, File, OpenOptions, TryLockError};
use std::io::ErrorKind;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};

pub use pool::{
    BUSY_TIMEOUT_MS, CancelTokenGuard, CheckpointReport, RO_POOL_SLOTS, SqliteStore,
    WalCheckpointMode,
};
pub use schema::{
    SCHEMA_VERSION, SYNC_INFRA_TABLES, SyncEntityKind, WITHOUT_ROWID_TABLES, create_all_tables,
    migrate_schema,
};
pub use schema_local::LOCAL_TABLES;

const DB_FILENAME: &str = "mc1.sqlite";
const WAL_FILENAME: &str = "mc1.sqlite-wal";
const SHM_FILENAME: &str = "mc1.sqlite-shm";
const LOCAL_STAGING_FILENAME: &str = "mc1.sqlite.staging";
const STAGING_LOCK_FILENAME: &str = ".mc1-staging.lock";
const BACKUP_STAGING_PREFIX: &str = "backup-staging-";
const BACKUP_EXPORT_TMP_SUFFIX: &str = ".mc1backup.tmp";
pub const MIGRATION_COPY_DIR_PREFIX: &str = "mc1-migration-copy-";
const STAGING_SUFFIXES: &[&str] = &[
    ".staging",
    ".staging-wal",
    ".staging-shm",
    ".staging-journal",
];

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StoragePaths {
    db_dir: PathBuf,
    staging_dir: PathBuf,
}

impl StoragePaths {
    pub fn new(db_dir: impl Into<PathBuf>, staging_dir: impl Into<PathBuf>) -> Self {
        Self {
            db_dir: db_dir.into(),
            staging_dir: staging_dir.into(),
        }
    }

    pub fn with_single_dir(dir: impl Into<PathBuf>) -> Self {
        let dir = dir.into();
        Self {
            db_dir: dir.clone(),
            staging_dir: dir,
        }
    }

    pub fn db_dir(&self) -> &Path {
        &self.db_dir
    }

    pub fn staging_dir(&self) -> &Path {
        &self.staging_dir
    }

    pub fn db_path(&self) -> PathBuf {
        self.db_dir.join(DB_FILENAME)
    }

    pub fn wal_path(&self) -> PathBuf {
        self.db_dir.join(WAL_FILENAME)
    }

    pub fn shm_path(&self) -> PathBuf {
        self.db_dir.join(SHM_FILENAME)
    }

    pub fn local_migration_staging_path(&self) -> PathBuf {
        self.db_dir.join(LOCAL_STAGING_FILENAME)
    }
}

pub(crate) struct StagingSharedLock(File);

impl Drop for StagingSharedLock {
    fn drop(&mut self) {
        let _ = self.0.unlock();
    }
}

fn open_staging_lock_file(dir: &Path) -> Result<File, StorageError> {
    fs::create_dir_all(dir)?;
    Ok(OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .open(dir.join(STAGING_LOCK_FILENAME))?)
}

pub(crate) fn acquire_staging_shared_lock_dir(
    dir: &Path,
) -> Result<StagingSharedLock, StorageError> {
    let file = open_staging_lock_file(dir)?;
    file.lock_shared()?;
    Ok(StagingSharedLock(file))
}

pub(crate) fn acquire_staging_shared_locks(
    paths: &StoragePaths,
) -> Result<Vec<StagingSharedLock>, StorageError> {
    let mut locks = Vec::with_capacity(2);
    locks.push(acquire_staging_shared_lock_dir(&paths.db_dir)?);
    if paths.staging_dir != paths.db_dir {
        locks.push(acquire_staging_shared_lock_dir(&paths.staging_dir)?);
    }
    Ok(locks)
}

pub fn sweep_orphan_staging_files(paths: &StoragePaths) -> Result<usize, StorageError> {
    fs::create_dir_all(&paths.db_dir)?;
    fs::create_dir_all(&paths.staging_dir)?;

    let mut dirs = Vec::with_capacity(2);
    dirs.push(paths.db_dir.as_path());
    if paths.staging_dir != paths.db_dir {
        dirs.push(paths.staging_dir.as_path());
    }

    let mut visited = HashSet::new();
    let mut removed = 0usize;
    for dir in dirs {
        let lock_file = open_staging_lock_file(dir)?;
        match lock_file.try_lock() {
            Ok(()) => {}
            Err(TryLockError::WouldBlock) => continue,
            Err(TryLockError::Error(err)) => return Err(StorageError::Io(err)),
        }
        let sweep_res = (|| -> Result<usize, StorageError> {
            let mut dir_removed = 0usize;
            for entry in fs::read_dir(dir)? {
                let entry = entry?;
                let path = entry.path();
                if !visited.insert(path.clone()) {
                    continue;
                }
                let file_type = match entry.file_type() {
                    Ok(ft) => ft,
                    Err(err) => {
                        ignore_not_found(err)?;
                        continue;
                    }
                };
                let Some(name) = entry.file_name().to_str().map(str::to_owned) else {
                    continue;
                };
                if name == STAGING_LOCK_FILENAME {
                    continue;
                }
                if file_type.is_dir() && name.starts_with(MIGRATION_COPY_DIR_PREFIX) {
                    match fs::remove_dir_all(&path) {
                        Ok(()) => dir_removed += 1,
                        Err(err) => ignore_not_found(err)?,
                    }
                    continue;
                }
                if !file_type.is_file() {
                    continue;
                }
                if is_orphan_staging_filename(&name) {
                    match fs::remove_file(&path) {
                        Ok(()) => dir_removed += 1,
                        Err(err) => ignore_not_found(err)?,
                    }
                }
            }
            Ok(dir_removed)
        })();
        let _ = lock_file.unlock();
        removed += sweep_res?;
    }

    Ok(removed)
}

pub(crate) fn blob_uuid(row: &Row<'_>, idx: usize) -> rusqlite::Result<UuidBytes> {
    let bytes: Vec<u8> = row.get(idx)?;
    bytes.try_into().map_err(|bad: Vec<u8>| {
        rusqlite::Error::InvalidColumnType(idx, format!("uuid({})", bad.len()), Type::Blob)
    })
}

pub(crate) fn opt_blob_uuid(row: &Row<'_>, idx: usize) -> rusqlite::Result<Option<UuidBytes>> {
    let opt: Option<Vec<u8>> = row.get(idx)?;
    opt.map(|bytes| {
        bytes.try_into().map_err(|bad: Vec<u8>| {
            rusqlite::Error::InvalidColumnType(idx, format!("uuid({})", bad.len()), Type::Blob)
        })
    })
    .transpose()
}

pub(crate) fn blob_sha256(row: &Row<'_>, idx: usize) -> rusqlite::Result<[u8; 32]> {
    let bytes: Vec<u8> = row.get(idx)?;
    bytes.try_into().map_err(|bad: Vec<u8>| {
        rusqlite::Error::InvalidColumnType(idx, format!("sha256({})", bad.len()), Type::Blob)
    })
}

pub(crate) fn opt_blob_sha256(row: &Row<'_>, idx: usize) -> rusqlite::Result<Option<[u8; 32]>> {
    let opt: Option<Vec<u8>> = row.get(idx)?;
    opt.map(|bytes| {
        bytes.try_into().map_err(|bad: Vec<u8>| {
            rusqlite::Error::InvalidColumnType(idx, format!("sha256({})", bad.len()), Type::Blob)
        })
    })
    .transpose()
}

pub(crate) fn query_all<T>(
    conn: &Connection,
    sql: &str,
    params: impl Params,
    mut map: impl FnMut(&Row<'_>) -> Result<T, StorageError>,
) -> Result<Vec<T>, StorageError> {
    let mut stmt = conn.prepare(sql)?;
    let mut rows = stmt.query(params)?;
    let mut out = Vec::new();
    while let Some(r) = rows.next()? {
        out.push(map(r)?);
    }
    Ok(out)
}

pub(crate) fn query_opt<T>(
    conn: &Connection,
    sql: &str,
    params: impl Params,
    map: impl FnOnce(&Row<'_>) -> Result<T, StorageError>,
) -> Result<Option<T>, StorageError> {
    conn.query_row(sql, params, |r| Ok(map(r)))
        .optional()?
        .transpose()
}

pub(crate) fn query_exists(
    conn: &Connection,
    sql: &str,
    params: impl Params,
) -> Result<bool, StorageError> {
    Ok(conn.query_row(sql, params, |r| r.get(0))?)
}

macro_rules! row_dto {
    ($row:expr => $ty:ident { $($body:tt)* }) => { $crate::db::row_dto!(@m $row, $ty, [] $($body)*) };
    (@m $row:expr, $ty:ident, [$($out:tt)*]) => { Ok($ty { $($out)* }) };
    (@m $row:expr, $ty:ident, [$($out:tt)*] $f:ident = $e:expr $(, $($rest:tt)*)?) => {
        $crate::db::row_dto!(@m $row, $ty, [$($out)* $f: $e,] $($($rest)*)?)
    };
    (@m $row:expr, $ty:ident, [$($out:tt)*] $f:ident : $k:ident $i:literal $(, $($rest:tt)*)?) => {
        $crate::db::row_dto!(@m $row, $ty, [$($out)* $f: $crate::db::row_dto!(@get $row, $k $i),] $($($rest)*)?)
    };
    (@get $row:expr, u $i:literal) => { $crate::db::blob_uuid($row, $i)? };
    (@get $row:expr, ou $i:literal) => { $crate::db::opt_blob_uuid($row, $i)? };
    (@get $row:expr, h $i:literal) => { $crate::db::blob_sha256($row, $i)? };
    (@get $row:expr, oh $i:literal) => { $crate::db::opt_blob_sha256($row, $i)? };
    (@get $row:expr, g $i:literal) => { $row.get($i)? };
}
pub(crate) use row_dto;

pub(crate) fn sql_placeholders(count: usize, start_index: usize) -> String {
    (0..count)
        .map(|i| format!("?{}", start_index + i))
        .collect::<Vec<_>>()
        .join(",")
}

pub(crate) fn blob_prefix_upper_bound(prefix: &[u8]) -> Option<Vec<u8>> {
    let mut upper = prefix.to_vec();
    for byte in upper.iter_mut().rev() {
        if *byte < u8::MAX {
            *byte += 1;
            return Some(upper);
        }
        *byte = 0;
    }
    None
}

fn is_orphan_staging_filename(name: &str) -> bool {
    name != STAGING_LOCK_FILENAME
        && (name.starts_with(BACKUP_STAGING_PREFIX)
            || name.starts_with(LOCAL_STAGING_FILENAME)
            || name.ends_with(BACKUP_EXPORT_TMP_SUFFIX)
            || STAGING_SUFFIXES.iter().any(|suffix| name.ends_with(suffix)))
}

#[derive(Clone, Copy)]
enum ActivePathState {
    OpenStore,
    #[cfg(feature = "apple-swiftdata-migration")]
    Migrating,
}

type ActivePathKey = (Option<String>, PathBuf);

fn active_paths() -> &'static Mutex<BTreeMap<ActivePathKey, ActivePathState>> {
    static PATHS: OnceLock<Mutex<BTreeMap<ActivePathKey, ActivePathState>>> = OnceLock::new();
    PATHS.get_or_init(|| Mutex::new(BTreeMap::new()))
}

fn canonical_db_key_with_vfs(
    paths: &StoragePaths,
    vfs_name: Option<&str>,
) -> Result<ActivePathKey, StorageError> {
    if let Some(vfs) = vfs_name {
        return Ok((Some(vfs.to_owned()), paths.db_path()));
    }
    fs::create_dir_all(&paths.db_dir)?;
    Ok((None, paths.db_dir.canonicalize()?.join(DB_FILENAME)))
}

pub(crate) struct OpenStoreGuard {
    key: ActivePathKey,
    staging_locks: Vec<StagingSharedLock>,
}

impl OpenStoreGuard {
    pub(crate) fn attach_staging_locks(&mut self, locks: Vec<StagingSharedLock>) {
        self.staging_locks = locks;
    }
}

impl Drop for OpenStoreGuard {
    fn drop(&mut self) {
        self.staging_locks.clear();
        if let Ok(mut map) = active_paths().lock()
            && matches!(map.get(&self.key), Some(ActivePathState::OpenStore))
        {
            map.remove(&self.key);
        }
    }
}

pub(crate) fn acquire_open_store_guard_with_vfs(
    paths: &StoragePaths,
    vfs_name: Option<&str>,
) -> Result<OpenStoreGuard, StorageError> {
    let key = canonical_db_key_with_vfs(paths, vfs_name)?;
    let mut map = active_paths()
        .lock()
        .map_err(|_| StorageError::PoisonedLock)?;
    if map.contains_key(&key) {
        return Err(StorageError::StoreAlreadyOpen);
    }
    map.insert(key.clone(), ActivePathState::OpenStore);
    Ok(OpenStoreGuard {
        key,
        staging_locks: Vec::new(),
    })
}

#[cfg(feature = "apple-swiftdata-migration")]
pub(crate) struct MigrationLockGuard {
    key: ActivePathKey,
    staging_locks: Vec<StagingSharedLock>,
}

#[cfg(feature = "apple-swiftdata-migration")]
impl MigrationLockGuard {
    pub(crate) fn attach_staging_locks(&mut self, locks: Vec<StagingSharedLock>) {
        self.staging_locks = locks;
    }
}

#[cfg(feature = "apple-swiftdata-migration")]
impl Drop for MigrationLockGuard {
    fn drop(&mut self) {
        self.staging_locks.clear();
        if let Ok(mut map) = active_paths().lock()
            && matches!(map.get(&self.key), Some(ActivePathState::Migrating))
        {
            map.remove(&self.key);
        }
    }
}

#[cfg(feature = "apple-swiftdata-migration")]
pub(crate) fn acquire_migration_guard(
    paths: &StoragePaths,
) -> Result<MigrationLockGuard, StorageError> {
    let key = canonical_db_key_with_vfs(paths, None)?;
    let mut map = active_paths()
        .lock()
        .map_err(|_| StorageError::PoisonedLock)?;
    if map.contains_key(&key) {
        return Err(StorageError::StoreAlreadyOpen);
    }
    map.insert(key.clone(), ActivePathState::Migrating);
    Ok(MigrationLockGuard {
        key,
        staging_locks: Vec::new(),
    })
}

fn ignore_not_found(err: std::io::Error) -> Result<(), StorageError> {
    if err.kind() == ErrorKind::NotFound {
        Ok(())
    } else {
        Err(StorageError::Io(err))
    }
}
