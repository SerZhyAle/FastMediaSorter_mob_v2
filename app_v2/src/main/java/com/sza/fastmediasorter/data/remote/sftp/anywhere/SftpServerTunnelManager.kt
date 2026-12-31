package com.sza.fastmediasorter.data.remote.sftp.anywhere

import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.data.broadcast.exchange.ExchangeBroadcastGrants
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAccountClient
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeSession
import com.sza.fastmediasorter.data.remote.exchange.ExchangeBroadcastPublication
import com.sza.fastmediasorter.data.remote.exchange.ExchangeLiveControlRouter
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReceiverControlStreams
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReconnectBackoff
import com.sza.fastmediasorter.data.remote.exchange.LiveControlLookup
import com.sza.fastmediasorter.data.remote.sftp.server.OfferedStorageManager
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeLocalFailure
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeStreamHealth
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.domain.model.SftpTunnelState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.Closeable
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/** The directory the welcomed control stream of [identity] holds; [directory] is null until its first answer. */
data class TunnelDirectory(val identity: String, val directory: DeviceExchangeDirectory?)

/**
 * The producer side of contract DEVICE-EXCHANGE sections 7.3-7.5 through the outgoing account entry: keeps the
 * device's one control stream (7.3) while the embedded SFTP share is published or a broadcast is live, and sends
 * both after every `welcome` (amendment H - the server keeps `access`, `shareId` and the broadcast in memory only).
 * Every `open` gets a new authenticated data stream spliced to a loopback port: the SFTP server's for the share,
 * the broadcast's HTTP or RTSP server for a `broadcastId` (7.5). The relay never interprets a byte.
 *
 * One owner for both is what the contract demands: a second control stream from the same device would replace
 * this one, so a broadcast and a published share always travel on the same stream.
 *
 * Nothing runs unless an account entry is the outgoing one: without it the embedded server and the broadcast stay
 * exactly the LAN services they were (contract section 9, rule 7).
 */
