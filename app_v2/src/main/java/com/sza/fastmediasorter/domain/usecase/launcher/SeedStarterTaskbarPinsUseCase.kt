package com.sza.fastmediasorter.domain.usecase.launcher

import com.sza.fastmediasorter.domain.repository.LaunchStats
import com.sza.fastmediasorter.domain.repository.LauncherPinsRepository
import kotlinx.coroutines.flow.first
import timber.log.Timber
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
        Timber.d("FMSAND-5683: seedStarterPins empty=%s frequent=%s", existingEmpty, includeFrequentApps)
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
}
