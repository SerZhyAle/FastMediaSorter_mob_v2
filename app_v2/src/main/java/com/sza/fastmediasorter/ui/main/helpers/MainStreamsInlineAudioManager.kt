package com.sza.fastmediasorter.ui.main.helpers

import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.util.UnstableApi
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.playback.resilience.StreamChannelOwnership
import com.sza.fastmediasorter.core.playback.resilience.StreamFailureDetail
import com.sza.fastmediasorter.core.playback.resilience.StreamPlaybackSurface
import com.sza.fastmediasorter.data.local.db.StreamSourceEntity
import com.sza.fastmediasorter.databinding.ActivityMainBinding
import com.sza.fastmediasorter.ui.player.helpers.AudioServiceController
import com.sza.fastmediasorter.ui.streams.StreamUnavailableDialog
import com.sza.fastmediasorter.ui.streams.helpers.StreamInlineAudioCallbacks
import com.sza.fastmediasorter.ui.streams.helpers.StreamInlineAudioManager
import com.sza.fastmediasorter.ui.streams.helpers.StreamInlineAudioViews

/**
 * S5508: groups the host callbacks for [MainStreamsInlineAudioManager] to keep its constructor
 * concise and decoupled from ViewModel internals.
 */
data class MainStreamsInlineCallbacks(
    val onPlayVideo: (StreamSourceEntity) -> Unit,
    val onRecordPlayFailure: (String, Boolean) -> Unit,
    val onHideChannel: (StreamSourceEntity) -> Unit,
    val onDeleteChannel: (StreamSourceEntity) -> Unit,
)

/**
 * S0777: plays an AUDIO channel tapped on the main-window streams panel inline, right in the home
 * window, instead of launching the Streams list screen. Reuses the exact inline-radio engine the
 * Streams screen uses ([StreamInlineAudioManager] - bottom sticky now-playing control, background
 * [AudioServiceController] when persistent audio is on, in-app player otherwise, ICY metadata). A
 * VIDEO/RTSP channel needs a video surface, so it keeps its existing behavior via [callbacks].
 *
 * Owns its lifecycle directly ([DefaultLifecycleObserver]) so the host stays logic-free (Rule 3): an
 * OFF-mode (in-app) stream is stopped when the window backgrounds, an ON-mode (service) stream keeps
 * playing - mirroring [com.sza.fastmediasorter.ui.streams.StreamsActivity].
 */
@UnstableApi
class MainStreamsInlineAudioManager(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val hasNetwork: () -> Boolean,
    private val isPersistentAudioSettingOn: () -> Boolean,
    // S1373: supplied by the host, which injects the capability contract - shared code must not read
    // the build flag itself (CLAUDE.md Rule 14).
    private val persistentAudioCompiledIn: Boolean,
    private val callbacks: MainStreamsInlineCallbacks,
) : DefaultLifecycleObserver {

    private var unavailableDialog: AlertDialog? = null
    private val audioController = AudioServiceController(binding.root.context)

    private val inlineAudio = StreamInlineAudioManager(
        lifecycleOwner = activity,
        views = StreamInlineAudioViews(
            miniControl = binding.mainStreamMiniControl,
            titleView = binding.tvMainMiniTitle,
            playStopButton = binding.btnMainMiniPlayStop,
        ),
        audioController = audioController,
        callbacks = StreamInlineAudioCallbacks(
            onPlayingChanged = {},
            onError = ::onInlineAudioError,
            onBroadcastFailed = ::onInlineAudioError,
        ),
    )

    init {
        // S0778: keep the bottom mini-control above the navigation bar / side cutout under edge-to-edge.
        inlineAudio.applyWindowInsets()
        activity.lifecycle.addObserver(this)
    }

    /** Routes a panel channel tap: AUDIO plays inline (toggle off when already playing), the rest defers. */
    fun playChannel(channel: StreamSourceEntity) {
        if (channel.mediaKind != AUDIO_KIND) {
            // VIDEO / RTSP need a video surface - keep the existing behavior (host opens the Streams screen).
            callbacks.onPlayVideo(channel)
            return
        }
        when {
            // Re-tapping the channel already playing inline stops it (same gesture starts and stops the radio).
            inlineAudio.playingId == channel.id -> inlineAudio.stop()
            !hasNetwork() ->
                Toast.makeText(binding.root.context, R.string.streams_error_no_network, Toast.LENGTH_SHORT).show()
            else -> {
                // Background service only when the user enabled persistent audio AND the flavor supports it.
                val useService = isPersistentAudioSettingOn() && persistentAudioCompiledIn
                inlineAudio.play(channel, useBackgroundService = useService)
            }
        }
    }

    private fun onInlineAudioError(source: StreamSourceEntity, detail: StreamFailureDetail?) {
        val networkUp = hasNetwork()
        // A decoder error is this device's, so it leaves no mark.
        if (detail?.reason?.isChannelFault != false) callbacks.onRecordPlayFailure(source.id, networkUp)
        unavailableDialog?.dismiss()
        unavailableDialog = StreamUnavailableDialog.show(
            activity = activity,
            request = StreamUnavailableDialog.Request(
                channelTitle = source.title,
                url = source.url,
                surface = StreamPlaybackSurface.INLINE_AUDIO,
                ownership = StreamChannelOwnership.of(source.sourceOrigin),
                offline = !networkUp,
                detail = detail,
                onRetry = { playChannel(source) },
                onHide = {
                    callbacks.onHideChannel(source)
                    Toast.makeText(activity, R.string.streams_channel_hidden_toast, Toast.LENGTH_SHORT).show()
                },
                onDeleteConfirmed = { callbacks.onDeleteChannel(source) },
                onKeep = {},
            ),
        )
    }

    override fun onStop(owner: LifecycleOwner) {
        if (inlineAudio.isLocalPlaybackActive) inlineAudio.stop()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        unavailableDialog?.dismiss()
        unavailableDialog = null
        owner.lifecycle.removeObserver(this)
        // Service playback survives destroy (rotation / app exit); OFF-mode is already stopped by onStop.
        if (inlineAudio.isServiceAudioActive) {
            inlineAudio.releaseKeepingBackgroundService()
        } else {
            inlineAudio.release()
        }
    }

    private companion object {
        const val AUDIO_KIND = "AUDIO"
    }
}
