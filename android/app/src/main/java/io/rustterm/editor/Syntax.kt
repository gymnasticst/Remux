package io.rustterm.editor

enum class Tok { PLAIN, COMMENT, STRING, NUMBER, KEYWORD, TYPE, FUNCTION, CONSTANT, PREPROC, VARIABLE, META, KEY, HEADING, EMPHASIS, LINK }

private val TOKS = Tok.values()

/** Compact list of (start, end, kind) triples for one line. Gaps are plain text. */
class SpanList {
    var size = 0
        private set
    private var data = IntArray(60)

    fun clear() {
        size = 0
    }

    fun add(start: Int, end: Int, kind: Tok) {
        if (end <= start) return
        if (size * 3 + 3 > data.size) data = data.copyOf(data.size * 2)
        data[size * 3] = start
        data[size * 3 + 1] = end
        data[size * 3 + 2] = kind.ordinal
        size++
    }

    fun start(i: Int) = data[i * 3]
    fun end(i: Int) = data[i * 3 + 1]
    fun kind(i: Int): Tok = TOKS[data[i * 3 + 2]]

    /** Kind at a character index (PLAIN if no span covers it). */
    fun kindAt(index: Int): Tok {
        for (i in 0 until size) if (index >= start(i) && index < end(i)) return kind(i)
        return Tok.PLAIN
    }
}

/** Tokenizes one line. [state] is whatever the previous line returned (0 at the start). */
interface Lexer {
    fun lex(line: String, state: Int, out: SpanList): Int
}

class Language(
    val id: String,
    val name: String,
    val lexer: Lexer,
    val lineComment: String?,
    val indentAfter: String = "{[(",
)

class StrDelim(val open: String, val close: String, val escape: Char? = '\\')

class LexConfig(
    val lineComments: List<String> = emptyList(),
    val blockStart: String? = null,
    val blockEnd: String? = null,
    val nestedBlock: Boolean = false,
    val strings: List<StrDelim> = emptyList(),
    val multiStrings: List<StrDelim> = emptyList(),
    val keywords: Set<String> = emptySet(),
    val types: Set<String> = emptySet(),
    val constants: Set<String> = emptySet(),
    val defKeywords: Map<String, Tok> = emptyMap(),
    val preprocessor: Boolean = false,
    val metaPrefix: Char? = null,
    val macroBang: Boolean = false,
    val dollarVars: Boolean = false,
    val identExtra: String = "",
    val stringPrefixes: Set<String> = emptySet(),
    val capitalizedTypes: Boolean = false,
    val rustLike: Boolean = false,
    val commentNeedsBoundary: Boolean = false,
)

/** Table-driven lexer for C-family, Python, Rust, Go, shell... State: low byte kind, upper bits argument. */
class GenericLexer(private val c: LexConfig) : Lexer {
    private val multi = c.multiStrings.withIndex().sortedByDescending { it.value.open.length }
    private val single = c.strings.sortedByDescending { it.open.length }
    private var ri = 0
    private var rd = 0
    private var closed = false

    private fun isIdentStart(ch: Char) = ch.isLetter() || ch == '_' || c.identExtra.indexOf(ch) >= 0
    private fun isIdentPart(ch: Char) = ch.isLetterOrDigit() || ch == '_' || c.identExtra.indexOf(ch) >= 0

    /** Scans a block comment body from [from] at nesting [depth]; sets ri (end index) and rd (remaining depth). */
    private fun scanBlock(line: String, from: Int, depth: Int) {
        val bs = c.blockStart!!
        val be = c.blockEnd!!
        var j = from
        var d = depth
        while (j < line.length) {
            if (c.nestedBlock && line.startsWith(bs, j)) {
                d++
                j += bs.length
            } else if (line.startsWith(be, j)) {
                d--
                j += be.length
                if (d == 0) break
            } else {
                j++
            }
        }
        ri = minOf(j, line.length)
        rd = d
    }

    private fun scanString(line: String, from: Int, d: StrDelim) {
        var j = from
        closed = false
        while (j < line.length) {
            val ch = line[j]
            if (d.escape != null && ch == d.escape) {
                j += 2
                continue
            }
            if (line.startsWith(d.close, j)) {
                j += d.close.length
                closed = true
                break
            }
            j++
        }
        ri = minOf(j, line.length)
    }

