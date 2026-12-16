package com.sza.fastmediasorter.data.broadcast.exchange

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExchangeVideoRelayFeedKeyframeTest {

    @Test
    fun `requestKeyframe shares 250ms cooldown across callers while open and stops on close`() {
        var nowMs = START_TIME_MS
        val feed = ExchangeVideoRelayFeed { nowMs }
        var requests = 0

        assertFalse(feed.requestKeyframe())

        feed.open(byteArrayOf(1, 2, 3)) { requests += 1 }
        assertTrue(feed.requestKeyframe())
        assertEquals(1, requests)

        nowMs += WITHIN_COOLDOWN_MS
        assertFalse(feed.requestKeyframe())
        assertEquals(1, requests)

        nowMs += REMAINING_TO_COOLDOWN_MS
        assertTrue(feed.requestKeyframe())
        assertEquals(2, requests)

        feed.close()
        nowMs += AFTER_CLOSE_MS
        assertFalse(feed.requestKeyframe())
        assertEquals(2, requests)
    }

    @Test
    fun `open resets cooldown window for a fresh broadcast session`() {
        var nowMs = START_TIME_MS
        val feed = ExchangeVideoRelayFeed { nowMs }
        var firstCalls = 0
        var secondCalls = 0

        feed.open(byteArrayOf(1)) { firstCalls += 1 }
        assertTrue(feed.requestKeyframe())
        assertEquals(1, firstCalls)

        nowMs += WITHIN_COOLDOWN_MS
        feed.open(byteArrayOf(2)) { secondCalls += 1 }
        assertTrue(feed.requestKeyframe())
        assertEquals(1, secondCalls)
        assertEquals(1, firstCalls)
    }

    private companion object {
        const val START_TIME_MS = 1_000L
        const val WITHIN_COOLDOWN_MS = 249L
        const val REMAINING_TO_COOLDOWN_MS = 1L
        const val AFTER_CLOSE_MS = 500L
    }
}
