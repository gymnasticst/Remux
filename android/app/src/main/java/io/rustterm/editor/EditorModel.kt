package io.rustterm.editor

/**
 * Cursor, selection, editing commands and undo/redo on top of [TextBuffer].
 * Pure Kotlin: the Android view only forwards input and draws.
 */
class EditorModel(text: String = "") {
    var buffer = TextBuffer(text)
        private set

    var anchor = 0
        private set
    var caret = 0
        private set

    var tabWidth = 4
    var indentUnit = "    "

    /** Characters after which Enter indents one more level (e.g. "{[(" or "{[(:" for Python). */
    var indentAfter = "{[("
    var lineComment: String? = "//"

    private class Edit(val offset: Int, val removed: String, val inserted: String)
    private class Step(
        val edits: ArrayList<Edit>,
        val beforeAnchor: Int,
        val beforeCaret: Int,
        var afterAnchor: Int = 0,
        var afterCaret: Int = 0,
    )

    private val undoStack = ArrayList<Step>()
    private val redoStack = ArrayList<Step>()
    private var pending: Step? = null
    private var coalesceOpen = false
    private var preferredVCol = -1
    private var savedDepth = 0
    private var forcedDirty = false
    private var dirtyLine = Int.MAX_VALUE

    val selStart: Int get() = minOf(anchor, caret)
    val selEnd: Int get() = maxOf(anchor, caret)
    val hasSelection: Boolean get() = anchor != caret
    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()
    val modified: Boolean get() = forcedDirty || undoStack.size != savedDepth

    fun text(): String = buffer.toString()
    fun selectedText(): String = buffer.substring(selStart, selEnd)

    /** Replace the whole document (file load / reload); clears history. */
    fun load(text: String) {
        buffer = TextBuffer(text)
        anchor = 0
        caret = 0
        undoStack.clear()
        redoStack.clear()
        pending = null
        coalesceOpen = false
        preferredVCol = -1
        savedDepth = 0
        forcedDirty = false
        dirtyLine = 0
    }

    /** First line changed since the last call (for syntax-highlight invalidation); Int.MAX_VALUE if none. */
    fun takeDirtyLine(): Int {
        val d = dirtyLine
        dirtyLine = Int.MAX_VALUE
        return d
    }

    private fun touchLine(offset: Int) {
        val l = buffer.lineOfOffset(offset.coerceIn(0, buffer.length))
        if (l < dirtyLine) dirtyLine = l
    }

    fun markSaved() {
        savedDepth = undoStack.size
        forcedDirty = false
        coalesceOpen = false
    }

    // ---- selection / cursor -----------------------------------------------------------------------

    fun setSelection(newAnchor: Int, newCaret: Int) {
        anchor = newAnchor.coerceIn(0, buffer.length)
        caret = newCaret.coerceIn(0, buffer.length)
        preferredVCol = -1
        coalesceOpen = false
    }

    fun setCaret(offset: Int, extend: Boolean = false) {
        val o = offset.coerceIn(0, buffer.length)
        if (!extend) anchor = o
        caret = o
        preferredVCol = -1
        coalesceOpen = false
    }

    fun breakUndo() {
        coalesceOpen = false
    }

    fun selectAll() = setSelection(0, buffer.length)

    fun selectWordAt(offset: Int) {
        val o = offset.coerceIn(0, buffer.length)
        if (buffer.length == 0) return setSelection(0, 0)
        var s = o
        var e = o
        val probe = if (o < buffer.length) o else o - 1
        val cls = charClass(buffer[probe])
        s = probe
        e = probe + 1
        while (s > 0 && charClass(buffer[s - 1]) == cls && buffer[s - 1] != '\n') s--
        while (e < buffer.length && charClass(buffer[e]) == cls && buffer[e] != '\n') e++
        setSelection(s, e)
    }

    fun selectLineAt(offset: Int) {
        val line = buffer.lineOfOffset(offset.coerceIn(0, buffer.length))
        val s = buffer.lineStart(line)
        val e = if (line + 1 < buffer.lines) buffer.lineStart(line + 1) else buffer.lineEnd(line)
        setSelection(s, e)
    }

    private fun charClass(c: Char): Int = when {
        c == '\n' -> 3
        c == ' ' || c == '\t' -> 0
        c.isLetterOrDigit() || c == '_' -> 1
        else -> 2
    }

