package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleFrames
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleJoinVerdict
import com.sza.core.exchange.circle.CircleLinkCodec
import com.sza.core.exchange.circle.CircleLinkFormatException
import com.sza.core.exchange.circle.CircleLinkInviter
import com.sza.core.exchange.circle.CircleLinkJoiner
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.circle.CircleSas
import com.sza.core.exchange.circle.CircleSasApprover
import com.sza.core.exchange.circle.CircleSasJoiner
import com.sza.core.exchange.circle.CircleSasReveal
import com.sza.core.exchange.circle.CircleSasStart
import com.sza.core.exchange.circle.SecretBoxResult
import com.sza.core.exchange.circle.passwordChangeEnvelope
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.e2e.E2eDeviceKey
import com.sza.core.exchange.e2e.E2eOpenFailure
import com.sza.core.exchange.e2e.E2eOpenResult
import com.sza.core.exchange.e2e.E2eRandom
import com.sza.core.exchange.e2e.E2eSealedBox
import com.sza.core.exchange.e2e.E2eSelf
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpRendezvousCodec
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey as LegacyE2eDeviceKey

/**
 * Replays the catalog rung-1 conformance suites `vectors/circle-v1/00`..`05` (DEVICE-EXCHANGE 1.43 section 67)
 * through `app_v2` wire types ([DeviceExchangeEnvelope], [SftpRendezvousCodec], [CircleMembershipManager]) and
 * `com.sza.core.exchange.circle.*`.
 */
class CircleV1VectorsReplayTest {

    private fun load(name: String): JsonObject = checkNotNull(
        javaClass.classLoader?.getResourceAsStream("device-exchange/circle-v1/$name"),
    ) { "$name missing from test resources" }.use {
        JsonParser.parseString(it.readBytes().toString(Charsets.UTF_8)).asJsonObject
    }

    private val devices = load("00-test-devices.json")
    private val tags = load("01-membership-tag.json")
    private val join = load("02-join-box-link.json")
    private val rotation = load("03-secret-rotation.json")
    private val sas = load("04-sas-commitment.json")
    private val password = load("05-password-change-keep-devices.json")

    private fun JsonObject.s(key: String): String = get(key).asString
    private fun JsonObject.o(key: String): JsonObject = getAsJsonObject(key)
    private fun JsonObject.list(key: String): List<JsonObject> = getAsJsonArray(key).map { it.asJsonObject }
    private fun b64(text: String) = CircleCrypto.decode(text)
    private fun frameJson(envelope: DeviceExchangeEnvelope): JsonObject =
        JsonParser.parseString(envelope.encode()).asJsonObject

    private fun device(name: String): JsonObject = devices.list("devices").first { it.s("name") == name }
    private fun id(name: String): String = device(name).s("deviceId")
    private fun kem(name: String): String = device(name).o("e2eKey").s("kem")
    private fun privHex(name: String): String = device(name).s("privateKey")
    private fun self(name: String) = E2eSelf(id(name), E2eDeviceKey.fromPrivate(E2eBytes.fromHex(privHex(name))))
    private fun legacyKey(name: String) = LegacyE2eDeviceKey.fromPrivate(E2eBytes.fromHex(privHex(name)))

    private val scope = E2eBytes.utf8(devices.o("scope").o("server").s("scopeBytesUtf8"))
    private val circleId = devices.o("circle").s("id")

    private fun identity(secretField: String, epoch: Long) =
        CircleIdentity(circleId, b64(devices.o("circle").s(secretField)), epoch)

    private fun linkedMember(receiverEpoch: CircleIdentity, vararg peerNames: String) =
        CircleMembershipState.strict().link(receiverEpoch, peerNames.associate { id(it) to kem(it) })

    private fun circleEntry(deviceName: String) = DeviceExchangeAccountEntry(
        host = "Exchange.Example.Test",
        port = SERVER_PORT,
        login = "Alice",
        deviceId = id(deviceName),
        pinnedCertificate = null,
        publicEndpoint = "Exchange.Example.Test:8443",
        features = listOf(DeviceExchangeAccountEntry.FEATURE_SEALED, DeviceExchangeAccountEntry.FEATURE_CIRCLE),
        accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
    )

