//! JNI bindings for `dev.facet.files.core.Native`.
//!
//! Entry lists cross the boundary as one byte array (big-endian, decoded by
//! `Codec.kt`) to avoid a JNI call per field. Jobs are referenced by id, never
//! by pointer, so a stale id from Java cannot corrupt memory.

use std::collections::HashMap;
use std::io;
use std::os::fd::IntoRawFd;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicI64, Ordering::Relaxed};
use std::sync::{Arc, LazyLock, Mutex};

use jni::objects::{JClass, JObjectArray, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jlongArray, jstring};
use jni::JNIEnv;

use crate::job::Job;
use crate::journal::Journal;
use crate::list::{Entry, SortKey};
use crate::ops::Conflict;
use crate::{archive, compare, list, names, ops, trash};

static JOBS: LazyLock<Mutex<HashMap<i64, Arc<Job>>>> = LazyLock::new(Default::default);
static NEXT_JOB: AtomicI64 = AtomicI64::new(1);

fn job(id: jlong) -> Arc<Job> {
    JOBS.lock()
        .unwrap_or_else(|e| e.into_inner())
        .get(&id)
        .cloned()
        .unwrap_or_default()
}

/// Turns Rust errors and panics into Java exceptions.
fn guard<'l, T>(
    env: &mut JNIEnv<'l>,
    fallback: T,
    body: impl FnOnce(&mut JNIEnv<'l>) -> io::Result<T>,
) -> T {
    let (class, message) = match catch_unwind(AssertUnwindSafe(|| body(env))) {
        Ok(Ok(value)) => return value,
        Ok(Err(e)) if e.to_string() == crate::job::CANCELLED => {
            ("java/util/concurrent/CancellationException", e.to_string())
        }
        Ok(Err(e)) => ("java/io/IOException", e.to_string()),
        Err(_) => (
            "java/lang/IllegalStateException",
            "Native engine failure".to_owned(),
        ),
    };
    if !env.exception_check().unwrap_or(true) {
        let _ = env.throw_new(class, message);
    }
    fallback
}

fn java_error(e: jni::errors::Error) -> io::Error {
    io::Error::other(e.to_string())
}

fn string(env: &mut JNIEnv, s: &JString) -> io::Result<String> {
    Ok(env.get_string(s).map_err(java_error)?.into())
}

fn path(env: &mut JNIEnv, s: &JString) -> io::Result<PathBuf> {
    string(env, s).map(|text| names::path(&text))
}

fn strings(env: &mut JNIEnv, array: &JObjectArray) -> io::Result<Vec<String>> {
    let len = env.get_array_length(array).map_err(java_error)?;
    (0..len)
        .map(|i| {
            let item = env.get_object_array_element(array, i).map_err(java_error)?;
            let item = JString::from(item);
            let result = string(env, &item);
            // Large selections would otherwise overflow the local ref table.
            env.delete_local_ref(item).map_err(java_error)?;
            result
        })
        .collect()
}

fn paths(env: &mut JNIEnv, array: &JObjectArray) -> io::Result<Vec<PathBuf>> {
    Ok(strings(env, array)?
        .iter()
        .map(|s| names::path(s))
        .collect())
}

/// An empty path means the operation is not recorded.
fn journal(env: &mut JNIEnv, file: &JString, tag: &JString) -> io::Result<Journal> {
    let file = string(env, file)?;
    let tag = string(env, tag)?;
    if file.is_empty() {
        Ok(Journal::none())
    } else {
        Journal::open(&names::path(&file), &tag)
    }
}

fn java_string(env: &mut JNIEnv, s: &str) -> io::Result<jstring> {
    Ok(env.new_string(s).map_err(java_error)?.into_raw())
}

fn encode(env: &mut JNIEnv, entries: &[Entry]) -> io::Result<jbyteArray> {
    let mut out = Vec::with_capacity(entries.len() * 128 + 4);
    out.extend((entries.len() as u32).to_be_bytes());
    for e in entries {
        for text in [&e.path, &e.name] {
            out.extend((text.len() as u32).to_be_bytes());
            out.extend(text.as_bytes());
        }
        out.push(e.is_dir as u8);
        out.extend(e.size.to_be_bytes());
        out.extend(e.modified_ms.to_be_bytes());
    }
    Ok(env
        .byte_array_from_slice(&out)
        .map_err(java_error)?
        .into_raw())
}

