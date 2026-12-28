package dev.facet.files.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.media.ThumbnailUtils
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import dev.facet.files.core.Entry
import dev.facet.files.core.FileKind
import dev.facet.files.core.kind
import dev.facet.files.storage.Storage
import java.io.File
import java.util.Collections
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

private const val SIDE = 192

/** Android's PDF engine must not be entered from two threads. */
object PdfLock

private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
}

/** Files that have no preview, so that scrolling does not retry them. */
private val failed: MutableSet<String> = Collections.synchronizedSet(HashSet())

/** Limits how many files are decoded at once while scrolling. */
private val permits = Semaphore(3)

fun hasThumbnail(kind: FileKind) = when (kind) {
    FileKind.IMAGE, FileKind.VIDEO, FileKind.PDF, FileKind.TEXT, FileKind.APK -> true
    else -> false
}

suspend fun thumbnail(context: Context, entry: Entry): Bitmap? {
    if (!hasThumbnail(entry.kind)) return null
    val key = "${entry.path}:${entry.modified}:${entry.size}"
    cache.get(key)?.let { return it }
    if (key in failed) return null
    return permits.withPermit {
        withContext(Dispatchers.IO) {
            // runCatching also catches running out of memory on a huge file.
            val made = runCatching {
                when (entry.kind) {
                    FileKind.IMAGE -> decodeSampled(context, entry.path, SIDE)
                    FileKind.VIDEO -> Storage.of(entry.path).localFile(entry.path)?.let { videoFrame(it) }
                    FileKind.PDF -> pdfCover(entry.path)
                    FileKind.TEXT -> textPreview(entry.path)
                    FileKind.APK -> Storage.of(entry.path).localFile(entry.path)?.let { apkIcon(context, it.path) }
                    else -> null
                }
            }.getOrNull()
            if (made != null) cache.put(key, made) else failed.add(key)
            made
        }
    }
}

/** Decodes an image no larger than roughly [target] pixels on its long side. */
fun decodeSampled(context: Context, location: String, target: Int): Bitmap? {
    val storage = Storage.of(location)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        // Also handles animated WebP and GIF (first frame) and HEIF.
        runCatching {
            val source = storage.localFile(location)?.let { ImageDecoder.createSource(it) }
                ?: ImageDecoder.createSource(context.contentResolver, storage.contentUri(context, location))
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val width = info.size.width
                val height = info.size.height
                val longest = maxOf(width, height)
                if (longest > target) {
                    decoder.setTargetSize(
                        (width.toLong() * target / longest).toInt().coerceAtLeast(1),
                        (height.toLong() * target / longest).toInt().coerceAtLeast(1),
                    )
                }
            }
        }.getOrNull()?.let { return it }
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    storage.openInput(location).use { BitmapFactory.decodeStream(it, null, bounds) }
    val longest = maxOf(bounds.outWidth, bounds.outHeight)
    if (longest <= 0) return null
    var sample = 1
    while (longest / sample > target) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    return storage.openInput(location).use { BitmapFactory.decodeStream(it, null, options) }
}

@Suppress("DEPRECATION")
private fun videoFrame(file: File): Bitmap? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        ThumbnailUtils.createVideoThumbnail(file, Size(SIDE, SIDE), null)
    } else {
        ThumbnailUtils.createVideoThumbnail(file.path, MediaStore.Images.Thumbnails.MINI_KIND)
    }

private fun pdfCover(path: String): Bitmap? = synchronized(PdfLock) {
    Storage.of(path).openDescriptor(path).use { descriptor ->
        PdfRenderer(descriptor).use { renderer ->
            renderer.openPage(0).use { page ->
                val scale = SIDE.toFloat() / maxOf(page.width, page.height)
                val bitmap = Bitmap.createBitmap(
                    (page.width * scale).toInt().coerceAtLeast(1),
                    (page.height * scale).toInt().coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888,
                )
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bitmap
            }
        }
    }
}

/** The first lines of the file, drawn as a small page. */
private fun textPreview(path: String): Bitmap? {
    val bytes = ByteArray(1500)
    val count = Storage.of(path).openInput(path).use { it.read(bytes) }
    if (count <= 0) return null
    val text = String(bytes, 0, count, Charsets.UTF_8)
    // Binary content would only draw as noise.
    if (text.isBlank() || '\u0000' in text) return null
    val bitmap = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888)
    bitmap.eraseColor(Color.WHITE)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.DKGRAY
        textSize = 15f
        typeface = Typeface.MONOSPACE
    }
    text.lineSequence().take(10).forEachIndexed { index, line ->
        canvas.drawText(line.replace('\t', ' ').take(24), 10f, 24f + index * 17f, paint)
    }
    return bitmap
}

private fun apkIcon(context: Context, path: String): Bitmap? {
    val manager = context.packageManager
    val info = manager.getPackageArchiveInfo(path, 0)?.applicationInfo ?: return null
    info.sourceDir = path
    info.publicSourceDir = path
    val icon = info.loadIcon(manager)
    val bitmap = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888)
    icon.setBounds(0, 0, SIDE, SIDE)
    icon.draw(Canvas(bitmap))
    return bitmap
}
