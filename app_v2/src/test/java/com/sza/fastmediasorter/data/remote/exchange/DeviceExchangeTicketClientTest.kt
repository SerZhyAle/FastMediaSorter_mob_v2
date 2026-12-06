package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnection
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnector
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeTrust
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eOpenResult
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.data.security.e2e.E2eSegmentStream
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollment
import com.sza.fastmediasorter.domain.model.ticket.TicketAttachmentRole
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketCodec
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketFile
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketManifest
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketRefusal
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketResult
import com.sza.fastmediasorter.domain.model.ticket.TicketProject
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * S4806: tests [DeviceExchangeTicketClient] against a scripted loopback server and replays the generated
 * FMS_Win transcripts in `device-exchange/ticket-channel-2026-11-21/tickets-v1.json` (`tickets`,
 * `tickets-paging`, `tickets-limits`, `tickets-capacity`, `tickets-expiry`) for DEVICE-EXCHANGE 1.20
 * items GI to GO and 1.21 items GQ to GS.
 */
class DeviceExchangeTicketClientTest {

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
    private val entry = DeviceExchangeAccountEntry("127.0.0.1", server.localPort, "alice", VECTOR_PHONE_ID, null)
    private val accounts = DeviceExchangeAccountClient(connector, tokens, InMemoryE2eKeyStore(), RecordingPinRecorder())
    private val client = DeviceExchangeTicketClient(accounts)

    private val phoneKey = E2eDeviceKey.fromPrivate(hexBytes(PHONE_PRIVATE_HEX))
    private val pcKey = E2eDeviceKey.fromPrivate(hexBytes(PC_PRIVATE_HEX))
    private val self = E2eSelf(VECTOR_PHONE_ID, phoneKey)
    private val pc = E2eSelf(VECTOR_PC_ID, pcKey)
    private val keys = ExchangeClipboardKeySource {
        ExchangeClipboardKeys(
            self,
            listOf(E2eRecipient(VECTOR_PC_ID, pc.key.publicKey)),
        ) { from, key ->
            from == VECTOR_PC_ID && key.contentEquals(pc.key.publicKey)
        }
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `replays generated FMS_Win ticket-states and ticket-projects frames from tickets-v1`() = runBlocking {
        val corpus = loadResourceText(VECTORS_JSON)
        assertEquals(EXPECTED_VECTORS_SHA256, sha256(corpus.toByteArray(Charsets.UTF_8)))
        val root = JsonParser.parseString(corpus).asJsonObject
        val transcripts = root.getAsJsonArray("transcripts").associateBy { it.asJsonObject.get("name").asString }
        val mainSteps = transcripts.getValue("tickets").asJsonObject.getAsJsonArray("steps")
        val verdictStatesFrame = mainSteps
            .map { it.asJsonObject }
            .last { step ->
                step.get("stream")?.asString == "phone-control" &&
                    step.get("direction")?.asString == "server->client" &&
                    step.get("json")?.asString?.contains("\"stage\":\"answered\"") == true
            }
            .get("json").asString
        val projectsFrame = mainSteps
            .map { it.asJsonObject }
            .last { step ->
                step.get("stream")?.asString == "phone-control" &&
                    step.get("direction")?.asString == "server->client" &&
                    step.get("json")?.asString?.contains("\"type\":\"ticket-projects\"") == true
            }
            .get("json").asString

        serve(welcome()) { request, _, output ->
            assertEquals(DeviceExchangeEnvelope.TYPE_TICKET_STATE, request.type)
            write(output, DeviceExchangeEnvelope.decode(verdictStatesFrame))
        }
        val statesOutcome = client.readStates(
            entry,
            listOf("ticket-example-stored", "ticket-vector-s0045-a", "ticket-example-absent", "ticket-example-expired"),
            keys,
        ).result as ExchangeTicketOutcome.Done
        val states = (statesOutcome.value as ExchangeTicketStatesResult.States).states
        assertEquals(ExchangeTicketState.Stored, states["ticket-example-stored"])
        assertEquals(
            ExchangeTicketState.Answered(TicketPacketResult(listOf("fms-a-0012"), "filed")),
            states["ticket-vector-s0045-a"],
        )
        assertEquals(
            ExchangeTicketState.RefusedVerdict(
                TicketPacketRefusal(
                    "PacketExpired",
                    "The lifetime ended 2026-11-23T00:00:00Z; the packet was opened 2026-11-23T01:00:00Z.",
                )
            ),
            states["ticket-example-expired"],
        )
        assertNull(states["ticket-example-absent"])

        serve(welcome()) { request, _, output ->
            assertEquals(DeviceExchangeEnvelope.TYPE_TICKET_PROJECTS_GET, request.type)
            write(output, DeviceExchangeEnvelope.decode(projectsFrame))
        }
        val projectsOutcome = client.readProjects(entry, keys).result as ExchangeTicketOutcome.Done
        assertEquals(
            ExchangeTicketProjectsResult.Projects(
                listOf(
                    TicketProject("fms-a", "Fast Media Sorter A"),
                    TicketProject("fms-b", "Fast Media Sorter B"),
                )
            ),
            projectsOutcome.value,
        )
    }

    @Test
    fun `put of a multi-file packet sends metadata, waits for ticket-ready, and seals raw segments`() = runBlocking {
        val packet = stagePacket(
            packetId = "pkt-multi-file-1",
            files = listOf(
                "text.md" to "Hello from phone\n".toByteArray(),
                "note.txt" to "Attachment bytes".toByteArray(),
            ),
        )
        val received = ArrayBlockingQueue<Pair<DeviceExchangeEnvelope, ByteArray>>(1)
        serve(welcome()) { request, input, output ->
            write(output, DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_TICKET_READY))
            val declaredSize = request.members.get(DeviceExchangeEnvelope.KEY_SIZE).asInt
            val raw = ByteArray(declaredSize).also { DataInputStream(input).readFully(it) }
            received.put(request to raw)
            write(
                output,
                DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_TICKET_STORED) {
                    addProperty(DeviceExchangeEnvelope.KEY_PACKET_ID, packet.packetId)
                    addProperty(DeviceExchangeEnvelope.KEY_STORED_AT, STORED_AT)
                },
            )
        }

