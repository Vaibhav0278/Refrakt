package dev.facet.files

import android.app.Application
import android.content.Context
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.ui.geometry.Offset
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.facet.files.core.Conflict
import dev.facet.files.core.Entry
import dev.facet.files.core.SortKey
import dev.facet.files.core.TextEncoding
import dev.facet.files.core.TextFormat
import dev.facet.files.core.decodeText
import dev.facet.files.core.encodeText
import dev.facet.files.ops.OperationCenter
import dev.facet.files.ops.OperationType
import dev.facet.files.storage.Capability
import dev.facet.files.storage.Storage
import dev.facet.files.storage.TrashedItem
import dev.facet.files.term.Shell
import dev.facet.files.term.Terminals
import java.io.Closeable
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A browser tab. A null [path] shows the home screen. */
class Tab(val id: Int, sort: SortKey, ascendingSort: Boolean) {
    /** Each tab, and so each pane, sorts on its own. */
    var sortKey by mutableStateOf(sort)
    var ascending by mutableStateOf(ascendingSort)
    var path by mutableStateOf<String?>(null)
    var entries by mutableStateOf<List<Entry>>(emptyList())
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var selection by mutableStateOf<Set<String>>(emptySet())
    var scroll by mutableStateOf(LazyGridState())
    /** The item the user asked to be shown, and whether it still needs scrolling to. */
    var highlight by mutableStateOf<String?>(null)
    var scrollPending = false
    val history = HashMap<String, LazyGridState>()
    /** Tree view: listings of expanded folders, where it is scrolled to, and what it last moved to. */
    val branches = mutableStateMapOf<String, List<Entry>>()
    /** Tree view: folders on the way down that could not be listed. */
    val unreadable = mutableStateMapOf<String, Boolean>()
    /** Tree view: what folder cards say, kept so that scrolling does not count again. */
    val details = HashMap<String, String>()
    var treeCamera by mutableStateOf(Offset.Zero)
    var treeZoom by mutableStateOf(1f)
    var treeFocus: String? = null
    var loader: Job? = null
}

data class Clipboard(val paths: List<String>, val moving: Boolean)

enum class ThemeMode(val label: String) { SYSTEM("System"), LIGHT("Light"), DARK("Dark") }

sealed interface Overlay {
    data object Operations : Overlay
    data object Trash : Overlay
    data object Settings : Overlay
    data class Pdf(val entry: Entry) : Overlay
    data class Search(val root: String) : Overlay
    data class Largest(val root: String) : Overlay
    data class Archive(val entry: Entry) : Overlay
    data class Image(val images: List<Entry>, val start: Int) : Overlay
    /** [revision] changes each time the file is read again. */
    data class Text(
        val entry: Entry, val original: String, val format: TextFormat, val notice: String?, val revision: Int,
    ) : Overlay
    data class Compare(val left: String, val right: String) : Overlay
}

private const val MAX_TEXT_BYTES = 1024 * 1024
private const val DAY_MILLIS = 86_400_000L

class FilesViewModel(app: Application) : AndroidViewModel(app) {
    init {
        OperationCenter.init(app)
    }

    private val prefs = app.getSharedPreferences("facet", Context.MODE_PRIVATE)
    private var nextTab = 1

    /** How a new tab starts: whatever was chosen last. */
    private var defaultSort = SortKey.entries[prefs.getInt("sort", 0).coerceIn(SortKey.entries.indices)]
    private var defaultAscending = prefs.getBoolean("ascending", true)
    private var textRevision = 0

    val tabs = mutableStateListOf(newBlankTab(0))
    var current by mutableStateOf(0)
    val tab: Tab get() = tabs[current.coerceIn(tabs.indices)]
    /** The panes of a split screen in order; empty when not split. */
    val strip = mutableStateListOf<Cell>()
    /** The tabs in the split screen, in screen order; empty when not split. */
    val panes: List<Tab> get() = strip.filterIsInstance<Cell.Files>().map { it.tab }
    /** The terminal being typed in, if one is. [tab] stays the files pane the toolbar acts on. */
    var focusedShell by mutableStateOf<Shell?>(null)
    val focused: Cell get() = focusedShell?.let { Cell.Terminal(it) } ?: Cell.Files(tab)

