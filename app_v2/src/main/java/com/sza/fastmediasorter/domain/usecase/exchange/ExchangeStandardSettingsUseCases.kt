package com.sza.fastmediasorter.domain.usecase.exchange

import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeSettingsClient
import com.sza.fastmediasorter.data.remote.exchange.ExchangeSettingsSealingSource
import com.sza.fastmediasorter.data.repository.ExchangeE2eRepository
import com.sza.fastmediasorter.domain.exchange.StandardSettingsSerializer
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeSettingsGetResult
import com.sza.fastmediasorter.domain.model.ExchangeSettingsSaveResult
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/**
 * Whether a standard saved through [entry] is sealed (DEVICE-EXCHANGE 1.28 item GY): the server lists the sealed
 * feature and this device holds its own key. The dialog asks the same question before it describes the action.
 */
class ResolveStandardSettingsSealUseCase @Inject constructor(
    private val e2e: ExchangeE2eRepository
) {
    suspend operator fun invoke(entry: DeviceExchangeAccountEntry): Boolean =
        entry.offersSealedSettings && e2e.self(entry) != null
}

/**
 * Saves current local application settings to Media Exchange Server as standard settings profile.
 */
class SaveStandardSettingsUseCase @Inject constructor(
    private val client: DeviceExchangeSettingsClient,
    private val settingsRepository: SettingsRepository,
    private val e2e: ExchangeE2eRepository,
    private val resolveSeal: ResolveStandardSettingsSealUseCase
) {
    suspend operator fun invoke(
        entry: DeviceExchangeAccountEntry,
        selectedGroups: Set<String> = StandardSettingsSerializer.ALL_GROUPS
    ): ExchangeSettingsSaveResult {
        val settings = settingsRepository.getSettings().first()
        val payloadJson = StandardSettingsSerializer.serialize(settings, selectedGroups)
        val sealing = ExchangeSettingsSealingSource { devices -> e2e.sealing(entry, devices) }
        return client.saveStandard(entry, payloadJson, sealing.takeIf { resolveSeal(entry) })
    }
}

/**
 * Retrieves standard settings profile from Media Exchange Server and applies selected groups locally.
 */
class ApplyStandardSettingsUseCase @Inject constructor(
    private val client: DeviceExchangeSettingsClient,
    private val settingsRepository: SettingsRepository,
    private val e2e: ExchangeE2eRepository
) {
    suspend operator fun invoke(
        entry: DeviceExchangeAccountEntry,
        selectedGroups: Set<String> = StandardSettingsSerializer.ALL_GROUPS
    ): ExchangeSettingsGetResult {
        val sealing = ExchangeSettingsSealingSource { devices -> e2e.sealing(entry, devices) }
        val result = client.getStandard(entry, sealing)
        if (result is ExchangeSettingsGetResult.Success) {
            settingsRepository.updateSettings { current ->
                StandardSettingsSerializer.deserializeAndApply(current, result.settingsPayload, selectedGroups)
            }
        }
        return result
    }
}
