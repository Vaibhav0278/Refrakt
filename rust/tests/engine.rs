use std::fs;
use std::io::Write;
use std::path::Path;

use facet_core::archive;
use facet_core::job::Job;
use facet_core::journal::Journal;
use facet_core::list::{self, SortKey};
use facet_core::ops::{self, Conflict};
use facet_core::{compare, names, trash};
use tempfile::tempdir;

fn write(path: &Path, text: &str) {
    fs::create_dir_all(path.parent().unwrap()).unwrap();
    fs::write(path, text).unwrap();
}
fn read(path: &Path) -> String {
    fs::read_to_string(path).unwrap()
}

#[test]
fn lists_folders_first_in_natural_order_and_hides_dotfiles() {
    let t = tempdir().unwrap();
    for f in ["a10", "a2", "B", ".secret"] {
        write(&t.path().join(f), "x");
    }
    fs::create_dir(t.path().join("zdir")).unwrap();
    let names = |asc, hidden| -> Vec<String> {
        list::list(t.path(), SortKey::Name, asc, hidden)
            .unwrap()
            .into_iter()
            .map(|e| e.name)
            .collect()
    };
    assert_eq!(names(true, false), ["zdir", "a2", "a10", "B"]);
    assert_eq!(names(false, false), ["zdir", "B", "a10", "a2"]);
    assert!(names(true, true).contains(&".secret".to_string()));
}

#[test]
fn searches_stats_and_ranks() {
    let t = tempdir().unwrap();
    write(&t.path().join("x/Report.txt"), "12345");
    write(&t.path().join(".cache/report.tmp"), "1");
    let job = Job::default();
    for (hidden, expected) in [(true, 1), (false, 2)] {
        let exclude = list::Exclude {
            hidden,
            rules: Vec::new(),
        };
        list::search(t.path(), "report", &exclude, 10, &job).unwrap();
        assert_eq!(job.take_found().len(), expected);
    }
    let s = list::stats(t.path(), &job).unwrap();
    assert_eq!((s.bytes, s.files, s.folders), (6, 2, 2));
    assert_eq!(
        list::largest_files(t.path(), 1, &job).unwrap()[0].name,
        "Report.txt"
    );
    write(&t.path().join("abc"), "abc");
    assert_eq!(
        list::sha256(&t.path().join("abc"), &job).unwrap(),
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    );
}

#[test]
fn conflict_policies() {
    for (policy, expected, extra) in [
        (Conflict::KeepBoth, "old", Some("new")),
        (Conflict::Overwrite, "new", None),
        (Conflict::Skip, "old", None),
    ] {
        let t = tempdir().unwrap();
        let (src, dst) = (t.path().join("s/f.txt"), t.path().join("d"));
        write(&src, "new");
        write(&dst.join("f.txt"), "old");
        ops::transfer(
            std::slice::from_ref(&src),
            &dst,
            false,
            policy,
            &Job::default(),
            &mut Journal::none(),
        )
        .unwrap();
        assert_eq!(read(&dst.join("f.txt")), expected);
        assert_eq!(
            fs::read_to_string(dst.join("f (1).txt")).ok().as_deref(),
            extra
        );
        assert!(src.exists());
    }
}

#[test]
fn moving_with_skip_keeps_the_skipped_source() {
    let t = tempdir().unwrap();
    let (src, dst) = (t.path().join("s/dir"), t.path().join("d"));
    write(&src.join("same"), "new");
    write(&src.join("fresh"), "f");
    write(&dst.join("dir/same"), "old");
    let skipped = ops::transfer(
        std::slice::from_ref(&src),
        &dst,
        true,
        Conflict::Skip,
        &Job::default(),
        &mut Journal::none(),
    )
    .unwrap();
    assert_eq!(skipped, 1);
    assert_eq!(read(&src.join("same")), "new");
    assert_eq!(read(&dst.join("dir/same")), "old");
    assert_eq!(read(&dst.join("dir/fresh")), "f");
    assert!(!src.join("fresh").exists());
}

