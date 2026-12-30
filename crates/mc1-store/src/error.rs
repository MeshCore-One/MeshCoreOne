use thiserror::Error;

pub const MAX_BACKUP_COMPRESSED_BYTES: u64 = 50 * 1_048_576;
pub const MAX_BACKUP_UNCOMPRESSED_BYTES: u64 = 512 * 1_048_576;
pub const MAX_SUPPORTED_BACKUP_VERSION: i64 = 3;

#[derive(Debug, Error)]
pub enum StorageError {
    #[error("sqlite error: {0}")]
    Sqlite(#[from] rusqlite::Error),
    #[error("io error: {0}")]
    Io(#[from] std::io::Error),
    #[error("unsupported schema version {found} > {max_supported}")]
    UnsupportedSchemaVersion { found: i32, max_supported: i32 },
    #[error("cannot run background checkpoint while write transaction is active")]
    ActiveWriteTransaction,
    #[error("background drain timed out with {active_readers} active reader(s)")]
    BackgroundDrainTimeout { active_readers: usize },
    #[error("foreign key violation on table {table} referencing {parent}")]
    ForeignKeyViolation { table: String, parent: String },
    #[error("system randomness unavailable")]
    RandomnessUnavailable,
    #[error("store synchronization lock poisoned")]
    PoisonedLock,
    #[error("json error: {0}")]
    Json(#[from] serde_json::Error),
    #[error("non-finite floating-point value in {field}")]
    NonFiniteFloat { field: &'static str },
    #[error("store is already open or being migrated at this path")]
    StoreAlreadyOpen,
    #[error("storage operation cancelled")]
    Cancelled,
    #[error("device not found")]
    DeviceNotFound,
    #[error("contact not found")]
    ContactNotFound,
    #[error("channel not found")]
    ChannelNotFound,
    #[error("message not found")]
    MessageNotFound,
    #[error("room membership not found")]
    RoomMembershipNotFound,
    #[error("remote admin target not found")]
    RemoteAdminTargetNotFound,
    #[error("radio erase pending")]
    RadioErasePending,
    #[error("operation not allowed on virtual local CLI contact")]
    VirtualLocalCliNotAllowed,
    #[error("invalid data: {0}")]
    InvalidData(&'static str),
}

impl StorageError {
    pub fn is_disk_full(&self) -> bool {
        match self {
            Self::Sqlite(rusqlite::Error::SqliteFailure(err, _)) => {
                err.code == rusqlite::ErrorCode::DiskFull
            }
            Self::Io(err) => err.kind() == std::io::ErrorKind::StorageFull,
            Self::Json(err) => err
                .io_error_kind()
                .is_some_and(|kind| kind == std::io::ErrorKind::StorageFull),
            _ => false,
        }
    }
}

#[derive(Debug, Error)]
pub enum BackupError {
    #[error("backup file is invalid or cannot be read")]
    InvalidFile,
    #[error("compressed payload exceeds limit ({actual_bytes} > {max_bytes})")]
    CompressedTooLarge { actual_bytes: u64, max_bytes: u64 },
    #[error("decompressed payload exceeds limit ({max_bytes} bytes)")]
    DecompressedTooLarge { max_bytes: u64 },
    #[error("unsupported backup version {found} > {max_supported}")]
    UnsupportedVersion { found: i64, max_supported: i64 },
    #[error("corrupted backup manifest")]
    CorruptedManifest,
    #[error("backup operation cancelled")]
    Cancelled,
    #[error("failed to create backup: {0}")]
    ExportFailed(String),
    #[error("failed to import backup: {0}")]
    ImportFailed(String),
    #[error("storage error: {0}")]
    Storage(#[from] StorageError),
    #[error("io error: {0}")]
    Io(#[from] std::io::Error),
    #[error("json error: {0}")]
    Json(#[from] serde_json::Error),
}

impl BackupError {
    pub fn is_disk_full(&self) -> bool {
        match self {
            Self::Storage(err) => err.is_disk_full(),
            Self::Io(err) => err.kind() == std::io::ErrorKind::StorageFull,
            Self::Json(err) => err
                .io_error_kind()
                .is_some_and(|kind| kind == std::io::ErrorKind::StorageFull),
            _ => false,
        }
    }
}

impl From<rusqlite::Error> for BackupError {
    fn from(err: rusqlite::Error) -> Self {
        Self::Storage(StorageError::Sqlite(err))
    }
}
