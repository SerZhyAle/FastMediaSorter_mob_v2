package com.sza.fastmediasorter.data.remote.sftp

import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.data.local.db.ResourceDao
import com.sza.fastmediasorter.data.local.db.ResourceEntity
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAccountClient
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeTokenStore
import com.sza.fastmediasorter.data.remote.exchange.ExchangePinRecorder
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnection
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnector
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeTrust
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeTunnelRoute
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeTunnelRouter
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpPeerUnreachableFromHereException
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpRendezvousDirectory
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpRendezvousVerdicts
import com.sza.fastmediasorter.data.repository.settings.DeviceExchangeAccountStore
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.HostPort
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.domain.model.SftpTunnelAddress
import dagger.Lazy
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import java.net.SocketTimeoutException

/**
 * S1006: verifies the reachable-endpoint fallback picks the live candidate, caches it per network,
 * re-probes after a network change, and leaves unknown single-address hosts untouched.
 */
class SftpEndpointResolverTest {

    private lateinit var reachableServer: ServerSocket
    private var reachablePort = 0
    private var deadPort = 0

    private val dao = mockk<ResourceDao>()
    private val monitor = mockk<NetworkStateMonitor>(relaxed = true)
    private val mdns = mockk<CompanionMdnsDiscovery>()
    private val rendezvous = mockk<SftpRendezvousDirectory>(relaxed = true)
    private val defaultRouter = ExchangeTunnelRouter { _, _ -> null }
    private val defaultAccountClient = mockk<DeviceExchangeAccountClient>(relaxed = true)
    private val defaultConnector = object : ExchangeConnector {
        override fun connect(host: String, port: Int, trust: ExchangeTrust): ExchangeConnection =
            throw IOException("unused")
    }
    private val accountStore = mockk<DeviceExchangeAccountStore>(relaxed = true)
    private val callbackSlot = slot<NetworkStateMonitor.NetworkChangeCallback>()

    private fun createResolver(
        verdicts: SftpRendezvousVerdicts = SftpRendezvousVerdicts(),
        router: ExchangeTunnelRouter = defaultRouter,
        client: DeviceExchangeAccountClient = defaultAccountClient,
        connector: ExchangeConnector = defaultConnector,
    ): SftpEndpointResolver = SftpEndpointResolver(
        resourceDao = dao,
        mdnsDiscovery = mdns,
        networkStateMonitor = monitor,
        rendezvous = rendezvous,
        verdicts = verdicts,
        tunnelRouter = Lazy { router },
        accountClient = Lazy { client },
        exchangeConnector = connector,
        accountStore = accountStore,
    )

    @Before
    fun setUp() {
        // A live loopback listener = the reachable (alternate) endpoint.
        reachableServer = ServerSocket(0)
        reachablePort = reachableServer.localPort
        // A closed loopback port = the unreachable (primary) endpoint - connect is refused fast.
        val throwaway = ServerSocket(0)
        deadPort = throwaway.localPort
        throwaway.close()

        every { monitor.registerCallback(capture(callbackSlot)) } just Runs
        // S1013: no LAN-discovered companion in these tests - resolution uses the stored candidates only.
        every { mdns.endpointForFingerprint(any()) } returns null
        coEvery { accountStore.snapshot() } returns emptyList()
    }

    @After
    fun tearDown() {
        reachableServer.close()
    }

    private fun companionResource(): ResourceEntity = ResourceEntity(
        name = "Companion",
        path = "sftp://127.0.0.1:$deadPort/Share",
        type = ResourceType.SFTP,
        altAccessPaths = "127.0.0.1:$reachablePort"
    )

    @Test
    fun `resolve picks the reachable alternate when the primary is dead`() = runBlocking {
        coEvery { dao.getAllResourcesSync() } returns listOf(companionResource())
        val resolver = createResolver()

        val winner = resolver.resolve("127.0.0.1", deadPort)

        assertEquals(HostPort("127.0.0.1", reachablePort), winner)
    }

    @Test
    fun `second resolve is served from cache without another db read`() = runBlocking {
        coEvery { dao.getAllResourcesSync() } returns listOf(companionResource())
        val resolver = createResolver()

        resolver.resolve("127.0.0.1", deadPort)
        resolver.resolve("127.0.0.1", deadPort)

        coVerify(exactly = 1) { dao.getAllResourcesSync() }
    }

