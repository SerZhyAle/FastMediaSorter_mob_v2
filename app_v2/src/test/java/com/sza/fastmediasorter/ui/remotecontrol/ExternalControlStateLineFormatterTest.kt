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

    @Test
    fun `formats connected-to with hostname, ipv4, or ipv6 without port or brackets`() {
        val running = answered("""{"ready":true}""")

        val withHostname = ExternalControlStateLineFormatter.format(
            context,
            running,
            answered("""{"connected":true,"server":"exchange.example.net:9443"}"""),
            null,
        )
        assertEquals("Running, connected to exchange.example.net", withHostname)

        val withIpv4 = ExternalControlStateLineFormatter.format(
            context,
            running,
            answered("""{"connected":true,"server":"192.168.1.50:9443"}"""),
            null,
        )
        assertEquals("Running, connected to 192.168.1.50", withIpv4)

        val withIpv6Alone = ExternalControlStateLineFormatter.format(
            context,
            null,
            answered("""{"connected":true,"server":"[2001:db8::1]:9443"}"""),
            null,
        )
        assertEquals("Connected to 2001:db8::1", withIpv6Alone)
    }

    @Test
    fun `omits exchange server when connected is false, absent, or non-boolean`() {
        val falseConnected = ExternalControlStateLineFormatter.format(
            context,
            null,
            answered("""{"connected":false,"server":"exchange.example.net:9443"}"""),
            null,
        )
        assertNull(falseConnected)

        val absentConnected = ExternalControlStateLineFormatter.format(
            context,
            null,
            answered("""{"server":"exchange.example.net:9443"}"""),
            null,
        )
        assertNull(absentConnected)

        val nonBooleanConnected = ExternalControlStateLineFormatter.format(
            context,
            null,
            answered("""{"connected":"true","server":"exchange.example.net:9443"}"""),
            null,
        )
        assertNull(nonBooleanConnected)
    }

    private fun answered(json: String): RemoteSendOutcome.Answered = RemoteSendOutcome.Answered(
        status = "done",
        exit = 0,
        reason = null,
        data = JsonParser.parseString(json).asJsonObject,
        truncated = false,
    )
}
