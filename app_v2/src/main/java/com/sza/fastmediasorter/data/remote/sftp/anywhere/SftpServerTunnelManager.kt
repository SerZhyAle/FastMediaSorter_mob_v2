package com.sza.fastmediasorter.data.remote.sftp.anywhere

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.core.network.isExpectedOfflineIo
import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastAnnounceTrace
import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastTunnelTls
import com.sza.fastmediasorter.data.broadcast.exchange.ExchangeBroadcastGrants
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAccountClient
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeChanged
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectoryState
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeNotEnrolledException
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeRefusedException
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeSession
import com.sza.fastmediasorter.data.remote.exchange.ExchangeBroadcastPublication
import com.sza.fastmediasorter.data.remote.exchange.ExchangeControlRequestGate
import com.sza.fastmediasorter.data.remote.exchange.ExchangeGrantAudiences
import com.sza.fastmediasorter.data.remote.exchange.ExchangeKeepalivePacer
import com.sza.fastmediasorter.data.remote.exchange.ExchangeLocalFailureClassifier
import com.sza.fastmediasorter.data.remote.exchange.ExchangeNotesEnvelopes
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReconnectBackoff
import com.sza.fastmediasorter.data.remote.exchange.LiveControlLookup
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeCheckLadder
import com.sza.fastmediasorter.domain.model.ExchangeCheckRoute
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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLContext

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
class SftpServerTunnelManager internal constructor(
    private val client: DeviceExchangeAccountClient,
    private val source: SftpExchangeProducerSource,
    private val appScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val broadcastGrants: ExchangeBroadcastGrants,
    private val internetAvailable: StateFlow<Boolean> = ALWAYS_ONLINE,
    private val onLoopStart: () -> Unit = {},
    private val networkReconnectSignal: StateFlow<Long> = NO_SIGNAL,
) {

    @Inject
    constructor(
        client: DeviceExchangeAccountClient,
        source: SftpExchangeProducerSource,
        @ApplicationScope appScope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        broadcastGrants: ExchangeBroadcastGrants,
        networkStateMonitor: NetworkStateMonitor,
    ) : this(
        client = client,
        source = source,
        appScope = appScope,
        ioDispatcher = ioDispatcher,
        broadcastGrants = broadcastGrants,
        internetAvailable = networkStateMonitor.internetAvailable,
        onLoopStart = networkStateMonitor::ensureMonitoring,
        networkReconnectSignal = networkStateMonitor.reconnectSignal,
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
    private var pendingOfflineReason: String? = null

    private val mutableControlEvents = MutableSharedFlow<DeviceExchangeEnvelope>(extraBufferCapacity = EVENT_BUFFER)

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
        // No farewell on a restart: the new control stream replaces the old one on the server (7.3) and sends
        // the same records again, which a late unpublish on the old stream could undo.
        detachLocked(farewell = false)
        job = appScope.launch(ioDispatcher) { run() }
    }

    /** Returns the live control stream or connecting state for [identity]. */
    fun lookupControl(identity: String): LiveControlLookup {
        val control = live.get()
        if (control != null && control.entry?.identity == identity) {
            return LiveControlLookup.Live(control.requestGate)
        }
        val active = synchronized(this) {
            (share != null || broadcast != null || receiving) && job?.isActive == true
        }
        return if (active && managedIdentity == identity) {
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
        val moved = on && idle && live.get()?.entry?.let { it.identity != outgoingIdentity } == true
        if (receiving == on && !moved) return
        receiving = on
        if (on) managedIdentity = outgoingIdentity
        when {
            moved -> {
                detachLocked(farewell = false)
                job = appScope.launch(ioDispatcher) { run() }
            }
            on && job?.isActive != true -> job = appScope.launch(ioDispatcher) { run() }
            !on && idle -> {
                val reason = pendingOfflineReason
                pendingOfflineReason = null
                detachLocked(farewell = true)?.let { left -> appScope.launch(ioDispatcher) { farewell(left, reason) } }
            }
        }
    }

    /** Sends [envelope] on the live control stream; false when none is welcomed or the write failed. Blocking. */
    fun sendControl(envelope: DeviceExchangeEnvelope): Boolean =
        live.get()?.let { sendQuietly(it.session, envelope) } ?: false

    /** Sends every grant again on the live control stream (item BD), so a grant made now reaches the server now. */
    fun resendGrants() {
        val control = live.get() ?: return
        appScope.launch(ioDispatcher) { sendGrants(control) }
    }

    /** Withdraws one grant on the live control stream (item BD); false when none is welcomed. Blocking. */
    fun sendUngrant(grantId: String): Boolean = sendControl(ExchangeGrantEnvelopes.ungrant(grantId))

    // The server keeps a grant's `access` in memory only while this device is online, as it keeps `access` (7.9).
    // Item BD: a broadcast's guest grants live with the broadcast, so they go only while it is the announced one.
    // Item DJ: a pass that read the audience before a grant was listed sends its registering box; serialising the
    // passes keeps that box from landing after the real one a later pass sent, which would replace it at the server.
    private suspend fun sendGrants(control: LiveControl, folders: Boolean = true) = control.grantLock.withLock {
        val entry = control.entry ?: return@withLock
        val sealing = ExchangeGrantSealing(entry, control.serverSeals, control.grantAudience)
        val target = share?.takeIf { folders }
        target?.let { source.grantEnvelopes(it.localPort, it.hosts, sealing) }.orEmpty()
            .forEach { sendGrant(control, it) }
        if (control.announces(broadcast)) source.broadcastGrantEnvelopes(sealing).forEach { sendGrant(control, it) }
    }

    private fun sendGrant(control: LiveControl, envelope: DeviceExchangeEnvelope) {
        if (!sendQuietly(control.session, envelope)) return
        envelope.string(DeviceExchangeEnvelope.KEY_GRANT_ID)?.let { grantId ->
            control.grantSent(grantId, envelope.string(DeviceExchangeAccountClient.KEY_BROADCAST_ID) != null)
        }
    }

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
                appScope.launch(ioDispatcher) { farewell(left, reason) }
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
        return withContext(ioDispatcher) { farewell(left) }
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
        return withContext(ioDispatcher) { left?.let { farewell(it) } ?: unpublish(control) }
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
                detachLocked(farewell = true)?.let { old -> appScope.launch(ioDispatcher) { farewell(old) } }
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
                    sendGrants(control, folders = false)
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
                    detachLocked(farewell = true)?.let { left -> { farewell(left) } }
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
        if (share == null && broadcast == null && !receiving) managedIdentity = null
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
                val wakeBefore = wakeToken()
                val outcome = attempt(this)
                terminal = outcome.terminalState
                if (terminal == null && internetAvailable.value) {
                    awaitTunnelReconnect(
                        outcome = outcome,
                        backoff = backoff,
                        wakeBefore = wakeBefore,
                        wakeNow = wakeToken(),
                        internetAvailable = internetAvailable,
                        manualWake = manualWake,
                        networkReconnectSignal = networkReconnectSignal,
                    )
                }
            }
        }
        terminal?.let { mutableState.value = it }
    }

    private fun wakeToken(): Long = manualWake.value + networkReconnectSignal.value

    private suspend fun attempt(tunnels: CoroutineScope): SessionOutcome {
        val target = share
        val producer = target?.let { source.producer() }
        val record = producer?.let { source.shareRecord(it, target.localPort, target.hosts) }
        val entry = producer?.entry ?: source.outgoingEntry()
        val nothingToSend = record == null && broadcast == null && !receiving
        return when {
            entry == null -> {
                managedIdentity = null
                mutableStreamHealth.value = null
                SessionOutcome(terminalState = SftpTunnelState.Off)
            }
            // Publishing off with no broadcast is final; a share whose host key is not ready yet is retried.
            nothingToSend && producer == null -> {
                managedIdentity = null
                mutableStreamHealth.value = null
                SessionOutcome(terminalState = SftpTunnelState.Off)
            }
            nothingToSend -> {
                managedIdentity = null
                SessionOutcome()
            }
            else -> {
                managedIdentity = entry.identity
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
                mutableWire = mutableWire,
                mutableState = mutableState,
                mutableStreamHealth = mutableStreamHealth,
            )
        track(session.connection)
        val control = LiveControl(session)
        return try {
            serve(tunnels, control, entry, record, sharePort)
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
        client.openAuthenticated(entry, keepaliveSecondsFor(share != null))
    } catch (e: IOException) {
        onFailure(e)
        null
    }

    private fun refusal(reason: String?, identity: String): SessionOutcome = recordRefusal(
        reason = reason,
        identity = identity,
        hasBroadcast = broadcast != null,
        mutableWire = mutableWire,
        mutableState = mutableState,
        mutableStreamHealth = mutableStreamHealth,
    )

    private suspend fun serve(
        tunnels: CoroutineScope,
        control: LiveControl,
        entry: DeviceExchangeAccountEntry,
        record: SftpRendezvousResource?,
        sharePort: Int?,
    ): SessionOutcome {
        val session = control.session
        val intervalMs = (session.welcome.keepaliveSeconds ?: keepaliveSecondsFor(record != null)).toLong() *
            MILLIS_PER_SECOND
        val pacer = ExchangeKeepalivePacer(intervalMs)
        val keepalive = tunnels.launch(ioDispatcher) { keepalive(session, pacer) }
        val offlineWatch = launchInternetLossWatch(
            tunnels,
            ioDispatcher,
            entry,
            internetAvailable,
        ) { close(session.connection) }
        var outcome = SessionOutcome(wasWelcomed = true)
        var end: ControlStreamEnd? = null
        try {
            source.rememberWelcome(entry, session.welcome)
            control.serverSeals = session.welcome.features?.contains(DeviceExchangeAccountEntry.FEATURE_SEALED) == true
            control.serverCommands = DeviceExchangeAccountEntry.carriesCommands(session.welcome.features)
            control.serverSchedule = DeviceExchangeAccountEntry.carriesSchedule(session.welcome.features)
            control.record = record
            control.entry = entry
            mutableGranted.value = emptySet()
            record?.let {
                session.send(publishEnvelope(source.sealedRecord(entry, it, control.serverSeals, null).record))
                control.resourceId = it.resourceId
                sendGrants(control)
            }
            live.set(control)
            mutableStreamHealth.value = entry.identity to ExchangeStreamHealth.Connected
            if (control.serverSeals) mutableLiveDirectory.value = TunnelDirectory(entry.identity, null)
            // 27 item DI: the box follows the account's devices, so the stream watches them like a directory surface.
            if (control.serverSeals) {
                sendQuietly(session, LIST)
                sendQuietly(session, SUBSCRIBE)
            }
            val started = broadcast?.let {
                val sealed = sealedBroadcastPublication(control, it, source)
                announceBroadcastOnControl(control, it, sealed, { broadcast }, mutableWire)
            } == true
            if (started) sendGrants(control, folders = false)
            // Server enforces FirstFrameTimeout after welcome; send a keepalive if nothing else went out yet.
            if (record == null && !control.serverSeals && !started) {
                sendQuietly(session, KEEPALIVE)
            }
            // DEVICE-EXCHANGE 1.13 item FM: emit welcome marker after initial control writes so downstream
            // coordinators reuse this stream without racing initial LIST/PUBLISH frames.
            mutableControlEvents.tryEmit(DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_WELCOME))
            var envelope = session.receive()
            var refusedHere = false
            while (envelope != null) {
                pacer.heard()
                val refused = handle(tunnels, control, envelope, entry, sharePort)
                if (refused != null) outcome = refused.copy(wasWelcomed = true)
                refusedHere = refused != null
                envelope = if (refused == null) session.receive() else null
            }
            // A refusal reports its own row; any other way out of the loop is the server closing the stream.
            if (!refusedHere) {
                end = ControlStreamEnd.SERVER_CLOSED
                end.report(null, pacer.sessionAgeMs(), pacer.silentForMs())
            }
        } catch (e: IOException) {
            end = ControlStreamEnd.of(e, pacer.ended, detached = !currentCoroutineContext().isActive)
            end.report(e, pacer.sessionAgeMs(), pacer.silentForMs())
        } finally {
            offlineWatch?.cancel()
            keepalive.cancel()
        }
        if (end != null) {
            recordServeEnd(
                identity = entry.identity,
                pacerEnded = pacer.ended,
                stillActive = currentCoroutineContext().isActive,
                hadPublishedShare = record != null && share != null,
                mutableStreamHealth = mutableStreamHealth,
                mutableState = mutableState,
            )
        }
        return outcome.copy(stableSession = pacer.isStableSession(session.welcome.keepaliveSeconds))
    }

    /** Acts on one control-stream envelope; a non-null outcome ends the session. */
    private fun handle(
        tunnels: CoroutineScope,
        control: LiveControl,
        envelope: DeviceExchangeEnvelope,
        entry: DeviceExchangeAccountEntry,
        sharePort: Int?,
    ): SessionOutcome? {
        when (envelope.type) {
            DeviceExchangeEnvelope.TYPE_PUBLISHED ->
                mutableState.value = SftpTunnelState.Registered(envelope.int(KEY_PUBLIC_PORT)?.takeIf { it > 0 })
            DeviceExchangeEnvelope.TYPE_REFUSED -> return refusedOn(control, envelope, entry.identity)
            // Item DT: "on the server" is this answer for the broadcast this stream announced, nothing earlier.
            DeviceExchangeEnvelope.TYPE_BROADCAST_STARTED ->
                envelope.string(DeviceExchangeAccountClient.KEY_BROADCAST_ID)?.takeIf { it == control.broadcastId }
                    ?.let { mutableWire.value = BroadcastWire.Started(it) }
            DeviceExchangeEnvelope.TYPE_BROADCAST_KEYFRAME_HINT ->
                envelope.string(DeviceExchangeAccountClient.KEY_BROADCAST_ID)
                    ?.takeIf { it == control.broadcastId && broadcast?.record?.broadcastId == it }
                    ?.let(source::onBroadcastKeyframeHint)
            DeviceExchangeEnvelope.TYPE_GRANTED -> envelope.string(DeviceExchangeEnvelope.KEY_GRANT_ID)?.let { id ->
                control.grantAnswered(id)
                mutableGranted.value = mutableGranted.value + id
                broadcastGrants.markGranted(id)
            }
            DeviceExchangeEnvelope.TYPE_CHANGED -> follow(tunnels, control, entry, envelope)
            in FORWARDED_TYPES -> {
                mutableControlEvents.tryEmit(envelope)
                if (envelope.type == DeviceExchangeEnvelope.TYPE_DIRECTORY) {
                    control.requestGate.onEnvelope(envelope)
                    follow(tunnels, control, entry, envelope)
                }
            }
            DeviceExchangeEnvelope.TYPE_OPEN -> envelope.string(DeviceExchangeAccountClient.KEY_TUNNEL_ID)?.let { id ->
                val port = tunnelPort(envelope, sharePort)
                // 27 item DM: a broadcast tunnel runs inside the broadcast's own TLS, and never in clear.
                val broadcastId = envelope.string(DeviceExchangeAccountClient.KEY_BROADCAST_ID)
                val tls = broadcastId?.let(source::tunnelTls)
                when {
                    port == null -> Timber.i("SftpServerTunnelManager: open for nothing this device serves now")
                    broadcastId != null && tls == null ->
                        Timber.i("SftpServerTunnelManager: broadcast open refused, no tunnel identity")
                    else -> tunnels.launch(ioDispatcher) {
                        runTunnel(client, entry, id, port, tls, ioDispatcher, ::track, ::close)
                    }
                }
            }
            else -> {
                control.requestGate.onEnvelope(envelope)
            }
        }
        return null
    }

    // Item BD: a grant's refusal carries no grantId, so a grant reason while a sent grant is unanswered belongs to
    // the oldest one; ending the session for it would reconnect and be refused again in a loop.
    private fun refusedOn(control: LiveControl, envelope: DeviceExchangeEnvelope, identity: String): SessionOutcome? {
        val reason = envelope.string(DeviceExchangeEnvelope.KEY_REASON)
        if (reason in ExchangeControlRequestGate.SESSION_FATAL_REFUSALS) {
            return refusal(reason, identity)
        }
        // The stream stays up and the announcer starts again under a new id; enroll and publish keep the
        // permanent handling of PERMANENT_REFUSALS.
        val collided = reason == DeviceExchangeEnvelope.REASON_ID_COLLISION && control.dropCollidedStart(mutableWire)
        val grant = control.takeIf { !collided && reason in GRANT_REFUSALS }?.oldestUnanswered()
        return when {
            collided -> null.also { Timber.w("SftpServerTunnelManager: broadcast id held by another device") }
            grant != null -> null.also {
                if (grant.broadcast) broadcastGrants.markRefusedPending()
                Timber.w("SftpServerTunnelManager: grant refused (%s)", reason)
            }
            control.requestGate.onEnvelope(envelope) -> null
            else -> refusal(reason, identity)
        }
    }

    // A directory replaces the held list; a changed is applied in revision order, and a skipped revision asks
    // for the whole list again, as every subscribed client does (7.4).
    // Applied on the reading thread, so pushes keep their order; only the sealing and the write are launched.
    private fun follow(
        tunnels: CoroutineScope,
        control: LiveControl,
        entry: DeviceExchangeAccountEntry,
        envelope: DeviceExchangeEnvelope,
    ) {
        val held = control.directory
        val heldAudience = control.grantAudience
        if (envelope.type == DeviceExchangeEnvelope.TYPE_DIRECTORY) {
            control.directory = DeviceExchangeDirectoryState.of(DeviceExchangeDirectory.from(envelope))
            control.grantAudience = ExchangeGrantAudiences.whole(envelope.members)
        } else if (held != null) {
            when (val outcome = held.apply(DeviceExchangeChanged.from(envelope))) {
                is DeviceExchangeDirectoryState.Outcome.Applied -> {
                    control.directory = outcome.state
                    control.grantAudience = ExchangeGrantAudiences.changed(heldAudience, envelope.members)
                }
                DeviceExchangeDirectoryState.Outcome.Gap -> sendQuietly(control.session, LIST)
                DeviceExchangeDirectoryState.Outcome.Stale -> Unit
            }
        }
        if (control.directory !== held && control.serverSeals && live.get() === control) {
            mutableLiveDirectory.value = TunnelDirectory(entry.identity, control.directory?.directory)
        }
        if (control.directory !== held || control.grantAudience !== heldAudience) {
            tunnels.launch(ioDispatcher) { control.directoryLock.withLock { reseal(control, entry) } }
        }
    }

    private suspend fun reseal(control: LiveControl, entry: DeviceExchangeAccountEntry) {
        resealBroadcastOnControl(control, entry, broadcast, source, { broadcast }, mutableWire)
        val devices = control.directory?.directory?.devices
        val record = control.record
        if (devices != null && record != null) {
            val sealed = source.sealedRecord(entry, record, control.serverSeals, devices)
            if (sealed.recipientsKey != control.recipientsKey) {
                control.recipientsKey = sealed.recipientsKey
                if (control.resourceId != null) sendQuietly(control.session, publishEnvelope(sealed.record))
            }
        }
        // Item DJ: a grant is sent again with the same grantId and a new box when its guest's devices change; the
        // audience arrives with the member's directory, so a broadcast's grants wait here for their first box.
        val grantKey = control.grantAudience?.let(ExchangeGrantAudiences::keyOf)
        if (grantKey != control.grantKey) {
            control.grantKey = grantKey
            sendGrants(control, folders = control.resourceId != null)
        }
    }

    // An open names a broadcast by its id and scheme (7.5); without one it is for the share.
    private fun tunnelPort(open: DeviceExchangeEnvelope, sharePort: Int?): Int? {
        val broadcastId = open.string(DeviceExchangeAccountClient.KEY_BROADCAST_ID) ?: return sharePort
        val scheme = open.string(DeviceExchangeAccountClient.KEY_SCHEME)
        return broadcast?.takeIf { it.record.broadcastId == broadcastId }?.localPorts?.get(scheme)
    }

    // Paced in real time (ExchangeKeepalivePacer): a dead stream is found by the server's window, which TCP alone
    // could take many minutes to notice (contract section 7.3).
    private suspend fun keepalive(control: DeviceExchangeSession, pacer: ExchangeKeepalivePacer) {
        pacer.pace { sendQuietly(control, KEEPALIVE) }
        Timber.i("SftpServerTunnelManager: keepalive window missed or write failed")
        close(control.connection)
    }

    private fun farewell(left: Detached, offlineReason: String? = null): Boolean =
        sendControlFarewell(left, offlineReason, ::close)

    private fun <T : Closeable> track(stream: T): T = stream.also(openStreams::add)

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

private val ALWAYS_ONLINE: StateFlow<Boolean> = MutableStateFlow(true)
private val NO_SIGNAL: StateFlow<Long> = MutableStateFlow(0L)

private suspend fun awaitTunnelReconnect(
    outcome: SessionOutcome,
    backoff: ExchangeReconnectBackoff,
    wakeBefore: Long,
    wakeNow: Long,
    internetAvailable: StateFlow<Boolean>,
    manualWake: StateFlow<Long>,
    networkReconnectSignal: StateFlow<Long>,
) {
    if (!outcome.wasWelcomed && wakeNow != wakeBefore) {
        backoff.reset()
        Timber.i("SftpServerTunnelManager: control stream woken during failed attempt, retrying now")
        return
    }
    val delayMs = when {
        outcome.sessionReplaced -> backoff.onSessionReplaced()
        outcome.wasWelcomed && outcome.stableSession ->
            backoff.onDisconnect(ExchangeKeepalivePacer.STABLE_SESSION_MS, null)
        else -> backoff.onDisconnect(0L, null)
    }
    val sinceToken = if (outcome.wasWelcomed) wakeNow else wakeBefore
    Timber.i("SftpServerTunnelManager: control stream reopens in %d ms", delayMs)
    val woken = awaitTunnelBackoffOrWake(
        delayMs,
        sinceToken,
        internetAvailable,
        manualWake,
        networkReconnectSignal,
    )
    if (woken) backoff.reset()
}

// End backoff early if connectivity drops or a foreground/network wake arrives.
private suspend fun awaitTunnelBackoffOrWake(
    backoffMs: Long,
    sinceToken: Long,
    internetAvailable: StateFlow<Boolean>,
    manualWake: StateFlow<Long>,
    networkReconnectSignal: StateFlow<Long>,
): Boolean {
    val woken = withTimeoutOrNull(backoffMs) {
        merge(
            internetAvailable.filter { !it }.map { false },
            manualWake.combine(networkReconnectSignal) { manual, net -> manual + net }
                .filter { it != sinceToken }
                .map { true },
        ).first()
    }
    if (woken == true) {
        Timber.i("SftpServerTunnelManager: backoff interrupted by foreground/network wake, reopening now")
    }
    return woken == true
}

@Suppress("LongParameterList")
private fun classifyOpenFailure(
    failure: IOException?,
    sharing: Boolean,
    identity: String,
    hasBroadcast: Boolean,
    mutableWire: MutableStateFlow<SftpServerTunnelManager.BroadcastWire>,
    mutableState: MutableStateFlow<SftpTunnelState>,
    mutableStreamHealth: MutableStateFlow<Pair<String, ExchangeStreamHealth>?>,
): SessionOutcome {
    if (hasBroadcast && failure !is DeviceExchangeRefusedException) {
        mutableWire.value = SftpServerTunnelManager.BroadcastWire.Failed(
            if (failure is DeviceExchangeNotEnrolledException) {
                ExchangeMessage.ofWire(ExchangeMessage.REASON_NOT_ENROLLED)
            } else {
                ExchangeLocalFailureClassifier.of(failure).message
            },
        )
    }
    return when (failure) {
        is DeviceExchangeNotEnrolledException -> {
            mutableStreamHealth.value = identity to ExchangeStreamHealth.Refused(ExchangeMessage.REASON_NOT_ENROLLED)
            SessionOutcome(terminalState = SftpTunnelState.Off)
        }
        is DeviceExchangeRefusedException -> recordRefusal(
            failure.reason,
            identity,
            hasBroadcast,
            mutableWire,
            mutableState,
            mutableStreamHealth,
        )
        is ExchangeCertificateUntrustedException, is ExchangeCertificateChangedException -> {
            Timber.w(failure, "SftpServerTunnelManager: exchange certificate refused")
            mutableStreamHealth.value = identity to ExchangeStreamHealth.CertificateChanged
            SessionOutcome(terminalState = SftpTunnelState.CertificateChanged)
        }
        else -> {
            logUnreachableFailure(failure)
            mutableStreamHealth.value = identity to ExchangeStreamHealth.Unreachable(
                ExchangeLocalFailureClassifier.of(failure)
            )
            if (sharing) mutableState.value = SftpTunnelState.Unreachable
            SessionOutcome()
        }
    }
}

@Suppress("LongParameterList")
private fun recordRefusal(
    reason: String?,
    identity: String,
    hasBroadcast: Boolean,
    mutableWire: MutableStateFlow<SftpServerTunnelManager.BroadcastWire>,
    mutableState: MutableStateFlow<SftpTunnelState>,
    mutableStreamHealth: MutableStateFlow<Pair<String, ExchangeStreamHealth>?>,
): SessionOutcome {
    val refused = SftpTunnelState.Refused(reason ?: DeviceExchangeAccountClient.REASON_UNKNOWN)
    Timber.w("SftpServerTunnelManager: exchange server refused (%s)", refused.reason)
    if (hasBroadcast) {
        mutableWire.value = SftpServerTunnelManager.BroadcastWire.Failed(ExchangeMessage.ofWire(refused.reason))
    }
    mutableState.value = refused
    mutableStreamHealth.value = identity to ExchangeStreamHealth.Refused(refused.reason)
    return SessionOutcome(terminalState = refused.takeIf { it.reason in PERMANENT_REFUSALS })
}

// Closes a blocked internet-routed socket immediately when all internet transports vanish; LAN routes stay open.
private fun launchInternetLossWatch(
    tunnels: CoroutineScope,
    ioDispatcher: CoroutineDispatcher,
    entry: DeviceExchangeAccountEntry,
    internetAvailable: StateFlow<Boolean>,
    closeConnection: () -> Unit,
): Job? = if (ExchangeCheckLadder.routeOf(entry.host) == ExchangeCheckRoute.INTERNET) {
    tunnels.launch(ioDispatcher) {
        internetAvailable.first { !it }
        Timber.i("SftpServerTunnelManager: internet lost on live stream, closing socket")
        closeConnection()
    }
} else {
    null
}

private fun logUnreachableFailure(failure: IOException?) {
    if (failure == null) {
        Timber.i("SftpServerTunnelManager: exchange server unreachable")
    } else if (failure.isExpectedOfflineIo()) {
        Timber.i(
            "SftpServerTunnelManager: exchange server unreachable (%s: %s)",
            failure.javaClass.simpleName,
            failure.message,
        )
    } else {
        Timber.i(failure, "SftpServerTunnelManager: exchange server unreachable")
    }
}

private fun recordServeEnd(
    identity: String,
    pacerEnded: Boolean,
    stillActive: Boolean,
    hadPublishedShare: Boolean,
    mutableStreamHealth: MutableStateFlow<Pair<String, ExchangeStreamHealth>?>,
    mutableState: MutableStateFlow<SftpTunnelState>,
) {
    if (pacerEnded && stillActive) {
        mutableStreamHealth.value = identity to ExchangeStreamHealth.Unreachable(
            ExchangeLocalFailure(ExchangeMessage.UNREACHABLE_SERVER)
        )
    }
    // The server drops this device's records with the stream, so a published share is not Registered now.
    if (hadPublishedShare && stillActive) {
        mutableState.value = SftpTunnelState.Connecting
    }
}

// Serialized per stream so a start can never arrive after the update meant to follow it. True when a
// broadcast-start went out, which is when the broadcast's guest grants follow it. S4440: every announce seals on
// its own coroutine, so a slower older one can reach this lock after a newer one was written; it is dropped,
// because a publication is a complete descriptor and the newest supersedes the rest.
private fun announceBroadcastOnControl(
    control: LiveControl,
    origin: ExchangeBroadcastPublication,
    publication: ExchangeBroadcastPublication,
    currentBroadcast: () -> ExchangeBroadcastPublication?,
    mutableWire: MutableStateFlow<SftpServerTunnelManager.BroadcastWire>,
): Boolean = synchronized(control) {
    val id = publication.record.broadcastId
    if (origin !== currentBroadcast()) {
        Timber.i("SftpServerTunnelManager: stale broadcast announce dropped (id=%s)", id.take(LOGGED_ID_CHARS))
        return false
    }
    val type = if (control.broadcastId == id) {
        DeviceExchangeEnvelope.TYPE_BROADCAST_UPDATE
    } else {
        DeviceExchangeEnvelope.TYPE_BROADCAST_START
    }
    val envelope = broadcastAnnounceEnvelope(type, publication)
    // Recorded before the write: the reading thread may handle `broadcast-started` before the write returns.
    val previous = control.broadcastId
    control.broadcastId = id
    val starting = type == DeviceExchangeEnvelope.TYPE_BROADCAST_START
    if (starting) mutableWire.value = SftpServerTunnelManager.BroadcastWire.Sent(id)
    val sent = sendQuietly(control.session, envelope)
    if (sent) {
        val line = BroadcastAnnounceTrace.describe(type, publication)
        Timber.i("SftpServerTunnelManager: broadcast announced %s", line)
    } else {
        control.broadcastId = previous
    }
    sent && starting
}

// Item DI/DK: a broadcast is announced with its box for the account's devices as the stream knows them now.
private suspend fun sealedBroadcastPublication(
    control: LiveControl,
    publication: ExchangeBroadcastPublication,
    source: SftpExchangeProducerSource,
): ExchangeBroadcastPublication {
    val devices = control.directory?.directory?.devices
    val entry = control.entry
    return if (devices == null || entry == null || !control.serverSeals) {
        publication
    } else {
        val sealed = source.sealedBroadcast(entry, publication.record, devices)
        control.broadcastKey = sealed.recipientsKey
        publication.copy(record = sealed.record)
    }
}

// Item DK: the broadcaster sends `broadcast-update` with a new box whenever its set of recipients changes.
private suspend fun resealBroadcastOnControl(
    control: LiveControl,
    entry: DeviceExchangeAccountEntry,
    publication: ExchangeBroadcastPublication?,
    source: SftpExchangeProducerSource,
    currentBroadcast: () -> ExchangeBroadcastPublication?,
    mutableWire: MutableStateFlow<SftpServerTunnelManager.BroadcastWire>,
) {
    val devices = control.directory?.directory?.devices
    if (publication != null && devices != null && control.serverSeals) {
        val sealed = source.sealedBroadcast(entry, publication.record, devices)
        if (sealed.recipientsKey != control.broadcastKey) {
            control.broadcastKey = sealed.recipientsKey
            announceBroadcastOnControl(
                control = control,
                origin = publication,
                publication = publication.copy(record = sealed.record),
                currentBroadcast = currentBroadcast,
                mutableWire = mutableWire,
            )
        }
    }
}

// Going offline on purpose: the records leave the directory now instead of after a missed window,
// unless [offlineReason] preserves the directory row for consumers to explain the pause (item DX).
private fun sendControlFarewell(
    left: Detached,
    offlineReason: String?,
    closeStream: (Closeable) -> Unit,
): Boolean {
    val control = left.control
    return try {
        val unpublished = if (offlineReason == null) unpublish(control) else true
        val ended = endAnnounced(control)
        val bye = if (offlineReason == null) {
            BYE
        } else {
            DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_BYE) {
                addProperty(KEY_OFFLINE_REASON, offlineReason)
            }
        }
        val sent = unpublished && ended && sendQuietly(control.session, bye)
        closeStream(control.session.connection)
        sent
    } finally {
        left.others.forEach(closeStream)
    }
}
private const val LOOPBACK = "127.0.0.1"
private const val KEY_RESOURCE = "resource"
private const val KEY_BROADCAST = "broadcast"
private const val KEY_MAX_LISTENERS = "maxListeners"
private const val KEY_VERIFIERS = "verifiers"
private const val KEY_PUBLIC_PORT = "publicPort"
private const val KEY_OFFLINE_REASON = "offlineReason"
private const val MILLIS_PER_SECOND = 1_000L
private const val BUFFER_SIZE = 32 * 1024
private const val EVENT_BUFFER = 16
private const val LOGGED_ID_CHARS = 8
private val FORWARDED_TYPES = setOf(
    DeviceExchangeEnvelope.TYPE_DIRECTORY,
    DeviceExchangeEnvelope.TYPE_CAST_OFFER,
    DeviceExchangeEnvelope.TYPE_CAST_RESULT,
    DeviceExchangeEnvelope.TYPE_CAST_STOP,
    ExchangeNotesEnvelopes.TYPE_NOTES_CHANGED,
    DeviceExchangeEnvelope.TYPE_COMMAND_REQUEST,
    DeviceExchangeEnvelope.TYPE_COMMAND_RESULT,
    DeviceExchangeEnvelope.TYPE_SCHEDULE_REQUEST,
    DeviceExchangeEnvelope.TYPE_SCHEDULE_RESULT,
    DeviceExchangeEnvelope.TYPE_FILE_ARRIVED,
)
private val KEEPALIVE = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_KEEPALIVE)
private val LIST = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_LIST)
private val SUBSCRIBE = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_SUBSCRIBE)
private val BYE = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_BYE)
private val GRANT_REFUSALS = setOf(
    DeviceExchangeEnvelope.REASON_UNAVAILABLE,
    DeviceExchangeEnvelope.REASON_NOT_PERMITTED,
)
private val PERMANENT_REFUSALS = setOf(
    DeviceExchangeEnvelope.REASON_BAD_CREDENTIALS,
    DeviceExchangeEnvelope.REASON_DEVICE_REVOKED,
    DeviceExchangeEnvelope.REASON_TLS_REQUIRED,
    DeviceExchangeEnvelope.REASON_VERSION_UNSUPPORTED,
    DeviceExchangeEnvelope.REASON_ID_COLLISION,
)

