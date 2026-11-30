package io.rustterm.editor

data class SearchQuery(
    val text: String,
    val regex: Boolean = false,
    val caseSensitive: Boolean = false,
    val wholeWord: Boolean = false,
)

class Match(val start: Int, val end: Int)

/** A compiled query; reuse it for highlighting so the pattern is built once. */
class Finder(val query: SearchQuery) {
    val regex: Regex? = Search.compile(query)
    val valid: Boolean get() = regex != null

    /** Matches inside one line (used for on-screen highlighting). */
    fun inLine(line: String, limit: Int = 200): List<Match> {
        val rx = regex ?: return emptyList()
        val out = ArrayList<Match>()
        for (m in rx.findAll(line)) {
            if (m.value.isEmpty()) continue
            out.add(Match(m.range.first, m.range.last + 1))
            if (out.size >= limit) break
        }
        return out
    }
}

object Search {
    fun compile(q: SearchQuery): Regex? {
        if (q.text.isEmpty()) return null
        var pattern = if (q.regex) q.text else Regex.escape(q.text)
        if (q.wholeWord) pattern = "\\b(?:$pattern)\\b"
        val opts = HashSet<RegexOption>()
        opts.add(RegexOption.MULTILINE)
        if (!q.caseSensitive) opts.add(RegexOption.IGNORE_CASE)
        return try {
            Regex(pattern, opts)
        } catch (e: Exception) {
            null
        }
    }

    /** Next match at or after [from] (forward) or the last match starting before [from] (backward). */
    fun find(text: CharSequence, q: SearchQuery, from: Int, forward: Boolean, wrap: Boolean = true): Match? {
        val rx = compile(q) ?: return null
        val start = from.coerceIn(0, text.length)
        if (forward) {
            var m = nextNonEmpty(rx, text, start)
            if (m == null && wrap) m = nextNonEmpty(rx, text, 0)
            return m?.let { Match(it.range.first, it.range.last + 1) }
        }
        var best: MatchResult? = null
        var last: MatchResult? = null
        for (m in rx.findAll(text)) {
            if (m.value.isEmpty()) continue
            last = m
            if (m.range.first < start) best = m
        }
        val pick = best ?: if (wrap) last else null
        return pick?.let { Match(it.range.first, it.range.last + 1) }
    }

    private fun nextNonEmpty(rx: Regex, text: CharSequence, from: Int): MatchResult? {
        var m = rx.find(text, from)
        while (m != null && m.value.isEmpty()) m = m.next()
        return m
    }

    fun count(text: CharSequence, q: SearchQuery, limit: Int = 100_000): Int {
        val rx = compile(q) ?: return 0
        var n = 0
        for (m in rx.findAll(text)) {
            if (m.value.isEmpty()) continue
            if (++n >= limit) break
        }
        return n
    }

    /** `$0..$9`, `$$`, `\n`, `\t`, `\\` are interpreted in regex mode; plain mode inserts [repl] verbatim. */
    fun expand(m: MatchResult, repl: String, regexMode: Boolean): String {
        if (!regexMode) return repl
        val sb = StringBuilder()
        var i = 0
        while (i < repl.length) {
            val c = repl[i]
            if (c == '$' && i + 1 < repl.length) {
                val d = repl[i + 1]
                if (d == '$') {
                    sb.append('$')
                    i += 2
                    continue
                }
                if (d.isDigit()) {
                    sb.append(m.groupValues.getOrNull(d - '0') ?: "")
                    i += 2
                    continue
                }
            } else if (c == '\\' && i + 1 < repl.length) {
                when (val d = repl[i + 1]) {
                    'n' -> sb.append('\n')
                    't' -> sb.append('\t')
                    '\\' -> sb.append('\\')
                    '$' -> sb.append('$')
                    else -> sb.append(c).append(d)
                }
                i += 2
                continue
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    /** Replace every match in one undo step; returns the number of replacements. */
    fun replaceAll(model: EditorModel, q: SearchQuery, replacement: String): Int {
        val rx = compile(q) ?: return 0
        val edits = ArrayList<Triple<Int, Int, String>>()
        for (m in rx.findAll(model.text())) {
            if (m.value.isEmpty() && !q.regex) continue
            edits.add(Triple(m.range.first, m.range.last + 1, expand(m, replacement, q.regex)))
        }
        model.replaceMany(edits)
        return edits.size
    }

    /** If the selection is exactly a match, replace it; then select the next match. */
    fun replaceCurrent(model: EditorModel, q: SearchQuery, replacement: String): Boolean {
        val rx = compile(q) ?: return false
        val text = model.text()
        if (model.hasSelection) {
            val m = rx.find(text, model.selStart)
            if (m != null && m.range.first == model.selStart && m.range.last + 1 == model.selEnd) {
                model.replaceRange(m.range.first, m.range.last + 1, expand(m, replacement, q.regex))
                val next = find(model.text(), q, model.caret, forward = true, wrap = true)
                if (next != null) model.setSelection(next.start, next.end) else model.setCaret(model.caret)
                return true
            }
        }
        val next = find(text, q, model.selStart, forward = true, wrap = true) ?: return false
        model.setSelection(next.start, next.end)
        return false
    }
}
