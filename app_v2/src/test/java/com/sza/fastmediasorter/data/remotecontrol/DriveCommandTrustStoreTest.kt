package com.sza.fastmediasorter.data.remotecontrol

import androidx.datastore.core.DataStore
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The three trust transitions of a Drive device record's `e2eKey` (contract DEVICE-EXCHANGE 1.30
 * item HI): first use pins, a differing later key is `key-changed` until the person removes the
 * device, a record without a key is `e2e-missing`. Real file-backed Preferences DataStore, pure JVM
 * with okio storage so repeated writes replace the file on Windows too.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DriveCommandTrustStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var store: DriveCommandTrustStoreImpl

    @Before
    fun setUp() {
        dataStore = PreferenceDataStoreFactory.create(
            storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer) {
                tempFolder.root.resolve("drive_command_trust.preferences_pb").toOkioPath()
            },
            scope = scope,
        )
        store = DriveCommandTrustStoreImpl(dataStore)
    }

    @After
    fun tearDown() {
        // Join, not just cancel: TemporaryFolder deletes the directory once @After returns.
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test
    fun `first use pins the record key and answers trusted`() = runTest {
        val state = store.state(OWN_DEVICE, TARGET, FIRST_KEM)

        assertEquals(DriveCommandTrustState.TRUSTED, state)
        assertEquals(mapOf(TARGET to FIRST_KEM), store.trusted(OWN_DEVICE))
    }

    @Test
    fun `a later record with a different key is key changed for good`() = runTest {
        store.state(OWN_DEVICE, TARGET, FIRST_KEM)

        assertEquals(DriveCommandTrustState.KEY_CHANGED, store.state(OWN_DEVICE, TARGET, OTHER_KEM))
        // The mark survives the record returning to the first key: only removing the device clears it.
        assertEquals(DriveCommandTrustState.KEY_CHANGED, store.state(OWN_DEVICE, TARGET, FIRST_KEM))
        assertFalse(store.trusted(OWN_DEVICE).containsKey(TARGET))
        assertFalse(store.trusted(OWN_DEVICE).containsValue(OTHER_KEM))

        store.drop(OWN_DEVICE, TARGET)

        assertEquals(DriveCommandTrustState.TRUSTED, store.state(OWN_DEVICE, TARGET, OTHER_KEM))
        assertEquals(mapOf(TARGET to OTHER_KEM), store.trusted(OWN_DEVICE))
    }

    @Test
    fun `a record without a key is e2e missing and never a recipient`() = runTest {
        assertEquals(DriveCommandTrustState.E2E_MISSING, store.state(OWN_DEVICE, TARGET, kem = null))
        assertTrue(store.trusted(OWN_DEVICE).isEmpty())
    }

    private companion object {
        const val OWN_DEVICE = "phone-1"
        const val TARGET = "tablet-2"
        const val FIRST_KEM = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        const val OTHER_KEM = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"
    }
}