    fun wordLeft(from: Int): Int {
        var i = from
        if (i <= 0) return 0
        if (buffer[i - 1] == '\n') return i - 1
        while (i > 0 && charClass(buffer[i - 1]) == 0) i--
        if (i == 0 || buffer[i - 1] == '\n') return i
        val cls = charClass(buffer[i - 1])
        while (i > 0 && charClass(buffer[i - 1]) == cls) i--
        return i
    }

    fun wordRight(from: Int): Int {
        var i = from
        val n = buffer.length
        if (i >= n) return n
        if (buffer[i] == '\n') return i + 1
        while (i < n && charClass(buffer[i]) == 0) i++
        if (i >= n || buffer[i] == '\n') return i
        val cls = charClass(buffer[i])
        while (i < n && charClass(buffer[i]) == cls) i++
        return i
    }

    fun moveLeft(extend: Boolean = false) {
        if (hasSelection && !extend) return setCaret(selStart)
        var o = caret
        if (o > 0) {
            o--
            if (o > 0 && buffer[o].isLowSurrogate() && buffer[o - 1].isHighSurrogate()) o--
        }
        setCaret(o, extend)
    }

    fun moveRight(extend: Boolean = false) {
        if (hasSelection && !extend) return setCaret(selEnd)
        var o = caret
        if (o < buffer.length) {
            o++
            if (o < buffer.length && buffer[o].isLowSurrogate() && buffer[o - 1].isHighSurrogate()) o++
        }
        setCaret(o, extend)
    }

    fun moveWordLeft(extend: Boolean = false) = setCaret(wordLeft(caret), extend)
    fun moveWordRight(extend: Boolean = false) = setCaret(wordRight(caret), extend)

    fun visualColumn(offset: Int): Int {
        val line = buffer.lineOfOffset(offset)
        return DisplayLine.visualColumn(buffer.lineText(line), offset - buffer.lineStart(line), tabWidth)
    }

    fun moveVertical(delta: Int, extend: Boolean = false) {
        val line = buffer.lineOfOffset(caret)
        val vcol = if (preferredVCol >= 0) preferredVCol else visualColumn(caret)
        val target = line + delta
        val keep = vcol
        when {
            target < 0 -> setCaret(0, extend)
            target >= buffer.lines -> setCaret(buffer.length, extend)
            else -> {
                val text = buffer.lineText(target)
                setCaret(buffer.lineStart(target) + DisplayLine.indexAtColumn(text, vcol, tabWidth), extend)
            }
        }
        preferredVCol = keep
    }

    /** Smart Home: toggles between the first non-blank character and column 0. */
    fun moveLineStart(extend: Boolean = false) {
        val line = buffer.lineOfOffset(caret)
        val s = buffer.lineStart(line)
        val text = buffer.lineText(line)
        var firstNonBlank = 0
        while (firstNonBlank < text.length && (text[firstNonBlank] == ' ' || text[firstNonBlank] == '\t')) firstNonBlank++
        val target = s + firstNonBlank
        setCaret(if (caret == target && firstNonBlank > 0) s else target, extend)
    }

    fun moveLineEnd(extend: Boolean = false) = setCaret(buffer.lineEnd(buffer.lineOfOffset(caret)), extend)
    fun moveDocStart(extend: Boolean = false) = setCaret(0, extend)
    fun moveDocEnd(extend: Boolean = false) = setCaret(buffer.length, extend)
    fun movePage(lines: Int, extend: Boolean = false) = moveVertical(lines, extend)

    // ---- edit plumbing ----------------------------------------------------------------------------

    private fun applyEdit(offset: Int, removeLen: Int, insert: String) {
        touchLine(offset)
        val removed = if (removeLen > 0) buffer.substring(offset, offset + removeLen) else ""
        if (removeLen > 0) buffer.delete(offset, removeLen)
        if (insert.isNotEmpty()) buffer.insert(offset, insert)
        pending?.edits?.add(Edit(offset, removed, insert))
    }

