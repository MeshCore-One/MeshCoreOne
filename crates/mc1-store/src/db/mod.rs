pub mod pool;
pub mod ro_pool;
pub mod schema;
pub mod schema_indexes;
pub mod schema_local;

use crate::codec::uuid_v4::UuidBytes;
use crate::error::StorageError;
use rusqlite::{Connection, OptionalExtension, Params, Row, types::Type};
use std::collections::{BTreeMap, HashSet};
use std::fs;
use std::io::ErrorKind;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};

pub use pool::{
    BUSY_TIMEOUT_MS, CancelTokenGuard, CheckpointReport, RO_POOL_SLOTS, SqliteStore,
    WalCheckpointMode,
};
pub use schema::{SCHEMA_VERSION, create_all_tables, migrate_schema};

const DB_FILENAME: &str = "mc1.sqlite";
const WAL_FILENAME: &str = "mc1.sqlite-wal";
const SHM_FILENAME: &str = "mc1.sqlite-shm";
const LOCAL_STAGING_FILENAME: &str = "mc1.sqlite.staging";
const BACKUP_STAGING_PREFIX: &str = "backup-staging-";
const BACKUP_EXPORT_TMP_SUFFIX: &str = ".mc1backup.tmp";
pub const MIGRATION_COPY_DIR_PREFIX: &str = "mc1-migration-copy-";
pub const ROLLBACK_ARCHIVE_PREFIX: &str = "mc1-rollback-archive-";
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
            if file_type.is_dir() && name.starts_with(MIGRATION_COPY_DIR_PREFIX) {
                match fs::remove_dir_all(&path) {
                    Ok(()) => removed += 1,
                    Err(err) => ignore_not_found(err)?,
                }
                continue;
            }
            if !file_type.is_file() {
                continue;
            }
            if is_orphan_staging_filename(&name) {
                match fs::remove_file(&path) {
                    Ok(()) => removed += 1,
                    Err(err) => ignore_not_found(err)?,
                }
            }
        }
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
    name.starts_with(BACKUP_STAGING_PREFIX)
        || name.starts_with(LOCAL_STAGING_FILENAME)
        || name.ends_with(BACKUP_EXPORT_TMP_SUFFIX)
        || STAGING_SUFFIXES.iter().any(|suffix| name.ends_with(suffix))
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

pub(crate) struct OpenStoreGuard(ActivePathKey);

impl Drop for OpenStoreGuard {
    fn drop(&mut self) {
        if let Ok(mut map) = active_paths().lock()
            && matches!(map.get(&self.0), Some(ActivePathState::OpenStore))
        {
            map.remove(&self.0);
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
    Ok(OpenStoreGuard(key))
}

#[cfg(feature = "apple-swiftdata-migration")]
pub(crate) struct MigrationLockGuard(ActivePathKey);

#[cfg(feature = "apple-swiftdata-migration")]
impl Drop for MigrationLockGuard {
    fn drop(&mut self) {
        if let Ok(mut map) = active_paths().lock()
            && matches!(map.get(&self.0), Some(ActivePathState::Migrating))
        {
            map.remove(&self.0);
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
    Ok(MigrationLockGuard(key))
}

fn ignore_not_found(err: std::io::Error) -> Result<(), StorageError> {
    if err.kind() == ErrorKind::NotFound {
        Ok(())
    } else {
        Err(StorageError::Io(err))
    }
}
