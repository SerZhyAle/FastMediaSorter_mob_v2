package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleHandover
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.e2e.E2eDeviceKey
import com.sza.core.exchange.e2e.E2eSelf
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpRendezvousCodec
import com.sza.fastmediasorter.domain.exchange.CircleLocalHandoverTransport
import com.sza.fastmediasorter.domain.exchange.CircleLocalHandoverUseCase
import com.sza.fastmediasorter.domain.exchange.CircleLocalJoinResult
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverContract
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverResponse
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollResult
import com.sza.fastmediasorter.domain.model.DeviceExchangePairingCode
import com.sza.fastmediasorter.domain.model.ExchangeEndpoint
import com.sza.fastmediasorter.domain.model.MyDevicesDirectorySnapshot
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.usecase.exchange.ManagePersonalDevicesUseCase
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey as LegacyE2eDeviceKey

/**
 * Replays `vectors/circle-v1/07-behind-and-handover.json` (DEVICE-EXCHANGE 1.57 section 79 items JW-JZ,
 * REMOTE-CONTROL 0.41 cases R50-R53) through `app_v2` coordinators, mappers, and `core-exchange`.
 */
class CircleV1BehindVectorsReplayTest {

    private fun load(name: String): JsonObject = checkNotNull(
        javaClass.classLoader?.getResourceAsStream("device-exchange/circle-v1/$name"),
    ) { "$name missing from test resources" }.use {
        JsonParser.parseString(it.readBytes().toString(Charsets.UTF_8)).asJsonObject
    }

    private val devices = load("00-test-devices.json")
    private val rotation = load("03-secret-rotation.json")
    private val behindSuite = load("07-behind-and-handover.json")

    private fun JsonObject.s(key: String): String = get(key).asString
    private fun JsonObject.o(key: String): JsonObject = getAsJsonObject(key)
    private fun JsonObject.list(key: String): List<JsonObject> = getAsJsonArray(key).map { it.asJsonObject }
    private fun b64(text: String) = CircleCrypto.decode(text)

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

    @Test
    fun `suite 07 replays behind and mayGiveSecret cases R50 and R52`() {
        val cases = behindSuite.o("behind").list("cases")
        assertEquals(BEHIND_CASE_COUNT, cases.size)
        val manager = CircleMembershipManager(
            circleStore = InMemoryCircleStore(),
            e2eKeyStore = StaticE2eKeyStore(emptyMap()),
            transport = RecordingCircleTransport(),
        )
        cases.forEach { case ->
            val name = case.s("name")
            val localId = case.s("localDeviceId")
            val localEpoch = case.get("localEpoch").asLong
            val removed = case.getAsJsonArray("localRemovedDeviceIds").map { it.asString }.toSet()
            val localIdentity = CircleIdentity(circleId, b64(case.s("localCircleSecret")), localEpoch)
            val state = CircleMembershipState.restore(
                mode = CircleMode.PERSONAL,
                identity = localIdentity,
                trusted = emptyMap(),
                removedDeviceIds = removed,
            )
            val directory = case.list("directory").map(::toRendezvousDevice)
            val coreDirectory = directory.map(CircleMembershipManager::toCoreDeviceRecord)
            val expected = case.o("expected")
            val verified = manager.verifyDirectoryMembers(state, directory, scope, localId)
            assertEquals(name, expected.get("verifiedPeersAtLocalEpoch").asInt, verified.size)
            assertEquals(name, expected.get("behind").asBoolean, state.isBehind(coreDirectory, localId))
            assertEquals(name, expected.get("relinkNote").asBoolean, state.needsRelink(coreDirectory, scope, localId))
            assertEquals(name, expected.get("mayGiveSecret").asBoolean, state.mayGiveSecret(coreDirectory, localId))

            val entry = circleEntryById(localId)
            val ui = ManagePersonalDevicesUseCase.mapPersonalState(
                entries = listOf(entry),
                circleStatesByDeviceId = mapOf(localId to state),
                directoriesByIdentity = mapOf(entry.identity to MyDevicesDirectorySnapshot(directory, emptySet())),
                recentLog = emptyList(),
                scopeProvider = { scope },
                nowMs = 0L,
            )
            assertEquals(name, expected.get("relinkNote").asBoolean, ui.showDroppedOutNotice)
            assertEquals(name, expected.get("behind").asBoolean, ui.isBehindCircle)
        }
    }

