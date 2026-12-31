package com.sza.fastmediasorter.domain.exchange

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleFrames
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleLinkCodec
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.circle.CircleSas
import com.sza.core.exchange.circle.CircleSasApprover
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.e2e.E2eOpenResult
import com.sza.core.exchange.e2e.E2eRecipient
import com.sza.core.exchange.e2e.E2eSealedBox
import com.sza.core.exchange.e2e.E2eSelf
import com.sza.fastmediasorter.core.notification.JoinedCircleDeviceNotice
import com.sza.fastmediasorter.data.remote.exchange.CircleKnownMembers
import com.sza.fastmediasorter.data.remote.exchange.CircleMembershipManager
import com.sza.fastmediasorter.data.remote.exchange.CircleQueuedBox
import com.sza.fastmediasorter.data.remote.exchange.CircleWireTransport
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeRefusedException
import com.sza.fastmediasorter.data.remote.exchange.toAppEnvelope
import com.sza.fastmediasorter.data.remote.exchange.toCoreDeviceKey
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpRendezvousCodec
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangePairingCode
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class CircleLinkCoordinatorTest {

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
        // Only the tasks already due: draining the whole clock would expire the join-box wait itself.
        runCurrent()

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
    fun behindDeviceRefusesLinkSasConfirmAndAutoDrainsSecretBoxes() = runTest {
        val env = TestEnv(this)
        val created = env.inviterCoord.createInviteLink(env.inviterEntry)
        val epoch1 = env.inviterStore.state(inviterId).identity!!
        val epoch2 = CircleIdentity(
            epoch1.circleId,
            E2eBytes.sha256(epoch1.secret),
            epoch = 2L,
        )
        val scope = env.inviterMembership.serverScope(env.inviterEntry)
        val aheadPeer = buildSignedCirclePeer("Ahead", epoch2, scope, seed = 90, wallClockMs = env.wallClockMs)
        env.directoryDevices = env.directoryDevices + aheadPeer.device

        // Behind device refuses createInviteLink (JX).
        val inviteError = runCatching { env.inviterCoord.createInviteLink(env.inviterEntry) }.exceptionOrNull()
        assertTrue(inviteError is DeviceExchangeRefusedException)

        // Behind device ignores join request for previously issued link and drops pending links.
        val joinReq = CircleFrames.joinRequest(
            toDeviceId = inviterId,
            linkId = created.link.linkId,
            proof = "bad-proof-ignored-when-behind",
        ).toAppEnvelope()
        env.inviterCoord.handleControlEnvelope(env.inviterEntry, withFrom(joinReq, joinerId))
        assertTrue(env.inviterTransport.joinBoxesPut.isEmpty())

        // Behind device refuses incoming SAS start.
        val sasStart = CircleFrames.sasStart(inviterId, "sas-behind-1", "commit-1").toAppEnvelope()
        env.inviterCoord.handleControlEnvelope(env.inviterEntry, withFrom(sasStart, joinerId))
        assertTrue(env.inviterTransport.relaysSent.none { it.type == DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_ACCEPT })

        // Directory update revealing behind auto-drains pending secret boxes (JW).
        env.inviterCoord.handleControlEnvelope(env.inviterEntry, directoryEnvelope(env.directoryDevices))
        // Still no join boxes issued, and pending SAS remains null.
        assertTrue(env.inviterTransport.joinBoxesPut.isEmpty())
        assertNull(env.inviterCoord.pendingSasApproval.value)
    }

    @Test
    fun completeLinkJoinRetriesOnceOnTransientStreamDropAndSucceeds() = runTest {
        val env = TestEnv(this)
        val created = env.inviterCoord.createInviteLink(env.inviterEntry)
        env.joinerTransport.relayFailures += IOException("live control stream closed")

        val joinJob = async {
            env.joinerCoord.completeLinkJoin(env.joinerEntry, created.link, waitTimeoutMs = JOIN_WAIT_MS)
        }
        // Past the relay retry delay, still short of the join-box wait.
        advanceTimeBy(RELAY_RETRY_SETTLE_MS)
        runCurrent()

        val joinReq = env.joinerTransport.relaysSent.single {
            it.type == DeviceExchangeEnvelope.TYPE_CIRCLE_JOIN_REQUEST
        }
        val deliveredReq = DeviceExchangeEnvelope(
            type = joinReq.type,
            members = joinReq.members.deepCopy().apply { addProperty("fromDeviceId", joinerId) },
        )
        env.inviterCoord.handleControlEnvelope(env.inviterEntry, deliveredReq)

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
        assertEquals(EXPECTED_TWO_ATTEMPTS, env.joinerTransport.relayAttemptCount)
        assertEquals(EXPECTED_SINGLE_ATTEMPT, env.joinerTransport.relaysSent.size)
        assertEquals(CircleMode.PERSONAL, env.joinerStore.state(joinerId).mode)
    }

    @Test
    fun completeLinkJoinFailsAfterSingleRetryWhenSecondAttemptAlsoDrops() = runTest {
        val env = TestEnv(this)
        val created = env.inviterCoord.createInviteLink(env.inviterEntry)
        env.joinerTransport.relayFailures += IOException("live control stream closed")
        env.joinerTransport.relayFailures += IOException("live control request timed out (circle-join-request)")

        try {
            env.joinerCoord.completeLinkJoin(env.joinerEntry, created.link, waitTimeoutMs = JOIN_WAIT_MS)
            fail("Expected IOException after single retry")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("timed out"))
        }

        assertEquals(EXPECTED_TWO_ATTEMPTS, env.joinerTransport.relayAttemptCount)
        assertTrue(env.joinerTransport.relaysSent.isEmpty())
    }

    @Test
    fun completeLinkJoinDoesNotRetryExplicitServerRefusal() = runTest {
        val env = TestEnv(this)
        val created = env.inviterCoord.createInviteLink(env.inviterEntry)
        env.joinerTransport.relayFailures +=
            DeviceExchangeRefusedException(DeviceExchangeEnvelope.REASON_UNSUPPORTED)

        try {
            env.joinerCoord.completeLinkJoin(env.joinerEntry, created.link, waitTimeoutMs = JOIN_WAIT_MS)
            fail("Expected DeviceExchangeRefusedException")
        } catch (error: DeviceExchangeRefusedException) {
            assertEquals(DeviceExchangeEnvelope.REASON_UNSUPPORTED, error.reason)
        }

        assertEquals(EXPECTED_SINGLE_ATTEMPT, env.joinerTransport.relayAttemptCount)
        assertTrue(env.joinerTransport.relaysSent.isEmpty())
    }

    @Test
    fun completeLinkJoinDoesNotRetryWhenLinkExpiresBeforeRetry() = runTest {
        val env = TestEnv(this)
        val created = env.inviterCoord.createInviteLink(env.inviterEntry)
        env.joinerTransport.relayFailures += IOException("live control request timed out (circle-join-request)")
        env.joinerTransport.onSendRelayAttempt = { attempt ->
            if (attempt == EXPECTED_SINGLE_ATTEMPT) env.wallClockMs += LINK_EXPIRE_ADVANCE_MS
        }

        try {
            env.joinerCoord.completeLinkJoin(env.joinerEntry, created.link, waitTimeoutMs = JOIN_WAIT_MS)
            fail("Expected IOException when link expired before retry")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("timed out"))
        }

        assertEquals(EXPECTED_SINGLE_ATTEMPT, env.joinerTransport.relayAttemptCount)
        assertTrue(env.joinerTransport.relaysSent.isEmpty())
    }

    @Test
    fun sasCommitRevealHappyPathDisplaysMatchingCodeAndLinks() = runTest {
        val env = TestEnv(this)
        env.inviterCoord.createInviteLink(env.inviterEntry) // bootstrap circle on inviter

        val approverDevice = env.directoryDevices.first { it.deviceId == inviterId }
        val joinJob = async { env.joinerCoord.startSasJoin(env.joinerEntry, approverDevice, waitTimeoutMs = 5_000L) }
        runCurrent()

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

    @Test
    fun threeMemberRotationAdoptsBoxFromThirdMemberAfterDirectoryRefresh() = runTest {
        val env = TestEnv(this)
        val fixture = buildThreeMemberRotationFixture(env)

        // Phone was linked only through inviterId; thirdId is not yet pinned in trusted.
        assertFalse(thirdId in env.joinerStore.state(joinerId).trusted)
        env.directoryDevices = fixture.fullDirectory
        env.joinerTransport.queuedBoxes += fixture.rotationBox

        env.joinerCoord.handleControlEnvelope(
            env.joinerEntry,
            DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_ARRIVED),
        )
        advanceUntilIdle()

        val updated = env.joinerStore.state(joinerId)
        assertEquals(EPOCH_TWO, updated.identity?.epoch)
        assertTrue(thirdId in updated.trusted)
        assertTrue(fourthId in updated.removedDeviceIds)
        assertTrue(env.joinerWireTransport.sent.any { it.type == DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_ACK })
        assertTrue(env.joinerWireTransport.sent.any { it.type == DeviceExchangeEnvelope.TYPE_CIRCLE_RECORD_PUT })
    }

    @Test
    fun senderNotMemberBoxIsNotRejectedAndAdoptedAfterDirectoryRefresh() = runTest {
        val env = TestEnv(this)
        val fixture = buildThreeMemberRotationFixture(env)

        // A valid prevProof adopts an unknown sender at once, so only a box without one stays undecidable.
        val legacyBox = fixture.legacySenderBox(env)

        // First attempt before thirdId has been refreshed from directory: left pending as SENDER_NOT_MEMBER.
        val firstOutcome = env.joinerMembership.processSecretBoxes(
            entry = env.joinerEntry,
            boxes = listOf(legacyBox),
            nowMs = env.wallClockMs,
        )
        assertEquals(0, firstOutcome.adoptedCount)
        assertEquals(1, firstOutcome.rejectedCount)
        assertEquals(EPOCH_ONE, env.joinerStore.state(joinerId).identity?.epoch)
        assertFalse(legacyBox.boxId in env.joinerStore.state(joinerId).rejectedBoxIds)

        // Next directory change delivers thirdId's verified epoch-1 record; same box id is retried and adopted.
        env.directoryDevices = fixture.fullDirectory
        env.joinerTransport.queuedBoxes += legacyBox
        val changedEnvelope = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_CHANGED) {
            addProperty("revision", EPOCH_TWO)
            add(
                "upserts",
                JsonObject().apply {
                    add(
                        "devices",
                        JsonArray().apply { add(SftpRendezvousCodec.body(fixture.thirdDevice)) },
                    )
                },
            )
        }
        env.joinerCoord.handleControlEnvelope(env.joinerEntry, changedEnvelope)
        advanceUntilIdle()

        val adopted = env.joinerStore.state(joinerId)
        assertEquals(EPOCH_TWO, adopted.identity?.epoch)
        assertTrue(thirdId in adopted.trusted)
        assertTrue(fourthId in adopted.removedDeviceIds)
        assertTrue(
            env.joinerWireTransport.sent.any {
                it.type == DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_ACK &&
                    it.string(DeviceExchangeEnvelope.KEY_BOX_ID) == legacyBox.boxId
            },
        )
    }

    @Test
    fun w39RelinkWithFourteenKnownDevicesSeedsSilentlyIncludingBehindPeer() = runTest {
        val env = TestEnv(this)
        val epoch1 = checkNotNull(CircleMembershipState.bootstrap().identity)
        val epoch2 = CircleIdentity(
            epoch1.circleId,
            ByteArray(CircleCrypto.SECRET_LENGTH) { (it + SECRET_SEED_TWO).toByte() },
            EPOCH_TWO,
        )
        val scopeBytes = env.joinerMembership.serverScope(env.joinerEntry)
        val peers = (1..FOURTEEN_DEVICES).map { index ->
            val key = E2eDeviceKey.generate()
            val id = E2eBytes.b64url(ByteArray(16) { (index * 3 + it).toByte() })
            val isBehind = index == FOURTEEN_DEVICES
            val recordEpoch = if (isBehind) epoch1 else epoch2
            Triple(
                id,
                key,
                circlePeerDevice(
                    id = id,
                    name = "PC-$index (FileDO)",
                    key = key,
                    roles = emptyList(),
                    presence = SftpRendezvousDevice.PRESENCE_ONLINE,
                    wallClockMs = env.wallClockMs,
                    circle = CircleCrypto.record(recordEpoch, scopeBytes, id, key.toCoreDeviceKey().publicKey),
                ),
            )
        }
        val selfDevice = circlePeerDevice(
            id = joinerId,
            name = "Self Phone",
            key = env.joinerKey,
            roles = emptyList(),
            presence = SftpRendezvousDevice.PRESENCE_ONLINE,
            wallClockMs = env.wallClockMs,
            circle = CircleCrypto.record(epoch2, scopeBytes, joinerId, env.joinerKey.toCoreDeviceKey().publicKey),
        )
        env.joinerStore.save(joinerId, CircleMembershipState.strict().link(epoch2, emptyMap()))
        env.joinerStore.clearKnownMembers(joinerId)

        // First directory list after link/re-link seeds all 14 (including behind epoch-1 peer) with zero notices.
        val firstDir = listOf(selfDevice) + peers.map { it.third }
        env.joinerCoord.handleControlEnvelope(env.joinerEntry, directoryEnvelope(firstDir))
        assertTrue(env.joinerNotices.isEmpty())
        assertTrue(env.joinerWireTransport.sent.none { it.type == DeviceExchangeEnvelope.TYPE_REVOKE })

        // Behind peer later catches up to epoch 2 -> still zero notices.
        val (behindId, behindKey, behindDevice) = peers.last()
        val caughtUpBehind = behindDevice.copy(
            circle = CircleCrypto.record(epoch2, scopeBytes, behindId, behindKey.toCoreDeviceKey().publicKey),
        )
        val secondDir = firstDir.dropLast(1) + caughtUpBehind
        env.joinerCoord.handleControlEnvelope(env.joinerEntry, directoryEnvelope(secondDir))
        assertTrue(env.joinerNotices.isEmpty())

        // Persisted memory survives restart (fresh coordinator sharing same store).
        val restartedCoord = CircleLinkCoordinator(
            tunnel = null,
            receivers = null,
            circleStore = env.joinerStore,
            e2eKeyStore = env.joinerKeyStore,
            circleMembership = env.joinerMembership,
            transport = env.joinerTransport,
            notifier = null,
            scope = this,
            ioDispatcher = StandardTestDispatcher(),
            monotonicMs = { env.monotonicClockMs },
            nowMs = { env.wallClockMs },
            onDevicesJoined = { env.joinerNotices += it },
        )
        restartedCoord.handleControlEnvelope(env.joinerEntry, directoryEnvelope(secondDir))
        assertTrue(env.joinerNotices.isEmpty())
    }

    @Test
    fun w39SingleNewAndSameComputerBatchProduceExpectedNotices() = runTest {
        val env = TestEnv(this)
        val epoch1 = checkNotNull(CircleMembershipState.bootstrap().identity)
        val scopeBytes = env.joinerMembership.serverScope(env.joinerEntry)
        val existing = buildCircleTestPeer(env, "Home PC (FileDO)", epoch1, scopeBytes, SEED_EXISTING)
        val selfDevice = buildSelfCircleDevice(env, epoch1, scopeBytes)
        env.joinerStore.save(joinerId, CircleMembershipState.strict().link(epoch1, emptyMap()))
        env.joinerCoord.handleControlEnvelope(
            env.joinerEntry,
            directoryEnvelope(listOf(selfDevice, existing.device)),
        )
        assertTrue(env.joinerNotices.isEmpty())

        // 1 new verified device -> single-device batch.
        val newOne = buildCircleTestPeer(env, "Work PC (FileDO)", epoch1, scopeBytes, SEED_NEW_ONE)
        env.joinerCoord.handleControlEnvelope(
            env.joinerEntry,
            directoryEnvelope(listOf(selfDevice, existing.device, newOne.device)),
        )
        assertEquals(1, env.joinerNotices.size)
        assertEquals(listOf(newOne.id), env.joinerNotices.single().map { it.deviceId })

        // 2 new verified records (same computer, two programs) -> single batch of 2 records.
        env.joinerNotices.clear()
        val progA = buildCircleTestPeer(env, "Lab PC (FileDO)", epoch1, scopeBytes, SEED_PROG_A)
        val progB = buildCircleTestPeer(env, "Lab PC (Streams)", epoch1, scopeBytes, SEED_PROG_B)
        env.joinerCoord.handleControlEnvelope(
            env.joinerEntry,
            directoryEnvelope(listOf(selfDevice, existing.device, newOne.device, progA.device, progB.device)),
        )
        assertEquals(1, env.joinerNotices.size)
        assertEquals(setOf(progA.id, progB.id), env.joinerNotices.single().map { it.deviceId }.toSet())
    }

    @Test
    fun w39RemovedDeviceIsForgottenAndReannounced() = runTest {
        val env = TestEnv(this)
        val epoch1 = checkNotNull(CircleMembershipState.bootstrap().identity)
        val scopeBytes = env.joinerMembership.serverScope(env.joinerEntry)
        val existing = buildCircleTestPeer(env, "Home PC (FileDO)", epoch1, scopeBytes, SEED_EXISTING)
        val target = buildCircleTestPeer(env, "Work PC (FileDO)", epoch1, scopeBytes, SEED_NEW_ONE)
        val selfDevice = buildSelfCircleDevice(env, epoch1, scopeBytes)
        env.joinerStore.save(joinerId, CircleMembershipState.strict().link(epoch1, emptyMap()))
        val initialDir = listOf(selfDevice, existing.device, target.device)
        env.joinerCoord.handleControlEnvelope(env.joinerEntry, directoryEnvelope(initialDir))
        assertTrue(env.joinerNotices.isEmpty())

        val afterRemove = env.joinerMembership.removeMember(
            entry = env.joinerEntry,
            targetDeviceId = target.id,
            directory = initialDir,
            nowMs = env.wallClockMs,
        )
        assertFalse(target.id in (env.joinerStore.knownMembers(joinerId)?.memberDeviceIds.orEmpty()))
        val nextEpoch = checkNotNull(afterRemove.identity)
        env.joinerStore.save(
            joinerId,
            CircleMembershipState.restore(
                mode = afterRemove.mode,
                identity = nextEpoch,
                trusted = afterRemove.trusted,
                removedDeviceIds = emptySet(),
                epochRemovals = emptySet(),
                rejectedBoxIds = afterRemove.rejectedBoxIds,
                previousIdentity = afterRemove.previousIdentity,
            ),
        )
        val dirAfterRejoin = listOf(
            buildSelfCircleDevice(env, nextEpoch, scopeBytes),
            existing.reSign(nextEpoch, scopeBytes),
            target.reSign(nextEpoch, scopeBytes),
        )
        env.joinerCoord.handleControlEnvelope(env.joinerEntry, directoryEnvelope(dirAfterRejoin))
        assertEquals(1, env.joinerNotices.size)
        assertEquals(listOf(target.id), env.joinerNotices.single().map { it.deviceId })
    }
}

