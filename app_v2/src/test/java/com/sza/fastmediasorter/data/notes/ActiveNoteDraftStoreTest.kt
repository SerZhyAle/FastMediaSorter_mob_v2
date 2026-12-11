package com.sza.fastmediasorter.data.notes

import com.sza.fastmediasorter.domain.notes.ActiveNoteDraft
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
class ActiveNoteDraftStoreTest {

    private lateinit var tempDir: File
    private lateinit var storeFile: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("active_note_draft_test").toFile()
        storeFile = File(tempDir, "active-draft.json")
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun `save persists draft and fresh store instance restores all fields`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val firstStore = ActiveNoteDraftStoreImpl(storeFile, dispatcher)
        val expected = ActiveNoteDraft(
            filePath = "/storage/emulated/0/Documents/Notes/text_261207_125500.txt",
            intendedName = "text_261207_125500.txt",
            targetParentPath = "/storage/emulated/0/Documents/Notes",
            content = "whisk\ncup\nsoap",
            isDeferredNewNote = true,
            isChecklistMode = true,
            selectionStart = 5,
            selectionEnd = 9,
            updatedAtMs = 1_765_100_000L,
        )

        firstStore.save(expected)
        assertEquals(expected, firstStore.draft.value)

        val restartedStore = ActiveNoteDraftStoreImpl(storeFile, dispatcher)
        val restored = restartedStore.read()
        assertEquals(expected, restored)
        assertEquals("whisk", restored?.previewLine())
    }

    @Test
    fun `clear with non-matching path keeps stored draft intact`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = ActiveNoteDraftStoreImpl(storeFile, dispatcher)
        val draft = ActiveNoteDraft(
            filePath = "/notes/a.txt",
            intendedName = "a.txt",
            targetParentPath = "/notes",
            content = "unsaved body",
            isDeferredNewNote = false,
        )

        store.save(draft)
        store.clear(expectedPath = "/notes/other.txt")

        assertEquals(draft, store.read())
        val restartedStore = ActiveNoteDraftStoreImpl(storeFile, dispatcher)
        assertEquals(draft, restartedStore.read())
    }

    @Test
    fun `clear with matching path removes memory and disk draft`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = ActiveNoteDraftStoreImpl(storeFile, dispatcher)
        val draft = ActiveNoteDraft(
            filePath = "/notes/a.txt",
            intendedName = "a.txt",
            targetParentPath = "/notes",
            content = "unsaved body",
            isDeferredNewNote = true,
        )

        store.save(draft)
        store.clear(expectedPath = "/notes/a.txt")

        assertNull(store.draft.value)
        val restartedStore = ActiveNoteDraftStoreImpl(storeFile, dispatcher)
        assertNull(restartedStore.read())
    }

    @Test
    fun `corrupt json file recovers safely as null`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        storeFile.writeText("{not valid json")
        val store = ActiveNoteDraftStoreImpl(storeFile, dispatcher)

        assertNull(store.read())
        assertNull(store.draft.value)
    }
}
