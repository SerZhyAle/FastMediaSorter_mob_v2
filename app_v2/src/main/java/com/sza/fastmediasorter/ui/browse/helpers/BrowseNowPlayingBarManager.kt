package com.sza.fastmediasorter.ui.browse.helpers

import android.app.PendingIntent
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.core.view.isVisible
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.playback.BackgroundAudioStopper
import com.sza.fastmediasorter.databinding.ViewMiniNowPlayingBinding
import com.sza.fastmediasorter.ui.player.AudioPlaybackService
import com.sza.fastmediasorter.ui.player.helpers.AudioServiceController
import timber.log.Timber

/**
 * The now-playing bar of Browse: shows the background audio service's track while it plays or is
 * paused, with pause/resume, stop and a tap that opens the player. It talks to the same session as
 * the player (S5311 ADR-2) - no second player - and holds the connection only between onStart and
 * onStop.
 */
class BrowseNowPlayingBarManager(
    private val context: Context,
    private val bar: ViewMiniNowPlayingBinding,
    private val enabled: Boolean,
    private val onShownChanged: () -> Unit,
) : DefaultLifecycleObserver {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var serviceController: AudioServiceController? = null
    private var observedPlayer: Player? = null
    private var started = false

    private val listener = object : Player.Listener {
        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            observedPlayer?.let { render(it) }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            renderPlayPause(isPlaying)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) {
                showBar(false)
            }
        }
    }

    init {
        bar.root.isVisible = false
        bar.miniStop.isVisible = true
        bar.root.contentDescription = context.getString(R.string.now_playing_open_player_desc)
        bar.miniPlayPause.setOnClickListener {
            observedPlayer?.let { player -> if (player.isPlaying) player.pause() else player.play() }
        }
        bar.miniStop.setOnClickListener {
            BackgroundAudioStopper.stopIfRunning(context)
            showBar(false)
        }
        bar.root.setOnClickListener { openPlayer() }
    }

    override fun onStart(owner: LifecycleOwner) {
        started = true
        if (!enabled || !AudioPlaybackService.isRunning) {
            showBar(false)
            return
        }
        val controller = AudioServiceController(context)
        serviceController = controller
        controller.connectForStatus { player ->
            // The callback may arrive on a binder thread; the bar is touched only on the main thread.
            mainHandler.post { onConnected(controller, player) }
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        started = false
        detach()
    }

    private fun onConnected(controller: AudioServiceController, player: Player?) {
        if (!started || serviceController !== controller || player == null) {
            if (serviceController === controller) detach()
            return
        }
        observedPlayer = player
        player.addListener(listener)
        render(player)
    }

    private fun render(player: Player) {
        val active = player.playbackState != Player.STATE_IDLE && player.playbackState != Player.STATE_ENDED
        showBar(active)
        if (!active) return
        val metadata = player.mediaMetadata
        val title = (metadata.title ?: metadata.displayTitle)?.toString()?.takeIf { it.isNotBlank() }
        val artist = metadata.artist?.toString()?.takeIf { it.isNotBlank() }
        bar.miniTitle.text = listOfNotNull(artist, title).joinToString(" - ")
        bar.miniArtwork.setImageResource(R.drawable.ic_audio)
        renderPlayPause(player.isPlaying)
    }

    private fun showBar(shown: Boolean) {
        if (bar.root.isVisible == shown) return
        bar.root.isVisible = shown
        onShownChanged()
    }

    private fun renderPlayPause(isPlaying: Boolean) {
        bar.miniPlayPause.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        bar.miniPlayPause.contentDescription = context.getString(
            if (isPlaying) R.string.now_playing_pause_desc else R.string.now_playing_play_desc,
        )
    }

    private fun openPlayer() {
        val sessionActivity = (observedPlayer as? MediaController)?.sessionActivity ?: return
        try {
            sessionActivity.send()
        } catch (e: PendingIntent.CanceledException) {
            Timber.w(e, "BrowseNowPlayingBarManager: the player session activity is gone")
        }
    }

    private fun detach() {
        observedPlayer?.removeListener(listener)
        observedPlayer = null
        serviceController?.release()
        serviceController = null
    }
}
