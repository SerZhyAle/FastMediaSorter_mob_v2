package com.sza.fastmediasorter.domain.usecase.streams

import com.sza.fastmediasorter.data.local.db.StreamSourceEntity
import com.sza.fastmediasorter.data.repository.StreamSourceRepository
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

/**
 * S5508, STREAM-BANK 2.17: observes locally hidden catalog channels so the Streams screen can let
 * the user restore them.
 */
class ObserveHiddenStreamSourcesUseCase @Inject constructor(
    private val repository: StreamSourceRepository,
) {
    operator fun invoke(): Flow<List<StreamSourceEntity>> = repository.observeHiddenSources()
}
