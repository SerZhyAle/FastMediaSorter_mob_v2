package com.sza.fastmediasorter.domain.usecase.launcher

import com.sza.fastmediasorter.data.model.DetectionConfidence
import com.sza.fastmediasorter.data.model.DeviceProfile
import com.sza.fastmediasorter.data.model.DeviceProfileSource
import com.sza.fastmediasorter.data.model.DeviceProfileType
import com.sza.fastmediasorter.domain.launcher.ConfiguredWidgetInstanceCleaner
import com.sza.fastmediasorter.domain.launcher.LauncherDesktopStores
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.repository.InstalledAppsRepository
import com.sza.fastmediasorter.domain.repository.LaunchStats
import com.sza.fastmediasorter.domain.repository.LauncherDesktopRepository
import com.sza.fastmediasorter.domain.repository.LauncherJournalRepository
import com.sza.fastmediasorter.domain.repository.LauncherPinsRepository
import com.sza.fastmediasorter.domain.repository.LauncherSectionVisibilityRepository
import com.sza.fastmediasorter.domain.repository.LauncherShortcutSyncRepository
import com.sza.fastmediasorter.domain.usecase.ApplyProfilePresetUseCase
import com.sza.fastmediasorter.testing.fakes.FakeSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S1886: the launcher reset writes the density the reset dialog supplies, in the same settings write
 * that restores every other launcher field.
 *
 * The coverage gate reads the restore list lexically and therefore cannot see whether the density
 * actually reaches the store, so that one field is proven here instead.
 *
 * S2217: the reset also walks every target the desktop delete returns through the instance-cleanup
 * seam - the only point where a dropped target would leak a configured widget's stored instance.
 *
 * S2330: and it clears the shortcut-sync baseline, which the inventory KDoc lists as launcher-owned
 * state - a store forgotten there makes the reset silently incomplete rather than visibly broken.
 *
 * FMSAND-5678: the reset lands on what a fresh install of the current profile holds, not on factory
 * values, and it unfolds every desktop section before the delete sends the launcher into its re-seed.
 */
class ResetLauncherToDefaultsUseCaseTest {

    private val desktop = mockk<LauncherDesktopRepository>(relaxed = true)
    private val cleaner = mockk<ConfiguredWidgetInstanceCleaner>(relaxed = true)
    private val sectionVisibility = mockk<LauncherSectionVisibilityRepository>(relaxed = true)
    private val shortcutSyncBaseline = mockk<LauncherShortcutSyncRepository>(relaxed = true)

    // A profile with no launcher overrides by default, so the older cases below keep reading factory values.
    private val profilePreset = mockk<ApplyProfilePresetUseCase> {
        coEvery { freshInstallSettingsForCurrentProfile() } returns AppSettings()
    }

    private val pins = mockk<LauncherPinsRepository>(relaxed = true) {
        every { observePins() } returns flowOf(listOf(0 to LauncherCellCommand.App(PINNED_PKG)))
    }
    private val resolveStarterPins = mockk<ResolveStarterTaskbarPinsUseCase>(relaxed = true)
    private val seedStarterTaskbarPins = SeedStarterTaskbarPinsUseCase(pins, resolveStarterPins)
    private val installedApps = mockk<InstalledAppsRepository>(relaxed = true) {
        every { observeLaunchStats() } returns flowOf(emptyMap())
    }

    private val settings = FakeSettingsRepository(
        AppSettings().withLauncher {
            copy(densityFactor = STALE_DENSITY, desktopLocked = true)
        }.copy(dimClockOverlayEnabled = true),
    )

    private val useCase = ResetLauncherToDefaultsUseCase(
        desktopStores = LauncherDesktopStores(
            desktop = desktop,
            configuredWidgetInstances = cleaner,
            sectionVisibility = sectionVisibility,
        ),
        seedStarterTaskbarPins = seedStarterTaskbarPins,
        journal = mockk<LauncherJournalRepository>(relaxed = true),
        installedApps = installedApps,
        settings = settings,
        storeLauncherWallpaperUseCase = mockk<StoreLauncherWallpaperUseCase>(relaxed = true),
        shortcutSyncBaseline = shortcutSyncBaseline,
        profilePreset = profilePreset,
    )

    @Test
    fun `reset keeps the supplied density and restores the other launcher fields`() = runBlocking {
        val completed = useCase(CHOSEN_DENSITY)

        assertTrue("the reset reported failure", completed)
        assertEquals(CHOSEN_DENSITY, settings.currentSettings.launcherDensityFactor, EXACT)
        assertEquals(
            AppSettings().launcherDesktopLocked,
            settings.currentSettings.launcherDesktopLocked,
        )
    }

    // S5010: the dim-clock toggle sits in the launcher dialog but outside the nested launcher group, so
    // replacing the group alone left a value the user turned on surviving the reset.
    @Test
    fun `reset returns the dim clock overlay toggle to its default`() = runBlocking {
        useCase(CHOSEN_DENSITY)

        assertEquals(
            AppSettings().dimClockOverlayEnabled,
            settings.currentSettings.dimClockOverlayEnabled,
        )
    }