private const val TEST_DIR_TTL_SECONDS = 600L
private const val EPOCH_ONE = 1L
private const val EPOCH_TWO = 2L
private const val DIR_TTL_SECONDS = 600L
private const val ROTATION_BOX_ID = "cbcc5fb1-test-box-id"
private const val FOURTEEN_DEVICES = 14
private const val SECRET_SEED_TWO = 11
private const val SEED_EXISTING = 71
private const val SEED_NEW_ONE = 81
private const val SEED_PROG_A = 91
private const val SEED_PROG_B = 101
private const val JOIN_WAIT_MS = 5_000L
private const val RELAY_RETRY_SETTLE_MS = 1_000L
private const val LINK_EXPIRE_ADVANCE_MS = 700_000L
private const val EXPECTED_SINGLE_ATTEMPT = 1
private const val EXPECTED_TWO_ATTEMPTS = 2

private val inviterId = E2eBytes.b64url(ByteArray(16) { (it + 1).toByte() })
private val joinerId = E2eBytes.b64url(ByteArray(16) { (it + 33).toByte() })
private val thirdId = E2eBytes.b64url(ByteArray(16) { (it + 65).toByte() })
private val fourthId = E2eBytes.b64url(ByteArray(16) { (it + 97).toByte() })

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

private fun buildCircleTestPeer(
    env: TestEnv,
    name: String,
    identity: CircleIdentity,
    scopeBytes: ByteArray,
    seed: Int,
): SignedPeer = buildSignedCirclePeer(name, identity, scopeBytes, seed, env.wallClockMs)

