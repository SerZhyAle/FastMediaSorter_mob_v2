package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonObject

/**
 * Wire envelopes and keys for exchanging application settings with Media Exchange Server per DEVICE-EXCHANGE
 * PROPOSAL-2026-11-09-app-settings-exchange-standard.
 */
object ExchangeSettingsEnvelopes {

    const val TYPE_SETTINGS_SAVE_STANDARD = "settings_save_standard"
    const val TYPE_SETTINGS_SAVED = "settings_saved"
    const val TYPE_SETTINGS_GET_STANDARD = "settings_get_standard"
    const val TYPE_SETTINGS_STANDARD_PAYLOAD = "settings_standard_payload"

    const val KEY_APP_ID = "appId"
    const val KEY_FORMAT_VERSION = "formatVersion"
    const val KEY_SETTINGS_PAYLOAD = "settingsPayload"
    const val KEY_TIMESTAMP = "timestamp"
    const val KEY_VERSION = "version"
    const val KEY_UPDATED_AT = "updatedAt"

    /** Optional text on a settings `refused`; the dialog falls back to the reason when it is absent. */
    const val KEY_MESSAGE = "message"

    const val APP_ID_FMS_A = "fms_a"
    const val CURRENT_FORMAT_VERSION = 1

    /** Item GZ: the sealed standard; `settingsPayload` then wraps one item DH box. */
    const val FORMAT_VERSION_SEALED = 2

    /** Item GZ bounds: the clear groups before sealing, and the whole outer `settingsPayload`, in UTF-8 bytes. */
    const val MAX_CLEAR_BYTES = 65_536
    const val MAX_SEALED_PAYLOAD_BYTES = 122_880

    const val KEY_SEALED = "sealed"

    const val REASON_NOT_FOUND = "not-found"
    const val REASON_INVALID_PAYLOAD = "invalid-payload"
    const val REASON_APP_ID_MISMATCH = "app-id-mismatch"
    const val REASON_VERSION_INCOMPATIBLE = "version-incompatible"
    const val REASON_UNAUTHORIZED = "unauthorized"

    data class SettingsSaved(
        val appId: String?,
        val version: Int?,
        val updatedAt: String?
    )

    data class SettingsStandardPayload(
        val appId: String?,
        val formatVersion: Int?,
        val settingsPayload: String?,
        val updatedAt: String?
    )

    fun buildSaveStandardEnvelope(
        appId: String = APP_ID_FMS_A,
        formatVersion: Int = CURRENT_FORMAT_VERSION,
        payloadJson: String,
        timestamp: String
    ): DeviceExchangeEnvelope {
        val members = JsonObject().apply {
            addProperty(KEY_APP_ID, appId)
            addProperty(KEY_FORMAT_VERSION, formatVersion)
            addProperty(KEY_SETTINGS_PAYLOAD, payloadJson)
            addProperty(KEY_TIMESTAMP, timestamp)
        }
        return DeviceExchangeEnvelope(TYPE_SETTINGS_SAVE_STANDARD, members)
    }

    fun buildGetStandardEnvelope(appId: String = APP_ID_FMS_A): DeviceExchangeEnvelope {
        val members = JsonObject().apply {
            addProperty(KEY_APP_ID, appId)
        }
        return DeviceExchangeEnvelope(TYPE_SETTINGS_GET_STANDARD, members)
    }

    /** The outer `settingsPayload` of a sealed standard: compact `{"version":2,"sealed":{box}}` (item GZ). */
    fun buildSealedPayload(box: JsonObject): String = JsonObject().apply {
        addProperty(KEY_VERSION, FORMAT_VERSION_SEALED)
        add(KEY_SEALED, box)
    }.toString()

    /** The box of a sealed `settingsPayload`, or null when the wrapper is not the item GZ shape. */
    fun parseSealedBox(settingsPayload: String): JsonObject? = runCatching {
        val root = com.google.gson.JsonParser.parseString(settingsPayload).asJsonObject
        root.takeIf { it.get(KEY_VERSION)?.asInt == FORMAT_VERSION_SEALED }?.getAsJsonObject(KEY_SEALED)
    }.getOrNull()

    fun parseSettingsSaved(envelope: DeviceExchangeEnvelope): SettingsSaved? {
        if (envelope.type != TYPE_SETTINGS_SAVED) return null
        return SettingsSaved(
            appId = envelope.string(KEY_APP_ID),
            version = envelope.int(KEY_VERSION),
            updatedAt = envelope.string(KEY_UPDATED_AT)
        )
    }

    fun parseStandardPayload(envelope: DeviceExchangeEnvelope): SettingsStandardPayload? {
        if (envelope.type != TYPE_SETTINGS_STANDARD_PAYLOAD) return null
        return SettingsStandardPayload(
            appId = envelope.string(KEY_APP_ID),
            formatVersion = envelope.int(KEY_FORMAT_VERSION),
            settingsPayload = envelope.string(KEY_SETTINGS_PAYLOAD),
            updatedAt = envelope.string(KEY_UPDATED_AT)
        )
    }
}
