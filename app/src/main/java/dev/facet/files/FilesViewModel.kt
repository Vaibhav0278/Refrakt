package dev.facet.files

import android.app.Application
import android.content.Context
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.facet.files.core.Conflict
import dev.facet.files.core.Entry
import dev.facet.files.core.SortKey
import dev.facet.files.ops.OperationCenter
import dev.facet.files.ops.OperationType
import dev.facet.files.storage.Capability
import dev.facet.files.storage.Storage
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A browser tab. A null [path] shows the home screen. */
class Tab(val id: Int) {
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
    var loader: Job? = null
}

data class Clipboard(val paths: List<String>, val moving: Boolean)

enum class ThemeMode(val label: String) { SYSTEM("System"), LIGHT("Light"), DARK("Dark") }

sealed interface Overlay {
    data object Operations : Overlay
    data object Settings : Overlay
    data class Pdf(val entry: Entry) : Overlay
    data class Search(val root: String) : Overlay
    data class Largest(val root: String) : Overlay
    data class Archive(val entry: Entry) : Overlay
    data class Image(val entry: Entry) : Overlay
    data class Text(val entry: Entry, val original: String) : Overlay
}

private const val MAX_TEXT_BYTES = 512 * 1024

class FilesViewModel(app: Application) : AndroidViewModel(app) {
    init {
        OperationCenter.init(app)
    }

    private val prefs = app.getSharedPreferences("facet", Context.MODE_PRIVATE)
    private var nextTab = 1

    val tabs = mutableStateListOf(Tab(0))
    var current by mutableStateOf(0)
    val tab: Tab get() = tabs[current.coerceIn(tabs.indices)]
    /** The two tabs on screen in split view, in screen order; empty otherwise. */
    var panes by mutableStateOf<List<Tab>>(emptyList())
        private set

    var sortKey by mutableStateOf(SortKey.entries[prefs.getInt("sort", 0).coerceIn(SortKey.entries.indices)])
        private set
    var ascending by mutableStateOf(prefs.getBoolean("ascending", true))
        private set
    var showHidden by mutableStateOf(prefs.getBoolean("hidden", false))
        private set
    var grid by mutableStateOf(prefs.getBoolean("grid", false))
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

    fun isRoot(path: String) = volumes.any { it.location == path }

    /** Drives may have been added or removed. */
    private fun reloadVolumes() {
        volumes = Storage.roots(getApplication())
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
    }

    /** In split view, a tab that is not on screen takes the current pane's place. */
    fun selectTab(index: Int) {
        val chosen = tabs[index]
        if (panes.isNotEmpty() && chosen !in panes) {
            val focused = tab
            panes = panes.map { if (it === focused) chosen else it }
        }
        current = index
    }

    fun toggleSplit() {
        if (panes.isNotEmpty()) {
            panes = emptyList()
            return
        }
        val first = tab
        val second = tabs.firstOrNull { it !== first } ?: Tab(nextTab++).also {
            it.path = first.path
            tabs.add(it)
            load(it)
        }
        panes = listOf(first, second)
    }

    fun newTab() {
        tabs.add(Tab(nextTab++))
        selectTab(tabs.lastIndex)
    }

    fun closeTab(index: Int) {
        if (tabs.size == 1) return
        val focused = tab
        val removed = tabs.removeAt(index)
        removed.loader?.cancel()
        var next = if (removed === focused) tabs[(index - 1).coerceAtLeast(0)] else focused
        if (removed in panes) {
            val other = panes.first { it !== removed }
            val replacement = tabs.firstOrNull { it !== other }
            panes = if (replacement == null) emptyList() else panes.map { if (it === removed) replacement else it }
            next = if (removed === focused) replacement ?: other else focused
        } else if (panes.isNotEmpty() && next !in panes) {
            next = panes.first()
        }
        current = tabs.indexOf(next)
    }

    fun load(tab: Tab) {
        val path = tab.path ?: return
        tab.loader?.cancel()
        tab.loading = true
        val hidden = showHidden || tab.highlight?.let { Storage.name(it).startsWith(".") } == true
        tab.loader = viewModelScope.launch {
            try {
                val found = Storage.of(path).list(path, sortKey, ascending, hidden)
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
        tabs.forEach(::load)
    }

    // Preferences

    fun setSort(key: SortKey, asc: Boolean) {
        sortKey = key
        ascending = asc
        prefs.edit().putInt("sort", key.ordinal).putBoolean("ascending", asc).apply()
        refresh()
    }

    fun toggleHidden() {
        showHidden = !showHidden
        prefs.edit().putBoolean("hidden", showHidden).apply()
        refresh()
    }

    fun toggleGrid() {
        grid = !grid
        prefs.edit().putBoolean("grid", grid).apply()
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
        if (!canOperate(clip.paths + dest)) return
        val type = if (clip.moving) OperationType.MOVE else OperationType.COPY
        OperationCenter.enqueue(type, clip.paths, dest, conflict.ordinal)
        // Moved items can only be moved once.
        if (clip.moving) clipboard = null
    }

    /** Calls [found] with whether pasting here would collide with existing names. */
    fun checkConflicts(found: (Boolean) -> Unit) {
        val dest = tab.path ?: return
        val paths = clipboard?.paths.orEmpty()
        viewModelScope.launch {
            val storage = Storage.of(dest)
            found(
                paths.any {
                    Storage.parent(it) != dest && storage.exists(storage.child(dest, Storage.name(it)))
                },
            )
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

    fun openText(entry: Entry) {
        viewModelScope.launch {
            try {
                val bytes = Storage.of(entry.path).read(entry.path, MAX_TEXT_BYTES)
                // Strict decoding: saving lossy text would corrupt the file.
                val text = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
                editorText = text
                overlay = Overlay.Text(entry, text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: java.nio.charset.CharacterCodingException) {
                message = "Not a UTF-8 text file"
            } catch (e: Exception) {
                message = e.message
            }
        }
    }

    fun saveText() {
        val editor = overlay as? Overlay.Text ?: return
        val text = editorText
        viewModelScope.launch {
            try {
                Storage.of(editor.entry.path).write(editor.entry.path, text.toByteArray())
                if (overlay == editor) overlay = editor.copy(original = text)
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
}
