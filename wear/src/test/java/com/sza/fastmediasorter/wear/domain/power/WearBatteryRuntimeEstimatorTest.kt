package com.sza.fastmediasorter.wear.domain.power

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WearBatteryRuntimeEstimatorTest {

    private val estimator = WearBatteryRuntimeEstimator()
    private val oneHour = 3_600_000L
    private val oneMinute = 60_000L

    @Test
    fun `first read estimates from remaining charge and current`() {
        val remaining = estimator.estimateRemainingMillis(
            percent = 50,
            isOnExternalPower = false,
            elapsedRealtimeMillis = 0L,
            chargeCounterMicroampHours = 200_000,
            currentMicroamps = -50_000
        )

        assertEquals(4 * oneHour, remaining)
        assertEquals(12.5, requireNotNull(estimator.drainPercentPerHour(50, remaining)), 0.001)
    }

    @Test
    fun `seeded observation enables immediate level-drop fallback across process restart`() {
        estimator.seedObservation(percent = 80, elapsedRealtimeMillis = 10_000L)

        val remaining = estimator.estimateRemainingMillis(
            percent = 70,
            isOnExternalPower = false,
            elapsedRealtimeMillis = 10_000L + oneMinute
        )

        assertEquals(7 * oneMinute, remaining)
    }

    @Test
    fun `external power resets observation and returns null`() {
        estimator.estimateRemainingMillis(percent = 80, isOnExternalPower = false, elapsedRealtimeMillis = 0L)
        estimator.estimateRemainingMillis(percent = 70, isOnExternalPower = false, elapsedRealtimeMillis = oneMinute)

        val whileCharging = estimator.estimateRemainingMillis(
            percent = 71,
            isOnExternalPower = true,
            elapsedRealtimeMillis = 2 * oneMinute,
            chargeCounterMicroampHours = 200_000,
            currentMicroamps = 50_000
        )

        assertNull(whileCharging)
        assertNull(estimator.currentAnchor())
    }
}
