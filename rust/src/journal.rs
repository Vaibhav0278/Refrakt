//! A record of what one operation has started and finished, so that it can be
//! resumed or cleaned up after the process dies.
//!
//! The file is a sequence of NUL-terminated fields: `T key target` (about to
//! write `target`) and `D key` (finished). A record cut short by a crash is
//! ignored.

use std::collections::{HashMap, HashSet};
use std::ffi::OsStr;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::ffi::OsStrExt;
use std::path::{Path, PathBuf};

use crate::ops;

const PART_PREFIX: &str = ".refrakt-part-";

#[derive(Default)]
pub struct Journal {
    file: Option<File>,
    targets: HashMap<Vec<u8>, PathBuf>,
    done: HashSet<Vec<u8>>,
    tag: String,
    resumed: bool,
}

impl Journal {
    /// No persistence, for quick operations.
    pub fn none() -> Self {
        Self {
            tag: "0".into(),
            ..Self::default()
        }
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

        let mut journal = Self {
            tag: tag.into(),
            ..Self::default()
        };
        let mut valid = 0;
        let mut rest = &data[..];
        let mut field = || {
            let end = rest.iter().position(|&b| b == 0)?;
            let value = &rest[..end];
            rest = &rest[end + 1..];
            Some(value)
        };
        while let Some(kind) = field() {
            let Some(key) = field() else { break };
            match kind {
                b"T" => {
                    let Some(target) = field() else { break };
                    journal
                        .targets
                        .insert(key.to_vec(), PathBuf::from(OsStr::from_bytes(target)));
                    valid += target.len() + 1;
                }
                b"D" => {
                    journal.done.insert(key.to_vec());
                }
                _ => break,
            }
            valid += kind.len() + key.len() + 2;
        }
        // Drop a torn last record so that new records do not run into it.
        file.set_len(valid as u64)?;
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

    fn append(&mut self, fields: &[&[u8]]) -> io::Result<()> {
        let Some(file) = &mut self.file else {
            return Ok(());
        };
        let mut record = Vec::new();
        for field in fields {
            record.extend_from_slice(field);
            record.push(0);
        }
        // One write call, so a killed process leaves at most one torn record.
        file.write_all(&record)
    }

    /// Must be called before anything is written to `target`.
    pub fn starting(&mut self, key: &OsStr, target: &Path) -> io::Result<()> {
        self.append(&[b"T", key.as_bytes(), target.as_os_str().as_bytes()])?;
        self.targets
            .insert(key.as_bytes().to_vec(), target.to_path_buf());
        Ok(())
    }

    pub fn finished(&mut self, key: &OsStr) -> io::Result<()> {
        self.append(&[b"D", key.as_bytes()])?;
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