private fun buildSelfCircleDevice(
    env: TestEnv,
    identity: CircleIdentity,
    scopeBytes: ByteArray,
): SftpRendezvousDevice = circlePeerDevice(
    id = joinerId,
    name = "Self Phone",
    key = env.joinerKey,
    roles = emptyList(),
    presence = SftpRendezvousDevice.PRESENCE_ONLINE,
    wallClockMs = env.wallClockMs,
    circle = CircleCrypto.record(identity, scopeBytes, joinerId, env.joinerKey.toCoreDeviceKey().publicKey),
)

private suspend fun buildThreeMemberRotationFixture(env: TestEnv): RotationFixture {
    val bootstrap = CircleMembershipState.bootstrap()
    val epoch1 = checkNotNull(bootstrap.identity)
    val scopeBytes = env.joinerMembership.serverScope(env.joinerEntry)
    val thirdKey = E2eDeviceKey.generate()
    val fourthKey = E2eDeviceKey.generate()

    // Phone (joinerId) trusts only inviterId, never thirdId.
    env.joinerStore.save(
        joinerId,
        CircleMembershipState.strict().link(epoch1, mapOf(inviterId to env.inviterKey.kem)),
    )

    val inviterDevice = env.directoryDevices.first { it.deviceId == inviterId }.copy(
        circle = CircleCrypto.record(epoch1, scopeBytes, inviterId, env.inviterKey.publicKey),
    )
    val joinerDevice = env.directoryDevices.first { it.deviceId == joinerId }.copy(
        circle = CircleCrypto.record(epoch1, scopeBytes, joinerId, env.joinerKey.publicKey),
    )
    val thirdDevice = circlePeerDevice(
        id = thirdId,
        name = "Staging PC",
        key = thirdKey,
        roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER),
        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
        wallClockMs = env.wallClockMs,
        circle = CircleCrypto.record(epoch1, scopeBytes, thirdId, thirdKey.publicKey),
    )
    val fourthDevice = circlePeerDevice(
        id = fourthId,
        name = "Old PC",
        key = fourthKey,
        roles = emptyList(),
        presence = SftpRendezvousDevice.PRESENCE_OFFLINE,
        wallClockMs = env.wallClockMs,
        circle = CircleCrypto.record(epoch1, scopeBytes, fourthId, fourthKey.publicKey),
    )
    val fullDirectory = listOf(inviterDevice, joinerDevice, thirdDevice, fourthDevice)

    val thirdStore = InMemoryCircleStore().apply {
        save(
            thirdId,
            CircleMembershipState.strict().link(
                epoch1,
                mapOf(
                    inviterId to env.inviterKey.kem,
                    joinerId to env.joinerKey.kem,
                    fourthId to fourthKey.kem,
                ),
            ),
        )
    }
    val thirdWire = RecordingWireTransport()
    val thirdMembership = CircleMembershipManager(
        circleStore = thirdStore,
        e2eKeyStore = MapKeyStore(mapOf(thirdId to thirdKey)),
        transport = thirdWire,
    )
    thirdMembership.removeMember(
        entry = entry(thirdId),
        targetDeviceId = fourthId,
        directory = fullDirectory,
        nowMs = env.wallClockMs,
        boxId = ROTATION_BOX_ID,
    )
    val boxPut = thirdWire.sent.single { it.type == DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_PUT }
    val rotationBox = CircleQueuedBox(
        boxId = checkNotNull(boxPut.string(DeviceExchangeEnvelope.KEY_BOX_ID)),
        kind = CircleMembershipManager.KIND_SECRET,
        contextRef = EPOCH_TWO.toString(),
        epoch = EPOCH_TWO,
        storedAt = null,
        sourceDeviceId = thirdId,
        box = checkNotNull(boxPut.obj(DeviceExchangeEnvelope.KEY_BOX)),
    )
    return RotationFixture(fullDirectory, thirdDevice, thirdKey, rotationBox)
}

