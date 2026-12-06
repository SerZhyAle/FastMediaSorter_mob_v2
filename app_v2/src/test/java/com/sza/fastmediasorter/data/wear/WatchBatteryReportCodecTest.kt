package com.sza.fastmediasorter.data.wear

import com.sza.fastmediasorter.domain.model.WatchBatteryReport
import com.sza.fastmediasorter.domain.model.WearEventEnvelope
import com.sza.fastmediasorter.domain.model.WearEventEnvelopeCodec
import com.sza.fastmediasorter.service.WearDataLayerPaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WatchBatteryReportCodecTest {

    private val envelopeCodec = WearEventEnvelopeCodec()

    private fun packet(json: String, sentAt: Long = 100L): ByteArray = envelopeCodec.encode(
        WearEventEnvelope(
            eventType = WearDataLayerPaths.EVENT_WATCH_BATTERY,
            sentAt = sentAt,
            data = json.toByteArray(Charsets.UTF_8)
        )
    )

    @Test
    fun `full enriched payload decodes and round-trips`() {
        val report = WatchBatteryReport(
            percent = 74,
            isCharging = false,
            timestampMs = 123456L,
            remainingMillis = 14_400_000L,
            chargeTimeMillis = null,
            drainPercentPerHour = 18.5,
            currentMicroamps = -42_000
        )

        val decoded = WatchBatteryReportCodec.decodeEnvelope(packet(WatchBatteryReportCodec.encode(report)))

        assertEquals(report, decoded)
    }

    @Test
    fun `legacy three-key payload decodes with null optional fields`() {
        val decoded = WatchBatteryReportCodec.decode("""{"percent":88,"isCharging":true,"timestampMs":900}""")

        assertEquals(WatchBatteryReport(percent = 88, isCharging = true, timestampMs = 900L), decoded)
    }

    @Test
    fun `invalid percent or missing required fields return null`() {
        assertNull(WatchBatteryReportCodec.decode("""{"percent":-1,"isCharging":false,"timestampMs":1}"""))
        assertNull(WatchBatteryReportCodec.decode("""{"percent":101,"isCharging":false,"timestampMs":1}"""))
        assertNull(WatchBatteryReportCodec.decode("""{"isCharging":false,"timestampMs":1}"""))
        assertNull(WatchBatteryReportCodec.decode("{broken"))
    }
}
