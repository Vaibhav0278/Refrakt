//! A recycle bin per storage volume, in `<volume>/.RefraktTrash`. Trashing is a
//! rename within the volume, so it is atomic and needs no free space. Where a
//! rename is not possible this fails; it never falls back to copying or
//! deleting.
//!
//! Each item is a folder holding `info` (where it came from, relative to the
//! volume, when, and when it expires) and `data` (the item itself). The expiry
//! travels with the item, so a reinstalled app cannot shorten it.

use std::fs::{self, File};
use std::io::{self, Write};
use std::os::unix::ffi::{OsStrExt, OsStringExt};
use std::path::{Component, Path, PathBuf};
use std::sync::Mutex;

use crate::job::Job;
use crate::{durable, list, ops};

pub const DIR: &str = ".RefraktTrash";

/// Cleanup must not see an item that is halfway into the trash.
static LOCK: Mutex<()> = Mutex::new(());

#[derive(Debug, Clone, PartialEq)]
pub struct Item {
    pub id: String,
    pub original: PathBuf,
    pub deleted_ms: i64,
    pub is_dir: bool,
    pub size: u64,
}

fn refuse(message: impl Into<String>) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, message.into())
}

/// Only plain names: no "..", nothing absolute, and nothing in the trash itself.
fn safe(relative: &Path) -> bool {
    relative.components().count() > 0
        && relative.components().all(|c| match c {
            Component::Normal(name) => !name.as_bytes().eq_ignore_ascii_case(DIR.as_bytes()),
            _ => false,
        })
}

fn within(root: &Path, folder: &Path) -> io::Result<bool> {
    Ok(fs::canonicalize(folder)?.starts_with(fs::canonicalize(root)?))
}

fn bin(root: &Path) -> io::Result<PathBuf> {
    let bin = root.join(DIR);
    match fs::symlink_metadata(&bin) {
        Ok(meta) if meta.is_dir() => {}
        Ok(_) => return Err(refuse("Something else is using the trash folder's name")),
        Err(_) => {
            fs::create_dir(&bin)?;
            durable::sync_dir(root)?;
        }
    }
    // Keeps gallery and music apps from showing what was thrown away.
    let marker = bin.join(".nomedia");
    if !marker.exists() {
        File::create(marker)?;
    }
    Ok(bin)
}

/// `keep_ms` is how long before [`cleanup`] may remove it; 0 means never.
pub fn trash(root: &Path, path: &Path, now_ms: i64, keep_ms: i64) -> io::Result<()> {
    let _lock = LOCK.lock().unwrap_or_else(|e| e.into_inner());
    fs::symlink_metadata(path)?;
    let relative = path.strip_prefix(root).ok().filter(|r| safe(r));
    let (Some(relative), Some(parent)) = (relative, path.parent()) else {
        return Err(refuse("This item cannot be moved to the trash"));
    };
    if !within(root, parent)? {
        return Err(refuse("This item is on a different storage volume"));
    }
    let bin = bin(root)?;
    let mut number = 0;
    let item = loop {
        let item = bin.join(format!("{now_ms}-{number}"));
        match fs::create_dir(&item) {
            Ok(()) => break item,
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => number += 1,
            Err(e) => return Err(e),
        }
    };
    // The record is written first, so that what is in the trash is never
    // without a way back.
    let result = (|| {
        let mut record = b"1\0".to_vec();
        record.extend_from_slice(relative.as_os_str().as_bytes());
        let expires = if keep_ms > 0 {
            now_ms.saturating_add(keep_ms)
        } else {
            0
        };
        record.extend_from_slice(format!("\0{now_ms}\0{expires}\0").as_bytes());
        let mut file = File::create(item.join("info.tmp"))?;
        file.write_all(&record)?;
        file.sync_all()?;
        fs::rename(item.join("info.tmp"), item.join("info"))?;
        // The record has to be on disk before the item moves next to it.
        durable::sync_dir(&item)?;
        durable::sync_dir(&bin)?;
        fs::rename(path, item.join("data"))
    })();
    if result.is_err() {
        let _ = fs::remove_file(item.join("info.tmp"));
        let _ = fs::remove_file(item.join("info"));
        let _ = fs::remove_dir(&item);
    } else {
        // Moved already, so this can no longer count as a failure.
        let _ = durable::sync_dir(&item);
        let _ = durable::sync_dir(parent);
    }
    result
}

