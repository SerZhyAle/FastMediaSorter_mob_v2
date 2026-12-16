package com.sza.fastmediasorter.domain.repository

import com.sza.fastmediasorter.domain.model.tourist.TouristTileConfig

/**
 * FMSAND-5668: flavor-isolated publisher pushing phone Tourist tile layout config to the paired watch.
 */
interface TouristTileSyncPublisher {

    val isSupported: Boolean

    suspend fun publish(config: TouristTileConfig)
}
