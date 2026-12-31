package com.sza.fastmediasorter.wear.domain.usecase

import com.sza.fastmediasorter.domain.streams.marks.MarksFailure
import com.sza.fastmediasorter.domain.streams.marks.MarksSyncException
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksRounds
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksSyncRun
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeEntry
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeEntryStore
import com.sza.fastmediasorter.wear.data.exchange.WearStreamMarksCarriers
import com.sza.fastmediasorter.wear.domain.model.WearMarksReport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** Syncs the watch's pins and stars with every account entry that is switched on. */
@Singleton
class SyncWearStreamMarksUseCase @Inject constructor(
    private val store: WearExchangeEntryStore,
    private val carriers: WearStreamMarksCarriers,
    run: StreamMarksSyncRun,
) {

    private val rounds = StreamMarksRounds(run)

    private val mutableFailures = MutableStateFlow<Map<String, MarksFailure>>(emptyMap())

    /** Why the last sync of an entry, by its identity, ended without a result; an entry that got one is absent. */
    val failures: StateFlow<Map<String, MarksFailure>> = mutableFailures.asStateFlow()

    private val mutableReports = MutableStateFlow<Map<String, WearMarksReport>>(emptyMap())

    /** What the last sync of an entry did, by its identity; kept while a later one fails. */
    val reports: StateFlow<Map<String, WearMarksReport>> = mutableReports.asStateFlow()

    /** Without an entry that is on, nothing is collected and no stream is opened. */
    suspend operator fun invoke() {
        val entries = store.all().filter { it.syncsMarks }
        if (entries.isEmpty()) return
        val byKey = entries.associateBy(carriers::keyOf)
        val answers = rounds.sync(entries.map(carriers::carrierOf))
        val at = System.currentTimeMillis()
        mutableReports.value += answers.mapNotNull { (key, answer) ->
            val identity = byKey[key]?.identity
            val result = answer.getOrNull()
            if (identity != null && result != null) identity to WearMarksReport(at, result) else null
        }
        mutableFailures.value = answers.mapNotNull { (key, answer) ->
            val identity = byKey[key]?.identity
            val error = answer.exceptionOrNull()
            if (identity != null && error != null) {
                identity to ((error as? MarksSyncException)?.failure ?: MarksFailure.OTHER)
            } else {
                null
            }
        }.toMap()
        val refusals = answers.values.mapNotNull { it.getOrNull()?.refusal }
        (mutableFailures.value.values + refusals).forEach { Timber.i("Watch marks: sync ended with %s", it.name) }
    }

    /** Deletes what this watch published to the account of [entry], after the sync that may be running (rule 25). */
    suspend fun withdraw(entry: WearExchangeEntry) = rounds.withdraw(carriers.carrierOf(entry))
}
