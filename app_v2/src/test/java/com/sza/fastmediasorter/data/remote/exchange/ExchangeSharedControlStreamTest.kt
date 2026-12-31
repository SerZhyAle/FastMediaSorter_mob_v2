package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonArray
import com.sza.fastmediasorter.data.broadcast.auth.BroadcastCredentialRegistry
import com.sza.fastmediasorter.data.broadcast.exchange.ExchangeBroadcastGrants
import com.sza.fastmediasorter.data.broadcast.exchange.ExchangeRelayKeys
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnection
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnector
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeTrust
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpExchangeProducer
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpExchangeProducerSource
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeStreamHealth
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.domain.model.SftpTunnelState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Verifies DEVICE-EXCHANGE 1.53 item JS: tunnel, receiver, directory watcher, circle, and file-inbox
 * share one control stream per `(account entry, deviceId)` with zero `session-replaced` collisions.
 */
class ExchangeSharedControlStreamTest {

    private val exchange = ServerSocket(0)
    private val localServer = ServerSocket(0)
    private val acceptedSockets = Collections.synchronizedList(mutableListOf<Socket>())
    private val connections = AtomicInteger(0)
    private val replacedCount = AtomicInteger(0)
    private val byeReceived = CountDownLatch(1)
    private val activeControl = AtomicReference<Socket?>(null)
    private val controlLock = Any()

    @Volatile
    private var serverRunning = true

    @Volatile
    private var sendExternalReplace = false

