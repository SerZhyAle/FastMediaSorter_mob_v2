package com.sza.fastmediasorter.data.remote.exchange

import android.os.SystemClock
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.core.network.isExpectedOfflineIo
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeCertificateChangedException
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeCertificateUntrustedException
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeWelcome
import com.sza.fastmediasorter.domain.model.ExchangeCheckLadder
import com.sza.fastmediasorter.domain.model.ExchangeCheckRoute
import com.sza.fastmediasorter.domain.model.ExchangeLocalFailure
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeStreamHealth
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/** A cast envelope (7.8) the server sent on the control stream of [entry]. */
data class ExchangeControlEvent(val entry: DeviceExchangeAccountEntry, val envelope: DeviceExchangeEnvelope)

/**
 * The receive-only control streams of the entries that are not the outgoing one (contract DEVICE-EXCHANGE item
 * BM: one stream per entry, each under its own token; item AC: every entry accepts casts). The outgoing entry's
 * stream belongs to the producer's tunnel and never runs here, or the two would replace each other on the server.
 * Each stream keeps the 7.3 keepalive window and reconnects with a growing pause; a missing token, a permanent
 * refusal or a refused certificate ends it until the entry changes. Releasing a stream says `bye`.
 *
 * A directory surface opens the same entry's control stream ([DeviceExchangeDirectoryWatcher]); it lends that
 * stream here while it lives, so casts keep arriving and answers keep going out on it instead of the two
 * streams taking the presence back from each other. An own stream that finishes connecting after the lend is
 * closed again without serving, and its loop waits for the give-back.
 */
