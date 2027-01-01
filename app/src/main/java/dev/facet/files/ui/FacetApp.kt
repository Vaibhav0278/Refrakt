@file:OptIn(ExperimentalMaterial3Api::class)

package dev.facet.files.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalDensity
import dev.facet.files.storage.Storage
import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.facet.files.Clipboard
import dev.facet.files.FilesViewModel
import dev.facet.files.Overlay
import dev.facet.files.Tab
import dev.facet.files.core.Conflict
import dev.facet.files.core.Entry
import dev.facet.files.core.FileKind
import dev.facet.files.core.SortKey
import dev.facet.files.core.kind
import dev.facet.files.ops.OperationCenter

@Composable
fun FacetApp(model: FilesViewModel) {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(model.message) {
        model.message?.let {
            // Clear after showing, so an identical message can appear again.
            snackbar.showSnackbar(it)
            model.message = null
        }
    }

    val haptics = rememberHaptics()
    LaunchedEffect(model.outcome) {
        model.outcome?.let {
            if (it) haptics.success() else haptics.error()
            model.outcome = null
        }
    }

    LaunchedEffect(OperationCenter.completion) {
        OperationCenter.completion?.let {
            model.message = it.message
            model.outcome = it.success
            OperationCenter.completion = null
            model.refresh()
        }
    }

    Box(Modifier.fillMaxSize()) {
        when (val overlay = model.overlay) {
            null -> Browser(model)
            is Overlay.Search -> SearchScreen(model, overlay.root)
            is Overlay.Largest -> LargestScreen(model, overlay.root)
            is Overlay.Archive -> ArchiveScreen(model, overlay.entry)
            is Overlay.Image -> GalleryScreen(model, overlay.images, overlay.start)
            is Overlay.Compare -> CompareScreen(model, overlay.left, overlay.right)
            is Overlay.Text -> TextScreen(model, overlay)
            is Overlay.Pdf -> PdfScreen(model, overlay.entry)
            Overlay.Settings -> SettingsScreen(model)
            Overlay.Operations -> OperationsScreen { model.overlay = null }
            Overlay.Trash -> TrashScreen(model)
            Overlay.Terminal -> TerminalScreen(model)
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 80.dp))
    }
}

