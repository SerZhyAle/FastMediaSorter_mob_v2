package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.domain.model.UnitSystem
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import javax.inject.Inject

/**
 * FMSAND-5774: flips the persisted measurement system between Metric (°C) and Imperial (°F).
 */
class ToggleUnitSystemUseCase @Inject constructor(
    private val settingsRepository: SettingsRepository,
) {
    suspend operator fun invoke() {
        settingsRepository.updateSettings { current ->
            val next = if (current.unitSystem == UnitSystem.METRIC) {
                UnitSystem.IMPERIAL
            } else {
                UnitSystem.METRIC
            }
            current.copy(unitSystem = next)
        }
    }
}