private fun keepaliveSecondsFor(publishing: Boolean): Int = if (publishing) {
    ExchangeKeepalivePacer.PROPOSED_SECONDS
} else {
    ExchangeKeepalivePacer.FOREGROUND_PROPOSED_SECONDS
}

/** [tls] answers a broadcast tunnel inside its own TLS (27 item DM); null splices the stream as it is. */
@Suppress("LongParameterList")
private suspend fun runTunnel(
    client: DeviceExchangeAccountClient,
    entry: DeviceExchangeAccountEntry,
    tunnelId: String,
    localPort: Int,
    tls: SSLContext?,
    ioDispatcher: CoroutineDispatcher,
    track: (Closeable) -> Closeable,
    close: (Closeable) -> Unit,
) {
    var data: ExchangeConnection? = null
    var secure: Socket? = null
    var local: Socket? = null
    try {
        val stream = client.attach(entry, tunnelId).also { track(it) }
        data = stream
        val clear: Socket = tls?.let { context ->
            BroadcastTunnelTls.serve(context, stream.input, stream.output, stream).also {
                track(it)
                secure = it
            }
        } ?: stream.socket
        val server = Socket(LOOPBACK, localPort).also { track(it) }
        local = server
        coroutineScope {
            launch(ioDispatcher) { pump(clear.getInputStream(), server.getOutputStream(), clear, server, close) }
            launch(ioDispatcher) { pump(server.getInputStream(), clear.getOutputStream(), clear, server, close) }
        }
    } catch (e: IOException) {
        Timber.i(e, "SftpServerTunnelManager: tunnel could not be opened")
    } finally {
        secure?.let(close)
        data?.let(close)
        local?.let(close)
    }
}

