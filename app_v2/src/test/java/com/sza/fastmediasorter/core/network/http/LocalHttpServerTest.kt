package com.sza.fastmediasorter.core.network.http

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

class LocalHttpServerTest {

    private var server: LocalHttpServer? = null

    @After
    fun tearDown() {
        server?.stop()
    }

    private fun findFreePort(): Int = ServerSocket(0).use { it.localPort }

    private fun startServer(handler: (LocalHttpRequest) -> LocalHttpResponse): Int {
        val port = findFreePort()
        val srv = LocalHttpServer(host = LOOPBACK, port = port, handler = handler)
        srv.start()
        server = srv
        return port
    }

    private fun rawExchange(port: Int, request: String): String = Socket(LOOPBACK, port).use { socket ->
        socket.soTimeout = TIMEOUT_MS
        socket.getOutputStream().apply {
            write(request.toByteArray(Charsets.ISO_8859_1))
            flush()
        }
        val out = ByteArrayOutputStream()
        socket.getInputStream().copyTo(out)
        out.toString(Charsets.ISO_8859_1.name())
    }

    @Test
    fun `GET bytes strips query from path and reads headers case-insensitively`() {
        var captured: LocalHttpRequest? = null
        val port = startServer { req ->
            captured = req
            LocalHttpResponse.text(LocalHttpResponse.STATUS_OK, "hello")
        }

        val conn = (URL("http://$LOOPBACK:$port/sample?a=1&b=2").openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("X-Custom-Header", "value-1")
        }
        try {
            assertEquals(200, conn.responseCode)
            assertEquals("hello", conn.inputStream.bufferedReader().readText())
            assertEquals("/sample", captured?.path)
            assertEquals("/sample?a=1&b=2", captured?.rawTarget)
            assertEquals("value-1", captured?.header("x-custom-header"))
        } finally {
            conn.disconnect()
        }
    }

    @Test
    fun `HEAD omits body and does not invoke stream open`() {
        val opened = AtomicBoolean(false)
        val port = startServer { req ->
            when (req.path) {
                "/bytes" -> LocalHttpResponse.text(LocalHttpResponse.STATUS_OK, "payload")
                else -> LocalHttpResponse.stream(
                    LocalHttpResponse.STATUS_OK,
                    "application/octet-stream",
                    42L,
                ) {
                    opened.set(true)
                    ByteArrayInputStream(ByteArray(42))
                }
            }
        }

        val bytesHead = rawExchange(port, "HEAD /bytes HTTP/1.1\r\nHost: $LOOPBACK\r\n\r\n")
        assertTrue(bytesHead.startsWith("HTTP/1.1 200 OK\r\n"))
        assertTrue(bytesHead.contains("Content-Length: 7\r\n"))
        assertEquals("", bytesHead.substringAfter("\r\n\r\n"))

        val streamHead = rawExchange(port, "HEAD /stream HTTP/1.1\r\nHost: $LOOPBACK\r\n\r\n")
        assertTrue(streamHead.startsWith("HTTP/1.1 200 OK\r\n"))
        assertTrue(streamHead.contains("Content-Length: 42\r\n"))
        assertEquals("", streamHead.substringAfter("\r\n\r\n"))
        assertFalse(opened.get())
    }

    @Test
    fun `duplicate response headers preserve exact wire order`() {
        val port = startServer {
            LocalHttpResponse.empty(
                LocalHttpResponse.STATUS_UNAUTHORIZED,
                headers = listOf(
                    "WWW-Authenticate" to "Digest algorithm=SHA-256",
                    "WWW-Authenticate" to "Digest algorithm=MD5",
                ),
            )
        }

        val raw = rawExchange(port, "GET /protected HTTP/1.1\r\nHost: $LOOPBACK\r\n\r\n")
        val first = raw.indexOf("WWW-Authenticate: Digest algorithm=SHA-256\r\n")
        val second = raw.indexOf("WWW-Authenticate: Digest algorithm=MD5\r\n")
        assertTrue(first > 0)
        assertTrue(second > first)
    }

