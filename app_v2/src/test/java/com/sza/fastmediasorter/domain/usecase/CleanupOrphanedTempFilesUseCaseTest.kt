package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import com.sza.fastmediasorter.data.cloud.CloudFileOperationHandler
import com.sza.fastmediasorter.data.cloud.CloudPathParser
import com.sza.fastmediasorter.data.network.SmbFileOperationHandler
import com.sza.fastmediasorter.utils.SafHelper
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CleanupOrphanedTempFilesUseCaseTest {

    private val context = mockk<Context>()
    private val smbHandler = mockk<SmbFileOperationHandler>()
    private val cloudHandler = mockk<CloudFileOperationHandler>()
    private val cloudPathParser = CloudPathParser()

    private lateinit var useCase: CleanupOrphanedTempFilesUseCase

    @Before
    fun setup() {
        mockkObject(SafHelper)
        useCase = CleanupOrphanedTempFilesUseCase(context, smbHandler, cloudHandler, cloudPathParser)
    }

    @After
    fun tearDown() {
        unmockkObject(SafHelper)
    }

    @Test
    fun `document tree deletes only the temp_copy documents`() = runTest {
        val orphan = document("x.jpg.temp_copy")
        val keep = document("keep.jpg")
        every { SafHelper.listChildFiles(context, TREE_URI) } returns listOf(orphan, keep)

        val result = useCase(TREE_URI)

        assertEquals(1, result.getOrThrow())
        verify(exactly = 1) { orphan.delete() }
        verify(exactly = 0) { keep.delete() }
        coVerify(exactly = 0) { smbHandler.listFiles(any()) }
    }

    @Test
    fun `document tree that cannot be listed returns zero`() = runTest {
        every { SafHelper.listChildFiles(context, TREE_URI) } returns null

        val result = useCase(TREE_URI)

        assertEquals(0, result.getOrThrow())
        coVerify(exactly = 0) { smbHandler.listFiles(any()) }
    }

    @Test
    fun `document tree counts only the deletes the provider accepted`() = runTest {
        val deleted = document("a.temp_copy")
        val refused = document("b.temp_copy", deletable = false)
        every { SafHelper.listChildFiles(context, TREE_URI) } returns listOf(deleted, refused)

        val result = useCase(TREE_URI)

        assertEquals(1, result.getOrThrow())
        verify(exactly = 1) { refused.delete() }
    }

    @Test
    fun `document tree listing failure propagates as Result failure`() = runTest {
        every { SafHelper.listChildFiles(context, TREE_URI) } throws SecurityException("grant revoked")

        val result = useCase(TREE_URI)

        assertTrue(result.isFailure)
        assertEquals("grant revoked", result.exceptionOrNull()?.message)
    }

    @Test
    fun `cloud path is skipped returning zero`() = runTest {
        val result = useCase("cloud://gdrive/folder")

        assertEquals(0, result.getOrThrow())
        coVerify(exactly = 0) { smbHandler.listFiles(any()) }
    }

    @Test
    fun `virtual path is skipped returning zero`() = runTest {
        val result = useCase("virtual://all_video")

        assertEquals(0, result.getOrThrow())
        coVerify(exactly = 0) { smbHandler.listFiles(any()) }
    }

    @Test
    fun `list failure propagates as Result failure`() = runTest {
        coEvery { smbHandler.listFiles(any()) } returns Result.failure(RuntimeException("listing failed"))

        val result = useCase("/local/dir")

        assertTrue(result.isFailure)
        assertEquals("listing failed", result.exceptionOrNull()?.message)
    }

    @Test
    fun `no temp files returns zero and deletes nothing`() = runTest {
        coEvery { smbHandler.listFiles(any()) } returns
            Result.success(listOf("/local/dir/a.jpg", "/local/dir/b.mp4"))

        val result = useCase("/local/dir")

        assertEquals(0, result.getOrThrow())
        coVerify(exactly = 0) { smbHandler.deleteFile(any()) }
    }

    @Test
    fun `temp files are filtered and deleted`() = runTest {
        coEvery { smbHandler.listFiles(any()) } returns Result.success(
            listOf(
                "/local/dir/keep.jpg",
                "/local/dir/x.jpg.temp_copy",
                "/local/dir/y.mp4.temp_copy",
            )
        )
        coEvery { smbHandler.deleteFile(any()) } returns Result.success(Unit)

        val result = useCase("/local/dir")

        assertEquals(2, result.getOrThrow())
        coVerify(exactly = 1) { smbHandler.deleteFile("/local/dir/x.jpg.temp_copy") }
        coVerify(exactly = 1) { smbHandler.deleteFile("/local/dir/y.mp4.temp_copy") }
        coVerify(exactly = 0) { smbHandler.deleteFile("/local/dir/keep.jpg") }
    }

    @Test
    fun `partial delete failure returns count of successful deletes`() = runTest {
        coEvery { smbHandler.listFiles(any()) } returns Result.success(
            listOf("/local/dir/a.temp_copy", "/local/dir/b.temp_copy")
        )
        coEvery { smbHandler.deleteFile("/local/dir/a.temp_copy") } returns Result.success(Unit)
        coEvery { smbHandler.deleteFile("/local/dir/b.temp_copy") } returns
            Result.failure(RuntimeException("locked"))

        val result = useCase("/local/dir")

        assertEquals(1, result.getOrThrow())
    }

    @Test
    fun `gdrive scheme dispatches to cloud handler`() = runTest {
        coEvery { cloudHandler.listFiles(any()) } returns Result.success(emptyList())

        val result = useCase("gdrive:/folder/path")

        assertEquals(0, result.getOrThrow())
        coVerify { cloudHandler.listFiles("gdrive:/folder/path") }
        coVerify(exactly = 0) { smbHandler.listFiles(any()) }
    }

    private fun document(name: String, deletable: Boolean = true): DocumentFile {
        val doc = mockk<DocumentFile>()
        every { doc.name } returns name
        every { doc.delete() } returns deletable
        return doc
    }

    private companion object {
        const val TREE_URI = "content://com.android.externalstorage.documents/tree/primary%3ADCIM"
    }
}
