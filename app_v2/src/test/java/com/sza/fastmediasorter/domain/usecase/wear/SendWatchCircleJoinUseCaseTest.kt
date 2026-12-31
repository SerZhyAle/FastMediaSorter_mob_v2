package com.sza.fastmediasorter.domain.usecase.wear

import com.google.gson.JsonParser
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleJoinBox
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.e2e.E2eDeviceKey
import com.sza.core.exchange.e2e.E2eRandom
import com.sza.core.exchange.e2e.E2eSelf
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.data.repository.ExchangeE2eRepository
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.WearCircleAutoJoinRequest
import com.sza.fastmediasorter.domain.model.WearCircleJoinPayload
import com.sza.fastmediasorter.domain.model.WearCircleJoinReasons
import com.sza.fastmediasorter.domain.repository.WearCircleHandoverDelivery
import com.sza.fastmediasorter.domain.repository.WearCircleHandoverGateway
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey as LegacyE2eDeviceKey

/**
 * FMSAND-6069: verifies phone-side item DG key outranking, one-shot HPKE Auth `circle-join:<linkId>`
 * (`method: "watch"`) sealing and verification, STRICT guard, flavor no-op isolation, and auto-join handling.
 */
class SendWatchCircleJoinUseCaseTest {

    private val entry = DeviceExchangeAccountEntry(
        host = "exchange.example.net",
        port = 44_022,
        login = "owner.home",
        deviceId = PHONE_DEVICE_ID,
        pinnedCertificate = null,
    )

    @Test
    fun `delivers verifiable HPKE Auth watch circle-join box, pins watch key per item DG, and admits watch`() =
        runTest {
            val phoneLegacyKey = LegacyE2eDeviceKey.generate()
            val watchCoreKey = E2eDeviceKey.generate()
            val circleId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { (it + 1).toByte() })
            val circleSecret = ByteArray(CircleCrypto.SECRET_LENGTH) { (it + 10).toByte() }
            val identity = CircleIdentity(circleId, circleSecret, epoch = 4L)
            val initialState = CircleMembershipState.strict().link(identity, emptyMap())

            val circleStore = InMemoryCircleStore(mutableMapOf(PHONE_DEVICE_ID to initialState))
            val e2eKeyStore = mockk<DeviceExchangeE2eKeyStore> {
                coEvery { existing(PHONE_DEVICE_ID) } returns phoneLegacyKey
            }
            val e2eRepository = mockk<ExchangeE2eRepository>(relaxed = true)
            val accounts = mockk<DeviceExchangeAccountRepository> {
                every { entries } returns MutableStateFlow(listOf(entry))
            }
            val sent = mutableListOf<Pair<String, WearCircleJoinPayload>>()
            val gateway = object : WearCircleHandoverGateway {
                override suspend fun isSupported(): Boolean = true
                override suspend fun sendCircleJoin(
                    nodeId: String,
                    payload: WearCircleJoinPayload,
                ): WearCircleHandoverDelivery {
                    sent += nodeId to payload
                    return WearCircleHandoverDelivery.Sent
                }
            }
            val useCase = SendWatchCircleJoinUseCase(
                circleStore = circleStore,
                e2eKeyStore = e2eKeyStore,
                e2eRepository = e2eRepository,
                accounts = accounts,
                gateway = gateway,
                nowMs = { FIXED_NOW_MS },
                random = E2eRandom.secure,
            )

            val delivery = useCase.deliverToWatch(entry, "node-watch-1", WATCH_DEVICE_ID, watchCoreKey.kem)

            assertEquals(WearCircleHandoverDelivery.Sent, delivery)
            coVerify(exactly = 1) { e2eRepository.trustHandedOver(entry, WATCH_DEVICE_ID, watchCoreKey.kem) }
            assertEquals(watchCoreKey.kem, circleStore.existing(PHONE_DEVICE_ID)?.trusted?.get(WATCH_DEVICE_ID))

            val (nodeId, payload) = sent.single()
            assertEquals("node-watch-1", nodeId)
            assertEquals(WATCH_DEVICE_ID, payload.watchDeviceId)
            assertEquals(PHONE_DEVICE_ID, payload.phoneDeviceId)

