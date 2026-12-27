package dev.facet.files.ui

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.facet.files.FilesViewModel
import dev.facet.files.core.Entry
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** PdfRenderer allows one open page at a time and is not thread safe. */
private class PdfDocument(path: String) {
    private val descriptor = ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = try {
        synchronized(PdfLock) { PdfRenderer(descriptor) }
    } catch (e: Exception) {
        descriptor.close()
        throw e
    }
    private var closed = false
    val pages = renderer.pageCount

    /** Null once the viewer has been closed. */
    fun render(index: Int, width: Int): Bitmap? = synchronized(PdfLock) {
        if (closed) null else drawPage(index, width)
    }

    private fun drawPage(index: Int, width: Int): Bitmap =
        renderer.openPage(index).use { page ->
            val height = (width.toLong() * page.height / page.width).toInt().coerceIn(1, width * 4)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            // Pages are transparent where nothing is drawn.
            bitmap.eraseColor(android.graphics.Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            bitmap
        }

    fun close() = synchronized(PdfLock) {
        if (!closed) {
            closed = true
            renderer.close()
            descriptor.close()
        }
    }
}

@Composable
fun PdfScreen(model: FilesViewModel, entry: Entry) {
    val context = LocalContext.current
    val opened by produceState<Result<PdfDocument>?>(null, entry.path) {
        value = withContext(Dispatchers.IO) { runCatching { PdfDocument(entry.path) } }
    }
    val document = opened?.getOrNull()
    DisposableEffect(document) { onDispose { document?.close() } }
    val list = rememberLazyListState()
    val title =
        if (document == null) entry.name
        else "${list.firstVisibleItemIndex + 1} / ${document.pages} · ${entry.name}"

    Page(
        title,
        onBack = { model.overlay = null },
        actions = {
            TextButton(onClick = { openExternally(context, entry)?.let { model.message = it } }) { Text("Open with") }
        },
    ) {
        var zoom by remember { mutableFloatStateOf(1f) }
        var shift by remember { mutableFloatStateOf(0f) }
        BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
            val screen = constraints.maxWidth
            // Sharper than the screen, so that zoomed text stays readable.
            val renderWidth = (screen * 3 / 2).coerceIn(1, 2048)
            when {
                opened == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                document == null -> Text(
                    "Cannot open this PDF. It may be damaged or protected by a password.",
                    Modifier.align(Alignment.Center).padding(32.dp),
                )
                else -> LazyColumn(
                    state = list,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        // Two fingers zoom. One finger still scrolls, and also pans sideways when zoomed.
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false)
                                do {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val pinching = event.changes.count { it.pressed } > 1
                                    if (pinching || zoom > 1f) {
                                        if (pinching) zoom = (zoom * event.calculateZoom()).coerceIn(1f, 4f)
                                        val limit = screen * (zoom - 1f) / 2f
                                        shift = (shift + event.calculatePan().x).coerceIn(-limit, limit)
                                    }
                                    if (pinching) {
                                        event.changes.forEach { if (it.positionChanged()) it.consume() }
                                    }
                                } while (event.changes.any { it.pressed })
                            }
                        }
                        .graphicsLayer {
                            scaleX = zoom
                            scaleY = zoom
                            translationX = shift
                        },
                ) {
                    items(document.pages) { index -> PdfPage(document, index, renderWidth) }
                }
            }
        }
    }
}

@Composable
private fun PdfPage(document: PdfDocument, index: Int, width: Int) {
    val page by produceState<Result<Bitmap?>?>(null, document, index, width) {
        value = withContext(Dispatchers.IO) { runCatching { document.render(index, width) } }
    }
    val bitmap = page?.getOrNull()
    if (bitmap != null) {
        Image(
            bitmap.asImageBitmap(),
            "Page ${index + 1}",
            Modifier.fillMaxWidth().aspectRatio(bitmap.width.toFloat() / bitmap.height),
        )
    } else {
        Surface(color = Color.White) {
            Box(Modifier.fillMaxWidth().aspectRatio(0.71f).background(Color.White), contentAlignment = Alignment.Center) {
                if (page == null) CircularProgressIndicator()
                else Text("Page ${index + 1} could not be shown", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
