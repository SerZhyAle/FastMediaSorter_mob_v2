package com.sza.fastmediasorter.domain.usecase.launcher

import android.content.Context
import com.sza.fastmediasorter.core.panel.InternalRouteCatalog
import com.sza.fastmediasorter.data.local.db.LauncherLaunchStatsDao
import com.sza.fastmediasorter.data.local.db.LauncherLaunchStatsEntity
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.repository.LauncherJournalRepository
import com.sza.fastmediasorter.domain.repository.LauncherPinsRepository
import com.sza.fastmediasorter.domain.usecase.panel.ResolvePanelRouteAvailabilityUseCase
import com.sza.fastmediasorter.domain.usecase.panel.ResolvePanelRouteAvailabilityUseCase.Availability
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * S3412: tests frequency-based sorting and recency tie-breaking in [QueryRecentLauncherCommandsUseCase].
 */
class QueryRecentLauncherCommandsUseCaseTest {

    private val journal: LauncherJournalRepository = mockk()
    private val pins: LauncherPinsRepository = mockk()
    private val statsDao: LauncherLaunchStatsDao = mockk()
    private val resolveVisual: ResolveLauncherCommandLabelUseCase = mockk()
    private val resolveRouteAvailability: ResolvePanelRouteAvailabilityUseCase = mockk()
    private val context: Context = mockk(relaxed = true)

    private lateinit var useCase: QueryRecentLauncherCommandsUseCase

    private val commandA = LauncherCellCommand.Feature("route_a")
    private val commandB = LauncherCellCommand.Feature("route_b")
    private val commandC = LauncherCellCommand.Feature("route_c")
    private val commandD = LauncherCellCommand.Feature("route_d")
    private val clipboardSend = LauncherCellCommand.Feature(InternalRouteCatalog.KEY_CLIPBOARD_SEND)
    private val clipboardGet = LauncherCellCommand.Feature(InternalRouteCatalog.KEY_CLIPBOARD_GET)

    @Before
    fun setUp() {
        useCase = QueryRecentLauncherCommandsUseCase(
            journal = journal,
            pins = pins,
            statsDao = statsDao,
            resolveVisual = resolveVisual,
            resolveRouteAvailability = resolveRouteAvailability,
            context = context,
        )

        coEvery { resolveVisual(any()) } answers {
            val cmd = firstArg<LauncherCellCommand>()
            LauncherCommandVisual(
                label = cmd.encode(),
                iconRes = 0,
            )
        }
        coEvery { resolveRouteAvailability(any()) } returns
            Availability(availableInBuild = true, enabledAtRuntime = true)
    }

    @Test
    fun `commands with higher launch count appear first`() = runBlocking {
        every { journal.recentCommands(any()) } returns flowOf(listOf(commandA, commandB, commandC))
        every { pins.observePins() } returns flowOf(emptyList())
        every { statsDao.observeAll() } returns flowOf(
            listOf(
                LauncherLaunchStatsEntity(commandA.encode(), launchCount = 2, lastLaunchedAt = 1000L),
                LauncherLaunchStatsEntity(commandB.encode(), launchCount = 10, lastLaunchedAt = 500L),
                LauncherLaunchStatsEntity(commandC.encode(), launchCount = 5, lastLaunchedAt = 2000L),
            )
        )

        val result = useCase(limit = 10).first()

        assertEquals(3, result.size)
        assertEquals(commandB, result[0].command) // count 10
        assertEquals(commandC, result[1].command) // count 5
        assertEquals(commandA, result[2].command) // count 2
    }

