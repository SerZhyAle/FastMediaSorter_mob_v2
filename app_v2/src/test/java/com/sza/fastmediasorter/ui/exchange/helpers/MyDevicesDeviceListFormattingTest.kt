package com.sza.fastmediasorter.ui.exchange.helpers

import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteDeviceWords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test
    fun `offlineSeenMs uses lastSeenMs and never falls back to updatedAtMs`() {
        val seenAt = LAST_SEEN_SAMPLE_MS
        val updatedOnly = offlineDevice(lastSeenMs = null, updatedAtMs = UPDATED_AT_SAMPLE_MS)
        val withLastSeen = offlineDevice(lastSeenMs = seenAt, updatedAtMs = UPDATED_AT_SAMPLE_MS)

        assertNull(RemoteDeviceWords.offlineSeenMs(updatedOnly))
        assertEquals(seenAt, RemoteDeviceWords.offlineSeenMs(withLastSeen))
    }

    @Test
    fun `offlinePresenceStringRes uses last_seen without command-v1 and offline_since with it`() {
        val controllerOnly = offlineDevice(
            lastSeenMs = LAST_SEEN_SAMPLE_MS,
            updatedAtMs = UPDATED_AT_SAMPLE_MS,
        )
        val targetCapable = controllerOnly.copy(
            capabilities = listOf(SftpRendezvousDevice.CAPABILITY_COMMAND_V1),
        )

        assertEquals(
            R.string.external_control_last_seen,
            RemoteDeviceWords.offlinePresenceStringRes(controllerOnly),
        )
        assertEquals(
            R.string.external_control_offline_since,
            RemoteDeviceWords.offlinePresenceStringRes(targetCapable),
        )
    }

    private fun offlineDevice(lastSeenMs: Long?, updatedAtMs: Long) = SftpRendezvousDevice(
        deviceId = "dev-offline",
        deviceName = "Offline PC",
        product = "fms-windows",
        productVersion = "1.0.0",
        platform = "windows",
        roles = emptyList(),
        presence = SftpRendezvousDevice.PRESENCE_OFFLINE,
        updatedAtMs = updatedAtMs,
        writtenAtMs = 0L,
        ttlSeconds = 0L,
        lastSeenMs = lastSeenMs,
    )

    private fun sampleEntry(host: String, port: Int, login: String) = DeviceExchangeAccountEntry(
        host = host,
        port = port,
        login = login,
        deviceId = "dev-1",
        pinnedCertificate = null,
    )

    private companion object {
        const val LAST_SEEN_SAMPLE_MS = 1_700_000_000_000L
        const val UPDATED_AT_SAMPLE_MS = 1_700_000_123_000L
    }
}
