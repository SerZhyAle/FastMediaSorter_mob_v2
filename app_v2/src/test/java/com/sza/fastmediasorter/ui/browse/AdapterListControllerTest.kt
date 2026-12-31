package com.sza.fastmediasorter.ui.browse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdapterListControllerTest {

    private companion object {
        const val THRESHOLD = 4
        const val LARGE_COUNT = 100
        const val SMALL_COUNT = 3
        const val SHRUNK_COUNT = 2
        const val VIEWPORT_START = 40
        const val VIEWPORT_END = 48
        const val EXPECTED_REBIND_START = 20
        const val EXPECTED_REBIND_COUNT = 49
    }

    private var differList: List<String> = emptyList()
    private val differSubmissions = mutableListOf<List<String>?>()
    private val insertedOps = mutableListOf<Pair<Int, Int>>()
    private val removedOps = mutableListOf<Pair<Int, Int>>()
    private val changedOps = mutableListOf<Triple<Int, Int, Any?>>()
    private val listChanges = mutableListOf<Pair<List<String>, List<String>>>()
    private var visibleRange: IntRange? = VIEWPORT_START..VIEWPORT_END

    private fun createController(
        syncDiffer: Boolean = true,
    ): AdapterListController<String> = AdapterListController(
        diffSubmitter = { list, callback ->
            differSubmissions.add(list)
            if (syncDiffer || list == null) {
                differList = list ?: emptyList()
                callback?.run()
            }
        },
        diffCurrentList = { differList },
        visibleRangeProvider = { visibleRange },
        onRangeInserted = { pos, count -> insertedOps.add(pos to count) },
        onRangeRemoved = { pos, count -> removedOps.add(pos to count) },
        onRangeChanged = { pos, count, payload -> changedOps.add(Triple(pos, count, payload)) },
        onListChanged = { prev, curr -> listChanges.add(prev to curr) },
        largeListThreshold = THRESHOLD,
    )

    private fun items(prefix: String, count: Int): List<String> =
        (1..count).map { "$prefix-$it" }

    @Test
    fun `small list uses differ without direct range ops`() {
        val controller = createController()
        var committed = false

        controller.submitList(items("a", SMALL_COUNT)) { committed = true }

        assertFalse(controller.isDirectMode)
        assertTrue(insertedOps.isEmpty())
        assertTrue(removedOps.isEmpty())
        assertTrue(changedOps.isEmpty())
        assertEquals(SMALL_COUNT, controller.itemCount)
        assertEquals(1, listChanges.size)
        assertTrue(committed)
    }

    @Test
    fun `initial large list bypasses differ and emits single range insert`() {
        val controller = createController()
        var committed = false
        val large = items("big", LARGE_COUNT)

        controller.submitList(large) { committed = true }

        assertTrue(controller.isDirectMode)
        assertEquals(listOf(0 to LARGE_COUNT), insertedOps)
        assertTrue(removedOps.isEmpty())
        assertTrue(changedOps.isEmpty())
        assertEquals(LARGE_COUNT, controller.itemCount)
        assertEquals("big-1", controller.getItem(0))
        assertEquals(listOf<List<String>?>(null), differSubmissions)
        assertEquals(1, listChanges.size)
        assertTrue(committed)
    }

    @Test
    fun `replacing large list with same size rebinds only viewport window`() {
        val controller = createController()
        val unsorted = items("u", LARGE_COUNT)
        val sorted = items("s", LARGE_COUNT)

        controller.submitList(unsorted)
        differSubmissions.clear()
        insertedOps.clear()
        changedOps.clear()

        controller.submitList(sorted)

        assertTrue(controller.isDirectMode)
        assertTrue(differSubmissions.isEmpty())
        assertTrue(insertedOps.isEmpty())
        assertTrue(removedOps.isEmpty())
        assertEquals(listOf(Triple(EXPECTED_REBIND_START, EXPECTED_REBIND_COUNT, null)), changedOps)
        assertEquals(sorted, controller.currentList)
    }

    @Test
    fun `same list reference in direct mode runs commit callback without re-notifying`() {
        val controller = createController()
        val large = items("same", LARGE_COUNT)
        var secondCommit = false

        controller.submitList(large)
        insertedOps.clear()
        changedOps.clear()

        controller.submitList(large) { secondCommit = true }

        assertTrue(insertedOps.isEmpty())
        assertTrue(changedOps.isEmpty())
        assertTrue(secondCommit)
    }

    @Test
    fun `switching from in-flight small diff to large list suppresses stale differ events`() {
        val controller = createController(syncDiffer = false)
        controller.submitList(items("small", SMALL_COUNT))
        assertTrue(controller.shouldForwardDifferEvent())

        controller.submitList(items("large", LARGE_COUNT))

        assertTrue(controller.isDirectMode)
        assertFalse(controller.shouldForwardDifferEvent())
        assertEquals(null, differSubmissions.last())
    }

    @Test
    fun `narrowing from large list to small list and updating again cleanly returns to differ`() {
        val controller = createController()
        val large = items("big", LARGE_COUNT)
        val narrowed = items("narrow", SMALL_COUNT)
        val refined = items("narrow", SHRUNK_COUNT)

        controller.submitList(large)
        insertedOps.clear()
        removedOps.clear()
        changedOps.clear()

        // Large -> narrowed still uses direct replace because oldSize > threshold.
        controller.submitList(narrowed)
        assertTrue(controller.isDirectMode)
        assertEquals(listOf(SMALL_COUNT to (LARGE_COUNT - SMALL_COUNT)), removedOps)
        assertEquals(listOf(Triple(0, SMALL_COUNT, null)), changedOps)

        // Next update has both oldSize and newSize <= threshold -> seeds differ and leaves direct mode.
        differSubmissions.clear()
        removedOps.clear()
        changedOps.clear()
        controller.submitList(refined)

        assertFalse(controller.isDirectMode)
        assertTrue(removedOps.isEmpty())
        assertTrue(changedOps.isEmpty())
        assertEquals(listOf<List<String>?>(null, narrowed, refined), differSubmissions)
        assertEquals(refined, controller.currentList)
    }

    @Test
    fun `notifyChangedRuns uses viewport window when flipped rows exceed threshold`() {
        val controller = createController()
        controller.submitList(items("row", LARGE_COUNT))
        changedOps.clear()

        controller.notifyChangedRuns("PAYLOAD_SEL") { true }

        assertEquals(listOf(Triple(EXPECTED_REBIND_START, EXPECTED_REBIND_COUNT, "PAYLOAD_SEL")), changedOps)
    }
}
