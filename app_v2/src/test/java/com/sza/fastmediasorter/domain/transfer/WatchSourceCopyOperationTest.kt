package com.sza.fastmediasorter.domain.transfer

import android.content.Context
import com.sza.fastmediasorter.domain.model.WatchFilesException
import com.sza.fastmediasorter.domain.model.WatchFilesFailure
import com.sza.fastmediasorter.domain.repository.WearFileTransferRepository
import com.sza.fastmediasorter.domain.usecase.FileOperation
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WatchSourceCopyOperationTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val context = mockk<Context>()
    private val repository = mockk<WearFileTransferRepository>()
    private val copied = mutableListOf<Pair<String, String>>()
    private lateinit var operation: WatchSourceCopyOperation

    @Before
    fun setUp() {
        every { context.cacheDir } returns folder.root
        every { context.getString(any()) } returns "reason"
        operation = WatchSourceCopyOperation(context, repository)
    }

    @Test
    fun `only a copy or a move off the watch is taken over`() {
        val local = File("/storage/a.jpg")

        assertTrue(operation.handles(copyOf(watchFile("a.jpg"))))
        assertTrue(operation.handles(FileOperation.Move(listOf(watchFile("a.jpg")), DESTINATION, overwrite = false)))
        assertFalse(operation.handles(copyOf(local)))
    }

    @Test
    fun `each file is copied from its phone copy and nothing stays staged`() = runTest {
        coEvery { repository.fetchFromWatch(any(), any(), any()) } coAnswers { secondArg<File>().writeText("bytes") }

        val result = run(copyOf(watchFile("a.jpg"), watchFile("b.jpg")))

        assertEquals(listOf("a.jpg" to "bytes", "b.jpg" to "bytes"), copied)
        assertEquals(2, (result as FileOperationResult.Success).processedCount)
        assertTrue(File(folder.root, "watch_copy").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `a lost watch is asked once and every remaining file is reported`() = runTest {
        coEvery { repository.fetchFromWatch(any(), any(), any()) } throws
            WatchFilesException(WatchFilesFailure.NO_ANSWER)

        val result = run(copyOf(watchFile("a.jpg"), watchFile("b.jpg")))

        assertEquals("a.jpg: reason\nb.jpg: reason", (result as FileOperationResult.Failure).error)
        coVerify(exactly = 1) { repository.fetchFromWatch(any(), any(), any()) }
    }

    @Test
    fun `a missing file does not stop the rest`() = runTest {
        coEvery { repository.fetchFromWatch(any(), any(), any()) } throws
            WatchFilesException(WatchFilesFailure.NOT_FOUND) coAndThen { secondArg<File>().writeText("bytes") }

        val result = run(copyOf(watchFile("a.jpg"), watchFile("b.jpg"))) as FileOperationResult.PartialSuccess

        assertEquals(1, result.processedCount)
        assertEquals(listOf("a.jpg: reason"), result.errors)
    }

    @Test
    fun `a move is refused before the watch is asked`() = runTest {
        val result = run(FileOperation.Move(listOf(watchFile("a.jpg")), DESTINATION, overwrite = false))

        assertTrue(result is FileOperationResult.Failure)
        coVerify(exactly = 0) { repository.fetchFromWatch(any(), any(), any()) }
    }

    private suspend fun run(requested: FileOperation) = operation.execute(requested, null) { copy, _ ->
        copied += copy.sources.map { it.name to it.readText() }
        FileOperationResult.Success(processedCount = copy.sources.size, operation = copy)
    }

    /** Keeps the path as built: File on the host would rewrite its separators, which no phone does. */
    private fun watchFile(name: String): File {
        val watchPath = WatchFilePath.build("m:$name", name)
        return object : File(watchPath) {
            override fun getPath(): String = watchPath
        }
    }

    private fun copyOf(vararg sources: File) =
        FileOperation.Copy(sources = sources.toList(), destination = DESTINATION, overwrite = false)

    private companion object {
        val DESTINATION = File("/storage/target")
    }
}
