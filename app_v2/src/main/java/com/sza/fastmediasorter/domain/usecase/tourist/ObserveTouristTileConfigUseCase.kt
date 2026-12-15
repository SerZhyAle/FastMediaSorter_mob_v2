package com.sza.fastmediasorter.domain.usecase.tourist

import com.sza.fastmediasorter.domain.model.tourist.TouristTileConfig
import com.sza.fastmediasorter.domain.repository.TouristTileConfigRepository
import com.sza.fastmediasorter.domain.usecase.sensors.ObserveDeviceAttitudeUseCase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onStart
import javax.inject.Inject

/**
 * FMSAND-5668: observes the Tourist tile layout configuration, loading it lazily off the main thread.
 */
class ObserveTouristTileConfigUseCase @Inject constructor(
    private val repository: TouristTileConfigRepository,
) {
    operator fun invoke(): Flow<TouristTileConfig> =
        repository.config.onStart { repository.ensureLoaded() }
}

/**
 * FMSAND-5668: bundles the live telemetry and tile-config observation streams consumed by
 * `TouristInfoViewModel` to keep its constructor parameter count bounded.
 */
class TouristDashboardFeeds @Inject constructor(
    val dashboard: ObserveTouristDashboardUseCase,
    val watchHealth: ObserveWatchTouristHealthUseCase,
    val counter: ObserveTouristCounterUseCase,
    val attitude: ObserveDeviceAttitudeUseCase,
    val tileConfig: ObserveTouristTileConfigUseCase,
)
