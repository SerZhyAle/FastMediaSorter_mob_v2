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
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeFrameCodec
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeRefusedException
import com.sza.fastmediasorter.data.remote.exchange.toCoreDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverContract
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverResponse
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverValidation
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollResult
import com.sza.fastmediasorter.domain.model.DeviceExchangePairingCode
import com.sza.fastmediasorter.domain.model.DeviceExchangeWelcome
import com.sza.fastmediasorter.domain.model.ExchangeEndpoint
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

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

    @Test
    fun v2RequestValidationEnforcesNeedsEnrollScopeAndNoPairingCode() {
        val key = E2eDeviceKey.generate()
        val validV2Req = CircleLocalHandoverContract.validateRequest(
            formatVersion = CircleLocalHandoverContract.FORMAT_VERSION_V2,
            joinerDeviceId = joinerId,
            joinerE2eKey = key.kem,
            joinerDisplayName = "StreamsPlayer",
            joinerCapabilities = listOf("e2e-v1", "circle-v1"),
            serverScope = null,
            needsEnroll = true,
        )
        assertTrue(validV2Req is CircleLocalHandoverValidation.ValidRequest)
        val reqNoFlag = CircleLocalHandoverContract.validateRequest(
            formatVersion = CircleLocalHandoverContract.FORMAT_VERSION_V2,
            joinerDeviceId = joinerId,
            joinerE2eKey = key.kem,
            joinerDisplayName = "StreamsPlayer",
            joinerCapabilities = listOf("e2e-v1", "circle-v1"),
            serverScope = null,
            needsEnroll = false,
        )
        assertEquals(CircleLocalHandoverValidation.Invalid("missing-needs-enroll"), reqNoFlag)
        val reqWithScope = CircleLocalHandoverContract.validateRequest(
            formatVersion = CircleLocalHandoverContract.FORMAT_VERSION_V2,
            joinerDeviceId = joinerId,
            joinerE2eKey = key.kem,
            joinerDisplayName = "StreamsPlayer",
            joinerCapabilities = listOf("e2e-v1", "circle-v1"),
            serverScope = "server/exchange.example.test:8443/owner",
            needsEnroll = true,
        )
        assertEquals(CircleLocalHandoverValidation.Invalid("unexpected-server-scope"), reqWithScope)
        val v1WithFlag = CircleLocalHandoverContract.validateRequest(
            formatVersion = CircleLocalHandoverContract.FORMAT_VERSION_V1,
            joinerDeviceId = joinerId,
            joinerE2eKey = key.kem,
            joinerDisplayName = "StreamsPlayer",
            joinerCapabilities = listOf("e2e-v1", "circle-v1"),
            serverScope = null,
            needsEnroll = true,
        )
        assertEquals(CircleLocalHandoverValidation.Invalid("unexpected-needs-enroll"), v1WithFlag)
        val v2ReqWithPairing = CircleLocalHandoverContract.validateRequest(
            formatVersion = CircleLocalHandoverContract.FORMAT_VERSION_V2,
            joinerDeviceId = joinerId,
            joinerE2eKey = key.kem,
            joinerDisplayName = "StreamsPlayer",
            joinerCapabilities = listOf("e2e-v1", "circle-v1"),
            serverScope = null,
            extraKeys = listOf(CircleLocalHandoverContract.EXTRA_PAIRING_CODE),
            needsEnroll = true,
        )
        assertEquals(CircleLocalHandoverValidation.Invalid("forbidden-secret-key"), v2ReqWithPairing)
    }

    @Test
    fun v2ResponseValidationEnforcesPairingCodeRulesAndRedaction() {
        val key = E2eDeviceKey.generate()
        val linkId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { (it + 3).toByte() })
        val validCode = "7KQ2M9XA"
        val validV2Resp = CircleLocalHandoverContract.validateResponse(
            formatVersion = CircleLocalHandoverContract.FORMAT_VERSION_V2,
            linkId = linkId,
            inviterDeviceId = inviterId,
            inviterE2eKey = key.kem,
            joinBoxJson = """{"v":1}""",
            extraKeys = listOf(CircleLocalHandoverContract.EXTRA_PAIRING_CODE),
            endpoint = "exchange.example.test:8443",
            certificateFingerprint = "",
            login = "Owner",
            pairingCode = validCode,
        )
        assertTrue(validV2Resp is CircleLocalHandoverValidation.ValidResponse)
        val resp = (validV2Resp as CircleLocalHandoverValidation.ValidResponse).response
        assertNull(resp.certificateFingerprint)
        assertEquals("owner", resp.login)
        assertEquals(validCode, resp.pairingCode)
        val logged = resp.toString()
        assertFalse(logged.contains(validCode))
        assertFalse(logged.contains("owner"))
        assertFalse(logged.contains("exchange.example.test"))
        assertFalse(logged.contains(linkId))

        val v1WithPairing = CircleLocalHandoverContract.validateResponse(
            formatVersion = CircleLocalHandoverContract.FORMAT_VERSION_V1,
            linkId = linkId,
            inviterDeviceId = inviterId,
            inviterE2eKey = key.kem,
            joinBoxJson = """{"v":1}""",
            extraKeys = listOf(CircleLocalHandoverContract.EXTRA_PAIRING_CODE),
            pairingCode = validCode,
        )
        assertEquals(CircleLocalHandoverValidation.Invalid("forbidden-secret-key"), v1WithPairing)
        val unnamespacedPairing = CircleLocalHandoverContract.validateResponse(
            formatVersion = CircleLocalHandoverContract.FORMAT_VERSION_V2,
            linkId = linkId,
            inviterDeviceId = inviterId,
            inviterE2eKey = key.kem,
            joinBoxJson = """{"v":1}""",
            extraKeys = listOf("pairingCode"),
            endpoint = "exchange.example.test:8443",
            login = "owner",
            pairingCode = validCode,
        )
        assertEquals(CircleLocalHandoverValidation.Invalid("forbidden-secret-key"), unnamespacedPairing)
        val v2BadSecret = CircleLocalHandoverContract.validateResponse(
            formatVersion = CircleLocalHandoverContract.FORMAT_VERSION_V2,
            linkId = linkId,
            inviterDeviceId = inviterId,
            inviterE2eKey = key.kem,
            joinBoxJson = """{"v":1}""",
            extraKeys = listOf(CircleLocalHandoverContract.EXTRA_PAIRING_CODE, "linkSecret"),
            endpoint = "exchange.example.test:8443",
            login = "owner",
            pairingCode = validCode,
        )
        assertEquals(CircleLocalHandoverValidation.Invalid("forbidden-secret-key"), v2BadSecret)
        val v2BadCode = CircleLocalHandoverContract.validateResponse(
            formatVersion = CircleLocalHandoverContract.FORMAT_VERSION_V2,
            linkId = linkId,
            inviterDeviceId = inviterId,
            inviterE2eKey = key.kem,
            joinBoxJson = """{"v":1}""",
            endpoint = "exchange.example.test:8443",
            login = "owner",
            pairingCode = "BAD-CODE",
        )
        assertEquals(CircleLocalHandoverValidation.Invalid("bad-pairing-code"), v2BadCode)
    }

    @Test
    fun inviterV2ChecksItemJxRequestsPairingCodeAndHandlesPairingFailure() = runTest {
        val env = TestEnv()
        env.bootstrapInviter()
        val circleId = env.inviterStore.state(inviterId).identity!!.circleId
        val v2Request = env.joinerUseCase.buildAccountlessRequest("StreamsPlayer")!!
        assertEquals(CircleLocalHandoverContract.FORMAT_VERSION_V2, v2Request.formatVersion)
        assertTrue(v2Request.needsEnroll)
        assertNull(v2Request.serverScope)

        // Behind inviter (item JX) refuses before pairing-request or pinning/sealing.
        env.inviterTransport.directoryToReturn = DeviceExchangeDirectory(
            revision = 2L,
            devices = listOf(peerWithEpoch("ahead-peer", circleId, epoch = 2L)),
            resources = emptyList(),
            broadcasts = emptyList(),
        )
        assertNull(env.inviterUseCase.findInviterEntry(null))
        val behindRefusal = env.inviterUseCase.sealForCaller(env.inviterEntry, v2Request, "StreamsPlayer")
        assertEquals(CircleLocalSealResult.Refused("behind"), behindRefusal)
        assertEquals(0, env.inviterTransport.pairingRequests)
        assertNull(env.inviterStore.state(inviterId).trusted[v2Request.joinerDeviceId])

        // Current inviter whose pairing-request fails refuses without pinning or sealing.
        env.inviterTransport.directoryToReturn = DeviceExchangeDirectory(
            revision = 2L,
            devices = listOf(peerWithEpoch("same-peer", circleId, epoch = 1L)),
            resources = emptyList(),
            broadcasts = emptyList(),
        )
        env.inviterTransport.pairingFailure = IOException("offline")
        val pairingFailed = env.inviterUseCase.sealForCaller(env.inviterEntry, v2Request, "StreamsPlayer")
        assertEquals(CircleLocalSealResult.Refused("pairing-request-failed"), pairingFailed)
        assertEquals(1, env.inviterTransport.pairingRequests)
        assertNull(env.inviterStore.state(inviterId).trusted[v2Request.joinerDeviceId])

        // Happy path: pairing-request succeeds, caller pinned, v2 fields returned.
        env.inviterTransport.pairingFailure = null
        val sealed = env.inviterUseCase.sealForCaller(env.inviterEntry, v2Request, "StreamsPlayer")
        assertTrue(sealed is CircleLocalSealResult.Sealed)
        val response = (sealed as CircleLocalSealResult.Sealed).response
        assertEquals(CircleLocalHandoverContract.FORMAT_VERSION_V2, response.formatVersion)
        assertEquals("exchange.example.test:8443", response.endpoint)
        assertEquals("owner", response.login)
        assertEquals("7KQ2M9XA", response.pairingCode)
        assertEquals(v2Request.joinerE2eKey, env.inviterStore.state(inviterId).trusted[v2Request.joinerDeviceId])
    }

    @Test
    fun joinerV2HappyPathEnrollsWithExactPreGeneratedKeyAndChecksItemJy() = runTest {
        val env = TestEnv()
        env.bootstrapInviter()
        val circleId = env.inviterStore.state(inviterId).identity!!.circleId
        val v2Request = env.joinerUseCase.buildAccountlessRequest("StreamsPlayer")!!
        val preGenId = v2Request.joinerDeviceId
        val sealed = (
            env.inviterUseCase.sealForCaller(env.inviterEntry, v2Request, "StreamsPlayer")
                as CircleLocalSealResult.Sealed
            ).response

        env.joinerTransport.directoryToReturn = DeviceExchangeDirectory(
            revision = 3L,
            devices = listOf(peerWithEpoch(inviterId, circleId, epoch = 1L)),
            resources = emptyList(),
            broadcasts = emptyList(),
        )
        env.joinerTransport.onEnroll = { endpoint, login, fixedId ->
            val enrolledEntry = entry(fixedId, host = endpoint.host, login = login)
            env.joinerAccounts += enrolledEntry
            DeviceExchangeEnrollResult.Enrolled(
                DeviceExchangeWelcome(login, "$endpoint", null, baseFeatures, null),
            )
        }

        val joinResult = env.joinerUseCase.completeAccountlessHandover(preGenId, sealed, "FastMediaSorter")
        assertTrue(joinResult is CircleLocalJoinResult.Joined)
        assertEquals(listOf(preGenId), env.joinerTransport.enrolledDeviceIds)
        assertEquals(CircleMode.PERSONAL, env.joinerStore.state(preGenId).mode)
        assertEquals(circleId, env.joinerStore.state(preGenId).identity!!.circleId)
        assertEquals(1, env.joinerTransport.recordsPut.size)
        assertFalse(env.joinerUseCase.isEnrollHandoverOnCooldown())
    }

    @Test
    fun joinerV2CleansUpKeyAndAppliesCooldownOnCollisionItemJyCancelAndBadBox() = runTest {
        val env = TestEnv()
        env.bootstrapInviter()
        val circleId = env.inviterStore.state(inviterId).identity!!.circleId

        // 1. id-collision deletes unused key and triggers 10-minute cooldown.
        val req1 = env.joinerUseCase.buildAccountlessRequest("StreamsPlayer")!!
        val resp1 = (
            env.inviterUseCase.sealForCaller(env.inviterEntry, req1, "StreamsPlayer")
                as CircleLocalSealResult.Sealed
            ).response
        env.joinerTransport.onEnroll = { _, _, _ ->
            DeviceExchangeEnrollResult.Refused(DeviceExchangeEnvelope.REASON_ID_COLLISION)
        }
        val collision = env.joinerUseCase.completeAccountlessHandover(req1.joinerDeviceId, resp1, "FMS")
        assertEquals(CircleLocalJoinResult.Failed(DeviceExchangeEnvelope.REASON_ID_COLLISION), collision)
        assertTrue(req1.joinerDeviceId in env.joinerKeys.forgottenIds)
        assertTrue(env.joinerUseCase.isEnrollHandoverOnCooldown())
        assertNull(env.joinerUseCase.buildAccountlessRequest("StreamsPlayer"))

        // Advance past cooldown and test item JY behind directory.
        env.advanceMs(CircleLocalHandoverUseCase.ENROLL_FAILURE_COOLDOWN_MS + 1L)
        val req2 = env.joinerUseCase.buildAccountlessRequest("StreamsPlayer")!!
        val resp2 = (
            env.inviterUseCase.sealForCaller(env.inviterEntry, req2, "StreamsPlayer")
                as CircleLocalSealResult.Sealed
            ).response
        env.joinerTransport.onEnroll = { endpoint, login, fixedId ->
            env.joinerAccounts += entry(fixedId, host = endpoint.host, login = login)
            DeviceExchangeEnrollResult.Enrolled(
                DeviceExchangeWelcome(login, "$endpoint", null, baseFeatures, null),
            )
        }
        env.joinerTransport.directoryToReturn = DeviceExchangeDirectory(
            revision = 4L,
            devices = listOf(peerWithEpoch("newer-peer", circleId, epoch = 2L)),
            resources = emptyList(),
            broadcasts = emptyList(),
        )
        val behind = env.joinerUseCase.completeAccountlessHandover(req2.joinerDeviceId, resp2, "FMS")
        assertEquals(CircleLocalJoinResult.Failed("box-behind"), behind)
        assertNull(env.joinerStore.existing(req2.joinerDeviceId))
        assertTrue(env.joinerTransport.recordsPut.isEmpty())
        assertEquals(1, env.joinerTransport.removedEntries.size)
        assertTrue(req2.joinerDeviceId in env.joinerKeys.forgottenIds)
        assertTrue(env.joinerUseCase.isEnrollHandoverOnCooldown())

        // Advance past cooldown and test box verification failure before enroll.
        env.advanceMs(CircleLocalHandoverUseCase.ENROLL_FAILURE_COOLDOWN_MS + 1L)
        val req3 = env.joinerUseCase.buildAccountlessRequest("StreamsPlayer")!!
        val resp3 = (
            env.inviterUseCase.sealForCaller(env.inviterEntry, req3, "StreamsPlayer")
                as CircleLocalSealResult.Sealed
            ).response
        val enrollCountBefore = env.joinerTransport.enrolledDeviceIds.size
        val rogueKey = E2eDeviceKey.generate()
        val badBox = env.joinerUseCase.completeAccountlessHandover(
            req3.joinerDeviceId,
            resp3.copy(inviterE2eKey = rogueKey.kem),
            "FMS",
        )
        assertEquals(CircleLocalJoinResult.Failed("verification-failed"), badBox)
        assertEquals(enrollCountBefore, env.joinerTransport.enrolledDeviceIds.size)
        assertTrue(req3.joinerDeviceId in env.joinerKeys.forgottenIds)

        // Advance past cooldown and test cancel cleanup + cooldown.
        env.advanceMs(CircleLocalHandoverUseCase.ENROLL_FAILURE_COOLDOWN_MS + 1L)
        val req4 = env.joinerUseCase.buildAccountlessRequest("StreamsPlayer")!!
        env.joinerUseCase.cancelAccountlessHandover(req4.joinerDeviceId)
        assertTrue(req4.joinerDeviceId in env.joinerKeys.forgottenIds)
        assertTrue(env.joinerUseCase.isEnrollHandoverOnCooldown())
    }

    @Test
    fun undoSelfJoinWhileBehindSkipsSecretRotationAndRevokedInviterRefusedWithoutDirectory() = runTest {
        val env = TestEnv()
        env.bootstrapInviter()
        val circleId = env.inviterStore.existing(inviterId)!!.identity!!.circleId
        val behindDirectory = listOf(peerWithEpoch("ahead-peer", circleId, epoch = 2L))

        val undo = env.inviterUseCase.undoSameDeviceJoin(env.inviterEntry, inviterId, behindDirectory)
        assertNull(undo.rotatedToEpoch)
        assertTrue(undo.revoked)
        assertTrue(undo.clearedLocalState)
        assertTrue(env.inviterTransport.boxesPut.isEmpty())

        env.bootstrapInviter()
        env.inviterTransport.directoryToReturn = null
        val revokedEntry = env.inviterEntry.copy(revoked = true)
        val revokedEnv = CircleLocalHandoverUseCase(
            circleStore = env.inviterStore,
            e2eKeyStore = env.inviterKeys,
            circleMembership = env.inviterMembership,
            transport = env.inviterTransport,
            notifier = null,
            accountsProvider = { listOf(revokedEntry) },
            nowMs = { 1_750_000_000_000L },
            random = E2eRandom.secure,
        )
        assertNull(revokedEnv.findInviterEntry(null))
        val req = env.joinerUseCase.buildRequest(env.joinerEntry, "Joiner")!!
        val refused = revokedEnv.sealForCaller(revokedEntry, req, "Joiner")
        assertTrue(refused is CircleLocalSealResult.Refused)

        // Behind PERSONAL entry is returned by findJoinerCandidateEntry so it can return via handover.
        env.joinerStore.save(joinerId, CircleMembershipState.bootstrap(E2eRandom.secure))
        val joinerCircleId = env.joinerStore.existing(joinerId)!!.identity!!.circleId
        env.joinerTransport.directoryToReturn = DeviceExchangeDirectory(
            revision = 2L,
            devices = listOf(peerWithEpoch("ahead-peer", joinerCircleId, epoch = 2L)),
            resources = emptyList(),
            broadcasts = emptyList(),
        )
        assertEquals(env.joinerEntry, env.joinerUseCase.findJoinerCandidateEntry())
    }

    private fun peerWithEpoch(deviceId: String, circleId: String, epoch: Long) = SftpRendezvousDevice(
        deviceId = deviceId,
        deviceName = deviceId,
        product = "fms-android",
        productVersion = null,
        platform = "android",
        roles = emptyList(),
        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
        updatedAtMs = 1_750_000_000_000L,
        writtenAtMs = 1_750_000_000_000L,
        ttlSeconds = 60L,
        circle = DeviceExchangeCircleRecord(
            version = DeviceExchangeCircleRecord.VERSION,
            id = circleId,
            epoch = epoch,
            tag = "tag-$epoch",
        ),
    )

    private inner class TestEnv {
        val inviterEntry = entry(inviterId)
        val joinerEntry = entry(joinerId)
        val joinerAccounts = mutableListOf<DeviceExchangeAccountEntry>()
        val inviterKey = E2eDeviceKey.generate()
        val joinerKey = E2eDeviceKey.generate()
        val inviterStore = InMemoryCircleStore()
        val joinerStore = InMemoryCircleStore()
        val inviterKeys = MapKeyStore(mutableMapOf(inviterId to inviterKey))
        val joinerKeys = MapKeyStore(mutableMapOf(joinerId to joinerKey))
        val inviterTransport = RecordingHandoverTransport()
        val joinerTransport = RecordingHandoverTransport()
        val inviterMembership = CircleMembershipManager(inviterStore, inviterKeys, NoOpWireTransport)
        val joinerMembership = CircleMembershipManager(joinerStore, joinerKeys, NoOpWireTransport)
        private var currentTimeMs = 1_750_000_000_000L

        fun advanceMs(delta: Long) {
            currentTimeMs += delta
        }

        val inviterUseCase = CircleLocalHandoverUseCase(
            circleStore = inviterStore,
            e2eKeyStore = inviterKeys,
            circleMembership = inviterMembership,
            transport = inviterTransport,
            notifier = null,
            accountsProvider = { listOf(inviterEntry) },
            nowMs = { currentTimeMs },
            random = E2eRandom.secure,
        )

        val joinerUseCase = CircleLocalHandoverUseCase(
            circleStore = joinerStore,
            e2eKeyStore = joinerKeys,
            circleMembership = joinerMembership,
            transport = joinerTransport,
            notifier = null,
            accountsProvider = { if (joinerAccounts.isNotEmpty()) joinerAccounts.toList() else listOf(joinerEntry) },
            nowMs = { currentTimeMs },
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

    private class MapKeyStore(private val keys: MutableMap<String, E2eDeviceKey>) : DeviceExchangeE2eKeyStore {
        val forgottenIds = mutableListOf<String>()
        override suspend fun keyFor(deviceId: String): E2eDeviceKey? =
            keys.getOrPut(deviceId) { E2eDeviceKey.generate() }
        override suspend fun existing(deviceId: String): E2eDeviceKey? = keys[deviceId]
        override suspend fun forget(deviceId: String) {
            forgottenIds += deviceId
            keys.remove(deviceId)
        }
    }

    private class RecordingHandoverTransport : CircleLocalHandoverTransport {
        val ops = mutableListOf<String>()
        val recordsPut = mutableListOf<DeviceExchangeCircleRecord?>()
        val boxesPut = mutableListOf<DeviceExchangeEnvelope>()
        val revokedIds = mutableListOf<String>()
        val enrolledDeviceIds = mutableListOf<String>()
        val removedEntries = mutableListOf<DeviceExchangeAccountEntry>()
        var pairingRequests = 0
        var pairingCodeToReturn = "7KQ2M9XA"
        var pairingFailure: Throwable? = null
        var directoryToReturn: DeviceExchangeDirectory? = null
        var onEnroll: suspend (ExchangeEndpoint, String, String) -> DeviceExchangeEnrollResult = { _, _, _ ->
            DeviceExchangeEnrollResult.Refused("not-configured")
        }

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

        override suspend fun requestPairingCode(entry: DeviceExchangeAccountEntry): DeviceExchangePairingCode {
            pairingRequests++
            pairingFailure?.let {
                when (it) {
                    is IOException -> throw it
                    is DeviceExchangeRefusedException -> throw it
                    else -> throw IllegalStateException(it)
                }
            }
            return DeviceExchangePairingCode(pairingCodeToReturn, null)
        }

        override suspend fun listDirectory(entry: DeviceExchangeAccountEntry): DeviceExchangeDirectory? =
            directoryToReturn

        override suspend fun enrollWithPreGeneratedKey(
            endpoint: ExchangeEndpoint,
            login: String,
            pairingCode: String,
            certificateFingerprint: String?,
            fixedDeviceId: String,
        ): DeviceExchangeEnrollResult {
            enrolledDeviceIds += fixedDeviceId
            return onEnroll(endpoint, login, fixedDeviceId)
        }

        override suspend fun removeAccountEntry(entry: DeviceExchangeAccountEntry) {
            removedEntries += entry
        }
    }
}