private fun sendQuietly(control: DeviceExchangeSession, envelope: DeviceExchangeEnvelope): Boolean = try {
    control.send(envelope)
    true
} catch (e: IOException) {
    Timber.i(e, "SftpServerTunnelManager: %s write failed", envelope.type)
    false
}

private fun endAnnounced(control: LiveControl): Boolean = synchronized(control) {
    val id = control.broadcastId ?: return true
    control.broadcastId = null
    sendQuietly(
        control.session,
        DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_BROADCAST_END) {
            addProperty(DeviceExchangeAccountClient.KEY_BROADCAST_ID, id)
        },
    )
}

private fun unpublish(control: LiveControl): Boolean = synchronized(control) {
    val id = control.resourceId ?: return true
    control.resourceId = null
    sendQuietly(
        control.session,
        DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_UNPUBLISH) {
            addProperty(DeviceExchangeAccountClient.KEY_RESOURCE_ID, id)
        },
    )
}

private fun publishEnvelope(record: SftpRendezvousResource) =
    DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_PUBLISH) {
        add(KEY_RESOURCE, SftpRendezvousCodec.body(record))
    }

// Either direction ending ends the tunnel: closing both sockets unblocks the opposite pump.
private fun pump(
    from: InputStream,
    to: OutputStream,
    first: Closeable,
    second: Closeable,
    onClose: (Closeable) -> Unit,
) {
    val buffer = ByteArray(BUFFER_SIZE)
    try {
        var read = from.read(buffer)
        while (read >= 0) {
            to.write(buffer, 0, read)
            to.flush()
            read = from.read(buffer)
        }
    } catch (e: IOException) {
        Timber.d(e, "SftpServerTunnelManager: tunnel stream closed")
    } finally {
        onClose(first)
        onClose(second)
    }
}

