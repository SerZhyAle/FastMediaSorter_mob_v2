package com.sza.fastmediasorter.wear.domain.power

import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/**
 * S5265: estimates remaining watch battery runtime and hourly drain rate at the present draw.
 *
 * Uses the same physical algorithm as the phone's `DischargeRateBatteryRuntimeEstimator`:
 * primary answer from remaining charge divided by smoothed current, falling back to the observed
 * percentage drop rate across observations when the fuel gauge withholds current or charge counter.
 */
@Singleton
class WearBatteryRuntimeEstimator @Inject constructor() {

    private var lastPercent: Int? = null
    private var lastTimestampMillis: Long = 0L
    private var percentPerMillis: Double = NO_RATE_OBSERVED
    private var smoothedDrawMicroamps: Double? = null

    /** Restores the last persisted observation from the same boot when the singleton starts cold. */
    @Synchronized
    fun seedObservation(percent: Int, elapsedRealtimeMillis: Long, persistedRatePerMillis: Double = NO_RATE_OBSERVED) {
        if (lastPercent != null) return
        if (percent !in 0..FULL_PERCENT || elapsedRealtimeMillis < 0L) return
        lastPercent = percent
        lastTimestampMillis = elapsedRealtimeMillis
        if (persistedRatePerMillis > NO_RATE_OBSERVED && persistedRatePerMillis.isFinite()) {
            percentPerMillis = persistedRatePerMillis
        }
    }

    @Synchronized
    fun currentAnchor(): ObservationAnchor? =
        lastPercent?.let { ObservationAnchor(it, lastTimestampMillis, percentPerMillis) }

    @Synchronized
    fun estimateRemainingMillis(
        percent: Int,
        isOnExternalPower: Boolean,
        elapsedRealtimeMillis: Long,
        chargeCounterMicroampHours: Int? = null,
        currentMicroamps: Int? = null
    ): Long? {
        if (isOnExternalPower) {
            forgetSample()
            return null
        }
        observe(percent, elapsedRealtimeMillis)
        return estimateFromCurrent(percent, chargeCounterMicroampHours, currentMicroamps)
            ?: estimateFromLevelDrop(percent)
    }

    /** Hourly percentage drain rate derived consistently from remaining time and current percent. */
    fun drainPercentPerHour(percent: Int, remainingMillis: Long?): Double? {
        if (percent <= 0 || remainingMillis == null || remainingMillis <= 0L) return null
        val hours = remainingMillis.toDouble() / MILLIS_PER_HOUR
        val rate = percent / hours
        return rate.takeIf { it.isFinite() && it > 0.0 }
    }

    private fun estimateFromCurrent(percent: Int, counter: Int?, current: Int?): Long? {
        val remainingMicroampHours = counter?.let { normalizeCharge(it, percent) }
        val draw = current?.let(::normalizeCurrent)?.let(::smoothDraw)
        val hours = if (remainingMicroampHours != null && draw != null) remainingMicroampHours / draw else null
        return hours?.let { (it * MILLIS_PER_HOUR).toLong() }?.takeIf { it in PLAUSIBLE_RUNTIME_MILLIS }
    }

    /** Some vendors report the counter in mAh: a full charge under 100 mAh indicates mAh units. */
    private fun normalizeCharge(raw: Int, percent: Int): Double? {
        if (raw <= 0) return null
        val fullCharge = raw.toDouble() * FULL_PERCENT / percent.coerceAtLeast(1)
        return if (fullCharge < MIN_FULL_CHARGE_MICROAMP_HOURS) raw * UNIT_SCALE else raw.toDouble()
    }

    /** Some vendors report mA instead of uA; a magnitude under 10 mA on an active watch means mA. */
    private fun normalizeCurrent(raw: Int): Double? {
        val magnitude = abs(raw.toLong())
        return when {
            raw == Int.MIN_VALUE || magnitude == 0L -> null
            magnitude < MILLIAMP_REPORT_CEILING -> magnitude * UNIT_SCALE
            else -> magnitude.toDouble()
        }
    }

    private fun smoothDraw(sample: Double): Double {
        val next = smoothedDrawMicroamps?.let { it + SMOOTHING_WEIGHT * (sample - it) } ?: sample
        smoothedDrawMicroamps = next
        return next
    }

    private fun estimateFromLevelDrop(percent: Int): Long? {
        val rate = percentPerMillis
        return if (rate > NO_RATE_OBSERVED) {
            (percent / rate).toLong().takeIf { it in PLAUSIBLE_RUNTIME_MILLIS }
        } else {
            null
        }
    }

    private fun observe(percent: Int, elapsedRealtimeMillis: Long) {
        val previousPercent = lastPercent
        if (previousPercent == percent) return
        when {
            previousPercent == null -> Unit
            percent > previousPercent -> percentPerMillis = NO_RATE_OBSERVED
            else -> observeDrop(previousPercent - percent, elapsedRealtimeMillis - lastTimestampMillis)
        }
        lastPercent = percent
        lastTimestampMillis = elapsedRealtimeMillis
    }

    private fun observeDrop(droppedPercent: Int, elapsedMillis: Long) {
        if (elapsedMillis > 0L) {
            percentPerMillis = droppedPercent.toDouble() / elapsedMillis
        }
    }

    private fun forgetSample() {
        lastPercent = null
        lastTimestampMillis = 0L
        percentPerMillis = NO_RATE_OBSERVED
        smoothedDrawMicroamps = null
    }

    data class ObservationAnchor(
        val percent: Int,
        val elapsedRealtimeMillis: Long,
        val percentPerMillis: Double
    )

    private companion object {
        const val NO_RATE_OBSERVED = 0.0
        const val FULL_PERCENT = 100
        const val UNIT_SCALE = 1_000.0
        const val MILLIS_PER_HOUR = 3_600_000.0
        const val MIN_FULL_CHARGE_MICROAMP_HOURS = 100_000.0
        const val MILLIAMP_REPORT_CEILING = 10_000L
        const val SMOOTHING_WEIGHT = 0.3
        val PLAUSIBLE_RUNTIME_MILLIS = 1L..864_000_000L
    }
}
