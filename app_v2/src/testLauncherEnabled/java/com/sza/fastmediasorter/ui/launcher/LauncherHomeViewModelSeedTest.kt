package com.sza.fastmediasorter.ui.launcher

import androidx.lifecycle.SavedStateHandle
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.launcher.LauncherOrientation
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.testing.MainDispatcherRule
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherTaskbarEdge
import com.sza.fastmediasorter.ui.launcher.tray.LauncherTrayComposition
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * S1680: every settings-derived flow of [LauncherHomeViewModel] must start from the domain defaults
 * rather than from a copied literal, so a changed default cannot leave a seed behind rendering the
 * previous one.
 *
 * The storage flow deliberately never emits, which parks each flow on its seed - the same window the
 * launcher spends its first ~100 ms in on a cold start.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LauncherHomeViewModelSeedTest {

    @get:Rule
    val dispatcherRule = MainDispatcherRule()

    private val defaults = AppSettings()

    private fun viewModel(): LauncherHomeViewModel {
        val settingsRepository = mockk<SettingsRepository>()
        every { settingsRepository.getSettings() } returns MutableSharedFlow<AppSettings>()
        return LauncherHomeViewModel(
            visibility = mockk(relaxed = true),
            desktopDependencies = mockk(relaxed = true),
            taskbarDependencies = mockk(relaxed = true),
            shortcutDependencies = mockk(relaxed = true),
            cellMenuDependencies = mockk(relaxed = true),
            executeCommand = mockk(relaxed = true),
            settingsRepository = settingsRepository,
            observeStreams = mockk(relaxed = true),
            executeScheduledOperation = mockk(relaxed = true),
            isCameraWallpaperAvailable = mockk(relaxed = true),
            savedStateHandle = SavedStateHandle(),
            resolveRouteAvailability = mockk(relaxed = true),
            powerStateObserver = mockk(relaxed = true),
        )
    }

    @Test
    fun `scalar seeds equal the domain defaults`() {
        val viewModel = viewModel()

        assertEquals(defaults.launcherDensityFactor, viewModel.densityFactor.value, 0f)
        assertEquals(defaults.launcherDesktopLocked, viewModel.desktopLocked.value)
        assertEquals(defaults.launcherReplaceSystemStatusArea, viewModel.replaceSystemStatusArea.value)
        assertEquals(
            LauncherTaskbarEdge.fromToken(defaults.launcherTaskbarPlacement),
            viewModel.taskbarEdge.value,
        )
    }

    @Test
    fun `composed seeds equal what the defaults would render`() {
        val viewModel = viewModel()

        assertEquals(
            defaults.launcherTopStatusStripMode && defaults.launcherReplaceSystemStatusArea,
            viewModel.topStatusStripMode.value,
        )
        assertEquals(
            defaults.launcherReplaceSystemStatusArea && !defaults.launcherTopStatusStripMode,
            viewModel.taskbarTrayContentVisible.value,
        )
        assertEquals(LauncherTrayComposition.from(defaults), viewModel.trayComposition.value)
        // The seed cannot probe the disk, so it resolves as if the stored image were unavailable - which
        // decides nothing while the default mode is not IMAGE.
        assertEquals(
            resolveLauncherWallpaper(
                mode = defaults.launcherWallpaperMode,
                imagePath = defaults.launcherWallpaperImagePath,
                imageAvailable = false,
                cameraId = defaults.launcherWallpaperCameraId,
                cameraAvailable = false,
            ),
            viewModel.wallpaper.value,
        )
    }

    @Test
    fun `addCell uses activeScreenIndex when no screenIndex explicit`() {
        val desktopRepository = mockk<com.sza.fastmediasorter.domain.repository.LauncherDesktopRepository>(
            relaxed = true
        )
        val desktopDependencies = mockk<com.sza.fastmediasorter.ui.launcher.LauncherDesktopDependencies>(relaxed = true)
        every { desktopDependencies.desktopRepository } returns desktopRepository

        val settingsRepository = mockk<SettingsRepository>()
        every { settingsRepository.getSettings() } returns MutableSharedFlow<AppSettings>()

        val viewModel = LauncherHomeViewModel(
            visibility = mockk(relaxed = true),
            desktopDependencies = desktopDependencies,
            taskbarDependencies = mockk(relaxed = true),
            shortcutDependencies = mockk(relaxed = true),
            cellMenuDependencies = mockk(relaxed = true),
            executeCommand = mockk(relaxed = true),
            settingsRepository = settingsRepository,
            observeStreams = mockk(relaxed = true),
            executeScheduledOperation = mockk(relaxed = true),
            isCameraWallpaperAvailable = mockk(relaxed = true),
            savedStateHandle = SavedStateHandle(),
            resolveRouteAvailability = mockk(relaxed = true),
            powerStateObserver = mockk(relaxed = true),
        )

        viewModel.setActiveScreenIndex(1)
        assertEquals(1, viewModel.activeScreenIndex.value)

        val cellSlot = io.mockk.slot<com.sza.fastmediasorter.domain.model.launcher.LauncherCell>()
        io.mockk.coEvery {
            desktopRepository.addCell(capture(cellSlot), any())
        } returns com.sza.fastmediasorter.domain.model.launcher.LauncherCellPlacement.Placed(1L)

        viewModel.addCell(
            rowIndex = 0,
            colIndex = 0,
            draft = com.sza.fastmediasorter.domain.model.launcher.LauncherCellDraft(
                kind = com.sza.fastmediasorter.domain.model.launcher.LauncherCellKind.SHORTCUT,
                target = "app:test",
                spanW = 1,
                spanH = 1,
            ),
            columns = 4,
        )

        dispatcherRule.testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, cellSlot.captured.screenIndex)
    }

    @Test
    fun `taskbarEdge switches between portrait and landscape placement on orientation change`() {
        val settingsRepository = mockk<SettingsRepository>()
        every { settingsRepository.getSettings() } returns flowOf(
            AppSettings().withLauncher {
                copy(
                    taskbarPlacement = AppSettings.LAUNCHER_TASKBAR_PLACEMENT_BOTTOM,
                    taskbarPlacementLandscape = AppSettings.LAUNCHER_TASKBAR_PLACEMENT_LEFT,
                )
            },
        )
        val viewModel = LauncherHomeViewModel(
            visibility = mockk(relaxed = true),
            desktopDependencies = mockk(relaxed = true),
            taskbarDependencies = mockk(relaxed = true),
            shortcutDependencies = mockk(relaxed = true),
            cellMenuDependencies = mockk(relaxed = true),
            executeCommand = mockk(relaxed = true),
            settingsRepository = settingsRepository,
            observeStreams = mockk(relaxed = true),
            executeScheduledOperation = mockk(relaxed = true),
            isCameraWallpaperAvailable = mockk(relaxed = true),
            savedStateHandle = SavedStateHandle(),
            resolveRouteAvailability = mockk(relaxed = true),
            powerStateObserver = mockk(relaxed = true),
        )
        dispatcherRule.testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(LauncherTaskbarEdge.BOTTOM, viewModel.taskbarEdge.value)

        viewModel.setOrientation(LauncherOrientation.LANDSCAPE)
        dispatcherRule.testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(LauncherTaskbarEdge.LEFT, viewModel.taskbarEdge.value)

        viewModel.setOrientation(LauncherOrientation.PORTRAIT)
        dispatcherRule.testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(LauncherTaskbarEdge.BOTTOM, viewModel.taskbarEdge.value)
    }

    @Test
    fun `persistColumns waits for settingsLoaded and expectedTaskbarEdge reflects loaded snapshot`() {
        val desktopRepository = mockk<com.sza.fastmediasorter.domain.repository.LauncherDesktopRepository>(
            relaxed = true,
        )
        val desktopDependencies = mockk<LauncherDesktopDependencies>(relaxed = true)
        every { desktopDependencies.desktopRepository } returns desktopRepository
        val settingsFlow = MutableSharedFlow<AppSettings>()
        val settingsRepository = mockk<SettingsRepository>()
        every { settingsRepository.getSettings() } returns settingsFlow

        val viewModel = LauncherHomeViewModel(
            visibility = mockk(relaxed = true),
            desktopDependencies = desktopDependencies,
            taskbarDependencies = mockk(relaxed = true),
            shortcutDependencies = mockk(relaxed = true),
            cellMenuDependencies = mockk(relaxed = true),
            executeCommand = mockk(relaxed = true),
            settingsRepository = settingsRepository,
            observeStreams = mockk(relaxed = true),
            executeScheduledOperation = mockk(relaxed = true),
            isCameraWallpaperAvailable = mockk(relaxed = true),
            savedStateHandle = SavedStateHandle(),
            resolveRouteAvailability = mockk(relaxed = true),
            powerStateObserver = mockk(relaxed = true),
        )

        assertEquals(false, viewModel.settingsLoaded.value)
        assertEquals(null, viewModel.expectedTaskbarEdge(LauncherOrientation.PORTRAIT))
        viewModel.persistColumns(LauncherOrientation.PORTRAIT, 3)
        dispatcherRule.testDispatcher.scheduler.advanceUntilIdle()
        io.mockk.coVerify(exactly = 0) { desktopRepository.updateColumns(any(), any()) }

        kotlinx.coroutines.test.runTest {
            settingsFlow.emit(
                AppSettings().withLauncher {
                    copy(
                        densityFactor = 1.5f,
                        taskbarPlacement = AppSettings.LAUNCHER_TASKBAR_PLACEMENT_BOTTOM,
                        taskbarPlacementLandscape = AppSettings.LAUNCHER_TASKBAR_PLACEMENT_LEFT,
                    )
                },
            )
        }
        dispatcherRule.testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(true, viewModel.settingsLoaded.value)
        assertEquals(1.5f, viewModel.densityFactor.value, 0f)
        assertEquals(LauncherTaskbarEdge.BOTTOM, viewModel.expectedTaskbarEdge(LauncherOrientation.PORTRAIT))
        assertEquals(LauncherTaskbarEdge.LEFT, viewModel.expectedTaskbarEdge(LauncherOrientation.LANDSCAPE))

        viewModel.persistColumns(LauncherOrientation.PORTRAIT, 5)
        dispatcherRule.testDispatcher.scheduler.advanceUntilIdle()
        io.mockk.coVerify(exactly = 1) { desktopRepository.updateColumns(LauncherOrientation.PORTRAIT, 5) }
    }
}
