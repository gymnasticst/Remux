package io.rustterm.editor

/**
 * Text storage: a piece table (original text + append-only "added" buffer) with an incrementally
 * maintained line index. Line breaks are always '\n' (see [TextFile] for CRLF handling).
 */
class TextBuffer(initial: String = "") {
    private class Piece(@JvmField val add: Boolean, @JvmField val start: Int, @JvmField val len: Int)

    private val original: String = initial
    private val added = StringBuilder()
    private var pieces = ArrayList<Piece>()

    var length: Int = initial.length
        private set

    /** Incremented on every change. */
    var version: Int = 0
        private set

    private var starts = IntArray(256)
    private var lineCount = 1

    private var cacheValid = false
    private var cacheIdx = 0
    private var cachePos = 0

    init {
        if (initial.isNotEmpty()) pieces.add(Piece(false, 0, initial.length))
        for (i in initial.indices) {
            if (initial[i] == '\n') {
                ensureLines(lineCount + 1)
                starts[lineCount++] = i + 1
            }
        }
    }

    // ---- lines -----------------------------------------------------------------------------------

    val lines: Int get() = lineCount

    fun lineStart(line: Int): Int = starts[line]

    /** End offset of the line, excluding its '\n'. */
    fun lineEnd(line: Int): Int = if (line + 1 < lineCount) starts[line + 1] - 1 else length

    fun lineLength(line: Int): Int = lineEnd(line) - lineStart(line)

    fun lineText(line: Int): String = substring(lineStart(line), lineEnd(line))

    /** Index of the line containing [offset] (an offset at a line start belongs to that line). */
    fun lineOfOffset(offset: Int): Int = upperBound(offset) - 1

    private fun upperBound(v: Int): Int {
        var lo = 0
        var hi = lineCount
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (starts[mid] <= v) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun ensureLines(n: Int) {
        if (n > starts.size) starts = starts.copyOf(maxOf(n, starts.size * 2))
    }

    // ---- reading ---------------------------------------------------------------------------------

    private fun append(sb: StringBuilder, p: Piece, from: Int, to: Int) {
        if (p.add) sb.append(added, p.start + from, p.start + to)
        else sb.append(original, p.start + from, p.start + to)
    }

    fun substring(start: Int, end: Int): String {
        require(start in 0..end && end <= length) { "range $start..$end of $length" }
        if (start == end) return ""
        val sb = StringBuilder(end - start)
        var pos = 0
        for (p in pieces) {
            val pEnd = pos + p.len
            if (pEnd > start) {
                append(sb, p, maxOf(start, pos) - pos, minOf(end, pEnd) - pos)
            }
            pos = pEnd
            if (pos >= end) break
        }
        return sb.toString()
    }

    operator fun get(index: Int): Char {
        if (index < 0 || index >= length) throw IndexOutOfBoundsException("$index of $length")
        var i = 0
        var pos = 0
        if (cacheValid && index >= cachePos) {
            i = cacheIdx
            pos = cachePos
        }
        while (i < pieces.size) {
            val p = pieces[i]
            if (index < pos + p.len) {
                cacheIdx = i
                cachePos = pos
                cacheValid = true
                val k = p.start + index - pos
                return if (p.add) added[k] else original[k]
            }
            pos += p.len
            i++
        }
        throw IndexOutOfBoundsException()
    }

    override fun toString(): String = substring(0, length)

    // ---- editing ---------------------------------------------------------------------------------

    fun insert(offset: Int, text: String) {
        if (text.isEmpty()) return
        require(offset in 0..length) { "offset $offset of $length" }
        val newStart = added.length
        added.append(text)
        val np = Piece(true, newStart, text.length)
        var pos = 0
        var i = 0
        while (i < pieces.size && pos + pieces[i].len <= offset) {
            pos += pieces[i].len
            i++
        }
        if (i < pieces.size && pos < offset) {
            val p = pieces[i]
            val k = offset - pos
            pieces[i] = Piece(p.add, p.start, k)
            pieces.add(i + 1, np)
            pieces.add(i + 2, Piece(p.add, p.start + k, p.len - k))
        } else {
            val prev = if (i > 0) pieces[i - 1] else null
            if (prev != null && prev.add && prev.start + prev.len == newStart) {
                pieces[i - 1] = Piece(true, prev.start, prev.len + text.length)
            } else {
                pieces.add(i, np)
            }
        }
        length += text.length
        lineIndexInsert(offset, text)
        version++
        cacheValid = false
    }

    fun delete(offset: Int, len: Int) {
        if (len <= 0) return
        require(offset >= 0 && offset + len <= length) { "delete $offset+$len of $length" }
        val end = offset + len
        val out = ArrayList<Piece>(pieces.size + 1)
        var pos = 0
        for (p in pieces) {
            val pEnd = pos + p.len
            if (pEnd <= offset || pos >= end) {
                out.add(p)
            } else {
                if (pos < offset) out.add(Piece(p.add, p.start, offset - pos))
                if (pEnd > end) out.add(Piece(p.add, p.start + (end - pos), pEnd - end))
            }
            pos = pEnd
        }
        pieces = out
        length -= len
        lineIndexDelete(offset, len)
        version++
        cacheValid = false
    }

    private fun lineIndexInsert(offset: Int, text: String) {
        val line = lineOfOffset(offset)
        var nl = 0
        for (c in text) if (c == '\n') nl++
        for (i in line + 1 until lineCount) starts[i] += text.length
        if (nl > 0) {
            ensureLines(lineCount + nl)
            System.arraycopy(starts, line + 1, starts, line + 1 + nl, lineCount - line - 1)
            var k = line + 1
            for (idx in text.indices) if (text[idx] == '\n') starts[k++] = offset + idx + 1
            lineCount += nl
        }
    }

    private fun lineIndexDelete(offset: Int, len: Int) {
        val first = upperBound(offset)
        val last = upperBound(offset + len)
        val removed = last - first
        if (removed > 0) {
            System.arraycopy(starts, last, starts, first, lineCount - last)
            lineCount -= removed
        }
        for (i in first until lineCount) starts[i] -= len
    }
}
