package com.sza.fastmediasorter.wear.ui.exchange

import com.sza.fastmediasorter.wear.data.exchange.WearExchangeAccountRepository
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeControlStreams
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeEntry
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeLiveStream
import com.sza.fastmediasorter.wear.domain.model.WearExchangeMessage
import com.sza.fastmediasorter.wear.domain.usecase.WearMarksSwitchUseCase
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

/** Verifies Exchange servers rows map control stream live/failure state to Connected, No connection, or Removed. */
@OptIn(ExperimentalCoroutinesApi::class)
class WearExchangeServersViewModelTest {

    private val working = WearExchangeEntry("ok.example", 8443, "owner", "DEV1", null, outgoing = true)
    private val offline = WearExchangeEntry("down.example", 8443, "owner", "DEV2", null)
    private val revoked = WearExchangeEntry("old.example", 8443, "owner", "DEV3", null)

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `maps live, unreachable, and revoked entries to distinct server states`() = runTest {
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

        val viewModel = WearExchangeServersViewModel(accounts, streams, marks)
        val job = launch { viewModel.rows.collect() }
        runCurrent()

        assertEquals(
            listOf(
                WearExchangeServerRow(working, WearExchangeServerState.CONNECTED),
                WearExchangeServerRow(offline, WearExchangeServerState.NO_CONNECTION),
                WearExchangeServerRow(revoked, WearExchangeServerState.REMOVED_FROM_ACCOUNT),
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
}
