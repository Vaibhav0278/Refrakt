package dev.facet.files.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.facet.files.FilesViewModel
import dev.facet.files.core.Entry
import dev.facet.files.core.Native
import dev.facet.files.core.decodeEntries
import dev.facet.files.core.formatSize
import dev.facet.files.core.shown
import dev.facet.files.core.withJob
import kotlin.coroutines.cancellation.CancellationException

/** Order matches `compare::Kind` in Rust. */
private enum class Kind { ONLY_LEFT, ONLY_RIGHT, LEFT_NEWER, RIGHT_NEWER, DIFFERS, CLASH }

private data class Difference(val path: String, val kind: Kind, val left: Entry?, val right: Entry?)

private data class Comparison(val differences: List<Difference>, val same: Long, val unreadable: Long)

private fun decode(bytes: ByteArray): Comparison {
    val entries = decodeEntries(bytes)
    val differences = entries.dropLast(2).chunked(2).map { (left, right) ->
        // A leading minus says that this side does not have the item.
        fun side(entry: Entry) = entry.takeUnless { it.name.startsWith("-") }
        Difference(left.path, Kind.entries[left.name.removePrefix("-").toInt()], side(left), side(right))
    }
    return Comparison(differences, entries[entries.size - 2].size, entries.last().size)
}

/** One difference, seen from the direction of copying. */
private class Line(difference: Difference, reversed: Boolean) {
    val path = difference.path
    val source = if (reversed) difference.right else difference.left
    val target = if (reversed) difference.left else difference.right
    private val kind = difference.kind
    private val missing = kind == (if (reversed) Kind.ONLY_RIGHT else Kind.ONLY_LEFT)
    private val extra = kind == (if (reversed) Kind.ONLY_LEFT else Kind.ONLY_RIGHT)
    private val newer = kind == (if (reversed) Kind.RIGHT_NEWER else Kind.LEFT_NEWER)
    private val older = kind == (if (reversed) Kind.LEFT_NEWER else Kind.RIGHT_NEWER)

    val selectable = !extra && kind != Kind.CLASH
    /** Missing or modified: what is picked unless the user says otherwise. */
    val suggested = missing || newer || kind == Kind.DIFFERS

    val status = when {
        missing -> "Missing in the destination"
        extra -> "Only in the destination. Left as it is."
        newer -> "Newer here: replaces the destination"
        older -> "Older here: the destination is newer"
        kind == Kind.DIFFERS -> "Different, same time"
        else -> "A file on one side, a folder on the other. Left as it is."
    }

    private fun describe(entry: Entry) =
        if (entry.isDir) "folder" else "${formatSize(entry.size)}, ${formatDate(entry.modified)}"

    val detail = listOfNotNull(
        source?.let { "From: ${describe(it)}" },
        target?.let { "To: ${describe(it)}" },
    ).joinToString("\n")

    /** What the engine expects to find at the destination; see compare.rs. */
    val item: String
        get() {
            val expected = target
            return when {
                expected != null -> "${expected.size}:${expected.modified}:$path"
                source?.isDir == true -> "-2:0:$path"
                else -> "-1:0:$path"
            }
        }
}

@Composable
fun CompareScreen(model: FilesViewModel, left: String, right: String) {
    val haptics = rememberHaptics()
    var reversed by remember { mutableStateOf(false) }
    var byContent by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    val result by produceState<Result<Comparison>?>(null, left, right, byContent) {
        value = null
        value = try {
            Result.success(withJob { decode(Native.compare(left, right, byContent, it)) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    val comparison = result?.getOrNull()
    val rows = remember(comparison, reversed) { comparison?.differences.orEmpty().map { Line(it, reversed) } }
    var picked by remember(rows) {
        mutableStateOf(rows.filter { it.selectable && it.suggested }.mapTo(HashSet()) { it.path } as Set<String>)
    }
    val from = if (reversed) right else left
    val to = if (reversed) left else right

    Page("Compare folders", onBack = { model.overlay = null }) {
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.padding(horizontal = 16.dp)) {
                Text("From: ${from.shown()}", style = MaterialTheme.typography.bodySmall)
                Text("To: ${to.shown()}", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(reversed, {
                        haptics.tap()
                        reversed = !reversed
                    }, label = { Text("Swap direction") })
                    FilterChip(byContent, {
                        haptics.tap()
                        byContent = !byContent
                    }, label = { Text("Compare contents") })
                }
                comparison?.let {
                    Text(
                        "${it.differences.size} differences, ${it.same} identical" +
                            if (it.unreadable > 0) ", ${it.unreadable} folders could not be read and were skipped" else "",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            when {
                result == null -> {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("Comparing…", Modifier.padding(16.dp))
                }
                comparison == null -> Text(
                    result?.exceptionOrNull()?.message ?: "Could not compare these folders",
                    Modifier.padding(16.dp),
                    MaterialTheme.colorScheme.error,
                )
                else -> {
                    LazyColumn(Modifier.weight(1f)) {
                        items(rows, key = { it.path }) { row ->
                            val checked = row.path in picked
                            val flip = {
                                haptics.tap()
                                picked = if (checked) picked - row.path else picked + row.path
                            }
                            ListItem(
                                headlineContent = { Text(row.path.shown()) },
                                supportingContent = { Text("${row.status}\n${row.detail}") },
                                trailingContent = {
                                    if (row.selectable) Checkbox(checked, { flip() })
                                },
                                modifier = Modifier.clickable(enabled = row.selectable) { flip() },
                            )
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth().navigationBarsPadding().padding(8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = {
                            haptics.tap()
                            picked =
                                if (picked.isEmpty()) rows.filter { it.selectable }.mapTo(HashSet()) { it.path }
                                else emptySet()
                        }) { Text(if (picked.isEmpty()) "Select all" else "Select none") }
                        Button(onClick = {
                            haptics.tap()
                            confirming = true
                        }, enabled = picked.isNotEmpty()) { Text("Copy ${picked.size}") }
                    }
                }
            }
        }
    }

    if (confirming) {
        val chosen = rows.filter { it.path in picked }
        val replaced = chosen.count { it.target != null }
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("Copy ${chosen.size} items?") },
            text = {
                Text(
                    "To ${to.shown()}\n\n${chosen.size - replaced} new, $replaced replaced. " +
                        "Replaced files are moved to Trash first. Nothing is deleted.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    haptics.tap()
                    confirming = false
                    model.sync(from, to, chosen.map { it.item })
                }) { Text("Copy") }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("Cancel") } },
        )
    }
}