    private fun command(coalesce: Boolean = false, body: () -> Unit) {
        val step = Step(ArrayList(), anchor, caret)
        pending = step
        try {
            body()
        } finally {
            pending = null
        }
        if (step.edits.isEmpty()) return
        step.afterAnchor = anchor
        step.afterCaret = caret
        redoStack.clear()
        forcedDirty = forcedDirty || undoStack.size < savedDepth
        val last = undoStack.lastOrNull()
        if (coalesce && coalesceOpen && last != null && tryMerge(last, step)) {
            // merged into the previous step
        } else {
            undoStack.add(step)
        }
        coalesceOpen = coalesce
        preferredVCol = -1
    }

    private fun tryMerge(last: Step, step: Step): Boolean {
        if (last.edits.size != 1 || step.edits.size != 1) return false
        if (last.afterAnchor != step.beforeAnchor || last.afterCaret != step.beforeCaret) return false
        val a = last.edits[0]
        val b = step.edits[0]
        val merged: Edit = when {
            // typing: b is a pure insert right after a's inserted text
            a.removed.isEmpty() && b.removed.isEmpty() && b.offset == a.offset + a.inserted.length ->
                Edit(a.offset, "", a.inserted + b.inserted)
            // backspace run: pure deletes moving backwards
            a.inserted.isEmpty() && b.inserted.isEmpty() && b.offset + b.removed.length == a.offset ->
                Edit(b.offset, b.removed + a.removed, "")
            // forward-delete run: pure deletes at the same offset
            a.inserted.isEmpty() && b.inserted.isEmpty() && b.offset == a.offset ->
                Edit(a.offset, a.removed + b.removed, "")
            else -> return false
        }
        last.edits[0] = merged
        last.afterAnchor = step.afterAnchor
        last.afterCaret = step.afterCaret
        return true
    }

    fun undo(): Boolean {
        val step = undoStack.removeLastOrNull() ?: return false
        for (e in step.edits.asReversed()) {
            touchLine(e.offset)
            buffer.delete(e.offset, e.inserted.length)
            buffer.insert(e.offset, e.removed)
        }
        redoStack.add(step)
        anchor = step.beforeAnchor.coerceIn(0, buffer.length)
        caret = step.beforeCaret.coerceIn(0, buffer.length)
        coalesceOpen = false
        preferredVCol = -1
        return true
    }

    fun redo(): Boolean {
        val step = redoStack.removeLastOrNull() ?: return false
        for (e in step.edits) {
            touchLine(e.offset)
            buffer.delete(e.offset, e.removed.length)
            buffer.insert(e.offset, e.inserted)
        }
        undoStack.add(step)
        anchor = step.afterAnchor.coerceIn(0, buffer.length)
        caret = step.afterCaret.coerceIn(0, buffer.length)
        coalesceOpen = false
        preferredVCol = -1
        return true
    }

    // ---- editing commands -------------------------------------------------------------------------

    private fun normalize(text: String): String =
        if (text.indexOf('\r') < 0) text else text.replace("\r\n", "\n").replace('\r', '\n')

    /** Type or paste text at the caret (replacing the selection). */
    fun insert(text: String) {
        val t = normalize(text)
        if (t.isEmpty() && !hasSelection) return
        val coalesce = !hasSelection && t.indexOf('\n') < 0
        command(coalesce) {
            val s = selStart
            applyEdit(s, selEnd - s, t)
            setCaretRaw(s + t.length)
        }
    }

    private fun setCaretRaw(o: Int) {
        anchor = o
        caret = o
    }

    /** Replace [start, end) and select the inserted text (find/replace). */
    fun replaceRange(start: Int, end: Int, text: String) {
        val s = start.coerceIn(0, buffer.length)
        val e = end.coerceIn(s, buffer.length)
        command {
            applyEdit(s, e - s, normalize(text))
            anchor = s
            caret = s + normalize(text).length
        }
    }

    /** Apply many replacements as a single undo step. Ranges must not overlap. */
    fun replaceMany(edits: List<Triple<Int, Int, String>>) {
        if (edits.isEmpty()) return
        command {
            for ((s, e, t) in edits.sortedByDescending { it.first }) applyEdit(s, e - s, normalize(t))
            setCaretRaw(minOf(caret, buffer.length))
        }
    }

