use crate::custom_types::UuidBytes;
use crate::error::{FfiError, lock_unpoisoned};
use crate::runtime::{FfiCancelToken, Mc1Runtime};
use mc1_store::BackupError;
use mc1_store::backup::commit::{
    ImportResult, ImportedDeviceSummary, PerTypeCounts, commit_staged_backup,
};
use mc1_store::backup::dto::{BackupManifest, BackupModelKind};
use mc1_store::backup::export::{ExportMetadata, export_backup_to_path};
use mc1_store::backup::preferences::BackupUserDefaultsDto;
use mc1_store::backup::stage::{
    BackupLimits, BackupSource, StagedBackup, stage_backup, stage_backup_reader_with_limits,
};
use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiBackupManifest {
    pub version: i64,
    pub export_date: f64,
    pub app_version: String,
    pub app_build: String,
    pub user_defaults: Option<BackupUserDefaultsDto>,
    pub manifest: BackupManifest,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiAffectedChannelSlots {
    pub radio_id: UuidBytes,
    pub slots: Vec<u8>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiImportResult {
    pub total_inserted: u64,
    pub total_merged: u64,
    pub total_skipped: u64,
    pub total_dropped: u64,
    pub user_defaults_restored: bool,
    pub has_restored_changes: bool,
    pub user_defaults: Option<BackupUserDefaultsDto>,
    pub counts_by_model: HashMap<BackupModelKind, PerTypeCounts>,
    pub channel_slots_affected: Vec<FfiAffectedChannelSlots>,
    pub restored_devices: Vec<ImportedDeviceSummary>,
}

impl FfiImportResult {
    fn from_result(r: &ImportResult, user_defaults: Option<BackupUserDefaultsDto>) -> Self {
        let counts_by_model = BackupModelKind::ALL
            .into_iter()
            .map(|k| (k, r.counts.get(&k).copied().unwrap_or_default()))
            .collect();
        let channel_slots_affected = r
            .channel_slots_affected_by_import
            .iter()
            .map(|(rid, s)| FfiAffectedChannelSlots {
                radio_id: *rid,
                slots: s.iter().copied().collect(),
            })
            .collect();
        Self {
            total_inserted: r.total_inserted(),
            total_merged: r.total_merged(),
            total_skipped: r.total_skipped(),
            total_dropped: r.total_dropped(),
            user_defaults_restored: r.user_defaults_restored,
            has_restored_changes: r.has_restored_changes(),
            user_defaults,
            counts_by_model,
            channel_slots_affected,
            restored_devices: r.restored_devices.clone(),
        }
    }
}

#[derive(uniffi::Object)]
pub struct FfiStagedBackup {
    inner: Mutex<Option<StagedBackup>>,
    manifest: FfiBackupManifest,
}

impl FfiStagedBackup {
    pub(crate) fn from_staged(staged: StagedBackup) -> Result<Arc<Self>, FfiError> {
        let manifest = FfiBackupManifest {
            version: staged.version,
            export_date: staged.export_date,
            app_version: staged.app_version.clone(),
            app_build: staged.app_build.clone(),
            user_defaults: staged.user_defaults.clone(),
            manifest: staged.manifest.clone(),
        };
        Ok(Arc::new(Self {
            manifest,
            inner: Mutex::new(Some(staged)),
        }))
    }

    fn take(&self) -> Result<StagedBackup, FfiError> {
        lock_unpoisoned(&self.inner)
            .take()
            .ok_or_else(|| FfiError::InvalidState {
                detail: "staged backup has already been consumed or cancelled".to_owned(),
            })
    }
}

#[uniffi::export]
impl FfiStagedBackup {
    pub fn manifest(&self) -> FfiBackupManifest {
        self.manifest.clone()
    }
    pub fn cancel(&self) {
        if let Some(staged) = lock_unpoisoned(&self.inner).take() {
            staged.cancel();
        }
    }
}

impl Drop for FfiStagedBackup {
    fn drop(&mut self) {
        self.cancel();
    }
}

struct CommitQuiesceGuard<'a> {
    runtime: &'a Mc1Runtime,
    now_unix: u32,
    active: bool,
}

impl Drop for CommitQuiesceGuard<'_> {
    fn drop(&mut self) {
        if self.active {
            let _ = self.runtime.finish_backup_commit(false, self.now_unix);
        }
    }
}

