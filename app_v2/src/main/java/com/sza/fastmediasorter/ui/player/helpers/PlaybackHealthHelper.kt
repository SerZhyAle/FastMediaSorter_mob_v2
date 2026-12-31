package com.sza.fastmediasorter.ui.player.helpers

import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.media3.common.Player
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.player.VideoPlayerManager
import timber.log.Timber
import java.io.IOException

/**
 * Playback-health monitor and MediaPlayer fallback.
 *
 * Extension functions on [VideoPlayerManager] - extracted to a separate file to reduce
 * per-file CFG complexity for the Kotlin compiler (avoids GC overhead during parallel
 * flavor compilation of the original 1 700-line VideoPlayerManager.kt).
 *
 * The health check detects "white noise" / stuck-playback scenarios for audio files
 * (FLAC, AC3, EAC3, WavPack) where ExoPlayer reports STATE_READY but position never advances.
 * After two consecutive stuck polls it falls back to Android's MediaPlayer.
 */

// ═══════════════════════════════════════════════════════════════════════════
// Health monitoring lifecycle
// ═══════════════════════════════════════════════════════════════════════════

/**
 * Start monitoring position progress after STATE_READY.
 * Only active for audio formats known to exhibit white-noise playback issues.
 */
internal fun VideoPlayerManager.startPlaybackHealthCheck() {
    cancelPlaybackHealthCheck()

    // Only relevant for audio files prone to silent-decode failures
    val isAudioFile = currentFilePath?.let { path ->
        path.endsWith(".flac", ignoreCase = true) ||
            path.endsWith(".ac3", ignoreCase = true) ||
            path.endsWith(".eac3", ignoreCase = true) ||
            path.endsWith(".wv", ignoreCase = true)
    } ?: false

    if (!isAudioFile || isUsingMediaPlayer) return

    lastCheckedPosition = exoPlayer?.currentPosition ?: 0L

    playbackHealthCheckRunnable = Runnable { checkPlaybackHealth() }
    retryHandler.postDelayed(playbackHealthCheckRunnable!!, VideoPlayerManager.PLAYBACK_HEALTH_CHECK_DELAY_MS)
    Timber.d("VideoPlayerManager: Started playback health monitoring for audio file")
}

/** Check whether position is actually advancing; trigger MediaPlayer fallback if stuck. */
internal fun VideoPlayerManager.checkPlaybackHealth() {
    val player = exoPlayer ?: return

    if (!player.isPlaying || player.playbackState != Player.STATE_READY) {
        Timber.d("VideoPlayerManager: Health check skipped - player not playing or not ready")
        return
    }

    val currentPosition = player.currentPosition
    val positionDelta = currentPosition - lastCheckedPosition

    Timber.d("VideoPlayerManager: Health check - position delta: ${positionDelta}ms " +
        "(from ${lastCheckedPosition}ms to ${currentPosition}ms)")

    // < 500 ms progress in PLAYBACK_HEALTH_CHECK_DELAY_MS window = stuck
    if (positionDelta < 500) {
        playbackStuckCount++
        Timber.w("VideoPlayerManager: Playback appears stuck! Stuck count: " +
            "$playbackStuckCount/${VideoPlayerManager.MAX_PLAYBACK_STUCK_COUNT}")

        if (playbackStuckCount >= VideoPlayerManager.MAX_PLAYBACK_STUCK_COUNT && currentFilePath != null) {
            Timber.w("VideoPlayerManager: Playback confirmed stuck (white noise), falling back to MediaPlayer")
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(
                    context,
                    context.getString(R.string.player_health_switching_to_fallback),
                    Toast.LENGTH_SHORT
                ).show()
                playWithMediaPlayer(currentFilePath!!)
            }
            return
        }

        // Schedule another poll
        lastCheckedPosition = currentPosition
        retryHandler.postDelayed(playbackHealthCheckRunnable!!, VideoPlayerManager.PLAYBACK_HEALTH_CHECK_DELAY_MS)
    } else {
        // Playback is healthy - stop polling
        playbackStuckCount = 0
        Timber.d("VideoPlayerManager: Playback is healthy")
        cancelPlaybackHealthCheck()
    }
}

/** Cancel the health-monitoring runnable and reset stuck counter. */
internal fun VideoPlayerManager.cancelPlaybackHealthCheck() {
    playbackHealthCheckRunnable?.let {
        retryHandler.removeCallbacks(it)
        playbackHealthCheckRunnable = null
        playbackStuckCount = 0
        Timber.d("VideoPlayerManager: Cancelled playback health monitoring")
    }
}

