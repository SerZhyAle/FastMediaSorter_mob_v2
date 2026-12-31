package com.sza.fastmediasorter.core.playback.resilience

import kotlin.math.abs

/**
 * Playback states observed by [AudioServiceStallDetector] without depending on Media3 constants.
 */
internal enum class AudioServicePlaybackState {
    IDLE,
    BUFFERING,
    READY,
    ENDED,
}

/**
 * Why [AudioServiceStallDetector] declared the active playback stalled.
 */
internal enum class AudioServiceStallReason(val diagnostic: String) {
    STATE_FLAPPING("ready/buffering state flapping"),
    POSITION_FROZEN("position frozen while ready"),
}

/**
 * Result of feeding one state change or poll sample into [AudioServiceStallDetector].
 */
internal sealed interface AudioServiceStallVerdict {
    object Healthy : AudioServiceStallVerdict
    data class Stalled(val reason: AudioServiceStallReason) : AudioServiceStallVerdict
}

/**
 * Bounded recovery action returned by [AudioServiceStallDetector.onRecoveryTriggered].
 */
internal enum class AudioServiceStallRecovery {
    REPREPARE,
    GIVE_UP,
}

/**
 * Pure detector for audio-service stalls that evade Media3's built-in stuck timer (FMSAND-5790).
 *
 * When Media3 flaps `READY <-> BUFFERING` every few milliseconds, every entry into `READY` resets
 * `ExoPlayerImplInternal.playbackMaybeBecameStuckAtMs`, so `StuckPlayerException` never fires.
 * This detector flags both rapid `READY <-> BUFFERING` flapping without position progress and a
 * steady `READY` state whose playback position stops advancing while `playWhenReady` is active.
 */
