package com.sza.fastmediasorter.domain.usecase.launcher

import android.content.pm.LauncherApps
import com.sza.fastmediasorter.data.launcher.AppShortcutDataSource
import com.sza.fastmediasorter.domain.model.launcher.AppShortcut
import com.sza.fastmediasorter.domain.model.launcher.LauncherCell
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.model.launcher.LauncherGeographicAction
import com.sza.fastmediasorter.domain.model.launcher.LauncherOrientation
import com.sza.fastmediasorter.domain.repository.LauncherDesktopRepository
import com.sza.fastmediasorter.domain.repository.LauncherDesktopState
import com.sza.fastmediasorter.widget.registry.HomeWidgetEntry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FMSAND-5694: a placement asked for in an orientation that still awaits its seed goes to the seeded
 * desktop.
 *
 * A wrong target compiles and passes every static gate; it shows only as a refused request, or as a
 * starter desktop that never appears after the next rotation.
 */
class LauncherUndrawnOrientationPlacementTest {

    private val portraitOnly = LauncherDesktopState(
        seededPortrait = true,
        seededLandscape = false,
        columnsPortrait = COLUMNS_PORTRAIT,
        columnsLandscape = 0,
    )
    private val neverLaidOut = LauncherDesktopState(
        seededPortrait = false,
        seededLandscape = false,
        columnsPortrait = 0,
        columnsLandscape = 0,
    )

    private val desktop = mockk<LauncherDesktopRepository>()
    private val reveal = mockk<RevealLauncherSectionUseCase>(relaxed = true)
    private val cell = slot<LauncherCell>()
    private val columns = slot<Int>()

    @Test
    fun `an orientation awaiting its seed hands the placement to the seeded one`() {
        val landscapeOnly = LauncherDesktopState(
            seededPortrait = false,
            seededLandscape = true,
            columnsPortrait = 0,
            columnsLandscape = COLUMNS_LANDSCAPE,
        )

        assertEquals(
            LauncherOrientation.PORTRAIT,
            portraitOnly.placementOrientation(LauncherOrientation.LANDSCAPE),
        )
        assertEquals(
            LauncherOrientation.LANDSCAPE,
            landscapeOnly.placementOrientation(LauncherOrientation.PORTRAIT),
        )
    }

    @Test
    fun `a drawn or never laid out desktop keeps the requested orientation`() {
        val both = portraitOnly.copy(seededLandscape = true, columnsLandscape = COLUMNS_LANDSCAPE)

        LauncherOrientation.entries.forEach { orientation ->
            assertEquals(orientation, both.placementOrientation(orientation))
            assertEquals(orientation, neverLaidOut.placementOrientation(orientation))
        }
        assertEquals(
            LauncherOrientation.PORTRAIT,
            portraitOnly.placementOrientation(LauncherOrientation.PORTRAIT),
        )
    }

    @Test
    fun `a pinned shortcut asked for in the undrawn orientation lands on the seeded desktop`() = runBlocking {
        val request = mockk<LauncherApps.PinItemRequest>()
        val dataSource = mockk<AppShortcutDataSource>()
        every { dataSource.acceptPinRequest(request) } returns AppShortcut(
            id = "shortcut",
            packageName = "com.example.browser",
            label = "Page",
            icon = null,
            isEnabled = true,
            disabledMessage = null,
        )
        coEvery { desktop.state() } returns portraitOnly
        coEvery { desktop.addCellOutsideSections(capture(cell), capture(columns)) } returns PLACED_ID

        val placed = AcceptPinnedShortcutUseCase(dataSource, desktop, reveal)
            .invoke(request, LauncherOrientation.LANDSCAPE, ADDED_AT)

        assertTrue(placed)
        assertLandedOnPortrait()
        coVerify { reveal.invoke(PLACED_ID, LauncherOrientation.PORTRAIT) }
    }

    @Test
    fun `a widget added in the undrawn orientation lands on the seeded desktop`() = runBlocking {
        val entry = mockk<HomeWidgetEntry> {
            every { gadgetKey } returns "clock"
            every { gadgetSpanW } returns 2
            every { gadgetSpanH } returns 1
        }
        coEvery { desktop.state() } returns portraitOnly
        coEvery { desktop.addCellInFirstFreeSlot(capture(cell), capture(columns)) } returns PLACED_ID

        val placedId = PlaceHomeWidgetOnLauncherDesktopUseCase(desktop, reveal)
            .invoke(entry, LauncherOrientation.LANDSCAPE, ADDED_AT)

        assertEquals(PLACED_ID, placedId)
        assertLandedOnPortrait()
        coVerify { reveal.invoke(PLACED_ID, LauncherOrientation.PORTRAIT) }
    }

    @Test
    fun `a shared place received in the undrawn orientation lands on the seeded desktop`() = runBlocking {
        coEvery { desktop.state() } returns portraitOnly
        coEvery { desktop.addCellInFirstFreeSlot(capture(cell), capture(columns)) } returns PLACED_ID

        val placed = AcceptLauncherPlaceUseCase(desktop)
            .invoke(place(), LauncherOrientation.LANDSCAPE, ADDED_AT)

        assertTrue(placed)
        assertLandedOnPortrait()
    }

    @Test
    fun `a desktop that was never laid out still refuses the placement`() = runBlocking {
        coEvery { desktop.state() } returns neverLaidOut

        val placed = AcceptLauncherPlaceUseCase(desktop)
            .invoke(place(), LauncherOrientation.LANDSCAPE, ADDED_AT)

        assertFalse(placed)
        coVerify(exactly = 0) { desktop.addCellInFirstFreeSlot(any(), any()) }
    }

    private fun assertLandedOnPortrait() {
        assertEquals(LauncherOrientation.PORTRAIT, cell.captured.orientation)
        assertEquals(COLUMNS_PORTRAIT, columns.captured)
    }

    private fun place() = LauncherCellCommand.Geographic(
        action = LauncherGeographicAction.NAVIGATION,
        query = "46.48,30.72",
        label = "Place",
    )

    private companion object {
        const val COLUMNS_PORTRAIT = 6
        const val COLUMNS_LANDSCAPE = 11
        const val PLACED_ID = 7L
        const val ADDED_AT = 1L
    }
}
