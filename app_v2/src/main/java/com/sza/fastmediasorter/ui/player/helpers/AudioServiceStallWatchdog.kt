package com.sza.fastmediasorter.ui.player.helpers

import android.os.Handler
import android.os.SystemClock
import android.widget.Toast
import androidx.media3.common.Player
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.playback.resilience.AudioServicePlaybackState
import com.sza.fastmediasorter.core.playback.resilience.AudioServiceStallDetector
import com.sza.fastmediasorter.core.playback.resilience.AudioServiceStallReason
import com.sza.fastmediasorter.core.playback.resilience.AudioServiceStallRecovery
import com.sza.fastmediasorter.core.playback.resilience.AudioServiceStallVerdict
import timber.log.Timber

/**
 * Handler-backed watchdog connecting [AudioServiceStallDetector] to `AudioPlaybackService`.
 *
 * Recovery is posted via [handler] with a [recoveryPending] guard so `stop()` / `prepare()` never
 * executes re-entrantly inside a `Player.Listener` callback, and all callbacks are cancelled on
 * track change or service teardown to avoid retaining the player.
 */
internal class AudioServiceStallWatchdog(
    private val handler: Handler,
    private val playerProvider: () -> Player?,
    private val onRecover: (AudioServiceStallReason, AudioServiceStallRecovery) -> Unit,
) {
    private val detector = AudioServiceStallDetector()
    private var recoveryPending = false
    private var pendingRecoveryRunnable: Runnable? = null
    private val pollRunnable = Runnable { poll() }

    /** Forward a Media3 playback state change and keep polling while playback is active. */
    fun onPlaybackStateChanged(playbackState: Int) {
        val player = playerProvider() ?: return
        if (recoveryPending) return
        val suppressed = player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
        val verdict = detector.onStateChanged(
            state = mapState(playbackState),
            playWhenReady = player.playWhenReady,
            suppressed = suppressed,
            positionMs = player.currentPosition,
            nowMs = SystemClock.elapsedRealtime(),
        )
        if (verdict is AudioServiceStallVerdict.Stalled) {
            scheduleRecovery(verdict.reason, player.currentPosition)
        } else if (isActive(player, playbackState)) {
            schedulePoll()
        } else {
            handler.removeCallbacks(pollRunnable)
        }
    }

    /** Re-evaluate tracking when `playWhenReady` or suppression changes. */
    fun onPlaybackActivityChanged() {
        val player = playerProvider() ?: return
        onPlaybackStateChanged(player.playbackState)
    }

    /** Handle a seek discontinuity only when triggered by a seek event. */
    fun onPositionDiscontinuity(reason: Int, newPositionMs: Long) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK) {
            onSeek(newPositionMs)
        }
    }

    /** Re-anchor the detector after a seek without refilling the recovery budget. */
    fun onSeek(newPositionMs: Long) {
        detector.onSeek(newPositionMs, SystemClock.elapsedRealtime())
    }

    /** Cancel pending callbacks and reset detector state for a new track or stop. */
    fun onTrackChanged() {
        handler.removeCallbacks(pollRunnable)
        pendingRecoveryRunnable?.let(handler::removeCallbacks)
        pendingRecoveryRunnable = null
        recoveryPending = false
        detector.onTrackChanged()
    }

    /** Release all scheduled Handler callbacks on service teardown. */
    fun release() {
        onTrackChanged()
    }

    private fun schedulePoll() {
        handler.removeCallbacks(pollRunnable)
        handler.postDelayed(pollRunnable, AudioServiceStallDetector.POLL_INTERVAL_MS)
    }

    private fun scheduleRecovery(reason: AudioServiceStallReason, positionMs: Long) {
        recoveryPending = true
        handler.removeCallbacks(pollRunnable)
        val action = detector.onRecoveryTriggered(positionMs)
        val runnable = Runnable {
            pendingRecoveryRunnable = null
            recoveryPending = false
            onRecover(reason, action)
        }
        pendingRecoveryRunnable = runnable
        handler.post(runnable)
    }

    private fun poll() {
        val player = playerProvider() ?: return
        if (recoveryPending) return
        val suppressed = player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
        val verdict = detector.onPoll(
            state = mapState(player.playbackState),
            playWhenReady = player.playWhenReady,
            suppressed = suppressed,
            positionMs = player.currentPosition,
            nowMs = SystemClock.elapsedRealtime(),
        )
        if (verdict is AudioServiceStallVerdict.Stalled) {
            scheduleRecovery(verdict.reason, player.currentPosition)
        } else if (isActive(player, player.playbackState)) {
            schedulePoll()
        }
    }

    private fun isActive(player: Player, playbackState: Int): Boolean =
        player.playWhenReady &&
            player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
            playbackState != Player.STATE_IDLE &&
            playbackState != Player.STATE_ENDED

    private fun mapState(playbackState: Int): AudioServicePlaybackState = when (playbackState) {
        Player.STATE_BUFFERING -> AudioServicePlaybackState.BUFFERING
        Player.STATE_READY -> AudioServicePlaybackState.READY
        Player.STATE_ENDED -> AudioServicePlaybackState.ENDED
        else -> AudioServicePlaybackState.IDLE
    }

    companion object {
        /** Apply a watchdog recovery decision without bloating `AudioPlaybackService`. */
        @Suppress("LongParameterList")
        fun applyRecovery(
            context: android.content.Context,
            player: Player,
            reason: AudioServiceStallReason,
            action: AudioServiceStallRecovery,
            consecutiveSkipCount: Int,
            displayName: String,
            onSkipCountIncremented: () -> Unit,
            onShowSkipMessage: (String) -> Unit,
            onFatalStop: () -> Unit,
        ) {
            if (action == AudioServiceStallRecovery.REPREPARE) {
                Timber.w("AudioPlaybackService: stall detected (%s) - attempting re-prepare", reason.diagnostic)
                val resumePos = player.currentPosition
                val wasLive = player.isCurrentMediaItemLive || !player.isCurrentMediaItemSeekable
                player.stop()
                player.prepare()
                if (!wasLive && resumePos > 0L) player.seekTo(resumePos)
                player.playWhenReady = true
            } else if (player.mediaItemCount > 1 &&
                player.hasNextMediaItem() &&
                consecutiveSkipCount < player.mediaItemCount
            ) {
                Timber.w("AudioPlaybackService: stall unrecovered (%s) - skipping to next track", reason.diagnostic)
                onSkipCountIncremented()
                onShowSkipMessage(displayName)
                player.seekToNextMediaItem()
                player.prepare()
                player.playWhenReady = true
            } else {
                Timber.e("AudioPlaybackService: stall unrecovered (%s) - stopping service", reason.diagnostic)
                val wholeQueueFailed = player.mediaItemCount > 1 && consecutiveSkipCount >= player.mediaItemCount
                val toastRes = if (wholeQueueFailed) {
                    R.string.s0413_audio_queue_unplayable
                } else {
                    R.string.error_playback_failed
                }
                Toast.makeText(context, context.getString(toastRes), Toast.LENGTH_SHORT).show()
                onFatalStop()
            }
        }
    }
}
