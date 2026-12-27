package dev.facet.files.core

/** How to build new names when renaming several items. */
sealed interface RenameRule {
    /** "Holiday 01", "Holiday 02", ... */
    data class Number(val base: String, val start: Int) : RenameRule
    data class Replace(val find: String, val replacement: String) : RenameRule
    data class Affix(val prefix: String, val suffix: String) : RenameRule
}

/** New names in the order of [entries]. File extensions are always kept. */
fun newNames(entries: List<Entry>, rule: RenameRule): List<String> {
    val width = if (rule is RenameRule.Number) {
        maxOf(2, (rule.start.toLong() + entries.size - 1).toString().length)
    } else {
        0
    }
    return entries.mapIndexed { index, entry ->
        // A leading dot marks a hidden file, not an extension.
        val dot = if (entry.isDir) -1 else entry.name.lastIndexOf('.')
        val stem = if (dot > 0) entry.name.substring(0, dot) else entry.name
        val extension = if (dot > 0) entry.name.substring(dot) else ""
        val renamed = when (rule) {
            is RenameRule.Number -> {
                val number = (rule.start.toLong() + index).toString().padStart(width, '0')
                if (rule.base.isBlank()) number else "${rule.base} $number"
            }
            is RenameRule.Replace ->
                if (rule.find.isEmpty()) stem else stem.replace(rule.find, rule.replacement)
            is RenameRule.Affix -> rule.prefix + stem + rule.suffix
        }
        renamed + extension
    }
}

/** Why these names cannot be used, or null if they can. */
fun renameProblem(names: List<String>): String? = when {
    names.any { it.isBlank() || it == "." || it == ".." || '/' in it } -> "Some names are not allowed"
    names.distinctBy { it.lowercase() }.size != names.size -> "Two items would get the same name"
    else -> null
}
