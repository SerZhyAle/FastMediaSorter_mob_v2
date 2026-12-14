package com.sza.fastmediasorter.ui.settings.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SftpShareDisplayFormatterTest {

    @Test
    fun `password is masked by default and revealed only when requested`() {
        val secret = "s3cr3t-pass"
        val masked = SftpServerSettingsPanelManager.formatCredentials(
            username = "fms",
            password = secret,
            revealed = false,
            formatPassword = { user, pass -> "Login: $user, password: $pass" },
            formatKey = { user -> "Login: $user, key" },
        )
        val shown = SftpServerSettingsPanelManager.formatCredentials(
            username = "fms",
            password = secret,
            revealed = true,
            formatPassword = { user, pass -> "Login: $user, password: $pass" },
            formatKey = { user -> "Login: $user, key" },
        )

        assertFalse(masked.contains(secret))
        assertTrue(masked.contains(SftpServerSettingsPanelManager.MASKED_PASSWORD))
        assertTrue(shown.contains(secret))
    }

    @Test
    fun `key auth credentials ignore reveal flag and do not show password`() {
        val formatted = SftpServerSettingsPanelManager.formatCredentials(
            username = "fms",
            password = null,
            revealed = true,
            formatPassword = { user, pass -> "Login: $user, password: $pass" },
            formatKey = { user -> "Login: $user, key" },
        )

        assertEquals("Login: fms, key", formatted)
    }

    @Test
    fun `other apps endpoint formats host and public port separately`() {
        assertEquals(
            "exchange.example.org:40000",
            SftpExchangeSettingsPanelManager.formatOtherAppsEndpoint("exchange.example.org:22022", 40000),
        )
        assertNull(SftpExchangeSettingsPanelManager.formatOtherAppsEndpoint("exchange.example.org:22022", null))
    }
}