@Composable
private fun Browser(model: FilesViewModel) {
    val tab = model.tab
    val path = tab.path
    val selecting = tab.selection.isNotEmpty()
    var dialog by remember { mutableStateOf<BrowserDialog?>(null) }
    val activity = LocalContext.current as? Activity
    val context = LocalContext.current
    val haptics = rememberHaptics()
    val drag = remember { DragAndDrop() }
    // A drop waiting to be told whether to copy or move.
    var dropped by remember { mutableStateOf<Pair<Held, String>?>(null) }

    /** Copies or moves what is selected in [from] into the folder [to] shows. */
    fun send(from: Tab, to: Tab, moving: Boolean) {
        val paths = from.entries.filter { it.path in from.selection }.map { it.path }
        if (paths.isEmpty() || to.path == null) return
        model.clipboard = Clipboard(paths, moving)
        from.selection = emptySet()
        model.focus(to)
        model.checkConflicts { found ->
            if (found) dialog = BrowserDialog.PasteConflict else model.paste(Conflict.KEEP_BOTH)
        }
    }

    BackHandler {
        when {
            selecting -> tab.selection = emptySet()
            path != null -> model.up()
            // Keep the ViewModel (and any running copy) alive.
            else -> activity?.moveTaskToBack(true)
        }
    }

    val density = LocalDensity.current
    LaunchedEffect(drag.dragging) {
        if (drag.dragging == null) return@LaunchedEffect
        val edge = with(density) { 64.dp.toPx() }
        val speed = with(density) { 14.dp.toPx() }
        while (true) {
            withFrameNanos {}
            drag.frame(edge, speed)
        }
    }
    LaunchedEffect(drag.over) { if (drag.over != null) haptics.tap() }

    // Around the whole screen, so that tabs can be dropped on as well as what is below them.
    CompositionLocalProvider(LocalDragAndDrop provides drag) {
    Box(
        Modifier.fillMaxSize().then(
            remember(drag) { drag.modifier { held, folder -> dropped = held to folder } },
        ),
    ) {
    Scaffold(
        topBar = {
            Column {
                if (selecting) {
                    TopAppBar(
                        title = { Text("${tab.selection.size} selected") },
                        navigationIcon = {
                            ActionIcon(Icons.Rounded.Close, "Clear selection") { tab.selection = emptySet() }
                        },
                        actions = {
                            ActionIcon(Icons.Rounded.SelectAll, "Select all") {
                                tab.selection = tab.entries.mapTo(HashSet()) { it.path }
                            }
                        },
                    )
                } else {
                    TopAppBar(
                        title = {
                            Text(title(model, path), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        navigationIcon = {
                            if (path != null) ActionIcon(Icons.AutoMirrored.Rounded.ArrowBack, "Up", model::up)
                        },
                        actions = {
                            if (path == null) {
                                ActionIcon(Icons.Rounded.Search, "Search") {
                                    model.overlay = Overlay.Search(model.volumes.first().location)
                                }
                                ActionIcon(
                                    if (model.homeGrid) Icons.AutoMirrored.Rounded.ViewList else Icons.Rounded.GridView,
                                    "Change view",
                                    model::toggleHomeGrid,
                                )
                                ActionIcon(Icons.Rounded.Settings, "Settings") { model.overlay = Overlay.Settings }
                            }
                            if (path != null) {
                                ActionIcon(Icons.Rounded.Search, "Search") { model.overlay = Overlay.Search(path) }
                                ViewMenu(model)
                                SortMenu(model)
                            }
                            OverflowMenu(
                                buildList<Pair<String, () -> Unit>> {
                                    add("New tab" to model::newTab)
                                    add((if (model.panes.isEmpty()) "Split view" else "Exit split view") to model::toggleSplit)
                                    val sides = model.panes.mapNotNull { it.path }
                                    if (sides.size == 2 && sides[0] != sides[1]) {
                                        add("Compare panes" to { model.overlay = Overlay.Compare(sides[0], sides[1]) })
                                    }
                                    if (model.tabs.size > 1) add("Close tab" to { model.closeTab(model.current) })
                                    if (path != null) {
                                        add("Home" to model::goHome)
                                        add("Refresh" to { model.load(tab) })
                                        add("Open terminal here" to { model.openTerminal(context, path) })
                                        add((if (path in model.bookmarks) "Remove bookmark" else "Bookmark folder") to {
                                            model.toggleBookmark(path)
                                        })
                                    }
                                    add((if (model.showHidden) "Hide hidden files" else "Show hidden files") to model::toggleHidden)
                                    add("Terminal" to { model.showTerminal(context) })
                                    add("Trash" to model::openTrash)
                                    add("File operations" to { model.overlay = Overlay.Operations })
                                    add("Settings" to { model.overlay = Overlay.Settings })
                                },
                            )
                        },
                    )
                }
                if (model.tabs.size > 1) {
                    TabStrip(model) { item -> item.path?.let { folderTitle(model, it) } ?: "Home" }
                }
            }
        },
        bottomBar = {
            val clip = model.clipboard
            val hasBar = selecting || (clip != null && path != null)
            Column {
                // Without a bar below it, the strip must clear the system navigation itself.
                OperationsStrip(if (hasBar) Modifier else Modifier.navigationBarsPadding()) {
                    model.overlay = Overlay.Operations
                }
                when {
                    selecting -> SelectionBar(model, ::send) { dialog = it }
                    clip != null && path != null -> PasteBar(model, clip) { dialog = BrowserDialog.PasteConflict }
                }
            }
        },
        floatingActionButton = {
            if (path != null && !selecting) {
                FloatingActionButton(onClick = {
                    haptics.tap()
                    dialog = BrowserDialog.Create
                }) {
                    Icon(Icons.Rounded.Add, "New file or folder")
                }
            }
        },
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding)) {
            val panes = model.panes
            when {
                panes.isEmpty() -> key(tab.id) { Pane(model, tab, Modifier.fillMaxSize()) }
                // Side by side when wide, one above the other on an upright phone.
                maxWidth > maxHeight -> Row(Modifier.fillMaxSize()) {
                    key(panes[0].id) { Pane(model, panes[0], Modifier.weight(1f).fillMaxHeight()) }
                    VerticalDivider()
                    key(panes[1].id) { Pane(model, panes[1], Modifier.weight(1f).fillMaxHeight()) }
                }
                else -> Column(Modifier.fillMaxSize()) {
                    key(panes[0].id) { Pane(model, panes[0], Modifier.weight(1f).fillMaxWidth()) }
                    HorizontalDivider(thickness = 3.dp)
                    key(panes[1].id) { Pane(model, panes[1], Modifier.weight(1f).fillMaxWidth()) }
                }
            }
        }
    }
    DragLabel(drag) { folderTitle(model, it) }
    }
    }

    dropped?.let { (held, folder) ->
        // What is already there has nowhere to go.
        val paths = held.paths.filter { Storage.parent(it) != folder }
        fun choose(moving: Boolean) {
            haptics.tap()
            dropped = null
            val from = held.from
            from.selection = emptySet()
            model.focus(from)
            // A folder on the way to what is on screen is leaving: step out of it first.
            val at = from.path
            val leaving = paths.firstOrNull { at == it || at?.startsWith("$it/") == true }
            if (moving && leaving != null) Storage.parent(leaving)?.let(model::open)
            model.checkConflicts(paths, folder) { found ->
                if (found) dialog = BrowserDialog.DropConflict(paths, folder, moving)
                else model.transfer(paths, folder, moving, Conflict.KEEP_BOTH)
            }
        }
        AlertDialog(
            onDismissRequest = { dropped = null },
            title = { Text(paths.singleOrNull()?.let(Storage::label) ?: "${paths.size} items") },
            text = { Text("Into ${folderTitle(model, folder)}") },
            confirmButton = {
                Row {
                    TextButton(onClick = { choose(false) }) { Text("Copy") }
                    TextButton(onClick = { choose(true) }) { Text("Move") }
                }
            },
            dismissButton = { TextButton(onClick = { dropped = null }) { Text("Cancel") } },
        )
    }

    dialog?.let { BrowserDialogs(model, it) { dialog = null } }
}

