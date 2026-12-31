package com.sza.fastmediasorter.ui.launcher.helpers

import org.junit.Assert.assertEquals
import org.junit.Test

class LauncherPopupLiftTest {

    @Test
    fun `a menu that fits under its tile keeps the platform placement`() {
        assertEquals(0, popupLiftOffset(100, 200, contentHeight = 700, safeTop = 50, safeBottom = 1000))
    }

    @Test
    fun `a menu that fits above its tile keeps the platform placement`() {
        assertEquals(0, popupLiftOffset(800, 900, contentHeight = 700, safeTop = 50, safeBottom = 1000))
    }

    @Test
    fun `a menu that fits neither side ends at the bottom of the safe area`() {
        assertEquals(-300, popupLiftOffset(500, 600, contentHeight = 700, safeTop = 50, safeBottom = 1000))
    }

    @Test
    fun `a menu taller than the safe area starts at its top`() {
        assertEquals(-550, popupLiftOffset(500, 600, contentHeight = 1200, safeTop = 50, safeBottom = 1000))
    }
}
