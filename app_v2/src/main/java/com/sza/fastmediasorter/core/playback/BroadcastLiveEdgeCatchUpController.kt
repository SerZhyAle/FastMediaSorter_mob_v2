package com.sza.fastmediasorter.core.playback

/**
 * Bounded playback-speed catch-up state machine for live broadcasts played as unseekable progressive streams.
 *
 * Media3's `ProgressiveMediaPeriod.seekToUs` resets to position 0 when `SeekMap.isSeekable` is false (infinite
 * HTTP MPEG-TS), so a live broadcast cannot drop an initial relay keyframe-ring burst or a mid-session network
 * burst by seeking forward. Instead, this controller briefly raises playback speed ([CATCH_UP_PLAYBACK_SPEED])
 * whenever buffered depth exceeds [BroadcastLiveBufferProfile.catchUpEnterBufferMs] and restores `1.0f` once
 * depth reaches [BroadcastLiveBufferProfile.catchUpExitBufferMs] or the safety cap expires.
 */
class BroadcastLiveEdgeCatchUpController(
    val profile: BroadcastLiveBufferProfile,
) {
    sealed interface CatchUpDecision {
        data object NoChange : CatchUpDecision
        data class Engage(val speed: Float) : CatchUpDecision
        data object Continue : CatchUpDecision
        data object SetNormal : CatchUpDecision
    }

    private var hasReachedReady = false
    private var catchingUp = false
    private var startedAtMs = NO_TIME
    private var cooldownUntilMs = NO_TIME

    val isCatchingUp: Boolean get() = catchingUp

    /** Marks that the session has reached READY at least once, so subsequent BUFFERING counts as a rebuffer. */
    fun onReady() {
        hasReachedReady = true
    }

    /**
     * Disengages catch-up on buffering and arms a cooldown when buffering happens after initial playback,
     * preventing aggressive drain loops on a struggling mobile link.
     */
    fun onBuffering(nowMs: Long): CatchUpDecision {
        if (hasReachedReady) {
            cooldownUntilMs = nowMs + POST_REBUFFER_COOLDOWN_MS
        }
        return disengage()
    }

    /** Disengages catch-up immediately when playback pauses, idles, or ends. */
    fun onNotPlaying(): CatchUpDecision = disengage()

    /** Evaluates current [bufferedDurationMs] and returns the speed transition to apply, if any. */
    fun evaluate(bufferedDurationMs: Long, isPlaying: Boolean, nowMs: Long): CatchUpDecision = when {
        !isPlaying -> disengage()
        catchingUp -> evaluateActive(bufferedDurationMs, nowMs)
        else -> evaluateIdle(bufferedDurationMs, nowMs)
    }

    private fun evaluateActive(bufferedDurationMs: Long, nowMs: Long): CatchUpDecision {
        val elapsedMs = nowMs - startedAtMs
        val capReached = startedAtMs != NO_TIME && elapsedMs >= MAX_CATCH_UP_DURATION_MS
        return if (bufferedDurationMs <= profile.catchUpExitBufferMs || capReached) {
            if (capReached) {
                cooldownUntilMs = nowMs + POST_CAP_COOLDOWN_MS
            }
            disengage()
        } else {
            CatchUpDecision.Continue
        }
    }

    private fun evaluateIdle(bufferedDurationMs: Long, nowMs: Long): CatchUpDecision {
        val inCooldown = cooldownUntilMs != NO_TIME && nowMs < cooldownUntilMs
        val enterThresholdMs = if (inCooldown) profile.effectiveTargetMs else profile.catchUpEnterBufferMs
        return if (bufferedDurationMs > enterThresholdMs) {
            catchingUp = true
            startedAtMs = nowMs
            CatchUpDecision.Engage(CATCH_UP_PLAYBACK_SPEED)
        } else {
            CatchUpDecision.NoChange
        }
    }

    private fun disengage(): CatchUpDecision = if (catchingUp) {
        catchingUp = false
        startedAtMs = NO_TIME
        CatchUpDecision.SetNormal
    } else {
        CatchUpDecision.NoChange
    }

    companion object {
        const val CATCH_UP_PLAYBACK_SPEED = 1.20f
        const val NORMAL_PLAYBACK_SPEED = 1.0f
        const val POLL_INTERVAL_MS = 250L
        const val MAX_CATCH_UP_DURATION_MS = 15_000L
        const val POST_REBUFFER_COOLDOWN_MS = 10_000L
        const val POST_CAP_COOLDOWN_MS = 10_000L
        private const val NO_TIME = Long.MIN_VALUE
    }
}
