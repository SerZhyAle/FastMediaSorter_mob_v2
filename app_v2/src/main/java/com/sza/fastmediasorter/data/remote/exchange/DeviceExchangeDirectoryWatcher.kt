package com.sza.fastmediasorter.data.remote.exchange

import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeStreamHealth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The live directory of one account entry (contract DEVICE-EXCHANGE 7.4): `list`, then `subscribe`, then every
 * `changed` push applied by revision, with `list` sent again on a gap.
 *
 * When the producer tunnel or receiver control stream owns [entry]'s control stream (7.3, 1.53 item JS), this
 * watcher observes that owner's directory instead of opening a second TLS stream that would displace it. When
 * neither owns it, concurrent standalone watchers share one stream per entry identity.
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

    private val standaloneExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Timber.e(throwable, "DeviceExchangeDirectoryWatcher: unexpected standalone watcher failure")
    }
    private val standaloneScope = CoroutineScope(SupervisorJob() + ioDispatcher + standaloneExceptionHandler)
    private val standaloneStreams = mutableMapOf<String, SharedStandaloneStream>()

    private enum class WatchOwner { TUNNEL, RECEIVER, STANDALONE }

    private sealed interface StandaloneEvent {
        data class Directory(val directory: DeviceExchangeDirectory) : StandaloneEvent
        data class Failed(val error: Throwable) : StandaloneEvent
        data object Completed : StandaloneEvent
    }

    private class SharedStandaloneStream(
        private val mutableEvents: MutableSharedFlow<StandaloneEvent> = MutableSharedFlow(
            replay = 1,
            extraBufferCapacity = STANDALONE_EVENT_BUFFER,
        ),
        var subscribers: Int = 0,
        var terminated: Boolean = false,
        var job: Job? = null,
    ) {
        val events: SharedFlow<StandaloneEvent> get() = mutableEvents

        suspend fun emit(event: StandaloneEvent) = mutableEvents.emit(event)
    }

    internal fun activeStandaloneStreamCount(): Int = synchronized(standaloneStreams) { standaloneStreams.size }

    /**
     * Emits the whole directory on every change. Ends when the server closes the stream.
     *
     * @throws DeviceExchangeNotEnrolledException when [entry] has no stored device token.
     * @throws DeviceExchangeRefusedException when the server refused the token or a request.
     * @throws IOException when the server cannot be reached or the stream breaks.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun watch(entry: DeviceExchangeAccountEntry): Flow<DeviceExchangeDirectory> = flow {
        if (!client.hasToken(entry)) {
            Timber.i("DeviceExchangeDirectoryWatcher: skipping watch for entry without device token")
            throw DeviceExchangeNotEnrolledException()
        }
        emitAll(watchAuthorized(entry))
    }.flowOn(ioDispatcher)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun watchAuthorized(entry: DeviceExchangeAccountEntry): Flow<DeviceExchangeDirectory> {
        val tunnel = tunnelProvider() ?: return watchStandaloneOrReceiver(entry)
        return combine(tunnel.ownedIdentity, tunnel.liveDirectory, receivers.ownedIdentities) { owned, dir, rxOwned ->
            when {
                owned == entry.identity ||
                    dir?.identity == entry.identity ||
                    tunnel.ownsControl(entry.identity, entry.deviceId) -> WatchOwner.TUNNEL
                entry.identity in rxOwned || receivers.ownsControl(entry.identity, entry.deviceId) ->
                    WatchOwner.RECEIVER
                else -> WatchOwner.STANDALONE
            }
        }
            .distinctUntilChanged()
            .flatMapLatest { owner ->
                when (owner) {
                    WatchOwner.TUNNEL -> watchFromTunnel(tunnel, entry)
                    WatchOwner.RECEIVER -> watchFromReceiver(entry)
                    WatchOwner.STANDALONE -> sharedStandaloneWatch(entry)
                }
            }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun watchStandaloneOrReceiver(entry: DeviceExchangeAccountEntry): Flow<DeviceExchangeDirectory> =
        receivers.ownedIdentities
            .map { rxOwned ->
                if (entry.identity in rxOwned || receivers.ownsControl(entry.identity, entry.deviceId)) {
                    WatchOwner.RECEIVER
                } else {
                    WatchOwner.STANDALONE
                }
            }
            .distinctUntilChanged()
            .flatMapLatest { owner ->
                if (owner == WatchOwner.RECEIVER) watchFromReceiver(entry) else sharedStandaloneWatch(entry)
            }

    private fun watchFromReceiver(entry: DeviceExchangeAccountEntry): Flow<DeviceExchangeDirectory> = flow {
        receivers.registerDirectoryObserver(entry)
        try {
            var lastEmitted: DeviceExchangeDirectory? = null
            combine(receivers.liveDirectories, receivers.streamHealth) { dirs, healthMap ->
                dirs[entry.identity] to healthMap[entry.identity]
            }.collect { (dir, health) ->
                when {
                    dir != null && dir != lastEmitted -> {
                        lastEmitted = dir
                        emit(dir)
                    }
                    dir == null && health != null -> throwOnReceiverError(health)
                }
            }
        } finally {
            receivers.unregisterDirectoryObserver(entry.identity)
        }
    }

    private fun throwOnReceiverError(state: ExchangeStreamHealth) {
        val failure: IOException? = when (state) {
            is ExchangeStreamHealth.Refused -> if (state.reason == ExchangeMessage.REASON_NOT_ENROLLED) {
                DeviceExchangeNotEnrolledException()
            } else {
                DeviceExchangeRefusedException(state.reason)
            }
            ExchangeStreamHealth.CertificateChanged,
            is ExchangeStreamHealth.Unreachable,
            -> IOException("exchange receiver control stream unavailable")
            ExchangeStreamHealth.Connected, ExchangeStreamHealth.SessionReplaced -> null
        }
        if (failure != null) throw failure
    }

    private fun sharedStandaloneWatch(entry: DeviceExchangeAccountEntry): Flow<DeviceExchangeDirectory> = flow {
        val stream = acquireStandaloneStream(entry)
        try {
            stream.events
                .transformWhile { event ->
                    when (event) {
                        is StandaloneEvent.Directory -> {
                            emit(event.directory)
                            true
                        }
                        is StandaloneEvent.Failed -> throw event.error
                        StandaloneEvent.Completed -> false
                    }
                }
                .collect { emit(it) }
        } finally {
            releaseStandaloneStream(entry.identity, stream)
        }
    }

    private fun acquireStandaloneStream(entry: DeviceExchangeAccountEntry): SharedStandaloneStream =
        synchronized(standaloneStreams) {
            val existing = standaloneStreams[entry.identity]
            if (existing != null && !existing.terminated) {
                existing.subscribers++
                existing
            } else {
                val created = SharedStandaloneStream(subscribers = 1)
                standaloneStreams[entry.identity] = created
                created.job = standaloneScope.launch { runStandaloneStream(entry, created) }
                created
            }
        }

    private fun releaseStandaloneStream(identity: String, stream: SharedStandaloneStream) {
        val jobToCancel = synchronized(standaloneStreams) {
            stream.subscribers--
            if (stream.subscribers <= 0) {
                stream.terminated = true
                standaloneStreams.remove(identity, stream)
                stream.job
            } else {
                null
            }
        }
        jobToCancel?.cancel()
    }

    private suspend fun runStandaloneStream(
        entry: DeviceExchangeAccountEntry,
        stream: SharedStandaloneStream,
    ) {
        var terminal: StandaloneEvent? = null
        try {
            openWatcherStream(entry).collect { directory ->
                stream.emit(StandaloneEvent.Directory(directory))
            }
            terminal = StandaloneEvent.Completed
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            terminal = handleStandaloneFailure(e)
        } catch (e: GeneralSecurityException) {
            terminal = handleStandaloneFailure(e)
        } catch (e: IllegalStateException) {
            terminal = handleStandaloneFailure(e)
        } finally {
            synchronized(standaloneStreams) {
                stream.terminated = true
                standaloneStreams.remove(entry.identity, stream)
            }
        }
        if (terminal != null) {
            stream.emit(terminal)
        }
    }

    private suspend fun handleStandaloneFailure(error: Throwable): StandaloneEvent {
        if (!currentCoroutineContext().isActive) {
            throw CancellationException("watcher cancelled", error)
        }
        return StandaloneEvent.Failed(error)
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
        val closing = AtomicBoolean(false)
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
        val keepalive = launch { keepalive(session, intervalMs, closing, channel) }
        launch {
            try {
                read(entry, session, channel, closing)
                keepalive.cancel()
                channel.close()
            } catch (e: IOException) {
                keepalive.cancel()
                if (closing.get() || !currentCoroutineContext().isActive) {
                    Timber.d("DeviceExchangeDirectoryWatcher: read ended after cancellation")
                    channel.close()
                } else {
                    channel.close(e)
                }
            }
        }
        // A blocked socket read ignores cancellation; closing the stream is what releases it.
        awaitClose {
            closing.set(true)
            receivers.giveBack(entry, session)
            session.close()
        }
    }.flowOn(ioDispatcher)

    // The server answers every keepalive (7.3); [read] drops the answers.
    private suspend fun keepalive(
        session: DeviceExchangeSession,
        intervalMs: Long,
        closing: AtomicBoolean,
        out: SendChannel<DeviceExchangeDirectory>,
    ) {
        try {
            while (currentCoroutineContext().isActive) {
                delay(intervalMs)
                session.send(KEEPALIVE)
            }
        } catch (e: IOException) {
            if (closing.get() || !currentCoroutineContext().isActive) {
                Timber.d("DeviceExchangeDirectoryWatcher: keepalive ended after cancellation")
            } else {
                out.close(e)
            }
        }
    }

    private suspend fun read(
        entry: DeviceExchangeAccountEntry,
        session: DeviceExchangeSession,
        out: SendChannel<DeviceExchangeDirectory>,
        closing: AtomicBoolean,
    ) {
        try {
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
                            envelope.string(DeviceExchangeEnvelope.KEY_REASON)
                                ?: DeviceExchangeAccountClient.REASON_UNKNOWN
                        )
                    }
                    else -> if (!receivers.onLentEnvelope(entry, envelope)) {
                        receivers.deliver(entry, envelope)
                    }
                }
                envelope = session.receive()
            }
            Timber.i("DeviceExchangeDirectoryWatcher: the server closed the directory stream")
        } catch (e: IOException) {
            if (closing.get() || !currentCoroutineContext().isActive) {
                Timber.d("DeviceExchangeDirectoryWatcher: read ended after cancellation")
            } else {
                throw e
            }
        }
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
        private const val STANDALONE_EVENT_BUFFER = 16
        private const val MILLIS_PER_SECOND = 1_000L
        private const val OUTCOME_BEFORE_FIRST_ANSWER = "before-first-answer"
        private val LIST = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_LIST)
        private val SUBSCRIBE = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_SUBSCRIBE)
        private val KEEPALIVE = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_KEEPALIVE)
        private val DIRECTORY_ANSWERS =
            setOf(DeviceExchangeEnvelope.TYPE_DIRECTORY, DeviceExchangeEnvelope.TYPE_REFUSED)
    }
}
