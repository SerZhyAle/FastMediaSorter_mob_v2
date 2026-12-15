package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnection
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnector
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeTrust
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.thread

/**
 * One administration stream of contract DEVICE-EXCHANGE 1.4 `REMOTE-ADMIN.md` `native-administration-stream`. The
 * token lives here and nowhere else; closing the session ends it. Every call blocks on the network and belongs on
 * an IO dispatcher, and a cancelled call closes the socket at once.
 */
class DeviceExchangeAdminSession internal constructor(
    private val connection: ExchangeConnection,
    private val token: String,
    private val replyTimeoutMs: Long = DEFAULT_REPLY_TIMEOUT_MS,
    private val reachabilityProbe: () -> Boolean = { probeReachable(connection.socket.remoteSocketAddress) },
) : Closeable {

    private val nextId = AtomicLong(1)
    private val closed = AtomicBoolean(false)
    private val ended = AtomicBoolean(false)
    private val writeLock = Any()
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<DeviceExchangeAdminReply>>()

    @Volatile
    private var onEndedListener: (() -> Unit)? = null

    @Volatile
    private var endFailure: Throwable? = null

    init {
        thread(isDaemon = true, name = READER_THREAD_NAME) { readLoop() }
    }

    /** Registers a callback invoked once when the server ends the stream while no request is in flight. */
    fun setOnEnded(listener: (() -> Unit)?) {
        onEndedListener = listener
        if (listener != null && ended.get() && !closed.get()) {
            listener.invoke()
        }
    }

    /**
     * Sends one `admin-request` and returns its `data`.
     *
     * @throws DeviceExchangeAdminReplyException on `ok:false`.
     * @throws DeviceExchangeAdminSessionLapsedException when the server refused the token or ended the stream.
     * @throws IOException when the stream failed.
     */
    suspend fun call(op: String, members: JsonObject.() -> Unit = {}): JsonElement? {
        ensureActive()
        val id = nextId.getAndIncrement()
        val request = DeviceExchangeAdminCodec.request(id, token, op, members)
        // The op and the size are enough to place a failure; a request may carry a password.
        Timber.d("Exchange admin %s: request id=%d", op, id)
        val deferred = CompletableDeferred<DeviceExchangeAdminReply>()
        pending[id] = deferred
        if (ended.get()) {
            pending.remove(id)
            ensureActive()
        }
        val reply = try {
            closingOnCancel {
                writeRequest(request)
                awaitDeferred(deferred)
            }
        } finally {
            pending.remove(id)
        }
        Timber.d("Exchange admin %s: reply ok=%s", op, reply is DeviceExchangeAdminReply.Ok)
        return when (reply) {
            is DeviceExchangeAdminReply.Ok -> reply.data
            is DeviceExchangeAdminReply.Failed -> throw DeviceExchangeAdminReplyException(reply.code)
        }
    }

    private fun ensureActive() {
        if (ended.get()) throw endFailure ?: DeviceExchangeAdminSessionLapsedException()
    }

    private fun writeRequest(request: DeviceExchangeEnvelope) {
        try {
            synchronized(writeLock) {
                DeviceExchangeFrameCodec.write(connection.output, request, MAX_BODY)
            }
        } catch (e: IOException) {
            val cause = if (ended.get()) endFailure ?: classifyStreamDrop(e) else classifyStreamDrop(e)
            failSession(cause)
            throw cause
        }
    }

    private suspend fun awaitDeferred(
        deferred: CompletableDeferred<DeviceExchangeAdminReply>,
    ): DeviceExchangeAdminReply = try {
        withTimeout(replyTimeoutMs) { deferred.await() }
    } catch (timeout: TimeoutCancellationException) {
        Timber.d(timeout, "Exchange admin: reply timed out")
        close()
        throw SocketTimeoutException("admin-request timed out")
    }

    private fun readLoop() {
        var unrelated = 0
        try {
            while (!closed.get()) {
                val envelope = DeviceExchangeFrameCodec.read(connection.input, MAX_BODY)
                if (envelope == null || envelope.type == DeviceExchangeEnvelope.TYPE_REFUSED) {
                    failSession(DeviceExchangeAdminSessionLapsedException())
                    return
                }
                if (envelope.type == DeviceExchangeEnvelope.TYPE_ADMIN_REPLY) {
                    unrelated = 0
                    val reply = DeviceExchangeAdminCodec.readReply(envelope)
                    pending.remove(reply.id)?.complete(reply)
                } else {
                    unrelated++
                    if (unrelated >= MAX_UNRELATED_ENVELOPES) {
                        failSession(DeviceExchangeWireException("admin-request was not answered"))
                        return
                    }
                }
            }
        } catch (e: IOException) {
            val cause = if (closed.get()) DeviceExchangeAdminSessionLapsedException() else classifyStreamDrop(e)
            failSession(cause)
        }
    }

    // A restarted server drops the old TLS socket while still accepting new connections; probing distinguishes
    // a lapsed session from a genuinely down server.
    private fun classifyStreamDrop(e: IOException): IOException = when {
        e is DeviceExchangeWireException -> e
        reachabilityProbe() -> DeviceExchangeAdminSessionLapsedException()
        else -> e
    }

    private fun failSession(cause: Throwable) {
        if (!ended.compareAndSet(false, true)) return
        endFailure = cause
        val waiters = pending.values.toList()
        pending.clear()
        waiters.forEach { it.completeExceptionally(cause) }
        ExchangeStreamOpening.closeQuietly(connection)
        if (!closed.get() && waiters.isEmpty()) {
            onEndedListener?.invoke()
        }
    }

    private suspend fun <T> closingOnCancel(block: suspend () -> T): T = coroutineScope {
        val done = AtomicBoolean(false)
        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!done.get()) close()
            }
        }
        try {
            block()
        } finally {
            done.set(true)
            closer.cancel()
        }
    }

    /** Ends the stream with `bye` when it still can; the socket closes either way. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        onEndedListener = null
        try {
            synchronized(writeLock) {
                DeviceExchangeFrameCodec.write(
                    connection.output,
                    DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_BYE),
                    DeviceExchangeFrameCodec.MAX_FRAME_BODY_AUTHENTICATED,
                )
            }
        } catch (e: IOException) {
            Timber.d(e, "Exchange admin: bye was not written")
        }
        ExchangeStreamOpening.closeQuietly(connection)
        failSession(DeviceExchangeAdminSessionLapsedException())
    }

    private companion object {
        const val MAX_UNRELATED_ENVELOPES = 8
        const val MAX_BODY = DeviceExchangeFrameCodec.MAX_FRAME_BODY_AUTHENTICATED
        const val DEFAULT_REPLY_TIMEOUT_MS = 15_000L
        const val PROBE_TIMEOUT_MS = 2_000
        const val READER_THREAD_NAME = "exchange-admin-reader"

        fun probeReachable(remote: SocketAddress?): Boolean {
            val address = remote as? InetSocketAddress ?: return false
            return try {
                Socket().use { probe -> probe.connect(address, PROBE_TIMEOUT_MS) }
                true
            } catch (e: IOException) {
                Timber.d(e, "Exchange admin: server reachability probe failed")
                false
            }
        }
    }
}

/**
 * The administration client of contract DEVICE-EXCHANGE 1.4 (strategic ADR-1 of S4356): it takes only the address
 * and the pin of an entry, never its device token, and keeps nothing of the sign-in.
 */