    private fun scanNumber(s: String, i: Int): Int {
        val n = s.length
        var j = i
        if (s[j] == '0' && j + 1 < n && "xXbBoO".indexOf(s[j + 1]) >= 0) {
            j += 2
            while (j < n && (s[j].isLetterOrDigit() || s[j] == '_')) j++
            return j
        }
        while (j < n && (s[j].isDigit() || s[j] == '_')) j++
        if (j + 1 < n && s[j] == '.' && s[j + 1].isDigit()) {
            j++
            while (j < n && (s[j].isDigit() || s[j] == '_')) j++
        }
        if (j < n && (s[j] == 'e' || s[j] == 'E')) {
            var k = j + 1
            if (k < n && (s[k] == '+' || s[k] == '-')) k++
            if (k < n && s[k].isDigit()) {
                j = k
                while (j < n && s[j].isDigit()) j++
            }
        }
        while (j < n && (s[j].isLetterOrDigit() || s[j] == '_')) j++
        return j
    }

    /** Tries to lex a string literal starting at [i] (optionally with a prefix like r/b/f). Returns new index or -1. */
    private fun tryString(line: String, i: Int, out: SpanList): Int {
        var q = i
        if (c.stringPrefixes.isNotEmpty() && line[i].isLetter()) {
            var j = i
            while (j < line.length && j - i < 3 && line[j].isLetter()) j++
            if (j < line.length && (line[j] == '\'' || line[j] == '"') && line.substring(i, j).lowercase() in c.stringPrefixes) q = j
            else if (j == i) return -1
        }
        for ((idx, d) in multi) {
            if (line.startsWith(d.open, q)) {
                scanString(line, q + d.open.length, d)
                out.add(i, ri, Tok.STRING)
                rd = if (closed) 0 else 2 or (idx shl 8)
                return ri
            }
        }
        for (d in single) {
            if (line.startsWith(d.open, q)) {
                scanString(line, q + d.open.length, d)
                out.add(i, ri, Tok.STRING)
                rd = 0
                return ri
            }
        }
        return -1
    }

