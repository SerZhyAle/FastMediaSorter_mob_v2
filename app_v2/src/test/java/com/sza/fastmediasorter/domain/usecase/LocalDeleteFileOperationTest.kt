package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import com.sza.fastmediasorter.data.cloud.CloudFileOperationHandler
import com.sza.fastmediasorter.data.transfer.FileOperationStrategy
import com.sza.fastmediasorter.data.transfer.strategy.LocalOperationStrategy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * JVM coverage for [LocalDeleteFileOperation]'s aggregation logic. Under the unit-test runtime
 * Build.VERSION.SDK_INT is 0, so the batch-delete (Android 11+) path is skipped and
 * collectMediaStoreUris returns empty. Tests drive the cloud-vs-local split and result passthrough
 * via a mocked [CloudFileOperationHandler] using "cloud:" paths; the internally-constructed local
 * delete handler is not exercised (it needs real Android MediaStore on shared-storage paths).
 */
class LocalDeleteFileOperationTest {

    private val context = mockk<Context>(relaxed = true)
    private val cloudHandler = mockk<CloudFileOperationHandler>()
    private val localStrategy = mockk<LocalOperationStrategy>(relaxed = true)
    private val safStrategy = mockk<FileOperationStrategy>(relaxed = true)
    private lateinit var op: LocalDeleteFileOperation

    @Before
    fun setup() {
        op = LocalDeleteFileOperation(context, cloudHandler, localStrategy, safStrategy)
    }

    private fun cloudFile(name: String): File = object : File("cloud:/$name") {
        override fun getPath(): String = "cloud:/$name"
        override fun getName(): String = name
    }

    @Test
    fun `empty file list yields success with zero processed`() = runTest {
        val result = op.execute(FileOperation.Delete(emptyList(), softDelete = true))

        val success = result as FileOperationResult.Success
        assertEquals(0, success.processedCount)
    }

    @Test
    fun `single cloud result is returned unchanged on success`() = runTest {
        coEvery { cloudHandler.executeDelete(any()) } returns
            FileOperationResult.Success(2, FileOperation.Delete(emptyList()), listOf("a", "b"))

        val result = op.execute(
            FileOperation.Delete(listOf(cloudFile("a"), cloudFile("b")), softDelete = true)
        )

        val success = result as FileOperationResult.Success
        assertEquals(2, success.processedCount)
    }

    @Test
    fun `cloud failure is propagated`() = runTest {
        coEvery { cloudHandler.executeDelete(any()) } returns
            FileOperationResult.Failure("cloud down")

        val result = op.execute(
            FileOperation.Delete(listOf(cloudFile("a")), softDelete = true)
        )

        val failure = result as FileOperationResult.Failure
        assertEquals("cloud down", failure.error)
    }

    @Test
    fun `cloud partial success is propagated`() = runTest {
        coEvery { cloudHandler.executeDelete(any()) } returns
            FileOperationResult.PartialSuccess(1, 1, listOf("err"), listOf("a"))

        val result = op.execute(
            FileOperation.Delete(listOf(cloudFile("a"), cloudFile("b")), softDelete = true)
        )

        assertTrue(result is FileOperationResult.PartialSuccess)
        assertEquals(1, (result as FileOperationResult.PartialSuccess).processedCount)
    }

    @Test
    fun `soft delete removes the empty trash snapshot and container when metadata cannot be written`() = runTest {
        val parent = "/storage/emulated/0/Pictures/Holiday"
        val container = "$parent/.trash"
        every { localStrategy.supportsProtocol(any()) } returns true
        every { localStrategy.getProtocolName() } returns "local"
        coEvery { localStrategy.createDirectory(any()) } returns Result.success(Unit)
        coEvery { localStrategy.writeFile(any(), any()) } returns Result.failure(java.io.IOException("EPERM"))
        coEvery { localStrategy.deleteFile(any()) } returns Result.success(Unit)
        coEvery { localStrategy.listFiles(container) } returns Result.success(emptyList())

        op.execute(FileOperation.Delete(listOf(unixFile("$parent/a.jpg")), softDelete = true))

        coVerify { localStrategy.deleteFile(match { it.startsWith("$container/") }) }
        coVerify { localStrategy.deleteFile(container) }
    }

