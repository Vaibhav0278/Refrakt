@file:OptIn(ExperimentalMaterial3Api::class)

package dev.facet.files.ui

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import dev.facet.files.FilesViewModel
import dev.facet.files.core.Entry
import dev.facet.files.storage.Storage
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** PdfRenderer allows one open page at a time and is not thread safe. */
private class PdfDocument(path: String) {
    private val descriptor = Storage.of(path).openDescriptor(path)
    private val renderer = try {
        synchronized(PdfLock) { PdfRenderer(descriptor) }
    } catch (e: Exception) {
        descriptor.close()
        throw e
    }
    private var closed = false
    val pages = renderer.pageCount

    /** Null once the viewer has been closed. */
    fun render(index: Int, width: Int): Bitmap? = synchronized(PdfLock) {
        if (closed) null else drawPage(index, width)
    }

    private fun drawPage(index: Int, width: Int): Bitmap =
        renderer.openPage(index).use { page ->
            val height = (width.toLong() * page.height / page.width).toInt().coerceIn(1, width * 4)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            // Pages are transparent where nothing is drawn.
            bitmap.eraseColor(android.graphics.Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            bitmap
        }

    fun close() = synchronized(PdfLock) {
        if (!closed) {
            closed = true
            renderer.close()
            descriptor.close()
        }
    }
}

private data class Match(val page: Int, val start: Int, val length: Int)

/** A selection within one page, from where the finger went down to where it is. */
private data class Selection(val page: Int, val from: Int, val to: Int) {
    val range get() = minOf(from, to)..maxOf(from, to)
}

private enum class Sheet { PAGES, MARKS }

@Composable
fun PdfScreen(model: FilesViewModel, entry: Entry) {
    val context = LocalContext.current
    val opened by produceState<Result<PdfDocument>?>(null, entry.path) {
        value = withContext(Dispatchers.IO) { runCatching { PdfDocument(entry.path) } }
    }
    val document = opened?.getOrNull()
    DisposableEffect(document) { onDispose { document?.close() } }
    val reader = remember(entry.path) { PdfText(context.applicationContext, entry.path) }
    // Closing waits for a page being read, so not on the main thread.
    DisposableEffect(reader) { onDispose { thread { reader.close() } } }

    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val list = rememberLazyListState()
    val current = list.firstVisibleItemIndex
    var marks by remember(entry.path) { mutableStateOf(model.pdfMarks(entry.path)) }
    var sheet by remember { mutableStateOf<Sheet?>(null) }
    var menu by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var matches by remember { mutableStateOf<List<Match>>(emptyList()) }
    var chosen by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf("") }
    var selection by remember { mutableStateOf<Selection?>(null) }

