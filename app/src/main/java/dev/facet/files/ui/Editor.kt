package dev.facet.files.ui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.facet.files.FilesViewModel
import dev.facet.files.Overlay
import dev.facet.files.core.TEXT_ENCODINGS
import dev.facet.files.core.TextEncoding

/*
 * Only one section of a file is in the text field at a time: Compose cannot lay
 * out an unlimited amount of text, and typing would crawl if it tried.
 */
private const val SECTION_LINES = 800
private const val SECTION_CHARS = 40_000
/** Longer lines than this are wrapped instead of scrolled sideways. */
private const val LONG_LINE = 400

private fun sectionEnd(text: String, start: Int): Int {
    var lines = 0
    var i = start
    while (i < text.length && i - start < SECTION_CHARS) {
        if (text[i] == '\n' && ++lines == SECTION_LINES) return i
        i++
    }
    if (i >= text.length) return text.length
    val newline = text.lastIndexOf('\n', i - 1)
    if (newline > start) return newline
    return if (text[i - 1].isHighSurrogate()) i - 1 else i
}

/** A section must not start between the two halves of an emoji. */
private fun wholeCharacter(text: String, at: Int) =
    if (at > 0 && at < text.length && text[at].isLowSurrogate()) at - 1 else at

/** Where the section before the one at [start] begins. */
private fun sectionBefore(text: String, start: Int): Int {
    var lines = 0
    var i = start - 1
    while (i > 0 && start - i < SECTION_CHARS) {
        if (text[i - 1] == '\n' && ++lines == SECTION_LINES) return i
        i--
    }
    if (i <= 0) return 0
    val newline = text.indexOf('\n', i)
    return if (newline in i until start - 1) newline + 1 else wholeCharacter(text, i)
}

/** A section start that shows [offset] with a little before it. */
private fun sectionAround(text: String, offset: Int): Int {
    var i = offset
    var lines = 0
    while (i > 0 && offset - i < SECTION_CHARS / 4) {
        if (text[i - 1] == '\n' && ++lines == 100) break
        i--
    }
    return wholeCharacter(text, i)
}

private fun matches(text: String, query: String, ignoreCase: Boolean): List<Int> {
    if (query.isEmpty()) return emptyList()
    val found = ArrayList<Int>()
    var at = text.indexOf(query, 0, ignoreCase)
    while (at >= 0 && found.size < 100_000) {
        found.add(at)
        at = text.indexOf(query, at + query.length, ignoreCase)
    }
    return found
}

/** The whole file, split around the section being edited. */
private class Document(text: String) {
    var before by mutableStateOf("")
    var after by mutableStateOf("")
    var input by mutableStateOf(TextFieldValue())
    /** Raised when the cursor should be scrolled into view. */
    var reveal by mutableIntStateOf(0)

    init {
        open(text, 0)
    }

    val text: String get() = before + input.text + after

    fun open(full: String, start: Int, select: TextRange = TextRange.Zero) {
        val end = sectionEnd(full, start)
        before = full.substring(0, start)
        after = full.substring(end)
        val length = end - start
        input = TextFieldValue(
            full.substring(start, end),
            TextRange((select.start).coerceIn(0, length), (select.end).coerceIn(0, length)),
        )
    }

    /** Selects a range of the whole file, moving to its section if need be. */
    fun select(start: Int, length: Int) {
        val full = text
        val local = start - before.length
        if (local >= 0 && local + length <= input.text.length) {
            input = input.copy(selection = TextRange(local, local + length))
        } else {
            moveTo(full, start, length)
        }
        reveal++
    }

    /** Opens a section that really does hold the range, with it selected. */
    fun moveTo(full: String, start: Int, length: Int) {
        var from = sectionAround(full, start)
        // A very long line can end the section before it gets to the range.
        if (sectionEnd(full, from) < start + length) {
            val line = if (start == 0) 0 else full.lastIndexOf('\n', start - 1) + 1
            from = if (sectionEnd(full, line) >= start + length) line else wholeCharacter(full, start)
        }
        open(full, from, TextRange(start - from, start - from + length))
    }
}

@Composable
fun TextScreen(model: FilesViewModel, editor: Overlay.Text) = key(editor.revision) { TextEditor(model, editor) }

