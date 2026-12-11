package com.sza.fastmediasorter.core.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import timber.log.Timber
import java.io.IOException

/**
 * S5536: the shared settings DataStore as every injected consumer sees it. A failed read (storage error, the
 * file locked or deleted under a running collector) is answered with empty preferences, so the defaults apply
 * and the collector goes on, instead of an `IOException` reaching the uncaught handler of an
 * `@ApplicationScope` collector, which kills the process, or the next Robolectric test on a Windows host.
 *
 * This is the contract [com.sza.fastmediasorter.data.repository.SettingsRepositoryImpl.getSettings] already
 * applies by hand; doing it once here covers the stores that read [data] bare. Anything that is not an
 * `IOException` - a cancellation included - propagates unchanged.
 *
 * Writes are not wrapped: a failed [updateData] must reach the caller that asked for it, who can tell the user.
 */
internal class ReadSafePreferencesDataStore(
    private val delegate: DataStore<Preferences>,
) : DataStore<Preferences> {

    override val data: Flow<Preferences> = delegate.data.catch { failure ->
        if (failure !is IOException) throw failure
        Timber.w(failure, "ReadSafePreferencesDataStore: settings read failed, serving the defaults")
        emit(emptyPreferences())
    }

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
        delegate.updateData(transform)
}