@Singleton
@Suppress("LongParameterList")
class SftpServerTunnelManager internal constructor(
    private val client: DeviceExchangeAccountClient,
    private val source: SftpExchangeProducerSource,
    private val appScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val broadcastGrants: ExchangeBroadcastGrants,
    private val internetAvailable: StateFlow<Boolean> = TUNNEL_ALWAYS_ONLINE,
    private val onLoopStart: () -> Unit = {},
    private val networkReconnectSignal: StateFlow<Long> = TUNNEL_NO_SIGNAL,
    private val resealTriggers: Flow<Unit> = emptyFlow(),
    private val onBeforeOpenControl: suspend (String, String) -> Unit = { _, _ -> },
) {

    @Inject
    constructor(
        client: DeviceExchangeAccountClient,
        source: SftpExchangeProducerSource,
        @ApplicationScope appScope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        broadcastGrants: ExchangeBroadcastGrants,
        networkStateMonitor: NetworkStateMonitor,
        circleStore: DeviceExchangeCircleStore,
        offeredStorageManager: OfferedStorageManager,
        receivers: dagger.Lazy<ExchangeReceiverControlStreams>,
        controlRouter: dagger.Lazy<ExchangeLiveControlRouter>,
    ) : this(
        client = client,
        source = source,
        appScope = appScope,
        ioDispatcher = ioDispatcher,
        broadcastGrants = broadcastGrants,
        internetAvailable = networkStateMonitor.internetAvailable,
        onLoopStart = networkStateMonitor::ensureMonitoring,
        networkReconnectSignal = networkStateMonitor.reconnectSignal,
        resealTriggers = merge(
            circleStore.stateChanges.map { Unit },
            offeredStorageManager.changes.drop(1).map { Unit },
        ),
        onBeforeOpenControl = { identity, deviceId ->
            receivers.get().relinquish(identity, deviceId)
            controlRouter.get().yieldOnDemand(identity, deviceId)
        },
    )

    private val mutableState = MutableStateFlow<SftpTunnelState>(SftpTunnelState.Off)

    /** The share's registration; a broadcast-only control stream leaves it [SftpTunnelState.Off]. */
    val state: StateFlow<SftpTunnelState> = mutableState.asStateFlow()

    private val mutableStreamHealth = MutableStateFlow<Pair<String, ExchangeStreamHealth>?>(null)

    /** Live control-stream health for the active outgoing entry, even when no SFTP share is published. */
    val streamHealth: StateFlow<Pair<String, ExchangeStreamHealth>?> = mutableStreamHealth.asStateFlow()

    private val mutableHasActiveProducer = MutableStateFlow(false)

    /** True while an SFTP share or live broadcast keeps the producer control stream needed in the background. */
    val hasActiveProducer: StateFlow<Boolean> = mutableHasActiveProducer.asStateFlow()

    private var job: Job? = null

    @Volatile
    private var share: ShareTarget? = null

    @Volatile
    private var broadcast: ExchangeBroadcastPublication? = null

    /** The device takes casts (7.8), which arrive only on its control stream, so the stream is held for them too. */
    @Volatile
    private var receiving = false

    @Volatile
    private var managedIdentity: String? = null

    @Volatile
    private var managedDeviceId: String? = null

    private val mutableOwnedIdentity = MutableStateFlow<String?>(null)

    /** Identity currently owned by this tunnel (while connecting or connected); null when idle. */
    val ownedIdentity: StateFlow<String?> = mutableOwnedIdentity.asStateFlow()

    @Volatile
    private var pendingOfflineReason: String? = null

    private val mutableControlEvents = MutableSharedFlow<DeviceExchangeEnvelope>(
        extraBufferCapacity = TUNNEL_EVENT_BUFFER,
    )

    private val mutableGranted = MutableStateFlow<Set<String>>(emptySet())

    /** Item BD: the grant ids the server answered `granted` for on the current control stream. */
    val grantedIds: StateFlow<Set<String>> = mutableGranted.asStateFlow()

    /** The control-stream envelopes other owners act on: directory and the cast messages of 7.8. */
    val controlEvents: SharedFlow<DeviceExchangeEnvelope> = mutableControlEvents.asSharedFlow()

    private val mutableLiveDirectory = MutableStateFlow<TunnelDirectory?>(null)

    /**
     * Non-null while a welcomed stream that seals is the control stream. A device surface reads it here, because a
     * second stream of the same entry would replace this one on the server (7.3).
     */
    val liveDirectory: StateFlow<TunnelDirectory?> = mutableLiveDirectory.asStateFlow()

    private val mutableWire = MutableStateFlow<BroadcastWire>(BroadcastWire.None)

    /** Item DU: how the server answered the announced broadcast; never stops the broadcast on this network. */
    val broadcastWire: StateFlow<BroadcastWire> = mutableWire.asStateFlow()

    /** The welcomed control stream, with what was sent on it; a farewell undoes exactly that. */
    private val live = AtomicReference<LiveControl?>(null)

    // Blocking socket reads ignore coroutine cancellation; closing the sockets is what ends them.
    private val openStreams: MutableSet<Closeable> = Collections.synchronizedSet(mutableSetOf())

    private val manualWake = MutableStateFlow(0L)

    private val failureChannels = TunnelFailureChannels(mutableWire, mutableState, mutableStreamHealth)

    private val sessionContext: TunnelSessionContext by lazy {
        TunnelSessionContext(
            deps = TunnelSessionDeps(
                client = client,
                source = source,
                broadcastGrants = broadcastGrants,
                ioDispatcher = ioDispatcher,
                internetAvailable = internetAvailable,
                resealTriggers = resealTriggers,
            ),
            state = TunnelSessionState(
                live = live,
                channels = failureChannels,
                grantedFlow = mutableGranted,
                liveDirectoryFlow = mutableLiveDirectory,
                controlEventsFlow = mutableControlEvents,
            ),
            access = TunnelSessionAccess(
                share = { share },
                broadcast = { broadcast },
                track = { stream -> stream.also(openStreams::add) },
                close = ::close,
            ),
        )
    }

    /**
     * Interrupts any running reconnect backoff and resets it to [INITIAL_BACKOFF_MS], so the control stream
     * reopens immediately when the app returns to the foreground (DEVICE-EXCHANGE item BM).
     */
    fun wakeReconnect() {
        manualWake.update { it + 1L }
    }

    /** Starts (or restarts) publishing a server listening on [localPort] and reachable directly at [hosts]. */
    @Synchronized
    fun start(localPort: Int, hosts: List<String>) {
        share = ShareTarget(localPort, hosts)
        pendingOfflineReason = null
        syncActiveProducerLocked()
        val currentLive = live.get()
        when {
            // Reuse the live control stream when the outgoing entry matches (DEVICE-EXCHANGE 1.53 item JS).
            currentLive != null -> appScope.launch(ioDispatcher) { applyShareOnLiveOrRestart(currentLive) }
            job?.isActive == true -> wakeReconnect()
            else -> job = appScope.launch(ioDispatcher) { run() }
        }
    }

    private suspend fun applyShareOnLiveOrRestart(currentLive: LiveControl) {
        val producer = source.producer()
        val entry = currentLive.entry
        when {
            live.get() !== currentLive -> synchronized(this) {
                if (share != null && live.get() == null && job?.isActive != true) {
                    job = appScope.launch(ioDispatcher) { run() }
                }
            }
            producer != null && entry != null && entry.identity == producer.entry.identity -> {
                if (currentLive.resourceId == null) {
                    mutableState.value = SftpTunnelState.Connecting
                }
                currentLive.directoryLock.withLock {
                    refreshAndResealControl(currentLive, producer.entry, sessionContext)
                }
            }
            producer != null && entry != null -> synchronized(this) {
                if (live.get() === currentLive) {
                    detachLocked(farewell = false)
                    job = appScope.launch(ioDispatcher) { run() }
                }
            }
        }
    }

    private fun setManagedIdentity(identity: String?, deviceId: String? = null) {
        val nextDeviceId = if (identity == null) null else deviceId
        managedIdentity = identity
        managedDeviceId = nextDeviceId
        mutableOwnedIdentity.value = identity
    }

    /** True while this tunnel owns the control stream for [identity] or [deviceId] (connecting or connected). */
    fun ownsControl(identity: String, deviceId: String? = null): Boolean {
        val active = synchronized(this) {
            (share != null || broadcast != null || receiving) && job?.isActive == true
        }
        if (!active) return false
        val current = live.get()?.entry
        return if (current != null) {
            current.identity == identity || (deviceId != null && current.deviceId == deviceId)
        } else {
            managedIdentity == identity || (deviceId != null && managedDeviceId == deviceId)
        }
    }

    /** Returns the live control stream or connecting state for [identity]. */
    fun lookupControl(identity: String): LiveControlLookup = lookupControl(identity, null)

    /** Returns the live control stream or connecting state for [identity] or [deviceId]. */
    fun lookupControl(identity: String, deviceId: String?): LiveControlLookup {
        val control = live.get()
        val liveEntry = control?.entry
        val matchesLive = liveEntry != null &&
            (liveEntry.identity == identity || (deviceId != null && liveEntry.deviceId == deviceId))
        if (control != null && matchesLive) {
            return LiveControlLookup.Live(control.requestGate)
        }
        val active = synchronized(this) {
            (share != null || broadcast != null || receiving) && job?.isActive == true
        }
        val matchesManaged = managedIdentity == identity || (deviceId != null && managedDeviceId == deviceId)
        return if (active && matchesManaged) {
            LiveControlLookup.Connecting
        } else {
            LiveControlLookup.None
        }
    }

    /** The entry of the welcomed control stream; null while none is. */
    val liveEntry: DeviceExchangeAccountEntry?
        get() = live.get()?.entry

    /** Whether the welcomed control stream may carry command frames (1.18 item GC); false while none is. */
    val liveCarriesCommands: Boolean
        get() = live.get()?.serverCommands == true

    /** Whether the welcomed control stream may carry schedule frames (1.15 item FQ); false while none is. */
    val liveCarriesSchedule: Boolean
        get() = live.get()?.serverSchedule == true

    /** Epoch millis when the current control stream finished `welcome`; null while none is welcomed. */
    val liveConnectedSinceMillis: Long?
        get() = live.get()?.connectedSinceMillis

    /**
     * Holds the control stream of the outgoing entry [outgoingIdentity] even with nothing published, so a cast
     * reaches this device; null with nothing published lets the stream go.
     */
    @Synchronized
    fun setReceiving(outgoingIdentity: String?) {
        val on = outgoingIdentity != null
        val idle = share == null && broadcast == null
        // Item BM: the entry that stopped being outgoing gets its own receive-only stream, so a stream left on it
        // here would replace that one on the server in a loop. No farewell: the device stays online there.
        val currentId = live.get()?.entry?.identity ?: managedIdentity
        val moved = on && currentId != null && currentId != outgoingIdentity
        val alreadyActive = receiving == on && !moved && (!on || job?.isActive == true)
        if (alreadyActive) return
        receiving = on
        if (on) {
            setManagedIdentity(outgoingIdentity, if (moved) null else managedDeviceId)
        }
        when {
            moved -> {
                detachLocked(farewell = false)
                job = appScope.launch(ioDispatcher) { run() }
            }
            on && job?.isActive != true -> job = appScope.launch(ioDispatcher) { run() }
            !on && idle -> {
                val reason = pendingOfflineReason
                pendingOfflineReason = null
                detachLocked(farewell = true)?.let { left ->
                    appScope.launch(ioDispatcher) { sendControlFarewell(left, reason, ::close) }
                }
            }
        }
    }

    /** Sends [envelope] on the live control stream; false when none is welcomed or the write failed. Blocking. */
    fun sendControl(envelope: DeviceExchangeEnvelope): Boolean =
        live.get()?.let { sendQuietly(it.session, envelope) } ?: false

    /** Sends every grant again on the live control stream (item BD), so a grant made now reaches the server now. */
    fun resendGrants() {
        val control = live.get() ?: return
        appScope.launch(ioDispatcher) { sendGrantsOnControl(control, true, source, share, broadcast) }
    }

    /**
     * Re-evaluates share publication and re-seals `sealedAccess` and `broadcast-update` on the active control
     * stream (used after circle epoch rotation, membership changes, or P10a offered-list updates).
     */
    fun requestReseal() {
        val control = live.get()
        val entry = control?.entry
        if (control != null && entry != null) {
            appScope.launch(ioDispatcher) {
                control.directoryLock.withLock { refreshAndResealControl(control, entry, sessionContext) }
            }
        } else {
            val target = synchronized(this) { share }
            if (target != null) {
                start(target.localPort, target.hosts)
            }
        }
    }

    /** Withdraws one grant on the live control stream (item BD); false when none is welcomed. Blocking. */
    fun sendUngrant(grantId: String): Boolean = sendControl(ExchangeGrantEnvelopes.ungrant(grantId))

    /**
     * Stops publishing the share; a live broadcast keeps the control stream and only the share leaves it.
     * When [offlineReason] is set (for example a platform time limit), the share stays published on the
     * directory so consumers see why the device went offline in `bye`.
     */
    @Synchronized
    fun stop(offlineReason: String? = null) {
        val hadShare = share != null
        share = null
        syncActiveProducerLocked()
        if (broadcast == null && !receiving) {
            val reason = offlineReason ?: pendingOfflineReason
            pendingOfflineReason = null
            detachLocked(farewell = true)?.let { left ->
                appScope.launch(ioDispatcher) { sendControlFarewell(left, reason, ::close) }
            }
            return
        }
        mutableState.value = SftpTunnelState.Off
        if (offlineReason != null) {
            pendingOfflineReason = offlineReason
        } else if (hadShare) {
            pendingOfflineReason = null
            live.get()?.let { control -> appScope.launch(ioDispatcher) { unpublish(control) } }
        }
    }

    /**
     * Leaves as a producer (contract DEVICE-EXCHANGE item AC): stops publishing, ends the broadcast on the exchange
     * and sends `bye` on the live control stream. True when every message was written; false when nothing was live
     * or a write failed. Nothing is retried, so a false answer means the leave ended on this device only.
     */
    suspend fun withdraw(): Boolean {
        val left = synchronized(this) {
            share = null
            broadcast = null
            pendingOfflineReason = null
            syncActiveProducerLocked()
            mutableWire.value = BroadcastWire.None
            detachLocked(farewell = true)
        } ?: return false
        return withContext(ioDispatcher) { sendControlFarewell(left, null, ::close) }
    }

    /**
     * Unpublishes the share and nothing else (contract DEVICE-EXCHANGE item DT): an announced broadcast or a cast
     * receiver keeps the control stream, so turning a folder off never takes a live broadcast off the server. With
     * neither, the stream goes with a farewell as in [withdraw]. True when the server was told, or the live stream
     * had nothing published; false when nothing was live or a write failed.
     */
    suspend fun unpublishShare(): Boolean {
        var left: Detached? = null
        val control = synchronized(this) {
            share = null
            pendingOfflineReason = null
            syncActiveProducerLocked()
            if (broadcast == null && !receiving) {
                left = detachLocked(farewell = true)
                left?.control
            } else {
                mutableState.value = SftpTunnelState.Off
                live.get()
            }
        } ?: return false
        return withContext(ioDispatcher) { left?.let { sendControlFarewell(it, null, ::close) } ?: unpublish(control) }
    }

    /**
     * Announces [publication] - `broadcast-start` the first time on a stream, `broadcast-update` after (7.4) - and
     * keeps announcing it after every `welcome` until [endBroadcast]. Opens the control stream when none runs.
     */
    @Synchronized
    fun announceBroadcast(publication: ExchangeBroadcastPublication) {
        broadcast = publication
        syncActiveProducerLocked()
        val control = live.get()
        when {
            // Item DT: the outgoing entry changed or was removed, so the old server is left as a producer and the
            // broadcast, with a published share, moves to the entry that is outgoing now.
            control != null && control.entry?.deviceId != publication.record.deviceId -> {
                mutableWire.value = BroadcastWire.None
                detachLocked(farewell = true)?.let { old ->
                    appScope.launch(ioDispatcher) { sendControlFarewell(old, null, ::close) }
                }
                job = appScope.launch(ioDispatcher) { run() }
            }
            control != null -> appScope.launch(ioDispatcher) {
                val sealed = sealedBroadcastPublication(control, publication, source)
                val announced = announceBroadcastOnControl(
                    control = control,
                    origin = publication,
                    publication = sealed,
                    currentBroadcast = { broadcast },
                    mutableWire = mutableWire,
                )
                if (announced) {
                    sendGrantsOnControl(control, false, source, share, broadcast)
                }
            }
            job?.isActive != true -> job = appScope.launch(ioDispatcher) { run() }
        }
    }

    /**
     * Ends the announced broadcast (`broadcast-end`); with no share published the control stream goes as well.
     * A deliberate end (item DX) passes [waitMs]: `broadcast-end` is then written before this returns, so the
     * caller closes its streams after it, and the write never holds the caller past [waitMs]. With no live control
     * stream nothing is waited for. True when the envelope was written within [waitMs].
     */
    fun endBroadcast(waitMs: Long = 0L): Boolean {
        val write: (() -> Boolean)? = synchronized(this) {
            if (broadcast == null) {
                null
            } else {
                broadcast = null
                syncActiveProducerLocked()
                mutableWire.value = BroadcastWire.None
                if (share == null && !receiving) {
                    detachLocked(farewell = true)?.let { left -> { sendControlFarewell(left, null, ::close) } }
                } else {
                    live.get()?.let { control -> { endAnnounced(control) } }
                }
            }
        }
        val pending = write?.let { appScope.async(ioDispatcher) { it() } }
        return pending != null && waitMs > 0 && runBlocking { withTimeoutOrNull(waitMs) { pending.await() } } == true
    }

    private fun syncActiveProducerLocked() {
        mutableHasActiveProducer.value = share != null || broadcast != null
    }

    /**
     * Ends the control loop. Without a farewell every stream closes now; with one the live control stream and the
     * streams still open are handed back, because item DX writes `broadcast-end` before a tunnel of it closes.
     */
    private fun detachLocked(farewell: Boolean): Detached? {
        job?.cancel()
        job = null
        mutableLiveDirectory.value = null
        val activeControl = live.getAndSet(null)
        activeControl?.requestGate?.close()
        if (share == null && broadcast == null && !receiving) setManagedIdentity(null, null)
        val control = activeControl?.takeIf { farewell }
        val left = if (control == null) {
            closeAll()
            null
        } else {
            openStreams.remove(control.session.connection)
            Detached(control, synchronized(openStreams) { openStreams.toList() })
        }
        mutableState.value = SftpTunnelState.Off
        mutableStreamHealth.value = null
        return left
    }

    // Tunnels are children of this scope, not of one session: a control stream that drops and comes back
    // keeps the live tunnels, which are separate data streams on the server too.
    private suspend fun run() = coroutineScope {
        onLoopStart()
        val backoff = ExchangeReconnectBackoff()
        var terminal: SftpTunnelState? = null
        while (currentCoroutineContext().isActive && terminal == null) {
            if (!internetAvailable.value) {
                if (share != null) mutableState.value = SftpTunnelState.Unreachable
                source.outgoingEntry()?.identity?.let { identity ->
                    mutableStreamHealth.value = identity to ExchangeStreamHealth.Unreachable(
                        ExchangeLocalFailure(ExchangeMessage.UNREACHABLE_SERVER)
                    )
                }
                Timber.i("SftpServerTunnelManager: offline, pausing control stream reconnect until network returns")
                internetAvailable.first { it }
                backoff.reset()
                Timber.i("SftpServerTunnelManager: network restored, resuming control stream")
            } else {
                val wakeBefore = manualWake.value + networkReconnectSignal.value
                val outcome = attempt(this)
                terminal = outcome.terminalState
                if (terminal == null && internetAvailable.value) {
                    awaitTunnelReconnect(
                        outcome = outcome,
                        backoff = backoff,
                        wakeBefore = wakeBefore,
                        wakeNow = manualWake.value + networkReconnectSignal.value,
                        internetAvailable = internetAvailable,
                        manualWake = manualWake,
                        networkReconnectSignal = networkReconnectSignal,
                    )
                }
            }
        }
        terminal?.let { mutableState.value = it }
    }

    private suspend fun attempt(tunnels: CoroutineScope): SessionOutcome {
        val target = share
        val producer = target?.let { source.producer() }
        val record = producer?.let { source.shareRecord(it, target.localPort, target.hosts) }
        val entry = producer?.entry ?: source.outgoingEntry()
        val nothingToSend = record == null && broadcast == null && !receiving
        return when {
            entry == null -> {
                setManagedIdentity(null, null)
                mutableStreamHealth.value = null
                SessionOutcome(terminalState = SftpTunnelState.Off)
            }
            // Publishing off with no broadcast is final; a share whose host key is not ready yet is retried.
            nothingToSend && producer == null -> {
                setManagedIdentity(null, null)
                mutableStreamHealth.value = null
                SessionOutcome(terminalState = SftpTunnelState.Off)
            }
            nothingToSend -> {
                setManagedIdentity(null, null)
                SessionOutcome()
            }
            else -> {
                setManagedIdentity(entry.identity, entry.deviceId)
                session(tunnels, entry, record, target?.localPort)
            }
        }
    }

    private suspend fun session(
        tunnels: CoroutineScope,
        entry: DeviceExchangeAccountEntry,
        record: SftpRendezvousResource?,
        sharePort: Int?,
    ): SessionOutcome {
        if (record != null) mutableState.value = SftpTunnelState.Connecting
        var failure: IOException? = null
        val session = openOrNull(entry) { failure = it }
            ?: return classifyOpenFailure(
                failure = failure,
                sharing = record != null,
                identity = entry.identity,
                hasBroadcast = broadcast != null,
                channels = failureChannels,
            )
        openStreams.add(session.connection)
        val control = LiveControl(session)
        return try {
            serveControlSession(tunnels, control, entry, record, sharePort, sessionContext)
        } finally {
            control.requestGate.close()
            if (live.compareAndSet(control, null)) mutableLiveDirectory.value = null
            close(session.connection)
        }
    }

    private suspend fun openOrNull(
        entry: DeviceExchangeAccountEntry,
        onFailure: (IOException) -> Unit,
    ): DeviceExchangeSession? = try {
        onBeforeOpenControl(entry.identity, entry.deviceId)
        client.openAuthenticated(entry, keepaliveSecondsFor(share != null))
    } catch (e: IOException) {
        onFailure(e)
        null
    }

    private fun close(stream: Closeable) {
        openStreams.remove(stream)
        try {
            stream.close()
        } catch (e: IOException) {
            Timber.d(e, "SftpServerTunnelManager: close failed")
        }
    }

    private fun closeAll() {
        val streams = synchronized(openStreams) {
            val snapshot = openStreams.toList()
            openStreams.clear()
            snapshot
        }
        if (streams.isNotEmpty()) {
            // Closing TLS sockets writes close_notify; keep it off the caller thread (StrictMode NetworkViolation).
            appScope.launch(ioDispatcher) { streams.forEach(::close) }
        }
    }

    /** The server's side of the announced broadcast (item DT): sent, answered `broadcast-started`, or failed. */
    sealed interface BroadcastWire {
        data object None : BroadcastWire

        data class Sent(val broadcastId: String) : BroadcastWire

        data class Started(val broadcastId: String) : BroadcastWire

        data class Failed(val message: ExchangeMessage) : BroadcastWire

        /** Item G: another device of the deployment holds [broadcastId]; the announcer restarts under a new id. */
        data class Collided(val broadcastId: String) : BroadcastWire
    }
}
