@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)

package dev.facet.files.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Slideshow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.facet.files.FilesViewModel
import dev.facet.files.core.Entry
import dev.facet.files.core.formatSize
import dev.facet.files.storage.Storage
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val MAX_ZOOM = 8f
private val SLIDE_SECONDS = listOf(3, 5, 10)

/** Swipe between [images]; pinch or double tap to zoom. */
@Composable
fun GalleryScreen(model: FilesViewModel, images: List<Entry>, start: Int) {
    val context = LocalContext.current
    val view = LocalView.current
    val haptics = rememberHaptics()
    val pager = rememberPagerState(start.coerceIn(images.indices)) { images.size }
    val entry = images[pager.currentPage.coerceIn(images.indices)]
    var seconds by rememberSaveable { mutableStateOf(0) }
    var choosing by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf(false) }
    val playing = seconds > 0

    DisposableEffect(playing) {
        view.keepScreenOn = playing
        onDispose { view.keepScreenOn = false }
    }
    LaunchedEffect(seconds, pager.settledPage) {
        if (seconds > 0 && images.size > 1) {
            delay(seconds * 1000L)
            pager.animateScrollToPage((pager.settledPage + 1) % images.size)
        }
    }

    Page(
        "${pager.currentPage + 1} / ${images.size} · ${entry.label}",
        onBack = { if (playing) seconds = 0 else model.overlay = null },
        actions = {
            ActionIcon(if (playing) Icons.Rounded.Stop else Icons.Rounded.Slideshow, "Slideshow") {
                if (playing) seconds = 0 else choosing = true
            }
            DropdownMenu(choosing, onDismissRequest = { choosing = false }) {
                SLIDE_SECONDS.forEach {
                    DropdownMenuItem(
                        text = { Text("Every $it seconds") },
                        onClick = {
                            haptics.tap()
                            seconds = it
                            choosing = false
                        },
                    )
                }
            }
            ActionIcon(Icons.Rounded.Info, "Information") {
                seconds = 0
                details = true
            }
            ActionIcon(Icons.AutoMirrored.Rounded.OpenInNew, "Open with") {
                openExternally(context, entry)?.let { model.message = it }
            }
        },
    ) {
        HorizontalPager(pager, Modifier.fillMaxSize().background(Color.Black), key = { images[it].path }) { page ->
            ZoomableImage(images[page], current = page == pager.settledPage) { seconds = 0 }
        }
    }

    if (details) {
        ModalBottomSheet(onDismissRequest = { details = false }) {
            val rows by produceState<List<Pair<String, String>>?>(null, entry.path) {
                value = withContext(Dispatchers.IO) { describeImage(entry) }
            }
            Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding()) {
                if (rows == null) Text("Reading…", Modifier.padding(24.dp))
                rows?.forEach { (name, value) ->
                    ListItem(headlineContent = { Text(value) }, overlineContent = { Text(name) })
                }
            }
        }
    }
}

@Composable
private fun ZoomableImage(entry: Entry, current: Boolean, onTap: () -> Unit) {
    val context = LocalContext.current
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var box by remember { mutableStateOf(IntSize.Zero) }
    val bitmap by produceState<Result<Bitmap?>?>(null, entry.path, entry.modified) {
        value = withContext(Dispatchers.IO) { runCatching { decodeSampled(context, entry.path, 3072) } }
    }
    val image = bitmap?.getOrNull()
    LaunchedEffect(current) {
        if (!current) {
            scale = 1f
            offset = Offset.Zero
        }
    }

    /** Keeps the picture from being dragged off the screen. */
    fun clamp(wanted: Offset, zoom: Float): Offset {
        val picture = image ?: return Offset.Zero
        val fit = min(box.width.toFloat() / picture.width, box.height.toFloat() / picture.height)
        val x = ((picture.width * fit * zoom - box.width) / 2).coerceAtLeast(0f)
        val y = ((picture.height * fit * zoom - box.height) / 2).coerceAtLeast(0f)
        return Offset(wanted.x.coerceIn(-x, x), wanted.y.coerceIn(-y, y))
    }

    /** Zooms so that the point under [focus] stays under it. */
    fun zoomTo(target: Float, focus: Offset, pan: Offset) {
        val next = target.coerceIn(1f, MAX_ZOOM)
        val from = focus - Offset(box.width / 2f, box.height / 2f)
        offset = clamp((offset - from) * (next / scale) + from + pan, next)
        scale = next
    }

    Box(
        Modifier
            .fillMaxSize()
            .clipToBounds()
            .onSizeChanged { box = it }
            .pointerInput(image) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = {
                        if (scale > 1f) zoomTo(1f, it, Offset.Zero) else zoomTo(3f, it, Offset.Zero)
                    },
                )
            }
            .pointerInput(image) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val pinching = event.changes.count { it.pressed } > 1
                        if (pinching || scale > 1f) {
                            val before = offset
                            val focus = event.calculateCentroid(useCurrent = false)
                            if (focus != Offset.Unspecified) {
                                zoomTo(scale * event.calculateZoom(), focus, event.calculatePan())
                            }
                            // At an edge the drag is left for the pager.
                            if (pinching || offset != before) {
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        when {
            image != null -> Image(
                image.asImageBitmap(),
                entry.label,
                Modifier.fillMaxSize().graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
            )
            bitmap != null -> Text("Cannot display this image", color = Color.White)
            else -> Text("Loading…", color = Color.White)
        }
    }
}

/** File facts, then whatever the camera recorded. */
private fun describeImage(entry: Entry): List<Pair<String, String>> {
    val storage = Storage.of(entry.path)
    val rows = mutableListOf(
        "Name" to entry.label,
        "Size" to formatSize(entry.size),
        "Modified" to formatDate(entry.modified),
    )
    runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        storage.openInput(entry.path).use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth > 0) rows += "Dimensions" to "${bounds.outWidth} × ${bounds.outHeight}"
    }
    runCatching {
        storage.openInput(entry.path).use { input ->
            val exif = ExifInterface(input)
            fun add(name: String, tag: String, format: (String) -> String = { it }) {
                exif.getAttribute(tag)?.trim()?.takeIf { it.isNotEmpty() }?.let { rows += name to format(it) }
            }
            add("Taken", ExifInterface.TAG_DATETIME_ORIGINAL)
            add("Camera maker", ExifInterface.TAG_MAKE)
            add("Camera", ExifInterface.TAG_MODEL)
            add("Lens", ExifInterface.TAG_LENS_MODEL)
            add("Exposure", ExifInterface.TAG_EXPOSURE_TIME) { value ->
                val time = value.toDoubleOrNull()
                if (time != null && time > 0 && time < 1) "1/${Math.round(1 / time)} s" else "$value s"
            }
            add("Aperture", ExifInterface.TAG_F_NUMBER) { "f/$it" }
            add("ISO", ExifInterface.TAG_ISO_SPEED_RATINGS)
            add("Focal length", ExifInterface.TAG_FOCAL_LENGTH) { value ->
                val parts = value.split('/').mapNotNull { it.toDoubleOrNull() }
                if (parts.size == 2 && parts[1] != 0.0) "%.1f mm".format(parts[0] / parts[1]) else "$value mm"
            }
            val place = FloatArray(2)
            @Suppress("DEPRECATION")
            if (exif.getLatLong(place)) rows += "Location" to "%.5f, %.5f".format(place[0], place[1])
        }
    }
    return rows
}
