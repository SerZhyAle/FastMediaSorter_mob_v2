package com.sza.fastmediasorter.domain.usecase.streams

import com.sza.fastmediasorter.data.repository.StreamCollectionRepository
import com.sza.fastmediasorter.data.repository.StreamSourceRepository
import com.sza.fastmediasorter.data.repository.settings.StreamsSessionStore
import javax.inject.Inject

/**
 * Wipes the entire streams database (all channels, durable user state, learned quality memory, and
 * curated collections) in one Room transaction, then clears ephemeral catalog session state so the
 * next Streams open can re-offer catalog import cleanly.
 *
 * @return how many stream channel rows were removed.
 */
class ClearStreamsDatabaseUseCase @Inject constructor(
    private val streamSourceRepository: StreamSourceRepository,
    private val streamCollectionRepository: StreamCollectionRepository,
    private val streamsSessionStore: StreamsSessionStore,
) {
    suspend operator fun invoke(): Int {
        val removed = streamSourceRepository.inTransaction {
            val count = streamSourceRepository.deleteAll()
            streamCollectionRepository.clearAll()
            count
        }
        streamsSessionStore.clear()
        return removed
    }
}
