package dev.facet.files.storage

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import androidx.core.content.FileProvider
import dev.facet.files.core.Entry
import dev.facet.files.core.Native
import dev.facet.files.core.SortKey
import dev.facet.files.core.decodeEntries
import dev.facet.files.core.withJob
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Shared storage and mounted volumes reached by path, with the all-files
 * permission (the storage permission before Android 11). Rust does the work.
 */
object LocalStorage : StorageProvider {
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

    override fun capabilities(location: String) = setOf(Capability.WRITE, Capability.OPERATIONS)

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

    override suspend fun exists(location: String) = io { File(location).exists() }
    override suspend fun isFolder(location: String) = io { File(location).isDirectory }

    override suspend fun search(root: String, query: String, hidden: Boolean, limit: Int): List<Entry> =
        decodeEntries(withJob { Native.search(root, query, hidden, limit, it) })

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
        val file = File(location)
        require(file.length() <= limit) { "Too large for the built-in editor" }
        file.readBytes()
    }

    override suspend fun write(location: String, bytes: ByteArray) = io {
        val target = File(location)
        val staging = File.createTempFile(".facet-", ".tmp", target.parentFile)
        try {
            staging.writeBytes(bytes)
            check(staging.renameTo(target)) { "Could not replace the file" }
        } finally {
            staging.delete()
        }
    }

    override fun openInput(location: String): InputStream = File(location).inputStream()

    override fun openDescriptor(location: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(File(location), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun contentUri(context: Context, location: String): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.files", File(location))

    override fun localFile(location: String) = File(location)
}
