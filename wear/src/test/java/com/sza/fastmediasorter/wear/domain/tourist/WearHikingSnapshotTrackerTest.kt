package com.sza.fastmediasorter.wear.domain.tourist

import com.sza.fastmediasorter.wear.domain.usecase.FakeWearPreferencesRepository
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class WearHikingSnapshotTrackerTest {

    @Test
    fun `a stored snapshot is loaded by current`() = runTest {
        val stored = WearHikingSnapshot(fix = FIX, pressureSamples = listOf(WearPressureSample(T0, 1010f)))
        val preferences = FakeWearPreferencesRepository().apply {
            setHikingSnapshot(WearHikingSnapshotCodec.encode(stored))
        }

        assertEquals(stored, WearHikingSnapshotTracker(preferences).current())
    }

    @Test
    fun `a second pressure inside the one-minute spacing is not kept`() = runTest {
        val tracker = WearHikingSnapshotTracker(FakeWearPreferencesRepository())

        tracker.recordPressure(WearPressureSample(T0, 1010f))
        tracker.recordPressure(WearPressureSample(T0 + HALF_MINUTE_MS, 1009f))

        assertEquals(listOf(WearPressureSample(T0, 1010f)), tracker.current().pressureSamples)
    }

    @Test
    fun `merged samples not newer than the stored last one are dropped`() = runTest {
        val stored = WearHikingSnapshot(
            fix = null,
            pressureSamples = listOf(WearPressureSample(T0, 1010f), WearPressureSample(T0 + 2 * MINUTE_MS, 1009f)),
        )
        val preferences = FakeWearPreferencesRepository().apply {
            setHikingSnapshot(WearHikingSnapshotCodec.encode(stored))
        }
        val tracker = WearHikingSnapshotTracker(preferences)

        tracker.mergePressureSamples(
            listOf(
                WearPressureSample(T0 + MINUTE_MS, 1000f),
                WearPressureSample(T0 + 2 * MINUTE_MS, 1000f),
                WearPressureSample(T0 + 5 * MINUTE_MS, 1008f),
            ),
        )

        val expected = stored.pressureSamples + WearPressureSample(T0 + 5 * MINUTE_MS, 1008f)
        assertEquals(expected, tracker.current().pressureSamples)
        assertEquals(expected, WearHikingSnapshotCodec.decode(preferences.hikingSnapshotValue)?.pressureSamples)
    }

    @Test
    fun `a recorded fix is persisted and decodes back`() = runTest {
        val preferences = FakeWearPreferencesRepository()
        val tracker = WearHikingSnapshotTracker(preferences)

        tracker.recordFix(FIX)

        assertEquals(FIX, WearHikingSnapshotCodec.decode(preferences.hikingSnapshotValue)?.fix)
    }

    @Test
    fun `a recorded fix keeps the stored pressure history`() = runTest {
        val samples = listOf(WearPressureSample(T0, 1010f))
        val preferences = FakeWearPreferencesRepository().apply {
            setHikingSnapshot(WearHikingSnapshotCodec.encode(WearHikingSnapshot(fix = null, pressureSamples = samples)))
        }
        val tracker = WearHikingSnapshotTracker(preferences)

        tracker.recordFix(FIX)

        assertEquals(samples, WearHikingSnapshotCodec.decode(preferences.hikingSnapshotValue)?.pressureSamples)
    }

    private companion object {
        const val T0 = 1_000_000L
        const val MINUTE_MS = 60_000L
        const val HALF_MINUTE_MS = 30_000L
        val FIX = WearHikingFix(
            latitude = 46.48,
            longitude = 30.72,
            elevationMeters = 41.5,
            pressureHpa = 1012.25f,
            atMillis = T0,
        )
    }
}