@Singleton
class ExchangeReceiverControlStreams internal constructor(
    private val client: DeviceExchangeAccountClient,
    private val ioDispatcher: CoroutineDispatcher,
    private val internetAvailable: StateFlow<Boolean> = ALWAYS_ONLINE,
    private val onLoopStart: () -> Unit = {},
    private val networkReconnectSignal: StateFlow<Long> = NO_SIGNAL,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val tunnelOwner: (String, String) -> Boolean = { _, _ -> false },
    private val onBeforeOpenControl: suspend (String, String) -> Unit = { _, _ -> },
) {

    @Inject
    constructor(
        client: DeviceExchangeAccountClient,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        networkStateMonitor: NetworkStateMonitor,
        tunnel: dagger.Lazy<SftpServerTunnelManager>,
        controlRouter: dagger.Lazy<ExchangeLiveControlRouter>,
    ) : this(
        client = client,
        ioDispatcher = ioDispatcher,
        internetAvailable = networkStateMonitor.internetAvailable,
        onLoopStart = networkStateMonitor::ensureMonitoring,
        networkReconnectSignal = networkStateMonitor.reconnectSignal,
        tunnelOwner = { identity, deviceId -> tunnel.get().ownsControl(identity, deviceId) },
        onBeforeOpenControl = { identity, deviceId -> controlRouter.get().yieldOnDemand(identity, deviceId) },
    )

    private val mutableEvents = MutableSharedFlow<ExchangeControlEvent>(extraBufferCapacity = EVENT_BUFFER)

    /** Every cast message and `command-request` or `command-result` read on one of these streams or a lent one. */
    val events: SharedFlow<ExchangeControlEvent> = mutableEvents.asSharedFlow()

    private val mutableStreamHealth = MutableStateFlow<Map<String, ExchangeStreamHealth>>(emptyMap())

    /** Live health of each active receive-only control stream, keyed by entry identity. */
    val streamHealth: StateFlow<Map<String, ExchangeStreamHealth>> = mutableStreamHealth.asStateFlow()

    private val sessions = ConcurrentHashMap<String, DeviceExchangeSession>()
    private val lent = ConcurrentHashMap<String, DeviceExchangeSession>()
    private val sessionGates = ConcurrentHashMap<String, ExchangeControlRequestGate>()
    private val lentGates = ConcurrentHashMap<String, ExchangeControlRequestGate>()
    private val managedIdentities = ConcurrentHashMap.newKeySet<String>()
    private val mutableOwnedIdentities = MutableStateFlow<Set<String>>(emptySet())

    /** Identities currently managed by this receiver holder (connecting or connected). */
    val ownedIdentities: StateFlow<Set<String>> = mutableOwnedIdentities.asStateFlow()

    private val mutableLiveDirectories = MutableStateFlow<Map<String, DeviceExchangeDirectory>>(emptyMap())

    /** Latest live directory received on each active receive-only control stream. */
    val liveDirectories: StateFlow<Map<String, DeviceExchangeDirectory>> = mutableLiveDirectories.asStateFlow()

    private val directoryStates = ConcurrentHashMap<String, DeviceExchangeDirectoryState>()
    private val directoryObserverCounts = ConcurrentHashMap<String, AtomicInteger>()
    private val subscribedIdentities = ConcurrentHashMap.newKeySet<String>()
    private val connectedSince = ConcurrentHashMap<String, Long>()
    private val connectedEntries = ConcurrentHashMap<String, DeviceExchangeAccountEntry>()
    private val lentIds = MutableStateFlow<Set<String>>(emptySet())
    private val manualWake = MutableStateFlow(0L)
    private val loopsLock = Any()
    private val activeLoops = mutableMapOf<String, RunningLoop>()

    /**
     * Interrupts any running reconnect backoff across receive-only control streams and resets it to
     * [INITIAL_BACKOFF_MS], so they reopen immediately when the app returns to the foreground (item BM).
     */
    fun wakeReconnect() {
        manualWake.update { it + 1L }
    }

    /** Holds a stream for every entry [entries] lists; returns only when the caller is cancelled. */
    suspend fun run(entries: Flow<List<DeviceExchangeAccountEntry>>) = withContext(ioDispatcher) {
        onLoopStart()
        try {
            entries.collect { wanted ->
                reconcile(this, wanted.associateBy(DeviceExchangeAccountEntry::identity))
            }
        } finally {
            // A blocked read ignores cancellation; closing the socket is what lets each loop end.
            val removed = synchronized(loopsLock) {
                val keys = activeLoops.keys.toList()
                activeLoops.clear()
                keys
            }
            removed.forEach { identity ->
                setManagedIdentity(identity, owned = false)
                release(identity)
                mutableStreamHealth.update { it - identity }
            }
        }
    }

    /** Sends on the stream of [identity], a lent one first; false when there is none or the write failed. */
    fun send(identity: String, envelope: DeviceExchangeEnvelope): Boolean =
        (lent[identity] ?: sessions[identity])?.let { sendQuietly(it, envelope) } ?: false

    /** First live welcomed receive-only or lent stream and its connect epoch millis; null when none is live. */
    fun liveConnection(): Pair<DeviceExchangeAccountEntry, Long>? {
        for ((identity, entry) in connectedEntries) {
            if (sessions.containsKey(identity) || lent.containsKey(identity)) {
                val since = connectedSince[identity] ?: continue
                return entry to since
            }
        }
        return null
    }

    /** Whether the stream [send] would use for [identity] was welcomed with `command` and `sealed` (item GC). */
    fun carriesCommands(identity: String): Boolean =
        DeviceExchangeAccountEntry.carriesCommands((lent[identity] ?: sessions[identity])?.welcome?.features)

    /** Whether the stream [send] would use for [identity] was welcomed with `schedule` and `sealed` (item FQ). */
    fun carriesSchedule(identity: String): Boolean =
        DeviceExchangeAccountEntry.carriesSchedule((lent[identity] ?: sessions[identity])?.welcome?.features)

    /** Whether the stream [send] would use for [identity] was welcomed with `circle` and `sealed` (1.43). */
    fun carriesCircle(identity: String): Boolean =
        DeviceExchangeAccountEntry.carriesCircle((lent[identity] ?: sessions[identity])?.welcome?.features)

    /** True while this holder owns the control stream for [identity] or [deviceId]. */
    fun ownsControl(identity: String, deviceId: String? = null): Boolean = when {
        identity in managedIdentities -> true
        deviceId == null -> false
        else -> {
            val matchesLoop = synchronized(loopsLock) {
                activeLoops.values.any { it.key.deviceId == deviceId }
            }
            matchesLoop || connectedEntries.values.any { it.deviceId == deviceId }
        }
    }

    /** Returns the live control stream or connecting state for [identity]. */
    fun lookupControl(identity: String): LiveControlLookup = lookupControl(identity, null)

    /** Returns the live control stream or connecting state for [identity] or [deviceId]. */
    fun lookupControl(identity: String, deviceId: String?): LiveControlLookup {
        val gate = lentGates[identity] ?: sessionGates[identity] ?: deviceId?.let { id ->
            val matched = connectedEntries.entries.firstOrNull { it.value.deviceId == id }?.key
            matched?.let { lentGates[it] ?: sessionGates[it] }
        }
        return when {
            gate != null -> LiveControlLookup.Live(gate)
            ownsControl(identity, deviceId) -> LiveControlLookup.Connecting
            else -> LiveControlLookup.None
        }
    }

    /** Registers a directory observer for [entry] so its live stream sends `list` and `subscribe`. */
    fun registerDirectoryObserver(entry: DeviceExchangeAccountEntry) {
        val count = directoryObserverCounts.computeIfAbsent(entry.identity) { AtomicInteger(0) }.incrementAndGet()
        val session = lent[entry.identity] ?: sessions[entry.identity]
        if (session != null && count > 0 && subscribedIdentities.add(entry.identity)) {
            sendQuietly(session, LIST)
            sendQuietly(session, SUBSCRIBE)
        }
    }

    /** Unregisters a previously registered directory observer for [identity]. */
    fun unregisterDirectoryObserver(identity: String) {
        val counter = directoryObserverCounts[identity] ?: return
        val next = counter.decrementAndGet()
        if (next <= 0) {
            counter.compareAndSet(next, 0)
        }
    }

    /** Routes an envelope read on a lent directory stream to any pending request gate. */
    fun onLentEnvelope(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope): Boolean =
        lentGates[entry.identity]?.onEnvelope(envelope) == true

    /**
     * Reserves [entry]'s identity for an incoming directory watcher stream before it connects, closing any own
     * stream without `bye` so the two TLS sockets never race on the server (7.3).
     */
    fun reserveLend(identity: String) {
        lentIds.update { it + identity }
        sessionGates.remove(identity)?.close()
        sessions.remove(identity)?.close()
        connectedSince.remove(identity)
        connectedEntries.remove(identity)
    }

    /** Releases a reservation made by [reserveLend] when the watcher failed before calling [lend]. */
    fun cancelLend(identity: String) {
        if (!lent.containsKey(identity)) {
            lentIds.update { it - identity }
        }
    }

    /**
     * Hands ownership of [identity] (and any entry sharing [deviceId]) to the producer tunnel without sending
     * `bye`, because the tunnel will take over the presence on the server (7.3).
     */
    fun relinquish(identity: String, deviceId: String? = null) {
        val toStop = synchronized(loopsLock) {
            val matched = activeLoops.entries.filter { (keyIdentity, running) ->
                keyIdentity == identity || (deviceId != null && running.key.deviceId == deviceId)
            }
            matched.forEach { (keyIdentity, _) -> activeLoops.remove(keyIdentity) }
            matched.map { it.key to it.value.job }
        }
        toStop.forEach { (matchedIdentity, job) ->
            setManagedIdentity(matchedIdentity, owned = false)
            dropWithoutBye(matchedIdentity)
            job.cancel()
        }
        if (toStop.none { it.first == identity }) {
            setManagedIdentity(identity, owned = false)
            dropWithoutBye(identity)
        }
    }

    private fun setManagedIdentity(identity: String, owned: Boolean) {
        if (owned) {
            managedIdentities.add(identity)
            mutableOwnedIdentities.update { it + identity }
        } else {
            managedIdentities.remove(identity)
            mutableOwnedIdentities.update { it - identity }
        }
    }

    private fun dropWithoutBye(identity: String) {
        mutableStreamHealth.update { it - identity }
        subscribedIdentities.remove(identity)
        directoryStates.remove(identity)
        mutableLiveDirectories.update { it - identity }
        sessionGates.remove(identity)?.close()
        sessions.remove(identity)?.close()
        connectedSince.remove(identity)
        connectedEntries.remove(identity)
    }

    /**
     * [session] is [entry]'s control stream for now: this entry's own stream steps aside without a `bye`, because
     * the lent one already replaced it on the server, and reconnects only after [giveBack].
     */
    fun lend(entry: DeviceExchangeAccountEntry, session: DeviceExchangeSession) {
        lent[entry.identity] = session
        lentGates[entry.identity] = ExchangeControlRequestGate(session)
        connectedEntries[entry.identity] = entry
        connectedSince.putIfAbsent(entry.identity, System.currentTimeMillis())
        lentIds.update { it + entry.identity }
        mutableStreamHealth.update { it + (entry.identity to ExchangeStreamHealth.Connected) }
        sessionGates.remove(entry.identity)?.close()
        sessions.remove(entry.identity)?.close()
    }

    fun giveBack(entry: DeviceExchangeAccountEntry, session: DeviceExchangeSession) {
        if (lent.remove(entry.identity, session)) {
            lentGates.remove(entry.identity)?.close()
            lentIds.update { it - entry.identity }
            connectedSince.remove(entry.identity)
            connectedEntries.remove(entry.identity)
        }
    }

    /**
     * An envelope read on a lent stream, or the connect marker of an own one; only the cast and command messages,
     * `notes_changed` and that marker travel on.
     */
    fun deliver(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) {
        if (envelope.type in FORWARDED_TYPES) mutableEvents.tryEmit(ExchangeControlEvent(entry, envelope))
    }

    private fun reconcile(
        scope: CoroutineScope,
        wanted: Map<String, DeviceExchangeAccountEntry>,
    ) {
        val toRelease = mutableListOf<Pair<String, Job>>()
        val toRelinquish = mutableListOf<Pair<String, Job>>()
        synchronized(loopsLock) {
            val iterator = activeLoops.entries.iterator()
            while (iterator.hasNext()) {
                val (identity, running) = iterator.next()
                val target = wanted[identity]
                when {
                    target == null || StreamKey(target) != running.key -> {
                        iterator.remove()
                        toRelease += identity to running.job
                    }
                    tunnelOwner(target.identity, target.deviceId) -> {
                        iterator.remove()
                        toRelinquish += identity to running.job
                    }
                }
            }
            wanted.forEach { (identity, entry) ->
                if (identity !in activeLoops && !tunnelOwner(entry.identity, entry.deviceId)) {
                    setManagedIdentity(identity, owned = true)
                    activeLoops[identity] = RunningLoop(
                        StreamKey(entry),
                        scope.launch(ioDispatcher) { loop(entry) },
                    )
                }
            }
        }
        toRelease.forEach { (identity, job) ->
            setManagedIdentity(identity, owned = false)
            release(identity)
            mutableStreamHealth.update { it - identity }
            job.cancel()
        }
        toRelinquish.forEach { (identity, job) ->
            setManagedIdentity(identity, owned = false)
            dropWithoutBye(identity)
            job.cancel()
        }
    }

    private suspend fun loop(entry: DeviceExchangeAccountEntry) {
        val backoff = ExchangeReconnectBackoff()
        var outcome = Outcome.RETRY
        while (
            currentCoroutineContext().isActive &&
            outcome != Outcome.TERMINAL &&
            outcome != Outcome.OWNED_BY_TUNNEL
        ) {
            lentIds.first { entry.identity !in it }
            if (tunnelOwner(entry.identity, entry.deviceId)) {
                outcome = Outcome.OWNED_BY_TUNNEL
            } else if (!internetAvailable.value) {
                mutableStreamHealth.update {
                    it + (
                        entry.identity to ExchangeStreamHealth.Unreachable(
                            ExchangeLocalFailure(ExchangeMessage.UNREACHABLE_SERVER)
                        )
                        )
                }
                Timber.i("ExchangeReceiverControlStreams: offline, pausing reconnect until network returns")
                internetAvailable.first { it }
                backoff.reset()
                Timber.i("ExchangeReceiverControlStreams: network restored, resuming control stream")
            } else {
                val wakeBefore = wakeToken()
                outcome = attempt(entry)
                // A lent entry or tunnel takeover is not a failure.
                if (shouldPauseAfter(outcome) && internetAvailable.value) {
                    pauseBeforeRetry(outcome, backoff, wakeBefore)
                }
            }
        }
    }

    private suspend fun pauseBeforeRetry(
        outcome: Outcome,
        backoff: ExchangeReconnectBackoff,
        wakeBefore: Long,
    ) {
        when {
            outcome == Outcome.SESSION_REPLACED -> {
                val delayMs = backoff.onSessionReplaced()
                val woken = awaitBackoffOrWake(delayMs, wakeToken())
                if (woken) backoff.reset()
            }
            outcome == Outcome.WELCOMED -> {
                val delayMs = backoff.onDisconnect(ExchangeKeepalivePacer.STABLE_SESSION_MS, null)
                val woken = awaitBackoffOrWake(delayMs, wakeToken())
                if (woken) backoff.reset()
            }
            outcome == Outcome.RETRY && wakeToken() != wakeBefore -> {
                Timber.i("ExchangeReceiverControlStreams: control stream woken during failed attempt, retrying now")
                backoff.reset()
            }
            else -> {
                val delayMs = backoff.onDisconnect(0L, null)
                val sinceToken = if (outcome == Outcome.SHORT_WELCOMED) wakeToken() else wakeBefore
                val woken = awaitBackoffOrWake(delayMs, sinceToken)
                if (woken) backoff.reset()
            }
        }
    }

    private fun wakeToken(): Long = manualWake.value + networkReconnectSignal.value

    // End backoff early if connectivity drops (so the outer loop pauses until online) or if a foreground/network
    // wake arrives (so backoff resets and the stream reopens immediately).
    private suspend fun awaitBackoffOrWake(backoffMs: Long, sinceToken: Long): Boolean {
        val woken = withTimeoutOrNull(backoffMs) {
            merge(
                internetAvailable.filter { !it }.map { false },
                manualWake.combine(networkReconnectSignal) { manual, net -> manual + net }
                    .filter { it != sinceToken }
                    .map { true },
            ).first()
        }
        if (woken == true) {
            Timber.i("ExchangeReceiverControlStreams: backoff interrupted by foreground/network wake, reopening now")
        }
        return woken == true
    }

    private fun shouldPauseAfter(outcome: Outcome): Boolean =
        outcome != Outcome.TERMINAL && outcome != Outcome.LENT && outcome != Outcome.OWNED_BY_TUNNEL

    private suspend fun attempt(entry: DeviceExchangeAccountEntry): Outcome =
        if (tunnelOwner(entry.identity, entry.deviceId)) {
            Outcome.OWNED_BY_TUNNEL
        } else {
            openAndServe(entry)
        }

    private suspend fun openAndServe(entry: DeviceExchangeAccountEntry): Outcome = try {
        onBeforeOpenControl(entry.identity, entry.deviceId)
        val session = client.openAuthenticated(entry, ExchangeKeepalivePacer.FOREGROUND_PROPOSED_SECONDS)
        // Released while the connect was in flight: the read below would otherwise block on a stream nobody wants.
        if (!currentCoroutineContext().isActive) {
            session.close()
            Outcome.TERMINAL
        } else {
            serve(entry, session)
        }
    } catch (e: IOException) {
        openOutcome(entry.identity, e)
    }

    private fun openOutcome(identity: String, failure: IOException): Outcome = when (failure) {
        is DeviceExchangeNotEnrolledException -> {
            mutableStreamHealth.update {
                it + (identity to ExchangeStreamHealth.Refused(ExchangeMessage.REASON_NOT_ENROLLED))
            }
            Outcome.TERMINAL
        }
        is DeviceExchangeRefusedException -> {
            Timber.w("ExchangeReceiverControlStreams: refused (%s)", failure.reason)
            mutableStreamHealth.update { it + (identity to ExchangeStreamHealth.Refused(failure.reason)) }
            if (failure.reason in PERMANENT_REFUSALS) Outcome.TERMINAL else Outcome.RETRY
        }
        is ExchangeCertificateUntrustedException, is ExchangeCertificateChangedException -> {
            Timber.w(failure, "ExchangeReceiverControlStreams: certificate refused")
            mutableStreamHealth.update { it + (identity to ExchangeStreamHealth.CertificateChanged) }
            Outcome.TERMINAL
        }
        else -> {
            if (failure.isExpectedOfflineIo()) {
                Timber.i(
                    "ExchangeReceiverControlStreams: exchange server unreachable (%s: %s)",
                    failure.javaClass.simpleName,
                    failure.message,
                )
            } else {
                Timber.i(failure, "ExchangeReceiverControlStreams: exchange server unreachable")
            }
            mutableStreamHealth.update {
                it + (identity to ExchangeStreamHealth.Unreachable(ExchangeLocalFailureClassifier.of(failure)))
            }
            Outcome.RETRY
        }
    }

    private suspend fun serve(entry: DeviceExchangeAccountEntry, session: DeviceExchangeSession): Outcome {
        // Register before the check: lend() records the id before it removes the session, so whichever of the two
        // runs second sees the other and the entry never keeps two streams.
        sessions[entry.identity] = session
        return when {
            tunnelOwner(entry.identity, entry.deviceId) -> stepAside(entry, session, Outcome.OWNED_BY_TUNNEL)
            entry.identity in lentIds.value -> stepAside(entry, session, Outcome.LENT)
            else -> serveRegistered(entry, session)
        }
    }

    // No `bye`: it would drop the presence the lent or tunnel stream now holds on the server (7.3).
    private fun stepAside(
        entry: DeviceExchangeAccountEntry,
        session: DeviceExchangeSession,
        outcome: Outcome,
    ): Outcome {
        sessions.remove(entry.identity, session)
        session.close()
        return outcome
    }

    private suspend fun serveRegistered(entry: DeviceExchangeAccountEntry, session: DeviceExchangeSession): Outcome =
        coroutineScope {
            val intervalMs = (session.welcome.keepaliveSeconds ?: ExchangeKeepalivePacer.FOREGROUND_PROPOSED_SECONDS)
                .toLong() * MILLIS_PER_SECOND
            val pacer = ExchangeKeepalivePacer(intervalMs, clock)
            val gate = ExchangeControlRequestGate(session)
            var keepalive: Job? = null
            var offlineWatch: Job? = null
            val outcome = try {
                // Server enforces FirstFrameTimeout after welcome and counts a device online from the first envelope.
                if (!sendQuietly(session, KEEPALIVE)) {
                    Outcome.SHORT_WELCOMED
                } else {
                    val wantDirectory = shouldSubscribeToDirectory(session.welcome) ||
                        (directoryObserverCounts[entry.identity]?.get() ?: 0) > 0
                    if (wantDirectory && subscribedIdentities.add(entry.identity)) {
                        sendQuietly(session, LIST)
                        sendQuietly(session, SUBSCRIBE)
                    }
                    keepalive = launch { keepalive(session, pacer) }
                    offlineWatch = launchInternetLossWatch(this, entry, session)
                    sessionGates[entry.identity] = gate
                    connectedEntries[entry.identity] = entry
                    connectedSince[entry.identity] = System.currentTimeMillis()
                    mutableStreamHealth.update { it + (entry.identity to ExchangeStreamHealth.Connected) }
                    // DEVICE-EXCHANGE 1.13 item FM: a connected entry is a moment the notes sync runs; no envelope of
                    // the stream says so, so the welcome marker does.
                    deliver(entry, DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_WELCOME))
                    receiveAll(entry, session, pacer, gate)
                }
            } finally {
                offlineWatch?.cancel()
                keepalive?.cancel()
                subscribedIdentities.remove(entry.identity)
                directoryStates.remove(entry.identity)
                mutableLiveDirectories.update { it - entry.identity }
                sessionGates.remove(entry.identity, gate)
                gate.close()
                sessions.remove(entry.identity, session)
                connectedSince.remove(entry.identity)
                connectedEntries.remove(entry.identity)
                session.close()
            }
            if (pacer.ended && currentCoroutineContext().isActive) {
                mutableStreamHealth.update {
                    it + (
                        entry.identity to ExchangeStreamHealth.Unreachable(
                            ExchangeLocalFailure(ExchangeMessage.UNREACHABLE_SERVER)
                        )
                        )
                }
            }
            if (entry.identity in lentIds.value) {
                Outcome.LENT
            } else if (tunnelOwner(entry.identity, entry.deviceId)) {
                Outcome.OWNED_BY_TUNNEL
            } else if (outcome == Outcome.WELCOMED && !pacer.isStableSession(session.welcome.keepaliveSeconds)) {
                Outcome.SHORT_WELCOMED
            } else {
                outcome
            }
        }

    // Blocking reads; closing the session from release(), lend() or the keepalive is what ends this loop.
    private fun receiveAll(
        entry: DeviceExchangeAccountEntry,
        session: DeviceExchangeSession,
        pacer: ExchangeKeepalivePacer,
        gate: ExchangeControlRequestGate,
    ): Outcome {
        var outcome = Outcome.WELCOMED
        try {
            var envelope = session.receive()
            while (envelope != null) {
                pacer.heard()
                if (envelope.type == DeviceExchangeEnvelope.TYPE_SESSION_REPLACED) {
                    Timber.i("ExchangeReceiverControlStreams: session replaced by another copy")
                    mutableStreamHealth.update { it + (entry.identity to ExchangeStreamHealth.SessionReplaced) }
                    outcome = Outcome.SESSION_REPLACED
                    break
                }
                val refusedOutcome = if (envelope.type == DeviceExchangeEnvelope.TYPE_REFUSED) {
                    onRefused(entry, envelope, gate)
                } else {
                    updateDirectoryState(
                        identity = entry.identity,
                        session = session,
                        envelope = envelope,
                        directoryStates = directoryStates,
                        liveDirectories = mutableLiveDirectories,
                        listEnvelope = LIST,
                    )
                    if (!gate.onEnvelope(envelope)) deliver(entry, envelope)
                    null
                }
                if (refusedOutcome != null) {
                    outcome = refusedOutcome
                    envelope = null
                } else {
                    envelope = session.receive()
                }
            }
        } catch (e: IOException) {
            if (e.isExpectedOfflineIo()) {
                Timber.i(
                    "ExchangeReceiverControlStreams: control stream ended (%s: %s)",
                    e.javaClass.simpleName,
                    e.message,
                )
            } else {
                Timber.i(e, "ExchangeReceiverControlStreams: control stream ended")
            }
        }
        return outcome
    }

    private fun onRefused(
        entry: DeviceExchangeAccountEntry,
        envelope: DeviceExchangeEnvelope,
        gate: ExchangeControlRequestGate,
    ): Outcome? {
        if (gate.onEnvelope(envelope)) return null
        val reason = envelope.string(DeviceExchangeEnvelope.KEY_REASON)
        Timber.w("ExchangeReceiverControlStreams: stream refused (%s)", reason)
        mutableStreamHealth.update {
            it + (
                entry.identity to ExchangeStreamHealth.Refused(
                    reason ?: DeviceExchangeAccountClient.REASON_UNKNOWN
                )
                )
        }
        return if (reason in PERMANENT_REFUSALS) Outcome.TERMINAL else Outcome.WELCOMED
    }

    // Closes a blocked internet-routed socket immediately when all internet transports vanish; LAN routes stay open.
    private fun launchInternetLossWatch(
        scope: CoroutineScope,
        entry: DeviceExchangeAccountEntry,
        session: DeviceExchangeSession,
    ): Job? = if (ExchangeCheckLadder.routeOf(entry.host) == ExchangeCheckRoute.INTERNET) {
        scope.launch {
            internetAvailable.first { !it }
            Timber.i("ExchangeReceiverControlStreams: internet lost on live stream, closing socket")
            session.close()
        }
    } else {
        null
    }

    // Paced in real time (ExchangeKeepalivePacer): the server's window of three intervals runs while the CPU
    // sleeps (7.3).
    private suspend fun keepalive(session: DeviceExchangeSession, pacer: ExchangeKeepalivePacer) {
        pacer.pace { sendQuietly(session, KEEPALIVE) }
        Timber.i("ExchangeReceiverControlStreams: keepalive window missed or write failed")
        session.close()
    }

    private fun release(identity: String) {
        mutableStreamHealth.update { it - identity }
        subscribedIdentities.remove(identity)
        directoryStates.remove(identity)
        mutableLiveDirectories.update { it - identity }
        sessionGates.remove(identity)?.close()
        val session = sessions.remove(identity) ?: return
        connectedSince.remove(identity)
        connectedEntries.remove(identity)
        sendQuietly(session, BYE)
        session.close()
    }

    // What reaches the server: an entry whose welcome merely refreshed a remembered field keeps its stream.
    private data class StreamKey(val identity: String, val deviceId: String, val pinnedCertificate: String?) {
        constructor(entry: DeviceExchangeAccountEntry) : this(entry.identity, entry.deviceId, entry.pinnedCertificate)
    }

    private class RunningLoop(val key: StreamKey, val job: Job)

    private enum class Outcome { WELCOMED, SHORT_WELCOMED, SESSION_REPLACED, RETRY, TERMINAL, LENT, OWNED_BY_TUNNEL }

    private companion object {
        private val ALWAYS_ONLINE: StateFlow<Boolean> = MutableStateFlow(true)
        private val NO_SIGNAL: StateFlow<Long> = MutableStateFlow(0L)
        const val INITIAL_BACKOFF_MS = 2_000L
        const val MAX_BACKOFF_MS = 120_000L
        const val MILLIS_PER_SECOND = 1_000L
        const val EVENT_BUFFER = 16

        // The welcome is the connect marker serveRegistered emits itself; the real one is read before any loop here.
        val FORWARDED_TYPES = setOf(
            DeviceExchangeEnvelope.TYPE_CAST_OFFER,
            DeviceExchangeEnvelope.TYPE_CAST_STOP,
            DeviceExchangeEnvelope.TYPE_CAST_RESULT,
            DeviceExchangeEnvelope.TYPE_CHANGED,
            ExchangeNotesEnvelopes.TYPE_NOTES_CHANGED,
            DeviceExchangeEnvelope.TYPE_WELCOME,
            DeviceExchangeEnvelope.TYPE_COMMAND_REQUEST,
            DeviceExchangeEnvelope.TYPE_COMMAND_RESULT,
            DeviceExchangeEnvelope.TYPE_SCHEDULE_REQUEST,
            DeviceExchangeEnvelope.TYPE_SCHEDULE_RESULT,
            DeviceExchangeEnvelope.TYPE_TICKET_ARRIVED,
            DeviceExchangeEnvelope.TYPE_FILE_ARRIVED,
            DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_ARRIVED,
            DeviceExchangeEnvelope.TYPE_CIRCLE_JOIN_REQUEST,
            DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_START,
            DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_ACCEPT,
            DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_REVEAL,
            DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_ABORT,
        )
        val KEEPALIVE = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_KEEPALIVE)
        val LIST = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_LIST)
        val SUBSCRIBE = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_SUBSCRIBE)
        val BYE = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_BYE)
        val PERMANENT_REFUSALS = setOf(
            DeviceExchangeEnvelope.REASON_BAD_CREDENTIALS,
            DeviceExchangeEnvelope.REASON_DEVICE_REVOKED,
            DeviceExchangeEnvelope.REASON_TLS_REQUIRED,
            DeviceExchangeEnvelope.REASON_VERSION_UNSUPPORTED,
            DeviceExchangeEnvelope.REASON_ID_COLLISION,
        )
    }
}

