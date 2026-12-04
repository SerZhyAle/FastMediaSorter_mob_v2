package com.sza.fastmediasorter.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.sza.fastmediasorter.core.playback.RadioStreamBufferConfig
import com.sza.fastmediasorter.core.theme.ColorThemePrefs
import com.sza.fastmediasorter.data.repository.settings.DeviceExchangeAccountStore
import com.sza.fastmediasorter.data.repository.settings.RawPreferencesStore
import com.sza.fastmediasorter.data.repository.settings.SettingsSnapshotStore
import com.sza.fastmediasorter.domain.model.BackupExchangeAccount
import com.sza.fastmediasorter.domain.model.BackupPreference
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.SettingsSnapshot
import com.sza.fastmediasorter.domain.model.SftpShareId
import com.sza.fastmediasorter.domain.repository.RawSettingsRepository
import com.sza.fastmediasorter.ui.player.helpers.PlayerLayoutModePrefs
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** S3130: reads and writes the same settings DataStore [SettingsRepositoryImpl] owns, entry by entry. */
@Singleton
class RawSettingsRepositoryImpl @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val dataStore: DataStore<Preferences>,
    private val accountStore: DeviceExchangeAccountStore
) : RawSettingsRepository {

    private val snapshotFile = SettingsSnapshotStore { context.noBackupFilesDir }

    override suspend fun exportAll(): List<BackupPreference> =
        RawPreferencesStore.exportForBackup(dataStore.data.first())

    override suspend fun importAll(values: List<BackupPreference>) {
        if (values.isEmpty()) return
        val written = dataStore.edit { preferences ->
            RawPreferencesStore.apply(preferences, values, allowedOnly = true)
        }
        syncMirrors(written)
    }

    override suspend fun countSkipped(values: List<BackupPreference>): Int =
        RawPreferencesStore.apply(dataStore.data.first().toMutablePreferences(), values, allowedOnly = true)

    override suspend fun saveSnapshot(): SettingsSnapshot {
        // The snapshot never leaves the device, so it keeps every setting a restore could change.
        val snapshot = SettingsSnapshot(
            preferences = RawPreferencesStore.export(dataStore.data.first()),
            exchangeAccountIdentities = accountStore.snapshot().map { it.identity }.toSet()
        )
        withContext(Dispatchers.IO) { snapshotFile.write(snapshot.preferences) }
        return snapshot
    }

    override suspend fun restoreSnapshot(snapshot: SettingsSnapshot) {
        replaceAll(snapshot.preferences)
        accountStore.snapshot()
            .filter { it.identity !in snapshot.exchangeAccountIdentities }
            .forEach { accountStore.remove(it.identity) }
    }

    override suspend fun hasSavedSnapshot(): Boolean = withContext(Dispatchers.IO) { snapshotFile.exists() }

    override suspend fun swapWithSavedSnapshot(): Boolean {
        val saved = withContext(Dispatchers.IO) { snapshotFile.read() } ?: return false
        saveSnapshot()
        replaceAll(saved)
        return true
    }

    private suspend fun replaceAll(values: List<BackupPreference>) {
        syncMirrors(dataStore.edit { preferences -> RawPreferencesStore.replaceAll(preferences, values) })
    }

    /**
     * Screens and the player read these three settings synchronously from their own mirrors, which the typed
     * settings write keeps in step; an entry-by-entry write has to do the same.
     */
    private fun syncMirrors(preferences: Preferences) {
        ColorThemePrefs.setMode(context, ColorThemePrefs.normalizeValue(preferences[KEY_COLOR_THEME]))
        PlayerLayoutModePrefs.setCompact(context, preferences[KEY_USE_COMPACT_ELEMENTS] ?: false)
        RadioStreamBufferConfig.syncMirror(context, preferences[KEY_SMART_BUFFERING] ?: false)
    }

    override suspend fun exportExchangeAccounts(): List<BackupExchangeAccount> =
        accountStore.snapshot().map { entry ->
            BackupExchangeAccount(
                host = entry.host,
                port = entry.port,
                login = entry.login,
                pinnedCertificate = entry.pinnedCertificate,
                autoAttach = entry.autoAttach,
                outgoing = entry.outgoing,
                pinnedKey = entry.pinnedKey
            )
        }

    override suspend fun importExchangeAccounts(accounts: List<BackupExchangeAccount>): Int {
        var restored = 0
        accounts.forEach { backup ->
            // `as? String`: Gson leaves a non-null field null for a payload that predates it.
            val host = (backup.host as? String)?.trim().orEmpty()
            val login = backup.login as? String
            if (host.isEmpty() || backup.port <= 0 || !DeviceExchangeAccountEntry.isValidLogin(login)) {
                return@forEach
            }
            val entry = DeviceExchangeAccountEntry(
                host = host,
                port = backup.port,
                login = checkNotNull(login),
                deviceId = SftpShareId.generate(),
                pinnedCertificate = backup.pinnedCertificate,
                autoAttach = backup.autoAttach,
                // Putting an outgoing entry clears the flag from every other one, so a restore must never
                // take the role from an entry the user already chose on this device.
                outgoing = backup.outgoing && accountStore.outgoing() == null,
                pinnedKey = backup.pinnedKey?.takeIf { backup.pinnedCertificate != null }
            )
            if (accountStore.entry(entry.identity) == null) {
                accountStore.put(entry)
                restored++
            }
        }
        return restored
    }

    private companion object {
        val KEY_COLOR_THEME = stringPreferencesKey("color_theme")
        val KEY_USE_COMPACT_ELEMENTS = booleanPreferencesKey("use_compact_elements")
        val KEY_SMART_BUFFERING = booleanPreferencesKey("streams_smart_buffering")
    }
}
