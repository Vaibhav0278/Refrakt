package dev.facet.files.storage

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.FileObserver
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import androidx.core.content.FileProvider
import dev.facet.files.core.Durable
import dev.facet.files.core.Entry
import dev.facet.files.core.Native
import dev.facet.files.core.SortKey
import dev.facet.files.core.decodeEntries
import dev.facet.files.core.hasUnusualBytes
import dev.facet.files.core.withJob
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext

/**
 * Shared storage and mounted volumes reached by path, with the all-files
 * permission (the storage permission before Android 11). Rust does the work.
 */
object LocalStorage : StorageProvider {
    /** Same as `trash::DIR` in Rust. */
    private const val TRASH_DIR = ".RefraktTrash"

    override fun handles(location: String) = location.startsWith("/")

    override fun roots(context: Context): List<StorageRoot> {
        val primary = Environment.getExternalStorageDirectory().absolutePath
        val manager = context.getSystemService(StorageManager::class.java)
        // Each mounted volume gives us a folder of our own; its root is above "Android".
        val others = context.getExternalFilesDirs(null).filterNotNull().mapNotNull { own ->
            val root = own.absolutePath.substringBefore("/Android/")
            if (root == primary) return@mapNotNull null
            val label = manager.getStorageVolume(own)?.getDescription(context) ?: "SD card / USB"
            StorageRoot("$label (${File(root).name})", root, removable = true)
        }
        return listOf(StorageRoot("Internal storage", primary, removable = false)) + others
    }

    override fun capabilities(location: String) = setOf(Capability.WRITE, Capability.OPERATIONS, Capability.TRASH)

    override fun name(location: String): String = File(location).name
    override fun parent(location: String): String? = File(location).parent
    override fun child(folder: String, name: String): String = File(folder, name).path

    override fun space(location: String): Space {
        val file = File(location)
        return Space(file.totalSpace, file.usableSpace)
    }

    /** Android 11+ keeps every app out of other apps' folders under these two. */
    override fun isRestricted(context: Context, location: String): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && roots(context).any { root ->
            listOf("${root.location}/Android/data", "${root.location}/Android/obb")
                .any { location == it || location.startsWith("$it/") }
        }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    override suspend fun list(folder: String, sort: SortKey, ascending: Boolean, hidden: Boolean) =
        io { decodeEntries(Native.list(folder, sort.ordinal, ascending, hidden)) }

    override suspend fun count(folder: String, hidden: Boolean) = io {
        // java.io cannot name some folders; those are listed in full instead.
        if (folder.hasUnusualBytes()) {
            decodeEntries(Native.list(folder, SortKey.NAME.ordinal, true, hidden)).size
        } else {
            val names = File(folder).list() ?: throw IOException("Cannot read this folder")
            names.count { hidden || !it.startsWith(".") }
        }
    }

    /** java.io cannot name these, so look in the parent's listing. */
    private fun listed(location: String): Entry? {
        val parent = parent(location) ?: return null
        // A folder that has since gone holds nothing.
        val entries = runCatching { decodeEntries(Native.list(parent, SortKey.NAME.ordinal, true, true)) }
        return entries.getOrNull()?.firstOrNull { it.path == location }
    }

    override suspend fun exists(location: String) = io {
        if (location.hasUnusualBytes()) listed(location) != null else File(location).exists()
    }

    override suspend fun isFolder(location: String) = io {
        if (location.hasUnusualBytes()) listed(location)?.isDir == true else File(location).isDirectory
    }

    override fun search(
        root: String, query: String, hidden: Boolean, excluded: List<String>, limit: Int,
    ): Flow<SearchBatch> = channelFlow {
        val job = Native.jobNew()
        var worker: Deferred<Boolean>? = null
        try {
            val search = async(Dispatchers.IO) {
                Native.search(root, query, hidden, excluded.toTypedArray(), limit, job)
            }
            worker = search
            while (!search.isCompleted) {
                delay(150)
                val found = decodeEntries(Native.searchTake(job))
                if (found.isNotEmpty()) send(SearchBatch(found))
            }
            val truncated = search.await()
            send(SearchBatch(decodeEntries(Native.searchTake(job)), truncated))
        } finally {
            Native.jobCancel(job)
            // The job must outlive the native call that uses it.
            withContext(NonCancellable) { worker?.join() }
            Native.jobFree(job)
        }
    }

