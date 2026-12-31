package com.sza.fastmediasorter.domain.exchange

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.ExchangeSealing
import com.sza.fastmediasorter.data.security.e2e.E2eOpenResult
import com.sza.fastmediasorter.data.security.e2e.E2eRandom
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.data.security.e2e.E2eVectorsGenerator
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleCodec
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleDiagnosisMapper
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleOutcome
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Requester half against `DEVICE-EXCHANGE` 1.15 items `FQ`, `FR`, `FU`. */
class RemoteScheduleSendManagerTest {

    private val requesterSelf = E2eVectorsGenerator.self("phone")
    private val targetSelf = E2eVectorsGenerator.self("tablet")
    private val targetKem = targetSelf.key.kem
    private val requesterSealing = ExchangeSealing(
        self = requesterSelf,
        recipients = listOf(E2eRecipient(targetSelf.deviceId, targetSelf.key.publicKey)),
        states = emptyMap(),
        trusted = mapOf(targetSelf.deviceId to targetKem),
    )
    private val targetSealing = ExchangeSealing(
        self = targetSelf,
        recipients = listOf(E2eRecipient(requesterSelf.deviceId, requesterSelf.key.publicKey)),
        states = emptyMap(),
        trusted = mapOf(requesterSelf.deviceId to requesterSelf.key.kem),
    )

