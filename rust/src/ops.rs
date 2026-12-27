use std::ffi::OsString;
use std::fs::{self, File, OpenOptions};
use std::io;
use std::path::{Path, PathBuf};
use std::sync::atomic::Ordering::Relaxed;

use crate::job::Job;
use crate::list;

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

/// A hidden sibling used to stage a file before renaming it into place.
pub(crate) fn staging_path(target: &Path) -> PathBuf {
    unique(&target.with_file_name(".facet-partial"))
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
    let path = parent.join(name);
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
    let target = path.with_file_name(new_name);
    if target == path {
        return Ok(());
    }
    // Shared storage is case-insensitive: "a" -> "A" looks like it exists.
    let case_only = path
        .file_name()
        .and_then(|n| n.to_str())
        .is_some_and(|old| old.to_lowercase() == new_name.to_lowercase());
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
        let target = path.with_file_name(name);
        // Shared storage ignores case, so "A" and "a" are the same name.
        if !seen.insert(target.to_string_lossy().to_lowercase()) {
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
            let temp = staging_path(path);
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

/// Deletes without following symlinks.
pub fn delete(paths: &[PathBuf], job: &Job) -> io::Result<()> {
    fn remove(path: &Path, job: &Job) -> io::Result<()> {
        job.check()?;
        if fs::symlink_metadata(path)?.is_dir() {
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
pub fn transfer(
    sources: &[PathBuf],
    dest: &Path,
    moving: bool,
    conflict: Conflict,
    job: &Job,
) -> io::Result<u64> {
    let real_dest = fs::canonicalize(dest)?;
    // Validate everything before touching anything.
    for src in sources {
        let meta = fs::symlink_metadata(src)?;
        if meta.is_dir() && real_dest.starts_with(fs::canonicalize(src)?) {
            return Err(error(
                io::ErrorKind::InvalidInput,
                "A folder cannot be copied into itself",
            ));
        }
    }
    let total = sources
        .iter()
        .try_fold(0, |sum, s| list::stats(s, job).map(|st| sum + st.bytes))?;
    job.total_bytes.store(total, Relaxed);

    let mut skipped = 0;
    for src in sources {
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
        skipped += place(src, &target, moving, conflict, job)?;
    }
    Ok(skipped)
}

fn place(
    src: &Path,
    target: &Path,
    moving: bool,
    conflict: Conflict,
    job: &Job,
) -> io::Result<u64> {
    job.check()?;
    let meta = fs::symlink_metadata(src)?;
    let mut target = target.to_path_buf();

    if let Ok(existing) = fs::symlink_metadata(&target) {
        let merge = meta.is_dir() && existing.is_dir() && conflict != Conflict::KeepBoth;
        if !merge {
            match conflict {
                Conflict::Skip => return Ok(1),
                Conflict::KeepBoth => target = unique(&target),
                Conflict::Overwrite if meta.is_dir() || existing.is_dir() => {
                    return Err(error(
                        io::ErrorKind::AlreadyExists,
                        format!("Cannot replace a file with a folder: {}", target.display()),
                    ));
                }
                Conflict::Overwrite => {}
            }
        }
    }

    // A rename is instant; it only fails across volumes or when merging.
    if moving && !(meta.is_dir() && exists(&target)) && fs::rename(src, &target).is_ok() {
        job.item_done();
        return Ok(0);
    }

    let mut skipped = 0;
    if meta.is_dir() {
        if !exists(&target) {
            fs::create_dir(&target)?;
        }
        // Snapshot first: we remove children while moving.
        let children = fs::read_dir(src)?.collect::<io::Result<Vec<_>>>()?;
        for child in children {
            let to = target.join(child.file_name());
            skipped += place(&child.path(), &to, moving, conflict, job)?;
        }
        if moving && skipped == 0 {
            fs::remove_dir(src)?;
        }
    } else {
        copy_file(src, &target, &meta, job)?;
        if moving {
            fs::remove_file(src)?;
        }
    }
    job.item_done();
    Ok(skipped)
}

/// Writes to a staging file first, so a failed or cancelled copy never leaves a
/// truncated file or destroys the one being overwritten.
fn copy_file(src: &Path, target: &Path, meta: &fs::Metadata, job: &Job) -> io::Result<()> {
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
    let staging = staging_path(target);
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
        fs::rename(&staging, target)
    })();
    if result.is_err() {
        let _ = fs::remove_file(&staging);
    }
    result
}