    var showHidden by mutableStateOf(prefs.getBoolean("hidden", false))
        private set
    var grid by mutableStateOf(prefs.getBoolean("grid", false))
        private set
    /** The branching tree, which takes the place of the list or grid. */
    var tree by mutableStateOf(prefs.getBoolean("tree", false))
        private set
    /** Counts refreshes, so that what was listed elsewhere can be listed again. */
    var revision by mutableStateOf(0)
        private set
    var homeGrid by mutableStateOf(prefs.getBoolean("homeGrid", true))
        private set
    var themeMode by mutableStateOf(ThemeMode.entries[prefs.getInt("theme", 0).coerceIn(ThemeMode.entries.indices)])
        private set
    var iconScale by mutableStateOf(prefs.getFloat("iconScale", 1f))
        private set
    /** ARGB, or null to follow the theme. */
    var folderColor by mutableStateOf(if (prefs.contains("folderColor")) prefs.getInt("folderColor", 0) else null)
        private set
    var hapticsEnabled by mutableStateOf(prefs.getBoolean("haptics", true))
        private set
    var bookmarks by mutableStateOf(prefs.getStringSet("bookmarks", emptySet())!!.sorted())
        private set

    var clipboard by mutableStateOf<Clipboard?>(null)
    var message by mutableStateOf<String?>(null)
    /** Set when an action finishes (true = success) so the UI can vibrate. */
    var outcome by mutableStateOf<Boolean?>(null)
    var overlay by mutableStateOf<Overlay?>(null)
    var editorText by mutableStateOf("")

    var volumes by mutableStateOf(Storage.roots(app))
        private set

    private fun newBlankTab(id: Int) = Tab(id, defaultSort, defaultAscending)

    fun isRoot(path: String) = volumes.any { it.location == path }

    /** Drives may have been added or removed. */
    private fun reloadVolumes() {
        volumes = Storage.roots(getApplication())
    }

    // Live updates

    private val changed = Channel<String>(Channel.UNLIMITED)
    private val watchers = HashMap<String, Closeable>()

    private fun watchOpenFolders() {
        viewModelScope.launch {
            snapshotFlow { tabs.mapNotNullTo(HashSet()) { it.path } }.collect { open ->
                (watchers.keys - open).toList().forEach { watchers.remove(it)?.close() }
                (open - watchers.keys).forEach { folder ->
                    Storage.of(folder).watch(folder) { changed.trySend(folder) }?.let { watchers[folder] = it }
                }
            }
        }
        viewModelScope.launch {
            for (first in changed) {
                // A burst of changes should cause one reload.
                delay(500)
                val folders = hashSetOf(first)
                while (true) folders.add(changed.tryReceive().getOrNull() ?: break)
                tabs.filter { it.path in folders }.forEach {
                    // Cancelling a slow listing on every change would never finish one.
                    it.loader?.join()
                    load(it, quiet = true)
                }
            }
        }
    }

    override fun onCleared() {
        watchers.values.forEach { it.close() }
    }

    // Terminal

    /** A new shell in [folder], or in the storage's top folder for null, in its own pane. */
    fun openTerminal(context: Context, folder: String?) {
        val location = folder ?: volumes.first().location
        val directory = Storage.of(location).localFile(location)
        if (directory == null) {
            message = "The terminal cannot open this folder: it has no path a shell can use"
            return
        }
        showShell(Terminals.open(context, directory.path))
    }

    /** Brings back any terminals not on screen, goes to one already there, or else starts one. */
    fun showTerminal(context: Context) {
        val away = Terminals.shells.filter { Cell.Terminal(it) !in strip }
        val first = Terminals.shells.firstOrNull()
        when {
            first == null -> openTerminal(context, tab.path)
            away.isEmpty() -> focus(first)
            else -> away.forEach(::showShell)
        }
    }

