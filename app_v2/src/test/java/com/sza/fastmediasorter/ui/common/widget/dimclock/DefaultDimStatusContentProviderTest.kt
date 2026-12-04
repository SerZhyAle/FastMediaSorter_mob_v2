package com.sza.fastmediasorter.ui.common.widget.dimclock

import com.sza.fastmediasorter.domain.model.devicestatus.BatteryStatus
import com.sza.fastmediasorter.domain.model.devicestatus.MetricValue
import com.sza.fastmediasorter.domain.usecase.devicestatus.GetBatteryStatusUseCase
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * S5140: DIM-CLOCK-OVERLAY rule 4 - a level the platform does not report reaches the overlay as
 * absent, never as a made-up number.
 */
class DefaultDimStatusContentProviderTest {

    private val getBatteryStatus = mockk<GetBatteryStatusUseCase>()
    private val provider = DefaultDimStatusContentProvider(getBatteryStatus)

    @Test
    fun unknownLevelReachesTheSnapshotAsNull() = runTest {
        coEvery { getBatteryStatus.read() } returns status(MetricValue.Unknown)

        assertNull(provider.observeStatus().first().batteryPercent)
    }

    @Test
    fun knownLevelReachesTheSnapshotUnchanged() = runTest {
        coEvery { getBatteryStatus.read() } returns status(MetricValue.Known(KNOWN_LEVEL))

        assertEquals(KNOWN_LEVEL, provider.observeStatus().first().batteryPercent)
    }

    private fun status(percent: MetricValue<Int>) = BatteryStatus(
        percent = percent,
        isCharging = false,
        remainingMillis = MetricValue.Unknown,
        isEstimateApproximate = false,
    )

    private companion object {
        const val KNOWN_LEVEL = 42
    }
}
