package com.sza.fastmediasorter.data.notes

import com.sza.fastmediasorter.domain.notes.ActiveNoteDraft
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test
    fun `clear removes per-file editor draft even when active draft is absent or belongs to another note`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val editorTempDir = File(tempDir, "editor-temp").apply { mkdirs() }
        val targetPath = "/notes/checklist.txt"
        val otherDraft = ActiveNoteDraft(
            filePath = "/notes/other.txt",
            intendedName = "other.txt",
            targetParentPath = "/notes",
            content = "other draft",
            isDeferredNewNote = false,
        )
        val orphanedDraft = editorDraftFile(editorTempDir, targetPath).apply { writeText("stale checklist") }
        val store = ActiveNoteDraftStoreImpl(storeFile, dispatcher, editorTempDir)
        store.save(otherDraft)

        store.clear(expectedPath = targetPath)

        assertFalse(orphanedDraft.exists())
        assertEquals(otherDraft, store.read())

        val secondTarget = "/notes/empty_active.txt"
        val secondOrphan = editorDraftFile(editorTempDir, secondTarget).apply { writeText("stale") }
        val freshStore = ActiveNoteDraftStoreImpl(File(tempDir, "empty.json"), dispatcher, editorTempDir)
        freshStore.clear(expectedPath = secondTarget)

        assertFalse(secondOrphan.exists())
    }

    @Test
    fun `clearIfContentMatches removes stale active and per-file drafts ignoring line endings`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val editorTempDir = File(tempDir, "editor-temp").apply { mkdirs() }
        val targetPath = "/notes/checklist.txt"
        val editorDraft = editorDraftFile(editorTempDir, targetPath).apply { writeText("a\r\nb") }
        val store = ActiveNoteDraftStoreImpl(storeFile, dispatcher, editorTempDir)
        store.save(
            ActiveNoteDraft(
                filePath = targetPath,
                intendedName = "checklist.txt",
                targetParentPath = "/notes",
                content = "a\r\nb",
                isDeferredNewNote = false,
            ),
        )

        store.clearIfContentMatches(targetPath, setOf("a\nb"))

        assertNull(store.read())
        assertFalse(editorDraft.exists())
    }

    @Test
    fun `clearIfContentMatches preserves diverged unsaved user draft`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val editorTempDir = File(tempDir, "editor-temp").apply { mkdirs() }
        val targetPath = "/notes/checklist.txt"
        val editorDraft = editorDraftFile(editorTempDir, targetPath).apply { writeText("user edit") }
        val draft = ActiveNoteDraft(
            filePath = targetPath,
            intendedName = "checklist.txt",
            targetParentPath = "/notes",
            content = "user edit",
            isDeferredNewNote = false,
        )
        val store = ActiveNoteDraftStoreImpl(storeFile, dispatcher, editorTempDir)
        store.save(draft)

        store.clearIfContentMatches(targetPath, setOf("old synced text", "new synced text"))

        assertEquals(draft, store.read())
        assertTrue(editorDraft.exists())
    }

    private fun editorDraftFile(editorTempDir: File, sourceFilePath: String): File {
        val hash = sourceFilePath.hashCode().toUInt().toString(16)
        return File(editorTempDir, "draft_$hash.txt")
    }
}
