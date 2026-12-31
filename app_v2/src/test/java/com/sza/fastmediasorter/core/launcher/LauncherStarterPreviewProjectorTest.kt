package com.sza.fastmediasorter.core.launcher

import com.sza.fastmediasorter.core.launcher.LauncherStarterSets.StarterResources
import com.sza.fastmediasorter.core.panel.InternalRouteCatalog
import com.sza.fastmediasorter.core.panel.SubProgramCatalog
import com.sza.fastmediasorter.core.panel.SubProgramSurface
import com.sza.fastmediasorter.data.model.DetectionConfidence
import com.sza.fastmediasorter.data.model.DeviceProfile
import com.sza.fastmediasorter.data.model.DeviceProfileSource
import com.sza.fastmediasorter.data.model.DeviceProfileType
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@Suppress("FunctionNaming")
class LauncherStarterPreviewProjectorTest {

    private val allLaunchable =
        SubProgramCatalog
            .forSurface(SubProgramSurface.LAUNCHER_SHORTCUT)
            .associate { it.routeKey to true } + (InternalRouteCatalog.KEY_STREAMS to true)

    private fun fullResources() = StarterResources(
        recentId = 1L,
        allAudioId = 2L,
        allImagesId = 3L,
        allVideoId = 4L,
        allDocsId = 5L,
        cameraId = 6L,
        allFilesId = 7L,
        lastResourceId = 8L,
        userResourceIds = (USER_START_ID until USER_START_ID + USER_COUNT).toList(),
    )

    @Test
    fun `estimateForScreen scales columns by width and density`() {
        val phoneDefault = LauncherMeasuredGrid.estimateForScreen(
            screenWidthDp = PHONE_WIDTH_DP,
            screenHeightDp = PHONE_HEIGHT_DP,
            densityFactor = DENSITY_STANDARD,
        )
        val phoneDense = LauncherMeasuredGrid.estimateForScreen(
            screenWidthDp = PHONE_WIDTH_DP,
            screenHeightDp = PHONE_HEIGHT_DP,
            densityFactor = DENSITY_DENSEST,
        )
        val tabletDefault = LauncherMeasuredGrid.estimateForScreen(
            screenWidthDp = TABLET_WIDTH_DP,
            screenHeightDp = TABLET_HEIGHT_DP,
            densityFactor = DENSITY_STANDARD,
        )

        assertEquals(PHONE_DEFAULT_COLS, phoneDefault.columns)
        assertTrue(phoneDense.columns > phoneDefault.columns)
        assertTrue(tabletDefault.columns >= TABLET_MIN_COLS)
    }

    @Test
    fun `projectScreen0 packs folded phone drawers side by side ahead of open section`() {
        val grid = LauncherMeasuredGrid(columns = PHONE_6_COLS, visibleRows = PHONE_10_ROWS)
        val plan = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.PERSONAL_SMARTPHONE,
            resources = fullResources(),
            routeLaunchable = allLaunchable,
            installedPackages = LauncherStarterSets.candidatePackages,
            googleServicesAvailable = true,
            grid = grid,
        )

        val projected = LauncherStarterPreviewProjector.projectScreen0(
            plan = plan,
            grid = grid,
            ownPackage = OWN_PACKAGE,
        )
        val foldedHeaders = projected.slots.filter {
            it.item.kind == LauncherCellKind.SECTION && it.isFoldedSection
        }

