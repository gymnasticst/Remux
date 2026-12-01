package io.rustterm.term

import io.rustterm.terminal.ScrollbackSearch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollbackSearchTest {
    @Test
    fun parsesHitsAndSkipsMalformedEntries() {
        val hits = ScrollbackSearch.parse("3:4:5;bad;7:0:2;9:-1:2;11:2:0")
        assertEquals(2, hits.size)
        assertEquals(3, hits[0].line)
        assertEquals(4, hits[0].col)
        assertEquals(5, hits[0].length)
        assertEquals(7, hits[1].line)
        assertEquals(2, hits[1].length)
    }

    @Test
    fun emptyAnswerMeansNoMatches() {
        assertTrue(ScrollbackSearch.parse("").isEmpty())
        assertTrue(ScrollbackSearch.parse(";").isEmpty())
    }
}
