package com.sza.fastmediasorter.ui.exchange.helpers

import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteDeviceWords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class MyDevicesDeviceListFormattingTest {

    @Test
    fun `devicesDialogTitleArg uses login instead of host and port`() {
        val entry = sampleEntry(host = "192.168.1.10", port = 8443, login = "alice")

        val arg = MyDevicesDialogManager.devicesDialogTitleArg(entry)

        assertEquals("alice", arg)
        assertFalse(arg.contains("192.168.1.10"))
        assertFalse(arg.contains("8443"))
    }

    @Test
    fun `devicesDialogTitleArg falls back to host without port when login is blank`() {
        val entry = sampleEntry(host = "exchange.example", port = 8443, login = "   ")

        val arg = MyDevicesDialogManager.devicesDialogTitleArg(entry)

        assertEquals("exchange.example", arg)
        assertFalse(arg.contains(":8443"))
    }

    @Test
    fun `programNameRes maps all known wire product ids and falls back on unknown`() {
        val expected = mapOf(
            "fms-android" to R.string.external_control_program_fms_android,
            "fms-wear" to R.string.external_control_program_fms_wear,
            "fms-windows" to R.string.external_control_program_fms_windows,
            "fms-web" to R.string.external_control_program_fms_web,
            "streamsplayer-android" to R.string.external_control_program_streamsplayer_android,
            "streamsplayer-wear" to R.string.external_control_program_streamsplayer_android,
            "streamsplayer-windows" to R.string.external_control_program_streamsplayer_windows,
            "cyrflip-windows" to R.string.external_control_program_cyrflip_windows,
            "unknown-client" to R.string.external_control_program_other,
            "" to R.string.external_control_program_other,
        )

        expected.forEach { (product, resId) ->
            assertEquals(product, resId, RemoteDeviceWords.programNameRes(product))
        }
    }

    private fun sampleEntry(host: String, port: Int, login: String) = DeviceExchangeAccountEntry(
        host = host,
        port = port,
        login = login,
        deviceId = "dev-1",
        pinnedCertificate = null,
    )
}
