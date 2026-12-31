use mc1_app::{AppEngineError, OpError, StepError};
use mc1_store::{BackupError, StorageError};
use meshcore::KeygenError;
use thiserror::Error;

#[derive(Debug, Error, uniffi::Error)]
pub enum FfiError {
    #[error("invalid argument: {detail}")]
    InvalidArgument { detail: String },
    #[error("invalid state: {detail}")]
    InvalidState { detail: String },
    #[error("message too long ({actual} > {max} bytes)")]
    MessageTooLong { max: u32, actual: u32 },
    #[error("frame payload too large ({actual} > {max} bytes)")]
    FrameTooLarge { max: u32, actual: u32 },
    #[error("channel data requires firmware version 11 or newer")]
    ChannelDataUnsupported,
    #[error("not connected")]
    NotConnected,
    #[error("radio is connected")]
    RadioConnected,
    #[error("device is locked")]
    DeviceLocked,
    #[error("runtime is closed")]
    Closed,
    #[error("operation cancelled")]
    Cancelled,
    #[error("not found: {detail}")]
    NotFound { detail: String },
    #[error("storage error: {detail}")]
    Storage { detail: String },
    #[error("disk full")]
    DiskFull,
    #[error("background drain timed out with {active_readers} active reader(s)")]
    BackgroundDrainTimeout { active_readers: u32 },
    #[error("unsupported schema version {found} > {max_supported}")]
    UnsupportedSchemaVersion { found: i32, max_supported: i32 },
    #[error("radio erase pending")]
    RadioErasePending,
    #[error("operation not allowed on virtual local CLI contact")]
    VirtualLocalCliNotAllowed,
    #[error("crypto error: {detail}")]
    Crypto { detail: String },
    #[error("backup file exceeds limit ({actual_bytes} > {max_bytes})")]
    BackupFileTooLarge { actual_bytes: u64, max_bytes: u64 },
    #[error("decompressed backup exceeds limit ({max_bytes} bytes)")]
    BackupDecompressedTooLarge { max_bytes: u64 },
    #[error("unsupported backup version {found} > {max_supported}")]
    BackupUnsupportedVersion { found: i64, max_supported: i64 },
    #[error("corrupted backup manifest")]
    BackupCorruptedManifest,
    #[error("invalid backup file: {detail}")]
    BackupInvalidFile { detail: String },
    #[error("backup error: {detail}")]
    Backup { detail: String },
    #[error("session error: {detail}")]
    Session { detail: String },
    #[error("keygen error: {detail}")]
    Keygen { detail: String },
    #[error("invalid vanity keygen prefix: {detail}")]
    KeygenInvalidPrefix { detail: String },
    #[error("reserved vanity keygen prefix: {detail}")]
    KeygenReservedPrefix { detail: String },
    #[error("I/O error: {detail}")]
    Io { detail: String },
    #[error("operation failed: {error}")]
    Op { error: OpError },
}

impl From<OpError> for FfiError {
    fn from(err: OpError) -> Self {
        match err {
            OpError::DeviceLocked => Self::DeviceLocked,
            OpError::NotConnected => Self::NotConnected,
            OpError::Cancelled => Self::Cancelled,
            OpError::VirtualLocalCliNotAllowed => Self::VirtualLocalCliNotAllowed,
            OpError::StorageError(detail) => Self::Storage { detail },
            error => Self::Op { error },
        }
    }
}

impl From<StorageError> for FfiError {
    fn from(err: StorageError) -> Self {
        if err.is_disk_full() {
            return Self::DiskFull;
        }
        use StorageError as S;
        match err {
            S::Cancelled => Self::Cancelled,
            S::BackgroundDrainTimeout { active_readers } => Self::BackgroundDrainTimeout {
                active_readers: u32::try_from(active_readers).unwrap_or(u32::MAX),
            },
            S::UnsupportedSchemaVersion {
                found,
                max_supported,
            } => Self::UnsupportedSchemaVersion {
                found,
                max_supported,
            },
            S::RadioErasePending => Self::RadioErasePending,
            S::VirtualLocalCliNotAllowed => Self::VirtualLocalCliNotAllowed,
            S::StoreAlreadyOpen | S::ActiveWriteTransaction => Self::InvalidState {
                detail: err.to_string(),
            },
            S::NonFiniteFloat { .. } | S::InvalidData(_) => Self::InvalidArgument {
                detail: err.to_string(),
            },
            S::DeviceNotFound
            | S::ContactNotFound
            | S::ChannelNotFound
            | S::MessageNotFound
            | S::RoomMembershipNotFound
            | S::RemoteAdminTargetNotFound => Self::NotFound {
                detail: err.to_string(),
            },
            _ => Self::Storage {
                detail: err.to_string(),
            },
        }
    }
}

