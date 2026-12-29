package dev.facet.files.core

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** [bom] is whether the byte order mark is written at the start of the file. */
data class TextEncoding(val label: String, val charset: String, val bom: Boolean = false)

/** How a file was stored, so that saving puts it back the same way. */
data class TextFormat(val encoding: TextEncoding, val crlf: Boolean)

/** [text] always has plain newlines. */
data class DecodedText(val text: String, val format: TextFormat, val notice: String?)

private val utf8 = TextEncoding("UTF-8", "UTF-8")
private val latin1 = TextEncoding("ISO-8859-1", "ISO-8859-1")

val TEXT_ENCODINGS: List<TextEncoding> = listOf(
    utf8,
    TextEncoding("UTF-8 with BOM", "UTF-8", bom = true),
    TextEncoding("UTF-16 LE", "UTF-16LE", bom = true),
    TextEncoding("UTF-16 BE", "UTF-16BE", bom = true),
    latin1,
    TextEncoding("Windows-1252", "windows-1252"),
    TextEncoding("Windows-1251", "windows-1251"),
    TextEncoding("Shift_JIS", "Shift_JIS"),
    TextEncoding("GBK", "GBK"),
    TextEncoding("Big5", "Big5"),
    TextEncoding("EUC-KR", "EUC-KR"),
)

private fun markOf(charset: String): ByteArray = when (charset) {
    "UTF-8" -> byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
    "UTF-16LE" -> byteArrayOf(0xFF.toByte(), 0xFE.toByte())
    "UTF-16BE" -> byteArrayOf(0xFE.toByte(), 0xFF.toByte())
    else -> ByteArray(0)
}

/** Mostly Latin text in UTF-16 has a zero in every other byte. */
private fun guessUtf16(bytes: ByteArray): TextEncoding? {
    if (bytes.size < 2 || bytes.size % 2 != 0) return null
    var even = 0
    var odd = 0
    for (i in bytes.indices) if (bytes[i] == 0.toByte()) if (i % 2 == 0) even++ else odd++
    val half = bytes.size / 2
    return when {
        odd > half / 2 && even == 0 -> TextEncoding("UTF-16 LE", "UTF-16LE")
        even > half / 2 && odd == 0 -> TextEncoding("UTF-16 BE", "UTF-16BE")
        else -> null
    }
}

private fun ByteArray.startsWithMark(mark: ByteArray) =
    mark.isNotEmpty() && size >= mark.size && mark.indices.all { this[it] == mark[it] }

/** Strict: decoding that loses anything would corrupt the file when saved. Null if it cannot. */
private fun strict(bytes: ByteArray, from: Int, charset: String): String? = try {
    Charset.forName(charset).newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes, from, bytes.size - from))
        .toString()
} catch (e: CharacterCodingException) {
    null
}

fun decodeText(bytes: ByteArray, chosen: TextEncoding?): DecodedText {
    var notice: String? = null
    var encoding: TextEncoding
    var raw: String
    if (chosen != null) {
        val mark = markOf(chosen.charset)
        val marked = bytes.startsWithMark(mark)
        encoding = chosen.copy(
            bom = marked,
            label = if (chosen.charset == "UTF-8" && marked) "UTF-8 with BOM" else chosen.label.removeSuffix(" with BOM"),
        )
        raw = requireNotNull(strict(bytes, if (marked) mark.size else 0, chosen.charset)) {
            "This file is not valid ${chosen.label}"
        }
    } else {
        val marked = TEXT_ENCODINGS.firstOrNull { it.bom && bytes.startsWithMark(markOf(it.charset)) }
        val found = if (marked != null) {
            strict(bytes, markOf(marked.charset).size, marked.charset)?.let { marked to it }
        } else {
            strict(bytes, 0, "UTF-8")?.let { utf8 to it }
        }
        if (found != null) {
            encoding = found.first
            raw = found.second
        } else {
            // Every byte has a meaning in ISO-8859-1, so nothing is lost.
            encoding = latin1
            raw = requireNotNull(strict(bytes, 0, "ISO-8859-1"))
            notice = "Not UTF-8, so opened as ISO-8859-1. Use \"Reopen with encoding\" if letters look wrong."
        }
        if ('\u0000' in raw) {
            val wide = guessUtf16(bytes)
            val text = wide?.let { strict(bytes, 0, it.charset) }
            require(wide != null && text != null && '\u0000' !in text) { "This does not look like a text file" }
            encoding = wide
            raw = text
            notice = null
        }
    }
    // Only a file that uses Windows line endings throughout is converted.
    val pairs = Regex("\r\n").findAll(raw).count()
    val crlf = pairs > 0 && raw.count { it == '\n' } == pairs && raw.count { it == '\r' } == pairs
    val text = if (crlf) raw.replace("\r\n", "\n") else raw
    val format = TextFormat(encoding, crlf)
    if (!runCatching { encodeText(text, format) }.getOrNull().contentEquals(bytes)) {
        notice = "Saving in ${encoding.label} would change some bytes of this file."
    }
    return DecodedText(text, format, notice)
}

fun encodeText(text: String, format: TextFormat): ByteArray {
    val lines = if (format.crlf) text.replace("\r\n", "\n").replace("\n", "\r\n") else text
    val encoded = try {
        Charset.forName(format.encoding.charset).newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .encode(CharBuffer.wrap(lines))
    } catch (e: CharacterCodingException) {
        throw IllegalArgumentException(
            "Some characters cannot be written in ${format.encoding.label}. Use \"Save with encoding\".",
        )
    }
    val mark = if (format.encoding.bom) markOf(format.encoding.charset) else ByteArray(0)
    return mark + ByteArray(encoded.remaining()).also { encoded.get(it) }
}
