package io.rustterm.term

import io.rustterm.terminal.UpdatesDecision
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatesDecisionTest {
    @Test
    fun opensOnlyForAManagedGuestWithoutAnUpdatesTab() {
        assertTrue(UpdatesDecision.shouldOpen(managed = true, bootstrapPending = false,
            hasUpdatesTab = false, alreadyRequested = false))
    }

    @Test
    fun unmanagedGuestNeverGetsAnAutomaticUpdater() {
        assertFalse(UpdatesDecision.shouldOpen(managed = false, bootstrapPending = false,
            hasUpdatesTab = false, alreadyRequested = false))
    }

    @Test
    fun pendingBootstrapBlocksTheUpdater() {
        assertFalse(UpdatesDecision.shouldOpen(managed = true, bootstrapPending = true,
            hasUpdatesTab = false, alreadyRequested = false))
    }

    @Test
    fun existingTabOrEarlierRequestBlocksADuplicate() {
        assertFalse(UpdatesDecision.shouldOpen(managed = true, bootstrapPending = false,
            hasUpdatesTab = true, alreadyRequested = false))
        assertFalse(UpdatesDecision.shouldOpen(managed = true, bootstrapPending = false,
            hasUpdatesTab = false, alreadyRequested = true))
    }
}
