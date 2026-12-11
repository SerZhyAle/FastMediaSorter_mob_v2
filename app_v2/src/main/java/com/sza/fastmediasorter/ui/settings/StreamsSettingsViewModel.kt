package com.sza.fastmediasorter.ui.settings

import android.database.sqlite.SQLiteException
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.domain.usecase.streams.ClearStreamsDatabaseUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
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
) : ViewModel() {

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
