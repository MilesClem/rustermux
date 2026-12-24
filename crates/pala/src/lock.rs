//! Database locking, mirroring pacman's `db.lck` flock.
//!
//! Every transaction that mutates `var/lib/pala` or the package prefix takes
//! an exclusive lock so concurrent `pala` processes serialize.

use std::fs::{self, File};
use std::path::{Path, PathBuf};

use rustix::fs::{FlockOperation, flock};

#[derive(Clone, Debug)]
pub struct LockError(pub String);

impl std::fmt::Display for LockError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "lock error: {}", self.0)
    }
}

impl std::error::Error for LockError {}

/// An exclusive package-manager lock, released on drop.
pub struct Lock {
    file: File,
    path: PathBuf,
}

impl Lock {
    /// Acquire the exclusive database lock under `prefix/var/lib/pala/lock`.
    pub fn acquire(prefix: &Path) -> Result<Self, LockError> {
        let path = prefix.join("var/lib/pala/lock");
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent).map_err(|e| LockError(e.to_string()))?;
        }
        let file = fs::OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(false)
            .open(&path)
            .map_err(|e| LockError(e.to_string()))?;
        // Block until the lock is available.
        flock(&file, FlockOperation::LockExclusive).map_err(|e| LockError(e.to_string()))?;
        Ok(Self { file, path })
    }

    pub fn path(&self) -> &Path {
        &self.path
    }
}

impl Drop for Lock {
    fn drop(&mut self) {
        let _ = flock(&self.file, FlockOperation::Unlock);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn acquires_and_releases() {
        let dir = tempfile::tempdir().unwrap();
        {
            let lock = Lock::acquire(dir.path()).unwrap();
            assert!(lock.path().ends_with("var/lib/pala/lock"));
        }
        // Re-acquiring after drop succeeds.
        let _ = Lock::acquire(dir.path()).unwrap();
    }
}
