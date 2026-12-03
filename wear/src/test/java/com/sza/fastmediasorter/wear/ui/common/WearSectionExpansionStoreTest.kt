package com.sza.fastmediasorter.wear.ui.common

import com.sza.fastmediasorter.wear.domain.repository.WearSectionExpansionRepository
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WearSectionExpansionStoreTest {

    private val store = WearSectionExpansionStore()

    @Test
    fun `group is collapsed when it was never touched`() {
        assertFalse(store.isExpanded(SCREEN, FIRST_GROUP))
    }

    @Test
    fun `toggle opens a group and toggling again closes it`() {
        store.toggle(SCREEN, FIRST_GROUP)
        assertTrue(store.isExpanded(SCREEN, FIRST_GROUP))

        store.toggle(SCREEN, FIRST_GROUP)
        assertFalse(store.isExpanded(SCREEN, FIRST_GROUP))
    }

    @Test
    fun `groups of one screen are independent of each other`() {
        store.toggle(SCREEN, FIRST_GROUP)

        assertTrue(store.isExpanded(SCREEN, FIRST_GROUP))
        assertFalse(store.isExpanded(SCREEN, SECOND_GROUP))
    }

    @Test
    fun `two screens sharing a group id do not share its state`() {
        store.toggle(SCREEN, FIRST_GROUP)

        assertFalse(store.isExpanded(OTHER_SCREEN, FIRST_GROUP))
    }

    @Test
    fun `clear forgets one screen and leaves the other alone`() {
        store.toggle(SCREEN, FIRST_GROUP)
        store.toggle(OTHER_SCREEN, FIRST_GROUP)

        store.clear(SCREEN)

        assertFalse(store.isExpanded(SCREEN, FIRST_GROUP))
        assertTrue(store.isExpanded(OTHER_SCREEN, FIRST_GROUP))
    }

    @Test
    fun `an opened group survives a new store over the same memory`() {
        val memory = FakeMemory()
        WearSectionExpansionStore(memory).toggle(SCREEN, FIRST_GROUP)

        assertTrue(WearSectionExpansionStore(memory).isExpanded(SCREEN, FIRST_GROUP))
    }

    @Test
    fun `clear forgets the remembered choice too`() {
        val memory = FakeMemory()
        val first = WearSectionExpansionStore(memory)
        first.toggle(SCREEN, FIRST_GROUP)
        first.clear(SCREEN)

        assertFalse(WearSectionExpansionStore(memory).isExpanded(SCREEN, FIRST_GROUP))
    }

    private class FakeMemory : WearSectionExpansionRepository {
        private val open = mutableSetOf<Pair<String, Int>>()

        override fun isExpanded(screenKey: String, id: Int): Boolean = screenKey to id in open

        override fun setExpanded(screenKey: String, id: Int, expanded: Boolean) {
            if (expanded) open += screenKey to id else open -= screenKey to id
        }

        override fun forget(screenKey: String) {
            open.removeAll { it.first == screenKey }
        }
    }

    private companion object {
        const val SCREEN = "apps/systeminfo"
        const val OTHER_SCREEN = "apps/other"
        const val FIRST_GROUP = 101
        const val SECOND_GROUP = 202
    }
}
