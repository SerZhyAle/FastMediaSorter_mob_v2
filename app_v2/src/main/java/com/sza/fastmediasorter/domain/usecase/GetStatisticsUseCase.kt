package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.domain.repository.StatisticsRepository
import com.sza.fastmediasorter.domain.stats.LiveSessionSource
import com.sza.fastmediasorter.domain.stats.StatsCategory
import com.sza.fastmediasorter.domain.stats.StatsCategoryAvailability
import com.sza.fastmediasorter.domain.stats.StatsKey
import com.sza.fastmediasorter.domain.stats.StatsSink
import com.sza.fastmediasorter.domain.stats.StatsSnapshot
import javax.inject.Inject

/**
 * Reads the all-time statistics snapshot for the dashboard (S0473 Phase 04).
 *
 * Thin orchestration only: fetches the snapshot from the repository and exposes the
 * flavor-available category set. No formatting and no Android dependencies - presentation
 * mapping lives in the ViewModel and [com.sza.fastmediasorter.ui.statistics.StatisticsRowFormatter].
 */
class GetStatisticsUseCase @Inject constructor(
    private val repository: StatisticsRepository,
    private val availability: StatsCategoryAvailability,
    private val statsSink: StatsSink,
    private val liveSession: LiveSessionSource,
) {

    /** All-time snapshot: always-on baseline plus detailed opt-in counters. */
    suspend operator fun invoke(): StatsSnapshot {
        // Persist any operations still buffered in the in-memory batch before reading, so a copy/move
        // completed within the flush debounce window is not read back as 0 (S0652). No-op when the
        // sink is disabled or empty.
        statsSink.flushNow()
        return repository.getSnapshot().withLiveSession()
    }

    // Added to the returned copy only: the tracker persists the session itself when it ends.
    private fun StatsSnapshot.withLiveSession(): StatsSnapshot {
        val liveMs = liveSession.liveSessionMs() ?: return this
        return copy(
            counters = counters +
                (StatsKey.SESSIONS to count(StatsKey.SESSIONS) + 1L) +
                (StatsKey.ACTIVE_MS to count(StatsKey.ACTIVE_MS) + liveMs)
        )
    }

    /** Categories that make sense for the current flavor (unavailable ones are hidden, not zeroed). */
    fun availableCategories(): Set<StatsCategory> = availability.availableCategories()
}
