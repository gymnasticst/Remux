package io.rustterm.terminal

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.rustterm.distro.LaunchSpec
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.IntBuffer
import java.util.concurrent.Executors

/**
 * One shell attached to a PTY. Owned by [SessionService]; views only attach to it.
 * Threading: a reader thread pumps output; input goes through a single writer thread;
 * snapshot/scroll/resize are called from the UI thread.
 */
class TerminalSession private constructor(
    val id: Int,
    private val handle: Long,
    var cols: Int,
    var rows: Int,
    val defaultTitle: String,
) {

    /** Title set by the program (OSC 0/2), or [defaultTitle]. */
    var title: String = defaultTitle

    /** Name chosen by the user (tab menu → Rename). */
    var customTitle: String? = null

    /** OSC 133;D arrived: (exit code, whole seconds) — called on the reader thread. */
    @Volatile var onCommandFinished: ((Int, Long) -> Unit)? = null
    private var commandStartedAt = 0L

    val startedAt: Long = SystemClock.elapsedRealtime()

    /** What the tab shows. */
    fun label(index: Int): String = customTitle ?: if (title == defaultTitle) "$defaultTitle ${index + 1}" else title

    /** Called on the reader thread after new output was parsed. */
    @Volatile var onFrame: (() -> Unit)? = null

    /** Called on the main thread. kind: T title, B bell, C clipboard(base64), D cwd, P prompt mark. */
    @Volatile var onEvent: ((Char, String) -> Unit)? = null

    /** Called on the main thread when the shell exited. */
    @Volatile var onExit: ((Int) -> Unit)? = null

    /** Always owned by SessionService, even when the Activity is destroyed. Main thread only. */
    @Volatile var onOwnerExit: ((Int) -> Unit)? = null

    @Volatile var exitCode: Int? = null
        private set

    /** Header flags of the last snapshot: 1 cursor, 2 app cursor, 4 alt screen, 16 sync, 32 sgr mouse... */
    @Volatile var frameFlags: Int = 0
        private set
    @Volatile var mouseMode: Int = 0
        private set

    @Volatile private var closed = false
    private val main = Handler(Looper.getMainLooper())
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "term-writer-$id") }
    private var snap: ByteBuffer = ByteBuffer.allocateDirect(1 shl 16).order(ByteOrder.nativeOrder())
    private var frame: IntBuffer = snap.asIntBuffer()

    private val reader = Thread({
        while (Native.nativePump(handle) >= 0) {
            val ev = Native.nativeEvents(handle)
            if (ev.isNotEmpty()) main.post { dispatchEvents(ev) }
            onFrame?.invoke()
        }
        val code = Native.nativeWait(handle)
        exitCode = code
        onFrame?.invoke()
        main.post {
            // The UI may be gone after a swipe from Recents. Its listener is optional;
            // the service must still remove an exited shell and its notification.
            if (!closed) {
                try {
                    onExit?.invoke(code)
                } finally {
                    onOwnerExit?.invoke(code)
                }
            }
        }
    }, "term-reader-$id")

    private fun dispatchEvents(raw: String) {
        for (rec in raw.split('\u001e')) {
            if (rec.isEmpty()) continue
            val sep = rec.indexOf('\u001f')
            val kind = rec[0]
            val payload = if (sep >= 0) rec.substring(sep + 1) else ""
            if (kind == 'T') title = payload.ifEmpty { defaultTitle }
            if (kind == 'P' && payload.startsWith("C")) commandStartedAt = android.os.SystemClock.elapsedRealtime()
            if (kind == 'F') {
                val started = commandStartedAt
                commandStartedAt = 0L
                val code = payload.trim().toIntOrNull() ?: 0
                val seconds = if (started > 0) (android.os.SystemClock.elapsedRealtime() - started) / 1000 else 0L
                onCommandFinished?.invoke(code, seconds)
            }
            onEvent?.invoke(kind, payload)
        }
    }

    // ---- UI-thread API ------------------------------------------------------

    /** Returns the snapshot words (see Screen::snapshot in the core) or null. */
    fun snapshot(): IntBuffer? {
        if (closed) return null
        var need = Native.nativeSnapshot(handle, snap)
        if (need < 0) return null
        if (need > snap.capacity()) {
            snap = ByteBuffer.allocateDirect(need + 4096).order(ByteOrder.nativeOrder())
            frame = snap.asIntBuffer()
            need = Native.nativeSnapshot(handle, snap)
            if (need < 0 || need > snap.capacity()) return null
        }
        frameFlags = frame.get(5)
        mouseMode = frame.get(6)
        return frame
    }

    fun resize(newCols: Int, newRows: Int) {
        if (closed || (newCols == cols && newRows == rows)) return
        cols = newCols
        rows = newRows
        Native.nativeResize(handle, newCols, newRows)
    }

    fun scroll(lines: Int): Boolean = !closed && Native.nativeScroll(handle, lines)
    fun scrollToBottom() {
        if (!closed) Native.nativeScrollBottom(handle)
    }

    /** Case-insensitive search over scrollback and the visible grid. */
    fun search(query: String): List<SearchHit> =
        if (closed || query.isBlank()) emptyList() else ScrollbackSearch.parse(Native.nativeSearch(handle, query))

    /** Scrolls the absolute line to the top of the viewport; returns its row or -1. */
    fun scrollToLine(line: Int): Int = if (closed) -1 else Native.nativeScrollTo(handle, line)

    /** Lines kept in scrollback; a hit at `line` sits at viewport offset `len - line`. */
    fun scrollbackLength(): Int = if (closed) 0 else Native.nativeScrollbackLen(handle)
    fun syncActive(): Boolean = !closed && Native.nativeSyncActive(handle)
    fun clusterText(idx: Int): String = if (closed) "" else Native.nativeCluster(handle, idx)
    fun linkUri(id: Int): String = if (closed) "" else Native.nativeLink(handle, id)
    fun focus(focused: Boolean) = submit { Native.nativeFocus(handle, focused) }

    fun selectionText(x0: Int, y0: Int, x1: Int, y1: Int, block: Boolean): String =
        if (closed) "" else Native.nativeSelectionText(handle, x0, y0, x1, y1, block)

    fun wordBounds(x: Int, y: Int): IntArray = if (closed) intArrayOf(x, x) else Native.nativeWordBounds(handle, x, y)
    fun lineBounds(y: Int): IntArray = if (closed) intArrayOf(y, y) else Native.nativeLineBounds(handle, y)

    /** Returns true if the application consumed the event (mouse tracking enabled). */
    fun mouse(button: Int, action: Int, x: Int, y: Int, mods: Int): Boolean =
        !closed && mouseMode != 0 && Native.nativeMouse(handle, button, action, x, y, mods)

    // ---- input (runs on the writer thread; a blocked PTY must never stall the UI) -------------

    fun sendKey(key: Int, ch: Int, mods: Int) = submit { Native.nativeKey(handle, key, ch, mods) }

    fun sendText(text: String) = submit {
        Native.nativeScrollBottom(handle)
        Native.nativeWrite(handle, text.replace('\n', '\r').toByteArray(Charsets.UTF_8))
    }

    fun paste(text: String) = submit { Native.nativePaste(handle, text) }

    private fun submit(block: () -> Unit) {
        if (closed) return
        try {
            writer.execute { if (!closed) block() }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    /**
     * Stop the shell without freeing its Rust pointer while either worker might
     * still be executing JNI with that pointer. Main thread only.
     *
     * The former 1-second writer timeout was unsafe: nativeFree could race a
     * blocked nativeWrite/nativePaste and SIGSEGV the entire Android process.
     */
    fun release() {
        if (closed) return
        closed = true
        onFrame = null
        onEvent = null
        onExit = null
        onOwnerExit = null
        if (exitCode == null) Native.nativeHangup(handle)
        SessionCleanup.start(
            reader = reader,
            writer = writer,
            killChild = { Native.nativeKill(handle) },
            freeNative = { Native.nativeFree(handle) },
            name = "term-release-$id",
        )
    }

    /** Text currently on screen (used to show why a shell died right after starting). */
    fun screenText(): String = if (closed) "" else Native.nativeSelectionText(handle, 0, 0, cols - 1, rows - 1, false)

    companion object {
        private var nextId = 1

        /** Reason for the last failed start, intended for the UI thread. */
        var lastStartError: String? = null
            private set

        fun start(spec: LaunchSpec, cols: Int, rows: Int, scrollbackBytes: Int = 8 * 1024 * 1024): TerminalSession? {
            lastStartError = null
            Native.loadError?.let {
                lastStartError = it
                return null
            }
            val c = cols.coerceIn(2, 1000)
            val r = rows.coerceIn(1, 1000)
            val h = try {
                Native.nativeOpen(spec.command, spec.args.toTypedArray(), spec.env.toTypedArray(), spec.cwd, c, r, scrollbackBytes)
            } catch (e: LinkageError) {
                lastStartError = "Native terminal entry point is unavailable: ${e.message}"
                return null
            } catch (e: SecurityException) {
                lastStartError = "Android blocked shell startup: ${e.message}"
                return null
            } catch (e: RuntimeException) {
                lastStartError = "Could not start terminal: ${e.message ?: e.javaClass.simpleName}"
                return null
            }
            if (h == 0L) {
                lastStartError = "Cannot allocate a PTY or start ${spec.command}. " +
                    "Check the native libraries, executable and app permissions."
                return null
            }
            val s = TerminalSession(nextId++, h, c, r, spec.title)
            s.reader.start()
            return s
        }
    }
}
