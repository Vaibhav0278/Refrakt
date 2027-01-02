package dev.facet.files.ui

import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.SdStorage
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.facet.files.FilesViewModel
import dev.facet.files.Tab
import dev.facet.files.core.Entry
import dev.facet.files.core.formatSize
import dev.facet.files.storage.Storage
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How many rows of a branch are centered on its folder; longer ones run downwards. */
private const val CENTERED_ROWS = 6

/** How far the tree can be pinched out and in. */
private const val MIN_ZOOM = 0.2f
private const val MAX_ZOOM = 2f

/** One column of the tree: the contents of an expanded folder, or the volume itself. */
private class Branch(val entries: List<Entry>, val top: Float, val expanded: Int)

/**
 * The folders from the volume down to the one the tab shows, each opened into a
 * branch of connected cards. The deepest one is the tab's folder, so paste,
 * create, back and the selection bar act on it as in the other views.
 */
@Composable
fun TreeView(
    model: FilesViewModel,
    tab: Tab,
    onOpen: (Entry) -> Unit,
    onSelect: (Entry) -> Unit,
) {
    val path = tab.path ?: return
    val chain = remember(path, model.volumes) {
        generateSequence(path) { if (model.isRoot(it)) null else Storage.parent(it) }.toList().reversed()
    }

    // Folders above the current one are listed here; the tab lists the current one.
    LaunchedEffect(tab, chain, tab.sortKey, tab.ascending, model.showHidden, model.revision) {
        // All at once, so that one slow folder does not hold up the others.
        coroutineScope {
            chain.dropLast(1).forEach { folder ->
                launch {
                    try {
                        tab.branches[folder] =
                            Storage.of(folder).list(folder, tab.sortKey, tab.ascending, model.showHidden)
                        tab.unreadable.remove(folder)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        tab.branches[folder] = emptyList()
                        tab.unreadable[folder] = true
                    }
                }
            }
        }
    }
    LaunchedEffect(tab, path, tab.entries, tab.loading) {
        if (!tab.loading) tab.branches[path] = tab.entries
    }

    val density = LocalDensity.current
    val textScale = density.fontScale.coerceAtLeast(1f)
    val nodeWidth = with(density) { (184.dp * textScale).toPx() }
    val nodeHeight = with(density) { (68.dp * textScale).toPx() }
    val columnStep = nodeWidth + with(density) { 40.dp.toPx() }
    val rowStep = nodeHeight + with(density) { 10.dp.toPx() }
    val margin = with(density) { 12.dp.toPx() }

    val rootEntry = remember(chain.first(), model.volumes) {
        Entry(chain.first(), folderTitle(model, chain.first()), true, 0, 0)
    }
    val branches = buildList {
        add(Branch(listOf(rootEntry), 0f, 0))
        chain.forEachIndexed { depth, folder ->
            val listed =
                if (folder == path && (!tab.loading || folder !in tab.branches)) tab.entries
                else tab.branches[folder].orEmpty()
            val next = chain.getOrNull(depth + 1)
            var expanded = if (next == null) -1 else listed.indexOfFirst { it.path == next }
            // A hidden folder on the way down still has to be on the tree.
            val entries = if (next != null && expanded < 0) {
                expanded = 0
                listOf(Entry(next, Storage.name(next), true, 0, 0)) + listed
            } else {
                listed
            }
            val parent = last()
            val middle = parent.top + parent.expanded * rowStep + nodeHeight / 2
            val above = (min(entries.size, CENTERED_ROWS) - 1).coerceAtLeast(0) * rowStep / 2
            add(Branch(entries, middle - above - nodeHeight / 2, expanded))
        }
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
            val width = constraints.maxWidth.toFloat()
            val height = constraints.maxHeight.toFloat()

            // The camera is the point of the tree at the top left of the screen. It and the
            // layout are in unzoomed pixels; zooming scales them on the way to the screen.
            val right = (branches.size - 1) * columnStep + nodeWidth
            val highest = branches.minOf { it.top }
            val lowest = branches.maxOf { it.top + (it.entries.size - 1).coerceAtLeast(0) * rowStep + nodeHeight }
            val minX = -margin
            val maxX = (right - nodeWidth).coerceAtLeast(minX)
            val limit by rememberUpdatedState { at: Offset, zoom: Float ->
                val half = height / zoom / 2
                val minY = highest - half
                Offset(at.x.coerceIn(minX, maxX), at.y.coerceIn(minY, (lowest - half).coerceAtLeast(minY)))
            }

            val scope = rememberCoroutineScope()
            val motion = remember(tab) { arrayOfNulls<Job>(1) }

            val drag = LocalDragAndDrop.current
            val scroller = remember(tab) {
                DragScroller { delta ->
                    motion[0]?.cancel()
                    tab.treeCamera = limit(tab.treeCamera + delta / tab.treeZoom, tab.treeZoom)
                }
            }
            DisposableEffect(drag, scroller) {
                drag?.scrollers?.add(scroller)
                onDispose { drag?.scrollers?.remove(scroller) }
            }

            // Bring the newly opened branch, or the revealed item, into view once it is listed.
            val ready = !tab.loading && chain.all { it in tab.branches }
            val focus = path + "\n" + tab.highlight.orEmpty()
            LaunchedEffect(tab, focus, ready, width, height) {
                if (!ready || tab.treeFocus == focus) return@LaunchedEffect
                val last = branches.last()
                val found = last.entries.indexOfFirst { it.path == tab.highlight }
                val parent = branches[branches.size - 2]
                val middle =
                    if (found >= 0) last.top + found * rowStep + nodeHeight / 2
                    else parent.top + parent.expanded * rowStep + nodeHeight / 2
                val zoom = tab.treeZoom
                val target = Offset((right + margin - width / zoom).coerceAtLeast(minX), middle - height / zoom / 2)
                motion[0]?.cancel()
                if (tab.treeFocus == null) {
                    tab.treeCamera = target
                } else {
                    motion[0] = scope.launch {
                        animate(Offset.VectorConverter, tab.treeCamera, target) { value, _ -> tab.treeCamera = value }
                    }
                }
                tab.treeFocus = focus
                tab.scrollPending = false
            }

            // Only the cards on screen exist, however large the folders are.
            val shown = remember(branches, height) {
                derivedStateOf {
                    branches.map { branch ->
                        val first = floor((tab.treeCamera.y - branch.top) / rowStep).toInt() - 1
                        val count = (height / tab.treeZoom / rowStep).toInt() + 3
                        first.coerceAtLeast(0)..min(first + count, branch.entries.lastIndex)
                    }
                }
            }

            val line = MaterialTheme.colorScheme.outlineVariant
            val active = MaterialTheme.colorScheme.primary
            Canvas(Modifier.fillMaxSize().onGloballyPositioned { scroller.coordinates = it }) {
                val camera = tab.treeCamera
                val zoom = tab.treeZoom
                // Lines keep their thickness on screen when the tree is zoomed out.
                val thin = 1.5.dp.toPx() / min(zoom, 1f)
                val thick = 2.5.dp.toPx() / min(zoom, 1f)
                withTransform({
                    scale(zoom, zoom, Offset.Zero)
                    translate(-camera.x, -camera.y)
                }) {
                    for (column in 1 until branches.size) {
                        val parent = branches[column - 1]
                        val branch = branches[column]
                        val from = Offset(
                            (column - 1) * columnStep + nodeWidth,
                            parent.top + parent.expanded * rowStep + nodeHeight / 2,
                        )
                        fun connect(index: Int) {
                            val to = Offset(column * columnStep, branch.top + index * rowStep + nodeHeight / 2)
                            val bend = (from.x + to.x) / 2
                            val curve = Path().apply {
                                moveTo(from.x, from.y)
                                cubicTo(bend, from.y, bend, to.y, to.x, to.y)
                            }
                            val open = index == branch.expanded
                            drawPath(curve, if (open) active else line, style = Stroke(if (open) thick else thin))
                        }
                        shown.value[column].forEach { if (it != branch.expanded) connect(it) }
                        // Drawn last, so that the way down stays on top.
                        if (branch.expanded >= 0) connect(branch.expanded)
                    }
                }
            }

            Box(
                Modifier.fillMaxSize().pointerInput(tab) {
                    val velocity = VelocityTracker()
                    // Watched ahead of the cards, so that a drag or pinch is never taken as a tap.
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        motion[0]?.cancel()
                        velocity.resetTracking()
                        var travelled = Offset.Zero
                        var moving = false
                        var pinched = false
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            // Something above, such as a drag to the other pane, has the touch.
                            if (drag?.held != null || event.changes.any { it.isConsumed }) break
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) {
                                if (moving) event.changes.forEach { it.consume() }
                                if (moving && !pinched) {
                                    val speed = velocity.calculateVelocity()
                                    val zoom = tab.treeZoom
                                    motion[0] = scope.launch {
                                        AnimationState(
                                            Offset.VectorConverter,
                                            tab.treeCamera,
                                            Offset(-speed.x / zoom, -speed.y / zoom),
                                        ).animateDecay(exponentialDecay(frictionMultiplier = 1.5f)) {
                                            tab.treeCamera = limit(value, zoom)
                                        }
                                    }
                                }
                                break
                            }
                            val pan = event.calculatePan()
                            val old = tab.treeZoom
                            if (pressed.size > 1) {
                                moving = true
                                pinched = true
                                val zoom = (old * event.calculateZoom()).coerceIn(MIN_ZOOM, MAX_ZOOM)
                                val middle = event.calculateCentroid()
                                if (middle != Offset.Unspecified) {
                                    // What was between the fingers stays between them.
                                    tab.treeCamera = limit(tab.treeCamera + (middle - pan) / old - middle / zoom, zoom)
                                    tab.treeZoom = zoom
                                }
                            } else {
                                travelled += pan
                                if (travelled.getDistance() > viewConfiguration.touchSlop) moving = true
                                if (moving) {
                                    velocity.addPosition(pressed[0].uptimeMillis, pressed[0].position)
                                    tab.treeCamera = limit(tab.treeCamera - pan / old, old)
                                }
                            }
                            if (moving) event.changes.forEach { it.consume() }
                        }
                    }
                },
            ) {
                branches.forEachIndexed { column, branch ->
                    shown.value[column].forEach { index ->
                        val entry = branch.entries[index]
                        key(column, entry.path) {
                            val place = Modifier
                                .absoluteOffset {
                                    IntOffset(
                                        ((column * columnStep - tab.treeCamera.x) * tab.treeZoom).roundToInt(),
                                        ((branch.top + index * rowStep - tab.treeCamera.y) * tab.treeZoom).roundToInt(),
                                    )
                                }
                                .graphicsLayer {
                                    scaleX = tab.treeZoom
                                    scaleY = tab.treeZoom
                                    transformOrigin = TransformOrigin(0f, 0f)
                                }
                                .size(with(density) { nodeWidth.toDp() }, with(density) { nodeHeight.toDp() })
                            Node(
                                model = model,
                                tab = tab,
                                entry = entry,
                                isVolume = column == 0,
                                expanded = column == 0 || index == branch.expanded,
                                selected = column > 0 && entry.path in tab.selection,
                                highlighted = entry.path == tab.highlight,
                                modifier = place.dropTarget(entry.path.takeIf { entry.isDir }),
                                onClick = { onOpen(entry) },
                                onLongClick = { if (column > 0) onSelect(entry) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Node(
    model: FilesViewModel,
    tab: Tab,
    entry: Entry,
    isVolume: Boolean,
    expanded: Boolean,
    selected: Boolean,
    highlighted: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val context = LocalContext.current
    val known = "${entry.path}\n${entry.modified}\n${model.showHidden}\n${model.revision}"
    val detail by produceState(
        if (entry.isDir) tab.details[known].orEmpty() else formatSize(entry.size),
        entry.path, entry.size, known,
    ) {
        if (!entry.isDir) {
            value = formatSize(entry.size)
            return@produceState
        }
        tab.details[known]?.let {
            value = it
            return@produceState
        }
        val storage = Storage.of(entry.path)
        value = try {
            val found = if (isVolume) {
                withContext(Dispatchers.IO) { storage.space(entry.path) }?.let { formatSize(it.total) }.orEmpty()
            } else if (withContext(Dispatchers.IO) { storage.isRestricted(context, entry.path) }) {
                "Restricted"
            } else {
                val count = storage.count(entry.path, model.showHidden)
                if (count == 1) "1 item" else "$count items"
            }
            found.also { tab.details[known] = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Not kept, so that it is tried again.
            "Can't read"
        }
    }
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier.semantics { if (entry.isDir) stateDescription = if (expanded) "Expanded" else "Collapsed" },
        shape = MaterialTheme.shapes.medium,
        color = when {
            selected -> colors.secondaryContainer
            expanded || highlighted -> colors.primaryContainer
            else -> colors.surfaceContainerHigh
        },
        border = if (expanded || highlighted) BorderStroke(2.dp, colors.primary) else null,
    ) {
        Row(
            Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isVolume) {
                val removable = model.volumes.firstOrNull { it.location == entry.path }?.removable == true
                Icon(
                    if (removable) Icons.Rounded.SdStorage else Icons.Rounded.Smartphone,
                    null,
                    Modifier.size(36.dp),
                )
            } else {
                val roots = model.volumes.mapTo(HashSet()) { it.location }
                EntryIcon(entry, 40.dp, selected, folderBadge(entry, roots))
            }
            Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                Text(entry.label, style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    if (entry.path in tab.unreadable) "Can't read" else detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            if (entry.isDir) {
                Icon(
                    if (expanded) Icons.Rounded.KeyboardArrowDown
                    else Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    null,
                    Modifier.size(20.dp),
                )
            }
        }
    }
}
