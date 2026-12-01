package io.rustterm.term

import io.rustterm.terminal.AppUpdate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateTest {
    @Test
    fun newerVersionsCompareNumericallyNotLexically() {
        assertTrue(AppUpdate.isNewer("0.5.6", "0.6.0"))
        assertTrue(AppUpdate.isNewer("0.5.6", "0.5.10"))
        assertTrue(AppUpdate.isNewer("0.5.6", "1.0"))
        assertFalse(AppUpdate.isNewer("0.5.6", "0.5.6"))
        assertFalse(AppUpdate.isNewer("0.5.6", "0.5.5"))
    }

    @Test
    fun tagsAndPrereleaseSuffixesAreNormalized() {
        assertTrue(AppUpdate.isNewer("0.5.6", "v0.5.7"))
        assertEquals(0, AppUpdate.compare("0.5.6", "v0.5.6-beta"))
        assertTrue(AppUpdate.compare("0.5.6", "0.5.6.1") < 0)
        assertEquals(0, AppUpdate.compare("0.5.6", "0.5.6"))
    }
}
