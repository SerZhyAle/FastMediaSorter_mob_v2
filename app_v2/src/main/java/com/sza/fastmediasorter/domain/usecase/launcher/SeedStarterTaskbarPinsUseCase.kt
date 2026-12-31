package com.sza.fastmediasorter.domain.usecase.launcher

import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.repository.LaunchStats
import com.sza.fastmediasorter.domain.repository.LauncherPinsRepository
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/**
 * FMSAND-5683: populates initial taskbar pins when the user has none yet,
 * leaving any existing user pins intact.
 */
class SeedStarterTaskbarPinsUseCase @Inject constructor(
    private val pins: LauncherPinsRepository,
    private val resolveStarterPins: ResolveStarterTaskbarPinsUseCase,
) {

    suspend fun seedIfEmpty(
        launchStats: Map<String, LaunchStats> = emptyMap(),
        includeFrequentApps: Boolean = false,
    ): Int {
        val existingEmpty = pins.observePins().first().isEmpty()
        if (!existingEmpty) return 0
        val commands = resolveStarterPins(
            launchStats = launchStats,
            includeFrequentApps = includeFrequentApps,
        )
        commands.forEach { command ->
            pins.addPin(command)
        }
        return commands.size
    }

    /**
     * FMSAND-6144: returns app packages currently pinned on the taskbar, or the starter pins that
     * would be seeded when the strip is empty, so starter desktop composition never duplicates them.
     */
    suspend fun pinnedAppPackages(): Set<String> {
        val current = pins.observePins().first().map { it.second }
        val commands = if (current.isNotEmpty()) current else resolveStarterPins()
        return commands.mapNotNullTo(linkedSetOf()) { (it as? LauncherCellCommand.App)?.packageName }
    }
}
