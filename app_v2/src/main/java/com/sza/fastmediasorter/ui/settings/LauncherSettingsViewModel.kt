package com.sza.fastmediasorter.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.core.launcher.LauncherMeasuredGrid
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.model.DeviceProfile
import com.sza.fastmediasorter.data.model.DeviceProfileType
import com.sza.fastmediasorter.domain.repository.DeviceProfileRepository
import com.sza.fastmediasorter.domain.repository.LauncherDesktopRepository
import com.sza.fastmediasorter.domain.usecase.launcher.BuildLauncherStarterPreviewUseCase
import com.sza.fastmediasorter.domain.usecase.launcher.ImportSystemShortcutsUseCase
import com.sza.fastmediasorter.domain.usecase.launcher.LauncherStarterPreview
import com.sza.fastmediasorter.domain.usecase.launcher.ResetLauncherToDefaultsUseCase
import com.sza.fastmediasorter.domain.usecase.launcher.ResolveProfileLauncherDensityUseCase
import com.sza.fastmediasorter.domain.usecase.launcher.SeedLauncherDesktopUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * S1400: the launcher settings dialog's own ViewModel.
 */
@HiltViewModel
class LauncherSettingsViewModel @Inject constructor(
    private val resetLauncherToDefaultsUseCase: ResetLauncherToDefaultsUseCase,
    private val importSystemShortcutsUseCase: ImportSystemShortcutsUseCase,
    private val resolveProfileLauncherDensityUseCase: ResolveProfileLauncherDensityUseCase,
    private val deviceProfileRepository: DeviceProfileRepository,
    private val buildLauncherStarterPreviewUseCase: BuildLauncherStarterPreviewUseCase,
    private val launcherDesktopRepository: LauncherDesktopRepository,
) : ViewModel() {

    private val _resetResult = Channel<Boolean>(Channel.BUFFERED)
    private val _importResult = Channel<Boolean>(Channel.BUFFERED)

    /** One outcome per reset attempt, consumed by the launcher settings dialog. */
    val resetResult: Flow<Boolean> = _resetResult.receiveAsFlow()

    /** One outcome per import attempt, consumed by the launcher settings dialog. */
    val importResult: Flow<Boolean> = _importResult.receiveAsFlow()

    /** Puts the launcher back to its as-installed state; the whole decision lives in the use case. */
    fun resetToDefaults(densityFactor: Float, targetProfileType: DeviceProfileType? = null) {
        viewModelScope.launch {
            _resetResult.send(resetLauncherToDefaultsUseCase(densityFactor, targetProfileType))
        }
    }

    /** Returns the currently stored device profile. */
    suspend fun currentProfile(): DeviceProfile =
        deviceProfileRepository.getCurrentProfile().first()

    /** S1886: the density the reset dialog opens on, taken from the device profile preset. */
    suspend fun presetDensityFactor(type: DeviceProfileType? = null): Float =
        if (type != null) {
            resolveProfileLauncherDensityUseCase.forProfile(type)
        } else {
            resolveProfileLauncherDensityUseCase()
        }

    /** Captures read-only starter inputs once so preview redraws reuse them without re-probing. */
    suspend fun capturePreviewInputs(): SeedLauncherDesktopUseCase.StarterSeedInputs? =
        runCatching { buildLauncherStarterPreviewUseCase.captureInputs() }
            .onFailure { it.rethrowIfCancellation() }
            .getOrNull()

    /** Builds a Screen-0 preview for [profile] and [grid], returning null on failure. */
    suspend fun buildStarterPreview(
        profile: DeviceProfileType,
        grid: LauncherMeasuredGrid,
        inputs: SeedLauncherDesktopUseCase.StarterSeedInputs?,
    ): LauncherStarterPreview? = buildLauncherStarterPreviewUseCase.build(profile, grid, inputs)

    /** True when either orientation already has a seeded launcher desktop on disk. */
    suspend fun hasSeededDesktop(): Boolean {
        val state = launcherDesktopRepository.state()
        return state.seededPortrait || state.seededLandscape
    }

    /** Imports system desktop shortcuts onto the launcher desktop grid. */
    fun importSystemShortcuts() {
        viewModelScope.launch {
            _importResult.send(importSystemShortcutsUseCase())
        }
    }
}
