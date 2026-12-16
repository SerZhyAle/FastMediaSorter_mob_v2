package com.sza.fastmediasorter.ui.compare.helpers

import kotlin.math.abs

data class DisplayRectBounds(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
) {
    val isValid: Boolean
        get() = width > 0f && height > 0f
}

data class ViewportSize(
    val width: Float,
    val height: Float,
) {
    val isValid: Boolean
        get() = width > 0f && height > 0f
}

data class NormalizedViewport(
    val relativeScale: Float,
    val centerX: Float,
    val centerY: Float,
)

data class SyncAlignmentOffset(
    val scaleRatio: Float = IDENTITY_SCALE,
    val deltaCenterX: Float = 0f,
    val deltaCenterY: Float = 0f,
) {
    companion object {
        private const val IDENTITY_SCALE = 1f
        val IDENTITY = SyncAlignmentOffset()
    }
}

object CompareSyncZoomMath {
    private const val HALF = 0.5f
    private const val MIN_NORMALIZED = 0f
    private const val MAX_NORMALIZED = 1f
    private const val MIN_SCALE_RATIO = 0.05f
    private const val SCALE_EPSILON = 0.01f
    private const val CENTER_EPSILON = 0.002f

    fun toNormalizedViewport(
        displayRect: DisplayRectBounds,
        viewport: ViewportSize,
        scale: Float,
        minScale: Float,
    ): NormalizedViewport? {
        if (!displayRect.isValid || !viewport.isValid) {
            return null
        }
        val safeMinScale = if (minScale > 0f) minScale else 1f
        val relativeScale = (scale / safeMinScale).coerceAtLeast(MIN_SCALE_RATIO)
        val centerX = ((viewport.width * HALF) - displayRect.left) / displayRect.width
        val centerY = ((viewport.height * HALF) - displayRect.top) / displayRect.height
        return NormalizedViewport(
            relativeScale = relativeScale,
            centerX = centerX.coerceIn(MIN_NORMALIZED, MAX_NORMALIZED),
            centerY = centerY.coerceIn(MIN_NORMALIZED, MAX_NORMALIZED),
        )
    }

    fun captureOffset(
        source: NormalizedViewport,
        target: NormalizedViewport,
    ): SyncAlignmentOffset {
        val ratio = (target.relativeScale / source.relativeScale.coerceAtLeast(MIN_SCALE_RATIO))
            .coerceAtLeast(MIN_SCALE_RATIO)
        return SyncAlignmentOffset(
            scaleRatio = ratio,
            deltaCenterX = target.centerX - source.centerX,
            deltaCenterY = target.centerY - source.centerY,
        )
    }

    fun applyToTarget(
        source: NormalizedViewport,
        offset: SyncAlignmentOffset,
        targetMinScale: Float,
        targetMaxScale: Float,
    ): NormalizedViewport {
        val safeMin = if (targetMinScale > 0f) targetMinScale else 1f
        val safeMax = targetMaxScale.coerceAtLeast(safeMin)
        val rawAbsoluteScale = source.relativeScale * offset.scaleRatio * safeMin
        val clampedAbsolute = rawAbsoluteScale.coerceIn(safeMin, safeMax)
        return NormalizedViewport(
            relativeScale = clampedAbsolute / safeMin,
            centerX = (source.centerX + offset.deltaCenterX).coerceIn(MIN_NORMALIZED, MAX_NORMALIZED),
            centerY = (source.centerY + offset.deltaCenterY).coerceIn(MIN_NORMALIZED, MAX_NORMALIZED),
        )
    }

    fun targetTranslation(
        target: NormalizedViewport,
        baseSize: ViewportSize,
        targetScale: Float,
        viewport: ViewportSize,
    ): Pair<Float, Float> {
        val scaledWidth = baseSize.width * targetScale
        val scaledHeight = baseSize.height * targetScale
        val desiredLeft = (viewport.width * HALF) - (target.centerX * scaledWidth)
        val desiredTop = (viewport.height * HALF) - (target.centerY * scaledHeight)
        val clampedLeft = clampOrigin(desiredLeft, scaledWidth, viewport.width)
        val clampedTop = clampOrigin(desiredTop, scaledHeight, viewport.height)
        return clampedLeft to clampedTop
    }

    fun isNearEqual(a: NormalizedViewport, b: NormalizedViewport): Boolean =
        abs(a.relativeScale - b.relativeScale) <= SCALE_EPSILON &&
            abs(a.centerX - b.centerX) <= CENTER_EPSILON &&
            abs(a.centerY - b.centerY) <= CENTER_EPSILON

    private fun clampOrigin(desiredOrigin: Float, scaledLength: Float, viewportLength: Float): Float =
        if (scaledLength <= viewportLength) {
            (viewportLength - scaledLength) * HALF
        } else {
            desiredOrigin.coerceIn(viewportLength - scaledLength, 0f)
        }
}
