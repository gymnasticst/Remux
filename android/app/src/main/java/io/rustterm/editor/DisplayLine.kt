package io.rustterm.editor

/** A line with tabs expanded to spaces; [col] maps a char index to its display column (null = identity). */
class ExpandedLine(val text: String, private val col: IntArray?) {
    fun columnOf(index: Int): Int = if (col == null) index else col[index.coerceIn(0, col.size - 1)]
    val width: Int get() = text.length
}

object DisplayLine {
    fun expandTabs(line: String, tabWidth: Int): ExpandedLine {
        if (line.indexOf('\t') < 0) return ExpandedLine(line, null)
        val sb = StringBuilder(line.length + 8)
        val col = IntArray(line.length + 1)
        for (i in line.indices) {
            col[i] = sb.length
            val c = line[i]
            if (c == '\t') {
                val n = tabWidth - sb.length % tabWidth
                repeat(n) { sb.append(' ') }
            } else {
                sb.append(c)
            }
        }
        col[line.length] = sb.length
        return ExpandedLine(sb.toString(), col)
    }

    /** Visual column of the character at [index] in [line] (tabs advance to the next stop). */
    fun visualColumn(line: CharSequence, index: Int, tabWidth: Int): Int {
        var col = 0
        for (i in 0 until minOf(index, line.length)) {
            col += if (line[i] == '\t') tabWidth - col % tabWidth else 1
        }
        return col
    }

    /** Character index of the position nearest to visual column [vcol] (never past the line end). */
    fun indexAtColumn(line: CharSequence, vcol: Int, tabWidth: Int): Int {
        var col = 0
        for (i in line.indices) {
            val w = if (line[i] == '\t') tabWidth - col % tabWidth else 1
            if (col + w > vcol) return if ((vcol - col) * 2 < w) i else i + 1
            col += w
        }
        return line.length
    }
}
