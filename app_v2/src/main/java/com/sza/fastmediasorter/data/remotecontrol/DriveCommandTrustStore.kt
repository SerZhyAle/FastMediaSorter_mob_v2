package com.sza.fastmediasorter.data.remotecontrol

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import kotlinx.coroutines.flow.first
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * How a Drive device record stands for a sealed command (contract DEVICE-EXCHANGE 1.30 item HI, reading
 * item DG as the server's record does): the record's `e2eKey` decides, and the manifest never does.
 */
enum class DriveCommandTrustState {
    /** The record's `e2eKey` is the one this device pinned on first use. */
    TRUSTED,

    /** A later record carried a different key: nothing is sealed to it again until the person removes the device. */
    KEY_CHANGED,

    /** The record carries no `e2eKey`: never a recipient of a command packet. */
    E2E_MISSING
}

/** Trust on first use per `deviceId`, pinned from a Drive device record's `e2eKey` (item HI). */
interface DriveCommandTrustStore {

    /**
     * Judges the `e2eKey` of one record and records what the look teaches: a first sight pins the key, a
     * differing later key marks the device `key-changed` for good.
     */
    suspend fun state(ownDeviceId: String, deviceId: String, kem: String?): DriveCommandTrustState

    /** The pinned keys, for the opening check of a box (item DG): only these keys open a `command` member. */
    suspend fun trusted(ownDeviceId: String): Map<String, String>

    /** The person removed the device: the pin and the `key-changed` mark go with it. */
    suspend fun drop(ownDeviceId: String, deviceId: String)
}

/**
 * The Drive half of item DG's trust on first use, kept the way [ExchangeE2eTrustStore] keeps the
 * server's: public keys in clear, in the app's private settings storage, hashed per own `deviceId`.
 * The keys are public values the Drive record already carries, so nothing secret is stored here.
 */
@Singleton
class DriveCommandTrustStoreImpl @Inject constructor(
    private val dataStore: DataStore<Preferences>,
) : DriveCommandTrustStore {

    override suspend fun state(ownDeviceId: String, deviceId: String, kem: String?): DriveCommandTrustState {
        if (kem == null) return DriveCommandTrustState.E2E_MISSING
        val pinned = trusted(ownDeviceId)
        return when {
            deviceId in changed(ownDeviceId) -> DriveCommandTrustState.KEY_CHANGED
            pinned[deviceId] == null -> {
                write(ownDeviceId) { it + (deviceId to kem) }
                DriveCommandTrustState.TRUSTED
            }
            pinned[deviceId] == kem -> DriveCommandTrustState.TRUSTED
            else -> {
                markChanged(ownDeviceId, deviceId)
                DriveCommandTrustState.KEY_CHANGED
            }
        }
    }

    override suspend fun trusted(ownDeviceId: String): Map<String, String> {
        val prefs = dataStore.data.first()
        val blocked = readIds(prefs[changedKey(ownDeviceId)])
        return read(prefs[key(ownDeviceId)]).filterKeys { it !in blocked }
    }

    override suspend fun drop(ownDeviceId: String, deviceId: String) {
        dataStore.edit { prefs ->
            prefs[key(ownDeviceId)] = text(read(prefs[key(ownDeviceId)]).filterKeys { it != deviceId })
            val ids = readIds(prefs[changedKey(ownDeviceId)]) - deviceId
            prefs[changedKey(ownDeviceId)] = if (ids.isEmpty()) "" else ids.joinToString(SEPARATOR)
        }
    }

    private suspend fun markChanged(ownDeviceId: String, deviceId: String) {
        dataStore.edit { prefs ->
            val ids = readIds(prefs[changedKey(ownDeviceId)]) + deviceId
            prefs[changedKey(ownDeviceId)] = ids.joinToString(SEPARATOR)
        }
    }

    private suspend fun changed(ownDeviceId: String): Set<String> =
        readIds(dataStore.data.first()[changedKey(ownDeviceId)])

    private suspend fun write(ownDeviceId: String, change: (Map<String, String>) -> Map<String, String>) {
        dataStore.edit { prefs -> prefs[key(ownDeviceId)] = text(change(read(prefs[key(ownDeviceId)]))) }
    }

    private fun read(text: String?): Map<String, String> = text?.let { raw ->
        runCatching {
            JsonParser.parseString(raw).asJsonObject.entrySet().associate { (id, kem) -> id to kem.asString }
        }.onFailure { Timber.w(it, "Drive command keys unreadable; every key is first seen again") }
            .getOrNull()
    }.orEmpty()

    private fun readIds(text: String?): Set<String> = text?.split(SEPARATOR)?.filter(String::isNotEmpty)?.toSet()
        ?: emptySet()

    private fun text(keys: Map<String, String>): String {
        val json = JsonObject()
        keys.forEach { (id, kem) -> json.addProperty(id, kem) }
        return json.toString()
    }

    // Hashed so the preference name does not spell out the device id.
    private fun key(ownDeviceId: String): Preferences.Key<String> {
        val name = E2eBytes.hex(E2eBytes.sha256(E2eBytes.utf8(ownDeviceId)).copyOf(KEY_HASH_BYTES))
        return stringPreferencesKey(KEY_PREFIX + name)
    }

    private fun changedKey(ownDeviceId: String): Preferences.Key<String> {
        val name = E2eBytes.hex(E2eBytes.sha256(E2eBytes.utf8(ownDeviceId)).copyOf(KEY_HASH_BYTES))
        return stringPreferencesKey(CHANGED_PREFIX + name)
    }

    private companion object {
        const val KEY_PREFIX = "drive_command_e2e_trusted_"
        const val CHANGED_PREFIX = "drive_command_e2e_changed_"
        const val SEPARATOR = ","
        const val KEY_HASH_BYTES = 8
    }
}
