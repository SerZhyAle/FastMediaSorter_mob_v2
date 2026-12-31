package com.sza.fastmediasorter.wear.data.exchange

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WearExchangeKeepaliveTest {

    @Test
    fun `stabilityWindowMs uses min of 30s and keepaliveSeconds`() {
        assertEquals(30_000L, WearExchangeKeepalive.stabilityWindowMs(null))
        assertEquals(30_000L, WearExchangeKeepalive.stabilityWindowMs(120))
        assertEquals(15_000L, WearExchangeKeepalive.stabilityWindowMs(15))
    }

    @Test
    fun `onSessionReplaced switches to slow backoff 60s 120s 300s capped`() {
        val backoff = WearExchangeReconnectBackoff { 1.0 }

        assertEquals(60_000L, backoff.onSessionReplaced())
        assertTrue(backoff.isSlowMode)
        assertEquals(120_000L, backoff.onSessionReplaced())
        assertEquals(300_000L, backoff.onSessionReplaced())
        assertEquals(300_000L, backoff.onSessionReplaced())
    }

    @Test
    fun `short drops escalate to slow backoff after 5 consecutive drops`() {
        val backoff = WearExchangeReconnectBackoff { 1.0 }

        assertEquals(1_000L, backoff.onDisconnect(livedMs = 2_000L, keepaliveSeconds = 30))
        assertEquals(2_000L, backoff.onDisconnect(livedMs = 2_000L, keepaliveSeconds = 30))
        assertEquals(4_000L, backoff.onDisconnect(livedMs = 2_000L, keepaliveSeconds = 30))
        assertEquals(8_000L, backoff.onDisconnect(livedMs = 2_000L, keepaliveSeconds = 30))
        assertFalse(backoff.isSlowMode)

        assertEquals(60_000L, backoff.onDisconnect(livedMs = 2_000L, keepaliveSeconds = 30))
        assertTrue(backoff.isSlowMode)
        assertEquals(5, backoff.consecutiveShortDrops)
    }

    @Test
    fun `stable session resets slow backoff`() {
        val backoff = WearExchangeReconnectBackoff { 1.0 }
        backoff.onSessionReplaced()
        assertTrue(backoff.isSlowMode)

        val nextDelay = backoff.onDisconnect(livedMs = 30_000L, keepaliveSeconds = 30)
        assertFalse(backoff.isSlowMode)
        assertEquals(0, backoff.consecutiveShortDrops)
        assertEquals(1_000L, nextDelay)
    }
}
