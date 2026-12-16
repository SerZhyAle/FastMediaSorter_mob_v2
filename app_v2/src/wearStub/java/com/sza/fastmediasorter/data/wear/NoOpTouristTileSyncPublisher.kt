package com.sza.fastmediasorter.data.wear

import com.sza.fastmediasorter.domain.model.tourist.TouristTileConfig
import com.sza.fastmediasorter.domain.repository.TouristTileSyncPublisher
import javax.inject.Inject

/**
 * FMSAND-5668: no-op Tourist tile sync publisher for flavors without Wear companion support.
 */
class NoOpTouristTileSyncPublisher @Inject constructor() : TouristTileSyncPublisher {

    override val isSupported: Boolean = false

    override suspend fun publish(config: TouristTileConfig) = Unit
}
