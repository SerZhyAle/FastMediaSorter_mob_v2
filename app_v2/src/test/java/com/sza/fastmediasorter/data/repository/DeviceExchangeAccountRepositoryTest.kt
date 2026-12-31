package com.sza.fastmediasorter.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.sza.fastmediasorter.data.local.db.ResourceDao
import com.sza.fastmediasorter.data.local.db.ResourceEntity
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAccountClient
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeTokenStore
import com.sza.fastmediasorter.data.remote.exchange.ExchangeLiveControlAccess
import com.sza.fastmediasorter.data.remote.exchange.ExchangeResourcePinStore
import com.sza.fastmediasorter.data.remote.exchange.InMemoryE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.LiveControlLookup
import com.sza.fastmediasorter.data.remote.exchange.LiveControlStream
import com.sza.fastmediasorter.data.repository.settings.DeviceExchangeAccountStore
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeAddressChange
import com.sza.fastmediasorter.domain.model.DeviceExchangeCredential
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollResult
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollment
import com.sza.fastmediasorter.domain.model.DeviceExchangeInvitation
import com.sza.fastmediasorter.domain.model.DeviceExchangeRemoval
import com.sza.fastmediasorter.domain.model.DeviceExchangeWelcome
import com.sza.fastmediasorter.domain.model.ExchangeBinding
import com.sza.fastmediasorter.domain.model.ExchangeEndpoint
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionRepository
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControlRepository
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceExchangeAccountRepositoryTest {

    private val store = DeviceExchangeAccountStore(InMemoryPreferencesStore())
    private val tokens = MemoryTokens()
    private val client = mockk<DeviceExchangeAccountClient>()
    private val pins = mockk<ExchangeResourcePinStore>(relaxed = true)
    private val resourceDao = mockk<ResourceDao>(relaxed = true)
    private val remoteControl = mockk<RemoteControlRepository>(relaxed = true)
    private val enrollment = DeviceExchangeEnrollment("Pixel", "2.6.0", listOf("resource-consumer"))
    private val password = DeviceExchangeCredential.Password("secret-value")

    private fun TestScope.repository(
        liveControl: ExchangeLiveControlAccess = ExchangeLiveControlAccess.NONE,
    ) =
        DeviceExchangeAccountRepository(
            client,
            store,
            tokens,
            pins,
            resourceDao,
            InMemoryE2eKeyStore(),
            remoteControl,
            mockk<DeviceQuestionRepository>(relaxed = true),
            StandardTestDispatcher(testScheduler),
            liveControl,
        )

    @Test
    fun `re-enrolling the same identity keeps the deviceId and the entry count`() = runTest {
        enrollAnswers(enrolled())
        val repository = repository()

        repository.enroll(SERVER_A, LOGIN, null, password, enrollment)
        val first = store.snapshot().single()
        repository.enroll(SERVER_A, LOGIN.uppercase(), null, password, enrollment)

        val held = store.snapshot().single()
        assertEquals(first.deviceId, held.deviceId)
        assertEquals(ANNOUNCED, held.publicEndpoint)
    }

    @Test
    fun `automatic re-enrollment preserves stored deviceName while explicit input updates it`() = runTest {
        val sentNames = mutableListOf<String>()
        coEvery { client.enroll(any(), any(), any()) } answers {
            sentNames += thirdArg<DeviceExchangeEnrollment>().deviceName
            enrolled()
        }
        val repository = repository()

        repository.enroll(SERVER_A, LOGIN, null, password, enrollment.copy(deviceName = "Custom Phone"))
        repository.enroll(
            SERVER_A,
            LOGIN,
            null,
            password,
            enrollment.copy(deviceName = "Pixel (FMS)", explicitDeviceName = false),
        )
        repository.enroll(
            SERVER_A,
            LOGIN,
            null,
            password,
            enrollment.copy(deviceName = "Renamed Phone", explicitDeviceName = true),
        )

        assertEquals(listOf("Custom Phone", "Custom Phone", "Renamed Phone"), sentNames)
        assertEquals("Renamed Phone", store.snapshot().single().deviceName)
    }

    @Test
    fun `removing last exchange account revokes server remote-control grants without touching Drive`() = runTest {
        coEvery { client.revokeOwnDevice(any()) } returns Unit
        enrollAnswers(enrolled())
        val repository = repository()

        repository.enroll(SERVER_A, LOGIN, null, password, enrollment)
        val entry = store.snapshot().single()
        repository.remove(entry)

        coVerify(exactly = 1) { remoteControl.revokeCarrier(RemoteTransport.SERVER) }
        coVerify(exactly = 0) { remoteControl.revokeCarrier(RemoteTransport.VIA_GD) }
    }

    @Test
    fun `re-enrolling the outgoing entry keeps it outgoing`() = runTest {
        enrollAnswers(enrolled())
        val repository = repository()
        repository.enroll(SERVER_A, LOGIN, null, password, enrollment)
        repository.enroll(SERVER_A, OTHER_LOGIN, null, password, enrollment)
        repository.setOutgoing(store.snapshot().first())

        repository.enroll(SERVER_A, LOGIN, null, password, enrollment)

        assertEquals(LOGIN, repository.outgoingEntry()?.login)
        assertEquals(listOf(true, false), store.snapshot().map { it.outgoing })
    }

    @Test
    fun `two logins on one server and one elsewhere get three deviceIds`() = runTest {
        enrollAnswers(enrolled())
        val repository = repository()

        repository.enroll(SERVER_A, LOGIN, null, password, enrollment)
        repository.enroll(SERVER_A, OTHER_LOGIN, null, password, enrollment)
        repository.enroll(SERVER_B, LOGIN, null, password, enrollment)

        assertEquals(3, store.snapshot().map { it.deviceId }.toSet().size)
    }

    @Test
    fun `an id collision on a fresh id regenerates it once`() = runTest {
        val sent = mutableListOf<String>()
        coEvery { client.enroll(any(), any(), any()) } answers {
            sent += firstArg<DeviceExchangeAccountEntry>().deviceId
            if (sent.size == 1) refused(DeviceExchangeEnvelope.REASON_ID_COLLISION) else enrolled()
        }

        val result = repository().enroll(SERVER_A, LOGIN, null, password, enrollment)

        assertTrue(result is DeviceExchangeEnrollResult.Enrolled)
        assertNotEquals(sent[0], sent[1])
        assertEquals(sent[1], store.snapshot().single().deviceId)
    }

    @Test
    fun `an enrollment with an accepted pin keeps the leaf and key it was answered on`() = runTest {
        enrollAnswers(enrolled().copy(leafFingerprint = PIN, keyFingerprint = KEY))

        repository().enroll(SERVER_A, LOGIN, PIN, password, enrollment)

        val held = store.snapshot().single()
        assertEquals(PIN, held.pinnedCertificate)
        assertEquals(KEY, held.pinnedKey)
    }

    @Test
    fun `a platform-trusted enrollment stays unpinned whatever leaf it saw`() = runTest {
        enrollAnswers(enrolled().copy(leafFingerprint = PIN, keyFingerprint = KEY))

        repository().enroll(SERVER_A, LOGIN, null, password, enrollment)

        val held = store.snapshot().single()
        assertNull(held.pinnedCertificate)
        assertNull(held.pinnedKey)
    }

    @Test
    fun `a newly accepted leaf does not inherit the key of the replaced one`() = runTest {
        store.put(held(SERVER_A).copy(pinnedCertificate = PIN, pinnedKey = KEY))
        val sent = mutableListOf<DeviceExchangeAccountEntry>()
        coEvery { client.enroll(any(), any(), any()) } answers {
            sent += firstArg<DeviceExchangeAccountEntry>()
            enrolled()
        }

        repository().enroll(SERVER_A, LOGIN, OTHER_PIN, password, enrollment)

        assertEquals(OTHER_PIN, sent.single().pinnedCertificate)
        assertNull(sent.single().pinnedKey)
    }

    @Test
    fun `first contact string pin mismatch returns CertificateNotNamed and stores nothing`() = runTest {
        enrollAnswers(DeviceExchangeEnrollResult.CertificateChanged(PIN, OTHER_PIN))

        val result = repository().enroll(SERVER_A, LOGIN, PIN, password, enrollment, pinFromString = true)

        assertEquals(DeviceExchangeEnrollResult.CertificateNotNamed(PIN, OTHER_PIN), result)
        assertTrue(store.snapshot().isEmpty())
    }

    @Test
    fun `first contact registration string pin mismatch returns CertificateNotNamed and stores nothing`() = runTest {
        val invitation = DeviceExchangeInvitation.OneTime("q3Vb7YtK0xP2mN9s-_R4wA")
        coEvery { client.register(any(), any(), any(), any()) } returns
            DeviceExchangeEnrollResult.CertificateChanged(PIN, OTHER_PIN)

        val result = repository().register(
            SERVER_A,
            LOGIN,
            PIN,
            password,
            invitation,
            enrollment,
            pinFromString = true,
        )

        assertEquals(DeviceExchangeEnrollResult.CertificateNotNamed(PIN, OTHER_PIN), result)
        assertTrue(store.snapshot().isEmpty())
    }

    @Test
    fun `a string pin for a held entry keeps the held pin and returns CertificateChanged on mismatch`() = runTest {
        store.put(held(SERVER_A).copy(pinnedCertificate = PIN, pinnedKey = KEY))
        val sent = mutableListOf<DeviceExchangeAccountEntry>()
        coEvery { client.enroll(any(), any(), any()) } answers {
            sent += firstArg<DeviceExchangeAccountEntry>()
            DeviceExchangeEnrollResult.CertificateChanged(PIN, OTHER_PIN)
        }

        val result = repository().enroll(SERVER_A, LOGIN, OTHER_PIN, password, enrollment, pinFromString = true)

        assertEquals(PIN, sent.single().pinnedCertificate)
        assertEquals(KEY, sent.single().pinnedKey)
        assertEquals(DeviceExchangeEnrollResult.CertificateChanged(PIN, OTHER_PIN), result)
    }

    @Test
    fun `a held entry pin mismatch without a string pin stays CertificateChanged`() = runTest {
        store.put(held(SERVER_A).copy(pinnedCertificate = PIN, pinnedKey = KEY))
        enrollAnswers(DeviceExchangeEnrollResult.CertificateChanged(PIN, OTHER_PIN))

        val result = repository().enroll(SERVER_A, LOGIN, null, password, enrollment)

        assertEquals(DeviceExchangeEnrollResult.CertificateChanged(PIN, OTHER_PIN), result)
    }

    @Test
    fun `a guest outgoing entry is no producer`() = runTest {
        store.put(held(SERVER_A).copy(outgoing = true, accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_GUEST))
        val repository = repository()

        assertNull(repository.producerEntry())
        assertEquals(LOGIN, repository.outgoingEntry()?.login)
    }

    @Test
    fun `an enrollment keeps the features and the account kind it was answered with`() = runTest {
        enrollAnswers(
            DeviceExchangeEnrollResult.Enrolled(
                DeviceExchangeWelcome(LOGIN, ANNOUNCED, null, listOf("clipboard"), "26.12.1", accountKind = "member")
            )
        )

        repository().enroll(SERVER_A, LOGIN, null, password, enrollment)

        val held = store.snapshot().single()
        assertEquals(listOf("clipboard"), held.features)
        assertEquals("member", held.accountKind)
        assertEquals("26.12.1", held.serverVersion)
    }

    @Test
    fun `a welcome that changes nothing leaves the entries unchanged and a new kind is kept`() = runTest {
        val entry = held(SERVER_A).copy(
            publicEndpoint = ANNOUNCED,
            features = listOf("clipboard"),
            accountKind = "guest",
            // A welcome also stamps the last answer, throttled: a fresh stamp keeps the unchanged one a no-op.
            lastAnsweredAtMs = ANSWERED_AT_MS,
        )
        store.put(entry)
        val repository = repository()
        repository.nowMs = { ANSWERED_AT_MS }
        val unchanged = DeviceExchangeWelcome(LOGIN, ANNOUNCED, null, listOf("clipboard"), null, accountKind = "guest")
        val emissions = mutableListOf<List<DeviceExchangeAccountEntry>>()
        val watcher = backgroundScope.launch { store.entries.collect { emissions += it } }
        testScheduler.runCurrent()

        repository.rememberWelcome(entry, unchanged)
        testScheduler.runCurrent()
        val afterUnchanged = emissions.size
        repository.rememberWelcome(entry, unchanged.copy(accountKind = "member"))
        testScheduler.runCurrent()
        watcher.cancel()

        assertEquals(1, afterUnchanged)
        assertEquals("member", store.snapshot().single().accountKind)

        repository.rememberWelcome(entry, unchanged.copy(serverVersion = "26.12.2"))

        assertEquals("26.12.2", store.snapshot().single().serverVersion)
    }

    @Test
    fun `a refused enrollment records nothing`() = runTest {
        enrollAnswers(refused(DeviceExchangeEnvelope.REASON_BAD_CREDENTIALS))

        repository().enroll(SERVER_A, LOGIN, null, password, enrollment)

        assertTrue(store.snapshot().isEmpty())
    }

    @Test
    fun `an address change keeps the deviceId, the token and the attachments`() = runTest {
        val entry = held(SERVER_A)
        tokens.save(entry, TOKEN)

        val outcome = repository().changeAddress(entry, SERVER_B)

        val moved = (outcome as DeviceExchangeAddressChange.Changed).entry
        assertEquals(entry.deviceId, moved.deviceId)
        assertEquals(TOKEN, tokens.token(moved))
        assertNull(tokens.token(entry))
        assertEquals(listOf(moved), store.snapshot())
        coVerify { resourceDao.rebindExchangeAccount(entry.identity, moved.identity) }
    }

    @Test
    fun `an address change carries the PIN of every bound resource to the new identity`() = runTest {
        val entry = held(SERVER_A)
        tokens.save(entry, TOKEN)
        coEvery { resourceDao.getExchangeResourceIds(entry.identity) } returns listOf("r1", "r2")

        val moved = (repository().changeAddress(entry, SERVER_B) as DeviceExchangeAddressChange.Changed).entry

        coVerify { pins.move(entry.identity, moved.identity, listOf("r1", "r2")) }
    }

    @Test
    fun `an address change preserves a newly recorded PIN on the held entry`() = runTest {
        val entry = held(SERVER_A).copy(pinnedCertificate = OTHER_PIN).also { store.put(it) }
        tokens.save(entry, TOKEN)
        store.recordPin(entry.identity, PIN, KEY)

        val moved = (repository().changeAddress(entry, SERVER_B) as DeviceExchangeAddressChange.Changed).entry

        assertEquals(PIN, moved.pinnedCertificate)
        assertEquals(KEY, moved.pinnedKey)
        val heldEntry = store.snapshot().single()
        assertEquals(PIN, heldEntry.pinnedCertificate)
        assertEquals(KEY, heldEntry.pinnedKey)
    }

    @Test
    fun `an address held by another entry of the same login is refused`() = runTest {
        val entry = held(SERVER_A)
        held(SERVER_B, deviceId = OTHER_DEVICE)

        val outcome = repository().changeAddress(entry, SERVER_B)

        assertEquals(DeviceExchangeAddressChange.IdentityTaken, outcome)
        assertEquals(2, store.snapshot().size)
    }

    @Test
    fun `removal with the server down forgets locally and keeps resources`() = runTest {
        val entry = held(SERVER_A)
        tokens.save(entry, TOKEN)
        coEvery { client.revokeOwnDevice(any()) } throws IOException("unreachable")

        val removal = repository().remove(entry)

        assertEquals(DeviceExchangeRemoval.FORGOTTEN_LOCALLY, removal)
        assertNull(tokens.token(entry))
        assertTrue(store.snapshot().isEmpty())
        coVerify(exactly = 0) { resourceDao.rebindExchangeAccount(any(), any()) }
    }

    @Test
    fun `removal with the server up revokes the entry's own device`() = runTest {
        val entry = held(SERVER_A)
        coEvery { client.revokeOwnDevice(entry) } returns Unit

        assertEquals(DeviceExchangeRemoval.REVOKED, repository().remove(entry))
    }

    @Test
    fun `a registration records the entry only once a token was stored`() = runTest {
        val invitation = DeviceExchangeInvitation.OneTime("q3Vb7YtK0xP2mN9s-_R4wA")
        coEvery { client.register(any(), any(), any(), any()) } returnsMany listOf(
            refused("login-taken"),
            enrolled(),
        )
        val repository = repository()

        repository.register(SERVER_A, LOGIN, null, password, invitation, enrollment)
        assertTrue(store.snapshot().isEmpty())
        repository.register(SERVER_A, LOGIN, null, password, invitation, enrollment)

        assertEquals(LOGIN, store.snapshot().single().login)
    }

    @Test
    fun `an account deletion forgets the entry, its token and its PINs and keeps the resources`() = runTest {
        val entry = held(SERVER_A)
        tokens.save(entry, TOKEN)
        coEvery { client.deleteAccount(entry, password) } returns Unit
        coEvery { resourceDao.getExchangeResourceIds(entry.identity) } returns listOf("r1")

        repository().deleteAccount(entry, password)

        assertTrue(store.snapshot().isEmpty())
        assertNull(tokens.token(entry))
        coVerify { pins.forget(ExchangeBinding(entry.identity, "r1")) }
        coVerify(exactly = 0) { pins.forget(ExchangeBinding("elsewhere:1/someone", "r3")) }
        coVerify(exactly = 0) { resourceDao.delete(any()) }
    }

    @Test
    fun `a refused account deletion forgets nothing`() = runTest {
        val entry = held(SERVER_A)
        tokens.save(entry, TOKEN)
        coEvery { client.deleteAccount(entry, password) } throws IOException("refused")

        runCatching { repository().deleteAccount(entry, password) }

        // Item DS makes the only producing entry the outgoing one as soon as it is stored.
        assertEquals(listOf(entry.copy(outgoing = true)), store.snapshot())
        assertEquals(TOKEN, tokens.token(entry))
    }

    @Test
    fun `sign in again fills the held address, the pin and the login`() = runTest {
        val entry = held(SERVER_A).copy(pinnedCertificate = PIN, publicEndpoint = ANNOUNCED)

        val text = checkNotNull(repository().signInAgainString(entry))

        assertEquals(SERVER_A, text.endpoint)
        assertEquals(PIN, text.fingerprint)
        assertEquals(LOGIN, text.loginHint)
        assertNull(text.invitation)
    }

    @Test
    fun `the announced address is offered only when it differs`() = runTest {
        val repository = repository()
        val entry = held(SERVER_A)

        assertNull(repository.announcedEndpoint(entry.copy(publicEndpoint = SERVER_A.toString())))
        assertEquals(SERVER_B, repository.announcedEndpoint(entry.copy(publicEndpoint = SERVER_B.toString())))
    }

    @Test
    fun `the connection string carries the announced address and the pin, never the login`() = runTest {
        val entry = held(SERVER_A).copy(pinnedCertificate = PIN, publicEndpoint = ANNOUNCED)

        val text = checkNotNull(repository().connectionString(entry))

        assertEquals(ANNOUNCED, text.endpoint.toString())
        assertEquals(PIN, text.fingerprint)
        assertNull(text.loginHint)
    }

    @Test
    fun `directory reuses live control stream without opening standalone listDirectory`() = runTest {
        val entry = held(SERVER_A)
        val liveStream = object : LiveControlStream {
            override val welcome = DeviceExchangeWelcome(LOGIN, ANNOUNCED, null, emptyList(), null)
            override suspend fun request(
                envelope: DeviceExchangeEnvelope,
                expectedTypes: Set<String>,
                timeoutMs: Long,
            ): DeviceExchangeEnvelope {
                assertEquals(DeviceExchangeEnvelope.TYPE_LIST, envelope.type)
                return DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_DIRECTORY) {
                    addProperty("revision", 7L)
                }
            }
        }
        val repository = repository(ExchangeLiveControlAccess { LiveControlLookup.Live(liveStream) })

        val directory = repository.directory(entry)

        assertEquals(7L, directory.revision)
        coVerify(exactly = 0) { client.listDirectory(any()) }
    }

    @Test
    fun `directory waits for connecting control stream before falling back to standalone`() = runTest {
        val entry = held(SERVER_A)
        val lookups = AtomicInteger(0)
        val liveStream = object : LiveControlStream {
            override val welcome = DeviceExchangeWelcome(LOGIN, ANNOUNCED, null, emptyList(), null)
            override suspend fun request(
                envelope: DeviceExchangeEnvelope,
                expectedTypes: Set<String>,
                timeoutMs: Long,
            ): DeviceExchangeEnvelope = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_DIRECTORY) {
                addProperty("revision", 12L)
            }
        }
        val repository = repository(
            ExchangeLiveControlAccess {
                if (lookups.incrementAndGet() < 3) LiveControlLookup.Connecting else LiveControlLookup.Live(liveStream)
            }
        )

        val deferred = async { repository.directory(entry) }
        advanceTimeBy(200L)
        runCurrent()

        assertEquals(12L, deferred.await().revision)
        coVerify(exactly = 0) { client.listDirectory(any()) }
    }

    @Test
    fun `concurrent directory calls for the same identity are serialized`() = runTest {
        val entry = held(SERVER_A)
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val callCount = AtomicInteger(0)
        coEvery { client.listDirectory(entry) } coAnswers {
            val active = inFlight.incrementAndGet()
            maxConcurrent.accumulateAndGet(active, ::maxOf)
            try {
                if (callCount.incrementAndGet() == 1) {
                    firstEntered.complete(Unit)
                    releaseFirst.await()
                }
                DeviceExchangeDirectory(callCount.get().toLong(), emptyList(), emptyList(), emptyList())
            } finally {
                inFlight.decrementAndGet()
            }
        }
        val repository = repository()

        val first = async { repository.directory(entry) }
        firstEntered.await()
        val second = async { repository.directory(entry) }
        runCurrent()
        assertEquals(1, inFlight.get())
        releaseFirst.complete(Unit)

        assertEquals(1L, first.await().revision)
        assertEquals(2L, second.await().revision)
        assertEquals(1, maxConcurrent.get())
    }

    @Test
    fun `enrolling new login on same server replaces revoked entry and rebinds matching folders`() = runTest {
        val dead = DeviceExchangeAccountEntry(SERVER_A.host, SERVER_A.port, LOGIN, DEVICE, null, revoked = true)
        store.put(dead)
        tokens.save(dead, TOKEN)
        val byId = sampleResource(10L, "Photos", dead.identity, "res-same")
        val byIdentity = sampleResource(11L, "Videos", dead.identity, "res-old")
        val unmatched = sampleResource(12L, "Missing", dead.identity, "res-gone")
        coEvery { resourceDao.getByExchangeAccount(dead.identity) } returns listOf(byId, byIdentity, unmatched)
        coEvery { client.listDirectory(any()) } returns DeviceExchangeDirectory(
            revision = 1L,
            devices = emptyList(),
            resources = listOf(
                sampleDirectoryResource("res-same", "Photos"),
                sampleDirectoryResource("res-new", "Videos"),
            ),
            broadcasts = emptyList(),
        )
        enrollAnswers(enrolled())

        repository().enroll(SERVER_A, OTHER_LOGIN, null, password, enrollment)

        val live = store.snapshot().single()
        assertEquals(OTHER_LOGIN, live.login)
        assertTrue(live.isLive)
        assertNull(tokens.token(dead))
        coVerify { resourceDao.rebindExchangeResource(10L, live.identity, "res-same") }
        coVerify { resourceDao.rebindExchangeResource(11L, live.identity, "res-new") }
        coVerify(exactly = 0) { resourceDao.rebindExchangeResource(12L, any(), any()) }
        coVerify { resourceDao.markExchangeAccountUnavailable(dead.identity) }
    }

    private fun sampleResource(id: Long, name: String, account: String, resId: String) = ResourceEntity(
        id = id,
        name = name,
        path = "sftp://192.168.1.5:2222/$name",
        type = ResourceType.SFTP,
        hostKeyFingerprint = PIN,
        exchangeAccount = account,
        exchangeResourceId = resId,
        isAvailable = true,
    )

    private fun sampleDirectoryResource(id: String, name: String) = SftpRendezvousResource(
        resourceId = id,
        deviceId = OTHER_DEVICE,
        kind = SftpRendezvousResource.KIND_SFTP_SHARE,
        name = name,
        descriptor = null,
        updatedAtMs = 1L,
        writtenAtMs = 1L,
        ttlSeconds = 60L,
        hostKeyFingerprint = PIN,
        identityRoot = name,
    )

    @Test
    fun `enrolling second live login on same server keeps both entries`() = runTest {
        enrollAnswers(enrolled())
        val repo = repository()

        repo.enroll(SERVER_A, LOGIN, null, password, enrollment)
        repo.enroll(SERVER_A, OTHER_LOGIN, null, password, enrollment)

        assertEquals(setOf(LOGIN, OTHER_LOGIN), store.snapshot().map { it.login }.toSet())
    }

    @Test
    fun `remove on revoked entry skips revokeOwnDevice and marks resources unavailable`() = runTest {
        val dead = DeviceExchangeAccountEntry(
            host = SERVER_A.host,
            port = SERVER_A.port,
            login = LOGIN,
            deviceId = DEVICE,
            pinnedCertificate = null,
            revoked = true,
        )
        store.put(dead)

        val removal = repository().remove(dead)

        assertEquals(DeviceExchangeRemoval.REVOKED, removal)
        coVerify(exactly = 0) { client.revokeOwnDevice(any()) }
        coVerify { resourceDao.markExchangeAccountUnavailable(dead.identity) }
        assertTrue(store.snapshot().isEmpty())
    }

    @Test
    fun `remove on live entry marks resources unavailable`() = runTest {
        val entry = held(SERVER_A)
        coEvery { client.revokeOwnDevice(entry) } returns Unit

        val removal = repository().remove(entry)

        assertEquals(DeviceExchangeRemoval.REVOKED, removal)
        coVerify { resourceDao.markExchangeAccountUnavailable(entry.identity) }
    }

    @Test
    fun `fixedDeviceId enroll does not retry on id-collision and forgets pre-generated key`() = runTest {
        val keyStore = InMemoryE2eKeyStore()
        val preGenId = "pre-generated-fixed-id"
        keyStore.keyFor(preGenId)
        val seenIds = mutableListOf<String>()
        coEvery { client.enroll(any(), any(), any()) } answers {
            seenIds += firstArg<DeviceExchangeAccountEntry>().deviceId
            refused(DeviceExchangeEnvelope.REASON_ID_COLLISION)
        }
        val repo = DeviceExchangeAccountRepository(
            client,
            store,
            tokens,
            pins,
            resourceDao,
            keyStore,
            remoteControl,
            mockk<DeviceQuestionRepository>(relaxed = true),
            StandardTestDispatcher(testScheduler),
            ExchangeLiveControlAccess.NONE,
        )

        val result = repo.enroll(
            endpoint = SERVER_A,
            login = LOGIN,
            pin = null,
            credential = DeviceExchangeCredential.PairingCode("7KQ2M9XA"),
            enrollment = enrollment,
            fixedDeviceId = preGenId,
        )

        assertEquals(refused(DeviceExchangeEnvelope.REASON_ID_COLLISION), result)
        assertEquals(listOf(preGenId), seenIds)
        assertNull(keyStore.existing(preGenId))
        assertTrue(store.snapshot().isEmpty())
    }

    private suspend fun held(endpoint: ExchangeEndpoint, deviceId: String = DEVICE) =
        DeviceExchangeAccountEntry(endpoint.host, endpoint.port, LOGIN, deviceId, null).also { store.put(it) }

    private fun enrollAnswers(result: DeviceExchangeEnrollResult) {
        coEvery { client.enroll(any(), any(), any()) } returns result
    }

    private fun enrolled() = DeviceExchangeEnrollResult.Enrolled(
        DeviceExchangeWelcome(LOGIN, ANNOUNCED, null, emptyList(), null)
    )

    private fun refused(reason: String) = DeviceExchangeEnrollResult.Refused(reason)

    private class InMemoryPreferencesStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(state.value).also { state.value = it }
    }

    private class MemoryTokens : DeviceExchangeTokenStore {
        private val values = mutableMapOf<String, String>()

        override suspend fun token(entry: DeviceExchangeAccountEntry): String? = values[entry.identity]

        override suspend fun save(entry: DeviceExchangeAccountEntry, token: String): Boolean {
            values[entry.identity] = token
            return true
        }

        override suspend fun forget(entry: DeviceExchangeAccountEntry) {
            values.remove(entry.identity)
        }
    }

    private companion object {
        val SERVER_A = ExchangeEndpoint("exchange.example.org", 8443)
        val SERVER_B = ExchangeEndpoint("other.example.net", 44022)
        const val ANNOUNCED = "public.example.org:443"
        const val LOGIN = "alice"
        const val OTHER_LOGIN = "bob.family"
        const val DEVICE = "AAAAAAAAAAAAAAAAAAAAAA"
        const val OTHER_DEVICE = "BBBBBBBBBBBBBBBBBBBBBB"
        const val TOKEN = "device-token"
        const val PIN = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        const val OTHER_PIN = "SHA256:otherLeafFingerprint"
        const val KEY = "SHA256:publicKeyFingerprint"
        const val ANSWERED_AT_MS = 1_000_000L
    }
}
