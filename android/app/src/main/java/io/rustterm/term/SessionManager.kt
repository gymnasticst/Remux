package io.rustterm.term

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** Owns the terminal tabs and which one is on screen. */
class SessionManager(private val dataDir: File) {

    private val _tabs = MutableStateFlow<List<TerminalSession>>(emptyList())
    val tabs: StateFlow<List<TerminalSession>> = _tabs

    private val _activeId = MutableStateFlow<Long?>(null)
    val activeId: StateFlow<Long?> = _activeId

    val active: TerminalSession?
        get() = _tabs.value.firstOrNull { it.id == _activeId.value }

    fun create(name: String): TerminalSession {
        val used = _tabs.value.mapNotNull { tab ->
            tab.name.removePrefix("term ").toIntOrNull()
        }.toSortedSet()
        var index = used.size + 1
        for (i in 1..used.size + 1) {
            if (i !in used) {
                index = i
                break
            }
        }
        val session = TerminalSession(dataDir, name.ifEmpty { "term $index" })
        _tabs.value = _tabs.value + session
        _activeId.value = session.id
        return session
    }

    fun select(id: Long) {
        if (_tabs.value.any { it.id == id }) _activeId.value = id
    }

    fun close(id: Long) {
        val remaining = _tabs.value.filter { it.id != id }
        _tabs.value.firstOrNull { it.id == id }?.close()
        _tabs.value = remaining
        if (_activeId.value == id) {
            _activeId.value = remaining.lastOrNull()?.id
        }
    }

    fun closeAll() {
        _tabs.value.forEach { it.close() }
        _tabs.value = emptyList()
        _activeId.value = null
    }
}
