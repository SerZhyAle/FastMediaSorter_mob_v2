package com.sza.fastmediasorter.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.core.launcher.LauncherMeasuredGrid
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.DeviceProfile
import com.sza.fastmediasorter.domain.model.DeviceProfileType
import com.sza.fastmediasorter.domain.model.launcher.LauncherSettings
import com.sza.fastmediasorter.domain.model.launcher.LauncherStarterPreview
import com.sza.fastmediasorter.domain.usecase.ApplyProfilePresetUseCase
import com.sza.fastmediasorter.domain.usecase.launcher.BuildLauncherStarterPreviewUseCase
import com.sza.fastmediasorter.domain.usecase.launcher.GetLauncherDesktopSeededUseCase
import com.sza.fastmediasorter.domain.usecase.launcher.ImportSystemShortcutsUseCase
import com.sza.fastmediasorter.domain.usecase.launcher.ResetLauncherToDefaultsUseCase
import com.sza.fastmediasorter.domain.usecase.launcher.ResolveProfileLauncherDensityUseCase
import com.sza.fastmediasorter.domain.usecase.launcher.SeedLauncherDesktopUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/** What an open reset confirmation shows, kept so a recreated screen can raise it unchanged. */
data class LauncherResetDraft(
    val initialType: DeviceProfileType,
    val selectedType: DeviceProfileType,
    val densityFactor: Float,
    val isTypeGuessed: Boolean,
)

/**
 * S1400: the launcher settings dialog's own ViewModel.
 */
@HiltViewModel
class LauncherSettingsViewModel @Inject constructor(
    private val resetLauncherToDefaultsUseCase: ResetLauncherToDefaultsUseCase,
    private val importSystemShortcutsUseCase: ImportSystemShortcutsUseCase,
    private val resolveProfileLauncherDensityUseCase: ResolveProfileLauncherDensityUseCase,
    private val applyProfilePresetUseCase: ApplyProfilePresetUseCase,
    private val buildLauncherStarterPreviewUseCase: BuildLauncherStarterPreviewUseCase,
    private val getLauncherDesktopSeededUseCase: GetLauncherDesktopSeededUseCase,
) : ViewModel() {

    private val _resetResult = Channel<Boolean>(Channel.BUFFERED)
    private val _importResult = Channel<Boolean>(Channel.BUFFERED)

    /** One outcome per reset attempt, consumed by the launcher settings dialog. */
    val resetResult: Flow<Boolean> = _resetResult.receiveAsFlow()

    /** One outcome per import attempt, consumed by the launcher settings dialog. */
    val importResult: Flow<Boolean> = _importResult.receiveAsFlow()

    /** The rebuild offer still waiting for an answer, kept here so a recreated screen can raise it again. */
    var pendingRebuildType: DeviceProfileType? = null

    /** The reset confirmation still waiting for an answer, with the choices made in it. */
    var pendingReset: LauncherResetDraft? = null

    /** Puts the launcher back to its as-installed state; the whole decision lives in the use case. */
    fun resetToDefaults(densityFactor: Float, targetProfileType: DeviceProfileType? = null) {
        viewModelScope.launch {
            _resetResult.send(resetLauncherToDefaultsUseCase(densityFactor, targetProfileType))
        }
    }

    /** Returns the currently stored device profile. */
    suspend fun currentProfile(): DeviceProfile =
        applyProfilePresetUseCase.currentProfile()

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

    /** Returns fresh-install launcher settings for [type] without persisting any change. */
    suspend fun freshInstallLauncherSettings(type: DeviceProfileType): LauncherSettings =
        applyProfilePresetUseCase.freshInstallSettingsFor(type).launcher

    /** Builds a Screen-0 preview for [profile] and [grid], returning null on failure. */
    suspend fun buildStarterPreview(
        profile: DeviceProfileType,
        grid: LauncherMeasuredGrid,
        inputs: SeedLauncherDesktopUseCase.StarterSeedInputs?,
        taskbarRows: Int = LauncherStarterPreview.DEFAULT_TASKBAR_ROWS,
        taskbarPlacement: String = AppSettings.LAUNCHER_TASKBAR_PLACEMENT_BOTTOM,
    ): LauncherStarterPreview? = buildLauncherStarterPreviewUseCase.build(
        profile = profile,
        grid = grid,
        inputs = inputs,
        taskbarRows = taskbarRows,
        taskbarPlacement = taskbarPlacement,
    )

    /** True when either orientation already has a seeded launcher desktop on disk. */
    suspend fun hasSeededDesktop(): Boolean = getLauncherDesktopSeededUseCase()

    /** Imports system desktop shortcuts onto the launcher desktop grid. */
    fun importSystemShortcuts() {
        viewModelScope.launch {
            _importResult.send(importSystemShortcutsUseCase())
        }
    }
}
