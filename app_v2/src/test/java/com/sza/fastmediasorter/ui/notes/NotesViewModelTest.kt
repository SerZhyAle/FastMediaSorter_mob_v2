package com.sza.fastmediasorter.ui.notes

import com.sza.fastmediasorter.data.local.staging.LocalStagingRegistry
import com.sza.fastmediasorter.data.notes.ActiveNoteDraftStoreImpl
import com.sza.fastmediasorter.domain.exchange.NotesSyncTriggerManager
import com.sza.fastmediasorter.domain.model.notes.NoteSummary
import com.sza.fastmediasorter.domain.model.notes.NotesSyncOutcome
import com.sza.fastmediasorter.domain.notes.ActiveNoteDraft
import com.sza.fastmediasorter.domain.notes.ActiveNoteDraftStore
import com.sza.fastmediasorter.domain.usecase.notes.DeleteNoteUseCase
import com.sza.fastmediasorter.domain.usecase.notes.EnsureNotesResourceUseCase
import com.sza.fastmediasorter.domain.usecase.notes.ListNotesUseCase
import com.sza.fastmediasorter.domain.usecase.notes.ManageNoteDraftUseCase
import com.sza.fastmediasorter.domain.usecase.notes.SyncNotesThroughExchangeUseCase
import com.sza.fastmediasorter.testing.MainDispatcherRule
import com.sza.fastmediasorter.util.NotesFolderPolicy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** LOCAL-NOTES 0.1 section 4: a note the list no longer shows leaves the selection and is never acted on. */
@OptIn(ExperimentalCoroutinesApi::class)
class NotesViewModelTest {

    @get:Rule val mainDispatcherRule = MainDispatcherRule()

    private val ensureNotesResource = mockk<EnsureNotesResourceUseCase>()
    private val listNotes = mockk<ListNotesUseCase>()
    private val deleteNote = mockk<DeleteNoteUseCase>()
    private val syncNotes = mockk<SyncNotesThroughExchangeUseCase>()
    private val syncTriggers = mockk<NotesSyncTriggerManager>()

    private lateinit var tempDir: File
    private lateinit var draftStore: ActiveNoteDraftStore
    private lateinit var stagingRegistry: LocalStagingRegistry
    private lateinit var defaultDispatcher: CoroutineDispatcher

