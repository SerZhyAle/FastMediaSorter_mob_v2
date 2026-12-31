package com.sza.fastmediasorter.broadcast

import android.content.Context
import com.sza.fastmediasorter.core.network.LanAddressResolver
import com.sza.fastmediasorter.core.network.http.ChunkedWriter
import com.sza.fastmediasorter.core.network.http.LocalHttpRequest
import com.sza.fastmediasorter.core.network.http.LocalHttpResponse
import com.sza.fastmediasorter.core.network.http.LocalHttpServer
import com.sza.fastmediasorter.core.network.http.writeChunk
import com.sza.fastmediasorter.data.broadcast.auth.BroadcastCredentialPair
import com.sza.fastmediasorter.data.broadcast.auth.BroadcastDigest
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Local HTTP server broadcasting live audio with ICY metadata headers over LAN.
 */
@Suppress("MagicNumber")
class BroadcastHttpServer(
    private val context: Context,
    private val config: BroadcastSessionConfig,
    private val lanAddressProvider: () -> String? = { LanAddressResolver(context).resolve() },
    /** S4258: the pairs a protected broadcast accepts; null while it is not protected. */
    private val credentials: () -> List<BroadcastCredentialPair>? = { null },
) {

    companion object {
        const val ENDPOINT = "/live-audio.aac"
        private const val LEGACY_ENDPOINT = "/live-audio"
        private const val CONTENT_TYPE_AAC = "audio/aac"
        private const val BITS_PER_KILOBIT = 1000

        /**
         * Frames a single listener may fall behind by before the oldest one is dropped. One ADTS frame
         * is 1024 samples, so this is roughly a second and a half of audio at 44.1 kHz - enough to ride
         * out a network hiccup, short enough that a listener resuming from pause hears live audio.
         */
        private const val CLIENT_QUEUE_FRAMES = 64

        /** How often [end] looks whether the open responses have finished their bodies. */
        private const val END_POLL_MS = 10L
    }

    private var server: LocalHttpServer? = null
    private val nonce = BroadcastDigest.newNonce()
    private var activePort: Int = config.port

    private val clients = CopyOnWriteArrayList<ClientSink>()

    // Set for the length of [end]: a listener arriving then gets 404 instead of a body that never starts.
    @Volatile
    private var ending = false

    // Live responses whose chunked body has not finished yet (closes after the terminating chunk).
    private val openResponses = AtomicInteger(0)

    private val _listenerCount = kotlinx.coroutines.flow.MutableStateFlow(0)
    val listenerCount: kotlinx.coroutines.flow.StateFlow<Int> = _listenerCount.asStateFlow()

    fun getBroadcastUrl(): String? = lanAddressProvider()?.let { address ->
        "http://$address:$activePort$ENDPOINT"
    }

    /**
     * Binds the single configured port. Returns the port on success or -1 when the port is occupied,
     * so the caller can report a typed failure instead of silently trying another port.
     */
    fun start(): Int {
        ending = false
        return try {
            val srv = LocalHttpServer(
                port = config.port,
                threadNamePrefix = "fms-broadcast-http",
                handler = ::handleRequest,
            )
            srv.start()
            server = srv
            activePort = config.port
            Timber.d("BroadcastHttpServer: started on port ${config.port}")
            config.port
        } catch (e: IOException) {
            Timber.w("BroadcastHttpServer: port ${config.port} unavailable - ${e.message}")
            -1
        }
    }

    /**
     * Hands the frame to every listener without ever blocking the caller. The caller is the capture
     * thread, and writing straight into a listener's socket used to park it whenever that listener
     * stopped reading - a paused player on one device then stalled the encoder, the microphone and
     * every other listener (S3218).
     *
     * A slice spanning the whole [buffer] is queued as is, so the caller hands over ownership and must
     * not reuse that array; the encoder allocates one per frame, and a second copy per AAC frame on
     * the capture thread bought nothing.
     */
    fun writeFrame(buffer: ByteArray, offset: Int, length: Int) {
        if (length <= 0) {
            return
        }
        val wholeBuffer = offset == 0 && length == buffer.size
        val frame = if (wholeBuffer) buffer else buffer.copyOfRange(offset, offset + length)
        var removed = false
        clients.forEach { client ->
            if (!client.offer(frame) && clients.remove(client)) {
                client.close()
                removed = true
            }
        }
        if (removed) {
            _listenerCount.value = clients.size
        }
    }

    /**
     * The deliberate end (contract LIVE-BROADCAST item T): new listeners get `404`, every open chunked body ends with
     * its zero-length chunk, and only then is the port closed. A listener that stopped reading cannot hold the end
     * past [timeoutMs]; [stop] closes it with the rest.
     */
    fun end(timeoutMs: Long) {
        ending = true
        clients.forEach { it.close() }
        clients.clear()
        _listenerCount.value = 0
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (openResponses.get() > 0 && System.nanoTime() < deadline) Thread.sleep(END_POLL_MS)
        stop()
    }

    fun stop() {
        clients.forEach { it.close() }
        clients.clear()
        _listenerCount.value = 0
        server?.stop()
        server = null
        Timber.d("BroadcastHttpServer: stopped")
    }

    val isAlive: Boolean get() = server?.isAlive == true

    private fun handleRequest(request: LocalHttpRequest): LocalHttpResponse {
        if (ending || (request.path != ENDPOINT && request.path != LEGACY_ENDPOINT)) {
            return LocalHttpResponse.text(LocalHttpResponse.STATUS_NOT_FOUND, "404 Not Found")
        }
        return unauthorized(request) ?: liveAudio(request.method)
    }

    private fun liveAudio(method: String): LocalHttpResponse {
        val headers = listOf(
            "icy-name" to config.streamTitle,
            "icy-genre" to "Live Audio",
            "icy-pub" to "1",
            "icy-br" to (config.bitRateBps / BITS_PER_KILOBIT).toString(),
            "Accept-Ranges" to "none",
        )
        if (method == LocalHttpServer.METHOD_HEAD) {
            return LocalHttpResponse.empty(
                LocalHttpResponse.STATUS_OK,
                contentType = CONTENT_TYPE_AAC,
                headers = headers,
            )
        }
        val client = ClientSink(CLIENT_QUEUE_FRAMES)
        // Counted before the listener becomes visible: a caller that saw the listener and ran [end] at once would
        // otherwise read zero open responses and close the port ahead of this body's terminating chunk.
        openResponses.incrementAndGet()
        clients.add(client)
        _listenerCount.value = clients.size
        val open = AtomicBoolean(true)
        return LocalHttpResponse.chunked(
            LocalHttpResponse.STATUS_OK,
            contentType = CONTENT_TYPE_AAC,
            headers = headers,
            onStream = { writer -> client.drainTo(writer) },
            onClose = {
                if (open.getAndSet(false)) {
                    openResponses.decrementAndGet()
                }
            },
        )
    }

    // LIVE-BROADCAST item M: a missing or wrong pair gets the challenge and nothing finer. Tunnelled listeners
    // arrive from loopback too, so no address is exempt.
    private fun unauthorized(request: LocalHttpRequest): LocalHttpResponse? {
        val allowed = credentials() ?: return null
        val answer = request.header("authorization")
        val accepted = BroadcastDigest.verify(answer, request.method, allowed) { it == nonce } != null
        return if (accepted) {
            null
        } else {
            val challengeHeaders = BroadcastDigest.httpChallenges(nonce).map {
                BroadcastDigest.HEADER_CHALLENGE to it
            }
            LocalHttpResponse.empty(LocalHttpResponse.STATUS_UNAUTHORIZED, headers = challengeHeaders)
        }
    }

    /**
     * One listener: a bounded frame queue drained directly to the HTTP chunked writer on the
     * connection's worker thread.
     */
    private class ClientSink(queueFrames: Int) {

        private val frames = ArrayBlockingQueue<ByteArray>(queueFrames)
        private val alive = AtomicBoolean(true)

        @Volatile
        private var writerThread: Thread? = null

        /**
         * Returns false once the listener is gone, so the server can drop it. A full queue loses its
         * oldest frame rather than the newest: on a live stream the stale frame is the worthless one,
         * and dropping it bounds how far a listener can lag behind whatever the pause lasted.
         */
        fun offer(frame: ByteArray): Boolean {
            if (!alive.get()) {
                return false
            }
            if (!frames.offer(frame)) {
                frames.poll()
                frames.offer(frame)
            }
            return true
        }

        fun close() {
            alive.set(false)
            writerThread?.interrupt()
        }

        fun drainTo(writer: ChunkedWriter) {
            writerThread = Thread.currentThread()
            try {
                while (alive.get()) {
                    val frame = frames.take()
                    writer.writeChunk(frame)
                }
            } catch (e: InterruptedException) {
                Timber.d("BroadcastHttpServer: client writer stopped - ${e.message}")
            } catch (e: IOException) {
                alive.set(false)
                Timber.d(e, "BroadcastHttpServer: client disconnected")
                throw e
            } finally {
                writerThread = null
                // Clear interrupt flag so LocalHttpServer can flush the terminating chunk cleanly on end().
                Thread.interrupted()
                alive.set(false)
            }
        }
    }
}
