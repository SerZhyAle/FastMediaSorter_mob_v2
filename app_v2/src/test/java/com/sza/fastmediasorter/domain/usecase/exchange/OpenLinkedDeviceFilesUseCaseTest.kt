package com.sza.fastmediasorter.domain.usecase.exchange

import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeAttachResult
import com.sza.fastmediasorter.domain.model.ExchangeDirectoryListing
import com.sza.fastmediasorter.domain.model.ExchangeDirectoryRules
import com.sza.fastmediasorter.domain.model.ExchangeDirectorySource
import com.sza.fastmediasorter.domain.model.ExchangeDirectoryView
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SftpPairingPayload
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.testing.fakes.FakeResourceRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OpenLinkedDeviceFilesUseCaseTest {

    private val entry = DeviceExchangeAccountEntry(
        host = "exchange.example",
        port = 7443,
        login = "owner",
        deviceId = "self-phone",
        pinnedCertificate = null,
    )

    private fun capabilities(localNetwork: Boolean = true) = MediaCapabilities(
        supportsVideo = true,
        supportsAudio = true,
        supportsImages = true,
        supportsDocuments = true,
        supportsEpub = true,
        supportsCloud = true,
        supportsLocalNetworkSources = localNetwork,
        supportsDefaultPlayer = false,
        supportsCast = false,
        supportsMicRecording = false,
        supportsVrPlayer = false,
        supportsWearCompanion = false,
    )

    @Test
    fun `single offered folder returns OpenSingle`() = runTest {
        val resources = FakeResourceRepository().apply {
            setResources(
                listOf(
                    MediaResource(
                        id = 11L,
                        name = "Photos",
                        path = "sftp://192.168.1.5:2222/Photos",
                        type = ResourceType.SFTP,
                        exchangeAccount = entry.identity,
                        exchangeResourceId = "r-1",
                        exchangeDeviceName = "MARK",
                    )
                )
            )
        }
        val useCase = buildUseCase(
            resources = resources,
            listing = listingOf(peerDevice("pc-1", "MARK"), listOf(resourceRecord("r-1", "pc-1", "Photos"))),
        )

        val result = useCase(entry.identity, "pc-1", "MARK")

        assertEquals(OpenLinkedDeviceFilesUseCase.Outcome.OpenSingle(11L, "MARK"), result)
    }

    @Test
    fun `multiple offered folders returns OpenMultiple in display order`() = runTest {
        val resources = FakeResourceRepository().apply {
            setResources(
                listOf(
                    MediaResource(
                        id = 22L,
                        name = "Videos",
                        path = "sftp://192.168.1.5:2222/Videos",
                        type = ResourceType.SFTP,
                        displayOrder = 2,
                        exchangeAccount = entry.identity,
                        exchangeResourceId = "r-2",
                        exchangeDeviceName = "MARK",
                    ),
                    MediaResource(
                        id = 21L,
                        name = "Photos",
                        path = "sftp://192.168.1.5:2222/Photos",
                        type = ResourceType.SFTP,
                        displayOrder = 1,
                        exchangeAccount = entry.identity,
                        exchangeResourceId = "r-1",
                        exchangeDeviceName = "MARK",
                    ),
                )
            )
        }
        val useCase = buildUseCase(
            resources = resources,
            listing = listingOf(
                peerDevice("pc-1", "MARK"),
                listOf(
                    resourceRecord("r-1", "pc-1", "Photos"),
                    resourceRecord("r-2", "pc-1", "Videos"),
                ),
            ),
        )

        val result = useCase(entry.identity, "pc-1", "MARK")

        assertEquals(OpenLinkedDeviceFilesUseCase.Outcome.OpenMultiple(listOf(21L, 22L), "MARK"), result)
    }

    @Test
    fun `removed peer returns Unavailable even when cached resources remain in Room`() = runTest {
        val resources = FakeResourceRepository().apply {
            setResources(
                listOf(
                    MediaResource(
                        id = 31L,
                        name = "Photos",
                        path = "sftp://192.168.1.5:2222/Photos",
                        type = ResourceType.SFTP,
                        exchangeAccount = entry.identity,
                        exchangeResourceId = "r-1",
                        exchangeDeviceName = "RevokedPC",
                    )
                )
            )
        }
        val removedState = CircleMembershipState.restore(
            mode = CircleMode.PERSONAL,
            identity = CircleIdentity(
                E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 1 }),
                ByteArray(CircleCrypto.SECRET_LENGTH) { 2 },
                2L,
            ),
            trusted = emptyMap(),
            removedDeviceIds = setOf("pc-revoked"),
            epochRemovals = setOf("pc-revoked"),
            rejectedBoxIds = emptyList(),
        )
        val useCase = buildUseCase(
            resources = resources,
            listing = ExchangeDirectoryListing.EMPTY,
            circleState = removedState,
        )

        val result = useCase(entry.identity, "pc-revoked", "RevokedPC")

        assertEquals(OpenLinkedDeviceFilesUseCase.Outcome.Unavailable("RevokedPC"), result)
    }

    @Test
    fun `flavor without local network sources returns Unavailable immediately`() = runTest {
        val useCase = buildUseCase(
            resources = FakeResourceRepository(),
            listing = listingOf(peerDevice("pc-1", "MARK"), listOf(resourceRecord("r-1", "pc-1", "Photos"))),
            localNetwork = false,
        )

        val result = useCase(entry.identity, "pc-1", "MARK")

        assertEquals(OpenLinkedDeviceFilesUseCase.Outcome.Unavailable("MARK"), result)
    }

    @Test
    fun `unreachable server falls back to cached attached resources by device name`() = runTest {
        val resources = FakeResourceRepository().apply {
            setResources(
                listOf(
                    MediaResource(
                        id = 41L,
                        name = "Photos",
                        path = "sftp://192.168.1.5:2222/Photos",
                        type = ResourceType.SFTP,
                        exchangeAccount = entry.identity,
                        exchangeResourceId = "r-1",
                        exchangeDeviceName = "MARK",
                    )
                )
            )
        }
        val unreachableListing = ExchangeDirectoryRules.listing(
            servers = listOf(ExchangeDirectorySource.unreachable(entry.identity)),
            drive = null,
            ownDeviceIds = setOf(entry.deviceId),
            playableModes = emptySet(),
        )
        val useCase = buildUseCase(resources = resources, listing = unreachableListing)

        val result = useCase(entry.identity, "pc-1", "MARK")

        assertEquals(OpenLinkedDeviceFilesUseCase.Outcome.OpenSingle(41L, "MARK"), result)
    }

    @Test
    fun `ObservePersonalExchangeDiscoveryUseCase stays dormant in strict mode and activates on personal link`() =
        runTest {
            val accounts = mockk<DeviceExchangeAccountRepository> {
                every { entries } returns MutableStateFlow(listOf(entry))
            }
            val circleChanges = MutableSharedFlow<String>(extraBufferCapacity = 4)
            var currentState = CircleMembershipState.strict()
            val circleStore = object : DeviceExchangeCircleStore {
                override val stateChanges: Flow<String> = circleChanges
                override suspend fun existing(deviceId: String): CircleMembershipState? = currentState
                override suspend fun save(deviceId: String, state: CircleMembershipState): Boolean = true
                override suspend fun forget(deviceId: String) = Unit
            }
            val attachResources = mockk<AttachExchangeResourcesUseCase> {
                every { observe() } returns flowOf(ExchangeDirectoryView.EMPTY)
            }
            val discovery = ObservePersonalExchangeDiscoveryUseCase(
                mediaCapabilities = capabilities(localNetwork = true),
                accounts = accounts,
                circleStore = circleStore,
                attachResources = attachResources,
            )

            val emissions = mutableListOf<ExchangeDirectoryView>()
            val job = launch { discovery().collect(emissions::add) }
            testScheduler.runCurrent()
            assertTrue(emissions.isEmpty())

            currentState = CircleMembershipState.strict().link(
                CircleIdentity(
                    E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 5 }),
                    ByteArray(CircleCrypto.SECRET_LENGTH) { 6 },
                    1L,
                ),
                emptyMap(),
            )
            circleChanges.tryEmit(entry.deviceId)
            testScheduler.runCurrent()
            assertEquals(1, emissions.size)

            job.cancel()
        }

    private fun buildUseCase(
        resources: FakeResourceRepository,
        listing: ExchangeDirectoryListing,
        circleState: CircleMembershipState = CircleMembershipState.strict(),
        localNetwork: Boolean = true,
    ): OpenLinkedDeviceFilesUseCase {
        val accounts = mockk<DeviceExchangeAccountRepository> {
            every { entries } returns MutableStateFlow(listOf(entry))
        }
        val circleStore = object : DeviceExchangeCircleStore {
            override suspend fun existing(deviceId: String): CircleMembershipState? = circleState
            override suspend fun save(deviceId: String, state: CircleMembershipState): Boolean = true
            override suspend fun forget(deviceId: String) = Unit
        }
        val attachResources = mockk<AttachExchangeResourcesUseCase> {
            every { observe() } returns flowOf(ExchangeDirectoryView(listing, emptyList()))
            coEvery { attach(any(), any()) } returns ExchangeAttachResult(0, 0, 0)
        }
        return OpenLinkedDeviceFilesUseCase(
            mediaCapabilities = capabilities(localNetwork = localNetwork),
            accounts = accounts,
            circleStore = circleStore,
            attachResources = attachResources,
            resources = resources,
            resolveTimeoutMs = TEST_TIMEOUT_MS,
        )
    }

    private fun listingOf(
        device: SftpRendezvousDevice,
        resources: List<SftpRendezvousResource>,
    ): ExchangeDirectoryListing = ExchangeDirectoryRules.listing(
        servers = listOf(ExchangeDirectorySource(entry.identity, listOf(device), resources, emptyList())),
        drive = null,
        ownDeviceIds = setOf(entry.deviceId),
        playableModes = emptySet(),
    )

    private fun peerDevice(deviceId: String, name: String) = SftpRendezvousDevice(
        deviceId = deviceId,
        deviceName = name,
        product = "fms-windows",
        productVersion = null,
        platform = "windows",
        roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER),
        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
        updatedAtMs = 1_000L,
        writtenAtMs = 1_000L,
        ttlSeconds = 300L,
    )

    private fun resourceRecord(resourceId: String, deviceId: String, name: String) = SftpRendezvousResource(
        resourceId = resourceId,
        deviceId = deviceId,
        kind = SftpRendezvousResource.KIND_SFTP_SHARE,
        name = name,
        descriptor = SftpPairingPayload(listOf("192.168.1.5"), PORT, "fms", "secret", FINGERPRINT).encode(),
        updatedAtMs = 1_000L,
        writtenAtMs = 1_000L,
        ttlSeconds = 300L,
        root = name,
        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
        circleVerified = true,
    )

    private companion object {
        const val PORT = 2222
        const val TEST_TIMEOUT_MS = 1_000L
        const val FINGERPRINT = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
    }
}