    override fun lex(line: String, state: Int, out: SpanList): Int {
        val n = line.length
        var i = 0
        val kind = state and 0xFF
        if (kind == 1) {
            scanBlock(line, 0, state ushr 8)
            out.add(0, ri, Tok.COMMENT)
            if (rd > 0) return 1 or (rd shl 8)
            i = ri
        } else if (kind == 2) {
            val d = c.multiStrings[state ushr 8].let { StrDelim(it.open, it.close, it.escape) }
            scanString(line, 0, d)
            out.add(0, ri, Tok.STRING)
            if (!closed) return state
            i = ri
        }
        var lastDef: Tok? = null
        while (i < n) {
            val ch = line[i]
            if (ch == ' ' || ch == '\t') {
                i++
                continue
            }
            if (!isIdentStart(ch)) lastDef = null
            for (lc in c.lineComments) {
                if (line.startsWith(lc, i) &&
                    (!c.commentNeedsBoundary || i == 0 || line[i - 1].isWhitespace() || ";|&(".indexOf(line[i - 1]) >= 0)
                ) {
                    out.add(i, n, Tok.COMMENT)
                    return 0
                }
            }
            val bs = c.blockStart
            if (bs != null && line.startsWith(bs, i)) {
                scanBlock(line, i + bs.length, 1)
                out.add(i, ri, Tok.COMMENT)
                if (rd > 0) return 1 or (rd shl 8)
                i = ri
                continue
            }
            if (c.preprocessor && ch == '#' && line.substring(0, i).isBlank()) {
                out.add(i, n, Tok.PREPROC)
                return 0
            }
            if (c.rustLike) {
                if (ch == '#' && (line.startsWith("#[", i) || line.startsWith("#![", i))) {
                    val e = line.indexOf(']', i)
                    val end = if (e < 0) n else e + 1
                    out.add(i, end, Tok.META)
                    i = end
                    continue
                }
                if (ch == '\'') {
                    if (i + 1 < n && line[i + 1] == '\\') {
                        val e = line.indexOf('\'', i + 2)
                        val end = if (e < 0) n else e + 1
                        out.add(i, end, Tok.STRING)
                        i = end
                        continue
                    }
                    if (i + 2 < n && line[i + 2] == '\'') {
                        out.add(i, i + 3, Tok.STRING)
                        i += 3
                        continue
                    }
                    if (i + 1 < n && isIdentStart(line[i + 1])) {
                        var j = i + 1
                        while (j < n && isIdentPart(line[j])) j++
                        out.add(i, j, Tok.META)
                        i = j
                        continue
                    }
                    i++
                    continue
                }
            }
            val ns = tryString(line, i, out)
            if (ns >= 0) {
                if (rd != 0) return rd
                i = ns
                continue
            }
            if (ch.isDigit() || (ch == '.' && i + 1 < n && line[i + 1].isDigit() && !(i > 0 && isIdentPart(line[i - 1])))) {
                val j = scanNumber(line, if (ch == '.') i + 1 else i)
                out.add(i, j, Tok.NUMBER)
                i = j
                continue
            }
            val mp = c.metaPrefix
            if (mp != null && ch == mp && i + 1 < n && isIdentStart(line[i + 1])) {
                var j = i + 1
                while (j < n && (isIdentPart(line[j]) || line[j] == '.')) j++
                out.add(i, j, Tok.META)
                i = j
                continue
            }
            if (c.dollarVars && ch == '$' && i + 1 < n) {
                val d = line[i + 1]
                var j = i + 1
                if (d == '{') {
                    val e = line.indexOf('}', i)
                    j = if (e < 0) n else e + 1
                } else if (isIdentStart(d)) {
                    while (j < n && isIdentPart(line[j])) j++
                } else if (d.isDigit() || "@*#?!$-".indexOf(d) >= 0) {
                    j = i + 2
                } else {
                    i++
                    continue
                }
                out.add(i, j, Tok.VARIABLE)
                i = j
                continue
            }
            if (isIdentStart(ch)) {
                var j = i + 1
                while (j < n && isIdentPart(line[j])) j++
                val word = line.substring(i, j)
                var k: Tok = Tok.PLAIN
                if (lastDef != null) {
                    k = lastDef
                    lastDef = null
                } else if (word in c.keywords) {
                    k = Tok.KEYWORD
                    lastDef = c.defKeywords[word]
                } else if (word in c.constants) {
                    k = Tok.CONSTANT
                } else if (word in c.types) {
                    k = Tok.TYPE
                } else if (c.macroBang && j < n && line[j] == '!' && !(j + 1 < n && line[j + 1] == '=')) {
                    k = Tok.META
                    j++
                } else {
                    var p = j
                    while (p < n && line[p] == ' ') p++
                    if (p < n && line[p] == '(') {
                        k = Tok.FUNCTION
                    } else if (c.capitalizedTypes && word[0].isUpperCase()) {
                        k = if (word.length > 1 && word.all { it.isUpperCase() || it.isDigit() || it == '_' }) Tok.CONSTANT else Tok.TYPE
                    }
                }
                if (k != Tok.PLAIN) out.add(i, j, k)
                i = j
                continue
            }
            i++
        }
        return 0
    }
}

// ---- JSON ---------------------------------------------------------------------------------------

object JsonLexer : Lexer {
    override fun lex(line: String, state: Int, out: SpanList): Int {
        val n = line.length
        var i = 0
        while (i < n) {
            val ch = line[i]
            when {
                ch == '"' -> {
                    var j = i + 1
                    while (j < n && line[j] != '"') j += if (line[j] == '\\') 2 else 1
                    j = minOf(j + 1, n)
                    var p = j
                    while (p < n && line[p] == ' ') p++
                    out.add(i, j, if (p < n && line[p] == ':') Tok.KEY else Tok.STRING)
                    i = j
                }
                ch == '/' && i + 1 < n && line[i + 1] == '/' -> {
                    out.add(i, n, Tok.COMMENT)
                    return 0
                }
                ch.isDigit() || (ch == '-' && i + 1 < n && line[i + 1].isDigit()) -> {
                    var j = i + 1
                    while (j < n && (line[j].isDigit() || ".eE+-".indexOf(line[j]) >= 0)) j++
                    out.add(i, j, Tok.NUMBER)
                    i = j
                }
                ch.isLetter() -> {
                    var j = i + 1
                    while (j < n && line[j].isLetter()) j++
                    val w = line.substring(i, j)
                    if (w == "true" || w == "false" || w == "null") out.add(i, j, Tok.CONSTANT)
                    i = j
                }
                else -> i++
            }
        }
        return 0
    }
}