#[test]
fn refuses_copy_into_itself_and_duplicates_in_place() {
    let t = tempdir().unwrap();
    let dir = t.path().join("dir");
    write(&dir.join("sub/f"), "1");
    let job = Job::default();
    assert!(ops::transfer(
        std::slice::from_ref(&dir),
        &dir.join("sub"),
        false,
        Conflict::Overwrite,
        &job,
        &mut Journal::none()
    )
    .is_err());
    ops::transfer(
        std::slice::from_ref(&dir),
        t.path(),
        false,
        Conflict::Overwrite,
        &job,
        &mut Journal::none(),
    )
    .unwrap();
    assert_eq!(read(&t.path().join("dir (1)/sub/f")), "1");
    ops::transfer(
        std::slice::from_ref(&dir),
        t.path(),
        true,
        Conflict::Overwrite,
        &job,
        &mut Journal::none(),
    )
    .unwrap();
    assert!(dir.exists());
}

#[test]
fn cancelled_copy_leaves_nothing_behind() {
    let t = tempdir().unwrap();
    write(&t.path().join("f"), "data");
    fs::create_dir(t.path().join("d")).unwrap();
    let job = Job::default();
    job.cancel();
    assert!(ops::transfer(
        &[t.path().join("f")],
        &t.path().join("d"),
        true,
        Conflict::KeepBoth,
        &job,
        &mut Journal::none()
    )
    .is_err());
    assert!(t.path().join("f").exists());
    assert_eq!(fs::read_dir(t.path().join("d")).unwrap().count(), 0);
}

#[test]
fn delete_does_not_follow_links_and_names_are_validated() {
    let t = tempdir().unwrap();
    write(&t.path().join("keep/f"), "1");
    fs::create_dir(t.path().join("gone")).unwrap();
    std::os::unix::fs::symlink(t.path().join("keep"), t.path().join("gone/link")).unwrap();
    ops::delete(&[t.path().join("gone")], &Job::default()).unwrap();
    assert!(t.path().join("keep/f").exists());
    assert!(ops::create(t.path(), "../x", false).is_err());
    assert!(ops::create(t.path(), "keep", true).is_err());
    write(&t.path().join("other"), "2");
    assert!(ops::rename(&t.path().join("other"), "keep").is_err());
}

#[test]
fn zip_round_trip_never_overwrites() {
    let t = tempdir().unwrap();
    let dir = t.path().join("docs");
    write(&dir.join("sub/a.txt"), "hello");
    let job = Job::default();
    // Output inside the folder being compressed must not include itself.
    let zip = archive::compress(
        std::slice::from_ref(&dir),
        &dir.join("docs.zip"),
        &job,
        &mut Journal::none(),
    )
    .unwrap();
    assert_eq!(archive::entries(&zip).unwrap().len(), 3);
    let out = archive::extract(&zip, t.path(), &job, &mut Journal::none()).unwrap();
    assert_eq!(out, t.path().join("docs (1)"));
    assert_eq!(read(&out.join("docs/sub/a.txt")), "hello");
}

#[test]
fn zip_slip_is_rejected_before_writing() {
    let t = tempdir().unwrap();
    let path = t.path().join("evil.zip");
    let mut z = zip::ZipWriter::new(fs::File::create(&path).unwrap());
    z.start_file("../escaped", zip::write::SimpleFileOptions::default())
        .unwrap();
    z.write_all(b"x").unwrap();
    z.finish().unwrap();
    fs::create_dir(t.path().join("out")).unwrap();
    assert!(archive::extract(
        &path,
        &t.path().join("out"),
        &Job::default(),
        &mut Journal::none()
    )
    .is_err());
    assert!(!t.path().join("escaped").exists());
    assert_eq!(fs::read_dir(t.path().join("out")).unwrap().count(), 0);
}