impl From<BackupError> for FfiError {
    fn from(err: BackupError) -> Self {
        if err.is_disk_full() {
            return Self::DiskFull;
        }
        use BackupError as B;
        match err {
            B::Cancelled => Self::Cancelled,
            B::Storage(s) => Self::from(s),
            B::CompressedTooLarge {
                actual_bytes,
                max_bytes,
            } => Self::BackupFileTooLarge {
                actual_bytes,
                max_bytes,
            },
            B::DecompressedTooLarge { max_bytes } => Self::BackupDecompressedTooLarge { max_bytes },
            B::UnsupportedVersion {
                found,
                max_supported,
            } => Self::BackupUnsupportedVersion {
                found,
                max_supported,
            },
            B::CorruptedManifest => Self::BackupCorruptedManifest,
            B::InvalidFile | B::Json(_) => Self::BackupInvalidFile {
                detail: err.to_string(),
            },
            B::ExportFailed(_) | B::ImportFailed(_) | B::Io(_) => Self::Backup {
                detail: err.to_string(),
            },
        }
    }
}

impl From<StepError> for FfiError {
    fn from(err: StepError) -> Self {
        Self::from(err.error)
    }
}

impl From<AppEngineError> for FfiError {
    fn from(err: AppEngineError) -> Self {
        match err {
            AppEngineError::NotConnected => Self::NotConnected,
            AppEngineError::Storage(s) => Self::from(s),
            AppEngineError::Session(_) => Self::Session {
                detail: err.to_string(),
            },
            AppEngineError::Crypto(_) => Self::Crypto {
                detail: err.to_string(),
            },
            AppEngineError::InvalidState(_) => Self::InvalidState {
                detail: err.to_string(),
            },
            AppEngineError::Op(op) => Self::from(op),
        }
    }
}

impl From<KeygenError> for FfiError {
    fn from(err: KeygenError) -> Self {
        match err {
            KeygenError::Cancelled => Self::Cancelled,
            KeygenError::InvalidPrefix => Self::KeygenInvalidPrefix {
                detail: err.to_string(),
            },
            KeygenError::ReservedPrefix => Self::KeygenReservedPrefix {
                detail: err.to_string(),
            },
            KeygenError::MaxAttemptsExceeded => Self::Keygen {
                detail: err.to_string(),
            },
        }
    }
}

impl From<mc1_codecs::media::ChannelMessagePreflightError> for FfiError {
    fn from(err: mc1_codecs::media::ChannelMessagePreflightError) -> Self {
        use mc1_codecs::media::ChannelMessagePreflightError as E;
        match err {
            E::MessageTooLong { max, actual } => Self::MessageTooLong {
                max: u32::try_from(max).unwrap_or(u32::MAX),
                actual: u32::try_from(actual).unwrap_or(u32::MAX),
            },
            E::ChannelDataUnsupported => Self::ChannelDataUnsupported,
            E::InvalidDatagramPayload => Self::InvalidArgument {
                detail: err.to_string(),
            },
            E::NotConnected => Self::NotConnected,
        }
    }
}

impl From<std::io::Error> for FfiError {
    fn from(err: std::io::Error) -> Self {
        if err.kind() == std::io::ErrorKind::StorageFull {
            return Self::DiskFull;
        }
        Self::Io {
            detail: err.to_string(),
        }
    }
}

pub(crate) fn parse_key64(bytes: &[u8], field: &str) -> Result<[u8; 64], FfiError> {
    bytes.try_into().map_err(|_| FfiError::InvalidArgument {
        detail: format!("{field} must be 64 bytes, got {}", bytes.len()),
    })
}

pub(crate) fn lock_unpoisoned<T>(mutex: &std::sync::Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|p| p.into_inner())
}
