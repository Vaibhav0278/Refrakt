@file:OptIn(ExperimentalMaterial3Api::class)

package dev.facet.files.ui

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import dev.facet.files.core.Conflict
import dev.facet.files.core.Entry
import dev.facet.files.core.FileKind
import dev.facet.files.core.SortKey
import dev.facet.files.core.kind
import java.io.File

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

    Box(Modifier.fillMaxSize()) {
        when (val overlay = model.overlay) {
            null -> Browser(model)
            is Overlay.Search -> SearchScreen(model, overlay.root)
            is Overlay.Largest -> LargestScreen(model, overlay.root)
            is Overlay.Archive -> ArchiveScreen(model, overlay.entry)
            is Overlay.Image -> ImageScreen(model, overlay.entry)
            is Overlay.Text -> TextScreen(model, overlay)
            is Overlay.Pdf -> PdfScreen(model, overlay.entry)
            Overlay.Settings -> SettingsScreen(model)
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 80.dp))
    }
    model.operation?.let { ProgressDialog(it, model::cancelOperation) }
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

    LaunchedEffect(tab, tab.highlight, tab.entries) {
        if (!tab.scrollPending) return@LaunchedEffect
        val index = tab.entries.indexOfFirst { it.path == tab.highlight }
        if (index >= 0) {
            tab.scrollPending = false
            // Leave a little context above the item.
            tab.scroll.scrollToItem((index - 2).coerceAtLeast(0))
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
                                    model.overlay = Overlay.Search(model.volumes.first().path)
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
                                ActionIcon(
                                    if (model.grid) Icons.AutoMirrored.Rounded.ViewList else Icons.Rounded.GridView,
                                    "Change view",
                                    model::toggleGrid,
                                )
                                SortMenu(model)
                            }
                            OverflowMenu(
                                buildList<Pair<String, () -> Unit>> {
                                    add("New tab" to model::newTab)
                                    if (model.tabs.size > 1) add("Close tab" to { model.closeTab(model.current) })
                                    if (path != null) {
                                        add("Home" to model::goHome)
                                        add("Refresh" to { model.load(tab) })
                                        add((if (path in model.bookmarks) "Remove bookmark" else "Bookmark folder") to {
                                            model.toggleBookmark(path)
                                        })
                                    }
                                    add((if (model.showHidden) "Hide hidden files" else "Show hidden files") to model::toggleHidden)
                                    add("Settings" to { model.overlay = Overlay.Settings })
                                },
                            )
                        },
                    )
                }
                if (model.tabs.size > 1) {
                    ScrollableTabRow(selectedTabIndex = model.current.coerceIn(model.tabs.indices), edgePadding = 8.dp) {
                        model.tabs.forEachIndexed { index, item ->
                            Tab(
                                selected = index == model.current,
                                onClick = {
                                    haptics.tap()
                                    model.current = index
                                },
                                text = { Text(title(model, item.path), maxLines = 1) },
                            )
                        }
                    }
                }
                if (path != null) Breadcrumbs(model, path)
                if (tab.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        bottomBar = {
            val clip = model.clipboard
            when {
                selecting -> SelectionBar(model) { dialog = it }
                clip != null && path != null -> PasteBar(model, clip) { dialog = BrowserDialog.PasteConflict }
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
        Box(Modifier.fillMaxSize().padding(padding)) {
            if (path == null) {
                HomeScreen(model)
            } else {
                FileGrid(
                    entries = tab.entries,
                    selection = tab.selection,
                    highlight = tab.highlight,
                    roots = model.volumes.mapTo(HashSet()) { it.path },
                    grid = model.grid,
                    state = tab.scroll,
                    onClick = { entry ->
                        haptics.tap()
                        tab.highlight = null
                        if (selecting) toggle(model, entry) else openEntry(model, context, entry)
                    },
                    onLongClick = {
                        haptics.select()
                        tab.highlight = null
                        toggle(model, it)
                    },
                )
                val empty = tab.error ?: "This folder is empty".takeIf { tab.entries.isEmpty() && !tab.loading }
                if (empty != null) {
                    Text(empty, Modifier.align(Alignment.Center).padding(32.dp), MaterialTheme.colorScheme.outline)
                }
            }
        }
    }

    dialog?.let { BrowserDialogs(model, it) { dialog = null } }
}

private fun title(model: FilesViewModel, path: String?): String = when {
    path == null -> "Refrakt"
    else -> model.volumes.firstOrNull { it.path == path }?.name ?: File(path).name
}

private fun toggle(model: FilesViewModel, entry: Entry) {
    val tab = model.tab
    tab.selection = if (entry.path in tab.selection) tab.selection - entry.path else tab.selection + entry.path
}

fun openEntry(model: FilesViewModel, context: android.content.Context, entry: Entry) {
    when (entry.kind) {
        FileKind.FOLDER -> {
            model.overlay = null
            model.open(entry.path)
        }
        FileKind.IMAGE -> model.overlay = Overlay.Image(entry)
        FileKind.TEXT -> model.openText(entry)
        FileKind.ARCHIVE -> model.overlay = Overlay.Archive(entry)
        FileKind.PDF -> model.overlay = Overlay.Pdf(entry)
        else -> openExternally(context, entry)?.let { model.message = it }
    }
}

@Composable
private fun Breadcrumbs(model: FilesViewModel, path: String) {
    val root = model.volumes.map { it.path }.firstOrNull { path == it || path.startsWith("$it/") }
    val haptics = rememberHaptics()
    val crumbs = generateSequence(File(path)) { if (it.path == root) null else it.parentFile }.toList().reversed()
    val scroll = rememberScrollState()
    LaunchedEffect(path, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ActionIcon(Icons.Rounded.Home, "Home", model::goHome)
        crumbs.forEach { folder ->
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp))
            Text(
                title(model, folder.path),
                Modifier.clickable {
                    haptics.tap()
                    model.open(folder.path)
                }.padding(horizontal = 6.dp, vertical = 12.dp),
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

@Composable
private fun SelectionBar(model: FilesViewModel, show: (BrowserDialog) -> Unit) {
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
                    selected.singleOrNull()?.let { one ->
                        add("Properties" to { show(BrowserDialog.Properties(one)) })
                        if (one.isDir) {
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
            if (model.hasConflicts()) askConflict() else model.paste(Conflict.KEEP_BOTH)
        }) {
            Icon(Icons.Rounded.ContentPaste, null)
            Text(" Paste here")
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
                val arrow = if (key != model.sortKey) "" else if (model.ascending) "  ↑" else "  ↓"
                DropdownMenuItem(
                    text = { Text(key.label + arrow) },
                    onClick = {
                        haptics.tap()
                        model.setSort(key, if (key == model.sortKey) !model.ascending else true)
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