#[test]
fn batch_rename_swaps_and_is_all_or_nothing() {
    let t = tempdir().unwrap();
    let p = |n: &str| t.path().join(n);
    for n in ["a", "b", "c", "taken"] {
        write(&p(n), n);
    }
    let pair = |from: &str, to: &str| (p(from), to.to_string());
    ops::rename_many(&[pair("a", "b"), pair("b", "a")]).unwrap();
    assert_eq!((read(&p("a")), read(&p("b"))), ("b".into(), "a".into()));

    // A clash on the second item must undo the first.
    assert!(ops::rename_many(&[pair("a", "new"), pair("c", "taken")]).is_err());
    assert!(ops::rename_many(&[pair("a", "x"), pair("c", "X")]).is_err());
    assert!(ops::rename_many(&[pair("a", "../x")]).is_err());
    assert_eq!(read(&p("a")), "b");
    assert_eq!(read(&p("c")), "c");
    assert_eq!(read(&p("taken")), "taken");
    assert_eq!(fs::read_dir(t.path()).unwrap().count(), 4);
}

fn partials(dir: &Path) -> usize {
    fs::read_dir(dir)
        .unwrap()
        .filter(|e| {
            e.as_ref()
                .unwrap()
                .file_name()
                .to_string_lossy()
                .starts_with(".refrakt-part")
        })
        .count()
}

/// Builds the state a killed process would leave behind: a pair is "about to
/// write", a single path is "finished".
fn journal_with(path: &Path, records: &[&[&Path]]) {
    let mut bytes = Vec::new();
    for record in records {
        bytes.extend_from_slice(if record.len() == 2 { b"T\0" } else { b"D\0" });
        for field in *record {
            bytes.extend_from_slice(field.as_os_str().as_encoded_bytes());
            bytes.push(0);
        }
    }
    // A record cut off half way must be ignored.
    bytes.extend_from_slice(b"T\0half");
    fs::write(path, bytes).unwrap();
}

#[test]
fn resume_does_not_duplicate_and_removes_only_its_own_partials() {
    let t = tempdir().unwrap();
    let (src, dst, record) = (t.path().join("s"), t.path().join("d"), t.path().join("j"));
    write(&src.join("done"), "1");
    write(&src.join("renamed"), "22");
    write(&src.join("todo"), "333");
    write(&dst.join("s/done"), "1");
    write(&dst.join("s/renamed"), "22"); // in place, but not yet marked done
    write(&dst.join("s/.refrakt-part-7-file"), "half");
    write(&dst.join("s/.refrakt-part-8-file"), "another operation");
    journal_with(
        &record,
        &[
            &[&src, &dst.join("s")],
            &[&src.join("done"), &dst.join("s/done")],
            &[&src.join("done")],
            &[&src.join("renamed"), &dst.join("s/renamed")],
        ],
    );
    let mut journal = Journal::open(&record, "7").unwrap();
    ops::transfer(
        std::slice::from_ref(&src),
        &dst,
        false,
        Conflict::KeepBoth,
        &Job::default(),
        &mut journal,
    )
    .unwrap();
    assert_eq!(fs::read_dir(&dst).unwrap().count(), 1, "no 's (1)'");
    assert_eq!(read(&dst.join("s/todo")), "333");
    assert!(!dst.join("s/renamed (1)").exists());
    assert!(!dst.join("s/.refrakt-part-7-file").exists());
    assert!(dst.join("s/.refrakt-part-8-file").exists());
}

