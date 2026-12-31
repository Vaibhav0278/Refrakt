package dev.facet.files.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.facet.files.Tab
import dev.facet.files.storage.Storage
import kotlin.math.roundToInt

/** What a long press picked up. [onStay] runs if it is let go without being moved. */
class Held(val paths: List<String>, val from: Tab, val onStay: () -> Unit = {})

/** A place that can be dropped on. A [pane] is the space around a pane's items. */
class DropTarget {
    var folder = ""
    var pane: Tab? = null
    var coordinates: LayoutCoordinates? = null
}

/** A view that scrolls when something is dragged to its edge. */
class DragScroller(val scrollBy: suspend (Offset) -> Unit) {
    var coordinates: LayoutCoordinates? = null
}

/** Whether dropping [paths] on [folder] would do anything, and is possible. */
fun canDrop(paths: List<String>, folder: String): Boolean =
    paths.none { folder == it || folder.startsWith("$it/") } && paths.any { Storage.parent(it) != folder }

private fun LayoutCoordinates?.visibleBounds() = this?.takeIf { it.isAttached }?.boundsInRoot()

/** Holding an item and then moving drags it, with the rest of the selection, onto any folder. */
class DragAndDrop {
    val targets = LinkedHashSet<DropTarget>()
    val scrollers = LinkedHashSet<DragScroller>()
    /** Set when a long press lands on an item. */
    var held: Held? = null
    var dragging by mutableStateOf<Held?>(null)
        private set
    /** The finger, in root coordinates. */
    var at by mutableStateOf(Offset.Zero)
        private set
    var over by mutableStateOf<DropTarget?>(null)
        private set
    var origin = Offset.Zero

    private fun find(): DropTarget? {
        val drag = dragging ?: return null
        val under = targets.mapNotNull { target ->
            val bounds = target.coordinates.visibleBounds()
            if (bounds != null && bounds.contains(at)) target to bounds.width * bounds.height else null
        }
        // An item counts before the pane around it.
        val best = under.filter { it.first.pane == null }.minByOrNull { it.second } ?: under.firstOrNull()
        return best?.first?.takeIf { it.pane !== drag.from && canDrop(drag.paths, it.folder) }
    }

    /** Called every frame of a drag: scrolls at the edges, then sees what is under the finger. */
    suspend fun frame(edge: Float, speed: Float) {
        if (dragging == null) return
        scrollers.toList().forEach { scroller ->
            val bounds = scroller.coordinates.visibleBounds() ?: return@forEach
            if (!bounds.contains(at)) return@forEach
            fun pull(before: Float, after: Float): Float = when {
                before < edge -> -speed * (1 - before / edge)
                after < edge -> speed * (1 - after / edge)
                else -> 0f
            }
            val delta = Offset(
                pull(at.x - bounds.left, bounds.right - at.x),
                pull(at.y - bounds.top, bounds.bottom - at.y),
            )
            if (delta != Offset.Zero) scroller.scrollBy(delta)
        }
        over = find()
    }

    /** Watches touches ahead of everything inside, so that a drag neither scrolls nor taps. */
    fun modifier(onDrop: (held: Held, folder: String) -> Unit): Modifier =
        Modifier
            .onGloballyPositioned { origin = it.boundsInRoot().topLeft }
            .pointerInput(this) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    held = null
                    dragging = null
                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            val item = held
                            if (dragging == null && item != null &&
                                (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                            ) {
                                at = change.position + origin
                                dragging = item
                            }
                            if (dragging != null) {
                                at = change.position + origin
                                event.changes.forEach { it.consume() }
                            }
                            if (!change.pressed) {
                                val dropped = dragging
                                if (dropped == null) {
                                    item?.onStay?.invoke()
                                } else {
                                    find()?.let { onDrop(dropped, it.folder) }
                                }
                                break
                            }
                        }
                    } finally {
                        held = null
                        dragging = null
                        over = null
                    }
                }
            }
}

/** Absent on screens that do not take part. */
val LocalDragAndDrop = staticCompositionLocalOf<DragAndDrop?> { null }

/** Makes this a place to drop on, outlined while something is over it. */
@Composable
fun Modifier.dropTarget(folder: String?, pane: Tab? = null): Modifier {
    val drag = LocalDragAndDrop.current
    if (drag == null || folder == null) return this
    val target = remember { DropTarget() }
    target.folder = folder
    target.pane = pane
    DisposableEffect(drag, target) {
        drag.targets.add(target)
        onDispose { drag.targets.remove(target) }
    }
    val color = MaterialTheme.colorScheme.primary
    val placed = onGloballyPositioned { target.coordinates = it }
    return if (drag.over !== target) placed
    else placed.drawWithContent {
        drawContent()
        drawRoundRect(color, cornerRadius = CornerRadius(12.dp.toPx()), style = Stroke(3.dp.toPx()))
    }
}

/** Follows the finger while dragging. */
@Composable
fun DragLabel(drag: DragAndDrop, name: (String) -> String) {
    val held = drag.dragging ?: return
    val target = drag.over
    Surface(
        Modifier.offset {
            val at = drag.at - drag.origin
            IntOffset((at.x - 60.dp.toPx()).roundToInt().coerceAtLeast(0), (at.y - 72.dp.toPx()).roundToInt())
        },
        shape = MaterialTheme.shapes.medium,
        color = if (target != null) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceVariant,
        shadowElevation = 6.dp,
    ) {
        val count = held.paths.size
        val what = if (count == 1) Storage.label(held.paths.first()) else "$count items"
        Text(
            if (target == null) what else "$what → ${name(target.folder)}",
            Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
        )
    }
}