    private fun showShell(shell: Shell) {
        overlay = null
        place(Cell.Terminal(shell))
        focus(shell)
    }

    /** Typing "exit" takes a terminal's pane with it. */
    private fun watchShells() {
        viewModelScope.launch {
            snapshotFlow { Terminals.shells.toList() }.collect { alive ->
                strip.filter { it is Cell.Terminal && it.shell !in alive }
                    .forEach(::remove)
            }
        }
    }

    // Trash

    /** Days an item stays in the trash; 0 keeps it until deleted by hand. */
    var trashDays by mutableStateOf(prefs.getInt("trashDays", 30))
        private set
    var trashed by mutableStateOf<List<TrashedItem>?>(null)
        private set

    fun chooseTrashDays(days: Int) {
        trashDays = days
        prefs.edit().putInt("trashDays", days).apply()
    }

    fun canTrash(paths: List<String>): Boolean = paths.all {
        val storage = Storage.of(it)
        Capability.TRASH in storage.capabilities(it) && storage.canTrash(getApplication(), it)
    }

    fun trash(paths: List<String>) {
        val target = tab
        target.selection = emptySet()
        viewModelScope.launch {
            var moved = 0
            var reason: String? = null
            for (path in paths) {
                try {
                    Storage.of(path).moveToTrash(getApplication(), path, trashDays * DAY_MILLIS)
                    moved++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    reason = "${Storage.label(path)}: ${e.message}"
                }
            }
            message = when {
                reason == null -> "Moved $moved to Trash"
                else -> "${paths.size - moved} of ${paths.size} could not be moved to Trash and were left in place. $reason"
            }
            outcome = reason == null
            refresh()
        }
    }

    fun openTrash() {
        overlay = Overlay.Trash
        trashed = null
        reloadTrash()
    }

    private fun reloadTrash() {
        viewModelScope.launch { trashed = Storage.trashed(getApplication()) }
    }

    private fun trashAction(items: List<TrashedItem>, done: String, action: suspend (TrashedItem) -> Unit) {
        viewModelScope.launch {
            var failure: String? = null
            for (item in items) {
                try {
                    action(item)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure = "${Storage.label(item.original)}: ${e.message}"
                }
            }
            message = failure ?: done
            outcome = failure == null
            reloadTrash()
            refresh()
        }
    }

    fun restore(item: TrashedItem) {
        trashAction(listOf(item), "Restored ${Storage.label(item.original)}") {
            Storage.of(it.original).restore(it)
        }
    }

    fun deleteForever(items: List<TrashedItem>) =
        trashAction(items, "Deleted permanently") { Storage.of(it.original).deleteForever(it) }

    // Search

    /** Folder names or paths that search skips, separated by commas. */
    var searchExclusions by mutableStateOf(prefs.getString("searchExclude", "Android/data, Android/obb")!!)
        private set

    fun chooseSearchExclusions(rules: String) {
        searchExclusions = rules
        prefs.edit().putString("searchExclude", rules).apply()
    }

    // Navigation

    /** Opens the folder containing [path], then scrolls to and highlights it. */
    fun reveal(path: String) {
        val parent = Storage.parent(path) ?: return
        open(parent)
        tab.highlight = path
        tab.scrollPending = true
        // Load again so that a hidden target is included.
        load(tab)
    }

    fun open(path: String) {
        val tab = tab
        tab.highlight = null
        tab.path?.let { tab.history[it] = tab.scroll }
        tab.scroll = tab.history.remove(path) ?: LazyGridState()
        tab.path = path
        tab.selection = emptySet()
        tab.entries = emptyList()
        load(tab)
    }

    fun goHome() {
        reloadVolumes()
        tab.loader?.cancel()
        tab.path = null
        tab.highlight = null
        tab.selection = emptySet()
        tab.loading = false
        tab.error = null
    }

    fun up() {
        val path = tab.path ?: return
        val parent = Storage.parent(path)
        if (isRoot(path) || parent == null) goHome() else open(parent)
    }

