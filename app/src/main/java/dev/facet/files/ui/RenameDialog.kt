package dev.facet.files.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.facet.files.core.Entry
import dev.facet.files.core.shown
import dev.facet.files.core.RenameRule
import dev.facet.files.core.newNames
import dev.facet.files.core.renameProblem

private const val PREVIEW = 4

@Composable
fun BatchRenameDialog(entries: List<Entry>, close: () -> Unit, submit: (List<Pair<String, String>>) -> Unit) {
    var mode by remember { mutableIntStateOf(0) }
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var start by remember { mutableStateOf("1") }

    val rule = when (mode) {
        0 -> RenameRule.Number(first, start.toIntOrNull() ?: 1)
        1 -> RenameRule.Replace(first, second)
        else -> RenameRule.Affix(first, second)
    }
    val names = newNames(entries, rule)
    val problem = renameProblem(names)
    val changes = entries.zip(names).filter { (entry, name) -> entry.name != name }

    @Composable
    fun Field(value: String, label: String, number: Boolean = false, change: (String) -> Unit) {
        OutlinedTextField(
            value,
            change,
            Modifier.fillMaxWidth(),
            label = { Text(label) },
            singleLine = true,
            keyboardOptions =
                if (number) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default,
        )
    }

    AlertDialog(
        onDismissRequest = close,
        title = { Text("Rename ${entries.size} items") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("Number", "Replace", "Add").forEachIndexed { index, label ->
                        FilterChip(
                            selected = mode == index,
                            onClick = {
                                mode = index
                                first = ""
                                second = ""
                            },
                            label = { Text(label) },
                        )
                    }
                }
                when (mode) {
                    0 -> {
                        Field(first, "New name") { first = it }
                        Field(start, "Start at", number = true) { text -> start = text.filter(Char::isDigit).take(6) }
                    }
                    1 -> {
                        Field(first, "Find") { first = it }
                        Field(second, "Replace with") { second = it }
                    }
                    else -> {
                        Field(first, "Before the name") { first = it }
                        Field(second, "After the name") { second = it }
                    }
                }
                entries.zip(names).take(PREVIEW).forEach { (entry, name) ->
                    Text(
                        "${entry.label} → ${name.shown()}",
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (entries.size > PREVIEW) Text("and ${entries.size - PREVIEW} more", style = MaterialTheme.typography.bodySmall)
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(
                // Numbering with a blank name is allowed: the files become 01, 02, ...
                enabled = problem == null && changes.isNotEmpty(),
                onClick = {
                    submit(changes.map { (entry, name) -> entry.path to name })
                    close()
                },
            ) { Text("Rename") }
        },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
    )
}
