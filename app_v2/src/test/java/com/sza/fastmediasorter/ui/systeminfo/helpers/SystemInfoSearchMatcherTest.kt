package com.sza.fastmediasorter.ui.systeminfo.helpers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemInfoSearchMatcherTest {

    @Test
    fun `query without a hyphen finds hyphenated text`() {
        assertTrue(SystemInfoSearchMatcher.matches("wifi", "Wi-Fi standard"))
    }

    @Test
    fun `hyphenated query finds text with and without a hyphen`() {
        assertTrue(SystemInfoSearchMatcher.matches("Wi-Fi", "Wi-Fi standard"))
        assertTrue(SystemInfoSearchMatcher.matches("wi-fi", "WiFi"))
    }

    @Test
    fun `non-breaking hyphen is ignored too`() {
        assertTrue(SystemInfoSearchMatcher.matches("wifi", "Wi‑Fi"))
    }

    @Test
    fun `any of the texts may match`() {
        assertTrue(SystemInfoSearchMatcher.matches("liion", "Technology", "Li-ion"))
    }

    @Test
    fun `spaces stay significant`() {
        assertFalse(SystemInfoSearchMatcher.matches("wifi", "Wi Fi"))
    }

    @Test
    fun `hyphen-only query matches only text holding a hyphen`() {
        assertTrue(SystemInfoSearchMatcher.matches("-", "Li-ion"))
        assertFalse(SystemInfoSearchMatcher.matches("-", "Voltage"))
    }
}
