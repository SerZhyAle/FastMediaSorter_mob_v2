package com.sza.fastmediasorter.data.repository

import com.sza.fastmediasorter.core.launcher.LauncherMeasuredGrid
import com.sza.fastmediasorter.data.model.DetectionConfidence
import com.sza.fastmediasorter.data.model.DeviceProfile
import com.sza.fastmediasorter.data.model.DeviceProfileSource
import com.sza.fastmediasorter.data.model.DeviceProfileType
import com.sza.fastmediasorter.domain.launcher.LauncherDesktopStores
import com.sza.fastmediasorter.domain.model.launcher.LauncherCell
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellKind
import com.sza.fastmediasorter.domain.model.launcher.LauncherOrientation
import com.sza.fastmediasorter.domain.repository.DeviceProfileRepository
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.apps.QueryThirdPartyAppsUseCase
import com.sza.fastmediasorter.domain.usecase.apps.ResolveInstalledPackagesUseCase
import com.sza.fastmediasorter.domain.usecase.launcher.SeedLauncherDesktopUseCase
import com.sza.fastmediasorter.domain.usecase.panel.ResolvePanelRouteAvailabilityUseCase
import com.sza.fastmediasorter.testing.InMemoryRoomRule
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * FMSAND-6142: verifies that transient width updates never rewrite stored head positions and that
 * a slow seed does not overwrite a newer column count written concurrently.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LauncherColumnsPersistenceTest {

    @get:Rule
    val dbRule = InMemoryRoomRule { RuntimeEnvironment.getApplication() }

    private val repository by lazy {
        LauncherDesktopRepositoryImpl(
            db = dbRule.db,
            cellDao = dbRule.db.launcherCellDao(),
            stateDao = dbRule.db.launcherStateDao(),
        )
    }

    @Test
    fun `transient narrow column writes leave stored head row and sections unchanged`() = runTest {
        val clock = cell(row = 0, col = 0, spanW = 3, spanH = 2, kind = LauncherCellKind.GADGET, target = "clock")
        val search = cell(row = 0, col = 3, spanW = 2, spanH = 1, kind = LauncherCellKind.GADGET, target = "search")
        val weather = cell(row = 1, col = 3, spanW = 2, spanH = 1, kind = LauncherCellKind.GADGET, target = "weather")
        val header = cell(row = 2, col = 0, spanW = 2, spanH = 1, kind = LauncherCellKind.SECTION, target = "sec:res")

        repository.seedIfEmpty(LauncherOrientation.PORTRAIT, listOf(clock, search, weather, header))
        repository.updateColumns(LauncherOrientation.PORTRAIT, 5)
        val before = repository.observeCells(LauncherOrientation.PORTRAIT).first()
            .associate { it.target to (it.rowIndex to it.colIndex) }

        repository.updateColumns(LauncherOrientation.PORTRAIT, 3)
        repository.updateColumns(LauncherOrientation.PORTRAIT, 5)
        repository.updateColumns(LauncherOrientation.PORTRAIT, 4)
        repository.updateColumns(LauncherOrientation.PORTRAIT, 5)

        val after = repository.observeCells(LauncherOrientation.PORTRAIT).first()
            .associate { it.target to (it.rowIndex to it.colIndex) }

        assertEquals(before, after)
        assertEquals(5, repository.state().columnsPortrait)
    }

    @Test
    fun `updateColumnsIfUnset persists when empty and keeps an existing positive count`() = runTest {
        val first = repository.updateColumnsIfUnset(LauncherOrientation.LANDSCAPE, 6)
        assertEquals(6, first)
        assertEquals(6, repository.state().columnsLandscape)

        repository.updateColumns(LauncherOrientation.LANDSCAPE, 10)
        val kept = repository.updateColumnsIfUnset(LauncherOrientation.LANDSCAPE, 11)
        assertEquals(10, kept)
        assertEquals(10, repository.state().columnsLandscape)
    }

    @Test
    fun `late seed does not overwrite a newer column count written during input loading`() = runTest {
        val profiles = mockk<DeviceProfileRepository>()
        every { profiles.getCurrentProfile() } returns flowOf(
            DeviceProfile(
                type = DeviceProfileType.PERSONAL_SMARTPHONE,
                source = DeviceProfileSource.MANUAL_SELECTION,
                confidence = DetectionConfidence.HIGH,
                presetVersion = 1,
                appliedAtInstallTime = true,
                lastModified = 0L,
            ),
        )
        val resources = mockk<ResourceRepository>()
        coEvery { resources.getAllResourcesSync() } returns emptyList()
        val settings = mockk<SettingsRepository>(relaxed = true)
        coEvery { settings.getLastUsedResourceId() } returns 0L
        val routeAvailability = mockk<ResolvePanelRouteAvailabilityUseCase>()
        coEvery { routeAvailability.all() } returns emptyMap()
        val resolveInstalledPackages = mockk<ResolveInstalledPackagesUseCase>()
        coEvery { resolveInstalledPackages(any()) } coAnswers {
            repository.updateColumns(LauncherOrientation.LANDSCAPE, 10)
            emptySet()
        }
        val queryThirdPartyApps = mockk<QueryThirdPartyAppsUseCase>()
        coEvery { queryThirdPartyApps(any()) } returns emptyList()
        val useCase = SeedLauncherDesktopUseCase(
            desktopStores = LauncherDesktopStores(
                desktop = repository,
                configuredWidgetInstances = mockk(relaxed = true),
                sectionVisibility = mockk(relaxed = true),
            ),
            profiles = profiles,
            resources = resources,
            settings = settings,
            routeAvailability = routeAvailability,
            provisionDefaultResources = mockk(relaxed = true),
            resolveInstalledPackages = resolveInstalledPackages,
            queryThirdPartyApps = queryThirdPartyApps,
            appShortcuts = mockk(relaxed = true) { every { allPinned() } returns emptyList() },
            seedStarterTaskbarPins = mockk(relaxed = true),
            context = RuntimeEnvironment.getApplication(),
            ioDispatcher = Dispatchers.Unconfined,
        )

        val outcome = useCase.seedOrientation(
            orientation = LauncherOrientation.LANDSCAPE,
            grid = LauncherMeasuredGrid(columns = 11, visibleRows = 5),
        )

        assertEquals(SeedLauncherDesktopUseCase.SeedOutcome.SEEDED_FROM_EMPTY, outcome)
        assertEquals(10, repository.state().columnsLandscape)
        val seededCells = repository.observeCells(LauncherOrientation.LANDSCAPE).first()
        assertTrue(seededCells.isNotEmpty())
        assertTrue(seededCells.all { it.colIndex >= 0 && it.colIndex + it.spanW <= 10 })
    }

    private fun cell(
        row: Int,
        col: Int,
        spanW: Int,
        spanH: Int,
        kind: LauncherCellKind,
        target: String,
    ) = LauncherCell(
        id = 0,
        orientation = LauncherOrientation.PORTRAIT,
        rowIndex = row,
        colIndex = col,
        spanW = spanW,
        spanH = spanH,
        kind = kind,
        target = target,
        labelOverride = null,
        addedAt = 0L,
    )
}
