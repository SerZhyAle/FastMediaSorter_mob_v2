package com.sza.fastmediasorter.data.repository.settings

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.sza.fastmediasorter.domain.model.BackupPreference
import timber.log.Timber

/**
 * S3130: reads and writes the settings store as a loop over its stored entries, so a setting added
 * later travels in a backup without any edit here. The typed [com.sza.fastmediasorter.domain.usecase.BackupSettings]
 * section stays beside it and keeps the compatibility rules for backups taken before this existed.
 */
object RawPreferencesStore {

    private const val TYPE_BOOLEAN = "B"
    private const val TYPE_INT = "I"
    private const val TYPE_LONG = "L"
    private const val TYPE_FLOAT = "F"
    private const val TYPE_DOUBLE = "D"
    private const val TYPE_STRING = "S"
    private const val TYPE_STRING_SET = "SS"

    /** Unit separator - never part of a stored string-set member, unlike a comma or a space. */
    private const val SET_SEPARATOR = "\u001F"

    /**
     * Keys describing the state of THIS installation rather than a user choice. Restoring them on
     * another device would replay a one-shot decision the receiving install has its own answer for.
     */
    private val EXCLUDED_KEYS = setOf(
        "is_player_first_run",
        // S4238: the grant list names logins whose passwords never leave the phone, and the account
        // entries travel in their own typed section with a fresh device id and no token.
        "exchange_grants_v1",
        "device_exchange_account_entries"
    )

    /**
     * S4238: secret families keyed by a hashed or per-login suffix, so no fixed name lists them. The device
     * token and the folder PIN are encrypted with a key that never leaves the phone and the owner's rule is
     * that neither reaches a backup at all; a family named here is excluded as a whole, so a new member of
     * it needs no edit.
     *
     * S4794: the e2e key ciphertext and the trust lists share this DataStore. Restoring a trust list would
     * make the receiving phone trust sender keys it never saw, so the whole family stays on its own device
     * in export and in restore alike.
     */
    private val EXCLUDED_PREFIXES = listOf(
        "device_exchange_token_",
        "exchange_resource_pin_",
        "exchange_grant_password_",
        "device_exchange_e2e_key_",
        "device_exchange_e2e_trusted_",
        "device_exchange_e2e_grant_senders_",
        "device_exchange_circle_",
        "offered_storage_"
    )

    private fun isExcluded(name: String): Boolean =
        name in EXCLUDED_KEYS || EXCLUDED_PREFIXES.any { name.startsWith(it) }

    /** Every stored entry of [preferences], excluded keys and unsupported value types apart. */
    fun export(preferences: Preferences): List<BackupPreference> =
        preferences.asMap().mapNotNull { (key, value) ->
            val name = key.name
            when {
                isExcluded(name) -> null
                else -> encode(value)?.let { (type, encoded) -> BackupPreference(name, type, encoded) }
            }
        }.sortedBy { it.key }

    /** The entries a backup may carry: [export] narrowed to [BackupSettingsKeys]. */
    fun exportForBackup(preferences: Preferences): List<BackupPreference> =
        export(preferences).filter { BackupSettingsKeys.isAllowed(it.key) }

    /**
     * Writes [values] into [target] by preference name. With [allowedOnly] - the backup path - a name
     * outside [BackupSettingsKeys] is skipped, so neither a secret nor a key this build does not know is
     * written; without it (the local snapshot) every name is written as it came. A name whose stored type
     * differs from the incoming one is skipped rather than written, because the reader of that setting
     * would throw on the next read. Returns how many entries were skipped.
     */
    fun apply(target: MutablePreferences, values: List<BackupPreference>, allowedOnly: Boolean = false): Int {
        val existing = target.asMap().entries.associate { it.key.name to it.value }
        return values.count { entry ->
            if (allowedOnly && !BackupSettingsKeys.isAllowed(entry.key)) {
                Timber.w("raw settings: %s is not a backed-up setting, skipped on restore", entry.key)
                true
            } else {
                !applyEntry(target, entry, existing[entry.key])
            }
        }
    }

    /**
     * Puts a whole [export] back: an entry stored since then is removed. Entries an export never carries
     * stay as they are, so a newer token or trust list survives.
     */
    fun replaceAll(target: MutablePreferences, values: List<BackupPreference>) {
        target.asMap()
            .filter { (key, value) -> !isExcluded(key.name) && encode(value) != null }
            .keys
            .forEach { key -> target -= key }
        apply(target, values)
    }

    private fun applyEntry(target: MutablePreferences, entry: BackupPreference, stored: Any?): Boolean {
        val decoded = decode(entry)
        val skipReason = when {
            // The name is left out: a grant password key ends in the guest login.
            isExcluded(entry.key) -> "an excluded entry"
            decoded == null -> "${entry.key} of unreadable type '${entry.type}'"
            // Compare the type TAG, not the runtime class: a stored string set and a decoded one
            // are both Set yet arrive as different Set implementations.
            stored != null && encode(stored)?.first != encode(decoded)?.first ->
                "${entry.key}, whose type differs from the stored value,"
            else -> null
        }
        if (skipReason == null && decoded != null) {
            write(target, entry.key, decoded)
        } else {
            Timber.w("raw settings: %s skipped on restore", skipReason)
        }
        return skipReason == null
    }

    private fun encode(value: Any): Pair<String, String>? = when (value) {
        is Boolean -> TYPE_BOOLEAN to value.toString()
        is Int -> TYPE_INT to value.toString()
        is Long -> TYPE_LONG to value.toString()
        is Float -> TYPE_FLOAT to value.toString()
        is Double -> TYPE_DOUBLE to value.toString()
        is String -> TYPE_STRING to value
        is Set<*> -> TYPE_STRING_SET to value.filterIsInstance<String>().joinToString(SET_SEPARATOR)
        else -> null
    }

    private fun decode(entry: BackupPreference): Any? = when (entry.type) {
        TYPE_BOOLEAN -> entry.value.toBooleanStrictOrNull()
        TYPE_INT -> entry.value.toIntOrNull()
        TYPE_LONG -> entry.value.toLongOrNull()
        TYPE_FLOAT -> entry.value.toFloatOrNull()
        TYPE_DOUBLE -> entry.value.toDoubleOrNull()
        TYPE_STRING -> entry.value
        TYPE_STRING_SET -> decodeStringSet(entry.value)
        else -> null
    }

    private fun decodeStringSet(value: String): Set<String> =
        if (value.isEmpty()) emptySet() else value.split(SET_SEPARATOR).toSet()

    private fun write(target: MutablePreferences, key: String, value: Any) {
        when (value) {
            is Boolean -> target[booleanPreferencesKey(key)] = value
            is Int -> target[intPreferencesKey(key)] = value
            is Long -> target[longPreferencesKey(key)] = value
            is Float -> target[floatPreferencesKey(key)] = value
            is Double -> target[doublePreferencesKey(key)] = value
            is String -> target[stringPreferencesKey(key)] = value
            is Set<*> -> target[stringSetPreferencesKey(key)] = value.filterIsInstance<String>().toSet()
        }
    }
}