// ---- YAML ---------------------------------------------------------------------------------------

object YamlLexer : Lexer {
    private val constants = setOf("true", "false", "null", "yes", "no", "on", "off", "~", "True", "False", "Null")

    override fun lex(line: String, state: Int, out: SpanList): Int {
        val n = line.length
        var indent = 0
        while (indent < n && line[indent] == ' ') indent++
        if ((state and 0xFF) == 1) {
            val keyIndent = state ushr 8
            if (indent >= n || indent > keyIndent) {
                out.add(0, n, Tok.STRING)
                return state
            }
        }
        if (indent >= n) return 0
        if (line[indent] == '#') {
            out.add(indent, n, Tok.COMMENT)
            return 0
        }
        if (line.startsWith("---") || line.startsWith("...")) {
            out.add(0, 3, Tok.META)
            return 0
        }
        var i = indent
        if (line.startsWith("- ", i)) i += 2
        while (i < n && line[i] == ' ') i++
        // key: plain or quoted scalar followed by ':'
        var keyEnd = -1
        if (i < n && (line[i] == '"' || line[i] == '\'')) {
            val q = line[i]
            var j = i + 1
            while (j < n && line[j] != q) j += if (line[j] == '\\' && q == '"') 2 else 1
            val after = minOf(j + 1, n)
            if (after < n && line[after] == ':' && (after + 1 >= n || line[after + 1] == ' ')) keyEnd = after
        } else {
            var j = i
            while (j < n) {
                if (line[j] == '#' && j > 0 && line[j - 1] == ' ') break
                if (line[j] == ':' && (j + 1 >= n || line[j + 1] == ' ')) {
                    keyEnd = j
                    break
                }
                j++
            }
        }
        var pos = i
        if (keyEnd > 0) {
            out.add(i, keyEnd, Tok.KEY)
            pos = keyEnd + 1
        }
        var blockScalar = false
        while (pos < n) {
            val ch = line[pos]
            when {
                ch == ' ' -> pos++
                ch == '#' && (pos == 0 || line[pos - 1] == ' ') -> {
                    out.add(pos, n, Tok.COMMENT)
                    return if (blockScalar) 1 or (indent shl 8) else 0
                }
                ch == '"' || ch == '\'' -> {
                    var j = pos + 1
                    while (j < n && line[j] != ch) j += if (line[j] == '\\' && ch == '"') 2 else 1
                    j = minOf(j + 1, n)
                    out.add(pos, j, Tok.STRING)
                    pos = j
                }
                ch == '&' || ch == '*' || ch == '!' -> {
                    var j = pos + 1
                    while (j < n && line[j] != ' ') j++
                    out.add(pos, j, Tok.META)
                    pos = j
                }
                (ch == '|' || ch == '>') && line.substring(pos).trim().length <= 2 -> {
                    blockScalar = true
                    pos = n
                }
                else -> {
                    var j = pos
                    while (j < n && !(line[j] == ' ' && j + 1 < n && line[j + 1] == '#') && line[j] != ',' && line[j] != ']' && line[j] != '}') j++
                    if (j == pos) j = pos + 1
                    val word = line.substring(pos, j).trim()
                    if (word in constants) out.add(pos, j, Tok.CONSTANT)
                    else if (word.isNotEmpty() && (word[0].isDigit() || (word[0] == '-' && word.length > 1 && word[1].isDigit())) &&
                        word.all { it.isDigit() || ".-+eE_x".indexOf(it) >= 0 }
                    ) out.add(pos, j, Tok.NUMBER)
                    pos = j
                }
            }
        }
        return if (blockScalar) 1 or (indent shl 8) else 0
    }
}

// ---- Markdown -----------------------------------------------------------------------------------

