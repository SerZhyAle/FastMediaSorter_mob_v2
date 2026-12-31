package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * JVM coverage for [LocalCopyFileOperation]. Only the plain-filesystem branches are exercised
 * (real [File] under [TemporaryFolder] + mocked [Context]); content:// SAF paths use Uri.parse and
 * are intentionally not covered here.
 */
class LocalCopyFileOperationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val context = mockk<Context>()
    private val scanned = mutableListOf<String>()
    private lateinit var op: LocalCopyFileOperation

    @Before
    fun setup() {
        // Only the all-failed branch calls getString; return the joined error verbatim.
        every { context.getString(any(), *anyVararg()) } returns "all copy failed"
        op = LocalCopyFileOperation(context) { scanned.add(it) }
    }

    private fun copy(sources: List<File>, dest: File, overwrite: Boolean = false) =
        FileOperation.Copy(sources = sources, destination = dest, overwrite = overwrite)

    @Test
    fun `copies all files and records scan`() = runTest {
        val src = tempFolder.newFolder("src")
        val dest = tempFolder.newFolder("dest")
        val a = File(src, "a.txt").apply { writeText("aaa") }
        val b = File(src, "b.txt").apply { writeText("bbb") }

        val result = op.execute(copy(listOf(a, b), dest))

        val success = result as FileOperationResult.Success
        assertEquals(2, success.processedCount)
        assertTrue(File(dest, "a.txt").exists())
        assertTrue(File(dest, "b.txt").exists())
        assertEquals("aaa", File(dest, "a.txt").readText())
        assertEquals(2, scanned.size)
    }

    @Test
    fun `existing destination without overwrite is skipped`() = runTest {
        val src = tempFolder.newFolder("src")
        val dest = tempFolder.newFolder("dest")
        val a = File(src, "a.txt").apply { writeText("new") }
        File(dest, "a.txt").apply { writeText("old") }

        val result = op.execute(copy(listOf(a), dest, overwrite = false))

        val success = result as FileOperationResult.Success
        assertEquals(0, success.processedCount)
        assertEquals(1, success.skippedCount)
        // Existing content must be preserved when skipped.
        assertEquals("old", File(dest, "a.txt").readText())
    }

    // The commit step is File.renameTo, which replaces an existing file on Android and Linux (rename(2)) and
    // refuses to on a Windows host, so there the case has nothing to judge.
    private fun hostRenameReplaces(): Boolean =
        tempFolder.newFile("probe-from").renameTo(tempFolder.newFile("probe-to"))

    @Test
    fun `existing destination with overwrite replaces content`() = runTest {
        assumeTrue("File.renameTo cannot replace an existing file on this host", hostRenameReplaces())
        val src = tempFolder.newFolder("src")
        val dest = tempFolder.newFolder("dest")
        val a = File(src, "a.txt").apply { writeText("new") }
        File(dest, "a.txt").apply { writeText("old") }

        val result = op.execute(copy(listOf(a), dest, overwrite = true))

        val success = result as FileOperationResult.Success
        assertEquals(1, success.processedCount)
        assertEquals("new", File(dest, "a.txt").readText())
    }

    @Test
    fun `missing source produces total failure`() = runTest {
        val src = tempFolder.newFolder("src")
        val dest = tempFolder.newFolder("dest")
        val missing = File(src, "ghost.txt")

        val result = op.execute(copy(listOf(missing), dest))

        assertTrue(result is FileOperationResult.Failure)
    }

    @Test
    fun `partial success when one source missing and one copies`() = runTest {
        val src = tempFolder.newFolder("src")
        val dest = tempFolder.newFolder("dest")
        val ok = File(src, "ok.txt").apply { writeText("x") }
        val missing = File(src, "ghost.txt")

        val result = op.execute(copy(listOf(ok, missing), dest))

        val partial = result as FileOperationResult.PartialSuccess
        assertEquals(1, partial.processedCount)
        assertEquals(1, partial.failedCount)
        assertTrue(File(dest, "ok.txt").exists())
    }

    @Test
    fun `cancel during copy removes partial destination and keeps source`() = runTest {
        val src = tempFolder.newFolder("src")
        val dest = tempFolder.newFolder("dest")
        val big = File(src, "big.bin").apply { writeBytes(ByteArray(BIG_FILE_BYTES)) }
        val cancelOnFirstProgress = object : ByteProgressCallback {
            override suspend fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSecond: Long) {
                currentCoroutineContext().cancel()
            }
        }

        val job = launch { op.execute(copy(listOf(big), dest), cancelOnFirstProgress) }
        job.join()

        assertTrue(job.isCancelled)
        assertFalse(File(dest, "big.bin").exists())
        assertFalse(File(dest, "big.bin.temp_copy").exists())
        assertEquals(BIG_FILE_BYTES.toLong(), big.length())
        assertTrue(scanned.isEmpty())
    }

    @Test
    fun `finished copy leaves no temp file behind`() = runTest {
        val src = tempFolder.newFolder("src")
        val dest = tempFolder.newFolder("dest")
        val a = File(src, "a.txt").apply { writeText("aaa") }

        op.execute(copy(listOf(a), dest))

        assertEquals("aaa", File(dest, "a.txt").readText())
        assertFalse(File(dest, "a.txt.temp_copy").exists())
    }

    @Test
    fun `final name is absent while the bytes are still being written`() = runTest {
        val dest = tempFolder.newFolder("dest")
        val target = File(dest, "big_kill.bin")

        writeFileAtomically(target) { output ->
            output.write(ByteArray(PARTIAL_BYTES))
            // A process kill here runs no cleanup: whatever is on disk now is what the user finds.
            assertFalse(target.exists())
            assertEquals(PARTIAL_BYTES.toLong(), File(dest, "big_kill.bin.temp_copy").length())
        }

        assertEquals(PARTIAL_BYTES.toLong(), target.length())
        assertFalse(File(dest, "big_kill.bin.temp_copy").exists())
    }

    @Test
    fun `folder that refuses the temp suffix gets a temp name with the media extension`() = runTest {
        val dest = tempFolder.newFolder("dest")
        // A directory under that name refuses the stream the way a media folder of Android does.
        File(dest, "photo.jpg.temp_copy").mkdir()
        val target = File(dest, "photo.jpg")

        writeFileAtomically(target) { output ->
            output.write(ByteArray(PARTIAL_BYTES))
            assertTrue(File(dest, ".temp_copy.photo.jpg").exists())
            assertFalse(target.exists())
        }

        assertEquals(PARTIAL_BYTES.toLong(), target.length())
        assertFalse(File(dest, ".temp_copy.photo.jpg").exists())
    }

    @Test
    fun `stale temp file from a killed run does not block the retry`() = runTest {
        val src = tempFolder.newFolder("src")
        val dest = tempFolder.newFolder("dest")
        val a = File(src, "a.txt").apply { writeText("complete content") }
        File(dest, "a.txt.temp_copy").writeText("trunc")

        val result = op.execute(copy(listOf(a), dest))

        assertEquals(1, (result as FileOperationResult.Success).processedCount)
        assertEquals("complete content", File(dest, "a.txt").readText())
        assertFalse(File(dest, "a.txt.temp_copy").exists())
    }

    @Test
    fun `failed write leaves neither the final name nor a temp file`() = runTest {
        val src = tempFolder.newFolder("src")
        val dest = tempFolder.newFolder("dest")
        val big = File(src, "big.bin").apply { writeBytes(ByteArray(BIG_FILE_BYTES)) }

        val result = op.execute(copy(listOf(big), dest), failingProgress)

        assertTrue(result is FileOperationResult.Failure)
        assertFalse(File(dest, "big.bin").exists())
        assertFalse(File(dest, "big.bin.temp_copy").exists())
    }

    @Test
    fun `failed overwrite keeps the previous file intact`() = runTest {
        val src = tempFolder.newFolder("src")
        val dest = tempFolder.newFolder("dest")
        val big = File(src, "big.bin").apply { writeBytes(ByteArray(BIG_FILE_BYTES)) }
        File(dest, "big.bin").writeText("previous")

        op.execute(copy(listOf(big), dest, overwrite = true), failingProgress)

        assertEquals("previous", File(dest, "big.bin").readText())
        assertFalse(File(dest, "big.bin.temp_copy").exists())
    }

    private val failingProgress = object : ByteProgressCallback {
        override suspend fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSecond: Long) {
            throw IOException("disk full")
        }
    }

    private companion object {
        const val PARTIAL_BYTES = 4096

        // Several progress intervals long, so the cancel lands before the last buffer is written.
        const val BIG_FILE_BYTES = 1024 * 1024
    }
}
