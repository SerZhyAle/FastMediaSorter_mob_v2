package com.sza.fastmediasorter.domain.exchange

import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleFrames
import com.sza.core.exchange.circle.CircleLinkCodec
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.circle.CircleSas
import com.sza.core.exchange.circle.CircleSasApprover
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.fastmediasorter.data.remote.exchange.CircleMembershipManager
import com.sza.fastmediasorter.data.remote.exchange.CircleQueuedBox
import com.sza.fastmediasorter.data.remote.exchange.CircleWireTransport
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.toAppEnvelope
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangePairingCode
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CircleLinkCoordinatorTest {

    private val inviterId = E2eBytes.b64url(ByteArray(16) { (it + 1).toByte() })
    private val joinerId = E2eBytes.b64url(ByteArray(16) { (it + 33).toByte() })

    private val baseFeatures = listOf(
        DeviceExchangeAccountEntry.FEATURE_SEALED,
        DeviceExchangeAccountEntry.FEATURE_CIRCLE,
        DeviceExchangeAccountEntry.FEATURE_COMMAND,
    )

    private fun entry(deviceId: String) = DeviceExchangeAccountEntry(
        host = "exchange.example.test",
        port = 8443,
        login = "owner",
        deviceId = deviceId,
        pinnedCertificate = null,
        publicEndpoint = "exchange.example.test:8443",
        features = baseFeatures,
        accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
    )

    @Test
    fun parseRejectsExpiredOversizedAndUnsupportedVersions() = runTest {
        val env = TestEnv(this)
        val created = env.inviterCoord.createInviteLink(env.inviterEntry)
        assertTrue(env.joinerCoord.parseLinkText(created.encoded) is CircleLinkParseResult.Valid)

        // Advance past 600s expiry
        env.wallClockMs += 700_000L
        assertEquals(CircleLinkParseResult.Expired, env.joinerCoord.parseLinkText(created.encoded))

        val oversized = ByteArray(CircleLinkCodec.MAX_FILE_BYTES + 1) { 'a'.code.toByte() }
        assertEquals(CircleLinkParseResult.Invalid, env.joinerCoord.parseLinkFile(oversized))
        assertEquals(CircleLinkParseResult.UnsupportedVersion, env.joinerCoord.parseLinkText("FMSLINK2:lid=abc"))
        assertEquals(CircleLinkParseResult.Invalid, env.joinerCoord.parseLinkText("not-a-link"))
    }

    @Test
    fun fmslink1HandshakeAdmitsJoinerAndBothShareCircleSecret() = runTest {
        val env = TestEnv(this)
        val created = env.inviterCoord.createInviteLink(env.inviterEntry)
        assertEquals(CircleMode.PERSONAL, env.inviterStore.state(inviterId).mode)
        assertTrue(env.inviterTransport.recordsPut.isNotEmpty())

        val joinJob = async { env.joinerCoord.completeLinkJoin(env.joinerEntry, created.link, waitTimeoutMs = 5_000L) }
        advanceUntilIdle()

        // Relay join request from joiner -> inviter
        val joinReq = env.joinerTransport.relaysSent.single {
            it.type == DeviceExchangeEnvelope.TYPE_CIRCLE_JOIN_REQUEST
        }
        val deliveredReq = DeviceExchangeEnvelope(
            type = joinReq.type,
            members = joinReq.members.deepCopy().apply { addProperty("fromDeviceId", joinerId) },
        )
        env.inviterCoord.handleControlEnvelope(env.inviterEntry, deliveredReq)

        // Deliver join box from inviter -> joiner
        val boxPut = env.inviterTransport.joinBoxesPut.single()
        env.joinerTransport.queuedBoxes += CircleQueuedBox(
            boxId = boxPut.string(DeviceExchangeEnvelope.KEY_BOX_ID)!!,
            kind = CircleMembershipManager.KIND_JOIN,
            contextRef = boxPut.string(DeviceExchangeEnvelope.KEY_CONTEXT_REF)!!,
            epoch = null,
            storedAt = null,
            sourceDeviceId = inviterId,
            box = boxPut.obj(DeviceExchangeEnvelope.KEY_BOX)!!,
        )
        env.joinerCoord.handleControlEnvelope(
            env.joinerEntry,
            DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_ARRIVED),
        )
        advanceUntilIdle()

        assertTrue(joinJob.await())
        val inviterState = env.inviterStore.state(inviterId)
        val joinerState = env.joinerStore.state(joinerId)
        assertEquals(CircleMode.PERSONAL, joinerState.mode)
        assertEquals(inviterState.identity!!.circleId, joinerState.identity!!.circleId)
        assertEquals(inviterState.identity!!.epoch, joinerState.identity!!.epoch)
        assertTrue(CircleCrypto.equal(inviterState.identity!!.secret, joinerState.identity!!.secret))
        assertTrue(env.joinerTransport.ackedBoxIds.isNotEmpty())
        assertTrue(env.joinerTransport.recordsPut.isNotEmpty())
    }

    @Test
    fun sasCommitRevealHappyPathDisplaysMatchingCodeAndLinks() = runTest {
        val env = TestEnv(this)
        env.inviterCoord.createInviteLink(env.inviterEntry) // bootstrap circle on inviter

        val approverDevice = env.directoryDevices.first { it.deviceId == inviterId }
        val joinJob = async { env.joinerCoord.startSasJoin(env.joinerEntry, approverDevice, waitTimeoutMs = 5_000L) }
        advanceUntilIdle()

        // 1. Relay circle-sas-start joiner -> approver
        val sasStart = env.joinerTransport.relaysSent.single {
            it.type == DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_START
        }
        env.inviterCoord.handleControlEnvelope(
            env.inviterEntry,
            withFrom(sasStart, joinerId),
        )

        // 2. Relay circle-sas-accept approver -> joiner
        val sasAccept = env.inviterTransport.relaysSent.single {
            it.type == DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_ACCEPT
        }
        env.joinerCoord.handleControlEnvelope(
            env.joinerEntry,
            withFrom(sasAccept, inviterId),
        )

        // 3. Relay circle-sas-reveal joiner -> approver
        val sasReveal = env.joinerTransport.relaysSent.single {
            it.type == DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_REVEAL
        }
        env.inviterCoord.handleControlEnvelope(
            env.inviterEntry,
            withFrom(sasReveal, joinerId),
        )

        val joinerProgress = env.joinerCoord.sasJoinerProgress.value as SasJoinerProgress.ShowingCode
        val approverPrompt = env.inviterCoord.pendingSasApproval.value
        assertNotNull(approverPrompt)
        assertEquals(joinerProgress.code, approverPrompt!!.code)

        // 4. Approver confirms matching 6-digit code
        assertTrue(env.inviterCoord.confirmSasApproval(approverPrompt.sessionId))
        val boxPut = env.inviterTransport.joinBoxesPut.single()
        env.joinerTransport.queuedBoxes += CircleQueuedBox(
            boxId = boxPut.string(DeviceExchangeEnvelope.KEY_BOX_ID)!!,
            kind = CircleMembershipManager.KIND_JOIN,
            contextRef = boxPut.string(DeviceExchangeEnvelope.KEY_CONTEXT_REF)!!,
            epoch = null,
            storedAt = null,
            sourceDeviceId = inviterId,
            box = boxPut.obj(DeviceExchangeEnvelope.KEY_BOX)!!,
        )
        env.joinerCoord.handleControlEnvelope(
            env.joinerEntry,
            DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_ARRIVED),
        )
        advanceUntilIdle()

        assertTrue(joinJob.await())
        assertEquals(CircleMode.PERSONAL, env.joinerStore.state(joinerId).mode)
    }

    @Test
    fun sasAntiBruteForceEnforcesMismatchCooldownAndSingleActivePrompt() = runTest {
        val env = TestEnv(this)
        env.inviterCoord.createInviteLink(env.inviterEntry)

        val sid1 = E2eBytes.b64url(ByteArray(16) { 0x11 })
        val badCommit = E2eBytes.b64url(ByteArray(32) { 0x22 })
        env.inviterCoord.handleControlEnvelope(
            env.inviterEntry,
            withFrom(CircleFrames.sasStart(inviterId, sid1, badCommit).toAppEnvelope(), joinerId),
        )
        assertEquals(
            1,
            env.inviterTransport.relaysSent.count {
                it.type == DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_ACCEPT
            },
        )

        // Concurrent second session ignored while first is active (max 1 active prompt)
        val sidConcurrent = E2eBytes.b64url(ByteArray(16) { 0x12 })
        env.inviterCoord.handleControlEnvelope(
            env.inviterEntry,
            withFrom(CircleFrames.sasStart(inviterId, sidConcurrent, badCommit).toAppEnvelope(), joinerId),
        )
        assertEquals(
            1,
            env.inviterTransport.relaysSent.count {
                it.type == DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_ACCEPT
            },
        )

        // Bad reveal triggers abort(mismatch) + 60s cooldown
        val badNonce = E2eBytes.b64url(ByteArray(32) { 0x33 })
        env.inviterCoord.handleControlEnvelope(
            env.inviterEntry,
            withFrom(CircleFrames.sasReveal(inviterId, sid1, badNonce).toAppEnvelope(), joinerId),
        )
        val abort = env.inviterTransport.relaysSent.last()
        assertEquals(DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_ABORT, abort.type)
        assertEquals(CircleSas.REASON_MISMATCH, abort.string("reason"))
        assertNull(env.inviterCoord.pendingSasApproval.value)

        // During 60s cooldown, new session is ignored
        val sidDuringCooldown = E2eBytes.b64url(ByteArray(16) { 0x13 })
        env.inviterCoord.handleControlEnvelope(
            env.inviterEntry,
            withFrom(CircleFrames.sasStart(inviterId, sidDuringCooldown, badCommit).toAppEnvelope(), joinerId),
        )
        assertEquals(
            1,
            env.inviterTransport.relaysSent.count {
                it.type == DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_ACCEPT
            },
        )

        // After 60s cooldown expires, session is accepted again (up to 3 per 10 min)
        env.monotonicClockMs += CircleSasApprover.COOLDOWN_MS + 1L
        val sidAfterCooldown = E2eBytes.b64url(ByteArray(16) { 0x14 })
        env.inviterCoord.handleControlEnvelope(
            env.inviterEntry,
            withFrom(CircleFrames.sasStart(inviterId, sidAfterCooldown, badCommit).toAppEnvelope(), joinerId),
        )
        assertEquals(
            2,
            env.inviterTransport.relaysSent.count {
                it.type == DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_ACCEPT
            },
        )
        assertFalse(env.inviterStore.state(joinerId).mode == CircleMode.PERSONAL)
    }

    private fun withFrom(envelope: DeviceExchangeEnvelope, fromDeviceId: String): DeviceExchangeEnvelope =
        DeviceExchangeEnvelope(
            type = envelope.type,
            members = envelope.members.deepCopy().apply { addProperty("fromDeviceId", fromDeviceId) },
        )

    private inner class TestEnv(scope: CoroutineScope) {
        var monotonicClockMs = 1_000_000L
        var wallClockMs = 1_750_000_000_000L

        val inviterEntry = entry(inviterId)
        val joinerEntry = entry(joinerId)

        val inviterKey = E2eDeviceKey.generate()
        val joinerKey = E2eDeviceKey.generate()

        val inviterStore = InMemoryCircleStore()
        val joinerStore = InMemoryCircleStore()

        val inviterKeyStore = MapKeyStore(mapOf(inviterId to inviterKey))
        val joinerKeyStore = MapKeyStore(mapOf(joinerId to joinerKey))

        val directoryDevices = listOf(
            SftpRendezvousDevice(
                deviceId = inviterId,
                deviceName = "Inviter Phone",
                product = "fms-android",
                productVersion = "1.0",
                platform = "android",
                roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER),
                presence = SftpRendezvousDevice.PRESENCE_ONLINE,
                updatedAtMs = wallClockMs,
                writtenAtMs = wallClockMs,
                ttlSeconds = 600L,
                capabilities = listOf(
                    SftpRendezvousDevice.CAPABILITY_E2E_V1,
                    SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
                ),
                e2eKem = inviterKey.kem,
            ),
            SftpRendezvousDevice(
                deviceId = joinerId,
                deviceName = "New Tablet",
                product = "fms-android",
                productVersion = "1.0",
                platform = "android",
                roles = emptyList(),
                presence = SftpRendezvousDevice.PRESENCE_ONLINE,
                updatedAtMs = wallClockMs,
                writtenAtMs = wallClockMs,
                ttlSeconds = 600L,
                capabilities = listOf(
                    SftpRendezvousDevice.CAPABILITY_E2E_V1,
                    SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
                ),
                e2eKem = joinerKey.kem,
            ),
        )

        val inviterTransport = FakeLinkTransport { directoryDevices }
        val joinerTransport = FakeLinkTransport { directoryDevices }

        private val dispatcher = StandardTestDispatcher()

        val inviterMembership = CircleMembershipManager(inviterStore, inviterKeyStore, NoOpWireTransport)
        val joinerMembership = CircleMembershipManager(joinerStore, joinerKeyStore, NoOpWireTransport)

        val inviterCoord = CircleLinkCoordinator(
            tunnel = null,
            receivers = null,
            circleStore = inviterStore,
            e2eKeyStore = inviterKeyStore,
            circleMembership = inviterMembership,
            transport = inviterTransport,
            notifier = null,
            scope = scope,
            ioDispatcher = dispatcher,
            monotonicMs = { monotonicClockMs },
            nowMs = { wallClockMs },
        )

        val joinerCoord = CircleLinkCoordinator(
            tunnel = null,
            receivers = null,
            circleStore = joinerStore,
            e2eKeyStore = joinerKeyStore,
            circleMembership = joinerMembership,
            transport = joinerTransport,
            notifier = null,
            scope = scope,
            ioDispatcher = dispatcher,
            monotonicMs = { monotonicClockMs },
            nowMs = { wallClockMs },
        )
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

    private class FakeLinkTransport(
        private val dirProvider: () -> List<SftpRendezvousDevice>,
    ) : CircleLinkTransport {
        val relaysSent = mutableListOf<DeviceExchangeEnvelope>()
        val joinBoxesPut = mutableListOf<DeviceExchangeEnvelope>()
        val queuedBoxes = mutableListOf<CircleQueuedBox>()
        val ackedBoxIds = mutableListOf<String>()
        val recordsPut = mutableListOf<DeviceExchangeCircleRecord?>()

        override suspend fun directory(entry: DeviceExchangeAccountEntry): List<SftpRendezvousDevice> = dirProvider()
        override suspend fun issuePairingCode(entry: DeviceExchangeAccountEntry): DeviceExchangePairingCode =
            DeviceExchangePairingCode(code = "ABCDEFGH", expiresAt = null)
        override suspend fun sendRelay(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) {
            relaysSent += envelope
        }
        override suspend fun putJoinBox(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) {
            joinBoxesPut += envelope
        }
        override suspend fun listBoxes(entry: DeviceExchangeAccountEntry, since: Long): List<CircleQueuedBox> =
            queuedBoxes.toList()
        override suspend fun ackBox(entry: DeviceExchangeAccountEntry, boxId: String) {
            ackedBoxIds += boxId
        }
        override suspend fun putCircleRecord(entry: DeviceExchangeAccountEntry, record: DeviceExchangeCircleRecord?) {
            recordsPut += record
        }
    }
}
