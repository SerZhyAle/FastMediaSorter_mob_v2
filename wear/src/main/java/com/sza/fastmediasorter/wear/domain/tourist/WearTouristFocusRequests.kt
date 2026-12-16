package com.sza.fastmediasorter.wear.domain.tourist

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * FMSAND-5669: the metric a hiking face-slot tap asked Tourist to open on.
 *
 * The launch resolver records it and the Tourist screen applies it, possibly much later on a cold start, so
 * the request outlives both. A singleton because the two never hold a reference to each other.
 */
@Singleton
class WearTouristFocusRequests @Inject constructor() {

    private val pending = MutableStateFlow<TouristMetricType?>(null)

    val requests: StateFlow<TouristMetricType?> = pending.asStateFlow()

    fun request(metric: TouristMetricType) {
        pending.value = metric
    }

    /** Clears only [metric]: a newer tap that arrived while the screen applied this one is kept. */
    fun consume(metric: TouristMetricType) {
        pending.update { if (it == metric) null else it }
    }
}
