package com.sza.fastmediasorter.wear.data.exchange

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract DEVICE-EXCHANGE 1.44 section 68 item JA (rules DN-1 and DN-2) for Wear OS (`fms-wear`).
 */
class WearExchangeDeviceNamePolicyTest {

    @Test
    fun `formatDefault appends FMS suffix and uses Wear OS fallback`() {
        assertEquals("Galaxy Watch6 (FMS)", WearExchangeDeviceNamePolicy.formatDefault("  Galaxy\tWatch6  "))
        assertEquals("Wear OS (FMS)", WearExchangeDeviceNamePolicy.formatDefault(null))
        assertEquals("Wear OS (FMS)", WearExchangeDeviceNamePolicy.formatDefault("   \u0000 "))
    }

    @Test
    fun `resolveAndroidHost prefers DEVICE_NAME over Build MODEL and ignores unknown`() {
        assertEquals("My Watch", WearExchangeDeviceNamePolicy.resolveAndroidHost("My Watch", "SM-R940"))
        assertEquals("SM-R940", WearExchangeDeviceNamePolicy.resolveAndroidHost("", "SM-R940"))
        assertNull(WearExchangeDeviceNamePolicy.resolveAndroidHost(null, "unknown"))
    }

    @Test
    fun `formatDefault is idempotent and clips host first without splitting surrogate pairs`() {
        assertEquals("Galaxy Watch6 (FMS)", WearExchangeDeviceNamePolicy.formatDefault("Galaxy Watch6 (FMS)"))
        assertEquals("Galaxy Watch6 (FMS)", WearExchangeDeviceNamePolicy.formatDefault("Galaxy Watch6 (fms)"))

        val longName = WearExchangeDeviceNamePolicy.formatDefault("W".repeat(75))
        assertEquals(WearExchangeDeviceNamePolicy.MAX_LENGTH, longName.length)
        assertTrue(longName.endsWith(" (FMS)"))
        assertEquals("W".repeat(58) + " (FMS)", longName)

        val emoji = "\u231A"
        val surrogateEmoji = "\uD83D\uDD50"
        val host = "W".repeat(57) + surrogateEmoji + emoji
        val clipped = WearExchangeDeviceNamePolicy.formatDefault(host)
        assertTrue(clipped.length <= WearExchangeDeviceNamePolicy.MAX_LENGTH)
        assertTrue(clipped.endsWith(" (FMS)"))
        assertFalse(Character.isHighSurrogate(clipped[56]))
        assertEquals("W".repeat(57) + " (FMS)", clipped)
    }
}