            // Verify watch can open the HPKE Auth box with method = "watch" and proof = null.
            val box = JsonParser.parseString(payload.boxJson).asJsonObject
            val opened = CircleJoinBox.open(
                box = box,
                contextRef = payload.linkId,
                method = CircleJoinBox.METHOD_WATCH,
                self = E2eSelf(WATCH_DEVICE_ID, watchCoreKey),
                trustsSender = { id, key -> id == PHONE_DEVICE_ID && E2eBytes.b64url(key) == payload.phoneE2eKem },
                verifyProof = { _, proof -> proof == null },
            )
            assertNotNull(opened)
            assertEquals(circleId, opened?.identity?.circleId)
            assertEquals(4L, opened?.identity?.epoch)
            assertArrayEquals(circleSecret, opened?.identity?.secret)
        }

    @Test
    fun `keeps STRICT phone entry unlinked and sends no circle-join box while still pinning watch key`() = runTest {
        val watchCoreKey = E2eDeviceKey.generate()
        val circleStore = InMemoryCircleStore(mutableMapOf(PHONE_DEVICE_ID to CircleMembershipState.strict()))
        val e2eRepository = mockk<ExchangeE2eRepository>(relaxed = true)
        val gateway = mockk<WearCircleHandoverGateway> {
            coEvery { isSupported() } returns true
        }
        val useCase = SendWatchCircleJoinUseCase(
            circleStore = circleStore,
            e2eKeyStore = mockk(relaxed = true),
            e2eRepository = e2eRepository,
            accounts = mockk(relaxed = true),
            gateway = gateway,
            nowMs = { FIXED_NOW_MS },
            random = E2eRandom.secure,
        )

        val result = useCase.deliverToWatch(entry, "node-watch-1", WATCH_DEVICE_ID, watchCoreKey.kem)

        assertEquals(WearCircleHandoverDelivery.Failed(WearCircleJoinReasons.NOT_LINKED), result)
        coVerify(exactly = 1) { e2eRepository.trustHandedOver(entry, WATCH_DEVICE_ID, watchCoreKey.kem) }
        coVerify(exactly = 0) { gateway.sendCircleJoin(any(), any()) }
        assertNull(circleStore.existing(PHONE_DEVICE_ID)?.identity)
    }

    @Test
    fun `no-op gateway returns NotSupported without touching circle or e2e stores`() = runTest {
        val watchCoreKey = E2eDeviceKey.generate()
        val e2eRepository = mockk<ExchangeE2eRepository>(relaxed = true)
        val noOpGateway = object : WearCircleHandoverGateway {
            override suspend fun isSupported(): Boolean = false
            override suspend fun sendCircleJoin(
                nodeId: String,
                payload: WearCircleJoinPayload,
            ): WearCircleHandoverDelivery = WearCircleHandoverDelivery.NotSupported
        }
        val useCase = SendWatchCircleJoinUseCase(
            circleStore = InMemoryCircleStore(),
            e2eKeyStore = mockk(relaxed = true),
            e2eRepository = e2eRepository,
            accounts = mockk(relaxed = true),
            gateway = noOpGateway,
            nowMs = { FIXED_NOW_MS },
            random = E2eRandom.secure,
        )

        assertEquals(
            WearCircleHandoverDelivery.NotSupported,
            useCase.deliverToWatch(entry, "node-1", WATCH_DEVICE_ID, watchCoreKey.kem),
        )
        coVerify(exactly = 0) { e2eRepository.trustHandedOver(any(), any(), any()) }
    }

    @Test
    fun `auto-join request resolves matching entry identity and delivers box`() = runTest {
        val phoneLegacyKey = LegacyE2eDeviceKey.generate()
        val watchCoreKey = E2eDeviceKey.generate()
        val identity = CircleIdentity(
            E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 9 }),
            ByteArray(CircleCrypto.SECRET_LENGTH) { 8 },
            epoch = 2L,
        )
        val circleStore = InMemoryCircleStore(
            mutableMapOf(PHONE_DEVICE_ID to CircleMembershipState.strict().link(identity, emptyMap())),
        )
        val e2eKeyStore = mockk<DeviceExchangeE2eKeyStore> {
            coEvery { existing(PHONE_DEVICE_ID) } returns phoneLegacyKey
        }
        val accounts = mockk<DeviceExchangeAccountRepository> {
            every { entries } returns MutableStateFlow(listOf(entry))
        }
        var delivered = false
        val gateway = object : WearCircleHandoverGateway {
            override suspend fun isSupported(): Boolean = true
            override suspend fun sendCircleJoin(
                nodeId: String,
                payload: WearCircleJoinPayload,
            ): WearCircleHandoverDelivery {
                delivered = true
                return WearCircleHandoverDelivery.Sent
            }
        }
        val useCase = SendWatchCircleJoinUseCase(
            circleStore = circleStore,
            e2eKeyStore = e2eKeyStore,
            e2eRepository = mockk(relaxed = true),
            accounts = accounts,
            gateway = gateway,
            nowMs = { FIXED_NOW_MS },
            random = E2eRandom.secure,
        )
        val request = WearCircleAutoJoinRequest(
            requestId = "auto-1",
            entryIdentity = entry.identity,
            watchDeviceId = WATCH_DEVICE_ID,
            watchE2eKem = watchCoreKey.kem,
        )

        assertEquals(WearCircleHandoverDelivery.Sent, useCase.handleAutoJoinRequest("node-1", request))
        assertTrue(delivered)
    }

    @Test
    fun `behind phone refuses deliverToWatch and auto-join without admitting watch`() = runTest {
        val phoneLegacyKey = LegacyE2eDeviceKey.generate()
        val watchCoreKey = E2eDeviceKey.generate()
        val circleId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 3 })
        val epoch1 = CircleIdentity(circleId, ByteArray(CircleCrypto.SECRET_LENGTH) { 4 }, epoch = 1L)
        val circleStore = InMemoryCircleStore(
            mutableMapOf(PHONE_DEVICE_ID to CircleMembershipState.strict().link(epoch1, emptyMap())),
        )
        val e2eKeyStore = mockk<DeviceExchangeE2eKeyStore> {
            coEvery { existing(PHONE_DEVICE_ID) } returns phoneLegacyKey
        }
        val accounts = mockk<DeviceExchangeAccountRepository> {
            every { entries } returns MutableStateFlow(listOf(entry))
        }
        var sentCount = 0
        val gateway = object : WearCircleHandoverGateway {
            override suspend fun isSupported(): Boolean = true
            override suspend fun sendCircleJoin(
                nodeId: String,
                payload: WearCircleJoinPayload,
            ): WearCircleHandoverDelivery {
                sentCount++
                return WearCircleHandoverDelivery.Sent
            }
        }
        val aheadPeer = com.sza.fastmediasorter.domain.model.SftpRendezvousDevice(
            deviceId = "AHEADPEER000000000001",
            deviceName = "PC",
            product = "fms-windows",
            productVersion = null,
            platform = "windows",
            roles = emptyList(),
            presence = com.sza.fastmediasorter.domain.model.SftpRendezvousDevice.PRESENCE_ONLINE,
            updatedAtMs = FIXED_NOW_MS,
            writtenAtMs = FIXED_NOW_MS,
            ttlSeconds = 60L,
            circle = com.sza.core.exchange.directory.DeviceExchangeCircleRecord(
                version = 1,
                id = circleId,
                epoch = 2L,
                tag = "ahead-tag",
            ),
        )
        val useCase = SendWatchCircleJoinUseCase(
            circleStore = circleStore,
            e2eKeyStore = e2eKeyStore,
            e2eRepository = mockk(relaxed = true),
            accounts = accounts,
            gateway = gateway,
            nowMs = { FIXED_NOW_MS },
            random = E2eRandom.secure,
            directoryProvider = { listOf(aheadPeer) },
        )
        val delivery = useCase.deliverToWatch(entry, "node-1", WATCH_DEVICE_ID, watchCoreKey.kem)
        assertEquals(WearCircleHandoverDelivery.Failed(WearCircleJoinReasons.BEHIND), delivery)
        assertEquals(0, sentCount)
        assertNull(circleStore.existing(PHONE_DEVICE_ID)?.trusted?.get(WATCH_DEVICE_ID))
    }

    private class InMemoryCircleStore(
        private val map: MutableMap<String, CircleMembershipState> = linkedMapOf(),
    ) : DeviceExchangeCircleStore {
        override suspend fun existing(deviceId: String): CircleMembershipState? = map[deviceId]
        override suspend fun save(deviceId: String, state: CircleMembershipState): Boolean {
            map[deviceId] = state
            return true
        }
        override suspend fun forget(deviceId: String) {
            map.remove(deviceId)
        }
    }

    private companion object {
        const val PHONE_DEVICE_ID = "PHONEDEVICEID000000001"
        const val WATCH_DEVICE_ID = "WATCHDEVICEID000000001"
        const val FIXED_NOW_MS = 1_766_800_000_000L
    }
}
