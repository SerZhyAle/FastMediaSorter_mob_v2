package com.sza.fastmediasorter.data.remote.exchange

import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeWelcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Authenticated live control stream capable of serving serialized request/response frames
 * per DEVICE-EXCHANGE item EF without opening a competing TLS connection.
 */
interface LiveControlStream {
    val welcome: DeviceExchangeWelcome

    suspend fun request(
        envelope: DeviceExchangeEnvelope,
        expectedTypes: Set<String>,
        timeoutMs: Long = ExchangeControlRequestGate.DEFAULT_TIMEOUT_MS,
    ): DeviceExchangeEnvelope

    /** Sends a fire-and-forget control envelope (such as `revoke`) on the shared stream. */
    suspend fun sendOnly(envelope: DeviceExchangeEnvelope) {
        request(envelope, emptySet())
    }
}

/** Availability of a device's persistent control stream for a given account entry identity. */
sealed interface LiveControlLookup {
    data class Live(val stream: LiveControlStream) : LiveControlLookup
    data object Connecting : LiveControlLookup
    data object None : LiveControlLookup
}

/** Looks up the active control stream (if any) for an account entry identity. */
fun interface ExchangeLiveControlAccess {
    fun lookup(identity: String): LiveControlLookup

    fun lookup(identity: String, deviceId: String?): LiveControlLookup = lookup(identity)

    /**
     * Runs [block] on the shared control stream for [entry] when available. Default implementation
     * keeps standalone test fakes working without a shared on-demand pool.
     */
    suspend fun <T> withControlStream(
        entry: DeviceExchangeAccountEntry,
        fallbackOpen: suspend () -> DeviceExchangeSession,
        block: suspend (LiveControlStream) -> T,
    ): T = when (val control = lookup(entry.identity, entry.deviceId)) {
        is LiveControlLookup.Live -> block(control.stream)
        LiveControlLookup.Connecting ->
            throw IOException("exchange control stream is connecting; deferring request")
        LiveControlLookup.None -> {
            val session = fallbackOpen()
            session.use {
                coroutineScope {
                    val closeOnCancel = launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            session.close()
                        }
                    }
                    try {
                        block(StandaloneLiveControlStream(session))
                    } finally {
                        closeOnCancel.cancel()
                    }
                }
            }
        }
    }

    companion object {
        val NONE = ExchangeLiveControlAccess { LiveControlLookup.None }
    }
}

/**
 * Serializes answered control-stream requests on a single [DeviceExchangeSession] per DEVICE-EXCHANGE
 * item EF: at most one request is in flight at a time, and non-fatal `refused` frames answer that
 * request without tearing down the control stream.
 */
class ExchangeControlRequestGate(
    private val session: DeviceExchangeSession,
) : LiveControlStream {

    override val welcome: DeviceExchangeWelcome
        get() = session.welcome

    private val requestLock = Mutex()
    private val active = AtomicReference<Pending?>(null)

    @Volatile
    private var closed = false

    val isClosed: Boolean
        get() = closed

    override suspend fun sendOnly(envelope: DeviceExchangeEnvelope) = requestLock.withLock {
        if (closed) throw IOException("live control stream is closed")
        session.send(envelope)
    }

    override suspend fun request(
        envelope: DeviceExchangeEnvelope,
        expectedTypes: Set<String>,
        timeoutMs: Long,
    ): DeviceExchangeEnvelope = requestLock.withLock {
        if (closed) throw IOException("live control stream is closed")
        val pending = Pending(expectedTypes)
        active.set(pending)
        try {
            if (closed) throw IOException("live control stream is closed")
            session.send(envelope)
            withTimeoutOrNull(timeoutMs) { pending.deferred.await() }
                ?: throw IOException("live control request timed out (${envelope.type})")
        } finally {
            active.compareAndSet(pending, null)
        }
    }

    /**
     * Routes an incoming control-stream [envelope] to the active in-flight request if it matches.
     * Session-fatal refusals are never swallowed so the stream owner still handles revocation/sign-out.
     */
    fun onEnvelope(envelope: DeviceExchangeEnvelope): Boolean {
        val fatalRefusal = envelope.type == DeviceExchangeEnvelope.TYPE_REFUSED &&
            envelope.string(DeviceExchangeEnvelope.KEY_REASON) in SESSION_FATAL_REFUSALS
        val pending = if (fatalRefusal) null else active.get()
        val matches = pending != null &&
            (envelope.type in pending.expectedTypes || envelope.type == DeviceExchangeEnvelope.TYPE_REFUSED)
        val delivered = matches && active.compareAndSet(pending, null)
        if (delivered) pending.deferred.complete(envelope)
        return delivered
    }

    /** Fails any in-flight request immediately when the underlying control stream closes. */
    fun close() {
        closed = true
        active.getAndSet(null)?.deferred?.completeExceptionally(IOException("live control stream closed"))
    }

    private class Pending(
        val expectedTypes: Set<String>,
        val deferred: CompletableDeferred<DeviceExchangeEnvelope> = CompletableDeferred(),
    )

    companion object {
        const val DEFAULT_TIMEOUT_MS = 15_000L

        val SESSION_FATAL_REFUSALS = setOf(
            DeviceExchangeEnvelope.REASON_DEVICE_REVOKED,
            DeviceExchangeEnvelope.REASON_SIGNED_OUT,
            DeviceExchangeEnvelope.REASON_BAD_CREDENTIALS,
            DeviceExchangeEnvelope.REASON_TLS_REQUIRED,
            DeviceExchangeEnvelope.REASON_VERSION_UNSUPPORTED,
        )
    }
}

