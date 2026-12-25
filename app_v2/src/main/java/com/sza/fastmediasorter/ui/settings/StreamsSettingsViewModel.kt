package com.sza.fastmediasorter.ui.settings

import android.app.Activity
import android.database.sqlite.SQLiteException
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.domain.streams.StreamMarksAccountSyncState
import com.sza.fastmediasorter.domain.streams.StreamMarksRow
import com.sza.fastmediasorter.domain.streams.marks.MarksFailure
import com.sza.fastmediasorter.domain.streams.marks.MarksSyncException
import com.sza.fastmediasorter.domain.usecase.streams.ClearStreamsDatabaseUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ManageStreamMarksAccountsUseCase
import com.sza.fastmediasorter.domain.usecase.transfer.SynchronizeFavoritesAndPinnedStreamsUseCase
import dagger.Lazy
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject

/**
 * Hosts streams-specific settings maintenance actions so [SettingsViewModel] does not grow its
 * already-large constructor parameter list.
 */
@HiltViewModel
class StreamsSettingsViewModel @Inject constructor(
    private val clearStreamsDatabaseUseCase: ClearStreamsDatabaseUseCase,
    private val marks: Lazy<ManageStreamMarksAccountsUseCase>,
    private val driveSync: Lazy<SynchronizeFavoritesAndPinnedStreamsUseCase>,
) : ViewModel() {

    // The account store does not see a Drive sign-in, so a finished one restarts the observation.
    private val accountsRefresh = MutableStateFlow(0)

    @OptIn(ExperimentalCoroutinesApi::class)
    val marksRows: Flow<List<StreamMarksRow>> = accountsRefresh.flatMapLatest {
        marks.get().observeRows().catch { error ->
            if (error !is IOException) throw error
            Timber.w("Stream marks accounts unreadable (%s)", error.javaClass.simpleName)
            emit(emptyList())
        }
    }

    /** Call only after the person agreed to the question of STREAM-MARKS-SYNC rule 24. */
    fun turnMarksOn(row: StreamMarksRow, activity: Activity) {
        viewModelScope.launch {
            if (row.isDrive && !authorizeDrive(activity)) return@launch
            saveMarksChoice { marks.get().turnOn(row.key) }
        }
    }

    fun turnMarksOff(accountKey: String) {
        viewModelScope.launch { saveMarksChoice { marks.get().turnOff(accountKey) } }
    }

    private suspend fun saveMarksChoice(write: suspend () -> Unit) {
        try {
            write()
        } catch (e: IOException) {
            Timber.w("Stream marks choice not saved (%s)", e.javaClass.simpleName)
        }
    }

    /** Deletes this device's list from the account; [onFailed] gets the reason when it stays. */
    fun deleteMarksList(accountKey: String, onFailed: (MarksFailure) -> Unit) {
        viewModelScope.launch {
            try {
                if (!marks.get().deleteList(accountKey)) onFailed(MarksFailure.OTHER)
            } catch (e: MarksSyncException) {
                Timber.w("Stream marks list not deleted (%s)", e.failure)
                onFailed(e.failure)
            } catch (e: IOException) {
                Timber.w("Stream marks list not deleted (%s)", e.javaClass.simpleName)
                onFailed(MarksFailure.OFFLINE)
            }
        }
    }

    fun syncMarksNow(rows: List<StreamMarksRow>, activity: Activity) {
        viewModelScope.launch {
            if (rows.any { it.needsDriveAuthorization() } && !authorizeDrive(activity)) return@launch
            marks.get().syncNow()
        }
    }

    // A Drive account whose last answer asks the person to sign in or to allow the app folder again.
    private fun StreamMarksRow.needsDriveAuthorization(): Boolean {
        val failure = (state as? StreamMarksAccountSyncState.Failed)?.failure
        return isDrive && (failure == MarksFailure.SIGN_IN_REQUIRED || failure == MarksFailure.CONSENT_REQUIRED)
    }

    private suspend fun authorizeDrive(activity: Activity): Boolean {
        val granted = driveSync.get().authorizeAppFolder(activity)
        if (granted) accountsRefresh.value++
        return granted
    }

    /**
     * Removes every stream channel, durable user state, quality memory, curated collection, and
     * session catalog stamp. Invoked behind a confirmation dialog in Streams settings.
     */
    fun clearStreamsDatabase(onDone: (Int) -> Unit = {}) {
        viewModelScope.launch {
            try {
                val removed = clearStreamsDatabaseUseCase()
                onDone(removed)
            } catch (e: SQLiteException) {
                Timber.e(e, "Failed to clear streams database")
            } catch (e: IOException) {
                Timber.e(e, "Failed to clear streams session store")
            }
        }
    }
}
