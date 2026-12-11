package com.sza.fastmediasorter.domain.repository

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job

/**
 * S3764 / S5265: how this phone publishes its battery charge and runtime snapshot to the watch.
 *
 * An interface rather than the type FastMediaSorterApp injects by concrete name for the S3220
 * seam's reason: the Application lives in `src/main`, which cannot reference a `wearGms` type, so
 * the capability is declared here and bound per source set - the GMS sender under `wearGms`, an
 * inert no-op under `wearStub`.
 */
interface PhoneBatteryReportSender {
    fun observeAndPush(scope: CoroutineScope): Job

    /** S5265: pushes the current battery snapshot immediately when the watch requests an update. */
    suspend fun pushNow()
}
