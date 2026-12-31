package com.sza.fastmediasorter.ui.player.helpers

import android.graphics.Bitmap
import android.view.TextureView
import androidx.media3.common.VideoSize
import androidx.media3.ui.PlayerView
import kotlin.math.roundToInt

/** Captures the TextureView-backed video surface without detaching it from playback. */
internal object PlayerTextureFrameCapture {

    /**
     * Frame size at the video's own resolution, or null while the player has no video size yet.
     * Non-square pixels stretch the shorter side only, so neither axis loses decoded detail.
     */
    fun nativeFrameSize(videoSize: VideoSize?): Pair<Int, Int>? {
        if (videoSize == null || videoSize.width <= 0 || videoSize.height <= 0) return null
        val pixelRatio = videoSize.pixelWidthHeightRatio.takeIf { it > 0f } ?: 1f
        return if (pixelRatio >= 1f) {
            (videoSize.width * pixelRatio).roundToInt() to videoSize.height
        } else {
            videoSize.width to (videoSize.height / pixelRatio).roundToInt()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    fun capture(
        playerView: PlayerView,
        width: Int? = null,
        height: Int? = null,
        onFailure: (Throwable) -> Unit = {},
    ): Bitmap? {
        val textureView = playerView.videoSurfaceView as? TextureView
        if (textureView == null || !textureView.isAvailable) return null
        return try {
            if (width != null && height != null) {
                textureView.getBitmap(width, height)
            } else {
                textureView.bitmap
            }
        } catch (t: Throwable) {
            onFailure(t)
            null
        }
    }
}
