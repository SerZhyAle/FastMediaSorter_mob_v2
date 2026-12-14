package com.sza.fastmediasorter.data.remote.exchange

import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import kotlin.concurrent.thread

/**
 * The stream rule of the real exchange server (contract DEVICE-EXCHANGE, TICKET-CHANNEL, Put): the first envelope
 * after `hello` fixes what a stream is. One that asked `list` is a control stream; a data envelope on it closes it
 * without an answer. A client that needs both opens a second stream.
 */
internal class FakeExchangeServer(
    private val server: ServerSocket,
    private val directory: DeviceExchangeEnvelope,
) {

    /**
     * Answers every stream with [welcome] and its `list` with the directory, until one stream brings another
     * envelope: that one goes to [handle] with the raw streams and to the returned queue. A client that closes a
     * stream before its first envelope ends the serving.
     */
    fun serve(
        welcome: DeviceExchangeEnvelope,
        handle: (DeviceExchangeEnvelope, InputStream, OutputStream) -> Unit,
    ): ArrayBlockingQueue<DeviceExchangeEnvelope> {
        val seen = ArrayBlockingQueue<DeviceExchangeEnvelope>(1)
        thread(isDaemon = true) {
            var awaitNext = true
            while (awaitNext) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                awaitNext = socket.use { serveStream(it, welcome, seen, handle) }
            }
        }
        return seen
    }

    private fun serveStream(
        socket: Socket,
        welcome: DeviceExchangeEnvelope,
        seen: ArrayBlockingQueue<DeviceExchangeEnvelope>,
        handle: (DeviceExchangeEnvelope, InputStream, OutputStream) -> Unit,
    ): Boolean {
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        checkNotNull(DeviceExchangeFrameCodec.read(input))
        DeviceExchangeFrameCodec.write(output, welcome)
        val first = next(input)
        val listed = first?.type == DeviceExchangeEnvelope.TYPE_LIST
        if (listed) DeviceExchangeFrameCodec.write(output, directory, MAX_BODY)
        val request = if (listed) next(input) else first
        val closedAfterList = listed && (request == null || request.type in DATA_ENVELOPES)
        if (request != null && !closedAfterList) {
            seen.put(request)
            handle(request, input, output)
            runCatching { input.read() }
        }
        return closedAfterList
    }

    private fun next(input: InputStream): DeviceExchangeEnvelope? =
        runCatching { DeviceExchangeFrameCodec.read(input, MAX_BODY) }.getOrNull()

    private companion object {
        const val MAX_BODY = DeviceExchangeFrameCodec.MAX_FRAME_BODY_AUTHENTICATED
        val DATA_ENVELOPES = setOf(
            DeviceExchangeEnvelope.TYPE_CLIPBOARD_PUT,
            DeviceExchangeEnvelope.TYPE_CLIPBOARD_GET,
            DeviceExchangeEnvelope.TYPE_TICKET_PUT,
            DeviceExchangeEnvelope.TYPE_TICKET_GET,
            DeviceExchangeEnvelope.TYPE_FILE_PUT,
            DeviceExchangeEnvelope.TYPE_FILE_GET,
        )
    }
}