    @Test
    fun `network change clears the cache so the next resolve re-probes`() = runBlocking {
        coEvery { dao.getAllResourcesSync() } returns listOf(companionResource())
        val resolver = createResolver()

        resolver.resolve("127.0.0.1", deadPort)
        callbackSlot.captured.onNetworkChanged()
        resolver.resolve("127.0.0.1", deadPort)

        coVerify(exactly = 2) { dao.getAllResourcesSync() }
    }

    @Test
    fun `forgetting a lost winner makes the next open race again`() = runBlocking {
        coEvery { dao.getAllResourcesSync() } returns listOf(companionResource())
        val resolver = createResolver()

        resolver.resolve("127.0.0.1", deadPort)
        resolver.forgetWinner("127.0.0.1", reachablePort)

        assertEquals(HostPort("127.0.0.1", deadPort), resolver.resolveCached("127.0.0.1", deadPort))
        resolver.resolve("127.0.0.1", deadPort)
        coVerify(exactly = 2) { dao.getAllResourcesSync() }
    }

    @Test
    fun `pinned group does not let a non-SSH listener win on TCP alone`() = runBlocking {
        val pinned = companionResource().copy(hostKeyFingerprint = PIN)
        coEvery { dao.getAllResourcesSync() } returns listOf(pinned)
        val resolver = createResolver()

        val winner = resolver.resolve("127.0.0.1", deadPort)

        // No candidate presents the pin, so the resolver falls back to the primary and the real
        // connect surfaces the verdict instead of the reused address winning the race.
        assertEquals(HostPort("127.0.0.1", deadPort), winner)
    }

    @Test
    fun `unknown single-address host resolves to itself without probing`() = runBlocking {
        coEvery { dao.getAllResourcesSync() } returns emptyList()
        val resolver = createResolver()

        val winner = resolver.resolve("10.0.0.99", 22)

        assertEquals(HostPort("10.0.0.99", 22), winner)
    }

    @Test
    fun `tunnel probe hands the account pinned certificate to the exchange connector`() = runBlocking {
        val recordedTrusts = mutableListOf<ExchangeTrust>()
        val recordingConnector = object : ExchangeConnector {
            override fun connect(host: String, port: Int, trust: ExchangeTrust): ExchangeConnection {
                recordedTrusts += trust
                throw IOException("recorded")
            }
        }
        val entry = DeviceExchangeAccountEntry(
            host = "127.0.0.1",
            port = deadPort,
            login = "alice",
            deviceId = "phone-1",
            pinnedCertificate = ACCOUNT_CERT_PIN,
        )
        val tunnelHost = SftpTunnelAddress.host(SHARE_ID, "127.0.0.1")
        val resource = ResourceEntity(
            name = "PC Share",
            path = "sftp://127.0.0.1:$deadPort/Share",
            type = ResourceType.SFTP,
            altAccessPaths = "$tunnelHost:$deadPort",
            hostKeyFingerprint = PIN,
            exchangeAccount = entry.identity,
            exchangeResourceId = RESOURCE_ID,
        )
        coEvery { dao.getAllResourcesSync() } returns listOf(resource)
        val router = ExchangeTunnelRouter { host, _ ->
            if (host == tunnelHost) ExchangeTunnelRoute.OwnAccount(entry, RESOURCE_ID) else null
        }
        val tokens = mockk<DeviceExchangeTokenStore>()
        coEvery { tokens.token(entry) } returns "dev-token"
        val client = DeviceExchangeAccountClient(
            connector = recordingConnector,
            tokens = tokens,
            e2eKeys = mockk<DeviceExchangeE2eKeyStore>(relaxed = true),
            pins = mockk<ExchangePinRecorder>(relaxed = true),
        )
        val resolver = createResolver(router = router, client = client, connector = recordingConnector)

        resolver.resolve("127.0.0.1", deadPort)

        assertEquals(listOf<ExchangeTrust>(ExchangeTrust.Verified(ACCOUNT_CERT_PIN, null)), recordedTrusts)
    }