#[test]
fn resume_never_overwrites_a_changed_target_or_loses_a_moved_source() {
    let t = tempdir().unwrap();
    let (src, dst, record) = (t.path().join("f"), t.path().join("d"), t.path().join("j"));
    write(&src, "mine");
    write(&dst.join("f"), "edit"); // same size, different contents
    journal_with(&record, &[&[&src, &dst.join("f")]]);
    for _ in 0..2 {
        // The second run finds the move already finished.
        let mut journal = Journal::open(&record, "1").unwrap();
        ops::transfer(
            std::slice::from_ref(&src),
            &dst,
            true,
            Conflict::KeepBoth,
            &Job::default(),
            &mut journal,
        )
        .unwrap();
        assert_eq!(read(&dst.join("f")), "edit");
        assert_eq!(read(&dst.join("f (1)")), "mine");
        assert!(!src.exists());
        assert_eq!(fs::read_dir(&dst).unwrap().count(), 2);
    }
}

#[test]
fn pause_holds_work_until_resumed_and_cancel_wakes_it() {
    use std::sync::Arc;
    use std::time::Duration;
    for cancel in [false, true] {
        let t = tempdir().unwrap();
        write(&t.path().join("f"), "data");
        fs::create_dir(t.path().join("d")).unwrap();
        let job = Arc::new(Job::default());
        job.set_paused(true);
        let (worker_job, root) = (job.clone(), t.path().to_path_buf());
        let worker = std::thread::spawn(move || {
            ops::transfer(
                &[root.join("f")],
                &root.join("d"),
                true,
                Conflict::KeepBoth,
                &worker_job,
                &mut Journal::none(),
            )
        });
        std::thread::sleep(Duration::from_millis(200));
        assert!(!worker.is_finished());
        if cancel {
            job.cancel();
        } else {
            job.set_paused(false);
        }
        assert_eq!(worker.join().unwrap().is_err(), cancel);
        assert_eq!(t.path().join("f").exists(), cancel);
        assert_eq!(partials(&t.path().join("d")), 0);
    }
}

#[test]
fn rerunning_extract_and_compress_creates_no_duplicates() {
    let t = tempdir().unwrap();
    write(&t.path().join("in/a"), "a");
    write(&t.path().join("in/b"), "bb");
    let (out, record) = (t.path().join("x.zip"), t.path().join("j1"));
    let sources = [t.path().join("in")];
    for _ in 0..2 {
        let mut journal = Journal::open(&record, "3").unwrap();
        assert_eq!(
            archive::compress(&sources, &out, &Job::default(), &mut journal).unwrap(),
            out
        );
    }
    let record = t.path().join("j2");
    for _ in 0..2 {
        let mut journal = Journal::open(&record, "4").unwrap();
        let root = archive::extract(&out, t.path(), &Job::default(), &mut journal).unwrap();
        assert_eq!(root, t.path().join("x"));
        assert_eq!(fs::read_dir(root.join("in")).unwrap().count(), 2);
    }
}

#[test]
fn retry_recopies_what_was_deleted_and_trusts_no_stranger() {
    let t = tempdir().unwrap();
    let (src, dst, record) = (t.path().join("s"), t.path().join("d"), t.path().join("j"));
    write(&src.join("a"), "a");
    fs::create_dir(&dst).unwrap();
    for _ in 0..2 {
        let mut journal = Journal::open(&record, "5").unwrap();
        ops::transfer(
            std::slice::from_ref(&src),
            &dst,
            false,
            Conflict::KeepBoth,
            &Job::default(),
            &mut journal,
        )
        .unwrap();
        assert_eq!(read(&dst.join("s/a")), "a");
        fs::remove_dir_all(dst.join("s")).unwrap();
    }
    // A compress that never finished must not accept a file that appeared since.
    let (out, record) = (t.path().join("x.zip"), t.path().join("j2"));
    journal_with(&record, &[&[&out, &out]]);
    write(&out, "not a zip");
    let mut journal = Journal::open(&record, "6").unwrap();
    let made = archive::compress(
        std::slice::from_ref(&src),
        &out,
        &Job::default(),
        &mut journal,
    )
    .unwrap();
    assert_eq!(made, t.path().join("x (1).zip"));
    assert_eq!(read(&out), "not a zip");
}

