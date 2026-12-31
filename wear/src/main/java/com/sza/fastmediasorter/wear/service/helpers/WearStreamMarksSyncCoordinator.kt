package com.sza.fastmediasorter.wear.service.helpers

import com.sza.fastmediasorter.domain.streams.marks.ExchangeMarksWire
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksRecordStore
import com.sza.fastmediasorter.domain.streams.marks.rethrowIfCancellation
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeControlStreams
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeEntryStore
import com.sza.fastmediasorter.wear.data.exchange.WearStreamMarksCarriers
import com.sza.fastmediasorter.wear.data.repository.WearStreamMarksUserChanges
import com.sza.fastmediasorter.wear.data.wear.WearMarksWayPublisher
import com.sza.fastmediasorter.wear.domain.usecase.SyncWearStreamMarksUseCase
import com.sza.fastmediasorter.wear.domain.usecase.WearStreamMarksWayUseCase
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The moments the watch syncs its marks (STREAM-MARKS-SYNC rule 25): the stream list opens, a pin or a star was
 * changed by hand, a control stream was welcomed, `marks_changed` above the revision already read, and an entry
 * was switched on. It also tells the phone which way is in use, so that the phone asks and answers accordingly.
 */
@Singleton
class WearStreamMarksSyncCoordinator @Inject constructor(
    private val streams: WearExchangeControlStreams,
    private val store: WearExchangeEntryStore,
    private val carriers: WearStreamMarksCarriers,
    private val records: StreamMarksRecordStore,
    private val sync: SyncWearStreamMarksUseCase,
    private val way: WearStreamMarksWayUseCase,
    private val publisher: WearMarksWayPublisher,
) {

    // Replayed so that a list opened before [follow] started is not lost; one pending request is enough.
    private val requests = MutableSharedFlow<Unit>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    fun request() {
        requests.tryEmit(Unit)
    }

    @OptIn(FlowPreview::class)
    suspend fun follow(): Unit = coroutineScope {
        launch {
            // Rule 25: a switch that goes off stops the sync that runs with it; the entries still on start over.
            way.onEntries().collectLatest { identities ->
                publisher.publish(identities.isNotEmpty())
                if (identities.isNotEmpty()) {
                    request()
                    requests.collect { syncQuietly() }
                }
            }
        }
        launch { WearStreamMarksUserChanges.changes.debounce(CHANGE_PAUSE_MS).collect { request() } }
        launch {
            var welcomed = emptySet<Long>()
            streams.live.map { live -> live.values.mapTo(HashSet()) { it.generation } }.collect { generations ->
                if (generations.any { it !in welcomed }) request()
                welcomed = generations
            }
        }
        launch {
            streams.events.filter { it.envelope.type == ExchangeMarksWire.TYPE_MARKS_CHANGED }.collect { event ->
                val revision = ExchangeMarksWire.changedOf(event.envelope.members)
                val entry = store.all().firstOrNull { it.identity == event.identity && it.marksSync }
                if (entry != null && revision != null) {
                    val read = records.read().accounts[carriers.keyOf(entry)]?.revision ?: 0L
                    if (revision > read) request()
                }
            }
        }
    }

    private suspend fun syncQuietly() {
        runCatching { sync() }
            .onFailure { it.rethrowIfCancellation() }
            // The class only: a message may name a server (rule 29).
            .onFailure { Timber.w("Watch marks: sync failed (%s)", it.javaClass.simpleName) }
    }

    private companion object {
        const val CHANGE_PAUSE_MS = 2_000L
    }
}
