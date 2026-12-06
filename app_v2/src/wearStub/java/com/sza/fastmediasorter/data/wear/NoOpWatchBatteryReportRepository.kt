package com.sza.fastmediasorter.data.wear

import com.sza.fastmediasorter.domain.model.WatchBatteryReport
import com.sza.fastmediasorter.domain.repository.WatchBatteryReportRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S5265: inert [WatchBatteryReportRepository] for flavors without Wear companion support.
 */
@Singleton
class NoOpWatchBatteryReportRepository @Inject constructor() : WatchBatteryReportRepository {

    override val report: Flow<WatchBatteryReport?> = flowOf(null)

    override suspend fun save(report: WatchBatteryReport) = Unit

    override suspend fun requestWatchBatteryRefresh() = Unit
}
