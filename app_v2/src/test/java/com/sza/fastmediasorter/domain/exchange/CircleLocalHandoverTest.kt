package com.sza.fastmediasorter.domain.exchange

import com.google.gson.JsonParser
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleJoinBox
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.e2e.E2eRandom
import com.sza.core.exchange.e2e.E2eRecipient
import com.sza.core.exchange.e2e.E2eSelf
import com.sza.fastmediasorter.data.remote.exchange.CircleMembershipManager
import com.sza.fastmediasorter.data.remote.exchange.CircleQueuedBox
import com.sza.fastmediasorter.data.remote.exchange.CircleWireTransport
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeFrameCodec
import com.sza.fastmediasorter.data.remote.exchange.toCoreDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverContract
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverResponse
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverValidation
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CircleLocalHandoverTest {

    private val inviterId = E2eBytes.b64url(ByteArray(16) { (it + 1).toByte() })
    private val joinerId = E2eBytes.b64url(ByteArray(16) { (it + 41).toByte() })
    private val baseFeatures = listOf(
        DeviceExchangeAccountEntry.FEATURE_SEALED,
        DeviceExchangeAccountEntry.FEATURE_CIRCLE,
    )

    private fun entry(
        deviceId: String,
        host: String = "exchange.example.test",
        login: String = "owner",
    ) = DeviceExchangeAccountEntry(
        host = host,
        port = 8443,
        login = login,
        deviceId = deviceId,
        pinnedCertificate = null,
        publicEndpoint = "$host:8443",
        features = baseFeatures,
        accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
    )

    @Test
    fun requestValidationChecksCapabilitiesKeyVersionAndForbiddenSecrets() {
        val key = E2eDeviceKey.generate()
        val valid = CircleLocalHandoverContract.validateRequest(
            formatVersion = CircleLocalHandoverContract.FORMAT_VERSION,
            joinerDeviceId = joinerId,
            joinerE2eKey = key.kem,
            joinerDisplayName = "StreamsPlayer",
            joinerCapabilities = listOf(
                SftpRendezvousDevice.CAPABILITY_E2E_V1,
                SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
            ),
            serverScope = "server/exchange.example.test:8443/owner",
        )
        assertTrue(valid is CircleLocalHandoverValidation.ValidRequest)

        val badVersion = CircleLocalHandoverContract.validateRequest(
            formatVersion = 99,
            joinerDeviceId = joinerId,
            joinerE2eKey = key.kem,
            joinerDisplayName = "StreamsPlayer",
            joinerCapabilities = listOf("e2e-v1", "circle-v1"),
            serverScope = null,
        )
        assertEquals(CircleLocalHandoverValidation.Invalid("unsupported-version"), badVersion)

        val missingCircle = CircleLocalHandoverContract.validateRequest(
            formatVersion = 1,
            joinerDeviceId = joinerId,
            joinerE2eKey = key.kem,
            joinerDisplayName = "StreamsPlayer",
            joinerCapabilities = listOf("e2e-v1"),
            serverScope = null,
        )
        assertEquals(CircleLocalHandoverValidation.Invalid("missing-capabilities"), missingCircle)

        val badKey = CircleLocalHandoverContract.validateRequest(
            formatVersion = 1,
            joinerDeviceId = joinerId,
            joinerE2eKey = "not-a-kem",
            joinerDisplayName = "StreamsPlayer",
            joinerCapabilities = listOf("e2e-v1", "circle-v1"),
            serverScope = null,
        )
        assertEquals(CircleLocalHandoverValidation.Invalid("bad-e2e-key"), badKey)

        val leakedSecret = CircleLocalHandoverContract.validateRequest(
            formatVersion = 1,
            joinerDeviceId = joinerId,
            joinerE2eKey = key.kem,
            joinerDisplayName = "StreamsPlayer",
            joinerCapabilities = listOf("e2e-v1", "circle-v1"),
            serverScope = null,
            extraKeys = listOf("circleSecret"),
        )
        assertEquals(CircleLocalHandoverValidation.Invalid("forbidden-secret-key"), leakedSecret)
    }

    @Test
    fun responseValidationRejectsOversizedBoxBadLinkIdAndForbiddenKeys() {
        val key = E2eDeviceKey.generate()
        val linkId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { (it + 7).toByte() })
        val valid = CircleLocalHandoverContract.validateResponse(
            formatVersion = 1,
            linkId = linkId,
            inviterDeviceId = inviterId,
            inviterE2eKey = key.kem,
            joinBoxJson = """{"v":1}""",
        )
        assertTrue(valid is CircleLocalHandoverValidation.ValidResponse)
        val response = (valid as CircleLocalHandoverValidation.ValidResponse).response
        assertFalse(response.toString().contains(linkId))
        assertFalse(response.toString().contains("joinBoxJson"))

        val oversized = "{" + "\"a\":\"" + "x".repeat(DeviceExchangeFrameCodec.MAX_CIRCLE_BOX_BYTES) + "\"}"
        val tooLarge = CircleLocalHandoverContract.validateResponse(
            formatVersion = 1,
            linkId = linkId,
            inviterDeviceId = inviterId,
            inviterE2eKey = key.kem,
            joinBoxJson = oversized,
        )
        assertEquals(CircleLocalHandoverValidation.Invalid("bad-box-size"), tooLarge)

        val badLink = CircleLocalHandoverContract.validateResponse(
            formatVersion = 1,
            linkId = "short",
            inviterDeviceId = inviterId,
            inviterE2eKey = key.kem,
            joinBoxJson = """{"v":1}""",
        )
        assertEquals(CircleLocalHandoverValidation.Invalid("bad-link-id"), badLink)

        val leakedKey = CircleLocalHandoverContract.validateResponse(
            formatVersion = 1,
            linkId = linkId,
            inviterDeviceId = inviterId,
            inviterE2eKey = key.kem,
            joinBoxJson = """{"v":1}""",
            extraKeys = listOf("com.sza.circle.handover.PRIVATE_KEY"),
        )
        assertEquals(CircleLocalHandoverValidation.Invalid("forbidden-secret-key"), leakedKey)
    }

    @Test
    fun sealAndOpenPinCallerKeyAndOmitProofForMethodLocal() = runTest {
        val env = TestEnv()
        env.bootstrapInviter()

        val request = env.joinerUseCase.buildRequest(env.joinerEntry, "StreamsPlayer")!!
        val sealResult = env.inviterUseCase.sealForCaller(env.inviterEntry, request, "StreamsPlayer")
        assertTrue(sealResult is CircleLocalSealResult.Sealed)
        val response = (sealResult as CircleLocalSealResult.Sealed).response

        // Inviter pinned caller's e2eKey upon confirmed handover.
        assertEquals(env.joinerKey.kem, env.inviterStore.state(inviterId).trusted[joinerId])

        // Box payload uses method="local" and strictly omits proof (DEVICE-EXCHANGE 1.43 items IU/IX).
        val boxJson = JsonParser.parseString(response.joinBoxJson).asJsonObject
        val opened = CircleJoinBox.open(
            box = boxJson,
            contextRef = response.linkId,
            method = CircleJoinBox.METHOD_LOCAL,
            self = E2eSelf(joinerId, env.joinerKey.toCoreDeviceKey()),
            trustsSender = { id, key ->
                id == inviterId && CircleCrypto.equal(key, CircleCrypto.decodeKem(env.inviterKey.kem)!!)
            },
            verifyProof = { _, proof -> proof == null },
        )
        assertNotNull(opened)

        // Joiner completes handover, stores circle secret, and publishes circle record.
        val joinResult = env.joinerUseCase.completeHandover(env.joinerEntry, response, "FastMediaSorter")
        assertTrue(joinResult is CircleLocalJoinResult.Joined)
        val inviterState = env.inviterStore.state(inviterId)
        val joinerState = env.joinerStore.state(joinerId)
        assertEquals(CircleMode.PERSONAL, joinerState.mode)
        assertEquals(inviterState.identity!!.circleId, joinerState.identity!!.circleId)
        assertEquals(inviterState.identity!!.epoch, joinerState.identity!!.epoch)
        assertTrue(CircleCrypto.equal(inviterState.identity!!.secret, joinerState.identity!!.secret))
        assertEquals(env.inviterKey.kem, joinerState.trusted[inviterId])
        assertEquals(1, env.joinerTransport.recordsPut.size)
        assertNotNull(env.joinerTransport.recordsPut.single())
    }

    @Test
    fun scopeMismatchAndWrongInviterKeyOrUnexpectedProofAreRejected() = runTest {
        val env = TestEnv()
        env.bootstrapInviter()

        val wrongScopeEntry = entry(joinerId, host = "other.example.test")
        val wrongScopeRequest = env.joinerUseCase.buildRequest(wrongScopeEntry, "StreamsPlayer")!!
        val scopeRefused = env.inviterUseCase.sealForCaller(env.inviterEntry, wrongScopeRequest, "StreamsPlayer")
        assertEquals(CircleLocalSealResult.Refused("scope-mismatch"), scopeRefused)

        val validRequest = env.joinerUseCase.buildRequest(env.joinerEntry, "StreamsPlayer")!!
        val response = (
            env.inviterUseCase.sealForCaller(env.inviterEntry, validRequest, "StreamsPlayer")
                as CircleLocalSealResult.Sealed
            ).response

        // Tampered inviter key fails authentication pin.
        val rogueKey = E2eDeviceKey.generate()
        val wrongKeyResult = env.joinerUseCase.completeHandover(
            env.joinerEntry,
            response.copy(inviterE2eKey = rogueKey.kem),
            "FastMediaSorter",
        )
        assertEquals(CircleLocalJoinResult.Failed("verification-failed"), wrongKeyResult)
        assertEquals(CircleMode.STRICT, env.joinerStore.state(joinerId).mode)

        // Box carrying unexpected proof is rejected for method="local".
        val linkId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 9 })
        val boxWithProof = CircleJoinBox.seal(
            identity = env.inviterStore.state(inviterId).identity!!,
            contextRef = linkId,
            method = CircleJoinBox.METHOD_LOCAL,
            proof = ByteArray(CircleCrypto.SECRET_LENGTH) { 3 },
            self = E2eSelf(inviterId, env.inviterKey.toCoreDeviceKey()),
            joiner = E2eRecipient(joinerId, CircleCrypto.decodeKem(env.joinerKey.kem)!!),
            nowMs = 1_750_000_000_000L,
        )
        val proofResult = env.joinerUseCase.completeHandover(
            env.joinerEntry,
            CircleLocalHandoverResponse(
                linkId = linkId,
                inviterDeviceId = inviterId,
                inviterE2eKey = env.inviterKey.kem,
                joinBoxJson = boxWithProof.toString(),
            ),
            "FastMediaSorter",
        )
        assertEquals(CircleLocalJoinResult.Failed("verification-failed"), proofResult)
        assertEquals(CircleMode.STRICT, env.joinerStore.state(joinerId).mode)
    }

    @Test
    fun undoSelfJoinRotatesSecretBeforeRevokeAndInviterAdoptsEviction() = runTest {
        val env = TestEnv()
        env.bootstrapInviter()
        val request = env.joinerUseCase.buildRequest(env.joinerEntry, "StreamsPlayer")!!
        val response = (
            env.inviterUseCase.sealForCaller(env.inviterEntry, request, "StreamsPlayer")
                as CircleLocalSealResult.Sealed
            ).response
        assertTrue(
            env.joinerUseCase.completeHandover(env.joinerEntry, response, "FastMediaSorter")
            is CircleLocalJoinResult.Joined,
        )

        val undo = env.joinerUseCase.undoSameDeviceJoin(env.joinerEntry, joinerId, emptyList())
        assertEquals(2L, undo.rotatedToEpoch)
        assertTrue(undo.revoked)
        assertTrue(undo.clearedLocalState)
        assertNull(env.joinerStore.existing(joinerId))

        // Order check: rotation box put happens BEFORE self-revoke so server does not close stream early.
        assertEquals(
            listOf("putCircleBox", "putCircleRecord(null)", "revokeDevice"),
            env.joinerTransport.ops.takeLast(3),
        )

        // Inviter picks up the E+1 rotation box, adopts epoch 2, and evicts the undone joiner.
        val putEnvelope = env.joinerTransport.boxesPut.single()
        val queued = CircleQueuedBox(
            boxId = putEnvelope.string(DeviceExchangeEnvelope.KEY_BOX_ID)!!,
            kind = CircleMembershipManager.KIND_SECRET,
            contextRef = "2",
            epoch = 2L,
            storedAt = null,
            sourceDeviceId = joinerId,
            box = putEnvelope.obj(DeviceExchangeEnvelope.KEY_BOX)!!,
        )
        val outcome = env.inviterMembership.processSecretBoxes(
            entry = env.inviterEntry,
            boxes = listOf(queued),
            nowMs = 1_750_000_001_000L,
        )
        assertEquals(1, outcome.adoptedCount)
        assertEquals(2L, outcome.state.identity!!.epoch)
        assertTrue(joinerId in outcome.state.removedDeviceIds)
        assertNull(outcome.state.trusted[joinerId])
    }

    private inner class TestEnv {
        val inviterEntry = entry(inviterId)
        val joinerEntry = entry(joinerId)
        val inviterKey = E2eDeviceKey.generate()
        val joinerKey = E2eDeviceKey.generate()
        val inviterStore = InMemoryCircleStore()
        val joinerStore = InMemoryCircleStore()
        val inviterKeys = MapKeyStore(mapOf(inviterId to inviterKey))
        val joinerKeys = MapKeyStore(mapOf(joinerId to joinerKey))
        val inviterTransport = RecordingHandoverTransport()
        val joinerTransport = RecordingHandoverTransport()
        val inviterMembership = CircleMembershipManager(inviterStore, inviterKeys, NoOpWireTransport)
        val joinerMembership = CircleMembershipManager(joinerStore, joinerKeys, NoOpWireTransport)
        private val nowMs = 1_750_000_000_000L

        val inviterUseCase = CircleLocalHandoverUseCase(
            circleStore = inviterStore,
            e2eKeyStore = inviterKeys,
            circleMembership = inviterMembership,
            transport = inviterTransport,
            notifier = null,
            accountsProvider = { listOf(inviterEntry) },
            nowMs = { nowMs },
            random = E2eRandom.secure,
        )

        val joinerUseCase = CircleLocalHandoverUseCase(
            circleStore = joinerStore,
            e2eKeyStore = joinerKeys,
            circleMembership = joinerMembership,
            transport = joinerTransport,
            notifier = null,
            accountsProvider = { listOf(joinerEntry) },
            nowMs = { nowMs },
            random = E2eRandom.secure,
        )

        suspend fun bootstrapInviter() {
            inviterStore.save(inviterId, CircleMembershipState.bootstrap(E2eRandom.secure))
        }
    }

    private object NoOpWireTransport : CircleWireTransport {
        override suspend fun send(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) = Unit
    }

    private class InMemoryCircleStore : DeviceExchangeCircleStore {
        private val map = LinkedHashMap<String, CircleMembershipState>()
        override suspend fun existing(deviceId: String): CircleMembershipState? = map[deviceId]
        override suspend fun save(deviceId: String, state: CircleMembershipState): Boolean {
            map[deviceId] = state
            return true
        }
        override suspend fun forget(deviceId: String) {
            map.remove(deviceId)
        }
    }

    private class MapKeyStore(private val keys: Map<String, E2eDeviceKey>) : DeviceExchangeE2eKeyStore {
        override suspend fun keyFor(deviceId: String): E2eDeviceKey? = keys[deviceId]
        override suspend fun existing(deviceId: String): E2eDeviceKey? = keys[deviceId]
        override suspend fun forget(deviceId: String) = Unit
    }

    private class RecordingHandoverTransport : CircleLocalHandoverTransport {
        val ops = mutableListOf<String>()
        val recordsPut = mutableListOf<DeviceExchangeCircleRecord?>()
        val boxesPut = mutableListOf<DeviceExchangeEnvelope>()
        val revokedIds = mutableListOf<String>()

        override suspend fun putCircleRecord(entry: DeviceExchangeAccountEntry, record: DeviceExchangeCircleRecord?) {
            ops += if (record == null) "putCircleRecord(null)" else "putCircleRecord"
            recordsPut += record
        }

        override suspend fun putCircleBox(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) {
            ops += "putCircleBox"
            boxesPut += envelope
        }

        override suspend fun revokeDevice(entry: DeviceExchangeAccountEntry, deviceId: String) {
            ops += "revokeDevice"
            revokedIds += deviceId
        }
    }
}
