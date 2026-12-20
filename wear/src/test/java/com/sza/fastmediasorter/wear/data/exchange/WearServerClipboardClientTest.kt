package com.sza.fastmediasorter.wear.data.exchange

import android.net.Network
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.sza.fastmediasorter.data.security.e2e.E2eClipboard
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eOpenResult
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.data.security.e2e.E2eSegmentStream
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import com.sza.fastmediasorter.wear.domain.model.WearServerClipboardFailure
import com.sza.fastmediasorter.wear.domain.model.WearServerClipboardKind
import com.sza.fastmediasorter.wear.domain.model.WearServerClipboardOffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * S4227: the clipboard wire of contract DEVICE-EXCHANGE 22, sealed by 27 item DN, against a fake server on
 * loopback enforcing the 7.2 first-envelope stream rule (a stream that asked `list` closes on `clipboard-put` or
 * `clipboard-get`).
 */
class WearServerClipboardClientTest {

    private val server = ServerSocket(0)
    private val connector = object : WearExchangeConnector {
        override fun connect(
            host: String,
            port: Int,
            pinned: String?,
            pinnedKey: String?,
            readTimeoutMs: Int,
            network: Network?,
        ): WearExchangeConnection = WearExchangeConnection(Socket(host, port))
    }
    private val entry = WearExchangeEntry("127.0.0.1", server.localPort, "owner", DEVICE_ID, null)
    private val store = TokenStore(entry.identity)
    private val opener = WearExchangeSessionOpener(connector, store, WearExchangeDeviceProfile("Watch", "2.6.0"))
    private val watch = E2eSelf(DEVICE_ID, E2eDeviceKey.generate())
    private val phone = E2eSelf(PHONE_ID, E2eDeviceKey.generate())
    private val keys = FakeWearExchangeE2eStore().apply { keys[DEVICE_ID] = watch.key }
    private val e2e = WearExchangeE2e(keys)
    private val client = WearServerClipboardClient(opener, e2e, streams = null)
    private val content = "a picture of a cat".toByteArray()
    private val offer = WearServerClipboardOffer(
        kind = WearServerClipboardKind.IMAGE,
        size = content.size.toLong(),
        mimeType = "image/png",
        name = null,
    )

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `a put seals the value for the account's phone and sends clipboard-put first on the value stream`() {
        val received = ArrayBlockingQueue<Pair<WearExchangeEnvelope, ByteArray>>(1)
        val firstEnvelopes = serve { put, socket ->
            write(socket, WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_CLIPBOARD_READY))
            val size = checkNotNull(put.long("size")).toInt()
            received.offer(put to ByteArray(size).also { DataInputStream(socket.getInputStream()).readFully(it) })
            write(socket, WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_CLIPBOARD_STORED))
        }

        val result = runBlocking { client.put(entry, offer, sha256Of(content), ByteArrayInputStream(content), null) {} }

        assertEquals(WearServerClipboardPut.Stored, result)
        assertEquals(
            listOf(WearExchangeEnvelope.TYPE_LIST, WearExchangeEnvelope.TYPE_CLIPBOARD_PUT),
            firstEnvelopes.toList(),
        )
        val (put, bytes) = checkNotNull(received.poll(WAIT_SECONDS, TimeUnit.SECONDS))
        assertEquals("sealed", put.string("kind"))
        assertNull(put.string("mimeType"))
        val trustsWatch = { from: String, key: ByteArray ->
            from == DEVICE_ID && key.contentEquals(watch.key.publicKey)
        }
        val opened = E2eSealedBox.open(put.members.get("sealed"), E2eSealedBox.CLIPBOARD_CONTEXT, phone, trustsWatch)
            as E2eOpenResult.Opened
        assertEquals("image/png", opened.payload.get("mimeType").asString)
        val clear = ByteArrayOutputStream()
        E2eSegmentStream.open(bytes.inputStream(), clear, E2eSegmentStream.valueKey(opened.contentKey))
        assertArrayEquals(content, clear.toByteArray())
    }

    @Test
    fun `a put when the directory lists no other device fails with NO_OTHER_DEVICE`() {
        val soloDirectory = WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_DIRECTORY) {
            addProperty("revision", 1)
            val selfDevice = JsonObject().apply {
                addProperty("deviceId", DEVICE_ID)
                addProperty("deviceName", "Watch")
                addProperty("product", "fms-wear")
                addProperty("presence", "online")
                add("capabilities", JsonArray().apply { add("e2e-v1") })
                add("e2eKey", watch.key.toWire())
            }
            add("devices", JsonArray().apply { add(selfDevice) })
        }
        serve(directoryEnvelope = soloDirectory) { _, _ -> }

        val result = runBlocking { client.put(entry, offer, sha256Of(content), ByteArrayInputStream(content), null) {} }

        assertEquals(WearServerClipboardPut.Failed(WearServerClipboardFailure.NO_OTHER_DEVICE), result)
    }

    @Test
    fun `a put when another device lacks e2eKey fails with E2E_MISSING`() {
        val keylessPeerDirectory = WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_DIRECTORY) {
            addProperty("revision", 1)
            val peerDevice = JsonObject().apply {
                addProperty("deviceId", PHONE_ID)
                addProperty("deviceName", "Phone")
                addProperty("product", "fms-android")
                addProperty("presence", "online")
                add("capabilities", JsonArray())
            }
            add("devices", JsonArray().apply { add(peerDevice) })
        }
        serve(directoryEnvelope = keylessPeerDirectory) { _, _ -> }

        val result = runBlocking { client.put(entry, offer, sha256Of(content), ByteArrayInputStream(content), null) {} }

        assertEquals(WearServerClipboardPut.Failed(WearServerClipboardFailure.E2E_MISSING), result)
    }

    @Test
    fun `a refused put sends no bytes`() {
        val afterRefusal = ArrayBlockingQueue<Int>(1)
        serve { _, socket ->
            write(socket, refused("limit-reached"))
            afterRefusal.offer(socket.getInputStream().read())
        }

        val result = runBlocking { client.put(entry, offer, sha256Of(content), ByteArrayInputStream(content), null) {} }

        assertEquals(WearServerClipboardPut.Failed(WearServerClipboardFailure.LIMIT_REACHED), result)
        assertEquals(-1, afterRefusal.poll(WAIT_SECONDS, TimeUnit.SECONDS))
    }

    @Test
    fun `a guest put is refused before the envelope`() {
        val firstEnvelopes = serve(accountKind = "guest") { _, _ -> }

        val result = runBlocking { client.put(entry, offer, sha256Of(content), ByteArrayInputStream(content), null) {} }

        assertEquals(WearServerClipboardPut.Failed(WearServerClipboardFailure.NOT_PERMITTED), result)
        assertEquals(listOf(CLOSED), awaitFirstEnvelopes(firstEnvelopes))
    }

    @Test
    fun `a server without the clipboard feature is never asked`() {
        val firstEnvelopes = serve(features = emptyList()) { _, _ -> }

        val result = runBlocking { client.put(entry, offer, sha256Of(content), ByteArrayInputStream(content), null) {} }

        assertEquals(WearServerClipboardPut.Failed(WearServerClipboardFailure.NO_CLIPBOARD_FEATURE), result)
        assertEquals(listOf(CLOSED), awaitFirstEnvelopes(firstEnvelopes))
    }

    @Test
    fun `a server without sealed is sent nothing`() {
        val firstEnvelopes = serve(features = listOf("clipboard")) { _, _ -> }

        val result = runBlocking { client.put(entry, offer, sha256Of(content), ByteArrayInputStream(content), null) {} }

        assertEquals(WearServerClipboardPut.Failed(WearServerClipboardFailure.NO_SEALED_FEATURE), result)
        assertEquals(listOf(CLOSED), awaitFirstEnvelopes(firstEnvelopes))
    }

    @Test
    fun `a get opens a sealed value whole and sends clipboard-get first on the value stream`() {
        val value = sealedValue(content)
        val firstEnvelopes = serve { _, socket ->
            write(socket, WearExchangeEnvelope(WearExchangeEnvelope.TYPE_CLIPBOARD_VALUE, value.first))
            socket.getOutputStream().write(value.second)
            socket.getOutputStream().flush()
        }
        val sink = ByteArrayOutputStream()

        val result = runBlocking { client.get(entry, null, null, { sink }) {} }

        assertEquals(WearServerClipboardKind.IMAGE, (result as WearServerClipboardGet.Received).value.kind)
        assertEquals(
            listOf(WearExchangeEnvelope.TYPE_LIST, WearExchangeEnvelope.TYPE_CLIPBOARD_GET),
            firstEnvelopes.toList(),
        )
        assertArrayEquals(content, sink.toByteArray())
    }

    @Test
    fun `a get whose segment was changed is never received`() {
        val value = sealedValue(content)
        value.second[0] = (value.second[0].toInt() xor 1).toByte()
        value.first.addProperty("sha256", sha256Of(value.second))
        serve { _, socket ->
            write(socket, WearExchangeEnvelope(WearExchangeEnvelope.TYPE_CLIPBOARD_VALUE, value.first))
            socket.getOutputStream().write(value.second)
            socket.getOutputStream().flush()
        }

        val result = runBlocking { client.get(entry, null, null, { ByteArrayOutputStream() }) {} }

        assertEquals(WearServerClipboardGet.Failed(WearServerClipboardFailure.SEALED_FAILED), result)
    }

    @Test
    fun `a clear value is never received`() {
        serve { _, socket ->
            write(socket, WearExchangeEnvelope(WearExchangeEnvelope.TYPE_CLIPBOARD_VALUE, clearMembers()))
        }

        val result = runBlocking { client.get(entry, null, null, { ByteArrayOutputStream() }) {} }

        assertEquals(WearServerClipboardGet.Failed(WearServerClipboardFailure.E2E_MISSING), result)
    }

    @Test
    fun `an empty clipboard is answered empty`() {
        serve { _, socket ->
            write(socket, WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_CLIPBOARD_EMPTY))
        }

        val result = runBlocking { client.get(entry, null, null, { ByteArrayOutputStream() }) {} }

        assertEquals(WearServerClipboardGet.Empty, result)
    }

    @Test
    fun `info opens the state value and reads an empty state`() {
        val value = sealedValue(content)
        serve { request, socket ->
            assertEquals(WearExchangeEnvelope.TYPE_CLIPBOARD_INFO, request.type)
            write(socket, WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_KEEPALIVE))
            val state = WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_CLIPBOARD_STATE) { add("value", value.first) }
            write(socket, state)
            read(socket)
        }

        val answered = runBlocking { client.info(entry, null) } as WearServerClipboardInfo.Answered

        assertEquals("Phone", answered.value?.sourceDeviceName)
        assertEquals(content.size.toLong(), answered.value?.size)

        serve { request, socket ->
            assertEquals(WearExchangeEnvelope.TYPE_CLIPBOARD_INFO, request.type)
            write(socket, WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_CLIPBOARD_STATE))
            read(socket)
        }

        assertNull((runBlocking { client.info(entry, null) } as WearServerClipboardInfo.Answered).value)
    }

    @Test
    fun `put reuses the live control stream for list and sends clipboard-put first on the value stream`() {
        val liveStore = TokenStore(entry.identity, listOf(entry))
        val liveOpener = WearExchangeSessionOpener(connector, liveStore, WearExchangeDeviceProfile("Watch", "2.6.0"))
        val streams = WearExchangeControlStreams(liveStore, liveOpener)
        val liveClient = WearServerClipboardClient(liveOpener, e2e, streams)
        val controlLists = AtomicInteger()
        val dataFirstEnvelopes = CopyOnWriteArrayList<String>()
        serveMulti(
            onControlList = { controlLists.incrementAndGet() },
            onData = { first, socket ->
                dataFirstEnvelopes.add(first.type)
                write(socket, WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_CLIPBOARD_READY))
                val size = checkNotNull(first.long("size")).toInt()
                DataInputStream(socket.getInputStream()).readFully(ByteArray(size))
                write(socket, WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_CLIPBOARD_STORED))
            },
        )

        runBlocking {
            val runner = launch(Dispatchers.IO) { streams.run(MutableStateFlow(true)) }
            try {
                val initialGen = withTimeout(WAIT_MS) { streams.live.first { entry.identity in it } }
                    .getValue(entry.identity).generation
                val result = liveClient.put(entry, offer, sha256Of(content), ByteArrayInputStream(content), null) {}
                assertEquals(WearServerClipboardPut.Stored, result)
                assertEquals(1, controlLists.get())
                assertEquals(listOf(WearExchangeEnvelope.TYPE_CLIPBOARD_PUT), dataFirstEnvelopes.toList())
                assertEquals(initialGen, streams.live.value[entry.identity]?.generation)
            } finally {
                runner.cancel()
            }
        }
    }

    @Test
    fun `get and info reuse the live control stream without replacing it`() {
        val liveStore = TokenStore(entry.identity, listOf(entry))
        val liveOpener = WearExchangeSessionOpener(connector, liveStore, WearExchangeDeviceProfile("Watch", "2.6.0"))
        val streams = WearExchangeControlStreams(liveStore, liveOpener)
        val liveClient = WearServerClipboardClient(liveOpener, e2e, streams)
        val value = sealedValue(content)
        val controlLists = AtomicInteger()
        val dataFirstEnvelopes = CopyOnWriteArrayList<String>()
        serveMulti(
            onControlList = { controlLists.incrementAndGet() },
            onControlInfo = {
                WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_CLIPBOARD_STATE) { add("value", value.first) }
            },
            onData = { first, socket ->
                dataFirstEnvelopes.add(first.type)
                write(socket, WearExchangeEnvelope(WearExchangeEnvelope.TYPE_CLIPBOARD_VALUE, value.first))
                socket.getOutputStream().write(value.second)
                socket.getOutputStream().flush()
            },
        )

        runBlocking {
            val runner = launch(Dispatchers.IO) { streams.run(MutableStateFlow(true)) }
            try {
                val initialGen = withTimeout(WAIT_MS) { streams.live.first { entry.identity in it } }
                    .getValue(entry.identity).generation
                val info = liveClient.info(entry, null) as WearServerClipboardInfo.Answered
                assertEquals("Phone", info.value?.sourceDeviceName)
                assertEquals(emptyList<String>(), dataFirstEnvelopes.toList())

                val sink = ByteArrayOutputStream()
                val got = liveClient.get(entry, null, null, { sink }) {}
                assertEquals(WearServerClipboardKind.IMAGE, (got as WearServerClipboardGet.Received).value.kind)
                assertArrayEquals(content, sink.toByteArray())
                assertEquals(EXPECTED_CONTROL_LISTS, controlLists.get())
                assertEquals(listOf(WearExchangeEnvelope.TYPE_CLIPBOARD_GET), dataFirstEnvelopes.toList())
                assertEquals(initialGen, streams.live.value[entry.identity]?.generation)
            } finally {
                runner.cancel()
            }
        }
    }

    // What the phone put: the box over the clear members and the segments, the server's members outside.
    private fun sealedValue(clear: ByteArray): Pair<JsonObject, ByteArray> {
        val payload = E2eClipboard.payload("image", "image/png", null, clear.size.toLong(), sha256Of(clear))
        val to = listOf(E2eRecipient(DEVICE_ID, watch.key.publicKey))
        val (box, contentKey) = E2eSealedBox.sealWithKey(payload, E2eSealedBox.CLIPBOARD_CONTEXT, phone, to)
        val sealed = ByteArrayOutputStream().also {
            E2eSegmentStream.seal(clear.inputStream(), it, E2eSegmentStream.valueKey(contentKey))
        }.toByteArray()
        val members = JsonObject().apply {
            addProperty("clipId", "Y2xpcGJvYXJkY2xpcGlk")
            addProperty("kind", "sealed")
            addProperty("size", sealed.size)
            addProperty("sha256", sha256Of(sealed))
            addProperty("storedAt", "2026-10-14T20:00:00Z")
            addProperty("sourceDeviceId", PHONE_ID)
            addProperty("sourceDeviceName", "Phone")
            add("sealed", box)
        }
        return members to sealed
    }

    private fun clearMembers() = JsonObject().apply {
        addProperty("clipId", "Y2xpcGJvYXJkY2xpcGlk")
        addProperty("kind", "image")
        addProperty("size", content.size)
        addProperty("sha256", sha256Of(content))
        addProperty("storedAt", "2026-10-14T20:00:00Z")
        addProperty("mimeType", "image/png")
    }

    private fun directory() = WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_DIRECTORY) {
        addProperty("revision", 1)
        val device = JsonObject().apply {
            addProperty("deviceId", PHONE_ID)
            addProperty("deviceName", "Phone")
            addProperty("product", "fms-android")
            addProperty("presence", "online")
            add("capabilities", JsonArray().apply { add("e2e-v1") })
            add("e2eKey", phone.key.toWire())
        }
        add("devices", JsonArray().apply { add(device) })
    }

    private fun welcome(
        features: List<String> = listOf("clipboard", "sealed"),
        accountKind: String = "member",
    ) = WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_WELCOME) {
        add("features", JsonArray().apply { features.forEach(::add) })
        addProperty("accountKind", accountKind)
    }

    // Enforces DEVICE-EXCHANGE 7.2: after `list` makes a stream a control stream, a data envelope closes it without
    // answering; closing after `list` lets the client open a second stream whose first envelope reaches [script].
    private fun serve(
        features: List<String> = listOf("clipboard", "sealed"),
        accountKind: String = "member",
        directoryEnvelope: WearExchangeEnvelope = directory(),
        script: (WearExchangeEnvelope, Socket) -> Unit,
    ): CopyOnWriteArrayList<String> {
        val firstEnvelopes = CopyOnWriteArrayList<String>()
        thread(isDaemon = true) {
            var awaitNext = true
            while (awaitNext) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                awaitNext = socket.use {
                    serveStream(it, welcome(features, accountKind), directoryEnvelope, firstEnvelopes, script)
                }
            }
        }
        return firstEnvelopes
    }

    // The client returns as soon as it has closed; the fake server records that close on its own thread.
    private fun awaitFirstEnvelopes(firstEnvelopes: CopyOnWriteArrayList<String>): List<String> {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (firstEnvelopes.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(POLL_MS)
        return firstEnvelopes.toList()
    }

    private fun serveStream(
        socket: Socket,
        welcomeEnvelope: WearExchangeEnvelope,
        directoryEnvelope: WearExchangeEnvelope,
        firstEnvelopes: CopyOnWriteArrayList<String>,
        script: (WearExchangeEnvelope, Socket) -> Unit,
    ): Boolean {
        read(socket)
        write(socket, welcomeEnvelope)
        val first = safeRead(socket)
        firstEnvelopes.add(first?.type ?: CLOSED)
        val listed = first?.type == WearExchangeEnvelope.TYPE_LIST
        if (listed) write(socket, directoryEnvelope)
        val request = if (listed) safeRead(socket) else first
        val closedForSecondStream = listed && request == null
        val invalidOnControl = listed && request?.type in DATA_ENVELOPES
        if (request != null && !invalidOnControl) script(request, socket)
        return closedForSecondStream
    }

    // Multi-connection fake server for tests with a persistent control stream alongside short value streams.
    private fun serveMulti(
        onControlList: () -> Unit = {},
        onControlInfo: () -> WearExchangeEnvelope = {
            WearExchangeEnvelope.of(
                WearExchangeEnvelope.TYPE_CLIPBOARD_STATE
            )
        },
        onData: (WearExchangeEnvelope, Socket) -> Unit,
    ) {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    socket.use { handleMultiStream(it, onControlList, onControlInfo, onData) }
                }
            }
        }
    }

    private fun handleMultiStream(
        socket: Socket,
        onControlList: () -> Unit,
        onControlInfo: () -> WearExchangeEnvelope,
        onData: (WearExchangeEnvelope, Socket) -> Unit,
    ) {
        read(socket)
        write(socket, welcome())
        val first = safeRead(socket) ?: return
        if (first.type in DATA_ENVELOPES) {
            onData(first, socket)
            return
        }
        var current: WearExchangeEnvelope? = first
        while (current != null && current.type !in DATA_ENVELOPES && current.type != WearExchangeEnvelope.TYPE_BYE) {
            when (current.type) {
                WearExchangeEnvelope.TYPE_KEEPALIVE ->
                    write(socket, WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_KEEPALIVE))
                WearExchangeEnvelope.TYPE_LIST -> {
                    onControlList()
                    write(socket, directory())
                }
                WearExchangeEnvelope.TYPE_CLIPBOARD_INFO -> write(socket, onControlInfo())
            }
            current = safeRead(socket)
        }
    }

    private fun safeRead(socket: Socket): WearExchangeEnvelope? = try {
        read(socket)
    } catch (_: IOException) {
        null
    }

    private fun read(socket: Socket): WearExchangeEnvelope? =
        WearExchangeFrameCodec.read(socket.getInputStream(), WearExchangeFrameCodec.AUTHENTICATED_MAX_FRAME_BODY)

    private fun write(socket: Socket, envelope: WearExchangeEnvelope) = WearExchangeFrameCodec.write(
        socket.getOutputStream(),
        envelope,
        WearExchangeFrameCodec.AUTHENTICATED_MAX_FRAME_BODY,
    )

    private fun refused(reason: String) =
        WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_REFUSED) { addProperty("reason", reason) }

    private fun sha256Of(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private class TokenStore(
        private val identity: String,
        initialEntries: List<WearExchangeEntry> = emptyList(),
    ) : WearExchangeEntryStore {
        override val entries: Flow<List<WearExchangeEntry>> = MutableStateFlow(initialEntries)
        override suspend fun all(): List<WearExchangeEntry> = emptyList()
        override suspend fun put(entry: WearExchangeEntry) = Unit
        override suspend fun remove(identity: String) = Unit
        override suspend fun setOutgoing(identity: String) = Unit
        override suspend fun token(identity: String): String? = TOKEN.takeIf { identity == this.identity }
        override suspend fun saveToken(identity: String, token: String): Boolean = true
        override suspend fun forgetToken(identity: String) = Unit
    }

    private companion object {
        const val DEVICE_ID = "d3ViZGV2aWNlaWQxMjM0"
        const val PHONE_ID = "cGhvbmVwaG9uZXBob25l"
        const val TOKEN = "token-1"
        const val CLOSED = "closed"
        const val WAIT_SECONDS = 5L
        const val WAIT_MS = 5_000L
        const val POLL_MS = 10L
        const val EXPECTED_CONTROL_LISTS = 2
        val DATA_ENVELOPES = setOf(
            WearExchangeEnvelope.TYPE_CLIPBOARD_PUT,
            WearExchangeEnvelope.TYPE_CLIPBOARD_GET,
        )
    }
}
