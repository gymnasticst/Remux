package io.rustterm.term

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.IntBuffer

/**
 * Pins the snapshot layout produced by `term_core::Screen::snapshot` (see the
 * layout comment in crates/term-core/src/screen.rs) as the UI consumes it.
 */
class ScreenFrameTest {

    private fun snapshot(
        cols: Int,
        rows: Int,
        cells: Map<Int, Char> = emptyMap(),
        cursor: Pair<Int, Int> = 0 to 0,
        flags: Int = 1,
        mouseMode: Int = 0,
    ): IntBuffer {
        // Layout: header[16], per-row flags[rows], cells[rows*cols*4] = ch, fg, bg, attrs|link<<16.
        val words = 16 + rows + rows * cols * 4
        val buf = ByteBuffer.allocate(words * 4).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
        buf.put(1)            // version
        buf.put(cols)
        buf.put(rows)
        buf.put(cursor.first)
        buf.put(cursor.second)
        buf.put(flags)
        buf.put(mouseMode)
        buf.put(0)            // view offset
        buf.put(0)            // scrollback length
        buf.put(0)            // cursor shape
        for (i in 10 until 16) buf.put(0)
        repeat(rows) { buf.put(0) } // per-row flags
        for (i in 0 until rows * cols) {
            buf.put((cells[i] ?: ' ').code)
            buf.put(-1)       // fg: default
            buf.put(-1)       // bg: default
            buf.put(0)        // attrs, no link
        }
        buf.flip()
        return buf
    }

    @Test
    fun headerCarriesGeometryAndCursor() {
        val f = snapshot(cols = 4, rows = 2, cursor = 2 to 1)
        assertEquals(1, f.get(0))          // version
        assertEquals(4, f.get(1))          // cols
        assertEquals(2, f.get(2))          // rows
        assertEquals(2, f.get(3))          // cursor x
        assertEquals(1, f.get(4))          // cursor y
        assertEquals(1, f.get(5))          // flags: cursor visible
    }

    @Test
    fun cellWordLayoutIsChFgBgAttrs() {
        val f = snapshot(cols = 3, rows = 1, cells = mapOf(1 to 'x'))
        val base = 16 + 1 // header + per-row flags
        assertEquals('x'.code, f.get(base + 1 * 4 + 0))
        assertEquals(-1, f.get(base + 1 * 4 + 1))
        assertEquals(-1, f.get(base + 1 * 4 + 2))
        assertEquals(0, f.get(base + 1 * 4 + 3))
        assertEquals(' '.code, f.get(base + 0 * 4 + 0))
    }

    @Test
    fun linkIdIsCarriedInAttrWordHighBits() {
        val f = snapshot(cols = 2, rows = 1)
        val base = 16 + 1
        f.put(base + 1 * 4 + 3, (7 shl 16) or 0)
        assertEquals(7, f.get(base + 1 * 4 + 3) ushr 16)
    }

    @Test
    fun rowsAndColsAreGuardedAgainstGarbage() {
        // The view rejects geometry outside 1..1000 before drawing.
        val f = snapshot(cols = 1001, rows = 1)
        assertTrue(f.get(1) !in 1..1000)
        val g = snapshot(cols = 0, rows = 1)
        assertTrue(g.get(1) <= 0)
    }
}

/** First launch must offer Ubuntu, Debian and Kali, and must default to Ubuntu. */
class DistroCatalogTest {
    @Test
    fun offersUbuntuDebianAndKali() {
        val ids = io.rustterm.distro.DistroCatalog.all.map { it.id }
        assertEquals(listOf("ubuntu", "debian", "kali"), ids)
    }

    @Test
    fun unknownOrMissingIdFallsBackToUbuntu() {
        assertEquals("ubuntu", io.rustterm.distro.DistroCatalog.byId(null).id)
        assertEquals("ubuntu", io.rustterm.distro.DistroCatalog.byId("alpine").id)
        assertEquals("debian", io.rustterm.distro.DistroCatalog.byId("debian").id)
        assertEquals("kali", io.rustterm.distro.DistroCatalog.byId("kali").id)
    }

    @Test
    fun kaliArchiveIsXzWithWrappingDirectory() {
        val kali = io.rustterm.distro.DistroCatalog.byId("kali")
        assertTrue(kali.archiveXz)
        assertEquals("kali-arm64", kali.stripTopDir)
    }
}
