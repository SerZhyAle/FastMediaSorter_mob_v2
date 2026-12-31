package com.sza.fastmediasorter.wear.data.exchange

import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.e2e.E2eDeviceKey
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.Socket
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey as LegacyE2eDeviceKey

/**
 * Verifies `DEVICE-EXCHANGE` 1.63 section 82 items `KC` to `KE` (`REMOTE-CONTROL` 0.45 `R54`-`R56`) on Wear:
 * - `device-revoked` retires token, E2E key, and circle state.
 * - Explicit re-enrollment after revocation or prior circle membership mints a fresh `(deviceId, e2eKey)`,
 *   best-effort revokes the stale prior `deviceId`, and retires old local key and circle state.
 * - Rule 2 safe strict-`localEpoch` directory healing accepts valid `localEpoch` tags and refuses
 *   `prevEpoch`, forged tags, `pendingEvictionDeviceIds`, and `key-changed`.
 */
class WearCircleRejoinTest {

    @Test
    fun `device-revoked refusal clears token, E2E key, and circle state`() = runTest {
        val entry = WearExchangeEntry(HOST, PORT, LOGIN, OLD_WATCH_ID, null)
        val entryStore = InMemoryEntryStore(listOf(entry))
        entryStore.saveToken(entry.identity, "old-token")
        val e2eStore = InMemoryE2eStore()
        e2eStore.keyFor(OLD_WATCH_ID)
        val circleStore = InMemoryCircleStore()
        circleStore.save(
            OLD_WATCH_ID,
            CircleMembershipState.strict().link(CircleIdentity(CIRCLE_ID, EPOCH_2_SECRET, EPOCH_2), emptyMap()),
        )
        val connector = FakeRefusingConnector("device-revoked")
        val opener = WearExchangeSessionOpener(
            connector = connector,
            store = entryStore,
            profile = WearExchangeDeviceProfile("Watch (FMS)", "2.6.0"),
            e2e = e2eStore,
            circleStore = circleStore,
        )

        val thrown = runCatching { opener.open(entry, keepaliveSeconds = null, readTimeoutMs = 1_000) }
            .exceptionOrNull()
        assertTrue(thrown is WearExchangeRefusedException)
        assertNull(entryStore.token(entry.identity))
        assertNull(e2eStore.existing(OLD_WATCH_ID))
        assertNull(circleStore.existing(OLD_WATCH_ID))
    }

    @Test
    fun `enroll after prior circle membership mints fresh deviceId and e2eKey and revokes stale id`() = runTest {
        val previous = WearExchangeEntry(HOST, PORT, LOGIN, OLD_WATCH_ID, null, outgoing = true, deviceName = "Watch")
        val entryStore = InMemoryEntryStore(listOf(previous))
        entryStore.saveToken(previous.identity, "old-token")
        val e2eStore = InMemoryE2eStore()
        val oldKey = checkNotNull(e2eStore.keyFor(OLD_WATCH_ID))
        val circleStore = InMemoryCircleStore()
        circleStore.save(
            OLD_WATCH_ID,
            CircleMembershipState.strict().link(CircleIdentity(CIRCLE_ID, EPOCH_2_SECRET, EPOCH_2), emptyMap()),
        )
        val client = mockk<WearExchangeAccountClient>()
        val enrolledIds = mutableListOf<String>()
        coEvery { client.enroll(any(), any(), any(), any()) } answers {
            val candidate = firstArg<WearExchangeEntry>()
            enrolledIds += candidate.deviceId
            WearExchangeEnrollResult.Enrolled("new-token")
        }
        every { client.revokeDevice(any(), any(), any(), any()) } returns Unit
        val streams = mockk<WearExchangeControlStreams>(relaxed = true)
        val repo = WearExchangeAccountRepository(
            client = client,
            store = entryStore,
            profile = WearExchangeDeviceProfile("Watch (FMS)", "2.6.0"),
            e2e = e2eStore,
            streams = streams,
            circleStore = circleStore,
        )

        val result = repo.enroll(WearExchangeJoin(HOST, PORT, LOGIN, null, "ABCDEFGH"))
        assertTrue(result is WearExchangeEnrollResult.Enrolled)
        val updated = entryStore.all().single()
        assertNotEquals(OLD_WATCH_ID, updated.deviceId)
        assertEquals(updated.deviceId, enrolledIds.single())
        assertEquals("new-token", entryStore.token(updated.identity))
        assertNull(e2eStore.existing(OLD_WATCH_ID))
        assertNull(circleStore.existing(OLD_WATCH_ID))
        val newKey = checkNotNull(e2eStore.existing(updated.deviceId))
        assertNotEquals(oldKey.kem, newKey.kem)
        coVerify(exactly = 1) { client.revokeDevice(any(), "new-token", "2.6.0", OLD_WATCH_ID) }
    }