#[test]
fn cancel_of_extract_keeps_files_it_did_not_make() {
    let t = tempdir().unwrap();
    let (src, zip, out) = (
        t.path().join("s"),
        t.path().join("a.zip"),
        t.path().join("o"),
    );
    write(&src.join("big"), &"x".repeat(4_000_000));
    fs::create_dir(&out).unwrap();
    archive::compress(
        std::slice::from_ref(&src),
        &zip,
        &Job::default(),
        &mut Journal::none(),
    )
    .unwrap();
    for stop in [true, false] {
        let job = Job::default();
        job.set_paused(true);
        std::thread::scope(|scope| {
            let run = scope.spawn(|| archive::extract(&zip, &out, &job, &mut Journal::none()));
            std::thread::sleep(std::time::Duration::from_millis(200));
            let root = out.join(if stop { "a" } else { "a (1)" });
            write(&root.join("mine"), "mine");
            if stop {
                job.stop()
            } else {
                job.cancel()
            }
            assert!(run.join().unwrap().is_err());
            assert_eq!(read(&root.join("mine")), "mine");
        });
    }
}

#[test]
fn a_file_appearing_during_a_pause_is_not_replaced() {
    let t = tempdir().unwrap();
    let (src, dst) = (t.path().join("f"), t.path().join("d"));
    write(&src, &"x".repeat(4_000_000));
    fs::create_dir(&dst).unwrap();
    let job = Job::default();
    job.set_paused(true);
    std::thread::scope(|scope| {
        let run = scope.spawn(|| {
            ops::transfer(
                std::slice::from_ref(&src),
                &dst,
                false,
                Conflict::KeepBoth,
                &job,
                &mut Journal::none(),
            )
        });
        std::thread::sleep(std::time::Duration::from_millis(200));
        // Whether the pause landed before or after the name was chosen.
        write(&dst.join("f"), "mine");
        job.set_paused(false);
        run.join().unwrap().unwrap();
    });
    assert_eq!(read(&dst.join("f")), "mine");
    assert_eq!(read(&dst.join("f (1)")).len(), 4_000_000);
}

#[test]
fn resume_trusts_only_what_it_can_prove() {
    let t = tempdir().unwrap();
    let (src, dst, record) = (
        t.path().join("gone"),
        t.path().join("d"),
        t.path().join("j"),
    );
    fs::create_dir_all(dst.join("gone")).unwrap();
    // A half-copied folder whose source vanished is a failure, not a success.
    journal_with(&record, &[&[&src, &dst.join("gone")]]);
    let mut journal = Journal::open(&record, "7").unwrap();
    assert!(ops::transfer(
        std::slice::from_ref(&src),
        &dst,
        true,
        Conflict::KeepBoth,
        &Job::default(),
        &mut journal
    )
    .is_err());

    // A finished copy that was edited is left alone, even with Replace.
    let (src, record) = (t.path().join("f"), t.path().join("j2"));
    write(&src, "old");
    for _ in 0..2 {
        let mut journal = Journal::open(&record, "8").unwrap();
        ops::transfer(
            std::slice::from_ref(&src),
            &dst,
            false,
            Conflict::Overwrite,
            &Job::default(),
            &mut journal,
        )
        .unwrap();
        assert!(read(&dst.join("f")) == "old" || read(&dst.join("f")) == "edited");
        write(&dst.join("f"), "edited");
    }
    assert_eq!(read(&dst.join("f")), "edited");
}

#[test]
fn replace_does_not_cover_a_file_that_appeared_later() {
    let t = tempdir().unwrap();
    let (src, dst) = (t.path().join("f"), t.path().join("d"));
    write(&src, &"x".repeat(4_000_000));
    fs::create_dir(&dst).unwrap();
    let job = Job::default();
    job.set_paused(false);
    // A resumed copy whose name was free when chosen.
    let record = t.path().join("j");
    journal_with(&record, &[&[&src, &dst.join("f")]]);
    write(&dst.join("f"), "mine");
    let mut journal = Journal::open(&record, "9").unwrap();
    ops::transfer(
        std::slice::from_ref(&src),
        &dst,
        false,
        Conflict::Overwrite,
        &job,
        &mut journal,
    )
    .unwrap();
    assert_eq!(read(&dst.join("f")), "mine");
    assert_eq!(read(&dst.join("f (1)")).len(), 4_000_000);
}

