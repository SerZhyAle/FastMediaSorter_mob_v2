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
        const val PHONE_6_COLS = 6
        const val PHONE_10_ROWS = 10
        const val TABLET_9_COLS = 9
        const val TABLET_6_ROWS = 6
    }
}
