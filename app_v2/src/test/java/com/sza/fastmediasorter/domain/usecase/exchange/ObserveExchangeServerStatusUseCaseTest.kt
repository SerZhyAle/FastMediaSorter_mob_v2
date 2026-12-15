package com.sza.fastmediasorter.domain.usecase.exchange

import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReceiverControlStreams
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.data.remote.sftp.anywhere.TunnelDirectory
import com.sza.fastmediasorter.domain.model.ExchangeLocalFailure
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeStreamHealth
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ObserveExchangeServerStatusUseCaseTest {

    private val tunnelHealth = MutableStateFlow<Pair<String, ExchangeStreamHealth>?>(null)
    private val receiverHealth = MutableStateFlow<Map<String, ExchangeStreamHealth>>(emptyMap())
    private val tunnelDir = MutableStateFlow<TunnelDirectory?>(null)
    private val internetAvailable = MutableStateFlow(true)
    private val reconnectSignal = MutableStateFlow(0L)

    private val tunnel = mockk<SftpServerTunnelManager>(relaxed = true) {
        every { streamHealth } returns tunnelHealth
        every { liveDirectory } returns tunnelDir
    }
    private val receivers = mockk<ExchangeReceiverControlStreams>(relaxed = true) {
        every { streamHealth } returns receiverHealth
    }
    private val networkStateMonitor = mockk<NetworkStateMonitor>(relaxed = true) {
        every { internetAvailable } returns this@ObserveExchangeServerStatusUseCaseTest.internetAvailable
        every { reconnectSignal } returns this@ObserveExchangeServerStatusUseCaseTest.reconnectSignal
    }

    private val useCase = ObserveExchangeServerStatusUseCase(tunnel, receivers, networkStateMonitor)

    @Test
    fun `observeLive merges receiver and tunnel health with tunnel precedence and ensures monitoring`() = runTest {
        val unreachable = ExchangeStreamHealth.Unreachable(ExchangeLocalFailure(ExchangeMessage.UNREACHABLE_SERVER))
        receiverHealth.value = mapOf(
            OUTGOING_ID to unreachable,
            OTHER_ID to ExchangeStreamHealth.Connected,
        )
        tunnelHealth.value = OUTGOING_ID to ExchangeStreamHealth.Connected
        val dir = DeviceExchangeDirectory(1L, emptyList(), emptyList(), emptyList())
        tunnelDir.value = TunnelDirectory(OUTGOING_ID, dir)
        internetAvailable.value = false
        reconnectSignal.value = 3L

        val snapshot = useCase.observeLive().first()

        verify(exactly = 1) { networkStateMonitor.ensureMonitoring() }
        assertEquals(ExchangeStreamHealth.Connected, snapshot.streamHealth[OUTGOING_ID])
        assertEquals(ExchangeStreamHealth.Connected, snapshot.streamHealth[OTHER_ID])
        assertEquals(TunnelDirectory(OUTGOING_ID, dir), snapshot.tunnelDirectory)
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

    private companion object {
        const val OUTGOING_ID = "exchange.example.org:44022/alice"
        const val OTHER_ID = "backup.example.org:44022/bob"
    }
}
