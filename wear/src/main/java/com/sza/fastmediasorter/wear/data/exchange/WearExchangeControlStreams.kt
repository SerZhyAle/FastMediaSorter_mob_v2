package com.sza.fastmediasorter.wear.data.exchange

import com.sza.fastmediasorter.wear.domain.model.WearExchangeMessage
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/** A control stream that is up; a new [generation] for the same entry means it reconnected. */
data class WearExchangeLiveStream(
    val identity: String,
    val generation: Long,
    val publicEndpoint: String?,
    val welcome: WearExchangeWelcome? = null,
)

/** One envelope the server sent on the control stream of the entry named by [identity]. */
data class WearExchangeControlEvent(val identity: String, val envelope: WearExchangeEnvelope)

/**
 * The watch's control streams (contract DEVICE-EXCHANGE 7.3): one per exchange entry while [run]'s `wanted` says
 * so, because a cast can arrive on any of them and a broadcast is announced on the outgoing one. Each stream sends
 * a keepalive every interval, closes after a missed window and reconnects with a growing pause; a missing token or
 * a permanent refusal ends it until the entry changes. Releasing a stream says `bye`, so the device goes offline
 * at once instead of after the window.
 */
@Singleton
class WearExchangeControlStreams internal constructor(
    private val store: WearExchangeEntryStore,
    private val opener: WearExchangeSessionOpener,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
    private val newBackoff: () -> WearExchangeReconnectBackoff = { WearExchangeReconnectBackoff() },
) {

    @Inject
    constructor(
        store: WearExchangeEntryStore,
        opener: WearExchangeSessionOpener,
    ) : this(store = store, opener = opener, ioDispatcher = Dispatchers.IO)

    private val mutableEvents = MutableSharedFlow<WearExchangeControlEvent>(extraBufferCapacity = EVENT_BUFFER)
    val events: SharedFlow<WearExchangeControlEvent> = mutableEvents.asSharedFlow()

    private val mutableLive = MutableStateFlow<Map<String, WearExchangeLiveStream>>(emptyMap())
    val live: StateFlow<Map<String, WearExchangeLiveStream>> = mutableLive.asStateFlow()

    private val mutableFailures = MutableStateFlow<Map<String, WearExchangeMessage>>(emptyMap())

    /** The last failure of each entry's stream, cleared once it is served again; the account list shows it. */
    val failures: StateFlow<Map<String, WearExchangeMessage>> = mutableFailures.asStateFlow()

    private val sessions = ConcurrentHashMap<String, WearExchangeSession>()
    private val generations = AtomicLong()
    private val restarts = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** Clears any recorded failure for [identity] and forces its control loop to start again. */
    fun restart(identity: String) {
        mutableFailures.update { it - identity }
        restarts.update { current ->
            current + (identity to (current[identity] ?: INITIAL_RESTART_TOKEN) + RESTART_TOKEN_STEP)
        }
    }

    /** Holds a stream for every entry while [wanted] is true; returns only when the caller is cancelled. */
    suspend fun run(wanted: Flow<Boolean>) = coroutineScope {
        val loops = mutableMapOf<String, RunningLoop>()
        try {
            combine(wanted, store.entries, restarts) { isWanted, entries, restartTokens ->
                val storedIdentities = entries.mapTo(HashSet()) { it.identity }
                val active = if (isWanted) entries else emptyList()
                ReconcileSnapshot(storedIdentities, active.associateBy(WearExchangeEntry::identity), restartTokens)
            }.collect { snapshot ->
                mutableFailures.update { current -> current.filterKeys { it in snapshot.storedIdentities } }
                reconcile(this, loops, snapshot.wantedEntries, snapshot.restartTokens)
            }
        } finally {
            // A blocked read ignores cancellation; closing the socket is what lets each loop end.
            loops.keys.forEach(::release)
        }
    }

    /** Sends on the live stream of [identity] off the caller's thread; false when none is up or the write failed. */
    suspend fun send(identity: String, envelope: WearExchangeEnvelope): Boolean =
        sessions[identity]?.let { withContext(ioDispatcher) { sendQuietly(it, envelope) } } ?: false

    // Neither the outgoing mark nor the marks choice is a connection property: moving one must not drop the stream
    // a cast may be on.
    private fun WearExchangeEntry.connectionOnly() = copy(outgoing = false, marksSync = false)

    private fun reconcile(
        scope: CoroutineScope,
        loops: MutableMap<String, RunningLoop>,
        wantedEntries: Map<String, WearExchangeEntry>,
        restartTokens: Map<String, Long>,
    ) {
        loops.entries.removeAll { (identity, running) ->
            val restartToken = restartTokens[identity] ?: INITIAL_RESTART_TOKEN
            val stale = wantedEntries[identity]?.connectionOnly() != running.entry.connectionOnly() ||
                restartToken != running.restartToken
            if (stale) {
                release(identity)
                running.job.cancel()
            }
            stale
        }
        wantedEntries.forEach { (identity, entry) ->
            if (identity !in loops) {
                val restartToken = restartTokens[identity] ?: INITIAL_RESTART_TOKEN
                val job = scope.launch(ioDispatcher) { loop(entry, restartToken) }
                loops[identity] = RunningLoop(entry, restartToken, job)
            }
        }
    }

    private suspend fun loop(entry: WearExchangeEntry, restartToken: Long) {
        val backoff = newBackoff()
        var outcome = Outcome.RETRY
        while (currentCoroutineContext().isActive && outcome != Outcome.TERMINAL) {
            outcome = attempt(entry, restartToken)
            if (outcome != Outcome.TERMINAL) {
                val delayMs = when (outcome) {
                    Outcome.SESSION_REPLACED -> backoff.onSessionReplaced()
                    Outcome.WELCOMED -> backoff.onDisconnect(WearExchangeKeepalive.STABLE_SESSION_MS, null)
                    Outcome.SHORT_WELCOMED, Outcome.RETRY -> backoff.onDisconnect(0L, null)
                    Outcome.TERMINAL -> 0L
                }
                if (delayMs > 0L) delay(delayMs)
            }
        }
    }

    private suspend fun attempt(entry: WearExchangeEntry, restartToken: Long): Outcome {
        val session = try {
            opener.open(entry, WearExchangeKeepalive.KEEPALIVE_SECONDS, WearExchangeConnector.NO_READ_TIMEOUT)
        } catch (e: IOException) {
            return if (currentCoroutineContext().isActive) {
                openFailure(entry.identity, restartToken, e)
            } else {
                Outcome.TERMINAL
            }
        }
        // Released while the connect was in flight: the read below would otherwise block on a stream nobody wants.
        if (!currentCoroutineContext().isActive) session.close()
        return serve(entry.identity, session)
    }

    private fun openFailure(identity: String, restartToken: Long, failure: IOException): Outcome {
        val message = WearExchangeFailureClassifier.of(failure)
        val currentToken = restarts.value[identity] ?: INITIAL_RESTART_TOKEN
        if (currentToken == restartToken) {
            mutableFailures.update { it + (identity to message) }
        }
        Timber.i("WearExchangeControlStreams: stream did not open, code=%s", message.code)
        return openOutcome(failure)
    }

    private fun openOutcome(failure: IOException): Outcome = when (failure) {
        is WearExchangeNotEnrolledException -> Outcome.TERMINAL
        is WearExchangeRefusedException -> {
            Timber.w("WearExchangeControlStreams: refused (%s)", failure.reason)
            if (failure.reason in WearExchangeKeepalive.PERMANENT_REFUSALS) Outcome.TERMINAL else Outcome.RETRY
        }
        is WearExchangeCertificateUntrustedException, is WearExchangeCertificateChangedException -> {
            Timber.w(failure, "WearExchangeControlStreams: certificate refused")
            Outcome.TERMINAL
        }
        else -> {
            Timber.i(failure, "WearExchangeControlStreams: exchange server unreachable")
            Outcome.RETRY
        }
    }

    private suspend fun serve(identity: String, session: WearExchangeSession): Outcome = coroutineScope {
        val startedAt = clock()
        val lastHeard = AtomicLong(startedAt)
        val intervalMs = WearExchangeKeepalive.intervalMs(session.welcome.keepaliveSeconds)
        val generation = generations.incrementAndGet()
        sessions[identity] = session
        var keepalive: Job? = null
        var sessionReplaced = false
        try {
            // Server enforces FirstFrameTimeout after welcome and counts a device online from the first envelope.
            if (sendQuietly(session, KEEPALIVE)) {
                val stream =
                    WearExchangeLiveStream(identity, generation, session.welcome.publicEndpoint, session.welcome)
                mutableLive.update { it + (identity to stream) }
                mutableFailures.update { it - identity }
                keepalive = launch { keepalive(session, intervalMs, lastHeard) }
                sessionReplaced = receiveAll(identity, session, lastHeard)
            }
        } finally {
            keepalive?.cancel()
            sessions.remove(identity, session)
            mutableLive.update { current ->
                if (current[identity]?.generation == generation) current - identity else current
            }
            session.close()
        }
        val livedMs = clock() - startedAt
        when {
            sessionReplaced -> Outcome.SESSION_REPLACED
            WearExchangeKeepalive.isStableSession(livedMs, session.welcome.keepaliveSeconds) -> Outcome.WELCOMED
            else -> Outcome.SHORT_WELCOMED
        }
    }

    // Blocking reads; closing the session from release() or the keepalive is what ends this loop.
    private fun receiveAll(identity: String, session: WearExchangeSession, lastHeard: AtomicLong): Boolean {
        var sessionReplaced = false
        try {
            var envelope = session.receive()
            while (envelope != null) {
                lastHeard.set(clock())
                if (envelope.type == WearExchangeEnvelope.TYPE_SESSION_REPLACED) {
                    Timber.i("WearExchangeControlStreams: session replaced by another copy")
                    sessionReplaced = true
                    break
                }
                if (envelope.type != WearExchangeEnvelope.TYPE_KEEPALIVE) {
                    mutableEvents.tryEmit(WearExchangeControlEvent(identity, envelope))
                }
                envelope = session.receive()
            }
        } catch (e: IOException) {
            Timber.i(e, "WearExchangeControlStreams: control stream ended")
        }
        return sessionReplaced
    }

    private suspend fun keepalive(session: WearExchangeSession, intervalMs: Long, lastHeard: AtomicLong) {
        var alive = true
        while (alive) {
            delay(intervalMs)
            val silentForMs = clock() - lastHeard.get()
            alive = !WearExchangeKeepalive.isDead(silentForMs, intervalMs) && sendQuietly(session, KEEPALIVE)
        }
        Timber.i("WearExchangeControlStreams: keepalive window missed or write failed")
        session.close()
    }

    private fun release(identity: String) {
        val session = sessions.remove(identity) ?: return
        sendQuietly(session, BYE)
        session.close()
    }

    private fun sendQuietly(session: WearExchangeSession, envelope: WearExchangeEnvelope): Boolean = try {
        session.send(envelope)
        true
    } catch (e: IOException) {
        Timber.i(e, "WearExchangeControlStreams: %s write failed", envelope.type)
        false
    }

    private data class RunningLoop(val entry: WearExchangeEntry, val restartToken: Long, val job: Job)

    private data class ReconcileSnapshot(
        val storedIdentities: Set<String>,
        val wantedEntries: Map<String, WearExchangeEntry>,
        val restartTokens: Map<String, Long>,
    )

    private enum class Outcome { WELCOMED, SHORT_WELCOMED, SESSION_REPLACED, RETRY, TERMINAL }

    private companion object {
        const val EVENT_BUFFER = 16
        const val INITIAL_RESTART_TOKEN = 0L
        const val RESTART_TOKEN_STEP = 1L
        val KEEPALIVE = WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_KEEPALIVE)
        val BYE = WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_BYE)
    }
}