    @Test
    fun `suite 00 verifies test keys and canonical server and drive scopes`() {
        devices.list("devices").forEach { item ->
            val key = self(item.s("name")).key
            assertEquals(item.o("e2eKey").s("kem"), key.kem)
            assertEquals(item.s("kemSha256"), E2eBytes.b64url(E2eBytes.sha256(key.publicKey)))
        }
        val manager = CircleMembershipManager(
            circleStore = InMemoryCircleStore(),
            e2eKeyStore = StaticE2eKeyStore(emptyMap()),
            transport = RecordingCircleTransport(),
        )
        assertArrayEquals(scope, manager.serverScope(circleEntry("dev-pc-a")))
        assertEquals(devices.o("scope").o("drive").s("scopeBytesHex"), E2eBytes.hex(CircleCrypto.driveScope()))
    }

    @Test
    fun `suite 01 replays valid and negative membership tag vectors through app_v2 codec and verifier`() {
        val cases = tags.entrySet().flatMap { (_, value) ->
            when {
                value.isJsonArray -> value.asJsonArray.filter { it.isJsonObject }.map { it.asJsonObject }
                value.isJsonObject -> listOf(value.asJsonObject)
                else -> emptyList()
            }
        }.filter { it.has("expected") && it.has("circle") }
        assertTrue(cases.size >= MIN_TAG_CASES)
        val manager = CircleMembershipManager(
            circleStore = InMemoryCircleStore(),
            e2eKeyStore = StaticE2eKeyStore(emptyMap()),
            transport = RecordingCircleTransport(),
        )
        cases.forEach { case ->
            val recordJson = case.o("circle")
            val circleRecord = checkNotNull(SftpRendezvousCodec.decodeCircle(recordJson))
            val localIdentity = CircleIdentity(circleId, b64(case.s("circleSecret")), case.get("localEpoch").asLong)
            val state = CircleMembershipState.strict().link(localIdentity, emptyMap())
            val peerDevice = SftpRendezvousDevice(
                deviceId = case.s("deviceId"),
                deviceName = case.s("name"),
                product = SftpRendezvousDevice.PRODUCT_FMS_ANDROID,
                productVersion = null,
                platform = SftpRendezvousDevice.PLATFORM_ANDROID,
                roles = emptyList(),
                presence = SftpRendezvousDevice.PRESENCE_ONLINE,
                updatedAtMs = 0L,
                writtenAtMs = 0L,
                ttlSeconds = DEFAULT_TTL,
                capabilities = case.getAsJsonArray("capabilities").map { it.asString },
                e2eKem = case.s("kem"),
                circle = circleRecord,
            )
            val verified = manager.isVerifiedMember(state, peerDevice, E2eBytes.utf8(case.s("scopeBytesUtf8")))
            assertEquals(case.s("name"), case.s("expected") == "ACCEPT", verified)
        }
        // Server-injected device lacking circle record is strictly rejected.
        val serverInjected = SftpRendezvousDevice(
            deviceId = id("dev-rogue-server"),
            deviceName = "Rogue",
            product = SftpRendezvousDevice.PRODUCT_FMS_ANDROID,
            productVersion = null,
            platform = SftpRendezvousDevice.PLATFORM_ANDROID,
            roles = emptyList(),
            presence = SftpRendezvousDevice.PRESENCE_ONLINE,
            updatedAtMs = 0L,
            writtenAtMs = 0L,
            ttlSeconds = DEFAULT_TTL,
            capabilities = listOf(SftpRendezvousDevice.CAPABILITY_E2E_V1, SftpRendezvousDevice.CAPABILITY_CIRCLE_V1),
            e2eKem = kem("dev-rogue-server"),
            circle = null,
        )
        val state = CircleMembershipState.strict().link(identity("epoch1Secret", 1L), emptyMap())
        assertFalse(manager.isVerifiedMember(state, serverInjected, scope))
    }

