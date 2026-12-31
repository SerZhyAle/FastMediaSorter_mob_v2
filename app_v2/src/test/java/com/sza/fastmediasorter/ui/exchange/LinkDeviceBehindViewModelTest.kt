package com.sza.fastmediasorter.ui.exchange

import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.domain.exchange.CircleLinkCoordinator
import com.sza.fastmediasorter.domain.exchange.CircleLinkEvent
import com.sza.fastmediasorter.domain.exchange.CircleLocalHandoverUseCase
import com.sza.fastmediasorter.domain.exchange.PendingSasApproval
import com.sza.fastmediasorter.domain.exchange.SasJoinerProgress
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeServerCall
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.usecase.exchange.ManageExchangeAccountsUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveExchangeServerStatusUseCase
import com.sza.fastmediasorter.testing.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Verifies `W38` / `DEVICE-EXCHANGE` 1.57 item `JX` invite blocking in [LinkDeviceViewModel]. */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkDeviceBehindViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun `behind circle entry blocks auto-invite and manual generateInvite W38`() = runTest {
        val entries = MutableStateFlow<List<DeviceExchangeAccountEntry>>(emptyList())
        val accounts = mockk<ManageExchangeAccountsUseCase>(relaxed = true) {
            every { this@mockk.entries } returns entries
        }
        val coordinator = mockk<CircleLinkCoordinator>(relaxed = true) {
            every { pendingSasApproval } returns MutableStateFlow<PendingSasApproval?>(null)
            every { sasJoinerProgress } returns MutableStateFlow<SasJoinerProgress>(SasJoinerProgress.Idle)
            every { events } returns MutableSharedFlow<CircleLinkEvent>()
        }
        val localHandover = mockk<CircleLocalHandoverUseCase>(relaxed = true) {
            coEvery { findJoinerCandidateEntry() } returns null
            every { isEnrollHandoverOnCooldown() } returns false
        }
        val observeServerStatus = mockk<ObserveExchangeServerStatusUseCase>(relaxed = true) {
            every { currentLiveDirectory(any()) } returns null
            every { currentStreamHealth(any()) } returns null
        }

        val circleId = "24Ns3GBEVMb94CSQCJMrog"
        val behindEntry = DeviceExchangeAccountEntry(
            host = "live.example.org",
            port = 8443,
            login = "alice",
            deviceId = "dev-behind",
            pinnedCertificate = null,
            features = listOf(DeviceExchangeAccountEntry.FEATURE_SEALED, DeviceExchangeAccountEntry.FEATURE_CIRCLE),
            accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
        )
        val aheadPeer = buildAheadPeer(circleId)
        coEvery { coordinator.isEntryBehind(behindEntry, any()) } returns true
        coEvery { accounts.directory(behindEntry) } returns ExchangeServerCall.Done(
            DeviceExchangeDirectory(1L, listOf(aheadPeer), emptyList(), emptyList()),
        )

        val vm = LinkDeviceViewModel(
            accounts = accounts,
            coordinator = coordinator,
            localHandover = localHandover,
            observeServerStatus = observeServerStatus,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            probeTimeoutMs = TEST_PROBE_TIMEOUT_MS,
        )
        entries.value = listOf(behindEntry)
        advanceUntilIdle()

        assertTrue(vm.uiState.value.isBehindCircle)
        assertNull(vm.uiState.value.inviteEncoded)
        vm.generateInvite()
        advanceUntilIdle()
        coVerify(exactly = 0) { coordinator.createInviteLink(any()) }

        vm.setJoinOnlyMode(true)
        assertTrue(vm.uiState.value.joinOnlyMode)
        vm.generateInvite()
        advanceUntilIdle()
        coVerify(exactly = 0) { coordinator.createInviteLink(any()) }
    }

    private fun buildAheadPeer(circleId: String) = SftpRendezvousDevice(
        deviceId = "dev-ahead",
        deviceName = "PC",
        product = "filedo",
        productVersion = null,
        platform = "windows",
        roles = emptyList(),
        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
        updatedAtMs = TEST_NOW_MS,
        writtenAtMs = TEST_NOW_MS,
        ttlSeconds = 60L,
        capabilities = listOf(
            SftpRendezvousDevice.CAPABILITY_E2E_V1,
            SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
        ),
        lastSeenMs = TEST_NOW_MS,
        circle = DeviceExchangeCircleRecord(
            version = 1,
            id = circleId,
            epoch = 2L,
            tag = "ahead-tag",
        ),
    )

    private companion object {
        const val TEST_NOW_MS = 1_750_000_000_000L
        const val TEST_PROBE_TIMEOUT_MS = 1_000L
    }
}
