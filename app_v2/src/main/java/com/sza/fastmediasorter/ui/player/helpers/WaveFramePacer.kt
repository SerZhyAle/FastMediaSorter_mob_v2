package com.sza.fastmediasorter.ui.player.helpers

/**
 * Decides which animator updates of the wave backdrop draw a frame. A device that cannot draw the
 * full-screen buffer at the display rate gets no idle time from an animator that draws on every update,
 * and a cold start can then miss the input focus deadline. Skipping updates does not change the picture,
 * which advances by elapsed time (ANIMATED-BACKDROP rule 2).
 *
 * The cost of a drawn frame is the time until the next update, so it covers the render thread too: the
 * main thread cannot deliver that update while the pipeline still blocks it.
 */
internal class WaveFramePacer {

    private var drawnAtNanos = 0L
    private var costPending = false
    private var slowScore = 0
    private var holdNanos = 0L

    /** Forgets the measurement in progress, so time spent paused is never read as a frame cost. */
    fun reset() {
        costPending = false
        slowScore = 0
        holdNanos = 0L
    }

    fun shouldDraw(nowNanos: Long): Boolean {
        if (costPending) {
            costPending = false
            record(nowNanos - drawnAtNanos)
        }
        val draw = holdNanos == 0L || nowNanos - drawnAtNanos >= holdNanos
        if (draw) {
            drawnAtNanos = nowNanos
            costPending = true
        }
        return draw
    }

    // A fast frame lowers the score by one instead of clearing it: the first frame after a hold meets an
    // idle render thread and measures fast even on a device whose render thread is the bottleneck.
    private fun record(costNanos: Long) {
        val slow = costNanos > SLOW_FRAME_NANOS
        slowScore = (if (slow) slowScore + 1 else slowScore - 1).coerceIn(0, SLOW_SCORE_TO_HOLD)
        holdNanos = if (slow && slowScore == SLOW_SCORE_TO_HOLD) {
            (costNanos * HOLD_PER_COST).coerceAtMost(MAX_HOLD_NANOS)
        } else {
            0L
        }
    }

    private companion object {
        /** Three frames of a 60 Hz display; a steady 30 fps stays below it. */
        const val SLOW_FRAME_NANOS = 50_000_000L

        /** One hitch on a healthy device must not stall the backdrop. */
        const val SLOW_SCORE_TO_HOLD = 3
        const val HOLD_PER_COST = 4L
        const val MAX_HOLD_NANOS = 1_000_000_000L
    }
}
