package dev.facet.files.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.facet.files.Tab
import kotlin.math.roundToInt

/** Holding an item and then moving drags the pane's selection to the other pane. */
class PaneDrag {
    private val bounds = HashMap<Tab, Rect>()
    /** Set when a long press lands on an item. */
    var armed: Tab? = null
    var source by mutableStateOf<Tab?>(null)
        private set
    var at by mutableStateOf(Offset.Zero)
        private set
    private var origin = Offset.Zero

    fun place(tab: Tab, coordinates: LayoutCoordinates) {
        bounds[tab] = coordinates.boundsInRoot()
    }

    fun originAt(coordinates: LayoutCoordinates) {
        origin = coordinates.boundsInRoot().topLeft
    }

    /** The pane under the finger, other than the one dragged from. */
    fun target(panes: List<Tab>): Tab? = panes.firstOrNull { it !== source && bounds[it]?.contains(at + origin) == true }

    /** Watches touches ahead of the lists, so that a drag does not scroll them. */
    fun modifier(onDrop: (from: Tab, to: Tab) -> Unit, panes: () -> List<Tab>): Modifier =
        Modifier.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                armed = null
                source = null
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        val from = armed
                        if (source == null && from != null && from.selection.isNotEmpty() &&
                            (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                        ) {
                            source = from
                        }
                        if (source != null) {
                            at = change.position
                            change.consume()
                        }
                        if (!change.pressed) {
                            val dragged = source
                            val onto = target(panes())
                            if (dragged != null && onto != null) onDrop(dragged, onto)
                            break
                        }
                    }
                } finally {
                    armed = null
                    source = null
                }
            }
        }
}

/** Follows the finger while dragging. */
@Composable
fun DragLabel(drag: PaneDrag, panes: List<Tab>) {
    val source = drag.source ?: return
    val target = drag.target(panes)
    Surface(
        Modifier.offset { IntOffset(drag.at.x.roundToInt() - 60, drag.at.y.roundToInt() - 150) },
        shape = MaterialTheme.shapes.medium,
        color = if (target?.path != null) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceVariant,
        shadowElevation = 6.dp,
    ) {
        val count = source.selection.size
        Text(
            if (count == 1) "1 item" else "$count items",
            Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            style = MaterialTheme.typography.labelLarge,
        )
    }
}
