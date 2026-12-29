use std::ffi::OsString;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read};
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};
use std::sync::atomic::Ordering::Relaxed;

use crate::durable::{self, Dirty};
use crate::job::Job;
use crate::journal::Journal;
use crate::list;
use crate::names;

/// What to do when the destination name is already taken.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Conflict {
    KeepBoth,
    Overwrite,
    Skip,
}

impl Conflict {
    pub fn from_code(code: i32) -> Self {
        match code {
            1 => Self::Overwrite,
            2 => Self::Skip,
            _ => Self::KeepBoth,
        }
    }
}

fn error(kind: io::ErrorKind, message: impl Into<String>) -> io::Error {
    io::Error::new(kind, message.into())
}

pub(crate) fn exists(path: &Path) -> bool {
    fs::symlink_metadata(path).is_ok()
}

/// `name.ext` -> `name (1).ext`, counting up until the name is free.
pub fn unique(path: &Path) -> PathBuf {
    if !exists(path) {
        return path.to_path_buf();
    }
    let is_dir = path.is_dir();
    let stem = if is_dir {
        path.file_name()
    } else {
        path.file_stem()
    };
    let ext = if is_dir { None } else { path.extension() };
    (1u32..)
        .map(|n| {
            let mut name = OsString::from(stem.unwrap_or_default());
            name.push(format!(" ({n})"));
            if let Some(ext) = ext {
                name.push(".");
                name.push(ext);
            }
            path.with_file_name(name)
        })
        .find(|p| !exists(p))
        .expect("ran out of names")
}

pub fn validate_name(name: &str) -> io::Result<()> {
    if name.is_empty() || name == "." || name == ".." || name.contains(['/', '\0']) {
        return Err(error(
            io::ErrorKind::InvalidInput,
            "That name is not allowed",
        ));
    }
    Ok(())
}

pub fn create(parent: &Path, name: &str, is_dir: bool) -> io::Result<()> {
    validate_name(name)?;
    let path = parent.join(names::decode(name));
    if exists(&path) {
        return Err(error(
            io::ErrorKind::AlreadyExists,
            format!("\"{name}\" already exists"),
        ));
    }
    if is_dir {
        fs::create_dir(path)
    } else {
        OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(path)
            .map(drop)
    }
}

pub fn rename(path: &Path, new_name: &str) -> io::Result<()> {
    validate_name(new_name)?;
    let target = path.with_file_name(names::decode(new_name));
    if target == path {
        return Ok(());
    }
    // Shared storage is case-insensitive: "a" -> "A" looks like it exists.
    let case_only = path
        .file_name()
        .is_some_and(|old| names::encode(old).to_lowercase() == new_name.to_lowercase());
    if exists(&target) && !case_only {
        return Err(error(
            io::ErrorKind::AlreadyExists,
            format!("\"{new_name}\" already exists"),
        ));
    }
    fs::rename(path, target)
}

/// Renames several items at once, all or nothing. Items first move to temporary
/// names, so swapping or shifting names works and nothing is ever overwritten.
pub fn rename_many(items: &[(PathBuf, String)]) -> io::Result<()> {
    let mut targets = Vec::with_capacity(items.len());
    let mut seen = std::collections::HashSet::new();
    for (path, name) in items {
        validate_name(name)?;
        fs::symlink_metadata(path)?;
        let target = path.with_file_name(names::decode(name));
        // Shared storage ignores case, so "A" and "a" are the same name.
        if !seen.insert(names::encode_path(&target).to_lowercase()) {
            return Err(error(
                io::ErrorKind::AlreadyExists,
                format!("Two items would be named \"{name}\""),
            ));
        }
        targets.push(target);
    }

    // Every completed rename, so that a failure can be undone in reverse.
    let mut done: Vec<(PathBuf, PathBuf)> = Vec::new();
    let result = (|| {
        let mut staged = Vec::with_capacity(items.len());
        for (path, _) in items {
            let temp = unique(&path.with_file_name(".refrakt-renaming"));
            fs::rename(path, &temp)?;
            done.push((path.clone(), temp.clone()));
            staged.push(temp);
        }
        for (temp, target) in staged.iter().zip(&targets) {
            if exists(target) {
                let name = target.file_name().unwrap_or_default().to_string_lossy();
                return Err(error(
                    io::ErrorKind::AlreadyExists,
                    format!("\"{name}\" already exists"),
                ));
            }
            fs::rename(temp, target)?;
            done.push((temp.clone(), target.clone()));
        }
        Ok(())
    })();
    if result.is_err() {
        for (from, to) in done.iter().rev() {
            let _ = fs::rename(to, from);
        }
    }
    result
}

