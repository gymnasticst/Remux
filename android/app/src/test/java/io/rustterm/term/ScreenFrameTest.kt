package io.rustterm.term

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pins the frame layout produced by `term_core::Terminal::encode_viewport`.
 */
class ScreenFrameTest {

    private fun frameBytes(
        rows: Int,
        cols: Int,
        cursorRow: Int,
        cursorCol: Int,
        text: String,
        visible: Boolean = true,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(9 + rows * cols * 13).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putShort(rows.toShort())
        buffer.putShort(cols.toShort())
        buffer.putShort(cursorRow.toShort())
        buffer.putShort(cursorCol.toShort())
        buffer.put(if (visible) 1 else 0)
        val chars = text.toCharArray()
        for (i in 0 until rows * cols) {
            buffer.putInt(if (i < chars.size) chars[i].code else ' '.code)
            buffer.putInt(-1)
            buffer.putInt(-1)
            buffer.put(0)
        }
        return buffer.array()
    }

    @Test
    fun parsesTheFrameTheRustCoreEmits() {
        val frame = ScreenFrame.parse(frameBytes(2, 4, 1, 2, "hi"))
        requireNotNull(frame)
        assertEquals(2, frame.rows)
        assertEquals(4, frame.cols)
        assertEquals('h'.code, frame.charAt(0, 0))
        assertEquals('i'.code, frame.charAt(0, 1))
        assertEquals(' '.code, frame.charAt(1, 3))
        assertEquals(1, frame.cursorRow)
        assertEquals(2, frame.cursorCol)
        assertEquals(true, frame.cursorVisible)
    }

    @Test
    fun rejectsTruncatedFrames() {
        assertNull(ScreenFrame.parse(ByteArray(9)))
        assertNull(ScreenFrame.parse(ByteArray(4)))
    }

    @Test
    fun hiddenCursorIsCarriedThrough() {
        val frame = ScreenFrame.parse(frameBytes(1, 2, 0, 0, "ab", visible = false))
        requireNotNull(frame)
        assertEquals(false, frame.cursorVisible)
    }
}
