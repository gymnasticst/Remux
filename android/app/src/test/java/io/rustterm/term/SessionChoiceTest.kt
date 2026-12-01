package io.rustterm.term

import io.rustterm.terminal.SessionChoice
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class SessionChoiceTest {
    private val first = Any()
    private val second = Any()

    @Test
    fun keepsTheSelectedSessionWhileItIsOwned() {
        assertSame(first, SessionChoice.restore(listOf(first, second), first))
    }

    @Test
    fun fallsBackToTheLastSessionWhenNothingIsSelected() {
        assertSame(second, SessionChoice.restore(listOf(first, second), null))
    }

    @Test
    fun dropsASelectionTheServiceNoLongerOwns() {
        assertSame(second, SessionChoice.restore(listOf(first, second), Any()))
    }

    @Test
    fun emptyServiceHasNoVisibleSession() {
        assertNull(SessionChoice.restore(emptyList<Any>(), first))
    }
}
