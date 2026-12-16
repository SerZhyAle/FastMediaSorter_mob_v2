package com.sza.fastmediasorter.data.broadcast.exchange

import com.sza.fastmediasorter.data.broadcast.auth.BroadcastDigest
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeCertificateChangedException
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeCertificateUntrustedException
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnection
import com.sza.fastmediasorter.data.security.e2e.E2eRelayEnd
import com.sza.fastmediasorter.data.security.e2e.E2eRelayHttp
import com.sza.fastmediasorter.data.security.e2e.E2eRelayListener
import com.sza.fastmediasorter.data.security.e2e.E2eRelayStatusException
import com.sza.fastmediasorter.domain.player.BroadcastLoopbackRefusals
import com.sza.fastmediasorter.domain.player.BroadcastRefusal
import timber.log.Timber
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The loopback proxy a sealed `RELAY` endpoint plays through (contract DEVICE-EXCHANGE 27 item DL): a port on
 * `127.0.0.1` whose every accepted player connection gets its own listen stream to the relay, opened with the
 * group key, and is answered with clear media and its true media type. A sealed relay is no ordinary stream for any
 * player, so the player never talks to the relay itself. Certificate checking stays in [opener].
 *
 * Bound to the loopback address only, so nothing on the network can read the opened broadcast through it.
 */
