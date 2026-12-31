package com.sza.fastmediasorter.core.launcher

import com.sza.fastmediasorter.core.launcher.LauncherStarterSets.StarterResources
import com.sza.fastmediasorter.core.panel.InternalRouteCatalog
import com.sza.fastmediasorter.core.panel.SubProgramCatalog
import com.sza.fastmediasorter.core.panel.SubProgramSurface
import com.sza.fastmediasorter.data.model.DeviceProfileType
import com.sza.fastmediasorter.domain.model.launcher.LauncherCell
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellKind
import com.sza.fastmediasorter.domain.model.launcher.LauncherOrientation
import com.sza.fastmediasorter.domain.model.launcher.LauncherSectionMembership
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@Suppress("FunctionNaming") // backtick test names, project convention
class LauncherStarterFitEngineTest {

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
    fun `6-col phone folds Gadgets Resources Settings into one drawer row leaving Functions open`() {
        val grid = LauncherMeasuredGrid(columns = PHONE_6_COLS, visibleRows = PHONE_7_ROWS)
        val plan = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.PERSONAL_SMARTPHONE,
            resources = fullResources(),
            routeLaunchable = allLaunchable,
            installedPackages = LauncherStarterSets.candidatePackages,
            googleServicesAvailable = true,
            grid = grid,
        )

        assertEquals(
            setOf(
                LauncherCellCommand.Section(LauncherCellCommand.SECTION_WIDGETS).encode(),
                LauncherCellCommand.Section(LauncherCellCommand.SECTION_RESOURCES).encode(),
                LauncherCellCommand.Section(LauncherCellCommand.SECTION_SETTINGS).encode(),
            ),
            plan.foldedSectionTargetsScreen0,
        )

        val screen0Headers = plan.items
            .filter { it.screenIndex == 0 && it.kind == LauncherCellKind.SECTION }
            .map { it.target }
        assertEquals(
            listOf(
                LauncherCellCommand.Section(LauncherCellCommand.SECTION_WIDGETS).encode(),
                LauncherCellCommand.Section(LauncherCellCommand.SECTION_RESOURCES).encode(),
                LauncherCellCommand.Section(LauncherCellCommand.SECTION_SETTINGS).encode(),
                LauncherCellCommand.Section(LauncherCellCommand.SECTION_APP_FUNCTIONS).encode(),
            ),
            screen0Headers,
        )

