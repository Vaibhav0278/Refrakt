package dev.facet.files.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.facet.files.core.formatSize
import dev.facet.files.ops.Operation
import dev.facet.files.ops.OperationCenter
import dev.facet.files.ops.OperationType
import dev.facet.files.ops.Status

private fun statusText(operation: Operation): String = when (operation.status) {
    Status.QUEUED -> "Waiting"
    Status.PAUSED -> "Paused"
    Status.INTERRUPTED -> operation.error?.let { "Interrupted: $it" } ?: "Interrupted"
    Status.FAILED -> "Failed: ${operation.error}"
    Status.RUNNING ->
        if (operation.total > 0) "${formatSize(operation.done)} of ${formatSize(operation.total)}"
        else "${operation.items} items"
}

@Composable
private fun Progress(operation: Operation) {
    if (operation.total > 0) {
        val fraction = (operation.done.toFloat() / operation.total).coerceIn(0f, 1f)
        LinearProgressIndicator(progress = { fraction }, Modifier.fillMaxWidth())
    } else if (operation.status == Status.RUNNING) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

/** A strip above the bottom bar; browsing stays possible while work goes on. */
@Composable
fun OperationsStrip(modifier: Modifier = Modifier, open: () -> Unit) {
    val all = OperationCenter.operations
    val shown = all.firstOrNull { it.job != 0L } ?: all.firstOrNull() ?: return
    Surface(tonalElevation = 6.dp, modifier = modifier.fillMaxWidth().clickable(onClick = open)) {
        Column {
            Progress(shown)
            Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                val more = if (all.size > 1) " · +${all.size - 1} more" else ""
                Text(
                    "${shown.spec.title}: ${statusText(shown)}$more",
                    Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(onClick = open) { Text("Details") }
            }
        }
    }
}

@Composable
fun OperationsScreen(close: () -> Unit) {
    val haptics = rememberHaptics()
    var confirmDelete by remember { mutableStateOf<Operation?>(null) }
    Page("File operations", onBack = close) {
        LazyColumn(Modifier.fillMaxSize()) {
            if (OperationCenter.operations.isEmpty()) {
                item { Text("Nothing in the queue", Modifier.padding(24.dp)) }
            }
            items(OperationCenter.operations, key = { it.spec.id }) { operation ->
                val stopped = operation.status == Status.INTERRUPTED || operation.status == Status.FAILED
                Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(operation.spec.title, style = MaterialTheme.typography.titleMedium)
                        Text(operation.spec.detail, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(statusText(operation), style = MaterialTheme.typography.bodySmall)
                        Progress(operation)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = {
                                haptics.tap()
                                OperationCenter.cancel(operation)
                            }) { Text(if (stopped) "Discard" else "Cancel") }
                            val running = operation.status == Status.RUNNING || operation.status == Status.QUEUED
                            TextButton(onClick = {
                                haptics.tap()
                                when {
                                    running -> OperationCenter.pause(operation)
                                    // Deleting later deserves a second look.
                                    stopped && operation.spec.type == OperationType.DELETE -> confirmDelete = operation
                                    else -> OperationCenter.resume(operation)
                                }
                            }) { Text(if (running) "Pause" else "Resume") }
                        }
                    }
                }
            }
        }
    }
    confirmDelete?.let { operation ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Continue deleting?") },
            text = {
                val names = operation.spec.sources.take(5).joinToString("\n")
                val more = operation.spec.sources.size - 5
                Text("Everything now in these places will be deleted:\n$names" + if (more > 0) "\nand $more more" else "")
            },
            confirmButton = {
                TextButton(onClick = {
                    OperationCenter.resume(operation)
                    confirmDelete = null
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Not now") } },
        )
    }
}
