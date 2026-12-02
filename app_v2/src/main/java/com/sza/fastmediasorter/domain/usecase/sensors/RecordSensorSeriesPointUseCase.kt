package com.sza.fastmediasorter.domain.usecase.sensors

import com.sza.fastmediasorter.domain.model.sensors.SensorSeriesId
import com.sza.fastmediasorter.domain.model.sensors.SensorSeriesPoint
import com.sza.fastmediasorter.domain.repository.SensorSeriesRepository
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/**
 * S1179: appends one sample to a chart series, holding the three rules that keep the series a trip
 * meter rather than a moving window.
 *
 * The throttle thins what is plotted, never what is counted: a sample inside the window adds no point
 * but still adds its distance delta to the newest one, because a delta is an increment of the trip
 * meter and dropping it would under-count the distance for as long as fixes arrive faster than the
 * window.
 *
 * S5060: the same holds for a sample with no plotted value. A fix that carries a position but no
 * altitude has nothing to draw, yet its distance delta is still travelled distance, so a null
 * `primaryValue` never appends a point and folds the delta exactly like a throttled sample. A delta
 * that arrives before the first point has no point to ride on and is not counted - the chart is
 * empty and shows no distance until the first value is plotted.
 */
class RecordSensorSeriesPointUseCase @Inject constructor(
    private val repository: SensorSeriesRepository,
) {

    suspend operator fun invoke(
        id: SensorSeriesId,
        primaryValue: Double?,
        secondaryDelta: Double?,
        takenAtMillis: Long,
    ) {
        if (primaryValue == null && secondaryDelta == null) return

        val stored = repository.observe(id).first()
        val newest = stored.lastOrNull()
        val throttled = newest != null && takenAtMillis - newest.takenAtMillis < MIN_SAMPLE_INTERVAL_MS
        if (primaryValue == null || throttled) {
            if (newest != null && secondaryDelta != null) {
                repository.updateSecondaryValue(newest.id, (newest.secondaryValue ?: 0.0) + secondaryDelta)
            }
            return
        }

        if (stored.size >= MAX_POINTS) {
            repository.keepOnly(id, survivorsOf(stored))
        }
        repository.append(
            id,
            SensorSeriesPoint(
                takenAtMillis = takenAtMillis,
                primaryValue = primaryValue,
                secondaryValue = secondaryDelta?.plus(newest?.secondaryValue ?: 0.0)
            )
        )
    }

    /**
     * Halves the series by keeping every second point, then re-adds the newest one if that thinning
     * dropped it. Both ends must survive: the series means "since the last reset", so losing the head
     * would silently redefine it as a moving window, and losing the tail would rewind the running
     * total the next sample builds on.
     */
    private fun survivorsOf(stored: List<SensorSeriesPoint>): List<Long> {
        val kept = stored.filterIndexed { index, _ -> index % 2 == 0 }.map { it.id }
        val newestId = stored.last().id
        return if (newestId in kept) kept else kept + newestId
    }

    internal companion object {
        internal const val MIN_SAMPLE_INTERVAL_MS = 5_000L
        internal const val MAX_POINTS = 720
    }
}
