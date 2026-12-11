package com.sza.fastmediasorter.domain.usecase.devicestatus

import com.sza.fastmediasorter.domain.model.WatchBatteryReport
import com.sza.fastmediasorter.domain.repository.WatchBatteryReportRepository
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

/** S5265: the paired watch's latest battery report, and the request that asks the watch for a fresh one. */
class ObserveWatchBatteryReportUseCase @Inject constructor(
    private val watchBatteryReportRepository: WatchBatteryReportRepository,
) {
    operator fun invoke(): Flow<WatchBatteryReport?> = watchBatteryReportRepository.report

    suspend fun requestRefresh() = watchBatteryReportRepository.requestWatchBatteryRefresh()

    fun isStale(report: WatchBatteryReport, nowMs: Long): Boolean =
        nowMs - report.timestampMs >= WatchBatteryReportRepository.STALE_AFTER_MS
}
