package com.sza.fastmediasorter.ui.player.helpers

import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.view.TextureView
import androidx.media3.ui.PlayerView
import timber.log.Timber

/**
 * Colours the decoded picture by painting the `TextureView` layer that shows it.
 *
 * `ExoPlayer.setVideoEffects()` is not used here: Media3 creates its effect pipeline only when effects are
 * set before `prepare()`, and creating it for every video would send all playback through GL for two rarely
 * moved sliders. The layer paint costs nothing while neutral, needs no player at all and redraws the frame
 * already on screen, so a change is visible on a paused video too.
 */
object VideoColorFilterApplier {

    /**
     * Paint the picture of [playerView] with [colorMatrix], a 4x5 matrix in `ColorMatrix` order; null shows
     * the picture unchanged. Does nothing when the player does not draw into a `TextureView`.
     */
    fun apply(playerView: PlayerView?, colorMatrix: FloatArray?) {
        val texture = playerView?.videoSurfaceView as? TextureView ?: return
        // TextureView skips the redraw for the Paint it already holds, so every change needs a new one.
        val paint = colorMatrix?.let { matrix ->
            Paint().apply { colorFilter = ColorMatrixColorFilter(matrix) }
        }
        texture.setLayerPaint(paint)
        Timber.d("VideoColorFilterApplier: picture painted, adjusted=%s", paint != null)
    }
}
