use std::fs;
use std::io::Write;
use std::path::Path;

use facet_core::archive;
use facet_core::job::Job;
use facet_core::list::{self, SortKey};
use facet_core::ops::{self, Conflict};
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
    assert_eq!(
        list::search(t.path(), "report", false, 10, &job)
            .unwrap()
            .len(),
        1
    );
    assert_eq!(
        list::search(t.path(), "report", true, 10, &job)
            .unwrap()
            .len(),
        2
    );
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
        &job
    )
    .is_err());
    ops::transfer(
        std::slice::from_ref(&dir),
        t.path(),
        false,
        Conflict::Overwrite,
        &job,
    )
    .unwrap();
    assert_eq!(read(&t.path().join("dir (1)/sub/f")), "1");
    ops::transfer(
        std::slice::from_ref(&dir),
        t.path(),
        true,
        Conflict::Overwrite,
        &job,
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
        &job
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
    let zip = archive::compress(std::slice::from_ref(&dir), &dir.join("docs.zip"), &job).unwrap();
    assert_eq!(archive::entries(&zip).unwrap().len(), 3);
    let out = archive::extract(&zip, t.path(), &job).unwrap();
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
    assert!(archive::extract(&path, &t.path().join("out"), &Job::default()).is_err());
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
