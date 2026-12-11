package com.sza.fastmediasorter.domain.repository

import com.sza.fastmediasorter.domain.model.WatchBatteryReport
import kotlinx.coroutines.flow.Flow

/**
 * S5265: phone-side store and refresh request seam for the paired watch's battery telemetry.
 *
 * Declared in `src/main` and bound per source set (`wearGms` vs `wearStub`) to maintain flavor
 * isolation (CLAUDE.md Rule 14).
 */
interface WatchBatteryReportRepository {

    val report: Flow<WatchBatteryReport?>

    suspend fun save(report: WatchBatteryReport)

    suspend fun requestWatchBatteryRefresh()

    companion object {
        const val STALE_AFTER_MS = 60L * 60L * 1000L
    }
}
