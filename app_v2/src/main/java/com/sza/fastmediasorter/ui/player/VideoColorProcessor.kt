package com.sza.fastmediasorter.ui.player

import timber.log.Timber
import kotlin.math.cos
import kotlin.math.sin

/**
 * Owns session-level video color adjustments that should survive player recreation.
 *
 * Both adjustments leave here as one colour matrix for the decoded picture, which `VideoColorFilterApplier`
 * paints on the player's TextureView: a real colour transform of the frame instead of a tinted overlay, the
 * same in fullscreen and PiP.
 */
class VideoColorProcessor(
    initialHueDegrees: Float = 0f,
    initialBrightnessAdjustment: Float = 0f
) {

    @Volatile
    private var hueAdjustmentDegrees: Float = normalizeHue(initialHueDegrees)

    @Volatile
    private var brightnessAdjustment: Float = normalizeBrightness(initialBrightnessAdjustment)

    fun setHueAdjustmentDegrees(hueDegrees: Float) {
        val normalized = normalizeHue(hueDegrees)
        if (hueAdjustmentDegrees == normalized) return
        hueAdjustmentDegrees = normalized
        Timber.d("VideoColorProcessor: hueAdjustmentDegrees → $normalized")
    }

    fun getHueAdjustmentDegrees(): Float = hueAdjustmentDegrees

    fun setBrightnessAdjustment(adjustment: Float) {
        val normalized = normalizeBrightness(adjustment)
        if (brightnessAdjustment == normalized) return
        brightnessAdjustment = normalized
        Timber.d("VideoColorProcessor: brightnessAdjustment → $normalized")
    }

    fun getBrightnessAdjustment(): Float = brightnessAdjustment

    /**
     * The current hue and brightness as a 4x5 matrix in `android.graphics.ColorMatrix` order, or null when
     * both are neutral.
     *
     * Hue turns around the grey axis, so white, grey and black keep their colour. Brightness is persisted and
     * applies to every later video, so neither end of its range may erase the picture: the dark end scales
     * the light down to [MIN_GAIN] and the bright end raises black no further than [MAX_LIFT].
     */
    fun buildColorMatrix(): FloatArray? {
        val hue = hueAdjustmentDegrees
        val brightness = brightnessAdjustment
        if (hue == 0f && brightness == 0f) return null

        val radians = Math.toRadians(hue.toDouble())
        val cosine = cos(radians).toFloat()
        val sine = sin(radians).toFloat()
        val gain = 1f + minOf(brightness, 0f) * (1f - MIN_GAIN)
        val lift = maxOf(brightness, 0f) * MAX_LIFT

        val matrix = FloatArray(COLOR_CHANNELS * MATRIX_COLUMNS + MATRIX_COLUMNS)
        for (row in 0 until COLOR_CHANNELS) {
            for (column in 0 until COLOR_CHANNELS) {
                val cell = row * COLOR_CHANNELS + column
                matrix[row * MATRIX_COLUMNS + column] =
                    gain * (HUE_LUMA[cell] + cosine * HUE_COSINE[cell] + sine * HUE_SINE[cell])
            }
            matrix[row * MATRIX_COLUMNS + OFFSET_COLUMN] = lift
        }
        matrix[COLOR_CHANNELS * MATRIX_COLUMNS + ALPHA_COLUMN] = 1f
        return matrix
    }

    fun release() {
        hueAdjustmentDegrees = 0f
        brightnessAdjustment = 0f
        Timber.d("VideoColorProcessor: released")
    }

    private fun normalizeHue(hueDegrees: Float): Float {
        val wrapped = ((hueDegrees + 180f) % 360f + 360f) % 360f - 180f
        return if (wrapped == -180f) 180f else wrapped
    }

    private fun normalizeBrightness(adjustment: Float): Float = adjustment.coerceIn(-1f, 1f)

    private companion object {
        const val COLOR_CHANNELS = 3
        const val MATRIX_COLUMNS = 5
        const val ALPHA_COLUMN = 3
        const val OFFSET_COLUMN = 4

        /** Share of the light left at -100% brightness. */
        const val MIN_GAIN = 0.25f

        /** Level black is raised to at +100% brightness, on the 0..255 channel scale. */
        const val MAX_LIFT = 127.5f

        // The hue-rotate matrix of the W3C Filter Effects specification, split into its constant, cosine and
        // sine parts. Every row of the constant part sums to one and of the other two to zero.
        val HUE_LUMA = floatArrayOf(
            0.213f, 0.715f, 0.072f,
            0.213f, 0.715f, 0.072f,
            0.213f, 0.715f, 0.072f,
        )
        val HUE_COSINE = floatArrayOf(
            0.787f, -0.715f, -0.072f,
            -0.213f, 0.285f, -0.072f,
            -0.213f, -0.715f, 0.928f,
        )
        val HUE_SINE = floatArrayOf(
            -0.213f, -0.715f, 0.928f,
            0.143f, 0.140f, -0.283f,
            -0.787f, 0.715f, 0.072f,
        )
    }
}