class SealedRelayProxy(
    private val label: String,
    private val path: String,
    private val host: String,
    private val broadcastId: String,
    private val groupKey: ByteArray,
    /** S4258: the relay's complete Authorization header line for a protected broadcast; null sends none. */
    private val authorization: () -> String? = { null },
    private val onClosed: () -> Unit = {},
    private val opener: () -> ExchangeConnection,
) : LoopbackEndpoint {

    private val server =
        ServerSocket(0, ACCEPT_BACKLOG, InetAddress.getByName(BroadcastExchangeEndpoints.LOOPBACK_HOST))
    private val closed = AtomicBoolean(false)
    private val lock = Any()
    private val activeConnections = LinkedHashSet<Closeable>()
    private val workers: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "fms-sealed-relay").apply { isDaemon = true }
    }

    override val port: Int get() = server.localPort
    override val isClosed: Boolean get() = closed.get()

    init {
        submit(::acceptLoop)
    }

    private fun acceptLoop() {
        while (!closed.get()) {
            val client = try {
                server.accept()
            } catch (e: IOException) {
                if (!closed.get()) Timber.w(e, "SealedRelayProxy %s: accept failed, proxy stops", label)
                return
            }
            if (!track(client)) return
            if (!submit { serve(client) }) release(client)
        }
    }

    // The player's request is read and dropped: the proxy serves one stream, whatever the player asked.
    private fun serve(client: Socket) {
        var endedByRelay = false
        try {
            E2eRelayHttp.skipRequest(client.getInputStream())
            val player = client.getOutputStream()
            val listener = E2eRelayListener(broadcastId, groupKey)
            var end = listen(listener, player)
            // Item DL: a record of an unknown epoch makes the listener reconnect once for the current ring.
            if (end == E2eRelayEnd.UNKNOWN_EPOCH && !closed.get()) end = listen(listener, player)
            if (end != E2eRelayEnd.ENDED && !closed.get()) {
                Timber.w("SealedRelayProxy %s: stopped, code=sealed-failed", label)
                BroadcastLoopbackRefusals.record(port, BroadcastRefusal.UNTRUSTED_CONNECTION)
                if (listener.mediaType == null) answerStatus(player, HTTP_FORBIDDEN, REASON_FORBIDDEN)
            }
        } catch (e: E2eRelayStatusException) {
            endedByRelay = isEndedStatus(e.code)
            Timber.d("SealedRelayProxy %s: stream ended - %s (%d)", label, e.javaClass.simpleName, e.code)
        } catch (e: IOException) {
            Timber.d("SealedRelayProxy %s: stream ended - %s", label, e.javaClass.simpleName)
        } finally {
            release(client)
            if (endedByRelay) close()
        }
    }

    private fun listen(listener: E2eRelayListener, player: OutputStream): E2eRelayEnd {
        val upstream = openUpstream(listener, player)
        if (!track(upstream)) throw IOException("proxy closed")
        return try {
            E2eRelayHttp.get(path, host, upstream.output, authorization())
            val body = openBody(upstream, listener, player)
            listener.pump(body, player) { mediaType -> answerHead(player, mediaType) }
        } finally {
            release(upstream)
        }
    }

    private fun openUpstream(listener: E2eRelayListener, player: OutputStream): ExchangeConnection = try {
        opener()
    } catch (e: ExchangeCertificateChangedException) {
        recordTrustRefusal(listener, player)
        throw e
    } catch (e: ExchangeCertificateUntrustedException) {
        recordTrustRefusal(listener, player)
        throw e
    }

    private fun recordTrustRefusal(listener: E2eRelayListener, player: OutputStream) {
        BroadcastLoopbackRefusals.record(port, BroadcastRefusal.UNTRUSTED_CONNECTION)
        if (listener.mediaType == null) answerStatus(player, HTTP_FORBIDDEN, REASON_FORBIDDEN)
    }

    // LIVE-BROADCAST item M: the player asks for a password only on a real 401 from the address it opened, and
    // final relay refusals (404/410 ended, 503 viewer cap) are forwarded immediately so the player does not retry.
    private fun openBody(upstream: ExchangeConnection, listener: E2eRelayListener, player: OutputStream): InputStream =
        try {
            E2eRelayHttp.body(upstream.input)
        } catch (e: E2eRelayStatusException) {
            if (listener.mediaType == null) {
                forwardRelayStatus(player, e.code)
            } else if (isEndedStatus(e.code)) {
                BroadcastLoopbackRefusals.record(port, BroadcastRefusal.ENDED)
            }
            throw e
        }

    private fun isEndedStatus(code: Int): Boolean = code == HTTP_NOT_FOUND || code == HTTP_GONE

    private fun forwardRelayStatus(player: OutputStream, code: Int) {
        when (code) {
            HTTP_UNAUTHORIZED -> answerRefusal(player)
            HTTP_NOT_FOUND -> {
                BroadcastLoopbackRefusals.record(port, BroadcastRefusal.ENDED)
                answerStatus(player, HTTP_NOT_FOUND, REASON_NOT_FOUND)
            }
            HTTP_GONE -> {
                BroadcastLoopbackRefusals.record(port, BroadcastRefusal.ENDED)
                answerStatus(player, HTTP_GONE, REASON_GONE)
            }
            HTTP_SERVICE_UNAVAILABLE -> {
                BroadcastLoopbackRefusals.record(port, BroadcastRefusal.NO_PLACE_LEFT)
                answerStatus(player, HTTP_SERVICE_UNAVAILABLE, REASON_SERVICE_UNAVAILABLE)
            }
            in HTTP_ERROR_MIN..HTTP_ERROR_MAX -> answerStatus(player, code, REASON_ERROR)
        }
    }

    private fun answerStatus(player: OutputStream, code: Int, reason: String) {
        val head = "HTTP/1.1 $code $reason\r\n" +
            "Content-Length: 0\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n"
        player.write(head.toByteArray(Charsets.US_ASCII))
        player.flush()
    }

    private fun answerRefusal(player: OutputStream) {
        val head = "HTTP/1.1 401 Unauthorized\r\n" +
            "${BroadcastDigest.HEADER_CHALLENGE}: Basic realm=\"${BroadcastDigest.REALM}\"\r\n" +
            "Content-Length: 0\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n"
        player.write(head.toByteArray(Charsets.US_ASCII))
        player.flush()
    }

    private fun answerHead(player: OutputStream, mediaType: String) {
        BroadcastLoopbackRefusals.clear(port)
        val head = "HTTP/1.1 200 OK\r\nContent-Type: $mediaType\r\nCache-Control: no-cache\r\n" +
            "Connection: close\r\n\r\n"
        player.write(head.toByteArray(Charsets.US_ASCII))
        player.flush()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        closeQuietly(server)
        closeActiveConnections()
        onClosed()
        workers.shutdownNow()
    }

    private fun track(closeable: Closeable): Boolean {
        val admitted = synchronized(lock) {
            if (closed.get()) {
                false
            } else {
                activeConnections.add(closeable)
                true
            }
        }
        if (!admitted) closeQuietly(closeable)
        return admitted
    }

    private fun release(closeable: Closeable) {
        synchronized(lock) {
            activeConnections.remove(closeable)
        }
        closeQuietly(closeable)
    }

    private fun closeActiveConnections() {
        val snapshot = synchronized(lock) {
            closed.set(true)
            activeConnections.toList().also { activeConnections.clear() }
        }
        snapshot.forEach(::closeQuietly)
    }

    private fun submit(task: () -> Unit): Boolean = try {
        workers.execute(task)
        true
    } catch (e: RejectedExecutionException) {
        Timber.v("SealedRelayProxy %s: task rejected after close - %s", label, e.javaClass.simpleName)
        false
    }

    private fun closeQuietly(closeable: Closeable) {
        try {
            closeable.close()
        } catch (e: IOException) {
            Timber.v("SealedRelayProxy %s: close failed - %s", label, e.javaClass.simpleName)
        }
    }

    private companion object {
        const val ACCEPT_BACKLOG = 8
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403
        const val HTTP_NOT_FOUND = 404
        const val HTTP_GONE = 410
        const val HTTP_SERVICE_UNAVAILABLE = 503
        const val HTTP_ERROR_MIN = 400
        const val HTTP_ERROR_MAX = 599
        const val REASON_FORBIDDEN = "Forbidden"
        const val REASON_NOT_FOUND = "Not Found"
        const val REASON_GONE = "Gone"
        const val REASON_SERVICE_UNAVAILABLE = "Service Unavailable"
        const val REASON_ERROR = "Error"
    }
}
