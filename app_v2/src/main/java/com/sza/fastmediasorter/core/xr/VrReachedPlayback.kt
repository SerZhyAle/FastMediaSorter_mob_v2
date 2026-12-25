package com.sza.fastmediasorter.core.xr

import androidx.media3.common.C

/**
 * The state of a video when the immersive session let go of its player.
 *
 * @property positionMs [C.TIME_UNSET] for a live source, which is rejoined at its edge and not at an
 * old position.
 */
data class VrReachedVideo(
    val positionMs: Long,
    val durationMs: Long,
    val speed: Float,
    val isPlaying: Boolean,
    val volume: Float,
)

/**
 * What the immersive session was showing when it ended.
 *
 * @property sourcePath the path the flat player knows the file by; null when the host has no such
 * name for it, which means the file the session was launched on.
 * @property video null for a photo, and for a video whose player was never built.
 * @property slideshowRunning null while nobody touched the slideshow in the headset, so the flat
 * player goes on as it was left.
 */
data class VrReachedPlayback(
    val sourcePath: String?,
    val video: VrReachedVideo?,
    val slideshowRunning: Boolean? = null,
)

/**
 * The same return target, moved to where the viewer got to. Without this the flat player would come
 * back on the file and the position the immersive session was entered with.
 */
fun VrPanelReturnTarget.Player.continuedAt(reached: VrReachedPlayback?): VrPanelReturnTarget.Player {
    val reachedPath = reached?.sourcePath
    val moved = if (reachedPath == null || reachedPath == sourceFilePath) this else movedTo(reachedPath)
    val onReachedFile = reached?.slideshowRunning?.let { moved.copy(resumeSlideshowEnabled = it) } ?: moved
    val video = reached?.video ?: return onReachedFile
    return onReachedFile.copy(
        resumeIsPlaying = video.isPlaying,
        snapshot = onReachedFile.snapshot.copy(
            videoPositionMs = video.positionMs,
            videoPlaybackSpeed = video.speed,
            videoIsPlaying = video.isPlaying,
            videoVolume = video.volume,
        ),
    )
}

/** Position, zoom and stereo layout describe the launched file only, so its neighbour starts without them. */
private fun VrPanelReturnTarget.Player.movedTo(path: String): VrPanelReturnTarget.Player = copy(
    sourceFilePath = path,
    detectedStereoModeName = null,
    snapshot = snapshot.copy(
        fileUriString = path,
        videoPositionMs = C.TIME_UNSET,
        photoZoom = 1.0f,
        photoPanX = 0.0f,
        photoPanY = 0.0f,
    ),
)
