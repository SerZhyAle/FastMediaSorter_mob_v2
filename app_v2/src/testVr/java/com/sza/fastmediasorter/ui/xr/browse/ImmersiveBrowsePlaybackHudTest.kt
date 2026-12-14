package com.sza.fastmediasorter.ui.xr.browse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImmersiveBrowsePlaybackHudTest {

    private val hud = ImmersiveBrowsePlaybackHud()

    private fun clickCenter(bounds: android.graphics.RectF) {
        val uvX = bounds.centerX() / ImmersiveBrowsePlaybackHud.STRIP_WIDTH
        val uvY = 1f - bounds.centerY() / ImmersiveBrowsePlaybackHud.STRIP_HEIGHT
        hud.dispatch(uvX = uvX, uvY = uvY, isHover = true, isClick = true)
    }

    @Test
    fun clicking_grid_hide_and_exit_buttons_fires_matching_actions() {
        hud.layout(isVideo = true)
        val fired = mutableListOf<ImmersiveBrowsePlaybackHud.Action>()
        hud.onAction = { fired += it }

        clickCenter(hud.gridBounds)
        hud.dispatch(uvX = 0f, uvY = 0f, isHover = false, isClick = false)
        clickCenter(hud.playPauseBounds)
        hud.dispatch(uvX = 0f, uvY = 0f, isHover = false, isClick = false)
        clickCenter(hud.hideBounds)
        hud.dispatch(uvX = 0f, uvY = 0f, isHover = false, isClick = false)
        clickCenter(hud.exitBounds)

        assertEquals(
            listOf(
                ImmersiveBrowsePlaybackHud.Action.BACK_TO_GRID,
                ImmersiveBrowsePlaybackHud.Action.PLAY_PAUSE,
                ImmersiveBrowsePlaybackHud.Action.HIDE,
                ImmersiveBrowsePlaybackHud.Action.EXIT,
            ),
            fired,
        )
    }

    @Test
    fun play_pause_bounds_stay_empty_for_image_items() {
        hud.layout(isVideo = false)

        assertTrue(hud.playPauseBounds.isEmpty)
    }

    @Test
    fun held_trigger_fires_action_only_once() {
        hud.layout(isVideo = true)
        var clicks = 0
        hud.onAction = { clicks++ }
        val uvX = hud.gridBounds.centerX() / ImmersiveBrowsePlaybackHud.STRIP_WIDTH
        val uvY = 1f - hud.gridBounds.centerY() / ImmersiveBrowsePlaybackHud.STRIP_HEIGHT

        repeat(3) {
            hud.dispatch(uvX = uvX, uvY = uvY, isHover = true, isClick = true)
        }

        assertEquals(1, clicks)
    }
}
