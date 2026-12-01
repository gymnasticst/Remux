package io.rustterm.terminal

/** One match returned by the core: absolute line, first cell and cell count. */
data class SearchHit(val line: Int, val col: Int, val length: Int)

/** Parses the core's `line:col:len;…` search answer; malformed entries are skipped. */
object ScrollbackSearch {
    fun parse(raw: String): List<SearchHit> =
        raw.split(';').mapNotNull { rec ->
            val parts = rec.split(':')
            if (parts.size != 3) return@mapNotNull null
            val line = parts[0].toIntOrNull() ?: return@mapNotNull null
            val col = parts[1].toIntOrNull() ?: return@mapNotNull null
            val length = parts[2].toIntOrNull() ?: return@mapNotNull null
            if (line < 0 || col < 0 || length <= 0) null else SearchHit(line, col, length)
        }
}
