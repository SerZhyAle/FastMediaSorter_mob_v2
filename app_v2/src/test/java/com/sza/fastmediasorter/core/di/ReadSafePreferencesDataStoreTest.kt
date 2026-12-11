package com.sza.fastmediasorter.core.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class ReadSafePreferencesDataStoreTest {

    private val key = stringPreferencesKey("probe")

    @Test
    fun `an IOException from the read becomes one empty snapshot and the flow completes`() = runTest {
        val store = ReadSafePreferencesDataStore(FakeStore(flow { throw IOException("Inoperable file") }))

        val seen = store.data.toList()

        assertEquals(listOf(emptyPreferences()), seen)
    }

    @Test
    fun `an IOException after a good snapshot keeps the snapshot and appends the empty one`() = runTest {
        val good = preferencesOf(key to "value")
        val store = ReadSafePreferencesDataStore(
            FakeStore(
                flow {
                    emit(good)
                    throw IOException("The process cannot access the file")
                },
            ),
        )

        val seen = store.data.toList()

        assertEquals(listOf(good, emptyPreferences()), seen)
    }

    @Test
    fun `a failure that is not an IOException propagates`() = runTest {
        val store = ReadSafePreferencesDataStore(FakeStore(flow { throw IllegalStateException("bug") }))

        try {
            store.data.toList()
            fail("the failure was swallowed")
        } catch (expected: IllegalStateException) {
            assertEquals("bug", expected.message)
        }
    }

    @Test
    fun `a healthy read passes through untouched`() = runTest {
        val good = preferencesOf(key to "value")
        val store = ReadSafePreferencesDataStore(FakeStore(flowOf(good)))

        assertEquals(listOf(good), store.data.toList())
    }

    @Test
    fun `updateData reaches the delegate and returns its result`() = runTest {
        val written = preferencesOf(key to "written")
        val delegate = FakeStore(flowOf(emptyPreferences()), updated = written)
        val store = ReadSafePreferencesDataStore(delegate)

        val result = store.updateData { it }

        assertSame(written, result)
        assertTrue(delegate.updateCalled)
    }

    private class FakeStore(
        override val data: Flow<Preferences>,
        private val updated: Preferences = emptyPreferences(),
    ) : DataStore<Preferences> {

        var updateCalled = false
            private set

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            updateCalled = true
            return updated
        }
    }
}
