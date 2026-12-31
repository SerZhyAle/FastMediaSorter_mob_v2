package com.sza.fastmediasorter.wear.ui.common

import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies the host-visible [WearCaptionScale] and [WearCaptionGroup] contracts delegated to
 * `com.sza.ui:wear-kit-core`. Internal break/settle helpers (`breaksMidWord`, `captionSettled`) are
 * covered by the library's own `WearCaptionScaleTest`.
 */
class WearCaptionScaleTest {

    @Test
    fun `steps down by one from the ceiling`() {
        val next = WearCaptionScale.nextSmaller(WearCaptionScale.Ceiling)
        assertEquals(15f, next?.value)
    }

    @Test
    fun `the floor is the smallest size the Wear review allows for essential text`() {
        assertEquals(WO_V14_MIN_ESSENTIAL_SP, WearCaptionScale.Floor.value, EXACT)
    }

    @Test
    fun `answers null at the floor`() {
        assertNull(WearCaptionScale.nextSmaller(WearCaptionScale.Floor))
    }

    @Test
    fun `never answers below the floor from any starting size`() {
        var current = WearCaptionScale.Ceiling
        while (true) {
            val next = WearCaptionScale.nextSmaller(current) ?: break
            assertTrue(
                "stepped below the floor: ${next.value}",
                next.value >= WearCaptionScale.Floor.value
            )
            current = next
        }
    }

    @Test
    fun `answers null for a size already below the floor`() {
        assertNull(WearCaptionScale.nextSmaller(1f.sp))
    }

    @Test
    fun `terminates in a finite number of steps from the ceiling`() {
        var current = WearCaptionScale.nextSmaller(WearCaptionScale.Ceiling)
        var steps = 0
        while (current != null) {
            current = WearCaptionScale.nextSmaller(current)
            steps++
            assertTrue("step function did not terminate", steps <= MAX_EXPECTED_STEPS)
        }
        assertTrue("expected at least one step below the ceiling", steps > 0)
    }

    @Test
    fun `a caption group starts at the ceiling`() {
        assertEquals(WearCaptionScale.Ceiling.value, WearCaptionGroup().size.value, EXACT)
    }

    @Test
    fun `a smaller report lowers the group size`() {
        val group = WearCaptionGroup()
        group.lowerTo(14f.sp)
        assertEquals(14f, group.size.value, EXACT)
    }

    @Test
    fun `a larger report leaves the group size alone`() {
        val group = WearCaptionGroup()
        group.lowerTo(13f.sp)
        group.lowerTo(15f.sp)
        assertEquals(13f, group.size.value, EXACT)
    }

    @Test
    fun `two reports settle on the smaller one in either order`() {
        val first = WearCaptionGroup().apply {
            lowerTo(15f.sp)
            lowerTo(13f.sp)
        }
        val second = WearCaptionGroup().apply {
            lowerTo(13f.sp)
            lowerTo(15f.sp)
        }
        assertEquals(13f, first.size.value, EXACT)
        assertEquals(13f, second.size.value, EXACT)
    }

    private companion object {
        const val MAX_EXPECTED_STEPS = 100
        const val WO_V14_MIN_ESSENTIAL_SP = 12f
        const val EXACT = 0f
    }
}