/// Deletes without following symlinks. Items already gone are not an error, so
/// that an interrupted delete can simply be run again.
pub fn delete(paths: &[PathBuf], job: &Job) -> io::Result<()> {
    fn remove(path: &Path, job: &Job) -> io::Result<()> {
        job.check()?;
        let meta = match fs::symlink_metadata(path) {
            Ok(meta) => meta,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
            Err(e) => return Err(e),
        };
        if meta.is_dir() {
            for child in fs::read_dir(path)? {
                remove(&child?.path(), job)?;
            }
            fs::remove_dir(path)?;
        } else {
            fs::remove_file(path)?;
        }
        job.item_done();
        Ok(())
    }
    paths.iter().try_for_each(|p| remove(p, job))
}

/// Copies or moves each source into `dest`. Returns how many items were skipped.
/// Running it again with the same journal continues where it stopped.
pub fn transfer(
    sources: &[PathBuf],
    dest: &Path,
    moving: bool,
    conflict: Conflict,
    job: &Job,
    journal: &mut Journal,
) -> io::Result<u64> {
    journal.sweep();
    let real_dest = fs::canonicalize(dest)?;
    // Validate everything before touching anything.
    let mut total = 0;
    let mut pending = Vec::with_capacity(sources.len());
    for src in sources {
        let meta = match fs::symlink_metadata(src) {
            Ok(meta) => meta,
            // Already moved by an earlier run.
            Err(_)
                if moving
                    && journal.was_removing(src.as_os_str())
                    && journal.target(src.as_os_str()).is_some_and(|t| exists(&t)) =>
            {
                // A previous run may have renamed the source but failed while
                // syncing one of the parent directories. Finish that durability
                // work before recording the move as complete.
                let target = journal
                    .target(src.as_os_str())
                    .expect("guard checked target");
                durable::sync_parent(&target)?;
                durable::sync_parent(src)?;
                journal.finished(src.as_os_str())?;
                continue;
            }
            Err(e) => return Err(e),
        };
        if meta.is_dir() && real_dest.starts_with(fs::canonicalize(src)?) {
            return Err(error(
                io::ErrorKind::InvalidInput,
                "A folder cannot be copied into itself",
            ));
        }
        total += list::stats(src, job)?.bytes;
        pending.push(src);
    }
    job.total_bytes.store(total, Relaxed);

    let mut transfer = Transfer {
        moving,
        conflict,
        job,
        journal,
        dirty: Dirty::default(),
    };
    let mut skipped = 0;
    for src in pending {
        let name = src
            .file_name()
            .ok_or_else(|| error(io::ErrorKind::InvalidInput, "Cannot transfer a root folder"))?;
        let mut target = dest.join(name);
        let same_folder = match src.parent() {
            Some(parent) => fs::canonicalize(parent)? == real_dest,
            None => false,
        };
        if same_folder {
            if moving {
                continue;
            }
            // Pasting a copy next to itself always duplicates.
            target = unique(&target);
        }
        skipped += transfer.place(src, &target)?;
    }
    transfer.dirty.sync()?;
    Ok(skipped)
}

struct Transfer<'a> {
    moving: bool,
    conflict: Conflict,
    job: &'a Job,
    journal: &'a mut Journal,
    dirty: Dirty,
}

