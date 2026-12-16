package com.sza.fastmediasorter.domain.usecase.tourist

import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.domain.model.sensors.SensorCapability
import com.sza.fastmediasorter.domain.model.tourist.TouristTileType
import com.sza.fastmediasorter.domain.model.tourist.isOfferedFor
import com.sza.fastmediasorter.domain.repository.SensorAvailabilityRepository
import javax.inject.Inject

/**
 * FMSAND-5668: the Tourist tiles this device can show at all - its sensors and the watch health link decide,
 * never a permission, so the tile editor lists only what could ever fill.
 */
class GetOfferedTouristTilesUseCase @Inject constructor(
    private val sensorAvailabilityRepository: SensorAvailabilityRepository,
    private val capabilityAvailability: CapabilityAvailability,
) {
    operator fun invoke(): List<TouristTileType> {
        val capabilities = SensorCapability.entries
            .filter { sensorAvailabilityRepository.isAvailable(it) }
            .toSet()
        val watchOffered = capabilityAvailability.isWatchHealthAvailable()
        return TouristTileType.entries.filter { it.isOfferedFor(capabilities, watchOffered) }
    }
}
