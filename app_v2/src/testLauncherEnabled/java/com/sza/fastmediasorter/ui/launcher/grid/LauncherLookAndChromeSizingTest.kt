package com.sza.fastmediasorter.ui.launcher.grid

import com.sza.fastmediasorter.domain.model.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherLookAndChromeSizingTest {

    @Test
    fun `shortcutLayoutSpec applies larger caption sizes and single-line clamp`() {
        val defaultSpec = LauncherGridGeometry.shortcutLayoutSpec(cellSizeDp = 120f)
        val largeSingle = LauncherGridGeometry.shortcutLayoutSpec(
            cellSizeDp = 120f,
            captionSize = AppSettings.LAUNCHER_CAPTION_SIZE_LARGE,
            singleLineCaptions = true,
        )
        val extraLarge = LauncherGridGeometry.shortcutLayoutSpec(
            cellSizeDp = 120f,
            captionSize = AppSettings.LAUNCHER_CAPTION_SIZE_EXTRA_LARGE,
            singleLineCaptions = true,
        )

        assertEquals(2, defaultSpec.labelMaxLines)
        assertEquals(1, largeSingle.labelMaxLines)
        assertTrue(largeSingle.labelTextSizeSp > defaultSpec.labelTextSizeSp)
        assertTrue(extraLarge.labelTextSizeSp > largeSingle.labelTextSizeSp)
        assertEquals(1, extraLarge.labelMaxLines)
    }

    @Test
    fun `chromeMetricsDp keeps phone at floor and scales TV car and tablet with desktop square`() {
        val phone = LauncherGridGeometry.chromeMetricsDp(windowWidthDp = 411f, densityFactor = 1.5f)
        assertEquals(40f, phone.iconSizeDp, 0.01f)
        assertEquals(6f, phone.itemSpacingDp, 0.01f)
        assertEquals(56f, phone.rowHeightDp, 0.01f)
        assertEquals(8f, phone.pageDotSizeDp, 0.01f)

        val tablet = LauncherGridGeometry.chromeMetricsDp(windowWidthDp = 1280f, densityFactor = 0.75f)
        assertTrue(tablet.iconSizeDp > 40f)
        assertTrue(tablet.itemSpacingDp > 6f)
        assertTrue(tablet.pageDotSizeDp > 8f)

        val tv = LauncherGridGeometry.chromeMetricsDp(
            windowWidthDp = 960f,
            densityFactor = 0.75f,
            strongFocusFrame = true,
        )
        assertTrue(tv.iconSizeDp > 40f)
        assertTrue(tv.pageDotSizeDp >= 12f)
        assertTrue(tv.pageDotMarginDp >= 6f)

        val car = LauncherGridGeometry.chromeMetricsDp(windowWidthDp = 1024f, densityFactor = 0.75f)
        assertTrue(car.iconSizeDp > 40f)
    }
}
