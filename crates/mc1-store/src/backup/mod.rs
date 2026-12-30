pub mod commit;
pub mod dto;
pub mod export;
pub mod preferences;
pub mod serde_codecs;
pub mod stage;
pub mod wire_v1_v2;
pub mod wire_v3;

pub use commit::{ImportResult, ImportedDeviceSummary};

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::Arc;

pub type VfsStagingCleanup = Arc<dyn Fn(&Path) + Send + Sync>;

pub(crate) fn unlink_staging_path(path: PathBuf, cleanup: Option<&VfsStagingCleanup>) {
    if let Some(cleanup_fn) = cleanup {
        cleanup_fn(&path);
    } else {
        let _ = fs::remove_file(path);
    }
}

pub(crate) struct UnlinkGuard {
    path: Option<PathBuf>,
    vfs_cleanup: Option<VfsStagingCleanup>,
}

impl UnlinkGuard {
    pub(crate) fn new(path: PathBuf, vfs_cleanup: Option<VfsStagingCleanup>) -> Self {
        Self {
            path: Some(path),
            vfs_cleanup,
        }
    }

    pub(crate) fn path(&self) -> Option<&Path> {
        self.path.as_deref()
    }

    pub(crate) fn into_parts(mut self) -> Option<(PathBuf, Option<VfsStagingCleanup>)> {
        let cleanup = self.vfs_cleanup.take();
        self.path.take().map(|path| (path, cleanup))
    }

    pub(crate) fn disarm(&mut self) {
        self.path = None;
        self.vfs_cleanup = None;
    }
}

impl Drop for UnlinkGuard {
    fn drop(&mut self) {
        let cleanup = self.vfs_cleanup.take();
        if let Some(path) = self.path.take() {
            unlink_staging_path(path, cleanup.as_ref());
        }
    }
}
