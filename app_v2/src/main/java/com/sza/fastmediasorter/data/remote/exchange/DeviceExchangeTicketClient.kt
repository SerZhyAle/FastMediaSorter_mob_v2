package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonSyntaxException
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.data.security.e2e.E2eOpenResult
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.data.security.e2e.E2eSegmentStream
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollment
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketManifest
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketRefusal
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketResult
import com.sza.fastmediasorter.domain.model.ticket.TicketProject
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** Outcome gate for any ticket-channel request before a ticket frame is sent (DEVICE-EXCHANGE 1.20 item GI). */
sealed interface ExchangeTicketOutcome<out T> {
    data class Done<T>(val value: T) : ExchangeTicketOutcome<T>
    data object NotOffered : ExchangeTicketOutcome<Nothing>
    data object Guest : ExchangeTicketOutcome<Nothing>
    data object NotSealed : ExchangeTicketOutcome<Nothing>
}

/** Result of one `ticket-put` transfer (1.20 item GK). */
sealed interface ExchangeTicketPutResult {
    data class Stored(val packetId: String, val storedAt: String?) : ExchangeTicketPutResult
    data object NoReceiver : ExchangeTicketPutResult
    data class Refused(val reason: String) : ExchangeTicketPutResult
}

/** One entry of `ticket-states.records` opened for this device (1.21 items GQ and GR). */
sealed interface ExchangeTicketState {
    data object Stored : ExchangeTicketState
    data object Received : ExchangeTicketState
    data class Answered(val result: TicketPacketResult) : ExchangeTicketState
    data class RefusedVerdict(val refusal: TicketPacketRefusal) : ExchangeTicketState
    data object Unopened : ExchangeTicketState
    data object NotFound : ExchangeTicketState
    data object Unavailable : ExchangeTicketState
}

/** Result of `ticket-state` across requested packet ids (1.21 items GR and GS). */
sealed interface ExchangeTicketStatesResult {
    data class States(val states: Map<String, ExchangeTicketState>) : ExchangeTicketStatesResult
    data class Refused(val reason: String) : ExchangeTicketStatesResult
}

/** Result of `ticket-projects-get` (1.20 item GK). */
sealed interface ExchangeTicketProjectsResult {
    data class Projects(val projects: List<TicketProject>) : ExchangeTicketProjectsResult
    data object NotFound : ExchangeTicketProjectsResult
    data class Refused(val reason: String) : ExchangeTicketProjectsResult
}

/**
 * The sender half of the sealed ticket channel (contract DEVICE-EXCHANGE 1.20 items GI to GO and 1.21 items
 * GQ to GS). Every call opens an authenticated stream for [DeviceExchangeAccountEntry], checks `welcome`
 * features before emitting any ticket frame, and streams payload files in 64 KiB sealed segments so packets
 * up to 200 MiB never sit in memory.
 */
