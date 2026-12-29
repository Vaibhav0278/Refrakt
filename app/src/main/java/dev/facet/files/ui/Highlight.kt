package dev.facet.files.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation

private class Rule(pattern: String, val color: (Palette) -> Color) {
    val regex = Regex(pattern, RegexOption.MULTILINE)
}

private data class Palette(val comment: Color, val string: Color, val number: Color, val word: Color, val name: Color)

private val light = Palette(
    Color(0xFF6A737D), Color(0xFF1B7F3B), Color(0xFF9A5B00), Color(0xFF7B2FBE), Color(0xFF0B65C2),
)
private val dark = Palette(
    Color(0xFF8B949E), Color(0xFF8CD790), Color(0xFFF0B866), Color(0xFFD2A8FF), Color(0xFF79C0FF),
)

// Written without "a|b" inside a repeat, which can exhaust the stack on long strings.
private const val DOUBLE = "\"[^\"\\\\\n]*+(?:\\\\.[^\"\\\\\n]*+)*+\""
private const val SINGLE = "'[^'\\\\\n]*+(?:\\\\.[^'\\\\\n]*+)*+'"
private const val CHARACTER = "'(?:\\\\.|[^'\\\\\n])'"
private const val BLOCK = "/\\*[^*]*+\\*++(?:[^/*][^*]*+\\*++)*+/"
private const val SLASH = "//[^\n]*+"
private const val HASH = "(?<![^\\s])#[^\n]*+"
private const val NUMBER = "\\b(?:0x[0-9a-fA-F_]+|\\d[\\d_]*(?:\\.\\d+)?)[a-zA-Z]{0,3}\\b"

private fun words(list: String) = "\\b(?:${list.replace(' ', '|')})\\b"

private val comment = { p: Palette -> p.comment }
private val string = { p: Palette -> p.string }
private val number = { p: Palette -> p.number }
private val word = { p: Palette -> p.word }
private val named = { p: Palette -> p.name }

private fun code(keywords: String, quote: String) = listOf(
    Rule("$SLASH|$BLOCK", comment),
    Rule("$DOUBLE|$quote", string),
    Rule(NUMBER, number),
    Rule(words(keywords), word),
)

private fun config(keywords: String) = listOf(
    Rule(HASH, comment),
    Rule("$DOUBLE|$SINGLE", string),
    Rule("^[ \t]*+[\\w.-]++(?=[ \t]*+[:=])", named),
    Rule(NUMBER, number),
    Rule(words(keywords), word),
)

private val languages: Map<String, List<Rule>> = buildMap {
    fun add(extensions: String, rules: List<Rule>) = extensions.split(' ').forEach { put(it, rules) }
    val jvm = "abstract as break case catch class companion const continue data default do else enum extends false " +
        "final finally for fun if implements import in interface internal is new null object override package " +
        "private protected public return sealed static super switch this throw throws true try val var void when while " +
        "boolean byte char double float int long short def"
    add("kt kts java gradle", code(jvm, CHARACTER))
    add(
        "rs",
        code(
            "as async await break const continue crate dyn else enum extern false fn for if impl in let loop match " +
                "mod move mut pub ref return self Self static struct super trait true type unsafe use where while",
            CHARACTER,
        ),
    )
    add(
        "c h cpp",
        code(
            "auto bool break case catch char class const continue default delete do double else enum extern false " +
                "float for goto if include inline int long namespace new nullptr private protected public return " +
                "short signed sizeof static struct switch template this throw true try typedef union unsigned using " +
                "virtual void volatile while define",
            CHARACTER,
        ),
    )
    add(
        "js ts",
        code(
            "async await break case catch class const continue debugger default delete do else enum export extends " +
                "false finally for from function if import in instanceof interface let new null of return static " +
                "super switch this throw true try type typeof undefined var void while yield",
            SINGLE,
        ),
    )
    add("css", listOf(Rule(BLOCK, comment), Rule("$DOUBLE|$SINGLE", string), Rule("[\\w-]++(?=\\s*+:)", named), Rule(NUMBER, number)))
    add(
        "py",
        config(
            "and as assert async await break class continue def del elif else except False finally for from global " +
                "if import in is lambda None nonlocal not or pass raise return True try while with yield self",
        ),
    )
    add("sh", config("case do done elif else esac export fi for function if in local return then until while"))
    add("yml yaml toml ini conf properties", config("true false null yes no on off"))
    add(
        "json",
        listOf(
            Rule("$DOUBLE(?=\\s*+:)", named),
            Rule(DOUBLE, string),
            Rule(NUMBER, number),
            Rule(words("true false null"), word),
        ),
    )
    add(
        "xml html",
        listOf(
            Rule("<!--[\\s\\S]*?-->", comment),
            Rule("$DOUBLE|$SINGLE", string),
            Rule("</?[\\w:.-]++|/?>", word),
            Rule("[\\w:.-]++(?==)", named),
        ),
    )
    add("md", listOf(Rule("^#{1,6}[^\n]*+", word), Rule("`[^`\n]*+`", string), Rule("\\[[^\\]\n]*+]\\([^)\n]*+\\)", named)))
}

/** Colours [text]. Where two rules match, the one that starts first wins. */
private class Highlighter(private val rules: List<Rule>, private val palette: Palette) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val result = AnnotatedString.Builder(text.text)
        val source = text.text
        val next = arrayOfNulls<MatchResult>(rules.size)
        val spent = BooleanArray(rules.size)
        var from = 0
        while (from < source.length) {
            var best = -1
            rules.forEachIndexed { index, rule ->
                var match = next[index]
                if (!spent[index] && (match == null || match.range.first < from)) {
                    match = rule.regex.find(source, from)
                    next[index] = match
                    spent[index] = match == null
                }
                if (match != null && !spent[index] &&
                    (best < 0 || match.range.first < next[best]!!.range.first)
                ) {
                    best = index
                }
            }
            if (best < 0) break
            val range = next[best]!!.range
            result.addStyle(SpanStyle(color = rules[best].color(palette)), range.first, range.last + 1)
            from = maxOf(range.last + 1, from + 1)
        }
        return TransformedText(result.toAnnotatedString(), OffsetMapping.Identity)
    }
}

fun highlighter(extension: String, darkTheme: Boolean): VisualTransformation =
    languages[extension]?.let { Highlighter(it, if (darkTheme) dark else light) } ?: VisualTransformation.None