private data class ShareTarget(val localPort: Int, val hosts: List<String>)

// Identity matters, not content: compareAndSet must tell this stream from a newer one.
/** A control stream taken off for its farewell, with the streams to close once the farewell is written. */
private class Detached(val control: LiveControl, val others: List<Closeable>)

private class LiveControl(
    val session: DeviceExchangeSession,
    val connectedSinceMillis: Long = System.currentTimeMillis(),
) {
    val requestGate = ExchangeControlRequestGate(session)

    @Volatile
    var resourceId: String? = null

    /** The share's record in clear, sealed again for every new set of recipients (27 item DI). */
    @Volatile
    var record: SftpRendezvousResource? = null

    /** The server listed sealed in this stream's welcome (27 item DP). */
    @Volatile
    var serverSeals: Boolean = false

    /** The server listed `command` with `sealed` in this stream's welcome (1.18 item GC). */
    @Volatile
    var serverCommands: Boolean = false
    var serverSchedule: Boolean = false

    val directoryLock = Mutex()

    val grantLock = Mutex()

    @Volatile
    var directory: DeviceExchangeDirectoryState? = null

    /** The recipients the last published box was addressed to; null before the first directory. */
    @Volatile
    var recipientsKey: String? = null

    @Volatile
    var entry: DeviceExchangeAccountEntry? = null

    /** The guest devices of every grant, from the member's `directory` (27 item DJ); null until it arrives. */
    @Volatile
    var grantAudience: Map<String, List<E2eRecipient>>? = null

    @Volatile
    var grantKey: String? = null

    /** Who the announced broadcast's box went to, with which own group key (27 item DK). */
    @Volatile
    var broadcastKey: String? = null

    @Volatile
    var broadcastId: String? = null

    fun announces(publication: ExchangeBroadcastPublication?): Boolean =
        publication != null && publication.record.broadcastId == broadcastId

    /**
     * Item G: `id-collision` while the last `broadcast-start` is unanswered refuses that broadcast's id, not the
     * device (S4247, item DW). Under the same lock as `announce`, so no start slips between the check and
     * the [wire] write.
     */
    fun dropCollidedStart(wire: MutableStateFlow<SftpServerTunnelManager.BroadcastWire>): Boolean = synchronized(this) {
        val id = broadcastId?.takeIf { wire.value == SftpServerTunnelManager.BroadcastWire.Sent(it) } ?: return false
        broadcastId = null
        wire.value = SftpServerTunnelManager.BroadcastWire.Collided(id)
        true
    }

    /** Grants written and not answered yet, oldest first; a grant sent again is answered again. */
    private val unanswered = ArrayDeque<SentGrant>()

    @Synchronized
    fun grantSent(grantId: String, broadcast: Boolean) {
        unanswered.addLast(SentGrant(grantId, broadcast))
    }

    @Synchronized
    fun grantAnswered(grantId: String) {
        unanswered.indexOfFirst { it.grantId == grantId }.takeIf { it >= 0 }?.let(unanswered::removeAt)
    }

    @Synchronized
    fun oldestUnanswered(): SentGrant? = unanswered.removeFirstOrNull()
}

