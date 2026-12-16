package com.sza.fastmediasorter.ui.trim.helpers

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import java.io.File

/**
 * Owns preview [ExoPlayer] lifecycle for the Clip Trim screen, looping playback strictly within
 * the user-selected `[startMs, endMs]` bounds and releasing media resources on pause/destroy.
 */
class ClipTrimPreviewPlayerManager(
    private val context: Context,
    private val onPlayheadChanged: (Long) -> Unit,
    private val onPlayingChanged: (Boolean) -> Unit,
) {

    private var player: ExoPlayer? = null
    private var attachedPlayerView: PlayerView? = null
    private var loadedFile: File? = null
    private var startMs: Long = 0L
    private var endMs: Long = 0L
    private val mainHandler = Handler(Looper.getMainLooper())

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            onPlayingChanged(isPlaying)
            if (isPlaying) {
                startPolling()
            } else {
                stopPolling()
            }
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            val current = player ?: return
            val pos = current.currentPosition
            if (endMs > startMs && pos >= endMs) {
                current.seekTo(startMs)
                onPlayheadChanged(startMs)
            } else {
                onPlayheadChanged(pos.coerceIn(startMs, endMs.coerceAtLeast(startMs)))
            }
            if (current.isPlaying) {
                mainHandler.postDelayed(this, PLAYHEAD_POLL_MS)
            }
        }
    }

    fun attach(playerView: PlayerView, file: File, startMs: Long, endMs: Long) {
        this.attachedPlayerView = playerView
        this.startMs = startMs
        this.endMs = endMs
        val exo = ensurePlayer()
        playerView.player = exo
        if (loadedFile?.absolutePath != file.absolutePath) {
            loadedFile = file
            exo.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            exo.prepare()
            exo.seekTo(startMs)
        }
    }

    fun updateRange(startMs: Long, endMs: Long, scrubTargetMs: Long? = null) {
        this.startMs = startMs
        this.endMs = endMs
        val exo = player ?: return
        val target = scrubTargetMs ?: exo.currentPosition.coerceIn(startMs, endMs.coerceAtLeast(startMs))
        exo.seekTo(target)
        onPlayheadChanged(target)
    }

    fun togglePlayback() {
        val exo = player ?: return
        if (exo.isPlaying) {
            exo.pause()
        } else {
            if (exo.currentPosition < startMs || exo.currentPosition >= endMs) {
                exo.seekTo(startMs)
            }
            exo.play()
        }
    }

    fun pause() {
        player?.pause()
        stopPolling()
    }

    fun release() {
        stopPolling()
        attachedPlayerView?.player = null
        attachedPlayerView = null
        player?.let { exo ->
            exo.removeListener(playerListener)
            exo.release()
        }
        player = null
        loadedFile = null
    }

    private fun ensurePlayer(): ExoPlayer {
        val existing = player
        if (existing != null) return existing
        val created = ExoPlayer.Builder(context.applicationContext).build()
        created.addListener(playerListener)
        player = created
        return created
    }

    private fun startPolling() {
        stopPolling()
        mainHandler.post(pollRunnable)
    }

    private fun stopPolling() {
        mainHandler.removeCallbacks(pollRunnable)
    }

    private companion object {
        const val PLAYHEAD_POLL_MS = 50L
    }
}