        val placedScreen0 = LauncherStarterSets.place(
            plan.items.filter { it.screenIndex == 0 },
            grid.columns,
        ).map { toDomainCell(it) }
        val packed = LauncherSectionMembership.packedHeaderPositions(
            cells = placedScreen0,
            collapsedTargets = plan.foldedSectionTargetsScreen0,
            columns = grid.columns,
            renderRowOf = { cell -> cell.rowIndex },
        )
        assertEquals(3, packed.size)
        assertEquals(1, packed.values.map { it.row }.distinct().size)
    }

    @Test
    fun `reopen pass expands folded sections while whole empty rows remain`() {
        val plan = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.PERSONAL_SMARTPHONE,
            resources = StarterResources(recentId = 1L, allAudioId = 2L, allImagesId = 3L),
            routeLaunchable = mapOf(InternalRouteCatalog.KEY_CALCULATOR to true),
            installedPackages = emptySet(),
            grid = LauncherMeasuredGrid(columns = PHONE_6_COLS, visibleRows = PHONE_10_ROWS),
        )

        val settings = LauncherCellCommand.Section(LauncherCellCommand.SECTION_SETTINGS).encode()
        assertFalse(settings in plan.foldedSectionTargetsScreen0)
    }

    @Test
    fun `5-col phone differs from 6-col phone and loses no essential items`() {
        val plan5 = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.PERSONAL_SMARTPHONE,
            resources = fullResources(),
            routeLaunchable = allLaunchable,
            installedPackages = LauncherStarterSets.candidatePackages,
            googleServicesAvailable = true,
            grid = LauncherMeasuredGrid(columns = PHONE_5_COLS, visibleRows = PHONE_8_ROWS),
        )
        val plan6 = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.PERSONAL_SMARTPHONE,
            resources = fullResources(),
            routeLaunchable = allLaunchable,
            installedPackages = LauncherStarterSets.candidatePackages,
            googleServicesAvailable = true,
            grid = LauncherMeasuredGrid(columns = PHONE_6_COLS, visibleRows = PHONE_10_ROWS),
        )

        val clock5 = plan5.items.first { it.target == LauncherGadgetSeedPolicy.KEY_CLOCK }
        val clock6 = plan6.items.first { it.target == LauncherGadgetSeedPolicy.KEY_CLOCK }
        assertEquals(3, clock5.spanW)
        assertEquals(4, clock6.spanW)
        assertTrue(plan5.items.size < plan6.items.size)
        assertTrue(plan5.items.any { it.target == "res:5:BROWSE" })
        assertTrue(plan5.items.any { it.target == "act:app_settings" })
    }

    @Test
    fun `gadget sizing scales clock to grid and preserves translator and map proportions`() {
        val grid4 = LauncherMeasuredGrid(columns = PHONE_4_COLS, visibleRows = PHONE_10_ROWS)
        val grid10 = LauncherMeasuredGrid(columns = TABLET_10_COLS, visibleRows = TABLET_7_ROWS)

        val clock4 = LauncherStarterFitEngine.sizeForGrid(
            LauncherStarterSets.StarterItem(LauncherCellKind.GADGET, LauncherGadgetSeedPolicy.KEY_CLOCK, 4, 2),
            grid4,
        )
        val clock10 = LauncherStarterFitEngine.sizeForGrid(
            LauncherStarterSets.StarterItem(LauncherCellKind.GADGET, LauncherGadgetSeedPolicy.KEY_CLOCK, 4, 2),
            grid10,
        )
        val translator = LauncherStarterFitEngine.sizeForGrid(
            LauncherStarterSets.StarterItem(LauncherCellKind.GADGET, LauncherGadgetSeedPolicy.KEY_TRANSLATOR, 4, 3),
            grid10,
        )
        val mapLarge = LauncherStarterFitEngine.sizeForGrid(
            LauncherStarterSets.StarterItem(
                LauncherCellKind.GADGET,
                LauncherGadgetSeedPolicy.KEY_GOOGLE_MAPS_LIVE,
                2,
                2,
            ),
            grid10,
        )

        assertEquals(PHONE_4_COLS, clock4.spanW)
        assertEquals(TABLET_CLOCK_SPAN_W, clock10.spanW)
        assertEquals(TRANSLATOR_SPAN_W, translator.spanW)
        assertEquals(TRANSLATOR_SPAN_H, translator.spanH)
        assertEquals(mapLarge.spanW, mapLarge.spanH)
        assertEquals(LARGE_MAP_SPAN, mapLarge.spanW)
    }

    @Test
    fun `tablet and TV keep all Screen 0 and Screen 1 sections open`() {
        val tabletPlan = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.HOME_TABLET,
            resources = fullResources(),
            routeLaunchable = allLaunchable,
            installedPackages = LauncherStarterSets.candidatePackages,
            googleServicesAvailable = true,
            grid = LauncherMeasuredGrid(columns = TABLET_9_COLS, visibleRows = TABLET_6_ROWS),
        )
        val tvPlan = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.TV_MEDIA_BOX,
            resources = fullResources(),
            routeLaunchable = allLaunchable,
            installedPackages = LauncherStarterSets.candidatePackages,
            googleServicesAvailable = true,
            grid = LauncherMeasuredGrid(columns = TV_7_COLS, visibleRows = TV_3_ROWS),
        )

        assertTrue(tabletPlan.foldedSectionTargetsScreen0.isEmpty())
        assertTrue(tvPlan.foldedSectionTargetsScreen0.isEmpty())
        assertTrue(tabletPlan.items.any { it.screenIndex == 1 && it.target == "sec:android_apps" })
        assertTrue(tabletPlan.items.any { it.screenIndex == 1 && it.target == "sec:google" })
    }

    @Test
    fun `a hand-picked player profile on a phone folds the sections that do not fit`() {
        val plan = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.AUDIO_PLAYER,
            resources = fullResources(),
            routeLaunchable = allLaunchable,
            installedPackages = LauncherStarterSets.candidatePackages,
            googleServicesAvailable = true,
            grid = LauncherMeasuredGrid(columns = PHONE_6_COLS, visibleRows = PHONE_10_ROWS),
        )

        val widgets = LauncherCellCommand.Section(LauncherCellCommand.SECTION_WIDGETS).encode()
        assertTrue(widgets in plan.foldedSectionTargetsScreen0)
    }

    @Test
    fun `car and VR screens keep every section open even on a short grid`() {
        listOf(DeviceProfileType.CAR_HEAD_UNIT, DeviceProfileType.VR_HEADSET).forEach { profile ->
            val plan = LauncherStarterSets.composeForGrid(
                profile = profile,
                resources = fullResources(),
                routeLaunchable = allLaunchable,
                installedPackages = LauncherStarterSets.candidatePackages,
                grid = LauncherMeasuredGrid(columns = TV_7_COLS, visibleRows = TV_3_ROWS),
            )

            assertTrue("$profile folded", plan.foldedSectionTargetsScreen0.isEmpty())
        }
    }

    @Test
    fun `small phone desktop that fits inside viewport folds nothing`() {
        val plan = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.PERSONAL_SMARTPHONE,
            resources = StarterResources(recentId = 1L),
            routeLaunchable = emptyMap(),
            installedPackages = emptySet(),
            grid = LauncherMeasuredGrid(columns = PHONE_6_COLS, visibleRows = TALL_VIEWPORT_ROWS),
        )

        assertTrue(plan.foldedSectionTargetsScreen0.isEmpty())
        assertFalse(plan.items.any { it.kind == LauncherCellKind.SECTION && it.target == "sec:android_apps" })
    }

    @Test
    fun `5 pinned shortcuts stay in unsectioned top row even when Screen 0 sections fold`() {
        val pins = (1..FIVE_PINS).map { idx ->
            LauncherStarterSets.StarterItem(
                LauncherCellKind.SHORTCUT,
                LauncherCellCommand.PinnedShortcut("com.google.android.apps.maps", "p_$idx", "Contact $idx")
                    .encode(),
            )
        }
        val plan = LauncherStarterSets.composeForGrid(
            profile = DeviceProfileType.PERSONAL_SMARTPHONE,
            resources = fullResources(),
            routeLaunchable = allLaunchable,
            installedPackages = LauncherStarterSets.candidatePackages,
            googleServicesAvailable = true,
            importedShortcuts = pins,
            grid = LauncherMeasuredGrid(columns = PHONE_6_COLS, visibleRows = PHONE_10_ROWS),
        )

        val firstSectionIndex = plan.items.indexOfFirst { it.kind == LauncherCellKind.SECTION }
        assertTrue(firstSectionIndex > 0)
        pins.forEach { pin ->
            val idx = plan.items.indexOfFirst { it.target == pin.target }
            assertTrue("pin missing: ${pin.target}", idx in 0 until firstSectionIndex)
        }
    }

    private fun toDomainCell(placed: LauncherStarterSets.PlacedStarterItem): LauncherCell = LauncherCell(
        id = 0L,
        orientation = LauncherOrientation.PORTRAIT,
        rowIndex = placed.rowIndex,
        colIndex = placed.colIndex,
        spanW = placed.spanW,
        spanH = placed.spanH,
        kind = placed.item.kind,
        target = placed.item.target,
        labelOverride = null,
        addedAt = 0L,
        screenIndex = placed.screenIndex,
    )

    private companion object {
        const val USER_START_ID = 10L
        const val USER_COUNT = 12L
        const val PHONE_4_COLS = 4
        const val PHONE_5_COLS = 5
        const val PHONE_6_COLS = 6
        const val TV_7_COLS = 7
        const val TABLET_9_COLS = 9
        const val TABLET_10_COLS = 10
        const val TV_3_ROWS = 3
        const val TABLET_6_ROWS = 6
        const val TABLET_7_ROWS = 7
        const val PHONE_7_ROWS = 7
        const val PHONE_8_ROWS = 8
        const val PHONE_10_ROWS = 10
        const val TALL_VIEWPORT_ROWS = 16
        const val TABLET_CLOCK_SPAN_W = 5
        const val TRANSLATOR_SPAN_W = 4
        const val TRANSLATOR_SPAN_H = 3
        const val LARGE_MAP_SPAN = 3
        const val FIVE_PINS = 5
    }
}