    @Test
    fun `directory healing heals strict localEpoch peer and refuses all four directory negatives`() = runTest {
        val watchEntry = WearExchangeEntry(HOST, PORT, LOGIN, WATCH_ID, null)
        val entryStore = InMemoryEntryStore(listOf(watchEntry))
        val e2eStore = InMemoryE2eStore()
        val circleStore = InMemoryCircleStore()
        val streams = mockk<WearExchangeControlStreams>(relaxed = true) {
            every { live } returns MutableStateFlow(
                mapOf(
                    watchEntry.identity to WearExchangeLiveStream(
                        identity = watchEntry.identity,
                        generation = 1L,
                        publicEndpoint = ENDPOINT,
                    ),
                ),
            )
        }
        val coordinator = WearExchangeCircleCoordinator(
            entryStore = entryStore,
            e2eStore = e2eStore,
            circleStore = circleStore,
            streams = streams,
            visibility = mockk(relaxed = true),
            autoJoinSender = mockk(relaxed = true),
        )
        val scope = CircleCrypto.serverScope(ENDPOINT, LOGIN)
        val peerKey = E2eDeviceKey.generate()
        val rogueKey = E2eDeviceKey.generate()
        val prevIdentity = CircleIdentity(CIRCLE_ID, EPOCH_1_SECRET, EPOCH_1)
        val localIdentity = CircleIdentity(CIRCLE_ID, EPOCH_2_SECRET, EPOCH_2)
        val baseRemoved = CircleMembershipState.restore(
            mode = CircleMode.PERSONAL,
            identity = localIdentity,
            trusted = emptyMap(),
            removedDeviceIds = setOf(PEER_ID),
            epochRemovals = setOf(PEER_ID),
            rejectedBoxIds = emptyList(),
            previousIdentity = prevIdentity,
        )

        // Negative 1: valid prevEpoch=1 tag MUST NOT heal.
        circleStore.save(WATCH_ID, baseRemoved)
        e2eStore.saveTrusted(WATCH_ID, mapOf(PEER_ID to peerKey.kem))
        val prevTag = CircleCrypto.record(prevIdentity, scope, PEER_ID, peerKey.publicKey)
        coordinator.recordDirectorySnapshot(watchEntry.identity, directoryWith(peerDevice(peerKey.kem, prevTag)))
        assertFalse(coordinator.healDirectoryRemovedPeers(watchEntry.identity))
        assertTrue(PEER_ID in checkNotNull(circleStore.existing(WATCH_ID)).removedDeviceIds)

        // Negative 2: forged tag at localEpoch=2 MUST NOT heal.
        val validLocalTag = CircleCrypto.record(localIdentity, scope, PEER_ID, peerKey.publicKey)
        val forgedTag = DeviceExchangeCircleRecord(
            id = validLocalTag.id,
            epoch = validLocalTag.epoch,
            tag = flipFirstChar(validLocalTag.tag),
        )
        coordinator.recordDirectorySnapshot(watchEntry.identity, directoryWith(peerDevice(peerKey.kem, forgedTag)))
        assertFalse(coordinator.healDirectoryRemovedPeers(watchEntry.identity))
        assertTrue(PEER_ID in checkNotNull(circleStore.existing(WATCH_ID)).removedDeviceIds)

        // Negative 3: pendingEvictionDeviceIds MUST block healing.
        circleStore.savePendingEvictionDeviceIds(WATCH_ID, setOf(PEER_ID))
        coordinator.recordDirectorySnapshot(watchEntry.identity, directoryWith(peerDevice(peerKey.kem, validLocalTag)))
        assertFalse(coordinator.healDirectoryRemovedPeers(watchEntry.identity))
        assertTrue(PEER_ID in checkNotNull(circleStore.existing(WATCH_ID)).removedDeviceIds)
        circleStore.savePendingEvictionDeviceIds(WATCH_ID, emptySet())

        // Negative 4: key-changed peer with valid localEpoch=2 tag MUST NOT heal.
        val rogueTag = CircleCrypto.record(localIdentity, scope, PEER_ID, rogueKey.publicKey)
        coordinator.recordDirectorySnapshot(watchEntry.identity, directoryWith(peerDevice(rogueKey.kem, rogueTag)))
        assertFalse(coordinator.healDirectoryRemovedPeers(watchEntry.identity))
        assertTrue(PEER_ID in checkNotNull(circleStore.existing(WATCH_ID)).removedDeviceIds)

        // Positive: all four conditions satisfied at localEpoch=2 heals and pins peer.
        coordinator.recordDirectorySnapshot(watchEntry.identity, directoryWith(peerDevice(peerKey.kem, validLocalTag)))
        assertTrue(coordinator.healDirectoryRemovedPeers(watchEntry.identity))
        val healed = checkNotNull(circleStore.existing(WATCH_ID))
        assertFalse(PEER_ID in healed.removedDeviceIds)
        assertEquals(peerKey.kem, healed.trusted[PEER_ID])
        assertEquals(peerKey.kem, e2eStore.trusted(WATCH_ID)[PEER_ID])
    }

