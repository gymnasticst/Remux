package io.rustterm.term

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * One rendered screen, parsed from the Rust core's compact frame:
 * `u16 rows, u16 cols, u16 cursorRow, u16 cursorCol, u8 cursorVisible`,
 * then `rows * cols` cells of `u32 char, u32 fg, u32 bg, u8 attrs`.
 */
class ScreenFrame(
    val rows: Int,
    val cols: Int,
    val cursorRow: Int,
    val cursorCol: Int,
    val cursorVisible: Boolean,
    val chars: IntArray,
    val fg: IntArray,
    val bg: IntArray,
    val attrs: ByteArray,
) {
    fun charAt(row: Int, col: Int): Int = chars[row * cols + col]

    companion object {
        fun parse(bytes: ByteArray): ScreenFrame? {
            if (bytes.size < 9) return null
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val rows = buffer.short.toInt() and 0xffff
            val cols = buffer.short.toInt() and 0xffff
            val cursorRow = buffer.short.toInt() and 0xffff
            val cursorCol = buffer.short.toInt() and 0xffff
            val cursorVisible = buffer.get().toInt() != 0
            val count = rows * cols
            if (rows == 0 || cols == 0 || bytes.size < 9 + count * 13) return null
            val chars = IntArray(count)
            val fg = IntArray(count)
            val bg = IntArray(count)
            val attrs = ByteArray(count)
            for (i in 0 until count) {
                chars[i] = buffer.int
                fg[i] = buffer.int
                bg[i] = buffer.int
                attrs[i] = buffer.get()
            }
            return ScreenFrame(rows, cols, cursorRow, cursorCol, cursorVisible, chars, fg, bg, attrs)
        }
    }
}