    @Test
    fun `stream response copies exact contentLength and closes input stream`() {
        val closed = AtomicBoolean(false)
        val source = object : ByteArrayInputStream("0123456789ABCDEF".toByteArray(Charsets.US_ASCII)) {
            override fun close() {
                closed.set(true)
                super.close()
            }
        }
        val port = startServer {
            LocalHttpResponse.stream(LocalHttpResponse.STATUS_OK, "text/plain", 6L) { source }
        }

        val conn = (URL("http://$LOOPBACK:$port/slice").openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
        }
        try {
            assertEquals(200, conn.responseCode)
            assertEquals("012345", conn.inputStream.bufferedReader().readText())
            assertTrue(closed.get())
        } finally {
            conn.disconnect()
        }
    }

    @Test
    fun `chunked response emits framing, terminator, and calls onClose`() {
        val closed = AtomicBoolean(false)
        val port = startServer {
            LocalHttpResponse.chunked(
                LocalHttpResponse.STATUS_OK,
                "audio/aac",
                onStream = { writer ->
                    writer.writeChunk("abc".toByteArray(Charsets.US_ASCII))
                    writer.writeChunk("defgh".toByteArray(Charsets.US_ASCII))
                },
                onClose = { closed.set(true) },
            )
        }

        val raw = rawExchange(port, "GET /live HTTP/1.1\r\nHost: $LOOPBACK\r\n\r\n")
        assertTrue(raw.contains("Transfer-Encoding: chunked\r\n"))
        assertEquals("3\r\nabc\r\n5\r\ndefgh\r\n0\r\n\r\n", raw.substringAfter("\r\n\r\n"))
        assertTrue(closed.get())
    }

    @Test
    fun `POST returns 405 with Allow header`() {
        val port = startServer { LocalHttpResponse.text(LocalHttpResponse.STATUS_OK, "ok") }
        val raw = rawExchange(port, "POST /any HTTP/1.1\r\nHost: $LOOPBACK\r\n\r\n")
        assertTrue(raw.startsWith("HTTP/1.1 405 Method Not Allowed\r\n"))
        assertTrue(raw.contains("Allow: GET, HEAD\r\n"))
    }

    @Test
    fun `malformed request line returns 400`() {
        val port = startServer { LocalHttpResponse.text(LocalHttpResponse.STATUS_OK, "ok") }
        val raw = rawExchange(port, "BADLINE\r\n\r\n")
        assertTrue(raw.startsWith("HTTP/1.1 400 Bad Request\r\n"))
    }

    @Test
    fun `oversized request headers return 431`() {
        val port = startServer { LocalHttpResponse.text(LocalHttpResponse.STATUS_OK, "ok") }
        val hugeHeader = "X-Big: " + "a".repeat(9_000) + "\r\n"
        val raw = rawExchange(port, "GET / HTTP/1.1\r\nHost: $LOOPBACK\r\n$hugeHeader\r\n")
        assertTrue(raw.startsWith("HTTP/1.1 431 Request Header Fields Too Large\r\n"))
    }

    @Test
    fun `header CR LF characters are stripped to prevent injection`() {
        val port = startServer {
            LocalHttpResponse.text(
                LocalHttpResponse.STATUS_OK,
                "ok",
                headers = listOf("icy-name" to "Good\r\nInjected: evil"),
            )
        }
        val raw = rawExchange(port, "GET / HTTP/1.1\r\nHost: $LOOPBACK\r\n\r\n")
        assertFalse(raw.contains("\r\nInjected: evil\r\n"))
        assertTrue(raw.contains("icy-name: GoodInjected: evil\r\n"))
    }

    @Test
    fun `stop releases bound port`() {
        val port = startServer { LocalHttpResponse.text(LocalHttpResponse.STATUS_OK, "ok") }
        val srv = requireNotNull(server)
        assertTrue(srv.isAlive)

        srv.stop()
        assertFalse(srv.isAlive)
        assertTrue(refusesConnections(port))
    }

    // On Linux a listening socket closed while its accept thread is blocked is released only when that thread
    // returns, so the port can take one more connection right after stop().
    private fun refusesConnections(port: Int): Boolean {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        var refused = false
        while (!refused && System.currentTimeMillis() < deadline) {
            refused = runCatching { Socket(LOOPBACK, port).close() }.isFailure
            if (!refused) Thread.sleep(REFUSAL_POLL_MS)
        }
        return refused
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val TIMEOUT_MS = 3_000
        const val REFUSAL_POLL_MS = 10L
    }
}