    @Test
    fun `when the last good address fails resolveAfterFailure drops it and tries the tunnel in the same call`() =
        runBlocking {
            val recordedHosts = mutableListOf<String>()
            val recordingConnector = object : ExchangeConnector {
                override fun connect(host: String, port: Int, trust: ExchangeTrust): ExchangeConnection {
                    recordedHosts += host
                    throw IOException("recorded")
                }
            }
            val entry = DeviceExchangeAccountEntry(
                host = "127.0.0.1",
                port = deadPort,
                login = "alice",
                deviceId = "phone-1",
                pinnedCertificate = ACCOUNT_CERT_PIN,
            )
            val tunnelHost = SftpTunnelAddress.host(SHARE_ID, "127.0.0.1")
            val resource = ResourceEntity(
                name = "PC Share",
                path = "sftp://127.0.0.1:$deadPort/Share",
                type = ResourceType.SFTP,
                altAccessPaths = "127.0.0.1:$reachablePort;$tunnelHost:$deadPort",
                hostKeyFingerprint = PIN,
                exchangeAccount = entry.identity,
                exchangeResourceId = RESOURCE_ID,
            )
            coEvery { dao.getAllResourcesSync() } returns listOf(resource)
            val router = ExchangeTunnelRouter { host, _ ->
                if (host == tunnelHost) ExchangeTunnelRoute.OwnAccount(entry, RESOURCE_ID) else null
            }
            val tokens = mockk<DeviceExchangeTokenStore>()
            coEvery { tokens.token(entry) } returns "dev-token"
            val client = DeviceExchangeAccountClient(
                connector = recordingConnector,
                tokens = tokens,
                e2eKeys = mockk<DeviceExchangeE2eKeyStore>(relaxed = true),
                pins = mockk<ExchangePinRecorder>(relaxed = true),
            )
            val resolver = createResolver(router = router, client = client, connector = recordingConnector)

            // Simulate the last good forwarded address failing on open.
            resolver.resolveAfterFailure("127.0.0.1", deadPort, failed = HostPort("127.0.0.1", reachablePort))

            assertEquals(listOf("127.0.0.1"), recordedHosts)
        }

    @Test
    fun `when all candidates fail and PC is online in exchange directory annotateFailure marks viaExchange`() =
        runBlocking {
            val entry = DeviceExchangeAccountEntry(
                host = "127.0.0.1",
                port = deadPort,
                login = "alice",
                deviceId = "phone-1",
                pinnedCertificate = ACCOUNT_CERT_PIN,
            )
            val tunnelHost = SftpTunnelAddress.host(SHARE_ID, "127.0.0.1")
            val resource = ResourceEntity(
                name = "PC Share",
                path = "sftp://127.0.0.1:$deadPort/Share",
                type = ResourceType.SFTP,
                altAccessPaths = "$tunnelHost:$deadPort",
                hostKeyFingerprint = PIN,
                exchangeAccount = entry.identity,
                exchangeResourceId = RESOURCE_ID,
            )
            coEvery { dao.getAllResourcesSync() } returns listOf(resource)
            coEvery { accountStore.snapshot() } returns listOf(entry)
            val client = mockk<DeviceExchangeAccountClient>(relaxed = true)
            coEvery { client.listDirectory(entry) } returns DeviceExchangeDirectory(
                revision = 1L,
                devices = listOf(
                    SftpRendezvousDevice(
                        deviceId = "pc-1",
                        deviceName = "Desktop",
                        product = "fms-lite",
                        productVersion = "26.12",
                        platform = "windows",
                        roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER),
                        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
                        updatedAtMs = 1_000L,
                        writtenAtMs = 1_000L,
                        ttlSeconds = 300L,
                    )
                ),
                resources = listOf(
                    SftpRendezvousResource(
                        resourceId = RESOURCE_ID,
                        deviceId = "pc-1",
                        kind = SftpRendezvousResource.KIND_SFTP_SHARE,
                        name = "Share",
                        descriptor = null,
                        updatedAtMs = 1_000L,
                        writtenAtMs = 1_000L,
                        ttlSeconds = 300L,
                    )
                ),
                broadcasts = emptyList(),
            )
            val resolver = createResolver(client = client)

            resolver.resolve("127.0.0.1", deadPort)
            val annotated = resolver.annotateFailure("127.0.0.1", deadPort, SocketTimeoutException("timed out"))

            assertTrue(annotated is SftpPeerUnreachableFromHereException)
            assertTrue((annotated as SftpPeerUnreachableFromHereException).viaExchange)
        }

    private companion object {
        const val PIN = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        const val ACCOUNT_CERT_PIN = "SHA256:AccountAcceptedCertPinValueForTest000000000="
        const val SHARE_ID = "q3Vb7YtK0xP2mN9sLfR4wA"
        const val RESOURCE_ID = "res-pc-folder-1"
    }
}
