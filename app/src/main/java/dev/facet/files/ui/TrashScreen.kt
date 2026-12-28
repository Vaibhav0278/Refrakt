package dev.facet.files.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.facet.files.FilesViewModel
import dev.facet.files.core.formatSize
import dev.facet.files.core.shown
import dev.facet.files.storage.Storage
import dev.facet.files.storage.TrashedItem
import java.text.DateFormat
import java.util.Date

@Composable
fun TrashScreen(model: FilesViewModel) {
    val haptics = rememberHaptics()
    val items = model.trashed
    var doomed by remember { mutableStateOf<List<TrashedItem>?>(null) }
    val date = remember { DateFormat.getDateInstance(DateFormat.MEDIUM) }

    Page(
        "Trash",
        onBack = { model.overlay = null },
        actions = {
            if (!items.isNullOrEmpty()) TextButton(onClick = { doomed = items }) { Text("Empty") }
        },
    ) {
        Column(Modifier.fillMaxSize()) {
            Text("Delete new items automatically after", Modifier.padding(start = 16.dp, top = 8.dp))
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(7, 30, 90, 0).forEach { days ->
                    FilterChip(
                        selected = model.trashDays == days,
                        onClick = {
                            haptics.tap()
                            model.chooseTrashDays(days)
                        },
                        label = { Text(if (days == 0) "Never" else "$days days") },
                    )
                }
            }
            Text(
                "Applies to what you delete from now on. Expired items are removed when Refrakt " +
                    "starts. Trash stays on the same drive and takes up space until emptied.",
                Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodySmall,
            )
            if (items == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (items?.isEmpty() == true) Text("Trash is empty", Modifier.padding(24.dp))
            LazyColumn(Modifier.fillMaxSize()) {
                items(items.orEmpty(), key = { "${it.root}/${it.id}" }) { item ->
                    ListItem(
                        headlineContent = { Text(Storage.label(item.original)) },
                        supportingContent = {
                            Text(
                                "${if (item.isDir) "Folder · " else ""}${formatSize(item.size)} · " +
                                    "${date.format(Date(item.deleted))}\nFrom " +
                                    Storage.parent(item.original).orEmpty().shown(),
                            )
                        },
                        trailingContent = {
                            Row {
                                ActionIcon(Icons.Rounded.Restore, "Restore") { model.restore(item) }
                                ActionIcon(Icons.Rounded.DeleteForever, "Delete permanently") { doomed = listOf(item) }
                            }
                        },
                    )
                }
            }
        }
    }

    doomed?.let { list ->
        AlertDialog(
            onDismissRequest = { doomed = null },
            title = { Text("Delete permanently?") },
            text = {
                val what = list.singleOrNull()?.let { "\"${Storage.label(it.original)}\"" } ?: "${list.size} items"
                Text("$what will be gone for good.")
            },
            confirmButton = {
                TextButton(onClick = {
                    haptics.select()
                    model.deleteForever(list)
                    doomed = null
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { doomed = null }) { Text("Cancel") } },
        )
    }
}