    fun focus(tab: Tab) {
        val index = tabs.indexOf(tab)
        if (index >= 0) current = index
        focusedShell = null
    }

    fun focus(shell: Shell) {
        focusedShell = shell
    }

    /** In split view, a tab that is not on screen takes the current pane's place. */
    fun selectTab(index: Int) {
        val chosen = tabs[index]
        if (strip.isNotEmpty() && chosen !in panes) replace(Cell.Files(tab), Cell.Files(chosen))
        current = index
        focusedShell = null
    }

    private fun replace(old: Cell, new: Cell) {
        val at = strip.indexOf(old)
        if (at >= 0) strip[at] = new
    }

    /** Puts [cell] in a new pane after the focused one. */
    private fun place(cell: Cell) {
        if (strip.isEmpty()) strip.add(Cell.Files(tab))
        val at = strip.indexOf(focused).takeIf { it >= 0 } ?: strip.lastIndex
        strip.add(at + 1, cell)
    }

    /** A second look at the current folder, in a pane of its own. */
    fun split() {
        val first = tab
        val second = Tab(nextTab++, first.sortKey, first.ascending)
        second.path = first.path
        tabs.add(second)
        load(second)
        place(Cell.Files(second))
        focus(second)
    }

    /** Back to one pane. Tabs stay open and shells keep running. */
    fun unsplit() {
        strip.clear()
        focusedShell = null
    }

    private fun remove(cell: Cell) {
        if (!strip.remove(cell)) return
        if (cell == focusedShell?.let { Cell.Terminal(it) }) focusedShell = null
        // One files pane by itself is not a split.
        val left = strip.singleOrNull()
        if (left is Cell.Files) {
            current = tabs.indexOf(left.tab).coerceAtLeast(0)
            strip.clear()
        }
    }

    fun closePane(cell: Cell) {
        when (cell) {
            is Cell.Files -> closeTab(tabs.indexOf(cell.tab))
            is Cell.Terminal -> {
                Terminals.close(cell.shell)
                remove(cell)
            }
        }
    }

    /** Moves the pane one place back or forward along the strip. */
    fun move(cell: Cell, by: Int) {
        val at = strip.indexOf(cell)
        val to = at + by
        if (at < 0 || to !in strip.indices) return
        strip.add(to, strip.removeAt(at))
    }

    fun newTab() {
        tabs.add(newBlankTab(nextTab++))
        selectTab(tabs.lastIndex)
    }

    fun closeTab(index: Int) {
        if (tabs.size == 1 || index !in tabs.indices) return
        val focused = tab
        val removed = tabs.removeAt(index)
        removed.loader?.cancel()
        var next = if (removed === focused) tabs[(index - 1).coerceAtLeast(0)] else focused
        current = tabs.indexOf(next)
        val cell = Cell.Files(removed)
        if (cell !in strip) return
        val other = panes.firstOrNull { it !== removed }
        if (other == null) {
            // The only files pane: another tab takes its place.
            replace(cell, Cell.Files(next))
        } else {
            if (removed === focused) next = other
            current = tabs.indexOf(next)
            remove(cell)
        }
    }

    /** A [quiet] load follows a change on disk and shows no progress bar. */
    fun load(tab: Tab, quiet: Boolean = false) {
        val path = tab.path ?: return
        tab.loader?.cancel()
        if (!quiet) tab.loading = true
        val hidden = showHidden || tab.highlight?.let { Storage.name(it).startsWith(".") } == true
        tab.loader = viewModelScope.launch {
            try {
                val found = Storage.of(path).list(path, tab.sortKey, tab.ascending, hidden)
                tab.entries = found
                tab.selection = tab.selection.intersect(found.mapTo(HashSet()) { it.path })
                tab.error = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                tab.entries = emptyList()
                tab.selection = emptySet()
                tab.error = e.message
            }
            tab.loading = false
        }
    }

    fun refresh() {
        reloadVolumes()
        revision++
        tabs.forEach {
            it.details.clear()
            load(it)
        }
    }

