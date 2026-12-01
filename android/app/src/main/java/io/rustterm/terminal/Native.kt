package io.rustterm.terminal

import io.rustterm.config.KeyIds
import java.nio.ByteBuffer

/** JNI bridge to libterm_core.so (Rust). All functions take the session handle returned by [nativeOpen]. */
object Native {
    /**
     * Do not terminate the Activity if an APK was packaged without the Rust library or
     * if Android cannot load it on this device. The UI can still display a useful error.
     */
    val loadError: String? = try {
        System.loadLibrary("term_core")
        null
    } catch (e: LinkageError) {
        "Unable to load libterm_core.so: ${e.message ?: e.javaClass.simpleName}"
    } catch (e: SecurityException) {
        "Android denied loading libterm_core.so: ${e.message ?: e.javaClass.simpleName}"
    }

    @JvmStatic external fun nativeOpen(
        cmd: String, args: Array<String>, env: Array<String>, cwd: String,
        cols: Int, rows: Int, scrollbackBytes: Int,
    ): Long

    /** Blocking read+parse. Returns bytes processed, or -1 when the session has ended. */
    @JvmStatic external fun nativePump(h: Long): Int
    @JvmStatic external fun nativeWrite(h: Long, data: ByteArray)
    @JvmStatic external fun nativeResize(h: Long, cols: Int, rows: Int)

    /** Fills [buf]; returns the number of bytes required (nothing is written if [buf] is too small). */
    @JvmStatic external fun nativeSnapshot(h: Long, buf: ByteBuffer): Int
    @JvmStatic external fun nativeScroll(h: Long, delta: Int): Boolean
    @JvmStatic external fun nativeScrollBottom(h: Long)
    @JvmStatic external fun nativeSearch(h: Long, query: String): String
    @JvmStatic external fun nativeScrollTo(h: Long, line: Int): Int
    @JvmStatic external fun nativeScrollbackLen(h: Long): Int
    @JvmStatic external fun nativeKey(h: Long, key: Int, ch: Int, mods: Int)
    @JvmStatic external fun nativeMouse(h: Long, button: Int, action: Int, x: Int, y: Int, mods: Int): Boolean
    @JvmStatic external fun nativePaste(h: Long, text: String)
    @JvmStatic external fun nativeFocus(h: Long, focused: Boolean)
    @JvmStatic external fun nativeSyncActive(h: Long): Boolean
    @JvmStatic external fun nativeCluster(h: Long, idx: Int): String
    @JvmStatic external fun nativeLink(h: Long, id: Int): String
    @JvmStatic external fun nativeEvents(h: Long): String

    /** Text between two viewport cells (inclusive); [block] selects a rectangle. */
    @JvmStatic external fun nativeSelectionText(h: Long, x0: Int, y0: Int, x1: Int, y1: Int, block: Boolean): String

    /** `[firstCol, lastCol]` of the word under the cell. */
    @JvmStatic external fun nativeWordBounds(h: Long, x: Int, y: Int): IntArray

    /** `[firstRow, lastRow]` of the logical (soft-wrapped) line containing [y]. */
    @JvmStatic external fun nativeLineBounds(h: Long, y: Int): IntArray
    @JvmStatic external fun nativeWait(h: Long): Int
    @JvmStatic external fun nativeHangup(h: Long)
    @JvmStatic external fun nativeKill(h: Long)
    @JvmStatic external fun nativeFree(h: Long)

    // Key ids (must match native/term-core/src/key.rs)
    const val K_CHAR = KeyIds.CHAR
    const val K_ENTER = KeyIds.ENTER
    const val K_TAB = KeyIds.TAB
    const val K_BACKSPACE = KeyIds.BACKSPACE
    const val K_ESC = KeyIds.ESC
    const val K_UP = KeyIds.UP
    const val K_DOWN = KeyIds.DOWN
    const val K_RIGHT = KeyIds.RIGHT
    const val K_LEFT = KeyIds.LEFT
    const val K_HOME = KeyIds.HOME
    const val K_END = KeyIds.END
    const val K_PGUP = KeyIds.PGUP
    const val K_PGDN = KeyIds.PGDN
    const val K_INS = KeyIds.INS
    const val K_DEL = KeyIds.DEL
    const val K_F1 = KeyIds.F1

    const val MOD_SHIFT = 1
    const val MOD_ALT = 2
    const val MOD_CTRL = 4

    const val MOUSE_PRESS = 0
    const val MOUSE_RELEASE = 1
    const val MOUSE_MOVE = 2
}
