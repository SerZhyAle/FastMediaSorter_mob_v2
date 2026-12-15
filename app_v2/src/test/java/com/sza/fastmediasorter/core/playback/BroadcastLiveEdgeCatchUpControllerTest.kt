package com.sza.fastmediasorter.core.playback

import com.sza.fastmediasorter.core.playback.BroadcastLiveEdgeCatchUpController.CatchUpDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BroadcastLiveEdgeCatchUpControllerTest {

    private val relayProfile = BroadcastLiveBufferProfile.forTargetLatencyMs(2_000L)

    @Test
    fun startupBurstAboveThreshold_engagesAndExitsWithHysteresis() {
        val controller = BroadcastLiveEdgeCatchUpController(relayProfile)
        controller.onReady()

        assertEquals(
            CatchUpDecision.NoChange,
            controller.evaluate(bufferedDurationMs = 950L, isPlaying = true, nowMs = 1_000L),
        )
        assertEquals(
            CatchUpDecision.Engage(BroadcastLiveEdgeCatchUpController.CATCH_UP_PLAYBACK_SPEED),
            controller.evaluate(bufferedDurationMs = 1_500L, isPlaying = true, nowMs = 1_250L),
        )
        assertTrue(controller.isCatchingUp)

        assertEquals(
            CatchUpDecision.Continue,
            controller.evaluate(bufferedDurationMs = 800L, isPlaying = true, nowMs = 2_000L),
        )
        assertEquals(
            CatchUpDecision.SetNormal,
            controller.evaluate(bufferedDurationMs = 600L, isPlaying = true, nowMs = 3_000L),
        )
        assertFalse(controller.isCatchingUp)
    }

    @Test
    fun pauseOrBuffering_disengagesImmediatelyAndMidSessionRebufferArmsCooldown() {
        val controller = BroadcastLiveEdgeCatchUpController(relayProfile)
        // Initial startup buffering before first READY does not arm cooldown.
        assertEquals(CatchUpDecision.NoChange, controller.onBuffering(nowMs = 100L))
        controller.onReady()
        assertEquals(
            CatchUpDecision.Engage(BroadcastLiveEdgeCatchUpController.CATCH_UP_PLAYBACK_SPEED),
            controller.evaluate(bufferedDurationMs = 1_400L, isPlaying = true, nowMs = 1_000L),
        )

        // Mid-session rebuffer disengages and starts the 10 s cooldown.
        assertEquals(CatchUpDecision.SetNormal, controller.onBuffering(nowMs = 2_000L))
        assertFalse(controller.isCatchingUp)

        // Mild excess during cooldown does not re-engage (avoids stutter loop on weak 4G).
        assertEquals(
            CatchUpDecision.NoChange,
            controller.evaluate(bufferedDurationMs = 1_500L, isPlaying = true, nowMs = 5_000L),
        )
        // Extreme backlog above effectiveTargetMs still drains during cooldown.
        assertEquals(
            CatchUpDecision.Engage(BroadcastLiveEdgeCatchUpController.CATCH_UP_PLAYBACK_SPEED),
            controller.evaluate(bufferedDurationMs = 2_300L, isPlaying = true, nowMs = 6_000L),
        )
        assertEquals(CatchUpDecision.SetNormal, controller.onNotPlaying())
        // After cooldown expires, normal enter threshold applies again.
        assertEquals(
            CatchUpDecision.Engage(BroadcastLiveEdgeCatchUpController.CATCH_UP_PLAYBACK_SPEED),
            controller.evaluate(bufferedDurationMs = 1_200L, isPlaying = true, nowMs = 13_000L),
        )
    }

    @Test
    fun maxDurationCap_stopsCatchUpAndAvoidsImmediateReEngage() {
        val controller = BroadcastLiveEdgeCatchUpController(relayProfile)
        controller.onReady()

        assertEquals(
            CatchUpDecision.Engage(BroadcastLiveEdgeCatchUpController.CATCH_UP_PLAYBACK_SPEED),
            controller.evaluate(bufferedDurationMs = 1_500L, isPlaying = true, nowMs = 1_000L),
        )
        val capTimeMs = 1_000L + BroadcastLiveEdgeCatchUpController.MAX_CATCH_UP_DURATION_MS
        assertEquals(
            CatchUpDecision.SetNormal,
            controller.evaluate(bufferedDurationMs = 1_300L, isPlaying = true, nowMs = capTimeMs),
        )
        assertFalse(controller.isCatchingUp)
        assertEquals(
            CatchUpDecision.NoChange,
            controller.evaluate(bufferedDurationMs = 1_300L, isPlaying = true, nowMs = capTimeMs + 500L),
        )
    }
}
