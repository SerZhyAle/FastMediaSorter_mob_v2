package com.sza.fastmediasorter.domain.usecase.exchange

import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.ExchangeResourcePeerStore
import com.sza.fastmediasorter.data.remote.exchange.ExchangeResourcePinStore
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.data.repository.ExchangeDirectoryRepository
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.domain.model.AttachmentPin
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeAttachmentState
import com.sza.fastmediasorter.domain.model.ExchangeBinding
import com.sza.fastmediasorter.domain.model.ExchangeDirectoryListing
import com.sza.fastmediasorter.domain.model.ExchangeDirectoryRules
import com.sza.fastmediasorter.domain.model.ExchangeDirectorySource
import com.sza.fastmediasorter.domain.model.ExchangeDirectoryView
import com.sza.fastmediasorter.domain.model.ExchangeListedResource
import com.sza.fastmediasorter.domain.model.ExchangePinAttempt
import com.sza.fastmediasorter.domain.model.HostPort
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SftpPairingPayload
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.domain.model.SftpTunnelAddress
import com.sza.fastmediasorter.domain.usecase.AddResourceUseCase
import com.sza.fastmediasorter.domain.usecase.SmbOperationsUseCase
import com.sza.fastmediasorter.testing.fakes.FakeResourceRepository
import com.sza.fastmediasorter.testing.fakes.FakeSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AttachExchangeResourcesUseCaseTest {

    private val entry = DeviceExchangeAccountEntry(
        host = "exchange.example",
        port = 7443,
        login = "user",
        deviceId = "me",
        pinnedCertificate = null,
    )
    private val directory = mockk<ExchangeDirectoryRepository>()
    private val listings = MutableSharedFlow<ExchangeDirectoryListing>(replay = 1, extraBufferCapacity = 8)
    private val resources = FakeResourceRepository()
    private val credentials = mockk<SmbOperationsUseCase>()
    private val accounts = mockk<DeviceExchangeAccountRepository>()
    private val pins = MemoryPins()
    private val peers = MemoryPeers()
    private val refusals = MutableStateFlow<Set<ExchangeBinding>>(emptySet())
    private val verifyPin = mockk<VerifyExchangePinUseCase>(relaxed = true)
    private val useCase = AttachExchangeResourcesUseCase(
        directory = directory,
        accounts = accounts,
        resources = resources,
        addResource = AddResourceUseCase(resources),
        credentials = credentials,
        settings = FakeSettingsRepository(),
        capabilities = mockk<CapabilityAvailability>(relaxed = true),
        pinStore = pins,
        verifyPin = verifyPin,
        peers = peers,
    )

    init {
        every { directory.observe(any()) } returns listings
        every { verifyPin.refusals } returns refusals
        every { accounts.entries } returns MutableStateFlow(listOf(entry))
        coEvery { credentials.saveSftpCredentials(any(), any(), any(), any(), any()) } returns
            Result.success(CREDENTIALS)
    }

    @Test
    fun `attach creates an SFTP resource bound to the entry and the resourceId`() = runTest {
        val listing = listingOf(record("r1", hosts = listOf("192.168.1.5", "10.0.0.5"), shareId = SHARE_ID))

        val result = useCase.attach(listing.devices.single().resources)

        assertEquals(1, result.attached)
        val made = resources.resources.single()
        assertEquals(listOf(made.id), result.createdResourceIds)
        assertEquals(ResourceType.SFTP, made.type)
        assertEquals("sftp://192.168.1.5:2222/Photos", made.path)
        assertTrue(made.scanSubdirectories)
        assertTrue(made.showSubfoldersAsItems)
        assertTrue(made.isWritable)
        assertTrue(!made.isReadOnly)
        assertEquals(entry.identity, made.exchangeAccount)
        assertEquals("r1", made.exchangeResourceId)
        assertEquals(
            listOf(
                HostPort("10.0.0.5", PORT),
                HostPort(SftpTunnelAddress.host(SHARE_ID, entry.host), entry.port),
            ),
            made.altAccessPaths,
        )
    }

    @Test
    fun `a folder already added from its code takes the binding instead of a second record`() = runTest {
        resources.setResources(
            listOf(
                MediaResource(
                    id = 4L,
                    name = "My photos",
                    path = "sftp://192.168.1.9:2222/Photos",
                    type = ResourceType.SFTP,
                    hostKeyFingerprint = FINGERPRINT,
                    isReadOnly = true,
                )
            )
        )
        val listed = record("r1", hosts = listOf("192.168.1.5"), shareId = SHARE_ID)
        val items = listingOf(listed).devices.single().resources

        val result = useCase.attach(items)

        assertEquals(1, result.attached)
        val one = resources.resources.single()
        assertEquals("My photos", one.name)
        assertTrue(one.isReadOnly)
        assertEquals("sftp://192.168.1.9:2222/Photos", one.path)
        assertEquals(entry.identity, one.exchangeAccount)
        assertEquals("r1", one.exchangeResourceId)
        assertEquals(
            listOf(
                HostPort("192.168.1.5", PORT),
                HostPort(SftpTunnelAddress.host(SHARE_ID, entry.host), entry.port),
            ),
            one.altAccessPaths,
        )
    }

    @Test
    fun `the same host key under another root is another record`() = runTest {
        resources.setResources(
            listOf(
                MediaResource(
                    id = 4L,
                    name = "Music",
                    path = "sftp://192.168.1.5:2222/Music",
                    type = ResourceType.SFTP,
                    hostKeyFingerprint = FINGERPRINT,
                )
            )
        )

        useCase.attach(listingOf(record("r1")).devices.single().resources)

        assertEquals(2, resources.resources.size)
    }

    @Test
    fun `attaching the same binding twice keeps one resource`() = runTest {
        val items = listingOf(record("r1")).devices.single().resources
        useCase.attach(items)

        val again = useCase.attach(items)

        assertEquals(0, again.attached)
        assertEquals(1, again.alreadyAttached)
        assertEquals(1, resources.resources.size)
    }

    @Test
    fun `a later record's access replaces the kept one`() = runTest {
        useCase.attach(listingOf(record("r1")).devices.single().resources)

        useCase.sync(listingOf(record("r1", hosts = listOf("192.168.1.77"))))

        assertEquals("sftp://192.168.1.77:2222/Photos", resources.resources.single().path)
    }

    @Test
    fun `offline, unpublished and revoked records never delete the bound source`() = runTest {
        useCase.attach(listingOf(record("r1")).devices.single().resources)

        val offline = useCase.sync(listingOf(record("r1", presence = SftpRendezvousDevice.PRESENCE_OFFLINE)))
        val unpublished = useCase.sync(listingOf())
        val revoked = useCase.sync(
            ExchangeDirectoryRules.listing(
                listOf(ExchangeDirectorySource(entry.identity, emptyList(), emptyList(), emptyList())),
                null,
                setOf(entry.deviceId),
                emptySet(),
            )
        )
        val unread = useCase.sync(
            ExchangeDirectoryRules.listing(
                listOf(ExchangeDirectorySource.unreachable(entry.identity)),
                null,
                emptySet(),
                emptySet(),
            )
        )

        assertEquals(ExchangeAttachmentState.UNAVAILABLE, offline.attachments.single().state)
        assertEquals(ExchangeAttachmentState.NO_LONGER_PUBLISHED, unpublished.attachments.single().state)
        assertEquals(ExchangeAttachmentState.NO_LONGER_PUBLISHED, revoked.attachments.single().state)
        assertEquals(ExchangeAttachmentState.UNAVAILABLE, unread.attachments.single().state)
        assertTrue(resources.deletedResourceIds.isEmpty())
        assertEquals(1, resources.resources.size)
    }

    @Test
    fun `a record without access or under a PIN is not attached`() = runTest {
        val noAccess = ExchangeListedResource(entry.identity, record("r1").copy(descriptor = null), true)
        val locked = ExchangeListedResource(entry.identity, record("r2").copy(pinProtected = true), true)

        val result = useCase.attach(listOf(noAccess, locked))

        assertEquals(0, result.attached)
        assertEquals(2, result.failed)
        assertTrue(resources.resources.isEmpty())
    }

    @Test
    fun `a protected item waits for its PIN and is never attached by attach`() = runTest {
        val result = useCase.attach(listOf(protectedItem("r9")))

        assertEquals(0, result.attached)
        assertEquals(0, result.failed)
        assertEquals(listOf(ExchangeBinding(entry.identity, "r9")), result.needPin)
        assertTrue(resources.resources.isEmpty())
    }

    @Test
    fun `an accepted PIN is kept and only then is the protected resource attached`() = runTest {
        coEvery { verifyPin(any(), "4711") } returns ExchangePinAttempt.ACCEPTED

        val outcome = useCase.attachProtected(protectedItem("r9"), "4711")

        assertEquals(ExchangePinAttempt.ACCEPTED, outcome)
        assertEquals("4711", pins.values[ExchangeBinding(entry.identity, "r9")])
        assertEquals("r9", resources.resources.single().exchangeResourceId)
        verify { verifyPin.accepted(ExchangeBinding(entry.identity, "r9")) }
    }

    @Test
    fun `a refused or unreachable proof attaches nothing and keeps nothing`() = runTest {
        coEvery { verifyPin(any(), any()) } returns ExchangePinAttempt.REFUSED
        assertEquals(ExchangePinAttempt.REFUSED, useCase.attachProtected(protectedItem("r9"), "0000"))

        coEvery { verifyPin(any(), any()) } returns ExchangePinAttempt.UNREACHABLE
        assertEquals(ExchangePinAttempt.UNREACHABLE, useCase.attachProtected(protectedItem("r9"), "0000"))

        assertTrue(resources.resources.isEmpty())
        assertTrue(pins.values.isEmpty())
    }

    @Test
    fun `a record that carries no usable access cannot be proven`() = runTest {
        val withheld = ExchangeListedResource(entry.identity, protectedRecord("r9").copy(descriptor = null), true)

        assertEquals(ExchangePinAttempt.FAILED, useCase.attachProtected(withheld, "4711"))
        assertEquals(ExchangePinAttempt.UNREACHABLE, useCase.renewPin(withheld, "4711"))
    }

    @Test
    fun `an attached resource shows its PIN as saved, refused or needed`() = runTest {
        coEvery { verifyPin(any(), any()) } returns ExchangePinAttempt.ACCEPTED
        val item = protectedItem("r9")
        useCase.attachProtected(item, "4711")
        val listing = listingOf(protectedRecord("r9"))
        val binding = ExchangeBinding(entry.identity, "r9")

        assertEquals(AttachmentPin.SAVED, useCase.sync(listing).attachments.single().pin)

        refusals.value = setOf(binding)
        assertEquals(AttachmentPin.NEEDED, useCase.sync(listing).attachments.single().pin)

        refusals.value = emptySet()
        pins.values.clear()
        assertEquals(AttachmentPin.NEEDED, useCase.sync(listing).attachments.single().pin)
    }

    @Test
    fun `a renewed PIN replaces the stored one only when the owner accepts it`() = runTest {
        val item = protectedItem("r9")
        val binding = ExchangeBinding(entry.identity, "r9")
        pins.values[binding] = "old"

        coEvery { verifyPin(any(), "wrong") } returns ExchangePinAttempt.REFUSED
        assertEquals(ExchangePinAttempt.REFUSED, useCase.renewPin(item, "wrong"))
        assertEquals("old", pins.values[binding])

        coEvery { verifyPin(any(), "new") } returns ExchangePinAttempt.ACCEPTED
        assertEquals(ExchangePinAttempt.ACCEPTED, useCase.renewPin(item, "new"))
        assertEquals("new", pins.values[binding])
        verify { verifyPin.accepted(binding) }
    }

    @Test
    fun `a PIN is forgotten when its resource is no longer published and the resource stays`() = runTest {
        coEvery { verifyPin(any(), any()) } returns ExchangePinAttempt.ACCEPTED
        useCase.attachProtected(protectedItem("r9"), "4711")

        useCase.sync(listingOf())

        assertTrue(pins.values.isEmpty())
        assertEquals(1, resources.resources.size)
    }

    @Test
    fun `attaching a directory record with empty hosts routes straight to the exchange tunnel`() = runTest {
        val listing = listingOf(record("r10", hosts = emptyList(), shareId = SHARE_ID))

        val result = useCase.attach(listing.devices.single().resources)

        assertEquals(1, result.attached)
        val made = resources.resources.single()
        assertEquals(listOf(made.id), result.createdResourceIds)
        val tunnelHost = SftpTunnelAddress.host(SHARE_ID, entry.host)
        assertEquals("sftp://$tunnelHost:${entry.port}/Photos", made.path)
        assertTrue(made.altAccessPaths.isEmpty())
        coVerify { credentials.saveSftpCredentials(tunnelHost, entry.port, "fms", "secret", null) }
    }

    @Test
    fun `attaching a whole-server phone share without access root keeps slash root and primary credentials`() =
        runTest {
            val phoneShare = record("r11", hosts = listOf("192.168.1.5"), shareId = SHARE_ID)
                .copy(root = null, identityRoot = "/")

            val result = useCase.attach(listingOf(phoneShare).devices.single().resources)

            assertEquals(1, result.attached)
            val made = resources.resources.single()
            val tunnelHost = SftpTunnelAddress.host(SHARE_ID, entry.host)
            assertEquals("sftp://192.168.1.5:$PORT/", made.path)
            coVerify { credentials.saveSftpCredentials("192.168.1.5", PORT, "fms", "secret", null) }
            coVerify { credentials.saveSftpCredentials(tunnelHost, entry.port, "fms", "secret", null) }
        }

    @Test
    fun `attaching an empty-host phone share without root routes to tunnel with slash root`() = runTest {
        val phoneShare = record("r12", hosts = emptyList(), shareId = SHARE_ID)
            .copy(root = null, identityRoot = null)

        val result = useCase.attach(listingOf(phoneShare).devices.single().resources)

        assertEquals(1, result.attached)
        val made = resources.resources.single()
        assertEquals(listOf(made.id), result.createdResourceIds)
        val tunnelHost = SftpTunnelAddress.host(SHARE_ID, entry.host)
        assertEquals("sftp://$tunnelHost:${entry.port}/", made.path)
        coVerify { credentials.saveSftpCredentials(tunnelHost, entry.port, "fms", "secret", null) }
    }

    @Test
    fun `attach with includeSubfolders false disables subfolder scanning and listing`() = runTest {
        val result = useCase.attach(listingOf(record("r13")).devices.single().resources, includeSubfolders = false)

        assertEquals(1, result.attached)
        val made = resources.resources.single()
        assertTrue(!made.scanSubdirectories)
        assertTrue(!made.showSubfoldersAsItems)
    }

    @Test
    fun `attach persists deviceName and sync backfills null exchangeDeviceName`() = runTest {
        val device = SftpRendezvousDevice(
            deviceId = "pc",
            deviceName = "SZAMEDIA",
            product = "fms-windows",
            productVersion = null,
            platform = "windows",
            roles = emptyList(),
            presence = SftpRendezvousDevice.PRESENCE_ONLINE,
            updatedAtMs = 0L,
            writtenAtMs = 0L,
            ttlSeconds = 0L,
        )
        val listing = ExchangeDirectoryRules.listing(
            listOf(ExchangeDirectorySource(entry.identity, listOf(device), listOf(record("r14")), emptyList())),
            null,
            setOf(entry.deviceId),
            emptySet(),
        )

        useCase.attach(listing.devices.single().resources)
        val created = resources.resources.single()
        assertEquals("SZAMEDIA", created.exchangeDeviceName)

        resources.setResources(listOf(created.copy(exchangeDeviceName = null)))
        useCase.sync(listing)
        assertEquals("SZAMEDIA", resources.resources.single().exchangeDeviceName)
    }

    @Test
    fun `personal mode auto-attaches verified circle folders without entry autoAttach and skips PIN or unverified`() =
        runTest {
            val circleId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 4 })
            val secret = ByteArray(CircleCrypto.SECRET_LENGTH) { 9 }
            val personalState = CircleMembershipState.strict()
                .link(CircleIdentity(circleId, secret, 1L), emptyMap())
            val circleStore = object : DeviceExchangeCircleStore {
                override suspend fun existing(deviceId: String): CircleMembershipState? = personalState
                override suspend fun save(deviceId: String, state: CircleMembershipState): Boolean = true
                override suspend fun forget(deviceId: String) = Unit
            }
            val personalUseCase = AttachExchangeResourcesUseCase(
                directory = mockk<ExchangeDirectoryRepository>(),
                accounts = accounts,
                resources = resources,
                addResource = AddResourceUseCase(resources),
                credentials = credentials,
                settings = FakeSettingsRepository(),
                capabilities = mockk<CapabilityAvailability>(relaxed = true),
                pinStore = pins,
                verifyPin = verifyPin,
                peers = peers,
                circleStore = circleStore,
            )
            // Pre-existing strict read-only share must keep its user settings intact when synced.
            resources.setResources(
                listOf(
                    MediaResource(
                        id = 10L,
                        name = "Strict ReadOnly",
                        path = "sftp://192.168.1.9:2222/StrictFolder",
                        type = ResourceType.SFTP,
                        hostKeyFingerprint = FINGERPRINT,
                        isReadOnly = true,
                        isWritable = false,
                        exchangeAccount = entry.identity,
                        exchangeResourceId = "r-strict-existing",
                    )
                )
            )
            val listing = listingOf(
                record("r-circle-open").copy(root = "Photos", circleVerified = true),
                protectedRecord("r-circle-pin").copy(root = "Vault", circleVerified = true),
                record("r-retained").copy(root = "Legacy", circleVerified = false),
                record("r-strict-existing").copy(root = "StrictFolder", circleVerified = true),
            )

            personalUseCase.sync(listing)

            val attachedIds = resources.resources.mapNotNull { it.exchangeResourceId }.toSet()
            assertEquals(setOf("r-strict-existing", "r-circle-open"), attachedIds)
            val strictKept = resources.resources.first { it.exchangeResourceId == "r-strict-existing" }
            assertEquals("Strict ReadOnly", strictKept.name)
            assertTrue(strictKept.isReadOnly)
            assertTrue(!strictKept.isWritable)
        }

    @Test
    fun `three concurrent sync calls attach the same autoAttach folder only once`() = runTest {
        val autoEntry = entry.copy(autoAttach = true)
        every { accounts.entries } returns MutableStateFlow(listOf(autoEntry))
        coEvery { credentials.saveSftpCredentials(any(), any(), any(), any(), any()) } coAnswers {
            delay(CONCURRENT_DELAY_MS)
            Result.success(CREDENTIALS)
        }
        val listing = listingOf(record("r-concurrent", hosts = listOf("192.168.1.5"), shareId = SHARE_ID))

        coroutineScope {
            val jobs = List(CONCURRENT_SYNCS) { async { useCase.sync(listing) } }
            jobs.awaitAll()
        }

        assertEquals(1, resources.resources.size)
        assertEquals("r-concurrent", resources.resources.single().exchangeResourceId)
    }

    @Test
    fun `two accounts on one server listing the same folder in one sync create one row`() = runTest {
        val entryA = entry.copy(login = "alice", deviceId = "me-a", autoAttach = true)
        val entryB = entry.copy(login = "bob", deviceId = "me-b", autoAttach = true)
        every { accounts.entries } returns MutableStateFlow(listOf(entryA, entryB))
        val recA = record("r-acc-a", hosts = listOf("192.168.1.5"), shareId = SHARE_ID)
        val recB = record("r-acc-b", hosts = listOf("192.168.1.5"), shareId = SHARE_ID_ALT)
        val listing = ExchangeDirectoryRules.listing(
            listOf(
                ExchangeDirectorySource(entryA.identity, emptyList(), listOf(recA), emptyList()),
                ExchangeDirectorySource(entryB.identity, emptyList(), listOf(recB), emptyList()),
            ),
            null,
            setOf(entryA.deviceId, entryB.deviceId),
            emptySet(),
        )

        useCase.sync(listing)

        assertEquals(1, resources.resources.size)
        val only = resources.resources.single()
        val expectedTunnelB = HostPort(SftpTunnelAddress.host(SHARE_ID_ALT, entryB.host), entryB.port)
        assertTrue(expectedTunnelB in only.altAccessPaths)
    }

    @Test
    fun `folder withdrawn and re-shared five times toggles availability without duplicating`() = runTest {
        val autoEntry = entry.copy(autoAttach = true)
        every { accounts.entries } returns MutableStateFlow(listOf(autoEntry))
        val initial = listingOf(record("r-cycle-0"))
        useCase.sync(initial)
        val original = resources.resources.single()
        resources.updateResource(original.copy(name = "My Drive C", isReadOnly = true, isWritable = false))

        repeat(SHARE_CYCLES) { cycle ->
            useCase.sync(listingOf())
            val gone = resources.resources.single()
            assertFalse(gone.isAvailable)
            assertEquals("My Drive C", gone.name)
            assertTrue(gone.isReadOnly)

            val nextId = if (cycle % 2 == 0) "r-cycle-0" else "r-cycle-$cycle"
            useCase.sync(listingOf(record(nextId)))
            val back = resources.resources.single()
            assertEquals(1, resources.resources.size)
            assertTrue(back.isAvailable)
            assertEquals("My Drive C", back.name)
            assertTrue(back.isReadOnly)
            assertEquals(nextId, back.exchangeResourceId)
        }

        useCase.sync(listingOf())
        val withdrawnId = resources.resources.single().id
        resources.deleteResource(withdrawnId)
        useCase.sync(listingOf())
        assertTrue(resources.resources.isEmpty())
    }

    @Test
    fun `folders of one share save each address once per pass`() = runTest {
        val items = listingOf(record("r1"), record("r2").copy(root = "Music")).devices.single().resources

        useCase.attach(items)

        assertEquals(2, resources.resources.size)
        coVerify(exactly = 1) { credentials.saveSftpCredentials("192.168.1.5", PORT, "fms", "secret", null) }
    }

    @Test
    fun `a burst seen by two watchers is applied once in its last state`() = runTest {
        useCase.attach(listingOf(record("r1")).devices.single().resources)
        val first = mutableListOf<ExchangeDirectoryView>()
        val second = mutableListOf<ExchangeDirectoryView>()
        backgroundScope.launch { useCase.observe().collect { first += it } }
        backgroundScope.launch { useCase.observe().collect { second += it } }
        runCurrent()

        val burst = (7..9).map { listingOf(record("r1", hosts = listOf("192.168.1.$it"))) }
        burst.forEach { listings.emit(it) }
        advanceTimeBy(WINDOW_MS)

        assertEquals(listOf(burst.last()), first.map { it.listing })
        assertEquals(listOf(burst.last()), second.map { it.listing })
        coVerify(exactly = 0) { credentials.saveSftpCredentials("192.168.1.7", any(), any(), any(), any()) }
        coVerify(exactly = 0) { credentials.saveSftpCredentials("192.168.1.8", any(), any(), any(), any()) }
        coVerify(exactly = 1) { credentials.saveSftpCredentials("192.168.1.9", any(), any(), any(), any()) }
    }

    @Test
    fun `a refused PIN reaches a watcher although the listing is the same`() = runTest {
        coEvery { verifyPin(any(), any()) } returns ExchangePinAttempt.ACCEPTED
        useCase.attachProtected(protectedItem("r9"), "4711")
        val seen = mutableListOf<AttachmentPin>()
        backgroundScope.launch { useCase.observe().collect { seen += it.attachments.single().pin } }
        listings.emit(listingOf(protectedRecord("r9")))
        advanceTimeBy(WINDOW_MS)

        refusals.value = setOf(ExchangeBinding(entry.identity, "r9"))
        advanceTimeBy(WINDOW_MS)

        assertEquals(listOf(AttachmentPin.SAVED, AttachmentPin.NEEDED), seen)
    }

    @Test
    fun `the same listing delivered again retries an access that was not saved`() = runTest {
        useCase.attach(listingOf(record("r1")).devices.single().resources)
        var attempts = 0
        coEvery { credentials.saveSftpCredentials("192.168.1.77", any(), any(), any(), any()) } coAnswers {
            if (attempts++ == 0) Result.failure(IllegalStateException("disk")) else Result.success(CREDENTIALS)
        }
        val moved = listingOf(record("r1", hosts = listOf("192.168.1.77")))
        backgroundScope.launch { useCase.observe().collect {} }
        listings.emit(moved)
        advanceTimeBy(WINDOW_MS)
        assertEquals("sftp://192.168.1.5:2222/Photos", resources.resources.single().path)

        listings.emit(moved)
        advanceTimeBy(WINDOW_MS)

        assertEquals("sftp://192.168.1.77:2222/Photos", resources.resources.single().path)
    }

    @Test
    fun `resource bound to revoked account is marked unavailable and rebinds to live account`() = runTest {
        val dead = entry.copy(login = "lab-main", deviceId = "dead-id", revoked = true)
        val live = entry.copy(login = "sza", deviceId = "live-id", revoked = false)
        every { accounts.entries } returns MutableStateFlow(listOf(dead, live))
        val staleResource = MediaResource(
            id = 42L,
            name = "Photos on PC",
            path = "sftp://192.168.1.5:2222/Photos",
            type = ResourceType.SFTP,
            hostKeyFingerprint = FINGERPRINT,
            exchangeAccount = dead.identity,
            exchangeResourceId = "r-old",
            isAvailable = true,
        )
        resources.setResources(listOf(staleResource))

        val emptyListing = ExchangeDirectoryRules.listing(
            servers = listOf(ExchangeDirectorySource(live.identity, emptyList(), emptyList(), emptyList())),
            drive = null,
            ownDeviceIds = setOf(live.deviceId),
            playableModes = emptySet(),
        )
        useCase.sync(emptyListing)
        assertFalse(resources.resources.single().isAvailable)

        val liveRecord = record("r-new").copy(hostKeyFingerprint = FINGERPRINT)
        val liveListing = ExchangeDirectoryRules.listing(
            servers = listOf(ExchangeDirectorySource(live.identity, emptyList(), listOf(liveRecord), emptyList())),
            drive = null,
            ownDeviceIds = setOf(live.deviceId),
            playableModes = emptySet(),
        )
        val result = useCase.attach(liveListing.devices.single().resources)
        assertEquals(1, result.attached)
        val rebound = resources.resources.single()
        assertEquals(live.identity, rebound.exchangeAccount)
        assertEquals("r-new", rebound.exchangeResourceId)
        assertTrue(rebound.isAvailable)
    }

    private fun protectedRecord(id: String) =
        record(id).copy(pinProtected = true, protectionScheme = SftpRendezvousResource.PROTECTION_PIN_V1)

    private fun protectedItem(id: String) = ExchangeListedResource(entry.identity, protectedRecord(id), true)

    @Test
    fun `a withdrawn folder of a listed computer stays in the list and says so`() = runTest {
        // Two roots make two folders: records of one identity would join into a single row.
        val kept = record("r1").copy(root = "One")
        val both = listingOf(kept, record("r2").copy(root = "Two"))
        useCase.attach(both.devices.single().resources)
        useCase.sync(both)

        useCase.sync(listingOf(kept))

        val closed = ExchangeBinding(entry.identity, "r2")
        assertTrue(peers.isWithdrawn(closed))
        assertTrue(resources.resources.none { it.isHidden })

        useCase.sync(both)

        assertFalse(peers.isWithdrawn(closed))
    }

    @Test
    fun `rows of a removed computer are hidden and come back when it is listed again`() = runTest {
        useCase.attach(listingOf(record("r1")).devices.single().resources)
        useCase.sync(listingOf(record("r1")))

        useCase.sync(listingOf())

        assertTrue(resources.resources.single().isHidden)
        assertTrue(resources.deletedResourceIds.isEmpty())

        useCase.sync(listingOf(record("r1")))

        assertFalse(resources.resources.single().isHidden)
    }

    @Test
    fun `an unread server neither hides a row nor closes its folder`() = runTest {
        useCase.attach(listingOf(record("r1")).devices.single().resources)
        val unread = ExchangeDirectoryRules.listing(
            listOf(ExchangeDirectorySource.unreachable(entry.identity)),
            null,
            emptySet(),
            emptySet(),
        )

        useCase.sync(unread)

        assertFalse(resources.resources.single().isHidden)
        assertFalse(peers.isWithdrawn(ExchangeBinding(entry.identity, "r1")))
    }

    private class MemoryPeers : ExchangeResourcePeerStore {
        private val devices = mutableMapOf<ExchangeBinding, String>()
        private val withdrawn = mutableSetOf<ExchangeBinding>()

        override fun peerDeviceId(binding: ExchangeBinding): String? = devices[binding]

        override fun rememberPeer(binding: ExchangeBinding, deviceId: String) {
            devices[binding] = deviceId
        }

        override fun isWithdrawn(binding: ExchangeBinding): Boolean = binding in withdrawn

        override fun setWithdrawn(binding: ExchangeBinding, withdrawn: Boolean): Boolean =
            if (withdrawn) this.withdrawn.add(binding) else this.withdrawn.remove(binding)
    }

    private class MemoryPins : ExchangeResourcePinStore {
        val values = mutableMapOf<ExchangeBinding, String>()

        override suspend fun pin(binding: ExchangeBinding): String? = values[binding]

        override suspend fun save(binding: ExchangeBinding, pin: String): Boolean {
            values[binding] = pin
            return true
        }

        override suspend fun forget(binding: ExchangeBinding) {
            values.remove(binding)
        }

        override suspend fun move(from: String, to: String, resourceIds: Collection<String>) = Unit
    }

    private fun listingOf(vararg records: SftpRendezvousResource): ExchangeDirectoryListing =
        ExchangeDirectoryRules.listing(
            listOf(ExchangeDirectorySource(entry.identity, emptyList(), records.toList(), emptyList())),
            null,
            setOf(entry.deviceId),
            emptySet(),
        )

    private fun record(
        id: String,
        hosts: List<String> = listOf("192.168.1.5"),
        shareId: String? = null,
        presence: String = SftpRendezvousDevice.PRESENCE_ONLINE,
    ) = SftpRendezvousResource(
        resourceId = id,
        deviceId = "pc",
        kind = SftpRendezvousResource.KIND_SFTP_SHARE,
        name = "Photos on PC",
        descriptor = SftpPairingPayload(hosts, PORT, "fms", "secret", FINGERPRINT).encode(),
        updatedAtMs = 0L,
        writtenAtMs = 0L,
        ttlSeconds = 0L,
        shareId = shareId,
        root = "Photos",
        presence = presence,
    )

    private companion object {
        const val PORT = 2222
        const val CREDENTIALS = "cred-1"
        const val SHARE_ID = "AAAAAAAAAAAAAAAAAAAAAA"

        // The last character keeps the four spare bits zero, or the address is not read as a tunnel.
        const val SHARE_ID_ALT = "BBBBBBBBBBBBBBBBBBBBBQ"
        const val FINGERPRINT = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        const val CONCURRENT_SYNCS = 3
        const val CONCURRENT_DELAY_MS = 20L
        const val SHARE_CYCLES = 5

        // Longer than the interval the use case keeps between two passes.
        const val WINDOW_MS = 1_500L
    }
}
