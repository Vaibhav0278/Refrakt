use std::fs::{self, File, OpenOptions};
use std::io;
use std::path::{Path, PathBuf};
use std::sync::atomic::Ordering::Relaxed;

use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipArchive, ZipWriter};

use crate::job::Job;
use crate::list::{self, Entry};
use crate::ops;

fn zip_error(e: zip::result::ZipError) -> io::Error {
    match e {
        zip::result::ZipError::Io(e) => e,
        other => io::Error::new(io::ErrorKind::InvalidData, other.to_string()),
    }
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
pub fn extract(archive: &Path, parent: &Path, job: &Job) -> io::Result<PathBuf> {
    let mut zip = ZipArchive::new(File::open(archive)?).map_err(zip_error)?;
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
        total = total.saturating_add(f.size());
    }
    job.total_bytes.store(total, Relaxed);

    let stem = archive.file_stem().unwrap_or_default();
    let root = ops::unique(&parent.join(stem));
    fs::create_dir(&root)?;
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
            let target = root.join(relative);
            if f.is_dir() {
                fs::create_dir_all(&target)?;
            } else {
                if let Some(dir) = target.parent() {
                    fs::create_dir_all(dir)?;
                }
                // Archives may repeat a name; keep both.
                let target = ops::unique(&target);
                let mut out = OpenOptions::new()
                    .write(true)
                    .create_new(true)
                    .open(target)?;
                job.pump(&mut f, &mut out)?;
            }
            job.item_done();
        }
        Ok(())
    })();
    match result {
        Ok(()) => Ok(root),
        Err(e) => {
            // The folder is ours alone, so removing it is safe.
            let _ = fs::remove_dir_all(&root);
            Err(e)
        }
    }
}

/// Zips `sources` into `output` (made unique if taken). Symlinks are left out.
pub fn compress(sources: &[PathBuf], output: &Path, job: &Job) -> io::Result<PathBuf> {
    let total = sources
        .iter()
        .try_fold(0, |sum, s| list::stats(s, job).map(|st| sum + st.bytes))?;
    job.total_bytes.store(total, Relaxed);

    let output = ops::unique(output);
    let staging = ops::staging_path(&output);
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
        fs::rename(&staging, &output)
    })();
    if result.is_err() {
        let _ = fs::remove_file(&staging);
    }
    result.map(|()| output)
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
            io::Error::new(io::ErrorKind::InvalidData, "A file name is not valid UTF-8")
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