    fun jump(page: Int, down: Float = 0f) {
        scope.launch {
            list.scrollToItem(page)
            if (down > 0f) {
                val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == page } ?: return@launch
                val view = list.layoutInfo.viewportSize.height
                list.scrollToItem(page, (down * item.size - view / 3).toInt().coerceAtLeast(0))
            }
        }
    }

    fun show(index: Int) {
        val match = matches.getOrNull(index) ?: return
        chosen = index
        scope.launch {
            val page = withContext(Dispatchers.IO) { runCatching { reader.page(match.page) } }.getOrNull()
            jump(match.page, if (page != null && page.hasBox(match.start)) page.top(match.start) else 0f)
        }
    }

    // Searches as you type, adding results page by page.
    LaunchedEffect(query, searching, document) {
        matches = emptyList()
        chosen = 0
        status = ""
        if (!searching || query.isBlank() || document == null) return@LaunchedEffect
        delay(400)
        var found = emptyList<Match>()
        var anyText = false
        for (index in 0 until document.pages) {
            status = "Searching page ${index + 1}…"
            val page = withContext(Dispatchers.IO) { runCatching { reader.page(index) } }
            val text = page.getOrNull()?.text
            if (text == null) {
                status = "Some pages could not be read"
                continue
            }
            if (text.isNotBlank()) anyText = true
            val flat = text.replace('\n', ' ')
            var at = flat.indexOf(query, 0, ignoreCase = true)
            if (at < 0) continue
            val first = found.isEmpty()
            val more = ArrayList(found)
            while (at >= 0 && more.size < 5000) {
                more.add(Match(index, at, query.length))
                at = flat.indexOf(query, at + query.length, ignoreCase = true)
            }
            found = more
            matches = found
            if (first) show(0)
        }
        status = when {
            !anyText -> "No searchable text. This may be a scanned document."
            found.isEmpty() -> "Not found"
            else -> ""
        }
    }

    val title =
        if (document == null) entry.label
        else "${current + 1} / ${document.pages} · ${entry.label}"

    Page(
        title,
        onBack = {
            when {
                selection != null -> selection = null
                searching -> searching = false
                else -> model.overlay = null
            }
        },
        actions = {
            if (document != null) {
                ActionIcon(Icons.Rounded.Search, "Search") { searching = !searching }
                ActionIcon(Icons.Rounded.GridView, "Pages") { sheet = Sheet.PAGES }
                val marked = current in marks
                ActionIcon(
                    if (marked) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                    if (marked) "Remove bookmark" else "Bookmark this page",
                ) {
                    marks = if (marked) marks - current else marks + current
                    model.savePdfMarks(entry.path, marks)
                }
            }
            ActionIcon(Icons.Rounded.MoreVert, "More") { menu = true }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Bookmarks") }, onClick = {
                    haptics.tap()
                    menu = false
                    sheet = Sheet.MARKS
                })
                DropdownMenuItem(text = { Text("Open with") }, onClick = {
                    haptics.tap()
                    menu = false
                    openExternally(context, entry)?.let { model.message = it }
                })
            }
        },
    ) {
        Column(Modifier.fillMaxSize()) {
            if (searching) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        query, { query = it }, Modifier.weight(1f),
                        label = { Text("Search in document") }, singleLine = true,
                    )
                    Text(if (matches.isEmpty()) "" else "${chosen + 1}/${matches.size}", Modifier.padding(horizontal = 6.dp))
                    ActionIcon(Icons.Rounded.KeyboardArrowUp, "Previous") {
                        if (matches.isNotEmpty()) show((chosen + matches.size - 1) % matches.size)
                    }
                    ActionIcon(Icons.Rounded.KeyboardArrowDown, "Next") {
                        if (matches.isNotEmpty()) show((chosen + 1) % matches.size)
                    }
                }
                if (status.isNotEmpty()) {
                    Text(status, Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.bodySmall)
                }
            }

            var zoom by remember { mutableFloatStateOf(1f) }
            var shift by remember { mutableFloatStateOf(0f) }
            var selecting by remember { mutableStateOf(false) }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                val screen = constraints.maxWidth
                // Sharper than the screen, so that zoomed text stays readable.
                val renderWidth = (screen * 3 / 2).coerceIn(1, 2048)
                // Room to scroll the first and last pages back into view when zoomed.
                val margin = with(LocalDensity.current) {
                    (constraints.maxHeight * (zoom - 1f) / (2f * zoom)).toDp()
                }
                when {
                    opened == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                    document == null -> Text(
                        "Cannot open this PDF. It may be damaged or protected by a password.",
                        Modifier.align(Alignment.Center).padding(32.dp),
                    )
                    else -> LazyColumn(
                        state = list,
                        contentPadding = PaddingValues(vertical = margin),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxSize()
                            // Two fingers zoom. One finger still scrolls, and also pans sideways when zoomed.
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false)
                                    do {
                                        val event = awaitPointerEvent(PointerEventPass.Initial)
                                        val pinching = event.changes.count { it.pressed } > 1
                                        if (pinching || (zoom > 1f && !selecting)) {
                                            if (pinching) zoom = (zoom * event.calculateZoom()).coerceIn(1f, 4f)
                                            val limit = screen * (zoom - 1f) / 2f
                                            shift = (shift + event.calculatePan().x).coerceIn(-limit, limit)
                                        }
                                        if (pinching) {
                                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                                        }
                                    } while (event.changes.any { it.pressed })
                                }
                            }
                            .graphicsLayer {
                                scaleX = zoom
                                scaleY = zoom
                                translationX = shift
                            },
                    ) {
                        items(document.pages) { index ->
                            SelectablePage(
                                document, reader, index, renderWidth,
                                matches = matches.filter { it.page == index },
                                current = matches.getOrNull(chosen),
                                selection = selection?.takeIf { it.page == index },
                                onSelect = { selection = it },
                                onSelecting = { selecting = it },
                                onNoText = { model.message = "This page has no selectable text. It may be a scan." },
                            )
                        }
                    }
                }
            }

            selection?.let { selected ->
                Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = {
                        haptics.tap()
                        selection = null
                    }) { Text("Cancel") }
                    TextButton(onClick = {
                        haptics.tap()
                        scope.launch {
                            val page = withContext(Dispatchers.IO) { runCatching { reader.page(selected.page) } }
                            page.getOrNull()?.let {
                                val range = selected.range
                                clipboard.setText(AnnotatedString(it.text.substring(range.first, range.last + 1)))
                                model.message = "Copied"
                                selection = null
                            }
                        }
                    }) { Text("Copy") }
                }
            }
        }
    }

    if (document != null) {
        when (sheet) {
            Sheet.PAGES -> ModalBottomSheet(onDismissRequest = { sheet = null }) {
                LazyVerticalGrid(
                    GridCells.Adaptive(100.dp),
                    state = rememberLazyGridState(current),
                    contentPadding = PaddingValues(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(document.pages) { index ->
                        Column(
                            Modifier.clickable {
                                haptics.tap()
                                sheet = null
                                jump(index)
                            },
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            PdfPage(document, index, 200)
                            Text(
                                "${index + 1}" + if (index in marks) " ★" else "",
                                color = if (index == current) MaterialTheme.colorScheme.primary else Color.Unspecified,
                            )
                        }
                    }
                }
            }
            Sheet.MARKS -> ModalBottomSheet(onDismissRequest = { sheet = null }) {
                val outline by produceState<Result<List<Heading>>?>(null, reader) {
                    value = withContext(Dispatchers.IO) { runCatching { reader.outline() } }
                }
                LazyColumn(Modifier.navigationBarsPadding()) {
                    item { Box(Modifier.padding(horizontal = 16.dp)) { Header("Your bookmarks") } }
                    if (marks.isEmpty()) {
                        item { Text("Tap the bookmark button to mark a page.", Modifier.padding(16.dp)) }
                    }
                    items(marks.sorted()) { page ->
                        ListItem(
                            headlineContent = { Text("Page ${page + 1}") },
                            trailingContent = {
                                ActionIcon(Icons.Rounded.Close, "Remove bookmark") {
                                    marks = marks - page
                                    model.savePdfMarks(entry.path, marks)
                                }
                            },
                            modifier = Modifier.clickable {
                                haptics.tap()
                                sheet = null
                                jump(page)
                            },
                        )
                    }
                    item { Box(Modifier.padding(horizontal = 16.dp)) { Header("Contents") } }
                    val headings = outline?.getOrNull()
                    if (headings.isNullOrEmpty()) {
                        item {
                            Text(
                                if (outline == null) "Reading…" else "This document has no table of contents.",
                                Modifier.padding(16.dp),
                            )
                        }
                    }
                    items(headings.orEmpty()) { heading ->
                        ListItem(
                            headlineContent = { Text(heading.title) },
                            supportingContent = { Text("Page ${heading.page + 1}") },
                            modifier = Modifier.padding(start = (heading.depth * 16).dp).clickable {
                                haptics.tap()
                                sheet = null
                                jump(heading.page)
                            },
                        )
                    }
                }
            }
            null -> {}
        }
    }
}

