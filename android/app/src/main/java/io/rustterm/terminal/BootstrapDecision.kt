package io.rustterm.terminal

/**
 * Determines whether the restored foreground service needs another setup PTY.
 * A failed Setup tab is an Android diagnostic shell, not an active installer;
 * it must not prevent a retry on the next application launch.
 */
internal object BootstrapDecision {
    fun openSetupSession(pending: Boolean, hasSetupSession: Boolean, previousFailure: Boolean): Boolean =
        pending && (!hasSetupSession || previousFailure)
}
