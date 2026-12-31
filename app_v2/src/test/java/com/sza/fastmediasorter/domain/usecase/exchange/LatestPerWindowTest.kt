package com.sza.fastmediasorter.domain.usecase.exchange

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class LatestPerWindowTest {

    @Test
    fun `a burst is delivered once as its last value`() = runTest {
        assertEquals(listOf(3), flowOf(1, 2, 3).latestPerWindow(SETTLE_MS, INTERVAL_MS).toList())
    }

    @Test
    fun `an endless burst keeps emitting at the bounded rate and ends with the last value`() = runTest {
        val source = flow {
            repeat(ENDLESS_EVENTS) {
                emit(it)
                delay(EVENT_GAP_MS)
            }
        }
        val times = mutableListOf<Long>()
        val seen = mutableListOf<Int>()

        source.latestPerWindow(SETTLE_MS, INTERVAL_MS).collect {
            times += currentTime
            seen += it
        }

        assertEquals(SETTLE_MS, times.first())
        assertTrue(times.zipWithNext().all { (before, after) -> after - before >= INTERVAL_MS })
        assertTrue(seen.size > 1)
        assertEquals(ENDLESS_EVENTS - 1, seen.last())
    }

    @Test
    fun `a source failure reaches the collector`() = runTest {
        val failing = flow<Int> { throw IOException("gone") }

        val failure = runCatching { failing.latestPerWindow(SETTLE_MS, INTERVAL_MS).first() }.exceptionOrNull()

        assertTrue(failure is IOException)
    }

    private companion object {
        const val SETTLE_MS = 250L
        const val INTERVAL_MS = 1_000L
        const val EVENT_GAP_MS = 50L
        const val ENDLESS_EVENTS = 61
    }
}
