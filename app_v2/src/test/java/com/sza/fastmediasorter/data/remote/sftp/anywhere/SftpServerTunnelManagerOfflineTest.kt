package com.sza.fastmediasorter.data.remote.sftp.anywhere

import com.sza.fastmediasorter.data.broadcast.auth.BroadcastCredentialRegistry
import com.sza.fastmediasorter.data.broadcast.exchange.ExchangeBroadcastGrants
import com.sza.fastmediasorter.data.broadcast.exchange.ExchangeRelayKeys
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAccountClient
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeFrameCodec
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeTokenStore
import com.sza.fastmediasorter.data.remote.exchange.ExchangeKeepalivePacer
import com.sza.fastmediasorter.data.remote.exchange.InMemoryE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.RecordingPinRecorder
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.domain.model.SftpTunnelState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import timber.log.Timber
import java.io.IOException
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

    @Test
    fun `wakeReconnect interrupts backoff and reconnects immediately`() = runBlocking(Dispatchers.IO) {
        val firstFailed = CountDownLatch(1)
        val reconnected = CountDownLatch(1)
        val attempt = AtomicInteger(0)
        val flakyConnector = object : ExchangeConnector {
            override fun connect(host: String, port: Int, trust: ExchangeTrust): ExchangeConnection {
                if (attempt.getAndIncrement() == 0) {
                    firstFailed.countDown()
                    throw ConnectException("background network blocked")
                }
                reconnected.countDown()
                return ExchangeConnection(Socket(host, port), "SHA256:fake")
            }
        }
        val manager = SftpServerTunnelManager(
            DeviceExchangeAccountClient(flakyConnector, tokens, InMemoryE2eKeyStore(), RecordingPinRecorder()),
            source,
            this,
            Dispatchers.IO,
            broadcastGrants,
            internetAvailable = MutableStateFlow(true),
        )
        thread(isDaemon = true) {
            val stream = exchange.accept()
            read(stream)
            write(stream, DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_WELCOME))
            stream.getInputStream().read()
        }
        try {
            manager.start(localServer.localPort, listOf("192.168.1.5"))
            assertTrue(firstFailed.await(WAIT_SECONDS, TimeUnit.SECONDS))
            delay(SETTLE_MS)
            assertEquals(1, attempt.get())

            manager.wakeReconnect()
            assertTrue(
                "wakeReconnect must reopen control stream before backoff expires",
                reconnected.await(WAKE_TIMEOUT_MS, TimeUnit.MILLISECONDS),
            )
        } finally {
            manager.stop()
            manager.endBroadcast()
        }
    }

    @Test
    fun `networkReconnectSignal interrupts backoff and reconnects immediately`() = runBlocking(Dispatchers.IO) {
        val firstFailed = CountDownLatch(1)
        val reconnected = CountDownLatch(1)
        val attempt = AtomicInteger(0)
        val reconnectSignal = MutableStateFlow(0L)
        val flakyConnector = object : ExchangeConnector {
            override fun connect(host: String, port: Int, trust: ExchangeTrust): ExchangeConnection {
                if (attempt.getAndIncrement() == 0) {
                    firstFailed.countDown()
                    throw ConnectException("background network blocked")
                }
                reconnected.countDown()
                return ExchangeConnection(Socket(host, port), "SHA256:fake")
            }
        }
        val manager = SftpServerTunnelManager(
            DeviceExchangeAccountClient(flakyConnector, tokens, InMemoryE2eKeyStore(), RecordingPinRecorder()),
            source,
            this,
            Dispatchers.IO,
            broadcastGrants,
            internetAvailable = MutableStateFlow(true),
            networkReconnectSignal = reconnectSignal,
        )
        thread(isDaemon = true) {
            val stream = exchange.accept()
            read(stream)
            write(stream, DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_WELCOME))
            stream.getInputStream().read()
        }
        try {
            manager.start(localServer.localPort, listOf("192.168.1.5"))
            assertTrue(firstFailed.await(WAIT_SECONDS, TimeUnit.SECONDS))
            delay(SETTLE_MS)
            assertEquals(1, attempt.get())

            reconnectSignal.value = 1L
            assertTrue(
                "networkReconnectSignal must reopen control stream before backoff expires",
                reconnected.await(WAKE_TIMEOUT_MS, TimeUnit.MILLISECONDS),
            )
        } finally {
            manager.stop()
            manager.endBroadcast()
        }
    }

    @Test
    fun `receive-only proposes foreground keepalive and sends bye on clear while start keeps 120s`() =
        runBlocking(Dispatchers.IO) {
            val control = ArrayBlockingQueue<DeviceExchangeEnvelope>(4)
            val manager = SftpServerTunnelManager(
                DeviceExchangeAccountClient(connector, tokens, InMemoryE2eKeyStore(), RecordingPinRecorder()),
                source,
                this,
                Dispatchers.IO,
                broadcastGrants,
                internetAvailable = MutableStateFlow(true),
            )
            thread(isDaemon = true) {
                repeat(2) {
                    val stream = exchange.accept()
                    control.put(read(stream))
                    write(stream, DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_WELCOME))
                    while (true) {
                        val next = try {
                            DeviceExchangeFrameCodec.read(
                                stream.getInputStream(),
                                DeviceExchangeFrameCodec.MAX_FRAME_BODY_AUTHENTICATED,
                            )
                        } catch (_: IOException) {
                            null
                        } ?: break
                        control.put(next)
                    }
                }
            }
            try {
                assertFalse(manager.hasActiveProducer.value)
                val welcomed = async(start = CoroutineStart.UNDISPATCHED) {
                    manager.controlEvents.first { it.type == DeviceExchangeEnvelope.TYPE_WELCOME }
                }
                manager.setReceiving(entry.identity)
                val receiveHello = poll(control)
                assertEquals(DeviceExchangeEnvelope.TYPE_HELLO, receiveHello.type)
                assertEquals(
                    ExchangeKeepalivePacer.FOREGROUND_PROPOSED_SECONDS,
                    receiveHello.int("keepaliveSeconds"),
                )
                assertFalse(manager.hasActiveProducer.value)
                withTimeout(WAIT_SECONDS * 1_000L) { welcomed.await() }
                assertEquals(DeviceExchangeEnvelope.TYPE_KEEPALIVE, poll(control).type)

                manager.setReceiving(null)
                assertEquals(DeviceExchangeEnvelope.TYPE_BYE, poll(control).type)

                manager.start(localServer.localPort, listOf("192.168.1.5"))
                assertTrue(manager.hasActiveProducer.value)
                val shareHello = poll(control)
                assertEquals(DeviceExchangeEnvelope.TYPE_HELLO, shareHello.type)
                assertEquals(
                    ExchangeKeepalivePacer.PROPOSED_SECONDS,
                    shareHello.int("keepaliveSeconds"),
                )
            } finally {
                manager.stop()
                manager.endBroadcast()
                assertFalse(manager.hasActiveProducer.value)
            }
        }

    @Test
    fun `stop with time-limit reason writes bye with offlineReason and no unpublish`() =
        runBlocking(Dispatchers.IO) {
            val control = ArrayBlockingQueue<DeviceExchangeEnvelope>(4)
            val manager = SftpServerTunnelManager(
                DeviceExchangeAccountClient(connector, tokens, InMemoryE2eKeyStore(), RecordingPinRecorder()),
                source,
                this,
                Dispatchers.IO,
                broadcastGrants,
            )
            thread(isDaemon = true) {
                exchange.accept().use { stream ->
                    control.put(read(stream))
                    write(stream, DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_WELCOME))
                    control.put(read(stream))
                    write(stream, DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_PUBLISHED))
                    while (true) {
                        val next = try {
                            DeviceExchangeFrameCodec.read(
                                stream.getInputStream(),
                                DeviceExchangeFrameCodec.MAX_FRAME_BODY_AUTHENTICATED,
                            )
                        } catch (_: IOException) {
                            null
                        } ?: break
                        control.put(next)
                    }
                }
            }
            try {
                manager.start(localServer.localPort, listOf("192.168.1.5"))
                assertEquals(DeviceExchangeEnvelope.TYPE_HELLO, poll(control).type)
                assertEquals(DeviceExchangeEnvelope.TYPE_PUBLISH, poll(control).type)
                withTimeout(WAIT_SECONDS * 1_000L) {
                    manager.state.first { it is SftpTunnelState.Registered }
                }

                manager.stop(SftpRendezvousDevice.OFFLINE_REASON_TIME_LIMIT)
                val bye = poll(control)
                assertEquals(DeviceExchangeEnvelope.TYPE_BYE, bye.type)
                assertEquals(SftpRendezvousDevice.OFFLINE_REASON_TIME_LIMIT, bye.string("offlineReason"))
            } finally {
                manager.endBroadcast()
            }
        }

    @Test
    fun `stop without reason writes unpublish and plain bye`() =
        runBlocking(Dispatchers.IO) {
            val control = ArrayBlockingQueue<DeviceExchangeEnvelope>(4)
            val manager = SftpServerTunnelManager(
                DeviceExchangeAccountClient(connector, tokens, InMemoryE2eKeyStore(), RecordingPinRecorder()),
                source,
                this,
                Dispatchers.IO,
                broadcastGrants,
            )
            thread(isDaemon = true) {
                exchange.accept().use { stream ->
                    control.put(read(stream))
                    write(stream, DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_WELCOME))
                    control.put(read(stream))
                    write(stream, DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_PUBLISHED))
                    while (true) {
                        val next = try {
                            DeviceExchangeFrameCodec.read(
                                stream.getInputStream(),
                                DeviceExchangeFrameCodec.MAX_FRAME_BODY_AUTHENTICATED,
                            )
                        } catch (_: IOException) {
                            null
                        } ?: break
                        control.put(next)
                    }
                }
            }
            try {
                manager.start(localServer.localPort, listOf("192.168.1.5"))
                assertEquals(DeviceExchangeEnvelope.TYPE_HELLO, poll(control).type)
                assertEquals(DeviceExchangeEnvelope.TYPE_PUBLISH, poll(control).type)
                withTimeout(WAIT_SECONDS * 1_000L) {
                    manager.state.first { it is SftpTunnelState.Registered }
                }

                manager.stop()
                assertEquals(DeviceExchangeEnvelope.TYPE_UNPUBLISH, poll(control).type)
                val bye = poll(control)
                assertEquals(DeviceExchangeEnvelope.TYPE_BYE, bye.type)
                assertNull(bye.string("offlineReason"))
            } finally {
                manager.endBroadcast()
            }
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
        const val WAKE_TIMEOUT_MS = 1_000L
        const val WAIT_SECONDS = 10L
    }
}
