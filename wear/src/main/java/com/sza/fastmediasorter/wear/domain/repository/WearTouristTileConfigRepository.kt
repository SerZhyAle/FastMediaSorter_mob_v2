package com.sza.fastmediasorter.wear.domain.repository

import com.sza.fastmediasorter.wear.domain.capability.WearGeometryDefaults
import com.sza.fastmediasorter.wear.domain.capability.WearRestrictedCapabilities
import com.sza.fastmediasorter.wear.domain.model.WearTouristTilesPayload
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristTileConfig
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristTilePreset
import com.sza.fastmediasorter.wear.domain.usecase.ObserveWearTouristCounterUseCase
import com.sza.fastmediasorter.wear.domain.usecase.ObserveWearTouristDashboardUseCase
import com.sza.fastmediasorter.wear.domain.usecase.ObserveWearTouristWaypointUseCase
import com.sza.fastmediasorter.wear.domain.usecase.ObserveWearTouristWeatherUseCase
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/**
 * FMSAND-5668: persistent storage for Wear OS Tourist tile visibility, order, and preset state.
 */
interface WearTouristTileConfigRepository {

    val config: StateFlow<WearTouristTileConfig>

    suspend fun ensureLoaded()

    suspend fun applyPhoneSync(payload: WearTouristTilesPayload)

    suspend fun setPreset(preset: WearTouristTilePreset)
}

/**
 * FMSAND-5668: bundles the Wear Tourist observation streams consumed by `TouristViewModel` to
 * keep its constructor parameter count bounded.
 */
class WearTouristDashboardFeeds @Inject constructor(
    val observeTelemetry: ObserveWearTouristDashboardUseCase,
    val observeWeather: ObserveWearTouristWeatherUseCase,
    val observeCounter: ObserveWearTouristCounterUseCase,
    val observeWaypoint: ObserveWearTouristWaypointUseCase,
    val tileConfigRepository: WearTouristTileConfigRepository,
)

/**
 * FMSAND-5668: bundles Wear capability flags and Tourist tile configuration for `SettingsViewModel`
 * without exceeding its constructor parameter limit.
 */
class WearSettingsCapabilities @Inject constructor(
    val geometryDefaults: WearGeometryDefaults,
    val restricted: WearRestrictedCapabilities,
    val touristTileConfig: WearTouristTileConfigRepository,
)
