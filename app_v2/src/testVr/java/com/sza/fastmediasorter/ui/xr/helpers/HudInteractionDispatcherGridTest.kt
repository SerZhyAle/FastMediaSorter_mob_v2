package com.sza.fastmediasorter.ui.xr.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HudInteractionDispatcherGridTest {

    private val renderer = HudCanvasRenderer()
    private val pressed = mutableListOf<String>()
    private val dispatcher = HudInteractionDispatcher(
        renderer,
        object : HudInteractionDispatcher.InteractionListener {
            override fun onPlayPauseClick() = record("play")
            override fun onNextClick() = record("next")
            override fun onPrevClick() = record("prev")
            override fun onVolumeChanged(volume: Float) = record("volume")
            override fun onDepthChanged(depth: Float) = record("depth")
            override fun onHoverStateChanged(isHovered: Boolean) = Unit
            override fun onHelpClick() = record("help")
            override fun onGridClick() = record("grid")
        },
    )

    private fun record(control: String) {
        pressed += control
    }

    private fun pressGridPlace() {
        val uvX = renderer.gridRect.centerX() / HudCanvasRenderer.WIDTH
        val uvY = 1f - renderer.gridRect.centerY() / HudCanvasRenderer.HEIGHT
        dispatcher.dispatch(uvX, uvY, isHover = true, isClick = true)
        dispatcher.dispatch(uvX, uvY, isHover = true, isClick = false)
    }

    @Test
    fun `the grid button answers once per press and nothing under it does`() {
        renderer.gridButtonVisible = true

        pressGridPlace()

        assertEquals(listOf("grid"), pressed)
    }

    @Test
    fun `a session without a grid does not answer at the place of the button`() {
        pressGridPlace()

        assertTrue(pressed.isEmpty())
    }

    @Test
    fun `the grid button keeps clear of help and of the seek band`() {
        assertTrue(renderer.gridRect.right < renderer.helpRect.left)
        assertTrue(renderer.gridRect.left > renderer.exitRect.right)
        assertTrue(renderer.gridRect.bottom < renderer.seekTrackRect.top)
    }
}
