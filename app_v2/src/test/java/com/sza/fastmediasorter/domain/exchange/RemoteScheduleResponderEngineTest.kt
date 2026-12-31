package com.sza.fastmediasorter.domain.exchange

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.ExchangeSealing
import com.sza.fastmediasorter.data.security.e2e.E2eOpenResult
import com.sza.fastmediasorter.data.security.e2e.E2eRandom
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.data.security.e2e.E2eVectorsGenerator
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.ScheduledOpType
import com.sza.fastmediasorter.domain.model.ScheduledOperation
import com.sza.fastmediasorter.domain.model.ScheduledRunOutcome
import com.sza.fastmediasorter.domain.model.ScheduledRunReason
import com.sza.fastmediasorter.domain.model.ScheduledRunRecord
import com.sza.fastmediasorter.domain.model.ScheduledRunStatus
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.domain.model.TimeFilter
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleConsentDetails
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleConsentOutcome
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleConsentPolicy
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleConsentPrompter
import com.sza.fastmediasorter.domain.remoteschedule.RemoteSchedulePlace
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleRequestRing
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleResponderEngine
import com.sza.fastmediasorter.domain.remoteschedule.ResolvedSchedulePlace
import com.sza.fastmediasorter.domain.remoteschedule.ScheduleConsentPromptSpec
import com.sza.fastmediasorter.domain.remoteschedule.ScheduleResponderGateway
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sealed wire + engine responder tests for `DEVICE-EXCHANGE` 1.15 (`FMSAND-5693`, `F8-04`, `F8-07`). */
class RemoteScheduleResponderEngineTest {

    private val requesterSelf = E2eVectorsGenerator.self("pc-controller")
    private val phoneSelf = E2eVectorsGenerator.self("android-phone")
    private var trustRequester = true

    private val phoneSealing
        get() = ExchangeSealing(
            self = phoneSelf,
            recipients = listOf(E2eRecipient(requesterSelf.deviceId, requesterSelf.key.publicKey)),
            states = emptyMap(),
            trusted = if (trustRequester) mapOf(requesterSelf.deviceId to requesterSelf.key.kem) else emptyMap(),
        )

    private val gateway = FakeGateway()
    private val prompter = FakePrompter()
    private val ring = RemoteScheduleRequestRing()
    private val engine = RemoteScheduleResponderEngine(gateway, prompter, ring) { 1_700_000_000_000L }
    private val directory = DeviceExchangeDirectory(
        revision = 1L,
        devices = listOf(
            SftpRendezvousDevice(
                deviceId = requesterSelf.deviceId,
                deviceName = "SZAMEDIA",
                product = "fms-win-share-manager",
                productVersion = "26.12",
                platform = "windows",
                roles = emptyList(),
                presence = SftpRendezvousDevice.PRESENCE_ONLINE,
                updatedAtMs = 1_000L,
                writtenAtMs = 1_000L,
                ttlSeconds = 60L,
                e2eKem = requesterSelf.key.kem,
            ),
        ),
        resources = listOf(
            SftpRendezvousResource(
                resourceId = "res-src",
                deviceId = phoneSelf.deviceId,
                kind = SftpRendezvousResource.KIND_SFTP_SHARE,
                name = "Photos",
                descriptor = null,
                updatedAtMs = 1_000L,
                writtenAtMs = 1_000L,
                ttlSeconds = 0L,
            ),
        ),
        broadcasts = emptyList(),
    )
    private val manager = RemoteScheduleAnswerManager(engine, { directory }, E2eRandom.secure)

    @Test
    fun `spoofed clear fromDeviceId is ignored and answer seals to opened sender`() = runBlocking {
        val frame = sealRequest(
            requestId = "req-1",
            payload = """{"v":1,"verb":"places"}""",
            clearFrom = "spoofed-device-id",
        )
        val reply = requireNotNull(manager.answer(ENTRY, frame, { phoneSealing }, emptyFlow()))
        assertEquals(requesterSelf.deviceId, reply.string(RemoteScheduleAnswerManager.KEY_TO_DEVICE_ID))
        val clear = openResult("req-1", reply)
        assertEquals("ok", clear.get("outcome").asString)
        // A locked or read-only resource is still a nameable place; the refusal belongs to `save`.
        assertEquals(
            listOf("res-src", "res-dst", "res-pin", "res-ro"),
            clear.getAsJsonArray("places").map { it.asJsonObject.get("resourceId").asString },
        )
    }