#[cfg(unix)]
fn dup_borrowed_fd_cloexec(raw_fd: i32) -> Result<std::os::fd::OwnedFd, FfiError> {
    use std::os::fd::FromRawFd;
    if raw_fd < 0 {
        return Err(FfiError::InvalidArgument {
            detail: format!("invalid borrowed file descriptor: {raw_fd}"),
        });
    }
    // SAFETY: fcntl(F_DUPFD_CLOEXEC) duplicates the borrowed fd without closing the caller's fd.
    let dup_fd = unsafe { libc::fcntl(raw_fd, libc::F_DUPFD_CLOEXEC, 0) };
    if dup_fd < 0 {
        return Err(std::io::Error::last_os_error().into());
    }
    // SAFETY: dup_fd is a freshly minted, non-negative, CLOEXEC fd owned solely here.
    Ok(unsafe { std::os::fd::OwnedFd::from_raw_fd(dup_fd) })
}

#[cfg(unix)]
#[derive(Debug)]
struct BorrowedFdCancelled;

#[cfg(unix)]
impl std::fmt::Display for BorrowedFdCancelled {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("backup staging cancelled")
    }
}

#[cfg(unix)]
impl std::error::Error for BorrowedFdCancelled {}

#[cfg(unix)]
const SEQUENTIAL_POLL_INTERVAL_MS: libc::c_int = 50;

#[cfg(unix)]
enum BorrowedFdReader {
    Positional {
        file: std::fs::File,
        offset: u64,
    },
    Sequential {
        file: std::fs::File,
        cancel: Arc<AtomicBool>,
    },
}

#[cfg(unix)]
impl std::io::Read for BorrowedFdReader {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        use std::os::fd::AsRawFd;
        use std::os::unix::fs::FileExt;
        if buf.is_empty() {
            return Ok(0);
        }
        loop {
            match self {
                Self::Positional { file, offset } => match file.read_at(buf, *offset) {
                    Ok(n) => {
                        *offset = offset.saturating_add(n as u64);
                        return Ok(n);
                    }
                    Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                    Err(e) => return Err(e),
                },
                Self::Sequential { file, cancel } => {
                    if cancel.load(Ordering::Acquire) {
                        return Err(std::io::Error::other(BorrowedFdCancelled));
                    }
                    let mut pfd = libc::pollfd {
                        fd: file.as_raw_fd(),
                        events: libc::POLLIN,
                        revents: 0,
                    };
                    // SAFETY: pfd points to a valid pollfd referencing the open OwnedFd held by `file`.
                    let rc = unsafe { libc::poll(&mut pfd, 1, SEQUENTIAL_POLL_INTERVAL_MS) };
                    if rc == 0 {
                        continue;
                    }
                    if rc < 0 {
                        let err = std::io::Error::last_os_error();
                        if err.kind() == std::io::ErrorKind::Interrupted {
                            continue;
                        }
                        return Err(err);
                    }
                    if (pfd.revents & libc::POLLNVAL) != 0 {
                        return Err(std::io::Error::from_raw_os_error(libc::EBADF));
                    }
                    match file.read(buf) {
                        Err(e)
                            if matches!(
                                e.kind(),
                                std::io::ErrorKind::Interrupted | std::io::ErrorKind::WouldBlock
                            ) =>
                        {
                            continue;
                        }
                        other => return other,
                    }
                }
            }
        }
    }
}

impl Mc1Runtime {
    fn with_cancel<R>(
        &self,
        cancel: &Arc<FfiCancelToken>,
        f: impl FnOnce(&mc1_store::db::SqliteStore) -> Result<R, FfiError>,
    ) -> Result<R, FfiError> {
        self.with_store(|store| {
            if cancel.is_cancelled() {
                return Err(FfiError::Cancelled);
            }
            let _guard = store.register_cancel_token(cancel.flag())?;
            self.ensure_open()?;
            f(store)
        })
    }
    fn stage(
        &self,
        src: BackupSource,
        cancel: &Arc<FfiCancelToken>,
    ) -> Result<Arc<FfiStagedBackup>, FfiError> {
        self.with_cancel(cancel, |_| {
            FfiStagedBackup::from_staged(stage_backup(
                src,
                self.paths.staging_dir(),
                cancel.flag(),
            )?)
        })
    }
}

