package com.sza.fastmediasorter.ui.player.helpers

import androidx.media3.common.Player
import com.sza.fastmediasorter.domain.model.PrefetchCacheMultiplier
import com.sza.fastmediasorter.domain.model.PrefetchDerivation
import com.sza.fastmediasorter.domain.model.PrefetchPlan
import com.sza.fastmediasorter.domain.model.Protocol
import com.sza.fastmediasorter.domain.model.StreamViabilityState
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [PrefetchProgressTracker].
 *
 * These tests drive the state machine via the public [PrefetchProgressTracker.markReady]
 * and [PrefetchProgressTracker.recordStall] entry points, which is why those are public -
 * so unit tests don't need a real ExoPlayer to verify escalation behavior.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PrefetchProgressTrackerTest {

    private fun buildPlan(
        viability: StreamViabilityState = StreamViabilityState.VIABLE,
        ratio: Double = 0.3,
        targetSec: Int = 10,
        sourceLabel: String = "SMB"
    ): PrefetchPlan = PrefetchPlan(
        viability = viability,
        targetPrefetchSec = targetSec,
        minPrefetchSec = (targetSec * 0.35).toInt().coerceAtLeast(1),
        rebufferPrefetchSec = (targetSec * 0.55).toInt().coerceAtLeast(2),
        maxBufferSec = targetSec * 3,
        sourceLabel = sourceLabel,
        derivation = PrefetchDerivation(
            speedMbps = 10.0,
            bitrateKbps = (ratio * 10.0 * 1000.0).toInt(),
            ratio = ratio,
            cacheBudgetBytes = 256L * 1024 * 1024,
            maxBufferSecByDevice = 90,
            maxBufferSecByFile = Int.MAX_VALUE,
            protocol = Protocol.SMB,
            userMultiplier = PrefetchCacheMultiplier.AUTO,
            formulaVersion = 2
        )
    )

    private fun buildTarget(requiredMs: Int = 5_000, sourceLabel: String = "SMB") =
        BufferingTarget(sourceLabel) { requiredMs }

    private fun buildPlayer(
        state: Int = Player.STATE_BUFFERING,
        bufferedMs: Long = 2_000L,
        positionMs: Long = 0L,
        playWhenReady: Boolean = true
    ): Player {
        val player = mockk<Player>(relaxed = true)
        every { player.playbackState } returns state
        every { player.bufferedPosition } returns bufferedMs
        every { player.currentPosition } returns positionMs
        every { player.playWhenReady } returns playWhenReady
        return player
    }

    private fun TestScope.waitPastShowDelay() {
        advanceTimeBy(PrefetchProgressTracker.SHOW_DELAY_MS)
        runCurrent()
    }

    @Test
    fun `initial state has zero stalls and empty progress`() = runTest {
        val tracker = PrefetchProgressTracker(backgroundScope)
        assertEquals(0, tracker.stallCount.value)
        assertEquals(PrefetchProgress.EMPTY, tracker.prefetchProgress.value)
    }

    @Test
    fun `recordStall is a no-op before markReady`() = runTest {
        val tracker = PrefetchProgressTracker(backgroundScope)
        tracker.recordStall()
        tracker.recordStall()
        tracker.recordStall()
        assertEquals(0, tracker.stallCount.value)
    }

    @Test
    fun `recordStall increments after markReady`() = runTest {
        val tracker = PrefetchProgressTracker(backgroundScope)
        tracker.markReady()
        tracker.recordStall()
        assertEquals(1, tracker.stallCount.value)
    }

    @Test
    fun `soft escalation fires at stall count 2`() = runTest {
        val tracker = PrefetchProgressTracker(backgroundScope)
        val plan = buildPlan(viability = StreamViabilityState.VIABLE, ratio = 0.3)
        tracker.attach(buildPlayer(state = Player.STATE_READY), plan, buildTarget())

        // Subscribe before emitting: escalation is a replay=0 SharedFlow, so events fired before
        // a collector exists are lost.
        val events = mutableListOf<EscalationEvent>()
        backgroundScope.launch { tracker.escalation.collect { events += it } }
        runCurrent() // let the collector subscribe before any event is emitted

        tracker.markReady()
        tracker.recordStall()
        runCurrent()
        // Single stall → no escalation yet.
        assertTrue("no escalation after a single stall", events.isEmpty())

        tracker.recordStall()
        runCurrent()
        // Second stall crosses soft threshold.
        assertEquals(1, events.size)
        val event = events.first()
        assertEquals(2, event.stallCount)
        assertEquals(0.1, event.ratioInflation, 0.0001)
        assertFalse("viable+0.1 still under 0.9", event.crossesToNotViable)
    }

    @Test
    fun `hard escalation fires at stall count 4 with 0_2 inflation`() = runTest {
        val tracker = PrefetchProgressTracker(backgroundScope)
        tracker.attach(mockk<Player>(relaxed = true), buildPlan(ratio = 0.3), buildTarget())

        val events = mutableListOf<EscalationEvent>()
        backgroundScope.launch { tracker.escalation.collect { events += it } }
        runCurrent() // let the collector subscribe before any event is emitted

        tracker.markReady()
        repeat(4) { tracker.recordStall() }
        runCurrent()

        assertEquals(2, events.size)
        assertEquals(0.1, events[0].ratioInflation, 0.0001)
        assertEquals(0.2, events[1].ratioInflation, 0.0001)
        assertEquals(4, events[1].stallCount)
    }

    @Test
    fun `escalation monotonic - inflation never re-emits at same level`() = runTest {
        val tracker = PrefetchProgressTracker(backgroundScope)
        tracker.attach(mockk<Player>(relaxed = true), buildPlan(ratio = 0.3), buildTarget())

        val events = mutableListOf<EscalationEvent>()
        backgroundScope.launch { tracker.escalation.collect { events += it } }
        runCurrent()

        tracker.markReady()
        repeat(5) { tracker.recordStall() }
        runCurrent()

        assertEquals(2, events.size)
        assertEquals(5, tracker.stallCount.value)
    }

    @Test
    fun `escalation reports crossesToNotViable when marginal tips over`() = runTest {
        val tracker = PrefetchProgressTracker(backgroundScope)
        // Base ratio 0.85 → adding 0.1 pushes over 0.9.
        tracker.attach(
            mockk<Player>(relaxed = true),
            buildPlan(viability = StreamViabilityState.MARGINAL, ratio = 0.85),
            buildTarget()
        )

        val events = mutableListOf<EscalationEvent>()
        backgroundScope.launch { tracker.escalation.collect { events += it } }
        runCurrent() // let the collector subscribe before any event is emitted

        tracker.markReady()
        tracker.recordStall()
        tracker.recordStall()
        runCurrent()

        assertEquals(1, events.size)
        assertTrue("MARGINAL+0.1 crosses to NOT_VIABLE", events.first().crossesToNotViable)
    }

    @Test
    fun `without a plan stalls are counted but nothing escalates`() = runTest {
        val tracker = PrefetchProgressTracker(backgroundScope)
        tracker.attach(mockk<Player>(relaxed = true), null, buildTarget())

        val events = mutableListOf<EscalationEvent>()
        backgroundScope.launch { tracker.escalation.collect { events += it } }
        runCurrent()

        tracker.markReady()
        repeat(4) { tracker.recordStall() }
        runCurrent()

        assertEquals(4, tracker.stallCount.value)
        assertTrue(events.isEmpty())
    }

    @Test
    fun `buffering player is reported against the load control requirement`() = runTest {
        val tracker = PrefetchProgressTracker(backgroundScope)
        tracker.attach(
            buildPlayer(bufferedMs = 3_000L, positionMs = 1_000L),
            null,
            buildTarget(requiredMs = 8_000, sourceLabel = "Cloud")
        )
        waitPastShowDelay()

        val progress = tracker.prefetchProgress.value
        assertTrue(progress.isBuffering)
        assertEquals(2, progress.cachedSec)
        assertEquals(8, progress.targetSec)
        assertEquals("Cloud", progress.sourceLabel)
        assertEquals(StreamViabilityState.VIABLE, progress.viability)
    }

    @Test
    fun `short wait is not shown`() = runTest {
        val tracker = PrefetchProgressTracker(backgroundScope)
        tracker.attach(buildPlayer(), null, buildTarget())
        runCurrent()

        assertFalse(tracker.prefetchProgress.value.isBuffering)
    }

    @Test
    fun `paused wait is not shown`() = runTest {
        val tracker = PrefetchProgressTracker(backgroundScope)
        tracker.attach(buildPlayer(playWhenReady = false), null, buildTarget())
        waitPastShowDelay()

        assertFalse(tracker.prefetchProgress.value.isBuffering)
    }

    @Test
    fun `ready player is not sampled`() = runTest {
        val tracker = PrefetchProgressTracker(backgroundScope)
        tracker.attach(buildPlayer(state = Player.STATE_READY), buildPlan(), buildTarget())
        waitPastShowDelay()

        assertEquals(PrefetchProgress.EMPTY, tracker.prefetchProgress.value)
    }

    @Test
    fun `ready callback ends the sample`() = runTest {
        val tracker = PrefetchProgressTracker(backgroundScope)
        tracker.attach(buildPlayer(), null, buildTarget())
        waitPastShowDelay()

        tracker.onPlaybackStateChanged(Player.STATE_READY)

        assertEquals(PrefetchProgress.EMPTY, tracker.prefetchProgress.value)
    }

    @Test
    fun `late plan supplies viability without resetting stalls`() = runTest {
        val tracker = PrefetchProgressTracker(backgroundScope)
        tracker.attach(buildPlayer(), null, buildTarget(requiredMs = 5_000))
        tracker.markReady()
        tracker.recordStall()

        tracker.updatePlan(buildPlan(viability = StreamViabilityState.MARGINAL, targetSec = 30))
        waitPastShowDelay()

        val progress = tracker.prefetchProgress.value
        assertEquals(1, tracker.stallCount.value)
        assertEquals(StreamViabilityState.MARGINAL, progress.viability)
        assertEquals(5, progress.targetSec)
    }

    @Test
    fun `detach ends sampling and resets the ready flag`() = runTest {
        val tracker = PrefetchProgressTracker(backgroundScope)
        tracker.attach(buildPlayer(), null, buildTarget())
        tracker.markReady()
        waitPastShowDelay()

        tracker.detach()
        waitPastShowDelay()

        assertEquals(PrefetchProgress.EMPTY, tracker.prefetchProgress.value)
        tracker.recordStall()
        assertEquals(0, tracker.stallCount.value)
    }

    @Test
    fun `onPlaybackStateChanged routes READY and BUFFERING`() = runTest {
        val tracker = PrefetchProgressTracker(backgroundScope)
        tracker.attach(mockk<Player>(relaxed = true), buildPlan(), buildTarget())

        // BUFFERING before READY must be ignored (startup-buffering is not a stall).
        tracker.onPlaybackStateChanged(Player.STATE_BUFFERING)
        assertEquals(0, tracker.stallCount.value)

        tracker.onPlaybackStateChanged(Player.STATE_READY)
        tracker.onPlaybackStateChanged(Player.STATE_BUFFERING)
        assertEquals(1, tracker.stallCount.value)
    }

    @Test
    fun `buffered amount is clamped between zero and the target`() = runTest {
        val behind = PrefetchProgressTracker(backgroundScope)
        // Odd but legal ExoPlayer intermediate state: buffered < current.
        behind.attach(buildPlayer(bufferedMs = 1_000L, positionMs = 5_000L), null, buildTarget())
        val ahead = PrefetchProgressTracker(backgroundScope)
        ahead.attach(buildPlayer(bufferedMs = 20_000L), null, buildTarget(requiredMs = 5_000))
        runCurrent()

        assertEquals(0, behind.prefetchProgress.value.cachedSec)
        assertEquals(5, ahead.prefetchProgress.value.cachedSec)
    }
}