private fun title(model: FilesViewModel, path: String?): String =
    path?.let { folderTitle(model, it) } ?: "Refrakt"

fun openEntry(model: FilesViewModel, context: android.content.Context, entry: Entry) {
    when (entry.kind) {
        FileKind.FOLDER -> {
            model.overlay = null
            model.open(entry.path)
        }
        FileKind.IMAGE -> {
            // Swipe through the folder's pictures; from search results, just this one.
            val folder = model.tab.entries.filter { it.kind == FileKind.IMAGE }
            val at = folder.indexOfFirst { it.path == entry.path }
            model.overlay = if (at >= 0) Overlay.Image(folder, at) else Overlay.Image(listOf(entry), 0)
        }
        FileKind.TEXT -> model.openText(entry)
        FileKind.ARCHIVE -> model.overlay = Overlay.Archive(entry)
        FileKind.PDF -> model.overlay = Overlay.Pdf(entry)
        else -> openExternally(context, entry)?.let { model.message = it }
    }
}

@Composable
private fun SelectionBar(
    model: FilesViewModel,
    send: (from: Tab, to: Tab, moving: Boolean) -> Unit,
    show: (BrowserDialog) -> Unit,
) {
    val tab = model.tab
    val context = LocalContext.current
    val selected = tab.entries.filter { it.path in tab.selection }
    val paths = selected.map { it.path }
    fun take(moving: Boolean) {
        model.clipboard = Clipboard(paths, moving)
        tab.selection = emptySet()
    }
    BottomAppBar {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            ActionIcon(Icons.Rounded.ContentCopy, "Copy") { take(false) }
            ActionIcon(Icons.Rounded.ContentCut, "Move") { take(true) }
            ActionIcon(Icons.Rounded.DriveFileRenameOutline, "Rename") {
                selected.singleOrNull()?.let { show(BrowserDialog.Rename(it)) }
                    ?: show(BrowserDialog.BatchRename(selected))
            }
            ActionIcon(Icons.Rounded.Delete, "Delete") { show(BrowserDialog.Delete(paths)) }
            ActionIcon(Icons.Rounded.Archive, "Compress") { show(BrowserDialog.Compress(paths)) }
            OverflowMenu(
                buildList<Pair<String, () -> Unit>> {
                    val other = model.panes.firstOrNull { it !== tab }
                    if (other?.path != null) {
                        add("Copy to other pane" to { send(tab, other, false) })
                        add("Move to other pane" to { send(tab, other, true) })
                    }
                    selected.singleOrNull()?.let { one ->
                        add("Properties" to { show(BrowserDialog.Properties(one)) })
                        if (one.isDir) {
                            add("Open terminal here" to {
                                tab.selection = emptySet()
                                model.openTerminal(context, one.path)
                            })
                            add((if (one.path in model.bookmarks) "Remove bookmark" else "Bookmark") to {
                                model.toggleBookmark(one.path)
                            })
                        } else {
                            add("Open with…" to { openExternally(context, one)?.let { model.message = it } ?: Unit })
                        }
                    }
                    if (selected.none { it.isDir }) {
                        add("Share" to { share(context, selected)?.let { model.message = it } ?: Unit })
                    }
                },
            )
        }
    }
}