/** The same rotation as sealed by a sender that predates `prevProof`. */
private fun RotationFixture.legacySenderBox(env: TestEnv): CircleQueuedBox {
    val context = E2eSealedBox.circleSecretContext(EPOCH_TWO)
    val joinerSelf = E2eSelf(joinerId, env.joinerKey.toCoreDeviceKey())
    val opened = E2eSealedBox.open(rotationBox.box, context, joinerSelf) { _, _ -> true } as E2eOpenResult.Opened
    val payload = opened.payload.apply { remove("prevProof") }
    val box = E2eSealedBox.seal(
        payload,
        context,
        E2eSelf(thirdId, thirdKey.toCoreDeviceKey()),
        listOf(E2eRecipient(joinerId, env.joinerKey.publicKey)),
    )
    return rotationBox.copy(box = box)
}

@Suppress("LongParameterList")
private fun circlePeerDevice(
    id: String,
    name: String,
    key: E2eDeviceKey,
    roles: List<String>,
    presence: String,
    wallClockMs: Long,
    circle: DeviceExchangeCircleRecord,
) = SftpRendezvousDevice(
    deviceId = id,
    deviceName = name,
    product = "fms-windows",
    productVersion = "1.0",
    platform = "windows",
    roles = roles,
    presence = presence,
    updatedAtMs = wallClockMs,
    writtenAtMs = wallClockMs,
    ttlSeconds = DIR_TTL_SECONDS,
    capabilities = listOf(
        SftpRendezvousDevice.CAPABILITY_E2E_V1,
        SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
    ),
    e2eKem = key.kem,
    circle = circle,
)