impl Transfer<'_> {
    fn place(&mut self, src: &Path, wanted: &Path) -> io::Result<u64> {
        self.job.check()?;
        let key = src.as_os_str();
        let meta = fs::symlink_metadata(src)?;
        if self.journal.is_done(key) {
            // A moved source that exists again is something new: leave it alone.
            // A finished copy is never written again, even if since edited.
            let still_there = self
                .journal
                .target(key)
                .is_some_and(|t| fs::metadata(t).is_ok_and(|m| m.is_file()));
            if self.moving || still_there {
                // An earlier run may have stopped before syncing its folders.
                if let Some(target) = self.journal.target(key) {
                    self.dirty.add(&target);
                }
                self.job.done_bytes.fetch_add(meta.len(), Relaxed);
                return Ok(u64::from(self.moving));
            }
        }

        // An earlier run may already have chosen a name for this item.
        let earlier = self.journal.target(key);
        let mut target = earlier.clone().unwrap_or_else(|| wanted.to_path_buf());
        let existing = fs::symlink_metadata(&target).ok();

        let mut replace = false;
        if let Some(existing) = &existing {
            let folders = meta.is_dir() && existing.is_dir();
            if earlier.is_some() {
                if !folders
                    && meta.is_file()
                    && existing.is_file()
                    && same_contents(src, &target, self.job)?
                {
                    // It was copied completely before the interruption.
                    self.job.done_bytes.fetch_add(meta.len(), Relaxed);
                    return self.complete(src, &target).map(|()| 0);
                }
                // Something else is there now. Only "replace" may overwrite it.
                let replaceable =
                    self.journal.is_replacing(key) && !meta.is_dir() && !existing.is_dir();
                replace = !folders && replaceable;
                if !folders && !replaceable {
                    target = unique(wanted);
                }
            } else if !(folders && self.conflict != Conflict::KeepBoth) {
                match self.conflict {
                    Conflict::Skip => return Ok(1),
                    Conflict::KeepBoth => target = unique(&target),
                    Conflict::Overwrite if meta.is_dir() || existing.is_dir() => {
                        return Err(error(
                            io::ErrorKind::AlreadyExists,
                            format!("Cannot replace a file with a folder: {}", target.display()),
                        ));
                    }
                    Conflict::Overwrite => replace = !meta.is_dir(),
                }
            }
        }
        self.journal.starting(key, &target)?;
        if replace {
            self.journal.replacing(key)?;
        }

        // A rename is instant; it only fails across volumes or when merging.
        // Do not even try across volumes: it would cost two synced records.
        let same_volume = target
            .parent()
            .is_some_and(|p| fs::metadata(p).is_ok_and(|m| m.dev() == meta.dev()));
        #[cfg(test)]
        let same_volume = same_volume && !durable::fault::CROSS_VOLUME.get();
        if self.moving && same_volume && !(meta.is_dir() && exists(&target)) {
            self.journal.leaving(key)?;
            if fs::rename(src, &target).is_ok() {
                // Do not mark the move finished until both directory entries
                // have been synced. If either sync fails, the durable "leaving"
                // journal record lets a later run retry these syncs.
                durable::sync_parent(&target)?;
                durable::sync_parent(src)?;
                self.journal.finished(key)?;
                self.job.item_done();
                return Ok(0);
            }
            self.journal.stayed(key)?;
        }

        if !meta.is_dir() {
            let skip = self.conflict == Conflict::Skip;
            let copied = copy_file(
                src,
                &target,
                &meta,
                self.job,
                self.journal,
                replace,
                skip,
                || Ok(()),
            )?;
            return if let Some(target) = copied {
                self.complete(src, &target).map(|()| 0)
            } else {
                Ok(1)
            };
        }
        if !exists(&target) {
            fs::create_dir(&target)?;
        }
        self.dirty.add(&target);
        if self.moving {
            // Before anything under it is removed from the source.
            durable::sync_parent(&target)?;
        }
        // Snapshot first: we remove children while moving.
        let children = fs::read_dir(src)?.collect::<io::Result<Vec<_>>>()?;
        let mut skipped = 0;
        for child in children {
            let to = target.join(child.file_name());
            skipped += self.place(&child.path(), &to)?;
        }
        if self.moving && skipped == 0 {
            durable::sync_dir(&target)?;
            self.journal.leaving(key)?;
            if let Err(e) = fs::remove_dir(src) {
                self.journal.stayed(key)?;
                return Err(e);
            }
            // Keep the durable "leaving" record until the source parent is
            // synced. A retry can then finish this sync if it fails here.
            durable::sync_parent(src)?;
            self.journal.finished(key)?;
        }
        self.job.item_done();
        Ok(skipped)
    }

    /// The copy of the file `src` is in place.
    fn complete(&mut self, src: &Path, target: &Path) -> io::Result<()> {
        self.dirty.add(target);
        // The copy, contents and name, must be on disk before the original
        // goes, or before a replaced file is recorded as dealt with.
        if self.moving || self.conflict == Conflict::Overwrite {
            File::open(target)?.sync_all()?;
            durable::sync_parent(target)?;
        }
        if self.moving {
            let key = src.as_os_str();
            self.journal.leaving(key)?;
            if let Err(e) = fs::remove_file(src) {
                self.journal.stayed(key)?;
                return Err(e);
            }
            // Keep the durable "leaving" record until the source parent is
            // synced. If this fails, a retry can finish the sync without
            // copying or removing the destination again.
            durable::sync_parent(src)?;
        }
        self.journal.finished(src.as_os_str())?;
        self.job.item_done();
        Ok(())
    }
}

