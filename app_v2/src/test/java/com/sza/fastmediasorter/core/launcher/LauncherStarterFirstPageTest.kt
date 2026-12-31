package com.sza.fastmediasorter.core.launcher

import com.sza.fastmediasorter.core.launcher.LauncherStarterSets.StarterResources
import com.sza.fastmediasorter.core.panel.InternalRouteCatalog
import com.sza.fastmediasorter.core.panel.SubProgramCatalog
import com.sza.fastmediasorter.core.panel.SubProgramSurface
import com.sza.fastmediasorter.data.model.DeviceProfileType
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@Suppress("FunctionNaming")
class LauncherStarterFirstPageTest {

    private val allLaunchable =
        SubProgramCatalog
            .forSurface(SubProgramSurface.LAUNCHER_SHORTCUT)
            .associate { it.routeKey to true } + (InternalRouteCatalog.KEY_STREAMS to true)

    private fun fullResources() = StarterResources(
        recentId = RECENT_ID,
        allAudioId = AUDIO_ID,
        allImagesId = IMAGES_ID,
        allVideoId = VIDEO_ID,
        allDocsId = DOCS_ID,
        cameraId = CAMERA_ID,
        allFilesId = ALL_FILES_ID,
        lastResourceId = LAST_RES_ID,
    )

    @Test
    fun `TV 960x540 uses single-row top bar and places media quick row without duplicates`() {
        val grid = LauncherMeasuredGrid(columns = TV_COLS, visibleRows = TV_ROWS)
        val plan = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.TV_MEDIA_BOX,
            resources = fullResources(),
            routeLaunchable = allLaunchable,
            installedPackages = LauncherStarterSets.candidatePackages,
            googleServicesAvailable = true,
            grid = grid,
        )
        val screen0 = plan.items.filter { it.screenIndex == 0 }
        val placed = LauncherStarterSets.place(screen0, grid.columns)

        val clock = placed.first { it.item.target == LauncherGadgetSeedPolicy.KEY_CLOCK }
        val search = placed.first { it.item.target == LauncherGadgetSeedPolicy.KEY_SEARCH }
        val weather = placed.first { it.item.target == LauncherGadgetSeedPolicy.KEY_WEATHER }
        assertEquals(0, clock.rowIndex)
        assertEquals(0, search.rowIndex)
        assertEquals(0, weather.rowIndex)
        assertEquals(1, clock.spanH)
        assertEquals(TV_COLS, clock.spanW + search.spanW + weather.spanW)

        val row1Targets = placed.filter { it.rowIndex == 1 }.map { it.item.target }
        assertTrue("res:$RECENT_ID:BROWSE" in row1Targets)
        assertTrue("res:$AUDIO_ID:BROWSE" in row1Targets)
        assertTrue("res:$VIDEO_ID:BROWSE" in row1Targets)
        assertTrue("fn:${InternalRouteCatalog.KEY_STREAMS}" in row1Targets)
        assertTrue(LauncherGadgetSeedPolicy.KEY_AUDIO_NOW_PLAYING in row1Targets)

