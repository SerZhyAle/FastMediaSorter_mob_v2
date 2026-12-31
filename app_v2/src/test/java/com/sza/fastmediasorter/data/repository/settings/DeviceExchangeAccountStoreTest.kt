package com.sza.fastmediasorter.data.repository.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceExchangeAccountStoreTest {

    private val dataStore = InMemoryPreferencesStore()
    private val store = DeviceExchangeAccountStore(dataStore)

    @Test
    fun `two logins on one server and a third elsewhere are three entries`() = runTest {
        store.put(entry(HOST_A, LOGIN_ONE, DEVICE_1))
        store.put(entry(HOST_A, LOGIN_TWO, DEVICE_2))
        store.put(entry(HOST_B, LOGIN_ONE, DEVICE_3))

        val held = store.snapshot()

        assertEquals(listOf(DEVICE_1, DEVICE_2, DEVICE_3), held.map { it.deviceId })
        assertEquals(3, held.map { it.identity }.toSet().size)
    }

    @Test
    fun `the same identity in another case replaces the entry in place`() = runTest {
        store.put(entry(HOST_A, LOGIN_ONE, DEVICE_1))
        store.put(entry(HOST_B, LOGIN_ONE, DEVICE_3))

        store.put(entry(HOST_A.uppercase(), LOGIN_ONE.uppercase(), DEVICE_1, autoAttach = true))

        val held = store.snapshot()
        assertEquals(listOf(DEVICE_1, DEVICE_3), held.map { it.deviceId })
        assertEquals(true, held.first().autoAttach)
    }

    @Test
    fun `every field survives the round trip`() = runTest {
        val full = entry(HOST_A, LOGIN_ONE, DEVICE_1, autoAttach = true).copy(
            pinnedCertificate = PIN,
            publicEndpoint = "exchange.example.org:8443",
            outgoing = true,
            pinCapable = true,
            features = listOf("directory", "clipboard"),
            accountKind = "member",
            pinnedKey = KEY,
            serverVersion = "26.12.14.1429",
        )
        store.put(full)

        assertEquals(full, DeviceExchangeAccountStore(dataStore).entry(full.identity))
    }

    @Test
    fun `recording a pin replaces the leaf and key of a pinned entry only`() = runTest {
        val pinned = entry(HOST_A, LOGIN_ONE, DEVICE_1).copy(pinnedCertificate = PIN, outgoing = true)
        val trusted = entry(HOST_B, LOGIN_ONE, DEVICE_3)
        store.put(pinned)
        store.put(trusted)

        store.recordPin(pinned.identity, RENEWED_PIN, KEY)
        store.recordPin(trusted.identity, RENEWED_PIN, KEY)

        assertEquals(pinned.copy(pinnedCertificate = RENEWED_PIN, pinnedKey = KEY), store.entry(pinned.identity))
        assertEquals(trusted, store.entry(trusted.identity))
    }

    @Test
    fun `a key stored without a leaf is not read back`() = runTest {
        dataStore.edit {
            it[stringPreferencesKey(ENTRIES_KEY)] =
                """[{"host":"$HOST_A","port":8443,"login":"$LOGIN_ONE","deviceId":"$DEVICE_1","pinnedKey":"$KEY"}]"""
        }

        assertNull(store.snapshot().single().pinnedKey)
    }

    @Test
    fun `an entry an older build wrote reads with no features and no kind`() = runTest {
        dataStore.edit {
            it[stringPreferencesKey(ENTRIES_KEY)] =
                """[{"host":"$HOST_A","port":8443,"login":"$LOGIN_ONE","deviceId":"$DEVICE_1"}]"""
        }

        val held = store.snapshot().single()

        assertNull(held.features)
        assertNull(held.accountKind)
        assertEquals(true, held.takesPartInClipboard)
    }

    @Test
    fun `an unknown member and a malformed features value do not drop the entry`() = runTest {
        dataStore.edit {
            it[stringPreferencesKey(ENTRIES_KEY)] =
                """[{"host":"$HOST_A","port":8443,"login":"$LOGIN_ONE","deviceId":"$DEVICE_1",""" +
                """"features":"clipboard","futureMember":{"x":1},"accountKind":"guest"}]"""
        }

        val held = store.snapshot().single()

        assertNull(held.features)
        assertEquals("guest", held.accountKind)
        assertEquals(false, held.takesPartInClipboard)
    }

    @Test
    fun `an entry stored before the capability existed reads as not capable`() = runTest {
        store.put(entry(HOST_A, LOGIN_ONE, DEVICE_1))

        val held = store.entry(entry(HOST_A, LOGIN_ONE, DEVICE_1).identity)

        assertEquals(false, held?.pinCapable)
    }

    @Test
    fun `replace keeps the position and drops a holder of the new identity`() = runTest {
        val first = entry(HOST_A, LOGIN_ONE, DEVICE_1)
        store.put(first)
        store.put(entry(HOST_B, LOGIN_ONE, DEVICE_3))
        store.put(entry(HOST_C, LOGIN_ONE, DEVICE_2))

        store.replace(first.identity, first.copy(host = HOST_C))

        assertEquals(listOf(DEVICE_1, DEVICE_3), store.snapshot().map { it.deviceId })
        assertEquals(HOST_C, store.snapshot().first().host)
    }

    @Test
    fun `remove forgets only that identity`() = runTest {
        val gone = entry(HOST_A, LOGIN_ONE, DEVICE_1)
        store.put(gone)
        store.put(entry(HOST_A, LOGIN_TWO, DEVICE_2))

        store.remove(gone.identity)

        assertNull(store.entry(gone.identity))
        assertEquals(listOf(DEVICE_2), store.snapshot().map { it.deviceId })
    }

    @Test
    fun `an unreadable element is dropped and the rest stays`() = runTest {
        dataStore.edit {
            it[stringPreferencesKey(ENTRIES_KEY)] =
                """[{"host":"a"},{"host":"$HOST_A","port":8443,"login":"$LOGIN_ONE","deviceId":"$DEVICE_1"}]"""
        }

        assertEquals(listOf(DEVICE_1), store.snapshot().map { it.deviceId })
    }

    @Test
    fun `the outgoing flag sits on one entry however often it moves`() = runTest {
        store.put(entry(HOST_A, LOGIN_ONE, DEVICE_1))
        store.put(entry(HOST_A, LOGIN_TWO, DEVICE_2))
        store.put(entry(HOST_B, LOGIN_ONE, DEVICE_3))

        store.setOutgoing(store.snapshot()[0].identity)
        store.setOutgoing(store.snapshot()[2].identity)

        assertEquals(listOf(false, false, true), store.snapshot().map { it.outgoing })
        assertEquals(DEVICE_3, store.outgoing()?.deviceId)
    }

    @Test
    fun `writing an outgoing entry takes the flag from the others`() = runTest {
        store.put(entry(HOST_A, LOGIN_ONE, DEVICE_1))
        store.setOutgoing(store.snapshot().single().identity)

        store.put(entry(HOST_B, LOGIN_ONE, DEVICE_3).copy(outgoing = true))

        assertEquals(listOf(false, true), store.snapshot().map { it.outgoing })
    }

    @Test
    fun `the flag cannot be cleared while an entry may produce`() = runTest {
        store.put(entry(HOST_A, LOGIN_ONE, DEVICE_1))

        store.setOutgoing(null)

        assertEquals(DEVICE_1, store.outgoing()?.deviceId)
        assertEquals(listOf(DEVICE_1), store.snapshot().map { it.deviceId })
    }

    @Test
    fun `the first entry recorded becomes outgoing and the second does not take it`() = runTest {
        store.put(entry(HOST_A, LOGIN_ONE, DEVICE_1))
        store.put(entry(HOST_B, LOGIN_ONE, DEVICE_3))

        assertEquals(listOf(true, false), store.snapshot().map { it.outgoing })
    }

    @Test
    fun `removing the outgoing entry passes the flag to the next one`() = runTest {
        store.put(entry(HOST_A, LOGIN_ONE, DEVICE_1))
        store.put(entry(HOST_B, LOGIN_ONE, DEVICE_3))

        store.remove(store.snapshot().first().identity)

        assertEquals(DEVICE_3, store.outgoing()?.deviceId)
    }

    @Test
    fun `an outgoing entry that turns out a guest passes the flag on`() = runTest {
        store.put(entry(HOST_A, LOGIN_ONE, DEVICE_1))
        store.put(entry(HOST_B, LOGIN_ONE, DEVICE_3))

        store.update(store.snapshot().first().identity) { it.copy(accountKind = "guest") }

        assertEquals(DEVICE_3, store.outgoing()?.deviceId)
    }

    @Test
    fun `a guest-only list keeps its flags`() = runTest {
        store.put(entry(HOST_A, LOGIN_ONE, DEVICE_1).copy(accountKind = "guest"))

        assertNull(store.outgoing())
    }

    @Test
    fun `a list an older build wrote without the flag reads with one`() = runTest {
        dataStore.edit {
            it[stringPreferencesKey(ENTRIES_KEY)] =
                """[{"host":"$HOST_A","port":8443,"login":"$LOGIN_ONE",""" +
                """"deviceId":"$DEVICE_1","accountKind":"member"}]"""
        }

        assertEquals(DEVICE_1, store.outgoing()?.deviceId)
    }

    @Test
    fun `a stored list with two outgoing entries reads the first only`() = runTest {
        dataStore.edit {
            it[stringPreferencesKey(ENTRIES_KEY)] =
                """[{"host":"$HOST_A","port":8443,"login":"$LOGIN_ONE","deviceId":"$DEVICE_1","outgoing":true},""" +
                """{"host":"$HOST_B","port":8443,"login":"$LOGIN_ONE","deviceId":"$DEVICE_3","outgoing":true}]"""
        }

        assertEquals(listOf(true, false), store.snapshot().map { it.outgoing })
    }

    @Test
    fun `an unparsable value reads as no entries`() = runTest {
        dataStore.edit { it[stringPreferencesKey(ENTRIES_KEY)] = "[{" }

        assertEquals(emptyList<DeviceExchangeAccountEntry>(), store.snapshot())
    }

    @Test
    fun `lastAnsweredAtMs round-trips, defaults to null, and throttles updates`() = runTest {
        store.put(entry(HOST_A, LOGIN_ONE, DEVICE_1))
        assertNull(store.entry(entry(HOST_A, LOGIN_ONE, DEVICE_1).identity)?.lastAnsweredAtMs)

        val identity = entry(HOST_A, LOGIN_ONE, DEVICE_1).identity
        val firstTime = 1_760_000_000_000L
        store.recordAnswered(identity, firstTime)
        assertEquals(firstTime, store.entry(identity)?.lastAnsweredAtMs)

        // Inside the throttle window: timestamp stays unchanged.
        store.recordAnswered(identity, firstTime + HALF_HOUR_MS)
        assertEquals(firstTime, store.entry(identity)?.lastAnsweredAtMs)

        // After the throttle window: timestamp updates and survives re-read.
        val laterTime = firstTime + ONE_HOUR_MS
        store.recordAnswered(identity, laterTime)
        assertEquals(laterTime, DeviceExchangeAccountStore(dataStore).entry(identity)?.lastAnsweredAtMs)
    }

    @Test
    fun `revoked round-trips and defaults to false when absent`() = runTest {
        dataStore.edit {
            it[stringPreferencesKey(ENTRIES_KEY)] =
                """[{"host":"$HOST_A","port":8443,"login":"$LOGIN_ONE","deviceId":"$DEVICE_1"}]"""
        }
        assertFalse(store.snapshot().single().revoked)

        val identity = store.snapshot().single().identity
        store.markRevoked(identity)
        val reloaded = DeviceExchangeAccountStore(dataStore).entry(identity)
        assertTrue(reloaded?.revoked == true)
        assertFalse(reloaded?.isLive == true)
        assertNull(store.outgoing())
    }

    @Test
    fun `markRevoked clears outgoing and syncNotes and promotes next live producing entry`() = runTest {
        val first = entry(HOST_A, LOGIN_ONE, DEVICE_1)
        val second = entry(HOST_A, LOGIN_TWO, DEVICE_2)
        store.put(first)
        store.put(second)
        store.setSyncNotes(first.identity, true)

        store.markRevoked(first.identity)

        val held = store.snapshot()
        assertTrue(held[0].revoked)
        assertFalse(held[0].outgoing)
        assertFalse(held[0].syncNotes)
        assertFalse(held[1].revoked)
        assertTrue(held[1].outgoing)
        assertEquals(DEVICE_2, store.outgoing()?.deviceId)
    }

    @Test
    fun `all-revoked list leaves no entry outgoing`() = runTest {
        val first = entry(HOST_A, LOGIN_ONE, DEVICE_1)
        store.put(first)

        store.markRevoked(first.identity)

        assertNull(store.outgoing())
        assertFalse(store.snapshot().single().outgoing)
    }

    private fun entry(host: String, login: String, deviceId: String, autoAttach: Boolean = false) =
        DeviceExchangeAccountEntry(
            host = host,
            port = PORT,
            login = login,
            deviceId = deviceId,
            pinnedCertificate = null,
            autoAttach = autoAttach,
        )

    private class InMemoryPreferencesStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(state.value).also { state.value = it }
    }

    private companion object {
        const val ENTRIES_KEY = "device_exchange_account_entries"
        const val HOST_A = "exchange.example.org"
        const val HOST_B = "other.example.net"
        const val HOST_C = "third.example.com"
        const val LOGIN_ONE = "alice"
        const val LOGIN_TWO = "bob.family"
        const val PORT = 8443
        const val DEVICE_1 = "AAAAAAAAAAAAAAAAAAAAAA"
        const val DEVICE_2 = "BBBBBBBBBBBBBBBBBBBBBB"
        const val DEVICE_3 = "CCCCCCCCCCCCCCCCCCCCCC"
        const val PIN = "SHA256:47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU"
        const val RENEWED_PIN = "SHA256:renewedLeafFingerprint"
        const val KEY = "SHA256:publicKeyFingerprint"
        const val HALF_HOUR_MS = 30L * 60L * 1_000L
        const val ONE_HOUR_MS = 60L * 60L * 1_000L
    }
}
