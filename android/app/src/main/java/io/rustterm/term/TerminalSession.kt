package io.rustterm.term

import io.rustterm.core.Native
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Owns one native engine and its reader thread. The thread polls the PTY,
 * feeds the emulator and publishes finished frames to the UI.
 */
class TerminalSession(private val dataDir: File, val name: String) {
    private val handle: Long = Native.create(24, 80)

    val id: Long = handle

    private val _frame = MutableStateFlow<ScreenFrame?>(null)
    val frame: StateFlow<ScreenFrame?> = _frame

    private val _title = MutableStateFlow("")
    val title: StateFlow<String> = _title

    private val _exited = MutableStateFlow(false)
    val exited: StateFlow<Boolean> = _exited

    /** `Native.mode(handle)`: 1 = PRoot Debian, 0 = native shell, -1 = unknown. */
    private val _mode = MutableStateFlow(-1)
    val mode: StateFlow<Int> = _mode

    @Volatile private var running = false
    @Volatile private var scrollBack = 0
    private var thread: Thread? = null

    private val sdcard: String? = runCatching {
        android.os.Environment.getExternalStorageDirectory().absolutePath
    }.getOrNull()

    fun start(rows: Int, cols: Int, useProot: Boolean): Boolean {
        Native.resize(handle, rows, cols)
        if (Native.start(handle, dataDir.absolutePath, sdcard ?: "", useProot) != 0) return false
        launchReader()
        return true
    }

    /**
     * Stops the current shell and starts a fresh one. Used after Debian is
     * installed while a native-shell session is already on screen.
     */
    fun restart(rows: Int, cols: Int, useProot: Boolean): Boolean {
        running = false
        thread?.join(500)
        scrollBack = 0
        if (Native.start(handle, dataDir.absolutePath, sdcard ?: "", useProot) != 0) return false
        launchReader()
        return true
    }

    private fun launchReader() {
        _mode.value = Native.mode(handle)
        _exited.value = false
        running = true
        thread = Thread({ readLoop() }, "rustterm-reader").apply {
            isDaemon = true
            start()
        }
    }

    private fun readLoop() {
        while (running) {
            val pumped = Native.pump(handle, 50)
            val exit = Native.exitCode(handle)
            if (exit >= 0) {
                refresh()
                _exited.value = true
                running = false
                break
            }
            if (pumped < 0) break
            if (pumped > 0) {
                refresh()
            }
        }
    }

    private fun refresh() {
        val history = historySize()
        val offset = scrollBack.coerceIn(0, history)
        val parsed = ScreenFrame.parse(Native.frame(handle, offset))
        if (parsed != null) _frame.value = parsed
        _title.value = Native.title(handle)?.takeIf { it.isNotBlank() } ?: name
    }

    fun write(data: ByteArray) {
        if (running) Native.write(handle, data)
    }

    fun write(text: String) = write(text.toByteArray(StandardCharsets.UTF_8))

    fun sendKey(bytes: ByteArray) = write(bytes)

    fun resize(rows: Int, cols: Int) {
        Native.resize(handle, rows, cols)
        refresh()
    }

    fun historySize(): Int = Native.history(handle)

    fun scrollBy(lines: Int) {
        val max = historySize()
        scrollBack = (scrollBack + lines).coerceIn(0, max)
        refresh()
    }

    fun scrollToBottom() {
        scrollBack = 0
        refresh()
    }

    fun isScrolled(): Boolean = scrollBack > 0

    fun ready(): Boolean = Native.isReady(handle, dataDir.absolutePath)

    /** Binds shared storage into Debian; needs [restart] to take effect. */
    fun setupStorage(): Int =
        Native.setupStorage(handle, dataDir.absolutePath, sdcard ?: "")

    /**
     * Installs base packages and Node.js 24 inside Debian. Runs on the IO
     * dispatcher and returns the apt exit code.
     */
    suspend fun provisionDebian(): Int = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val raw = Native.provision(handle, dataDir.absolutePath)
        raw?.substringBefore('\n')?.toIntOrNull() ?: -1
    }

    suspend fun installDebian(
        context: android.content.Context,
        onStatus: (io.rustterm.install.DebianInstaller.Status) -> Unit,
    ): Result<Unit> = io.rustterm.install.DebianInstaller.install(context, handle, dataDir, onStatus)

    fun close() {
        running = false
        thread?.join(300)
        Native.destroy(handle)
    }
}
