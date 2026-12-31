package com.sza.fastmediasorter.domain.exchange

import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.core.notification.ExchangeCastNotifier
import com.sza.fastmediasorter.data.broadcast.BroadcastDescriptorParser
import com.sza.fastmediasorter.data.broadcast.exchange.ExchangeBroadcastAnnouncer
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.ExchangeControlEvent
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReceiverControlStreams
import com.sza.fastmediasorter.data.remote.exchange.ExchangeSealedContentOpener
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.data.remote.sftp.anywhere.TunnelDirectory
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeCastRules
import com.sza.fastmediasorter.domain.model.ExchangeEndpointPair
import com.sza.fastmediasorter.domain.model.SftpRendezvousBroadcast
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.SftpRendezvousReceiver
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControlRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.streams.ImportStreamBroadcastUseCase
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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

    @Test
    fun `switching outgoing relinquishes old receiver before setReceiving and skips duplicate deviceId`() =
        runTest(UnconfinedTestDispatcher()) {
            val entriesFlow = MutableStateFlow(listOf(outgoingEntry, receiverEntry))
            val duplicateDeviceEntry = receiverEntry.copy(
                login = "duplicate",
                deviceId = outgoingEntry.deviceId,
            )
            val observedReceivers = mutableListOf<List<DeviceExchangeAccountEntry>>()
            val tunnel = mockk<SftpServerTunnelManager>(relaxed = true)
            val receivers = mockk<ExchangeReceiverControlStreams>(relaxed = true)
            val coordinator = createCoordinator(
                tunnel = tunnel,
                receivers = receivers,
                playbackActive = MutableStateFlow(false),
                hasActiveProducer = MutableStateFlow(false),
                observedReceivers = observedReceivers,
                initialForeground = true,
                entriesFlow = entriesFlow,
            )

            coordinator.start()
            val promoted = receiverEntry.copy(outgoing = true)
            entriesFlow.value = listOf(outgoingEntry.copy(outgoing = false), promoted, duplicateDeviceEntry)

            verifyOrder {
                receivers.relinquish(promoted.identity, promoted.deviceId)
                tunnel.setReceiving(promoted.identity)
            }
            assertEquals(listOf(outgoingEntry.copy(outgoing = false)), observedReceivers.last())
        }

    private fun testReceiverDevice(
        deviceId: String,
        deviceName: String,
        roles: List<String> = listOf(SftpRendezvousDevice.ROLE_RECEIVER),
    ) = SftpRendezvousDevice(
        deviceId = deviceId,
        deviceName = deviceName,
        product = SftpRendezvousDevice.PRODUCT_FMS_ANDROID,
        productVersion = null,
        platform = SftpRendezvousDevice.PLATFORM_ANDROID,
        roles = roles,
        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
        updatedAtMs = TEST_TS_MS,
        writtenAtMs = TEST_TS_MS,
        ttlSeconds = TEST_TTL_SECONDS,
        receiver = SftpRendezvousReceiver(listOf("VIDEO_AUDIO"), listOf("RELAY")),
    )

    @Test
    fun `castTargetsForBroadcast excludes own and broadcaster devices and keeps compatible receivers`() =
        runTest(UnconfinedTestDispatcher()) {
            val tunnel = mockk<SftpServerTunnelManager>(relaxed = true)
            val receivers = mockk<ExchangeReceiverControlStreams>(relaxed = true)
            val directory = DeviceExchangeDirectory(
                revision = 1L,
                devices = listOf(
                    testReceiverDevice(outgoingEntry.deviceId, "OwnPhone"),
                    testReceiverDevice(
                        "BROADCASTER_ID",
                        "Pixel9",
                        listOf(SftpRendezvousDevice.ROLE_BROADCASTER, SftpRendezvousDevice.ROLE_RECEIVER),
                    ),
                    testReceiverDevice("STAGING_ID", "STAGING"),
                ),
                resources = emptyList(),
                broadcasts = listOf(
                    SftpRendezvousBroadcast(
                        broadcastId = "b-live-1",
                        deviceId = "BROADCASTER_ID",
                        title = "Demo",
                        mode = "VIDEO_AUDIO",
                        startedAtMs = TEST_TS_MS,
                        updatedAtMs = TEST_TS_MS,
                        descriptorJson = "{}",
                        writtenAtMs = TEST_TS_MS,
                        ttlSeconds = TEST_TTL_SECONDS,
                    ),
                ),
            )
            every { tunnel.sendControl(any()) } returns false
            every { tunnel.liveDirectory } returns MutableStateFlow(
                TunnelDirectory(outgoingEntry.identity, directory),
            )
            val coordinator = createCoordinator(
                tunnel = tunnel,
                receivers = receivers,
                playbackActive = MutableStateFlow(false),
                hasActiveProducer = MutableStateFlow(false),
                observedReceivers = mutableListOf(),
                initialForeground = true,
            )

            val targets = coordinator.castTargetsForBroadcast(
                broadcastId = "b-live-1",
                entryKey = outgoingEntry.identity,
                fallbackEndpoints = listOf(ExchangeEndpointPair("VIDEO_AUDIO", ExchangeCastRules.TRANSPORT_RELAY)),
            )

            assertEquals(listOf("STAGING_ID"), targets?.map { it.deviceId })
        }

    @Test
    fun `castBroadcast dispatches on matching stream and refuses guest entry`() =
        runTest(UnconfinedTestDispatcher()) {
            val guestEntry = receiverEntry.copy(
                login = "guest",
                deviceId = "GUEST_DEVICE_ID",
                accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_GUEST,
            )
            val tunnel = mockk<SftpServerTunnelManager>(relaxed = true)
            val receivers = mockk<ExchangeReceiverControlStreams>(relaxed = true)
            every { tunnel.sendControl(any()) } returns true
            every { receivers.send(receiverEntry.identity, any()) } returns true
            val coordinator = createCoordinator(
                tunnel = tunnel,
                receivers = receivers,
                playbackActive = MutableStateFlow(false),
                hasActiveProducer = MutableStateFlow(false),
                observedReceivers = mutableListOf(),
                initialForeground = true,
                entriesFlow = MutableStateFlow(listOf(outgoingEntry, receiverEntry, guestEntry)),
            )

            val sentOutgoing = coordinator.castBroadcast("b-1", outgoingEntry.identity, listOf("STAGING_ID"))
            val sentReceiver = coordinator.castBroadcast("b-2", receiverEntry.identity, listOf("STAGING_ID"))
            val sentGuest = coordinator.castBroadcast("b-3", guestEntry.identity, listOf("STAGING_ID"))

            assertEquals(1, sentOutgoing)
            assertEquals(1, sentReceiver)
            assertEquals(0, sentGuest)
            verify(exactly = 1) { tunnel.sendControl(match { it.type == DeviceExchangeEnvelope.TYPE_CAST }) }
            verify(exactly = 1) {
                receivers.send(receiverEntry.identity, match { it.type == DeviceExchangeEnvelope.TYPE_CAST })
            }
        }

    @Test
    fun `results merges cast-result from receive-only control stream`() = runTest(UnconfinedTestDispatcher()) {
        val tunnel = mockk<SftpServerTunnelManager>(relaxed = true)
        val receivers = mockk<ExchangeReceiverControlStreams>(relaxed = true)
        val receiverEvents = MutableSharedFlow<ExchangeControlEvent>(extraBufferCapacity = 1)
        receiverEventsFlow = receiverEvents
        val coordinator = createCoordinator(
            tunnel = tunnel,
            receivers = receivers,
            playbackActive = MutableStateFlow(false),
            hasActiveProducer = MutableStateFlow(false),
            observedReceivers = mutableListOf(),
            initialForeground = true,
        )
        val collected = mutableListOf<String>()
        val job = backgroundScope.launch {
            val result = coordinator.results.first()
            collected.add("${result.broadcastId}:${result.receiverDeviceId}:${result.accepted}")
        }
        val envelope = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_CAST_RESULT) {
            addProperty("broadcastId", "b-rx")
            addProperty("receiverDeviceId", "STAGING_ID")
            addProperty("accepted", true)
        }
        receiverEvents.tryEmit(ExchangeControlEvent(receiverEntry, envelope))
        job.join()

        assertTrue(collected == listOf("b-rx:STAGING_ID:true"))
    }

    private var receiverEventsFlow: MutableSharedFlow<ExchangeControlEvent> = MutableSharedFlow()

    private fun TestScope.createCoordinator(
        tunnel: SftpServerTunnelManager,
        receivers: ExchangeReceiverControlStreams,
        playbackActive: MutableStateFlow<Boolean>,
        hasActiveProducer: MutableStateFlow<Boolean>,
        observedReceivers: MutableList<List<DeviceExchangeAccountEntry>>,
        initialForeground: Boolean,
        entriesFlow: MutableStateFlow<List<DeviceExchangeAccountEntry>> =
            MutableStateFlow(listOf(outgoingEntry, receiverEntry)),
    ): ExchangeCastCoordinator {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val childScope = backgroundScope
        every { tunnel.hasActiveProducer } returns hasActiveProducer
        every { tunnel.controlEvents } returns MutableSharedFlow()
        every { receivers.events } returns receiverEventsFlow
        coEvery { receivers.run(any()) } coAnswers {
            val flow = firstArg<Flow<List<DeviceExchangeAccountEntry>>>()
            flow.collect { observedReceivers.add(it) }
        }
        val accounts = mockk<DeviceExchangeAccountRepository>(relaxed = true)
        every { accounts.outgoing } returns MutableStateFlow(outgoingEntry)
        every { accounts.entries } returns entriesFlow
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

    private companion object {
        const val TEST_TS_MS = 1_000L
        const val TEST_TTL_SECONDS = 120L
    }
}
