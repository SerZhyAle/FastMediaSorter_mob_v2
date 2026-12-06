package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TextFontScalePrefsTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        TextFontScalePrefs.resetForTests()
    }

    @After
    fun tearDown() {
        TextFontScalePrefs.resetForTests()
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `first get loads prefs on IO dispatcher and caches subsequent reads`() =
        runTest(UnconfinedTestDispatcher()) {
            context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
                .edit()
                .putFloat(PATH_A, FONT_SIZE_A)
                .commit()
            val io = RecordingDispatcher()

            assertFalse(TextFontScalePrefs.isLoaded())
            assertEquals(FONT_SIZE_A, TextFontScalePrefs.get(context, PATH_A, io))
            assertTrue(TextFontScalePrefs.isLoaded())
            assertEquals(1, io.dispatchCount)

            // Subsequent reads hit the in-memory cache with zero extra IO dispatches.
            assertEquals(FONT_SIZE_A, TextFontScalePrefs.get(context, PATH_A, io))
            assertEquals(FONT_SIZE_A, TextFontScalePrefs.getCached(PATH_A))
            assertEquals(1, io.dispatchCount)
        }

    @Test
    fun `set updates in-memory cache and persists on IO dispatcher`() = runTest(UnconfinedTestDispatcher()) {
        val io = RecordingDispatcher()

        TextFontScalePrefs.set(context, PATH_A, FONT_SIZE_B, io)

        assertEquals(FONT_SIZE_B, TextFontScalePrefs.getCached(PATH_A))
        assertEquals(1, io.dispatchCount)
        assertEquals(
            FONT_SIZE_B,
            context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE).getFloat(PATH_A, 0f),
        )
    }

    @Test
    fun `move relocates stored font size on IO dispatcher`() = runTest(UnconfinedTestDispatcher()) {
        val io = RecordingDispatcher()
        TextFontScalePrefs.set(context, PATH_A, FONT_SIZE_A, io)

        TextFontScalePrefs.move(context, PATH_A, PATH_B, io)

        assertNull(TextFontScalePrefs.getCached(PATH_A))
        assertEquals(FONT_SIZE_A, TextFontScalePrefs.getCached(PATH_B))
        val raw = context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
        assertFalse(raw.contains(PATH_A))
        assertEquals(FONT_SIZE_A, raw.getFloat(PATH_B, 0f))
    }

    private class RecordingDispatcher : CoroutineDispatcher() {
        var dispatchCount = 0

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatchCount++
            block.run()
        }
    }

    private companion object {
        const val FILE_NAME = "text_font_scale"
        const val PATH_A = "/notes/draft.txt"
        const val PATH_B = "/notes/final.txt"
        const val FONT_SIZE_A = 18f
        const val FONT_SIZE_B = 22f
    }
}