fn same_contents(a: &Path, b: &Path, job: &Job) -> io::Result<bool> {
    let (mut x, mut y) = (File::open(a)?, File::open(b)?);
    // Two names for one file must not count as a copy: a move would delete it.
    let (m, n) = (x.metadata()?, y.metadata()?);
    if m.len() != n.len() || (m.dev(), m.ino()) == (n.dev(), n.ino()) {
        return Ok(false);
    }
    let (mut left, mut right) = (vec![0u8; 256 * 1024], vec![0u8; 256 * 1024]);
    let mut remaining = m.len();
    while remaining > 0 {
        job.check()?;
        let chunk = remaining.min(left.len() as u64) as usize;
        x.read_exact(&mut left[..chunk])?;
        y.read_exact(&mut right[..chunk])?;
        if left[..chunk] != right[..chunk] {
            return Ok(false);
        }
        remaining -= chunk as u64;
    }
    Ok(true)
}

/// Writes to a staging file first, so a failed or cancelled copy never leaves a
/// truncated file or destroys the one being overwritten.
#[allow(clippy::too_many_arguments)]
pub(crate) fn copy_file(
    src: &Path,
    target: &Path,
    meta: &fs::Metadata,
    job: &Job,
    journal: &mut Journal,
    replace: bool,
    skip: bool,
    // Runs when the staged copy is complete, before it takes its place.
    ready: impl FnOnce() -> io::Result<()>,
) -> io::Result<Option<PathBuf>> {
    if meta.file_type().is_symlink() {
        return Err(error(
            io::ErrorKind::Unsupported,
            format!("Cannot copy a symbolic link: {}", src.display()),
        ));
    }
    if !meta.is_file() {
        return Err(error(
            io::ErrorKind::Unsupported,
            "Cannot copy a special file",
        ));
    }
    let staging = journal.staging_path(target);
    let result = (|| {
        let mut input = File::open(src)?;
        let mut output = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&staging)?;
        job.pump(&mut input, &mut output)?;
        output.sync_all()?;
        if let Ok(time) = meta.modified() {
            // Best effort: some Android volumes refuse to set timestamps.
            let _ = output.set_modified(time);
        }
        ready()?;
        // The name was free when chosen, but a pause can last for hours.
        if replace {
            fs::rename(&staging, target)?;
            Ok(Some(target.to_path_buf()))
        } else if skip && exists(target) {
            Ok(None)
        } else {
            let free = journal.settle(src.as_os_str(), target)?;
            fs::rename(&staging, &free)?;
            Ok(Some(free))
        }
    })();
    if !matches!(result, Ok(Some(_))) {
        let _ = fs::remove_file(&staging);
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::durable::fault::{CROSS_VOLUME, FAIL_SYNC};

    /// Moves `from/item` while syncing `from` fails, then retries.
    fn move_with_failing_source_sync(is_dir: bool) {
        let t = tempfile::tempdir().unwrap();
        let (from, to) = (t.path().join("from"), t.path().join("to"));
        fs::create_dir(&from).unwrap();
        fs::create_dir(&to).unwrap();
        let src = from.join("item");
        let file = if is_dir {
            fs::create_dir(&src).unwrap();
            src.join("a")
        } else {
            src.clone()
        };
        fs::write(&file, "data").unwrap();
        let moved = to.join(file.strip_prefix(&from).unwrap());
        let run = || {
            let mut journal = Journal::open(&t.path().join("record"), "1").unwrap();
            let result = transfer(
                std::slice::from_ref(&src),
                &to,
                true,
                Conflict::KeepBoth,
                &Job::default(),
                &mut journal,
            );
            (result, journal.is_done(src.as_os_str()))
        };

        CROSS_VOLUME.set(true);
        FAIL_SYNC.set(Some(from.clone()));
        // The retry has to attempt the sync again, not just assume it.
        for _ in 0..2 {
            let (result, done) = run();
            assert_eq!(result.unwrap_err().raw_os_error(), Some(libc::EIO));
            assert!(!done);
            assert!(!exists(&src));
            assert_eq!(fs::read(&moved).unwrap(), b"data");
        }

        FAIL_SYNC.set(None);
        let (result, done) = run();
        assert_eq!(result.unwrap(), 0);
        assert!(done);
        assert_eq!(fs::read(&moved).unwrap(), b"data");
        assert_eq!(fs::read_dir(&to).unwrap().count(), 1);
    }

    #[test]
    fn file_move_is_not_finished_until_the_source_is_synced() {
        move_with_failing_source_sync(false);
    }

    #[test]
    fn folder_move_is_not_finished_until_the_source_is_synced() {
        move_with_failing_source_sync(true);
    }
}
