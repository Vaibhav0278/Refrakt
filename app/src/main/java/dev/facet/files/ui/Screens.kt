@file:OptIn(ExperimentalMaterial3Api::class)

package dev.facet.files.ui

import android.graphics.Bitmap
import android.os.Environment
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DataUsage
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.SdStorage
import androidx.compose.material.icons.rounded.Unarchive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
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

@Composable
fun HomeScreen(model: FilesViewModel) {
    val primary = model.volumes.first().path
    val folders = remember {
        listOf(
            Environment.DIRECTORY_DOWNLOADS,
            Environment.DIRECTORY_DCIM,
            Environment.DIRECTORY_PICTURES,
            Environment.DIRECTORY_DOCUMENTS,
            Environment.DIRECTORY_MUSIC,
            Environment.DIRECTORY_MOVIES,
        ).map { File(primary, it) }.filter { it.isDirectory }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        item { Header("Storage") }
        items(model.volumes) { volume ->
            val file = File(volume.path)
            val total = file.totalSpace
            val used = total - file.usableSpace
            ListItem(
                modifier = Modifier.clickable { model.open(volume.path) },
                leadingContent = {
                    Icon(if (volume.path == primary) Icons.Rounded.PhoneAndroid else Icons.Rounded.SdStorage, null)
                },
                headlineContent = { Text(volume.name) },
                supportingContent = {
                    Column {
                        Text("${formatSize(used)} of ${formatSize(total)} used")
                        val fraction = if (total > 0) used.toFloat() / total else 0f
                        LinearProgressIndicator(progress = { fraction }, Modifier.fillMaxWidth().padding(top = 6.dp))
                    }
                },
            )
        }
        item {
            ListItem(
                modifier = Modifier.clickable { model.overlay = Overlay.Largest(primary) },
                leadingContent = { Icon(Icons.Rounded.DataUsage, null) },
                headlineContent = { Text("Find largest files") },
            )
        }
        item { Header("Folders") }
        items(folders) { folder ->
            ListItem(
                modifier = Modifier.clickable { model.open(folder.path) },
                leadingContent = { Icon(Icons.Rounded.Folder, null) },
                headlineContent = { Text(folder.name) },
            )
        }
        if (model.bookmarks.isNotEmpty()) item { Header("Bookmarks") }
        items(model.bookmarks) { path ->
            ListItem(
                modifier = Modifier.clickable { model.open(path) },
                leadingContent = { Icon(Icons.Rounded.Bookmark, null) },
                headlineContent = { Text(File(path).name) },
                supportingContent = { Text(path, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                trailingContent = { TextButton(onClick = { model.toggleBookmark(path) }) { Text("Remove") } },
            )
        }
    }
}

@Composable
private fun Header(text: String) {
    Text(
        text,
        Modifier.padding(start = 16.dp, top = 20.dp, bottom = 4.dp),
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
    Column(Modifier.fillMaxSize()) {
        if (results.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        val note = results.error ?: empty.takeIf { !results.busy && results.entries.isEmpty() }
        if (note != null) Text(note, Modifier.padding(24.dp))
        FileGrid(
            entries = results.entries,
            subtitle = { "${if (it.isDir) "Folder" else formatSize(it.size)} · ${File(it.path).parent}" },
            onClick = { openEntry(model, context, it) },
            // Long press reveals the item in its folder.
            onLongClick = { entry ->
                File(entry.path).parent?.let {
                    model.overlay = null
                    model.open(it)
                }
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
