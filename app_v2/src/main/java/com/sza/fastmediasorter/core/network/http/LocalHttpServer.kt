package com.sza.fastmediasorter.core.network.http

import timber.log.Timber
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Parsed HTTP/1.1 request head with lowercased single-value header lookup. */
data class LocalHttpRequest(
    val method: String,
    val path: String,
    val rawTarget: String,
    val headers: Map<String, String>,
) {
    fun header(name: String): String? = headers[name.lowercase(Locale.ROOT)]
}

/** Sink passed to [LocalHttpBody.Chunked] for emitting HTTP/1.1 chunked body frames. */
fun interface ChunkedWriter {
    fun writeChunk(data: ByteArray, offset: Int, length: Int)
}

/** Writes the entire [data] array as one HTTP/1.1 chunk. */
fun ChunkedWriter.writeChunk(data: ByteArray) = writeChunk(data, 0, data.size)

/** Response body variants supported by [LocalHttpServer]. */
sealed class LocalHttpBody {
    class Bytes(val data: ByteArray) : LocalHttpBody()

    class Stream(val contentLength: Long, val open: () -> InputStream) : LocalHttpBody()

    class Chunked(
        val onStream: (ChunkedWriter) -> Unit,
        val onClose: () -> Unit = {},
    ) : LocalHttpBody()
}

/**
 * HTTP/1.1 response carrying an ordered header list so duplicate header names
 * (such as RFC 7616 dual `WWW-Authenticate` challenges) stay separate and ordered.
 */
data class LocalHttpResponse(
    val statusCode: Int,
    val reasonPhrase: String,
    val contentType: String,
    val headers: List<Pair<String, String>> = emptyList(),
    val body: LocalHttpBody = LocalHttpBody.Bytes(EMPTY_BYTES),
) {
    companion object {
        const val MIME_PLAIN_TEXT = "text/plain"
        const val STATUS_OK = 200
        const val STATUS_PARTIAL_CONTENT = 206
        const val STATUS_BAD_REQUEST = 400
        const val STATUS_UNAUTHORIZED = 401
        const val STATUS_NOT_FOUND = 404
        const val STATUS_METHOD_NOT_ALLOWED = 405
        const val STATUS_URI_TOO_LONG = 414
        const val STATUS_RANGE_NOT_SATISFIABLE = 416
        const val STATUS_HEADER_FIELDS_TOO_LARGE = 431
        const val STATUS_INTERNAL_SERVER_ERROR = 500
        const val STATUS_SERVICE_UNAVAILABLE = 503

        private val EMPTY_BYTES = ByteArray(0)

        fun text(
            statusCode: Int,
            body: String,
            contentType: String = MIME_PLAIN_TEXT,
            headers: List<Pair<String, String>> = emptyList(),
        ): LocalHttpResponse = LocalHttpResponse(
            statusCode = statusCode,
            reasonPhrase = reasonPhraseFor(statusCode),
            contentType = contentType,
            headers = headers,
            body = LocalHttpBody.Bytes(body.toByteArray(Charsets.UTF_8)),
        )

        fun empty(
            statusCode: Int,
            contentType: String = MIME_PLAIN_TEXT,
            headers: List<Pair<String, String>> = emptyList(),
        ): LocalHttpResponse = LocalHttpResponse(
            statusCode = statusCode,
            reasonPhrase = reasonPhraseFor(statusCode),
            contentType = contentType,
            headers = headers,
            body = LocalHttpBody.Bytes(EMPTY_BYTES),
        )

        fun stream(
            statusCode: Int,
            contentType: String,
            contentLength: Long,
            headers: List<Pair<String, String>> = emptyList(),
            open: () -> InputStream,
        ): LocalHttpResponse = LocalHttpResponse(
            statusCode = statusCode,
            reasonPhrase = reasonPhraseFor(statusCode),
            contentType = contentType,
            headers = headers,
            body = LocalHttpBody.Stream(contentLength, open),
        )

        fun chunked(
            statusCode: Int,
            contentType: String,
            headers: List<Pair<String, String>> = emptyList(),
            onStream: (ChunkedWriter) -> Unit,
            onClose: () -> Unit = {},
        ): LocalHttpResponse = LocalHttpResponse(
            statusCode = statusCode,
            reasonPhrase = reasonPhraseFor(statusCode),
            contentType = contentType,
            headers = headers,
            body = LocalHttpBody.Chunked(onStream, onClose),
        )

        fun reasonPhraseFor(statusCode: Int): String = when (statusCode) {
            STATUS_OK -> "OK"
            STATUS_PARTIAL_CONTENT -> "Partial Content"
            STATUS_BAD_REQUEST -> "Bad Request"
            STATUS_UNAUTHORIZED -> "Unauthorized"
            STATUS_NOT_FOUND -> "Not Found"
            STATUS_METHOD_NOT_ALLOWED -> "Method Not Allowed"
            STATUS_URI_TOO_LONG -> "URI Too Long"
            STATUS_RANGE_NOT_SATISFIABLE -> "Range Not Satisfiable"
            STATUS_HEADER_FIELDS_TOO_LARGE -> "Request Header Fields Too Large"
            STATUS_INTERNAL_SERVER_ERROR -> "Internal Server Error"
            STATUS_SERVICE_UNAVAILABLE -> "Service Unavailable"
            else -> "Response"
        }
    }
}