@Singleton
class DeviceExchangeTicketClient internal constructor(
    private val accounts: DeviceExchangeAccountClient,
    private val liveControl: ExchangeLiveControlAccess = ExchangeLiveControlAccess.NONE,
) {

    @Inject
    constructor(
        accounts: DeviceExchangeAccountClient,
        liveControl: ExchangeLiveControlRouter,
    ) : this(
        accounts = accounts,
        liveControl = liveControl as ExchangeLiveControlAccess,
    )

    /**
     * Seals and uploads the packet in [packetFolder] with its [manifestBytes] to every trusted `ticket-inbox`
     * device of [entry] (1.20 items GJ and GK).
     */
    suspend fun put(
        entry: DeviceExchangeAccountEntry,
        packetFolder: File,
        manifestBytes: ByteArray,
        keySource: ExchangeClipboardKeySource,
        onProgress: ((Long, Long) -> Unit)? = null,
    ): ExchangeClipboardAnswer<ExchangeTicketOutcome<ExchangeTicketPutResult>> {
        val parsed = parseManifest(manifestBytes)
            ?: throw IOException("manifest.json is missing required packet metadata")
        verifyLocalFiles(packetFolder, parsed.files)
        val clearSize = parsed.files.sumOf { it.size } + manifestBytes.size.toLong()
        val sealedSize = E2eSegmentStream.sealedSize(clearSize)
        // TICKET-CHANNEL, Put: the first envelope after `hello` fixes what a stream is. Directory lookup runs
        // on the shared control stream, while the packet travels on a dedicated data stream.
        val prepared = withTicketControlStream(entry) { stream ->
            sealForReceivers(stream, parsed, manifestBytes, sealedSize, keySource)
        }
        val outcome: ExchangeTicketOutcome<ExchangeTicketPutResult> = when (val gate = prepared.result) {
            ExchangeTicketOutcome.NotOffered -> ExchangeTicketOutcome.NotOffered
            ExchangeTicketOutcome.Guest -> ExchangeTicketOutcome.Guest
            ExchangeTicketOutcome.NotSealed -> ExchangeTicketOutcome.NotSealed
            is ExchangeTicketOutcome.Done -> when (val step = gate.value) {
                is PutStep.Ended -> ExchangeTicketOutcome.Done(step.result)
                is PutStep.Sealed -> return withTicketSession(entry) { session ->
                    session.send(putEnvelope(parsed.packetId, sealedSize, step.box))
                    val ready = awaitAnswer(session, READY_ANSWERS)
                    when (ready?.type) {
                        DeviceExchangeEnvelope.TYPE_TICKET_READY -> {
                            val key = step.contentKey
                            streamSealedPacket(
                                session,
                                packetFolder,
                                parsed.files,
                                manifestBytes,
                                clearSize,
                                key,
                                onProgress,
                            )
                            parseStored(awaitAnswer(session, STORED_ANSWERS))
                        }
                        DeviceExchangeEnvelope.TYPE_REFUSED -> ExchangeTicketPutResult.Refused(reasonOf(ready))
                        else -> throw DeviceExchangeWireException("ticket-put was not answered with ticket-ready")
                    }
                }
            }
        }
        return ExchangeClipboardAnswer(prepared.welcome, outcome)
    }

    private sealed interface PutStep {
        class Sealed(val box: JsonObject, val contentKey: ByteArray) : PutStep
        class Ended(val result: ExchangeTicketPutResult) : PutStep
    }

    private suspend fun sealForReceivers(
        stream: LiveControlStream,
        parsed: ParsedManifest,
        manifestBytes: ByteArray,
        sealedSize: Long,
        keySource: ExchangeClipboardKeySource,
    ): PutStep {
        val tooLarge = PutStep.Ended(ExchangeTicketPutResult.Refused(DeviceExchangeEnvelope.REASON_LIMIT_REACHED))
        if (sealedSize > (stream.welcome.ticketBytes ?: DEFAULT_TICKET_BYTES)) return tooLarge
        val directory = listDirectory(stream)
        val keys = directory?.let { keySource.keysFor(it.devices) }
        val receivers = selectReceivers(directory?.devices.orEmpty(), keys)
        val self = keys?.self
        val payload = buildPutPayload(parsed, manifestBytes)
        return when {
            self == null || receivers.isEmpty() -> PutStep.Ended(ExchangeTicketPutResult.NoReceiver)
            payload.toString().toByteArray(Charsets.UTF_8).size > MAX_BOX_PAYLOAD_BYTES -> tooLarge
            else -> {
                val context = E2eSealedBox.ticketContext(parsed.packetId)
                val (box, contentKey) = E2eSealedBox.sealWithKey(payload, context, self, receivers)
                Timber.i(
                    "Exchange ticket put: id=%s files=%d sealedBytes=%d receivers=%d",
                    shortPacketTag(parsed.packetId),
                    parsed.files.size,
                    sealedSize,
                    receivers.size,
                )
                PutStep.Sealed(box, contentKey)
            }
        }
    }

    /**
     * Queries `ticket-state` for [packetIds] in batches up to 64, halving on `capacity` per item GS until
     * every record is read or a single-id query is refused.
     */
    suspend fun readStates(
        entry: DeviceExchangeAccountEntry,
        packetIds: List<String>,
        keySource: ExchangeClipboardKeySource,
    ): ExchangeClipboardAnswer<ExchangeTicketOutcome<ExchangeTicketStatesResult>> = withTicketControlStream(
        entry
    ) { stream ->
        val distinct = packetIds.distinct()
        if (distinct.isEmpty()) {
            return@withTicketControlStream ExchangeTicketStatesResult.States(emptyMap())
        }
        val directory = listDirectory(stream)
        val keys = directory?.let { keySource.keysFor(it.devices) }
        val resolved = linkedMapOf<String, ExchangeTicketState>()
        distinct.chunked(MAX_STATE_IDS).forEach { chunk ->
            val failure = queryStateBatch(stream, keys, chunk, resolved)
            if (failure != null) {
                return@withTicketControlStream ExchangeTicketStatesResult.Refused(failure)
            }
        }
        ExchangeTicketStatesResult.States(resolved)
    }

    /** Reads the server stage and opened verdict (if answered) for one [packetId]. */
    suspend fun readResult(
        entry: DeviceExchangeAccountEntry,
        packetId: String,
        keySource: ExchangeClipboardKeySource,
    ): ExchangeClipboardAnswer<ExchangeTicketOutcome<ExchangeTicketState>> {
        val answer = readStates(entry, listOf(packetId), keySource)
        val mapped = when (val outcome = answer.result) {
            ExchangeTicketOutcome.NotOffered -> ExchangeTicketOutcome.NotOffered
            ExchangeTicketOutcome.Guest -> ExchangeTicketOutcome.Guest
            ExchangeTicketOutcome.NotSealed -> ExchangeTicketOutcome.NotSealed
            is ExchangeTicketOutcome.Done -> when (val result = outcome.value) {
                is ExchangeTicketStatesResult.States ->
                    ExchangeTicketOutcome.Done(result.states[packetId] ?: ExchangeTicketState.NotFound)
                is ExchangeTicketStatesResult.Refused -> ExchangeTicketOutcome.Done(ExchangeTicketState.Unavailable)
            }
        }
        return ExchangeClipboardAnswer(answer.welcome, mapped)
    }

    /** Reads and opens `ticket-projects` from the server for [entry]. */
    suspend fun readProjects(
        entry: DeviceExchangeAccountEntry,
        keySource: ExchangeClipboardKeySource,
    ): ExchangeClipboardAnswer<ExchangeTicketOutcome<ExchangeTicketProjectsResult>> =
        withTicketControlStream(entry) { stream ->
            val directory = listDirectory(stream)
            val keys = directory?.let { keySource.keysFor(it.devices) }
            val answer = stream.request(
                DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_TICKET_PROJECTS_GET),
                PROJECTS_ANSWERS,
            )
            when (answer.type) {
                DeviceExchangeEnvelope.TYPE_TICKET_PROJECTS -> openProjects(answer, keys)
                DeviceExchangeEnvelope.TYPE_REFUSED -> {
                    val reason = reasonOf(answer)
                    if (reason == DeviceExchangeEnvelope.REASON_NOT_FOUND) {
                        ExchangeTicketProjectsResult.NotFound
                    } else {
                        ExchangeTicketProjectsResult.Refused(reason)
                    }
                }
                else -> throw DeviceExchangeWireException("ticket-projects-get was not answered with ticket-projects")
            }
        }

    private suspend fun <T> withTicketControlStream(
        entry: DeviceExchangeAccountEntry,
        block: suspend (LiveControlStream) -> T,
    ): ExchangeClipboardAnswer<ExchangeTicketOutcome<T>> =
        liveControl.withControlStream(entry, { accounts.openAuthenticated(entry) }) { stream ->
            val welcome = stream.welcome
            val outcome = when {
                DeviceExchangeAccountEntry.FEATURE_TICKETS !in welcome.features ->
                    ExchangeTicketOutcome.NotOffered
                welcome.accountKind == DeviceExchangeAccountEntry.ACCOUNT_KIND_GUEST ->
                    ExchangeTicketOutcome.Guest
                DeviceExchangeAccountEntry.FEATURE_SEALED !in welcome.features ->
                    ExchangeTicketOutcome.NotSealed
                else -> ExchangeTicketOutcome.Done(block(stream))
            }
            ExchangeClipboardAnswer(welcome, outcome)
        }

    private suspend fun <T> withTicketSession(
        entry: DeviceExchangeAccountEntry,
        block: suspend (DeviceExchangeSession) -> T,
    ): ExchangeClipboardAnswer<ExchangeTicketOutcome<T>> {
        val session = accounts.openAuthenticated(entry)
        return session.use {
            coroutineScope {
                val closeOnCancel = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        session.close()
                    }
                }
                val welcome = session.welcome
                val outcome = when {
                    DeviceExchangeAccountEntry.FEATURE_TICKETS !in welcome.features ->
                        ExchangeTicketOutcome.NotOffered
                    welcome.accountKind == DeviceExchangeAccountEntry.ACCOUNT_KIND_GUEST ->
                        ExchangeTicketOutcome.Guest
                    DeviceExchangeAccountEntry.FEATURE_SEALED !in welcome.features ->
                        ExchangeTicketOutcome.NotSealed
                    else -> ExchangeTicketOutcome.Done(block(session))
                }
                closeOnCancel.cancel()
                ExchangeClipboardAnswer(welcome, outcome)
            }
        }
    }

    private suspend fun listDirectory(stream: LiveControlStream): DeviceExchangeDirectory? =
        stream.request(DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_LIST), DIRECTORY_ANSWERS)
            .takeIf { it.type == DeviceExchangeEnvelope.TYPE_DIRECTORY }
            ?.let(DeviceExchangeDirectory::from)

    private fun selectReceivers(
        devices: List<SftpRendezvousDevice>,
        keys: ExchangeClipboardKeys?,
    ): List<E2eRecipient> {
        val selfId = keys?.self?.deviceId ?: return emptyList()
        val receiverIds = devices
            .filter { DeviceExchangeEnrollment.ROLE_TICKET_INBOX in it.roles && it.deviceId != selfId }
            .map { it.deviceId }
            .toSet()
        return keys.recipients
            .filter { it.deviceId in receiverIds }
            .take(E2eSealedBox.MAX_RECIPIENTS)
    }

    private suspend fun streamSealedPacket(
        session: DeviceExchangeSession,
        packetFolder: File,
        files: List<ParsedManifestFile>,
        manifestBytes: ByteArray,
        clearSize: Long,
        contentKey: ByteArray,
        onProgress: ((Long, Long) -> Unit)? = null,
    ) {
        val context = currentCoroutineContext()
        val valueKey = E2eSegmentStream.ticketValueKey(contentKey)
        val streams = ArrayList<() -> InputStream>(files.size + 1)
        files.forEach { file ->
            val source = File(packetFolder, file.name)
            streams.add { source.inputStream() }
        }
        streams.add { ByteArrayInputStream(manifestBytes) }
        ConcatInputStream(streams).use { clearStream ->
            val sealedCount = E2eSegmentStream.seal(
                clearStream,
                session.connection.output,
                valueKey,
                checkActive = { context.ensureActive() },
                onProgress = { sent -> onProgress?.invoke(sent, clearSize) },
            )
            if (sealedCount != clearSize) {
                throw IOException("ticket payload stream ended before declared size")
            }
        }
        session.connection.output.flush()
    }

    private suspend fun queryStateBatch(
        stream: LiveControlStream,
        keys: ExchangeClipboardKeys?,
        batch: List<String>,
        out: MutableMap<String, ExchangeTicketState>,
    ): String? {
        val request = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_TICKET_STATE) {
            add(
                DeviceExchangeEnvelope.KEY_PACKET_IDS,
                JsonArray().apply { batch.forEach(::add) },
            )
        }
        val answer = stream.request(request, STATES_ANSWERS)
        return when (answer.type) {
            DeviceExchangeEnvelope.TYPE_TICKET_STATES -> {
                parseStates(answer, keys, out)
                null
            }
            DeviceExchangeEnvelope.TYPE_REFUSED -> {
                val reason = reasonOf(answer)
                if (reason == DeviceExchangeEnvelope.REASON_CAPACITY && batch.size > 1) {
                    val mid = batch.size / 2
                    queryStateBatch(stream, keys, batch.subList(0, mid), out)
                        ?: queryStateBatch(stream, keys, batch.subList(mid, batch.size), out)
                } else {
                    reason
                }
            }
            else -> throw DeviceExchangeWireException("ticket-state was not answered with ticket-states")
        }
    }

    private fun parseStates(
        answer: DeviceExchangeEnvelope,
        keys: ExchangeClipboardKeys?,
        out: MutableMap<String, ExchangeTicketState>,
    ) {
        val records = answer.members.get(DeviceExchangeEnvelope.KEY_RECORDS)
            ?.takeIf(JsonElement::isJsonArray)?.asJsonArray ?: return
        records.forEach { element ->
            val record = element.takeIf(JsonElement::isJsonObject)?.asJsonObject ?: return@forEach
            val packetId = stringOf(record, DeviceExchangeEnvelope.KEY_PACKET_ID) ?: return@forEach
            val stage = stringOf(record, DeviceExchangeEnvelope.KEY_STAGE) ?: return@forEach
            val state = when (stage) {
                STAGE_STORED -> ExchangeTicketState.Stored
                STAGE_RECEIVED -> ExchangeTicketState.Received
                STAGE_ANSWERED -> openVerdict(
                    packetId,
                    record.get(DeviceExchangeEnvelope.KEY_BOX)?.takeIf(JsonElement::isJsonObject)?.asJsonObject,
                    keys,
                )
                else -> ExchangeTicketState.NotFound
            }
            out[packetId] = state
        }
    }

    private fun openVerdict(
        packetId: String,
        box: JsonObject?,
        keys: ExchangeClipboardKeys?,
    ): ExchangeTicketState {
        val self = keys?.self
        val opened = if (self != null && box != null) {
            E2eSealedBox.open(box, E2eSealedBox.ticketResultContext(packetId), self, trustsOf(keys, self))
        } else {
            null
        }
        return when (opened) {
            is E2eOpenResult.Opened -> parseVerdictPayload(opened.payload)
            is E2eOpenResult.Failed -> {
                Timber.w(
                    "Exchange ticket verdict did not open for id=%s (%s)",
                    shortPacketTag(packetId),
                    opened.reason,
                )
                ExchangeTicketState.Unopened
            }
            null -> ExchangeTicketState.Unopened
        }
    }

    private fun parseVerdictPayload(payload: JsonObject): ExchangeTicketState {
        val error = stringOf(payload, KEY_ERROR)
        if (error != null) {
            return ExchangeTicketState.RefusedVerdict(TicketPacketRefusal(error, stringOf(payload, KEY_DETAIL)))
        }
        val tickets = payload.get(KEY_TICKETS)?.takeIf(JsonElement::isJsonArray)?.asJsonArray
            ?.mapNotNull { elem -> elem.takeIf { it.isJsonPrimitive }?.asString?.takeIf(String::isNotBlank) }
            .orEmpty()
        val verdict = stringOf(payload, KEY_VERDICT)?.takeIf(String::isNotBlank)
        return ExchangeTicketState.Answered(TicketPacketResult(tickets = tickets, verdict = verdict))
    }

    private fun openProjects(
        answer: DeviceExchangeEnvelope,
        keys: ExchangeClipboardKeys?,
    ): ExchangeTicketProjectsResult {
        val self = keys?.self
        val box = answer.obj(DeviceExchangeEnvelope.KEY_BOX)
        val opened = if (self != null && box != null) {
            E2eSealedBox.open(box, E2eSealedBox.TICKET_PROJECTS_CONTEXT, self, trustsOf(keys, self))
        } else {
            null
        }
        if (opened is E2eOpenResult.Failed) {
            Timber.w("Exchange ticket projects did not open (%s)", opened.reason)
        }
        val array = (opened as? E2eOpenResult.Opened)
            ?.payload?.get(KEY_PROJECTS)
            ?.takeIf(JsonElement::isJsonArray)?.asJsonArray
        val projects = array?.mapNotNull(::parseProjectEntry).orEmpty()
        return if (projects.isEmpty()) {
            ExchangeTicketProjectsResult.NotFound
        } else {
            ExchangeTicketProjectsResult.Projects(projects)
        }
    }

    private fun parseProjectEntry(elem: JsonElement): TicketProject? {
        val obj = elem.takeIf(JsonElement::isJsonObject)?.asJsonObject
        val key = obj?.let { stringOf(it, KEY_KEY) ?: stringOf(it, KEY_ID) }
        return if (obj != null && key != null && TicketPacketManifest.isValidProjectKey(key)) {
            val name = stringOf(obj, KEY_NAME)?.takeIf(String::isNotBlank) ?: key
            TicketProject(key = key, name = name)
        } else {
            null
        }
    }

    private fun trustsOf(keys: ExchangeClipboardKeys, self: E2eSelf): (String, ByteArray) -> Boolean =
        { from, fromKey ->
            if (from == self.deviceId) {
                E2eBytes.constantTimeEquals(fromKey, self.key.pair.publicKey)
            } else {
                keys.trusts(from, fromKey)
            }
        }

    private fun verifyLocalFiles(packetFolder: File, files: List<ParsedManifestFile>) {
        files.forEach { file ->
            val target = File(packetFolder, file.name)
            if (!target.isFile || target.length() != file.size) {
                throw IOException("staged payload file ${file.name} is missing or incomplete")
            }
        }
    }

    private fun buildPutPayload(parsed: ParsedManifest, manifestBytes: ByteArray): JsonObject =
        JsonObject().apply {
            addProperty(KEY_FORMAT_VERSION, BOX_FORMAT_VERSION)
            addProperty(DeviceExchangeEnvelope.KEY_PACKET_ID, parsed.packetId)
            addProperty(KEY_CREATED_AT_EPOCH_MS, parsed.createdAtEpochMs)
            addProperty(KEY_TTL_SECONDS, parsed.ttlSeconds)
            add(
                KEY_FILES,
                JsonArray().apply {
                    parsed.files.forEach { file ->
                        add(
                            JsonObject().apply {
                                addProperty(KEY_NAME, file.name)
                                addProperty(DeviceExchangeEnvelope.KEY_SIZE, file.size)
                                addProperty(KEY_SHA256, file.sha256)
                                addProperty(KEY_MIME_TYPE, file.mimeType)
                                file.role?.let { addProperty(KEY_ROLE, it) }
                            }
                        )
                    }
                },
            )
            addProperty(KEY_MANIFEST_SIZE, manifestBytes.size.toLong())
            addProperty(KEY_MANIFEST_SHA256, sha256Hex(manifestBytes))
        }

    private fun putEnvelope(packetId: String, sealedSize: Long, box: JsonObject): DeviceExchangeEnvelope =
        DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_TICKET_PUT) {
            addProperty(DeviceExchangeEnvelope.KEY_PACKET_ID, packetId)
            addProperty(DeviceExchangeEnvelope.KEY_SIZE, sealedSize)
            add(DeviceExchangeEnvelope.KEY_BOX, box)
        }

    private fun parseStored(answer: DeviceExchangeEnvelope?): ExchangeTicketPutResult = when (answer?.type) {
        DeviceExchangeEnvelope.TYPE_TICKET_STORED -> ExchangeTicketPutResult.Stored(
            packetId = answer.string(DeviceExchangeEnvelope.KEY_PACKET_ID).orEmpty(),
            storedAt = answer.string(DeviceExchangeEnvelope.KEY_STORED_AT),
        )
        DeviceExchangeEnvelope.TYPE_REFUSED -> {
            val reason = reasonOf(answer)
            if (reason == DeviceExchangeEnvelope.REASON_NO_RECEIVER) {
                ExchangeTicketPutResult.NoReceiver
            } else {
                ExchangeTicketPutResult.Refused(reason)
            }
        }
        else -> throw DeviceExchangeWireException("ticket-put was not answered with ticket-stored")
    }

    private fun awaitAnswer(session: DeviceExchangeSession, answers: Set<String>): DeviceExchangeEnvelope? {
        var answer = session.receive()
        var skipped = 0
        while (answer != null && answer.type !in answers && skipped < MAX_UNRELATED_ENVELOPES) {
            answer = session.receive()
            skipped++
        }
        return answer
    }

    private fun reasonOf(answer: DeviceExchangeEnvelope): String =
        answer.string(DeviceExchangeEnvelope.KEY_REASON) ?: DeviceExchangeAccountClient.REASON_UNKNOWN

    private fun parseManifest(manifestBytes: ByteArray): ParsedManifest? = try {
        val root = JsonParser.parseString(manifestBytes.decodeToString()).asJsonObject
        val packetId = stringOf(root, DeviceExchangeEnvelope.KEY_PACKET_ID) ?: return null
        val createdAt = longOf(root, KEY_CREATED_AT_EPOCH_MS) ?: return null
        val ttlSeconds = longOf(root, KEY_TTL_SECONDS) ?: TicketPacketManifest.DEFAULT_TTL_SECONDS
        val filesArray = root.get(KEY_FILES)?.takeIf(JsonElement::isJsonArray)?.asJsonArray ?: return null
        val files = filesArray.map { element ->
            val obj = element.asJsonObject
            ParsedManifestFile(
                name = stringOf(obj, KEY_NAME) ?: return null,
                size = longOf(obj, DeviceExchangeEnvelope.KEY_SIZE) ?: return null,
                sha256 = stringOf(obj, KEY_SHA256) ?: return null,
                mimeType = stringOf(obj, KEY_MIME_TYPE) ?: return null,
                role = stringOf(obj, KEY_ROLE),
            )
        }
        ParsedManifest(packetId, createdAt, ttlSeconds, files)
    } catch (_: JsonSyntaxException) {
        null
    } catch (_: IllegalStateException) {
        null
    }

    private fun stringOf(obj: JsonObject, key: String): String? =
        obj.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun longOf(obj: JsonObject, key: String): Long? =
        obj.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.toLongOrNull()

    private fun sha256Hex(bytes: ByteArray): String =
        E2eBytes.hex(MessageDigest.getInstance(SHA_256).digest(bytes))

    // Item GL: log lines identify a packetId only by the first 8 hex characters of its SHA-256.
    private fun shortPacketTag(packetId: String): String =
        sha256Hex(packetId.toByteArray(Charsets.UTF_8)).take(LOG_TAG_HEX_CHARS)

    private class ParsedManifest(
        val packetId: String,
        val createdAtEpochMs: Long,
        val ttlSeconds: Long,
        val files: List<ParsedManifestFile>,
    )

    private class ParsedManifestFile(
        val name: String,
        val size: Long,
        val sha256: String,
        val mimeType: String,
        val role: String?,
    )

    private class ConcatInputStream(
        private val suppliers: List<() -> InputStream>,
    ) : InputStream() {
        private var index = 0
        private var current: InputStream? = null

        override fun read(): Int {
            val single = ByteArray(1)
            val count = read(single, 0, 1)
            return if (count <= 0) -1 else single[0].toInt() and BYTE_MASK
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            var result = if (len == 0) 0 else -1
            if (len > 0) {
                var active = ensureCurrent()
                while (active != null) {
                    val read = active.read(b, off, len)
                    if (read >= 0) {
                        result = read
                        break
                    }
                    active.close()
                    current = null
                    active = ensureCurrent()
                }
            }
            return result
        }

        override fun close() {
            current?.close()
            current = null
            index = suppliers.size
        }

        private fun ensureCurrent(): InputStream? {
            while (current == null && index < suppliers.size) {
                current = suppliers[index++].invoke()
            }
            return current
        }
    }

    companion object {
        const val SEGMENT_BYTES = E2eSegmentStream.SEGMENT_SIZE

        /** Default server limit in sealed bytes (210 MiB = 200 MiB clear + segment tags + manifest, item GI). */
        const val DEFAULT_TICKET_BYTES = 220_200_960L
        const val MAX_BOX_PAYLOAD_BYTES = 65_536
        const val MAX_STATE_IDS = 64

        private const val BOX_FORMAT_VERSION = 1
        private const val MAX_UNRELATED_ENVELOPES = 8
        private const val LOG_TAG_HEX_CHARS = 8
        private const val BYTE_MASK = 0xFF
        private const val SHA_256 = "SHA-256"

        private const val STAGE_STORED = "stored"
        private const val STAGE_RECEIVED = "received"
        private const val STAGE_ANSWERED = "answered"

        private const val KEY_FORMAT_VERSION = "formatVersion"
        private const val KEY_CREATED_AT_EPOCH_MS = "createdAtEpochMs"
        private const val KEY_TTL_SECONDS = "ttlSeconds"
        private const val KEY_FILES = "files"
        private const val KEY_NAME = "name"
        private const val KEY_SHA256 = "sha256"
        private const val KEY_MIME_TYPE = "mimeType"
        private const val KEY_ROLE = "role"
        private const val KEY_MANIFEST_SIZE = "manifestSize"
        private const val KEY_MANIFEST_SHA256 = "manifestSha256"
        private const val KEY_ERROR = "error"
        private const val KEY_DETAIL = "detail"
        private const val KEY_TICKETS = "tickets"
        private const val KEY_VERDICT = "verdict"
        private const val KEY_PROJECTS = "projects"
        private const val KEY_KEY = "key"
        private const val KEY_ID = "id"

        private val DIRECTORY_ANSWERS =
            setOf(DeviceExchangeEnvelope.TYPE_DIRECTORY, DeviceExchangeEnvelope.TYPE_REFUSED)
        private val READY_ANSWERS =
            setOf(DeviceExchangeEnvelope.TYPE_TICKET_READY, DeviceExchangeEnvelope.TYPE_REFUSED)
        private val STORED_ANSWERS =
            setOf(DeviceExchangeEnvelope.TYPE_TICKET_STORED, DeviceExchangeEnvelope.TYPE_REFUSED)
        private val STATES_ANSWERS =
            setOf(DeviceExchangeEnvelope.TYPE_TICKET_STATES, DeviceExchangeEnvelope.TYPE_REFUSED)
        private val PROJECTS_ANSWERS =
            setOf(DeviceExchangeEnvelope.TYPE_TICKET_PROJECTS, DeviceExchangeEnvelope.TYPE_REFUSED)
    }
}
