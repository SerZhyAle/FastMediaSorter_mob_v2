package com.sza.fastmediasorter.ui.player.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlayerOrientationModeManagerTest {

    private val manager = PlayerOrientationModeManager()

    @Test
    fun `rotating back to portrait brings the command panel`() {
        val mode = manager.resolve(
            isLandscape = false,
            isDeviceRotation = true,
            followsDevice = true,
            isVisualMedia = true,
        )

        assertEquals(PlayerDisplayMode.COMMAND_PANEL, mode)
    }

    @Test
    fun `a running photo show keeps its mode through a rotation`() {
        val mode = manager.resolve(
            isLandscape = false,
            isDeviceRotation = true,
            followsDevice = true,
            isVisualMedia = true,
            isPhotoSlideshow = true,
        )

        assertNull(mode)
    }
}
