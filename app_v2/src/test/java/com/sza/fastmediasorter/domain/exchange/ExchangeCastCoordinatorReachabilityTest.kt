package com.sza.fastmediasorter.domain.exchange

import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.core.notification.ExchangeCastNotifier
import com.sza.fastmediasorter.data.broadcast.BroadcastDescriptorParser
import com.sza.fastmediasorter.data.broadcast.exchange.ExchangeBroadcastAnnouncer
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReceiverControlStreams
import com.sza.fastmediasorter.data.remote.exchange.ExchangeSealedContentOpener
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControlRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.streams.ImportStreamBroadcastUseCase
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExchangeCastCoordinatorReachabilityTest {

    private val outgoingEntry = DeviceExchangeAccountEntry(
        host = "exchange.example",
        port = 8443,
        login = "owner",
        deviceId = "AAAAAAAAAAAAAAAAAAAAAA",
        pinnedCertificate = null,
        outgoing = true,
    )
    private val receiverEntry = DeviceExchangeAccountEntry(
        host = "exchange.example",
        port = 8443,
        login = "second",
        deviceId = "BBBBBBBBBBBBBBBBBBBBBB",
        pinnedCertificate = null,
        outgoing = false,
    )

    @Test
    fun `drops idle streams on backgrounding and wakes on foreground`() = runTest(UnconfinedTestDispatcher()) {
        val playbackActive = MutableStateFlow(false)
        val hasActiveProducer = MutableStateFlow(false)
        val observedReceivers = mutableListOf<List<DeviceExchangeAccountEntry>>()
        val tunnel = mockk<SftpServerTunnelManager>(relaxed = true)
        val receivers = mockk<ExchangeReceiverControlStreams>(relaxed = true)
        val coordinator = createCoordinator(
            tunnel = tunnel,
            receivers = receivers,
            playbackActive = playbackActive,
            hasActiveProducer = hasActiveProducer,
            observedReceivers = observedReceivers,
            initialForeground = true,
        )

        coordinator.start()
        verify(exactly = 1) { tunnel.setReceiving(outgoingEntry.identity) }
        assertEquals(listOf(receiverEntry), observedReceivers.last())

        coordinator.onBackground()
        verify(exactly = 1) { tunnel.setReceiving(null) }
        assertEquals(emptyList<DeviceExchangeAccountEntry>(), observedReceivers.last())

        coordinator.onForeground()
        verify(exactly = 2) { tunnel.setReceiving(outgoingEntry.identity) }
        verify(exactly = 1) { tunnel.wakeReconnect() }
        verify(exactly = 1) { receivers.wakeReconnect() }
        assertEquals(listOf(receiverEntry), observedReceivers.last())
    }

    @Test
    fun `keeps background streams while active and drops when idle`() = runTest(UnconfinedTestDispatcher()) {
        val playbackActive = MutableStateFlow(true)
        val hasActiveProducer = MutableStateFlow(false)
        val observedReceivers = mutableListOf<List<DeviceExchangeAccountEntry>>()
        val tunnel = mockk<SftpServerTunnelManager>(relaxed = true)
        val receivers = mockk<ExchangeReceiverControlStreams>(relaxed = true)
        val coordinator = createCoordinator(
            tunnel = tunnel,
            receivers = receivers,
            playbackActive = playbackActive,
            hasActiveProducer = hasActiveProducer,
            observedReceivers = observedReceivers,
            initialForeground = false,
        )

        coordinator.start()
        verify(exactly = 1) { tunnel.setReceiving(outgoingEntry.identity) }
        assertEquals(listOf(receiverEntry), observedReceivers.last())

        hasActiveProducer.value = true
        playbackActive.value = false
        verify(exactly = 0) { tunnel.setReceiving(null) }
        assertEquals(listOf(receiverEntry), observedReceivers.last())

        hasActiveProducer.value = false
        verify(exactly = 1) { tunnel.setReceiving(null) }
        assertEquals(emptyList<DeviceExchangeAccountEntry>(), observedReceivers.last())
    }

    private fun TestScope.createCoordinator(
        tunnel: SftpServerTunnelManager,
        receivers: ExchangeReceiverControlStreams,
        playbackActive: MutableStateFlow<Boolean>,
        hasActiveProducer: MutableStateFlow<Boolean>,
        observedReceivers: MutableList<List<DeviceExchangeAccountEntry>>,
        initialForeground: Boolean,
    ): ExchangeCastCoordinator {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val childScope = backgroundScope
        every { tunnel.hasActiveProducer } returns hasActiveProducer
        every { tunnel.controlEvents } returns MutableSharedFlow()
        every { receivers.events } returns MutableSharedFlow()
        coEvery { receivers.run(any()) } coAnswers {
            val flow = firstArg<Flow<List<DeviceExchangeAccountEntry>>>()
            flow.collect { observedReceivers.add(it) }
        }
        val accounts = mockk<DeviceExchangeAccountRepository>(relaxed = true)
        every { accounts.outgoing } returns MutableStateFlow(outgoingEntry)
        every { accounts.entries } returns MutableStateFlow(listOf(outgoingEntry, receiverEntry))
        val settings = mockk<SettingsRepository>(relaxed = true)
        every { settings.getSettings() } returns MutableStateFlow(AppSettings(enableStreams = false))
        val capabilities = mockk<CapabilityAvailability>(relaxed = true)
        every { capabilities.isStreamsAvailable() } returns false
        val remoteControl = mockk<RemoteControlRepository>(relaxed = true)
        every { remoteControl.listening } returns MutableStateFlow(true)
        return ExchangeCastCoordinator(
            tunnel = tunnel,
            announcer = mockk<ExchangeBroadcastAnnouncer>(relaxed = true),
            accounts = accounts,
            settings = settings,
            capabilities = capabilities,
            parser = mockk<BroadcastDescriptorParser>(relaxed = true),
            importBroadcast = mockk<ImportStreamBroadcastUseCase>(relaxed = true),
            notifier = mockk<ExchangeCastNotifier>(relaxed = true),
            sealed = mockk<ExchangeSealedContentOpener>(relaxed = true),
            receivers = receivers,
            remoteControl = remoteControl,
            scope = childScope,
            ioDispatcher = dispatcher,
            playbackActive = playbackActive,
            initialForeground = initialForeground,
        )
    }
}