        val duplicates = plan.items
            .filter { it.kind != LauncherCellKind.SECTION }
            .groupingBy { it.target }
            .eachCount()
            .filterValues { it > 1 }
        assertTrue("unexpected duplicates: $duplicates", duplicates.isEmpty())
    }

    @Test
    fun `car 1024x600 uses single-row top bar and seeds player music streams phone and maps`() {
        val grid = LauncherMeasuredGrid(columns = CAR_COLS, visibleRows = CAR_ROWS)
        val installed = LauncherStarterSets.candidatePackages + PHONE_PKG
        val plan = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.CAR_HEAD_UNIT,
            resources = fullResources(),
            routeLaunchable = allLaunchable,
            installedPackages = installed,
            googleServicesAvailable = true,
            grid = grid,
            taskbarPinnedPackages = emptySet(),
        )
        val placed = LauncherStarterSets.place(plan.items.filter { it.screenIndex == 0 }, grid.columns)

        assertEquals(1, placed.first { it.item.target == LauncherGadgetSeedPolicy.KEY_CLOCK }.spanH)
        val row1Targets = placed.filter { it.rowIndex == 1 }.map { it.item.target }
        assertTrue(LauncherGadgetSeedPolicy.KEY_AUDIO_NOW_PLAYING in row1Targets)
        assertTrue("res:$AUDIO_ID:BROWSE" in row1Targets)
        assertTrue("fn:${InternalRouteCatalog.KEY_STREAMS}" in row1Targets)
        assertTrue("app:$PHONE_PKG" in row1Targets)
        assertTrue("app:${LauncherStarterSets.PACKAGE_MAPS}" in row1Targets)
    }

    @Test
    fun `tablet landscape uses single-row top bar and keeps translator uncropped`() {
        val grid = LauncherMeasuredGrid(columns = TABLET_LAND_COLS, visibleRows = TABLET_LAND_ROWS)
        val plan = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.HOME_TABLET,
            resources = fullResources(),
            routeLaunchable = allLaunchable,
            installedPackages = LauncherStarterSets.candidatePackages,
            googleServicesAvailable = true,
            grid = grid,
        )

        val clock = plan.items.first { it.target == LauncherGadgetSeedPolicy.KEY_CLOCK }
        val translator = plan.items.first { it.target == LauncherGadgetSeedPolicy.KEY_TRANSLATOR }
        assertEquals(1, clock.spanH)
        assertEquals(TRANSLATOR_W, translator.spanW)
        assertEquals(TRANSLATOR_H, translator.spanH)
        assertTrue(plan.foldedSectionTargetsScreen0.isEmpty())
    }

    @Test
    fun `narrow phone 320x711 uses 1-row clock and compact single drawer row`() {
        val grid = LauncherMeasuredGrid(columns = NARROW_PHONE_COLS, visibleRows = NARROW_PHONE_ROWS)
        val plan = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.PERSONAL_SMARTPHONE,
            resources = fullResources(),
            routeLaunchable = allLaunchable,
            installedPackages = LauncherStarterSets.candidatePackages,
            googleServicesAvailable = true,
            grid = grid,
        )
        val projected = LauncherStarterPreviewProjector.projectScreen0(plan, grid, OWN_PACKAGE)

        val clock = projected.slots.first { it.target == LauncherGadgetSeedPolicy.KEY_CLOCK }
        val search = projected.slots.first { it.target == LauncherGadgetSeedPolicy.KEY_SEARCH }
        val weather = projected.slots.first { it.target == LauncherGadgetSeedPolicy.KEY_WEATHER }
        assertEquals(1, clock.spanH)
        assertEquals(1, search.renderRow)
        assertEquals(1, weather.renderRow)

        val folded = projected.slots.filter { it.item.kind == LauncherCellKind.SECTION && it.isFoldedSection }
        assertEquals(1, folded.map { it.renderRow }.distinct().size)
        val visibleFunctionTiles = projected.slots.count {
            it.item.kind == LauncherCellKind.SHORTCUT && it.renderRow < NARROW_PHONE_ROWS
        }
        assertTrue("expected >= 8 function tiles, got $visibleFunctionTiles", visibleFunctionTiles >= MIN_NARROW_TILES)
    }

    @Test
    fun `fold 12-col top row fills full width with zero unused columns`() {
        val grid = LauncherMeasuredGrid(columns = FOLD_COLS, visibleRows = FOLD_ROWS)
        val plan = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.PERSONAL_SMARTPHONE,
            resources = fullResources(),
            routeLaunchable = allLaunchable,
            installedPackages = LauncherStarterSets.candidatePackages,
            googleServicesAvailable = true,
            grid = grid,
        )

        val clock = plan.items.first { it.target == LauncherGadgetSeedPolicy.KEY_CLOCK }
        val search = plan.items.first { it.target == LauncherGadgetSeedPolicy.KEY_SEARCH }
        val weather = plan.items.first { it.target == LauncherGadgetSeedPolicy.KEY_WEATHER }
        assertEquals(FOLD_COLS, clock.spanW + search.spanW)
        assertEquals(FOLD_COLS, clock.spanW + weather.spanW)
    }

    @Test
    fun `taskbar pinned packages are excluded from all starter desktop sections`() {
        val pinned = setOf(
            PHONE_PKG,
            CHROME_PKG,
            PHOTOS_PKG,
            WHATSAPP_PKG,
            FACEBOOK_PKG,
            MEET_PKG,
            LauncherStarterSets.PACKAGE_YOUTUBE,
        )
        val plan = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.HOME_TABLET,
            resources = fullResources(),
            routeLaunchable = allLaunchable,
            installedPackages = LauncherStarterSets.candidatePackages + pinned,
            googleServicesAvailable = true,
            thirdPartyApps = listOf(WHATSAPP_PKG, FACEBOOK_PKG, MEET_PKG, EXTRA_APP_PKG),
            grid = LauncherMeasuredGrid(columns = TABLET_PORT_COLS, visibleRows = TABLET_PORT_ROWS),
            taskbarPinnedPackages = pinned,
        )

        val appTargets = plan.items
            .filter { it.target.startsWith(LauncherCellCommand.PREFIX_APP) }
            .map { it.target.removePrefix(LauncherCellCommand.PREFIX_APP) }
            .toSet()
        assertTrue(pinned.none { it in appTargets })
        assertFalse(appTargets.isEmpty())
        assertTrue(EXTRA_APP_PKG in appTargets)
    }

    private companion object {
        const val OWN_PACKAGE = "com.sza.fastmediasorter.debug"
        const val RECENT_ID = 1L
        const val AUDIO_ID = 2L
        const val IMAGES_ID = 3L
        const val VIDEO_ID = 4L
        const val DOCS_ID = 5L
        const val CAMERA_ID = 6L
        const val ALL_FILES_ID = 7L
        const val LAST_RES_ID = 8L

        const val TV_COLS = 6
        const val TV_ROWS = 3
        const val CAR_COLS = 7
        const val CAR_ROWS = 3
        const val TABLET_PORT_COLS = 6
        const val TABLET_PORT_ROWS = 8
        const val TABLET_LAND_COLS = 9
        const val TABLET_LAND_ROWS = 5
        const val NARROW_PHONE_COLS = 4
        const val NARROW_PHONE_ROWS = 6
        const val FOLD_COLS = 12
        const val FOLD_ROWS = 9
        const val TRANSLATOR_W = 4
        const val TRANSLATOR_H = 3
        const val MIN_NARROW_TILES = 8

        const val PHONE_PKG = "com.google.android.dialer"
        const val CHROME_PKG = "com.android.chrome"
        const val PHOTOS_PKG = "com.google.android.apps.photos"
        const val WHATSAPP_PKG = "com.whatsapp"
        const val FACEBOOK_PKG = "com.facebook.katana"
        const val MEET_PKG = "com.google.android.apps.tachyon"
        const val EXTRA_APP_PKG = "com.example.reader"
    }
}
