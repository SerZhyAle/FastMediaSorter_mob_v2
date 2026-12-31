package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonArray
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnection
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnector
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeTrust
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class DeviceExchangeDirectoryWatcherTest {

    private lateinit var exchange: ServerSocket
    private val acceptedSockets = Collections.synchronizedList(mutableListOf<Socket>())
    private val uncaughtErrors = CopyOnWriteArrayList<Throwable>()
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    @Volatile
    private var serverRunning = true

    @Before
    fun setUp() {
        exchange = ServerSocket(0)
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, throwable ->
            uncaughtErrors.add(throwable)
        }
    }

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
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
    }

    @Test
    fun `no token throws DeviceExchangeNotEnrolledException without connecting or crashing`() =
        runBlocking(Dispatchers.IO) {
            val connectCount = AtomicInteger(0)
            val watcher = createWatcher(
                tokenValue = null,
                onConnect = {
                    connectCount.incrementAndGet()
                    throw ConnectException("should not connect")
                },
            )
            val entry = sampleEntry()

            val thrown = try {
                watcher.watch(entry).first()
                null
            } catch (e: DeviceExchangeNotEnrolledException) {
                e
            }

            assertNotNull(thrown)
            assertEquals(0, connectCount.get())
            assertEquals(0, watcher.activeStandaloneStreamCount())
            assertTrue(uncaughtErrors.isEmpty())
        }

    @Test
    fun `refused hello delivers error to concurrent collectors and cleans up stream`() =
        runBlocking(Dispatchers.IO) {
            val connectCount = AtomicInteger(0)
            startServer { socket ->
                socket.use { stream ->
                    val hello = readFrame(stream)
                    if (hello?.type == DeviceExchangeEnvelope.TYPE_HELLO) {
                        writeFrame(
                            stream,
                            DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_REFUSED) {
                                addProperty(
                                    DeviceExchangeEnvelope.KEY_REASON,
                                    DeviceExchangeEnvelope.REASON_DEVICE_REVOKED,
                                )
                            },
                        )
                    }
                }
            }
            val tokenRef = AtomicReference<String?>(TOKEN)
            val watcher = createWatcher(
                tokenProvider = { tokenRef.get() },
                onConnect = {
                    connectCount.incrementAndGet()
                    ExchangeConnection(Socket(LOOPBACK, exchange.localPort), "SHA256:fake")
                },
            )
            val entry = sampleEntry()

            val first = async { captureRefused(watcher, entry) }
            val second = async { captureRefused(watcher, entry) }
            val r1 = first.await()
            val r2 = second.await()

            assertEquals(DeviceExchangeEnvelope.REASON_DEVICE_REVOKED, r1?.reason)
            assertEquals(DeviceExchangeEnvelope.REASON_DEVICE_REVOKED, r2?.reason)
            assertEquals(0, watcher.activeStandaloneStreamCount())

            // Re-enrolling restores the token and a fresh watch opens a new connection.
            tokenRef.set(TOKEN)
            val countBeforeRetry = connectCount.get()
            val r3 = captureRefused(watcher, entry)
            assertEquals(DeviceExchangeEnvelope.REASON_DEVICE_REVOKED, r3?.reason)
            assertTrue(connectCount.get() > countBeforeRetry)
            assertEquals(0, watcher.activeStandaloneStreamCount())
            assertTrue(uncaughtErrors.isEmpty())
        }

    @Test
    fun `unreachable server delivers IOException to concurrent collectors and cleans up stream`() =
        runBlocking(Dispatchers.IO) {
            val watcher = createWatcher(
                tokenValue = TOKEN,
                onConnect = { throw ConnectException("connection refused") },
            )
            val entry = sampleEntry()

            val first = async { captureIoFailure(watcher, entry) }
            val second = async { captureIoFailure(watcher, entry) }
            assertNotNull(first.await())
            assertNotNull(second.await())
            assertEquals(0, watcher.activeStandaloneStreamCount())
            assertTrue(uncaughtErrors.isEmpty())
        }

    @Test
    fun `socket closed during cancel ends cleanly without uncaught exception`() =
        runBlocking(Dispatchers.IO) {
            val serverSawClose = CountDownLatch(1)
            startServer { socket ->
                socket.use { stream ->
                    try {
                        val hello = readFrame(stream) ?: return@use
                        if (hello.type != DeviceExchangeEnvelope.TYPE_HELLO) return@use
                        writeFrame(stream, welcomeEnvelope())
                        // Drain list + subscribe then send directory rev 1 and hold socket open.
                        readFrame(stream)
                        readFrame(stream)
                        writeFrame(stream, directoryEnvelope())
                        while (serverRunning && readFrame(stream) != null) {
                            // Keep stream open until client cancels and closes socket.
                        }
                    } catch (_: IOException) {
                        // Expected when client closes socket during cancel.
                    } finally {
                        serverSawClose.countDown()
                    }
                }
            }
            val watcher = createWatcher(
                tokenValue = TOKEN,
                onConnect = { ExchangeConnection(Socket(LOOPBACK, exchange.localPort), "SHA256:fake") },
            )
            val entry = sampleEntry()
            val gotDirectory = CountDownLatch(1)

            val job = launch(Dispatchers.IO) {
                watcher.watch(entry).collect { dir ->
                    if (dir.revision == 1L) gotDirectory.countDown()
                }
            }

            assertTrue(gotDirectory.await(WAIT_MS, TimeUnit.MILLISECONDS))
            job.cancelAndJoin()
            assertTrue(serverSawClose.await(WAIT_MS, TimeUnit.MILLISECONDS))
            awaitZeroStreams(watcher)
            assertEquals(0, watcher.activeStandaloneStreamCount())
            assertTrue(uncaughtErrors.isEmpty())
        }

    private suspend fun captureRefused(
        watcher: DeviceExchangeDirectoryWatcher,
        entry: DeviceExchangeAccountEntry,
    ): DeviceExchangeRefusedException? = try {
        withTimeout(WAIT_MS) { watcher.watch(entry).first() }
        null
    } catch (e: DeviceExchangeRefusedException) {
        e
    }

    private suspend fun captureIoFailure(
        watcher: DeviceExchangeDirectoryWatcher,
        entry: DeviceExchangeAccountEntry,
    ): IOException? = try {
        withTimeout(WAIT_MS) { watcher.watch(entry).first() }
        null
    } catch (e: IOException) {
        e
    }

    private suspend fun awaitZeroStreams(watcher: DeviceExchangeDirectoryWatcher) {
        var attempts = 0
        while (watcher.activeStandaloneStreamCount() > 0 && attempts < CLEANUP_POLL_ATTEMPTS) {
            delay(CLEANUP_POLL_MS)
            attempts++
        }
    }

    private fun createWatcher(
        tokenValue: String? = TOKEN,
        tokenProvider: (() -> String?)? = null,
        onConnect: () -> ExchangeConnection,
    ): DeviceExchangeDirectoryWatcher {
        val tokens = object : DeviceExchangeTokenStore {
            override suspend fun token(entry: DeviceExchangeAccountEntry): String? =
                tokenProvider?.invoke() ?: tokenValue

            override suspend fun save(entry: DeviceExchangeAccountEntry, token: String): Boolean = true

            override suspend fun forget(entry: DeviceExchangeAccountEntry) = Unit
        }
        val connector = object : ExchangeConnector {
            override fun connect(host: String, port: Int, trust: ExchangeTrust): ExchangeConnection = onConnect()
        }
        val client = DeviceExchangeAccountClient(
            connector = connector,
            tokens = tokens,
            e2eKeys = InMemoryE2eKeyStore(),
            pins = RecordingPinRecorder(),
        )
        val receivers = ExchangeReceiverControlStreams(
            client = client,
            ioDispatcher = Dispatchers.IO,
        )
        return DeviceExchangeDirectoryWatcher(client, receivers, Dispatchers.IO)
    }

    private fun startServer(handler: (Socket) -> Unit) {
        thread(isDaemon = true) {
            while (serverRunning) {
                val socket = try {
                    exchange.accept()
                } catch (_: IOException) {
                    break
                }
                acceptedSockets.add(socket)
                thread(isDaemon = true) { handler(socket) }
            }
        }
    }

    private fun sampleEntry() = DeviceExchangeAccountEntry(
        host = LOOPBACK,
        port = exchange.localPort,
        login = "owner",
        deviceId = DEVICE_ID,
        pinnedCertificate = null,
    )

    private fun welcomeEnvelope() = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_WELCOME) {
        addProperty("account", "owner")
        addProperty("accountKind", "member")
        addProperty("keepaliveSeconds", KEEPALIVE_SECONDS)
        add(
            "features",
            JsonArray().apply {
                add("directory")
                add("tunnel")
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

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val DEVICE_ID = "AAAAAAAAAAAAAAAAAAAAAA"
        const val TOKEN = "device-token"
        const val KEEPALIVE_SECONDS = 60
        const val WAIT_MS = 5_000L
        const val CLEANUP_POLL_MS = 20L
        const val CLEANUP_POLL_ATTEMPTS = 50
    }
}
