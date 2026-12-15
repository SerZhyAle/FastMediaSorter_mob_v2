package com.sza.fastmediasorter.data.broadcast.exchange

import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeCertificateChangedException
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeCertificateUntrustedException
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnection
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeTunnelUnavailableException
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
import java.net.SocketException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** A port on `127.0.0.1` a player is pointed at, closed when it is evicted. */
interface LoopbackEndpoint : Closeable {
    val port: Int
    val isClosed: Boolean
}

/**
 * S4160: a local port on `127.0.0.1` whose every accepted connection becomes one upstream stream to an exchange
 * server, spliced byte for byte until either side closes (`DEVICE-EXCHANGE` 7.7). It serves both shapes the
 * contract asks of a consumer: the `TUNNEL` forwarder, where [opener] sends `connect {broadcastId}`, and the
 * pinning proxy for a `RELAY` whose player cannot pin, where [opener] is plain TLS with the pin and the player's
 * HTTP request travels inside it. Certificate checking stays in [opener] - this class never sees a certificate.
 *
 * Bound to the loopback address only, so nothing on the network can use the device as a relay into the server.
 */
class BroadcastLoopbackBridge(
    private val label: String,
    private val onClosed: () -> Unit = {},
    private val opener: () -> ExchangeConnection,
) : LoopbackEndpoint {

    private val server =
        ServerSocket(0, ACCEPT_BACKLOG, InetAddress.getByName(BroadcastExchangeEndpoints.LOOPBACK_HOST))
    private val closed = AtomicBoolean(false)
    private val lock = Any()
    private val activeConnections = LinkedHashSet<Closeable>()
    private val workers: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "fms-broadcast-bridge").apply { isDaemon = true }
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
                if (!closed.get()) Timber.w(e, "BroadcastLoopbackBridge %s: accept failed, bridge stops", label)
                return
            }
            if (!track(client)) return
            if (!submit { serve(client) }) release(client)
        }
    }

    private fun serve(client: Socket) {
        val upstream = try {
            opener()
        } catch (e: IOException) {
            val refusal = classifyRefusal(e)
            refusal?.let { BroadcastLoopbackRefusals.record(port, it) }
            // The player sees a closed connection; final refusals are recorded by port so it does not retry.
            Timber.w("BroadcastLoopbackBridge %s: upstream refused - %s", label, e.javaClass.simpleName)
            release(client)
            if (refusal == BroadcastRefusal.ENDED) close()
            return
        }
        BroadcastLoopbackRefusals.clear(port)
        val started = track(upstream) && submit { pump(clientToUpstream = true, client = client, upstream = upstream) }
        if (started) {
            pump(clientToUpstream = false, client = client, upstream = upstream)
        } else {
            release(client)
            release(upstream)
        }
    }

    private fun classifyRefusal(error: IOException): BroadcastRefusal? = when (error) {
        is BroadcastTunnelTrustException,
        is ExchangeCertificateChangedException,
        is ExchangeCertificateUntrustedException,
        -> BroadcastRefusal.UNTRUSTED_CONNECTION
        is ExchangeTunnelUnavailableException -> when (error.reason) {
            DeviceExchangeEnvelope.REASON_ENDED -> BroadcastRefusal.ENDED
            DeviceExchangeEnvelope.REASON_LIMIT_REACHED,
            DeviceExchangeEnvelope.REASON_CAPACITY,
            -> BroadcastRefusal.NO_PLACE_LEFT
            else -> null
        }
        else -> null
    }

    // Either direction ending closes both sockets, which unblocks the opposite pump.
    private fun pump(clientToUpstream: Boolean, client: Socket, upstream: ExchangeConnection) {
        try {
            val input: InputStream = if (clientToUpstream) client.getInputStream() else upstream.input
            val output: OutputStream = if (clientToUpstream) upstream.output else client.getOutputStream()
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                output.flush()
            }
        } catch (e: SocketException) {
            Timber.v("BroadcastLoopbackBridge %s: stream closed - %s", label, e.javaClass.simpleName)
        } catch (e: IOException) {
            Timber.d("BroadcastLoopbackBridge %s: stream failed - %s", label, e.javaClass.simpleName)
        } finally {
            release(client)
            release(upstream)
        }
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
    } catch (e: java.util.concurrent.RejectedExecutionException) {
        Timber.v("BroadcastLoopbackBridge %s: task rejected after close - %s", label, e.javaClass.simpleName)
        false
    }

    private fun closeQuietly(closeable: Closeable) {
        try {
            closeable.close()
        } catch (e: IOException) {
            Timber.v("BroadcastLoopbackBridge %s: close failed - %s", label, e.javaClass.simpleName)
        }
    }

    private companion object {
        const val ACCEPT_BACKLOG = 8
        const val BUFFER_BYTES = 16 * 1024
    }
}