    @Test
    fun `suite 07 replays handover newest-epoch selection across all answer orders R51`() = runTest {
        val handover = behindSuite.o("handover")
        val joinerId = handover.s("joinerDeviceId")
        val directory = handover.list("directory").map(::toRendezvousDevice)
        val coreDirectory = directory.map(CircleMembershipManager::toCoreDeviceRecord)
        val answersByInviter = handover.list("answers").associateBy { it.s("inviterDeviceId") }
        val openedByInviter = answersByInviter.mapValues { (_, answer) ->
            checkNotNull(
                CircleHandover.openLocal(
                    box = answer.o("box"),
                    linkId = answer.s("linkId"),
                    inviterDeviceId = answer.s("inviterDeviceId"),
                    inviterKem = answer.s("inviterKem"),
                    self = self("dev-tablet-c"),
                ),
            )
        }
        val orders = handover.list("orders")
        assertEquals(HANDOVER_ORDER_COUNT, orders.size)
        orders.forEach { order ->
            assertHandoverOrder(order, joinerId, directory, coreDirectory, answersByInviter, openedByInviter)
        }
    }

    @Suppress("LongParameterList")
    private suspend fun assertHandoverOrder(
        order: JsonObject,
        joinerId: String,
        directory: List<SftpRendezvousDevice>,
        coreDirectory: List<com.sza.core.exchange.directory.DeviceExchangeDeviceRecord>,
        answersByInviter: Map<String, JsonObject>,
        openedByInviter: Map<String, com.sza.core.exchange.circle.CircleJoined>,
    ) {
        val name = order.s("name")
        val inviterOrder = order.getAsJsonArray("order").map { it.asString }
        val expectedInviter = order.get("expectedAcceptedInviterDeviceId")?.takeIf { !it.isJsonNull }?.asString
        val expectedEpoch = order.get("expectedEpoch")?.takeIf { !it.isJsonNull }?.asLong
        val best = CircleHandover.selectBest(
            candidates = inviterOrder.map { openedByInviter.getValue(it) },
            selfId = joinerId,
            directory = coreDirectory,
        )
        assertEquals(name, expectedInviter, best?.senderDeviceId)
        assertEquals(name, expectedEpoch, best?.identity?.epoch)

        val store = InMemoryCircleStore()
        val keys = StaticE2eKeyStore(mapOf(joinerId to legacyKey("dev-tablet-c")))
        val transport = StaticHandoverTransport(directory)
        val entry = circleEntryById(joinerId)
        val useCase = CircleLocalHandoverUseCase(
            circleStore = store,
            e2eKeyStore = keys,
            circleMembership = CircleMembershipManager(store, keys, RecordingCircleTransport()),
            transport = transport,
            notifier = null,
            accountsProvider = { listOf(entry) },
            nowMs = { 0L },
        )
        val responses = inviterOrder.map { inviterId ->
            val answer = answersByInviter.getValue(inviterId)
            CircleLocalHandoverResponse(
                formatVersion = CircleLocalHandoverContract.FORMAT_VERSION_V1,
                linkId = answer.s("linkId"),
                inviterDeviceId = inviterId,
                inviterE2eKey = answer.s("inviterKem"),
                joinBoxJson = answer.o("box").toString(),
            ) to inviterId
        }
        val result = useCase.completeBestHandover(entry, responses)
        if (expectedInviter == null) {
            assertEquals(name, CircleLocalJoinResult.Failed("box-behind"), result)
            assertNull(name, store.existing(joinerId))
            assertTrue(name, transport.recordsPut.isEmpty())
        } else {
            assertEquals(name, CircleLocalJoinResult.Joined(entry.identity, expectedInviter), result)
            assertEquals(name, expectedEpoch, store.existing(joinerId)?.identity?.epoch)
        }
    }

