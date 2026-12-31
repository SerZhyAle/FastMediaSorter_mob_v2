package com.sza.fastmediasorter.ui.exchange

import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeLocalFailure
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeServerCall
import com.sza.fastmediasorter.domain.model.ExchangeStreamHealth
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.SftpTunnelState
import com.sza.fastmediasorter.domain.remotecontrol.ManageRemoteControlUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ApplyStandardSettingsUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.DiagnoseExchangeFailureUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ManageExchangeAccountsUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveExchangeServerStatusUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveExchangeServerStatusUseCase.ExchangeLiveStatusSnapshot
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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MyDevicesViewModelStaleTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val entries = MutableStateFlow<List<DeviceExchangeAccountEntry>>(emptyList())
    private val outgoingEntry = MutableStateFlow<DeviceExchangeAccountEntry?>(null)
    private val tunnelState = MutableStateFlow<SftpTunnelState>(SftpTunnelState.Off)
    private val liveStatus = MutableStateFlow(
        ExchangeLiveStatusSnapshot(
            streamHealth = emptyMap(),
            tunnelDirectory = null,
            internetAvailable = true,
            reconnectSignal = 0L,
        ),
    )
    private val accounts = mockk<ManageExchangeAccountsUseCase> {
        every { entries } returns this@MyDevicesViewModelStaleTest.entries
    }
    private val producer = mockk<ManageExchangeProducerUseCase>(relaxed = true) {
        every { outgoing } returns outgoingEntry
        every { tunnelState } returns this@MyDevicesViewModelStaleTest.tunnelState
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
    private val observeServerStatus = mockk<ObserveExchangeServerStatusUseCase>(relaxed = true) {
        every { observeLive() } returns liveStatus
        every { currentLiveDirectory(any()) } returns null
        every { currentStreamHealth(any()) } returns null
    }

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
    fun `dead first server is marked stale and placed after live second server`() = runTest {
        val baseNow = BASE_NOW_MS
        val deadFirst = ENTRY.copy(
            host = "dead.example.org",
            deviceId = "dev-dead",
            lastAnsweredAtMs = baseNow - FOUR_DAYS_MS,
        )
        val liveSecond = ENTRY.copy(
            host = "live.example.org",
            deviceId = "dev-live",
            lastAnsweredAtMs = baseNow,
        )
        val recentlyOffline = ENTRY.copy(
            host = "recent.example.org",
            deviceId = "dev-recent",
            lastAnsweredAtMs = baseNow - ONE_HOUR_MS,
        )
        val emptyDir = DeviceExchangeDirectory(1L, emptyList(), emptyList(), emptyList())
        coEvery { accounts.directory(deadFirst) } returns ExchangeServerCall.Unreachable(
            ExchangeLocalFailure(ExchangeMessage.UNREACHABLE_SERVER),
        )
        coEvery { accounts.directory(recentlyOffline) } returns ExchangeServerCall.Unreachable(
            ExchangeLocalFailure(ExchangeMessage.UNREACHABLE_SERVER),
        )
        coEvery { accounts.directory(liveSecond) } returns ExchangeServerCall.Done(emptyDir)

        val model = createModel().also { it.nowMs = { baseNow } }
        val collectJob = backgroundScope.launch { model.cards.collect {} }
        entries.value = listOf(deadFirst, recentlyOffline, liveSecond)
        advanceUntilIdle()

        val cards = model.cards.value
        assertEquals(
            listOf(liveSecond.identity, recentlyOffline.identity, deadFirst.identity),
            cards.map { it.entry.identity },
        )
        assertFalse(cards[0].isStale)
        assertFalse(cards[1].isStale)
        assertTrue(cards[2].isStale)
        collectJob.cancel()
    }

    @Test
    fun `pre-upgrade offline server with null timestamp is stale only while another server is online`() = runTest {
        val baseNow = BASE_NOW_MS
        val deadNull = ENTRY.copy(
            host = "legacy-dead.example.org",
            deviceId = "dev-dead-null",
            lastAnsweredAtMs = null,
        )
        val liveSecond = ENTRY.copy(
            host = "live.example.org",
            deviceId = "dev-live",
            lastAnsweredAtMs = baseNow,
        )
        val emptyDir = DeviceExchangeDirectory(1L, emptyList(), emptyList(), emptyList())
        coEvery { accounts.directory(deadNull) } returns ExchangeServerCall.Unreachable(
            ExchangeLocalFailure(ExchangeMessage.UNREACHABLE_SERVER),
        )
        coEvery { accounts.directory(liveSecond) } returns ExchangeServerCall.Done(emptyDir)

        val model = createModel().also { it.nowMs = { baseNow } }
        val collectJob = backgroundScope.launch { model.cards.collect {} }
        entries.value = listOf(deadNull, liveSecond)
        advanceUntilIdle()

        val cards = model.cards.value
        assertEquals(listOf(liveSecond.identity, deadNull.identity), cards.map { it.entry.identity })
        assertTrue(cards.last().isStale)
        collectJob.cancel()
    }

    @Test
    fun `refreshStatuses moves offline entry back to Checking and live receiver directory sets Online`() = runTest {
        val peer = SftpRendezvousDevice(
            deviceId = "dev-2",
            deviceName = "PC",
            product = "fms-windows",
            productVersion = null,
            platform = null,
            roles = emptyList(),
            presence = SftpRendezvousDevice.PRESENCE_ONLINE,
            updatedAtMs = 0L,
            writtenAtMs = 0L,
            ttlSeconds = 60L,
        )
        val dir = DeviceExchangeDirectory(1L, listOf(peer), emptyList(), emptyList())
        entries.value = listOf(ENTRY)
        coEvery { accounts.directory(ENTRY) } returns ExchangeServerCall.Unreachable(
            ExchangeLocalFailure(ExchangeMessage.UNREACHABLE_SERVER),
        )
        val model = createModel()
        val cardsJob = backgroundScope.launch { model.cards.collect {} }
        val syncJob = backgroundScope.launch { model.liveStatusSync.collect {} }

        advanceUntilIdle()
        assertEquals(ExchangeServerStatus.Offline, model.cards.value.single().status)

        coEvery { accounts.directory(ENTRY) } coAnswers { awaitCancellation() }
        model.refreshStatuses()
        runCurrent()
        assertEquals(ExchangeServerStatus.Checking, model.cards.value.single().status)

        liveStatus.value = ExchangeLiveStatusSnapshot(
            streamHealth = mapOf(ENTRY.identity to ExchangeStreamHealth.Connected),
            tunnelDirectory = null,
            internetAvailable = true,
            reconnectSignal = 0L,
            receiverDirectories = mapOf(ENTRY.identity to dir),
        )
        runCurrent()
        assertEquals(ExchangeServerStatus.Online(1), model.cards.value.single().status)

        syncJob.cancel()
        cardsJob.cancel()
    }

    private companion object {
        val ENTRY = DeviceExchangeAccountEntry(
            host = "exchange.example.org",
            port = 8443,
            login = "alice",
            deviceId = "dev-1",
            pinnedCertificate = null,
        )
        const val BASE_NOW_MS = 1_760_000_000_000L
        const val ONE_HOUR_MS = 3_600_000L
        const val FOUR_DAYS_MS = 4L * 24L * ONE_HOUR_MS
    }
}
