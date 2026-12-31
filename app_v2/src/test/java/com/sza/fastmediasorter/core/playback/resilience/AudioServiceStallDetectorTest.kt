package com.sza.fastmediasorter.core.playback.resilience

import org.junit.Assert.assertEquals
import org.junit.Test

class AudioServiceStallDetectorTest {

    @Test
    fun `rapid ready-buffering flapping with frozen position triggers stall after window`() {
        val detector = AudioServiceStallDetector()
        val states = listOf(
            AudioServicePlaybackState.READY,
            AudioServicePlaybackState.BUFFERING,
            AudioServicePlaybackState.READY,
            AudioServicePlaybackState.BUFFERING,
            AudioServicePlaybackState.READY,
            AudioServicePlaybackState.BUFFERING,
            AudioServicePlaybackState.READY,
        )
        var lastVerdict: AudioServiceStallVerdict = AudioServiceStallVerdict.Healthy
        states.forEachIndexed { index, state ->
            lastVerdict = detector.onStateChanged(
                state = state,
                playWhenReady = true,
                suppressed = false,
                positionMs = FROZEN_POSITION_MS,
                nowMs = index * FLAP_EARLY_STEP_MS,
            )
        }
        assertEquals(AudioServiceStallVerdict.Healthy, lastVerdict)

        val pollVerdict = detector.onPoll(
            state = AudioServicePlaybackState.READY,
            playWhenReady = true,
            suppressed = false,
            positionMs = FROZEN_POSITION_MS,
            nowMs = AudioServiceStallDetector.FLAP_WINDOW_MIN_MS,
        )
        assertEquals(
            AudioServiceStallVerdict.Stalled(AudioServiceStallReason.STATE_FLAPPING),
            pollVerdict,
        )
    }

    @Test
    fun `flapping below threshold or interrupted by progress stays healthy`() {
        val detector = AudioServiceStallDetector()
        detector.onStateChanged(AudioServicePlaybackState.READY, true, false, FROZEN_POSITION_MS, 0L)
        detector.onStateChanged(AudioServicePlaybackState.BUFFERING, true, false, FROZEN_POSITION_MS, 500L)
        detector.onStateChanged(AudioServicePlaybackState.READY, true, false, FROZEN_POSITION_MS, 1_000L)
        detector.onStateChanged(AudioServicePlaybackState.BUFFERING, true, false, FROZEN_POSITION_MS, 1_500L)

        val afterProgress = detector.onStateChanged(
            AudioServicePlaybackState.READY,
            true,
            false,
            FROZEN_POSITION_MS + AudioServiceStallDetector.MIN_POSITION_PROGRESS_MS,
            5_000L,
        )
        assertEquals(AudioServiceStallVerdict.Healthy, afterProgress)

        val afterMoreFlaps = detector.onPoll(
            AudioServicePlaybackState.READY,
            true,
            false,
            FROZEN_POSITION_MS + AudioServiceStallDetector.MIN_POSITION_PROGRESS_MS,
            10_000L,
        )
        assertEquals(AudioServiceStallVerdict.Healthy, afterMoreFlaps)
    }

    @Test
    fun `normal playback advancing position stays healthy`() {
        val detector = AudioServiceStallDetector()
        detector.onStateChanged(AudioServicePlaybackState.READY, true, false, 0L, 0L)
        for (step in 1..10) {
            val nowMs = step * AudioServiceStallDetector.POLL_INTERVAL_MS
            val verdict = detector.onPoll(AudioServicePlaybackState.READY, true, false, nowMs, nowMs)
            assertEquals(AudioServiceStallVerdict.Healthy, verdict)
        }
    }