object MarkdownLexer : Lexer {
    override fun lex(line: String, state: Int, out: SpanList): Int {
        val n = line.length
        val t = line.trimStart()
        val fence = t.startsWith("```") || t.startsWith("~~~")
        if (state == 1) {
            out.add(0, n, Tok.STRING)
            return if (fence) 0 else 1
        }
        if (fence) {
            out.add(0, n, Tok.STRING)
            return 1
        }
        val lead = n - t.length
        if (t.startsWith("#")) {
            var h = 0
            while (h < t.length && t[h] == '#') h++
            if (h <= 6 && (h == t.length || t[h] == ' ')) {
                out.add(0, n, Tok.HEADING)
                return 0
            }
        }
        if (t.startsWith(">")) {
            out.add(0, n, Tok.COMMENT)
            return 0
        }
        if (t.length >= 3 && (t.all { it == '-' } || t.all { it == '*' } || t.all { it == '_' })) {
            out.add(0, n, Tok.META)
            return 0
        }
        var i = lead
        if (t.length >= 2 && "-*+".indexOf(t[0]) >= 0 && t[1] == ' ') {
            out.add(i, i + 1, Tok.META)
            i += 2
        } else {
            var d = 0
            while (d < t.length && t[d].isDigit()) d++
            if (d > 0 && d + 1 < t.length && t[d] == '.' && t[d + 1] == ' ') {
                out.add(i, i + d + 1, Tok.META)
                i += d + 2
            }
        }
        while (i < n) {
            val ch = line[i]
            when {
                ch == '`' -> {
                    val e = line.indexOf('`', i + 1)
                    if (e > 0) {
                        out.add(i, e + 1, Tok.STRING)
                        i = e + 1
                    } else i++
                }
                ch == '[' -> {
                    val close = line.indexOf("](", i + 1)
                    val end = if (close > 0) line.indexOf(')', close + 2) else -1
                    if (end > 0) {
                        out.add(i, end + 1, Tok.LINK)
                        i = end + 1
                    } else i++
                }
                ch == '*' || ch == '_' -> {
                    val double = i + 1 < n && line[i + 1] == ch
                    val mark = if (double) "$ch$ch" else "$ch"
                    val e = line.indexOf(mark, i + mark.length)
                    if (e > i + mark.length && !line[i + mark.length].isWhitespace()) {
                        out.add(i, e + mark.length, Tok.EMPHASIS)
                        i = e + mark.length
                    } else i += mark.length
                }
                else -> i++
            }
        }
        return 0
    }
}

// ---- HTML / XML ---------------------------------------------------------------------------------

object HtmlLexer : Lexer {
    override fun lex(line: String, state: Int, out: SpanList): Int {
        val n = line.length
        var i = 0
        var st = state
        if (st == 1) {
            val e = line.indexOf("-->")
            if (e < 0) {
                out.add(0, n, Tok.COMMENT)
                return 1
            }
            out.add(0, e + 3, Tok.COMMENT)
            i = e + 3
            st = 0
        }
        while (i < n) {
            val ch = line[i]
            if (st == 2) {
                when {
                    ch == '>' -> {
                        st = 0
                        i++
                    }
                    ch == '"' || ch == '\'' -> {
                        val e = line.indexOf(ch, i + 1)
                        val end = if (e < 0) n else e + 1
                        out.add(i, end, Tok.STRING)
                        i = end
                    }
                    ch.isLetter() || ch == '_' || ch == ':' || ch == '@' -> {
                        var j = i + 1
                        while (j < n && (line[j].isLetterOrDigit() || "-_:.@".indexOf(line[j]) >= 0)) j++
                        out.add(i, j, Tok.KEY)
                        i = j
                    }
                    ch == '=' -> {
                        i++
                        while (i < n && line[i] == ' ') i++
                        if (i < n && line[i] != '"' && line[i] != '\'' && line[i] != '>') {
                            var j = i
                            while (j < n && line[j] != ' ' && line[j] != '>') j++
                            out.add(i, j, Tok.STRING)
                            i = j
                        }
                    }
                    else -> i++
                }
                continue
            }
            if (line.startsWith("<!--", i)) {
                val e = line.indexOf("-->", i + 4)
                if (e < 0) {
                    out.add(i, n, Tok.COMMENT)
                    return 1
                }
                out.add(i, e + 3, Tok.COMMENT)
                i = e + 3
            } else if (line.startsWith("<!", i) || line.startsWith("<?", i)) {
                val e = line.indexOf('>', i)
                val end = if (e < 0) n else e + 1
                out.add(i, end, Tok.PREPROC)
                i = end
            } else if (ch == '<' && i + 1 < n && (line[i + 1].isLetter() || line[i + 1] == '/')) {
                var j = i + 1
                if (line[j] == '/') j++
                while (j < n && (line[j].isLetterOrDigit() || "-_:.".indexOf(line[j]) >= 0)) j++
                out.add(i, j, Tok.KEYWORD)
                i = j
                st = 2
            } else if (ch == '&') {
                val e = line.indexOf(';', i)
                if (e > i && e - i <= 10) {
                    out.add(i, e + 1, Tok.CONSTANT)
                    i = e + 1
                } else i++
            } else i++
        }
        return st
    }
}

