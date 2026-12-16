package com.sza.fastmediasorter.wear.domain.usecase

import com.sza.fastmediasorter.wear.domain.model.WearHikingReading
import com.sza.fastmediasorter.wear.domain.repository.WearPressureSampler
import com.sza.fastmediasorter.wear.domain.tourist.WearHikingReadingCalculator
import com.sza.fastmediasorter.wear.domain.tourist.WearHikingReadingValue
import com.sza.fastmediasorter.wear.domain.tourist.WearHikingSnapshotTracker
import com.sza.fastmediasorter.wear.domain.tourist.WearPressureSample
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristTripTracker
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * FMSAND-5669: one hiking reading for a watch-face slot.
 *
 * Passive by design: the barometer is read at most once per [RESAMPLE_AFTER_MS] while a face asks, and the
 * position is only what the Tourist screen last stored - no location request is ever made here.
 */
class LoadWearHikingReadingUseCase @Inject constructor(
    private val snapshotTracker: WearHikingSnapshotTracker,
    private val tripTracker: WearTouristTripTracker,
    private val pressureSampler: WearPressureSampler,
) {

    suspend operator fun invoke(
        reading: WearHikingReading,
        nowMillis: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): WearHikingReadingValue = when (reading) {
        WearHikingReading.SUN -> WearHikingReadingCalculator.sun(snapshotTracker.current().fix, nowMillis, zoneId)
        WearHikingReading.PRESSURE -> WearHikingReadingCalculator.pressure(
            hasSensor = pressureSampler.hasSensor(),
            latest = usablePressure(nowMillis),
            trend = snapshotTracker.trend(nowMillis),
        )
        WearHikingReading.ALTITUDE -> WearHikingReadingCalculator.altitude(
            fix = snapshotTracker.current().fix,
            pressureNowHpa = usablePressure(nowMillis)?.hectopascals,
            nowMillis = nowMillis,
        )
        WearHikingReading.TRIP_DISTANCE -> WearHikingReadingCalculator.tripDistance(
            tripTracker.current().distanceMeters,
        )
    }

    /** Samples the barometer when the stored sample is stale, then returns the newest one still usable. */
    private suspend fun usablePressure(nowMillis: Long): WearPressureSample? {
        if (pressureSampler.hasSensor()) {
            val last = snapshotTracker.current().pressureSamples.lastOrNull()
            if (last == null || nowMillis - last.atMillis >= RESAMPLE_AFTER_MS) {
                pressureSampler.sampleHectopascals()?.let {
                    snapshotTracker.recordPressure(WearPressureSample(atMillis = nowMillis, hectopascals = it))
                }
            }
        }
        return snapshotTracker.current().pressureSamples.lastOrNull()
            ?.takeIf { nowMillis - it.atMillis <= USABLE_FOR_MS }
    }

    private companion object {
        const val RESAMPLE_AFTER_MINUTES = 15L
        const val USABLE_FOR_MINUTES = 45L
        val RESAMPLE_AFTER_MS = TimeUnit.MINUTES.toMillis(RESAMPLE_AFTER_MINUTES)

        // Three missed refreshes: an older pressure no longer says what the air is doing now.
        val USABLE_FOR_MS = TimeUnit.MINUTES.toMillis(USABLE_FOR_MINUTES)
    }
}