    private val entry = DeviceExchangeAccountEntry(
        host = LOOPBACK,
        port = exchange.localPort,
        login = "owner",
        deviceId = DEVICE_ID,
        pinnedCertificate = null,
    )
    private val producer = SftpExchangeProducer(entry, SHARE_ID)
    private val shareRecord = SftpRendezvousResource(
        resourceId = RESOURCE_ID,
        deviceId = DEVICE_ID,
        kind = SftpRendezvousResource.KIND_SFTP_SHARE,
        name = "Phone",
        descriptor = "FMSSFTP1:test",
        updatedAtMs = 0L,
        writtenAtMs = 0L,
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
        ): SftpRendezvousResource = shareRecord.copy(descriptor = "FMSSFTP1:${hosts.joinToString()}:$port")
    }

    private val broadcastGrants = ExchangeBroadcastGrants(
        BroadcastCredentialRegistry(Dispatchers.Unconfined),
        ExchangeRelayKeys(),
    )

    @After
    fun tearDown() {
        serverRunning = false
        synchronized(acceptedSockets) {
            acceptedSockets.forEach { socket ->
                runCatching { socket.close() }
            }
            acceptedSockets.clear()
        }
        runCatching { exchange.close() }
        runCatching { localServer.close() }
    }

    @Test
    fun `tunnel start refresh circle and file inbox share one control stream`() = runBlocking(Dispatchers.IO) {
        startServerLoop()
        val stack = createStack(this)
        try {
            stack.tunnel.start(localServer.localPort, listOf("192.168.1.5"))
            withTimeout(WAIT_MS) { stack.tunnel.state.first { it is SftpTunnelState.Registered } }

            stack.tunnel.start(localServer.localPort, listOf("192.168.1.9"))
            val circleList = async { stack.accountClient.listCircleBoxes(entry) }
            val circlePut = async { stack.accountClient.putCircleRecord(entry, null) }
            val fileList = async { stack.fileInbox.listPending(entry, ExchangeClipboardKeySource { null }) }
            val fileAck = async { stack.fileInbox.ack(entry, TRANSFER_ID) }
            awaitAll(circleList, circlePut, fileList, fileAck)

            val queue = (fileList.await().result as ExchangeFileInboxOutcome.Done).value as ExchangeFileListResult.Queue
            val ack = (fileAck.await().result as ExchangeFileInboxOutcome.Done).value as ExchangeFileAckResult.Refused
            assertTrue(queue.records.isEmpty())
            assertEquals(DeviceExchangeEnvelope.REASON_NOT_FOUND, ack.reason)
            assertEquals(DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_QUEUE, circleList.await().type)
            assertEquals(1, connections.get())
            assertEquals(0, replacedCount.get())
            assertTrue(stack.tunnel.state.value is SftpTunnelState.Registered)
        } finally {
            stack.tunnel.stop()
            stack.tunnel.endBroadcast()
        }
    }

    @Test
    fun `three concurrent users without persistent owner share one on-demand connection`() =
        runBlocking(Dispatchers.IO) {
            startServerLoop()
            val stack = createStack(this)
            val dir = async { stack.accountClient.listDirectory(entry) }
            val circle = async { stack.accountClient.listCircleBoxes(entry) }
            val inbox = async { stack.fileInbox.listPending(entry, ExchangeClipboardKeySource { null }) }
            awaitAll(dir, circle, inbox)

            assertEquals(1L, dir.await().revision)
            assertEquals(DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_QUEUE, circle.await().type)
            val queue = (inbox.await().result as ExchangeFileInboxOutcome.Done).value as ExchangeFileListResult.Queue
            assertTrue(queue.records.isEmpty())
            assertEquals(1, connections.get())
            assertEquals(0, replacedCount.get())
            assertTrue(byeReceived.await(WAIT_MS, TimeUnit.MILLISECONDS))
        }

    @Test
    fun `receiver control stream watcher circle and file inbox share one connection`() =
        runBlocking(Dispatchers.IO) {
            startServerLoop()
            val stack = createStack(this)
            val runJob = launch(Dispatchers.IO) { stack.receivers.run(MutableStateFlow(listOf(entry))) }
            try {
                withTimeout(WAIT_MS) {
                    stack.receivers.streamHealth.first { it[entry.identity] is ExchangeStreamHealth.Connected }
                }
                val watched = withTimeout(WAIT_MS) { stack.watcher.watch(entry).first() }
                assertEquals(1L, watched.revision)

                val circle = async { stack.accountClient.listCircleBoxes(entry) }
                val inbox = async { stack.fileInbox.listPending(entry, ExchangeClipboardKeySource { null }) }
                awaitAll(circle, inbox)

                assertEquals(DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_QUEUE, circle.await().type)
                val queue =
                    (inbox.await().result as ExchangeFileInboxOutcome.Done).value as ExchangeFileListResult.Queue
                assertTrue(queue.records.isEmpty())
                assertEquals(1, connections.get())
                assertEquals(0, replacedCount.get())
            } finally {
                runJob.cancelAndJoin()
            }
        }

    @Test
    fun `external session-replaced still reports SessionReplaced health`() = runBlocking(Dispatchers.IO) {
        sendExternalReplace = true
        startServerLoop()
        val stack = createStack(this)
        val runJob = launch(Dispatchers.IO) { stack.receivers.run(MutableStateFlow(listOf(entry))) }
        try {
            val health = withTimeout(WAIT_MS) {
                stack.receivers.streamHealth.first { it[entry.identity] is ExchangeStreamHealth.SessionReplaced }
            }
            assertEquals(ExchangeStreamHealth.SessionReplaced, health[entry.identity])
        } finally {
            runJob.cancelAndJoin()
        }
    }

    private fun createStack(scope: CoroutineScope): Stack {
        lateinit var router: ExchangeLiveControlRouter
        lateinit var receivers: ExchangeReceiverControlStreams
        lateinit var tunnel: SftpServerTunnelManager
        val liveAccess = object : ExchangeLiveControlAccess {
            override fun lookup(identity: String): LiveControlLookup = router.lookup(identity)
            override fun lookup(identity: String, deviceId: String?): LiveControlLookup =
                router.lookup(identity, deviceId)
            override suspend fun <T> withControlStream(
                entry: DeviceExchangeAccountEntry,
                fallbackOpen: suspend () -> DeviceExchangeSession,
                block: suspend (LiveControlStream) -> T,
            ): T = router.withControlStream(entry, fallbackOpen, block)
        }
        val accountClient = DeviceExchangeAccountClient(
            connector = connector,
            tokens = tokens,
            e2eKeys = InMemoryE2eKeyStore(),
            pins = RecordingPinRecorder(),
            liveControl = liveAccess,
        )
        tunnel = SftpServerTunnelManager(
            client = accountClient,
            source = source,
            appScope = scope,
            ioDispatcher = Dispatchers.IO,
            broadcastGrants = broadcastGrants,
            internetAvailable = MutableStateFlow(true),
            onBeforeOpenControl = { identity, deviceId ->
                receivers.relinquish(identity, deviceId)
                router.yieldOnDemand(identity, deviceId)
            },
        )
        receivers = ExchangeReceiverControlStreams(
            client = accountClient,
            ioDispatcher = Dispatchers.IO,
            internetAvailable = MutableStateFlow(true),
            tunnelOwner = { identity, deviceId -> tunnel.ownsControl(identity, deviceId) },
            onBeforeOpenControl = { identity, deviceId -> router.yieldOnDemand(identity, deviceId) },
        )
        router = ExchangeLiveControlRouter(tunnel, receivers, Dispatchers.IO)
        val watcher = DeviceExchangeDirectoryWatcher(accountClient, receivers, Dispatchers.IO) { tunnel }
        val fileInbox = DeviceExchangeFileInboxClient(accountClient, liveAccess)
        return Stack(accountClient, tunnel, receivers, watcher, fileInbox)
    }

    private fun startServerLoop() {
        thread(isDaemon = true) {
            while (serverRunning) {
                val socket = try {
                    exchange.accept()
                } catch (_: IOException) {
                    break
                }
                acceptedSockets.add(socket)
                thread(isDaemon = true) { serveClient(socket) }
            }
        }
    }

    private fun serveClient(socket: Socket) {
        socket.use { stream ->
            try {
                handleAuthenticatedClient(stream)
            } catch (_: IOException) {
                // Socket closed during test teardown or replacement.
            } finally {
                synchronized(controlLock) {
                    if (activeControl.get() === stream) activeControl.set(null)
                }
            }
        }
    }

    private fun handleAuthenticatedClient(stream: Socket) {
        val hello = readFrame(stream)
        if (hello?.type != DeviceExchangeEnvelope.TYPE_HELLO) return
        writeFrame(stream, welcomeEnvelope())
        if (sendExternalReplace) {
            sendExternalReplace = false
            if (readFrame(stream) != null) {
                writeFrame(stream, DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_SESSION_REPLACED))
            }
        } else {
            serveControlLoop(stream)
        }
    }

    private fun serveControlLoop(stream: Socket) {
        var keepOpen = true
        while (keepOpen && serverRunning) {
            val frame = readFrame(stream) ?: break
            registerControlStream(stream)
            val reply = answerFor(frame)
            if (reply != null) writeFrame(stream, reply)
            if (frame.type == DeviceExchangeEnvelope.TYPE_BYE) {
                byeReceived.countDown()
                keepOpen = false
            }
        }
    }

    private fun registerControlStream(stream: Socket) {
        val displaced = synchronized(controlLock) {
            val previous = activeControl.getAndSet(stream)
            if (previous != null && previous !== stream) {
                replacedCount.incrementAndGet()
                previous
            } else {
                null
            }
        }
        if (displaced != null) {
            runCatching {
                writeFrame(displaced, DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_SESSION_REPLACED))
                displaced.close()
            }
        }
    }

    private fun answerFor(frame: DeviceExchangeEnvelope): DeviceExchangeEnvelope? = when (frame.type) {
        DeviceExchangeEnvelope.TYPE_KEEPALIVE -> DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_KEEPALIVE)
        DeviceExchangeEnvelope.TYPE_PUBLISH -> DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_PUBLISHED) {
            addProperty("publicPort", 0)
        }
        DeviceExchangeEnvelope.TYPE_LIST -> directoryEnvelope()
        DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_LIST -> DeviceExchangeEnvelope.of(
            DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_QUEUE
        ) {
            add(DeviceExchangeEnvelope.KEY_RECORDS, JsonArray())
            addProperty(DeviceExchangeEnvelope.KEY_MORE, false)
        }
        DeviceExchangeEnvelope.TYPE_CIRCLE_RECORD_PUT -> DeviceExchangeEnvelope.of(
            DeviceExchangeEnvelope.TYPE_CIRCLE_OK
        )
        DeviceExchangeEnvelope.TYPE_FILE_LIST -> DeviceExchangeEnvelope.of(
            DeviceExchangeEnvelope.TYPE_FILE_QUEUE
        ) {
            add(DeviceExchangeEnvelope.KEY_RECORDS, JsonArray())
            addProperty(DeviceExchangeEnvelope.KEY_MORE, false)
        }
        DeviceExchangeEnvelope.TYPE_FILE_ACK -> DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_REFUSED) {
            addProperty(DeviceExchangeEnvelope.KEY_REASON, DeviceExchangeEnvelope.REASON_NOT_FOUND)
        }
        else -> null
    }

    private fun welcomeEnvelope() = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_WELCOME) {
        addProperty("account", "owner")
        addProperty("accountKind", "member")
        addProperty("keepaliveSeconds", KEEPALIVE_SECONDS)
        add(
            "features",
            JsonArray().apply {
                add("directory")
                add("tunnel")
                add("files")
                add("sealed")
                add("circle")
            },
        )
    }

    private fun directoryEnvelope() = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_DIRECTORY) {
        addProperty("revision", 1L)
        add("devices", JsonArray())
        add("resources", JsonArray())
        add("broadcasts", JsonArray())
    }

    private fun readFrame(socket: Socket): DeviceExchangeEnvelope? = DeviceExchangeFrameCodec.read(
        socket.getInputStream(),
        DeviceExchangeFrameCodec.MAX_FRAME_BODY_AUTHENTICATED,
    )

    private fun writeFrame(socket: Socket, envelope: DeviceExchangeEnvelope) =
        DeviceExchangeFrameCodec.write(socket.getOutputStream(), envelope)

    private class Stack(
        val accountClient: DeviceExchangeAccountClient,
        val tunnel: SftpServerTunnelManager,
        val receivers: ExchangeReceiverControlStreams,
        val watcher: DeviceExchangeDirectoryWatcher,
        val fileInbox: DeviceExchangeFileInboxClient,
    )

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val DEVICE_ID = "AAAAAAAAAAAAAAAAAAAAAA"
        const val SHARE_ID = "BBBBBBBBBBBBBBBBBBBBBB"
        const val RESOURCE_ID = "CCCCCCCCCCCCCCCCCCCCCC"
        const val TRANSFER_ID = "TransferId000000000001"
        const val TOKEN = "device-token"
        const val KEEPALIVE_SECONDS = 60
        const val WAIT_MS = 5_000L
    }
}
