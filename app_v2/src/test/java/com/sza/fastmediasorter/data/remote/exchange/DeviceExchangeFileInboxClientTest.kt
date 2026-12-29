package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnection
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnector
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeTrust
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.data.security.e2e.E2eSegmentStream
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import com.sza.fastmediasorter.data.transfer.IncomingTransferFileStore
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeWelcome
import com.sza.fastmediasorter.domain.port.IncomingBatchResult
import com.sza.fastmediasorter.domain.port.IncomingFileResult
import com.sza.fastmediasorter.domain.port.IncomingTransferFileSink
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class DeviceExchangeFileInboxClientTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val server = ServerSocket(0)
    private val tokens = object : DeviceExchangeTokenStore {
        override suspend fun token(entry: DeviceExchangeAccountEntry): String = TOKEN
        override suspend fun save(entry: DeviceExchangeAccountEntry, token: String): Boolean = true
        override suspend fun forget(entry: DeviceExchangeAccountEntry) = Unit
    }
    private val connector = object : ExchangeConnector {
        override fun connect(host: String, port: Int, trust: ExchangeTrust): ExchangeConnection =
            ExchangeConnection(Socket(host, port), "SHA256:fake")
    }
    private val entry = DeviceExchangeAccountEntry("127.0.0.1", server.localPort, "alice", PHONE_ID, null)
    private val accounts = DeviceExchangeAccountClient(connector, tokens, InMemoryE2eKeyStore(), RecordingPinRecorder())
    private val client = DeviceExchangeFileInboxClient(accounts)

    private val senderKey = E2eDeviceKey.generate()
    private val phoneKey = E2eDeviceKey.generate()
    private val sender = E2eSelf(SENDER_ID, senderKey)
    private val phone = E2eSelf(PHONE_ID, phoneKey)
    private val keys = ExchangeClipboardKeySource {
        ExchangeClipboardKeys(
            self = phone,
            recipients = listOf(E2eRecipient(SENDER_ID, senderKey.publicKey)),
            trust = { from, key -> from == SENDER_ID && key.contentEquals(senderKey.publicKey) },
        )
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `listPending paginates file-list across multiple pages`() = runBlocking {
        val requests = mutableListOf<Int>()
        serveScript(welcome(listOf("files", "sealed"))) { request, _, output ->
            if (request.type == DeviceExchangeEnvelope.TYPE_FILE_LIST) {
                val since = request.int(DeviceExchangeEnvelope.KEY_SINCE) ?: -1
                requests += since
                if (since == 0) {
                    write(output, queueEnvelope(listOf(recordStub(TRANSFER_1)), more = true))
                } else {
                    write(output, queueEnvelope(listOf(recordStub(TRANSFER_2)), more = false))
                }
            }
        }
        val outcome = client.listPending(entry, keys).result
        assertTrue(outcome is ExchangeFileInboxOutcome.Done)
        val queue = (outcome as ExchangeFileInboxOutcome.Done).value as ExchangeFileListResult.Queue
        assertEquals(listOf(TRANSFER_1, TRANSFER_2), queue.records.map { it.transferId })
        assertEquals(listOf(0, 1), requests)
        assertEquals(SENDER_NAME, queue.deviceNames[SENDER_ID])
    }

    @Test
    fun `fetchAndPlace receives multi-file and zero-byte transfer with non-overwriting suffix and acks`() =
        runBlocking {
            val sink = TempIncomingSink(folder.newFolder("incoming"))
            File(sink.dir, "hello.txt").writeText("existing")
            val files = listOf(
                "hello.txt" to "hello world".toByteArray(),
                "empty.bin" to ByteArray(0),
            )
            val sealed = sealTransfer(TRANSFER_1, files)
            val streamTypes = mutableListOf<String>()
            serveStreams(welcome(listOf("files", "sealed")), streamTypes) { request, _, output ->
                when (request.type) {
                    DeviceExchangeEnvelope.TYPE_FILE_GET -> {
                        write(output, fileDataEnvelope(TRANSFER_1, sealed.bytes.size.toLong(), sealed.box))
                        output.write(sealed.bytes)
                        output.flush()
                    }
                    DeviceExchangeEnvelope.TYPE_FILE_ACK -> {
                        write(output, fileOkEnvelope(TRANSFER_1))
                    }
                }
            }

            val received = client.fetchAndPlace(entry, TRANSFER_1, SENDER_ID, keys, sink).result
            val value = (received as ExchangeFileInboxOutcome.Done).value as ExchangeFileReceiveResult.Received
            assertEquals(listOf("hello.txt", "empty.bin"), value.fileNames)
            assertEquals(2, value.placedPaths.size)
            assertEquals("existing", File(sink.dir, "hello.txt").readText())
            assertEquals("hello world", File(sink.dir, "hello (2).txt").readText())
            assertArrayEquals(ByteArray(0), File(sink.dir, "empty.bin").readBytes())

            val ack = client.ack(entry, TRANSFER_1).result as ExchangeFileInboxOutcome.Done
            assertTrue(ack.value is ExchangeFileAckResult.Acknowledged)
            assertTrue(DeviceExchangeEnvelope.TYPE_LIST in streamTypes)
            assertTrue(DeviceExchangeEnvelope.TYPE_FILE_GET in streamTypes)
        }

    @Test
    fun `tampered segment discards all staged files without placing or sending file-ack`() = runBlocking {
        val sink = TempIncomingSink(folder.newFolder("incoming-tampered"))
        val files = listOf("a.bin" to "first".toByteArray(), "b.bin" to "second".toByteArray())
        val sealed = sealTransfer(TRANSFER_1, files)
        sealed.bytes[sealed.bytes.lastIndex] = (sealed.bytes.last().toInt() xor 1).toByte()
        val ackCalls = AtomicInteger()
        serveStreams(welcome(listOf("files", "sealed")), mutableListOf()) { request, _, output ->
            when (request.type) {
                DeviceExchangeEnvelope.TYPE_FILE_GET -> {
                    write(output, fileDataEnvelope(TRANSFER_1, sealed.bytes.size.toLong(), sealed.box))
                    output.write(sealed.bytes)
                    output.flush()
                }
                DeviceExchangeEnvelope.TYPE_FILE_ACK -> ackCalls.incrementAndGet()
            }
        }

        val outcome = client.fetchAndPlace(entry, TRANSFER_1, SENDER_ID, keys, sink).result
        val value = (outcome as ExchangeFileInboxOutcome.Done).value
        assertTrue(value is ExchangeFileReceiveResult.SealedFailed)
        assertEquals(0, sink.dir.listFiles()?.count { it.isFile } ?: 0)
        assertEquals(0, sink.partialDir.listFiles()?.size ?: 0)
        assertEquals(0, ackCalls.get())
    }

    @Test
    fun `feature and guest gates stop before sending file-list`() = runBlocking {
        serveScript(welcome(listOf("sealed"))) { _, _, _ -> error("unexpected request") }
        assertEquals(ExchangeFileInboxOutcome.NotOffered, client.listPending(entry, keys).result)

        serveScript(welcome(listOf("files", "sealed"), accountKind = "guest")) { _, _, _ ->
            error("unexpected request")
        }
        assertEquals(ExchangeFileInboxOutcome.Guest, client.listPending(entry, keys).result)

        serveScript(welcome(listOf("files"))) { _, _, _ -> error("unexpected request") }
        assertEquals(ExchangeFileInboxOutcome.NotSealed, client.listPending(entry, keys).result)
    }

    @Test
    fun `listPending and ack reuse live control stream without opening new connections`() = runBlocking {
        val connections = AtomicInteger()
        val countingConnector = object : ExchangeConnector {
            override fun connect(host: String, port: Int, trust: ExchangeTrust): ExchangeConnection {
                connections.incrementAndGet()
                return ExchangeConnection(Socket(host, port), "SHA256:fake")
            }
        }
        val countingAccounts = DeviceExchangeAccountClient(
            countingConnector,
            tokens,
            InMemoryE2eKeyStore(),
            RecordingPinRecorder(),
        )
        val liveRequests = mutableListOf<String>()
        val fakeLive = object : LiveControlStream {
            override val welcome = DeviceExchangeWelcome(
                account = "alice",
                publicEndpoint = null,
                keepaliveSeconds = null,
                features = listOf("files", "sealed"),
                serverVersion = null,
                accountKind = "member",
            )

            override suspend fun request(
                envelope: DeviceExchangeEnvelope,
                expectedTypes: Set<String>,
                timeoutMs: Long,
            ): DeviceExchangeEnvelope {
                liveRequests += envelope.type
                return when (envelope.type) {
                    DeviceExchangeEnvelope.TYPE_LIST -> directoryEnvelope()
                    DeviceExchangeEnvelope.TYPE_FILE_LIST -> queueEnvelope(listOf(recordStub(TRANSFER_1)), more = false)
                    DeviceExchangeEnvelope.TYPE_FILE_ACK -> fileOkEnvelope(TRANSFER_1)
                    else -> error("unexpected request ${envelope.type}")
                }
            }
        }
        val reusedClient = DeviceExchangeFileInboxClient(
            countingAccounts,
            ExchangeLiveControlAccess { LiveControlLookup.Live(fakeLive) },
        )

        val listed = reusedClient.listPending(entry, keys).result as ExchangeFileInboxOutcome.Done
        val queue = listed.value as ExchangeFileListResult.Queue
        assertEquals(listOf(TRANSFER_1), queue.records.map { it.transferId })

        val acked = reusedClient.ack(entry, TRANSFER_1).result as ExchangeFileInboxOutcome.Done
        assertTrue(acked.value is ExchangeFileAckResult.Acknowledged)
        assertEquals(0, connections.get())
        assertEquals(
            listOf(
                DeviceExchangeEnvelope.TYPE_LIST,
                DeviceExchangeEnvelope.TYPE_FILE_LIST,
                DeviceExchangeEnvelope.TYPE_FILE_ACK,
            ),
            liveRequests,
        )
    }

    @Test
    fun `fetchAndPlace reuses live control stream for directory and opens only one data stream for file-get`() =
        runBlocking {
            val connections = AtomicInteger()
            val countingConnector = object : ExchangeConnector {
                override fun connect(host: String, port: Int, trust: ExchangeTrust): ExchangeConnection {
                    connections.incrementAndGet()
                    return ExchangeConnection(Socket(host, port), "SHA256:fake")
                }
            }
            val countingAccounts = DeviceExchangeAccountClient(
                countingConnector,
                tokens,
                InMemoryE2eKeyStore(),
                RecordingPinRecorder(),
            )
            val sink = TempIncomingSink(folder.newFolder("incoming-reused"))
            val sealed = sealTransfer(TRANSFER_1, listOf("note.txt" to "hi".toByteArray()))
            val streamTypes = mutableListOf<String>()
            serveStreams(welcome(listOf("files", "sealed")), streamTypes) { request, _, output ->
                if (request.type == DeviceExchangeEnvelope.TYPE_FILE_GET) {
                    write(output, fileDataEnvelope(TRANSFER_1, sealed.bytes.size.toLong(), sealed.box))
                    output.write(sealed.bytes)
                    output.flush()
                }
            }
            val fakeLive = object : LiveControlStream {
                override val welcome = DeviceExchangeWelcome(
                    account = "alice",
                    publicEndpoint = null,
                    keepaliveSeconds = null,
                    features = listOf("files", "sealed"),
                    serverVersion = null,
                    accountKind = "member",
                )

                override suspend fun request(
                    envelope: DeviceExchangeEnvelope,
                    expectedTypes: Set<String>,
                    timeoutMs: Long,
                ): DeviceExchangeEnvelope = directoryEnvelope()
            }
            val reusedClient = DeviceExchangeFileInboxClient(
                countingAccounts,
                ExchangeLiveControlAccess { LiveControlLookup.Live(fakeLive) },
            )

            val received = reusedClient.fetchAndPlace(entry, TRANSFER_1, SENDER_ID, keys, sink).result
            val value = (received as ExchangeFileInboxOutcome.Done).value as ExchangeFileReceiveResult.Received
            assertEquals(listOf("note.txt"), value.fileNames)
            assertEquals(1, connections.get())
            assertEquals(listOf(DeviceExchangeEnvelope.TYPE_FILE_GET), streamTypes)
        }

    @Test
    fun `control stream connecting state defers without opening competing connection`() = runBlocking {
        val connections = AtomicInteger()
        val countingConnector = object : ExchangeConnector {
            override fun connect(host: String, port: Int, trust: ExchangeTrust): ExchangeConnection {
                connections.incrementAndGet()
                return ExchangeConnection(Socket(host, port), "SHA256:fake")
            }
        }
        val countingAccounts = DeviceExchangeAccountClient(
            countingConnector,
            tokens,
            InMemoryE2eKeyStore(),
            RecordingPinRecorder(),
        )
        val connectingClient = DeviceExchangeFileInboxClient(
            countingAccounts,
            ExchangeLiveControlAccess { LiveControlLookup.Connecting },
        )

        val failed = runCatching { connectingClient.listPending(entry, keys) }.exceptionOrNull()
        assertTrue(failed is IOException)
        assertEquals(0, connections.get())
    }

    @Test
    fun `fetchAndPlace resumes interrupted multi-segment transfer from sealed border`() = runBlocking {
        val sink = TempIncomingSink(folder.newFolder("incoming-resume"), enableCheckpoints = true)
        val part1 = ByteArray(RESUME_PART1_BYTES) { (it % RESUME_BYTE_MOD).toByte() }
        val part2 = ByteArray(RESUME_PART2_BYTES) { ((it + 7) % RESUME_BYTE_MOD).toByte() }
        val sealed = sealTransfer(TRANSFER_1, listOf("part1.bin" to part1, "part2.bin" to part2))
        val requestedOffsets = mutableListOf<Long?>()
        val attempt = AtomicInteger()
        serveStreams(welcome(listOf("files", "sealed", "file-resume")), mutableListOf()) { request, _, output ->
            if (request.type == DeviceExchangeEnvelope.TYPE_FILE_GET) {
                val off = request.long(DeviceExchangeEnvelope.KEY_OFFSET)
                requestedOffsets += off
                val currentAttempt = attempt.getAndIncrement()
                if (currentAttempt == 0) {
                    write(output, fileDataEnvelope(TRANSFER_1, sealed.bytes.size.toLong(), sealed.box, 0L))
                    output.write(sealed.bytes, 0, E2eSegmentStream.SEALED_SEGMENT_SIZE + TRUNCATED_TAIL_BYTES)
                    output.flush()
                } else {
                    val served = off ?: 0L
                    write(output, fileDataEnvelope(TRANSFER_1, sealed.bytes.size.toLong(), sealed.box, served))
                    output.write(sealed.bytes, served.toInt(), sealed.bytes.size - served.toInt())
                    output.flush()
                }
            }
        }

        val firstOutcome = runCatching { client.fetchAndPlace(entry, TRANSFER_1, SENDER_ID, keys, sink) }
        assertTrue(firstOutcome.isFailure)
        val checkpointCount = sink.partialDir.listFiles()?.count { it.name.startsWith("fx-resume-") } ?: 0
        assertEquals(1, checkpointCount)

        val second = client.fetchAndPlace(entry, TRANSFER_1, SENDER_ID, keys, sink).result
        val received = (second as ExchangeFileInboxOutcome.Done).value as ExchangeFileReceiveResult.Received
        assertEquals(listOf("part1.bin", "part2.bin"), received.fileNames)
        assertEquals(listOf(null, E2eSegmentStream.SEALED_SEGMENT_SIZE.toLong()), requestedOffsets)
        assertArrayEquals(part1, File(sink.dir, "part1.bin").readBytes())
        assertArrayEquals(part2, File(sink.dir, "part2.bin").readBytes())
        assertEquals(0, sink.partialDir.listFiles()?.count { it.name.startsWith("fx-resume-") } ?: 0)
    }

    @Test
    fun `fetchAndPlace clears checkpoint and retries once from 0 on refused invalid-payload`() = runBlocking {
        val sink = TempIncomingSink(folder.newFolder("incoming-invalid-offset"), enableCheckpoints = true)
        val part1 = ByteArray(RESUME_PART1_BYTES) { (it % RESUME_BYTE_MOD).toByte() }
        val part2 = ByteArray(RESUME_PART2_BYTES) { ((it + 3) % RESUME_BYTE_MOD).toByte() }
        val sealed = sealTransfer(TRANSFER_1, listOf("part1.bin" to part1, "part2.bin" to part2))
        val requestedOffsets = mutableListOf<Long?>()
        val attempt = AtomicInteger()
        serveStreams(welcome(listOf("files", "sealed", "file-resume")), mutableListOf()) { request, _, output ->
            if (request.type == DeviceExchangeEnvelope.TYPE_FILE_GET) {
                val off = request.long(DeviceExchangeEnvelope.KEY_OFFSET)
                requestedOffsets += off
                when (attempt.getAndIncrement()) {
                    0 -> {
                        write(output, fileDataEnvelope(TRANSFER_1, sealed.bytes.size.toLong(), sealed.box, 0L))
                        output.write(sealed.bytes, 0, E2eSegmentStream.SEALED_SEGMENT_SIZE + TRUNCATED_TAIL_BYTES)
                        output.flush()
                    }
                    1 -> {
                        write(output, DeviceExchangeEnvelope.refused(DeviceExchangeEnvelope.REASON_INVALID_PAYLOAD))
                    }
                    else -> {
                        write(output, fileDataEnvelope(TRANSFER_1, sealed.bytes.size.toLong(), sealed.box, 0L))
                        output.write(sealed.bytes)
                        output.flush()
                    }
                }
            }
        }

        assertTrue(runCatching { client.fetchAndPlace(entry, TRANSFER_1, SENDER_ID, keys, sink) }.isFailure)
        val recovered = client.fetchAndPlace(entry, TRANSFER_1, SENDER_ID, keys, sink).result
        val value = (recovered as ExchangeFileInboxOutcome.Done).value as ExchangeFileReceiveResult.Received
        assertEquals(listOf("part1.bin", "part2.bin"), value.fileNames)
        assertEquals(listOf(null, E2eSegmentStream.SEALED_SEGMENT_SIZE.toLong(), null), requestedOffsets)
        assertArrayEquals(part1, File(sink.dir, "part1.bin").readBytes())
        assertArrayEquals(part2, File(sink.dir, "part2.bin").readBytes())
    }

    @Test
    fun `fetchAndPlace omits offset when server lacks file-resume and handles absent file-data offset`() =
        runBlocking {
            val sink = TempIncomingSink(folder.newFolder("incoming-old-server"), enableCheckpoints = true)
            val part1 = ByteArray(RESUME_PART1_BYTES) { (it % RESUME_BYTE_MOD).toByte() }
            val sealed = sealTransfer(TRANSFER_1, listOf("part1.bin" to part1))
            val requestedOffsets = mutableListOf<Long?>()
            serveStreams(welcome(listOf("files", "sealed")), mutableListOf()) { request, _, output ->
                if (request.type == DeviceExchangeEnvelope.TYPE_FILE_GET) {
                    requestedOffsets += request.long(DeviceExchangeEnvelope.KEY_OFFSET)
                    write(output, fileDataEnvelope(TRANSFER_1, sealed.bytes.size.toLong(), sealed.box, null))
                    output.write(sealed.bytes)
                    output.flush()
                }
            }

            val outcome = client.fetchAndPlace(entry, TRANSFER_1, SENDER_ID, keys, sink).result
            val value = (outcome as ExchangeFileInboxOutcome.Done).value as ExchangeFileReceiveResult.Received
            assertEquals(listOf(null), requestedOffsets)
            assertEquals(listOf("part1.bin"), value.fileNames)
            assertArrayEquals(part1, File(sink.dir, "part1.bin").readBytes())
        }

    @Test
    fun `fetchAndPlace restarts from 0 when reopened box has a different contentKey`() = runBlocking {
        val sink = TempIncomingSink(folder.newFolder("incoming-ck-changed"), enableCheckpoints = true)
        val part1 = ByteArray(RESUME_PART1_BYTES) { (it % RESUME_BYTE_MOD).toByte() }
        val part2 = ByteArray(RESUME_PART2_BYTES) { ((it + 5) % RESUME_BYTE_MOD).toByte() }
        val oldSealed = sealTransfer(TRANSFER_1, listOf("part1.bin" to part1, "part2.bin" to part2))
        val newSealed = sealTransfer(TRANSFER_1, listOf("part1.bin" to part1, "part2.bin" to part2))
        val requestedOffsets = mutableListOf<Long?>()
        val attempt = AtomicInteger()
        serveStreams(welcome(listOf("files", "sealed", "file-resume")), mutableListOf()) { request, _, output ->
            if (request.type == DeviceExchangeEnvelope.TYPE_FILE_GET) {
                val off = request.long(DeviceExchangeEnvelope.KEY_OFFSET)
                requestedOffsets += off
                when (attempt.getAndIncrement()) {
                    0 -> {
                        write(output, fileDataEnvelope(TRANSFER_1, oldSealed.bytes.size.toLong(), oldSealed.box, 0L))
                        output.write(oldSealed.bytes, 0, E2eSegmentStream.SEALED_SEGMENT_SIZE + TRUNCATED_TAIL_BYTES)
                        output.flush()
                    }
                    1 -> {
                        val served = off ?: 0L
                        write(
                            output,
                            fileDataEnvelope(TRANSFER_1, newSealed.bytes.size.toLong(), newSealed.box, served),
                        )
                        output.write(newSealed.bytes, served.toInt(), newSealed.bytes.size - served.toInt())
                        output.flush()
                    }
                    else -> {
                        write(output, fileDataEnvelope(TRANSFER_1, newSealed.bytes.size.toLong(), newSealed.box, 0L))
                        output.write(newSealed.bytes)
                        output.flush()
                    }
                }
            }
        }

        assertTrue(runCatching { client.fetchAndPlace(entry, TRANSFER_1, SENDER_ID, keys, sink) }.isFailure)
        val recovered = client.fetchAndPlace(entry, TRANSFER_1, SENDER_ID, keys, sink).result
        val value = (recovered as ExchangeFileInboxOutcome.Done).value as ExchangeFileReceiveResult.Received
        assertEquals(listOf("part1.bin", "part2.bin"), value.fileNames)
        assertEquals(listOf(null, E2eSegmentStream.SEALED_SEGMENT_SIZE.toLong(), null), requestedOffsets)
        assertArrayEquals(part1, File(sink.dir, "part1.bin").readBytes())
        assertArrayEquals(part2, File(sink.dir, "part2.bin").readBytes())
    }

    @Test
    fun `fetchAndPlace rejects mismatched non-zero servedOffset without placing`() = runBlocking {
        val sink = TempIncomingSink(folder.newFolder("incoming-offset-mismatch"), enableCheckpoints = true)
        val part1 = ByteArray(RESUME_PART1_BYTES) { (it % RESUME_BYTE_MOD).toByte() }
        val part2 = ByteArray(RESUME_PART2_BYTES) { ((it + 11) % RESUME_BYTE_MOD).toByte() }
        val sealed = sealTransfer(TRANSFER_1, listOf("part1.bin" to part1, "part2.bin" to part2))
        val attempt = AtomicInteger()
        serveStreams(welcome(listOf("files", "sealed", "file-resume")), mutableListOf()) { request, _, output ->
            if (request.type == DeviceExchangeEnvelope.TYPE_FILE_GET) {
                if (attempt.getAndIncrement() == 0) {
                    write(output, fileDataEnvelope(TRANSFER_1, sealed.bytes.size.toLong(), sealed.box, 0L))
                    output.write(sealed.bytes, 0, E2eSegmentStream.SEALED_SEGMENT_SIZE + TRUNCATED_TAIL_BYTES)
                    output.flush()
                } else {
                    val wrongOffset = E2eSegmentStream.SEALED_SEGMENT_SIZE.toLong() * 2L
                    write(output, fileDataEnvelope(TRANSFER_1, sealed.bytes.size.toLong(), sealed.box, wrongOffset))
                    output.flush()
                }
            }
        }

        assertTrue(runCatching { client.fetchAndPlace(entry, TRANSFER_1, SENDER_ID, keys, sink) }.isFailure)
        val failed = client.fetchAndPlace(entry, TRANSFER_1, SENDER_ID, keys, sink).result
        val value = (failed as ExchangeFileInboxOutcome.Done).value
        assertEquals(ExchangeFileReceiveResult.SealedFailed("offset-mismatch"), value)
        assertEquals(0, sink.dir.listFiles()?.count { it.isFile } ?: 0)
        assertEquals(1, sink.partialDir.listFiles()?.count { it.name.startsWith("fx-resume-") } ?: 0)
    }

    private fun serveScript(
        welcomeEnvelope: DeviceExchangeEnvelope,
        handler: (DeviceExchangeEnvelope, InputStream, OutputStream) -> Unit,
    ) {
        thread(isDaemon = true) {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                checkNotNull(DeviceExchangeFrameCodec.read(input))
                write(output, welcomeEnvelope)
                var next = runCatching { DeviceExchangeFrameCodec.read(input, MAX_BODY) }.getOrNull()
                while (next != null) {
                    if (next.type == DeviceExchangeEnvelope.TYPE_LIST) {
                        write(output, directoryEnvelope())
                    } else {
                        handler(next, input, output)
                    }
                    next = runCatching { DeviceExchangeFrameCodec.read(input, MAX_BODY) }.getOrNull()
                }
            }
        }
    }

    private fun serveStreams(
        welcomeEnvelope: DeviceExchangeEnvelope,
        seenTypes: MutableList<String>,
        handler: (DeviceExchangeEnvelope, InputStream, OutputStream) -> Unit,
    ) {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    socket.use {
                        val input = it.getInputStream()
                        val output = it.getOutputStream()
                        checkNotNull(DeviceExchangeFrameCodec.read(input))
                        write(output, welcomeEnvelope)
                        val req = runCatching { DeviceExchangeFrameCodec.read(input, MAX_BODY) }.getOrNull()
                        if (req != null) {
                            seenTypes += req.type
                            if (req.type == DeviceExchangeEnvelope.TYPE_LIST) {
                                write(output, directoryEnvelope())
                            } else {
                                handler(req, input, output)
                            }
                        }
                    }
                }
            }
        }
    }

    private class SealedTransfer(val box: JsonObject, val bytes: ByteArray)

    private fun sealTransfer(transferId: String, files: List<Pair<String, ByteArray>>): SealedTransfer {
        val payload = JsonObject().apply {
            addProperty("formatVersion", 1)
            addProperty("transferId", transferId)
            addProperty("createdAtEpochMs", EPOCH_MS)
            add(
                "files",
                JsonArray().apply {
                    files.forEach { (name, bytes) ->
                        add(
                            JsonObject().apply {
                                addProperty("name", name)
                                addProperty("size", bytes.size)
                                addProperty("sha256", sha256(bytes))
                                addProperty("mimeType", "application/octet-stream")
                            }
                        )
                    }
                },
            )
        }
        val (box, contentKey) = E2eSealedBox.sealWithKey(
            payload = payload,
            context = E2eSealedBox.fileContext(transferId),
            sender = sender,
            recipients = listOf(E2eRecipient(PHONE_ID, phoneKey.publicKey)),
        )
        val concat = ByteArrayOutputStream().apply { files.forEach { write(it.second) } }.toByteArray()
        val sealedBytes = ByteArrayOutputStream().also { out ->
            E2eSegmentStream.sealFile(
                input = ByteArrayInputStream(concat),
                output = out,
                valueKey = E2eSegmentStream.fileValueKey(contentKey),
            )
        }.toByteArray()
        return SealedTransfer(box, sealedBytes)
    }

    private fun welcome(features: List<String>, accountKind: String = "member") =
        DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_WELCOME) {
            addProperty("account", "alice")
            add("features", JsonArray().apply { features.forEach(::add) })
            addProperty("accountKind", accountKind)
        }

    private fun directoryEnvelope() = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_DIRECTORY) {
        addProperty("revision", 1)
        add(
            "devices",
            JsonArray().apply {
                add(
                    JsonObject().apply {
                        addProperty("deviceId", SENDER_ID)
                        addProperty("deviceName", SENDER_NAME)
                        addProperty("product", "fms-windows")
                        addProperty("e2eKem", senderKey.kem)
                        add("capabilities", JsonArray().apply { add("e2e-v1") })
                        add("roles", JsonArray())
                    }
                )
            },
        )
        add("resources", JsonArray())
        add("broadcasts", JsonArray())
    }

    private fun queueEnvelope(records: List<JsonObject>, more: Boolean) =
        DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_FILE_QUEUE) {
            add("records", JsonArray().apply { records.forEach(::add) })
            addProperty(DeviceExchangeEnvelope.KEY_MORE, more)
        }

    private fun recordStub(transferId: String) = JsonObject().apply {
        addProperty(DeviceExchangeEnvelope.KEY_TRANSFER_ID, transferId)
        addProperty(DeviceExchangeEnvelope.KEY_SIZE, MIN_SEALED_SIZE)
        addProperty(DeviceExchangeEnvelope.KEY_STORED_AT, "2026-12-14T00:00:00Z")
        addProperty(DeviceExchangeEnvelope.KEY_SOURCE_DEVICE_ID, SENDER_ID)
        add(DeviceExchangeEnvelope.KEY_BOX, JsonObject())
    }

    private fun fileDataEnvelope(
        transferId: String,
        size: Long,
        box: JsonObject,
        offset: Long? = null,
    ) = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_FILE_DATA) {
        addProperty(DeviceExchangeEnvelope.KEY_TRANSFER_ID, transferId)
        addProperty(DeviceExchangeEnvelope.KEY_SIZE, size)
        if (offset != null) {
            addProperty(DeviceExchangeEnvelope.KEY_OFFSET, offset)
        }
        add(DeviceExchangeEnvelope.KEY_BOX, box)
    }

    private fun fileOkEnvelope(transferId: String) =
        DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_FILE_OK) {
            addProperty(DeviceExchangeEnvelope.KEY_TRANSFER_ID, transferId)
            addProperty(DeviceExchangeEnvelope.KEY_STORED_AT, "2026-12-14T00:01:00Z")
        }

    private fun write(output: OutputStream, envelope: DeviceExchangeEnvelope) =
        DeviceExchangeFrameCodec.write(output, envelope, MAX_BODY)

    private fun sha256(bytes: ByteArray): String =
        E2eBytes.hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private class TempIncomingSink(
        val dir: File,
        private val enableCheckpoints: Boolean = false,
    ) : IncomingTransferFileSink {
        val partialDir = File(dir, ".partial").apply { mkdirs() }

        override suspend fun receive(
            fileName: String,
            expectedSize: Long?,
            expectedSha256: String?,
            source: InputStream,
        ): IncomingFileResult = IncomingFileResult.Rejected("unused")

        override suspend fun discard(path: String) {
            File(path).delete()
        }

        override suspend fun createStagingFile(prefix: String): File =
            File.createTempFile(prefix, ".part", partialDir)

        override fun checkpointDirectory(): File? = if (enableCheckpoints) partialDir else null

        override suspend fun placeStagedBatch(stagedFiles: List<Pair<File, String>>): IncomingBatchResult {
            val placed = mutableListOf<String>()
            for ((file, name) in stagedFiles) {
                val target = IncomingTransferFileStore.freeName(
                    dir,
                    IncomingTransferFileStore.fileSystemSafe(name),
                )
                file.renameTo(target)
                placed += target.absolutePath
            }
            return IncomingBatchResult.Placed(placed)
        }
    }

    private companion object {
        const val TOKEN = "token"
        const val PHONE_ID = "PhoneDeviceId000000001"
        const val SENDER_ID = "SenderDeviceId00000001"
        const val SENDER_NAME = "Windows Desktop"
        const val TRANSFER_1 = "TransferId000000000001"
        const val TRANSFER_2 = "TransferId000000000002"
        const val MAX_BODY = DeviceExchangeFrameCodec.MAX_FRAME_BODY_AUTHENTICATED
        const val MIN_SEALED_SIZE = 16L
        const val EPOCH_MS = 1_700_000_000_000L
        const val RESUME_PART1_BYTES = 70_000
        const val RESUME_PART2_BYTES = 62_096
        const val RESUME_BYTE_MOD = 251
        const val TRUNCATED_TAIL_BYTES = 128
    }
}
