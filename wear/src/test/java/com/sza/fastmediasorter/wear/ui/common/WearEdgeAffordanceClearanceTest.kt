package com.sza.fastmediasorter.wear.ui.common

import androidx.compose.ui.unit.dp
import com.sza.fastmediasorter.wear.domain.model.WearViewMode
import com.sza.fastmediasorter.wear.util.GridColumnFit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies horizontal edge-button clearance and resulting list row widths across round and square
 * watch profiles (S4986).
 */
class WearEdgeAffordanceClearanceTest {

    @Test
    fun `store rim inset produces clearance past drawn 24 dp glyph plus gap`() {
        val clearance = wearEdgeAffordanceClearance(STORE_RIM_INSET_DP.dp)
        assertEquals(EXPECTED_STORE_CLEARANCE_DP.dp, clearance)
        assertTrue(clearance > STORE_RIM_INSET_DP.dp + WearBackAffordanceGlyphSize)
    }

    @Test
    fun `original rim inset produces clearance past flush 24 dp glyph plus gap`() {
        val clearance = wearEdgeAffordanceClearance(ORIGINAL_RIM_INSET_DP.dp)
        assertEquals(EXPECTED_ORIGINAL_CLEARANCE_DP.dp, clearance)
        assertTrue(clearance > ORIGINAL_RIM_INSET_DP.dp + WearBackAffordanceGlyphSize)
    }

    @Test
    fun `scrolling list inset clears edge buttons on small, large, xl round and square watches`() {
        val edgeClearance = wearEdgeAffordanceClearance(STORE_RIM_INSET_DP.dp)
        val profiles = listOf(
            SMALL_ROUND_UNIFORM_INSET_DP,
            LARGE_ROUND_UNIFORM_INSET_DP,
            XL_ROUND_UNIFORM_INSET_DP,
            SQUARE_UNIFORM_INSET_DP
        )
        for (uniformInset in profiles) {
            val horizontal = wearListHorizontalInset(
                screenHorizontalInset = uniformInset.dp,
                edgeClearance = edgeClearance
            )
            assertEquals(edgeClearance, horizontal)
        }
    }

    @Test
    fun `wider screen uniform inset still wins when larger than edge clearance`() {
        val edgeClearance = wearEdgeAffordanceClearance(STORE_RIM_INSET_DP.dp)
        val horizontal = wearListHorizontalInset(
            screenHorizontalInset = WIDE_SCREEN_UNIFORM_INSET_DP.dp,
            edgeClearance = edgeClearance
        )
        assertEquals(WIDE_SCREEN_UNIFORM_INSET_DP.dp, horizontal)
    }

    @Test
    fun `grid column fit on cleared row width preserves 48 dp cells on both watch sizes`() {
        val edgeClearance = wearEdgeAffordanceClearance(STORE_RIM_INSET_DP.dp)
        val smallRowWidth = SMALL_ROUND_WIDTH_DP - (edgeClearance.value * SIDES_COUNT).toInt()
        val largeRowWidth = LARGE_ROUND_WIDTH_DP - (edgeClearance.value * SIDES_COUNT).toInt()
        val xlRowWidth = XL_ROUND_WIDTH_DP - (edgeClearance.value * SIDES_COUNT).toInt()

        val smallCols = GridColumnFit.columnsFor(WearViewMode.GRID_3, smallRowWidth)
        val largeCols = GridColumnFit.columnsFor(WearViewMode.GRID_3, largeRowWidth)
        val xlCols = GridColumnFit.columnsFor(WearViewMode.GRID_3, xlRowWidth)

        assertEquals(TWO_COLUMNS, smallCols)
        assertEquals(THREE_COLUMNS, largeCols)
        assertEquals(THREE_COLUMNS, xlCols)

        val smallCell = (smallRowWidth - GridColumnFit.DEFAULT_GAP_DP * (smallCols - 1)) / smallCols
        val largeCell = (largeRowWidth - GridColumnFit.DEFAULT_GAP_DP * (largeCols - 1)) / largeCols
        assertTrue("smallCell=$smallCell", smallCell >= GridColumnFit.DEFAULT_MIN_TARGET_DP)
        assertTrue("largeCell=$largeCell", largeCell >= GridColumnFit.DEFAULT_MIN_TARGET_DP)
    }

    private companion object {
        const val STORE_RIM_INSET_DP = 4f
        const val ORIGINAL_RIM_INSET_DP = 0f
        const val EXPECTED_STORE_CLEARANCE_DP = 30f
        const val EXPECTED_ORIGINAL_CLEARANCE_DP = 26f
        const val SMALL_ROUND_UNIFORM_INSET_DP = 19.2f
        const val LARGE_ROUND_UNIFORM_INSET_DP = 22.7f
        const val XL_ROUND_UNIFORM_INSET_DP = 24.0f
        const val SQUARE_UNIFORM_INSET_DP = 4.0f
        const val WIDE_SCREEN_UNIFORM_INSET_DP = 34.0f
        const val SMALL_ROUND_WIDTH_DP = 192
        const val LARGE_ROUND_WIDTH_DP = 227
        const val XL_ROUND_WIDTH_DP = 240
        const val SIDES_COUNT = 2
        const val TWO_COLUMNS = 2
        const val THREE_COLUMNS = 3
    }
}
