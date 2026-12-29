package com.sza.fastmediasorter.data.remote.exchange

import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.domain.model.DeviceExchangeWelcome
import kotlinx.coroutines.CompletableDeferred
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
        if (delivered) pending?.deferred?.complete(envelope)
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
 * Resolves the live persistent control stream for an account entry across both the receiver-only
 * stream holder ([ExchangeReceiverControlStreams]) and the producer tunnel ([SftpServerTunnelManager]).
 */
@Singleton
class ExchangeLiveControlRouter @Inject constructor(
    private val tunnel: SftpServerTunnelManager,
    private val receivers: ExchangeReceiverControlStreams,
) : ExchangeLiveControlAccess {

    override fun lookup(identity: String): LiveControlLookup {
        val fromReceiver = receivers.lookupControl(identity)
        val fromTunnel = tunnel.lookupControl(identity)
        return when {
            fromReceiver is LiveControlLookup.Live -> fromReceiver
            fromTunnel is LiveControlLookup.Live -> fromTunnel
            fromReceiver is LiveControlLookup.Connecting || fromTunnel is LiveControlLookup.Connecting ->
                LiveControlLookup.Connecting
            else -> LiveControlLookup.None
        }
    }
}
