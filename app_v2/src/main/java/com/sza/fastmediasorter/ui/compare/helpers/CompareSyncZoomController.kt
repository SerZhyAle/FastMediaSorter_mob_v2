package com.sza.fastmediasorter.ui.compare.helpers

import android.graphics.Matrix
import com.github.chrisbanes.photoview.PhotoView
import com.sza.fastmediasorter.domain.compare.ComparePaneSlot

/**
 * Synchronizes pan and zoom gestures across two [PhotoView] panes.
 * Preserves any manual alignment offset captured when the user unlocks sync, aligns shifted shots,
 * and re-locks sync.
 */
class CompareSyncZoomController(
    private val firstView: PhotoView,
    private val secondView: PhotoView,
) {
    private var syncEnabled = true
    private var isSyncing = false
    private var firstReady = false
    private var secondReady = false
    private var firstToSecondOffset = SyncAlignmentOffset.IDENTITY
    private var secondToFirstOffset = SyncAlignmentOffset.IDENTITY
    private val reusableMatrix = Matrix()

    init {
        firstView.maximumScale = MAX_COMPARE_SCALE
        secondView.maximumScale = MAX_COMPARE_SCALE
        firstView.setOnMatrixChangeListener {
            onPaneMatrixChanged(ComparePaneSlot.FIRST)
        }
        secondView.setOnMatrixChangeListener {
            onPaneMatrixChanged(ComparePaneSlot.SECOND)
        }
    }

    fun markReady(slot: ComparePaneSlot, ready: Boolean) {
        if (slot == ComparePaneSlot.FIRST) {
            firstReady = ready
        } else {
            secondReady = ready
        }
        if (!ready) {
            firstToSecondOffset = SyncAlignmentOffset.IDENTITY
            secondToFirstOffset = SyncAlignmentOffset.IDENTITY
        }
    }

    fun setSyncEnabled(enabled: Boolean) {
        if (syncEnabled == enabled) return
        syncEnabled = enabled
        if (enabled && firstReady && secondReady) {
            val firstVp = readViewport(firstView)
            val secondVp = readViewport(secondView)
            if (firstVp != null && secondVp != null) {
                firstToSecondOffset = CompareSyncZoomMath.captureOffset(firstVp, secondVp)
                secondToFirstOffset = CompareSyncZoomMath.captureOffset(secondVp, firstVp)
            }
        }
    }

    fun resetZoom() {
        isSyncing = true
        try {
            firstToSecondOffset = SyncAlignmentOffset.IDENTITY
            secondToFirstOffset = SyncAlignmentOffset.IDENTITY
            firstView.setScale(firstView.minimumScale, false)
            secondView.setScale(secondView.minimumScale, false)
        } finally {
            isSyncing = false
        }
    }

    fun release() {
        firstView.setOnMatrixChangeListener(null)
        secondView.setOnMatrixChangeListener(null)
    }

    private val bothPanesReady: Boolean
        get() = firstReady && secondReady

    private val canSyncNow: Boolean
        get() = syncEnabled && !isSyncing && bothPanesReady

    private fun onPaneMatrixChanged(sourceSlot: ComparePaneSlot) {
        if (!canSyncNow) return
        val (sourceView, targetView, offset) = if (sourceSlot == ComparePaneSlot.FIRST) {
            Triple(firstView, secondView, firstToSecondOffset)
        } else {
            Triple(secondView, firstView, secondToFirstOffset)
        }
        val sourceVp = readViewport(sourceView)
        val currentTargetVp = readViewport(targetView)
        if (sourceVp != null && currentTargetVp != null) {
            val desiredTargetVp = CompareSyncZoomMath.applyToTarget(
                source = sourceVp,
                offset = offset,
                targetMinScale = targetView.minimumScale,
                targetMaxScale = targetView.maximumScale,
            )
            if (!CompareSyncZoomMath.isNearEqual(currentTargetVp, desiredTargetVp)) {
                applyViewport(targetView, desiredTargetVp)
            }
        }
    }

    private fun applyViewport(targetView: PhotoView, desired: NormalizedViewport) {
        val viewWidth = targetView.width.toFloat()
        val viewHeight = targetView.height.toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f) return

        isSyncing = true
        try {
            val targetScale = (desired.relativeScale * targetView.minimumScale)
                .coerceIn(targetView.minimumScale, targetView.maximumScale)
            targetView.setScale(targetScale, viewWidth * HALF, viewHeight * HALF, false)
            val rectAfterScale = targetView.displayRect ?: return
            val baseWidth = rectAfterScale.width() / targetScale.coerceAtLeast(MIN_SCALE_FLOOR)
            val baseHeight = rectAfterScale.height() / targetScale.coerceAtLeast(MIN_SCALE_FLOOR)
            val (targetLeft, targetTop) = CompareSyncZoomMath.targetTranslation(
                target = desired,
                baseSize = ViewportSize(baseWidth, baseHeight),
                targetScale = targetScale,
                viewport = ViewportSize(viewWidth, viewHeight),
            )
            val dx = targetLeft - rectAfterScale.left
            val dy = targetTop - rectAfterScale.top
            targetView.getSuppMatrix(reusableMatrix)
            reusableMatrix.postTranslate(dx, dy)
            targetView.setDisplayMatrix(reusableMatrix)
        } finally {
            isSyncing = false
        }
    }

    private fun readViewport(photoView: PhotoView): NormalizedViewport? {
        val rect = photoView.displayRect ?: return null
        return CompareSyncZoomMath.toNormalizedViewport(
            displayRect = DisplayRectBounds(rect.left, rect.top, rect.width(), rect.height()),
            viewport = ViewportSize(photoView.width.toFloat(), photoView.height.toFloat()),
            scale = photoView.scale,
            minScale = photoView.minimumScale,
        )
    }

    private companion object {
        const val MAX_COMPARE_SCALE = 8f
        const val HALF = 0.5f
        const val MIN_SCALE_FLOOR = 0.01f
    }
}