fn longs(env: &mut JNIEnv, values: &[i64]) -> io::Result<jlongArray> {
    let array = env
        .new_long_array(values.len() as i32)
        .map_err(java_error)?;
    env.set_long_array_region(&array, 0, values)
        .map_err(java_error)?;
    Ok(array.into_raw())
}

/// Declares a `Java_dev_facet_files_core_Native_*` function wrapped in `guard`.
macro_rules! native {
    ($name:ident($env:ident $(, $arg:ident: $ty:ty)* $(,)?) -> $ret:ty, $fallback:expr, $body:block) => {
        #[no_mangle]
        pub extern "system" fn $name<'l>(mut env: JNIEnv<'l>, _class: JClass<'l> $(, $arg: $ty)*) -> $ret {
            guard(&mut env, $fallback, |$env| $body)
        }
    };
}

native!(Java_dev_facet_files_core_Native_jobNew(_env) -> jlong, 0, {
    let id = NEXT_JOB.fetch_add(1, Relaxed);
    JOBS.lock().unwrap_or_else(|e| e.into_inner()).insert(id, Arc::default());
    Ok(id)
});

native!(
    Java_dev_facet_files_core_Native_jobCancel(_env, id: jlong) -> (),
    (),
    {
        job(id).cancel();
        Ok(())
    }
);
native!(
    Java_dev_facet_files_core_Native_jobStop(_env, id: jlong) -> (),
    (),
    {
        job(id).stop();
        Ok(())
    }
);

native!(
    Java_dev_facet_files_core_Native_jobPause(_env, id: jlong, paused: jboolean) -> (),
    (),
    {
        job(id).set_paused(paused != 0);
        Ok(())
    }
);

native!(
    Java_dev_facet_files_core_Native_discardJournal(env, file: JString<'l>, tag: JString<'l>) -> (),
    (),
    {
        journal(env, &file, &tag)?.sweep();
        Ok(())
    }
);

native!(
    Java_dev_facet_files_core_Native_jobFree(_env, id: jlong) -> (),
    (),
    {
        JOBS.lock().unwrap_or_else(|e| e.into_inner()).remove(&id);
        Ok(())
    }
);

native!(
    Java_dev_facet_files_core_Native_jobProgress(env, id: jlong) -> jlongArray,
    std::ptr::null_mut(),
    {
        let j = job(id);
        longs(
            env,
            &[
                j.done_bytes.load(Relaxed) as i64,
                j.total_bytes.load(Relaxed) as i64,
                j.done_items.load(Relaxed) as i64,
            ],
        )
    }
);

native!(
    Java_dev_facet_files_core_Native_list(
        env,
        dir: JString<'l>,
        sort: jint,
        ascending: jboolean,
        hidden: jboolean,
    ) -> jbyteArray,
    std::ptr::null_mut(),
    {
        let dir = path(env, &dir)?;
        let found = list::list(&dir, SortKey::from_code(sort), ascending != 0, hidden != 0)?;
        encode(env, &found)
    }
);

native!(
    Java_dev_facet_files_core_Native_search(
        env,
        root: JString<'l>,
        query: JString<'l>,
        hidden: jboolean,
        excluded: JObjectArray<'l>,
        limit: jint,
        id: jlong,
    ) -> jboolean,
    0,
    {
        let root = path(env, &root)?;
        let query = string(env, &query)?;
        let exclude = list::Exclude {
            hidden: hidden == 0,
            rules: strings(env, &excluded)?,
        };
        let cut = list::search(&root, &query, &exclude, limit.max(0) as usize, &job(id))?;
        Ok(cut as jboolean)
    }
);

native!(
    Java_dev_facet_files_core_Native_searchTake(env, id: jlong) -> jbyteArray,
    std::ptr::null_mut(),
    {
        let found = job(id).take_found();
        encode(env, &found)
    }
);

