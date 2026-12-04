package com.sza.fastmediasorter.ui.statistics

import com.sza.fastmediasorter.domain.stats.MediaActionCounts
import com.sza.fastmediasorter.domain.stats.StatsMediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for [StatisticsRowFormatter.buildDistribution] largest-remainder rounding. */
class StatisticsRowFormatterTest {

    @Test
    fun `empty and zero-weight maps return empty distribution`() {
        assertTrue(StatisticsRowFormatter.buildDistribution(emptyMap()).isEmpty())
        val zeroCounts = mapOf(
            StatsMediaType.IMAGE to MediaActionCounts(copied = 0L, moved = 0L, deleted = 0L),
            StatsMediaType.VIDEO to MediaActionCounts(),
        )
        assertTrue(StatisticsRowFormatter.buildDistribution(zeroCounts).isEmpty())
    }

    @Test
    fun `single active media type receives full hundred percent`() {
        val slices = StatisticsRowFormatter.buildDistribution(
            mapOf(
                StatsMediaType.IMAGE to MediaActionCounts(copied = WEIGHT_FIVE),
                StatsMediaType.AUDIO to MediaActionCounts(),
            )
        )
        assertEquals(listOf(DistributionSlice(StatsMediaType.IMAGE, WEIGHT_FIVE, PERCENT_TOTAL)), slices)
    }

    @Test
    fun `reported 8-2-2 counts round to 67-17-16 summing to 100`() {
        val slices = StatisticsRowFormatter.buildDistribution(
            mapOf(
                StatsMediaType.IMAGE to MediaActionCounts(copied = WEIGHT_EIGHT),
                StatsMediaType.VIDEO to MediaActionCounts(moved = WEIGHT_TWO),
                StatsMediaType.AUDIO to MediaActionCounts(deleted = WEIGHT_TWO),
            )
        )
        assertEquals(listOf(PERCENT_67, PERCENT_17, PERCENT_16), slices.map { it.percent })
        assertEquals(PERCENT_TOTAL, slices.sumOf { it.percent })
    }

    @Test
    fun `equal thirds allocate remainder cleanly to sum to 100`() {
        val slices = StatisticsRowFormatter.buildDistribution(
            mapOf(
                StatsMediaType.IMAGE to MediaActionCounts(copied = 1L),
                StatsMediaType.VIDEO to MediaActionCounts(copied = 1L),
                StatsMediaType.AUDIO to MediaActionCounts(copied = 1L),
            )
        )
        assertEquals(listOf(PERCENT_34, PERCENT_33, PERCENT_33), slices.map { it.percent })
        assertEquals(PERCENT_TOTAL, slices.sumOf { it.percent })
    }

    @Test
    fun `exact divisions preserve exact percentages`() {
        val slices = StatisticsRowFormatter.buildDistribution(
            mapOf(
                StatsMediaType.IMAGE to MediaActionCounts(copied = WEIGHT_FIVE),
                StatsMediaType.VIDEO to MediaActionCounts(copied = WEIGHT_THREE),
                StatsMediaType.AUDIO to MediaActionCounts(copied = WEIGHT_TWO),
            )
        )
        assertEquals(listOf(PERCENT_50, PERCENT_30, PERCENT_20), slices.map { it.percent })
        assertEquals(PERCENT_TOTAL, slices.sumOf { it.percent })
    }

    @Test
    fun `all five media types with non-divisible total sum to 100`() {
        val slices = StatisticsRowFormatter.buildDistribution(
            mapOf(
                StatsMediaType.IMAGE to MediaActionCounts(copied = 1L),
                StatsMediaType.VIDEO to MediaActionCounts(copied = 1L),
                StatsMediaType.AUDIO to MediaActionCounts(copied = 1L),
                StatsMediaType.DOCUMENT to MediaActionCounts(copied = 1L),
                StatsMediaType.OTHER to MediaActionCounts(copied = WEIGHT_THREE),
            )
        )
        assertEquals(FIVE_TYPES, slices.size)
        assertEquals(PERCENT_TOTAL, slices.sumOf { it.percent })
    }

    private companion object {
        const val WEIGHT_TWO = 2L
        const val WEIGHT_THREE = 3L
        const val WEIGHT_FIVE = 5L
        const val WEIGHT_EIGHT = 8L
        const val FIVE_TYPES = 5
        const val PERCENT_TOTAL = 100
        const val PERCENT_67 = 67
        const val PERCENT_50 = 50
        const val PERCENT_34 = 34
        const val PERCENT_33 = 33
        const val PERCENT_30 = 30
        const val PERCENT_20 = 20
        const val PERCENT_17 = 17
        const val PERCENT_16 = 16
    }
}
