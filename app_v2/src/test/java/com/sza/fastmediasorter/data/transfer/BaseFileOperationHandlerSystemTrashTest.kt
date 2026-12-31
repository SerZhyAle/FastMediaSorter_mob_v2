package com.sza.fastmediasorter.data.transfer

import android.app.PendingIntent
import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Environment
import android.webkit.MimeTypeMap
import androidx.test.core.app.ApplicationProvider
import com.sza.fastmediasorter.data.transfer.strategy.LocalOperationStrategy
import com.sza.fastmediasorter.data.transfer.strategy.TrashRenameUnavailableException
import com.sza.fastmediasorter.domain.usecase.FileOperation
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase.BatchDeletePermissionRequiredException
import com.sza.fastmediasorter.domain.usecase.LocalDeleteFileOperation
import com.sza.fastmediasorter.util.image.MediaStoreWriteConsent
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

/** A soft delete must never end in a permanent one on Android 11+ without All files access. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BaseFileOperationHandlerSystemTrashTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val strategy: LocalOperationStrategy = mockk(relaxed = true)
    private val path = "/storage/emulated/0/Pictures/Holiday/a.jpg"
    private val row = Uri.parse("content://media/external/images/media/7")

    private val handler = object : BaseFileOperationHandler(context) {
        override fun getStrategies(): List<FileOperationStrategy> = listOf(strategy)
    }

    @Before
    fun setUp() {
        // Robolectric has no external volume, so the real All files access question throws there.
        mockkStatic(Environment::class)
        every { Environment.isExternalStorageManager() } returns false
        mockkObject(MediaStoreWriteConsent)
        every { MediaStoreWriteConsent.findForeignMediaUris(any(), any()) } returns emptyList()
        every { MediaStoreWriteConsent.removalRequest(any(), any(), any()) } returns mockk<PendingIntent>()
        every { strategy.supportsProtocol(any()) } returns true
        every { strategy.getProtocolName() } returns "local"
        coEvery { strategy.createDirectory(any()) } returns Result.success(Unit)
        coEvery { strategy.deleteFile(any()) } returns Result.success(Unit)
        coEvery { strategy.listFiles(any()) } returns Result.success(emptyList())
        coEvery { strategy.writeFile(any(), any()) } returns Result.failure(IOException("EPERM"))
    }

    @After
    fun tearDown() {
        unmockkObject(MediaStoreWriteConsent)
        unmockkStatic(Environment::class)
    }

    @Test
    fun `a soft delete of another app's file asks Android to move it into its trash`() {
        every { MediaStoreWriteConsent.findForeignMediaUris(any(), any()) } returns listOf(row)

        val thrown = runCatching { softDelete() }.exceptionOrNull()

        assertTrue((thrown as BatchDeletePermissionRequiredException).toSystemTrash)
        verify { MediaStoreWriteConsent.removalRequest(any(), listOf(row), true) }
        coVerify(exactly = 0) { strategy.deleteFile(path) }
    }

    @Test
    fun `a hard delete asks Android to delete`() {
        mockkStatic(MimeTypeMap::class)
        try {
            val mimeMap = mockk<MimeTypeMap>()
            every { MimeTypeMap.getSingleton() } returns mimeMap
            every { mimeMap.getMimeTypeFromExtension("jpg") } returns "image/jpeg"
            every { strategy.isSharedStoragePath(any()) } returns true
            val cursor = mockk<Cursor>(relaxed = true)
            every { cursor.moveToFirst() } returns true
            every { cursor.getLong(any()) } returns 7L
            val resolver = mockk<ContentResolver>()
            every { resolver.query(any(), any(), any(), any(), any()) } returns cursor
            val spied = mockk<Context>(relaxed = true)
            every { spied.contentResolver } returns resolver
            val operation = LocalDeleteFileOperation(spied, mockk(), strategy, mockk())

            val thrown = runCatching {
                runBlocking { operation.execute(FileOperation.Delete(listOf(file()), softDelete = false)) }
            }.exceptionOrNull()

            assertFalse((thrown as BatchDeletePermissionRequiredException).toSystemTrash)
            verify { MediaStoreWriteConsent.removalRequest(resolver, any(), false) }
        } finally {
            unmockkStatic(MimeTypeMap::class)
        }
    }

    @Test
    fun `an own file whose trash folder cannot be written goes to Android's trash and is not deleted`() {
        every { MediaStoreWriteConsent.moveToSystemTrash(any(), path) } returns true

        val success = softDelete() as FileOperationResult.Success

        assertEquals(listOf(path), success.systemTrashPaths)
        assertTrue(success.softDeleteFallbackPaths.isEmpty())
        coVerify(exactly = 0) { strategy.deleteFile(path) }
    }

    @Test
    fun `an own file the trash folder cannot take by rename goes to Android's trash`() {
        coEvery { strategy.writeFile(any(), any()) } returns Result.success(Unit)
        coEvery { strategy.moveFile(any(), any()) } throws TrashRenameUnavailableException(path, "scoped storage")
        every { MediaStoreWriteConsent.moveToSystemTrash(any(), path) } returns true

        val success = softDelete() as FileOperationResult.Success

        assertEquals(listOf(path), success.systemTrashPaths)
        coVerify(exactly = 0) { strategy.deleteFile(path) }
    }

    @Test
    fun `a file neither trash takes stays`() {
        every { MediaStoreWriteConsent.moveToSystemTrash(any(), path) } returns false

        val result = softDelete()

        assertTrue(result is FileOperationResult.Failure)
        coVerify(exactly = 0) { strategy.deleteFile(path) }
    }

    @Test
    fun `another app's document in Download is neither deleted nor reported as deleted`() {
        val document = "/storage/emulated/0/Download/report.pdf"
        coEvery { strategy.writeFile(any(), any()) } returns Result.success(Unit)
        coEvery { strategy.moveFile(any(), any()) } throws TrashRenameUnavailableException(document, "scoped storage")
        // A document has no image, video or audio row, so Android's trash cannot take it either.
        every { MediaStoreWriteConsent.findMediaUri(any(), document) } returns null

        val result = softDelete(document)

        assertTrue(result is FileOperationResult.Failure)
        coVerify(exactly = 0) { strategy.deleteFile(document) }
    }

    private fun softDelete(target: String = path): FileOperationResult =
        runBlocking { handler.executeDelete(FileOperation.Delete(listOf(file(target)), softDelete = true)) }

    // A Windows host would turn every slash of the device path into a backslash.
    private fun file(target: String = path): File = object : File(target) {
        override fun getAbsolutePath(): String = target
        override fun getPath(): String = target
    }
}
