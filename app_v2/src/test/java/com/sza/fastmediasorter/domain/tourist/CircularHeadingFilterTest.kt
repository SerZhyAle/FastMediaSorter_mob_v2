package com.sza.fastmediasorter.domain.tourist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CircularHeadingFilterTest {

    private fun distanceFromNorth(degrees: Float): Float = minOf(degrees, 360f - degrees)

    @Test
    fun `first sample passes through`() {
        assertEquals(120f, CircularHeadingFilter().update(120f), 0.01f)
    }

    @Test
    fun `crossing north settles near zero`() {
        val filter = CircularHeadingFilter()
        filter.update(350f)
        var last = 0f
        repeat(30) { last = filter.update(10f) }

        assertTrue("got $last", distanceFromNorth(last) < 11f)
    }

    @Test
    fun `crossing north never swings through south`() {
        val filter = CircularHeadingFilter()
        filter.update(350f)
        repeat(30) {
            val value = filter.update(10f)
            assertTrue("got $value", distanceFromNorth(value) < 15f)
        }
    }

    @Test
    fun `alternating around north stays near north`() {
        val filter = CircularHeadingFilter()
        repeat(20) { index ->
            val value = filter.update(if (index % 2 == 0) 359f else 1f)
            assertTrue("got $value", distanceFromNorth(value) < 2f)
        }
    }

    @Test
    fun `reset forgets the history`() {
        val filter = CircularHeadingFilter()
        filter.update(10f)
        filter.reset()

        assertEquals(200f, filter.update(200f), 0.01f)
    }
}
