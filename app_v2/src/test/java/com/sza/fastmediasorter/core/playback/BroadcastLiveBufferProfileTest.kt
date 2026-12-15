package com.sza.fastmediasorter.core.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BroadcastLiveBufferProfileTest {

    @Test
    fun relayTarget2000Ms_boundsStartupBufferBelowTarget() {
        val profile = BroadcastLiveBufferProfile.forTargetLatencyMs(2_000L)

        assertEquals(2_000L, profile.effectiveTargetMs)
        assertEquals(600, profile.bufferForPlaybackMs)
        assertEquals(1_000, profile.bufferForPlaybackAfterRebufferMs)
        assertEquals(2_000, profile.minBufferMs)
        assertEquals(4_000, profile.maxBufferMs)
        assertEquals(1_000L, profile.catchUpEnterBufferMs)
        assertEquals(600L, profile.catchUpExitBufferMs)
    }

    @Test
    fun lanHttpTarget1000Ms_scalesStartAndRebufferCushions() {
        val profile = BroadcastLiveBufferProfile.forTargetLatencyMs(1_000L)

        assertEquals(1_000L, profile.effectiveTargetMs)
        assertEquals(300, profile.bufferForPlaybackMs)
        assertEquals(500, profile.bufferForPlaybackAfterRebufferMs)
        assertEquals(1_000, profile.minBufferMs)
        assertEquals(2_000, profile.maxBufferMs)
        assertEquals(650L, profile.catchUpEnterBufferMs)
        assertEquals(300L, profile.catchUpExitBufferMs)
    }

    @Test
    fun lanRtspTarget200Ms_honoursFloorValues() {
        val profile = BroadcastLiveBufferProfile.forTargetLatencyMs(200L)

        assertEquals(200L, profile.effectiveTargetMs)
        assertEquals(200, profile.bufferForPlaybackMs)
        assertEquals(400, profile.bufferForPlaybackAfterRebufferMs)
        assertEquals(1_000, profile.minBufferMs)
        assertEquals(2_000, profile.maxBufferMs)
        assertEquals(550L, profile.catchUpEnterBufferMs)
        assertEquals(200L, profile.catchUpExitBufferMs)
    }

    @Test
    fun outOfRangeTargets_clampToFloorAndCeilingAndPreserveLoadControlInvariants() {
        val samples = listOf(-100L, 0L, 50L, 200L, 500L, 1_000L, 1_500L, 2_000L, 5_000L, 30_000L)
        val minTarget = BroadcastLiveBufferProfile.MIN_TARGET_LATENCY_MS
        val maxTarget = BroadcastLiveBufferProfile.MAX_TARGET_LATENCY_MS
        for (target in samples) {
            val profile = BroadcastLiveBufferProfile.forTargetLatencyMs(target)
            assertTrue("minBuffer >= start for $target", profile.minBufferMs >= profile.bufferForPlaybackMs)
            assertTrue(
                "minBuffer >= rebuffer for $target",
                profile.minBufferMs >= profile.bufferForPlaybackAfterRebufferMs,
            )
            assertTrue("maxBuffer >= minBuffer for $target", profile.maxBufferMs >= profile.minBufferMs)
            assertTrue(
                "catchUp hysteresis positive for $target",
                profile.catchUpEnterBufferMs > profile.catchUpExitBufferMs,
            )
            assertTrue("effectiveTarget bounded for $target", profile.effectiveTargetMs in minTarget..maxTarget)
        }
    }

    @Test
    fun liveConfiguration_matchesProfileTargetAndBounds() {
        val profile = BroadcastLiveBufferProfile.forTargetLatencyMs(2_000L)
        val liveConfig = profile.createLiveConfiguration()

        assertEquals(2_000L, liveConfig.targetOffsetMs)
        assertEquals(600L, liveConfig.minOffsetMs)
        assertEquals(4_000L, liveConfig.maxOffsetMs)
        assertEquals(1.0f, liveConfig.minPlaybackSpeed)
        assertEquals(1.0f, liveConfig.maxPlaybackSpeed)
    }
}
