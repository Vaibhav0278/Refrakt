package dev.facet.files.core

/** The Rust engine (rust/src/jni_api.rs). Every call blocks: stay off the main thread. */
object Native {
    init {
        System.loadLibrary("facet_core")
    }

    @JvmStatic external fun jobNew(): Long
    @JvmStatic external fun jobCancel(id: Long)
    @JvmStatic external fun jobFree(id: Long)
    /** [doneBytes, totalBytes, doneItems] */
    @JvmStatic external fun jobProgress(id: Long): LongArray

    @JvmStatic external fun list(dir: String, sort: Int, ascending: Boolean, hidden: Boolean): ByteArray
    @JvmStatic external fun search(root: String, query: String, hidden: Boolean, limit: Int, job: Long): ByteArray
    @JvmStatic external fun largestFiles(root: String, limit: Int, job: Long): ByteArray
    /** [bytes, files, folders] */
    @JvmStatic external fun stats(path: String, job: Long): LongArray
    @JvmStatic external fun sha256(path: String, job: Long): String

    @JvmStatic external fun create(parent: String, name: String, isDir: Boolean)
    @JvmStatic external fun rename(path: String, name: String)
    /** Renames all of them or none. */
    @JvmStatic external fun renameMany(paths: Array<String>, names: Array<String>)
    @JvmStatic external fun delete(paths: Array<String>, job: Long)
    /** Returns the number of skipped items. */
    @JvmStatic external fun transfer(sources: Array<String>, dest: String, moving: Boolean, conflict: Int, job: Long): Long

    @JvmStatic external fun zipEntries(path: String): ByteArray
    @JvmStatic external fun extract(path: String, parent: String, job: Long): String
    @JvmStatic external fun compress(sources: Array<String>, output: String, job: Long): String
}
