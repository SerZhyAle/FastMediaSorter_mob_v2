package com.sza.fastmediasorter.ui.player.helpers

import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator

/**
 * Wraps [DefaultLoadControl] and stops background loading while the player is paused and already
 * has enough buffered data for the current position. Prevents network DataSources
 * (SFTP/SMB/FTP/Cloud) from filling the full maxBufferMs window - and holding open connections -
 * while playback is stopped by the user, while still letting paused seeks (and paused initial
 * prepare) load and render the target frame instead of stalling in [Player.STATE_BUFFERING].
 *
 * Register this instance as a [Player.Listener] after ExoPlayer is built so [isBuffering] stays
 * in sync with the player state.
 *
 * S2914: media3 1.11.0 eliminated the cross-calling default overloads that caused StackOverflowError
 * under `by delegate` in 1.2.1 (S1776 ADR-3). The new `LoadControl.Parameters` methods delegate
 * one-way to the deprecated versions, which throw by default. Explicit implementation with direct
 * delegation to DefaultLoadControl replaces both the `by delegate` pattern and the deprecated
 * override suppressions.
 */
internal class PauseAwareLoadControl(
    private val delegate: DefaultLoadControl,
    private val playbackThresholdMs: Int,
    private val rebufferThresholdMs: Int,
) : LoadControl, Player.Listener {

    // Written on the main thread by Player.Listener, read on the playback thread.
    @Volatile
    private var isBuffering = false

    // Written on the playback thread, read by the buffering progress sampler on the main thread.
    @Volatile
    private var isRebuffering = false

    /** Buffered duration the player waits for: to start (or after a seek), or to resume after a rebuffer. */
    val requiredStartBufferMs: Int
        get() = if (isRebuffering) rebufferThresholdMs else playbackThresholdMs

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        // When paused, allow loading only while buffering a seek/prepare or until a short
        // decode window is buffered (avoiding any main-thread race right after seekTo()).
        if (!parameters.playWhenReady && !isBuffering && parameters.bufferedDurationUs >= PAUSED_SEEK_BUFFER_US) {
            return false
        }
        return delegate.shouldContinueLoading(parameters)
    }

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        isRebuffering = parameters.rebuffering
        // ExoPlayer calls shouldStartPlayback only after renderers are ready with the target frame.
        // While paused, transitioning to STATE_READY does not start playback and dismisses the
        // buffering spinner immediately without waiting for the full playbackThresholdMs buffer.
        if (!parameters.playWhenReady) return true
        return delegate.shouldStartPlayback(parameters)
    }

    override fun onTracksSelected(
        parameters: LoadControl.Parameters,
        trackGroups: TrackGroupArray,
        trackSelections: Array<out ExoTrackSelection?>,
    ) {
        delegate.onTracksSelected(parameters, trackGroups, trackSelections)
    }

    override fun getAllocator(playerId: PlayerId): Allocator =
        delegate.getAllocator(playerId)

    override fun getBackBufferDurationUs(playerId: PlayerId): Long =
        delegate.getBackBufferDurationUs(playerId)

    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean =
        delegate.retainBackBufferFromKeyframe(playerId)

    override fun onPrepared(playerId: PlayerId) {
        delegate.onPrepared(playerId)
    }

    override fun onStopped(playerId: PlayerId) {
        delegate.onStopped(playerId)
    }

    override fun onReleased(playerId: PlayerId) {
        delegate.onReleased(playerId)
    }

    override fun shouldContinuePreloading(
        playerId: PlayerId,
        timeline: Timeline,
        mediaPeriodId: MediaPeriodId,
        playbackPositionUs: Long,
    ): Boolean = delegate.shouldContinuePreloading(playerId, timeline, mediaPeriodId, playbackPositionUs)

    override fun onPlaybackStateChanged(playbackState: Int) {
        isBuffering = playbackState == Player.STATE_BUFFERING
    }

    companion object {
        // Short buffer window past the seek target while paused - enough for frame decode and
        // B-frame reordering without filling maxBufferMs on network sources.
        internal const val PAUSED_SEEK_BUFFER_US = 1_000_000L
    }
}