/**
 * Focused in-house HTTP/1.1 streaming server over standard Java sockets.
 *
 * Replaces NanoHTTPD for local broadcast streaming and Chromecast byte-range proxying.
 * Never performs reverse-DNS lookups on accepted sockets (avoids LAN stalls when DNS
 * does not respond) and never enables SO_REUSEADDR so occupied ports fail cleanly.
 */
class LocalHttpServer(
    private val host: String = DEFAULT_HOST,
    private val port: Int,
    private val threadNamePrefix: String = DEFAULT_THREAD_PREFIX,
    private val handler: (LocalHttpRequest) -> LocalHttpResponse,
) {
    private val lock = Any()
    private val activeSockets = LinkedHashSet<Socket>()
    private val started = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val workerCounter = AtomicInteger(1)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var executor: ThreadPoolExecutor? = null

    val isAlive: Boolean
        get() = started.get() && !stopped.get() && serverSocket?.isClosed == false

    val localPort: Int
        get() = serverSocket?.localPort ?: UNBOUND_PORT

    /**
     * Binds [host]:[port] and begins accepting connections. Throws [IOException] if binding fails.
     */
    fun start() {
        check(started.compareAndSet(false, true)) { "LocalHttpServer already started" }
        val bound = ServerSocket(port, ACCEPT_BACKLOG, InetAddress.getByName(host))
        val pool = createExecutor()
        serverSocket = bound
        executor = pool
        val acceptor = Thread({ acceptLoop(bound, pool) }, "$threadNamePrefix-accept").apply {
            isDaemon = true
        }
        acceptThread = acceptor
        acceptor.start()
    }

    /** Idempotently closes the listening socket, every tracked client socket, and worker threads. */
    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        val listener = serverSocket
        serverSocket = null
        closeQuietly(listener)
        val clients = synchronized(lock) {
            activeSockets.toList().also { activeSockets.clear() }
        }
        clients.forEach(::closeQuietly)
        executor?.shutdownNow()
        executor = null
        acceptThread = null
    }

    private fun createExecutor(): ThreadPoolExecutor = ThreadPoolExecutor(
        CORE_POOL_SIZE,
        MAX_CONCURRENT_CLIENTS,
        WORKER_KEEP_ALIVE_SECONDS,
        TimeUnit.SECONDS,
        SynchronousQueue(),
    ) { runnable ->
        Thread(runnable, "$threadNamePrefix-${workerCounter.getAndIncrement()}").apply {
            isDaemon = true
        }
    }

    private fun acceptLoop(bound: ServerSocket, pool: ThreadPoolExecutor) {
        while (!stopped.get()) {
            val socket = acceptOrNull(bound) ?: return
            if (!trackSocket(socket)) {
                closeQuietly(socket)
                return
            }
            dispatchSocket(pool, socket)
        }
    }

    private fun acceptOrNull(bound: ServerSocket): Socket? = try {
        bound.accept()
    } catch (e: IOException) {
        if (!stopped.get()) {
            Timber.v("LocalHttpServer: accept loop ended - %s", e.message)
        }
        null
    }

    private fun dispatchSocket(pool: ThreadPoolExecutor, socket: Socket) {
        try {
            pool.execute { handleClient(socket) }
        } catch (e: RejectedExecutionException) {
            Timber.w("LocalHttpServer: client rejected - %s", e.message)
            if (!stopped.get()) {
                writeBestEffortError(socket, LocalHttpResponse.STATUS_SERVICE_UNAVAILABLE, "Service Unavailable")
            }
            untrackAndClose(socket)
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = HEADER_READ_TIMEOUT_MS
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            when (val parsed = parseRequest(input)) {
                is ParseResult.Ok -> {
                    socket.soTimeout = NO_TIMEOUT_MS
                    val response = invokeHandler(parsed.request)
                    writeResponse(output, parsed.request.method, response)
                }
                is ParseResult.Error -> writeResponse(output, METHOD_GET, parsed.response)
                ParseResult.Empty -> Unit
            }
        } catch (e: SocketTimeoutException) {
            Timber.v("LocalHttpServer: header read timed out - %s", e.message)
        } catch (e: SocketException) {
            Timber.v("LocalHttpServer: client socket closed - %s", e.message)
        } catch (e: IOException) {
            Timber.v("LocalHttpServer: client I/O ended - %s", e.message)
        } finally {
            untrackAndClose(socket)
        }
    }

    private fun invokeHandler(request: LocalHttpRequest): LocalHttpResponse = try {
        handler(request)
    } catch (e: IllegalStateException) {
        Timber.e(e, "LocalHttpServer: handler failed for %s", request.path)
        LocalHttpResponse.text(LocalHttpResponse.STATUS_INTERNAL_SERVER_ERROR, "Internal Server Error")
    } catch (e: IOException) {
        Timber.e(e, "LocalHttpServer: handler I/O failed for %s", request.path)
        LocalHttpResponse.text(LocalHttpResponse.STATUS_INTERNAL_SERVER_ERROR, "Internal Server Error")
    }

    private fun parseRequest(input: InputStream): ParseResult {
        val counter = ByteCounter()
        val requestLine = readLine(input, MAX_REQUEST_LINE_BYTES, counter)
        val result: ParseResult = when (requestLine) {
            LineResult.Eof -> ParseResult.Empty
            LineResult.TooLong -> ParseResult.Error(
                LocalHttpResponse.text(LocalHttpResponse.STATUS_URI_TOO_LONG, "URI Too Long"),
            )
            is LineResult.Line -> parseRequestAfterLine(input, counter, requestLine.text)
        }
        return result
    }

    private fun parseRequestAfterLine(
        input: InputStream,
        counter: ByteCounter,
        line: String,
    ): ParseResult {
        val parsedLine = parseRequestLine(line)
        return when {
            parsedLine == null -> ParseResult.Error(
                LocalHttpResponse.text(LocalHttpResponse.STATUS_BAD_REQUEST, "Bad Request"),
            )
            parsedLine.method != METHOD_GET && parsedLine.method != METHOD_HEAD -> ParseResult.Error(
                LocalHttpResponse.text(
                    LocalHttpResponse.STATUS_METHOD_NOT_ALLOWED,
                    "Method Not Allowed",
                    headers = listOf(HEADER_ALLOW to "$METHOD_GET, $METHOD_HEAD"),
                ),
            )
            else -> parseHeaders(input, counter, parsedLine)
        }
    }

    private fun parseRequestLine(line: String): ParsedRequestLine? {
        val parts = line.split(' ')
        if (parts.size != REQUEST_LINE_PARTS) return null
        val method = parts[0]
        val target = parts[1]
        val version = parts[2]
        val valid = method.isNotEmpty() && target.isNotEmpty() && version.startsWith(HTTP_VERSION_PREFIX)
        return if (valid) ParsedRequestLine(method, target) else null
    }

    private fun parseHeaders(
        input: InputStream,
        counter: ByteCounter,
        requestLine: ParsedRequestLine,
    ): ParseResult {
        val headers = LinkedHashMap<String, String>()
        var outcome: ParseResult? = null
        while (outcome == null) {
            val remaining = MAX_REQUEST_HEAD_BYTES - counter.total
            val step = if (remaining <= 0) {
                tooLargeError()
            } else {
                parseNextHeader(input, remaining, counter, requestLine, headers)
            }
            outcome = step
        }
        return outcome
    }

    private fun parseNextHeader(
        input: InputStream,
        remaining: Int,
        counter: ByteCounter,
        requestLine: ParsedRequestLine,
        headers: MutableMap<String, String>,
    ): ParseResult? = when (val result = readLine(input, remaining, counter)) {
        LineResult.TooLong -> tooLargeError()
        LineResult.Eof -> ParseResult.Empty
        is LineResult.Line -> when {
            result.text.isEmpty() -> {
                val path = requestLine.target.substringBefore('?')
                ParseResult.Ok(LocalHttpRequest(requestLine.method, path, requestLine.target, headers))
            }
            headers.size >= MAX_HEADER_COUNT -> tooLargeError()
            !addHeader(headers, result.text) -> ParseResult.Error(
                LocalHttpResponse.text(LocalHttpResponse.STATUS_BAD_REQUEST, "Bad Request"),
            )
            else -> null
        }
    }

    private fun addHeader(headers: MutableMap<String, String>, headerLine: String): Boolean {
        val colon = headerLine.indexOf(':')
        if (colon <= 0) return false
        val name = headerLine.substring(0, colon).trim().lowercase(Locale.ROOT)
        val value = headerLine.substring(colon + 1).trim()
        val existing = headers[name]
        headers[name] = if (existing == null) value else "$existing, $value"
        return true
    }

    private fun tooLargeError(): ParseResult.Error = ParseResult.Error(
        LocalHttpResponse.text(
            LocalHttpResponse.STATUS_HEADER_FIELDS_TOO_LARGE,
            "Request Header Fields Too Large",
        ),
    )

    private fun readLine(input: InputStream, maxBytes: Int, counter: ByteCounter): LineResult {
        val buffer = ByteArrayOutputStream()
        var readAny = false
        var outcome: LineResult? = null
        while (outcome == null) {
            val value = input.read()
            if (value == EOF) {
                outcome = if (!readAny) LineResult.Eof else LineResult.Line(stripTrailingCr(buffer))
            } else {
                readAny = true
                counter.total++
                outcome = when {
                    counter.total > MAX_REQUEST_HEAD_BYTES -> LineResult.TooLong
                    value == LINE_FEED -> LineResult.Line(stripTrailingCr(buffer))
                    buffer.size() >= maxBytes -> LineResult.TooLong
                    else -> {
                        buffer.write(value)
                        null
                    }
                }
            }
        }
        return outcome
    }

    private fun stripTrailingCr(buffer: ByteArrayOutputStream): String {
        val bytes = buffer.toByteArray()
        val end = if (bytes.isNotEmpty() && bytes[bytes.size - 1].toInt() == CARRIAGE_RETURN) {
            bytes.size - 1
        } else {
            bytes.size
        }
        return String(bytes, 0, end, Charsets.ISO_8859_1)
    }

    private fun writeResponse(output: OutputStream, method: String, response: LocalHttpResponse) {
        when (val body = response.body) {
            is LocalHttpBody.Bytes -> writeBytesBody(output, method, response, body)
            is LocalHttpBody.Stream -> writeStreamBody(output, method, response, body)
            is LocalHttpBody.Chunked -> writeChunkedBody(output, method, response, body)
        }
    }

    private fun writeBytesBody(
        output: OutputStream,
        method: String,
        response: LocalHttpResponse,
        body: LocalHttpBody.Bytes,
    ) {
        val head = buildHead(response, "Content-Length: ${body.data.size}\r\n")
        output.write(head.toByteArray(Charsets.ISO_8859_1))
        if (method != METHOD_HEAD && body.data.isNotEmpty()) {
            output.write(body.data)
        }
        output.flush()
    }

    private fun writeStreamBody(
        output: OutputStream,
        method: String,
        response: LocalHttpResponse,
        body: LocalHttpBody.Stream,
    ) {
        val head = buildHead(response, "Content-Length: ${body.contentLength}\r\n")
        output.write(head.toByteArray(Charsets.ISO_8859_1))
        output.flush()
        if (method == METHOD_HEAD || body.contentLength <= 0L) return
        body.open().use { input ->
            copyBounded(input, output, body.contentLength)
        }
        output.flush()
    }

    private fun writeChunkedBody(
        output: OutputStream,
        method: String,
        response: LocalHttpResponse,
        body: LocalHttpBody.Chunked,
    ) {
        try {
            if (method == METHOD_HEAD) {
                output.write(buildHead(response, "").toByteArray(Charsets.ISO_8859_1))
                output.flush()
                return
            }
            val head = buildHead(response, "Transfer-Encoding: chunked\r\n")
            output.write(head.toByteArray(Charsets.ISO_8859_1))
            output.flush()
            val writer = ChunkedWriter { data, offset, length ->
                if (length > 0) {
                    val sizeLine = "${length.toString(HEX_RADIX)}\r\n"
                    output.write(sizeLine.toByteArray(Charsets.ISO_8859_1))
                    output.write(data, offset, length)
                    output.write(CRLF_BYTES)
                    output.flush()
                }
            }
            body.onStream(writer)
            output.write(CHUNKED_END_BYTES)
            output.flush()
        } finally {
            body.onClose()
        }
    }

    private fun buildHead(response: LocalHttpResponse, framingHeader: String): String {
        val builder = StringBuilder()
        val reason = sanitizeHeaderPart(response.reasonPhrase)
        builder.append("HTTP/1.1 ").append(response.statusCode).append(' ').append(reason).append(CRLF)
        builder.append("Content-Type: ").append(sanitizeHeaderPart(response.contentType)).append(CRLF)
        for ((name, value) in response.headers) {
            builder.append(sanitizeHeaderPart(name)).append(": ").append(sanitizeHeaderPart(value)).append(CRLF)
        }
        builder.append(framingHeader)
        builder.append("Connection: close").append(CRLF)
        builder.append(CRLF)
        return builder.toString()
    }

    private fun copyBounded(input: InputStream, output: OutputStream, totalBytes: Long) {
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        var remaining = totalBytes
        while (remaining > 0L) {
            val toRead = minOf(remaining, buffer.size.toLong()).toInt()
            val read = input.read(buffer, 0, toRead)
            if (read == EOF) break
            output.write(buffer, 0, read)
            remaining -= read.toLong()
        }
    }

    private fun sanitizeHeaderPart(value: String): String =
        if ('\r' in value || '\n' in value) value.replace("\r", "").replace("\n", "") else value

    private fun writeBestEffortError(socket: Socket, statusCode: Int, message: String) {
        try {
            val response = LocalHttpResponse.text(statusCode, message)
            writeResponse(socket.getOutputStream(), METHOD_GET, response)
        } catch (e: IOException) {
            Timber.v("LocalHttpServer: could not write %d response - %s", statusCode, e.message)
        }
    }

    private fun trackSocket(socket: Socket): Boolean = synchronized(lock) {
        if (stopped.get()) false else activeSockets.add(socket)
    }

    private fun untrackAndClose(socket: Socket) {
        synchronized(lock) {
            activeSockets.remove(socket)
        }
        closeQuietly(socket)
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (e: IOException) {
            Timber.v("LocalHttpServer: socket already closed - %s", e.message)
        }
    }

    private fun closeQuietly(socket: ServerSocket?) {
        try {
            socket?.close()
        } catch (e: IOException) {
            Timber.v("LocalHttpServer: server socket already closed - %s", e.message)
        }
    }

    private class ByteCounter(var total: Int = 0)

    private class ParsedRequestLine(val method: String, val target: String)

    private sealed interface LineResult {
        data object Eof : LineResult
        data object TooLong : LineResult
        data class Line(val text: String) : LineResult
    }

    private sealed interface ParseResult {
        data object Empty : ParseResult
        data class Ok(val request: LocalHttpRequest) : ParseResult
        data class Error(val response: LocalHttpResponse) : ParseResult
    }

    companion object {
        const val METHOD_GET = "GET"
        const val METHOD_HEAD = "HEAD"

        private const val DEFAULT_HOST = "0.0.0.0"
        private const val DEFAULT_THREAD_PREFIX = "fms-http"
        private const val HTTP_VERSION_PREFIX = "HTTP/1."
        private const val HEADER_ALLOW = "Allow"
        private const val CRLF = "\r\n"
        private val CRLF_BYTES = CRLF.toByteArray(Charsets.ISO_8859_1)
        private val CHUNKED_END_BYTES = "0\r\n\r\n".toByteArray(Charsets.ISO_8859_1)

        private const val UNBOUND_PORT = -1
        private const val EOF = -1
        private const val CARRIAGE_RETURN = 13
        private const val LINE_FEED = 10
        private const val REQUEST_LINE_PARTS = 3
        private const val HEX_RADIX = 16
        private const val NO_TIMEOUT_MS = 0

        private const val ACCEPT_BACKLOG = 16
        private const val CORE_POOL_SIZE = 0
        private const val MAX_CONCURRENT_CLIENTS = 64
        private const val WORKER_KEEP_ALIVE_SECONDS = 30L
        private const val HEADER_READ_TIMEOUT_MS = 10_000
        private const val MAX_REQUEST_HEAD_BYTES = 8_192
        private const val MAX_REQUEST_LINE_BYTES = 2_048
        private const val MAX_HEADER_COUNT = 64
        private const val STREAM_BUFFER_BYTES = 16_384
    }
}