native!(
    Java_dev_facet_files_core_Native_openRead(env, file: JString<'l>) -> jint,
    -1,
    {
        // Java takes ownership of the descriptor.
        Ok(std::fs::File::open(path(env, &file)?)?.into_raw_fd())
    }
);

native!(
    Java_dev_facet_files_core_Native_trash(
        env,
        root: JString<'l>,
        target: JString<'l>,
        now: jlong,
        keep: jlong,
    ) -> (),
    (),
    {
        let root = path(env, &root)?;
        let target = path(env, &target)?;
        trash::trash(&root, &target, now, keep)
    }
);

native!(
    Java_dev_facet_files_core_Native_trashList(env, root: JString<'l>) -> jbyteArray,
    std::ptr::null_mut(),
    {
        let root = path(env, &root)?;
        // An entry per item: its id, its old location, and when it was deleted.
        let found: Vec<Entry> = trash::list(&root)
            .into_iter()
            .map(|item| Entry {
                path: item.id,
                name: names::encode_path(&item.original),
                is_dir: item.is_dir,
                size: item.size,
                modified_ms: item.deleted_ms,
            })
            .collect();
        encode(env, &found)
    }
);

native!(
    Java_dev_facet_files_core_Native_trashRestore(
        env,
        root: JString<'l>,
        item: JString<'l>,
    ) -> jstring,
    std::ptr::null_mut(),
    {
        let root = path(env, &root)?;
        let item = string(env, &item)?;
        let restored = trash::restore(&root, &item)?;
        java_string(env, &names::encode_path(&restored))
    }
);

native!(
    Java_dev_facet_files_core_Native_trashDelete(env, root: JString<'l>, item: JString<'l>) -> (),
    (),
    {
        let root = path(env, &root)?;
        let item = string(env, &item)?;
        trash::purge(&root, &item)
    }
);

native!(
    Java_dev_facet_files_core_Native_trashCleanup(env, root: JString<'l>, now: jlong) -> jlong,
    0,
    {
        let root = path(env, &root)?;
        Ok(trash::cleanup(&root, now) as jlong)
    }
);

native!(
    Java_dev_facet_files_core_Native_largestFiles(
        env,
        root: JString<'l>,
        limit: jint,
        id: jlong,
    ) -> jbyteArray,
    std::ptr::null_mut(),
    {
        let root = path(env, &root)?;
        let found = list::largest_files(&root, limit.max(0) as usize, &job(id))?;
        encode(env, &found)
    }
);

native!(
    Java_dev_facet_files_core_Native_stats(env, target: JString<'l>, id: jlong) -> jlongArray,
    std::ptr::null_mut(),
    {
        let target = path(env, &target)?;
        let s = list::stats(&target, &job(id))?;
        longs(env, &[s.bytes as i64, s.files as i64, s.folders as i64])
    }
);

native!(
    Java_dev_facet_files_core_Native_sha256(env, file: JString<'l>, id: jlong) -> jstring,
    std::ptr::null_mut(),
    {
        let file = path(env, &file)?;
        let digest = list::sha256(&file, &job(id))?;
        java_string(env, &digest)
    }
);

native!(
    Java_dev_facet_files_core_Native_create(
        env,
        parent: JString<'l>,
        name: JString<'l>,
        is_dir: jboolean,
    ) -> (),
    (),
    {
        let parent = path(env, &parent)?;
        let name = string(env, &name)?;
        ops::create(&parent, &name, is_dir != 0)
    }
);

native!(
    Java_dev_facet_files_core_Native_rename(env, target: JString<'l>, name: JString<'l>) -> (),
    (),
    {
        let target = path(env, &target)?;
        let name = string(env, &name)?;
        ops::rename(&target, &name)
    }
);

native!(
    Java_dev_facet_files_core_Native_renameMany(
        env,
        targets: JObjectArray<'l>,
        names: JObjectArray<'l>,
    ) -> (),
    (),
    {
        let targets = paths(env, &targets)?;
        let names = strings(env, &names)?;
        if targets.len() != names.len() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Names do not match the selection",
            ));
        }
        let items: Vec<_> = targets.into_iter().zip(names).collect();
        ops::rename_many(&items)
    }
);

native!(
    Java_dev_facet_files_core_Native_delete(env, targets: JObjectArray<'l>, id: jlong) -> (),
    (),
    {
        let targets = paths(env, &targets)?;
        ops::delete(&targets, &job(id))
    }
);

native!(
    Java_dev_facet_files_core_Native_compare(
        env,
        left: JString<'l>,
        right: JString<'l>,
        by_content: jboolean,
        id: jlong,
    ) -> jbyteArray,
    std::ptr::null_mut(),
    {
        let left = path(env, &left)?;
        let right = path(env, &right)?;
        let found = compare::compare(&left, &right, by_content != 0, &job(id))?;
        // Two entries per difference, one per side; then the totals.
        let mut out = Vec::new();
        for diff in &found.differences {
            let relative = names::encode_path(&diff.relative);
            let kind = (diff.kind as u8).to_string();
            for side in [diff.left, diff.right] {
                out.push(Entry {
                    path: relative.clone(),
                    name: if side.is_some() {
                        kind.clone()
                    } else {
                        format!("-{kind}")
                    },
                    is_dir: side.is_some_and(|s| s.is_dir),
                    size: side.map_or(0, |s| s.size),
                    modified_ms: side.map_or(0, |s| s.modified_ms),
                });
            }
        }
        for total in [found.same, found.unreadable] {
            out.push(Entry {
                path: String::new(),
                name: String::new(),
                is_dir: false,
                size: total,
                modified_ms: 0,
            });
        }
        encode(env, &out)
    }
);

native!(
    Java_dev_facet_files_core_Native_sync(
        env,
        items: JObjectArray<'l>,
        from: JString<'l>,
        to: JString<'l>,
        volume: JString<'l>,
        now: jlong,
        keep: jlong,
        id: jlong,
        record: JString<'l>,
        tag: JString<'l>,
    ) -> jlong,
    0,
    {
        let items = strings(env, &items)?
            .iter()
            .map(|item| compare::parse_item(item))
            .collect::<io::Result<Vec<_>>>()?;
        let from = path(env, &from)?;
        let to = path(env, &to)?;
        let volume = path(env, &volume)?;
        let mut journal = journal(env, &record, &tag)?;
        let bin = compare::Trash {
            volume: &volume,
            now_ms: now,
            keep_ms: keep,
        };
        let skipped = compare::sync(&from, &to, &items, &bin, &job(id), &mut journal)?;
        Ok(skipped as jlong)
    }
);

native!(
    Java_dev_facet_files_core_Native_transfer(
        env,
        sources: JObjectArray<'l>,
        dest: JString<'l>,
        moving: jboolean,
        conflict: jint,
        id: jlong,
        record: JString<'l>,
        tag: JString<'l>,
    ) -> jlong,
    0,
    {
        let sources = paths(env, &sources)?;
        let dest = path(env, &dest)?;
        let mut journal = journal(env, &record, &tag)?;
        let conflict = Conflict::from_code(conflict);
        let skipped = ops::transfer(
            &sources,
            &dest,
            moving != 0,
            conflict,
            &job(id),
            &mut journal,
        )?;
        Ok(skipped as jlong)
    }
);

native!(
    Java_dev_facet_files_core_Native_zipEntries(env, file: JString<'l>) -> jbyteArray,
    std::ptr::null_mut(),
    {
        let file = path(env, &file)?;
        let found = archive::entries(&file)?;
        encode(env, &found)
    }
);

native!(
    Java_dev_facet_files_core_Native_extract(
        env,
        file: JString<'l>,
        parent: JString<'l>,
        id: jlong,
        record: JString<'l>,
        tag: JString<'l>,
    ) -> jstring,
    std::ptr::null_mut(),
    {
        let file = path(env, &file)?;
        let parent = path(env, &parent)?;
        let mut journal = journal(env, &record, &tag)?;
        let out = archive::extract(&file, Path::new(&parent), &job(id), &mut journal)?;
        java_string(env, &names::encode_path(&out))
    }
);

native!(
    Java_dev_facet_files_core_Native_compress(
        env,
        sources: JObjectArray<'l>,
        output: JString<'l>,
        id: jlong,
        record: JString<'l>,
        tag: JString<'l>,
    ) -> jstring,
    std::ptr::null_mut(),
    {
        let sources = paths(env, &sources)?;
        let output = path(env, &output)?;
        let mut journal = journal(env, &record, &tag)?;
        let out = archive::compress(&sources, &output, &job(id), &mut journal)?;
        java_string(env, &names::encode_path(&out))
    }
);
