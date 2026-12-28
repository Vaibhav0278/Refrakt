//! A record of what one operation has started and finished, so that it can be
//! resumed or cleaned up after the process dies.
//!
//! The file is a sequence of NUL-terminated fields: `T key target` (about to
//! write `target`), `D key` (finished), `M key` (about to remove the source)
//! `U key` (it was not removed after all) and `R key` (the latest target held a
//! file the user agreed to replace). On disk the kind is in lower case and each
//! record ends with its checksum. A record cut short by a crash is
//! ignored.

use std::collections::{HashMap, HashSet};
use std::ffi::OsStr;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::ffi::OsStrExt;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

use crate::{durable, ops};

const PART_PREFIX: &str = ".refrakt-part-";
const SYNC_EVERY: Duration = Duration::from_secs(2);

/// FNV-1a, to tell a whole record from what a power cut may leave behind.
fn checksum(bytes: &[u8]) -> String {
    let hash = bytes.iter().fold(0x811c_9dc5_u32, |h, &b| {
        (h ^ u32::from(b)).wrapping_mul(0x0100_0193)
    });
    format!("{hash:08x}")
}

struct Record<'a> {
    /// Always upper case here.
    kind: u8,
    key: &'a [u8],
    target: &'a [u8],
    length: usize,
}

impl<'a> Record<'a> {
    /// The record at the start of `data`, or None if it is not a whole one.
    /// Lower-case kinds carry a checksum; upper-case ones come from versions
    /// that wrote none.
    fn read(data: &'a [u8]) -> Option<Self> {
        let mut length = 0;
        let mut field = || {
            let rest = &data[length..];
            let end = rest.iter().position(|&b| b == 0)?;
            length += end + 1;
            Some(&rest[..end])
        };
        let &[letter] = field()? else { return None };
        let kind = letter.to_ascii_uppercase();
        if !b"TDMRU".contains(&kind) {
            return None;
        }
        let key = field()?;
        let target: &[u8] = if kind == b'T' { field()? } else { b"" };
        if letter.is_ascii_lowercase() {
            let summed = length;
            let rest = &data[summed..];
            let end = rest.iter().position(|&b| b == 0)?;
            if rest[..end] != *checksum(&data[..summed]).as_bytes() {
                return None;
            }
            length += end + 1;
        }
        Some(Self {
            kind,
            key,
            target,
            length,
        })
    }
}

impl Drop for Journal {
    /// The end of a run, including a stop or cancel.
    fn drop(&mut self) {
        if let Some(file) = &self.file {
            let _ = file.sync_data();
        }
    }
}

#[derive(Default)]
pub struct Journal {
    file: Option<File>,
    targets: HashMap<Vec<u8>, PathBuf>,
    done: HashSet<Vec<u8>>,
    /// Folders whose first target record is already on disk.
    folders: HashSet<PathBuf>,
    last_sync: Option<Instant>,
    leaving: HashSet<Vec<u8>>,
    replacing: HashSet<Vec<u8>>,
    tag: String,
    resumed: bool,
}

impl Journal {
    /// No persistence, for quick operations.
    pub fn none() -> Self {
        let mut journal = Self::default();
        journal.tag = "0".into();
        journal
    }