// ═══════════════════════════════════════════════════════════════════════════
// MediaPlayer fallback
// ═══════════════════════════════════════════════════════════════════════════

/**
 * Fall back to Android [MediaPlayer] when ExoPlayer cannot decode the format.
 * Only used for LOCAL files - MediaPlayer cannot handle smb://, sftp://, ftp://, cloud://.
 */
internal fun VideoPlayerManager.playWithMediaPlayer(path: String) {
    var candidate: MediaPlayer? = null
    try {
        cancelPlaybackHealthCheck()
        // S0864: releaseMediaPlayer() also resets isUsingMediaPlayer - call it BEFORE the flag is
        // set, so the flag survives to route pause/play/lifecycle calls to the fallback player.
        releaseMediaPlayer()
        // S0864: checkPlaybackHealth only fires while ExoPlayer is actively playing - stop and
        // release it before MediaPlayer starts, or both decoders play the file at once. Keep the
        // rest of the session (currentFilePath, position-save, resourceKey) intact since playback
        // continues on the same file via the fallback engine.
        exoPlayer?.let { player ->
            player.removeListener(playerListener)
            player.stop()
            player.release()
        }
        exoPlayer = null
        currentPlayerView?.player = null

        val player = MediaPlayer()
        candidate = player
        // SAF content:// URIs cannot be opened by MediaPlayerService via the String overload.
        if (path.startsWith("content://", ignoreCase = true)) {
            player.setDataSource(context, Uri.parse(path))
        } else {
            player.setDataSource(path)
        }
        player.setOnPreparedListener {
            playerCallback.onPlaybackReady()
            playerCallback.onBuffering(false)
            it.start()
        }
        player.setOnCompletionListener {
            playerCallback.onPlaybackEnded()
        }
        player.setOnErrorListener { _, what, extra ->
            Timber.w("MediaPlayer error: what=$what, extra=$extra, file=$path")
            releaseMediaPlayer()
            playerCallback.onBuffering(false)
            playerCallback.onUnplayableMediaError(
                reason = VideoPlaybackErrorReason.fromMediaPlayerExtra(extra),
                filePath = path,
                isLocalFile = true,
                technicalDetails = VideoPlaybackErrorReason.formatMediaPlayerDetails(path, what, extra),
            )
            true
        }
        player.prepareAsync()
        mediaPlayer = player
        candidate = null
        // S0864: set after the MediaPlayer exists and the ExoPlayer is torn down, so no window
        // exists where the flag is true but no fallback player is actually reachable.
        isUsingMediaPlayer = true

        playerCallback.onBuffering(true)
        Timber.i("VideoPlayerManager: Using MediaPlayer fallback for: $path")
    } catch (e: IOException) {
        handleMediaPlayerStartFailure(candidate, path, e)
    } catch (e: IllegalArgumentException) {
        handleMediaPlayerStartFailure(candidate, path, e)
    } catch (e: IllegalStateException) {
        handleMediaPlayerStartFailure(candidate, path, e)
    } catch (e: SecurityException) {
        handleMediaPlayerStartFailure(candidate, path, e)
    }
}

private fun VideoPlayerManager.handleMediaPlayerStartFailure(
    candidate: MediaPlayer?,
    path: String,
    error: Exception,
) {
    Timber.w(error, "VideoPlayerManager: MediaPlayer fallback failed for $path")
    try {
        candidate?.release()
    } catch (releaseError: IllegalStateException) {
        Timber.w(releaseError, "VideoPlayerManager: error releasing failed MediaPlayer candidate")
    }
    releaseMediaPlayer()
    playerCallback.onBuffering(false)
    playerCallback.onUnplayableMediaError(
        reason = VideoPlaybackErrorReason.GENERIC,
        filePath = path,
        isLocalFile = true,
        technicalDetails = VideoPlaybackErrorReason.formatThrowableDetails(path, error),
    )
}

/** Release [MediaPlayer] resources and reset [VideoPlayerManager.isUsingMediaPlayer] flag. */
internal fun VideoPlayerManager.releaseMediaPlayer() {
    mediaPlayer?.apply {
        try {
            if (isPlaying) stop()
            release()
        } catch (e: Exception) {
            Timber.e(e, "Error releasing MediaPlayer")
        }
    }
    mediaPlayer = null
    isUsingMediaPlayer = false
}