    @Test
    fun `soft delete keeps a trash container that still holds other snapshots`() = runTest {
        val parent = "/storage/emulated/0/Pictures/Holiday"
        val container = "$parent/.trash"
        every { localStrategy.supportsProtocol(any()) } returns true
        every { localStrategy.getProtocolName() } returns "local"
        coEvery { localStrategy.createDirectory(any()) } returns Result.success(Unit)
        coEvery { localStrategy.writeFile(any(), any()) } returns Result.failure(java.io.IOException("EPERM"))
        coEvery { localStrategy.deleteFile(any()) } returns Result.success(Unit)
        coEvery { localStrategy.listFiles(container) } returns Result.success(listOf("$container/1700000000000"))

        op.execute(FileOperation.Delete(listOf(unixFile("$parent/a.jpg")), softDelete = true))

        coVerify(exactly = 0) { localStrategy.deleteFile(container) }
    }

    @Test
    fun `a delete that needs the system consent propagates instead of becoming a per-file error`() = runTest {
        val parent = "/storage/emulated/0/Pictures/Holiday"
        every { localStrategy.supportsProtocol(any()) } returns true
        every { localStrategy.getProtocolName() } returns "local"
        coEvery { localStrategy.deleteFile(any()) } throws
            FileOperationUseCase.BatchDeletePermissionRequiredException(mockk(), emptyList())

        val thrown = runCatching {
            op.execute(FileOperation.Delete(listOf(unixFile("$parent/a.jpg")), softDelete = false))
        }.exceptionOrNull()

        assertTrue(thrown is FileOperationUseCase.BatchDeletePermissionRequiredException)
    }

    @Test
    fun `a document-tree file is deleted through the SAF strategy and counted`() = runTest {
        every { localStrategy.supportsProtocol(any()) } returns false
        every { safStrategy.supportsProtocol(any()) } answers { firstArg<String>().startsWith("content:/") }
        coEvery { safStrategy.deleteFile(any()) } returns Result.success(Unit)

        val result = op.execute(FileOperation.Delete(listOf(documentTreeFile()), softDelete = false))

        assertEquals(1, (result as FileOperationResult.Success).processedCount)
        coVerify { safStrategy.deleteFile(match { it.startsWith("content:/") }) }
        coVerify(exactly = 0) { localStrategy.deleteFile(any()) }
    }

    @Test
    fun `a document-tree file the SAF strategy refuses yields a failure result`() = runTest {
        every { localStrategy.supportsProtocol(any()) } returns false
        every { safStrategy.supportsProtocol(any()) } answers { firstArg<String>().startsWith("content:/") }
        coEvery { safStrategy.deleteFile(any()) } returns Result.failure(java.io.IOException("SAF delete refused"))

        val result = op.execute(FileOperation.Delete(listOf(documentTreeFile()), softDelete = false))

        assertTrue(result is FileOperationResult.Failure)
    }

    // On a device java.io.File folds the double slash of a content URI into one, which is the form the
    // browse worker hands to the delete operation. A Windows host would also turn every slash into a
    // backslash, so the folded form is pinned the way unixFile pins its path.
    private fun documentTreeFile(): File {
        val path = "content:/com.android.externalstorage.documents/tree/primary%3ADownload%2Fsrc/document/" +
            "primary%3ADownload%2Fsrc%2FIMG_0006.jpg"
        return object : File(path) {
            override fun getPath(): String = path
            override fun getName(): String = path.substringAfterLast('/')
        }
    }

    private fun unixFile(path: String): File = object : File(path) {
        override fun getAbsolutePath(): String = path
    }
}
