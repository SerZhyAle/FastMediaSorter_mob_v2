package com.sza.fastmediasorter.domain.usecase.launcher

import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.model.DeviceProfileType
import com.sza.fastmediasorter.domain.launcher.LauncherDesktopStores
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.repository.InstalledAppsRepository
import com.sza.fastmediasorter.domain.repository.LauncherJournalRepository
import com.sza.fastmediasorter.domain.repository.LauncherShortcutSyncRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.ApplyProfilePresetUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * S1400: puts the launcher back into the state a fresh install has.
 *
 * This is the single place that knows the full inventory of launcher-owned state, because the defect
 * this ticket answers is a state that gets forgotten in one of several scattered call sites. The
 * inventory:
 *
 * 1. Desktop cells of both orientations, plus the desktop-wide state row - the seeded flags go with it,
 *    which is what lets the launcher lay the starter set out again.
 * 2. Taskbar pins: FMSAND-5683 keeps user-pinned taskbar icons across reset; when the user has none
 *    yet, starter pins completed with recent-weeks most-launched apps are seeded using launch stats
 *    captured before step 4 clears them.
 * 3. The launch journal that feeds the recent strip.
 * 4. The launch statistics that feed the "most used" order.
 * 5. The launcher-scoped fields of [AppSettings] - and only those.
 * 6. The private copy of a user-picked wallpaper image.
 * 7. S2217: the stored instances behind configurable widget cells, cleared through
 *    [LauncherDesktopStores.configuredWidgetInstances] - the gadget codec lives in the launcher flavor source set,
 *    so the delete hands its removed rows' targets to a seam instead of reading them here.
 * 8. S2330: the shortcut-sync baseline - the set of routes the desktop has already accounted for.
 *    Cleared to absent rather than to empty, so the re-seeded desktop is adopted silently the way a
 *    fresh install adopts it, instead of every launchable route reading as newly enabled.
 * 9. S2859: the once-flag of the Add-resource tile backfill. Cleared together with the baselines,
 *    so the re-seeded desktop gets the tile again - a surviving flag would leave the fresh desktop
 *    without it, because the backfill reads the flag before it reads the grid.
 * 10. S5010: the dim-screen clock and status toggle. It sits in the launcher's "Screens and wallpaper"
 *    dialog but is a top-level [AppSettings] field, outside the nested [AppSettings.launcher] group, so
 *    the group replacement alone never reached it.
 * 11. FMSAND-5678: the fold state of the desktop sections, cleared through
 *    [LauncherDesktopStores.sectionVisibility]. The re-seeded desktop reuses the same section targets,
 *    so a fold that survived would close a section of the fresh desktop.
 *
 * A ticket that introduces a new launcher-owned store must extend this list, otherwise the reset goes
 * silently incomplete.
 *
 * Deliberately outside the inventory: the launcher-mode toggle (it lives in General settings, and
 * switching it off here would strand the user inside a dialog of a mode that no longer exists), the
 * system HOME role, and the cached list of installed apps (a rebuildable mirror of the device, not
 * launcher state).
 *
 * S2213: also outside it, and this one must stay outside - the place the user last picked for a weather
 * gadget. The reset clears the desktop and the launcher re-seeds the starter set, so a weather cell comes
 * back without a place of its own; clearing the remembered one too would return an empty block and make
 * the user search for his city again after every reset. The desktop layout is what the reset restores -
 * a choice the user made is not the layout.
 *
 * S1613: also outside it, and this one must stay outside - the platform's record of which shortcuts other
 * apps pinned to this launcher. That record is precisely what the desktop seed reads back to restore them
 * after this reset, so releasing the pins here would delete the restore silently instead of failing
 * visibly. Clearing our own cells is the whole job; the pins are not ours to drop.
 *
 * S1886, FMSAND-5678: the launcher group [restoreLauncherSettings] writes is not plain factory state - it is
 * the group a fresh install holds once Welcome applied the current device profile's preset (the factory
 * value only where the profile row is empty), except the icon density, which the reset dialog supplies.
 *
 * Re-seeding the starter desktop is NOT done here (strategic ADR-2, rewritten 2026-08-06). Only the
 * launcher knows the real grid geometry: the widths persisted in the desktop state cover just the
 * orientation that has actually been rendered, so a device that never rotated stores zero for the
 * other one. Clearing the seeded flags is the whole contract - the launcher seeds again from the
 * geometry it resolves at draw time.
 */