    /// `tag` marks this operation's partial files; it must be unique to it.
    pub fn open(path: &Path, tag: &str) -> io::Result<Self> {
        if tag.is_empty() || !tag.bytes().all(|b| b.is_ascii_alphanumeric()) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Bad operation id",
            ));
        }
        let mut file = OpenOptions::new()
            .read(true)
            .append(true)
            .create(true)
            .open(path)?;
        let mut data = Vec::new();
        file.read_to_end(&mut data)?;

        let mut journal = Self::default();
        journal.tag = tag.into();
        let mut valid = 0;
        while let Some(record) = Record::read(&data[valid..]) {
            journal.apply(&record);
            valid += record.length;
        }
        // Drop a torn last record so that new records do not run into it.
        file.set_len(valid as u64)?;
        // Everything relied on from here has to be on disk, and so does the
        // journal's own name.
        file.sync_all()?;
        durable::sync_parent(path)?;
        journal.last_sync = Some(Instant::now());
        journal.resumed = valid > 0;
        journal.file = Some(file);
        Ok(journal)
    }

    pub fn resumed(&self) -> bool {
        self.resumed
    }

    pub fn target(&self, key: &OsStr) -> Option<PathBuf> {
        self.targets.get(key.as_bytes()).cloned()
    }

    pub fn is_done(&self, key: &OsStr) -> bool {
        self.done.contains(key.as_bytes())
    }

    pub fn is_replacing(&self, key: &OsStr) -> bool {
        self.replacing.contains(key.as_bytes())
    }

    pub fn replacing(&mut self, key: &OsStr) -> io::Result<()> {
        self.append(&[b"R", key.as_bytes()], false)?;
        self.replacing.insert(key.as_bytes().to_vec());
        Ok(())
    }

    /// The source was, or was about to be, removed by this operation.
    pub fn was_removing(&self, key: &OsStr) -> bool {
        self.done.contains(key.as_bytes()) || self.leaving.contains(key.as_bytes())
    }

    /// Must be called just before a source is removed or renamed away.
    pub fn leaving(&mut self, key: &OsStr) -> io::Result<()> {
        self.append(&[b"M", key.as_bytes()], true)?;
        self.leaving.insert(key.as_bytes().to_vec());
        Ok(())
    }

    pub fn stayed(&mut self, key: &OsStr) -> io::Result<()> {
        self.append(&[b"U", key.as_bytes()], true)?;
        self.leaving.remove(key.as_bytes());
        Ok(())
    }

    /// Call just before renaming a finished file into place. If something has
    /// appeared at `target` meanwhile, returns a free name instead.
    pub fn settle(&mut self, key: &OsStr, target: &Path) -> io::Result<PathBuf> {
        if fs::symlink_metadata(target).is_err() {
            return Ok(target.to_path_buf());
        }
        let free = ops::unique(target);
        self.starting(key, &free)?;
        Ok(free)
    }

    fn apply(&mut self, record: &Record) {
        let key = record.key.to_vec();
        match record.kind {
            b'T' => {
                self.replacing.remove(&key);
                let target = PathBuf::from(OsStr::from_bytes(record.target));
                self.targets.insert(key, target);
            }
            b'D' => {
                self.done.insert(key);
            }
            b'M' => {
                self.leaving.insert(key);
            }
            b'R' => {
                self.replacing.insert(key);
            }
            _ => {
                self.leaving.remove(&key);
            }
        }
    }

    /// `durable` records are on disk when this returns. Others are synced at
    /// least every [`SYNC_EVERY`], with the next durable one, or on drop.
    fn append(&mut self, fields: &[&[u8]], durable: bool) -> io::Result<()> {
        let Some(file) = &mut self.file else {
            return Ok(());
        };
        let mut record = Vec::new();
        for (index, field) in fields.iter().enumerate() {
            record.extend_from_slice(field);
            if index == 0 {
                record.make_ascii_lowercase();
            }
            record.push(0);
        }
        let sum = checksum(&record);
        record.extend_from_slice(sum.as_bytes());
        record.push(0);
        // One write call, so a killed process leaves at most one torn record.
        file.write_all(&record)?;
        if durable || self.last_sync.is_none_or(|t| t.elapsed() >= SYNC_EVERY) {
            file.sync_data()?;
            self.last_sync = Some(Instant::now());
        }
        Ok(())
    }

    /// Must be called before anything is written to `target`.
    pub fn starting(&mut self, key: &OsStr, target: &Path) -> io::Result<()> {
        // The first record for a folder is synced: without it, partial files
        // left there could never be found again.
        let folder = target.parent().map(Path::to_path_buf).unwrap_or_default();
        let first = !self.folders.contains(&folder);
        self.append(
            &[b"T", key.as_bytes(), target.as_os_str().as_bytes()],
            first,
        )?;
        self.folders.insert(folder);
        self.targets
            .insert(key.as_bytes().to_vec(), target.to_path_buf());
        self.replacing.remove(key.as_bytes());
        Ok(())
    }

    pub fn finished(&mut self, key: &OsStr) -> io::Result<()> {
        self.append(&[b"D", key.as_bytes()], false)?;
        self.done.insert(key.as_bytes().to_vec());
        Ok(())
    }

    /// A hidden sibling used to stage a file before renaming it into place.
    pub fn staging_path(&self, target: &Path) -> PathBuf {
        ops::unique(&target.with_file_name(format!("{PART_PREFIX}{}-file", self.tag)))
    }

    /// Removes partial files left by this operation. Only files carrying its own
    /// tag, beside places it recorded, are ever touched.
    pub fn sweep(&self) {
        let prefix = format!("{PART_PREFIX}{}-", self.tag);
        let folders: HashSet<&Path> = self.targets.values().filter_map(|t| t.parent()).collect();
        for folder in folders {
            let Ok(entries) = fs::read_dir(folder) else {
                continue;
            };
            for entry in entries.flatten() {
                let ours = entry.file_name().as_bytes().starts_with(prefix.as_bytes());
                if ours && entry.file_type().is_ok_and(|t| t.is_file()) {
                    let _ = fs::remove_file(entry.path());
                }
            }
        }
    }
}
