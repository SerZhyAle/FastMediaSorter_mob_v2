package com.sza.fastmediasorter.wear.ui.battery

import com.sza.fastmediasorter.wear.domain.model.PhoneBatteryReport
import com.sza.fastmediasorter.wear.domain.repository.WearPhoneBatteryRepository
import com.sza.fastmediasorter.wear.domain.usecase.WatchBatteryRuntimeSnapshot
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * S5265: UI state and pure formatting helpers for [WearBatteryStatusScreen].
 */
data class WearBatteryStatusUiState(
    val watch: WatchBatteryRuntimeSnapshot? = null,
    val phone: PhoneBatteryReport? = null,
    val refreshing: Boolean = false
)

object WearBatteryStatusFormatter {

    private const val MILLIAMP_REPORT_CEILING = 10_000L
    private const val MICRO_TO_MILLI = 1_000L
    private const val ONE_MINUTE_MINUTES = 1L

    fun formatDuration(
        millis: Long?,
        hoursMinutesFormat: (Long, Long) -> String,
        minutesFormat: (Long) -> String,
        lessThanMinute: String
    ): String? {
        if (millis == null || millis <= 0L) return null
        val totalMinutes = TimeUnit.MILLISECONDS.toMinutes(millis)
        val hours = TimeUnit.MINUTES.toHours(totalMinutes)
        val minutes = totalMinutes - TimeUnit.HOURS.toMinutes(hours)
        return when {
            totalMinutes < ONE_MINUTE_MINUTES -> lessThanMinute
            hours > 0L -> hoursMinutesFormat(hours, minutes)
            else -> minutesFormat(minutes)
        }
    }

    fun formatDrainPercentPerHour(rate: Double?): String? {
        if (rate == null || !rate.isFinite() || rate <= 0.0) return null
        return String.format(Locale.US, "%.1f %%/h", rate)
    }

    fun currentMilliamps(rawCurrentMicroamps: Int?): Int? = rawCurrentMicroamps
        ?.takeUnless { it == Int.MIN_VALUE }
        ?.let { abs(it.toLong()) }
        ?.takeIf { it > 0L }
        ?.let { magnitude -> if (magnitude < MILLIAMP_REPORT_CEILING) magnitude else magnitude / MICRO_TO_MILLI }
        ?.toInt()

    fun isPhoneStale(report: PhoneBatteryReport?, nowMs: Long): Boolean {
        val ts = report?.timestampMs ?: return false
        return (nowMs - ts) !in 0L..WearPhoneBatteryRepository.STALE_AFTER_MS
    }
}
