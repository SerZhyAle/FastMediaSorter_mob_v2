package com.sza.fastmediasorter.domain.model

/** How a backup meets the settings already on the device (contract SETTINGS-BACKUP rule 3). */
enum class SettingsRestoreMode {
    /** Every setting and the launcher desktop come from the backup. */
    REPLACE,

    /** Only settings stored in the backup are written; a launcher desktop that holds anything stays. */
    MERGE
}

/** Why a restore or a reset was refused or undone; the UI names each one to the user. */
enum class SettingsRestoreFailure {
    FILE_TOO_LARGE,
    FILE_DAMAGED,
    NEWER_VERSION,

    /** The snapshot could not be written or verified, so nothing was changed. */
    SNAPSHOT_FAILED,

    /** The restore failed and returning the previous settings failed too. */
    ROLLBACK_FAILED
}

class SettingsRestoreException(
    val reason: SettingsRestoreFailure,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/** The settings as they were before a restore or a reset, without the entries a backup never carries. */
data class SettingsSnapshot(
    val preferences: List<BackupPreference>,
    val exchangeAccountIdentities: Set<String>
)

/** What a validated backup holds, shown before anything is written. */
data class SettingsRestorePreview(
    val createdAt: String,
    val deviceModel: String,
    val appVersionName: String,
    val resourceCount: Int,
    val favoritesCount: Int,
    val skippedSettings: Int,
    val canMerge: Boolean,
    val producer: String = "",
    val appliedSettingsCount: Int = 0,
    val skippedOtherProductExtensions: List<String> = emptyList(),
    val degradedKeysCount: Int = 0
)
