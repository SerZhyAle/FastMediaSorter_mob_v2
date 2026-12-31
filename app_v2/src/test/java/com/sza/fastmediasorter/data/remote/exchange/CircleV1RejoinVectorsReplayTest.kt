package com.sza.fastmediasorter.data.remote.exchange

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleJoinVerdict
import com.sza.core.exchange.circle.CircleLinkCodec
import com.sza.core.exchange.circle.CircleLinkInviter
import com.sza.core.exchange.circle.CircleLinkJoiner
import com.sza.core.exchange.circle.CircleLinkProofs
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.circle.SecretBoxResult
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.e2e.E2eDeviceKey
import com.sza.core.exchange.e2e.E2eOpenFailure
import com.sza.core.exchange.e2e.E2eOpenResult
import com.sza.core.exchange.e2e.E2eRandom
import com.sza.core.exchange.e2e.E2eSealedBox
import com.sza.core.exchange.e2e.E2eSelf
import com.sza.fastmediasorter.data.local.db.ResourceDao
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpRendezvousCodec
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.data.repository.ExchangeE2eRepository
import com.sza.fastmediasorter.data.repository.settings.DeviceExchangeAccountStore
import com.sza.fastmediasorter.data.repository.settings.ExchangeE2eTrustStore
import com.sza.fastmediasorter.domain.exchange.CircleLocalHandoverTransport
import com.sza.fastmediasorter.domain.exchange.CircleLocalHandoverUseCase
import com.sza.fastmediasorter.domain.exchange.CircleLocalSealResult
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverContract
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverRequest
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeCredential
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollResult
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollment
import com.sza.fastmediasorter.domain.model.DeviceExchangePairingCode
import com.sza.fastmediasorter.domain.model.DeviceExchangeWelcome
import com.sza.fastmediasorter.domain.model.ExchangeEndpoint
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.WearCircleAutoJoinRequest
import com.sza.fastmediasorter.domain.model.WearCircleJoinPayload
import com.sza.fastmediasorter.domain.model.WearCircleJoinReasons
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionRepository
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControlRepository
import com.sza.fastmediasorter.domain.repository.WearCircleHandoverDelivery
import com.sza.fastmediasorter.domain.repository.WearCircleHandoverGateway
import com.sza.fastmediasorter.domain.usecase.wear.SendWatchCircleJoinUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey as LegacyE2eDeviceKey