// ---- registry -----------------------------------------------------------------------------------

object Languages {
    private fun words(s: String): Set<String> = s.split(' ', '\n').filter { it.isNotEmpty() }.toSet()

    private val dq = StrDelim("\"", "\"")
    private val sq = StrDelim("'", "'")

    val python = Language(
        "python", "Python",
        GenericLexer(
            LexConfig(
                lineComments = listOf("#"),
                strings = listOf(dq, sq),
                multiStrings = listOf(StrDelim("\"\"\"", "\"\"\""), StrDelim("'''", "'''")),
                stringPrefixes = words("r b f u rb br fr rf"),
                keywords = words("and as assert async await break class continue def del elif else except finally for from global if import in is lambda nonlocal not or pass raise return try while with yield match case"),
                types = words("int str float bool list dict set tuple bytes object type range complex frozenset bytearray"),
                constants = words("True False None"),
                defKeywords = mapOf("def" to Tok.FUNCTION, "class" to Tok.TYPE),
                metaPrefix = '@',
                capitalizedTypes = true,
            )
        ),
        "#", "{[(:",
    )

    private val jsKeywords = "break case catch class const continue debugger default delete do else export extends finally for function if import in instanceof let new of return super switch this throw try typeof var void while with yield async await static get set from as"
    val javascript = Language(
        "javascript", "JavaScript",
        GenericLexer(
            LexConfig(
                lineComments = listOf("//"), blockStart = "/*", blockEnd = "*/",
                strings = listOf(dq, sq), multiStrings = listOf(StrDelim("`", "`")),
                keywords = words(jsKeywords),
                types = words("Array Map Set Promise Object String Number Boolean Date RegExp Error Symbol JSON Math"),
                constants = words("true false null undefined NaN Infinity"),
                defKeywords = mapOf("function" to Tok.FUNCTION, "class" to Tok.TYPE),
                identExtra = "$", capitalizedTypes = true,
            )
        ),
        "//",
    )
    val typescript = Language(
        "typescript", "TypeScript",
        GenericLexer(
            LexConfig(
                lineComments = listOf("//"), blockStart = "/*", blockEnd = "*/",
                strings = listOf(dq, sq), multiStrings = listOf(StrDelim("`", "`")),
                keywords = words("$jsKeywords interface type enum implements namespace declare abstract readonly public private protected keyof infer is module"),
                types = words("string number boolean any unknown never void object Array Map Set Promise Record Partial"),
                constants = words("true false null undefined NaN Infinity"),
                defKeywords = mapOf("function" to Tok.FUNCTION, "class" to Tok.TYPE, "interface" to Tok.TYPE, "type" to Tok.TYPE, "enum" to Tok.TYPE),
                metaPrefix = '@', identExtra = "$", capitalizedTypes = true,
            )
        ),
        "//",
    )