@Singleton
class DeviceExchangeAdminClient @Inject constructor(
    private val connector: ExchangeConnector,
) {

    /**
     * Signs in with the operator [password], which is cleared once written. The password goes out only on a stream
     * whose leaf passed the entry's trust, and a refused sign-in is never repeated here.
     *
     * @throws DeviceExchangeRefusedException when the server refused the sign-in.
     * @throws DeviceExchangeWireException when the server closed without an answer (`unanswered`).
     * @throws IOException when the server cannot be reached or its certificate is refused.
     */
    suspend fun signIn(entry: DeviceExchangeAccountEntry, password: CharArray): DeviceExchangeAdminSession {
        val auth = DeviceExchangeAdminCodec.authEnvelope(password)
        password.fill(CLEARED)
        val trust = ExchangeTrust.Verified(entry.pinnedCertificate, entry.pinnedKey)
        Timber.d("Exchange admin sign-in: %s:%d pinned=%s", entry.host, entry.port, entry.pinnedCertificate != null)
        val release: (Pair<ExchangeConnection, DeviceExchangeEnvelope?>) -> Unit = { opened ->
            ExchangeStreamOpening.closeQuietly(opened.first)
        }
        val (connection, answer) = ExchangeStreamOpening.closingOnCancel(release) { adopt ->
            val connection = connector.connect(entry.host, entry.port, trust, adopt)
            connection to firstAnswer(connection, auth)
        }
        Timber.d("Exchange admin sign-in: answer type=%s", answer?.type)
        if (answer?.type == DeviceExchangeEnvelope.TYPE_ADMIN_AUTH_OK) {
            return try {
                // Keep idle reads un-timed; per-request reply timeouts are enforced by DeviceExchangeAdminSession.
                connection.socket.soTimeout = 0
                DeviceExchangeAdminSession(connection, DeviceExchangeAdminCodec.readToken(answer))
            } catch (e: IOException) {
                connection.close()
                throw e
            }
        }
        connection.close()
        throw answer?.takeIf { it.type == DeviceExchangeEnvelope.TYPE_REFUSED }
            ?.let { DeviceExchangeRefusedException(it.string(DeviceExchangeEnvelope.KEY_REASON) ?: REASON_UNKNOWN) }
            ?: DeviceExchangeWireException("admin-auth was not answered")
    }

    private fun firstAnswer(connection: ExchangeConnection, auth: DeviceExchangeEnvelope) = try {
        connection.socket.soTimeout = REPLY_TIMEOUT_MS
        DeviceExchangeFrameCodec.write(connection.output, auth, DeviceExchangeFrameCodec.MAX_FRAME_BODY)
        DeviceExchangeFrameCodec.read(connection.input, DeviceExchangeFrameCodec.MAX_FRAME_BODY)
    } catch (e: IOException) {
        connection.close()
        throw e
    }

    private companion object {
        const val REPLY_TIMEOUT_MS = 15_000
        const val REASON_UNKNOWN = "unknown"
        const val CLEARED = '\u0000'
    }
}
