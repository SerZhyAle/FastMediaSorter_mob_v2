package com.sza.fastmediasorter.domain.usecase.exchange

import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.fastmediasorter.data.remote.exchange.CircleMembershipManager
import com.sza.fastmediasorter.data.remote.exchange.CircleWireTransport
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManageAccessModeUseCaseTest {

    private val memberEntry = DeviceExchangeAccountEntry(
        host = "exchange.example.test",
        port = 8443,
        login = "owner",
        deviceId = "dev-access-mode-000001",
        pinnedCertificate = null,
        publicEndpoint = "exchange.example.test:8443",
        features = listOf(
            DeviceExchangeAccountEntry.FEATURE_SEALED,
            DeviceExchangeAccountEntry.FEATURE_CIRCLE,
        ),
        accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
    )

    @Test
    fun switchingStrictToPersonalBootstrapsAndPublishesCircleRecord() = runTest {
        val store = FakeCircleStore()
        val key = E2eDeviceKey.generate()
        val keyStore = FakeKeyStore(mapOf(memberEntry.deviceId to key))
        val published = mutableListOf<DeviceExchangeCircleRecord?>()
        val useCase = createUseCase(listOf(memberEntry), store, keyStore, published)

        assertEquals(CircleMode.STRICT, useCase.mode.first())
        assertTrue(useCase.canSwitchMode.first())

        assertTrue(useCase.setMode(CircleMode.PERSONAL))
        assertEquals(CircleMode.PERSONAL, useCase.mode.first())
        val saved = store.state(memberEntry.deviceId)
        assertNotNull(saved.identity)
        assertEquals(1L, saved.identity!!.epoch)
        assertEquals(1, published.size)
        assertNotNull(published.single())
    }

    @Test
    fun switchingPersonalToStrictPreservesCircleIdentityAndClearsPublishedRecord() = runTest {
        val store = FakeCircleStore()
        val key = E2eDeviceKey.generate()
        val keyStore = FakeKeyStore(mapOf(memberEntry.deviceId to key))
        val published = mutableListOf<DeviceExchangeCircleRecord?>()
        val useCase = createUseCase(listOf(memberEntry), store, keyStore, published)

        useCase.setMode(CircleMode.PERSONAL)
        val originalCircleId = store.state(memberEntry.deviceId).identity!!.circleId

        assertTrue(useCase.setMode(CircleMode.STRICT))
        assertEquals(CircleMode.STRICT, useCase.mode.first())
        assertNull(published.last())
        assertEquals(originalCircleId, store.state(memberEntry.deviceId).identity!!.circleId)

        // Switching back to PERSONAL reuses the same circle identity without re-bootstrapping.
        assertTrue(useCase.setMode(CircleMode.PERSONAL))
        assertEquals(originalCircleId, store.state(memberEntry.deviceId).identity!!.circleId)
        assertNotNull(published.last())
    }

    @Test
    fun guestOnlyAccountCannotSwitchAccessMode() = runTest {
        val guestEntry = memberEntry.copy(accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_GUEST)
        val store = FakeCircleStore()
        val keyStore = FakeKeyStore(emptyMap())
        val published = mutableListOf<DeviceExchangeCircleRecord?>()
        val useCase = createUseCase(listOf(guestEntry), store, keyStore, published)

        assertFalse(useCase.canSwitchMode.first())
        assertFalse(useCase.setMode(CircleMode.PERSONAL))
        assertTrue(published.isEmpty())
    }

    private fun createUseCase(
        entries: List<DeviceExchangeAccountEntry>,
        store: FakeCircleStore,
        keyStore: FakeKeyStore,
        published: MutableList<DeviceExchangeCircleRecord?>,
    ): ManageAccessModeUseCase {
        val membership = CircleMembershipManager(
            store,
            keyStore,
            object : CircleWireTransport {
                override suspend fun send(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) = Unit
            },
        )
        return ManageAccessModeUseCase(
            accountsFlow = MutableStateFlow(entries),
            circleStore = store,
            e2eKeyStore = keyStore,
            circleMembership = membership,
            publishRecord = { _, record -> published += record },
        )
    }

    private class FakeCircleStore : DeviceExchangeCircleStore {
        private val states = LinkedHashMap<String, CircleMembershipState>()
        override val stateChanges = MutableSharedFlow<String>(extraBufferCapacity = 8)
        override suspend fun existing(deviceId: String): CircleMembershipState? = states[deviceId]
        override suspend fun save(deviceId: String, state: CircleMembershipState): Boolean {
            states[deviceId] = state
            stateChanges.tryEmit(deviceId)
            return true
        }
        override suspend fun forget(deviceId: String) {
            states.remove(deviceId)
            stateChanges.tryEmit(deviceId)
        }
    }

    private class FakeKeyStore(private val map: Map<String, E2eDeviceKey>) : DeviceExchangeE2eKeyStore {
        override suspend fun keyFor(deviceId: String): E2eDeviceKey? = map[deviceId]
        override suspend fun existing(deviceId: String): E2eDeviceKey? = map[deviceId]
        override suspend fun forget(deviceId: String) = Unit
    }
}