    @Test
    fun `suite 02 replays FMSLINK1 join proofs, boxes, and negative cases`() {
        val valid = join.o("valid")
        val link = CircleLinkCodec.decode(valid.s("fmslink"))
        assertEquals(valid.s("fmslink"), CircleLinkCodec.encode(link))
        assertFalse(link.isExpired(valid.get("nowUnix").asLong))

        val joiner = self("dev-phone-b")
        val inviter = self("dev-pc-a")
        val joinReqEnvelope = CircleLinkJoiner.request(link, scope, joiner).toAppEnvelope()
        assertEquals(valid.o("circleJoinRequestFrame"), frameJson(joinReqEnvelope))
        assertTrue(joinReqEnvelope.isKnown)

        val wireBoxPut = valid.o("circleBoxPutFrame")
        val box = wireBoxPut.o("box")
        assertTrue(DeviceExchangeFrameCodec.fitsCircleBoxBound(box))
        val joined = checkNotNull(CircleLinkJoiner.open(link, box, scope, joiner))
        assertEquals(1L, joined.identity.epoch)
        assertArrayEquals(identity("epoch1Secret", 1L).secret, joined.identity.secret)
        assertEquals(kem("dev-pc-a"), joined.senderKem)
        assertEquals(
            wireBoxPut,
            frameJson(
                CircleFrames.joinBoxPut(wireBoxPut.s("boxId"), link.linkId, joiner.deviceId, box).toAppEnvelope(),
            ),
        )

        var clock = 0L
        val inviterRegistry = CircleLinkInviter({ clock })
        inviterRegistry.register(link, LINK_TTL_MS)
        val accepted = inviterRegistry.handle(
            link.linkId,
            valid.s("joinProof"),
            joiner.deviceId,
            joiner.key.kem,
            CIRCLE_CAPABILITIES,
            identity("epoch1Secret", 1L),
            scope,
            inviter,
            0L,
        ) as CircleJoinVerdict.Accepted
        assertNotNull(CircleLinkJoiner.open(link, accepted.box, scope, joiner))
        val replay = inviterRegistry.handle(
            link.linkId,
            valid.s("joinProof"),
            joiner.deviceId,
            joiner.key.kem,
            CIRCLE_CAPABILITIES,
            identity("epoch1Secret", 1L),
            scope,
            inviter,
            0L,
        ) as CircleJoinVerdict.Rejected
        assertEquals(CircleJoinVerdict.Reason.CONSUMED, replay.reason)

        val negative = join.list("negative").associateBy { it.s("name") }
        val expired = negative.getValue("expired-link")
        assertTrue(CircleLinkCodec.decode(expired.s("fmslink")).isExpired(expired.get("nowUnix").asLong))

        val tampered = negative.getValue("tampered-link-secret")
        val burnInviter = CircleLinkInviter({ clock })
        burnInviter.register(link, LINK_TTL_MS)
        repeat(MAX_LINK_ATTEMPTS) { attempt ->
            val verdict = burnInviter.handle(
                link.linkId,
                tampered.s("joinProof"),
                joiner.deviceId,
                joiner.key.kem,
                CIRCLE_CAPABILITIES,
                identity("epoch1Secret", 1L),
                scope,
                inviter,
                0L,
            ) as CircleJoinVerdict.Rejected
            val expectedReason = if (attempt == MAX_LINK_ATTEMPTS - 1) {
                CircleJoinVerdict.Reason.BURNED
            } else {
                CircleJoinVerdict.Reason.PROOF_MISMATCH
            }
            assertEquals(expectedReason, verdict.reason)
        }
        assertNull(CircleLinkJoiner.open(link, negative.getValue("wrong-from-key").o("replacedBox"), scope, joiner))
        val unsupported = runCatching { CircleLinkCodec.decode("FMSLINK2:lid=abc") }.exceptionOrNull()
        assertTrue((unsupported as CircleLinkFormatException).unsupportedVersion)
    }