    @Test
    fun `suite 07 replays older build enroll client half R53`() {
        val enroll = behindSuite.o("olderBuildEnroll")
        val targetId = enroll.s("deviceId")
        val otherId = enroll.s("otherMemberDeviceId")
        val keptCircle = SftpRendezvousCodec.decodeCircle(enroll.o("storedBefore").o("circle"))
        val otherState = CircleMembershipState.strict().link(identity("epoch1Secret", 1L), emptyMap())
        val manager = CircleMembershipManager(
            circleStore = InMemoryCircleStore(),
            e2eKeyStore = StaticE2eKeyStore(emptyMap()),
            transport = RecordingCircleTransport(),
        )
        val otherEntry = circleEntryById(otherId)
        val steps = enroll.list("steps")
        assertEquals(OLDER_BUILD_STEP_COUNT, steps.size)
        steps.forEach { step ->
            val name = step.s("name")
            val storedCircle = step.get("expectedStoredCircle")?.takeIf { !it.isJsonNull }?.asJsonObject
                ?.let(SftpRendezvousCodec::decodeCircle)
            val capabilities = step.getAsJsonArray("capabilities").map { it.asString }
            val peer = buildPeerDevice(targetId, "dev-phone-b", capabilities, kem("dev-phone-b"), storedCircle)
            val corePeer = CircleMembershipManager.toCoreDeviceRecord(peer)
            assertEquals(
                name,
                step.get("expectedVerifiedMember").asBoolean,
                manager.isVerifiedMember(otherState, peer, scope),
            )
            assertEquals(
                name,
                step.get("expectedRelinkNoteOnOtherMember").asBoolean,
                otherState.needsRelink(listOf(corePeer), scope, otherId),
            )
            if (name == "older-build-enrolls") {
                assertEquals(keptCircle, storedCircle)
                assertTrue(otherState.isTooOldPeer(corePeer, otherId))
            }
            val ui = ManagePersonalDevicesUseCase.mapPersonalState(
                entries = listOf(otherEntry),
                circleStatesByDeviceId = mapOf(otherId to otherState),
                directoriesByIdentity = mapOf(
                    otherEntry.identity to MyDevicesDirectorySnapshot(listOf(peer), emptySet()),
                ),
                recentLog = emptyList(),
                scopeProvider = { scope },
                nowMs = 0L,
            )
            assertEquals(name, step.get("expectedRelinkNoteOnOtherMember").asBoolean, ui.showDroppedOutNotice)
            if (name == "older-build-enrolls") {
                assertTrue(ui.legacyDevices.any { it.deviceId == targetId && it.needsProgramUpdate })
            }
        }
    }

    @Test
    fun `removeMember while behind sends only revoke and rotates no secret R52`() = runTest {
        val pcEntry = circleEntryById(id("dev-pc-a"))
        val phoneEntry = circleEntryById(id("dev-phone-b"))
        val behindState = CircleMembershipState.strict().link(identity("epoch1Secret", 1L), emptyMap())
        val store = InMemoryCircleStore().apply { save(phoneEntry.deviceId, behindState) }
        val transport = RecordingCircleTransport()
        val manager = CircleMembershipManager(
            circleStore = store,
            e2eKeyStore = StaticE2eKeyStore(mapOf(phoneEntry.deviceId to legacyKey("dev-phone-b"))),
            transport = transport,
        )
        val aheadCircle = CircleCrypto.record(
            identity("epoch2SecretA", EPOCH_TWO),
            scope,
            pcEntry.deviceId,
            b64(kem("dev-pc-a")),
        )
        val aheadPeer = buildPeerDevice(pcEntry.deviceId, "dev-pc-a", CIRCLE_CAPABILITIES, kem("dev-pc-a"), aheadCircle)
        val resultState = manager.removeMember(phoneEntry, id("dev-tablet-c"), listOf(aheadPeer), nowMs = 0L)
        assertEquals(1L, resultState.identity?.epoch)
        assertEquals(listOf(DeviceExchangeEnvelope.TYPE_REVOKE), transport.sent.map { it.type })

        transport.sent.clear()
        manager.removeMember(phoneEntry.copy(revoked = true), id("dev-tablet-c"), emptyList(), nowMs = 0L)
        assertEquals(listOf(DeviceExchangeEnvelope.TYPE_REVOKE), transport.sent.map { it.type })
    }

    @Test
    fun `processSecretBoxes skips followUp rotation when device remains behind directory`() = runTest {
        val equal = rotation.list("tieBreakers")[1]
        val candidateA = equal.o("candidateA")
        val candidateB = equal.o("candidateB")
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
        val aheadCircle = CircleCrypto.record(
            identity("epoch3Secret", EPOCH_THREE),
            scope,
            id("dev-pc-a"),
            b64(kem("dev-pc-a")),
        )
        val aheadPeer = buildPeerDevice(id("dev-pc-a"), "dev-pc-a", CIRCLE_CAPABILITIES, kem("dev-pc-a"), aheadCircle)
        val outcome = manager.processSecretBoxes(
            entry = circleEntryById(id("dev-tablet-c")),
            boxes = CircleMembershipManager.parseQueuedBoxes(queueEnvelope),
            nowMs = 0L,
            directory = listOf(aheadPeer),
            followUpBoxIdProvider = { "5a4cDmnkR2GAzb5-sMZ-Qg" },
        )
        assertEquals(1, outcome.adoptedCount)
        assertFalse(outcome.followUpRotated)
        assertFalse(transport.sent.any { it.type == DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_PUT })
    }

