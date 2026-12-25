package com.sza.fastmediasorter.wear.domain.usecase

import com.sza.fastmediasorter.wear.data.exchange.WearExchangeEntryStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/**
 * Which way the watch's marks travel (STREAM-MARKS-SYNC rule 28): through its own server entry while any entry
 * is switched on, through the phone otherwise. Never both.
 */
class WearStreamMarksWayUseCase @Inject constructor(private val store: WearExchangeEntryStore) {

    suspend fun isOwnEntryOn(): Boolean = store.all().any { it.syncsMarks }

    /** The identities of the entries that are on, and again on every change of that set. */
    fun onEntries(): Flow<Set<String>> = store.entries
        .map { entries -> entries.filter { it.syncsMarks }.map { it.identity }.toSet() }
        .distinctUntilChanged()
}