@Composable
private fun TextEditor(model: FilesViewModel, editor: Overlay.Text) {
    val haptics = rememberHaptics()
    // Starts from the model's text, which outlives a screen rotation.
    val document = remember { Document(model.editorText) }
    val dirty = model.editorText != editor.original
    var menu by remember { mutableStateOf(false) }
    var finding by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf<(() -> Unit)?>(null) }
    var choosing by remember { mutableStateOf<String?>(null) }

    fun changed() {
        model.editorText = document.text
    }

    fun unlessDirty(action: () -> Unit) {
        if (dirty) discard = action else action()
    }

    Page(
        (if (dirty) "• " else "") + editor.entry.label,
        onBack = { if (finding) finding = false else unlessDirty { model.overlay = null } },
        actions = {
            ActionIcon(Icons.Rounded.Search, "Find and replace") { finding = !finding }
            TextButton(onClick = {
                haptics.tap()
                model.saveText()
            }, enabled = dirty) { Text("Save") }
            ActionIcon(Icons.Rounded.MoreVert, "More") { menu = true }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                val format = editor.format
                Text(
                    format.encoding.label + if (format.crlf) " · CRLF" else " · LF",
                    Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.labelMedium,
                )
                listOf("Reopen with encoding", "Save with encoding").forEach { action ->
                    DropdownMenuItem(
                        text = { Text(action) },
                        onClick = {
                            haptics.tap()
                            menu = false
                            choosing = action
                        },
                    )
                }
            }
        },
    ) {
        Column(Modifier.fillMaxSize().imePadding()) {
            editor.notice?.let {
                Text(
                    it,
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.secondaryContainer).padding(8.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (finding) FindBar(document, ::changed) { finding = false }
            SectionBar(document)
            CodeField(document, editor.entry.extension, ::changed)
        }
    }

    discard?.let { action ->
        AlertDialog(
            onDismissRequest = { discard = null },
            title = { Text("Discard changes?") },
            confirmButton = {
                TextButton(onClick = {
                    haptics.tap()
                    discard = null
                    action()
                }) { Text("Discard") }
            },
            dismissButton = { TextButton(onClick = { discard = null }) { Text("Keep editing") } },
        )
    }

    choosing?.let { action ->
        EncodingDialog(action, onDismiss = { choosing = null }) { encoding ->
            choosing = null
            if (action.startsWith("Save")) model.saveText(encoding)
            else unlessDirty { model.openText(editor.entry, encoding) }
        }
    }
}

@Composable
private fun EncodingDialog(title: String, onDismiss: () -> Unit, onPick: (TextEncoding) -> Unit) {
    val haptics = rememberHaptics()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                TEXT_ENCODINGS.forEach { encoding ->
                    TextButton(onClick = {
                        haptics.tap()
                        onPick(encoding)
                    }, modifier = Modifier.fillMaxWidth()) { Text(encoding.label) }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Shown only when the file is too long to be edited in one piece. */
@Composable
private fun SectionBar(document: Document) {
    if (document.before.isEmpty() && document.after.isEmpty()) return
    val haptics = rememberHaptics()
    val first = remember(document.before) { document.before.count { it == '\n' } + 1 }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = {
            haptics.tap()
            val full = document.text
            document.open(full, sectionBefore(full, document.before.length))
        }, enabled = document.before.isNotEmpty()) { Text("Earlier") }
        Text("Lines $first–${first + document.input.text.count { it == '\n' }}", style = MaterialTheme.typography.labelMedium)
        TextButton(onClick = {
            haptics.tap()
            val full = document.text
            var start = full.length - document.after.length
            if (start < full.length && full[start] == '\n') start++
            document.open(full, start)
        }, enabled = document.after.isNotEmpty()) { Text("Later") }
    }
}

@Composable
private fun FindBar(document: Document, changed: () -> Unit, close: () -> Unit) {
    val haptics = rememberHaptics()
    var query by remember { mutableStateOf("") }
    var replacement by remember { mutableStateOf("") }
    var matchCase by remember { mutableStateOf(false) }
    val full = document.text
    val found = remember(full, query, matchCase) { matches(full, query, !matchCase) }
    val cursor = document.before.length + document.input.selection.min
    val selected = found.binarySearch(cursor).takeIf { it >= 0 && document.input.selection.length == query.length }

    fun go(forward: Boolean) {
        if (found.isEmpty()) return
        val index = if (forward) {
            val from = if (selected != null) cursor + 1 else cursor
            found.indexOfFirst { it >= from }.coerceAtLeast(0)
        } else {
            found.indexOfLast { it < cursor }.let { if (it < 0) found.lastIndex else it }
        }
        document.select(found[index], query.length)
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(query, { query = it }, Modifier.weight(1f), label = { Text("Find") }, singleLine = true)
            Text(
                when {
                    query.isEmpty() -> ""
                    selected != null -> "${selected + 1}/${found.size}"
                    else -> "${found.size}"
                },
                Modifier.padding(horizontal = 6.dp),
            )
            ActionIcon(Icons.Rounded.KeyboardArrowUp, "Previous") { go(false) }
            ActionIcon(Icons.Rounded.KeyboardArrowDown, "Next") { go(true) }
            ActionIcon(Icons.Rounded.Close, "Close find", close)
        }
        OutlinedTextField(
            replacement, { replacement = it }, Modifier.fillMaxWidth(),
            label = { Text("Replace with") }, singleLine = true,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(matchCase, {
                haptics.tap()
                matchCase = !matchCase
            }, label = { Text("Match case") })
            TextButton(onClick = {
                haptics.tap()
                if (selected != null) {
                    val at = found[selected]
                    val next = document.text.replaceRange(at, at + query.length, replacement)
                    val start = document.before.length.coerceAtMost(next.length)
                    document.open(next, start)
                    changed()
                    val after = next.indexOf(query, at + replacement.length, !matchCase)
                    if (after >= 0) document.select(after, query.length) else document.select(at, replacement.length)
                } else {
                    go(true)
                }
            }, enabled = found.isNotEmpty()) { Text("Replace") }
            TextButton(onClick = {
                haptics.tap()
                val next = document.text.replace(query, replacement, !matchCase)
                document.open(next, 0)
                changed()
            }, enabled = found.isNotEmpty()) { Text("Replace all") }
        }
    }
}

