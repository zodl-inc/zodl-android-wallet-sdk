//! The file system as the OHTTP state needs it: the directory of the anti-rollback and relay
//! weights state, the relay weights state file, and the removal of an unreadable anti-rollback
//! state. A capability the entry points hand to the configuration code ([`SystemStateFiles`]
//! there), so that the code that decides makes no file system call of its own.

use std::path::Path;

use zodl_ohttp_client::{FileRelayWeightsStorage, StorageError};

/// What the configuration code may do on the file system.
pub(crate) trait StateFiles: Sync {
    /// Makes sure the state directory `dir` exists, creating it (and its parents) if needed.
    fn prepare_directory(&self, dir: &Path) -> std::io::Result<()>;

    /// Opens the relay weights state file at `path` (created on its first write; the lock of its
    /// one writer is taken here).
    fn open_relay_weights(&self, path: &Path) -> Result<FileRelayWeightsStorage, StorageError>;

    /// Removes the file at `path`; a file that is already gone is no error.
    fn remove_file(&self, path: &Path) -> std::io::Result<()>;
}

/// The real file system.
pub(crate) struct SystemStateFiles;

impl StateFiles for SystemStateFiles {
    fn prepare_directory(&self, dir: &Path) -> std::io::Result<()> {
        std::fs::create_dir_all(dir)
    }

    fn open_relay_weights(&self, path: &Path) -> Result<FileRelayWeightsStorage, StorageError> {
        FileRelayWeightsStorage::open(path)
    }

    fn remove_file(&self, path: &Path) -> std::io::Result<()> {
        match std::fs::remove_file(path) {
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
            other => other,
        }
    }
}
