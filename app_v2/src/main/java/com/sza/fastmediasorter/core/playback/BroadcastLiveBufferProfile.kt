package com.sza.fastmediasorter.core.playback

import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl

/**
 * Live-broadcast buffer and live-edge thresholds derived from the resolved endpoint's `targetLatencyMs`
 * (`LIVE-BROADCAST` 1.7 items L and V).
 *
 * Ordinary internet streams use `BandwidthAdaptiveLoadControl` (2.5 s start, 8 s post-rebuffer, 30-60 s ceiling)
 * and a 10 s `LiveConfiguration`. A live broadcast over LAN or an exchange relay fills its buffer at 1x, so a
 * 2.5 s startup cushion alone pushes a 2.0 s relayed broadcast to 2.2-2.5 s end-to-end latency. This profile
 * bounds the startup cushion below `targetLatencyMs` so upstream pipeline, network, and player buffer stay within
 * the endpoint's budget while keeping enough jitter headroom for mobile data.
 */
data class BroadcastLiveBufferProfile(
    val effectiveTargetMs: Long,
    val bufferForPlaybackMs: Int,
    val bufferForPlaybackAfterRebufferMs: Int,
    val minBufferMs: Int,
    val maxBufferMs: Int,
    val catchUpEnterBufferMs: Long,
    val catchUpExitBufferMs: Long,
) {
    /** Builds a Media3 [DefaultLoadControl] honoring this profile's bounded start, rebuffer, and steady limits. */
    @UnstableApi
    fun createLoadControl(): DefaultLoadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            minBufferMs,
            maxBufferMs,
            bufferForPlaybackMs,
            bufferForPlaybackAfterRebufferMs,
        )
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()

    /**
     * Builds a [MediaItem.LiveConfiguration] aligned to [effectiveTargetMs] for live-window formats (HLS/DASH).
     * Plain progressive transport streams ignore `LiveConfiguration` and rely on [createLoadControl] plus
     * [BroadcastLiveEdgeCatchUpController].
     */
    fun createLiveConfiguration(): MediaItem.LiveConfiguration = MediaItem.LiveConfiguration.Builder()
        .setTargetOffsetMs(effectiveTargetMs)
        .setMinOffsetMs(bufferForPlaybackMs.toLong())
        .setMaxOffsetMs(maxBufferMs.toLong())
        .setMinPlaybackSpeed(NORMAL_PLAYBACK_SPEED)
        .setMaxPlaybackSpeed(NORMAL_PLAYBACK_SPEED)
        .build()

    companion object {
        const val MIN_TARGET_LATENCY_MS = 200L
        const val MAX_TARGET_LATENCY_MS = 2_000L
        const val MIN_BUFFER_FOR_PLAYBACK_MS = 200
        const val MAX_BUFFER_FOR_PLAYBACK_MS = 600
        const val MIN_BUFFER_AFTER_REBUFFER_MS = 400
        const val MAX_BUFFER_AFTER_REBUFFER_MS = 1_000
        const val MIN_STEADY_BUFFER_MS = 1_000
        const val MIN_MAX_BUFFER_MS = 2_000
        const val NORMAL_PLAYBACK_SPEED = 1.0f

        private const val START_BUFFER_NUMERATOR = 3L
        private const val START_BUFFER_DENOMINATOR = 10L
        private const val REBUFFER_DIVISOR = 2L
        private const val MAX_BUFFER_MULTIPLIER = 2L
        private const val CATCH_UP_HEADROOM_MS = 350L
        private const val CATCH_UP_ENTER_DIVISOR = 2L

        /**
         * Maps an endpoint's [targetLatencyMs] into a validated profile whose durations satisfy every
         * `DefaultLoadControl` invariant (`minBufferMs >= max(start, rebuffer)` and `maxBufferMs >= minBufferMs`).
         */
        fun forTargetLatencyMs(targetLatencyMs: Long): BroadcastLiveBufferProfile {
            val effectiveTargetMs = targetLatencyMs.coerceIn(MIN_TARGET_LATENCY_MS, MAX_TARGET_LATENCY_MS)
            val startMs = ((effectiveTargetMs * START_BUFFER_NUMERATOR) / START_BUFFER_DENOMINATOR)
                .toInt()
                .coerceIn(MIN_BUFFER_FOR_PLAYBACK_MS, MAX_BUFFER_FOR_PLAYBACK_MS)
            val rebufferMs = (effectiveTargetMs / REBUFFER_DIVISOR)
                .toInt()
                .coerceIn(MIN_BUFFER_AFTER_REBUFFER_MS, MAX_BUFFER_AFTER_REBUFFER_MS)
                .coerceAtLeast(startMs)
            val minBufferMs = maxOf(MIN_STEADY_BUFFER_MS, rebufferMs, effectiveTargetMs.toInt())
            val maxBufferMs = maxOf(
                minBufferMs,
                (effectiveTargetMs * MAX_BUFFER_MULTIPLIER).toInt().coerceAtLeast(MIN_MAX_BUFFER_MS),
            )
            val catchUpExitMs = startMs.toLong()
            val catchUpEnterMs = maxOf(
                catchUpExitMs + CATCH_UP_HEADROOM_MS,
                effectiveTargetMs / CATCH_UP_ENTER_DIVISOR,
            )
            return BroadcastLiveBufferProfile(
                effectiveTargetMs = effectiveTargetMs,
                bufferForPlaybackMs = startMs,
                bufferForPlaybackAfterRebufferMs = rebufferMs,
                minBufferMs = minBufferMs,
                maxBufferMs = maxBufferMs,
                catchUpEnterBufferMs = catchUpEnterMs,
                catchUpExitBufferMs = catchUpExitMs,
            )
        }
    }
}