class ResetLauncherToDefaultsUseCase @Inject constructor(
    private val desktopStores: LauncherDesktopStores,
    private val seedStarterTaskbarPins: SeedStarterTaskbarPinsUseCase,
    private val journal: LauncherJournalRepository,
    private val installedApps: InstalledAppsRepository,
    private val settings: SettingsRepository,
    private val storeLauncherWallpaperUseCase: StoreLauncherWallpaperUseCase,
    private val shortcutSyncBaseline: LauncherShortcutSyncRepository,
    private val profilePreset: ApplyProfilePresetUseCase,
) {

    /** Returns whether the reset completed, so the caller can tell the user it did not happen. */
    suspend operator fun invoke(
        densityFactor: Float,
        targetProfileType: DeviceProfileType? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            // FMSAND-5678: resolved before anything is cleared, so a preset that cannot be read stops the
            // reset while the launcher is still whole.
            val freshInstall = if (targetProfileType != null) {
                profilePreset.freshInstallSettingsFor(targetProfileType)
            } else {
                profilePreset.freshInstallSettingsForCurrentProfile()
            }
            if (targetProfileType != null && targetProfileType != profilePreset.currentProfile().type) {
                profilePreset.switchToManualProfileAndApply(targetProfileType).getOrThrow()
            }
            // FMSAND-5683: capture launch frequency before clearing stats so an unpinned user receives
            // starter pins completed with their most-launched apps from recent weeks.
            val launchStatsBeforeClear = installedApps.observeLaunchStats().first()
            // Ahead of the desktop delete: the launcher re-seeds on the delete and measures the grid
            // beside the taskbar these settings place, so the old profile's edge must already be gone.
            restoreLauncherSettings(densityFactor, freshInstall)
            // FMSAND-5678: ahead of the desktop delete - the delete is what sends the launcher into its
            // re-seed, and a re-seeded header reads its fold state the moment it is drawn.
            desktopStores.sectionVisibility.clearAll()
            // S2217: the deleted rows are the only record of which configured widget instances
            // existed - their targets come back from the delete and go straight through the seam,
            // before the rest of the inventory clears anything else. The fold store cleared above
            // names sections only, never a widget instance.
            val clearedTargets = desktopStores.desktop.clearAll()
            clearedTargets.forEach { desktopStores.configuredWidgetInstances.clearInstanceOf(it) }
            seedStarterTaskbarPins.seedIfEmpty(
                launchStats = launchStatsBeforeClear,
                includeFrequentApps = true,
            )
            journal.clearJournal()
            installedApps.clearLaunchStats()
            shortcutSyncBaseline.clearSyncedRoutes()
            // S2564: both baselines by name. A resource baseline surviving the reset would let the
            // next sync pass read every re-provisioned aggregate as already accounted for.
            shortcutSyncBaseline.clearSyncedResourcePaths()
            // S2859: the Add-resource tile flag joins them, so the re-seeded desktop gets the tile.
            shortcutSyncBaseline.clearResourcesAddTileBackfilled()

            storeLauncherWallpaperUseCase.clear()
            true
        }.getOrElse { error ->
            error.rethrowIfCancellation()
            Timber.e(error, "Launcher reset failed")
            false
        }
    }

    /**
     * Replaces the launcher group with the one [freshInstall] holds and restores the launcher-hosted
     * toggles that live outside it, leaving every other setting untouched.
     *
     * S2300: the group is one nested field, so the reset is a single assignment - it can no longer fall
     * behind by missing a launcher setting added later.
     */
    private suspend fun restoreLauncherSettings(densityFactor: Float, freshInstall: AppSettings) {
        settings.updateSettings { current ->
            // S1401/S2213: the all-apps order and the remembered weather place survive a desktop reset -
            // the first is not desktop state, the second must outlive the cell that displays it.
            current.copy(
                launcher = freshInstall.launcher.copy(
                    densityFactor = densityFactor,
                    allAppsSortOrder = current.launcher.allAppsSortOrder,
                    allAppsSortDescending = current.launcher.allAppsSortDescending,
                    weatherLastLocation = current.launcher.weatherLastLocation,
                ),
                // S5010, FMSAND-5678: the profile row decides, and an empty row leaves the declared default.
                dimClockOverlayEnabled = freshInstall.dimClockOverlayEnabled,
            )
        }
    }
}
