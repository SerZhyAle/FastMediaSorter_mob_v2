package com.sza.fastmediasorter.wear.domain.usecase

import com.sza.fastmediasorter.domain.streams.marks.MarksFailure
import com.sza.fastmediasorter.domain.streams.marks.MarksSyncException
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksRounds
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksSyncRun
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

    /** Why the last sync of an entry, by its identity, did not do all of its work; an entry that did is absent. */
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
            val error = answer.exceptionOrNull()
            val failure = if (error != null) {
                (error as? MarksSyncException)?.failure ?: MarksFailure.OTHER
            } else {
                answer.getOrNull()?.refusal
            }
            byKey[key]?.identity?.let { identity -> failure?.let { identity to it } }
        }.toMap()
        mutableFailures.value.values.forEach { Timber.i("Watch marks: sync ended with %s", it.name) }
    }
}
