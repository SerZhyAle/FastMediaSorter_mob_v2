package com.sza.fastmediasorter.ui.xr.helpers

import android.content.Context
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import com.sza.fastmediasorter.core.xr.PlayerStateSnapshot
import com.sza.fastmediasorter.core.xr.runtime.DiagnosticXrRuntime
import com.sza.fastmediasorter.ui.player.helpers.PrefetchLoadControlFactory
import com.sza.fastmediasorter.ui.xr.VrPlaybackSource
import timber.log.Timber

/**
 * S0989: owns the immersive ExoPlayer instance, its [Player.Listener], and the ordered teardown. Not to
 * be confused with [HudPlaybackController], the transport-button wrapper - this one builds and releases
 * the player itself.
 *
 * [VrPlaybackSession] wires behaviour via [Callbacks]: `onError` shows the problem (the controller
 * releases the player right after, preserving the original order), `onTracksChanged` refreshes the
 * panel track rows, `onCues` feeds the subtitle quad, `onPlayerChanged` mirrors the player into the
 * panel, and `onEnded` asks what comes after the film.
 */
class VrDiagnosticPlaybackController(
    private val context: Context,
    private val runtime: DiagnosticXrRuntime,
    private val snapshotProvider: () -> PlayerStateSnapshot?,
    private val runOnUiThread: (() -> Unit) -> Unit,
    private val isHostActive: () -> Boolean,
    private val callbacks: Callbacks,
) {

    /**
     * The host hooks, grouped rather than listed one by one. S1218 changed [onError]'s shape
     * and the constructor tipped over the parameter-count rule at that moment; the hooks were
     * already a single collaborator - what the host does when the player says something.
     */
    class Callbacks(
        // S1218: the failing item is named, not handed over as a File - a live channel has none.
        val onError: (name: String, shortErr: String) -> Unit,
        val onTracksChanged: () -> Unit,
        val onCues: (CueGroup) -> Unit,
        val onPlayerChanged: (ExoPlayer?) -> Unit,
        val onPlayingChanged: (playWhenReady: Boolean) -> Unit,
        // Never raised for a film that repeats, nor for one the viewer paused at its last frame.
        val onEnded: () -> Unit,
    )

    var player: ExoPlayer? = null
        private set

    val hasEnded: Boolean get() = player?.playbackState == Player.STATE_ENDED

    // S1640: the listener closes over the file being started, so it is built per start rather than once
    // for the class; the field exists only to give the paired removal in release() an addressee.
    private var playerListener: Player.Listener? = null

    /** @param repeats the player loops the file by itself, without the gap a restart would leave. */
    fun start(source: VrPlaybackSource, repeats: Boolean): Boolean {
        release()
        val name = source.displayName
        val videoSurface = runtime.getVideoSurface()
        if (videoSurface == null) {
            Timber.w("VrPlayback: native video surface is not ready for $name")
            return false
        }
        val listener = createListener(name)
        playerListener = listener
        player = buildPlayer().apply {
            setVideoSurface(videoSurface)
            repeatMode = repeatModeFor(repeats)
            addListener(listener)
            enter(source)
            prepare()
        }
        runtime.setVideoSurfaceEnabled(true)
        // S0964: seed the panel model from the real player state (snapshot-aware) so the HUD does
        // not show stale defaults (volume 1.0 / playing) on warm entries from the flat player.
        callbacks.onPlayerChanged(player)
        Timber.d("Started video playback for: $name")
        return true
    }

    fun setRepeats(repeats: Boolean) {
        player?.repeatMode = repeatModeFor(repeats)
    }

    private fun repeatModeFor(repeats: Boolean): Int =
        if (repeats) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF

    private fun buildPlayer(): ExoPlayer {
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        // S1113: immersive playback was on the DEFAULT LoadControl (no S0772 heap cap), so a 7K
        // HEVC stream over-buffers on the 512 MB-heap headset and stalls (blank quad). Apply the
        // same heap-bounded LoadControl the flat player uses.
        return ExoPlayer.Builder(context)
            .setLoadControl(PrefetchLoadControlFactory.build(plan = null, tag = "vr-playback"))
            .setAudioAttributes(audioAttributes, true)
            .build()
    }

    private fun ExoPlayer.enter(source: VrPlaybackSource) {
        val snapshot = snapshotProvider()
        // Speed and volume are the user's own choice and carry over to every file; position and
        // play state describe the file VR was entered on only.
        if (snapshot != null) {
            playbackParameters = PlaybackParameters(snapshot.videoPlaybackSpeed)
            volume = snapshot.videoVolume
        }
        val address = source.openUri
        val entered = snapshot?.takeIf { it.describesSource(address.toString()) }
        playWhenReady = entered?.videoIsPlaying ?: true
        Timber.d("FMSAND-5930: VR playback enters at %d ms", entered?.videoPositionMs ?: C.TIME_UNSET)
        // The position goes in with the item: setMediaItem alone resets it, so a seek made before
        // it is lost and the film starts from the beginning.
        setMediaItem(MediaItem.fromUri(address), entered?.videoPositionMs ?: C.TIME_UNSET)
    }

    private fun createListener(name: String): Player.Listener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            val stage = when {
                error.errorCode in 2000..2999 -> "source preparation"
                error.errorCode in 4001..4002 || error.errorCode == 4004 -> "decoder initialization"
                error.errorCode == 4003 -> "render"
                else -> stageByType(error)
            }
            Timber.e(
                error,
                "VR playback failed! Item: $name, Stage: $stage, " +
                    "Code: ${error.errorCode} (${error.errorCodeName}), " +
                    "Msg: ${error.message}, ${causeDetails(error.cause)}"
            )
            onHost {
                callbacks.onError(name, "${error.errorCodeName} ($stage)")
                // S1662: the whole teardown, not the player alone - the native video surface and the
                // HUD's mirror of the player go with it.
                release()
            }
        }

        // S0964: tracks become known only after prepare(); refresh the panel rows when
        // they land or when a selection override is applied.
        override fun onTracksChanged(tracks: Tracks) = onHost(callbacks.onTracksChanged)

        // S0986: feed the selected subtitle track's cues to the lower-third subtitle quad.
        // Cue callbacks arrive on the main thread; the controller renders + uploads there.
        override fun onCues(cueGroup: CueGroup) = callbacks.onCues(cueGroup)

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) =
            onHost { callbacks.onPlayingChanged(playWhenReady) }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState != Player.STATE_ENDED) return
            onHost { if (hasEnded && player?.playWhenReady == true) callbacks.onEnded() }
        }
    }

    private fun onHost(block: () -> Unit) = runOnUiThread { if (isHostActive()) block() }

    private fun stageByType(error: PlaybackException): String = when ((error as? ExoPlaybackException)?.type) {
        ExoPlaybackException.TYPE_SOURCE -> "source preparation"
        ExoPlaybackException.TYPE_RENDERER -> "decoder initialization / render"
        else -> "unknown stage"
    }

    private fun causeDetails(cause: Throwable?): String = when (cause) {
        null -> "no cause info"
        is MediaCodecRenderer.DecoderInitializationException ->
            "codec=${cause.codecInfo?.name}, mime=${cause.mimeType}, diag=${cause.diagnosticInfo}"
        else -> {
            val inner = cause.cause?.let { " -> ${it.javaClass.simpleName}: ${it.message}" }.orEmpty()
            "cause=${cause.javaClass.simpleName}: ${cause.message}$inner"
        }
    }

    fun release() {
        runtime.setVideoSurfaceEnabled(false)
        player?.clearVideoSurface()
        player?.stop()
        playerListener?.let { player?.removeListener(it) }
        player?.release()
        player = null
        playerListener = null
        // S0986: the host mirrors null into HudPlaybackController and drops any stale cue so the
        // subtitle quad hides when playback stops or media switches.
        callbacks.onPlayerChanged(null)
    }
}
