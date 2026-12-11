package com.sza.fastmediasorter.data.wear

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.WatchBatteryReport
import com.sza.fastmediasorter.domain.repository.WatchBatteryReportRepository
import com.sza.fastmediasorter.domain.repository.WearableDataLayerRepository
import com.sza.fastmediasorter.service.WearDataLayerPaths
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

private val Context.watchBatteryDataStore: DataStore<Preferences> by
    preferencesDataStore(
        name = "wear_watch_battery",
        corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
    )

/**
 * S5265: DataStore-backed phone-side store for the paired watch's battery telemetry and
 * on-demand refresh message sender.
 */
@Singleton
class WearWatchBatteryReportRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val wearableDataLayerRepository: WearableDataLayerRepository
) : WatchBatteryReportRepository {

    override val report: Flow<WatchBatteryReport?> = context.watchBatteryDataStore.data
        .map { prefs -> prefs[REPORT_KEY]?.let(WatchBatteryReportCodec::decode) }
        .distinctUntilChanged()

    override suspend fun save(report: WatchBatteryReport) {
        context.watchBatteryDataStore.edit { prefs ->
            prefs[REPORT_KEY] = WatchBatteryReportCodec.encode(report)
        }
    }

    override suspend fun requestWatchBatteryRefresh() {
        runCatching {
            val nodes = wearableDataLayerRepository.getConnectedNodes()
            for (node in nodes) {
                wearableDataLayerRepository.sendMessage(
                    node.id,
                    WearDataLayerPaths.WATCH_BATTERY_REQUEST,
                    ByteArray(0)
                )
            }
        }.onFailure { error ->
            error.rethrowIfCancellation()
            Timber.i(error, "Phone battery: watch refresh request not delivered")
        }
    }

    private companion object {
        val REPORT_KEY = stringPreferencesKey("watch_battery_json")
    }
}
