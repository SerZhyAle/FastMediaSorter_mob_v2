package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import android.widget.EditText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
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
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TextEditorAutoSaveManagerTest {
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("autosave_test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun `stop during queued or active writes leaves no draft`() {
        val context: Context = RuntimeEnvironment.getApplication()
        val editor = EditText(context)
        val source = "/sdcard/test.txt"
        val draft = File(tempDir, "draft_${source.hashCode().toUInt().toString(16)}.txt")
        val content = "x".repeat(1024 * 1024)

        runTest {
            val manager = TextEditorAutoSaveManager(tempDir, this)
            repeat(10) {
                manager.startAutoSave(editor, source)
                repeat(4) { manager.forceSave(content) }
                manager.stopAutoSaveAndDeleteDraft()
            }
        }

        assertFalse(draft.exists())
    }

    @Test
    fun `deleteDraft removes only the requested source`() = runTest {
        val manager = TextEditorAutoSaveManager(tempDir, this)
        val first = "/sdcard/first.txt"
        val second = "/sdcard/second.txt"
        val firstDraft = File(tempDir, "draft_${first.hashCode().toUInt().toString(16)}.txt")
        val secondDraft = File(tempDir, "draft_${second.hashCode().toUInt().toString(16)}.txt")
        firstDraft.writeText("first")
        secondDraft.writeText("second")

        manager.deleteDraft(first)

        assertFalse(manager.hasDraft(first))
        assertTrue(manager.hasDraft(second))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `flushNow persists draft even when stopAutoSave follows immediately`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context: Context = RuntimeEnvironment.getApplication()
        val editor = EditText(context)
        val source = "/sdcard/flush_test.txt"
        val manager = TextEditorAutoSaveManager(tempDir, this, ioDispatcher = dispatcher)

        manager.startAutoSave(editor, source)
        manager.flushNow("saved on pause")
        manager.stopAutoSave()
        advanceUntilIdle()

        assertEquals("saved on pause", manager.restoreDraft(source))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `onTextChanged saves draft after debounce window`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context: Context = RuntimeEnvironment.getApplication()
        val editor = EditText(context)
        val source = "/sdcard/debounce_test.txt"
        val manager = TextEditorAutoSaveManager(tempDir, this, ioDispatcher = dispatcher)

        manager.startAutoSave(editor, source)
        manager.onTextChanged("typed note")
        advanceTimeBy(1_100L)
        manager.stopAutoSave()
        advanceUntilIdle()

        assertEquals("typed note", manager.restoreDraft(source))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `deleteDraftAsync removes draft after caller scope ends and cancels pending flushNow`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context: Context = RuntimeEnvironment.getApplication()
        val editor = EditText(context)
        val source = "/sdcard/delete_async_test.txt"
        val callerScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val manager = TextEditorAutoSaveManager(tempDir, callerScope, ioDispatcher = dispatcher)

        manager.startAutoSave(editor, source)
        manager.flushNow("stale flush")
        manager.deleteDraftAsync(source)
        callerScope.cancel()
        advanceUntilIdle()

        assertNull(manager.restoreDraft(source))
    }

    @Test
    fun `isDraftOlderThanSource returns true only when source file is newer than draft`() = runTest {
        val sourceFile = File(tempDir, "synced_note.txt").apply {
            writeText("rev 13")
            setLastModified(2_000_000L)
        }
        val draftFile = File(tempDir, "draft_${sourceFile.absolutePath.hashCode().toUInt().toString(16)}.txt").apply {
            writeText("rev 12")
            setLastModified(1_000_000L)
        }
        val manager = TextEditorAutoSaveManager(tempDir, this)

        assertTrue(manager.isDraftOlderThanSource(sourceFile.absolutePath))

        draftFile.setLastModified(3_000_000L)
        assertFalse(manager.isDraftOlderThanSource(sourceFile.absolutePath))
    }
}