    @Test
    fun `box moved to another requestId or untrusted key is dropped`() = runBlocking {
        val moved = sealRequest("req-a", """{"v":1,"verb":"places"}""", sealedRequestId = "req-b")
        assertNull(manager.answer(ENTRY, moved, { phoneSealing }, emptyFlow()))

        trustRequester = false
        val untrusted = sealRequest("req-c", """{"v":1,"verb":"places"}""")
        assertNull(manager.answer(ENTRY, untrusted, { phoneSealing }, emptyFlow()))
    }

    @Test
    fun `never policy refuses every verb with not-permitted`() = runBlocking {
        gateway.policy = RemoteScheduleConsentPolicy.NEVER
        val reply = requireNotNull(
            manager.answer(ENTRY, sealRequest("req-n", """{"v":1,"verb":"places"}"""), { phoneSealing }, emptyFlow()),
        )
        val clear = openResult("req-n", reply)
        assertEquals("refused", clear.get("outcome").asString)
        assertEquals("not-permitted", clear.get("reason").asString)
        assertEquals(0, prompter.asks.size)
    }

    @Test
    fun `ask policy prompts on save, replays idempotently, and declines on timeout`() = runBlocking {
        prompter.nextOutcome = RemoteScheduleConsentOutcome.ACCEPTED
        val saveJson = """{
            "v":1,"verb":"save",
            "definition":{
                "action":"copy",
                "source":{"deviceId":"${phoneSelf.deviceId}","resourceId":"res-src"},
                "destination":{"deviceId":"${phoneSelf.deviceId}","resourceId":"res-dst"},
                "at":{"hour":2,"minute":15},
                "intervalMinutes":60
            }
        }"""
        val first = requireNotNull(
            manager.answer(ENTRY, sealRequest("req-save-1", saveJson), { phoneSealing }, emptyFlow()),
        )
        val firstClear = openResult("req-save-1", first)
        assertEquals("ok", firstClear.get("outcome").asString)
        assertEquals(1, gateway.operations.size)
        assertEquals(1, prompter.asks.size)
        assertEquals("SZAMEDIA", prompter.asks.single().requesterName)

        // Repeat with the same requestId returns stored result without prompting or creating a duplicate.
        val repeat = requireNotNull(
            manager.answer(ENTRY, sealRequest("req-save-1", saveJson), { phoneSealing }, emptyFlow()),
        )
        assertEquals(firstClear, openResult("req-save-1", repeat))
        assertEquals(1, gateway.operations.size)
        assertEquals(1, prompter.asks.size)

        // Timeout / decline on second request creates nothing.
        prompter.nextOutcome = RemoteScheduleConsentOutcome.DECLINED
        val declined = requireNotNull(
            manager.answer(ENTRY, sealRequest("req-save-2", saveJson), { phoneSealing }, emptyFlow()),
        )
        assertEquals("declined", openResult("req-save-2", declined).get("reason").asString)
        assertEquals(1, gateway.operations.size)
    }

    @Test
    fun `F8-07 disconnect during ask cancels without saving or recording ring`() = runBlocking {
        prompter.nextOutcome = RemoteScheduleConsentOutcome.DISCONNECTED
        val saveJson = """{
            "v":1,"verb":"save",
            "definition":{
                "action":"copy",
                "source":{"deviceId":"${phoneSelf.deviceId}","resourceId":"res-src"},
                "destination":{"deviceId":"${phoneSelf.deviceId}","resourceId":"res-dst"},
                "at":{"hour":3,"minute":0},
                "intervalMinutes":60
            }
        }"""
        val reply = manager.answer(
            ENTRY,
            sealRequest("req-disc", saveJson),
            { phoneSealing },
            MutableSharedFlow(),
        )
        assertNull(reply)
        assertEquals(0, gateway.operations.size)
        assertNull(ring.find(requesterSelf.deviceId, "req-disc"))
    }