    @Test
    fun `steady buffering without flapping stays healthy past frozen ready threshold`() {
        val detector = AudioServiceStallDetector()
        detector.onStateChanged(AudioServicePlaybackState.BUFFERING, true, false, FROZEN_POSITION_MS, 0L)
        val verdict = detector.onPoll(
            AudioServicePlaybackState.BUFFERING,
            true,
            false,
            FROZEN_POSITION_MS,
            AudioServiceStallDetector.FROZEN_READY_MS * 2,
        )
        assertEquals(AudioServiceStallVerdict.Healthy, verdict)
    }

    @Test
    fun `steady ready while playing with frozen position triggers stall at threshold`() {
        val detector = AudioServiceStallDetector()
        detector.onStateChanged(AudioServicePlaybackState.READY, true, false, FROZEN_POSITION_MS, 0L)
        val beforeThreshold = detector.onPoll(
            AudioServicePlaybackState.READY,
            true,
            false,
            FROZEN_POSITION_MS,
            AudioServiceStallDetector.FROZEN_READY_MS - 1L,
        )
        assertEquals(AudioServiceStallVerdict.Healthy, beforeThreshold)

        val atThreshold = detector.onPoll(
            AudioServicePlaybackState.READY,
            true,
            false,
            FROZEN_POSITION_MS,
            AudioServiceStallDetector.FROZEN_READY_MS,
        )
        assertEquals(
            AudioServiceStallVerdict.Stalled(AudioServiceStallReason.POSITION_FROZEN),
            atThreshold,
        )
    }

    @Test
    fun `paused or suppressed playback stays healthy`() {
        val detector = AudioServiceStallDetector()
        detector.onStateChanged(AudioServicePlaybackState.READY, false, false, FROZEN_POSITION_MS, 0L)
        assertEquals(
            AudioServiceStallVerdict.Healthy,
            detector.onPoll(
                AudioServicePlaybackState.READY,
                false,
                false,
                FROZEN_POSITION_MS,
                AudioServiceStallDetector.FROZEN_READY_MS * 2,
            ),
        )

        detector.onStateChanged(AudioServicePlaybackState.READY, true, true, FROZEN_POSITION_MS, 0L)
        assertEquals(
            AudioServiceStallVerdict.Healthy,
            detector.onPoll(
                AudioServicePlaybackState.READY,
                true,
                true,
                FROZEN_POSITION_MS,
                AudioServiceStallDetector.FROZEN_READY_MS * 2,
            ),
        )
    }

    @Test
    fun `recovery budget allows one reprepare then gives up until progress or track change`() {
        val detector = AudioServiceStallDetector()
        assertEquals(AudioServiceStallRecovery.REPREPARE, detector.onRecoveryTriggered(FROZEN_POSITION_MS))
        assertEquals(AudioServiceStallRecovery.GIVE_UP, detector.onRecoveryTriggered(FROZEN_POSITION_MS))

        // Seeking resets active timers without refilling the recovery budget.
        detector.onSeek(SEEK_POSITION_MS, 20_000L)
        assertEquals(AudioServiceStallRecovery.GIVE_UP, detector.onRecoveryTriggered(SEEK_POSITION_MS))

        // Real progress beyond RECOVERY_RESET_PROGRESS_MS refills the budget.
        detector.onStateChanged(AudioServicePlaybackState.READY, true, false, SEEK_POSITION_MS, 30_000L)
        detector.onPoll(
            AudioServicePlaybackState.READY,
            true,
            false,
            SEEK_POSITION_MS + AudioServiceStallDetector.RECOVERY_RESET_PROGRESS_MS,
            35_000L,
        )
        assertEquals(AudioServiceStallRecovery.REPREPARE, detector.onRecoveryTriggered(SEEK_POSITION_MS))

        // Track change also refills the budget.
        detector.onTrackChanged()
        assertEquals(AudioServiceStallRecovery.REPREPARE, detector.onRecoveryTriggered(0L))
    }

    private companion object {
        const val FROZEN_POSITION_MS = 191_210L
        const val SEEK_POSITION_MS = 60_000L
        const val FLAP_EARLY_STEP_MS = 100L
    }
}
