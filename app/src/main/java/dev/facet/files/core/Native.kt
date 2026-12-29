package dev.facet.files.core

/** The Rust engine (rust/src/jni_api.rs). Every call blocks: stay off the main thread. */
object Native {
    init {
        System.loadLibrary("facet_core")
    }

    @JvmStatic external fun jobNew(): Long
    @JvmStatic external fun jobCancel(id: Long)
    /** Like [jobCancel], but keeps what was made so far, for resuming. */
    @JvmStatic external fun jobStop(id: Long)
    @JvmStatic external fun jobFree(id: Long)
    @JvmStatic external fun jobPause(id: Long, paused: Boolean)
    /** Deletes the partial files of an operation that will not be resumed. */
    @JvmStatic external fun discardJournal(record: String, tag: String)
    /** [doneBytes, totalBytes, doneItems] */
    @JvmStatic external fun jobProgress(id: Long): LongArray

    @JvmStatic external fun list(dir: String, sort: Int, ascending: Boolean, hidden: Boolean): ByteArray
    /** Blocks while searching; collect matches with [searchTake]. True if it stopped at [limit]. */
    @JvmStatic external fun search(
        root: String, query: String, hidden: Boolean, excluded: Array<String>, limit: Int, job: Long,
    ): Boolean
    @JvmStatic external fun searchTake(job: Long): ByteArray
    /** A file descriptor that the caller owns, for names java.io cannot express. */
    @JvmStatic external fun openRead(path: String): Int

    @JvmStatic external fun trash(root: String, path: String, now: Long, keep: Long)
    /** Entries whose path is the item's id and whose name is its old location. */
    @JvmStatic external fun trashList(root: String): ByteArray
    @JvmStatic external fun trashRestore(root: String, id: String): String
    @JvmStatic external fun trashDelete(root: String, id: String)
    @JvmStatic external fun trashCleanup(root: String, now: Long): Long
    @JvmStatic external fun largestFiles(root: String, limit: Int, job: Long): ByteArray
    /** [bytes, files, folders] */
    @JvmStatic external fun stats(path: String, job: Long): LongArray
    @JvmStatic external fun sha256(path: String, job: Long): String

    @JvmStatic external fun create(parent: String, name: String, isDir: Boolean)
    @JvmStatic external fun rename(path: String, name: String)
    /** Renames all of them or none. */
    @JvmStatic external fun renameMany(paths: Array<String>, names: Array<String>)
    @JvmStatic external fun delete(paths: Array<String>, job: Long)
    // transfer, extract and compress write what they do to [record], so that they
    // can be resumed. [tag] is the operation's unique id.
    /** Returns the number of skipped items. */
    @JvmStatic external fun transfer(
        sources: Array<String>, dest: String, moving: Boolean, conflict: Int, job: Long, record: String, tag: String,
    ): Long

    /** Two entries per difference (left then right), then `same` and `unreadable` as sizes. */
    @JvmStatic external fun compare(left: String, right: String, byContent: Boolean, job: Long): ByteArray
    /** Copies the chosen [items] across; returns how many were left alone. */
    @JvmStatic external fun sync(
        items: Array<String>, from: String, to: String, volume: String, now: Long, keep: Long,
        job: Long, record: String, tag: String,
    ): Long

    @JvmStatic external fun zipEntries(path: String): ByteArray
    @JvmStatic external fun extract(path: String, parent: String, job: Long, record: String, tag: String): String
    @JvmStatic external fun compress(
        sources: Array<String>, output: String, job: Long, record: String, tag: String,
    ): String
}