private data class RotationFixture(
    val fullDirectory: List<SftpRendezvousDevice>,
    val thirdDevice: SftpRendezvousDevice,
    val thirdKey: E2eDeviceKey,
    val rotationBox: CircleQueuedBox,
)

private fun withFrom(envelope: DeviceExchangeEnvelope, fromDeviceId: String): DeviceExchangeEnvelope =
    DeviceExchangeEnvelope(
        type = envelope.type,
        members = envelope.members.deepCopy().apply { addProperty("fromDeviceId", fromDeviceId) },
    )

private class TestEnv(scope: CoroutineScope) {
    var monotonicClockMs = 1_000_000L
    var wallClockMs = 1_750_000_000_000L

    val inviterEntry = entry(inviterId)
    val joinerEntry = entry(joinerId)

    val inviterKey = E2eDeviceKey.generate()
    val joinerKey = E2eDeviceKey.generate()

    val inviterStore = InMemoryCircleStore()
    val joinerStore = InMemoryCircleStore()
    val joinerNotices = mutableListOf<List<JoinedCircleDeviceNotice>>()

    val inviterKeyStore = MapKeyStore(mapOf(inviterId to inviterKey))
    val joinerKeyStore = MapKeyStore(mapOf(joinerId to joinerKey))

    var directoryDevices = listOf(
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

    val joinerWireTransport = RecordingWireTransport()
    val inviterMembership = CircleMembershipManager(inviterStore, inviterKeyStore, NoOpWireTransport)
    val joinerMembership = CircleMembershipManager(joinerStore, joinerKeyStore, joinerWireTransport)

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
        onDevicesJoined = { joinerNotices += it },
    )
}