    @Test
    fun `unsupported, not-found, pin-required, and read-only checks refuse before prompting`() = runBlocking {
        val keepBoth = """{
            "v":1,"verb":"save",
            "definition":{
                "action":"copy",
                "source":{"deviceId":"${phoneSelf.deviceId}","resourceId":"res-src"},
                "destination":{"deviceId":"${phoneSelf.deviceId}","resourceId":"res-dst"},
                "at":{"hour":2,"minute":0},"intervalMinutes":60,"conflict":"keep-both"
            }
        }"""
        val rUnsupported = openResult(
            "r1",
            requireNotNull(manager.answer(ENTRY, sealRequest("r1", keepBoth), { phoneSealing }, emptyFlow())),
        )
        assertEquals("unsupported", rUnsupported.get("reason").asString)
        assertEquals("definition.conflict", rUnsupported.get("member").asString)

        val unknownPlace = """{
            "v":1,"verb":"save",
            "definition":{
                "action":"copy",
                "source":{"deviceId":"${phoneSelf.deviceId}","resourceId":"res-missing"},
                "destination":{"deviceId":"${phoneSelf.deviceId}","resourceId":"res-dst"},
                "at":{"hour":2,"minute":0},"intervalMinutes":60
            }
        }"""
        val rNotFound = openResult(
            "r2",
            requireNotNull(manager.answer(ENTRY, sealRequest("r2", unknownPlace), { phoneSealing }, emptyFlow())),
        )
        assertEquals("not-found", rNotFound.get("reason").asString)
        assertEquals("definition.source", rNotFound.get("member").asString)

        val pinPlace = """{
            "v":1,"verb":"save",
            "definition":{
                "action":"copy",
                "source":{"deviceId":"${phoneSelf.deviceId}","resourceId":"res-pin"},
                "destination":{"deviceId":"${phoneSelf.deviceId}","resourceId":"res-dst"},
                "at":{"hour":2,"minute":0},"intervalMinutes":60
            }
        }"""
        val rPin = openResult(
            "r3",
            requireNotNull(manager.answer(ENTRY, sealRequest("r3", pinPlace), { phoneSealing }, emptyFlow())),
        )
        assertEquals("pin-required", rPin.get("reason").asString)
        assertEquals("definition.source", rPin.get("member").asString)

        val roDest = """{
            "v":1,"verb":"save",
            "definition":{
                "action":"copy",
                "source":{"deviceId":"${phoneSelf.deviceId}","resourceId":"res-src"},
                "destination":{"deviceId":"${phoneSelf.deviceId}","resourceId":"res-ro"},
                "at":{"hour":2,"minute":0},"intervalMinutes":60
            }
        }"""
        val rRo = openResult(
            "r4",
            requireNotNull(manager.answer(ENTRY, sealRequest("r4", roDest), { phoneSealing }, emptyFlow())),
        )
        assertEquals("invalid-payload", rRo.get("reason").asString)
        assertEquals("definition.destination", rRo.get("member").asString)
        assertTrue(prompter.asks.isEmpty())
    }

    @Test
    fun `run returns started false when already running and history reads records`() = runBlocking {
        gateway.policy = RemoteScheduleConsentPolicy.ALWAYS
        gateway.operations[10L] = ScheduledOperation(
            id = 10L,
            isEnabled = true,
            sourceResourceId = 1L,
            operationType = ScheduledOpType.COPY,
            targetResourceId = 2L,
            timeFilter = TimeFilter.ALL,
            startTimeHour = 1,
            startTimeMinute = 30,
            intervalHours = 1,
            intervalMinutes = 0,
        )
        gateway.journals[10L] = listOf(
            ScheduledRunRecord(1_000L, 2_000L, ScheduledRunOutcome.OK, filesProcessed = 5),
        )
        gateway.runningIds += 10L

        val runRes = openResult(
            "run1",
            requireNotNull(
                manager.answer(
                    ENTRY,
                    sealRequest("run1", """{"v":1,"verb":"run","operationId":"10"}"""),
                    { phoneSealing },
                    emptyFlow(),
                ),
            ),
        )
        assertEquals("ok", runRes.get("outcome").asString)
        assertFalse(runRes.get("started").asBoolean)

        val histRes = openResult(
            "h1",
            requireNotNull(
                manager.answer(
                    ENTRY,
                    sealRequest("h1", """{"v":1,"verb":"history","operationId":"10","limit":5}"""),
                    { phoneSealing },
                    emptyFlow(),
                ),
            ),
        )
        assertEquals(1, histRes.getAsJsonArray("runs").size())
        assertEquals(5, histRes.getAsJsonArray("runs")[0].asJsonObject.get("files").asInt)
    }

