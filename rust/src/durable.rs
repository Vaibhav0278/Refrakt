//! Making changes survive power loss. A new, renamed or removed name is only
//! safe once its folder has been synced, so that has to happen before anything
//! that depends on it, such as removing the original of a move.

use std::collections::BTreeSet;
use std::fs::File;
use std::io;
use std::path::{Path, PathBuf};

/// Syncs a folder. Volumes that do not offer this are let through; a real
/// write failure is reported.
pub fn sync_dir(folder: &Path) -> io::Result<()> {
    let result = File::open(folder).and_then(|f| f.sync_all());
    match result {
        Err(e)
            if matches!(
                e.raw_os_error(),
                Some(libc::EINVAL | libc::ENOSYS | libc::EOPNOTSUPP | libc::EACCES | libc::EPERM)
            ) =>
        {
            Ok(())
        }
        other => other,
    }
}

pub fn sync_parent(path: &Path) -> io::Result<()> {
    path.parent().map_or(Ok(()), sync_dir)
}

/// Folders with new names in them, synced together once the work is done. Only
/// for work that removes nothing.
#[derive(Default)]
pub struct Dirty(BTreeSet<PathBuf>);

impl Dirty {
    /// `path` was created or renamed into place.
    pub fn add(&mut self, path: &Path) {
        if let Some(parent) = path.parent() {
            self.0.insert(parent.to_path_buf());
        }
    }

    pub fn sync(&self) -> io::Result<()> {
        self.0.iter().try_for_each(|folder| sync_dir(folder))
    }
}