/**
 * Adapts a standalone [DeviceExchangeSession] to [LiveControlStream] for callers that open their own
 * authenticated stream when no persistent control stream is live.
 */
internal class StandaloneLiveControlStream(
    private val session: DeviceExchangeSession,
) : LiveControlStream {

    override val welcome: DeviceExchangeWelcome
        get() = session.welcome

    override suspend fun sendOnly(envelope: DeviceExchangeEnvelope) {
        session.send(envelope)
    }

    override suspend fun request(
        envelope: DeviceExchangeEnvelope,
        expectedTypes: Set<String>,
        timeoutMs: Long,
    ): DeviceExchangeEnvelope {
        session.send(envelope)
        var answer = session.receive()
        var skipped = 0
        while (answer != null && answer.type !in expectedTypes && skipped < MAX_UNRELATED_ENVELOPES) {
            answer = session.receive()
            skipped++
        }
        return answer ?: throw DeviceExchangeWireException("${envelope.type} was not answered")
    }

    private companion object {
        const val MAX_UNRELATED_ENVELOPES = 8
    }
}

/**
 * Resolves the single shared control stream for an account entry across the receiver-only stream
 * holder ([ExchangeReceiverControlStreams]), the producer tunnel ([SftpServerTunnelManager]), and
 * the ref-counted [ExchangeOnDemandControlPool] (DEVICE-EXCHANGE 1.53 item JS).
 */
@Singleton
class ExchangeLiveControlRouter @Inject constructor(
    private val tunnel: SftpServerTunnelManager,
    private val receivers: ExchangeReceiverControlStreams,
    @IoDispatcher ioDispatcher: CoroutineDispatcher,
) : ExchangeLiveControlAccess {

    private val onDemandPool = ExchangeOnDemandControlPool(ioDispatcher, receivers::deliver)

    override fun lookup(identity: String): LiveControlLookup = lookup(identity, null)

    override fun lookup(identity: String, deviceId: String?): LiveControlLookup {
        val persistent = lookupPersistent(identity, deviceId)
        val pooled = onDemandPool.lookup(identity, deviceId)
        return when {
            persistent is LiveControlLookup.Live -> persistent
            pooled is LiveControlLookup.Live -> pooled
            persistent is LiveControlLookup.Connecting -> persistent
            else -> LiveControlLookup.None
        }
    }

    /** Closes any on-demand control stream for [identity] or [deviceId] without sending `bye`. */
    suspend fun yieldOnDemand(identity: String, deviceId: String?) {
        onDemandPool.yieldForPersistent(identity, deviceId)
    }

    override suspend fun <T> withControlStream(
        entry: DeviceExchangeAccountEntry,
        fallbackOpen: suspend () -> DeviceExchangeSession,
        block: suspend (LiveControlStream) -> T,
    ): T {
        val persistent = lookupPersistent(entry.identity, entry.deviceId)
        if (persistent is LiveControlLookup.Live) {
            return block(persistent.stream)
        }
        return onDemandPool.withSharedSession(
            entry = entry,
            persistentLookup = { awaitPersistentReady(entry) },
            openSession = fallbackOpen,
            block = block,
        )
    }

    private fun lookupPersistent(identity: String, deviceId: String?): LiveControlLookup {
        val fromReceiver = receivers.lookupControl(identity, deviceId)
        val fromTunnel = tunnel.lookupControl(identity, deviceId)
        return when {
            fromReceiver is LiveControlLookup.Live -> fromReceiver
            fromTunnel is LiveControlLookup.Live -> fromTunnel
            fromReceiver is LiveControlLookup.Connecting || fromTunnel is LiveControlLookup.Connecting ->
                LiveControlLookup.Connecting
            else -> LiveControlLookup.None
        }
    }

    private suspend fun awaitPersistentReady(entry: DeviceExchangeAccountEntry): LiveControlLookup {
        var current = lookupPersistent(entry.identity, entry.deviceId)
        var attempt = 0
        while (current == LiveControlLookup.Connecting && attempt < CONNECTING_WAIT_ATTEMPTS) {
            delay(CONNECTING_POLL_MS)
            attempt++
            current = lookupPersistent(entry.identity, entry.deviceId)
        }
        return current
    }

    private companion object {
        const val CONNECTING_POLL_MS = 50L
        const val CONNECTING_WAIT_ATTEMPTS = 200
    }
}
