use std::collections::BTreeSet;
use std::ffi::OsString;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read};
use std::os::unix::ffi::OsStrExt;
use std::path::{Path, PathBuf};
use std::sync::atomic::Ordering::Relaxed;

use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipArchive, ZipWriter};

use crate::durable::{self, Dirty};
use crate::job::Job;
use crate::journal::Journal;
use crate::list::{self, Entry};
use crate::names;
use crate::ops;

fn invalid(message: impl Into<String>) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message.into())
}

fn zip_error(e: zip::result::ZipError) -> io::Error {
    match e {
        zip::result::ZipError::Io(e) if e.kind() == io::ErrorKind::UnexpectedEof => {
            invalid("This archive is damaged: it ends too early")
        }
        zip::result::ZipError::Io(e) => e,
        other => invalid(format!(
            "This archive is damaged or not a supported zip file ({other})"
        )),
    }
}

/// What extraction refuses, to stop an archive from filling the storage.
pub struct Limits {
    pub entries: usize,
    pub bytes: u64,
    /// Above `ratio_from` bytes, expanding more than this many times is refused.
    pub ratio: u64,
    pub ratio_from: u64,
    /// Space that must remain free afterwards.
    pub reserve: u64,
}

impl Default for Limits {
    fn default() -> Self {
        Self {
            entries: 100_000,
            bytes: 64 << 30,
            ratio: 200,
            ratio_from: 1 << 30,
            reserve: 100 << 20,
        }
    }
}

fn free_space(folder: &Path) -> Option<u64> {
    let path = std::ffi::CString::new(folder.as_os_str().as_bytes()).ok()?;
    let mut info = std::mem::MaybeUninit::<libc::statvfs>::uninit();
    // SAFETY: `path` is NUL-terminated and `info` is only read on success.
    if unsafe { libc::statvfs(path.as_ptr(), info.as_mut_ptr()) } != 0 {
        return None;
    }
    let info = unsafe { info.assume_init() };
    #[allow(clippy::unnecessary_cast)]
    Some((info.f_bavail as u64).saturating_mul(info.f_frsize as u64))
}

/// Lists archive contents without extracting. `path` is the name in the zip.
pub fn entries(archive: &Path) -> io::Result<Vec<Entry>> {
    let mut zip = ZipArchive::new(File::open(archive)?).map_err(zip_error)?;
    let mut out = Vec::with_capacity(zip.len());
    for i in 0..zip.len() {
        let f = zip.by_index_raw(i).map_err(zip_error)?;
        out.push(Entry {
            path: f.name().to_owned(),
            name: f.name().to_owned(),
            is_dir: f.is_dir(),
            size: f.size(),
            modified_ms: 0,
        });
    }
    Ok(out)
}

/// Extracts into a new folder beside nothing that already exists, so nothing is
/// ever overwritten. Returns that folder.
pub fn extract(
    archive: &Path,
    parent: &Path,
    job: &Job,
    journal: &mut Journal,
) -> io::Result<PathBuf> {
    extract_within(archive, parent, job, journal, &Limits::default())
}