fn item_dir(root: &Path, id: &str) -> io::Result<PathBuf> {
    if id.is_empty() || !id.bytes().all(|b| b.is_ascii_digit() || b == b'-') {
        return Err(refuse("No such item in the trash"));
    }
    Ok(root.join(DIR).join(id))
}

/// The original place (relative), time of deletion, and expiry (0 for never).
fn record(item: &Path) -> Option<(PathBuf, i64, i64)> {
    let bytes = fs::read(item.join("info")).ok()?;
    let mut fields = bytes.split(|&b| b == 0);
    if fields.next()? != b"1" {
        return None;
    }
    let relative = PathBuf::from(std::ffi::OsString::from_vec(fields.next()?.to_vec()));
    let time = std::str::from_utf8(fields.next()?).ok()?.parse().ok()?;
    let expires = std::str::from_utf8(fields.next()?).ok()?.parse().ok()?;
    safe(&relative).then_some((relative, time, expires))
}

fn ids(root: &Path) -> Vec<String> {
    let Ok(read) = fs::read_dir(root.join(DIR)) else {
        return Vec::new();
    };
    read.flatten()
        .filter(|e| e.file_type().is_ok_and(|t| t.is_dir()))
        .filter_map(|e| e.file_name().into_string().ok())
        .filter(|id| item_dir(root, id).is_ok())
        .collect()
}

/// Newest first.
pub fn list(root: &Path) -> Vec<Item> {
    let mut items: Vec<Item> = ids(root)
        .into_iter()
        .filter_map(|id| {
            let dir = root.join(DIR).join(&id);
            let (relative, deleted_ms, _) = record(&dir)?;
            let data = dir.join("data");
            let meta = fs::symlink_metadata(&data).ok()?;
            let size = list::stats(&data, &Job::default()).map_or(0, |s| s.bytes);
            Some(Item {
                id,
                original: root.join(relative),
                deleted_ms,
                is_dir: meta.is_dir(),
                size,
            })
        })
        .collect();
    items.sort_by(|a, b| b.deleted_ms.cmp(&a.deleted_ms).then(b.id.cmp(&a.id)));
    items
}

/// Puts an item back, under a free name if its old one is taken. Returns where.
pub fn restore(root: &Path, id: &str) -> io::Result<PathBuf> {
    let _lock = LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let dir = item_dir(root, id)?;
    let (relative, ..) =
        record(&dir).ok_or_else(|| refuse("The record of this item is damaged"))?;
    let wanted = root.join(relative);
    let parent = wanted
        .parent()
        .ok_or_else(|| refuse("No place to restore to"))?;
    // Check the nearest existing folder before creating any under it.
    let existing = parent.ancestors().find(|p| p.exists()).unwrap_or(root);
    if !within(root, existing)? {
        return Err(refuse("The original folder now leads to another volume"));
    }
    fs::create_dir_all(parent)?;
    // Any folders just made have to last as well.
    for folder in parent.ancestors().take_while(|f| *f != existing) {
        durable::sync_parent(folder)?;
    }
    let target = ops::unique(&wanted);
    fs::rename(dir.join("data"), &target)?;
    // The record is only dropped once the item is surely back. If not, cleanup
    // removes the empty shell later.
    if durable::sync_parent(&target).is_ok() {
        let _ = fs::remove_file(dir.join("info"));
        let _ = fs::remove_dir(&dir);
    }
    Ok(target)
}

fn remove(root: &Path, id: &str) -> io::Result<()> {
    let dir = item_dir(root, id)?;
    // The record goes last, so an interrupted delete still shows in the list.
    ops::delete(&[dir.join("data")], &Job::default())?;
    ops::delete(&[dir], &Job::default())
}

/// Deletes an item for good.
pub fn purge(root: &Path, id: &str) -> io::Result<()> {
    let _lock = LOCK.lock().unwrap_or_else(|e| e.into_inner());
    remove(root, id)
}

/// Deletes items whose own expiry has passed. Returns how many.
pub fn cleanup(root: &Path, now_ms: i64) -> u64 {
    let _lock = LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let mut removed = 0;
    for id in ids(root) {
        let dir = root.join(DIR).join(&id);
        match record(&dir) {
            // Left by a crash before anything was moved: only the empty shell.
            Some(_) if fs::symlink_metadata(dir.join("data")).is_err() => {
                let _ = fs::remove_file(dir.join("info"));
                let _ = fs::remove_dir(&dir);
            }
            Some((.., expires)) if expires > 0 && expires < now_ms && remove(root, &id).is_ok() => {
                removed += 1
            }
            _ => {}
        }
    }
    removed
}
