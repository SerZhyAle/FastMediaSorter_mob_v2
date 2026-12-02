package com.sza.fastmediasorter.wear.domain.tourist

import org.junit.Assert.assertEquals
import org.junit.Test

class WearCardinalPointTest {

    @Test
    fun `each bearing names its own point`() {
        val bearings = listOf(
            0f to WearCardinalPoint.N,
            45f to WearCardinalPoint.NE,
            90f to WearCardinalPoint.E,
            135f to WearCardinalPoint.SE,
            180f to WearCardinalPoint.S,
            225f to WearCardinalPoint.SW,
            270f to WearCardinalPoint.W,
            315f to WearCardinalPoint.NW
        )

        bearings.forEach { (degrees, point) ->
            assertEquals("at $degrees", point, WearCardinalPoint.fromDegrees(degrees))
        }
    }

    @Test
    fun `a sector boundary belongs to the next point clockwise`() {
        assertEquals(WearCardinalPoint.N, WearCardinalPoint.fromDegrees(22.4f))
        assertEquals(WearCardinalPoint.NE, WearCardinalPoint.fromDegrees(22.5f))
    }

    @Test
    fun `north wraps across the turn`() {
        assertEquals(WearCardinalPoint.NW, WearCardinalPoint.fromDegrees(337.4f))
        assertEquals(WearCardinalPoint.N, WearCardinalPoint.fromDegrees(337.5f))
        assertEquals(WearCardinalPoint.N, WearCardinalPoint.fromDegrees(359.9f))
        assertEquals(WearCardinalPoint.N, WearCardinalPoint.fromDegrees(360f))
    }

    @Test
    fun `a negative heading is wrapped, not rounded towards north`() {
        assertEquals(WearCardinalPoint.NW, WearCardinalPoint.fromDegrees(-30f))
        assertEquals(WearCardinalPoint.N, WearCardinalPoint.fromDegrees(-10f))
    }
}
