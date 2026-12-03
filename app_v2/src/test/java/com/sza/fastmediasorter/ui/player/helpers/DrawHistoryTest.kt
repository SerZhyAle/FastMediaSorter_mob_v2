package com.sza.fastmediasorter.ui.player.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** S5124: the draw session history behind undo, redo and the unsaved-close question. */
class DrawHistoryTest {

    private val history = DrawHistory<String>()
    private val baseSwaps = mutableListOf<String>()

    @Test
    fun `redo returns undone items in their original order`() {
        history.add("a")
        history.add("b")

        history.undoAll()
        history.redo()
        history.redo()

        assertEquals(listOf("a", "b"), history.items)
        assertFalse(history.canRedo)
    }

    @Test
    fun `a new item drops the redo stack`() {
        history.add("a")
        history.undo()

        history.add("b")

        assertFalse(history.canRedo)
        assertFalse(history.redo())
    }

    @Test
    fun `undoing back to the saved state is clean`() {
        history.add("a")
        history.markSaved()

        history.add("b")
        assertTrue(history.isDirty)
        history.undo()

        assertFalse(history.isDirty)
        history.undo()
        assertTrue(history.isDirty)
    }

    @Test
    fun `crop is reverted and reapplied through the host hooks`() {
        history.add("a")
        history.markSaved()
        crop()
        assertTrue(history.isDirty)

        history.undo()

        assertEquals(listOf("a"), history.items)
        assertFalse(history.isDirty)
        history.redo()
        assertEquals(emptyList<String>(), history.items)
        assertEquals(listOf("restore", "reapply"), baseSwaps)
        assertTrue(history.isDirty)
    }

    @Test
    fun `the first annotation after a crop fixes it`() {
        crop()
        history.add("a")

        history.undo()

        assertFalse(history.canUndo)
        assertEquals(emptyList<String>(), baseSwaps)
    }

    private fun crop() {
        history.crop(restoreBase = { baseSwaps.add("restore") }, reapplyBase = { baseSwaps.add("reapply") })
    }
}
