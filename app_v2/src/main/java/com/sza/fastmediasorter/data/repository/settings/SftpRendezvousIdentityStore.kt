package com.sza.fastmediasorter.data.repository.settings

import android.content.Context
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.sza.fastmediasorter.domain.model.ExchangeDeviceNamePolicy
import com.sza.fastmediasorter.domain.model.SftpShareId
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The ids and stable device name this installation writes into the Drive channel of contract DEVICE-EXCHANGE:
 * one `deviceId` and `deviceName` for the life of the installation, and one `resourceId` for the life of the
 * embedded server's share. Both ids take the share id form (16 CSPRNG bytes, base64url) and survive restarts,
 * so a consumer's attached resource keeps pointing at the same records (section 6.2, section 68 item JA DN-6).
 */
@Singleton
class SftpRendezvousIdentityStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val defaultNameProvider: () -> String,
    private val legacyFallbackProvider: () -> String?,
) {

    @Inject
    constructor(
        dataStore: DataStore<Preferences>,
        @ApplicationContext context: Context,
    ) : this(
        dataStore = dataStore,
        defaultNameProvider = { ExchangeDeviceNamePolicy.defaultPhoneDeviceName(context) },
        legacyFallbackProvider = { ExchangeDeviceNamePolicy.sanitizeUserInput(Build.MODEL) },
    )

    /** The share's [resourceId]; [retiredResourceId] is the id of the share this one replaced, if any. */
    data class ResourceBinding(val resourceId: String, val retiredResourceId: String?)

    suspend fun deviceId(): String {
        dataStore.data.first()[keyDeviceId]?.let { return it }
        dataStore.edit {
            if (it[keyDeviceId] == null) {
                it[keyDeviceId] = SftpShareId.generate()
                if (it[keyDeviceName] == null) {
                    it[keyDeviceName] = defaultNameProvider()
                }
            }
        }
        return requireNotNull(dataStore.data.first()[keyDeviceId])
    }

    /**
     * Stable Drive `deviceName` (DEVICE-EXCHANGE 1.44 section 68 item JA, DN-5 and DN-6):
     * a brand-new Drive identity gets `<host> (FMS)`, while an existing pre-upgrade identity that already
     * holds `keyDeviceId` without a persisted name preserves its legacy `Build.MODEL` name instead of
     * silently renaming an existing `fmsx-device-<deviceId>.json` record.
     */
    suspend fun deviceName(): String {
        dataStore.data.first()[keyDeviceName]?.takeIf(String::isNotBlank)?.let { return it }
        dataStore.edit {
            if (it[keyDeviceName].isNullOrBlank()) {
                val isExistingIdentity = it[keyDeviceId] != null
                if (!isExistingIdentity) {
                    it[keyDeviceId] = SftpShareId.generate()
                }
                it[keyDeviceName] = if (isExistingIdentity) {
                    legacyFallbackProvider() ?: defaultNameProvider()
                } else {
                    defaultNameProvider()
                }
            }
        }
        return requireNotNull(dataStore.data.first()[keyDeviceName])
    }

    /**
     * The resource id of the share served under host key [fingerprint]. A new host key is a new share, so it
     * gets a new id and the old one is handed back for its record to be deleted.
     */
    suspend fun resourceIdFor(fingerprint: String): ResourceBinding {
        var retired: String? = null
        dataStore.edit {
            val current = it[keyResourceId]
            if (current == null || it[keyResourceFingerprint] != fingerprint) {
                retired = current
                it[keyResourceId] = SftpShareId.generate()
                it[keyResourceFingerprint] = fingerprint
            }
        }
        return ResourceBinding(requireNotNull(dataStore.data.first()[keyResourceId]), retired)
    }

    private companion object {
        val keyDeviceId = stringPreferencesKey("sftp_rendezvous_device_id")
        val keyDeviceName = stringPreferencesKey("sftp_rendezvous_device_name")
        val keyResourceId = stringPreferencesKey("sftp_rendezvous_resource_id")
        val keyResourceFingerprint = stringPreferencesKey("sftp_rendezvous_resource_fingerprint")
    }
}
