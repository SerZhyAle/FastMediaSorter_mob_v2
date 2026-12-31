package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import android.widget.Toast
import androidx.media3.common.Player
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.repository.PlaybackPositionRepository
import com.sza.fastmediasorter.ui.player.AudioPlaybackService
import kotlinx.coroutines.CoroutineScope
import timber.log.Timber

/** Matches VideoPlayerManager.POSITION_SAVE_INTERVAL_MS (15 s). */
private const val POSITION_SAVE_INTERVAL_MS = 15_000L

/** Suppress repeat skip toasts within this window so a run of bad files does not spam (S0413). */
private const val SKIP_TOAST_DEBOUNCE_MS = 3_000L

/** Owns the periodic position-save loop for streamed audio playback in `AudioPlaybackService`. */
internal class AudioPlaybackPositionCoordinator(
    private val scope: CoroutineScope,
    private val repository: PlaybackPositionRepository,
) {
    private var positionSaveLoop: PositionSaveLoop? = null

    fun start(player: Player, getPath: () -> String?) {
        // S1291 (mirrors the S0854 fix in PlaybackPositionHelper): STATE_READY is re-entered on every
        // seek and rebuffer, so overwriting the field without stopping the previous loop leaves its
        // Handler runnable self-reposting forever, retaining the released player.
        positionSaveLoop?.stop()
        val loop = PositionSaveLoop(
            intervalMs = POSITION_SAVE_INTERVAL_MS,
            getPath = getPath,
            getPositionMs = { player.currentPosition },
            getDurationMs = { player.duration },
            scope = scope,
            onSave = { path, pos, dur -> repository.savePosition(path, pos, dur) },
        )
        positionSaveLoop = loop
        loop.start()
        Timber.d("AudioPlaybackService: position auto-save started for path=${getPath().orEmpty()}")
    }

    fun stop() {
        positionSaveLoop?.stop()
        positionSaveLoop = null
        Timber.d("AudioPlaybackService: position auto-save stopped")
    }

    fun saveNow() {
        positionSaveLoop?.saveNow()
    }
}

/** Formats track display names and debounces skip toasts when unplayable items are bypassed. */
internal class AudioPlaybackSkipToastHelper(
    private val context: Context,
    private val handler: Handler,
) {
    private var lastSkipToastElapsedMs = 0L

    fun currentItemDisplayName(player: Player): String {
        val item = player.currentMediaItem
        val title = player.mediaMetadata.title?.toString()
            ?: item?.mediaMetadata?.title?.toString()
        if (!title.isNullOrBlank()) return title
        val uri = item?.localConfiguration?.uri?.toString().orEmpty()
        return uri.substringAfterLast('/').substringBeforeLast('.')
    }

    fun showSkipMessage(fileName: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastSkipToastElapsedMs < SKIP_TOAST_DEBOUNCE_MS) return
        lastSkipToastElapsedMs = now
        handler.post {
            Toast.makeText(
                context,
                context.getString(R.string.s0413_audio_track_skipped, fileName),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }
}

/** Dispatches command IDs and widget commands against the active audio service player. */
internal object AudioPlaybackCommandDispatcher {
    fun dispatch(player: Player?, commandId: String, onAfterDispatch: () -> Unit) {
        val p = player ?: return
        when (commandId) {
            "playback.pause_play" -> if (p.isPlaying) p.pause() else p.play()
            "playback.play" -> p.play()
            "playback.pause" -> p.pause()
            "playback.stop" -> {
                p.pause()
                p.seekTo(0)
            }
            "navigation.next_file" -> p.seekToNext()
            "navigation.previous_file" -> p.seekToPrevious()
            else -> Timber.d("AudioPlaybackService: dispatchCommand ignored commandId=%s", commandId)
        }
        onAfterDispatch()
    }

    fun handleWidgetCommand(player: Player?, command: String?, onAfterDispatch: () -> Unit) {
        when (command) {
            AudioPlaybackService.WIDGET_COMMAND_PLAY_PAUSE -> dispatch(player, "playback.pause_play", onAfterDispatch)
            AudioPlaybackService.WIDGET_COMMAND_NEXT -> dispatch(player, "navigation.next_file", onAfterDispatch)
            AudioPlaybackService.WIDGET_COMMAND_PREVIOUS ->
                dispatch(player, "navigation.previous_file", onAfterDispatch)
            AudioPlaybackService.WIDGET_COMMAND_FAVORITE_REFRESH -> onAfterDispatch()
            else -> Timber.d("AudioPlaybackService: widget command ignored command=%s", command)
        }
    }
}
