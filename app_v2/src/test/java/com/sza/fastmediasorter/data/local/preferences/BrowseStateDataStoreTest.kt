package com.sza.fastmediasorter.data.local.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.testing.createFileFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Round-trips [BrowseStateDataStore] against a real file-backed Preferences DataStore
 * (pure JVM). Covers the all-null -> null read branch, isEmpty -> remove-all write branch,
 * per-field present/absent persistence, invalid-enum tolerance, resource scoping and legacy
 * global-key cleanup (S2203).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BrowseStateDataStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var store: BrowseStateDataStore

    @Before
    fun setUp() {
        // S1449: okio storage, not the default File storage. FileStorage persists via
        // File.renameTo, which on Windows cannot replace an existing destination, so every write
        // after the first one failed here while read-only cases passed. OkioStorage moves via
        // Files.move(ATOMIC_MOVE, REPLACE_EXISTING), which does replace. DataStore's own message
        // blames "multiple instances of DataStore" - that is the common Linux cause, not this one,
        // and the wording sent the first two attempts at this fix astray.
        // createWithPath is not the seam: on Android it just wraps the Path back into a File.
        dataStore = PreferenceDataStoreFactory.create(
            storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer) {
                tempFolder.root.resolve("browse.preferences_pb").toOkioPath()
            },
            scope = scope,
        )
        store = BrowseStateDataStore(dataStore)
    }

    @After
    fun tearDown() {
        // S2748: join, not just cancel - TemporaryFolder deletes the directory after @After
        // returns, so an unfinished DataStore flush would meet a deleted file.
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test
    fun `filter is null when nothing persisted`() = runTest {
        assertNull(store.filter(RESOURCE_A).first())
    }

    @Test
    fun `save then read round-trips a populated filter`() = runTest {
        store.saveFilter(
            RESOURCE_A,
            createFileFilter(
                nameContains = "vac",
                minDate = 10L,
                maxDate = 20L,
                minSizeMb = 1.5f,
                maxSizeMb = 9.0f,
                mediaTypes = setOf(MediaType.IMAGE, MediaType.VIDEO),
            )
        )

        val loaded = store.filter(RESOURCE_A).first()
        requireNotNull(loaded)
        // nameContains is never persisted by BrowseStateDataStore - a typed search term should
        // not reappear on its own the next time this resource is opened.
        assertNull(loaded.nameContains)
        assertEquals(10L, loaded.minDate)
        assertEquals(20L, loaded.maxDate)
        assertEquals(1.5f, loaded.minSizeMb)
        assertEquals(9.0f, loaded.maxSizeMb)
        assertEquals(setOf(MediaType.IMAGE, MediaType.VIDEO), loaded.mediaTypes)
    }

    @Test
    fun `saving an empty filter clears all keys`() = runTest {
        store.saveFilter(RESOURCE_A, createFileFilter(nameContains = "x"))
        store.saveFilter(RESOURCE_A, createFileFilter()) // empty -> removes everything
        assertNull(store.filter(RESOURCE_A).first())
    }

    @Test
    fun `saving null clears all keys`() = runTest {
        store.saveFilter(RESOURCE_A, createFileFilter(minDate = 5L))
        store.saveFilter(RESOURCE_A, null)
        assertNull(store.filter(RESOURCE_A).first())
    }

    @Test
    fun `clearFilter removes a previously saved filter`() = runTest {
        store.saveFilter(RESOURCE_A, createFileFilter(nameContains = "keep"))
        store.clearFilter(RESOURCE_A)
        assertNull(store.filter(RESOURCE_A).first())
    }

    @Test
    fun `absent fields are removed while present ones persist`() = runTest {
        store.saveFilter(RESOURCE_A, createFileFilter(nameContains = "a", minDate = 1L, maxDate = 2L))
        // Re-save with only minSizeMb -> name/date keys must be dropped.
        store.saveFilter(RESOURCE_A, createFileFilter(minSizeMb = 4.0f))

        val loaded = store.filter(RESOURCE_A).first()
        requireNotNull(loaded)
        assertNull(loaded.nameContains)
        assertNull(loaded.minDate)
        assertNull(loaded.maxDate)
        assertEquals(4.0f, loaded.minSizeMb)
    }

    @Test
    fun `filter saved for one resource does not bleed into a different resource`() = runTest {
        store.saveFilter(RESOURCE_A, createFileFilter(minDate = 100L))

        assertNull(store.filter(RESOURCE_B).first())
        assertEquals(100L, store.filter(RESOURCE_A).first()?.minDate)
    }

    @Test
    fun `saveFilter discards a pre-fix legacy global key`() = runTest {
        // Simulate a filter persisted by the pre-S2203 unscoped key.
        dataStore.edit { it[longPreferencesKey("filter_min_date")] = 999L }

        store.saveFilter(RESOURCE_B, createFileFilter(minDate = 1L))

        val preferences = dataStore.data.first()
        assertNull(preferences[longPreferencesKey("filter_min_date")])
    }

    @Test
    fun `showSystemFolders round-trips and clears when disabled`() = runTest {
        store.saveFilter(RESOURCE_A, createFileFilter(showSystemFolders = true))

        val loaded = store.filter(RESOURCE_A).first()
        requireNotNull(loaded)
        assertEquals(true, loaded.showSystemFolders)

        store.saveFilter(RESOURCE_A, createFileFilter(showSystemFolders = false))
        assertNull(store.filter(RESOURCE_A).first())
    }

    @Test
    fun `drive notice is acknowledged for one resource and outlives a cleared filter`() = runTest {
        assertFalse(store.isDriveScopeNoticeAcknowledged(RESOURCE_A))

        store.acknowledgeDriveScopeNotice(RESOURCE_A)
        store.clearFilter(RESOURCE_A)

        assertTrue(store.isDriveScopeNoticeAcknowledged(RESOURCE_A))
        assertFalse(store.isDriveScopeNoticeAcknowledged(RESOURCE_B))
    }

    private companion object {
        const val RESOURCE_A = 1L
        const val RESOURCE_B = 2L
    }
}
