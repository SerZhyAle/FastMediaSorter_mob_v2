package com.sza.fastmediasorter.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import kotlin.random.Random

class PlaybackOrderRulesTest {

    @Test
    fun `loop list wraps in both directions`() {
        assertEquals(moveTo(0), next(PlaybackOrderMode.LOOP_LIST, index = LAST))
        assertEquals(moveTo(LAST), previous(PlaybackOrderMode.LOOP_LIST, index = 0))
    }

    @Test
    fun `play through stops at the end unless the viewer asks for the next file`() {
        assertEquals(moveTo(LAST), next(PlaybackOrderMode.PLAY_THROUGH, index = LAST - 1))
        assertEquals(PlaybackStep.Stop, next(PlaybackOrderMode.PLAY_THROUGH, index = LAST))
        assertEquals(moveTo(0), next(PlaybackOrderMode.PLAY_THROUGH, index = LAST, manual = true))
    }

    @Test
    fun `skipping the tail of a play through does not restart the list`() {
        val step = next(PlaybackOrderMode.PLAY_THROUGH, index = 1, isSkipped = { it > 1 })
        assertEquals(PlaybackStep.Stop, step)
    }

    @Test
    fun `repeat one holds the file unless the viewer asks for another one`() {
        assertEquals(PlaybackStep.Hold, next(PlaybackOrderMode.REPEAT_ONE, index = 1))
        assertEquals(PlaybackStep.Hold, previous(PlaybackOrderMode.REPEAT_ONE, index = 1))
        assertEquals(moveTo(2), next(PlaybackOrderMode.REPEAT_ONE, index = 1, manual = true))
        assertEquals(moveTo(0), previous(PlaybackOrderMode.REPEAT_ONE, index = 1, manual = true))
    }

    @Test
    fun `skipped files are passed over and an all skipped list changes nothing`() {
        assertEquals(moveTo(LAST), next(PlaybackOrderMode.LOOP_LIST, index = 0, isSkipped = { it in 1 until LAST }))
        assertEquals(PlaybackStep.NothingEligible, next(PlaybackOrderMode.LOOP_LIST, index = 0, isSkipped = { true }))
        assertEquals(
            PlaybackStep.NothingEligible,
            PlaybackOrderRules.previous(PlaybackOrderMode.LOOP_LIST, position(0), manual = true, isSkipped = { true }),
        )
    }

    @Test
    fun `shuffle follows its cycle and goes back along it`() {
        val cycle = listOf(2, 0, 3, 1)
        assertEquals(moveTo(3, cycle), next(PlaybackOrderMode.SHUFFLE, index = 0, cycle = cycle))
        assertEquals(moveTo(2, cycle), previous(PlaybackOrderMode.SHUFFLE, index = 0, cycle = cycle))
        assertEquals(moveTo(1, cycle), previous(PlaybackOrderMode.SHUFFLE, index = 2, cycle = cycle))
    }

    @Test
    fun `shuffle draws a fresh cycle at the seam and never repeats the file just shown`() {
        for (seed in 0 until DRAWS) {
            val step = PlaybackOrderRules.next(
                mode = PlaybackOrderMode.SHUFFLE,
                position = position(index = 1, cycle = listOf(2, 0, 3, 1)),
                manual = false,
                random = Random(seed),
            ) as PlaybackStep.MoveTo
            assertNotEquals("seed=$seed", 1, step.index)
            assertEquals("seed=$seed", step.shuffleCycle.first(), step.index)
            assertEquals("seed=$seed", (0 until SIZE).toList(), step.shuffleCycle.sorted())
        }
    }

    @Test
    fun `a single file moves onto itself`() {
        for (mode in listOf(PlaybackOrderMode.LOOP_LIST, PlaybackOrderMode.SHUFFLE)) {
            val step = PlaybackOrderRules.next(mode, PlaybackListPosition(index = 0, size = 1), manual = false)
            assertEquals(mode.name, 0, (step as PlaybackStep.MoveTo).index)
        }
    }

    private fun position(index: Int, cycle: List<Int> = emptyList()) =
        PlaybackListPosition(index = index, size = SIZE, shuffleCycle = cycle)

    private fun moveTo(index: Int, cycle: List<Int> = emptyList()) = PlaybackStep.MoveTo(index, cycle)

    private fun next(
        mode: PlaybackOrderMode,
        index: Int,
        cycle: List<Int> = emptyList(),
        manual: Boolean = false,
        isSkipped: (Int) -> Boolean = { false },
    ): PlaybackStep = PlaybackOrderRules.next(mode, position(index, cycle), manual, isSkipped = isSkipped)

    private fun previous(
        mode: PlaybackOrderMode,
        index: Int,
        cycle: List<Int> = emptyList(),
        manual: Boolean = false,
    ): PlaybackStep = PlaybackOrderRules.previous(mode, position(index, cycle), manual)

    private companion object {
        const val SIZE = 4
        const val LAST = SIZE - 1
        const val DRAWS = 40
    }
}
