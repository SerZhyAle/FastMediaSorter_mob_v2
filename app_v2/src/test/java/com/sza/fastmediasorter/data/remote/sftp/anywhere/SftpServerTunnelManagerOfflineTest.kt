package com.sza.fastmediasorter.data.remote.sftp.anywhere

import com.sza.fastmediasorter.data.broadcast.auth.BroadcastCredentialRegistry
import com.sza.fastmediasorter.data.broadcast.exchange.ExchangeBroadcastGrants
import com.sza.fastmediasorter.data.broadcast.exchange.ExchangeRelayKeys
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAccountClient
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeFrameCodec
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeTokenStore
import com.sza.fastmediasorter.data.remote.exchange.InMemoryE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.RecordingPinRecorder
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.domain.model.SftpTunnelState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import timber.log.Timber
import java.net.ConnectException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import kotlin.concurrent.thread

class SftpServerTunnelManagerOfflineTest {

    private val exchange = ServerSocket(0)
    private val localServer = ServerSocket(0)
    private val connections = AtomicInteger()

    private val entry = DeviceExchangeAccountEntry(
        host = "127.0.0.1",
        port = exchange.localPort,
        login = "owner",
        deviceId = DEVICE_ID,
        pinnedCertificate = null,
    )
    private val producer = SftpExchangeProducer(entry, SHARE_ID)
    private val record = SftpRendezvousResource(
        resourceId = RESOURCE_ID,
        deviceId = DEVICE_ID,
        kind = SftpRendezvousResource.KIND_SFTP_SHARE,
        name = "Pixel",
        descriptor = "FMSSFTP1:test",
        updatedAtMs = 0,
        writtenAtMs = 0,
        ttlSeconds = 0,
        shareId = SHARE_ID,
        publicPort = 0,
    )

    private val connector = object : ExchangeConnector {
        override fun connect(host: String, port: Int, trust: ExchangeTrust): ExchangeConnection {
            connections.incrementAndGet()
            return ExchangeConnection(Socket(host, port), "SHA256:fake")
        }
    }

    private val tokens = object : DeviceExchangeTokenStore {
        override suspend fun token(entry: DeviceExchangeAccountEntry): String = TOKEN

        override suspend fun save(entry: DeviceExchangeAccountEntry, token: String): Boolean = true

        override suspend fun forget(entry: DeviceExchangeAccountEntry) = Unit
    }

    private val source = object : SftpExchangeProducerSource {
        override suspend fun producer(): SftpExchangeProducer = producer

        override suspend fun shareRecord(
            producer: SftpExchangeProducer,
            port: Int,
            hosts: List<String>,
        ): SftpRendezvousResource = record.copy(descriptor = "FMSSFTP1:${hosts.joinToString()}:$port")
    }

    private val broadcastGrants = ExchangeBroadcastGrants(
        BroadcastCredentialRegistry(Dispatchers.Unconfined),
        ExchangeRelayKeys(),
    )

    @After
    fun tearDown() {
        exchange.close()
        localServer.close()
    }

    @Test
    fun `pauses reconnect attempts while offline and resumes immediately when network returns`() =
        runBlocking(Dispatchers.IO) {
            val online = MutableStateFlow(false)
            val manager = SftpServerTunnelManager(
                DeviceExchangeAccountClient(connector, tokens, InMemoryE2eKeyStore(), RecordingPinRecorder()),
                source,
                this,
                Dispatchers.IO,
                broadcastGrants,
                internetAvailable = online,
            )
            val control = ArrayBlockingQueue<DeviceExchangeEnvelope>(2)
            thread(isDaemon = true) {
                val stream = exchange.accept()
                control.put(read(stream))
                write(stream, DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_WELCOME))
                control.put(read(stream))
                stream.getInputStream().read()
            }
            try {
                manager.start(localServer.localPort, listOf("192.168.1.5"))
                delay(SETTLE_MS)
                assertEquals(0, connections.get())
                assertEquals(SftpTunnelState.Unreachable, manager.state.value)

                online.value = true
                assertEquals(DeviceExchangeEnvelope.TYPE_HELLO, poll(control).type)
                assertEquals(DeviceExchangeEnvelope.TYPE_PUBLISH, poll(control).type)
                assertEquals(1, connections.get())
            } finally {
                manager.stop()
                manager.endBroadcast()
            }
        }

    @Test
    fun `expected offline ConnectException logs single line without stacktrace while SSLException keeps stacktrace`() =
        runBlocking(Dispatchers.IO) {
            val logs = CopyOnWriteArrayList<Pair<String, Throwable?>>()
            val tree = object : Timber.Tree() {
                override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                    logs.add(message to t)
                }
            }
            Timber.plant(tree)
            val offlineLatch = CountDownLatch(1)
            val sslLatch = CountDownLatch(1)
            val failingConnector = object : ExchangeConnector {
                private val attempt = AtomicInteger(0)
                override fun connect(host: String, port: Int, trust: ExchangeTrust): ExchangeConnection {
                    return when (attempt.getAndIncrement()) {
                        0 -> {
                            offlineLatch.countDown()
                            throw ConnectException("connect failed: ENETUNREACH (Network is unreachable)")
                        }
                        else -> {
                            sslLatch.countDown()
                            throw SSLHandshakeException("handshake aborted")
                        }
                    }
                }
            }
            val online = MutableStateFlow(true)
            val manager = SftpServerTunnelManager(
                DeviceExchangeAccountClient(failingConnector, tokens, InMemoryE2eKeyStore(), RecordingPinRecorder()),
                source,
                this,
                Dispatchers.IO,
                broadcastGrants,
                internetAvailable = online,
            )
            try {
                manager.start(localServer.localPort, listOf("192.168.1.5"))
                assertTrue(offlineLatch.await(WAIT_SECONDS, TimeUnit.SECONDS))
                assertTrue(sslLatch.await(WAIT_SECONDS, TimeUnit.SECONDS))
                delay(SETTLE_MS)
            } finally {
                manager.stop()
                manager.endBroadcast()
                Timber.uproot(tree)
            }

            val offlineLog = logs.first { it.first.contains("ConnectException") }
            assertNull("expected offline error must not log stacktrace", offlineLog.second)
            assertTrue(offlineLog.first.contains("ENETUNREACH"))
            assertFalse(offlineLog.first.contains("\n"))

            val sslLog = logs.first { it.second is SSLHandshakeException }
            assertTrue(sslLog.first.contains("exchange server unreachable"))
        }

    private fun read(socket: Socket): DeviceExchangeEnvelope =
        checkNotNull(
            DeviceExchangeFrameCodec.read(
                socket.getInputStream(),
                DeviceExchangeFrameCodec.MAX_FRAME_BODY_AUTHENTICATED,
            ),
        )

    private fun write(socket: Socket, envelope: DeviceExchangeEnvelope) =
        DeviceExchangeFrameCodec.write(socket.getOutputStream(), envelope)

    private fun poll(queue: ArrayBlockingQueue<DeviceExchangeEnvelope>): DeviceExchangeEnvelope =
        checkNotNull(queue.poll(WAIT_SECONDS, TimeUnit.SECONDS))

    private companion object {
        const val DEVICE_ID = "AAAAAAAAAAAAAAAAAAAAAA"
        const val SHARE_ID = "BBBBBBBBBBBBBBBBBBBBBB"
        const val RESOURCE_ID = "CCCCCCCCCCCCCCCCCCCCCC"
        const val TOKEN = "device-token"
        const val SETTLE_MS = 300L
        const val WAIT_SECONDS = 10L
    }
}
