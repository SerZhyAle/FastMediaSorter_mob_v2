package com.sza.fastmediasorter.wear.ui.exchange

import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeAccountRepository
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeCircleStore
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeControlStreams
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeEntry
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeLiveStream
import com.sza.fastmediasorter.wear.domain.model.WearExchangeMessage
import com.sza.fastmediasorter.wear.domain.usecase.WearMarksSwitchUseCase
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** Verifies Exchange servers rows map live/failure state and circle access-mode / P22 update state. */
@OptIn(ExperimentalCoroutinesApi::class)
class WearExchangeServersViewModelTest {

    private val working = WearExchangeEntry(
        host = "ok.example",
        port = 8443,
        login = "owner",
        deviceId = "DEV1",
        pinnedCertificate = null,
        outgoing = true,
        features = listOf(WearExchangeEntry.FEATURE_SEALED, WearExchangeEntry.FEATURE_CIRCLE),
    )
    private val offline = WearExchangeEntry("down.example", 8443, "owner", "DEV2", null)
    private val revoked = WearExchangeEntry(
        host = "old.example",
        port = 8443,
        login = "owner",
        deviceId = "DEV3",
        pinnedCertificate = null,
        features = listOf(WearExchangeEntry.FEATURE_SEALED),
    )

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `maps live, unreachable, revoked, personal circle, strict, and P22 server-update states`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val entriesFlow = MutableStateFlow(listOf(working, offline, revoked))
        val liveFlow = MutableStateFlow(
            mapOf(working.identity to WearExchangeLiveStream(working.identity, 1L, null)),
        )
        val failuresFlow = MutableStateFlow(
            mapOf(
                offline.identity to WearExchangeMessage.UNREACHABLE_SERVER,
                revoked.identity to WearExchangeMessage.DEVICE_REVOKED,
            ),
        )
        val accounts = mockk<WearExchangeAccountRepository> {
            every { entries } returns entriesFlow
        }
        val streams = mockk<WearExchangeControlStreams> {
            every { live } returns liveFlow
            every { failures } returns failuresFlow
        }
        val marks = mockk<WearMarksSwitchUseCase> {
            every { failures } returns MutableStateFlow(emptyMap())
            every { reports } returns MutableStateFlow(emptyMap())
        }
        val personalState = CircleMembershipState.strict().link(
            CircleIdentity(
                circleId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 1 }),
                secret = ByteArray(CircleCrypto.SECRET_LENGTH) { 2 },
                epoch = 1L,
            ),
            emptyMap(),
        )
        val circleChanges = MutableSharedFlow<String>(extraBufferCapacity = 4)
        val circleStore = mockk<WearExchangeCircleStore> {
            every { stateChanges } returns circleChanges
            coEvery { existing(working.deviceId) } returns personalState
            coEvery { existing(offline.deviceId) } returns null
            coEvery { existing(revoked.deviceId) } returns null
        }

        val viewModel = WearExchangeServersViewModel(accounts, streams, marks, circleStore)
        val job = launch { viewModel.rows.collect() }
        runCurrent()

        assertEquals(
            listOf(
                WearExchangeServerRow(
                    working,
                    WearExchangeServerState.CONNECTED,
                    circleState = WearExchangeCircleUiState.PERSONAL,
                ),
                WearExchangeServerRow(
                    offline,
                    WearExchangeServerState.NO_CONNECTION,
                    circleState = WearExchangeCircleUiState.STRICT,
                ),
                WearExchangeServerRow(
                    revoked,
                    WearExchangeServerState.REMOVED_FROM_ACCOUNT,
                    circleState = WearExchangeCircleUiState.SERVER_NEEDS_UPDATE,
                ),
            ),
            viewModel.rows.value,
        )

        failuresFlow.value = mapOf(offline.identity to WearExchangeMessage.UNREACHABLE_SERVER)
        runCurrent()
        assertEquals(WearExchangeServerState.NO_CONNECTION, viewModel.rows.value?.last()?.state)

        liveFlow.value = liveFlow.value + (revoked.identity to WearExchangeLiveStream(revoked.identity, 2L, null))
        runCurrent()
        assertEquals(WearExchangeServerState.CONNECTED, viewModel.rows.value?.last()?.state)

        job.cancel()
    }

    @Test
    fun `resolveCircleUiState hides circle line for guest entries`() {
        val guest = WearExchangeEntry(
            host = "g.example",
            port = 8443,
            login = "guest",
            deviceId = "DEV_GUEST",
            pinnedCertificate = null,
            accountKind = WearExchangeEntry.ACCOUNT_KIND_GUEST,
        )
        assertEquals(WearExchangeCircleUiState.GUEST_OR_NONE, resolveCircleUiState(guest, null))
    }
}
