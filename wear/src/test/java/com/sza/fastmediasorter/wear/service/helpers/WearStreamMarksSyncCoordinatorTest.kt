package com.sza.fastmediasorter.wear.service.helpers

import com.sza.fastmediasorter.wear.data.exchange.WearExchangeControlStreams
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeEntry
import com.sza.fastmediasorter.wear.data.network.FakeWearExchangeEntryStore
import com.sza.fastmediasorter.wear.domain.usecase.SyncWearStreamMarksUseCase
import com.sza.fastmediasorter.wear.domain.usecase.WearStreamMarksWayUseCase
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** STREAM-MARKS-SYNC rule 25: a switch that goes off stops the sync that runs with its entry. */
@OptIn(ExperimentalCoroutinesApi::class)
class WearStreamMarksSyncCoordinatorTest {

    private val home = WearExchangeEntry("home.example", 8443, "owner", "DEV1", null, marksSync = true)
    private val work = WearExchangeEntry("work.example", 8443, "owner", "DEV2", null, marksSync = true)
    private val store = FakeWearExchangeEntryStore(home, work)
    private val sync = mockk<SyncWearStreamMarksUseCase>()
    private val streams = mockk<WearExchangeControlStreams> {
        every { live } returns MutableStateFlow(emptyMap())
        every { events } returns MutableSharedFlow()
    }

    @Test
    fun `a switch that goes off stops the running sync and the entries still on start over`() = runTest {
        var begun = 0
        var stopped = 0
        coEvery { sync.invoke() } coAnswers {
            begun++
            try {
                awaitCancellation()
            } finally {
                stopped++
            }
        }
        val coordinator = WearStreamMarksSyncCoordinator(
            streams = streams,
            store = store,
            carriers = mockk(),
            records = mockk(),
            sync = sync,
            way = WearStreamMarksWayUseCase(store),
            publisher = mockk(relaxed = true),
        )
        backgroundScope.launch { coordinator.follow() }
        runCurrent()
        assertEquals(1 to 0, begun to stopped)

        store.put(work.copy(marksSync = false))
        runCurrent()
        assertEquals(2 to 1, begun to stopped)

        store.put(home.copy(marksSync = false))
        runCurrent()
        assertEquals(2 to 2, begun to stopped)
    }
}