#[test]
fn unusual_names_round_trip_and_can_be_renamed() {
    use std::os::unix::ffi::OsStrExt;
    for raw in [
        &b"plain \xc3\xa9"[..],
        b"bad\xff\xfe.txt",
        "\u{10ff90}".as_bytes(),
    ] {
        let name = std::ffi::OsStr::from_bytes(raw);
        assert_eq!(names::decode(&names::encode(name)), name);
    }
    let t = tempdir().unwrap();
    let odd = std::ffi::OsStr::from_bytes(b"bad\xff.txt");
    write(&t.path().join(odd), "x");
    let listed = list::list(t.path(), SortKey::Name, true, false).unwrap();
    assert_eq!(names::path(&listed[0].path), t.path().join(odd));
    ops::rename(&names::path(&listed[0].path), "good.txt").unwrap();
    assert_eq!(read(&t.path().join("good.txt")), "x");
}

#[test]
fn search_is_breadth_first_and_honours_exclusions() {
    let t = tempdir().unwrap();
    for f in [
        "a/b/hit3",
        "hit1",
        "a/hit2",
        "Android/data/hit",
        ".h/hit",
        ".RefraktTrash/1-0/hit",
    ] {
        write(&t.path().join(f), "x");
    }
    let exclude = list::Exclude {
        hidden: true,
        rules: vec!["android/DATA".into()],
    };
    let job = Job::default();
    assert!(!list::search(t.path(), "HIT", &exclude, 10, &job).unwrap());
    let names: Vec<_> = job.take_found().into_iter().map(|e| e.name).collect();
    assert_eq!(names, ["hit1", "hit2", "hit3"]);
    assert!(list::search(t.path(), "hit", &exclude, 2, &job).unwrap());
}

#[test]
fn extraction_limits_refuse_before_writing() {
    let t = tempdir().unwrap();
    let (src, zip, out) = (
        t.path().join("s"),
        t.path().join("a.zip"),
        t.path().join("o"),
    );
    write(&src.join("big"), &"x".repeat(1_000_000));
    fs::create_dir(&out).unwrap();
    archive::compress(
        std::slice::from_ref(&src),
        &zip,
        &Job::default(),
        &mut Journal::none(),
    )
    .unwrap();
    let tight = [
        archive::Limits {
            entries: 1,
            ..Default::default()
        },
        archive::Limits {
            bytes: 10,
            ..Default::default()
        },
        archive::Limits {
            ratio: 5,
            ratio_from: 10,
            ..Default::default()
        },
        archive::Limits {
            reserve: u64::MAX,
            ..Default::default()
        },
    ];
    for limits in tight {
        let result =
            archive::extract_within(&zip, &out, &Job::default(), &mut Journal::none(), &limits);
        assert!(result.is_err());
        assert_eq!(fs::read_dir(&out).unwrap().count(), 0);
    }
    write(&zip, "PK nonsense");
    assert!(archive::extract(&zip, &out, &Job::default(), &mut Journal::none()).is_err());
}