    private val wire = FakeScheduleWire()
    private val targetDevice = SftpRendezvousDevice(
        deviceId = targetSelf.deviceId,
        deviceName = "SZAMEDIA",
        product = "fms-win-share-manager",
        productVersion = "26.12",
        platform = "windows",
        roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER),
        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
        updatedAtMs = 1_000L,
        writtenAtMs = 1_000L,
        ttlSeconds = 60L,
        capabilities = listOf(SftpRendezvousDevice.CAPABILITY_E2E_V1, SftpRendezvousDevice.CAPABILITY_SCHEDULE_V1),
        e2eKem = targetKem,
    )
    private var seq = 0
    private val sender = RemoteScheduleSendManager(
        wire = wire,
        sealingOf = { requesterSealing },
        random = E2eRandom.secure,
        idGenerator = { "sched-${++seq}" },
    )

    @Test
    fun `places round-trip opens sealed answer with schedule-result context`() = runBlocking {
        wire.reply = { req ->
            sealAnswer(
                req = req,
                clearBody = """{"v":1,"outcome":"ok","places":[
                    {"deviceId":"${targetSelf.deviceId}","resourceId":"r1","name":"Photos","readOnly":false}
                ],"truncated":false}""",
            )
        }
        val outcome = sender.fetchPlaces(ENTRY, targetDevice) as RemoteScheduleOutcome.Ok
        assertEquals("Photos", outcome.value.places.single().name)
    }

    @Test
    fun `concurrent in-flight requests correlate independently`() = runBlocking {
        wire.reply = { req ->
            val reqId = requireNotNull(req.string(RemoteScheduleSendManager.KEY_REQUEST_ID))
            val opened = E2eSealedBox.open(
                req.members.get(RemoteScheduleSendManager.KEY_BOX),
                E2eSealedBox.scheduleContext(reqId),
                targetSelf,
                targetSealing::trusts,
            ) as E2eOpenResult.Opened
            val verb = opened.payload.get("verb").asString
            val body = if (verb == "places") {
                """{"v":1,"outcome":"ok","places":[],"truncated":false}"""
            } else {
                """{"v":1,"outcome":"ok","operations":[],"truncated":false}"""
            }
            sealAnswer(req, body)
        }

        val placesJob = async { sender.fetchPlaces(ENTRY, targetDevice) }
        val listJob = async { sender.fetchList(ENTRY, targetDevice) }
        assertTrue(placesJob.await() is RemoteScheduleOutcome.Ok)
        assertTrue(listJob.await() is RemoteScheduleOutcome.Ok)
    }

    @Test
    fun `clear guest not-permitted maps differently from sealed device not-permitted`() = runBlocking {
        wire.reply = { req -> clearRefusal(req, "not-permitted") }
        val clearOutcome = sender.fetchList(ENTRY, targetDevice)
        assertEquals(ExchangeMessage.NOT_PERMITTED, RemoteScheduleDiagnosisMapper.toDiagnosis(clearOutcome)?.message)

        wire.reply = { req -> sealAnswer(req, """{"v":1,"outcome":"refused","reason":"not-permitted"}""") }
        val sealedOutcome = sender.fetchList(ENTRY, targetDevice)
        assertEquals(
            ExchangeMessage.SCHEDULE_NOT_PERMITTED,
            RemoteScheduleDiagnosisMapper.toDiagnosis(sealedOutcome)?.message,
        )
    }

    @Test
    fun `wrong requestId is ignored and times out`() = runBlocking {
        wire.reply = { req -> clearRefusal(req, "unavailable", requestId = "wrong-id") }
        val outcome = sender.exchange(
            RemoteScheduleOutbound(
                ENTRY,
                targetSelf.deviceId,
                targetKem,
                "req-1",
                RemoteScheduleCodec.encodeListRequest(),
                SHORT_WAIT_MS,
            ),
            RemoteScheduleCodec::decodeListResponse,
        )
        assertEquals(RemoteScheduleOutcome.TimedOut, outcome)
    }

    @Test
    fun `answer sealed with wrong context fails as SealedFailed`() = runBlocking {
        wire.reply = { req ->
            val reqId = requireNotNull(req.string(RemoteScheduleSendManager.KEY_REQUEST_ID))
            val wrongBox = E2eSealedBox.seal(
                JsonParser.parseString("""{"v":1,"outcome":"ok","operations":[],"truncated":false}""").asJsonObject,
                E2eSealedBox.scheduleResultContext("other-id"),
                targetSelf,
                listOf(E2eRecipient(requesterSelf.deviceId, requesterSelf.key.publicKey)),
            )
            DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_SCHEDULE_RESULT) {
                addProperty(RemoteScheduleSendManager.KEY_REQUEST_ID, reqId)
                addProperty(RemoteScheduleSendManager.KEY_FROM_DEVICE_ID, targetSelf.deviceId)
                add(RemoteScheduleSendManager.KEY_BOX, wrongBox)
            }
        }
        assertEquals(RemoteScheduleOutcome.SealedFailed, sender.fetchList(ENTRY, targetDevice))
    }

    @Test
    fun `untrusted or missing key refuses locally without sending`() = runBlocking {
        val noKeyTarget = targetDevice.copy(e2eKem = null)
        assertEquals(RemoteScheduleOutcome.E2eMissing, sender.fetchList(ENTRY, noKeyTarget))
        assertEquals(0, wire.sent)

        val changedKeyTarget = targetDevice.copy(e2eKem = requesterSelf.key.kem)
        assertEquals(RemoteScheduleOutcome.KeyChanged, sender.fetchList(ENTRY, changedKeyTarget))
        assertEquals(0, wire.sent)
    }

    @Test
    fun `oversized clear payload is refused before sealing`() = runBlocking {
        val hugePayload = JsonObject().apply {
            addProperty("v", 1)
            addProperty("verb", "list")
            addProperty("pad", "a".repeat(RemoteScheduleCodec.MAX_CLEAR_PAYLOAD_BYTES))
        }
        val outcome = sender.exchange(
            RemoteScheduleOutbound(ENTRY, targetSelf.deviceId, targetKem, "req-huge", hugePayload, SHORT_WAIT_MS),
            RemoteScheduleCodec::decodeListResponse,
        )
        assertEquals(RemoteScheduleOutcome.PayloadTooLarge, outcome)
        assertEquals(0, wire.sent)
    }

    private fun sealAnswer(req: DeviceExchangeEnvelope, clearBody: String): DeviceExchangeEnvelope {
        val reqId = requireNotNull(req.string(RemoteScheduleSendManager.KEY_REQUEST_ID))
        val payload = JsonParser.parseString(clearBody).asJsonObject
        val box = E2eSealedBox.seal(
            payload,
            E2eSealedBox.scheduleResultContext(reqId),
            targetSelf,
            listOf(E2eRecipient(requesterSelf.deviceId, requesterSelf.key.publicKey)),
        )
        return DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_SCHEDULE_RESULT) {
            addProperty(RemoteScheduleSendManager.KEY_REQUEST_ID, reqId)
            addProperty(RemoteScheduleSendManager.KEY_FROM_DEVICE_ID, targetSelf.deviceId)
            add(RemoteScheduleSendManager.KEY_BOX, box)
        }
    }

    private fun clearRefusal(
        req: DeviceExchangeEnvelope,
        reason: String,
        requestId: String? = null,
    ): DeviceExchangeEnvelope = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_SCHEDULE_RESULT) {
        addProperty(
            RemoteScheduleSendManager.KEY_REQUEST_ID,
            requestId ?: req.string(RemoteScheduleSendManager.KEY_REQUEST_ID),
        )
        addProperty(RemoteScheduleSendManager.KEY_FROM_DEVICE_ID, targetSelf.deviceId)
        addProperty(DeviceExchangeEnvelope.KEY_REASON, reason)
    }

    private class FakeScheduleWire : RemoteScheduleWire {
        private val results = MutableSharedFlow<DeviceExchangeEnvelope>(extraBufferCapacity = 8)
        override val incoming: List<Flow<DeviceExchangeEnvelope>> = listOf(results)
        override val keepOpen: Flow<*> = flow<Unit> { awaitCancellation() }
        var reply: (DeviceExchangeEnvelope) -> DeviceExchangeEnvelope? = { null }
        var sent = 0

        override suspend fun send(identity: String, envelope: DeviceExchangeEnvelope): Boolean {
            sent++
            reply(envelope)?.let(results::tryEmit)
            return true
        }
    }

    private companion object {
        const val SHORT_WAIT_MS = 200L
        val ENTRY = DeviceExchangeAccountEntry(
            host = "exchange.test",
            port = 4000,
            login = "owner",
            deviceId = "dev-phone",
            pinnedCertificate = null,
            features = listOf(DeviceExchangeAccountEntry.FEATURE_SCHEDULE, DeviceExchangeAccountEntry.FEATURE_SEALED),
            accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
        )
    }
}
