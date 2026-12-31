package com.sza.fastmediasorter.data.broadcast.exchange

import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnection
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnector
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class BroadcastLoopbackBridgesTest {

    private val upstream = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private val closeables = mutableListOf<AutoCloseable>(upstream)

    @After
    fun tearDown() {
        closeables.asReversed().forEach { runCatching { it.close() } }
    }

    @Test
    fun closeByBroadcastIdClosesMatchingBridgesAndKeepsOthersOpen() {
        val connector = mockk<ExchangeConnector>()
        val bridges = BroadcastLoopbackBridges(connector)
        val server = ExchangeServer("exchange.example", EXCHANGE_PORT)
        val relayA = BroadcastExchangeEndpoint.Relay(
            url = "https://exchange.example/v2/b/broadcast-a/stream",
            server = server,
            broadcastId = "broadcast-a",
            certFingerprint = "pin-a",
            groupKey = null,
        )
        val relayB = BroadcastExchangeEndpoint.Relay(
            url = "https://exchange.example/v2/b/broadcast-b/stream",
            server = server,
            broadcastId = "broadcast-b",
            certFingerprint = "pin-b",
            groupKey = null,
        )
        val portA = bridges.sealedRelayPort(relayA, ByteArray(KEY_BYTES))
        val portB = bridges.sealedRelayPort(relayB, ByteArray(KEY_BYTES))
        closeables += AutoCloseable { bridges.closePort(portA) }
        closeables += AutoCloseable { bridges.closePort(portB) }

        bridges.closeByBroadcastId("broadcast-a")

        // On Linux a listening socket closed while its accept thread is blocked is released only when that thread
        // returns, so the port can take one more connection right after close().
        waitUntilPortClosed(portA)
        Socket(BroadcastExchangeEndpoints.LOOPBACK_HOST, portB).use { assertTrue(it.isConnected) }
    }

    @Test
    fun endedSealedRelayProxyIsEvictedSoNextResolutionOpensFreshPort() {
        val connector = mockk<ExchangeConnector>()
        every { connector.connect(any(), any(), any()) } answers {
            ExchangeConnection(Socket(InetAddress.getLoopbackAddress(), upstream.localPort), "")
        }
        serveHead("410 Gone")
        val bridges = BroadcastLoopbackBridges(connector)
        val server = ExchangeServer("exchange.example", EXCHANGE_PORT)
        val relay = BroadcastExchangeEndpoint.Relay(
            url = "https://exchange.example/v2/b/broadcast-ended/stream",
            server = server,
            broadcastId = "broadcast-ended",
            certFingerprint = "pin-a",
            groupKey = null,
        )
        val groupKey = ByteArray(KEY_BYTES)
        val firstPort = bridges.sealedRelayPort(relay, groupKey)
        closeables += AutoCloseable { bridges.closePort(firstPort) }

        val answer = Socket(BroadcastExchangeEndpoints.LOOPBACK_HOST, firstPort).use { client ->
            client.soTimeout = TIMEOUT_MS
            client.getOutputStream().apply {
                write(
                    "GET /v2/b/broadcast-ended/stream HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(
                        Charsets.US_ASCII
                    )
                )
                flush()
            }
            String(client.getInputStream().readBytes(), Charsets.US_ASCII)
        }
        assertTrue(answer, answer.startsWith("HTTP/1.1 410 Gone"))

        waitUntilPortClosed(firstPort)
        val secondPort = bridges.sealedRelayPort(relay, groupKey)
        closeables += AutoCloseable { bridges.closePort(secondPort) }
        assertNotEquals(firstPort, secondPort)
    }

    private fun waitUntilPortClosed(port: Int) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val refused = runCatching { Socket(BroadcastExchangeEndpoints.LOOPBACK_HOST, port).close() }.isFailure
            if (refused) return
            Thread.sleep(POLL_MS)
        }
        assertTrue("Expected bridge port $port to close", false)
    }

    private fun serveHead(status: String) {
        thread(isDaemon = true) {
            upstream.accept().use { peer ->
                val input = peer.getInputStream()
                var line = readLine(input)
                while (line.isNotEmpty()) line = readLine(input)
                val head = "HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                peer.getOutputStream().apply {
                    write(head.toByteArray(Charsets.US_ASCII))
                    flush()
                }
            }
        }
    }

    private fun readLine(input: java.io.InputStream): String {
        val line = StringBuilder()
        var byte = input.read()
        while (byte >= 0 && byte != '\n'.code) {
            if (byte != '\r'.code) line.append(byte.toChar())
            byte = input.read()
        }
        return line.toString()
    }

    private companion object {
        const val EXCHANGE_PORT = 24_500
        const val KEY_BYTES = 32
        const val TIMEOUT_MS = 10_000
        const val POLL_MS = 25L
    }
}
