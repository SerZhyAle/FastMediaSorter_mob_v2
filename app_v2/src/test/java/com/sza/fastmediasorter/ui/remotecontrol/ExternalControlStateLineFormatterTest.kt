package com.sza.fastmediasorter.ui.remotecontrol

import android.content.Context
import com.google.gson.JsonParser
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSendOutcome
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ExternalControlStateLineFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExternalControlStateLineFormatterTest {

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun `formats available status parts and extracts volume percent`() {
        val status = RemoteSendOutcome.Answered(
            status = "done",
            exit = 0,
            reason = null,
            data = JsonParser.parseString("""{"ready":true}""").asJsonObject,
            truncated = false,
        )
        val exchange = RemoteSendOutcome.Answered(
            status = "done",
            exit = 0,
            reason = null,
            data = JsonParser.parseString("""{"connected":true}""").asJsonObject,
            truncated = false,
        )
        val device = RemoteSendOutcome.Answered(
            status = "done",
            exit = 0,
            reason = null,
            data = JsonParser.parseString(
                """{"battery":80,"charging":true,"screenOn":true,"volumes":{"media":{"level":6,"max":15}}}""",
            ).asJsonObject,
            truncated = false,
        )

        val line = ExternalControlStateLineFormatter.format(context, status, exchange, device)
        assertTrue(line!!.contains("Running"))
        assertTrue(line.contains("Battery 80%"))
        assertTrue(line.contains("volume 40%"))
        assertTrue(line.contains("exchange connected"))
        assertEquals(40, ExternalControlStateLineFormatter.extractVolumePercent(device.data))
        assertNull(ExternalControlStateLineFormatter.format(context, null, null, null))
    }
}
