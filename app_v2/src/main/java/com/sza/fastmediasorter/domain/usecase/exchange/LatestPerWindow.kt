package com.sza.fastmediasorter.domain.usecase.exchange

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

/**
 * Turns a burst into its last value: a value is emitted [settleMs] after the first one that arrived, as the newest
 * by then, and at most one is emitted per [intervalMs]. Unlike `debounce` an endless burst cannot starve the
 * collector, and unlike `sample` the last value of a finished flow is delivered and a silent source costs no ticks.
 */
internal fun <T : Any> Flow<T>.latestPerWindow(settleMs: Long, intervalMs: Long): Flow<T> {
    val source = this
    return flow {
        coroutineScope {
            val latest = Channel<T>(Channel.CONFLATED)
            launch {
                source.collect { latest.send(it) }
                latest.close()
            }
            for (first in latest) {
                delay(settleMs)
                emit(latest.tryReceive().getOrNull() ?: first)
                delay(intervalMs - settleMs)
            }
        }
    }
}
