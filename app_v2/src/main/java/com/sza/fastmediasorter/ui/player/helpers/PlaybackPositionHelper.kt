package com.sza.fastmediasorter.ui.player.helpers

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import com.sza.fastmediasorter.ui.player.VideoPlayerManager
import timber.log.Timber

/**
 * Playback-position auto-save and seek utilities.
 *
 * Extension functions on [VideoPlayerManager] - extracted to a separate file to reduce
 * per-file CFG complexity for the Kotlin compiler (avoids GC overhead during parallel
 * flavor compilation of the original 1 700-line VideoPlayerManager.kt).
 */

// ═══════════════════════════════════════════════════════════════════════════
// Timeline state
// ═══════════════════════════════════════════════════════════════════════════

/**
 * True only for a dynamic window reported by the source itself. Until a source is prepared Media3
 * serves a placeholder window that is also flagged dynamic, so `isCurrentMediaItemDynamic` read right
 * after `prepare()` is true for every file and would suppress both position restore and auto-save.
 */
internal fun Player.hasPreparedDynamicWindow(): Boolean {
    val timeline = currentTimeline
    if (timeline.isEmpty) return false
    val window = timeline.getWindow(currentMediaItemIndex, Timeline.Window())
    return window.isDynamic && !window.isPlaceholder
}

/**
 * The position worth carrying to another screen, or [C.TIME_UNSET] when there is none: a live source
 * is rejoined at its edge, and a source that is not prepared yet reports zero for "not known".
 */
internal fun Player.carriedPositionMs(): Long {
    val notKnownYet = duration == C.TIME_UNSET && currentPosition <= 0L
    return if (isCurrentMediaItemLive || notKnownYet) C.TIME_UNSET else currentPosition
}

// ═══════════════════════════════════════════════════════════════════════════
// Auto-save lifecycle
// ═══════════════════════════════════════════════════════════════════════════

/**
 * Start auto-saving playback position every [VideoPlayerManager.POSITION_SAVE_INTERVAL_MS] ms.
 * Replaces any previously scheduled save loop.
 */
internal fun VideoPlayerManager.startPositionSaving() {
    // S0854: stop the previous loop before dropping the reference - each PositionSaveLoop owns
    // its own Handler, so overwriting positionSaveLoop without stopping it first leaves the old
    // runnable self-reposting forever (orphaned, retains this VideoPlayerManager/PlayerActivity).
    positionSaveLoop?.stop()
    positionSaveLoop = PositionSaveLoop(
        intervalMs = VideoPlayerManager.POSITION_SAVE_INTERVAL_MS,
        getPath = { currentFilePath },
        getPositionMs = {
            val pos = exoPlayer?.currentPosition ?: -1L
            // Track the last genuine playback position (not a transient mid-seek value) so a
            // seek that crashes the extractor can resume in place instead of skipping the file.
            // Read here, on the main thread: ExoPlayer must not be touched from onSave, which
            // runs on Dispatchers.IO and would throw "Player is accessed on the wrong thread".
            if (pos > 0L && exoPlayer?.isPlaying == true) lastGoodPositionMs = pos
            pos
        },
        getDurationMs = { exoPlayer?.duration ?: -1L },
        scope = managerScope,
        onSave = { path, pos, dur ->
            playbackPositionRepository.savePosition(path, pos, dur)
        }
    )
    positionSaveLoop!!.start()
    Timber.d("VideoPlayerManager: Started position auto-save")
}

/** Cancel the auto-save loop started by [startPositionSaving]. */
internal fun VideoPlayerManager.stopPositionSaving() {
    positionSaveLoop?.stop()
    positionSaveLoop = null
    Timber.d("VideoPlayerManager: Stopped position auto-save")
}

// ═══════════════════════════════════════════════════════════════════════════
// Immediate save
// ═══════════════════════════════════════════════════════════════════════════

/** Persist the current playback position to the database (skip if position unchanged). */
internal fun VideoPlayerManager.saveCurrentPosition() {
    positionSaveLoop?.saveNow()
    onPositionSaved?.invoke()
}

// ═══════════════════════════════════════════════════════════════════════════
// Seek helpers
// ═══════════════════════════════════════════════════════════════════════════

fun VideoPlayerManager.seekForward(seconds: Int) {
    exoPlayer?.let { player ->
        val newPosition = (player.currentPosition + seconds * 1000).coerceAtMost(player.duration)
        player.seekTo(newPosition)
        Timber.d("VideoPlayerManager: Seek forward ${seconds}s to ${newPosition}ms")
    }
}

fun VideoPlayerManager.seekBackward(seconds: Int) {
    exoPlayer?.let { player ->
        val newPosition = (player.currentPosition - seconds * 1000).coerceAtLeast(0)
        player.seekTo(newPosition)
        Timber.d("VideoPlayerManager: Seek backward ${seconds}s to ${newPosition}ms")
    }
}

// ═══════════════════════════════════════════════════════════════════════════
// Time formatting
// ═══════════════════════════════════════════════════════════════════════════

/** Format milliseconds as [H:]MM:SS - delegates to [PlaybackPositionRestorer.formatTimeMs]. */
internal fun VideoPlayerManager.formatTime(millis: Long): String =
    PlaybackPositionRestorer.formatTimeMs(millis)
