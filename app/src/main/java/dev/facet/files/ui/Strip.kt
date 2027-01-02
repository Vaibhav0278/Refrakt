package dev.facet.files.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.facet.files.Cell
import dev.facet.files.FilesViewModel
import dev.facet.files.term.Terminals
import kotlin.math.roundToInt

private const val SCROLL_MILLIS = 350

/**
 * Split view in the manner of niri: panes keep their size and sit on a strip that
 * scrolls, sideways or up and down as chosen in Settings, so opening a pane never
 * squeezes the others.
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
    val stacked = model.splitStacked
    val scroll = rememberScrollState()
    var inTerminal by remember { mutableStateOf(false) }
    val typing = WindowInsets.isImeVisible

    BoxWithConstraints(modifier) {
        val screen = if (stacked) maxHeight else maxWidth
        val focused = model.focused
        // Neighbours take the chosen share and the rest of it in turn, so any two fill the screen.
        val shares = model.strip.mapIndexed { index, cell ->
            when {
                model.strip.size == 1 -> 1f
                // With the keyboard up there is no height to share between stacked panes.
                stacked && typing && cell == focused -> 1f
                index % 2 == 0 -> model.splitRatio
                else -> 1f - model.splitRatio
            }
        }

        // Brings the focused pane into view, scrolling no further than needed.
        val at = model.strip.indexOf(focused)
        LaunchedEffect(at, shares, screen, stacked) {
            if (at < 0) return@LaunchedEffect
            // The strip has to be laid out before it can be scrolled along.
            withFrameNanos {}
            val view = with(density) { screen.toPx() }
            val start = shares.take(at).sum() * view
            val end = start + shares[at] * view
            val target = when {
                start < scroll.value -> start
                end > scroll.value + view -> end - view
                else -> return@LaunchedEffect
            }
            scroll.animateScrollTo(target.roundToInt(), tween(SCROLL_MILLIS, easing = FastOutSlowInEasing))
        }

        val scroller = remember(stacked) { DragScroller { scroll.scrollBy(if (stacked) it.y else it.x) } }
        DisposableEffect(drag, scroller) {
            drag?.scrollers?.add(scroller)
            onDispose { drag?.scrollers?.remove(scroller) }
        }
        val panes: @Composable () -> Unit = {
            model.strip.forEachIndexed { index, cell ->
                key(cell) {
                    val size = screen * shares[index]
                    val bounds =
                        if (stacked) Modifier.fillMaxWidth().height(size) else Modifier.width(size).fillMaxHeight()
                    PaneCell(model, cell, cell == focused, { inTerminal = it }, bounds)
                }
            }
        }
        val strip = Modifier.fillMaxSize().onGloballyPositioned { scroller.coordinates = it }
        if (stacked) {
            Column(strip.verticalScroll(scroll, enabled = !inTerminal)) { panes() }
        } else {
            Row(strip.horizontalScroll(scroll, enabled = !inTerminal)) { panes() }
        }
    }
}

@Composable
private fun PaneCell(
    model: FilesViewModel,
    cell: Cell,
    focused: Boolean,
    onTouchingTerminal: (Boolean) -> Unit,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val stacked = model.splitStacked
    // The pane being left sinks back and the one touched comes forward.
    val lift by animateFloatAsState(if (focused) 1f else 0f, tween(SCROLL_MILLIS), label = "pane focus")
    val outline by animateColorAsState(
        if (focused) colors.primary else colors.outlineVariant, tween(SCROLL_MILLIS), label = "pane outline",
    )
    val header by animateColorAsState(
        if (focused) colors.primaryContainer else colors.primaryContainer.copy(alpha = 0f),
        tween(SCROLL_MILLIS),
        label = "pane header",
    )
    Column(
        modifier
            .graphicsLayer {
                scaleX = 0.97f + 0.03f * lift
                scaleY = scaleX
                alpha = 0.75f + 0.25f * lift
            }
            .border(1.dp, outline)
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
            Modifier.fillMaxWidth().height(34.dp).background(header),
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
                if (model.strip.first() != cell) {
                    val icon =
                        if (stacked) Icons.Rounded.KeyboardArrowUp else Icons.AutoMirrored.Rounded.KeyboardArrowLeft
                    HeaderButton(icon, if (stacked) "Move up" else "Move left") { model.move(cell, -1) }
                }
                if (model.strip.last() != cell) {
                    val icon =
                        if (stacked) Icons.Rounded.KeyboardArrowDown else Icons.AutoMirrored.Rounded.KeyboardArrowRight
                    HeaderButton(icon, if (stacked) "Move down" else "Move right") { model.move(cell, 1) }
                }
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