    // A second write after the reset is the race ADR-3 rejects: the launcher redraws between the two
    // and would seed the desktop at the rolled-back density.
    @Test
    fun `reset writes the settings exactly once`() = runBlocking {
        useCase(CHOSEN_DENSITY)

        assertEquals(1, settings.updatedSettings.size)
    }

    @Test
    fun `reset clears a widget instance for every target the delete returned`() = runBlocking {
        coEvery { desktop.clearAll() } returns listOf(FRAME_TARGET, CAPTURE_TARGET, "app:com.example")

        val completed = useCase(CHOSEN_DENSITY)

        assertTrue("the reset reported failure", completed)
        verify(exactly = 3) { cleaner.clearInstanceOf(any()) }
        verify { cleaner.clearInstanceOf(FRAME_TARGET) }
        verify { cleaner.clearInstanceOf(CAPTURE_TARGET) }
        // A shortcut target goes through the same call rather than being filtered here - every
        // guard lives behind the seam, so the use case never learns which gadgets configure.
        verify { cleaner.clearInstanceOf("app:com.example") }
    }

    @Test
    fun `reset with no deleted targets skips the cleanup seam`() = runBlocking {
        coEvery { desktop.clearAll() } returns emptyList()

        useCase(CHOSEN_DENSITY)

        verify(exactly = 0) { cleaner.clearInstanceOf(any()) }
    }

    // S2330 strategic 11 criterion 6: after a reset the mechanism must behave as on a clean install,
    // and only clearing to absent does that - an empty baseline would read the whole launchable set
    // as newly enabled and bury the re-seeded desktop.
    @Test
    fun `reset clears the shortcut sync baseline`() = runBlocking {
        useCase(CHOSEN_DENSITY)

        coVerify(exactly = 1) { shortcutSyncBaseline.clearSyncedRoutes() }
    }

    // S2564: the resource baseline is cleared by name, not by the route call widening its meaning -
    // a surviving one would read every re-provisioned aggregate as already accounted for.
    @Test
    fun `reset clears the resource tile sync baseline`() = runBlocking {
        useCase(CHOSEN_DENSITY)

        coVerify(exactly = 1) { shortcutSyncBaseline.clearSyncedResourcePaths() }
    }

    // S2859: the Add-resource tile flag is cleared by name, so the re-seeded desktop gets the tile -
    // a surviving flag would make the backfill skip a desktop that no longer carries the cell.
    @Test
    fun `reset clears the Add-resource tile backfill flag`() = runBlocking {
        useCase(CHOSEN_DENSITY)

        coVerify(exactly = 1) { shortcutSyncBaseline.clearResourcesAddTileBackfilled() }
    }

    // FMSAND-5678: the smartphone column sets two taskbar rows and the top status strip; a reset to factory
    // values took both away from a device Welcome had given them.
    @Test
    fun `reset restores the launcher values the device profile gives a fresh install`() = runBlocking {
        coEvery { profilePreset.freshInstallSettingsForCurrentProfile() } returns AppSettings().withLauncher {
            copy(taskbarRows = PROFILE_TASKBAR_ROWS, topStatusStripMode = true, densityFactor = PROFILE_DENSITY)
        }

        val completed = useCase(CHOSEN_DENSITY)

        assertTrue("the reset reported failure", completed)
        val launcher = settings.currentSettings.launcher
        assertEquals(PROFILE_TASKBAR_ROWS, launcher.taskbarRows)
        assertTrue("the profile's top status strip was lost", launcher.topStatusStripMode)
        // The dialog's choice still wins over the profile column, as S1886 ruled.
        assertEquals(CHOSEN_DENSITY, launcher.densityFactor, EXACT)
    }

    // FMSAND-5678: the delete is what sends the launcher into its re-seed, so a fold cleared after it
    // could already have been read by the re-seeded headers.
    @Test
    fun `reset unfolds every desktop section before the desktop is deleted`() = runBlocking {
        useCase(CHOSEN_DENSITY)

        coVerifyOrder {
            sectionVisibility.clearAll()
            desktop.clearAll()
        }
    }

    // The delete starts the launcher's re-seed, which measures the grid beside the taskbar these settings place.
    @Test
    fun `reset writes the launcher settings before the desktop is deleted`() = runBlocking {
        var writtenBeforeDelete = 0
        coEvery { desktop.clearAll() } coAnswers {
            writtenBeforeDelete = settings.updatedSettings.size
            emptyList()
        }

        useCase(CHOSEN_DENSITY)

        assertEquals(1, writtenBeforeDelete)
    }

    // FMSAND-5683: user-pinned taskbar icons survive a launcher reset.
    @Test
    fun `reset keeps existing taskbar pins and does not reseed`() = runBlocking {
        val completed = useCase(CHOSEN_DENSITY)

        assertTrue("the reset reported failure", completed)
        coVerify(exactly = 0) { pins.clearPins() }
        coVerify(exactly = 0) { resolveStarterPins(any(), any(), any()) }
    }

