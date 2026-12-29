//! Comparing two folders, and copying across what the user picked from that.
//!
//! A sync never deletes. A file it replaces goes to the trash first, and one
//! that changed since the comparison is left alone.

use std::collections::BTreeMap;
use std::ffi::OsString;
use std::fs::{self, File};
use std::io::{self, Read};
use std::path::{Component, Path, PathBuf};
use std::time::UNIX_EPOCH;

use crate::durable::{self, Dirty};
use crate::job::Job;
use crate::journal::Journal;
use crate::{names, ops, trash};

/// FAT stores times to two seconds.
const TIME_SLACK_MS: i64 = 2000;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Kind {
    OnlyLeft,
    OnlyRight,
    /// Different, and the left one is newer.
    LeftNewer,
    RightNewer,
    /// Different, with times too close to say which is newer.
    Differs,
    /// A file on one side and a folder on the other.
    Clash,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Side {
    pub is_dir: bool,
    pub size: u64,
    pub modified_ms: i64,
}

#[derive(Debug, PartialEq)]
pub struct Diff {
    pub relative: PathBuf,
    pub kind: Kind,
    pub left: Option<Side>,
    pub right: Option<Side>,
}

#[derive(Debug, Default)]
pub struct Comparison {
    pub differences: Vec<Diff>,
    pub same: u64,
    /// Folders that could not be read, so nothing is known about them.
    pub unreadable: u64,
}

fn side(meta: &fs::Metadata) -> Side {
    let modified_ms = meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map_or(0, |d| d.as_millis() as i64);
    Side {
        is_dir: meta.is_dir(),
        size: if meta.is_dir() { 0 } else { meta.len() },
        modified_ms,
    }
}

fn ours(name: &OsString) -> bool {
    let name = name.to_string_lossy();
    name.eq_ignore_ascii_case(trash::DIR) || name.starts_with(".refrakt-part-")
}

/// Plain files and folders only; links are neither followed nor copied.
fn children(folder: &Path) -> io::Result<BTreeMap<OsString, Side>> {
    let mut found = BTreeMap::new();
    for child in fs::read_dir(folder)? {
        let child = child?;
        let meta = child.metadata()?;
        let name = child.file_name();
        if (meta.is_dir() || meta.is_file()) && !ours(&name) {
            found.insert(name, side(&meta));
        }
    }
    Ok(found)
}

/// Where the filesystem ignores case, `a.txt` and `A.txt` are one item, so
/// the right side's entry is filed under the left side's spelling.
fn pair_spellings(left: &Path, ls: &BTreeMap<OsString, Side>, rs: &mut BTreeMap<OsString, Side>) {
    let strays: Vec<OsString> = rs
        .keys()
        .filter(|n| !ls.contains_key(*n))
        .cloned()
        .collect();
    for name in strays {
        // Only if the other side answers to this spelling too.
        if fs::symlink_metadata(left.join(&name)).is_err() {
            continue;
        }
        let folded = name.to_string_lossy().to_lowercase();
        let other = ls
            .keys()
            .find(|l| !rs.contains_key(*l) && l.to_string_lossy().to_lowercase() == folded);
        if let (Some(other), Some(side)) = (other, rs.get(&name).copied()) {
            rs.remove(&name);
            rs.insert(other.clone(), side);
        }
    }
}

fn equal_files(a: &Path, b: &Path, job: &Job) -> io::Result<bool> {
    let (mut x, mut y) = (File::open(a)?, File::open(b)?);
    let (mut left, mut right) = (vec![0u8; 128 * 1024], vec![0u8; 128 * 1024]);
    loop {
        job.check()?;
        let n = x.read(&mut left)?;
        if n == 0 {
            return Ok(y.read(&mut right)? == 0);
        }
        match y.read_exact(&mut right[..n]) {
            Ok(()) if left[..n] == right[..n] => {}
            Ok(()) => return Ok(false),
            Err(e) if e.kind() == io::ErrorKind::UnexpectedEof => return Ok(false),
            Err(e) => return Err(e),
        }
    }
}

/// With `by_content`, files of equal size are read and times are ignored.
pub fn compare(left: &Path, right: &Path, by_content: bool, job: &Job) -> io::Result<Comparison> {
    let (a, b) = (fs::canonicalize(left)?, fs::canonicalize(right)?);
    if a.starts_with(&b) || b.starts_with(&a) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Pick two separate folders, neither inside the other",
        ));
    }
    let mut result = Comparison::default();
    // Each pending folder, and which sides have it.
    let mut pending = vec![(PathBuf::new(), true, true)];
    while let Some((folder, has_left, has_right)) = pending.pop() {
        job.check()?;
        let read = |present: bool, root: &Path| {
            if present {
                children(&root.join(&folder))
            } else {
                Ok(BTreeMap::new())
            }
        };
        let (mut ls, mut rs) = match (read(has_left, left), read(has_right, right)) {
            (Ok(l), Ok(r)) => (l, r),
            // Treating an unreadable side as empty would propose overwrites.
            (l, r) => {
                if folder.as_os_str().is_empty() {
                    return Err(l.and(r).map(|_| ()).unwrap_err());
                }
                result.unreadable += 1;
                continue;
            }
        };
        if has_left && has_right {
            pair_spellings(&left.join(&folder), &ls, &mut rs);
        }
        let mut all: Vec<OsString> = ls.keys().chain(rs.keys()).cloned().collect();
        all.sort();
        all.dedup();
        for name in all {
            job.check()?;
            let relative = folder.join(&name);
            let (l, r) = (ls.remove(&name), rs.remove(&name));
            let kind = match (l, r) {
                (Some(l), Some(r)) if l.is_dir && r.is_dir => {
                    pending.push((relative, true, true));
                    continue;
                }
                (Some(l), Some(r)) if l.is_dir || r.is_dir => Kind::Clash,
                (Some(l), Some(r)) => {
                    let newer = l.modified_ms - r.modified_ms;
                    let same = l.size == r.size
                        && if by_content {
                            equal_files(&left.join(&relative), &right.join(&relative), job)?
                        } else {
                            newer.abs() <= TIME_SLACK_MS
                        };
                    if same {
                        result.same += 1;
                        continue;
                    }
                    if newer > TIME_SLACK_MS {
                        Kind::LeftNewer
                    } else if newer < -TIME_SLACK_MS {
                        Kind::RightNewer
                    } else {
                        Kind::Differs
                    }
                }
                // A folder missing on one side is listed by what is in it, or
                // by itself if it is empty.
                (l, r) => {
                    let is_dir = l.or(r).is_some_and(|s| s.is_dir);
                    let root = if l.is_some() { left } else { right };
                    if is_dir && children(&root.join(&relative)).is_ok_and(|c| !c.is_empty()) {
                        pending.push((relative, l.is_some(), r.is_some()));
                        continue;
                    }
                    if l.is_some() {
                        Kind::OnlyLeft
                    } else {
                        Kind::OnlyRight
                    }
                }
            };
            result.differences.push(Diff {
                relative,
                kind,
                left: l,
                right: r,
            });
        }
    }
    result
        .differences
        .sort_by(|x, y| x.relative.cmp(&y.relative));
    Ok(result)
}