    private val cKeywords = "auto break case const continue default do else enum extern for goto if inline register restrict return sizeof static struct switch typedef union volatile while"
    private val cTypes = "int char short long float double void unsigned signed bool size_t ssize_t uint8_t uint16_t uint32_t uint64_t int8_t int16_t int32_t int64_t FILE"
    val c = Language(
        "c", "C",
        GenericLexer(
            LexConfig(
                lineComments = listOf("//"), blockStart = "/*", blockEnd = "*/",
                strings = listOf(dq, sq), keywords = words(cKeywords), types = words(cTypes),
                constants = words("NULL true false"), defKeywords = mapOf("struct" to Tok.TYPE, "enum" to Tok.TYPE, "union" to Tok.TYPE),
                preprocessor = true,
            )
        ),
        "//",
    )
    val cpp = Language(
        "cpp", "C++",
        GenericLexer(
            LexConfig(
                lineComments = listOf("//"), blockStart = "/*", blockEnd = "*/",
                strings = listOf(dq, sq),
                keywords = words("$cKeywords class namespace template typename using new delete try catch throw public private protected virtual override final constexpr noexcept this operator friend explicit mutable static_cast dynamic_cast reinterpret_cast const_cast auto"),
                types = words("$cTypes string vector map set unique_ptr shared_ptr std"),
                constants = words("NULL true false nullptr"),
                defKeywords = mapOf("struct" to Tok.TYPE, "enum" to Tok.TYPE, "union" to Tok.TYPE, "class" to Tok.TYPE, "namespace" to Tok.TYPE),
                preprocessor = true,
            )
        ),
        "//",
    )

    val rust = Language(
        "rust", "Rust",
        GenericLexer(
            LexConfig(
                lineComments = listOf("//"), blockStart = "/*", blockEnd = "*/", nestedBlock = true,
                strings = listOf(dq),
                keywords = words("as async await break const continue crate dyn else enum extern fn for if impl in let loop match mod move mut pub ref return self Self static struct super trait type unsafe use where while"),
                types = words("i8 i16 i32 i64 i128 isize u8 u16 u32 u64 u128 usize f32 f64 bool char str String Vec Option Result Box"),
                constants = words("true false None Some Ok Err"),
                defKeywords = mapOf("fn" to Tok.FUNCTION, "struct" to Tok.TYPE, "enum" to Tok.TYPE, "trait" to Tok.TYPE, "type" to Tok.TYPE, "mod" to Tok.TYPE),
                macroBang = true, rustLike = true, capitalizedTypes = true,
            )
        ),
        "//",
    )

    val go = Language(
        "go", "Go",
        GenericLexer(
            LexConfig(
                lineComments = listOf("//"), blockStart = "/*", blockEnd = "*/",
                strings = listOf(dq, sq), multiStrings = listOf(StrDelim("`", "`", null)),
                keywords = words("break case chan const continue default defer else fallthrough for func go goto if import interface map package range return select struct switch type var"),
                types = words("int int8 int16 int32 int64 uint uint8 uint16 uint32 uint64 uintptr float32 float64 string bool byte rune error any"),
                constants = words("true false nil iota"),
                defKeywords = mapOf("func" to Tok.FUNCTION, "type" to Tok.TYPE),
            )
        ),
        "//",
    )

    private val javaKeywords = "abstract assert break case catch class continue default do else enum extends final finally for if implements import instanceof interface native new package private protected public return static strictfp super switch synchronized this throw throws transient try void volatile while var record sealed"
    val java = Language(
        "java", "Java",
        GenericLexer(
            LexConfig(
                lineComments = listOf("//"), blockStart = "/*", blockEnd = "*/",
                strings = listOf(dq, sq), multiStrings = listOf(StrDelim("\"\"\"", "\"\"\"")),
                keywords = words(javaKeywords),
                types = words("int long short byte float double boolean char String Object List Map Set"),
                constants = words("true false null"),
                defKeywords = mapOf("class" to Tok.TYPE, "interface" to Tok.TYPE, "enum" to Tok.TYPE, "record" to Tok.TYPE),
                metaPrefix = '@', capitalizedTypes = true,
            )
        ),
        "//",
    )
    val kotlin = Language(
        "kotlin", "Kotlin",
        GenericLexer(
            LexConfig(
                lineComments = listOf("//"), blockStart = "/*", blockEnd = "*/", nestedBlock = true,
                strings = listOf(dq, sq), multiStrings = listOf(StrDelim("\"\"\"", "\"\"\"", null)),
                keywords = words("as break class continue do else for fun if in interface is object package return super this throw try typealias val var when while by catch constructor delegate dynamic field file finally get import init param property receiver set setparam value where abstract actual annotation companion const crossinline data enum expect external final infix inline inner internal lateinit noinline open operator out override private protected public reified sealed suspend tailrec vararg"),
                types = words("Int Long Short Byte Float Double Boolean Char String Any Unit Nothing List Map Set Array"),
                constants = words("true false null"),
                defKeywords = mapOf("fun" to Tok.FUNCTION, "class" to Tok.TYPE, "interface" to Tok.TYPE, "object" to Tok.TYPE),
                metaPrefix = '@', capitalizedTypes = true,
            )
        ),
        "//",
    )

