//! Facet's file engine. Everything that walks, reads or writes the file tree
//! lives here; `jni_api` is the only part that knows about Android/Java.

pub mod archive;
pub mod compare;
pub mod durable;
pub mod job;
pub mod journal;
pub mod list;
pub mod names;
pub mod ops;
pub mod trash;

mod jni_api;