    @Test
    fun `suite 03 replays rotation, boxHash tie-breaker, and concurrent removal union convergence`() = runTest {
        val valid = rotation.o("valid")
        val validBox = valid.o("circleBoxPutFrame").o("box")
        assertEquals(valid.s("boxHash"), E2eBytes.hex(CircleCrypto.boxHash(validBox)))

        val tablet = self("dev-tablet-c")
        val start = linkedMember(identity("epoch1Secret", 1L), "dev-pc-a", "dev-phone-b", "dev-removed-d")
        val adopted = start.receive(valid.s("boxId"), EPOCH_TWO, validBox, tablet) as SecretBoxResult.Adopted
        assertArrayEquals(identity("epoch2SecretA", EPOCH_TWO).secret, adopted.state.identity?.secret)
        assertFalse(adopted.state.isMember(id("dev-removed-d"), kem("dev-removed-d")))
        assertEquals(
            E2eOpenResult.Failed(E2eOpenFailure.NO_ENTRY),
            E2eSealedBox.open(validBox, "circle-secret:2", self("dev-removed-d")) { _, _ -> true },
        )

        val (higher, equal) = rotation.list("tieBreakers")
        val epoch3 = higher.o("epoch3")
        val adoptedEpoch3 = adopted.state.receive(
            epoch3.s("boxId"),
            EPOCH_THREE,
            epoch3.o("box"),
            tablet,
        ) as SecretBoxResult.Adopted
        assertArrayEquals(identity("epoch3Secret", EPOCH_THREE).secret, adoptedEpoch3.state.identity?.secret)

        val candidateA = equal.o("candidateA")
        val candidateB = equal.o("candidateB")
        assertEquals(candidateA.s("boxHash"), E2eBytes.hex(CircleCrypto.boxHash(candidateA.o("boxWithReversedKeys"))))
        assertEquals(candidateB.s("boxHash"), E2eBytes.hex(CircleCrypto.boxHash(candidateB.o("box"))))
        assertTrue(candidateA.s("boxHash") < candidateB.s("boxHash"))
        verifyConcurrentRemovalUnionConvergence(candidateA, candidateB)
        verifyNegativeRotationCases()
    }

    private suspend fun verifyConcurrentRemovalUnionConvergence(
        candidateA: JsonObject,
        candidateB: JsonObject,
    ) {
        val ownBState = CircleMembershipState.restore(
            mode = CircleMode.PERSONAL,
            identity = CircleIdentity(
                circleId = circleId,
                secret = identity("epoch2SecretB", EPOCH_TWO).secret,
                epoch = EPOCH_TWO,
                epochBoxHash = CircleCrypto.boxHash(candidateB.o("box")),
            ),
            trusted = mapOf(id("dev-pc-a") to kem("dev-pc-a"), id("dev-removed-d") to kem("dev-removed-d")),
            removedDeviceIds = setOf(id("dev-phone-b")),
            epochRemovals = setOf(id("dev-phone-b")),
        )
        val circleStore = InMemoryCircleStore().apply { save(id("dev-tablet-c"), ownBState) }
        val transport = RecordingCircleTransport()
        val manager = CircleMembershipManager(
            circleStore = circleStore,
            e2eKeyStore = StaticE2eKeyStore(mapOf(id("dev-tablet-c") to legacyKey("dev-tablet-c"))),
            transport = transport,
        )
        val queueEnvelope = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_QUEUE) {
            add(
                DeviceExchangeEnvelope.KEY_RECORDS,
                JsonArray().apply {
                    add(
                        JsonObject().apply {
                            addProperty(DeviceExchangeEnvelope.KEY_BOX_ID, candidateA.s("boxId"))
                            addProperty(DeviceExchangeEnvelope.KEY_KIND, CircleMembershipManager.KIND_SECRET)
                            addProperty(DeviceExchangeEnvelope.KEY_CONTEXT_REF, "2")
                            addProperty(DeviceExchangeEnvelope.KEY_EPOCH, EPOCH_TWO)
                            add(DeviceExchangeEnvelope.KEY_BOX, candidateA.o("box"))
                        },
                    )
                },
            )
            addProperty(DeviceExchangeEnvelope.KEY_MORE, false)
        }
        val queued = CircleMembershipManager.parseQueuedBoxes(queueEnvelope)
        val outcome = manager.processSecretBoxes(
            entry = circleEntry("dev-tablet-c"),
            boxes = queued,
            nowMs = 0L,
            followUpBoxIdProvider = { "5a4cDmnkR2GAzb5-sMZ-Qg" },
        )