    @Test
    fun `commands with identical launch count are ordered by lastLaunchedAt descending`() = runBlocking {
        every { journal.recentCommands(any()) } returns flowOf(listOf(commandA, commandB, commandC))
        every { pins.observePins() } returns flowOf(emptyList())
        every { statsDao.observeAll() } returns flowOf(
            listOf(
                LauncherLaunchStatsEntity(commandA.encode(), launchCount = 5, lastLaunchedAt = 1000L),
                LauncherLaunchStatsEntity(commandB.encode(), launchCount = 5, lastLaunchedAt = 3000L),
                LauncherLaunchStatsEntity(commandC.encode(), launchCount = 5, lastLaunchedAt = 2000L),
            )
        )

        val result = useCase(limit = 10).first()

        assertEquals(3, result.size)
        assertEquals(commandB, result[0].command) // 3000L
        assertEquals(commandC, result[1].command) // 2000L
        assertEquals(commandA, result[2].command) // 1000L
    }

    @Test
    fun `pinned commands are excluded from recents`() = runBlocking {
        every { journal.recentCommands(any()) } returns flowOf(listOf(commandA, commandB, commandC))
        every { pins.observePins() } returns flowOf(listOf(0 to commandB))
        every { statsDao.observeAll() } returns flowOf(
            listOf(
                LauncherLaunchStatsEntity(commandA.encode(), launchCount = 5, lastLaunchedAt = 1000L),
                LauncherLaunchStatsEntity(commandB.encode(), launchCount = 10, lastLaunchedAt = 500L),
                LauncherLaunchStatsEntity(commandC.encode(), launchCount = 1, lastLaunchedAt = 2000L),
            )
        )

        val result = useCase(limit = 10).first()

        assertEquals(2, result.size)
        assertEquals(commandA, result[0].command)
        assertEquals(commandC, result[1].command)
    }

    @Test
    fun `commands absent from stats get count 0 and appear last`() = runBlocking {
        every { journal.recentCommands(any()) } returns flowOf(listOf(commandA, commandD))
        every { pins.observePins() } returns flowOf(emptyList())
        every { statsDao.observeAll() } returns flowOf(
            listOf(
                LauncherLaunchStatsEntity(commandA.encode(), launchCount = 3, lastLaunchedAt = 1000L),
            )
        )

        val result = useCase(limit = 10).first()

        assertEquals(2, result.size)
        assertEquals(commandA, result[0].command)
        assertEquals(commandD, result[1].command)
    }

    @Test
    fun `more than fifty distinct candidates are all returned up to the limit`() = runBlocking {
        val many = (1..SEVENTY).map { LauncherCellCommand.Feature("route_many_$it") }
        every { journal.recentCommands(LauncherJournalRepository.MAX_RECENT_PROGRAMS) } returns flowOf(many)
        every { pins.observePins() } returns flowOf(emptyList())
        every { statsDao.observeAll() } returns flowOf(emptyList())

        val result = useCase(limit = LauncherJournalRepository.MAX_RECENT_PROGRAMS).first()

        assertEquals(SEVENTY, result.size)
    }

    @Test
    fun `a switched-off program is dropped and does not use a slot`() = runBlocking {
        every { journal.recentCommands(any()) } returns flowOf(listOf(commandA, commandB, commandC))
        every { pins.observePins() } returns flowOf(emptyList())
        every { statsDao.observeAll() } returns flowOf(emptyList())
        coEvery { resolveRouteAvailability("route_a") } returns
            Availability(availableInBuild = true, enabledAtRuntime = false)

        val result = useCase(limit = 2).first()

        assertEquals(listOf(commandB, commandC), result.map { it.command })
    }

    @Test
    fun `a program absent from the build is dropped`() = runBlocking {
        every { journal.recentCommands(any()) } returns flowOf(listOf(commandA, commandB))
        every { pins.observePins() } returns flowOf(emptyList())
        every { statsDao.observeAll() } returns flowOf(emptyList())
        coEvery { resolveRouteAvailability("route_b") } returns
            Availability(availableInBuild = false, enabledAtRuntime = true)

        val result = useCase(limit = 10).first()

        assertEquals(listOf(commandA), result.map { it.command })
    }

