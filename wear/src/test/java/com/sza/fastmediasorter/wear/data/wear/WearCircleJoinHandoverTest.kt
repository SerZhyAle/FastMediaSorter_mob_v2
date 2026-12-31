package com.sza.fastmediasorter.wear.data.wear

import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleJoinBox
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.e2e.E2eDeviceKey
import com.sza.core.exchange.e2e.E2eRecipient
import com.sza.core.exchange.e2e.E2eSelf
import com.sza.fastmediasorter.wear.data.exchange.FakeWearExchangeE2eStore
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeAccountRepository
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeCircleCoordinator
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeCircleStore
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeEntry
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeEntryStore
import com.sza.fastmediasorter.wear.data.exchange.toCoreDeviceKey
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** FMSAND-6069: one-shot `circle-join:<linkId>` (`method: "watch"`) verification on the watch receiver. */
class WearCircleJoinHandoverTest {

    private val watchEntry = WearExchangeEntry(
        host = "exchange.example.net",
        port = 44_022,
        login = "owner.home",
        deviceId = WATCH_DEVICE_ID,
        pinnedCertificate = null,
        features = listOf(WearExchangeEntry.FEATURE_SEALED, WearExchangeEntry.FEATURE_CIRCLE),
    )

    @Test
    fun `valid HPKE Auth watch join box links watch to PERSONAL, pins phone key, and triggers publish`() = runTest {
        val e2eStore = FakeWearExchangeE2eStore()
        val watchLegacyKey = checkNotNull(e2eStore.keyFor(WATCH_DEVICE_ID))
        val watchCoreKey = watchLegacyKey.toCoreDeviceKey()
        val phoneKey = E2eDeviceKey.generate()
        val circleSecret = ByteArray(CircleCrypto.SECRET_LENGTH) { (it + 11).toByte() }
        val circleId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { (it + 1).toByte() })
        val identity = CircleIdentity(circleId, circleSecret, epoch = 3L)
        val linkId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { (it + 42).toByte() })

        val box = CircleJoinBox.seal(
            identity = identity,
            contextRef = linkId,
            method = CircleJoinBox.METHOD_WATCH,
            proof = null,
            self = E2eSelf(PHONE_DEVICE_ID, phoneKey),
            joiner = E2eRecipient(WATCH_DEVICE_ID, watchCoreKey.publicKey),
            nowMs = FIXED_NOW_MS,
        )
        val payload = WearCircleJoinPayload(
            requestId = "req-1",
            linkId = linkId,
            watchDeviceId = WATCH_DEVICE_ID,
            phoneDeviceId = PHONE_DEVICE_ID,
            phoneE2eKem = phoneKey.kem,
            boxJson = box.toString(),
        )

        val circleStore = InMemoryWearCircleStore()
        val coordinator = mockk<WearExchangeCircleCoordinator>(relaxed = true)
        val receiver = createReceiver(e2eStore, circleStore, coordinator)

        val ack = receiver.acceptCircleJoin(payload)

        assertTrue(ack.joined)
        assertNull(ack.reason)
        val saved = checkNotNull(circleStore.existing(WATCH_DEVICE_ID))
        assertEquals(CircleMode.PERSONAL, saved.mode)
        assertEquals(circleId, saved.identity?.circleId)
        assertEquals(3L, saved.identity?.epoch)
        assertArrayEquals(circleSecret, saved.identity?.secret)
        assertEquals(phoneKey.kem, e2eStore.trusted(WATCH_DEVICE_ID)[PHONE_DEVICE_ID])
        coVerify(exactly = 1) { coordinator.publishIfLive(watchEntry) }
    }

    @Test
    fun `rejects circle-join when pinned phone key differs (key-changed)`() = runTest {
        val e2eStore = FakeWearExchangeE2eStore()
        val watchLegacyKey = checkNotNull(e2eStore.keyFor(WATCH_DEVICE_ID))
        val originalPhoneKey = E2eDeviceKey.generate()
        val roguePhoneKey = E2eDeviceKey.generate()
        e2eStore.saveTrusted(WATCH_DEVICE_ID, mapOf(PHONE_DEVICE_ID to originalPhoneKey.kem))

        val linkId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { (it + 7).toByte() })
        val identity = CircleIdentity(
            circleId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 9 }),
            secret = ByteArray(CircleCrypto.SECRET_LENGTH) { 5 },
            epoch = 1L,
        )
        val box = CircleJoinBox.seal(
            identity = identity,
            contextRef = linkId,
            method = CircleJoinBox.METHOD_WATCH,
            proof = null,
            self = E2eSelf(PHONE_DEVICE_ID, roguePhoneKey),
            joiner = E2eRecipient(WATCH_DEVICE_ID, watchLegacyKey.toCoreDeviceKey().publicKey),
            nowMs = FIXED_NOW_MS,
        )
        val payload = WearCircleJoinPayload(
            requestId = "req-2",
            linkId = linkId,
            watchDeviceId = WATCH_DEVICE_ID,
            phoneDeviceId = PHONE_DEVICE_ID,
            phoneE2eKem = roguePhoneKey.kem,
            boxJson = box.toString(),
        )

        val circleStore = InMemoryWearCircleStore()
        val coordinator = mockk<WearExchangeCircleCoordinator>(relaxed = true)
        val receiver = createReceiver(e2eStore, circleStore, coordinator)

        val ack = receiver.acceptCircleJoin(payload)

        assertFalse(ack.joined)
        assertEquals(WearCircleJoinReasons.KEY_CHANGED, ack.reason)
        assertNull(circleStore.existing(WATCH_DEVICE_ID))
        coVerify(exactly = 0) { coordinator.publishIfLive(any()) }
    }

    @Test
    fun `rejects join box with wrong method or unexpected proof`() = runTest {
        val e2eStore = FakeWearExchangeE2eStore()
        val watchLegacyKey = checkNotNull(e2eStore.keyFor(WATCH_DEVICE_ID))
        val phoneKey = E2eDeviceKey.generate()
        val linkId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 3 })
        val identity = CircleIdentity(
            circleId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 4 }),
            secret = ByteArray(CircleCrypto.SECRET_LENGTH) { 6 },
            epoch = 1L,
        )
        val wrongMethodBox = CircleJoinBox.seal(
            identity = identity,
            contextRef = linkId,
            method = CircleJoinBox.METHOD_LINK,
            proof = ByteArray(CircleCrypto.SECRET_LENGTH) { 1 },
            self = E2eSelf(PHONE_DEVICE_ID, phoneKey),
            joiner = E2eRecipient(WATCH_DEVICE_ID, watchLegacyKey.toCoreDeviceKey().publicKey),
            nowMs = FIXED_NOW_MS,
        )
        val payload = WearCircleJoinPayload(
            requestId = "req-3",
            linkId = linkId,
            watchDeviceId = WATCH_DEVICE_ID,
            phoneDeviceId = PHONE_DEVICE_ID,
            phoneE2eKem = phoneKey.kem,
            boxJson = wrongMethodBox.toString(),
        )

        val circleStore = InMemoryWearCircleStore()
        val receiver = createReceiver(e2eStore, circleStore, mockk(relaxed = true))

        val ack = receiver.acceptCircleJoin(payload)

        assertFalse(ack.joined)
        assertEquals(WearCircleJoinReasons.VERIFICATION_FAILED, ack.reason)
        assertNull(circleStore.existing(WATCH_DEVICE_ID))
    }

    @Test
    fun `codec round-trips payload, refuses unknown version with requestId, and redacts secrets in toString`() {
        val phoneKey = E2eDeviceKey.generate()
        val linkId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 8 })
        val payload = WearCircleJoinPayload(
            requestId = "req-codec",
            linkId = linkId,
            watchDeviceId = WATCH_DEVICE_ID,
            phoneDeviceId = PHONE_DEVICE_ID,
            phoneE2eKem = phoneKey.kem,
            boxJson = """{"v":1,"ct":"secret-ciphertext-marker"}""",
        )

        val parsed = WearCircleJoinCodec.parse(WearCircleJoinCodec.serialize(payload))
            as WearCircleJoinParseResult.Parsed
        assertEquals(payload, parsed.payload)
        assertFalse(payload.toString().contains("secret-ciphertext-marker"))
        assertFalse(payload.toString().contains(linkId))

        val unknownVersion = """{"requestId":"req-v9","formatVersion":9}""".toByteArray()
        assertEquals(
            WearCircleJoinParseResult.UnsupportedVersion(version = 9, requestId = "req-v9"),
            WearCircleJoinCodec.parse(unknownVersion),
        )
    }

    @Test
    fun `rejects behind join box without storing or publishing`() = runTest {
        val e2eStore = FakeWearExchangeE2eStore()
        val watchCoreKey = checkNotNull(e2eStore.keyFor(WATCH_DEVICE_ID)).toCoreDeviceKey()
        val phoneKey = E2eDeviceKey.generate()
        val circleId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 6 })
        val secret1 = ByteArray(CircleCrypto.SECRET_LENGTH) { 1 }
        val linkId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 44 })
        val circleStore = InMemoryWearCircleStore()
        val coordinator = mockk<WearExchangeCircleCoordinator>(relaxed = true) {
            io.mockk.every { directoryDevicesForHandover(watchEntry) } returns listOf(aheadPeer(circleId, phoneKey))
        }
        val receiver = createReceiver(e2eStore, circleStore, coordinator)

        val staleAck = receiver.acceptCircleJoin(
            buildWatchJoinPayload("req-stale", linkId, phoneKey, watchCoreKey, circleId, secret1, epoch = 1L),
        )
        assertFalse(staleAck.joined)
        assertEquals(WearCircleJoinReasons.BEHIND, staleAck.reason)
        assertNull(circleStore.existing(WATCH_DEVICE_ID))
        coVerify(exactly = 0) { coordinator.publishIfLive(any()) }
    }

    @Test
    fun `behind watch rejects same epoch and accepts strictly higher epoch`() = runTest {
        val e2eStore = FakeWearExchangeE2eStore()
        val watchCoreKey = checkNotNull(e2eStore.keyFor(WATCH_DEVICE_ID)).toCoreDeviceKey()
        val phoneKey = E2eDeviceKey.generate()
        val circleId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 6 })
        val secret1 = ByteArray(CircleCrypto.SECRET_LENGTH) { 1 }
        val secret3 = ByteArray(CircleCrypto.SECRET_LENGTH) { 3 }
        val linkId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 44 })
        val circleStore = InMemoryWearCircleStore().apply {
            save(
                WATCH_DEVICE_ID,
                CircleMembershipState.strict().link(CircleIdentity(circleId, secret1, epoch = 1L), emptyMap()),
            )
        }
        val coordinator = mockk<WearExchangeCircleCoordinator>(relaxed = true) {
            io.mockk.every { directoryDevicesForHandover(watchEntry) } returns listOf(aheadPeer(circleId, phoneKey))
        }
        val receiver = createReceiver(e2eStore, circleStore, coordinator)

        val sameEpochAck = receiver.acceptCircleJoin(
            buildWatchJoinPayload("req-same", linkId, phoneKey, watchCoreKey, circleId, secret1, epoch = 1L),
        )
        assertFalse(sameEpochAck.joined)
        assertEquals(WearCircleJoinReasons.BEHIND, sameEpochAck.reason)

        val currentAck = receiver.acceptCircleJoin(
            buildWatchJoinPayload("req-current", linkId, phoneKey, watchCoreKey, circleId, secret3, epoch = 3L),
        )
        assertTrue(currentAck.joined)
        assertEquals(3L, circleStore.existing(WATCH_DEVICE_ID)?.identity?.epoch)
        coVerify(exactly = 1) { coordinator.publishIfLive(watchEntry) }
    }

    private fun aheadPeer(circleId: String, phoneKey: E2eDeviceKey) =
        com.sza.fastmediasorter.wear.data.exchange.WearDirectoryDevice(
            deviceId = "AHEADPC000000000000001",
            name = "PC",
            product = "fms-windows",
            isOnline = true,
            kem = phoneKey.kem,
            sealsCapable = true,
            circleCapable = true,
            circle = com.sza.core.exchange.directory.DeviceExchangeCircleRecord(
                version = 1,
                id = circleId,
                epoch = 3L,
                tag = "ahead-tag",
            ),
        )

    @Suppress("LongParameterList")
    private fun buildWatchJoinPayload(
        requestId: String,
        linkId: String,
        phoneKey: E2eDeviceKey,
        watchCoreKey: E2eDeviceKey,
        circleId: String,
        secret: ByteArray,
        epoch: Long,
    ): WearCircleJoinPayload {
        val box = CircleJoinBox.seal(
            identity = CircleIdentity(circleId, secret, epoch = epoch),
            contextRef = linkId,
            method = CircleJoinBox.METHOD_WATCH,
            proof = null,
            self = E2eSelf(PHONE_DEVICE_ID, phoneKey),
            joiner = E2eRecipient(WATCH_DEVICE_ID, watchCoreKey.publicKey),
            nowMs = FIXED_NOW_MS,
        )
        return WearCircleJoinPayload(
            requestId = requestId,
            linkId = linkId,
            watchDeviceId = WATCH_DEVICE_ID,
            phoneDeviceId = PHONE_DEVICE_ID,
            phoneE2eKem = phoneKey.kem,
            boxJson = box.toString(),
        )
    }

    private fun createReceiver(
        e2eStore: FakeWearExchangeE2eStore,
        circleStore: WearExchangeCircleStore,
        coordinator: WearExchangeCircleCoordinator,
    ): WearExchangeHandoverReceiver {
        val entryStore = mockk<WearExchangeEntryStore> {
            coEvery { all() } returns listOf(watchEntry)
            coEvery { entries } returns MutableStateFlow(listOf(watchEntry))
        }
        return WearExchangeHandoverReceiver(
            accounts = mockk<WearExchangeAccountRepository>(relaxed = true),
            entryStore = entryStore,
            e2eStore = e2eStore,
            circleStore = circleStore,
            circleCoordinator = coordinator,
            sendReply = { _, _, _ -> },
        )
    }

    private class InMemoryWearCircleStore : WearExchangeCircleStore {
        private val map = linkedMapOf<String, CircleMembershipState>()
        private val changes = MutableSharedFlow<String>(extraBufferCapacity = 4)
        override val stateChanges: Flow<String> = changes
        override suspend fun existing(deviceId: String): CircleMembershipState? = map[deviceId]
        override suspend fun save(deviceId: String, state: CircleMembershipState): Boolean {
            map[deviceId] = state
            changes.tryEmit(deviceId)
            return true
        }
        override suspend fun forget(deviceId: String) {
            map.remove(deviceId)
            changes.tryEmit(deviceId)
        }
    }

    private companion object {
        const val WATCH_DEVICE_ID = "WATCHDEVICEID000000001"
        const val PHONE_DEVICE_ID = "PHONEDEVICEID000000001"
        const val FIXED_NOW_MS = 1_766_800_000_000L
    }
}
