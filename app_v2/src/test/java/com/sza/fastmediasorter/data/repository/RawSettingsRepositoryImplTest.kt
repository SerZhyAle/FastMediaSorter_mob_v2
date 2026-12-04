package com.sza.fastmediasorter.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.sza.fastmediasorter.data.repository.settings.DeviceExchangeAccountStore
import com.sza.fastmediasorter.domain.model.BackupExchangeAccount
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.SettingsRestoreException
import com.sza.fastmediasorter.domain.model.SettingsRestoreFailure
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** S4238: exchange account entries leave the raw loop and come back without a token or the old device id. */
class RawSettingsRepositoryImplTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val context = mockk<Context>(relaxed = true) {
        every { noBackupFilesDir } answers { folder.root }
    }
    private val dataStore = InMemoryPreferencesStore()
    private val accounts = DeviceExchangeAccountStore(dataStore)
    private val repository = RawSettingsRepositoryImpl(context, dataStore, accounts)

    @Test
    fun `raw export carries neither the account entries nor a token or a PIN`() = runTest {
        accounts.put(entry(LOGIN_ONE, DEVICE_1))
        dataStore.edit {
            it[stringPreferencesKey("device_exchange_token_0123456789abcdef")] = "cipher"
            it[stringPreferencesKey("exchange_resource_pin_0123456789abcdef_fedcba9876543210")] = "cipher"
            it[stringPreferencesKey("exchange_grant_password_guest.one")] = "cipher"
            it[stringPreferencesKey("exchange_grants_v1")] = "[]"
            it[stringPreferencesKey("default_password")] = "secret"
            it[stringPreferencesKey("color_theme")] = "dark"
        }

        val exported = repository.exportAll().map { it.key }

        assertEquals(listOf("color_theme"), exported)
    }

    @Test
    fun `an entry exports as an address a login and a pin without the device id`() = runTest {
        val pinned = entry(LOGIN_ONE, DEVICE_1).copy(pinnedCertificate = PIN, pinnedKey = KEY)
        accounts.put(pinned.copy(autoAttach = true, outgoing = true))

        val exported = repository.exportExchangeAccounts().single()

        assertEquals(
            BackupExchangeAccount(HOST, PORT, LOGIN_ONE, PIN, autoAttach = true, outgoing = true, pinnedKey = KEY),
            exported
        )
    }

    @Test
    fun `a restored entry takes a fresh device id and waits for sign-in`() = runTest {
        val restored = repository.importExchangeAccounts(
            listOf(
                BackupExchangeAccount(HOST, PORT, LOGIN_ONE, PIN, autoAttach = true, outgoing = true, pinnedKey = KEY)
            )
        )

        val held = accounts.snapshot().single()
        assertEquals(1, restored)
        assertEquals(LOGIN_ONE, held.login)
        assertEquals(PIN, held.pinnedCertificate)
        assertEquals(KEY, held.pinnedKey)
        assertTrue(held.deviceId.isNotBlank())
        assertTrue(held.autoAttach)
        assertTrue(held.outgoing)
    }

    @Test
    fun `a restored entry never carries the device id of the phone it came from`() = runTest {
        accounts.put(entry(LOGIN_ONE, DEVICE_1))
        val exported = repository.exportExchangeAccounts()
        accounts.remove(accounts.snapshot().single().identity)

        repository.importExchangeAccounts(exported)

        assertNotEquals(DEVICE_1, accounts.snapshot().single().deviceId)
    }

    @Test
    fun `an identity the device already holds is left alone`() = runTest {
        accounts.put(entry(LOGIN_ONE, DEVICE_1))

        val restored = repository.importExchangeAccounts(
            listOf(BackupExchangeAccount(HOST, PORT, LOGIN_ONE.uppercase(), PIN))
        )

        val held = accounts.snapshot().single()
        assertEquals(0, restored)
        assertEquals(DEVICE_1, held.deviceId)
    }

    @Test
    fun `a restored entry never takes the outgoing role from the entry already chosen`() = runTest {
        accounts.put(entry(LOGIN_ONE, DEVICE_1).copy(outgoing = true))

        repository.importExchangeAccounts(
            listOf(BackupExchangeAccount(HOST, PORT, LOGIN_TWO, null, outgoing = true))
        )

        val byLogin = accounts.snapshot().associateBy { it.login }
        assertTrue(byLogin.getValue(LOGIN_ONE).outgoing)
        assertFalse(byLogin.getValue(LOGIN_TWO).outgoing)
    }

    @Test
    fun `an unusable record is skipped and the next one still restores`() = runTest {
        val restored = repository.importExchangeAccounts(
            listOf(
                BackupExchangeAccount("", PORT, LOGIN_ONE),
                BackupExchangeAccount(HOST, 0, LOGIN_ONE),
                BackupExchangeAccount(HOST, PORT, "no"),
                BackupExchangeAccount(HOST, PORT, LOGIN_TWO)
            )
        )

        assertEquals(1, restored)
        assertEquals(listOf(LOGIN_TWO), accounts.snapshot().map { it.login })
    }

    @Test
    fun `S5118 a rollback returns the settings and leaves tokens written since`() = runTest {
        dataStore.edit { it[THEME] = "dark" }
        val snapshot = repository.saveSnapshot()
        dataStore.edit {
            it[THEME] = "light"
            it[ADDED] = "x"
            it[TOKEN] = "newer"
        }
        accounts.put(entry(LOGIN_ONE, DEVICE_1))

        repository.restoreSnapshot(snapshot)

        val held = dataStore.data.first()
        assertEquals("dark", held[THEME])
        assertNull(held[ADDED])
        assertEquals("newer", held[TOKEN])
        assertTrue(accounts.snapshot().isEmpty())
    }

    @Test
    fun `S5118 the kept snapshot swaps with the current settings`() = runTest {
        assertFalse(repository.swapWithSavedSnapshot())
        dataStore.edit { it[THEME] = "dark" }
        repository.saveSnapshot()
        dataStore.edit { it[THEME] = "light" }

        assertTrue(repository.swapWithSavedSnapshot())
        assertEquals("dark", dataStore.data.first()[THEME])
        assertTrue(repository.swapWithSavedSnapshot())
        assertEquals("light", dataStore.data.first()[THEME])
    }

    @Test
    fun `S5118 a snapshot that cannot be written is reported`() = runTest {
        every { context.noBackupFilesDir } returns File(folder.root, "missing/folder")

        val error = runCatching { repository.saveSnapshot() }.exceptionOrNull()

        assertEquals(SettingsRestoreFailure.SNAPSHOT_FAILED, (error as SettingsRestoreException).reason)
    }

    private fun entry(login: String, deviceId: String) = DeviceExchangeAccountEntry(
        host = HOST,
        port = PORT,
        login = login,
        deviceId = deviceId,
        pinnedCertificate = null,
    )

    private class InMemoryPreferencesStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(state.value).also { state.value = it }
    }

    private companion object {
        val THEME = stringPreferencesKey("theme_name")
        val ADDED = stringPreferencesKey("added_later")
        val TOKEN = stringPreferencesKey("device_exchange_token_0123456789abcdef")
        const val HOST = "exchange.example.org"
        const val PORT = 8443
        const val LOGIN_ONE = "alice"
        const val LOGIN_TWO = "bob.family"
        const val DEVICE_1 = "AAAAAAAAAAAAAAAAAAAAAA"
        const val PIN = "SHA256:47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU"
        const val KEY = "SHA256:publicKeyFingerprint"
    }
}
