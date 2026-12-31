package dev.facet.files.ui

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.facet.files.FilesViewModel
import dev.facet.files.Tab
import dev.facet.files.core.Entry
import dev.facet.files.storage.Storage

/** One tab's contents. In split view two of these are on screen. */
@Composable
fun Pane(model: FilesViewModel, tab: Tab, modifier: Modifier = Modifier) {
    val drag = LocalDragAndDrop.current
    val context = LocalContext.current
    val haptics = rememberHaptics()
    val path = tab.path
    val outline =
        if (model.panes.isEmpty()) Modifier
        else Modifier.border(2.dp, if (model.tab === tab) MaterialTheme.colorScheme.primary else Color.Transparent)

    LaunchedEffect(tab, tab.highlight, tab.entries) {
        // The tree does its own scrolling.
        if (!tab.scrollPending || model.tree) return@LaunchedEffect
        val index = tab.entries.indexOfFirst { it.path == tab.highlight }
        if (index >= 0) {
            tab.scrollPending = false
            // Leave a little context above the item.
            tab.scroll.scrollToItem((index - 2).coerceAtLeast(0))
        }
    }

    Column(
        modifier
            .then(outline)
            .dropTarget(path, pane = tab)
            // Touching a pane makes it the one the toolbar acts on, before the touch is handled.
            .pointerInput(tab) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    model.focus(tab)
                }
            },
    ) {
        if (path != null) Breadcrumbs(model, path)
        if (tab.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        val restricted = path != null && Storage.of(path).isRestricted(context, path)
        if (path != null && restricted) {
            Card(Modifier.fillMaxWidth().padding(8.dp)) {
                Column(Modifier.padding(16.dp)) {
                    Text("Android stops other apps from reading most of this folder.")
                    Button(
                        onClick = {
                            haptics.tap()
                            openSystemFiles(context, path, model.volumes.first().location)?.let { model.message = it }
                        },
                        modifier = Modifier.padding(top = 8.dp),
                    ) { Text("View in system Files") }
                }
            }
        }
        val scroller = remember(tab, model.tree) {
            // The tree scrolls itself.
            if (model.tree) null else DragScroller { tab.scroll.scrollBy(it.y) }
        }
        DisposableEffect(drag, scroller) {
            if (scroller != null) drag?.scrollers?.add(scroller)
            onDispose { drag?.scrollers?.remove(scroller) }
        }
        Box(Modifier.fillMaxSize().onGloballyPositioned { scroller?.coordinates = it }) {
            if (path == null) {
                HomeScreen(model)
            } else {
                fun click(entry: Entry) {
                    haptics.tap()
                    tab.highlight = null
                    if (tab.selection.isNotEmpty()) toggle(tab, entry) else openEntry(model, context, entry)
                }
                fun hold(entry: Entry) {
                    haptics.select()
                    tab.highlight = null
                    if (drag == null) {
                        toggle(tab, entry)
                    } else {
                        // In split view, holding only adds, so that what is held can be dragged.
                        tab.selection = tab.selection + entry.path
                        drag.held = Held(tab.entries.map { it.path }.filter { it in tab.selection }, tab)
                    }
                }
                if (model.tree) {
                    // An item outside the current folder makes its folder current first.
                    fun enter(entry: Entry): Boolean {
                        val folder = Storage.parent(entry.path) ?: return false
                        if (folder == tab.path) return false
                        val listed = tab.branches[folder].orEmpty()
                        model.open(folder)
                        tab.entries = listed
                        return true
                    }
                    TreeView(
                        model,
                        tab,
                        onOpen = { entry ->
                            val at = tab.path.orEmpty()
                            val expanded = generateSequence(at) { if (model.isRoot(it)) null else Storage.parent(it) }
                                .any { it == entry.path }
                            when {
                                entry.isDir && tab.selection.isEmpty() -> {
                                    haptics.tap()
                                    // Tapping an open folder closes it; the volume closes all below it.
                                    val parent = Storage.parent(entry.path)
                                    if (expanded && !model.isRoot(entry.path) && parent != null) model.open(parent)
                                    else model.open(entry.path)
                                }
                                model.isRoot(entry.path) -> Unit
                                tab.selection.isNotEmpty() && enter(entry) -> {
                                    haptics.tap()
                                    tab.selection = setOf(entry.path)
                                }
                                else -> click(entry)
                            }
                        },
                        onSelect = { entry ->
                            if (drag != null && Storage.parent(entry.path) != tab.path) {
                                // Opening its folder now would move the tree from under the finger.
                                haptics.select()
                                drag.held = Held(listOf(entry.path), tab) {
                                    enter(entry)
                                    tab.selection = setOf(entry.path)
                                }
                            } else {
                                hold(entry)
                            }
                        },
                    )
                } else {
                    FileGrid(
                        entries = tab.entries,
                        selection = tab.selection,
                        highlight = tab.highlight,
                        roots = model.volumes.mapTo(HashSet()) { it.location },
                        grid = model.grid,
                        state = tab.scroll,
                        onClick = ::click,
                        onLongClick = ::hold,
                    )
                }
                val empty = tab.error ?: "This folder is empty".takeIf { tab.entries.isEmpty() && !tab.loading }
                if (empty != null && !restricted) {
                    val place = if (model.tree) Alignment.BottomCenter else Alignment.Center
                    Text(empty, Modifier.align(place).padding(32.dp), MaterialTheme.colorScheme.outline)
                }
            }
        }
    }
}

private fun toggle(tab: Tab, entry: Entry) {
    tab.selection = if (entry.path in tab.selection) tab.selection - entry.path else tab.selection + entry.path
}

@Composable
private fun Breadcrumbs(model: FilesViewModel, path: String) {
        val haptics = rememberHaptics()
    val crumbs = generateSequence(path) { if (model.isRoot(it)) null else Storage.parent(it) }.toList().reversed()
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
                folderTitle(model, folder),
                Modifier.dropTarget(folder).clickable {
                    haptics.tap()
                    model.open(folder)
                }.padding(horizontal = 6.dp, vertical = 12.dp),
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

fun folderTitle(model: FilesViewModel, path: String): String =
    model.volumes.firstOrNull { it.location == path }?.name ?: Storage.label(path)