private fun sendQuietly(session: DeviceExchangeSession, envelope: DeviceExchangeEnvelope): Boolean = try {
    session.send(envelope)
    true
} catch (e: IOException) {
    Timber.i(e, "ExchangeReceiverControlStreams: %s write failed", envelope.type)
    false
}

// Subscribe to directory changes on notes or circle sealed member entries for resealing and member refresh.
private fun shouldSubscribeToDirectory(welcome: DeviceExchangeWelcome): Boolean =
    (
        DeviceExchangeAccountEntry.FEATURE_NOTES in welcome.features ||
            DeviceExchangeAccountEntry.FEATURE_CIRCLE in welcome.features
        ) &&
        DeviceExchangeAccountEntry.FEATURE_SEALED in welcome.features &&
        welcome.accountKind != DeviceExchangeAccountEntry.ACCOUNT_KIND_GUEST

private fun updateDirectoryState(
    identity: String,
    session: DeviceExchangeSession,
    envelope: DeviceExchangeEnvelope,
    directoryStates: ConcurrentHashMap<String, DeviceExchangeDirectoryState>,
    liveDirectories: MutableStateFlow<Map<String, DeviceExchangeDirectory>>,
    listEnvelope: DeviceExchangeEnvelope,
) {
    if (envelope.type == DeviceExchangeEnvelope.TYPE_DIRECTORY) {
        val state = DeviceExchangeDirectoryState.of(DeviceExchangeDirectory.from(envelope))
        directoryStates[identity] = state
        liveDirectories.update { it + (identity to state.directory) }
    } else if (envelope.type == DeviceExchangeEnvelope.TYPE_CHANGED) {
        val held = directoryStates[identity] ?: return
        when (val outcome = held.apply(DeviceExchangeChanged.from(envelope))) {
            is DeviceExchangeDirectoryState.Outcome.Applied -> {
                directoryStates[identity] = outcome.state
                liveDirectories.update { it + (identity to outcome.state.directory) }
            }
            DeviceExchangeDirectoryState.Outcome.Gap -> sendQuietly(session, listEnvelope)
            DeviceExchangeDirectoryState.Outcome.Stale -> Unit
        }
    }
}
