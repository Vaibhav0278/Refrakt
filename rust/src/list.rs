use std::cmp::Ordering;
use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

use sha2::{Digest, Sha256};

use crate::job::Job;

#[derive(Debug, Clone, PartialEq)]
pub struct Entry {
    pub path: String,
    pub name: String,
    pub is_dir: bool,
    pub size: u64,
    pub modified_ms: i64,
}

#[derive(Debug, Clone, Copy)]
pub enum SortKey {
    Name,
    Size,
    Modified,
    Type,
}

impl SortKey {
    pub fn from_code(code: i32) -> Self {
        match code {
            1 => Self::Size,
            2 => Self::Modified,
            3 => Self::Type,
            _ => Self::Name,
        }
    }
}

/// Names that are not valid UTF-8 cannot round-trip through Java, so they are
/// left out rather than shown under a path that would not resolve.
fn entry(path: &Path) -> Option<Entry> {
    let link = fs::symlink_metadata(path).ok()?;
    // Follow links for display; a dangling link is shown as itself.
    let meta = fs::metadata(path).unwrap_or(link);
    let modified_ms = meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map_or(0, |d| d.as_millis() as i64);
    Some(Entry {
        path: path.to_str()?.to_owned(),
        name: path.file_name()?.to_str()?.to_owned(),
        is_dir: meta.is_dir(),
        size: if meta.is_dir() { 0 } else { meta.len() },
        modified_ms,
    })
}

/// Case-insensitive comparison where digit runs compare as numbers (a2 < a10).
pub fn natural_cmp(a: &str, b: &str) -> Ordering {
    let (mut x, mut y) = (a.chars().peekable(), b.chars().peekable());
    loop {
        match (x.peek().copied(), y.peek().copied()) {
            (None, None) => return a.cmp(b),
            (None, _) => return Ordering::Less,
            (_, None) => return Ordering::Greater,
            (Some(c), Some(d)) if c.is_ascii_digit() && d.is_ascii_digit() => {
                let take = |it: &mut std::iter::Peekable<std::str::Chars>| {
                    let mut s = String::new();
                    while let Some(c) = it.next_if(char::is_ascii_digit) {
                        s.push(c);
                    }
                    s.trim_start_matches('0').to_owned()
                };
                let (n, m) = (take(&mut x), take(&mut y));
                let ord = n.len().cmp(&m.len()).then_with(|| n.cmp(&m));
                if ord != Ordering::Equal {
                    return ord;
                }
            }
            (Some(c), Some(d)) => {
                let ord = c.to_lowercase().cmp(d.to_lowercase());
                if ord != Ordering::Equal {
                    return ord;
                }
                x.next();
                y.next();
            }
        }
    }
}

fn extension(name: &str) -> String {
    Path::new(name)
        .extension()
        .and_then(|e| e.to_str())
        .unwrap_or("")
        .to_lowercase()
}

/// Folders always come first; `ascending` applies within each group.
pub fn sort(entries: &mut [Entry], key: SortKey, ascending: bool) {
    entries.sort_by(|a, b| {
        b.is_dir.cmp(&a.is_dir).then_with(|| {
            let ord = match key {
                SortKey::Name => Ordering::Equal,
                SortKey::Size => a.size.cmp(&b.size),
                SortKey::Modified => a.modified_ms.cmp(&b.modified_ms),
                SortKey::Type => extension(&a.name).cmp(&extension(&b.name)),
            }
            .then_with(|| natural_cmp(&a.name, &b.name));
            if ascending {
                ord
            } else {
                ord.reverse()
            }
        })
    });
}

pub fn list(dir: &Path, key: SortKey, ascending: bool, hidden: bool) -> io::Result<Vec<Entry>> {
    let mut out: Vec<Entry> = fs::read_dir(dir)?
        .filter_map(|e| entry(&e.ok()?.path()))
        .filter(|e| hidden || !e.name.starts_with('.'))
        .collect();
    sort(&mut out, key, ascending);
    Ok(out)
}

/// Depth-first walk that never follows symlinks. Unreadable folders are skipped.
fn walk(
    root: &Path,
    job: &Job,
    mut visit: impl FnMut(PathBuf, &fs::Metadata) -> bool,
) -> io::Result<()> {
    let mut stack = vec![root.to_path_buf()];
    while let Some(dir) = stack.pop() {
        job.check()?;
        let Ok(read) = fs::read_dir(&dir) else {
            continue;
        };
        for child in read.flatten() {
            job.check()?;
            let path = child.path();
            let Ok(meta) = fs::symlink_metadata(&path) else {
                continue;
            };
            if meta.is_dir() {
                stack.push(path.clone());
            }
            if !visit(path, &meta) {
                return Ok(());
            }
        }
    }
    Ok(())
}

pub fn search(
    root: &Path,
    query: &str,
    hidden: bool,
    limit: usize,
    job: &Job,
) -> io::Result<Vec<Entry>> {
    let needle = query.to_lowercase();
    let mut out = Vec::new();
    if needle.is_empty() || limit == 0 {
        return Ok(out);
    }
    walk(root, job, |path, _| {
        let Some(name) = path.file_name().and_then(|n| n.to_str()) else {
            return true;
        };
        let relative = path.strip_prefix(root).unwrap_or(&path);
        let is_hidden = relative
            .components()
            .any(|c| c.as_os_str().to_string_lossy().starts_with('.'));
        if (hidden || !is_hidden) && name.to_lowercase().contains(&needle) {
            if let Some(found) = entry(&path) {
                out.push(found);
            }
        }
        out.len() < limit
    })?;
    sort(&mut out, SortKey::Name, true);
    Ok(out)
}

#[derive(Debug, Default, PartialEq)]
pub struct Stats {
    pub bytes: u64,
    pub files: u64,
    pub folders: u64,
}

pub fn stats(path: &Path, job: &Job) -> io::Result<Stats> {
    let meta = fs::symlink_metadata(path)?;
    let mut s = Stats::default();
    if !meta.is_dir() {
        s.bytes = meta.len();
        s.files = 1;
        return Ok(s);
    }
    walk(path, job, |_, m| {
        if m.is_dir() {
            s.folders += 1;
        } else {
            s.files += 1;
            s.bytes += m.len();
        }
        true
    })?;
    Ok(s)
}

pub fn largest_files(root: &Path, limit: usize, job: &Job) -> io::Result<Vec<Entry>> {
    use std::cmp::Reverse;
    let mut heap = std::collections::BinaryHeap::new();
    walk(root, job, |path, m| {
        if m.is_file() {
            heap.push(Reverse((m.len(), path)));
            if heap.len() > limit {
                heap.pop();
            }
        }
        true
    })?;
    Ok(heap
        .into_sorted_vec()
        .into_iter()
        .filter_map(|Reverse((_, p))| entry(&p))
        .collect())
}

pub fn sha256(path: &Path, job: &Job) -> io::Result<String> {
    let mut hasher = Sha256::new();
    job.pump(&mut fs::File::open(path)?, &mut hasher)?;
    Ok(hasher
        .finalize()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect())
}