        val answer = client.put(entry, packet.dir, packet.manifestBytes, keys)
        val outcome = answer.result as ExchangeTicketOutcome.Done
        assertEquals(ExchangeTicketPutResult.Stored(packet.packetId, STORED_AT), outcome.value)

        val (putFrame, sealedBytes) = received.poll(WAIT_SECONDS, TimeUnit.SECONDS)!!
        assertEquals(DeviceExchangeEnvelope.TYPE_TICKET_PUT, putFrame.type)
        assertEquals(packet.packetId, putFrame.string(DeviceExchangeEnvelope.KEY_PACKET_ID))
        val opened = E2eSealedBox.open(
            putFrame.obj(DeviceExchangeEnvelope.KEY_BOX),
            E2eSealedBox.ticketContext(packet.packetId),
            pc,
        ) { from, key -> from == VECTOR_PHONE_ID && key.contentEquals(phoneKey.publicKey) } as E2eOpenResult.Opened
        val clearOut = ByteArrayOutputStream()
        val clearLen = E2eSegmentStream.open(
            ByteArrayInputStream(sealedBytes),
            clearOut,
            E2eSegmentStream.ticketValueKey(opened.contentKey),
        )
        assertEquals(packet.clearBytes.size.toLong(), clearLen)
        assertArrayEquals(packet.clearBytes, clearOut.toByteArray())
    }

    @Test
    fun `put spans multiple 64 KiB segments cleanly`() = runBlocking {
        val largePayload = ByteArray(MULTI_SEGMENT_BYTES) { (it % MOD_BYTE).toByte() }
        val packet = stagePacket(
            packetId = "pkt-multi-seg-1",
            files = listOf("blob.bin" to largePayload),
        )
        val received = ArrayBlockingQueue<ByteArray>(1)
        serve(welcome()) { request, input, output ->
            write(output, DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_TICKET_READY))
            val declaredSize = request.members.get(DeviceExchangeEnvelope.KEY_SIZE).asInt
            val raw = ByteArray(declaredSize).also { DataInputStream(input).readFully(it) }
            received.put(raw)
            write(
                output,
                DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_TICKET_STORED) {
                    addProperty(DeviceExchangeEnvelope.KEY_PACKET_ID, packet.packetId)
                    addProperty(DeviceExchangeEnvelope.KEY_STORED_AT, STORED_AT)
                },
            )
        }

        val outcome = client.put(entry, packet.dir, packet.manifestBytes, keys).result as ExchangeTicketOutcome.Done
        assertTrue(outcome.value is ExchangeTicketPutResult.Stored)
        val raw = received.poll(WAIT_SECONDS, TimeUnit.SECONDS)!!
        assertEquals(E2eSegmentStream.sealedSize(packet.clearBytes.size.toLong()).toInt(), raw.size)
    }

    @Test
    fun `no-feature server receives zero ticket frames`() = runBlocking {
        val packet = stagePacket("pkt-no-feat", listOf("text.md" to "hi\n".toByteArray()))
        val seen = serve(welcome(features = listOf("directory", "sealed"))) { _, _, _ -> }

        val answer = client.put(entry, packet.dir, packet.manifestBytes, keys)

        assertEquals(ExchangeTicketOutcome.NotOffered, answer.result)
        assertNull(seen.poll(NO_FRAME_WAIT_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `no-sealed server receives zero ticket frames`() = runBlocking {
        val packet = stagePacket("pkt-no-seal", listOf("text.md" to "hi\n".toByteArray()))
        val seen = serve(welcome(features = listOf("directory", "tickets"))) { _, _, _ -> }

        val answer = client.put(entry, packet.dir, packet.manifestBytes, keys)

        assertEquals(ExchangeTicketOutcome.NotSealed, answer.result)
        assertNull(seen.poll(NO_FRAME_WAIT_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `guest account receives zero ticket frames`() = runBlocking {
        val packet = stagePacket("pkt-guest", listOf("text.md" to "hi\n".toByteArray()))
        val seen = serve(welcome(kind = "guest")) { _, _, _ -> }

        val answer = client.put(entry, packet.dir, packet.manifestBytes, keys)

        assertEquals(ExchangeTicketOutcome.Guest, answer.result)
        assertNull(seen.poll(NO_FRAME_WAIT_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `refusal reasons on ticket-put and ticket-projects-get are mapped without fallback`() = runBlocking {
        val packet = stagePacket("pkt-refusals", listOf("text.md" to "hi\n".toByteArray()))
        val reasons = listOf(
            DeviceExchangeEnvelope.REASON_NOT_PERMITTED,
            DeviceExchangeEnvelope.REASON_LIMIT_REACHED,
            DeviceExchangeEnvelope.REASON_CAPACITY,
            DeviceExchangeEnvelope.REASON_NO_RECEIVER,
            DeviceExchangeEnvelope.REASON_DUPLICATE,
            DeviceExchangeEnvelope.REASON_UNAVAILABLE,
        )
        for (reason in reasons) {
            serve(welcome()) { _, _, output ->
                write(output, DeviceExchangeEnvelope.refused(reason))
            }
            val outcome = client.put(entry, packet.dir, packet.manifestBytes, keys).result as ExchangeTicketOutcome.Done
            assertEquals(ExchangeTicketPutResult.Refused(reason), outcome.value)
        }

        // Local ticketBytes limit refusal sends no ticket-put frame.
        val seenSmallLimit = serve(welcome(ticketBytes = 10L)) { _, _, _ -> }
        val limitOutcome = client.put(
            entry,
            packet.dir,
            packet.manifestBytes,
            keys
        ).result as ExchangeTicketOutcome.Done
        assertEquals(ExchangeTicketPutResult.Refused(DeviceExchangeEnvelope.REASON_LIMIT_REACHED), limitOutcome.value)
        assertNull(seenSmallLimit.poll(NO_FRAME_WAIT_MS, TimeUnit.MILLISECONDS))

        // Projects not-found refusal maps cleanly.
        serve(welcome()) { _, _, output ->
            write(output, DeviceExchangeEnvelope.refused(DeviceExchangeEnvelope.REASON_NOT_FOUND))
        }
        val projOutcome = client.readProjects(entry, keys).result as ExchangeTicketOutcome.Done
        assertEquals(ExchangeTicketProjectsResult.NotFound, projOutcome.value)
    }

    @Test
    fun `readStates halves batch on capacity refusal and readResult opens PacketExpired`() = runBlocking {
        val requests = ArrayBlockingQueue<List<String>>(MAX_REQUEST_LOG)
        serveMulti(welcome()) { request, _, output ->
            if (request.type == DeviceExchangeEnvelope.TYPE_TICKET_STATE) {
                val ids = request.members.getAsJsonArray(DeviceExchangeEnvelope.KEY_PACKET_IDS).map { it.asString }
                requests.put(ids)
                if (ids.size > 1) {
                    write(output, DeviceExchangeEnvelope.refused(DeviceExchangeEnvelope.REASON_CAPACITY))
                } else {
                    val id = ids.single()
                    val verdictBox = E2eSealedBox.seal(
                        JsonObject().apply {
                            addProperty("error", "PacketExpired")
                            addProperty("detail", "Expired")
                        },
                        E2eSealedBox.ticketResultContext(id),
                        pc,
                        listOf(E2eRecipient(VECTOR_PHONE_ID, phoneKey.publicKey)),
                    )
                    write(
                        output,
                        DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_TICKET_STATES) {
                            add(
                                DeviceExchangeEnvelope.KEY_RECORDS,
                                JsonArray().apply {
                                    add(
                                        JsonObject().apply {
                                            addProperty(DeviceExchangeEnvelope.KEY_PACKET_ID, id)
                                            addProperty(
                                                DeviceExchangeEnvelope.KEY_STAGE,
                                                if (id == "p1") "received" else "answered",
                                            )
                                            if (id != "p1") add(DeviceExchangeEnvelope.KEY_BOX, verdictBox)
                                        }
                                    )
                                },
                            )
                        },
                    )
                }
            }
        }

        val outcome = client.readStates(entry, listOf("p1", "p2"), keys).result as ExchangeTicketOutcome.Done
        val states = (outcome.value as ExchangeTicketStatesResult.States).states
        assertEquals(ExchangeTicketState.Received, states["p1"])
        assertEquals(ExchangeTicketState.RefusedVerdict(TicketPacketRefusal("PacketExpired", "Expired")), states["p2"])
        assertEquals(listOf("p1", "p2"), requests.poll(WAIT_SECONDS, TimeUnit.SECONDS))
        assertEquals(listOf("p1"), requests.poll(WAIT_SECONDS, TimeUnit.SECONDS))
        assertEquals(listOf("p2"), requests.poll(WAIT_SECONDS, TimeUnit.SECONDS))
    }

    private fun welcome(
        features: List<String> = listOf("directory", "tickets", "sealed"),
        kind: String? = null,
        ticketBytes: Long? = null,
    ) = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_WELCOME) {
        add("features", JsonArray().apply { features.forEach(::add) })
        kind?.let { addProperty("accountKind", it) }
        ticketBytes?.let { addProperty("ticketBytes", it) }
    }

    private fun directoryWithPc() = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_DIRECTORY) {
        addProperty("revision", 1)
        add(
            "devices",
            JsonArray().apply {
                add(
                    JsonObject().apply {
                        addProperty("deviceId", VECTOR_PHONE_ID)
                        addProperty("deviceName", "Phone")
                        addProperty("product", "fms-android")
                        add("roles", JsonArray().apply { add(DeviceExchangeEnrollment.ROLE_RESOURCE_CONSUMER) })
                        add("capabilities", JsonArray().apply { add("e2e-v1") })
                        add("e2eKey", phoneKey.toWire())
                        addProperty("presence", "online")
                        addProperty("updatedAtMs", 1L)
                    }
                )
                add(
                    JsonObject().apply {
                        addProperty("deviceId", VECTOR_PC_ID)
                        addProperty("deviceName", "PC")
                        addProperty("product", "fms-windows")
                        add("roles", JsonArray().apply { add(DeviceExchangeEnrollment.ROLE_TICKET_INBOX) })
                        add("capabilities", JsonArray().apply { add("e2e-v1") })
                        add("e2eKey", pcKey.toWire())
                        addProperty("presence", "online")
                        addProperty("updatedAtMs", 1L)
                    }
                )
            },
        )
    }

    private fun serve(
        welcome: DeviceExchangeEnvelope,
        handle: (DeviceExchangeEnvelope, InputStream, OutputStream) -> Unit,
    ): ArrayBlockingQueue<DeviceExchangeEnvelope> {
        val seen = ArrayBlockingQueue<DeviceExchangeEnvelope>(1)
        thread(isDaemon = true) {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                checkNotNull(DeviceExchangeFrameCodec.read(input))
                DeviceExchangeFrameCodec.write(output, welcome)
                var request = runCatching { DeviceExchangeFrameCodec.read(input, MAX_BODY) }.getOrNull()
                if (request?.type == DeviceExchangeEnvelope.TYPE_LIST) {
                    write(output, directoryWithPc())
                    request = runCatching { DeviceExchangeFrameCodec.read(input, MAX_BODY) }.getOrNull()
                }
                if (request != null) {
                    seen.put(request)
                    handle(request, input, output)
                    input.read()
                }
            }
        }
        return seen
    }

    private fun serveMulti(
        welcome: DeviceExchangeEnvelope,
        handle: (DeviceExchangeEnvelope, InputStream, OutputStream) -> Unit,
    ) {
        thread(isDaemon = true) {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                checkNotNull(DeviceExchangeFrameCodec.read(input))
                DeviceExchangeFrameCodec.write(output, welcome)
                while (true) {
                    val request = runCatching { DeviceExchangeFrameCodec.read(input, MAX_BODY) }.getOrNull() ?: break
                    if (request.type == DeviceExchangeEnvelope.TYPE_LIST) {
                        write(output, directoryWithPc())
                    } else {
                        handle(request, input, output)
                    }
                }
            }
        }
    }

    private class StagedPacket(
        val packetId: String,
        val dir: File,
        val manifestBytes: ByteArray,
        val clearBytes: ByteArray,
    )

    private fun stagePacket(packetId: String, files: List<Pair<String, ByteArray>>): StagedPacket {
        val dir = folder.newFolder(packetId)
        val clearOut = ByteArrayOutputStream()
        val manifestFiles = files.map { (name, bytes) ->
            File(dir, name).writeBytes(bytes)
            clearOut.write(bytes)
            TicketPacketFile(
                name = name,
                size = bytes.size.toLong(),
                sha256 = sha256(bytes),
                mimeType = "application/octet-stream",
                role = TicketAttachmentRole.OTHER,
            )
        }
        val manifest = TicketPacketManifest(
            packetId = packetId,
            createdAtEpochMs = CREATED_AT_MS,
            senderDeviceName = "Phone",
            senderDeviceId = VECTOR_PHONE_ID,
            targetDeviceName = null,
            files = manifestFiles,
            project = null,
            text = null,
        )
        val manifestBytes = TicketPacketCodec.manifestToJson(manifest).toByteArray(Charsets.UTF_8)
        File(dir, TicketPacketManifest.MANIFEST_FILE_NAME).writeBytes(manifestBytes)
        clearOut.write(manifestBytes)
        return StagedPacket(packetId, dir, manifestBytes, clearOut.toByteArray())
    }

    private fun write(output: OutputStream, vararg envelopes: DeviceExchangeEnvelope) =
        envelopes.forEach { DeviceExchangeFrameCodec.write(output, it, MAX_BODY) }

    private fun loadResourceText(path: String): String =
        checkNotNull(javaClass.classLoader?.getResourceAsStream(path)) { "missing resource $path" }
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun hexBytes(hex: String): ByteArray =
        hex.chunked(2).map { it.toInt(HEX_RADIX).toByte() }.toByteArray()

    private companion object {
        const val VECTOR_PHONE_ID = "TeRGnrQsGNWcjaBbz2pBog"
        const val VECTOR_PC_ID = "tS9jtRSEY4Wq_Qi2i2i_lw"
        const val PHONE_PRIVATE_HEX = "8de947620593691cc83586e8db24bfa306b9d554e7434d453692909a828cfb7c"
        const val PC_PRIVATE_HEX = "af37a158c50184b82b3f055834c76431c098ccc4ba78f4677ec9172f8e4676ed"
        const val VECTORS_JSON = "device-exchange/ticket-channel-2026-11-21/tickets-v1.json"
        const val EXPECTED_VECTORS_SHA256 = "52e6023717309b3632f48108e4cfe14584ddd951a68c6aa14a488060c6689746"
        const val TOKEN = "tok3n"
        const val STORED_AT = "2026-10-07T12:00:00Z"
        const val CREATED_AT_MS = 1_794_389_400_000L
        const val MULTI_SEGMENT_BYTES = 140_000
        const val MOD_BYTE = 251
        const val HEX_RADIX = 16
        const val MAX_BODY = DeviceExchangeFrameCodec.MAX_FRAME_BODY_AUTHENTICATED
        const val WAIT_SECONDS = 2L
        const val NO_FRAME_WAIT_MS = 150L
        const val MAX_REQUEST_LOG = 8
    }
}
