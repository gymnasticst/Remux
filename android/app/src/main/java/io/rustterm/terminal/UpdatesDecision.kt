package io.rustterm.terminal

/** Never start an automatic updater inside an unmanaged or installing guest.
 * Reusing an existing Updates session avoids two competing writers after
 * Activity recreation. The active shell remains selected.
 */
internal object UpdatesDecision {
    fun shouldOpen(managed: Boolean, bootstrapPending: Boolean, hasUpdatesTab: Boolean,
                   alreadyRequested: Boolean): Boolean =
        managed && !bootstrapPending && !hasUpdatesTab && !alreadyRequested
}