package dev.facet.files.core

import java.nio.ByteBuffer

data class Entry(
    val path: String,
    val name: String,
    val isDir: Boolean,
    val size: Long,
    val modified: Long,
) {
    /** The name as it should be read; [name] keeps the exact bytes. */
    val label: String get() = name.shown()
    val extension: String get() = if (isDir) "" else name.substringAfterLast('.', "").lowercase()
}

/** Rust escapes bytes that are not UTF-8 into U+10FF80..U+10FFFF (see names.rs). */
private fun isEscape(codePoint: Int) = codePoint >= 0x10FF80

/** True if java.io.File cannot express this location. */
fun String.hasUnusualBytes(): Boolean = codePoints().anyMatch(::isEscape)

fun String.shown(): String {
    if (!hasUnusualBytes()) return this
    val out = StringBuilder()
    codePoints().forEach { out.appendCodePoint(if (isEscape(it)) 0xFFFD else it) }
    return out.toString()
}

/** Order matches the codes in Rust. */
enum class SortKey(val label: String) { NAME("Name"), SIZE("Size"), MODIFIED("Date modified"), TYPE("Type") }

enum class Conflict { KEEP_BOTH, OVERWRITE, SKIP }

enum class FileKind { FOLDER, IMAGE, VIDEO, AUDIO, TEXT, ARCHIVE, APK, PDF, OTHER }

private val kinds: Map<String, FileKind> = buildMap {
    fun add(kind: FileKind, list: String) = list.split(' ').forEach { put(it, kind) }
    add(FileKind.IMAGE, "jpg jpeg png gif webp bmp heic heif avif")
    add(FileKind.VIDEO, "mp4 mkv webm avi mov 3gp m4v")
    add(FileKind.AUDIO, "mp3 m4a aac wav flac ogg opus")
    add(FileKind.TEXT, "txt md log json xml yml yaml toml ini conf properties csv kt kts java rs c h cpp py js ts html css sh gradle")
    add(FileKind.ARCHIVE, "zip jar")
    add(FileKind.APK, "apk")
    add(FileKind.PDF, "pdf")
}

val Entry.kind: FileKind
    get() = if (isDir) FileKind.FOLDER else kinds[extension] ?: FileKind.OTHER

/** Decodes the big-endian entry list produced by `encode` in jni_api.rs. */
fun decodeEntries(bytes: ByteArray): List<Entry> {
    val buffer = ByteBuffer.wrap(bytes)
    fun text(): String {
        val length = buffer.int
        val result = String(bytes, buffer.position(), length, Charsets.UTF_8)
        buffer.position(buffer.position() + length)
        return result
    }
    return List(buffer.int) {
        val path = text()
        val name = text()
        Entry(path, name, buffer.get().toInt() != 0, buffer.long, buffer.long)
    }
}

fun formatSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    var value = bytes / 1024.0
    var unit = 0
    val units = arrayOf("KB", "MB", "GB", "TB")
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    return "%.1f %s".format(value, units[unit])
}
