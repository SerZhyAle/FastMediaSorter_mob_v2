package com.sza.fastmediasorter.domain.model

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.sza.fastmediasorter.data.repository.settings.SftpRendezvousIdentityStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract DEVICE-EXCHANGE 1.44 section 68 item JA (rules DN-1, DN-2, DN-4, DN-5, DN-6).
 */
class ExchangeDeviceNamePolicyTest {

    @Test
    fun `formatDefault appends FMS suffix and collapses whitespace`() {
        assertEquals("Galaxy S21+ 5G (FMS)", ExchangeDeviceNamePolicy.formatDefault("  Galaxy\tS21+   5G \n "))
    }

    @Test
    fun `formatDefault falls back to Android when host is null, blank, or only control chars`() {
        assertEquals("Android (FMS)", ExchangeDeviceNamePolicy.formatDefault(null))
        assertEquals("Android (FMS)", ExchangeDeviceNamePolicy.formatDefault("   "))
        assertEquals("Android (FMS)", ExchangeDeviceNamePolicy.formatDefault("\u0000\u0007\u001F"))
    }

    @Test
    fun `resolveAndroidHost prefers DEVICE_NAME over Build MODEL and ignores unknown`() {
        assertEquals(
            "My Pixel",
            ExchangeDeviceNamePolicy.resolveAndroidHost("  My  Pixel ", "SM-S918B"),
        )
        assertEquals(
            "SM-S918B",
            ExchangeDeviceNamePolicy.resolveAndroidHost("   ", "SM-S918B"),
        )
        assertNull(ExchangeDeviceNamePolicy.resolveAndroidHost(null, "unknown"))
    }

    @Test
    fun `formatDefault is idempotent case-insensitively and never appends suffix twice`() {
        assertEquals("Galaxy S21+ 5G (FMS)", ExchangeDeviceNamePolicy.formatDefault("Galaxy S21+ 5G (FMS)"))
        assertEquals("Galaxy S21+ 5G (FMS)", ExchangeDeviceNamePolicy.formatDefault("Galaxy S21+ 5G (fms)"))
        assertEquals("Android (FMS)", ExchangeDeviceNamePolicy.formatDefault("(FMS)"))
    }

    @Test
    fun `formatDefault clips host first to 64 chars keeping full FMS suffix`() {
        val longHost = "A".repeat(80)
        val formatted = ExchangeDeviceNamePolicy.formatDefault(longHost)

        assertEquals(ExchangeDeviceNamePolicy.MAX_LENGTH, formatted.length)
        assertTrue(formatted.endsWith(" (FMS)"))
        assertEquals("A".repeat(58) + " (FMS)", formatted)
    }

    @Test
    fun `formatDefault never splits UTF-16 surrogate pairs at the 58-char host boundary`() {
        val emoji = "\uD83D\uDCF1"
        val host = "A".repeat(57) + emoji + "B"
        val formatted = ExchangeDeviceNamePolicy.formatDefault(host)

        assertTrue(formatted.length <= ExchangeDeviceNamePolicy.MAX_LENGTH)
        assertTrue(formatted.endsWith(" (FMS)"))
        assertFalse(Character.isHighSurrogate(formatted[56]))
        assertEquals("A".repeat(57) + " (FMS)", formatted)
    }

    @Test
    fun `sanitizeUserInput keeps user text verbatim without adding suffix and strips control chars`() {
        assertEquals("Living Room TV", ExchangeDeviceNamePolicy.sanitizeUserInput("  Living Room TV\u0007  "))
        assertEquals("My Phone (Work)", ExchangeDeviceNamePolicy.sanitizeUserInput("My Phone (Work)"))
        assertNull(ExchangeDeviceNamePolicy.sanitizeUserInput("   \u0000  "))
    }

    @Test
    fun `sanitizeUserInput clips to 64 chars without splitting UTF-16 surrogate pair`() {
        val emoji = "\uD83D\uDE80"
        val raw = "X".repeat(63) + emoji + "Z"
        val sanitized = ExchangeDeviceNamePolicy.sanitizeUserInput(raw)

        assertEquals("X".repeat(63), sanitized)
    }

    @Test
    fun `Drive identity store assigns default FMS name for new record and keeps legacy name on upgrade`() = runTest {
        val freshStore = InMemoryPrefsStore()
        val fresh = SftpRendezvousIdentityStore(
            dataStore = freshStore,
            defaultNameProvider = { "Galaxy S21+ 5G (FMS)" },
            legacyFallbackProvider = { "SM-G996B" },
        )
        assertEquals("Galaxy S21+ 5G (FMS)", fresh.deviceName())

        val upgradedStore = InMemoryPrefsStore()
        upgradedStore.updateData { prefs ->
            prefs.toMutablePreferences().apply {
                this[stringPreferencesKey("sftp_rendezvous_device_id")] = "existing-drive-device-id"
            }
        }
        val upgraded = SftpRendezvousIdentityStore(
            dataStore = upgradedStore,
            defaultNameProvider = { "Galaxy S21+ 5G (FMS)" },
            legacyFallbackProvider = { "SM-G996B" },
        )
        assertEquals("SM-G996B", upgraded.deviceName())
    }

    private class InMemoryPrefsStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val next = transform(state.value)
            state.value = next
            return next
        }
    }
}
