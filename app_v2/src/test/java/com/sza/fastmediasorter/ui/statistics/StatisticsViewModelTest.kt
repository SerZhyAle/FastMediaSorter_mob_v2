package com.sza.fastmediasorter.ui.statistics

import com.sza.fastmediasorter.domain.stats.StatsBaselineSnapshot
import com.sza.fastmediasorter.domain.stats.StatsCategory
import com.sza.fastmediasorter.domain.stats.StatsKey
import com.sza.fastmediasorter.domain.stats.StatsSnapshot
import com.sza.fastmediasorter.domain.usecase.GetStatisticsUseCase
import com.sza.fastmediasorter.testing.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** USAGE-STATISTICS 0.1 section 4: zero rows are hidden while the always-on baseline stays visible. */
@OptIn(ExperimentalCoroutinesApi::class)
class StatisticsViewModelTest {

    @get:Rule val mainDispatcherRule = MainDispatcherRule()

    private val getStatistics = mockk<GetStatisticsUseCase>()
    private val buildReport = mockk<BuildStatisticsReportUseCase>()

    @Test
    fun `with nothing recorded only the baseline rows are listed`() = runTest {
        val viewModel = viewModel(emptyMap())
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state.isEmpty)
        assertEquals(listOf("use_launches", "use_first_launch", "use_install_version"), rowIds(viewModel))
        assertTrue(state.items.first() is StatisticsListItem.EmptyState)
        assertTrue(state.items.none { it is StatisticsListItem.SummaryCard })
    }

    @Test
    fun `zero counters are hidden and recorded ones are shown`() = runTest {
        val viewModel = viewModel(
            mapOf(StatsKey.FILES_COPIED to COUNT, StatsKey.FILES_MOVED to 0L, StatsKey.SESSIONS to COUNT),
        )
        advanceUntilIdle()

        val ids = rowIds(viewModel)
        assertFalse(viewModel.uiState.value.isEmpty)
        assertTrue("op_copied" in ids)
        assertTrue("use_sessions" in ids)
        assertFalse("op_moved" in ids)
        assertFalse("use_active" in ids)
    }

    @Test
    fun `a category the flavor does not offer is hidden even with data`() = runTest {
        val viewModel = viewModel(
            mapOf(StatsKey.PHOTOS_CAPTURED to COUNT),
            StatsCategory.entries.toSet() - StatsCategory.CAPTURE,
        )
        advanceUntilIdle()

        assertFalse("cap_photos" in rowIds(viewModel))
    }

    @Test
    fun `collapsing a section hides its rows and keeps the header`() = runTest {
        val viewModel = viewModel(mapOf(StatsKey.FILES_COPIED to COUNT))
        advanceUntilIdle()

        viewModel.toggleCategory(StatsCategory.OPERATIONS)

        assertFalse("op_copied" in rowIds(viewModel))
        val header = viewModel.uiState.value.items
            .filterIsInstance<StatisticsListItem.SectionHeader>()
            .single { it.category == StatsCategory.OPERATIONS }
        assertFalse(header.expanded)
    }

    @Test
    fun `send to author and export each carry the built report`() = runTest {
        coEvery { buildReport() } returns REPORT
        val viewModel = viewModel(emptyMap())

        viewModel.onSendToAuthor()
        assertEquals(StatisticsEvent.SendToAuthor(REPORT), viewModel.events.first())

        viewModel.onExport()
        assertEquals(StatisticsEvent.Export(REPORT), viewModel.events.first())
    }

    private fun viewModel(
        counters: Map<StatsKey, Long>,
        available: Set<StatsCategory> = StatsCategory.entries.toSet(),
    ): StatisticsViewModel {
        val baseline = StatsBaselineSnapshot(firstLaunchEpochMs = 1L, firstInstallVersion = "1.0")
        coEvery { getStatistics() } returns StatsSnapshot(baseline, counters, emptyMap())
        every { getStatistics.availableCategories() } returns available
        return StatisticsViewModel(getStatistics, buildReport, mainDispatcherRule.testDispatcher)
    }

    private fun rowIds(viewModel: StatisticsViewModel): List<String> =
        viewModel.uiState.value.items.filterIsInstance<StatisticsListItem.MetricRow>().map { it.id }

    private companion object {
        const val COUNT = 2L
        const val REPORT = "report"
    }
}