private data class SignedPeer(
    val id: String,
    val key: E2eDeviceKey,
    val device: SftpRendezvousDevice,
) {
    fun reSign(identity: CircleIdentity, scopeBytes: ByteArray): SftpRendezvousDevice = device.copy(
        circle = CircleCrypto.record(identity, scopeBytes, id, key.toCoreDeviceKey().publicKey),
    )
}

private fun buildSignedCirclePeer(
    name: String,
    identity: CircleIdentity,
    scopeBytes: ByteArray,
    seed: Int,
    wallClockMs: Long,
): SignedPeer {
    val key = E2eDeviceKey.generate()
    val id = E2eBytes.b64url(ByteArray(16) { (it + seed).toByte() })
    return SignedPeer(
        id = id,
        key = key,
        device = SftpRendezvousDevice(
            deviceId = id,
            deviceName = name,
            product = "fms-windows",
            productVersion = "1.0",
            platform = "windows",
            roles = emptyList(),
            presence = SftpRendezvousDevice.PRESENCE_ONLINE,
            updatedAtMs = wallClockMs,
            writtenAtMs = wallClockMs,
            ttlSeconds = TEST_DIR_TTL_SECONDS,
            capabilities = listOf(
                SftpRendezvousDevice.CAPABILITY_E2E_V1,
                SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
            ),
            e2eKem = key.kem,
            circle = CircleCrypto.record(identity, scopeBytes, id, key.toCoreDeviceKey().publicKey),
        ),
    )
}

