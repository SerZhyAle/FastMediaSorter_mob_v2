package com.sza.fastmediasorter.domain.model

/**
 * Result of saving standard application settings to the exchange server.
 */
sealed interface ExchangeSettingsSaveResult {
    /** [sealed]: the standard went as `formatVersion` 2 (DEVICE-EXCHANGE 1.28), not as a clear one. */
    data class Success(
        val version: Int?,
        val updatedAt: String?,
        val sealed: Boolean = false
    ) : ExchangeSettingsSaveResult
    data class Refused(val reason: String, val message: String?) : ExchangeSettingsSaveResult

    /** Nothing was sent: a sealed save the dialog promised cannot be made, and a clear one is never sent instead. */
    data class NotSent(val message: ExchangeMessage) : ExchangeSettingsSaveResult
    data class Error(val cause: Throwable) : ExchangeSettingsSaveResult
}

/**
 * Result of retrieving standard application settings from the exchange server.
 */
sealed interface ExchangeSettingsGetResult {
    /** [settingsPayload] is the clear standard, opened when it came sealed ([sealed]). */
    data class Success(
        val formatVersion: Int,
        val settingsPayload: String,
        val updatedAt: String?,
        val sealed: Boolean = false
    ) : ExchangeSettingsGetResult
    data class Refused(val reason: String, val message: String?) : ExchangeSettingsGetResult

    /** The standard is there but this device applies nothing of it (1.28 item HB); [message] says why. */
    data class Unreadable(val message: ExchangeMessage) : ExchangeSettingsGetResult
    data class Error(val cause: Throwable) : ExchangeSettingsGetResult
}