    @Test
    fun `a program section of a switched-off program is dropped`() = runBlocking {
        val section = LauncherCellCommand.FeatureSection(routeKey = "route_a", sectionKey = "wifi")
        every { journal.recentCommands(any()) } returns flowOf(listOf(section, commandB))
        every { pins.observePins() } returns flowOf(emptyList())
        every { statsDao.observeAll() } returns flowOf(emptyList())
        coEvery { resolveRouteAvailability("route_a") } returns
            Availability(availableInBuild = true, enabledAtRuntime = false)

        val result = useCase(limit = 10).first()

        assertEquals(listOf(commandB), result.map { it.command })
    }

    @Test
    fun `clipboard send always precedes clipboard get even when get was used more often`() = runBlocking {
        every { journal.recentCommands(any()) } returns flowOf(listOf(clipboardGet, clipboardSend))
        every { pins.observePins() } returns flowOf(emptyList())
        every { statsDao.observeAll() } returns flowOf(
            listOf(
                LauncherLaunchStatsEntity(clipboardGet.encode(), launchCount = 5, lastLaunchedAt = 3000L),
                LauncherLaunchStatsEntity(clipboardSend.encode(), launchCount = 1, lastLaunchedAt = 1000L),
            )
        )

        val result = useCase(limit = 10).first()

        assertEquals(listOf(clipboardSend, clipboardGet), result.map { it.command })
    }

    @Test
    fun `clipboard send stays before clipboard get when get is more recent on equal count`() = runBlocking {
        every { journal.recentCommands(any()) } returns flowOf(listOf(clipboardGet, clipboardSend))
        every { pins.observePins() } returns flowOf(emptyList())
        every { statsDao.observeAll() } returns flowOf(
            listOf(
                LauncherLaunchStatsEntity(clipboardGet.encode(), launchCount = 1, lastLaunchedAt = 2000L),
                LauncherLaunchStatsEntity(clipboardSend.encode(), launchCount = 1, lastLaunchedAt = 1000L),
            )
        )

        val result = useCase(limit = 10).first()

        assertEquals(listOf(clipboardSend, clipboardGet), result.map { it.command })
    }

    @Test
    fun `clipboard pair stays adjacent in send-get order at the higher-ranked slot`() = runBlocking {
        every { journal.recentCommands(any()) } returns flowOf(listOf(commandA, clipboardGet, commandB, clipboardSend))
        every { pins.observePins() } returns flowOf(emptyList())
        every { statsDao.observeAll() } returns flowOf(
            listOf(
                LauncherLaunchStatsEntity(commandA.encode(), launchCount = 10, lastLaunchedAt = 1000L),
                LauncherLaunchStatsEntity(clipboardGet.encode(), launchCount = 6, lastLaunchedAt = 4000L),
                LauncherLaunchStatsEntity(commandB.encode(), launchCount = 3, lastLaunchedAt = 2000L),
                LauncherLaunchStatsEntity(clipboardSend.encode(), launchCount = 1, lastLaunchedAt = 1500L),
            )
        )

        val result = useCase(limit = 10).first()

        assertEquals(listOf(commandA, clipboardSend, clipboardGet, commandB), result.map { it.command })
    }

    @Test
    fun `a single clipboard command without its pair keeps its normal rank`() = runBlocking {
        every { journal.recentCommands(any()) } returns flowOf(listOf(commandA, clipboardGet))
        every { pins.observePins() } returns flowOf(emptyList())
        every { statsDao.observeAll() } returns flowOf(
            listOf(
                LauncherLaunchStatsEntity(commandA.encode(), launchCount = 5, lastLaunchedAt = 2000L),
                LauncherLaunchStatsEntity(clipboardGet.encode(), launchCount = 1, lastLaunchedAt = 1000L),
            )
        )

        val result = useCase(limit = 10).first()

        assertEquals(listOf(commandA, clipboardGet), result.map { it.command })
    }

    private companion object {
        const val SEVENTY = 70
    }
}