    private val apple = NoteSummary(path = "/notes/apple.txt", caption = "apple", excerpt = "", modifiedAt = 2L)
    private val banana = NoteSummary(path = "/notes/banana.txt", caption = "banana", excerpt = "", modifiedAt = 1L)
    private var onDisk = listOf(apple, banana)

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("notes_vm_test").toFile()
        defaultDispatcher = StandardTestDispatcher()
        draftStore = ActiveNoteDraftStoreImpl(File(tempDir, "active-draft.json"), defaultDispatcher)
        stagingRegistry = LocalStagingRegistry()
        mockkObject(NotesFolderPolicy)
        every { NotesFolderPolicy.notesDirectory() } returns tempDir
        coEvery { ensureNotesResource(any()) } returns Result.success(
            EnsureNotesResourceUseCase.Outcome(resourceId = 42L, created = false),
        )
        coEvery { listNotes(any()) } answers { onDisk.filter { it.caption.contains(firstArg<String>()) } }
        coEvery { syncNotes(any(), any()) } returns NotesSyncOutcome.Off
        every { syncTriggers.synced } returns MutableSharedFlow()
    }

    @After
    fun tearDown() {
        unmockkObject(NotesFolderPolicy)
        tempDir.deleteRecursively()
    }

    @Test
    fun `a note filtered out of the list leaves the selection`() = runTest {
        val viewModel = viewModel()
        viewModel.reload()
        advanceUntilIdle()
        viewModel.selectAll()

        viewModel.onQueryChanged("apple")
        advanceUntilIdle()

        assertEquals(setOf(apple.path), viewModel.state.value.selected)
    }

    @Test
    fun `a note gone on reload leaves the selection`() = runTest {
        val viewModel = viewModel()
        viewModel.reload()
        advanceUntilIdle()
        viewModel.selectAll()
        onDisk = listOf(banana)

        viewModel.reload()
        advanceUntilIdle()

        assertEquals(setOf(banana.path), viewModel.state.value.selected)
    }

    @Test
    fun `delete selected reaches only the notes still shown`() = runTest {
        coEvery { deleteNote.deleteAll(any()) } returns 0
        val viewModel = viewModel()
        viewModel.reload()
        advanceUntilIdle()
        viewModel.selectAll()
        viewModel.onQueryChanged("banana")
        advanceUntilIdle()

        viewModel.deleteSelected()
        advanceUntilIdle()

        coVerify(exactly = 1) { deleteNote.deleteAll(listOf(banana.path)) }
        assertEquals(emptySet<String>(), viewModel.state.value.selected)
    }

    @Test
    fun `fresh start auto-restores unsaved deferred note once and re-registers staging`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = ActiveNoteDraftStoreImpl(File(tempDir, "draft.json"), dispatcher)
        val deferredPath = File(tempDir, "text_261207_125500.txt").absolutePath
        store.save(
            ActiveNoteDraft(
                filePath = deferredPath,
                intendedName = "text_261207_125500.txt",
                targetParentPath = tempDir.absolutePath,
                content = "whisk\ncup",
                isDeferredNewNote = true,
            ),
        )
        val viewModel = viewModel(store = store, dispatcher = dispatcher)
        val emitted = mutableListOf<NotesEvent>()
        val collector = launch { viewModel.events.collect { emitted.add(it) } }

        viewModel.start("Notes")
        advanceUntilIdle()
        viewModel.start("Notes")
        advanceUntilIdle()
        collector.cancel()

        val opens = emitted.filterIsInstance<NotesEvent.OpenEditor>()
        assertEquals(1, opens.size)
        assertEquals(deferredPath, opens.first().path)
        assertNotNull(stagingRegistry.lookup(File(deferredPath)))
    }

    @Test
    fun `stale draft matching disk content is cleared without auto-open`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = ActiveNoteDraftStoreImpl(File(tempDir, "draft.json"), dispatcher)
        val savedFile = File(tempDir, "saved.txt").apply { writeText("same text") }
        store.save(
            ActiveNoteDraft(
                filePath = savedFile.absolutePath,
                intendedName = savedFile.name,
                targetParentPath = tempDir.absolutePath,
                content = "same text",
                isDeferredNewNote = false,
            ),
        )
        val viewModel = viewModel(store = store, dispatcher = dispatcher)
        val emitted = mutableListOf<NotesEvent>()
        val collector = launch { viewModel.events.collect { emitted.add(it) } }

        viewModel.start("Notes")
        advanceUntilIdle()
        collector.cancel()

        assertEquals(emptyList<NotesEvent>(), emitted)
        assertNull(store.read())
    }

    @Test
    fun `resumeDraft emits OpenEditor and discardDraft clears store and staging`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = ActiveNoteDraftStoreImpl(File(tempDir, "draft.json"), dispatcher)
        val deferredPath = File(tempDir, "text_261207_130000.txt").absolutePath
        store.save(
            ActiveNoteDraft(
                filePath = deferredPath,
                intendedName = "text_261207_130000.txt",
                targetParentPath = tempDir.absolutePath,
                content = "unsaved note",
                isDeferredNewNote = true,
            ),
        )
        val viewModel = viewModel(store = store, dispatcher = dispatcher)
        viewModel.start("Notes")
        advanceUntilIdle()
        // Consume the initial auto-restore event, then test manual resumeDraft.
        assertEquals(deferredPath, (viewModel.events.first() as NotesEvent.OpenEditor).path)

        viewModel.resumeDraft()
        advanceUntilIdle()
        assertEquals(deferredPath, (viewModel.events.first() as NotesEvent.OpenEditor).path)

        viewModel.discardDraft()
        advanceUntilIdle()
        assertNull(store.read())
        assertNull(stagingRegistry.lookup(File(deferredPath)))
    }

    @Test
    fun `deleting a note clears its matching active draft`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = ActiveNoteDraftStoreImpl(File(tempDir, "draft.json"), dispatcher)
        coEvery { deleteNote(apple.path) } returns Result.success(Unit)
        store.save(
            ActiveNoteDraft(
                filePath = apple.path,
                intendedName = "apple.txt",
                targetParentPath = "/notes",
                content = "edited apple",
                isDeferredNewNote = false,
            ),
        )
        val viewModel = viewModel(store = store, dispatcher = dispatcher)

        viewModel.delete(apple)
        advanceUntilIdle()

        assertNull(store.read())
    }

    @Test
    fun `syncNow keeps friendly target in synced status`() = runTest {
        coEvery { syncNotes(any(), any()) } returns NotesSyncOutcome.Synced(
            host = "lab-main",
            received = 0,
            sent = 0,
            conflicts = 0,
            skipped = 0,
            refused = 0,
            tooLarge = emptyList(),
            limitReached = false,
        )
        val viewModel = viewModel()

        viewModel.syncNow()
        advanceUntilIdle()

        assertEquals(NotesSyncStatus.Synced("lab-main"), viewModel.state.value.sync)
    }

    @Test
    fun `syncNow strips raw ipv4 ipv4-port and ipv6 literals from synced status`() = runTest {
        val rawTargets = listOf("193.178.50.43", "193.178.50.43:22022", "2001:db8::7")
        rawTargets.forEach { rawTarget ->
            coEvery { syncNotes(any(), any()) } returns NotesSyncOutcome.Synced(
                host = rawTarget,
                received = 0,
                sent = 0,
                conflicts = 0,
                skipped = 0,
                refused = 0,
                tooLarge = emptyList(),
                limitReached = false,
            )
            val viewModel = viewModel()

            viewModel.syncNow()
            advanceUntilIdle()

            assertEquals(rawTarget, NotesSyncStatus.Synced(""), viewModel.state.value.sync)
        }
    }

    private fun viewModel(
        store: ActiveNoteDraftStore = draftStore,
        dispatcher: CoroutineDispatcher = defaultDispatcher,
    ) = NotesViewModel(
        ensureNotesResource = ensureNotesResource,
        listNotes = listNotes,
        deleteNote = deleteNote,
        createTextNote = mockk(),
        getResources = mockk(),
        getSettingsSnapshot = mockk(),
        syncNotes = syncNotes,
        syncTriggers = syncTriggers,
        manageNoteDraft = ManageNoteDraftUseCase(store, stagingRegistry, dispatcher),
    )
}