    val shell = Language(
        "shell", "Shell",
        GenericLexer(
            LexConfig(
                lineComments = listOf("#"), commentNeedsBoundary = true,
                strings = listOf(dq, StrDelim("'", "'", null)),
                keywords = words("if then else elif fi for while until do done case esac in function select return exit break continue local export readonly declare unset source alias set trap eval exec shift"),
                dollarVars = true,
            )
        ),
        "#",
    )

    val json = Language("json", "JSON", JsonLexer, null)
    val yaml = Language("yaml", "YAML", YamlLexer, "#", "")
    val markdown = Language("markdown", "Markdown", MarkdownLexer, null, "")
    val html = Language("html", "HTML", HtmlLexer, null, "")
    val plain = Language("text", "Plain text", object : Lexer {
        override fun lex(line: String, state: Int, out: SpanList): Int = 0
    }, null, "")

    private val byExt: Map<String, Language> = mapOf(
        "py" to python, "pyw" to python,
        "js" to javascript, "mjs" to javascript, "cjs" to javascript, "jsx" to javascript,
        "ts" to typescript, "tsx" to typescript,
        "c" to c, "h" to c,
        "cpp" to cpp, "cc" to cpp, "cxx" to cpp, "hpp" to cpp, "hh" to cpp,
        "rs" to rust, "go" to go, "java" to java, "kt" to kotlin, "kts" to kotlin,
        "sh" to shell, "bash" to shell, "zsh" to shell,
        "json" to json, "jsonc" to json,
        "yml" to yaml, "yaml" to yaml,
        "md" to markdown, "markdown" to markdown,
        "html" to html, "htm" to html, "xml" to html, "svg" to html,
    )

    private val byName: Map<String, Language> = mapOf(
        ".bashrc" to shell, ".zshrc" to shell, ".profile" to shell, ".bash_profile" to shell,
    )

    fun forFileName(name: String): Language {
        val lower = name.lowercase()
        byName[lower]?.let { return it }
        val dot = lower.lastIndexOf('.')
        if (dot < 0 || dot == lower.length - 1) return plain
        return byExt[lower.substring(dot + 1)] ?: plain
    }
}

/**
 * Per-document highlighter: remembers the lexer state at the start of every line and invalidates it
 * from the first edited line onwards. Line spans are computed on demand for visible lines only.
 */
class Highlighter(private val buffer: () -> TextBuffer, var language: Language) {
    private var startStates = IntArray(64)
    private var validUpTo = 0 // startStates[0..validUpTo] are valid
    private val scratch = SpanList()
    private var seenBuffer: TextBuffer? = null

    fun changeLanguage(l: Language) {
        language = l
        invalidateFrom(0)
    }

    /** Call after an edit that first touched [line]. */
    fun invalidateFrom(line: Int) {
        if (line < validUpTo) validUpTo = maxOf(line, 0)
    }

    private fun stateAt(line: Int): Int {
        val b = buffer()
        if (seenBuffer !== b) {
            seenBuffer = b
            validUpTo = 0
        }
        if (startStates.size <= line + 1) startStates = startStates.copyOf(maxOf(line + 2, startStates.size * 2))
        startStates[0] = 0
        while (validUpTo < line) {
            scratch.clear()
            startStates[validUpTo + 1] = language.lexer.lex(b.lineText(validUpTo), startStates[validUpTo], scratch)
            validUpTo++
        }
        return startStates[line]
    }

    /** Fills [out] with the spans of [line]. */
    fun spans(line: Int, out: SpanList) {
        out.clear()
        val b = buffer()
        if (line < 0 || line >= b.lines) return
        val st = stateAt(line)
        language.lexer.lex(b.lineText(line), st, out)
    }
}
