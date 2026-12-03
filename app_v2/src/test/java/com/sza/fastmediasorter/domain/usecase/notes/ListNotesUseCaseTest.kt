package com.sza.fastmediasorter.domain.usecase.notes

import com.sza.fastmediasorter.domain.model.notes.NoteSummary
import com.sza.fastmediasorter.util.NotesFolderPolicy
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** LOCAL-NOTES 0.1 section 4: newest-first order, bounded row summary and the live filter. */
@OptIn(ExperimentalCoroutinesApi::class)
class ListNotesUseCaseTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        mockkObject(NotesFolderPolicy)
        every { NotesFolderPolicy.notesDirectory() } returns tempFolder.root
    }

    @After
    fun tearDown() {
        unmockkObject(NotesFolderPolicy)
    }

    @Test
    fun `notes are listed newest first`() = runTest {
        note("a.txt", "oldest", OLD)
        note("b.txt", "newest", NEW)
        note("c.txt", "middle", MIDDLE)

        assertEquals(listOf("newest", "middle", "oldest"), list().map { it.caption })
    }

    @Test
    fun `only txt files are notes`() = runTest {
        note("kept.TXT", "kept")
        note("photo.jpg", "not a note")
        tempFolder.newFolder("folder.txt")

        assertEquals(listOf("kept"), list().map { it.caption })
    }

    @Test
    fun `caption and excerpt are the first two non-blank lines`() = runTest {
        note("many.txt", "\n  \n  First line  \n\n Second line \nThird line")

        val row = list().single()

        assertEquals("First line", row.caption)
        assertEquals("Second line", row.excerpt)
    }

    @Test
    fun `a blank note takes its file name and a one-line note has no excerpt`() = runTest {
        note("blank.txt", "  \n\n", OLD)
        note("single.txt", "Only line", NEW)

        val rows = list()

        assertEquals(listOf("Only line", "blank"), rows.map { it.caption })
        assertEquals(listOf("", ""), rows.map { it.excerpt })
    }

    @Test
    fun `row lines are cut to their limit`() = runTest {
        note("long.txt", "a".repeat(OVER_LINE_LIMIT) + "\n" + "b".repeat(OVER_LINE_LIMIT))

        val row = list().single()

        assertEquals("a".repeat(LINE_LIMIT), row.caption)
        assertEquals("b".repeat(LINE_LIMIT), row.excerpt)
    }

    @Test
    fun `only a bounded prefix is read without a query and the whole body with one`() = runTest {
        note("deep.txt", "head" + "\n".repeat(PAST_PREFIX) + "far line")

        assertEquals("", list().single().excerpt)
        assertEquals("far line", list("far").single().excerpt)
    }

    @Test
    fun `a query matches caption or body ignoring case`() = runTest {
        note("shop.txt", "Shopping list\nmilk")
        note("work.txt", "Work" + "\n".repeat(PAST_PREFIX) + "Deadline FRIDAY")
        note("idea.txt", "")

        assertEquals(listOf("Work"), list("  friday ").map { it.caption })
        assertEquals(listOf("Shopping list"), list("SHOPPING").map { it.caption })
        assertEquals(listOf("idea"), list("IDEA").map { it.caption })
        assertTrue(list("absent").isEmpty())
    }

    private suspend fun TestScope.list(query: String = ""): List<NoteSummary> =
        ListNotesUseCase(StandardTestDispatcher(testScheduler))(query)

    private fun note(name: String, body: String, modifiedAt: Long = OLD) {
        val file = File(tempFolder.root, name)
        file.writeText(body, Charsets.UTF_8)
        assertTrue(file.setLastModified(modifiedAt))
    }

    private companion object {
        const val OLD = 1_000_000_000L
        const val MIDDLE = 2_000_000_000L
        const val NEW = 3_000_000_000L
        const val LINE_LIMIT = 200
        const val OVER_LINE_LIMIT = 300
        const val PAST_PREFIX = 3_000
    }
}
