package com.sza.fastmediasorter.ui.xr.helpers

import androidx.media3.common.Player
import com.sza.fastmediasorter.core.xr.VrReachedPlayback
import com.sza.fastmediasorter.core.xr.VrReachedVideo
import com.sza.fastmediasorter.ui.player.helpers.carriedPositionMs

/**
 * Holds what the immersive session was playing after its player is gone. A pause releases the player
 * before the return to the flat player can be built, and the return needs the reached position.
 *
 * @param pausedByFocusLoss true while the host itself holds playback because the session lost focus;
 * the viewer did not pause the film, so it counts as playing.
 * @param filePathProvider the path the flat player knows the current item by, null when no flat
 * player waits for it.
 * @param slideshowRunning null while nobody touched the slideshow in the headset.
 */
class VrReachedPlaybackKeeper(
    private val playerProvider: () -> Player?,
    private val pausedByFocusLoss: () -> Boolean,
    private val filePathProvider: () -> String?,
    private val savePosition: (path: String, positionMs: Long, durationMs: Long) -> Unit,
    private val slideshowRunning: () -> Boolean? = { null },
) {
    private var video: VrReachedVideo? = null

    /** Call before every release that may end the session; without a live player the last reading stays. */
    fun remember() {
        val player = playerProvider() ?: return
        val reached = VrReachedVideo(
            positionMs = player.carriedPositionMs(),
            durationMs = player.duration,
            speed = player.playbackParameters.speed,
            isPlaying = player.playWhenReady || pausedByFocusLoss(),
            volume = player.volume,
        )
        video = reached
        val path = filePathProvider()
        if (path != null && reached.positionMs >= 0L && reached.durationMs > 0L) {
            savePosition(path, reached.positionMs, reached.durationMs)
        }
    }

    /** The session moved to another item, which must not inherit the reading of the one it left. */
    fun forget() {
        video = null
    }

    fun reached(): VrReachedPlayback {
        remember()
        return VrReachedPlayback(
            sourcePath = filePathProvider(),
            video = video,
            slideshowRunning = slideshowRunning(),
        )
    }
}