    override fun watch(folder: String, onChange: () -> Unit): Closeable? {
        if (folder.hasUnusualBytes()) return null
        val events = FileObserver.CREATE or FileObserver.DELETE or FileObserver.MOVED_FROM or
            FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE or FileObserver.DELETE_SELF or FileObserver.MOVE_SELF
        @Suppress("DEPRECATION")
        val observer = object : FileObserver(folder, events) {
            override fun onEvent(event: Int, path: String?) = onChange()
        }
        observer.startWatching()
        return Closeable { observer.stopWatching() }
    }

    private fun volumeOf(context: Context, location: String): String? =
        roots(context).map { it.location }.filter { location.startsWith("$it/") }.maxByOrNull { it.length }

    override fun canTrash(context: Context, location: String) =
        volumeOf(context, location) != null &&
            location.split('/').none { it.equals(TRASH_DIR, ignoreCase = true) }

    override suspend fun moveToTrash(context: Context, location: String, keepMillis: Long) = io {
        val root = requireNotNull(volumeOf(context, location)) { "There is no trash on this storage" }
        Native.trash(root, location, System.currentTimeMillis(), keepMillis)
    }

    override suspend fun trashed(context: Context) = io {
        roots(context).flatMap { volume ->
            decodeEntries(Native.trashList(volume.location)).map {
                TrashedItem(volume.location, it.path, it.name, it.isDir, it.size, it.modified)
            }
        }
    }

    override suspend fun restore(item: TrashedItem) = io { Native.trashRestore(item.root, item.id) }
    override suspend fun deleteForever(item: TrashedItem) = io { Native.trashDelete(item.root, item.id) }

    override suspend fun cleanTrash(context: Context) = io {
        roots(context).forEach { Native.trashCleanup(it.location, System.currentTimeMillis()) }
    }

    override suspend fun largestFiles(root: String, limit: Int): List<Entry> =
        decodeEntries(withJob { Native.largestFiles(root, limit, it) })

    override suspend fun stats(location: String) = withJob { Native.stats(location, it) }
    override suspend fun sha256(location: String) = withJob { Native.sha256(location, it) }
    override suspend fun archiveEntries(location: String) = io { decodeEntries(Native.zipEntries(location)) }

    override suspend fun create(folder: String, name: String, isDir: Boolean) =
        io { Native.create(folder, name, isDir) }

    override suspend fun rename(location: String, newName: String) = io { Native.rename(location, newName) }

    override suspend fun renameMany(changes: List<Pair<String, String>>) = io {
        Native.renameMany(
            changes.map { it.first }.toTypedArray(),
            changes.map { it.second }.toTypedArray(),
        )
    }

    override suspend fun read(location: String, limit: Int) = io {
        openInput(location).use { input ->
            val out = ByteArrayOutputStream()
            val chunk = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(chunk)
                if (count < 0) break
                require(out.size() + count <= limit) { "Too large for the built-in editor" }
                out.write(chunk, 0, count)
            }
            out.toByteArray()
        }
    }

    override suspend fun write(location: String, bytes: ByteArray) = io {
        require(!location.hasUnusualBytes()) { "Rename this file before editing it" }
        val target = File(location)
        val staging = File.createTempFile(".facet-", ".tmp", target.parentFile)
        try {
            Durable.replace(target, staging, bytes)
        } finally {
            staging.delete()
        }
    }

    override fun openInput(location: String): InputStream =
        ParcelFileDescriptor.AutoCloseInputStream(openDescriptor(location))

    override fun openDescriptor(location: String): ParcelFileDescriptor =
        if (location.hasUnusualBytes()) ParcelFileDescriptor.adoptFd(Native.openRead(location))
        else ParcelFileDescriptor.open(File(location), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun contentUri(context: Context, location: String): Uri {
        require(!location.hasUnusualBytes()) { "Rename this file before opening it elsewhere" }
        return FileProvider.getUriForFile(context, "${context.packageName}.files", File(location))
    }

    override fun localFile(location: String) = if (location.hasUnusualBytes()) null else File(location)
}
