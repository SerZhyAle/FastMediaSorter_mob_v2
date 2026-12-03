package com.sza.fastmediasorter.data.transfer.local

import android.content.Context
import com.sza.fastmediasorter.data.transfer.FileExistsException
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The raw-path half of [MediaStoreLocalDestinationWriter]: a no-overwrite open claims its file before any
 * byte is written, so a second writer of the same name is refused instead of truncating the first.
 */
class MediaStoreLocalDestinationWriterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val writer = MediaStoreLocalDestinationWriter(mockk<Context>())

    @Test
    fun `no-overwrite open refuses an existing file and leaves its bytes`() = runTest {
        val file = tempFolder.newFile("note.txt").apply { writeText("keep", Charsets.UTF_8) }

        val result = writer.open(nonPublic(file), overwrite = false)

        assertTrue("expected FileExistsException, got $result", result.exceptionOrNull() is FileExistsException)
        assertEquals("keep", file.readText(Charsets.UTF_8))
    }

    @Test
    fun `no-overwrite open claims a free name and commit keeps the bytes`() = runTest {
        val file = File(tempFolder.root, "fresh.txt")

        val sink = writer.open(nonPublic(file), overwrite = false).getOrThrow()
        assertTrue("the name is claimed before any byte is written", file.exists())
        sink.outputStream.write("payload".toByteArray(Charsets.UTF_8))

        assertEquals(file.absolutePath, sink.commit().getOrThrow())
        assertEquals("payload", file.readText(Charsets.UTF_8))
    }

    @Test
    fun `a second no-overwrite open of a claimed name is refused`() = runTest {
        val file = File(tempFolder.root, "race.txt")

        val first = writer.open(nonPublic(file), overwrite = false).getOrThrow()
        val second = writer.open(nonPublic(file), overwrite = false)

        assertTrue("expected FileExistsException, got $second", second.exceptionOrNull() is FileExistsException)
        first.abort()
        assertFalse("an aborted claim leaves no file behind", file.exists())
    }

    private fun nonPublic(file: File) =
        LocalDestinationCategory.NonPublic(file.absolutePath, file.name, "text/plain")
}
