package dev.facet.files.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.facet.files.FilesViewModel
import dev.facet.files.core.Conflict
import dev.facet.files.core.Entry
import dev.facet.files.core.formatSize
import dev.facet.files.core.shown
import dev.facet.files.storage.Storage
import kotlin.coroutines.cancellation.CancellationException

sealed interface BrowserDialog {
    data object Create : BrowserDialog
    data object PasteConflict : BrowserDialog
    data class DropConflict(val paths: List<String>, val dest: String, val moving: Boolean) : BrowserDialog
    data class Rename(val entry: Entry) : BrowserDialog
    data class BatchRename(val entries: List<Entry>) : BrowserDialog
    data class Delete(val paths: List<String>) : BrowserDialog
    data class Compress(val paths: List<String>) : BrowserDialog
    data class Properties(val entry: Entry) : BrowserDialog
}

@Composable
fun BrowserDialogs(model: FilesViewModel, dialog: BrowserDialog, close: () -> Unit) {
    val haptics = rememberHaptics()
    when (dialog) {
        BrowserDialog.Create -> {
            var name by remember { mutableStateOf("") }
            fun create(isDir: Boolean) {
                model.create(name, isDir)
                close()
            }
            AlertDialog(
                onDismissRequest = close,
                title = { Text("New") },
                text = { OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true) },
                confirmButton = {
                    Row {
                        TextButton(onClick = { create(false) }, enabled = name.isNotBlank()) { Text("File") }
                        TextButton(onClick = { create(true) }, enabled = name.isNotBlank()) { Text("Folder") }
                    }
                },
                dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
            )
        }

        is BrowserDialog.Rename -> NameDialog("Rename", dialog.entry.name, close) {
            model.rename(dialog.entry.path, it)
        }

        is BrowserDialog.BatchRename -> BatchRenameDialog(dialog.entries, close, model::renameMany)

        is BrowserDialog.Compress -> {
            val base = dialog.paths.singleOrNull()?.let { Storage.name(it).substringBeforeLast('.') } ?: "archive"
            NameDialog("Compress to", "$base.zip", close) { model.compress(dialog.paths, it) }
        }

        is BrowserDialog.Delete -> {
            val canTrash = remember(dialog.paths) { model.canTrash(dialog.paths) }
            val what = dialog.paths.singleOrNull()?.let { "\"${Storage.label(it)}\"" } ?: "${dialog.paths.size} items"
            fun permanently() {
                haptics.select()
                model.delete(dialog.paths)
                close()
            }
            AlertDialog(
                onDismissRequest = close,
                title = { Text(if (canTrash) "Delete?" else "Delete permanently?") },
                text = {
                    val kept = when (model.trashDays) {
                        0 -> "until you delete it from there"
                        else -> "for ${model.trashDays} days"
                    }
                    Text(
                        if (canTrash) "$what can go to Trash, where it stays $kept and still takes up space."
                        else "$what cannot go to Trash from here. It will be deleted and this cannot be undone.",
                    )
                },
                confirmButton = {
                    if (canTrash) {
                        TextButton(onClick = {
                            haptics.select()
                            model.trash(dialog.paths)
                            close()
                        }) { Text("Move to Trash") }
                    } else {
                        TextButton(onClick = ::permanently) { Text("Delete") }
                    }
                },
                dismissButton = {
                    Row {
                        if (canTrash) TextButton(onClick = ::permanently) { Text("Delete permanently") }
                        TextButton(onClick = close) { Text("Cancel") }
                    }
                },
            )
        }

        BrowserDialog.PasteConflict -> ConflictDialog(close) { model.paste(it) }

        is BrowserDialog.DropConflict -> ConflictDialog(close) {
            model.transfer(dialog.paths, dialog.dest, dialog.moving, it)
        }

        is BrowserDialog.Properties -> PropertiesDialog(dialog.entry, close)
    }
}

@Composable
private fun ConflictDialog(close: () -> Unit, resolve: (Conflict) -> Unit) {
    val haptics = rememberHaptics()
    fun choose(conflict: Conflict) {
        haptics.tap()
        resolve(conflict)
        close()
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Some names already exist") },
        text = {
            Column {
                TextButton(onClick = { choose(Conflict.KEEP_BOTH) }) { Text("Keep both") }
                TextButton(onClick = { choose(Conflict.OVERWRITE) }) { Text("Replace files, merge folders") }
                TextButton(onClick = { choose(Conflict.SKIP) }) { Text("Skip existing files") }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
    )
}

@Composable
private fun NameDialog(title: String, initial: String, close: () -> Unit, submit: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(title) },
        text = { OutlinedTextField(name, { name = it }, singleLine = true) },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank(),
                onClick = {
                    submit(name)
                    close()
                },
            ) { Text("OK") }
        },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
    )
}

private suspend fun attempt(block: suspend () -> String): String = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    e.message ?: "Unavailable"
}

/** Closing the dialog cancels the coroutines, and with them the native jobs. */
@Composable
private fun PropertiesDialog(entry: Entry, close: () -> Unit) {
    val size by produceState("Calculating…", entry.path) {
        value = attempt {
            val (bytes, files, folders) = Storage.of(entry.path).stats(entry.path)
            formatSize(bytes) + if (entry.isDir) " in $files files, $folders folders" else " ($bytes bytes)"
        }
    }
    var wantHash by remember { mutableStateOf(false) }
    val hash by produceState<String?>(null, wantHash) {
        if (wantHash) {
            value = "Calculating…"
            value = attempt { Storage.of(entry.path).sha256(entry.path) }
        }
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(entry.label) },
        text = {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Location: ${Storage.parent(entry.path).orEmpty().shown()}")
                    Text("Size: $size")
                    Text("Modified: ${formatDate(entry.modified)}")
                    hash?.let { Text("SHA-256: $it") }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Close") } },
        dismissButton = {
            if (!entry.isDir && !wantHash) TextButton(onClick = { wantHash = true }) { Text("SHA-256") }
        },
    )
}