        assertTrue(foldedHeaders.size >= 2)
        assertEquals(1, foldedHeaders.map { it.renderRow }.distinct().size)
        assertEquals(listOf(0, 2, 4).take(foldedHeaders.size), foldedHeaders.map { it.renderCol })
        assertTrue(
            projected.slots.any {
                it.target == LauncherCellCommand.Section(LauncherCellCommand.SECTION_APP_FUNCTIONS).encode() &&
                    !it.isFoldedSection
            },
        )
    }

    @Test
    fun `projectScreen0 keeps all tablet sections unfolded`() {
        val grid = LauncherMeasuredGrid(columns = TABLET_9_COLS, visibleRows = TABLET_6_ROWS)
        val plan = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.HOME_TABLET,
            resources = fullResources(),
            routeLaunchable = allLaunchable,
            installedPackages = LauncherStarterSets.candidatePackages,
            googleServicesAvailable = true,
            grid = grid,
        )

        val projected = LauncherStarterPreviewProjector.projectScreen0(
            plan = plan,
            grid = grid,
            ownPackage = OWN_PACKAGE,
        )

        assertTrue(projected.slots.isNotEmpty())
        assertFalse(projected.slots.any { it.isFoldedSection })
    }

    @Test
    fun `isWeakAutomaticGuess flags only medium or low automatic detections`() {
        fun profile(source: DeviceProfileSource, confidence: DetectionConfidence) = DeviceProfile(
            type = DeviceProfileType.PERSONAL_SMARTPHONE,
            source = source,
            confidence = confidence,
            presetVersion = 1,
            appliedAtInstallTime = true,
            lastModified = 0L,
        )

        assertTrue(profile(DeviceProfileSource.AUTO_DETECTED, DetectionConfidence.MEDIUM).isWeakAutomaticGuess)
        assertTrue(profile(DeviceProfileSource.AUTO_SKIPPED, DetectionConfidence.LOW).isWeakAutomaticGuess)
        assertFalse(profile(DeviceProfileSource.AUTO_DETECTED, DetectionConfidence.HIGH).isWeakAutomaticGuess)
        assertFalse(profile(DeviceProfileSource.MANUAL_SELECTION, DetectionConfidence.MEDIUM).isWeakAutomaticGuess)
        assertFalse(profile(DeviceProfileSource.MIGRATION_EXISTING, DetectionConfidence.NONE).isWeakAutomaticGuess)
    }

    @Test
    fun `estimateForViewport matches measured phone 384dp grid and drawer packing`() {
        val grid = LauncherMeasuredGrid.estimateForViewport(
            LauncherMeasuredGrid.ViewportSpec(
                windowWidthDp = PHONE_384_WIDTH_DP,
                windowHeightDp = PHONE_384_HEIGHT_DP,
                densityFactor = DENSITY_DENSEST,
                topChromeDp = PHONE_TOP_CHROME_DP,
                bottomInsetDp = NAV_BAR_DP,
                gridSidePaddingDp = PORTRAIT_SIDE_PADDING_DP,
                taskbarRows = TWO_TASKBAR_ROWS,
            ),
        )
        val plan = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.PERSONAL_SMARTPHONE,
            resources = fullResources(),
            routeLaunchable = allLaunchable,
            installedPackages = LauncherStarterSets.candidatePackages,
            googleServicesAvailable = true,
            grid = grid,
        )
        val projected = LauncherStarterPreviewProjector.projectScreen0(
            plan = plan,
            grid = grid,
            ownPackage = OWN_PACKAGE,
        )
        val foldedHeaders = projected.slots.filter {
            it.item.kind == LauncherCellKind.SECTION && it.isFoldedSection
        }

        assertEquals(PHONE_5_COLS, grid.columns)
        assertEquals(PHONE_8_ROWS, grid.visibleRows)
        assertTrue(foldedHeaders.size >= 2)
        assertEquals(1, foldedHeaders.map { it.renderRow }.distinct().size)
        assertTrue(foldedHeaders.all { it.packedSlotCount == foldedHeaders.size })
    }

    @Test
    fun `estimateForViewport matches measured phone 411dp grid and folds settings`() {
        val grid = LauncherMeasuredGrid.estimateForViewport(
            LauncherMeasuredGrid.ViewportSpec(
                windowWidthDp = PHONE_411_WIDTH_DP,
                windowHeightDp = PHONE_411_HEIGHT_DP,
                densityFactor = DENSITY_DENSEST,
                topChromeDp = PHONE_TOP_CHROME_DP,
                bottomInsetDp = NAV_BAR_DP,
                gridSidePaddingDp = PORTRAIT_SIDE_PADDING_DP,
                taskbarRows = TWO_TASKBAR_ROWS,
            ),
        )
        val plan = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.PERSONAL_SMARTPHONE,
            resources = fullResources(),
            routeLaunchable = allLaunchable,
            installedPackages = LauncherStarterSets.candidatePackages,
            googleServicesAvailable = true,
            grid = grid,
        )
        val settingsTarget = LauncherCellCommand.Section(LauncherCellCommand.SECTION_SETTINGS).encode()

        assertEquals(PHONE_6_COLS, grid.columns)
        assertEquals(PHONE_10_ROWS, grid.visibleRows)
        assertTrue(settingsTarget in plan.foldedSectionTargetsScreen0)
    }

    @Test
    fun `estimateForViewport matches fold 852dp grid and folds overflow sections`() {
        val grid = LauncherMeasuredGrid.estimateForViewport(
            LauncherMeasuredGrid.ViewportSpec(
                windowWidthDp = FOLD_WIDTH_DP,
                windowHeightDp = FOLD_HEIGHT_DP,
                densityFactor = DENSITY_DENSEST,
                topChromeDp = LauncherMeasuredGrid.DEFAULT_STATUS_BAR_HEIGHT_DP,
                bottomInsetDp = NAV_BAR_DP,
                gridSidePaddingDp = PORTRAIT_SIDE_PADDING_DP,
                taskbarRows = TWO_TASKBAR_ROWS,
            ),
        )
        val plan = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.PERSONAL_SMARTPHONE,
            resources = fullResources(),
            routeLaunchable = allLaunchable,
            installedPackages = LauncherStarterSets.candidatePackages,
            googleServicesAvailable = true,
            grid = grid,
        )
        val widgetsTarget = LauncherCellCommand.Section(LauncherCellCommand.SECTION_WIDGETS).encode()
        val resourcesTarget = LauncherCellCommand.Section(LauncherCellCommand.SECTION_RESOURCES).encode()
        val topClock = plan.items.first { it.target == LauncherGadgetSeedPolicy.KEY_CLOCK }
        val topSearch = plan.items.first { it.target == LauncherGadgetSeedPolicy.KEY_SEARCH }

        assertEquals(FOLD_12_COLS, grid.columns)
        assertEquals(FOLD_9_ROWS, grid.visibleRows)
        assertEquals(FOLD_12_COLS, topClock.spanW + topSearch.spanW)
        // Top gadgets 2 rows, drawers 1, App Functions 4 and Settings 2 fill all 9 rows, so reopening either
        // folded section would push content below the first page.
        assertEquals(setOf(widgetsTarget, resourcesTarget), plan.foldedSectionTargetsScreen0)
    }

    @Test
    fun `estimateForViewport subtracts vertical taskbar from width in landscape`() {
        val verticalBar = LauncherMeasuredGrid.estimateForViewport(
            LauncherMeasuredGrid.ViewportSpec(
                windowWidthDp = LAND_WIDTH_DP,
                windowHeightDp = LAND_HEIGHT_DP,
                densityFactor = DENSITY_DENSEST,
                topChromeDp = LauncherMeasuredGrid.DEFAULT_STATUS_BAR_HEIGHT_DP,
                gridSidePaddingDp = LAND_SIDE_PADDING_DP,
                taskbarRows = TWO_TASKBAR_ROWS,
                isTaskbarVertical = true,
            ),
        )
        val bottomBar = LauncherMeasuredGrid.estimateForViewport(
            LauncherMeasuredGrid.ViewportSpec(
                windowWidthDp = LAND_WIDTH_DP,
                windowHeightDp = LAND_HEIGHT_DP,
                densityFactor = DENSITY_DENSEST,
                topChromeDp = LauncherMeasuredGrid.DEFAULT_STATUS_BAR_HEIGHT_DP,
                gridSidePaddingDp = LAND_SIDE_PADDING_DP,
                taskbarRows = TWO_TASKBAR_ROWS,
                isTaskbarVertical = false,
            ),
        )

        assertEquals(FOLD_12_COLS, verticalBar.columns)
        assertEquals(LAND_VERTICAL_ROWS, verticalBar.visibleRows)
        assertTrue(verticalBar.visibleRows > bottomBar.visibleRows)
    }

    @Test
    fun `estimateForViewport skips page indicator reservation for top taskbar`() {
        val topBar = LauncherMeasuredGrid.estimateForViewport(
            LauncherMeasuredGrid.ViewportSpec(
                windowWidthDp = PHONE_411_WIDTH_DP,
                windowHeightDp = TOP_BAR_BOUNDARY_HEIGHT_DP,
                densityFactor = DENSITY_DENSEST,
                topChromeDp = LauncherMeasuredGrid.DEFAULT_STATUS_BAR_HEIGHT_DP,
                gridSidePaddingDp = PORTRAIT_SIDE_PADDING_DP,
                taskbarRows = ONE_TASKBAR_ROW,
                isTaskbarTop = true,
            ),
        )
        val bottomBar = LauncherMeasuredGrid.estimateForViewport(
            LauncherMeasuredGrid.ViewportSpec(
                windowWidthDp = PHONE_411_WIDTH_DP,
                windowHeightDp = TOP_BAR_BOUNDARY_HEIGHT_DP,
                densityFactor = DENSITY_DENSEST,
                topChromeDp = LauncherMeasuredGrid.DEFAULT_STATUS_BAR_HEIGHT_DP,
                gridSidePaddingDp = PORTRAIT_SIDE_PADDING_DP,
                taskbarRows = ONE_TASKBAR_ROW,
                isTaskbarTop = false,
            ),
        )

        assertEquals(PHONE_10_ROWS, topBar.visibleRows)
        assertEquals(PHONE_9_ROWS, bottomBar.visibleRows)
    }

    private companion object {
        const val OWN_PACKAGE = "com.sza.fastmediasorter.debug"
        const val USER_START_ID = 100L
        const val USER_COUNT = 8
        const val PHONE_WIDTH_DP = 411
        const val PHONE_HEIGHT_DP = 915
        const val TABLET_WIDTH_DP = 960
        const val TABLET_HEIGHT_DP = 600
        const val DENSITY_STANDARD = 1.0f
        const val DENSITY_DENSEST = 1.5f
        const val PHONE_DEFAULT_COLS = 4
        const val TABLET_MIN_COLS = 9
        const val PHONE_5_COLS = 5
        const val PHONE_6_COLS = 6
        const val PHONE_8_ROWS = 8
        const val PHONE_9_ROWS = 9
        const val PHONE_10_ROWS = 10
        const val TABLET_9_COLS = 9
        const val TABLET_6_ROWS = 6
        const val PHONE_384_WIDTH_DP = 384f
        const val PHONE_384_HEIGHT_DP = 853f
        const val PHONE_411_WIDTH_DP = 411f
        const val PHONE_411_HEIGHT_DP = 891f
        const val FOLD_WIDTH_DP = 852f
        const val FOLD_HEIGHT_DP = 883f
        const val LAND_WIDTH_DP = 960f
        const val LAND_HEIGHT_DP = 540f
        const val TOP_BAR_BOUNDARY_HEIGHT_DP = 760f
        const val PHONE_TOP_CHROME_DP = 32f
        const val NAV_BAR_DP = 48f
        const val PORTRAIT_SIDE_PADDING_DP = 4f
        const val LAND_SIDE_PADDING_DP = 12f
        const val ONE_TASKBAR_ROW = 1
        const val TWO_TASKBAR_ROWS = 2
        const val FOLD_12_COLS = 12
        const val FOLD_9_ROWS = 9
        const val LAND_VERTICAL_ROWS = 7
    }
}