#[uniffi::export]
impl Mc1Runtime {
    #[allow(clippy::too_many_arguments)]
    pub fn export_backup_to_path(
        &self,
        output_path: String,
        export_date: f64,
        app_version: String,
        app_build: String,
        user_defaults: Option<BackupUserDefaultsDto>,
        cancel: Arc<FfiCancelToken>,
    ) -> Result<FfiBackupManifest, FfiError> {
        self.with_cancel(&cancel, |store| {
            let meta = ExportMetadata {
                export_date,
                app_version: app_version.clone(),
                app_build: app_build.clone(),
                user_defaults,
            };
            let exp =
                export_backup_to_path(store, &PathBuf::from(output_path), &meta, cancel.flag())?;
            Ok(FfiBackupManifest {
                version: exp.version,
                export_date,
                app_version,
                app_build,
                user_defaults: meta.user_defaults,
                manifest: exp.manifest,
            })
        })
    }

    pub fn stage_backup_from_path(
        &self,
        path: String,
        cancel: Arc<FfiCancelToken>,
    ) -> Result<Arc<FfiStagedBackup>, FfiError> {
        self.stage(BackupSource::Path(PathBuf::from(path)), &cancel)
    }

    pub fn stage_backup_from_borrowed_fd(
        &self,
        raw_fd: i32,
        cancel: Arc<FfiCancelToken>,
    ) -> Result<Arc<FfiStagedBackup>, FfiError> {
        #[cfg(unix)]
        {
            self.with_cancel(&cancel, |_| {
                let file = std::fs::File::from(dup_borrowed_fd_cloexec(raw_fd)?);
                let limits = BackupLimits::default();
                let meta = file.metadata()?;
                if meta.is_dir() {
                    return Err(BackupError::InvalidFile.into());
                }
                let reader = if meta.is_file() {
                    if meta.len() > limits.max_compressed_bytes {
                        return Err(BackupError::CompressedTooLarge {
                            actual_bytes: meta.len(),
                            max_bytes: limits.max_compressed_bytes,
                        }
                        .into());
                    }
                    BorrowedFdReader::Positional { file, offset: 0 }
                } else {
                    BorrowedFdReader::Sequential {
                        file,
                        cancel: Arc::clone(cancel.flag()),
                    }
                };
                match stage_backup_reader_with_limits(
                    reader,
                    self.paths.staging_dir(),
                    cancel.flag(),
                    limits,
                ) {
                    Ok(staged) => FfiStagedBackup::from_staged(staged),
                    Err(BackupError::Cancelled) => Err(FfiError::Cancelled),
                    Err(BackupError::Io(err))
                        if err
                            .get_ref()
                            .is_some_and(|source| source.is::<BorrowedFdCancelled>()) =>
                    {
                        Err(FfiError::Cancelled)
                    }
                    Err(err) => Err(err.into()),
                }
            })
        }
        #[cfg(not(unix))]
        {
            let _ = (raw_fd, cancel);
            Err(FfiError::InvalidState {
                detail: "borrowed file descriptors are only supported on Unix targets".to_owned(),
            })
        }
    }

    pub fn commit_staged_backup(
        &self,
        staged: Arc<FfiStagedBackup>,
        now_unix: u32,
        mut local_user_defaults: Option<BackupUserDefaultsDto>,
        cancel: Arc<FfiCancelToken>,
    ) -> Result<FfiImportResult, FfiError> {
        self.with_backup_commit_cancel(&cancel, || {
            self.begin_backup_commit()?;
            let mut guard = CommitQuiesceGuard {
                runtime: self,
                now_unix,
                active: true,
            };
            let res = self.with_store(|store| {
                Ok(commit_staged_backup(
                    store,
                    staged.take()?,
                    now_unix,
                    local_user_defaults.as_mut(),
                    cancel.flag(),
                )?)
            })?;
            guard.active = false;
            self.finish_backup_commit(true, now_unix)?;
            let ud = res
                .user_defaults_restored
                .then_some(local_user_defaults)
                .flatten();
            Ok(FfiImportResult::from_result(&res, ud))
        })
    }
}