/// One thing to copy, with what was at the destination when the user saw it.
#[derive(Debug, PartialEq)]
pub enum Expected {
    Missing,
    /// An empty folder to create.
    Folder,
    File {
        size: u64,
        modified_ms: i64,
    },
}

/// Items cross from Java as `size:modified:path`; size -1 is missing, -2 a folder.
pub fn parse_item(text: &str) -> io::Result<(Expected, PathBuf)> {
    let bad = || io::Error::new(io::ErrorKind::InvalidInput, "Bad sync item");
    let mut parts = text.splitn(3, ':');
    let size: i64 = parts.next().and_then(|p| p.parse().ok()).ok_or_else(bad)?;
    let modified_ms = parts.next().and_then(|p| p.parse().ok()).ok_or_else(bad)?;
    let relative = names::path(parts.next().ok_or_else(bad)?);
    let plain = relative.components().count() > 0
        && relative
            .components()
            .all(|c| matches!(c, Component::Normal(_)));
    if !plain {
        return Err(bad());
    }
    let expected = match size {
        -1 => Expected::Missing,
        -2 => Expected::Folder,
        size => Expected::File {
            size: u64::try_from(size).map_err(|_| bad())?,
            modified_ms,
        },
    };
    Ok((expected, relative))
}

/// Where replaced files go: the trash of the destination's volume.
pub struct Trash<'a> {
    pub volume: &'a Path,
    pub now_ms: i64,
    pub keep_ms: i64,
}

