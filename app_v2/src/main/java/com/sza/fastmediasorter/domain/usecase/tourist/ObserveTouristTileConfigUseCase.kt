package com.sza.fastmediasorter.domain.usecase.tourist

import com.sza.fastmediasorter.domain.model.tourist.TouristTileConfig
import com.sza.fastmediasorter.domain.repository.TouristTileConfigRepository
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
