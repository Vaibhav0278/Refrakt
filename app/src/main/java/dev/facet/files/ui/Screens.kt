@file:OptIn(ExperimentalMaterial3Api::class)

package dev.facet.files.ui

import android.graphics.Bitmap
import android.os.Environment
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DataUsage
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.SdStorage
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Unarchive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.facet.files.FilesViewModel
import dev.facet.files.Overlay
import dev.facet.files.core.Entry
import dev.facet.files.core.Native
import dev.facet.files.core.decodeEntries
import dev.facet.files.core.formatSize
import dev.facet.files.core.withJob
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val SEARCH_LIMIT = 500

@Composable
fun PermissionScreen(onGrant: () -> Unit) {
    Scaffold { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("Facet needs access to your files", style = MaterialTheme.typography.headlineSmall)
            Text("It is a file manager, so it needs storage access to show and change files. It has no internet permission.")
            Button(onClick = onGrant) { Text("Grant access") }
        }
    }
}

private data class Shortcut(
    val label: String,
    val icon: ImageVector,
    val color: Color,
    val detail: String? = null,
    /** Folders are drawn as folder artwork, tools as round badges. */
    val folder: Boolean = true,
    val remove: (() -> Unit)? = null,
    val open: () -> Unit,
)

@Composable
fun HomeScreen(model: FilesViewModel) {
    val primary = model.volumes.first().path
    val haptics = rememberHaptics()
    fun folder(directory: String, label: String, icon: ImageVector, color: Color): Shortcut? {
        val file = File(primary, directory)
        return if (file.isDirectory) Shortcut(label, icon, color) { model.open(file.path) } else null
    }
    val folders = listOfNotNull(
        folder(Environment.DIRECTORY_DOWNLOADS, "Downloads", Icons.Rounded.Download, Accent.blue),
        folder(Environment.DIRECTORY_DCIM, "Camera", Icons.Rounded.PhotoCamera, Accent.teal),
        folder(Environment.DIRECTORY_PICTURES, "Pictures", Icons.Rounded.Image, Accent.green),
        folder(Environment.DIRECTORY_DOCUMENTS, "Documents", Icons.Rounded.Description, Accent.amber),
        folder(Environment.DIRECTORY_MUSIC, "Music", Icons.Rounded.MusicNote, Accent.purple),
        folder(Environment.DIRECTORY_MOVIES, "Movies", Icons.Rounded.Movie, Accent.red),
    )
    val tools = listOf(
        Shortcut("Largest files", Icons.Rounded.DataUsage, Accent.pink, folder = false) { model.overlay = Overlay.Largest(primary) },
        Shortcut("Search", Icons.Rounded.Search, Accent.blue, folder = false) { model.overlay = Overlay.Search(primary) },
    )
    val bookmarks = model.bookmarks.map { path ->
        Shortcut(File(path).name, Icons.Rounded.Bookmark, Accent.amber, path, { model.toggleBookmark(path) }) {
            model.open(path)
        }
    }

    LazyVerticalGrid(
        columns = GridCells.Adaptive(104.dp),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        fun header(text: String) = item(span = { GridItemSpan(maxLineSpan) }) { Header(text) }
        fun shortcuts(list: List<Shortcut>) {
            items(list, span = { GridItemSpan(if (model.homeGrid) 1 else maxLineSpan) }) { shortcut ->
                ShortcutItem(shortcut, model.homeGrid, haptics)
            }
        }

        header("Storage")
        items(model.volumes, span = { GridItemSpan(maxLineSpan) }) { volume ->
            val icon = if (volume.path == primary) Icons.Rounded.PhoneAndroid else Icons.Rounded.SdStorage
            StorageCard(volume.name, volume.path, icon) {
                haptics.tap()
                model.open(volume.path)
            }
        }
        header("Folders")
        shortcuts(folders)
        header("Tools")
        shortcuts(tools)
        if (bookmarks.isNotEmpty()) {
            header("Bookmarks")
            shortcuts(bookmarks)
        }
    }
}