    fun newline() {
        command {
            val s = selStart
            val line = buffer.lineOfOffset(s)
            val ls = buffer.lineStart(line)
            val before = buffer.substring(ls, s)
            var wsLen = 0
            while (wsLen < before.length && (before[wsLen] == ' ' || before[wsLen] == '\t')) wsLen++
            val indent = before.substring(0, wsLen)
            val trimmed = before.trimEnd()
            val opens = trimmed.isNotEmpty() && indentAfter.indexOf(trimmed.last()) >= 0
            val extra = if (opens) indentUnit else ""
            val next = if (selEnd < buffer.length) buffer[selEnd] else '\u0000'
            val closer = matchingCloser(trimmed.lastOrNull())
            if (opens && closer != null && next == closer && !hasSelection) {
                val ins = "\n$indent$extra\n$indent"
                applyEdit(s, 0, ins)
                setCaretRaw(s + 1 + indent.length + extra.length)
            } else {
                val ins = "\n$indent$extra"
                applyEdit(s, selEnd - s, ins)
                setCaretRaw(s + ins.length)
            }
        }
    }

    private fun matchingCloser(c: Char?): Char? = when (c) {
        '{' -> '}'
        '[' -> ']'
        '(' -> ')'
        else -> null
    }

    fun backspace() {
        if (hasSelection) return deleteSelection()
        if (caret == 0) return
        command(true) {
            val ls = buffer.lineStart(buffer.lineOfOffset(caret))
            val prefix = buffer.substring(ls, caret)
            var n = 1
            if (prefix.isNotEmpty() && prefix.all { it == ' ' }) {
                n = ((prefix.length - 1) % tabWidth) + 1
            } else if (caret >= 2 && buffer[caret - 1].isLowSurrogate() && buffer[caret - 2].isHighSurrogate()) {
                n = 2
            }
            applyEdit(caret - n, n, "")
            setCaretRaw(caret - n)
        }
    }

    fun deleteForward() {
        if (hasSelection) return deleteSelection()
        if (caret >= buffer.length) return
        command(true) {
            var n = 1
            if (caret + 1 < buffer.length && buffer[caret].isHighSurrogate() && buffer[caret + 1].isLowSurrogate()) n = 2
            applyEdit(caret, n, "")
        }
    }

    fun deleteSelection() {
        if (!hasSelection) return
        command {
            val s = selStart
            applyEdit(s, selEnd - s, "")
            setCaretRaw(s)
        }
    }

    fun deleteWordBack() {
        if (hasSelection) return deleteSelection()
        val to = wordLeft(caret)
        if (to == caret) return
        command {
            applyEdit(to, caret - to, "")
            setCaretRaw(to)
        }
    }

    fun deleteWordForward() {
        if (hasSelection) return deleteSelection()
        val to = wordRight(caret)
        if (to == caret) return
        command { applyEdit(caret, to - caret, "") }
    }

    /** Removes the selected text and returns it (for Cut). */
    fun cut(): String {
        if (!hasSelection) return ""
        val t = selectedText()
        deleteSelection()
        return t
    }

    // ---- line operations --------------------------------------------------------------------------

    private fun touchedLines(): IntRange {
        val l0 = buffer.lineOfOffset(selStart)
        var l1 = buffer.lineOfOffset(selEnd)
        // a selection ending exactly at a line start does not touch that line
        if (hasSelection && l1 > l0 && selEnd == buffer.lineStart(l1)) l1--
        return l0..l1
    }

    fun indent() {
        val multi = hasSelection && buffer.lineOfOffset(selStart) != buffer.lineOfOffset(selEnd)
        if (!multi) {
            if (indentUnit.startsWith(" ")) {
                val col = visualColumn(selStart)
                insert(" ".repeat(tabWidth - col % tabWidth))
            } else {
                insert(indentUnit)
            }
            return
        }
        command {
            val a = anchor
            val c = caret
            val lines = touchedLines()
            var shiftA = 0
            var shiftC = 0
            for (l in lines.reversed()) {
                val ls = buffer.lineStart(l)
                if (buffer.lineLength(l) == 0) continue
                applyEdit(ls, 0, indentUnit)
                if (ls <= a) shiftA += indentUnit.length
                if (ls <= c) shiftC += indentUnit.length
            }
            anchor = a + shiftA
            caret = c + shiftC
        }
    }

