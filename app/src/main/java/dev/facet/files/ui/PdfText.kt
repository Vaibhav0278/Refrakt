package dev.facet.files.ui

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import dev.facet.files.storage.Storage
import java.io.Closeable

/**
 * A page's text in reading order. [boxes] has left, top, right, bottom for each
 * character, as fractions of the page; spaces and line breaks have no box.
 */
class PageText(val text: String, private val boxes: FloatArray) {
    fun hasBox(index: Int) = boxes[index * 4 + 2] > boxes[index * 4]
    fun left(index: Int) = boxes[index * 4]
    fun top(index: Int) = boxes[index * 4 + 1]
    fun right(index: Int) = boxes[index * 4 + 2]
    fun bottom(index: Int) = boxes[index * 4 + 3]

    /** The character closest to a point, or -1 on a page without text. */
    fun nearest(x: Float, y: Float): Int {
        var best = -1
        var distance = Float.MAX_VALUE
        for (i in text.indices) {
            if (!hasBox(i)) continue
            val dx = maxOf(left(i) - x, 0f, x - right(i))
            val dy = maxOf(top(i) - y, 0f, y - bottom(i))
            // Staying on the line matters more than being close along it.
            val d = dx * dx + dy * dy * 25
            if (d < distance) {
                distance = d
                best = i
            }
        }
        return best
    }
}

data class Heading(val title: String, val page: Int, val depth: Int)

private class Collector : PDFTextStripper() {
    private val text = StringBuilder()
    private var boxes = FloatArray(4096)
    private var width = 1f
    private var height = 1f

    init {
        sortByPosition = true
    }

    private fun add(character: Char, left: Float, top: Float, right: Float, bottom: Float) {
        val at = text.length * 4
        if (at + 4 > boxes.size) boxes = boxes.copyOf(boxes.size * 2)
        boxes[at] = left
        boxes[at + 1] = top
        boxes[at + 2] = right
        boxes[at + 3] = bottom
        text.append(character)
    }

    override fun writeString(string: String?, textPositions: MutableList<TextPosition>?) {
        textPositions.orEmpty().forEach { position ->
            val x = position.xDirAdj / width
            val wide = position.widthDirAdj / width
            val baseline = position.yDirAdj
            val tall = position.heightDir
            val unicode = position.unicode ?: return@forEach
            unicode.forEach {
                add(it, x, (baseline - tall * 1.3f) / height, x + wide, (baseline + tall * 0.35f) / height)
            }
        }
    }

    override fun writeWordSeparator() = add(' ', 0f, 0f, 0f, 0f)

    override fun writeLineSeparator() = add('\n', 0f, 0f, 0f, 0f)

    fun read(document: PDDocument, index: Int): PageText {
        val page = document.getPage(index)
        val box = page.cropBox
        val turned = page.rotation % 180 != 0
        width = (if (turned) box.height else box.width).coerceAtLeast(1f)
        height = (if (turned) box.width else box.height).coerceAtLeast(1f)
        text.setLength(0)
        startPage = index + 1
        endPage = index + 1
        getText(document)
        return PageText(text.toString(), boxes.copyOf(text.length * 4))
    }
}

/**
 * Text and outline of one PDF, read only when first asked for. Every call
 * blocks and may throw.
 */
class PdfText(private val context: Context, private val path: String) : Closeable {
    private var document: PDDocument? = null
    private var closed = false
    private val pages = object : LinkedHashMap<Int, PageText>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, PageText>?) = size > 40
    }

    private fun open(): PDDocument {
        check(!closed) { "Closed" }
        document?.let { return it }
        PDFBoxResourceLoader.init(context.applicationContext)
        return Storage.of(path).openInput(path).use {
            PDDocument.load(it, MemoryUsageSetting.setupTempFileOnly())
        }.also { document = it }
    }

    @Synchronized
    fun page(index: Int): PageText = pages[index] ?: Collector().read(open(), index).also { pages[index] = it }

    @Synchronized
    fun outline(): List<Heading> {
        val pdf = open()
        val found = ArrayList<Heading>()
        // Track actual outline nodes, not only headings with valid destinations:
        // malformed entries can form sibling or child cycles without adding results.
        val visited = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<COSDictionary, Boolean>()
        )
        fun walk(node: PDOutlineNode, depth: Int) {
            var item = node.firstChild
            while (item != null && found.size < 2000 && depth < 12 && visited.size < 20_000) {
                // PDFBox may create a new PDOutlineItem wrapper on each access.
                // The underlying COS dictionary is the stable node identity.
                if (!visited.add(item.cosObject)) break
                val page = runCatching { item.findDestinationPage(pdf)?.let { pdf.pages.indexOf(it) } }.getOrNull()
                if (page != null && page >= 0) found.add(Heading(item.title.orEmpty(), page, depth))
                walk(item, depth + 1)
                item = item.nextSibling
            }
        }
        pdf.documentCatalog.documentOutline?.let { walk(it, 0) }
        return found
    }

    @Synchronized
    override fun close() {
        closed = true
        pages.clear()
        runCatching { document?.close() }
        document = null
    }
}