    // Preferences

    fun setSort(key: SortKey, asc: Boolean) {
        val target = tab
        target.sortKey = key
        target.ascending = asc
        defaultSort = key
        defaultAscending = asc
        prefs.edit().putInt("sort", key.ordinal).putBoolean("ascending", asc).apply()
        load(target)
    }

    // Folder sync

    /** [items] are in the engine's form; see compare.rs. */
    fun sync(from: String, to: String, items: List<String>) {
        if (items.isEmpty() || !canOperate(listOf(from, to))) return
        overlay = null
        OperationCenter.enqueue(OperationType.SYNC, listOf(from) + items, to)
    }

    // PDF bookmarks

    fun pdfMarks(path: String): Set<Int> =
        prefs.getStringSet("pdfMarks:$path", emptySet())!!.mapNotNullTo(HashSet()) { it.toIntOrNull() }

    fun savePdfMarks(path: String, pages: Set<Int>) {
        prefs.edit().apply {
            if (pages.isEmpty()) remove("pdfMarks:$path")
            else putStringSet("pdfMarks:$path", pages.mapTo(HashSet()) { it.toString() })
        }.apply()
    }

    /** Whether panes sit one above another rather than side by side. */
    var splitStacked by mutableStateOf(prefs.getBoolean("splitStacked", false))
        private set
    /** The first of two panes' share of the screen; the second has the rest. */
    var splitRatio by mutableStateOf(prefs.getFloat("splitRatio", 0.5f).coerceIn(SPLIT_RATIOS))
        private set

    fun chooseSplitDirection(stacked: Boolean) {
        splitStacked = stacked
        prefs.edit().putBoolean("splitStacked", stacked).apply()
    }

    fun chooseSplitRatio(ratio: Float) {
        splitRatio = ratio.coerceIn(SPLIT_RATIOS)
        prefs.edit().putFloat("splitRatio", splitRatio).apply()
    }

    fun toggleHidden() {
        showHidden = !showHidden
        prefs.edit().putBoolean("hidden", showHidden).apply()
        refresh()
    }

    fun toggleGrid() = chooseView(grid = !grid, tree = false)

    fun chooseView(grid: Boolean, tree: Boolean) {
        this.grid = grid
        this.tree = tree
        // Center the tree afresh the next time it is shown.
        tabs.forEach { it.treeFocus = null }
        prefs.edit().putBoolean("grid", grid).putBoolean("tree", tree).apply()
    }

    fun toggleHomeGrid() {
        homeGrid = !homeGrid
        prefs.edit().putBoolean("homeGrid", homeGrid).apply()
    }

    fun chooseTheme(mode: ThemeMode) {
        themeMode = mode
        prefs.edit().putInt("theme", mode.ordinal).apply()
    }

    fun chooseIconScale(scale: Float) {
        iconScale = scale
        prefs.edit().putFloat("iconScale", scale).apply()
    }

    fun chooseFolderColor(color: Int?) {
        folderColor = color
        prefs.edit().apply { if (color == null) remove("folderColor") else putInt("folderColor", color) }.apply()
    }

    fun toggleHaptics() {
        hapticsEnabled = !hapticsEnabled
        prefs.edit().putBoolean("haptics", hapticsEnabled).apply()
    }

    fun toggleBookmark(path: String) {
        val next = if (path in bookmarks) bookmarks - path else bookmarks + path
        bookmarks = next.sorted()
        prefs.edit().putStringSet("bookmarks", next.toSet()).apply()
    }

    // File operations

    // Long operations go to the queue, which outlives this screen.

    /** The queue's engine works on real files; other storage has to say it can join in. */
    private fun canOperate(locations: List<String>): Boolean {
        val able = locations.all { Capability.OPERATIONS in Storage.of(it).capabilities(it) }
        if (!able) message = "This storage does not support that yet"
        return able
    }