/**
 * Replays `vectors/circle-v1/08-rejoin-after-removal.json` (`DEVICE-EXCHANGE` 1.63 section 82 items `KC`-`KE`,
 * `REMOTE-CONTROL` 0.45 cases `R54`-`R56`) and verifies Rule 1 identity retirement + Rule 2 healing/OOB lift.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CircleV1RejoinVectorsReplayTest {

    private fun loadBytes(name: String): ByteArray = checkNotNull(
        javaClass.classLoader?.getResourceAsStream("device-exchange/circle-v1/$name"),
    ) { "$name missing from test resources" }.use { it.readBytes() }

    private fun load(name: String): JsonObject =
        JsonParser.parseString(loadBytes(name).toString(Charsets.UTF_8)).asJsonObject

    private val devices = load("00-test-devices.json")
    private val suiteBytes = loadBytes("08-rejoin-after-removal.json")
    private val suite = JsonParser.parseString(suiteBytes.toString(Charsets.UTF_8)).asJsonObject

    private fun JsonObject.s(key: String): String = get(key).asString
    private fun JsonObject.o(key: String): JsonObject = getAsJsonObject(key)
    private fun JsonObject.list(key: String): List<JsonObject> = getAsJsonArray(key).map { it.asJsonObject }
    private fun b64(text: String) = CircleCrypto.decode(text)

    private fun device(name: String): JsonObject =
        (devices.list("devices") + suite.list("additionalDevices")).first { it.s("name") == name }

    private fun id(name: String): String = device(name).s("deviceId")
    private fun kem(name: String): String = device(name).o("e2eKey").s("kem")
    private fun privHex(name: String): String = device(name).s("privateKey")
    private fun self(name: String) = E2eSelf(id(name), E2eDeviceKey.fromPrivate(E2eBytes.fromHex(privHex(name))))
    private fun legacyKey(name: String) = LegacyE2eDeviceKey.fromPrivate(E2eBytes.fromHex(privHex(name)))

    private val scope = E2eBytes.utf8(suite.s("scopeBytesUtf8"))
    private val circleId = suite.s("circleId")
    private val epoch1Secret = b64(devices.o("circle").s("epoch1Secret"))
    private val epoch2Secret = b64(suite.s("epoch2Secret"))
    private val epoch3Secret = b64(suite.s("epoch3Secret"))

    @Test
    fun `vendored suite 08 matches catalog SHA-256`() {
        val digest = MessageDigest.getInstance("SHA-256").digest(suiteBytes)
        val hex = digest.joinToString("") { "%02x".format(it) }
        assertEquals(EXPECTED_SUITE_SHA256, hex)
    }

    @Test
    fun `C21 R54 replays fresh identity rejoin surviving subsequent removal while old id gets nothing`() {
        val rejoinedDef = suite.list("additionalDevices").single()
        val rejoinedKey = self("dev-removed-d-rejoined").key
        assertEquals(rejoinedDef.o("e2eKey").s("kem"), rejoinedKey.kem)
        assertEquals(rejoinedDef.s("kemSha256"), E2eBytes.b64url(E2eBytes.sha256(rejoinedKey.publicKey)))

        val c21 = suite.o("rejoinWithFreshIdentity")
        val oldId = c21.s("removedOldDeviceId")
        val freshId = c21.s("rejoinedFreshDeviceId")
        assertNotEquals(oldId, freshId)

        // Epoch 2 removal excludes old D.
        val removal = c21.o("removalRotation")
        val removalBox = removal.o("box")
        assertArrayEquals(b64(removal.s("boxHash")), b64(E2eBytes.b64url(CircleCrypto.boxHash(removalBox))))
        assertEquals(
            E2eOpenResult.Failed(E2eOpenFailure.NO_ENTRY),
            E2eSealedBox.open(removalBox, E2eSealedBox.circleSecretContext(EPOCH_2), self("dev-removed-d")) { _, _ ->
                true
            },
        )
        val phoneBState = CircleMembershipState.strict().link(
            CircleIdentity(circleId, epoch1Secret, EPOCH_1),
            mapOf(id("dev-pc-a") to kem("dev-pc-a"), id("dev-tablet-c") to kem("dev-tablet-c")),
        )
        val phoneBAfter = phoneBState.receive(
            boxId = removal.s("boxId"),
            wireEpoch = EPOCH_2,
            box = removalBox,
            directory = emptyList(),
            scope = scope,
            self = self("dev-phone-b"),
        ) as SecretBoxResult.Adopted
        assertEquals(EPOCH_2, phoneBAfter.state.identity?.epoch)
        assertTrue(oldId in phoneBAfter.state.removedDeviceIds)

        // Explicit FMSLINK1: re-join under fresh identity.
        val rejoin = c21.o("explicitRejoin")
        val link = CircleLinkCodec.decode(rejoin.s("fmslink1"))
        val inviter = self("dev-pc-a")
        val freshSelf = self("dev-removed-d-rejoined")
        val joinProof = CircleLinkProofs.joinProof(
            linkSecret = b64(link.linkSecret),
            linkId = b64(link.linkId),
            scope = scope,
            inviterDeviceId = inviter.deviceId,
            inviterKeyHash = E2eBytes.sha256(inviter.key.publicKey),
            joinerDeviceId = freshSelf.deviceId,
            joinerKem = freshSelf.key.publicKey,
        )
        assertEquals(rejoin.s("joinProof"), E2eBytes.b64url(joinProof))
        val inviterProof = CircleLinkProofs.inviterProof(
            linkSecret = b64(link.linkSecret),
            linkId = b64(link.linkId),
            scope = scope,
            identity = CircleIdentity(circleId, epoch2Secret, EPOCH_2),
            inviterDeviceId = inviter.deviceId,
            inviterKem = inviter.key.publicKey,
            joinerDeviceId = freshSelf.deviceId,
            joinerKem = freshSelf.key.publicKey,
        )
        assertEquals(rejoin.s("inviterProof"), E2eBytes.b64url(inviterProof))
        val joined = checkNotNull(CircleLinkJoiner.open(link, rejoin.o("box"), scope, freshSelf))
        assertEquals(EPOCH_2, joined.identity.epoch)
        assertArrayEquals(epoch2Secret, joined.identity.secret)
        val freshRecord = CircleCrypto.record(joined.identity, scope, freshId, freshSelf.key.publicKey)
        assertEquals(rejoin.o("rejoinedFreshDirectoryCircle").s("tag"), freshRecord.tag)
    }

    @Test
    fun `C21 R54 replays subsequent removal excluding old id while rejoined identity adopts epoch 3`() {
        val c21 = suite.o("rejoinWithFreshIdentity")
        val inviter = self("dev-pc-a")
        val freshSelf = self("dev-removed-d-rejoined")
        val rejoin = c21.o("explicitRejoin")
        val link = CircleLinkCodec.decode(rejoin.s("fmslink1"))
        val joined = checkNotNull(CircleLinkJoiner.open(link, rejoin.o("box"), scope, freshSelf))
        val sub = c21.o("subsequentRemoval")
        val subBox = sub.o("box")
        assertEquals(
            E2eOpenResult.Failed(E2eOpenFailure.NO_ENTRY),
            E2eSealedBox.open(subBox, E2eSealedBox.circleSecretContext(EPOCH_3), self("dev-removed-d")) { _, _ ->
                true
            },
        )
        val freshState = CircleMembershipState.strict().link(
            joined.identity,
            mapOf(inviter.deviceId to inviter.key.kem),
        )
        val freshAfter = freshState.receive(
            boxId = sub.s("boxId"),
            wireEpoch = EPOCH_3,
            box = subBox,
            directory = emptyList(),
            scope = scope,
            self = freshSelf,
        ) as SecretBoxResult.Adopted
        assertEquals(EPOCH_3, freshAfter.state.identity?.epoch)
        assertArrayEquals(epoch3Secret, freshAfter.state.identity?.secret)
        assertTrue(id("dev-tablet-c") in freshAfter.state.removedDeviceIds)
    }

    @Test
    fun `C21 Rule 1 fresh identity on explicit rejoin, revocation, and preserved exceptions`() = runTest {
        val accountStore = DeviceExchangeAccountStore(InMemoryPrefsDataStore())
        val tokens = InMemoryTokenStore()
        val e2eKeys = StaticMutableE2eKeyStore()
        val circleStore = InMemoryCircleStore()
        val client = mockk<DeviceExchangeAccountClient>(relaxed = true)
        val pins = mockk<ExchangeResourcePinStore>(relaxed = true)
        val resourceDao = mockk<ResourceDao>(relaxed = true)
        val enrollment = DeviceExchangeEnrollment("Phone", "2.6.0", listOf("resource-consumer"))
        val welcome = DeviceExchangeWelcome("alice", ENDPOINT, KEEPALIVE_SEC, CIRCLE_FEATURES, "1.0", "member")
        val repo = DeviceExchangeAccountRepository(
            client = client,
            store = accountStore,
            tokens = tokens,
            pins = pins,
            resourceDao = resourceDao,
            e2eKeys = e2eKeys,
            remoteControl = mockk<RemoteControlRepository>(relaxed = true),
            deviceQuestions = mockk<DeviceQuestionRepository>(relaxed = true),
            ioDispatcher = StandardTestDispatcher(testScheduler),
            forgetCircle = { deviceId -> circleStore.forget(deviceId) },
        )
        coEvery { client.enroll(any(), any(), any()) } coAnswers {
            val candidate = firstArg<DeviceExchangeAccountEntry>()
            e2eKeys.keyFor(candidate.deviceId)
            tokens.save(candidate, "tok-${candidate.deviceId}")
            DeviceExchangeEnrollResult.Enrolled(welcome)
        }
        coEvery { client.revokeDevice(any(), any()) } returns Unit

        val ep = ExchangeEndpoint("exchange.example.test", SERVER_PORT)
        val enrolled = repo.enroll(ep, "alice", null, DeviceExchangeCredential.Password("pw"), enrollment)
        assertTrue(enrolled is DeviceExchangeEnrollResult.Enrolled)
        val initial = accountStore.snapshot().single()
        val initialKey = checkNotNull(e2eKeys.existing(initial.deviceId))

        // Exception preserved: normal signed-out re-enroll keeps deviceId and e2eKey (item AT / Q4).
        repo.enroll(ep, "alice", null, DeviceExchangeCredential.Password("pw"), enrollment)
        val afterSignedOut = accountStore.snapshot().single()
        assertEquals(initial.deviceId, afterSignedOut.deviceId)
        assertEquals(initialKey.kem, e2eKeys.existing(afterSignedOut.deviceId)?.kem)

        // Explicit re-join (forceFreshIdentity = true): mints fresh identity, revokes old, keeps NEW token.
        circleStore.save(
            initial.deviceId,
            CircleMembershipState.strict().link(CircleIdentity(circleId, epoch2Secret, EPOCH_2), emptyMap()),
        )
        coEvery { client.requestPairingCode(any()) } returns DeviceExchangePairingCode("ABCDEFGH", null)
        val rotated = checkNotNull(repo.rotateIdentityForRejoin(initial, enrollment))
        assertNotEquals(initial.deviceId, rotated.deviceId)
        assertEquals("tok-${rotated.deviceId}", tokens.token(rotated))
        assertNull(e2eKeys.existing(initial.deviceId))
        assertNull(circleStore.existing(initial.deviceId))
        assertNotEquals(initialKey.kem, e2eKeys.existing(rotated.deviceId)?.kem)
        coVerify(exactly = 1) { client.revokeDevice(any(), initial.deviceId) }

        // Revocation retires key, token, and circle state; subsequent enroll mints fresh identity.
        circleStore.save(
            rotated.deviceId,
            CircleMembershipState.strict().link(CircleIdentity(circleId, epoch2Secret, EPOCH_2), emptyMap()),
        )
        repo.markEntryRevoked(rotated)
        assertNull(tokens.token(rotated))
        assertNull(e2eKeys.existing(rotated.deviceId))
        assertNull(circleStore.existing(rotated.deviceId))
        repo.enroll(ep, "alice", null, DeviceExchangeCredential.Password("pw"), enrollment)
        val rejoined = accountStore.snapshot().single()
        assertNotEquals(rotated.deviceId, rejoined.deviceId)
        assertEquals("tok-${rejoined.deviceId}", tokens.token(rejoined))
    }

    @Test
    fun `C22 R55 replays strict localEpoch healing, OOB inviter lift, and all five negatives`() = runTest {
        val c22 = suite.o("tagVerifiedDirectoryHealing")
        val localId = c22.s("localDeviceId")
        val removedIds = c22.getAsJsonArray("localRemovedDeviceIds").map { it.asString }.toSet()
        val prevIdentity = CircleIdentity(circleId, epoch1Secret, EPOCH_1)
        val localIdentity = CircleIdentity(circleId, epoch2Secret, EPOCH_2)
        val baseState = CircleMembershipState.restore(
            mode = CircleMode.PERSONAL,
            identity = localIdentity,
            trusted = emptyMap(),
            removedDeviceIds = removedIds,
            epochRemovals = removedIds,
            rejectedBoxIds = emptyList(),
            previousIdentity = prevIdentity,
        )

        // Positive: strict localEpoch healing lifts peer, pins trust, updates knownMembers, emits stateChanges.
        val valid = c22.o("validStrictLocalEpochHeal")
        val peer = toRendezvousDevice(valid.o("directoryPeer"))
        val circleStore = InMemoryCircleStore().apply { save(localId, baseState) }
        val trustStore = ExchangeE2eTrustStore(InMemoryPrefsDataStore())
        val validPins = valid.o("pinnedKeys").entrySet().associate { it.key to it.value.asString }
        validPins.forEach { (pid, pk) -> trustStore.pin(localId, pid, pk) }
        val manager = CircleMembershipManager(
            circleStore = circleStore,
            e2eKeyStore = StaticMutableE2eKeyStore(mapOf(localId to legacyKey("dev-pc-a"))),
            transport = RecordingCircleTransport(),
            e2eTrustStore = trustStore,
        )
        val eval = CircleDirectoryHealing.evaluatePeer(
            state = baseState,
            peer = peer,
            scopeBytes = scope,
            selfDeviceId = localId,
            pendingEvictionDeviceIds = emptySet(),
            pinnedTrustKeys = validPins,
        )
        assertEquals(CircleHealVerdict.HEAL, eval.verdict)
        assertEquals(valid.s("reason"), eval.reason)

        val syncResult = manager.syncDirectoryMembers(circleEntry(localId), listOf(peer))
        assertTrue(syncResult.pinnedNew)
        val healedState = checkNotNull(circleStore.existing(localId))
        assertFalse(peer.deviceId in healedState.removedDeviceIds)
        assertEquals(peer.e2eKem, healedState.trusted[peer.deviceId])
        assertEquals(peer.e2eKem, trustStore.trusted(localId)[peer.deviceId])

        // Explicit out-of-band inviter lift opens vector box and clears removed + pendingEviction.
        val oob = c22.o("explicitOobInviterLift")
        val joinerId = oob.s("joinerDeviceId")
        val joinerSelf = self("dev-removed-d")
        val inviterSelf = self("dev-pc-a")
        val inviterRegistry = CircleLinkInviter({ 0L })
        val oobLink = CircleLinkCodec.decode(
            "FMSLINK1:x=exchange.example.test%3A8443&u=alice&c=REJN163B&lid=${oob.s("linkId")}" +
                "&ls=${oob.s("linkSecret")}&inv=${inviterSelf.deviceId}" +
                "&ik=${E2eBytes.b64url(E2eBytes.sha256(inviterSelf.key.publicKey))}&exp=1798632600",
        )
        inviterRegistry.register(oobLink, LINK_TTL_MS)
        val verdict = inviterRegistry.handle(
            linkId = oob.s("linkId"),
            proof = oob.s("joinProof"),
            joinerDeviceId = joinerId,
            joinerKem = joinerSelf.key.kem,
            joinerCapabilities = CIRCLE_CAPABILITIES,
            identity = localIdentity,
            scope = scope,
            self = inviterSelf,
            nowMs = 0L,
        ) as CircleJoinVerdict.Accepted
        assertNotNull(CircleLinkJoiner.open(oobLink, verdict.box, scope, joinerSelf))
        assertNotNull(CircleLinkJoiner.open(oobLink, oob.o("box"), scope, joinerSelf))
        circleStore.save(localId, baseState)
        circleStore.savePendingEvictionDeviceIds(localId, setOf(joinerId))
        manager.clearPendingEviction(localId, joinerId)
        val lifted = baseState.admit(joinerId, joinerSelf.key.kem)
        assertFalse(joinerId in lifted.removedDeviceIds)
        assertTrue(circleStore.pendingEvictionDeviceIds(localId).isEmpty())
    }

    @Test
    fun `C22 R55 refuses all five negative healing and removed-sender cases`() {
        val c22 = suite.o("tagVerifiedDirectoryHealing")
        val localId = c22.s("localDeviceId")
        val removedIds = c22.getAsJsonArray("localRemovedDeviceIds").map { it.asString }.toSet()
        val prevIdentity = CircleIdentity(circleId, epoch1Secret, EPOCH_1)
        val localIdentity = CircleIdentity(circleId, epoch2Secret, EPOCH_2)
        val baseState = CircleMembershipState.restore(
            mode = CircleMode.PERSONAL,
            identity = localIdentity,
            trusted = emptyMap(),
            removedDeviceIds = removedIds,
            epochRemovals = removedIds,
            rejectedBoxIds = emptyList(),
            previousIdentity = prevIdentity,
        )
        val inviterSelf = self("dev-pc-a")
        val negatives = c22.list("negative")
        assertEquals(NEGATIVE_CASE_COUNT, negatives.size)
        negatives.forEach { neg ->
            val name = neg.s("name")
            if (name == "removed-sender-with-valid-prev-proof-still-rejected") {
                val rejected = baseState.receive(
                    boxId = neg.s("boxId"),
                    wireEpoch = EPOCH_3,
                    box = neg.o("box"),
                    directory = emptyList(),
                    scope = scope,
                    self = inviterSelf,
                ) as SecretBoxResult.Rejected
                assertEquals(name, SecretBoxResult.Reason.SENDER_REMOVED, rejected.reason)
                assertTrue(name, neg.s("boxId") in rejected.state.rejectedBoxIds)
            } else {
                val pending = neg.getAsJsonArray("localPendingEvictionDeviceIds").map { it.asString }.toSet()
                val pins = neg.o("pinnedKeys").entrySet().associate { it.key to it.value.asString }
                val negPeer = toRendezvousDevice(neg.o("directoryPeer"))
                val res = CircleDirectoryHealing.evaluatePeer(
                    state = baseState,
                    peer = negPeer,
                    scopeBytes = scope,
                    selfDeviceId = localId,
                    pendingEvictionDeviceIds = pending,
                    pinnedTrustKeys = pins,
                )
                assertNotEquals(name, CircleHealVerdict.HEAL, res.verdict)
                assertEquals(name, neg.s("reason"), res.reason)
            }
        }
    }

    @Test
    fun `C23 R56 silent local handover refuses removed sibling while allowing non-removed offline sibling`() = runTest {
        val c23 = suite.o("silentLocalHandoverRefusesRemoved")
        val removedIds = c23.getAsJsonArray("localRemovedDeviceIds").map { it.asString }.toSet()
        val inviterEntry = circleEntry(id("dev-pc-a"))
        val circleStore = InMemoryCircleStore().apply {
            save(
                inviterEntry.deviceId,
                CircleMembershipState.restore(
                    mode = CircleMode.PERSONAL,
                    identity = CircleIdentity(circleId, epoch2Secret, EPOCH_2),
                    trusted = emptyMap(),
                    removedDeviceIds = removedIds,
                ),
            )
        }
        val keys = StaticMutableE2eKeyStore(mapOf(inviterEntry.deviceId to legacyKey("dev-pc-a")))
        val useCase = CircleLocalHandoverUseCase(
            circleStore = circleStore,
            e2eKeyStore = keys,
            circleMembership = CircleMembershipManager(circleStore, keys, RecordingCircleTransport()),
            transport = NoopHandoverTransport(),
            notifier = null,
            accountsProvider = { listOf(inviterEntry) },
            nowMs = { 0L },
        )

        val refusedReqObj = c23.o("removedSiblingRefused").o("request")
        val refusedReq = CircleLocalHandoverRequest(
            formatVersion = CircleLocalHandoverContract.FORMAT_VERSION_V1,
            joinerDeviceId = refusedReqObj.s("deviceId"),
            joinerE2eKey = refusedReqObj.s("e2eKem"),
            joinerDisplayName = "Removed Sibling",
            joinerCapabilities = refusedReqObj.getAsJsonArray("capabilities").map { it.asString },
            repair = refusedReqObj.get("repair").asBoolean,
        )
        assertEquals(
            CircleLocalSealResult.Refused(c23.o("removedSiblingRefused").o("expectedReply").s("error")),
            useCase.sealForCaller(inviterEntry, refusedReq, "StreamsPlayer"),
        )

        val allowedReqObj = c23.o("nonRemovedOfflineSiblingAllowed").o("request")
        val allowedReq = CircleLocalHandoverRequest(
            formatVersion = CircleLocalHandoverContract.FORMAT_VERSION_V1,
            joinerDeviceId = allowedReqObj.s("deviceId"),
            joinerE2eKey = allowedReqObj.s("e2eKem"),
            joinerDisplayName = "Offline Sibling",
            joinerCapabilities = allowedReqObj.getAsJsonArray("capabilities").map { it.asString },
            repair = allowedReqObj.get("repair").asBoolean,
        )
        assertTrue(useCase.sealForCaller(inviterEntry, allowedReq, "StreamsPlayer") is CircleLocalSealResult.Sealed)
    }

    @Test
    fun `watch silent auto-join refuses removed watch while explicit handover lifts and clears pending`() = runTest {
        val phoneEntry = circleEntry(id("dev-pc-a"))
        val watchId = id("dev-removed-d")
        val watchKem = kem("dev-removed-d")
        val circleStore = InMemoryCircleStore().apply {
            save(
                phoneEntry.deviceId,
                CircleMembershipState.restore(
                    mode = CircleMode.PERSONAL,
                    identity = CircleIdentity(circleId, epoch2Secret, EPOCH_2),
                    trusted = emptyMap(),
                    removedDeviceIds = setOf(watchId),
                ),
            )
            savePendingEvictionDeviceIds(phoneEntry.deviceId, setOf(watchId))
        }
        val accounts = mockk<DeviceExchangeAccountRepository> {
            every { entries } returns MutableStateFlow(listOf(phoneEntry))
        }
        val gateway = object : WearCircleHandoverGateway {
            override suspend fun isSupported(): Boolean = true
            override suspend fun sendCircleJoin(
                nodeId: String,
                payload: WearCircleJoinPayload,
            ): WearCircleHandoverDelivery = WearCircleHandoverDelivery.Sent
        }
        val useCase = SendWatchCircleJoinUseCase(
            circleStore = circleStore,
            e2eKeyStore = StaticMutableE2eKeyStore(mapOf(phoneEntry.deviceId to legacyKey("dev-pc-a"))),
            e2eRepository = mockk<ExchangeE2eRepository>(relaxed = true),
            accounts = accounts,
            gateway = gateway,
            nowMs = { 0L },
            random = E2eRandom.secure,
        )

        val autoResult = useCase.handleAutoJoinRequest(
            "node-1",
            WearCircleAutoJoinRequest(
                requestId = "req-1",
                entryIdentity = phoneEntry.identity,
                watchDeviceId = watchId,
                watchE2eKem = watchKem,
            ),
        )
        assertEquals(WearCircleHandoverDelivery.Failed(WearCircleJoinReasons.REMOVED), autoResult)
        assertTrue(watchId in checkNotNull(circleStore.existing(phoneEntry.deviceId)).removedDeviceIds)

        val explicitResult = useCase.deliverToWatch(phoneEntry, "node-1", watchId, watchKem)
        assertEquals(WearCircleHandoverDelivery.Sent, explicitResult)
        assertFalse(watchId in checkNotNull(circleStore.existing(phoneEntry.deviceId)).removedDeviceIds)
        assertFalse(watchId in circleStore.pendingEvictionDeviceIds(phoneEntry.deviceId))
    }

    @Test
    fun `undo same device join retires local E2E key and calls retireOwnIdentity`() = runTest {
        val joinerEntry = circleEntry(id("dev-removed-d-rejoined"))
        val inviterEntry = circleEntry(id("dev-pc-a"))
        val circleStore = InMemoryCircleStore().apply {
            save(
                joinerEntry.deviceId,
                CircleMembershipState.strict().link(
                    CircleIdentity(circleId, epoch2Secret, EPOCH_2),
                    mapOf(inviterEntry.deviceId to kem("dev-pc-a")),
                ),
            )
        }
        val keys = StaticMutableE2eKeyStore(mapOf(joinerEntry.deviceId to legacyKey("dev-removed-d-rejoined")))
        val transport = NoopHandoverTransport()
        val useCase = CircleLocalHandoverUseCase(
            circleStore = circleStore,
            e2eKeyStore = keys,
            circleMembership = CircleMembershipManager(circleStore, keys, RecordingCircleTransport()),
            transport = transport,
            notifier = null,
            accountsProvider = { listOf(joinerEntry) },
            nowMs = { 0L },
        )
        useCase.undoSameDeviceJoin(joinerEntry, joinerEntry.deviceId, emptyList())
        assertNull(circleStore.existing(joinerEntry.deviceId))
        assertNull(keys.existing(joinerEntry.deviceId))
        assertEquals(listOf(joinerEntry.deviceId), transport.retiredIds)
    }

    private fun circleEntry(deviceId: String) = DeviceExchangeAccountEntry(
        host = "exchange.example.test",
        port = SERVER_PORT,
        login = "alice",
        deviceId = deviceId,
        pinnedCertificate = null,
        publicEndpoint = ENDPOINT,
        features = CIRCLE_FEATURES,
        accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
    )

    private fun toRendezvousDevice(obj: JsonObject): SftpRendezvousDevice {
        val circleObj = obj.get("circle")?.takeIf { !it.isJsonNull }?.asJsonObject
        return SftpRendezvousDevice(
            deviceId = obj.s("deviceId"),
            deviceName = obj.s("name"),
            product = SftpRendezvousDevice.PRODUCT_FMS_ANDROID,
            productVersion = null,
            platform = SftpRendezvousDevice.PLATFORM_ANDROID,
            roles = emptyList(),
            presence = if (obj.get("online")?.asBoolean == true) {
                SftpRendezvousDevice.PRESENCE_ONLINE
            } else {
                SftpRendezvousDevice.PRESENCE_OFFLINE
            },
            updatedAtMs = 0L,
            writtenAtMs = 0L,
            ttlSeconds = DEFAULT_TTL,
            capabilities = obj.getAsJsonArray("capabilities").map { it.asString },
            e2eKem = obj.o("e2eKey").s("kem"),
            circle = circleObj?.let(SftpRendezvousCodec::decodeCircle),
        )
    }

    private class InMemoryCircleStore : DeviceExchangeCircleStore {
        private val states = LinkedHashMap<String, CircleMembershipState>()
        private val pending = LinkedHashMap<String, Set<String>>()
        override suspend fun existing(deviceId: String): CircleMembershipState? = states[deviceId]
        override suspend fun save(deviceId: String, state: CircleMembershipState): Boolean {
            states[deviceId] = state
            return true
        }
        override suspend fun forget(deviceId: String) {
            states.remove(deviceId)
            pending.remove(deviceId)
        }
        override suspend fun pendingEvictionDeviceIds(deviceId: String): Set<String> = pending[deviceId].orEmpty()
        override suspend fun savePendingEvictionDeviceIds(deviceId: String, deviceIds: Set<String>): Boolean {
            if (deviceIds.isEmpty()) pending.remove(deviceId) else pending[deviceId] = deviceIds
            return true
        }
    }

    private class StaticMutableE2eKeyStore(
        initial: Map<String, LegacyE2eDeviceKey> = emptyMap(),
    ) : DeviceExchangeE2eKeyStore {
        private val keys = LinkedHashMap(initial)
        override suspend fun keyFor(deviceId: String): LegacyE2eDeviceKey? =
            keys.getOrPut(deviceId) { LegacyE2eDeviceKey.generate() }
        override suspend fun existing(deviceId: String): LegacyE2eDeviceKey? = keys[deviceId]
        override suspend fun forget(deviceId: String) {
            keys.remove(deviceId)
        }
    }

    private class InMemoryTokenStore : DeviceExchangeTokenStore {
        private val map = LinkedHashMap<String, String>()
        override suspend fun token(entry: DeviceExchangeAccountEntry): String? = map[entry.identity]
        override suspend fun save(entry: DeviceExchangeAccountEntry, token: String): Boolean {
            map[entry.identity] = token
            return true
        }
        override suspend fun forget(entry: DeviceExchangeAccountEntry) {
            map.remove(entry.identity)
        }
    }

    private class InMemoryPrefsDataStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(state.value).also { state.value = it }
    }

    private class RecordingCircleTransport : CircleWireTransport {
        override suspend fun send(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) = Unit
    }

    private class NoopHandoverTransport : CircleLocalHandoverTransport {
        val retiredIds = mutableListOf<String>()
        override suspend fun putCircleRecord(entry: DeviceExchangeAccountEntry, record: DeviceExchangeCircleRecord?) =
            Unit
        override suspend fun putCircleBox(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) = Unit
        override suspend fun revokeDevice(entry: DeviceExchangeAccountEntry, deviceId: String) = Unit
        override suspend fun requestPairingCode(entry: DeviceExchangeAccountEntry): DeviceExchangePairingCode =
            DeviceExchangePairingCode("ABCDEFGH", null)
        override suspend fun listDirectory(entry: DeviceExchangeAccountEntry): DeviceExchangeDirectory? = null
        override suspend fun enrollWithPreGeneratedKey(
            endpoint: ExchangeEndpoint,
            login: String,
            pairingCode: String,
            certificateFingerprint: String?,
            fixedDeviceId: String,
        ): DeviceExchangeEnrollResult = DeviceExchangeEnrollResult.Refused("unused")
        override suspend fun removeAccountEntry(entry: DeviceExchangeAccountEntry) = Unit
        override suspend fun retireOwnIdentity(entry: DeviceExchangeAccountEntry) {
            retiredIds += entry.deviceId
        }
    }

    private companion object {
        const val EXPECTED_SUITE_SHA256 = "dfa36dec0d1b7ff9c0c2903aa8f2abb2e0a5afb749c5fd79dbdd606a4552d3cf"
        const val SERVER_PORT = 8443
        const val ENDPOINT = "exchange.example.test:8443"
        const val DEFAULT_TTL = 60L
        const val KEEPALIVE_SEC = 30
        const val LINK_TTL_MS = 600_000L
        const val EPOCH_1 = 1L
        const val EPOCH_2 = 2L
        const val EPOCH_3 = 3L
        const val NEGATIVE_CASE_COUNT = 5
        val CIRCLE_FEATURES = listOf(
            DeviceExchangeAccountEntry.FEATURE_SEALED,
            DeviceExchangeAccountEntry.FEATURE_CIRCLE,
        )
        val CIRCLE_CAPABILITIES = listOf(
            SftpRendezvousDevice.CAPABILITY_E2E_V1,
            SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
        )
    }
}
