package com.sza.fastmediasorter.domain.exchange

import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReceiverControlStreams
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.data.repository.ExchangeE2eRepository
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeStreamHealth
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

private class IncomingScheduleRequest(
    val origin: DeviceExchangeAccountEntry?,
    val envelope: DeviceExchangeEnvelope,
)

/**
 * Responder half of `DEVICE-EXCHANGE` 1.15 (`schedule-v1`) on the wire. Collects incoming
 * `schedule-request` envelopes from both the outgoing tunnel and receive-only control streams,
 * queues them serially so a 60-second consent prompt never blocks shared event flows, supplies a
 * disconnect signal to clear prompts on network/stream loss, and replies on the originating stream.
 */
@Singleton
class RemoteScheduleCoordinator @Inject constructor(
    private val tunnel: SftpServerTunnelManager,
    private val receivers: ExchangeReceiverControlStreams,
    private val e2e: ExchangeE2eRepository,
    private val answers: RemoteScheduleAnswerManager,
    private val networkStateMonitor: NetworkStateMonitor,
    @ApplicationScope private val scope: CoroutineScope,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    private val started = AtomicBoolean(false)
    private val queue = Channel<IncomingScheduleRequest>(QUEUE_CAPACITY)

    /** Idempotent: a second call adds no second collector. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch(ioDispatcher) {
            tunnel.controlEvents.collect { envelope -> enqueue(null, envelope) }
        }
        scope.launch(ioDispatcher) {
            receivers.events.collect { event -> enqueue(event.entry, event.envelope) }
        }
        scope.launch(ioDispatcher) {
            for (incoming in queue) serve(incoming)
        }
    }

    private fun enqueue(origin: DeviceExchangeAccountEntry?, envelope: DeviceExchangeEnvelope) {
        if (envelope.type != DeviceExchangeEnvelope.TYPE_SCHEDULE_REQUEST) return
        if (queue.trySend(IncomingScheduleRequest(origin, envelope)).isFailure) {
            Timber.w("RemoteScheduleCoordinator: request queue full, a schedule-request was dropped")
        }
    }

    private suspend fun serve(incoming: IncomingScheduleRequest) {
        val entry = incoming.origin ?: tunnel.liveEntry
        if (entry == null || !entry.mayProduce) {
            Timber.i("RemoteScheduleCoordinator: schedule-request with no member entry to open it")
            return
        }
        val disconnectSignal = buildDisconnectSignal(incoming.origin, entry.identity)
        val reply = answers.answer(
            entry = entry,
            envelope = incoming.envelope,
            sealing = { e2e.trustedSealing(entry) },
            disconnectSignal = disconnectSignal,
        ) ?: return
        val carries = incoming.origin?.let { receivers.carriesSchedule(it.identity) } ?: tunnel.liveCarriesSchedule
        val sent = carries && if (incoming.origin != null) {
            receivers.send(incoming.origin.identity, reply)
        } else {
            tunnel.sendControl(reply)
        }
        if (!sent) Timber.i("RemoteScheduleCoordinator: schedule-result not sent, no schedule stream")
    }

    private fun buildDisconnectSignal(origin: DeviceExchangeAccountEntry?, identity: String): Flow<Unit> {
        val offline = networkStateMonitor.internetAvailable.filter { !it }.map { }
        val streamLost = if (origin != null) {
            receivers.streamHealth
                .drop(1)
                .map { it[origin.identity] }
                .filter { it !is ExchangeStreamHealth.Connected }
                .map { }
        } else {
            tunnel.streamHealth
                .drop(1)
                .filter { pair ->
                    pair == null || (pair.first == identity && pair.second !is ExchangeStreamHealth.Connected)
                }
                .map { }
        }
        return merge(offline, streamLost)
    }

    private companion object {
        const val QUEUE_CAPACITY = 64
    }
}
