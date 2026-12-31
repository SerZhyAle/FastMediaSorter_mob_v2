package com.sza.fastmediasorter.domain.usecase.exchange

import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectoryWatcher
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReceiverControlStreams
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeCertificateChangedException
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.data.remote.sftp.anywhere.TunnelDirectory
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeLocalFailure
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeServerCall
import com.sza.fastmediasorter.domain.model.ExchangeStreamHealth
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ObserveExchangeServerStatusUseCaseTest {

    private val tunnelHealth = MutableStateFlow<Pair<String, ExchangeStreamHealth>?>(null)
    private val receiverHealth = MutableStateFlow<Map<String, ExchangeStreamHealth>>(emptyMap())
    private val tunnelDir = MutableStateFlow<TunnelDirectory?>(null)
    private val receiverDirs = MutableStateFlow<Map<String, DeviceExchangeDirectory>>(emptyMap())
    private val tunnelOwnedIdentity = MutableStateFlow<String?>(null)
    private val internetAvailable = MutableStateFlow(true)
    private val reconnectSignal = MutableStateFlow(0L)

    private val tunnel = mockk<SftpServerTunnelManager>(relaxed = true) {
        every { streamHealth } returns tunnelHealth
        every { liveDirectory } returns tunnelDir
        every { ownedIdentity } returns tunnelOwnedIdentity
    }
    private val receivers = mockk<ExchangeReceiverControlStreams>(relaxed = true) {
        every { streamHealth } returns receiverHealth
        every { liveDirectories } returns receiverDirs
    }
    private val networkStateMonitor = mockk<NetworkStateMonitor>(relaxed = true) {
        every { internetAvailable } returns this@ObserveExchangeServerStatusUseCaseTest.internetAvailable
        every { reconnectSignal } returns this@ObserveExchangeServerStatusUseCaseTest.reconnectSignal
    }
    private val watcher = mockk<DeviceExchangeDirectoryWatcher>(relaxed = true)

    private val useCase = ObserveExchangeServerStatusUseCase(tunnel, receivers, networkStateMonitor, watcher)

    @Test
    fun `observeLive merges receiver and tunnel health with tunnel precedence and ensures monitoring`() = runTest {
        val unreachable = ExchangeStreamHealth.Unreachable(ExchangeLocalFailure(ExchangeMessage.UNREACHABLE_SERVER))
        receiverHealth.value = mapOf(
            OUTGOING_ID to unreachable,
            OTHER_ID to ExchangeStreamHealth.Connected,
        )
        tunnelHealth.value = OUTGOING_ID to ExchangeStreamHealth.Connected
        val dir = DeviceExchangeDirectory(1L, emptyList(), emptyList(), emptyList())
        val rxDir = DeviceExchangeDirectory(4L, listOf(peerDevice(paused = false)), emptyList(), emptyList())
        tunnelDir.value = TunnelDirectory(OUTGOING_ID, dir)
        receiverDirs.value = mapOf(OTHER_ID to rxDir)
        internetAvailable.value = false
        reconnectSignal.value = 3L

        val snapshot = useCase.observeLive().first()

        verify(exactly = 1) { networkStateMonitor.ensureMonitoring() }
        assertEquals(ExchangeStreamHealth.Connected, snapshot.streamHealth[OUTGOING_ID])
        assertEquals(ExchangeStreamHealth.Connected, snapshot.streamHealth[OTHER_ID])
        assertEquals(TunnelDirectory(OUTGOING_ID, dir), snapshot.tunnelDirectory)
        assertEquals(mapOf(OTHER_ID to rxDir), snapshot.receiverDirectories)
        assertEquals(false, snapshot.internetAvailable)
        assertEquals(3L, snapshot.reconnectSignal)
    }

    @Test
    fun `currentLiveDirectory and currentStreamHealth resolve matching identity only`() {
        val dir = DeviceExchangeDirectory(2L, emptyList(), emptyList(), emptyList())
        tunnelDir.value = TunnelDirectory(OUTGOING_ID, dir)
        tunnelHealth.value = OUTGOING_ID to ExchangeStreamHealth.Connected
        receiverHealth.value = mapOf(OTHER_ID to ExchangeStreamHealth.CertificateChanged)

        assertEquals(dir, useCase.currentLiveDirectory(OUTGOING_ID))
        assertNull(useCase.currentLiveDirectory(OTHER_ID))
        assertEquals(ExchangeStreamHealth.Connected, useCase.currentStreamHealth(OUTGOING_ID))
        assertEquals(ExchangeStreamHealth.CertificateChanged, useCase.currentStreamHealth(OTHER_ID))
        assertNull(useCase.currentStreamHealth("unknown:44022/nobody"))
    }

    @Test
    fun `wakeReconnect wakes both tunnel and receiver control streams`() {
        useCase.wakeReconnect()

        verify(exactly = 1) { tunnel.wakeReconnect() }
        verify(exactly = 1) { receivers.wakeReconnect() }
    }

    @Test
    fun `observeDirectory streams live updates from tunnel without invoking watcher`() = runTest {
        val pausedDir = DeviceExchangeDirectory(1L, listOf(peerDevice(paused = true)), emptyList(), emptyList())
        val onlineDir = DeviceExchangeDirectory(2L, listOf(peerDevice(paused = false)), emptyList(), emptyList())
        tunnelDir.value = TunnelDirectory(OUTGOING_ID, pausedDir)
        val emitted = mutableListOf<ExchangeServerCall<DeviceExchangeDirectory>>()
        val job = backgroundScope.launch { useCase.observeDirectory(OUTGOING_ENTRY).collect { emitted.add(it) } }

        runCurrent()
        assertEquals(1, emitted.size)
        assertTrue((emitted[0] as ExchangeServerCall.Done).value.devices.single().isSharePaused)

        tunnelDir.value = TunnelDirectory(OUTGOING_ID, onlineDir)
        runCurrent()
        assertEquals(2, emitted.size)
        val latest = (emitted[1] as ExchangeServerCall.Done).value.devices.single()
        assertTrue(latest.isOnline)
        assertFalse(latest.isSharePaused)
        verify(exactly = 0) { watcher.watch(any()) }

        job.cancel()
    }

    @Test
    fun `observeDirectory watches non-tunnel entry from paused to online`() = runTest {
        val pausedDir = DeviceExchangeDirectory(1L, listOf(peerDevice(paused = true)), emptyList(), emptyList())
        val onlineDir = DeviceExchangeDirectory(2L, listOf(peerDevice(paused = false)), emptyList(), emptyList())
        every { watcher.watch(OTHER_ENTRY) } returns flowOf(pausedDir, onlineDir)
        val emitted = mutableListOf<ExchangeServerCall<DeviceExchangeDirectory>>()
        val job = backgroundScope.launch { useCase.observeDirectory(OTHER_ENTRY).collect { emitted.add(it) } }

        runCurrent()
        assertEquals(2, emitted.size)
        assertTrue((emitted[0] as ExchangeServerCall.Done).value.devices.single().isSharePaused)
        val latest = (emitted[1] as ExchangeServerCall.Done).value.devices.single()
        assertTrue(latest.isOnline)
        assertFalse(latest.isSharePaused)

        job.cancel()
    }

    @Test
    fun `observeDirectory stops watching on certificate changed exception with fingerprints`() = runTest {
        every { watcher.watch(OTHER_ENTRY) } returns flow {
            throw ExchangeCertificateChangedException(HELD_PIN, SERVER_PIN)
        }

        val emitted = mutableListOf<ExchangeServerCall<DeviceExchangeDirectory>>()
        // The flow itself stays open for a tunnel takeover; only the watch ends.
        val job = backgroundScope.launch { useCase.observeDirectory(OTHER_ENTRY).collect { emitted.add(it) } }

        runCurrent()
        reconnectSignal.value = 1L
        runCurrent()

        verify(exactly = 1) { watcher.watch(OTHER_ENTRY) }
        assertEquals(1, emitted.size)
        val failure = (emitted.single() as ExchangeServerCall.Unreachable).failure
        assertEquals(ExchangeMessage.CERTIFICATE_CHANGED, failure.message)
        assertEquals(HELD_PIN, failure.pinnedFingerprint)
        assertEquals(SERVER_PIN, failure.presentedFingerprint)

        job.cancel()
    }

    @Test
    fun `observeDirectory retries transient IO error after delivery when reconnectSignal advances`() = runTest {
        val pausedDir = DeviceExchangeDirectory(1L, listOf(peerDevice(paused = true)), emptyList(), emptyList())
        val onlineDir = DeviceExchangeDirectory(2L, listOf(peerDevice(paused = false)), emptyList(), emptyList())
        var attempt = 0
        every { watcher.watch(OTHER_ENTRY) } returns flow {
            if (attempt++ == 0) {
                emit(pausedDir)
                throw IOException("connection reset")
            } else {
                emit(onlineDir)
            }
        }
        val emitted = mutableListOf<ExchangeServerCall<DeviceExchangeDirectory>>()
        val job = backgroundScope.launch { useCase.observeDirectory(OTHER_ENTRY).collect { emitted.add(it) } }

        runCurrent()
        assertEquals(1, emitted.size)
        assertTrue((emitted[0] as ExchangeServerCall.Done).value.devices.single().isSharePaused)

        reconnectSignal.value = 1L
        runCurrent()
        assertEquals(2, emitted.size)
        val latest = (emitted[1] as ExchangeServerCall.Done).value.devices.single()
        assertTrue(latest.isOnline)
        assertFalse(latest.isSharePaused)

        job.cancel()
    }

    @Test
    fun `observeDirectory does not open watcher while tunnel owns outgoing identity before directory arrives`() =
        runTest {
            tunnelOwnedIdentity.value = OUTGOING_ID
            tunnelDir.value = null
            val emitted = mutableListOf<ExchangeServerCall<DeviceExchangeDirectory>>()
            val job = backgroundScope.launch { useCase.observeDirectory(OUTGOING_ENTRY).collect { emitted.add(it) } }

            runCurrent()
            assertTrue(emitted.isEmpty())
            verify(exactly = 0) { watcher.watch(any()) }

            val dir = DeviceExchangeDirectory(3L, listOf(peerDevice(paused = false)), emptyList(), emptyList())
            tunnelDir.value = TunnelDirectory(OUTGOING_ID, dir)
            runCurrent()
            assertEquals(1, emitted.size)
            assertTrue((emitted.single() as ExchangeServerCall.Done).value.devices.single().isOnline)
            verify(exactly = 0) { watcher.watch(any()) }

            job.cancel()
        }

    private fun peerDevice(paused: Boolean) = SftpRendezvousDevice(
        deviceId = "peer-1",
        deviceName = "Pixel 9",
        product = "fms-android",
        productVersion = "1.0",
        platform = "android",
        roles = emptyList(),
        presence = if (paused) SftpRendezvousDevice.PRESENCE_OFFLINE else SftpRendezvousDevice.PRESENCE_ONLINE,
        updatedAtMs = 0L,
        writtenAtMs = 0L,
        ttlSeconds = 60L,
        offlineReason = if (paused) SftpRendezvousDevice.OFFLINE_REASON_TIME_LIMIT else null,
    )

    private companion object {
        const val OUTGOING_ID = "exchange.example.org:44022/alice"
        const val OTHER_ID = "backup.example.org:44022/bob"
        const val HELD_PIN = "SHA256:heldPin"
        const val SERVER_PIN = "SHA256:serverPin"
        val OUTGOING_ENTRY = DeviceExchangeAccountEntry(
            host = "exchange.example.org",
            port = 44022,
            login = "alice",
            deviceId = "dev-1",
            pinnedCertificate = null,
        )
        val OTHER_ENTRY = DeviceExchangeAccountEntry(
            host = "backup.example.org",
            port = 44022,
            login = "bob",
            deviceId = "dev-2",
            pinnedCertificate = null,
        )
    }
}