        assertEquals(1, outcome.adoptedCount)
        assertTrue(outcome.followUpRotated)
        assertEquals(EPOCH_THREE, outcome.state.identity?.epoch)
        assertEquals(setOf(id("dev-phone-b"), id("dev-removed-d")), outcome.state.removedDeviceIds)
        assertEquals(
            listOf(
                DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_ACK,
                DeviceExchangeEnvelope.TYPE_CIRCLE_RECORD_PUT,
                DeviceExchangeEnvelope.TYPE_REVOKE,
                DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_PUT,
                DeviceExchangeEnvelope.TYPE_CIRCLE_RECORD_PUT,
            ),
            transport.sent.map { it.type },
        )
    }

    private suspend fun verifyNegativeRotationCases() {
        val negCases = rotation.list("negative").associateBy { it.s("name") }
        val negStore = InMemoryCircleStore().apply {
            save(
                id("dev-tablet-c"),
                CircleMembershipState.restore(
                    mode = CircleMode.PERSONAL,
                    identity = identity("epoch2SecretA", EPOCH_TWO),
                    trusted = mapOf(id("dev-pc-a") to kem("dev-pc-a")),
                    removedDeviceIds = setOf(id("dev-removed-d")),
                ),
            )
        }
        val negTransport = RecordingCircleTransport()
        val negManager = CircleMembershipManager(
            circleStore = negStore,
            e2eKeyStore = StaticE2eKeyStore(mapOf(id("dev-tablet-c") to legacyKey("dev-tablet-c"))),
            transport = negTransport,
        )
        val badBoxes = listOf(
            CircleQueuedBox(
                "bad-removed",
                "secret",
                "3",
                EPOCH_THREE,
                null,
                null,
                negCases.getValue("box-from-removed-device").o("box"),
            ),
            CircleQueuedBox(
                "bad-nonmember",
                "secret",
                "3",
                EPOCH_THREE,
                null,
                null,
                negCases.getValue("box-from-non-member").o("box"),
            ),
            CircleQueuedBox(
                "bad-replay",
                "secret",
                "1",
                1L,
                null,
                null,
                negCases.getValue("old-epoch-replay").o("box"),
            ),
        )
        val negOutcome = negManager.processSecretBoxes(circleEntry("dev-tablet-c"), badBoxes, 0L)
        assertEquals(0, negOutcome.adoptedCount)
        assertEquals(BAD_BOX_COUNT, negOutcome.rejectedCount)
        assertTrue(negTransport.sent.isEmpty())
    }

    @Test
    fun `suite 04 replays SAS commit-before-reveal, 6-digit code, cooldown, and mismatch abort`() {
        val valid = sas.o("valid")
        val frames = valid.o("frames")
        val phone = self("dev-phone-b")
        val pc = self("dev-pc-a")
        val sessionBytes = b64(valid.s("sessionId"))
        var clock = 0L

        val joiner = CircleSasJoiner(
            pc.deviceId,
            scope,
            phone,
            { clock },
            sessionIdBytes = sessionBytes,
            nonceB = b64(valid.s("nonceB")),
        )
        val startEnv = joiner.start().toAppEnvelope()
        assertEquals(frames.o("start"), frameJson(startEnv))
        val revealEnv = checkNotNull(
            joiner.onAccept(pc.deviceId, joiner.sessionId, valid.s("nonceA"), pc.key.kem, CIRCLE_CAPABILITIES),
        ).toAppEnvelope()
        assertEquals(frames.o("reveal"), frameJson(revealEnv))
        assertNull(joiner.onAccept(pc.deviceId, joiner.sessionId, valid.s("nonceA"), pc.key.kem, CIRCLE_CAPABILITIES))
        assertEquals(valid.s("sasCode"), joiner.code)
        assertEquals(1L, joiner.open(frames.o("boxPut").o("box"))?.identity?.epoch)

        val nonceA = b64(valid.s("nonceA"))
        val stubRandom = E2eRandom { len -> if (len == nonceA.size) nonceA else E2eRandom.secure.next(len) }
        val approver = CircleSasApprover(scope, pc, { clock }, stubRandom)
        val accept = approver.onStart(
            phone.deviceId,
            joiner.sessionId,
            valid.s("commitB"),
            phone.key.kem,
            CIRCLE_CAPABILITIES,
        ) as CircleSasStart.Accept
        assertEquals(frames.o("accept"), frameJson(accept.frame.toAppEnvelope()))
        val confirm = approver.onReveal(phone.deviceId, joiner.sessionId, valid.s("nonceB")) as CircleSasReveal.Confirm
        assertEquals(valid.s("sasCode"), confirm.code)
        assertNotNull(joiner.open(checkNotNull(approver.confirm(joiner.sessionId, identity("epoch1Secret", 1L), 0L))))

        val negative = sas.list("negative").associateBy { it.s("name") }
        val mismatch = negative.getValue("mismatched-commitment")
        val abortApprover = CircleSasApprover(scope, pc, { clock }, stubRandom)
        abortApprover.onStart(
            phone.deviceId,
            joiner.sessionId,
            mismatch.s("commitB"),
            phone.key.kem,
            CIRCLE_CAPABILITIES,
        )
        val abort = abortApprover.onReveal(phone.deviceId, joiner.sessionId, mismatch.s("revealedNonceB"))
            as CircleSasReveal.Abort
        assertEquals(mismatch.o("abortFrame"), frameJson(abort.frame.toAppEnvelope()))

        val alteredApprover = negative.getValue("altered-approver-key")
        val digestApprover = CircleSas.digest(
            sessionBytes,
            scope,
            pc.deviceId,
            b64(alteredApprover.s("alteredApproverKem")),
            phone.deviceId,
            phone.key.publicKey,
            nonceA,
            b64(valid.s("nonceB")),
        )
        assertEquals(alteredApprover.s("recomputedSasCode"), CircleSas.code(digestApprover))

        val alteredJoiner = negative.getValue("altered-joiner-key")
        val digestJoiner = CircleSas.digest(
            sessionBytes,
            scope,
            pc.deviceId,
            pc.key.publicKey,
            phone.deviceId,
            b64(alteredJoiner.s("alteredJoinerKem")),
            nonceA,
            b64(valid.s("nonceB")),
        )
        assertEquals(alteredJoiner.s("recomputedSasCode"), CircleSas.code(digestJoiner))
    }

    @Test
    fun `suite 05 replays password-change keepDevices and preserves circle tag`() {
        val cases = password.list("cases")
        assertEquals(PASSWORD_CASE_COUNT, cases.size)
        cases.forEach { case ->
            val request = case.o("request")
            val keep = request.get("keepDevices")?.asBoolean
            val appEnvelope = passwordChangeEnvelope(
                request.s("oldPassword"),
                request.s("newPassword"),
                keep,
            ).toAppEnvelope()
            val encoded = frameJson(appEnvelope)
            assertEquals(request.get("keepDevices"), encoded.get("keepDevices"))
            assertEquals(request.s("newPassword"), encoded.s("newPassword"))
            assertEquals(keep == true, case.o("expected").get("otherDeviceTokensPreserved").asBoolean)
        }
        val unchanged = cases.first().o("expected").o("unchangedCircleRecord")
        val record = CircleCrypto.record(identity("epoch1Secret", 1L), scope, id("dev-pc-a"), b64(kem("dev-pc-a")))
        assertEquals(unchanged.s("tag"), record.tag)
    }

    private class InMemoryCircleStore : DeviceExchangeCircleStore {
        private val states = LinkedHashMap<String, CircleMembershipState>()
        override suspend fun existing(deviceId: String): CircleMembershipState? = states[deviceId]
        override suspend fun save(deviceId: String, state: CircleMembershipState): Boolean {
            states[deviceId] = state
            return true
        }
        override suspend fun forget(deviceId: String) {
            states.remove(deviceId)
        }
    }

    private class StaticE2eKeyStore(
        private val keys: Map<String, LegacyE2eDeviceKey>,
    ) : DeviceExchangeE2eKeyStore {
        override suspend fun keyFor(deviceId: String): LegacyE2eDeviceKey? = keys[deviceId]
        override suspend fun existing(deviceId: String): LegacyE2eDeviceKey? = keys[deviceId]
        override suspend fun forget(deviceId: String) = Unit
    }

    private class RecordingCircleTransport : CircleWireTransport {
        val sent = mutableListOf<DeviceExchangeEnvelope>()
        override suspend fun send(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) {
            sent += envelope
        }
    }

    private companion object {
        const val SERVER_PORT = 8443
        const val MIN_TAG_CASES = 7
        const val DEFAULT_TTL = 60L
        const val LINK_TTL_MS = 600_000L
        const val MAX_LINK_ATTEMPTS = 5
        const val EPOCH_TWO = 2L
        const val EPOCH_THREE = 3L
        const val BAD_BOX_COUNT = 3
        const val PASSWORD_CASE_COUNT = 3
        val CIRCLE_CAPABILITIES = listOf(
            SftpRendezvousDevice.CAPABILITY_E2E_V1,
            SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
        )
    }
}
