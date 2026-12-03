package com.sza.fastmediasorter.ui.notes

import com.sza.fastmediasorter.domain.exchange.NotesSyncTriggerManager
import com.sza.fastmediasorter.domain.model.notes.NoteSummary
import com.sza.fastmediasorter.domain.model.notes.NotesSyncOutcome
import com.sza.fastmediasorter.domain.usecase.notes.DeleteNoteUseCase
import com.sza.fastmediasorter.domain.usecase.notes.ListNotesUseCase
import com.sza.fastmediasorter.domain.usecase.notes.SyncNotesThroughExchangeUseCase
import com.sza.fastmediasorter.testing.MainDispatcherRule
import com.sza.fastmediasorter.util.NotesFolderPolicy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/** LOCAL-NOTES 0.1 section 4: a note the list no longer shows leaves the selection and is never acted on. */
@OptIn(ExperimentalCoroutinesApi::class)
class NotesViewModelTest {

    @get:Rule val mainDispatcherRule = MainDispatcherRule()

    private val listNotes = mockk<ListNotesUseCase>()
    private val deleteNote = mockk<DeleteNoteUseCase>()
    private val syncNotes = mockk<SyncNotesThroughExchangeUseCase>()
    private val syncTriggers = mockk<NotesSyncTriggerManager>()

    private val apple = NoteSummary(path = "/notes/apple.txt", caption = "apple", excerpt = "", modifiedAt = 2L)
    private val banana = NoteSummary(path = "/notes/banana.txt", caption = "banana", excerpt = "", modifiedAt = 1L)
    private var onDisk = listOf(apple, banana)

    @Before
    fun setUp() {
        mockkObject(NotesFolderPolicy)
        every { NotesFolderPolicy.notesDirectory() } returns File("notes")
        coEvery { listNotes(any()) } answers { onDisk.filter { it.caption.contains(firstArg<String>()) } }
        coEvery { syncNotes(any(), any()) } returns NotesSyncOutcome.Off
        every { syncTriggers.synced } returns MutableSharedFlow()
    }

    @After
    fun tearDown() {
        unmockkObject(NotesFolderPolicy)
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

    private fun viewModel() = NotesViewModel(
        ensureNotesResource = mockk(),
        listNotes = listNotes,
        deleteNote = deleteNote,
        createTextNote = mockk(),
        getResources = mockk(),
        getSettingsSnapshot = mockk(),
        syncNotes = syncNotes,
        syncTriggers = syncTriggers,
    )
}
