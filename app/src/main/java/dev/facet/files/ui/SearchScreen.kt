package dev.facet.files.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.facet.files.FilesViewModel
import dev.facet.files.core.Entry
import dev.facet.files.core.FileKind
import dev.facet.files.core.kind
import dev.facet.files.storage.Storage
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val LIMIT = 2000

private enum class TypeFilter(val label: String, val kinds: Set<FileKind>) {
    ALL("All", FileKind.entries.toSet()),
    FOLDERS("Folders", setOf(FileKind.FOLDER)),
    IMAGES("Images", setOf(FileKind.IMAGE)),
    VIDEOS("Videos", setOf(FileKind.VIDEO)),
    AUDIO("Audio", setOf(FileKind.AUDIO)),
    DOCUMENTS("Documents", setOf(FileKind.TEXT, FileKind.PDF)),
    ARCHIVES("Archives", setOf(FileKind.ARCHIVE)),
    APPS("Apps", setOf(FileKind.APK)),
}

private enum class Order(val label: String, val comparator: Comparator<Entry>?) {
    FOUND("Nearest", null),
    NAME("Name", compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }),
    SIZE("Largest", compareByDescending { it.size }),
    NEWEST("Newest", compareByDescending { it.modified }),
}

@Composable
private fun <T> Chips(options: List<T>, selected: T, label: (T) -> String, choose: (T) -> Unit) {
    val haptics = rememberHaptics()
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach {
            FilterChip(
                selected = it == selected,
                onClick = {
                    haptics.tap()
                    choose(it)
                },
                label = { Text(label(it)) },
            )
        }
    }
}

@Composable
fun SearchScreen(model: FilesViewModel, root: String) {
    var query by rememberSaveable { mutableStateOf("") }
    var type by rememberSaveable { mutableStateOf(TypeFilter.ALL) }
    var order by rememberSaveable { mutableStateOf(Order.FOUND) }
    var found by remember { mutableStateOf(emptyList<Entry>()) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    var running by remember { mutableStateOf<Job?>(null) }
    val rules = model.searchExclusions

    // Type and sort only change what is shown, so they are not keys here.
    LaunchedEffect(query, root, rules, model.showHidden) {
        found = emptyList()
        note = null
        busy = query.isNotBlank()
        if (!busy) return@LaunchedEffect
        delay(300)
        coroutineScope {
            running = launch {
                try {
                    val excluded = rules.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    Storage.of(root).search(root, query, model.showHidden, excluded, LIMIT).collect {
                        found = found + it.entries
                        if (it.truncated) note = "Stopped at $LIMIT matches"
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    note = e.message
                }
            }
        }
        busy = false
    }

    val shown = remember(found, type, order) {
        val matching = found.filter { it.kind in type.kinds }
        order.comparator?.let { matching.sortedWith(it) } ?: matching
    }

    Page("Search ${Storage.label(root)}", onBack = { model.overlay = null }) {
        Column {
            TextField(
                query,
                { query = it },
                Modifier.fillMaxWidth(),
                placeholder = { Text("File or folder name") },
                singleLine = true,
            )
            Chips(TypeFilter.entries, type, { it.label }) { type = it }
            Chips(Order.entries, order, { it.label }) { order = it }
            TextField(
                rules,
                model::chooseSearchExclusions,
                Modifier.fillMaxWidth(),
                label = { Text("Skip these folders (comma separated)") },
                singleLine = true,
            )
            if (query.isNotBlank()) {
                Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${shown.size} shown" + (note?.let { " · $it" } ?: ""),
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    if (busy) {
                        TextButton(onClick = {
                            running?.cancel()
                            note = "Stopped"
                        }) { Text("Stop") }
                    }
                }
            }
            val empty = if (query.isBlank()) "Long press a result to open its folder" else "No matches"
            ResultList(model, Results(shown, busy), empty)
        }
    }
}
