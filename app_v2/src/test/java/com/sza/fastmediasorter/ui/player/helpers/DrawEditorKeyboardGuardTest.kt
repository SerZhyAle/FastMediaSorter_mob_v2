package com.sza.fastmediasorter.ui.player.helpers

import com.sza.fastmediasorter.core.input.KeyBindingManager
import com.sza.fastmediasorter.domain.input.CommandId
import com.sza.fastmediasorter.domain.model.MediaType
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** S5154: what the open draw editor refuses, what still passes, and that a closed one changes nothing. */
class DrawEditorKeyboardGuardTest {

    private val delegate = mockk<PlayerKeyboardHandler.PlayerKeyboardCallback>(relaxed = true)
    private var drawing = true
    private var refusals = 0
    private val guard = DrawEditorKeyboardGuard(delegate, isDrawing = { drawing }, onRefused = { refusals++ })

    @Test
    fun `file steps, file commands and view changes are refused while drawing`() {
        val commands = listOf(
            { guard.onNextFile() },
            { guard.onPreviousFile() },
            { guard.onNavigationScroll(1f) },
            { guard.onToggleSlideshow() },
            { guard.onDeleteFile() },
            { guard.onShowRenameDialog() },
            { guard.onShowEditDialog() },
            { guard.onToggleCopyPanel() },
            { guard.onToggleMovePanel() },
            { guard.onSaveCurrent() },
            { guard.onUndoOperation() },
            { guard.onToggleCommandPanel() },
            { guard.onShowContextMenu() },
            { guard.onToggleFullscreen() },
            { guard.onToggleRotationSensor() },
        )

        commands.forEach { it() }

        assertEquals(commands.size, refusals)
        verify { delegate wasNot Called }
    }

    @Test
    fun `a refused command with a result reports the key as handled`() {
        val commands = listOf(
            { guard.onStepFiles(10) },
            { guard.onEdgeFile(last = true) },
            { guard.onRandomFile() },
            { guard.onShowFileGrid() },
            { guard.onShowFileList() },
            { guard.onShowFileNumber() },
            { guard.onStartSlideshow(random = false) },
            { guard.onMoveToSlot(1) },
            { guard.onCopyToSlot(1) },
            { guard.onRotateContent(clockwise = true) },
            { guard.onZoom(ZoomAction.IN) },
            { guard.onZoomAt(2f, 0f, 0f) },
        )

        commands.forEach { assertTrue(it()) }

        assertEquals(commands.size, refusals)
        verify { delegate wasNot Called }
    }

    @Test
    fun `exit, help, info and favourite still reach the host while drawing`() {
        guard.onExitPlayer()
        guard.onShowHelp()
        guard.onShowFileInfo()
        guard.onToggleFavourite()

        verify(exactly = 1) { delegate.onExitPlayer() }
        verify(exactly = 1) { delegate.onShowHelp() }
        verify(exactly = 1) { delegate.onShowFileInfo() }
        verify(exactly = 1) { delegate.onToggleFavourite() }
        assertEquals(0, refusals)
    }

    @Test
    fun `a closed editor passes commands and their results through`() {
        drawing = false
        every { delegate.onStepFiles(10) } returns false

        guard.onNextFile()
        guard.onDeleteFile()
        assertFalse(guard.onStepFiles(10))

        verify(exactly = 1) { delegate.onNextFile() }
        verify(exactly = 1) { delegate.onDeleteFile() }
        assertEquals(0, refusals)
    }

    @Test
    fun `next file and delete keys on a still image stop at the guard`() {
        every { delegate.getCurrentMediaType() } returns MediaType.IMAGE
        val handler = PlayerKeyboardHandler(guard, mockk<KeyBindingManager>(relaxed = true))

        assertTrue(handler.handleCommand(CommandId.NEXT_FILE))
        assertTrue(handler.handleCommand(CommandId.DELETE))

        verify(exactly = 0) { delegate.onNextFile() }
        verify(exactly = 0) { delegate.onDeleteFile() }
        assertEquals(2, refusals)
    }
}