/// Returns how many items were left alone because the destination no longer
/// matched, or its old file could not be put in the trash.
pub fn sync(
    from: &Path,
    to: &Path,
    items: &[(Expected, PathBuf)],
    bin: &Trash,
    job: &Job,
    journal: &mut Journal,
) -> io::Result<u64> {
    journal.sweep();
    let root = fs::canonicalize(to)?;
    let total = items
        .iter()
        .filter_map(|(_, r)| fs::metadata(from.join(r)).ok())
        .filter(|m| m.is_file())
        .map(|m| m.len())
        .sum();
    job.total_bytes
        .store(total, std::sync::atomic::Ordering::Relaxed);
    let mut dirty = Dirty::default();
    let mut skipped = 0;
    for (expected, relative) in items {
        job.check()?;
        let (source, target) = (from.join(relative), to.join(relative));
        let key = relative.as_os_str();
        if journal.is_done(key) && fs::symlink_metadata(&target).is_ok() {
            dirty.add(&target);
            job.item_done();
            continue;
        }
        let parent = target.parent().unwrap_or(to);
        // Never follow a link out of the destination.
        let existing = parent.ancestors().find(|p| p.exists()).unwrap_or(to);
        if !fs::canonicalize(existing)?.starts_with(&root) {
            skipped += 1;
            continue;
        }
        // One item that can no longer be done must not stop the rest.
        if *expected == Expected::Folder {
            if fs::create_dir_all(&target).is_err() {
                skipped += 1;
                continue;
            }
            dirty.add(&target);
            job.item_done();
            continue;
        }
        let meta = match fs::symlink_metadata(&source) {
            Ok(meta) if meta.is_file() => meta,
            Ok(_) => {
                skipped += 1;
                continue;
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                skipped += 1;
                continue;
            }
            Err(e) => return Err(e),
        };
        if fs::create_dir_all(parent).is_err() {
            skipped += 1;
            continue;
        }
        for made in parent.ancestors().take_while(|p| *p != existing) {
            dirty.add(made);
        }
        let current = fs::symlink_metadata(&target).ok();
        let as_seen = match (expected, &current) {
            // A file that has gone is safe to write: there is nothing to lose.
            (_, None) => true,
            (Expected::File { size, modified_ms }, Some(now)) => {
                let now = side(now);
                !now.is_dir && now.size == *size && now.modified_ms == *modified_ms
            }
            _ => false,
        };
        if !as_seen {
            // Already copied by a run that stopped before recording it?
            if current.as_ref().is_some_and(|m| m.is_file()) && equal_files(&source, &target, job)?
            {
                dirty.add(&target);
                job.item_done();
            } else {
                skipped += 1;
            }
            continue;
        }
        journal.starting(key, &target)?;
        let replacing = current.is_some();
        let mut kept = false;
        let copied = ops::copy_file(
            &source,
            &target,
            &meta,
            job,
            journal,
            replacing,
            !replacing,
            || {
                // Only once the new file is complete does the old one move.
                if replacing {
                    // It may have been saved again while the copy was made.
                    let unchanged = fs::symlink_metadata(&target).map_or(true, |now| {
                        current.as_ref().is_some_and(|was| side(was) == side(&now))
                    });
                    if !unchanged {
                        kept = true;
                        return Err(io::Error::other("The destination changed"));
                    }
                    let moved = trash::trash(bin.volume, &target, bin.now_ms, bin.keep_ms);
                    kept = moved.is_err();
                    moved?;
                }
                Ok(())
            },
        );
        match copied {
            Ok(Some(written)) => {
                durable::sync_parent(&written)?;
                journal.finished(key)?;
                job.item_done();
            }
            Ok(None) => skipped += 1,
            Err(_) if kept => skipped += 1,
            Err(e) if e.kind() == io::ErrorKind::NotFound && !source.exists() => skipped += 1,
            Err(e) => return Err(e),
        }
    }
    dirty.sync()?;
    Ok(skipped)
}
