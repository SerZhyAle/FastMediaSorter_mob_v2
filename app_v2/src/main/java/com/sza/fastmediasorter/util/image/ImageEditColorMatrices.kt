package com.sza.fastmediasorter.util.image

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import com.sza.fastmediasorter.domain.model.ImageEditPlan
import com.sza.fastmediasorter.domain.usecase.AdjustImageUseCase
import com.sza.fastmediasorter.domain.usecase.ApplyImageFilterUseCase

/**
 * The one source of the colour edits: the saved file and the dialog preview both draw through these
 * matrices, which is what makes the preview match the result.
 */
object ImageEditColorMatrices {

    private const val CHANNEL_MAX = 255f
    private const val HALF = 2f

    @Suppress("MagicNumber") // Standard sepia coefficients.
    private val SEPIA = floatArrayOf(
        0.393f, 0.769f, 0.189f, 0f, 0f,
        0.349f, 0.686f, 0.168f, 0f, 0f,
        0.272f, 0.534f, 0.131f, 0f, 0f,
        0f, 0f, 0f, 1f, 0f,
    )

    private val NEGATIVE = floatArrayOf(
        -1f, 0f, 0f, 0f, CHANNEL_MAX,
        0f, -1f, 0f, 0f, CHANNEL_MAX,
        0f, 0f, -1f, 0f, CHANNEL_MAX,
        0f, 0f, 0f, 1f, 0f,
    )

    fun forFilter(type: ApplyImageFilterUseCase.FilterType): ColorMatrix = when (type) {
        ApplyImageFilterUseCase.FilterType.GRAYSCALE -> ColorMatrix().apply { setSaturation(0f) }
        ApplyImageFilterUseCase.FilterType.SEPIA -> ColorMatrix(SEPIA)
        ApplyImageFilterUseCase.FilterType.NEGATIVE -> ColorMatrix(NEGATIVE)
    }

    /** Brightness, then contrast around mid-grey, then saturation. */
    fun forAdjustments(adj: AdjustImageUseCase.Adjustments): ColorMatrix {
        val brightness = ColorMatrix(
            floatArrayOf(
                1f, 0f, 0f, 0f, adj.brightness,
                0f, 1f, 0f, 0f, adj.brightness,
                0f, 0f, 1f, 0f, adj.brightness,
                0f, 0f, 0f, 1f, 0f,
            )
        )
        val scale = adj.contrast
        val translate = (1f - scale) * CHANNEL_MAX / HALF
        val contrast = ColorMatrix(
            floatArrayOf(
                scale, 0f, 0f, 0f, translate,
                0f, scale, 0f, 0f, translate,
                0f, 0f, scale, 0f, translate,
                0f, 0f, 0f, 1f, 0f,
            )
        )
        val saturation = ColorMatrix().apply { setSaturation(adj.saturation) }
        return ColorMatrix().apply {
            postConcat(brightness)
            postConcat(contrast)
            postConcat(saturation)
        }
    }

    /** A new bitmap of [source] drawn through [matrix]; [source] is left for the caller to recycle. */
    fun draw(source: Bitmap, matrix: ColorMatrix): Bitmap {
        val result = Bitmap.createBitmap(source.width, source.height, source.config ?: Bitmap.Config.ARGB_8888)
        val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(matrix) }
        Canvas(result).drawBitmap(source, 0f, 0f, paint)
        return result
    }

    /** The filter, then the adjustments; null when the plan changes no colour. */
    fun forPlan(plan: ImageEditPlan): ColorMatrix? {
        val neutralAdjustments = plan.adjustments == AdjustImageUseCase.Adjustments()
        if (plan.filter == null && neutralAdjustments) return null
        val result = plan.filter?.let(::forFilter) ?: ColorMatrix()
        if (!neutralAdjustments) result.postConcat(forAdjustments(plan.adjustments))
        return result
    }
}
