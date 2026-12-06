package com.sza.fastmediasorter.domain.repository

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S3764 / S5265: the non-Wear flavors' inert [PhoneBatteryReportSender].
 */
@Singleton
class NoOpPhoneBatteryReportSender @Inject constructor() : PhoneBatteryReportSender {

    override fun observeAndPush(scope: CoroutineScope): Job = Job().apply { complete() }

    override suspend fun pushNow() = Unit
}
