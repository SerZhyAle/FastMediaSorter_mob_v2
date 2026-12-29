package com.sza.fastmediasorter.data.remote.exchange

import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeStreamHealth
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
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
 * When the producer tunnel owns [entry]'s control stream (7.3), this watcher reads the tunnel's held directory
 * instead of opening a second TLS stream that would displace it. For any other entry, the stream is reserved and
 * lent to [ExchangeReceiverControlStreams] while it lives (item BM), so casts keep arriving on it and that
 * entry's receive-only stream does not race it on the server.
 */
@Singleton
class DeviceExchangeDirectoryWatcher internal constructor(
    private val client: DeviceExchangeAccountClient,
    private val receivers: ExchangeReceiverControlStreams,
    private val ioDispatcher: CoroutineDispatcher,
    private val tunnelProvider: () -> SftpServerTunnelManager? = { null },
) {

    @Inject
    constructor(
        client: DeviceExchangeAccountClient,
        receivers: ExchangeReceiverControlStreams,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        tunnel: dagger.Lazy<SftpServerTunnelManager>,
    ) : this(
        client = client,
        receivers = receivers,
        ioDispatcher = ioDispatcher,
        tunnelProvider = tunnel::get,
    )

    /**
     * Emits the whole directory on every change. Ends when the server closes the stream.
     *
     * @throws DeviceExchangeRefusedException when the server refused the token or a request.
     * @throws IOException when the server cannot be reached or the stream breaks.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun watch(entry: DeviceExchangeAccountEntry): Flow<DeviceExchangeDirectory> {
        val tunnel = tunnelProvider() ?: return openWatcherStream(entry)
        return combine(tunnel.ownedIdentity, tunnel.liveDirectory) { owned, dir ->
            owned == entry.identity ||
                dir?.identity == entry.identity ||
                tunnel.ownsControl(entry.identity, entry.deviceId)
        }
            .distinctUntilChanged()
            .flatMapLatest { ownedByTunnel ->
                if (ownedByTunnel) watchFromTunnel(tunnel, entry) else openWatcherStream(entry)
            }
            .flowOn(ioDispatcher)
    }

    private fun watchFromTunnel(
        tunnel: SftpServerTunnelManager,
        entry: DeviceExchangeAccountEntry,
    ): Flow<DeviceExchangeDirectory> = flow {
        var lastEmitted: DeviceExchangeDirectory? = null
        var fetchedForNonSealing = false
        combine(tunnel.liveDirectory, tunnel.streamHealth) { dir, health -> dir to health }
            .collect { (dir, health) ->
                val tunnelDir = dir?.takeIf { it.identity == entry.identity }?.directory
                when {
                    tunnelDir != null -> {
                        fetchedForNonSealing = false
                        if (tunnelDir != lastEmitted) {
                            lastEmitted = tunnelDir
                            emit(tunnelDir)
                        }
                    }
                    health?.first == entry.identity -> {
                        when (val state = health.second) {
                            is ExchangeStreamHealth.Refused -> {
                                if (state.reason == ExchangeMessage.REASON_NOT_ENROLLED) {
                                    throw DeviceExchangeNotEnrolledException()
                                }
                                throw DeviceExchangeRefusedException(state.reason)
                            }
                            ExchangeStreamHealth.CertificateChanged,
                            is ExchangeStreamHealth.Unreachable,
                            -> throw IOException("exchange tunnel control stream unavailable")
                            ExchangeStreamHealth.Connected -> if (!fetchedForNonSealing) {
                                val lookup = tunnel.lookupControl(entry.identity)
                                if (lookup is LiveControlLookup.Live) {
                                    fetchedForNonSealing = true
                                    val answer = lookup.stream.request(LIST, DIRECTORY_ANSWERS)
                                    val fetched = when (answer.type) {
                                        DeviceExchangeEnvelope.TYPE_DIRECTORY -> DeviceExchangeDirectory.from(answer)
                                        DeviceExchangeEnvelope.TYPE_REFUSED -> throw DeviceExchangeRefusedException(
                                            answer.string(DeviceExchangeEnvelope.KEY_REASON)
                                                ?: DeviceExchangeAccountClient.REASON_UNKNOWN
                                        )
                                        else -> throw DeviceExchangeWireException(
                                            "list was not answered with directory"
                                        )
                                    }
                                    lastEmitted = fetched
                                    emit(fetched)
                                }
                            }
                            ExchangeStreamHealth.SessionReplaced -> Unit
                        }
                    }
                }
            }
    }

    private fun openWatcherStream(entry: DeviceExchangeAccountEntry): Flow<DeviceExchangeDirectory> = channelFlow {
        receivers.reserveLend(entry.identity)
        var lent = false
        val session = try {
            client.openAuthenticated(entry, KEEPALIVE_SECONDS).also { opened ->
                receivers.lend(entry, opened)
                lent = true
            }
        } finally {
            if (!lent) receivers.cancelLend(entry.identity)
        }
        val intervalMs = (session.welcome.keepaliveSeconds ?: KEEPALIVE_SECONDS).toLong() * MILLIS_PER_SECOND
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
                DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_ARRIVED,
                DeviceExchangeEnvelope.TYPE_CIRCLE_JOIN_REQUEST,
                DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_START,
                DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_ACCEPT,
                DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_REVEAL,
                DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_ABORT,
                -> receivers.deliver(entry, envelope)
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
        private val DIRECTORY_ANSWERS =
            setOf(DeviceExchangeEnvelope.TYPE_DIRECTORY, DeviceExchangeEnvelope.TYPE_REFUSED)
    }
}