#[test]
fn trash_restores_without_overwriting_and_cleans_up_by_age() {
    let t = tempdir().unwrap();
    let root = t.path().join("vol");
    let file = root.join("d/f");
    write(&file, "old");
    trash::trash(&root, &file, 1000, 0).unwrap();
    assert!(!file.exists());
    let item = trash::list(&root).remove(0);
    assert_eq!((item.original.clone(), item.size), (file.clone(), 3));

    write(&file, "new");
    let back = trash::restore(&root, &item.id).unwrap();
    assert_eq!((read(&file), read(&back)), ("new".into(), "old".into()));
    assert!(trash::list(&root).is_empty());

    // Kept for ever, then with an expiry.
    trash::trash(&root, &root.join("d"), 2000, 0).unwrap();
    assert_eq!(trash::cleanup(&root, i64::MAX), 0);
    write(&file, "x");
    trash::trash(&root, &file, 2000, 100).unwrap();
    assert_eq!(trash::cleanup(&root, 2100), 0);
    assert_eq!(trash::cleanup(&root, 2101), 1);
    assert_eq!(trash::list(&root).len(), 1);
}

#[test]
fn trash_refuses_what_it_cannot_undo() {
    let t = tempdir().unwrap();
    let root = t.path().join("vol");
    write(&root.join("f"), "x");
    write(&t.path().join("outside"), "x");
    std::os::unix::fs::symlink(t.path(), root.join("link")).unwrap();
    for bad in [
        root.clone(),
        t.path().join("outside"),
        root.join("link/outside"),
        root.join("../outside"),
    ] {
        assert!(
            trash::trash(&root, &bad, 1, 0).is_err(),
            "{}",
            bad.display()
        );
    }
    trash::trash(&root, &root.join("f"), 1, 0).unwrap();
    assert!(trash::trash(&root, &root.join(".RefraktTrash"), 2, 0).is_err());
    assert!(trash::purge(&root, "..").is_err());
    // A tampered record cannot send a restore outside the volume.
    let id = trash::list(&root).remove(0).id;
    fs::write(
        root.join(".RefraktTrash").join(&id).join("info"),
        b"1\0../escaped\x001\x000\0",
    )
    .unwrap();
    assert!(trash::restore(&root, &id).is_err());
    assert_eq!(read(&t.path().join("outside")), "x");
}

#[test]
fn journal_rejects_damaged_records() {
    use std::ffi::OsStr;
    let t = tempdir().unwrap();
    let record = t.path().join("j");
    let (one, two) = (OsStr::new("one"), OsStr::new("two"));
    {
        let mut journal = Journal::open(&record, "1").unwrap();
        journal.starting(one, Path::new("/a/one")).unwrap();
        journal.starting(two, Path::new("/a/two")).unwrap();
    }
    let whole = fs::read(&record).unwrap();
    // A power cut can leave zeros, or lose the end of a record.
    let mut zeroed = whole.clone();
    let from = zeroed.len() - 14;
    zeroed[from..].fill(0);
    let mut flipped = whole.clone();
    let at = flipped.windows(6).rposition(|w| w == b"/a/two").unwrap();
    flipped[at + 1] = b'b';
    for damaged in [zeroed, flipped, whole[..whole.len() - 3].to_vec()] {
        fs::write(&record, damaged).unwrap();
        let journal = Journal::open(&record, "1").unwrap();
        assert_eq!(journal.target(one), Some("/a/one".into()));
        assert_eq!(journal.target(two), None);
    }
    // Records written before checksums still count.
    fs::write(&record, b"T\0one\0/old\0D\0one\0").unwrap();
    let journal = Journal::open(&record, "1").unwrap();
    assert_eq!(journal.target(one), Some("/old".into()));
    assert!(journal.is_done(one));
}

