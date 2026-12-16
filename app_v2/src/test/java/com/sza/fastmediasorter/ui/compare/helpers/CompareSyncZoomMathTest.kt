package com.sza.fastmediasorter.ui.compare.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompareSyncZoomMathTest {

    @Test
    fun `toNormalizedViewport computes centered viewport at default zoom`() {
        val vp = CompareSyncZoomMath.toNormalizedViewport(
            displayRect = DisplayRectBounds(left = 0f, top = 0f, width = 1000f, height = 500f),
            viewport = ViewportSize(width = 1000f, height = 500f),
            scale = 1f,
            minScale = 1f,
        )
        assertNotNull(vp)
        assertEquals(1f, vp!!.relativeScale, 0.001f)
        assertEquals(0.5f, vp.centerX, 0.001f)
        assertEquals(0.5f, vp.centerY, 0.001f)
    }

    @Test
    fun `captureOffset preserves shifted alignment when re-locking sync`() {
        val source = NormalizedViewport(relativeScale = 2f, centerX = 0.4f, centerY = 0.5f)
        val target = NormalizedViewport(relativeScale = 2.5f, centerX = 0.55f, centerY = 0.45f)
        val offset = CompareSyncZoomMath.captureOffset(source, target)

        val zoomedSource = NormalizedViewport(relativeScale = 4f, centerX = 0.3f, centerY = 0.6f)
        val applied = CompareSyncZoomMath.applyToTarget(
            source = zoomedSource,
            offset = offset,
            targetMinScale = 1f,
            targetMaxScale = 10f,
        )
        assertEquals(5f, applied.relativeScale, 0.01f)
        assertEquals(0.45f, applied.centerX, 0.001f)
        assertEquals(0.55f, applied.centerY, 0.001f)
    }

    @Test
    fun `applyToTarget clamps zoom to target bounds`() {
        val source = NormalizedViewport(relativeScale = 10f, centerX = 0.9f, centerY = 0.9f)
        val applied = CompareSyncZoomMath.applyToTarget(
            source = source,
            offset = SyncAlignmentOffset.IDENTITY,
            targetMinScale = 1f,
            targetMaxScale = 5f,
        )
        assertEquals(5f, applied.relativeScale, 0.001f)
    }

    @Test
    fun `isNearEqual distinguishes small jitter from real movement`() {
        val a = NormalizedViewport(2f, 0.5f, 0.5f)
        val b = NormalizedViewport(2.005f, 0.501f, 0.499f)
        val c = NormalizedViewport(2.2f, 0.5f, 0.5f)
        assertTrue(CompareSyncZoomMath.isNearEqual(a, b))
        assertFalse(CompareSyncZoomMath.isNearEqual(a, c))
    }
}
