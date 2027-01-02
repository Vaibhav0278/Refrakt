package dev.facet.files.storage

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import dev.facet.files.core.Entry
import dev.facet.files.core.SortKey
import dev.facet.files.core.shown
import java.io.Closeable
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.flow.Flow

/*
 * A location is an opaque string that only its provider may take apart. For
 * local storage it is an absolute path; a Storage Access Framework provider
 * would use content:// URIs. [Entry.path] holds a location.
 */

/** A top-level place to browse, shown on the home screen. */
data class StorageRoot(val name: String, val location: String, val removable: Boolean)

data class Space(val total: Long, val free: Long)

enum class Capability {
    /** Create, rename and edit. */
    WRITE,
    /** Copy, move, delete, compress and extract through the operation queue. */
    OPERATIONS,
    /** Deleting can be undone. */
    TRASH,
}

/** [root] and [id] are the provider's own; [original] is the location it was deleted from. */
data class TrashedItem(
    val root: String,
    val id: String,
    val original: String,
    val isDir: Boolean,
    val size: Long,
    val deleted: Long,
)

/** Matches found since the last batch. [truncated] is set on the last one if there were more. */
data class SearchBatch(val entries: List<Entry>, val truncated: Boolean = false)

/**
 * One way of reaching files. Suspending functions may be called from the main
 * thread. The rest must be cheap, except the two "open" functions, which block.
 * A provider that cannot work out [name] or [parent] from a location alone has
 * to remember them from its listings.
 */
interface StorageProvider {
    fun handles(location: String): Boolean
    fun roots(context: Context): List<StorageRoot>
    fun capabilities(location: String): Set<Capability>

    fun name(location: String): String
    /** The containing folder, or null if there is none. */
    fun parent(location: String): String?
    /** Where [name] would be inside [folder]. It need not exist. */
    fun child(folder: String, name: String): String
    fun space(location: String): Space?
    /** True where Android hides most of the contents from other apps. */
    fun isRestricted(context: Context, location: String): Boolean

    suspend fun list(folder: String, sort: SortKey, ascending: Boolean, hidden: Boolean): List<Entry>
    /** How many items [folder] holds, without reading anything about each of them. */
    suspend fun count(folder: String, hidden: Boolean): Int
    suspend fun exists(location: String): Boolean
    suspend fun isFolder(location: String): Boolean
    /** Matches arrive as they are found. Cancelling the collector stops the search. */
    fun search(root: String, query: String, hidden: Boolean, excluded: List<String>, limit: Int): Flow<SearchBatch>
    /** Calls [onChange], on any thread, when the folder's contents change. Null if it cannot. */
    fun watch(folder: String, onChange: () -> Unit): Closeable?

    /** Whether [location] can go to the trash; if not, deleting it is permanent. */
    fun canTrash(context: Context, location: String): Boolean
    /**
     * Fails, leaving the item where it is, if it cannot be moved safely. It may
     * be cleaned up after [keepMillis]; 0 keeps it until deleted by hand.
     */
    suspend fun moveToTrash(context: Context, location: String, keepMillis: Long)
    suspend fun trashed(context: Context): List<TrashedItem>
    /** Returns where the item went. Nothing is overwritten. */
    suspend fun restore(item: TrashedItem): String
    suspend fun deleteForever(item: TrashedItem)
    /** Removes what has outlived the time it was given. */
    suspend fun cleanTrash(context: Context)

    suspend fun largestFiles(root: String, limit: Int): List<Entry>
    /** [bytes, files, folders] */
    suspend fun stats(location: String): LongArray
    suspend fun sha256(location: String): String
    suspend fun archiveEntries(location: String): List<Entry>

    suspend fun create(folder: String, name: String, isDir: Boolean)
    suspend fun rename(location: String, newName: String)
    /** Each pair is a location and its new name. All are renamed, or none. */
    suspend fun renameMany(changes: List<Pair<String, String>>)
    /** Reads a whole file, failing if it is longer than [limit] bytes. */
    suspend fun read(location: String, limit: Int): ByteArray
    /** Replaces the contents; the old file survives a failure. */
    suspend fun write(location: String, bytes: ByteArray)

    fun openInput(location: String): InputStream
    /** Read-only, and seekable, as the PDF renderer requires. */
    fun openDescriptor(location: String): ParcelFileDescriptor
    /** A URI that another app can be granted access to. */
    fun contentUri(context: Context, location: String): Uri
    /** A real file, for Android APIs that accept nothing else. Null if there is none. */
    fun localFile(location: String): File?
}

/** Finds the provider for a location. A new kind of storage is added here. */
object Storage {
    private val providers: List<StorageProvider> = listOf(LocalStorage)

    fun of(location: String): StorageProvider =
        providers.firstOrNull { it.handles(location) }
            ?: throw IllegalArgumentException("Unsupported location: $location")

    fun roots(context: Context): List<StorageRoot> = providers.flatMap { it.roots(context) }
    suspend fun trashed(context: Context): List<TrashedItem> =
        providers.flatMap { it.trashed(context) }.sortedByDescending { it.deleted }
    suspend fun cleanTrash(context: Context) = providers.forEach { it.cleanTrash(context) }
    fun label(location: String): String = name(location).shown()

    fun name(location: String): String = of(location).name(location)
    fun parent(location: String): String? = of(location).parent(location)
}
