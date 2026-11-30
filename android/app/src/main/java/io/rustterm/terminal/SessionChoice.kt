package io.rustterm.terminal

/** Restore a visible tab only from sessions still owned by SessionService. */
internal object SessionChoice {
    fun <T : Any> restore(sessions: List<T>, selected: T?): T? =
        selected?.takeIf { wanted -> sessions.any { it === wanted } } ?: sessions.lastOrNull()
}
