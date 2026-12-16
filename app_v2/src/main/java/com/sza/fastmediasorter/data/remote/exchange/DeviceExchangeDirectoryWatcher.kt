package com.sza.fastmediasorter.data.remote.exchange

import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The live directory of one account entry (contract DEVICE-EXCHANGE 7.4): `list`, then `subscribe`, then every
 * `changed` push applied by revision, with `list` sent again on a gap.
 *
 * The stream it opens is the device's control stream (7.2), so for the outgoing entry it replaces the producer's
 * for as long as it lives, exactly as a one-shot `list` does; the producer's reconnect takes it back and this
 * flow then ends with the last directory it emitted. It is collected only while a directory surface is open.
 * For any other entry the stream is lent to [ExchangeReceiverControlStreams] while it lives (item BM), so casts
 * keep arriving on it and that entry's receive-only stream does not take the presence back.
 */
@Singleton
class DeviceExchangeDirectoryWatcher @Inject constructor(
    private val client: DeviceExchangeAccountClient,
    private val receivers: ExchangeReceiverControlStreams,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    /**
     * Emits the whole directory on every change. Ends when the server closes the stream.
     *
     * @throws DeviceExchangeRefusedException when the server refused the token or a request.
     * @throws IOException when the server cannot be reached or the stream breaks.
     */
    fun watch(entry: DeviceExchangeAccountEntry): Flow<DeviceExchangeDirectory> = channelFlow {
        val session = client.openAuthenticated(entry, KEEPALIVE_SECONDS)
        val intervalMs = (session.welcome.keepaliveSeconds ?: KEEPALIVE_SECONDS).toLong() * MILLIS_PER_SECOND
        receivers.lend(entry, session)
        val keepalive = launch { keepalive(session, intervalMs) }
        launch {
            read(entry, session, channel)
            keepalive.cancel()
            channel.close()
        }
        // A blocked socket read ignores cancellation; closing the stream is what releases it.
        awaitClose {
            receivers.giveBack(entry, session)
            session.close()
        }
    }.flowOn(ioDispatcher)

    // The server answers every keepalive (7.3); [read] drops the answers.
    private suspend fun keepalive(session: DeviceExchangeSession, intervalMs: Long) {
        while (true) {
            delay(intervalMs)
            session.send(KEEPALIVE)
        }
    }

    private suspend fun read(
        entry: DeviceExchangeAccountEntry,
        session: DeviceExchangeSession,
        out: SendChannel<DeviceExchangeDirectory>,
    ) {
        session.send(LIST)
        session.send(SUBSCRIBE)
        var state: DeviceExchangeDirectoryState? = null
        var envelope = session.receive()
        while (envelope != null) {
            when (envelope.type) {
                DeviceExchangeEnvelope.TYPE_DIRECTORY -> {
                    val fresh = DeviceExchangeDirectoryState.of(DeviceExchangeDirectory.from(envelope))
                    ExchangeBroadcastDiagnostics.logDirectory(fresh.directory)
                    state = fresh
                    out.send(fresh.directory)
                    receivers.onLentEnvelope(entry, envelope)
                }
                DeviceExchangeEnvelope.TYPE_CHANGED -> state = onChanged(session, state, envelope, out)
                DeviceExchangeEnvelope.TYPE_REFUSED -> if (!receivers.onLentEnvelope(entry, envelope)) {
                    throw DeviceExchangeRefusedException(
                        envelope.string(DeviceExchangeEnvelope.KEY_REASON) ?: DeviceExchangeAccountClient.REASON_UNKNOWN
                    )
                }
                else -> if (!receivers.onLentEnvelope(entry, envelope)) {
                    receivers.deliver(entry, envelope)
                }
            }
            envelope = session.receive()
        }
        Timber.i("DeviceExchangeDirectoryWatcher: the server closed the directory stream")
    }

    private suspend fun onChanged(
        session: DeviceExchangeSession,
        held: DeviceExchangeDirectoryState?,
        envelope: DeviceExchangeEnvelope,
        out: SendChannel<DeviceExchangeDirectory>,
    ): DeviceExchangeDirectoryState? {
        val changed = DeviceExchangeChanged.from(envelope)
        // A push that arrives before the first answer is covered by that answer.
        if (held == null) {
            ExchangeBroadcastDiagnostics.logChanged(changed, null, OUTCOME_BEFORE_FIRST_ANSWER)
            return null
        }
        val outcome = held.apply(changed)
        ExchangeBroadcastDiagnostics.logChanged(changed, held.revision, ExchangeBroadcastDiagnostics.label(outcome))
        return when (outcome) {
            is DeviceExchangeDirectoryState.Outcome.Applied -> outcome.state.also { out.send(it.directory) }
            DeviceExchangeDirectoryState.Outcome.Gap -> {
                session.send(LIST)
                held
            }
            DeviceExchangeDirectoryState.Outcome.Stale -> held
        }
    }

    companion object {
        const val KEEPALIVE_SECONDS = 30
        private const val MILLIS_PER_SECOND = 1_000L
        private const val OUTCOME_BEFORE_FIRST_ANSWER = "before-first-answer"
        private val LIST = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_LIST)
        private val SUBSCRIBE = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_SUBSCRIBE)
        private val KEEPALIVE = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_KEEPALIVE)
    }
}
