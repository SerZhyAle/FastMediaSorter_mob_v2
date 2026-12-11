package com.sza.fastmediasorter.ui.battery

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * S5265: decomposed positive duration ready for resource formatting in [BatteryRuntimeDialogFragment].
 */
sealed interface FormattedDuration {
    data object Unavailable : FormattedDuration
    data object UnderOneMinute : FormattedDuration
    data class Minutes(val minutes: Long) : FormattedDuration
    data class HoursMinutes(val hours: Long, val minutes: Long) : FormattedDuration
}

/**
 * S5265: freshness classification for a paired watch battery report relative to [nowMs].
 */
enum class WatchReportFreshness {
    MISSING,
    JUST_NOW,
    RECENT_MINUTES,
    STALE
}

/**
 * S5265: structured temperature and voltage values formatted for one decimal locale display.
 */
data class FormattedHealth(
    val celsiusText: String,
    val voltsText: String
)

/**
 * S5265: pure JVM formatting utilities for battery drain, remaining time, current, power,
 * temperature/voltage, and watch-report staleness.
 */
object BatteryRuntimeFormatter {

    private const val MS_PER_MINUTE = 60_000L
    private const val MINUTES_PER_HOUR = 60L
    private const val UA_PER_MA = 1_000
    private const val DECI_CELSIUS_SCALE = 10.0
    private const val MV_PER_VOLT = 1_000.0
    private const val STALE_AFTER_MS = 60L * 60L * 1_000L

    fun formatDuration(durationMillis: Long?): FormattedDuration {
        val validMs = durationMillis?.takeIf { it > 0L } ?: return FormattedDuration.Unavailable
        val totalMinutes = validMs / MS_PER_MINUTE
        return when {
            totalMinutes <= 0L -> FormattedDuration.UnderOneMinute
            totalMinutes < MINUTES_PER_HOUR -> FormattedDuration.Minutes(totalMinutes)
            else -> FormattedDuration.HoursMinutes(
                hours = totalMinutes / MINUTES_PER_HOUR,
                minutes = totalMinutes % MINUTES_PER_HOUR
            )
        }
    }

    fun formatPercentPerHour(percentPerHour: Double?, locale: Locale = Locale.US): String? =
        percentPerHour
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?.let { String.format(locale, "%.1f", it) }

    fun formatCurrentMa(currentMicroamps: Int?): Int? =
        currentMicroamps
            ?.takeIf { it != 0 }
            ?.let { (abs(it.toLong()) / UA_PER_MA).toInt().takeIf { ma -> ma > 0 } }

    fun formatPowerWatts(powerWatts: Double?, locale: Locale = Locale.US): String? =
        powerWatts
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?.let { String.format(locale, "%.1f", it) }

    fun formatHealth(
        temperatureDeciC: Int?,
        voltageMv: Int?,
        locale: Locale = Locale.US
    ): FormattedHealth? {
        val tempC = temperatureDeciC?.let { it / DECI_CELSIUS_SCALE }
        val volts = voltageMv?.takeIf { it > 0 }?.let { it / MV_PER_VOLT }
        if (tempC == null || volts == null) return null
        return FormattedHealth(
            celsiusText = String.format(locale, "%.1f", tempC),
            voltsText = String.format(locale, "%.2f", volts)
        )
    }

    fun classifyWatchFreshness(reportTimestampMs: Long?, nowMs: Long): WatchReportFreshness {
        if (reportTimestampMs == null || reportTimestampMs <= 0L) return WatchReportFreshness.MISSING
        val ageMs = (nowMs - reportTimestampMs).coerceAtLeast(0L)
        return when {
            ageMs >= STALE_AFTER_MS -> WatchReportFreshness.STALE
            ageMs < MS_PER_MINUTE -> WatchReportFreshness.JUST_NOW
            else -> WatchReportFreshness.RECENT_MINUTES
        }
    }

    fun ageMinutes(reportTimestampMs: Long, nowMs: Long): Long =
        ((nowMs - reportTimestampMs).coerceAtLeast(0L).toDouble() / MS_PER_MINUTE).roundToLong()
}
