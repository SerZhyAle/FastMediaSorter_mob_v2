package com.sza.fastmediasorter.ui.player.helpers

import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.ui.PlayerView
import com.sza.fastmediasorter.ui.player.VideoPlayerManager
import timber.log.Timber

/**
 * ExoPlayer creation and video color adjustment.
 *
 * Extension functions on [VideoPlayerManager] - extracted here to reduce per-file CFG complexity
 * for the Kotlin compiler (avoids GC overhead limit during parallel flavor compilation of the
 * full 1 700-line original class with many coroutine state-machines).
 */

// ═══════════════════════════════════════════════════════════════════════════
// ExoPlayer creation
// ═══════════════════════════════════════════════════════════════════════════

/**
 * Create and configure an ExoPlayer instance with standard network buffers.
 * Repaints the session's color adjustments, because [playerView] may be a different view than before.
 */
internal fun VideoPlayerManager.createPlayer(
    playerView: PlayerView,
    isAudio: Boolean = false,
    // S0895: lets callers with a non-standard extraction pipeline (BD-TS local playback) reuse
    // every bookkeeping step below instead of hand-building a second ExoPlayer that skips it.
    mediaSourceFactory: MediaSource.Factory? = null,
): ExoPlayer {
    // Setup runs inside the tracked load; cancelling it here would abort the replacement.
    releasePlayer(cancelPendingLoad = false)

    val loadControl = PrefetchLoadControlFactory.build(
        plan = activePrefetchPlan,
        useCloudDefaults = false,
        isAudio = isAudio,
        useNetworkAudioDefaults = false,
        tag = if (isAudio) "createPlayer-audio" else "createPlayer"
    )

    val audioAttributes = AudioAttributes.Builder()
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .setUsage(C.USAGE_MEDIA)
        .build()

    val renderersFactory = createPlaybackRenderersFactory(context)

    val playerBuilder = ExoPlayer.Builder(context, renderersFactory)
        .setLoadControl(loadControl)
        .setAudioAttributes(audioAttributes, true) // handleAudioFocus=true
    mediaSourceFactory?.let { playerBuilder.setMediaSourceFactory(it) }
    val player = playerBuilder.build()

    player.addListener(playerListener)
    player.addListener(loadControl)
    activeExtraPlayerListener = loadControl
    playerView.player = player
    currentPlayerView = playerView
    exoPlayer = player

    videoSizeKnown = false
    applyVideoColorAdjustments()

    // Notify subscribers when the ExoPlayer instance is (re)created.
    try {
        onPlayerCreated?.invoke(player)
    } catch (t: Throwable) {
        Timber.w(t, "VideoPlayerManager: onPlayerCreated callback threw")
    }

    Timber.d("VideoPlayerManager: ExoPlayer created")
    return player
}

// ═══════════════════════════════════════════════════════════════════════════
// Video color adjustments
// ═══════════════════════════════════════════════════════════════════════════

/**
 * Paint the session's hue and brightness onto the current [PlayerView].
 *
 * An internet stream is always shown unadjusted: its playback dialog hides both sliders, so a picture
 * darkened by a value stored for a local file could not be put right from there.
 */
internal fun VideoPlayerManager.applyVideoColorAdjustments() {
    val colorMatrix = if (activeSourceIsStream) null else videoColorProcessor.buildColorMatrix()
    VideoColorFilterApplier.apply(currentPlayerView, colorMatrix)
}

// ═══════════════════════════════════════════════════════════════════════════
// Brightness progress ↔ adjustment conversion helpers
// ═══════════════════════════════════════════════════════════════════════════

internal fun VideoPlayerManager.brightnessProgressToAdjustment(progress: Int): Float =
    ((progress.coerceIn(0, 100) - VideoPlayerManager.DEFAULT_BRIGHTNESS_PROGRESS) /
        VideoPlayerManager.DEFAULT_BRIGHTNESS_PROGRESS.toFloat())

internal fun VideoPlayerManager.brightnessAdjustmentToProgress(adjustment: Float): Int =
    ((adjustment.coerceIn(-1f, 1f) * VideoPlayerManager.DEFAULT_BRIGHTNESS_PROGRESS) +
        VideoPlayerManager.DEFAULT_BRIGHTNESS_PROGRESS).toInt()

// S0207 Phase 01: the former `MEMORY_DEBUG` extension was replaced by the `MemoryProbe`
// channel (`memoryProbe.record(MemoryCheckpoint.PRE_PLAY / AFTER_STATE_READY)`) at the
// VideoPlayerManager call sites. The dedicated extension lived here only to keep
// VideoPlayerManager smaller; with the unified probe channel it is no longer needed.