@Composable
private fun PasteBar(model: FilesViewModel, clip: Clipboard, askConflict: () -> Unit) {
    val haptics = rememberHaptics()
    BottomAppBar {
        Text(
            "${clip.paths.size} to ${if (clip.moving) "move" else "copy"}",
            Modifier.weight(1f).padding(start = 8.dp),
        )
        TextButton(onClick = {
            haptics.tap()
            model.clipboard = null
        }) { Text("Cancel") }
        TextButton(onClick = {
            haptics.tap()
            model.checkConflicts { if (it) askConflict() else model.paste(Conflict.KEEP_BOTH) }
        }) {
            Icon(Icons.Rounded.ContentPaste, null)
            Text(" Paste here")
        }
    }
}

@Composable
private fun ViewMenu(model: FilesViewModel) {
    var open by remember { mutableStateOf(false) }
    val haptics = rememberHaptics()
    Box {
        val icon = when {
            model.tree -> Icons.Rounded.AccountTree
            model.grid -> Icons.Rounded.GridView
            else -> Icons.AutoMirrored.Rounded.ViewList
        }
        ActionIcon(icon, "Change view") { open = true }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            listOf(
                Triple("List", false, false),
                Triple("Grid", true, false),
                Triple("Branching tree", model.grid, true),
            ).forEach { (label, grid, tree) ->
                val chosen = tree == model.tree && (tree || grid == model.grid)
                DropdownMenuItem(
                    text = { Text(label) },
                    trailingIcon = { if (chosen) Icon(Icons.Rounded.Check, "Selected") },
                    onClick = {
                        haptics.tap()
                        model.chooseView(grid, tree)
                        open = false
                    },
                )
            }
        }
    }
}

@Composable
private fun SortMenu(model: FilesViewModel) {
    var open by remember { mutableStateOf(false) }
    val haptics = rememberHaptics()
    Box {
        ActionIcon(Icons.AutoMirrored.Rounded.Sort, "Sort") { open = true }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            SortKey.entries.forEach { key ->
                val arrow = if (key != model.tab.sortKey) "" else if (model.tab.ascending) "  ↑" else "  ↓"
                DropdownMenuItem(
                    text = { Text(key.label + arrow) },
                    onClick = {
                        haptics.tap()
                        model.setSort(key, if (key == model.tab.sortKey) !model.tab.ascending else true)
                        open = false
                    },
                )
            }
        }
    }
}

@Composable
private fun OverflowMenu(items: List<Pair<String, () -> Unit>>) {
    var open by remember { mutableStateOf(false) }
    val haptics = rememberHaptics()
    Box {
        ActionIcon(Icons.Rounded.MoreVert, "More") { open = true }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            items.forEach { (label, action) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        haptics.tap()
                        open = false
                        action()
                    },
                )
            }
        }
    }
}

@Composable
fun ActionIcon(icon: ImageVector, description: String, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    IconButton(onClick = {
        haptics.tap()
        onClick()
    }) { Icon(icon, description) }
}