    // FMSAND-5683: when the user had no pins, reset seeds starter + recent-weeks frequent apps
    // using launch stats read before clearLaunchStats().
    @Test
    fun `reset with no pins reads launch stats before clearing and seeds starter pins`() = runBlocking {
        val stats = mapOf(
            LauncherCellCommand.App(FREQUENT_PKG).encode() to LaunchStats(LAUNCH_COUNT, LAUNCH_TS),
        )
        every { pins.observePins() } returns flowOf(emptyList())
        every { installedApps.observeLaunchStats() } returns flowOf(stats)
        coEvery {
            resolveStarterPins(launchStats = stats, includeFrequentApps = true, nowMillis = any())
        } returns listOf(LauncherCellCommand.App(FREQUENT_PKG))

        val completed = useCase(CHOSEN_DENSITY)

        assertTrue("the reset reported failure", completed)
        coVerifyOrder {
            installedApps.observeLaunchStats()
            pins.addPin(LauncherCellCommand.App(FREQUENT_PKG))
            installedApps.clearLaunchStats()
        }
    }

    @Test
    fun `reset with new targetProfileType switches profile and applies preset before clearAll`() = runBlocking {
        coEvery { profilePreset.freshInstallSettingsFor(DeviceProfileType.HOME_TABLET) } returns AppSettings()
        coEvery { profilePreset.currentProfile() } returns DeviceProfile(
            type = DeviceProfileType.PERSONAL_SMARTPHONE,
            source = DeviceProfileSource.AUTO_DETECTED,
            confidence = DetectionConfidence.MEDIUM,
            presetVersion = 1,
            appliedAtInstallTime = true,
            lastModified = 0L,
        )
        coEvery {
            profilePreset.switchToManualProfileAndApply(DeviceProfileType.HOME_TABLET, any())
        } returns Result.success(Unit)

        val completed = useCase(CHOSEN_DENSITY, DeviceProfileType.HOME_TABLET)

        assertTrue("the reset reported failure", completed)
        coVerifyOrder {
            profilePreset.switchToManualProfileAndApply(DeviceProfileType.HOME_TABLET, any())
            desktop.clearAll()
        }
    }

    @Test
    fun `reset with unchanged targetProfileType skips profile switch`() = runBlocking {
        coEvery { profilePreset.freshInstallSettingsFor(DeviceProfileType.PERSONAL_SMARTPHONE) } returns AppSettings()
        coEvery { profilePreset.currentProfile() } returns DeviceProfile(
            type = DeviceProfileType.PERSONAL_SMARTPHONE,
            source = DeviceProfileSource.MANUAL_SELECTION,
            confidence = DetectionConfidence.NONE,
            presetVersion = 1,
            appliedAtInstallTime = true,
            lastModified = 0L,
        )

        val completed = useCase(CHOSEN_DENSITY, DeviceProfileType.PERSONAL_SMARTPHONE)

        assertTrue("the reset reported failure", completed)
        coVerify(exactly = 0) { profilePreset.switchToManualProfileAndApply(any(), any()) }
    }

    @Test
    fun `reset aborts before clearAll when targetProfileType preset apply fails`() = runBlocking {
        coEvery { profilePreset.freshInstallSettingsFor(DeviceProfileType.HOME_TABLET) } returns AppSettings()
        coEvery { profilePreset.currentProfile() } returns DeviceProfile(
            type = DeviceProfileType.PERSONAL_SMARTPHONE,
            source = DeviceProfileSource.MANUAL_SELECTION,
            confidence = DetectionConfidence.NONE,
            presetVersion = 1,
            appliedAtInstallTime = true,
            lastModified = 0L,
        )
        coEvery {
            profilePreset.switchToManualProfileAndApply(DeviceProfileType.HOME_TABLET, any())
        } returns Result.failure(IllegalStateException("preset failed"))

        val completed = useCase(CHOSEN_DENSITY, DeviceProfileType.HOME_TABLET)

        assertFalse("the reset must report failure when profile switch fails", completed)
        coVerify(exactly = 0) { desktop.clearAll() }
    }

    private companion object {
        const val CHOSEN_DENSITY = 1.25f
        const val STALE_DENSITY = 0.75f
        const val PROFILE_DENSITY = 1.5f
        const val PROFILE_TASKBAR_ROWS = 2
        const val EXACT = 0f
        const val PINNED_PKG = "org.telegram.messenger"
        const val FREQUENT_PKG = "com.example.frequent"
        const val LAUNCH_COUNT = 7
        const val LAUNCH_TS = 1_000_000L

        /** Configured gadget targets carrying their launcher tokens as the param (S1930 codec). */
        const val FRAME_TARGET = "gadget:random_photo_frame/-1000001"
        const val CAPTURE_TARGET = "gadget:camera_quick_capture/-1000002"
    }
}
