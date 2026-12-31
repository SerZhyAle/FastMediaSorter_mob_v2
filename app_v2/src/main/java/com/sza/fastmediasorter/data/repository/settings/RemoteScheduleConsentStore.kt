package com.sza.fastmediasorter.data.repository.settings

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleConsentPolicy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.remoteScheduleConsentDataStore by preferencesDataStore(
    name = RemoteScheduleConsentStore.STORE_NAME,
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * Persists [RemoteScheduleConsentPolicy] in its own DataStore file outside `AppSettings` backup/export,
 * so `ALWAYS` on one device never turns on unattended schedule writes after a restore on another device.
 */
@Singleton
class RemoteScheduleConsentStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    val policy: Flow<RemoteScheduleConsentPolicy> = context.remoteScheduleConsentDataStore.data
        .map { prefs -> RemoteScheduleConsentPolicy.fromWire(prefs[KEY_POLICY]) }

    suspend fun snapshot(): RemoteScheduleConsentPolicy = policy.first()

    suspend fun setPolicy(policy: RemoteScheduleConsentPolicy) {
        context.remoteScheduleConsentDataStore.edit { prefs ->
            prefs[KEY_POLICY] = policy.wire
        }
    }

    companion object {
        const val STORE_NAME = "remote_schedule_consent"
        private val KEY_POLICY = stringPreferencesKey("policy")
    }
}