    @Test
    fun `list emits haltReason for stopped and resource-removed operations`() = runBlocking {
        gateway.policy = RemoteScheduleConsentPolicy.ALWAYS
        gateway.operations[20L] = ScheduledOperation(
            id = 20L,
            isEnabled = false,
            sourceResourceId = 1L,
            operationType = ScheduledOpType.COPY,
            targetResourceId = 2L,
            timeFilter = TimeFilter.ALL,
            startTimeHour = 2,
            startTimeMinute = 0,
            intervalHours = 1,
            intervalMinutes = 0,
            lastRunStatus = ScheduledRunStatus.format(ScheduledRunOutcome.ERROR, "source-missing"),
        )
        gateway.operations[21L] = ScheduledOperation(
            id = 21L,
            isEnabled = true,
            sourceResourceId = 999L,
            operationType = ScheduledOpType.DELETE,
            targetResourceId = null,
            timeFilter = TimeFilter.ALL,
            startTimeHour = 3,
            startTimeMinute = 0,
            intervalHours = 1,
            intervalMinutes = 0,
        )
        gateway.journals[20L] = listOf(
            ScheduledRunRecord(
                2_000L,
                2_500L,
                ScheduledRunOutcome.ERROR,
                0,
                reason = ScheduledRunReason.SOURCE_MISSING,
            ),
        )
        val listFrame = sealRequest("l-reason", """{"v":1,"verb":"list"}""")
        val listRes = openResult(
            "l-reason",
            requireNotNull(manager.answer(ENTRY, listFrame, { phoneSealing }, emptyFlow())),
        )
        val ops = listRes.getAsJsonArray("operations")
        val state20 = ops[0].asJsonObject.getAsJsonObject("state")
        assertEquals("stopped", state20.get("halt").asString)
        assertEquals("source-missing", state20.get("haltReason").asString)
        val state21 = ops[1].asJsonObject.getAsJsonObject("state")
        assertEquals("resource-removed", state21.get("halt").asString)
        assertEquals("resource-removed", state21.get("haltReason").asString)
    }

    @Test
    fun `history emits structured reason without leaking raw paths`() = runBlocking {
        gateway.policy = RemoteScheduleConsentPolicy.ALWAYS
        gateway.operations[20L] = ScheduledOperation(
            id = 20L,
            isEnabled = false,
            sourceResourceId = 1L,
            operationType = ScheduledOpType.COPY,
            targetResourceId = 2L,
            timeFilter = TimeFilter.ALL,
            startTimeHour = 2,
            startTimeMinute = 0,
            intervalHours = 1,
            intervalMinutes = 0,
        )
        gateway.journals[20L] = listOf(
            ScheduledRunRecord(
                startedAt = 2_000L,
                finishedAt = 2_500L,
                outcome = ScheduledRunOutcome.ERROR,
                filesProcessed = 0,
                message = "Missing /secret/path/photos",
                reason = ScheduledRunReason.SOURCE_MISSING,
            ),
            ScheduledRunRecord(
                startedAt = 1_500L,
                finishedAt = 1_900L,
                outcome = ScheduledRunOutcome.ERROR,
                filesProcessed = 0,
                message = "PIN refused",
                reason = ScheduledRunReason.PIN_REFUSED,
            ),
            ScheduledRunRecord(
                startedAt = 1_000L,
                finishedAt = 1_200L,
                outcome = ScheduledRunOutcome.OK,
                filesProcessed = 4,
                reason = ScheduledRunReason.SOURCE_MISSING,
            ),
        )
        val histFrame = sealRequest("h-reason", """{"v":1,"verb":"history","operationId":"20","limit":10}""")
        val histRes = openResult(
            "h-reason",
            requireNotNull(manager.answer(ENTRY, histFrame, { phoneSealing }, emptyFlow())),
        )
        val runs = histRes.getAsJsonArray("runs")
        assertEquals("source-missing", runs[0].asJsonObject.get("reason").asString)
        assertFalse(runs[0].toString().contains("/secret/path"))
        assertEquals("pin-required", runs[1].asJsonObject.get("reason").asString)
        assertFalse(runs[2].asJsonObject.has("reason"))
    }

    @Test
    fun `idempotency ring evicts oldest entry after 256 per requester`() {
        val localRing = RemoteScheduleRequestRing()
        for (i in 1..257) {
            val body = JsonObject().apply { addProperty("idx", i) }
            localRing.record("req-device", "id-$i", body)
        }
        assertNull(localRing.find("req-device", "id-1"))
        assertNotNull(localRing.find("req-device", "id-2"))
        assertNotNull(localRing.find("req-device", "id-257"))
    }

