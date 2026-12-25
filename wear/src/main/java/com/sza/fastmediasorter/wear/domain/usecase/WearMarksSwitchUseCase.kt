package com.sza.fastmediasorter.wear.domain.usecase

import com.sza.fastmediasorter.domain.streams.marks.MarksFailure
import com.sza.fastmediasorter.domain.streams.marks.MarksSyncException
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksRecordStore
import com.sza.fastmediasorter.domain.streams.marks.rethrowIfCancellation
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeEntry
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeEntryStore
import com.sza.fastmediasorter.wear.data.exchange.WearStreamMarksCarriers
import com.sza.fastmediasorter.wear.domain.model.WearMarksReport
import kotlinx.coroutines.flow.StateFlow
import timber.log.Timber
import javax.inject.Inject

/** The person's switch of one server entry, and what the screen says under it (rules 24, 25 and 27). */
class WearMarksSwitchUseCase @Inject constructor(
    private val store: WearExchangeEntryStore,
    private val records: StreamMarksRecordStore,
    private val carriers: WearStreamMarksCarriers,
    private val sync: SyncWearStreamMarksUseCase,
) {

    val failures: StateFlow<Map<String, MarksFailure>> get() = sync.failures

    val reports: StateFlow<Map<String, WearMarksReport>> get() = sync.reports

    suspend fun set(identity: String, isOn: Boolean) {
        // Read again: the features of the entry may have been written since the screen drew it.
        val entry = store.all().firstOrNull { it.identity == identity } ?: return
        store.put(entry.copy(marksSync = isOn))
    }

    /** Deletes what this watch published to the account; null when done, else why not. */
    suspend fun delete(entry: WearExchangeEntry): MarksFailure? {
        val error = runCatching {
            val key = carriers.keyOf(entry)
            carriers.carrierOf(entry).withdraw(records.read())
            // Rule 19: a later switch-on joins the account again, so nothing is read as removed.
            val record = records.read()
            records.commit(record.copy(accounts = record.accounts - key))
        }.onFailure { it.rethrowIfCancellation() }.exceptionOrNull() ?: return null
        val failure = (error as? MarksSyncException)?.failure ?: MarksFailure.OTHER
        Timber.i("Watch marks: delete from the account ended with %s", failure.name)
        return failure
    }
}
