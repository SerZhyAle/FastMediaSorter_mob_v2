package com.sza.fastmediasorter.data.remote.sftp.anywhere

import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.e2e.E2eRandom
import com.sza.fastmediasorter.data.cloud.GoogleDriveSftpRendezvousDataSource
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remote.sftp.server.SftpServerIdentityStore
import com.sza.fastmediasorter.data.repository.settings.SftpRendezvousIdentityStore
import com.sza.fastmediasorter.data.repository.settings.SftpServerSettingsStore
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.utils.SshFingerprintNormalizer
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A stop's offline record and the online record of the restart that follows it are written in generation order,
 * so the share that runs is never left advertised offline.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SftpDriveRendezvousPublisherTest {

    private val persisted = mutableListOf<String>()
    private val written = mutableListOf<SftpRendezvousDevice>()
    private val writtenResources = mutableListOf<SftpRendezvousResource>()
    private val offlineGate = CompletableDeferred<Unit>()

    private val store = mockk<GoogleDriveSftpRendezvousDataSource> {
        coEvery { writeDevice(any()) } coAnswers {
            val device = firstArg<SftpRendezvousDevice>()
            if (device.presence == SftpRendezvousDevice.PRESENCE_OFFLINE) offlineGate.await()
            persisted += device.presence
            written += device
            Result.success(Unit)
        }
        coEvery { writeResource(any()) } coAnswers {
            writtenResources += firstArg<SftpRendezvousResource>()
            Result.success(Unit)
        }
        coEvery { snapshot(any()) } returns Result.failure(IllegalStateException("no Drive in a unit test"))
    }
    private val identityStore = mockk<SftpServerIdentityStore> {
        coEvery { hostKeyFingerprint() } returns HOST_KEY
    }
    private val settings = mockk<SftpServerSettingsStore> {
        every { driveAccessShared } returns flowOf(false)
    }
    private val shareNameResolver = mockk<SftpShareNameResolver> {
        coEvery { resolve() } returns SHARE_FOLDER_NAME
    }
    private val ids = mockk<SftpRendezvousIdentityStore> {
        coEvery { deviceId() } returns DEVICE_ID
        coEvery { deviceName() } returns "Test Phone (FMS)"
        coEvery { resourceIdFor(any()) } returns SftpRendezvousIdentityStore.ResourceBinding(RESOURCE_ID, null)
    }

    @Test
    fun `an offline write still in flight cannot land after the restart's online record`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val appScope = TestScope(dispatcher)
            val publisher = publisher(appScope, dispatcher, keylessComposer())

            publisher.start(PORT) { emptyList() }
            runCurrent()
            publisher.stop()
            runCurrent()
            publisher.start(PORT) { emptyList() }
            runCurrent()
            offlineGate.complete(Unit)
            runCurrent()

            assertEquals(SftpRendezvousDevice.PRESENCE_ONLINE, persisted.last())
            publisher.stop()
            appScope.cancelScope()
        }
    }

    @Test
    fun `a restart before the offline write drops it`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val appScope = TestScope(dispatcher)
            val publisher = publisher(appScope, dispatcher, keylessComposer())
            offlineGate.complete(Unit)

            publisher.start(PORT) { emptyList() }
            runCurrent()
            publisher.stop()
            publisher.start(PORT) { emptyList() }
            runCurrent()

            assertEquals(
                listOf(SftpRendezvousDevice.PRESENCE_ONLINE, SftpRendezvousDevice.PRESENCE_ONLINE),
                persisted,
            )
            appScope.cancelScope()
        }
    }

    @Test
    fun `the written record carries key and both capabilities only when a key exists`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val keyedScope = TestScope(dispatcher)
            val key = E2eDeviceKey.generate()
            val publisher = publisher(keyedScope, dispatcher, DriveDeviceRecordComposer(keyStoreOf(key)))

            publisher.start(PORT) { emptyList() }
            runCurrent()

            val device = written.single()
            assertEquals(key.kem, device.e2eKem)
            assertTrue(
                device.capabilities.containsAll(
                    listOf(SftpRendezvousDevice.CAPABILITY_E2E_V1, SftpRendezvousDevice.CAPABILITY_COMMAND_V1)
                )
            )
            publisher.stop()
            keyedScope.cancelScope()

            val keylessScope = TestScope(dispatcher)
            written.clear()
            val keyless = publisher(keylessScope, dispatcher, keylessComposer())
            keyless.start(PORT) { emptyList() }
            runCurrent()

            val bare = written.single()
            assertNull(bare.e2eKem)
            assertTrue(bare.capabilities.isEmpty())
            keyless.stop()
            keylessScope.cancelScope()
        }
    }

    @Test
    fun `published Drive resource carries shared folder name and host key identity`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val appScope = TestScope(dispatcher)
            val publisher = publisher(appScope, dispatcher, keylessComposer())
            offlineGate.complete(Unit)

            publisher.start(PORT) { emptyList() }
            runCurrent()

            val resource = writtenResources.single()
            assertEquals(SHARE_FOLDER_NAME, resource.name)
            assertEquals(SshFingerprintNormalizer.canonical(HOST_KEY), resource.hostKeyFingerprint)
            assertEquals("/", resource.identityRoot)
            publisher.stop()
            appScope.cancelScope()
        }
    }

    @Test
    fun `personal mode attaches drive-scoped circle tag and keeps item X descriptor null`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val appScope = TestScope(dispatcher)
            val key = E2eDeviceKey.generate()
            val circleId = E2eBytes.b64url(E2eRandom.secure.next(CircleCrypto.CIRCLE_ID_LENGTH))
            val secret = E2eRandom.secure.next(CircleCrypto.SECRET_LENGTH)
            val identity = CircleIdentity(circleId, secret, 1L)
            val personalState = CircleMembershipState.strict().link(identity, emptyMap())
            val circleStore = circleStoreOf(personalState)
            val publisher = publisher(
                appScope,
                dispatcher,
                DriveDeviceRecordComposer(keyStoreOf(key), circleStore),
            )
            offlineGate.complete(Unit)

            publisher.start(PORT) { listOf("192.168.1.5") }
            runCurrent()

            val device = written.single()
            assertTrue(SftpRendezvousDevice.CAPABILITY_CIRCLE_V1 in device.capabilities)
            assertNotNull(device.circle)
            assertTrue(
                CircleCrypto.isMember(
                    identity,
                    CircleCrypto.driveScope(),
                    DEVICE_ID,
                    key.kem,
                    device.capabilities,
                    device.circle,
                ),
            )
            val serverScope = CircleCrypto.serverScope("exchange.example.test:8443", "alice")
            assertFalse(
                CircleCrypto.isMember(identity, serverScope, DEVICE_ID, key.kem, device.capabilities, device.circle),
            )
            // Item X opt-in stays intact: descriptor remains null even in CircleMode.PERSONAL.
            assertNull(writtenResources.single().descriptor)
            publisher.stop()
            appScope.cancelScope()

            val strictScope = TestScope(dispatcher)
            written.clear()
            writtenResources.clear()
            val strictPublisher = publisher(
                strictScope,
                dispatcher,
                DriveDeviceRecordComposer(keyStoreOf(key), circleStoreOf(CircleMembershipState.strict())),
            )
            strictPublisher.start(PORT) { listOf("192.168.1.5") }
            runCurrent()
            assertNull(written.single().circle)
            assertTrue(SftpRendezvousDevice.CAPABILITY_CIRCLE_V1 in written.single().capabilities)
            strictPublisher.stop()
            strictScope.cancelScope()
        }
    }

    private fun publisher(
        appScope: TestScope,
        dispatcher: TestDispatcher,
        composer: DriveDeviceRecordComposer
    ) = SftpDriveRendezvousPublisher(
        store,
        identityStore,
        settings,
        ids,
        composer,
        shareNameResolver,
        appScope,
        dispatcher,
    )

    private fun keylessComposer(): DriveDeviceRecordComposer = DriveDeviceRecordComposer(keyStoreOf(null))

    private fun keyStoreOf(key: E2eDeviceKey?): DeviceExchangeE2eKeyStore =
        mockk { coEvery { keyFor(any()) } returns key }

    private fun circleStoreOf(state: CircleMembershipState): DeviceExchangeCircleStore =
        mockk { coEvery { this@mockk.state(any()) } returns state }

    private fun TestScope.cancelScope() = coroutineContext[kotlinx.coroutines.Job]?.cancel()

    private companion object {
        const val PORT = 2222
        const val DEVICE_ID = "AAAAAAAAAAAAAAAAAAAAAA"
        const val RESOURCE_ID = "q3Vb7YtK0xP2mN9sLfR4wA"
        const val SHARE_FOLDER_NAME = "lab-family"
        val HOST_KEY = "ab".repeat(32)
    }
}