private fun directoryEnvelope(devices: List<SftpRendezvousDevice>): DeviceExchangeEnvelope =
    DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_DIRECTORY) {
        add("devices", JsonArray().apply { devices.forEach { add(SftpRendezvousCodec.body(it)) } })
    }

private object NoOpWireTransport : CircleWireTransport {
    override suspend fun send(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) = Unit
}

private class RecordingWireTransport : CircleWireTransport {
    val sent = mutableListOf<DeviceExchangeEnvelope>()
    override suspend fun send(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) {
        sent += envelope
    }
}

private class InMemoryCircleStore : DeviceExchangeCircleStore {
    private val map = LinkedHashMap<String, CircleMembershipState>()
    private val known = LinkedHashMap<String, CircleKnownMembers>()
    override suspend fun existing(deviceId: String): CircleMembershipState? = map[deviceId]
    override suspend fun save(deviceId: String, state: CircleMembershipState): Boolean {
        map[deviceId] = state
        return true
    }
    override suspend fun forget(deviceId: String) {
        map.remove(deviceId)
        known.remove(deviceId)
    }
    override suspend fun knownMembers(deviceId: String): CircleKnownMembers? = known[deviceId]
    override suspend fun saveKnownMembers(deviceId: String, known: CircleKnownMembers): Boolean {
        this.known[deviceId] = known
        return true
    }
    override suspend fun clearKnownMembers(deviceId: String) {
        known.remove(deviceId)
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
    val relayFailures = ArrayDeque<Throwable>()
    var relayAttemptCount = 0
        private set
    var onSendRelayAttempt: ((Int) -> Unit)? = null
    val joinBoxesPut = mutableListOf<DeviceExchangeEnvelope>()
    val queuedBoxes = mutableListOf<CircleQueuedBox>()
    val ackedBoxIds = mutableListOf<String>()
    val recordsPut = mutableListOf<DeviceExchangeCircleRecord?>()

    override suspend fun directory(entry: DeviceExchangeAccountEntry): List<SftpRendezvousDevice> = dirProvider()
    override suspend fun issuePairingCode(entry: DeviceExchangeAccountEntry): DeviceExchangePairingCode =
        DeviceExchangePairingCode(code = "ABCDEFGH", expiresAt = null)
    override suspend fun sendRelay(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) {
        relayAttemptCount++
        onSendRelayAttempt?.invoke(relayAttemptCount)
        relayFailures.removeFirstOrNull()?.let { throw it }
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
