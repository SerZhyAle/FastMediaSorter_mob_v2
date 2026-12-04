package com.sza.fastmediasorter.domain.model

import com.sza.fastmediasorter.domain.usecase.BackupPayload

/** Typed JSON value for a registered key inside the shared `sza-settings-backup` envelope. */
sealed interface SharedSettingValue {
    data class BoolVal(val value: Boolean) : SharedSettingValue
    data class IntVal(val value: Int) : SharedSettingValue
    data class StringVal(val value: String) : SharedSettingValue
    data class StringListVal(val value: List<String>) : SharedSettingValue
}

/**
 * Validated `sza-settings-backup` 1.x interchange document (contract SETTINGS-BACKUP 0.2).
 * Holds parsed shared settings, allowlisted `fms-a` extensions, and preview disclosure lists.
 */
data class SharedSettingsEnvelope(
    val format: String,
    val versionMajor: Int,
    val versionMinor: Int,
    val producer: String,
    val exportedAt: String,
    val excludedCategories: List<String>,
    val settings: Map<String, SharedSettingValue>,
    val ownExtensionPreferences: List<BackupPreference>,
    val unknownTopLevelKeys: List<String>,
    val unknownSettingsKeys: List<String>,
    val unsupportedSettingsKeys: List<String>,
    val unknownEnumKeys: List<String>,
    val degradedOrClampedKeys: List<String>,
    val skippedOtherProductExtensions: List<String>,
    val skippedOwnExtensionKeys: List<String>
) {
    val totalSkippedCount: Int
        get() = unknownSettingsKeys.size +
            unsupportedSettingsKeys.size +
            unknownEnumKeys.size +
            skippedOtherProductExtensions.size +
            skippedOwnExtensionKeys.size
}

/** Explicit dispatch target for settings restore: shared cross-product envelope or legacy native payload. */
sealed interface SettingsBackupDocument {
    data class SharedEnvelope(val envelope: SharedSettingsEnvelope) : SettingsBackupDocument
    data class LegacyNative(val payload: BackupPayload) : SettingsBackupDocument
}