    fun outdent() {
        command {
            val a = anchor
            val c = caret
            var shiftA = 0
            var shiftC = 0
            for (l in touchedLines().reversed()) {
                val ls = buffer.lineStart(l)
                val text = buffer.lineText(l)
                var n = 0
                if (text.startsWith("\t")) n = 1
                else {
                    while (n < text.length && n < indentUnit.length && text[n] == ' ') n++
                }
                if (n == 0) continue
                applyEdit(ls, n, "")
                if (a > ls) shiftA += minOf(n, a - ls)
                if (c > ls) shiftC += minOf(n, c - ls)
            }
            anchor = (a - shiftA).coerceAtLeast(0)
            caret = (c - shiftC).coerceAtLeast(0)
        }
    }

    fun toggleComment() {
        val prefix = lineComment ?: return
        command {
            val lines = touchedLines()
            val a = anchor
            val c = caret
            val nonBlank = lines.filter { buffer.lineText(it).isNotBlank() }
            if (nonBlank.isEmpty()) return@command
            fun body(l: Int): Int {
                val t = buffer.lineText(l)
                var i = 0
                while (i < t.length && (t[i] == ' ' || t[i] == '\t')) i++
                return i
            }
            val allCommented = nonBlank.all { buffer.lineText(it).substring(body(it)).startsWith(prefix) }
            var shiftA = 0
            var shiftC = 0
            if (allCommented) {
                for (l in nonBlank.reversed()) {
                    val ls = buffer.lineStart(l)
                    val at = ls + body(l)
                    var n = prefix.length
                    if (at + n < buffer.length && buffer[at + n] == ' ') n++
                    applyEdit(at, n, "")
                    if (a > at) shiftA -= minOf(n, a - at)
                    if (c > at) shiftC -= minOf(n, c - at)
                }
            } else {
                val minIndent = nonBlank.minOf { body(it) }
                val ins = "$prefix "
                for (l in nonBlank.reversed()) {
                    val at = buffer.lineStart(l) + minIndent
                    applyEdit(at, 0, ins)
                    if (a >= at) shiftA += ins.length
                    if (c >= at) shiftC += ins.length
                }
            }
            anchor = (a + shiftA).coerceIn(0, buffer.length)
            caret = (c + shiftC).coerceIn(0, buffer.length)
        }
    }

    fun duplicateLines() {
        command {
            val lines = touchedLines()
            val s = buffer.lineStart(lines.first)
            val e = buffer.lineEnd(lines.last)
            val block = buffer.substring(s, e)
            applyEdit(e, 0, "\n$block")
            val shift = block.length + 1
            anchor += shift
            caret += shift
        }
    }

    fun deleteLines() {
        command {
            val lines = touchedLines()
            var s = buffer.lineStart(lines.first)
            var e = buffer.lineEnd(lines.last)
            if (lines.last + 1 < buffer.lines) e++ else if (s > 0) s--
            applyEdit(s, e - s, "")
            val l = buffer.lineOfOffset(minOf(s, buffer.length))
            setCaretRaw(minOf(s, buffer.length).coerceAtLeast(buffer.lineStart(l)))
        }
    }

    fun moveLines(up: Boolean) {
        val lines = touchedLines()
        if (up && lines.first == 0) return
        if (!up && lines.last + 1 >= buffer.lines) return
        command {
            val a = anchor
            val c = caret
            val s = buffer.lineStart(lines.first)
            val e = buffer.lineEnd(lines.last)
            val block = buffer.substring(s, e)
            if (up) {
                val ps = buffer.lineStart(lines.first - 1)
                val prev = buffer.substring(ps, s - 1)
                applyEdit(ps, e - ps, "$block\n$prev")
                val shift = -(prev.length + 1)
                anchor = a + shift
                caret = c + shift
            } else {
                val ne = buffer.lineEnd(lines.last + 1)
                val next = buffer.substring(e + 1, ne)
                applyEdit(s, ne - s, "$next\n$block")
                val shift = next.length + 1
                anchor = a + shift
                caret = c + shift
            }
        }
    }

    // ---- info -------------------------------------------------------------------------------------

    val caretLine: Int get() = buffer.lineOfOffset(caret)
    val caretColumn: Int get() = caret - buffer.lineStart(caretLine)
}
