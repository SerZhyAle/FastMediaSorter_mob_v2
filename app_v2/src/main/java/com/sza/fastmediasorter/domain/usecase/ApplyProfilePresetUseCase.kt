package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.core.xr.VrProfileSettingsSync
import com.sza.fastmediasorter.data.model.DetectionConfidence
import com.sza.fastmediasorter.data.model.DeviceProfile
import com.sza.fastmediasorter.data.model.DeviceProfileSource
import com.sza.fastmediasorter.data.model.DeviceProfileType
import com.sza.fastmediasorter.data.preset.DeviceProfilePresetApplier
import com.sza.fastmediasorter.data.preset.DeviceProfilePresetCsvDataSource
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.repository.DeviceProfileRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import timber.log.Timber
import javax.inject.Inject

/**
 * Applies the owner-authored device-profile preset to the current settings.
 *
 * The matrix lives in `assets/device_profile_presets.csv` (one row per [AppSettings] field, one column
 * per profile). Only non-empty cells are overrides; an empty cell keeps the
 * current value (on a fresh install that equals the code default - the intended "empty = default"
 * semantic). VR-capable flavors may still align the global 3D/VR toggle with the selected profile
 * even when the CSV column itself is empty.
 */
class ApplyProfilePresetUseCase @Inject constructor(
    private val presetDataSource: DeviceProfilePresetCsvDataSource,
    private val presetApplier: DeviceProfilePresetApplier,
    private val settingsRepository: SettingsRepository,
    private val profileRepository: DeviceProfileRepository,
    private val vrProfileSettingsSync: VrProfileSettingsSync,
    private val countProfilePresetOverridesUseCase: CountProfilePresetOverridesUseCase,
) {
    /**
     * S1216: how many settings [apply] would overwrite for [profileType]. Exposed here so a caller
     * that already holds this use case can name the number in a confirmation without taking a
     * second dependency, and so both call sites read the one implementation.
     */
    suspend fun overrideCount(profileType: DeviceProfileType): Int =
        countProfilePresetOverridesUseCase(profileType)

    suspend fun apply(profileType: DeviceProfileType, presetVersion: Int = 1): Result<Unit> {
        Timber.i("ApplyProfilePresetUseCase: Applying preset for $profileType (v$presetVersion)")
        return try {
            val hadOverrides = applySettingsOnly(profileType).getOrThrow()
            if (hadOverrides) {
                markPresetApplied(presetVersion).getOrThrow()
                Timber.i("ApplyProfilePresetUseCase: Preset applied successfully for $profileType")
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            // Coroutine cancellation is not a failure: never report it as Result.failure (callers log
            // those at error level). Propagate so structured concurrency unwinds correctly.
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Folds the profile's CSV overrides into the current settings (plus VR sync) and writes them,
     * WITHOUT touching the device-profile bookkeeping. Returns whether the profile had any overrides.
     *
     * Welcome applies the settings early - before the user reaches the capability/permission pages - so
     * those pages render the profile's defaults and any change the user then makes there survives to
     * completion. Re-writing the settings at Finish would clobber that deviation, which is why the
     * bookkeeping ([markPresetApplied]) is recorded separately.
     */
    suspend fun applySettingsOnly(profileType: DeviceProfileType): Result<Boolean> {
        val overrides = presetDataSource.load()[profileType].orEmpty()
        return try {
            // S0876: transform overload (mutex-serialized read+write) - Welcome invokes this during
            // onboarding, overlapping the enable-all flow's concurrent deliverable-install writers.
            // The write itself is a no-op when unchanged (S0018 idempotency guard in updateSettings),
            // so the old manual "skip if nothing changed" branch is no longer needed.
            var changed = false
            settingsRepository.updateSettings { current ->
                val updated = vrProfileSettingsSync.align(profileType, foldOverrides(current, overrides))
                changed = updated != current
                updated
            }
            if (!changed) {
                Timber.i("ApplyProfilePresetUseCase: No settings changes required for $profileType")
            }
            Result.success(overrides.isNotEmpty())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Returns the currently stored device profile. */
    suspend fun currentProfile(): DeviceProfile =
        profileRepository.getCurrentProfile().first()

    /**
     * FMSAND-5678: the settings a fresh install holds once Welcome applied the current profile - factory
     * defaults with the profile's overrides folded in and the VR alignment on top. Computed, never
     * written: the launcher reset takes its own settings group from here and leaves every other field
     * as the user has it.
     */
    suspend fun freshInstallSettingsForCurrentProfile(): AppSettings =
        freshInstallSettingsFor(profileRepository.getCurrentProfile().first().type)

    /** Computes fresh-install settings for an explicit [profileType] without persisting anything. */
    suspend fun freshInstallSettingsFor(profileType: DeviceProfileType): AppSettings {
        val overrides = presetDataSource.load()[profileType].orEmpty()
        return vrProfileSettingsSync.align(profileType, foldOverrides(AppSettings(), overrides))
    }

    /** Saves [profileType] as a manual selection and applies its preset settings. */
    suspend fun switchToManualProfileAndApply(
        profileType: DeviceProfileType,
        presetVersion: Int = 1,
    ): Result<Unit> {
        val profile = DeviceProfile(
            type = profileType,
            source = DeviceProfileSource.MANUAL_SELECTION,
            confidence = DetectionConfidence.NONE,
            presetVersion = 0,
            appliedAtInstallTime = profileType != DeviceProfileType.OTHER,
            lastModified = System.currentTimeMillis(),
        )
        profileRepository.saveProfile(profile)
        return apply(profileType, presetVersion)
    }

    /** Records that [presetVersion] was applied to the currently-saved device profile. */
    suspend fun markPresetApplied(presetVersion: Int): Result<Unit> =
        profileRepository.updatePresetApplied(presetVersion)

    private fun foldOverrides(base: AppSettings, overrides: Map<String, String>): AppSettings =
        overrides.entries.fold(base) { acc, (field, raw) -> presetApplier.applyOverride(acc, field, raw) }
}
