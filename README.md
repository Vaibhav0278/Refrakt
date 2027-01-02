# Refrakt

An Android file manager with a Kotlin + Jetpack Compose UI and a Rust file engine.
Its feature set is inspired by [Prism File Explorer](https://github.com/Raival-e/Prism-File-Explorer);
the code is written from scratch (Prism is GPLv3 and none of it is used here).

## Features
- Tabs, breadcrumbs, list, grid and branching tree views, a terminal, image thumbnails, bookmarks
- Sorting (name, size, date, type), hidden files toggle
- Copy, move, delete, rename, create, with progress, cancel and conflict choices
- Recursive search, largest-files finder, storage usage
- ZIP browse, extract and create
- Properties with folder size and SHA-256
- Copy, move, delete and zip run in a queue with a progress notification, pause and resume;
  interrupted work can be resumed or discarded
- Previews for images, video, PDF, text and APK files; split view
- Image gallery: swipe, pinch and double-tap zoom, EXIF details, slideshow
- PDF viewer: page thumbnails, bookmarks and table of contents, search, text selection
- Text editor (files up to 1 MB): line numbers, syntax colours, find and replace, encodings
- Split view: panes on a scrolling strip, side by side or top and bottom in a chosen ratio (Settings);
  separate sorting, drag and drop to copy or move, folder comparison with a preview before
  copying missing or changed files (nothing is deleted; replaced files go to Trash)
- Open with and share
- Batch rename (numbering, find and replace, prefix and suffix)
- Settings: theme, icon size, folder color wheel, vibration

## Not included (yet)
Built-in audio and video players (files open in other apps) and an app/APK
manager. Android 15+ allows about six hours a day of
background work of this kind; after that, operations wait to be resumed.

## Build

**On GitHub:** push this folder to a repository. The *Build APK* workflow runs the
Rust tests and uploads `refrakt-debug-apk` as an artifact.

**Locally:** install JDK 17, the Android SDK (platform 35, NDK 27.2.12479018) and Rust, then:

    rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
    cargo install cargo-ndk
    ./gradlew assembleDebug

Set `ANDROID_HOME` or `sdk.dir` in `local.properties`.

## Layout
    rust/src/{list,ops,archive,job}.rs   engine (plain Rust, tested in rust/tests)
    rust/src/jni_api.rs                  JNI boundary
    app/src/main/java/dev/facet/files/   core/ (bridge), ViewModel, ui/

## Storage providers

The UI reaches files through `StorageProvider` (`app/src/main/java/dev/facet/files/storage`).
A location is a string that only its provider interprets.

| Storage | Today | Planned |
| --- | --- | --- |
| Internal shared storage | `LocalStorage` (all-files access) | unchanged |
| SD cards | `LocalStorage`, by path | SAF where paths are not enough |
| USB drives | `LocalStorage`, only if Android mounts a path | SAF |
| User-picked folders | not supported | SAF with persisted permissions |

A SAF provider also needs: registration in `Storage`, a folder picker, and support in the
operation queue, whose Rust engine currently works on paths only.

## Trash, search and limits

- **Trash** is `<volume>/.RefraktTrash`. Moving there is a rename on the same volume; if that is
  not possible the item stays where it is. Items are removed after 30 days by default.
- **Search** streams breadth-first results; type filters and sorting apply without restarting.
- **Extraction** refuses more than 100,000 entries or 64 GB, more than 200x expansion above 1 GB,
  and anything that would leave under 100 MB free.
- **Names** that are not UTF-8 are listed and can be renamed, copied and deleted. Rename them
  before editing or sharing.
- **Live updates** use `FileObserver`, which does not see every change (for example over USB/MTP),
  so Refresh and reload on return remain.

## Terminal

Runs Android's own shell and commands, offline; no packages can be installed. Scripts on
shared storage run with `sh script.sh`. Shells keep running while you browse, and "Terminal"
brings them back. Android may end the app in the background, which ends its shells and any
command running in them; they are not restored. The terminal view and pseudo-terminal are
[Termux's libraries](https://github.com/termux/termux-app), under Apache 2.0.