#[test]
fn compare_then_sync_copies_safely() {
    use compare::{Expected, Kind};
    let t = tempdir().unwrap();
    let (a, b) = (t.path().join("vol/a"), t.path().join("vol/b"));
    for (file, text) in [
        ("same", "s"),
        ("new/deep", "n"),
        ("changed", "longer"),
        ("late", "x"),
    ] {
        write(&a.join(file), text);
    }
    fs::create_dir_all(a.join("empty")).unwrap();
    write(&b.join("changed"), "old");
    write(&b.join("extra"), "e");
    fs::create_dir_all(&b).unwrap();
    fs::copy(a.join("same"), b.join("same")).unwrap();
    let job = Job::default();
    let found = compare::compare(&a, &b, true, &job).unwrap();
    assert_eq!(found.same, 1);
    let list: Vec<_> = found
        .differences
        .iter()
        .map(|d| (d.relative.to_str().unwrap(), d.kind == Kind::OnlyRight))
        .collect();
    assert_eq!(
        list,
        [
            ("changed", false),
            ("empty", false),
            ("extra", true),
            ("late", false),
            ("new/deep", false)
        ]
    );
    assert!(compare::compare(&a, &a.join("new"), false, &job).is_err());

    let old = found.differences[0].right.unwrap();
    let items = [
        (
            Expected::File {
                size: old.size,
                modified_ms: old.modified_ms,
            },
            "changed".into(),
        ),
        (Expected::Folder, "empty".into()),
        (Expected::Missing, "late".into()),
        (Expected::Missing, "new/deep".into()),
    ];
    // Something appears after the preview: it must survive.
    write(&b.join("late"), "mine");
    let volume = t.path().join("vol");
    let bin = compare::Trash {
        volume: &volume,
        now_ms: 1,
        keep_ms: 0,
    };
    let record = t.path().join("j");
    for _ in 0..2 {
        let mut journal = Journal::open(&record, "3").unwrap();
        let skipped = compare::sync(&a, &b, &items, &bin, &job, &mut journal).unwrap();
        assert_eq!(skipped, 1);
    }
    assert_eq!(read(&b.join("changed")), "longer");
    assert_eq!(read(&b.join("new/deep")), "n");
    assert_eq!(read(&b.join("late")), "mine");
    assert_eq!(read(&b.join("extra")), "e");
    assert!(b.join("empty").is_dir());
    let binned = trash::list(&volume);
    assert_eq!(binned.len(), 1);
    assert_eq!(binned[0].original, b.join("changed"));

    // With nowhere to keep the old file, it is not replaced.
    write(&b.join("changed"), "keep me");
    let now = compare::compare(&a, &b, true, &job).unwrap();
    let old = now
        .differences
        .iter()
        .find(|d| d.relative == Path::new("changed"))
        .unwrap()
        .right
        .unwrap();
    let items = [(
        Expected::File {
            size: old.size,
            modified_ms: old.modified_ms,
        },
        "changed".into(),
    )];
    let elsewhere = t.path().join("vol/a");
    let bin = compare::Trash {
        volume: &elsewhere,
        now_ms: 1,
        keep_ms: 0,
    };
    assert_eq!(
        compare::sync(&a, &b, &items, &bin, &job, &mut Journal::none()).unwrap(),
        1
    );
    assert_eq!(read(&b.join("changed")), "keep me");
    assert!(compare::parse_item("-1:0:../x").is_err());
}

#[test]
fn a_vanished_item_does_not_stop_the_sync() {
    use compare::Expected;
    let t = tempdir().unwrap();
    let (a, b) = (t.path().join("vol/a"), t.path().join("vol/b"));
    write(&a.join("kept"), "k");
    // A file now stands where a folder would have to be made.
    write(&a.join("folder/inside"), "i");
    write(&b.join("folder"), "in the way");
    let items = [
        (Expected::Missing, "gone".into()),
        (Expected::Missing, "folder/inside".into()),
        (Expected::Missing, "kept".into()),
    ];
    let volume = t.path().join("vol");
    let bin = compare::Trash {
        volume: &volume,
        now_ms: 1,
        keep_ms: 0,
    };
    let mut journal = Journal::open(&t.path().join("j"), "4").unwrap();
    let skipped = compare::sync(&a, &b, &items, &bin, &Job::default(), &mut journal).unwrap();
    assert_eq!(skipped, 2);
    assert_eq!(read(&b.join("kept")), "k");
    assert_eq!(read(&b.join("folder")), "in the way");
}
