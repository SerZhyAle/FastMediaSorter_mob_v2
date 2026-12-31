package com.sza.fastmediasorter.ui.player

import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.MediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchZoneConfigTest {

    @Test
    fun `default AppSettings disables 9-zone grid for safe fullscreen center tap`() {
        assertFalse(AppSettings().nineZoneGridEnabled)
    }

    @Test
    fun `3-zone fullscreen image center tap opens controls safely instead of move`() {
        assertEquals(
            TouchZoneAction.COMMAND_PANEL,
            TouchZoneConfig.get3ZoneFullscreenTapAction(0.50f, TouchZoneMap.REG_3100)
        )
        assertTrue(TouchZoneConfig.isThreeZoneImageCenterTap(0.50f, TouchZoneMap.REG_3100))
    }

    @Test
    fun `3-zone fullscreen image left and right zones keep previous and next navigation`() {
        assertEquals(
            TouchZoneAction.COMMAND_PANEL,
            TouchZoneConfig.get3ZoneFullscreenTapAction(0.04f, TouchZoneMap.REG_3100)
        )
        assertEquals(
            TouchZoneAction.PREVIOUS,
            TouchZoneConfig.get3ZoneFullscreenTapAction(0.15f, TouchZoneMap.REG_3100)
        )
        assertEquals(
            TouchZoneAction.NEXT,
            TouchZoneConfig.get3ZoneFullscreenTapAction(0.85f, TouchZoneMap.REG_3100)
        )
        assertFalse(TouchZoneConfig.isThreeZoneImageCenterTap(0.15f, TouchZoneMap.REG_3100))
        assertFalse(TouchZoneConfig.isThreeZoneImageCenterTap(0.85f, TouchZoneMap.REG_3100))
    }

    @Test
    fun `3-zone fullscreen video center tap stays pause resume`() {
        assertEquals(
            TouchZoneAction.PAUSE_RESUME,
            TouchZoneConfig.get3ZoneFullscreenTapAction(0.50f, TouchZoneMap.REG_375)
        )
        assertFalse(TouchZoneConfig.isThreeZoneImageCenterTap(0.50f, TouchZoneMap.REG_375))
    }

    @Test
    fun `9-zone grid remains available when explicitly enabled`() {
        assertEquals(
            TouchZoneMap.REG_9100,
            TouchZoneConfig.getZoneMapForMediaType(MediaType.IMAGE, isFullscreen = true, nineZoneGridEnabled = true)
        )
        assertEquals(
            TouchZoneMap.REG_3100,
            TouchZoneConfig.getZoneMapForMediaType(MediaType.IMAGE, isFullscreen = true, nineZoneGridEnabled = false)
        )
    }
}