pub fn extract_within(
    archive: &Path,
    parent: &Path,
    job: &Job,
    journal: &mut Journal,
    limits: &Limits,
) -> io::Result<PathBuf> {
    journal.sweep();
    let packed = fs::metadata(archive)?.len().max(1);
    let mut zip = ZipArchive::new(File::open(archive)?).map_err(zip_error)?;
    if zip.len() > limits.entries {
        return Err(invalid(format!(
            "Not extracted: the archive holds {} items, more than the limit of {}",
            zip.len(),
            limits.entries
        )));
    }
    let mut total = 0u64;
    for i in 0..zip.len() {
        let f = zip.by_index_raw(i).map_err(zip_error)?;
        // Reject the whole archive before writing if any entry would escape.
        if f.enclosed_name().is_none() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("Unsafe path in archive: {}", f.name()),
            ));
        }
        if !f.is_dir()
            && !matches!(
                f.compression(),
                CompressionMethod::Stored | CompressionMethod::Deflated
            )
        {
            return Err(invalid(format!(
                "Not extracted: \"{}\" uses a compression method that is not supported",
                f.name()
            )));
        }
        total = total.saturating_add(f.size());
    }
    job.total_bytes.store(total, Relaxed);
    if total > limits.bytes {
        return Err(invalid(format!(
            "Not extracted: it would unpack to more than {} GB",
            limits.bytes >> 30
        )));
    }
    if total > limits.ratio_from && total / packed > limits.ratio {
        return Err(invalid(format!(
            "Not extracted: it expands {} times, which looks like a \"zip bomb\"",
            total / packed
        )));
    }
    // A resumed run has already used part of the space it needs.
    if !journal.resumed()
        && free_space(parent).is_some_and(|free| total.saturating_add(limits.reserve) > free)
    {
        return Err(io::Error::other("Not enough free space to extract this"));
    }

    // A resumed run fills the same folder again.
    let resumed = journal.resumed();
    let key = archive.as_os_str();
    let root = match journal.target(key) {
        Some(root) => root,
        None => {
            let root = ops::unique(&parent.join(archive.file_stem().unwrap_or_default()));
            journal.starting(key, &root)?;
            root
        }
    };
    fs::create_dir_all(&root)?;
    // What this run made, so that a cancel removes that and nothing else.
    let mut made: Vec<(PathBuf, u64)> = Vec::new();
    let mut folders = BTreeSet::from([root.clone()]);
    let mut dirty = Dirty::default();
    dirty.add(&root);
    let result = (|| {
        for i in 0..zip.len() {
            job.check()?;
            let mut f = zip.by_index(i).map_err(zip_error)?;
            // Links are not recreated: they could point anywhere.
            if f.is_symlink() {
                continue;
            }
            let Some(relative) = f.enclosed_name() else {
                continue;
            };
            let target = root.join(&relative);
            let inside = if f.is_dir() {
                Some(relative.as_path())
            } else {
                relative.parent()
            };
            for dir in inside.into_iter().flat_map(Path::ancestors) {
                folders.insert(root.join(dir));
            }
            if f.is_dir() {
                fs::create_dir_all(&target)?;
                job.item_done();
                continue;
            }
            // Tied to the content, in case the archive is replaced meanwhile.
            let item = OsString::from(format!("entry:{i}:{}:{}:{}", f.crc32(), f.size(), f.name()));
            if let Some(earlier) = journal.target(&item).filter(|t| t.is_file()) {
                let mut complete = journal.is_done(&item);
                if !complete {
                    // Stopped around the rename: is this really our file?
                    complete = same_data(&mut f, &earlier, job)?;
                    drop(f);
                    f = zip.by_index(i).map_err(zip_error)?;
                }
                if complete {
                    journal.finished(&item)?;
                    dirty.add(&earlier);
                    job.done_bytes.fetch_add(f.size(), Relaxed);
                    continue;
                }
            }
            if let Some(dir) = target.parent() {
                fs::create_dir_all(dir)?;
            }
            // Archives may repeat a name; keep both.
            let target = ops::unique(&target);
            journal.starting(&item, &target)?;
            let staging = journal.staging_path(&target);
            let written = (|| {
                let mut out = OpenOptions::new()
                    .write(true)
                    .create_new(true)
                    .open(&staging)?;
                // Never write more than the archive declared.
                let size = f.size();
                job.pump(&mut (&mut f).take(size.saturating_add(1)), &mut out)?;
                if out.metadata()?.len() != size {
                    return Err(invalid(
                        "This archive is damaged: a file has the wrong size",
                    ));
                }
                out.sync_all()?;
                let target = journal.settle(&item, &target)?;
                fs::rename(&staging, &target)?;
                Ok::<_, io::Error>(target)
            })();
            if written.is_err() {
                let _ = fs::remove_file(&staging);
            }
            let written = written?;
            dirty.add(&written);
            made.push((written, f.size()));
            journal.finished(&item)?;
            job.item_done();
        }
        Ok(())
    })();
    // Success is only reported once the new names are on disk.
    let result = result.and_then(|()| {
        for folder in &folders {
            dirty.add(folder);
        }
        dirty.sync()
    });
    match result {
        Ok(()) => Ok(root),
        Err(e) => {
            // A failure or a system stop can be resumed, so it keeps what it
            // has. A cancel removes what this run wrote; after a resume, the
            // user may have been working with it, so it stays.
            if job.is_abandoned() && !resumed {
                for (file, size) in &made {
                    if fs::metadata(file).is_ok_and(|m| m.len() == *size) {
                        let _ = fs::remove_file(file);
                    }
                }
                // Deepest first. A folder holding anything else is left alone.
                for dir in folders.iter().rev() {
                    let _ = fs::remove_dir(dir);
                }
            }
            Err(e)
        }
    }
}

