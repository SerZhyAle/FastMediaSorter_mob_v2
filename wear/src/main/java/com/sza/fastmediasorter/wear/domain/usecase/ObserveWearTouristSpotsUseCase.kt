package com.sza.fastmediasorter.wear.domain.usecase

import com.sza.fastmediasorter.wear.domain.repository.WearTouristSavedSpotsRepository
import com.sza.fastmediasorter.wear.domain.tourist.WearSavedSpotsSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import javax.inject.Inject

/** FMSAND-5665: the stored spot list for the watch spot screen, loaded on first collection. */
class ObserveWearTouristSpotsUseCase @Inject constructor(
    private val repository: WearTouristSavedSpotsRepository,
) {

    operator fun invoke(): Flow<WearSavedSpotsSnapshot> = flow {
        repository.ensureLoaded()
        emitAll(repository.snapshot)
    }
}
