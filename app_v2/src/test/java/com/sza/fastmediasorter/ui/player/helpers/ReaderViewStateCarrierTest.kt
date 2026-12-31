package com.sza.fastmediasorter.ui.player.helpers

import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderViewStateCarrierTest {

    @Test
    fun `every view the outgoing tree had keeps its visibility`() {
        val outgoing = mapOf(FIRST_ID to VISIBLE, SECOND_ID to GONE)
        val fresh = mutableMapOf(FIRST_ID to GONE, SECOND_ID to VISIBLE)

        ReaderViewStateCarrier.carryVisibility(
            ids = intArrayOf(FIRST_ID, SECOND_ID),
            read = outgoing::get,
            write = fresh::set,
        )

        assertEquals(outgoing, fresh)
    }

    @Test
    fun `a view absent from the outgoing tree is left as the fresh layout declares it`() {
        val fresh = mutableMapOf(FIRST_ID to GONE)

        ReaderViewStateCarrier.carryVisibility(
            ids = intArrayOf(FIRST_ID),
            read = { null },
            write = fresh::set,
        )

        assertEquals(mapOf(FIRST_ID to GONE), fresh)
    }

    private companion object {
        const val FIRST_ID = 1
        const val SECOND_ID = 2
        const val VISIBLE = 0
        const val GONE = 8
    }
}