    private fun peerDevice(kem: String, circle: DeviceExchangeCircleRecord) = WearDirectoryDevice(
        deviceId = PEER_ID,
        name = "Peer",
        product = "fms-android",
        isOnline = true,
        kem = kem,
        sealsCapable = true,
        updatedAtMs = 0L,
        circleCapable = true,
        circle = circle,
    )

    private fun directoryWith(device: WearDirectoryDevice): WearExchangeDirectoryState {
        val env = WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_DIRECTORY) {
            addProperty("revision", 1L)
            add("devices", com.google.gson.JsonArray())
            add("broadcasts", com.google.gson.JsonArray())
        }
        val state = WearExchangeDirectoryState.of(env)
        val field = WearExchangeDirectoryState::class.java.getDeclaredField("devices")
        field.isAccessible = true
        field.set(state, mapOf(device.deviceId to device))
        return state
    }

    private fun flipFirstChar(tag: String): String {
        val replacement = if (tag[0] == 'A') 'B' else 'A'
        return replacement + tag.substring(1)
    }

    private class FakeRefusingConnector(private val reason: String) : WearExchangeConnector {
        override fun connect(
            host: String,
            port: Int,
            pinnedCertificate: String?,
            pinnedKey: String?,
            readTimeoutMs: Int,
            network: android.net.Network?,
        ): WearExchangeConnection {
            val bytes = ByteArrayOutputStream().apply {
                WearExchangeFrameCodec.write(
                    this,
                    WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_REFUSED) {
                        addProperty(WearExchangeEnvelope.KEY_REASON, reason)
                    },
                )
            }.toByteArray()
            val socket = object : Socket() {
                override fun getInputStream() = ByteArrayInputStream(bytes)
                override fun getOutputStream() = ByteArrayOutputStream()
            }
            return WearExchangeConnection(socket = socket)
        }
    }

    private class InMemoryEntryStore(initial: List<WearExchangeEntry>) : WearExchangeEntryStore {
        private val state = MutableStateFlow(initial)
        private val tokens = linkedMapOf<String, String>()
        override val entries: Flow<List<WearExchangeEntry>> = state
        override suspend fun all(): List<WearExchangeEntry> = state.value
        override suspend fun put(entry: WearExchangeEntry) {
            state.value = state.value.filterNot { it.identity == entry.identity } + entry
        }
        override suspend fun remove(identity: String) {
            state.value = state.value.filterNot { it.identity == identity }
        }
        override suspend fun setOutgoing(identity: String) {
            state.value = state.value.map { it.copy(outgoing = it.identity == identity) }
        }
        override suspend fun token(identity: String): String? = tokens[identity]
        override suspend fun saveToken(identity: String, token: String): Boolean {
            tokens[identity] = token
            return true
        }
        override suspend fun forgetToken(identity: String) {
            tokens.remove(identity)
        }
    }

    private class InMemoryE2eStore : WearExchangeE2eStore {
        private val keys = linkedMapOf<String, LegacyE2eDeviceKey>()
        private val trustedKeys = linkedMapOf<String, Map<String, String>>()
        override suspend fun keyFor(deviceId: String): LegacyE2eDeviceKey? =
            keys.getOrPut(deviceId) { LegacyE2eDeviceKey.generate() }
        override suspend fun existing(deviceId: String): LegacyE2eDeviceKey? = keys[deviceId]
        override suspend fun forget(deviceId: String) {
            keys.remove(deviceId)
            trustedKeys.remove(deviceId)
        }
        override suspend fun trusted(deviceId: String): Map<String, String> = trustedKeys[deviceId].orEmpty()
        override suspend fun saveTrusted(deviceId: String, trusted: Map<String, String>) {
            trustedKeys[deviceId] = trusted
        }
    }

    private class InMemoryCircleStore : WearExchangeCircleStore {
        private val states = linkedMapOf<String, CircleMembershipState>()
        private val pending = linkedMapOf<String, Set<String>>()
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

    private companion object {
        const val HOST = "exchange.example.test"
        const val PORT = 8443
        const val ENDPOINT = "$HOST:$PORT"
        const val LOGIN = "alice"
        const val OLD_WATCH_ID = "OLDWATCHDEVICEID000001"
        const val WATCH_ID = "WATCHDEVICEID000000001"
        const val PEER_ID = "PEERDEVICEID0000000001"
        const val EPOCH_1 = 1L
        const val EPOCH_2 = 2L
        val CIRCLE_ID = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { (it + 7).toByte() })
        val EPOCH_1_SECRET = ByteArray(CircleCrypto.SECRET_LENGTH) { (it + 11).toByte() }
        val EPOCH_2_SECRET = ByteArray(CircleCrypto.SECRET_LENGTH) { (it + 29).toByte() }
    }
}
