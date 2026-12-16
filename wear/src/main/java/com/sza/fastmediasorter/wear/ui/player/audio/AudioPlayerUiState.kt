package com.sza.fastmediasorter.wear.ui.player.audio

import com.sza.fastmediasorter.wear.domain.model.MAX_COUNTER_DISPLAY_COUNT
import com.sza.fastmediasorter.wear.domain.model.StreamChannelReason
import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import com.sza.fastmediasorter.wear.domain.model.WearPlaybackMode
import com.sza.fastmediasorter.wear.domain.playback.WearPlayerDisplayHoldPolicy
import com.sza.fastmediasorter.wear.domain.playback.WearStationInfo
import com.sza.fastmediasorter.wear.domain.playback.WearStreamFailure
import com.sza.fastmediasorter.wear.util.formatWearDuration

/**
 * UI state for the audio player screen.
 */
data class AudioPlayerUiState(
    val isLoading: Boolean = true,
    /**
     * S4471: a network track is on its way and cannot sound yet. Narrower than [isLoading], which ExoPlayer
     * buffering also raises; only this one puts the ring on the play button.
     *
     * FMSAND-4490: it ends when the player has enough to start, not when the copy is whole.
     */
    val isFetchingFile: Boolean = false,
    val mediaFile: WearMediaFile? = null,
    val isStream: Boolean = false,
    val isPlaying: Boolean = false,
    /**
     * S2849: `playWhenReady` - whether the session still wants to play, which is not the same as
     * making a sound. It is what the screen-off hold follows, so a rebuffer does not release the
     * display while a pause does.
     */
    val isPlaybackRequested: Boolean = false,
    val currentPositionMs: Long = 0,
    val durationMs: Long = 0,
    val error: String? = null,
    /**
     * S4473: why a stream stopped delivering - the source failed, or its producer is gone - or null while
     * nothing is wrong. A verdict rather than a message, so the screen owns the wording and the locale.
     */
    val streamFailure: WearStreamFailure? = null,
    val albumArtUrl: String? = null,
    // S1683: the screen-off mode of strategic 6.7. It is screen state and nothing else - playback does
    // not know about it, which is the whole point of the mode.
    val isDimmed: Boolean = false,
    // S1683: position inside the browsed set. Paging wraps around, so without a visible marker an
    // endlessly looping folder loses every landmark the user could navigate by.
    val setIndex: Int = 0,
    val setSize: Int = 0,
    // S1701: playback order of the browsed set, remembered between launches.
    val isShuffleEnabled: Boolean = false,
    val playbackMode: WearPlaybackMode = WearPlaybackMode.SEQUENTIAL,
    /**
     * S1701: the system media volume, read back after each change rather than counted here.
     *
     * The player keeps no scale of its own (strategic 5.1.3): anything else on the watch may move the
     * same stream, and a private copy would drift from what the user actually hears.
     */
    val volumeLevel: Int = 0,
    val volumeMax: Int = 0,
    /** True only while the bezel is being turned, plus the short tail after it stops. */
    val isVolumeVisible: Boolean = false,
    /** S1866: parsed track title from MediaStore or ExoPlayer ID3 tags. */
    val trackTitle: String? = null,
    /** S1866: parsed artist name from MediaStore or ExoPlayer ID3 tags. */
    val artistName: String? = null,
    /**
     * S1728: why the network channel affected this stream, or null for "say nothing".
     *
     * Null is the normal case by design - the owner's ruling is that the player speaks only when the
     * channel actually stopped or disturbed a stream. A reason rather than a message, because the
     * screen owns the wording and the locale.
     */
    val channelReason: StreamChannelReason? = null,
    /**
     * S3099: what the live stream says about itself, filled only while [isStream] is true. A file has
     * a duration to show in its place, a broadcast does not.
     */
    val station: WearStationInfo? = null,
    val closeScreen: Boolean = false
) {
    /**
     * S2849: playing holds the display on its own; the screen-off sheet adds a hold only while the
     * session under it still wants to play. Derived here rather than in the composable.
     */
    val holdsDisplay: Boolean
        get() = isPlaying || WearPlayerDisplayHoldPolicy.holdsDisplay(isDimmed, isPlaybackRequested)

    val positionText: String
        get() = if (setSize > 0) {
            val totalStr = if (setSize > MAX_COUNTER_DISPLAY_COUNT) "###" else setSize.toString()
            "${setIndex + 1}/$totalStr"
        } else {
            ""
        }

    val progress: Float
        get() = if (durationMs > 0) currentPositionMs.toFloat() / durationMs else 0f

    val currentPositionFormatted: String
        get() = formatWearDuration(currentPositionMs)

    val durationFormatted: String
        get() = formatWearDuration(durationMs)
}

/**
 * S4473: the screen once a stream stopped delivering. The screen-off mode is left because a black sheet over
 * a stopped stream hides the one thing the wearer now has to see.
 */
internal fun AudioPlayerUiState.withStreamFailure(failure: WearStreamFailure): AudioPlayerUiState =
    copy(
        isLoading = false,
        isFetchingFile = false,
        isPlaying = false,
        isDimmed = false,
        streamFailure = failure
    )

/** S4473: Retry pressed - the failure is withdrawn and the load that follows shows its own progress. */
internal fun AudioPlayerUiState.withRetryStarted(): AudioPlayerUiState =
    copy(streamFailure = null, error = null, isLoading = true)