@Composable
private fun StorageCard(name: String, path: String, icon: ImageVector, onClick: () -> Unit) {
    val file = File(path)
    val total = file.totalSpace
    val free = file.usableSpace
    val fraction = if (total > 0) (total - free).toFloat() / total else 0f
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.size(64.dp),
                    color = if (fraction > 0.9f) Accent.red else MaterialTheme.colorScheme.primary,
                    strokeWidth = 6.dp,
                    trackColor = MaterialTheme.colorScheme.outlineVariant,
                )
                Icon(icon, null, Modifier.size(28.dp))
            }
            Column(Modifier.padding(start = 16.dp)) {
                Text(name, style = MaterialTheme.typography.titleMedium)
                Text("${formatSize(free)} free of ${formatSize(total)}", style = MaterialTheme.typography.bodyMedium)
                Text("${(fraction * 100).toInt()}% used", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun ShortcutItem(shortcut: Shortcut, grid: Boolean, haptics: Haptics) {
    val open = {
        haptics.tap()
        shortcut.open()
    }
    val badge: @Composable () -> Unit = {
        if (shortcut.folder) {
            FolderArt(if (grid) 88.dp else 56.dp, shortcut.color, shortcut.icon)
        } else Box(
            Modifier.size(48.dp).background(shortcut.color.copy(alpha = 0.18f), CircleShape),
            contentAlignment = Alignment.Center,
        ) { Icon(shortcut.icon, null, Modifier.size(26.dp), shortcut.color) }
    }
    val remove: @Composable () -> Unit = {
        shortcut.remove?.let { action -> ActionIcon(Icons.Rounded.Close, "Remove bookmark", action) }
    }
    // Folder artwork stands on its own in the grid, without a card behind it.
    val colors =
        if (grid && shortcut.folder) CardDefaults.cardColors(containerColor = Color.Transparent)
        else CardDefaults.cardColors()
    Card(onClick = open, modifier = Modifier.fillMaxWidth(), colors = colors) {
        if (grid) {
            Box(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.fillMaxWidth().padding(vertical = 14.dp, horizontal = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    badge()
                    Text(
                        shortcut.label,
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(Modifier.align(Alignment.TopEnd)) { remove() }
            }
        } else {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                badge()
                Column(Modifier.weight(1f).padding(start = 16.dp)) {
                    Text(shortcut.label, style = MaterialTheme.typography.titleMedium)
                    shortcut.detail?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                remove()
            }
        }
    }
}

@Composable
private fun Header(text: String) {
    Text(
        text,
        Modifier.padding(start = 4.dp, top = 8.dp),
        MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.titleSmall,
    )
}

/** A full-screen page with a back button. */
@Composable
private fun Page(
    title: String,
    onBack: () -> Unit,
    actions: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    BackHandler(onBack = onBack)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { ActionIcon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", onBack) },
                actions = { actions() },
            )
        },
    ) { padding -> Box(Modifier.fillMaxSize().padding(padding)) { content() } }
}

private data class Results(val entries: List<Entry> = emptyList(), val busy: Boolean = false, val error: String? = null)

private suspend fun results(load: suspend () -> ByteArray): Results = try {
    Results(decodeEntries(load()))
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Results(error = e.message)
}

@Composable
private fun ResultList(model: FilesViewModel, results: Results, empty: String) {
    val context = LocalContext.current
    val haptics = rememberHaptics()
    Column(Modifier.fillMaxSize()) {
        if (results.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        val note = results.error ?: empty.takeIf { !results.busy && results.entries.isEmpty() }
        if (note != null) Text(note, Modifier.padding(24.dp))
        FileGrid(
            entries = results.entries,
            roots = model.volumes.mapTo(HashSet()) { it.path },
            subtitle = { "${if (it.isDir) "Folder" else formatSize(it.size)} · ${File(it.path).parent}" },
            onClick = {
                haptics.tap()
                openEntry(model, context, it)
            },
            // Long press reveals the item in its folder.
            onLongClick = { entry ->
                haptics.select()
                model.overlay = null
                model.reveal(entry.path)
            },
        )
    }
}

@Composable
fun SearchScreen(model: FilesViewModel, root: String) {
    var query by rememberSaveable { mutableStateOf("") }
    val found by produceState(Results(), query, root) {
        if (query.isBlank()) {
            value = Results()
            return@produceState
        }
        value = Results(busy = true)
        delay(300)
        value = results { withJob { Native.search(root, query, model.showHidden, SEARCH_LIMIT, it) } }
    }
    Page("Search ${File(root).name}", onBack = { model.overlay = null }) {
        Column {
            TextField(
                query,
                { query = it },
                Modifier.fillMaxWidth(),
                placeholder = { Text("File or folder name") },
                singleLine = true,
            )
            if (found.entries.size >= SEARCH_LIMIT) Text("Showing the first $SEARCH_LIMIT matches", Modifier.padding(8.dp))
            ResultList(model, found, if (query.isBlank()) "Long press a result to open its folder" else "No matches")
        }
    }
}

@Composable
fun LargestScreen(model: FilesViewModel, root: String) {
    val found by produceState(Results(busy = true), root) {
        value = results { withJob { Native.largestFiles(root, 100, it) } }
    }
    Page("Largest files", onBack = { model.overlay = null }) { ResultList(model, found, "No files found") }
}

@Composable
fun ArchiveScreen(model: FilesViewModel, archive: Entry) {
    val found by produceState(Results(busy = true), archive.path) {
        value = results { withContext(Dispatchers.IO) { Native.zipEntries(archive.path) } }
    }
    Page(
        archive.name,
        onBack = { model.overlay = null },
        actions = { ActionIcon(Icons.Rounded.Unarchive, "Extract") { model.extract(archive.path) } },
    ) {
        Column {
            if (found.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            found.error?.let { Text(it, Modifier.padding(24.dp)) }
            LazyColumn(Modifier.fillMaxSize()) {
                items(found.entries) { entry ->
                    ListItem(
                        headlineContent = { Text(entry.name) },
                        supportingContent = { Text(if (entry.isDir) "Folder" else formatSize(entry.size)) },
                    )
                }
            }
        }
    }
}

@Composable
fun ImageScreen(model: FilesViewModel, entry: Entry) {
    var scale by remember(entry.path) { mutableFloatStateOf(1f) }
    var offset by remember(entry.path) { mutableStateOf(Offset.Zero) }
    val context = LocalContext.current
    val bitmap by produceState<Result<Bitmap?>?>(null, entry.path) {
        value = withContext(Dispatchers.IO) { runCatching { decodeSampled(entry.path, 4096) } }
    }
    Page(
        entry.name,
        onBack = { model.overlay = null },
        actions = {
            TextButton(onClick = { openExternally(context, entry)?.let { model.message = it } }) { Text("Open with") }
        },
    ) {
        Box(
            Modifier.fillMaxSize().pointerInput(entry.path) {
                detectTransformGestures { _, pan, zoom, _ ->
                    scale = (scale * zoom).coerceIn(1f, 8f)
                    offset = if (scale == 1f) Offset.Zero else offset + pan
                }
            },
            contentAlignment = Alignment.Center,
        ) {
            val result = bitmap
            val image = result?.getOrNull()
            when {
                image != null -> Image(
                    image.asImageBitmap(),
                    entry.name,
                    Modifier.fillMaxSize().graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    },
                )
                result != null -> Text("Cannot display this image")
                else -> Text("Loading…")
            }
        }
    }
}

@Composable
fun TextScreen(model: FilesViewModel, editor: Overlay.Text) {
    val changed = model.editorText != editor.original
    var confirmDiscard by remember { mutableStateOf(false) }
    // Drop the prompt if a save lands while it is open.
    LaunchedEffect(changed) { if (!changed) confirmDiscard = false }
    Page(
        (if (changed) "• " else "") + editor.entry.name,
        onBack = { if (changed) confirmDiscard = true else model.overlay = null },
        actions = { if (changed) ActionIcon(Icons.Rounded.Check, "Save", model::saveText) },
    ) {
        TextField(
            model.editorText,
            { model.editorText = it },
            Modifier.fillMaxSize().imePadding(),
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        )
    }
    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard changes?") },
            confirmButton = { TextButton(onClick = { model.overlay = null }) { Text("Discard") } },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Keep editing") } },
        )
    }
}