internal class AudioServiceStallDetector(
    private val flapTransitionThreshold: Int = FLAP_TRANSITION_THRESHOLD,
    private val flapWindowMinMs: Long = FLAP_WINDOW_MIN_MS,
    private val frozenReadyMs: Long = FROZEN_READY_MS,
    private val minPositionProgressMs: Long = MIN_POSITION_PROGRESS_MS,
    private val maxReprepareAttempts: Int = MAX_REPREPARE_ATTEMPTS,
    private val recoveryResetProgressMs: Long = RECOVERY_RESET_PROGRESS_MS,
) {
    private var lastState = AudioServicePlaybackState.IDLE
    private var anchorPositionMs = UNSET_MS
    private var anchorAtMs = UNSET_MS
    private var readyFrozenSinceMs = UNSET_MS
    private var flapTransitions = 0
    private var reprepareAttempts = 0
    private var postRecoveryBaselineMs = UNSET_MS

    /** Clear all tracking and refill the recovery budget for a new media item. */
    fun onTrackChanged() {
        clearActiveTracking()
        lastState = AudioServicePlaybackState.IDLE
        reprepareAttempts = 0
        postRecoveryBaselineMs = UNSET_MS
    }

    /** Re-anchor progress tracking after a user or programmatic seek without refilling retries. */
    fun onSeek(positionMs: Long, nowMs: Long) {
        anchorPositionMs = positionMs
        anchorAtMs = nowMs
        readyFrozenSinceMs = UNSET_MS
        flapTransitions = 0
    }

    /** Record a playback state transition and report whether flapping has crossed the stall limit. */
    fun onStateChanged(
        state: AudioServicePlaybackState,
        playWhenReady: Boolean,
        suppressed: Boolean,
        positionMs: Long,
        nowMs: Long,
    ): AudioServiceStallVerdict {
        if (!isActive(state, playWhenReady, suppressed)) {
            clearActiveTracking()
            lastState = state
            return AudioServiceStallVerdict.Healthy
        }
        val progressed = updateAnchor(positionMs, nowMs)
        if (!progressed && isFlapPair(lastState, state)) {
            flapTransitions++
        }
        updateReadyFrozenStart(state, progressed, nowMs)
        lastState = state
        return if (isFlappingStall(nowMs)) {
            AudioServiceStallVerdict.Stalled(AudioServiceStallReason.STATE_FLAPPING)
        } else {
            AudioServiceStallVerdict.Healthy
        }
    }

    /** Evaluate a periodic poll while active playback is expected to advance. */
    fun onPoll(
        state: AudioServicePlaybackState,
        playWhenReady: Boolean,
        suppressed: Boolean,
        positionMs: Long,
        nowMs: Long,
    ): AudioServiceStallVerdict {
        if (!isActive(state, playWhenReady, suppressed)) {
            clearActiveTracking()
            lastState = state
            return AudioServiceStallVerdict.Healthy
        }
        val progressed = updateAnchor(positionMs, nowMs)
        updateReadyFrozenStart(state, progressed, nowMs)
        lastState = state
        return when {
            progressed -> AudioServiceStallVerdict.Healthy
            isFlappingStall(nowMs) -> AudioServiceStallVerdict.Stalled(AudioServiceStallReason.STATE_FLAPPING)
            isFrozenReadyStall(state, nowMs) ->
                AudioServiceStallVerdict.Stalled(AudioServiceStallReason.POSITION_FROZEN)
            else -> AudioServiceStallVerdict.Healthy
        }
    }

    /** Spend one bounded recovery attempt or declare the stall unrecoverable for this track. */
    fun onRecoveryTriggered(positionMs: Long): AudioServiceStallRecovery {
        clearActiveTracking()
        lastState = AudioServicePlaybackState.IDLE
        return if (reprepareAttempts < maxReprepareAttempts) {
            reprepareAttempts++
            postRecoveryBaselineMs = positionMs
            AudioServiceStallRecovery.REPREPARE
        } else {
            AudioServiceStallRecovery.GIVE_UP
        }
    }

    private fun isActive(
        state: AudioServicePlaybackState,
        playWhenReady: Boolean,
        suppressed: Boolean,
    ): Boolean = playWhenReady &&
        !suppressed &&
        state != AudioServicePlaybackState.IDLE &&
        state != AudioServicePlaybackState.ENDED

    private fun isFlapPair(
        previous: AudioServicePlaybackState,
        current: AudioServicePlaybackState,
    ): Boolean =
        (previous == AudioServicePlaybackState.READY && current == AudioServicePlaybackState.BUFFERING) ||
            (previous == AudioServicePlaybackState.BUFFERING && current == AudioServicePlaybackState.READY)

    private fun updateAnchor(positionMs: Long, nowMs: Long): Boolean {
        if (anchorPositionMs == UNSET_MS || anchorAtMs == UNSET_MS) {
            anchorPositionMs = positionMs
            anchorAtMs = nowMs
            return false
        }
        val progressed = abs(positionMs - anchorPositionMs) >= minPositionProgressMs
        if (progressed) {
            anchorPositionMs = positionMs
            anchorAtMs = nowMs
            flapTransitions = 0
            if (postRecoveryBaselineMs != UNSET_MS &&
                abs(positionMs - postRecoveryBaselineMs) >= recoveryResetProgressMs
            ) {
                reprepareAttempts = 0
                postRecoveryBaselineMs = UNSET_MS
            }
        }
        return progressed
    }

    private fun updateReadyFrozenStart(
        state: AudioServicePlaybackState,
        progressed: Boolean,
        nowMs: Long,
    ) {
        when (state) {
            AudioServicePlaybackState.READY -> {
                if (readyFrozenSinceMs == UNSET_MS || progressed) {
                    readyFrozenSinceMs = nowMs
                }
            }
            AudioServicePlaybackState.BUFFERING,
            AudioServicePlaybackState.IDLE,
            AudioServicePlaybackState.ENDED,
            -> readyFrozenSinceMs = UNSET_MS
        }
    }

    private fun isFlappingStall(nowMs: Long): Boolean =
        flapTransitions >= flapTransitionThreshold &&
            anchorAtMs != UNSET_MS &&
            nowMs - anchorAtMs >= flapWindowMinMs

    private fun isFrozenReadyStall(state: AudioServicePlaybackState, nowMs: Long): Boolean =
        state == AudioServicePlaybackState.READY &&
            readyFrozenSinceMs != UNSET_MS &&
            nowMs - readyFrozenSinceMs >= frozenReadyMs

    private fun clearActiveTracking() {
        anchorPositionMs = UNSET_MS
        anchorAtMs = UNSET_MS
        readyFrozenSinceMs = UNSET_MS
        flapTransitions = 0
    }

    companion object {
        const val POLL_INTERVAL_MS = 2_000L
        const val FLAP_TRANSITION_THRESHOLD = 6
        const val FLAP_WINDOW_MIN_MS = 4_000L
        const val FROZEN_READY_MS = 10_000L
        const val MIN_POSITION_PROGRESS_MS = 250L
        const val MAX_REPREPARE_ATTEMPTS = 1
        const val RECOVERY_RESET_PROGRESS_MS = 5_000L
        private const val UNSET_MS = Long.MIN_VALUE
    }
}
