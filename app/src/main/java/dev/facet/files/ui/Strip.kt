package dev.facet.files.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.facet.files.Cell
import dev.facet.files.FilesViewModel
import dev.facet.files.PaneColumn
import dev.facet.files.term.Terminals
import kotlin.math.roundToInt

private val WIDTHS = listOf(0.5f, 0.67f, 1f)

/**
 * Split view in the manner of niri: columns keep their width and sit on a strip
 * that scrolls sideways, so opening a pane never squeezes the others.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PaneStrip(model: FilesViewModel, modifier: Modifier = Modifier) {
    if (model.strip.isEmpty()) {
        key(model.tab.id) { Pane(model, model.tab, modifier) }
        return
    }
    val drag = LocalDragAndDrop.current
    val density = LocalDensity.current
    val scroll = rememberScrollState()
    var inTerminal by remember { mutableStateOf(false) }
    val typing = WindowInsets.isImeVisible

    BoxWithConstraints(modifier) {
        val screen = maxWidth
        // Upright, a column leaves a sliver of its neighbour in sight.
        val usual = if (maxHeight > maxWidth) 0.9f else 0.5f
        fun share(column: PaneColumn) = if (model.strip.size == 1) 1f else column.width ?: usual

        // Brings the focused column into view, scrolling no further than needed.
        val focused = model.focused
        val shares = model.strip.map(::share)
        val at = model.strip.indexOfFirst { focused in it.cells }
        LaunchedEffect(at, shares, screen) {
            if (at < 0) return@LaunchedEffect
            // The strip has to be laid out before it can be scrolled along.
            withFrameNanos {}
            val view = with(density) { screen.toPx() }
            val left = shares.take(at).sum() * view
            val right = left + shares[at] * view
            val target = when {
                left < scroll.value -> left
                right > scroll.value + view -> right - view
                else -> return@LaunchedEffect
            }
            scroll.animateScrollTo(target.roundToInt())
        }

        val scroller = remember { DragScroller { scroll.scrollBy(it.x) } }
        DisposableEffect(drag, scroller) {
            drag?.scrollers?.add(scroller)
            onDispose { drag?.scrollers?.remove(scroller) }
        }
        Row(
            Modifier
                .fillMaxSize()
                .onGloballyPositioned { scroller.coordinates = it }
                .horizontalScroll(scroll, enabled = !inTerminal),
        ) {
            model.strip.forEach { column ->
                key(column) {
                    Column(Modifier.width(screen * share(column)).fillMaxHeight()) {
                        column.cells.forEach { cell ->
                            key(cell) {
                                // With the keyboard up, the pane being used gets most of the room.
                                val weight = if (typing && cell == focused) 3f else 1f
                                PaneCell(model, column, cell, cell == focused, { inTerminal = it }, Modifier.weight(weight)) {
                                    val next = WIDTHS.firstOrNull { it > share(column) + 0.01f } ?: WIDTHS.first()
                                    column.width = next
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PaneCell(
    model: FilesViewModel,
    column: PaneColumn,
    cell: Cell,
    focused: Boolean,
    onTouchingTerminal: (Boolean) -> Unit,
    modifier: Modifier,
    resize: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier
            .fillMaxWidth()
            .border(1.dp, if (focused) colors.primary else colors.outlineVariant)
            // Touching a pane focuses it, before the touch is handled.
            .pointerInput(cell) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    when (cell) {
                        is Cell.Files -> model.focus(cell.tab)
                        is Cell.Terminal -> model.focus(cell.shell)
                    }
                }
            }
            .padding(1.dp),
    ) {
        // Swiping along this bar always moves the strip, whatever the pane below does with touches.
        Row(
            Modifier.fillMaxWidth().height(34.dp).background(if (focused) colors.primaryContainer else Color.Transparent),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                when (cell) {
                    is Cell.Files -> cell.tab.path?.let { folderTitle(model, it) } ?: "Home"
                    is Cell.Terminal -> "Shell ${cell.shell.number}"
                },
                Modifier.weight(1f).padding(start = 10.dp),
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (cell is Cell.Terminal) {
                HeaderButton(Icons.Rounded.ContentPaste, "Paste") { Terminals.paste(cell.shell.session) }
            }
            if (model.strip.size > 1) {
                if (model.strip.first() !== column) {
                    HeaderButton(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, "Move left") { model.move(cell, -1) }
                }
                if (model.strip.last() !== column) {
                    HeaderButton(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "Move right") { model.move(cell, 1) }
                }
                HeaderButton(Icons.Rounded.SwapHoriz, "Change width", resize)
            }
            // The toolbar needs one files pane to act on.
            if (cell is Cell.Terminal || model.panes.size > 1) {
                HeaderButton(Icons.Rounded.Close, "Close pane") { model.closePane(cell) }
            }
        }
        Box(Modifier.fillMaxSize()) {
            when (cell) {
                is Cell.Files -> Pane(model, cell.tab, Modifier.fillMaxSize())
                is Cell.Terminal ->
                    TerminalPane(cell.shell, focused, onTouchingTerminal, Modifier.fillMaxSize())
            }
        }
    }
}

@Composable
private fun HeaderButton(icon: ImageVector, description: String, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    IconButton(
        onClick = {
            haptics.tap()
            onClick()
        },
        modifier = Modifier.size(34.dp),
    ) { Icon(icon, description, Modifier.size(20.dp)) }
}