@Composable
private fun CodeField(document: Document, extension: String, changed: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val darkTheme = colors.background.luminance() < 0.5f
    val transformation = remember(extension, darkTheme) { highlighter(extension, darkTheme) }
    val style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 19.sp, color = colors.onSurface)
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val down = rememberScrollState()
    val across = rememberScrollState()
    val wrap = remember(document.input.text) {
        document.input.text.lineSequence().any { it.length > LONG_LINE }
    }
    val firstLine = remember(document.before) { document.before.count { it == '\n' } + 1 }
    val digits = (firstLine + document.input.text.count { it == '\n' }).toString().length.coerceAtLeast(2)
    val paint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE; textAlign = Paint.Align.RIGHT } }
    paint.textSize = with(density) { 12.sp.toPx() }
    paint.color = colors.outline.toArgb()
    val gutter = with(density) { (paint.measureText("0".repeat(digits)) + 12.dp.toPx()).toDp() }
    val inset = 8.dp

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val visibleHeight = constraints.maxHeight
        val visibleWidth = constraints.maxWidth - with(density) { gutter.roundToPx() }

        // Brings the selection on screen after find, replace or a change of section.
        LaunchedEffect(document.reveal, layout) {
            val result = layout ?: return@LaunchedEffect
            if (document.reveal == 0 || result.layoutInput.text.length != document.input.text.length) return@LaunchedEffect
            val rect = result.getCursorRect(document.input.selection.min)
            down.scrollTo((rect.top - visibleHeight / 3f).toInt().coerceAtLeast(0))
            across.scrollTo((rect.left - visibleWidth / 2f).toInt().coerceAtLeast(0))
            document.reveal = 0
        }
        LaunchedEffect(document.before) {
            if (document.reveal == 0) down.scrollTo(0)
        }

        Row(Modifier.fillMaxSize()) {
            Canvas(Modifier.width(gutter).fillMaxHeight().clipToBounds().background(colors.surfaceVariant)) {
                val result = layout ?: return@Canvas
                val text = result.layoutInput.text.text
                val top = down.value - inset.toPx()
                var line = result.getLineForVerticalPosition(top.coerceAtLeast(0f))
                var number = firstLine
                val start = result.getLineStart(line)
                for (i in 0 until start) if (text[i] == '\n') number++
                drawIntoCanvas { canvas ->
                    while (line < result.lineCount && result.getLineTop(line) - top < size.height) {
                        val at = result.getLineStart(line)
                        // A wrapped continuation has no number of its own.
                        if (at == 0 || text[at - 1] == '\n') {
                            if (at > start) number++
                            canvas.nativeCanvas.drawText(
                                number.toString(), size.width - 6.dp.toPx(), result.getLineBaseline(line) - top, paint,
                            )
                        }
                        line++
                    }
                }
            }
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .verticalScroll(down)
                    .then(if (wrap) Modifier else Modifier.horizontalScroll(across)),
            ) {
                BasicTextField(
                    document.input,
                    { value ->
                        val edited = value.text != document.input.text
                        document.input = value
                        if (edited) {
                            changed()
                            // A large paste is split up again.
                            if (value.text.length > SECTION_CHARS * 2) {
                                val at = document.before.length + value.selection.min
                                document.moveTo(document.text, at, 0)
                                document.reveal++
                            }
                        }
                    },
                    modifier = Modifier
                        .then(
                            if (wrap) Modifier.fillMaxWidth()
                            else Modifier.widthIn(min = with(density) { visibleWidth.toDp() }),
                        )
                        .padding(inset),
                    textStyle = style,
                    cursorBrush = SolidColor(colors.primary),
                    visualTransformation = transformation,
                    // No suggestions or capitals: this is often code.
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    onTextLayout = { layout = it },
                )
            }
        }
    }
}
