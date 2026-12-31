package com.sza.fastmediasorter.ui.exchange

import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeServerCall
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.SftpTunnelState
import com.sza.fastmediasorter.domain.remotecontrol.ManageRemoteControlUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ApplyStandardSettingsUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.DiagnoseExchangeFailureUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ManageExchangeAccountsUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveExchangeServerStatusUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ResolveStandardSettingsSealUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.SaveStandardSettingsUseCase
import com.sza.fastmediasorter.domain.usecase.intake.DispatchIntakeTextUseCase
import com.sza.fastmediasorter.domain.usecase.sftpserver.ManageExchangeProducerUseCase
import com.sza.fastmediasorter.domain.usecase.wear.ConnectWatchToExchangeEntryUseCase
import com.sza.fastmediasorter.testing.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MyDevicesViewModelDevicesTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val entries = MutableStateFlow<List<DeviceExchangeAccountEntry>>(emptyList())
    private val outgoingEntry = MutableStateFlow<DeviceExchangeAccountEntry?>(null)
    private val tunnelState = MutableStateFlow<SftpTunnelState>(SftpTunnelState.Off)

    private val accounts = mockk<ManageExchangeAccountsUseCase> {
        every { entries } returns this@MyDevicesViewModelDevicesTest.entries
    }
    private val producer = mockk<ManageExchangeProducerUseCase>(relaxed = true) {
        every { outgoing } returns outgoingEntry
        every { tunnelState } returns this@MyDevicesViewModelDevicesTest.tunnelState
    }
    private val connectWatchToEntry = mockk<ConnectWatchToExchangeEntryUseCase>(relaxed = true)
    private val diagnose = mockk<DiagnoseExchangeFailureUseCase>(relaxed = true)
    private val dispatchIntakeText = mockk<DispatchIntakeTextUseCase>(relaxed = true)
    private val saveStandardSettings = mockk<SaveStandardSettingsUseCase>(relaxed = true)
    private val applyStandardSettings = mockk<ApplyStandardSettingsUseCase>(relaxed = true)
    private val resolveStandardSettingsSeal = mockk<ResolveStandardSettingsSealUseCase>(relaxed = true)
    private val remoteControl = mockk<ManageRemoteControlUseCase>(relaxed = true) {
        every { firstSignInPrompted } returns flowOf(true)
        every { listening } returns flowOf(false)
    }
    private val observeServerStatus = mockk<ObserveExchangeServerStatusUseCase>(relaxed = true)

    private fun TestScope.createModel() = MyDevicesViewModel(
        accounts = accounts,
        producer = producer,
        connectWatchToEntry = connectWatchToEntry,
        diagnose = diagnose,
        dispatchIntakeText = dispatchIntakeText,
        saveStandardSettingsUseCase = saveStandardSettings,
        applyStandardSettingsUseCase = applyStandardSettings,
        resolveStandardSettingsSeal = resolveStandardSettingsSeal,
        remoteControl = remoteControl,
        observeServerStatus = observeServerStatus,
        ioDispatcher = StandardTestDispatcher(testScheduler),
    )

    @Test
    fun `openDevices live-refreshes open dialog when paused device returns online and cancels on close`() = runTest {
        val own = sampleDevice(deviceId = "dev-1")
        val pausedPeer = sampleDevice(deviceId = "peer-1").copy(
            presence = SftpRendezvousDevice.PRESENCE_OFFLINE,
            offlineReason = SftpRendezvousDevice.OFFLINE_REASON_TIME_LIMIT,
        )
        val onlinePeer = pausedPeer.copy(
            presence = SftpRendezvousDevice.PRESENCE_ONLINE,
            offlineReason = null,
        )
        val liveDirFlow = MutableSharedFlow<ExchangeServerCall<DeviceExchangeDirectory>>()
        every { observeServerStatus.observeDirectory(ENTRY) } returns liveDirFlow
        coEvery { accounts.sealStates(ENTRY, any()) } returns emptyMap()
        val model = createModel()

        model.openDevices(ENTRY)
        runCurrent()
        assertEquals(ExchangeDevicesState.Loading, model.devices.value)

        liveDirFlow.emit(
            ExchangeServerCall.Done(DeviceExchangeDirectory(1L, listOf(own, pausedPeer), emptyList(), emptyList()))
        )
        runCurrent()
        val pausedState = model.devices.value as ExchangeDevicesState.Loaded
        val pausedLoadedPeer = pausedState.devices.single { it.deviceId == "peer-1" }
        assertFalse(pausedLoadedPeer.isOnline)
        assertTrue(pausedLoadedPeer.isSharePaused)

        liveDirFlow.emit(
            ExchangeServerCall.Done(DeviceExchangeDirectory(2L, listOf(own, onlinePeer), emptyList(), emptyList()))
        )
        runCurrent()
        val onlineState = model.devices.value as ExchangeDevicesState.Loaded
        val onlineLoadedPeer = onlineState.devices.single { it.deviceId == "peer-1" }
        assertTrue(onlineLoadedPeer.isOnline)
        assertFalse(onlineLoadedPeer.isSharePaused)
        assertEquals(null, onlineLoadedPeer.offlineReason)

        model.closeDevices()
        runCurrent()
        assertEquals(ExchangeDevicesState.Closed, model.devices.value)
        assertEquals(0, liveDirFlow.subscriptionCount.value)
    }

    private fun sampleDevice(deviceId: String) = SftpRendezvousDevice(
        deviceId = deviceId,
        deviceName = deviceId,
        product = "fms-android",
        productVersion = null,
        platform = null,
        roles = emptyList(),
        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
        updatedAtMs = 0L,
        writtenAtMs = 0L,
        ttlSeconds = 60L,
    )

    private companion object {
        val ENTRY = DeviceExchangeAccountEntry(
            host = "exchange.example.org",
            port = 8443,
            login = "alice",
            deviceId = "dev-1",
            pinnedCertificate = null,
        )
    }
}