/** A page with search hits and the selection drawn over it. Hold, then drag, to select text. */
@Composable
private fun SelectablePage(
    document: PdfDocument,
    reader: PdfText,
    index: Int,
    width: Int,
    matches: List<Match>,
    current: Match?,
    selection: Selection?,
    onSelect: (Selection?) -> Unit,
    onSelecting: (Boolean) -> Unit,
    onNoText: () -> Unit,
) {
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    // Read only when there is something to draw or select.
    var text by remember(reader, index) { mutableStateOf<PageText?>(null) }
    LaunchedEffect(reader, index, matches.isNotEmpty() || selection != null) {
        if (text == null && (matches.isNotEmpty() || selection != null)) {
            text = withContext(Dispatchers.IO) { runCatching { reader.page(index) } }.getOrNull()
        }
    }
    val colors = MaterialTheme.colorScheme

    Box(
        Modifier.pointerInput(reader, index) {
            var anchor = -1
            var point = Offset.Zero

            fun characterAt(page: PageText) = page.nearest(point.x / size.width, point.y / size.height)

            detectDragGesturesAfterLongPress(
                onDragStart = { start ->
                    haptics.select()
                    point = start
                    anchor = -1
                    onSelecting(true)
                    scope.launch {
                        val page = text
                            ?: withContext(Dispatchers.IO) { runCatching { reader.page(index) } }.getOrNull()
                        text = page
                        val at = page?.let { characterAt(it) } ?: -1
                        if (at < 0) {
                            onNoText()
                        } else {
                            // Begin with the word under the finger.
                            var from = at
                            var to = at
                            while (from > 0 && !page!!.text[from - 1].isWhitespace()) from--
                            while (to < page!!.text.lastIndex && !page.text[to + 1].isWhitespace()) to++
                            anchor = from
                            onSelect(Selection(index, from, to))
                        }
                    }
                },
                onDrag = { change, _ ->
                    change.consume()
                    point = change.position
                    val page = text
                    if (page != null && anchor >= 0) {
                        val at = characterAt(page)
                        if (at >= 0) onSelect(Selection(index, anchor, at))
                    }
                },
                onDragEnd = {
                    onSelecting(false)
                },
                onDragCancel = {
                    onSelecting(false)
                },
            )
        },
    ) {
        PdfPage(document, index, width)
        val page = text
        if (page != null && (matches.isNotEmpty() || selection != null)) {
            Canvas(Modifier.matchParentSize()) {
                fun mark(range: IntRange, color: Color) {
                    for (i in range) {
                        if (i !in page.text.indices || !page.hasBox(i)) continue
                        drawRect(
                            color,
                            Offset(page.left(i) * size.width, page.top(i) * size.height),
                            Size(
                                (page.right(i) - page.left(i)) * size.width,
                                (page.bottom(i) - page.top(i)) * size.height,
                            ),
                        )
                    }
                }
                matches.forEach {
                    val color = if (it == current) Color(0x99FF8F00) else Color(0x66FFEB3B)
                    mark(it.start until it.start + it.length, color)
                }
                selection?.let { mark(it.range, colors.primary.copy(alpha = 0.35f)) }
            }
        }
    }
}

@Composable
private fun PdfPage(document: PdfDocument, index: Int, width: Int) {
    val page by produceState<Result<Bitmap?>?>(null, document, index, width) {
        value = withContext(Dispatchers.IO) { runCatching { document.render(index, width) } }
    }
    val bitmap = page?.getOrNull()
    if (bitmap != null) {
        Image(
            bitmap.asImageBitmap(),
            "Page ${index + 1}",
            Modifier.fillMaxWidth().aspectRatio(bitmap.width.toFloat() / bitmap.height),
        )
    } else {
        Surface(color = Color.White) {
            Box(Modifier.fillMaxWidth().aspectRatio(0.71f).background(Color.White), contentAlignment = Alignment.Center) {
                if (page == null) CircularProgressIndicator()
                else Text("Page ${index + 1} could not be shown", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