    private fun buildPeerDevice(
        deviceId: String,
        name: String,
        capabilities: List<String>,
        kemValue: String,
        circle: DeviceExchangeCircleRecord?,
    ) = SftpRendezvousDevice(
        deviceId = deviceId,
        deviceName = name,
        product = SftpRendezvousDevice.PRODUCT_FMS_ANDROID,
        productVersion = null,
        platform = SftpRendezvousDevice.PLATFORM_ANDROID,
        roles = emptyList(),
        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
        updatedAtMs = 0L,
        writtenAtMs = 0L,
        ttlSeconds = DEFAULT_TTL,
        capabilities = capabilities,
        e2eKem = kemValue,
        circle = circle,
    )

    private fun circleEntryById(deviceId: String) = DeviceExchangeAccountEntry(
        host = "Exchange.Example.Test",
        port = SERVER_PORT,
        login = "Alice",
        deviceId = deviceId,
        pinnedCertificate = null,
        publicEndpoint = "Exchange.Example.Test:8443",
        features = listOf(DeviceExchangeAccountEntry.FEATURE_SEALED, DeviceExchangeAccountEntry.FEATURE_CIRCLE),
        accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
    )

    private fun toRendezvousDevice(obj: JsonObject): SftpRendezvousDevice {
        val circleObj = obj.get("circle")?.takeIf { !it.isJsonNull }?.asJsonObject
        return buildPeerDevice(
            deviceId = obj.s("deviceId"),
            name = obj.s("name"),
            capabilities = obj.getAsJsonArray("capabilities").map { it.asString },
            kemValue = obj.o("e2eKey").s("kem"),
            circle = circleObj?.let(SftpRendezvousCodec::decodeCircle),
        ).copy(
            presence = if (obj.get("online")?.asBoolean == true) {
                SftpRendezvousDevice.PRESENCE_ONLINE
            } else {
                SftpRendezvousDevice.PRESENCE_OFFLINE
            },
        )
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

    private class StaticHandoverTransport(
        private val devices: List<SftpRendezvousDevice>,
    ) : CircleLocalHandoverTransport {
        val recordsPut = mutableListOf<DeviceExchangeCircleRecord?>()
        override suspend fun putCircleRecord(entry: DeviceExchangeAccountEntry, record: DeviceExchangeCircleRecord?) {
            recordsPut += record
        }
        override suspend fun putCircleBox(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) = Unit
        override suspend fun revokeDevice(entry: DeviceExchangeAccountEntry, deviceId: String) = Unit
        override suspend fun requestPairingCode(entry: DeviceExchangeAccountEntry): DeviceExchangePairingCode =
            DeviceExchangePairingCode("ABCDEFGH", null)
        override suspend fun listDirectory(entry: DeviceExchangeAccountEntry): DeviceExchangeDirectory =
            DeviceExchangeDirectory(1L, devices, emptyList(), emptyList())
        override suspend fun enrollWithPreGeneratedKey(
            endpoint: ExchangeEndpoint,
            login: String,
            pairingCode: String,
            certificateFingerprint: String?,
            fixedDeviceId: String,
        ): DeviceExchangeEnrollResult = DeviceExchangeEnrollResult.Refused("unused")
        override suspend fun removeAccountEntry(entry: DeviceExchangeAccountEntry) = Unit
    }

    private companion object {
        const val SERVER_PORT = 8443
        const val DEFAULT_TTL = 60L
        const val EPOCH_TWO = 2L
        const val EPOCH_THREE = 3L
        const val BEHIND_CASE_COUNT = 6
        const val HANDOVER_ORDER_COUNT = 3
        const val OLDER_BUILD_STEP_COUNT = 3
        val CIRCLE_CAPABILITIES = listOf(
            SftpRendezvousDevice.CAPABILITY_E2E_V1,
            SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
        )
    }
}