    private fun sealRequest(
        requestId: String,
        payload: String,
        sealedRequestId: String = requestId,
        clearFrom: String = requesterSelf.deviceId,
    ): DeviceExchangeEnvelope {
        val box = E2eSealedBox.seal(
            JsonParser.parseString(payload).asJsonObject,
            E2eSealedBox.scheduleContext(sealedRequestId),
            requesterSelf,
            listOf(E2eRecipient(phoneSelf.deviceId, phoneSelf.key.publicKey)),
            E2eRandom.secure,
        )
        return DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_SCHEDULE_REQUEST) {
            addProperty("fromDeviceId", clearFrom)
            addProperty(RemoteScheduleAnswerManager.KEY_REQUEST_ID, requestId)
            add(RemoteScheduleAnswerManager.KEY_BOX, box)
        }
    }

    private fun openResult(requestId: String, envelope: DeviceExchangeEnvelope): JsonObject {
        val opened = E2eSealedBox.open(
            envelope.members.get(RemoteScheduleAnswerManager.KEY_BOX),
            E2eSealedBox.scheduleResultContext(requestId),
            requesterSelf,
        ) { id, kem -> id == phoneSelf.deviceId && kem.contentEquals(phoneSelf.key.publicKey) }
        return (opened as E2eOpenResult.Opened).payload
    }

    private class FakePrompter : RemoteScheduleConsentPrompter {
        val asks = ArrayList<RemoteScheduleConsentDetails>()
        var nextOutcome = RemoteScheduleConsentOutcome.ACCEPTED

        override suspend fun ask(
            details: RemoteScheduleConsentDetails,
            disconnectSignal: Flow<Unit>,
        ): RemoteScheduleConsentOutcome {
            asks += details
            return nextOutcome
        }
    }

    private inner class FakeGateway : ScheduleResponderGateway {
        var policy = RemoteScheduleConsentPolicy.ASK
        var nextId = 1L
        val operations = LinkedHashMap<Long, ScheduledOperation>()
        val journals = HashMap<Long, List<ScheduledRunRecord>>()
        val runningIds = HashSet<Long>()
        val resources = listOf(
            MediaResource(id = 1L, name = "Photos", path = "/photos", type = ResourceType.LOCAL),
            MediaResource(id = 2L, name = "Archive", path = "/archive", type = ResourceType.LOCAL),
            MediaResource(id = 3L, name = "Locked", path = "/locked", type = ResourceType.LOCAL, pinRequired = true),
            MediaResource(id = 4L, name = "ReadOnly", path = "/ro", type = ResourceType.LOCAL, isReadOnly = true),
        )

        override suspend fun consentPolicy() = policy

        override suspend fun resolvePlaces(
            entry: DeviceExchangeAccountEntry,
            directory: DeviceExchangeDirectory,
        ): List<ResolvedSchedulePlace> = listOf(
            ResolvedSchedulePlace(
                RemoteSchedulePlace(phoneSelf.deviceId, "res-src", "Photos", false),
                resources[0],
                pinRequired = false,
            ),
            ResolvedSchedulePlace(
                RemoteSchedulePlace(phoneSelf.deviceId, "res-dst", "Archive", false),
                resources[1],
                pinRequired = false,
            ),
            ResolvedSchedulePlace(
                RemoteSchedulePlace(phoneSelf.deviceId, "res-pin", "Locked", false),
                resources[2],
                pinRequired = true,
            ),
            ResolvedSchedulePlace(
                RemoteSchedulePlace(phoneSelf.deviceId, "res-ro", "ReadOnly", true),
                resources[3],
                pinRequired = false,
            ),
        )

        override suspend fun allResources() = resources
        override suspend fun allOperations() = operations.values.toList()
        override suspend fun operationById(id: Long) = operations[id]
        override suspend fun upsertOperation(operation: ScheduledOperation): Long {
            val id = if (operation.id > 0L) operation.id else nextId++
            operations[id] = operation.copy(id = id)
            return id
        }
        override suspend fun updateOperation(operation: ScheduledOperation) {
            operations[operation.id] = operation
        }
        override suspend fun deleteOperation(id: Long) {
            operations.remove(id)
        }
        override suspend fun readJournal(id: Long) = journals[id].orEmpty()
        override suspend fun clearJournal(id: Long) {
            journals.remove(id)
        }
        override suspend fun isOperationRunning(id: Long) = id in runningIds
        override suspend fun scheduleUnlessPaused(operation: ScheduledOperation) = Unit
        override fun cancelOperation(id: Long) = Unit
        override fun runNow(id: Long) {
            runningIds += id
        }
        override fun formatPrompt(spec: ScheduleConsentPromptSpec): String = spec.toString()
    }

    private companion object {
        val ENTRY = DeviceExchangeAccountEntry(
            host = "127.0.0.1",
            port = 44022,
            login = "owner",
            deviceId = "phone-dev-id",
            pinnedCertificate = null,
            outgoing = true,
            features = listOf("directory", "tunnel", "schedule", "sealed"),
            accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
        )
    }
}