    fun paste(conflict: Conflict) {
        val clip = clipboard ?: return
        val dest = tab.path ?: return
        // Moved items can only be moved once.
        if (transfer(clip.paths, dest, clip.moving, conflict) && clip.moving) clipboard = null
    }

    /** Queues a copy or move into [dest]. False if the storage cannot do it. */
    fun transfer(paths: List<String>, dest: String, moving: Boolean, conflict: Conflict): Boolean {
        if (!canOperate(paths + dest)) return false
        val type = if (moving) OperationType.MOVE else OperationType.COPY
        OperationCenter.enqueue(type, paths, dest, conflict.ordinal)
        return true
    }

    /** Calls [found] with whether putting [paths] in [dest] would collide with existing names. */
    fun checkConflicts(
        paths: List<String> = clipboard?.paths.orEmpty(),
        dest: String? = tab.path,
        found: (Boolean) -> Unit,
    ) {
        if (dest == null) return
        viewModelScope.launch {
            try {
                val storage = Storage.of(dest)
                found(
                    paths.any {
                        Storage.parent(it) != dest && storage.exists(storage.child(dest, Storage.name(it)))
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = e.message
            }
        }
    }

    fun delete(paths: List<String>) {
        if (!canOperate(paths)) return
        tab.selection = emptySet()
        OperationCenter.enqueue(OperationType.DELETE, paths)
    }

    fun compress(paths: List<String>, name: String) {
        val dest = tab.path ?: return
        if (!canOperate(paths + dest)) return
        tab.selection = emptySet()
        OperationCenter.enqueue(OperationType.COMPRESS, paths, Storage.of(dest).child(dest, name))
    }

    fun extract(path: String) {
        val parent = Storage.parent(path) ?: return
        if (!canOperate(listOf(path, parent))) return
        overlay = null
        OperationCenter.enqueue(OperationType.EXTRACT, listOf(path), parent)
    }

    fun create(name: String, isDir: Boolean) {
        val folder = tab.path ?: return
        quick { Storage.of(folder).create(folder, name, isDir) }
    }

    fun rename(path: String, name: String) = quick { Storage.of(path).rename(path, name) }

    /** [changes] pairs each path with its new name. All are renamed, or none. */
    fun renameMany(changes: List<Pair<String, String>>) {
        val first = changes.firstOrNull()?.first ?: return
        quick {
            Storage.of(first).renameMany(changes)
            message = "Renamed ${changes.size} items"
        }
    }

    private fun quick(action: suspend () -> Unit) {
        val target = tab
        viewModelScope.launch {
            try {
                action()
                target.selection = emptySet()
                outcome = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = e.message
                outcome = false
            }
            refresh()
        }
    }

    // Text editor

    /** A null [encoding] works it out from the file. */
    fun openText(entry: Entry, encoding: TextEncoding? = null) {
        viewModelScope.launch {
            try {
                val bytes = Storage.of(entry.path).read(entry.path, MAX_TEXT_BYTES)
                val read = withContext(Dispatchers.Default) { decodeText(bytes, encoding) }
                editorText = read.text
                overlay = Overlay.Text(entry, read.text, read.format, read.notice, ++textRevision)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = e.message
            }
        }
    }

    /** A non-null [encoding] is "Save as": the same file, written differently. */
    fun saveText(encoding: TextEncoding? = null) {
        val editor = overlay as? Overlay.Text ?: return
        val text = editorText
        val format = if (encoding == null) editor.format else editor.format.copy(encoding = encoding)
        viewModelScope.launch {
            try {
                val bytes = withContext(Dispatchers.Default) { encodeText(text, format) }
                Storage.of(editor.entry.path).write(editor.entry.path, bytes)
                if (overlay == editor) overlay = editor.copy(original = text, format = format, notice = null)
                message = "Saved"
                outcome = true
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = "Save failed: ${e.message}"
                outcome = false
            }
        }
    }

    init {
        watchOpenFolders()
        watchShells()
        // Each item carries its own expiry, set when it was thrown away.
        viewModelScope.launch { runCatching { Storage.cleanTrash(app) } }
    }
}