private data class SentGrant(val grantId: String, val broadcast: Boolean)

private data class SessionOutcome(
    /** A `welcome` was received. */
    val wasWelcomed: Boolean = false,
    /** The stream lived long enough to reset reconnect backoff to its initial step. */
    val stableSession: Boolean = false,
    /** Server sent `session-replaced`; switch to slow backoff. */
    val sessionReplaced: Boolean = false,
    /** Non-null when retrying cannot help; the manager stops in this state. */
    val terminalState: SftpTunnelState? = null,
)

private fun broadcastAnnounceEnvelope(type: String, publication: ExchangeBroadcastPublication) =
    DeviceExchangeEnvelope.of(type) {
        add(KEY_BROADCAST, SftpRendezvousCodec.body(publication.record))
        if (type == DeviceExchangeEnvelope.TYPE_BROADCAST_START) {
            addProperty(KEY_MAX_LISTENERS, publication.maxListeners)
            if (publication.keyframeHint) {
                addProperty(DeviceExchangeEnvelope.KEY_KEYFRAME_HINT, true)
            }
        }
        // Item BF: on start and on every update, so a revoked pair leaves the relay with the next update. Item DV
        // (S4405): always sent - an empty array is "check nobody", an omitted one could read as "unchanged".
        add(KEY_VERIFIERS, verifiersJson(publication))
    }

private fun verifiersJson(publication: ExchangeBroadcastPublication) = JsonArray().apply {
    publication.verifiers.forEach { verifier ->
        add(
            JsonObject().apply {
                addProperty("user", verifier.user)
                addProperty("salt", verifier.salt)
                addProperty("hash", verifier.hash)
            },
        )
    }
}