fn same_data(entry: &mut impl Read, file: &Path, job: &Job) -> io::Result<bool> {
    let mut file = File::open(file)?;
    let (mut left, mut right) = (vec![0u8; 64 * 1024], vec![0u8; 64 * 1024]);
    loop {
        job.check()?;
        let n = entry.read(&mut left)?;
        if n == 0 {
            return Ok(file.read(&mut right)? == 0);
        }
        match file.read_exact(&mut right[..n]) {
            Ok(()) if left[..n] == right[..n] => {}
            Ok(()) => return Ok(false),
            Err(e) if e.kind() == io::ErrorKind::UnexpectedEof => return Ok(false),
            Err(e) => return Err(e),
        }
    }
}

/// Zips `sources` into `output` (made unique if taken). Symlinks are left out.
pub fn compress(
    sources: &[PathBuf],
    output: &Path,
    job: &Job,
    journal: &mut Journal,
) -> io::Result<PathBuf> {
    journal.sweep();
    let key = output.as_os_str();
    // Only trust a finished mark: a file of that name may be someone else's.
    if let Some(made) = journal
        .target(key)
        .filter(|t| journal.is_done(key) && t.exists())
    {
        return Ok(made);
    }
    let total = sources
        .iter()
        .try_fold(0, |sum, s| list::stats(s, job).map(|st| sum + st.bytes))?;
    job.total_bytes.store(total, Relaxed);

    let output = ops::unique(output);
    journal.starting(key, &output)?;
    let staging = journal.staging_path(&output);
    let file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&staging)?;
    let result = (|| {
        let mut zip = ZipWriter::new(file);
        for src in sources {
            let base = src.parent().unwrap_or(Path::new("/"));
            add(&mut zip, base, src, &staging, job)?;
        }
        zip.finish().map_err(zip_error)?.sync_all()?;
        let output = journal.settle(key, &output)?;
        fs::rename(&staging, &output)?;
        durable::sync_parent(&output)?;
        journal.finished(key)?;
        Ok(output)
    })();
    if result.is_err() {
        let _ = fs::remove_file(&staging);
    }
    result
}

fn add(
    zip: &mut ZipWriter<File>,
    base: &Path,
    path: &Path,
    staging: &Path,
    job: &Job,
) -> io::Result<()> {
    job.check()?;
    let meta = fs::symlink_metadata(path)?;
    // Never compress the archive into itself.
    if meta.file_type().is_symlink() || path == staging {
        return Ok(());
    }
    let name = path
        .strip_prefix(base)
        .ok()
        .and_then(|p| p.to_str())
        .ok_or_else(|| {
            invalid(format!(
                "Zip files need readable names. Rename \"{}\" first",
                names::encode_path(path).replace(|c: char| c >= '\u{10FF80}', "\u{FFFD}")
            ))
        })?;
    let options = SimpleFileOptions::default()
        .compression_method(CompressionMethod::Deflated)
        .large_file(meta.len() >= u32::MAX as u64);
    if meta.is_dir() {
        zip.add_directory(name, options).map_err(zip_error)?;
        for child in fs::read_dir(path)? {
            add(zip, base, &child?.path(), staging, job)?;
        }
    } else if meta.is_file() {
        zip.start_file(name, options).map_err(zip_error)?;
        job.pump(&mut File::open(path)?, zip)?;
    }
    job.item_done();
    Ok(())
}
