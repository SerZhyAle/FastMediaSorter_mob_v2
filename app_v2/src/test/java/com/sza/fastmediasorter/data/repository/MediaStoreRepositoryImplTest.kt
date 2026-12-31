package com.sza.fastmediasorter.data.repository

import android.content.ContentResolver
import android.content.Context
import android.database.MatrixCursor
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.sza.fastmediasorter.core.util.PermissionHelper
import com.sza.fastmediasorter.domain.model.MediaType
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * S3960: a non-recursive folder listing asks MediaStore for direct children only, instead of pulling
 * every descendant row of the folder and dropping the nested ones in memory.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaStoreRepositoryImplTest {

    private val selection = slot<String>()
    private val selectionArgs = slot<Array<String>>()

    // The mock Context answers only the resolver; the permission rule is judged by its own test.
    @Before
    fun grantStoragePermission() {
        mockkObject(PermissionHelper)
        every { PermissionHelper.hasStoragePermission(any()) } returns true
    }

    @After
    fun releasePermissionStub() {
        unmockkObject(PermissionHelper)
    }

    private fun repositoryReturning(vararg rows: Map<String, Any?>): MediaStoreRepositoryImpl {
        val resolver = mockk<ContentResolver>()
        every {
            resolver.query(any(), any(), capture(selection), capture(selectionArgs), any())
        } answers {
            val columns = secondArg<Array<String>>()
            MatrixCursor(columns).apply { rows.forEach { row -> addRow(columns.map { row[it] }) } }
        }
        val context = mockk<Context> { every { contentResolver } returns resolver }
        return MediaStoreRepositoryImpl(context)
    }

    private fun imageRow(id: Long, path: String): Map<String, Any?> = mapOf(
        MediaStore.Files.FileColumns._ID to id,
        MediaStore.Files.FileColumns.DATA to path,
        MediaStore.Files.FileColumns.DISPLAY_NAME to path.substringAfterLast('/'),
        MediaStore.Files.FileColumns.SIZE to 10L,
        MediaStore.Files.FileColumns.DATE_MODIFIED to 1_700_000_000L,
        MediaStore.Files.FileColumns.MIME_TYPE to "image/jpeg",
        MediaStore.Files.FileColumns.MEDIA_TYPE to MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE,
    )

    @Test
    fun `a non-recursive listing excludes nested rows in the query itself`() = runTest {
        val repository = repositoryReturning(imageRow(1L, "/sdcard/DCIM/a.jpg"))

        val files = repository.getFilesInFolder(
            "/sdcard/DCIM",
            setOf(MediaType.IMAGE),
            recursive = false,
            showHiddenFiles = false,
        )

        assertEquals(listOf("/sdcard/DCIM/a.jpg"), files.map { it.path })
        assertTrue(selection.captured.contains("NOT LIKE"))
        assertArrayEquals(arrayOf("/sdcard/DCIM/%", "/sdcard/DCIM/%/%"), selectionArgs.captured)
    }

    @Test
    fun `a standard-folder count takes visible direct children only`() {
        val resolver = mockk<ContentResolver>()
        every {
            resolver.query(any(), any(), capture(selection), capture(selectionArgs), any())
        } answers {
            val columns = secondArg<Array<String>>()
            MatrixCursor(columns).apply {
                listOf(
                    imageRow(1L, "/sdcard/DCIM/a.jpg"),
                    imageRow(2L, "/sdcard/DCIM/.hidden.jpg"),
                    imageRow(3L, "/sdcard/DCIM/Camera/b.jpg"),
                    imageRow(4L, "/sdcard/DCIM/c.txt") + (MediaStore.Files.FileColumns.MEDIA_TYPE to 0),
                ).forEach { row -> addRow(columns.map { row[it] }) }
            }
        }

        val (count, types) = countMediaStoreDirectChildren(
            resolver = resolver,
            folderPath = "/sdcard/DCIM",
            allowedTypes = setOf(MediaType.IMAGE),
            isTrashPath = { false },
            resolveType = { _, _, mediaType -> if (mediaType == 1) MediaType.IMAGE else MediaType.TEXT },
        )

        assertEquals(1, count)
        assertEquals(setOf(MediaType.IMAGE), types)
        assertArrayEquals(arrayOf("/sdcard/DCIM/%", "/sdcard/DCIM/%/%"), selectionArgs.captured)
    }

    @Test
    fun `a recursive listing keeps every descendant`() = runTest {
        val repository = repositoryReturning(
            imageRow(1L, "/sdcard/DCIM/a.jpg"),
            imageRow(2L, "/sdcard/DCIM/Camera/b.jpg"),
        )

        val files = repository.getFilesInFolder(
            "/sdcard/DCIM/",
            setOf(MediaType.IMAGE),
            recursive = true,
            showHiddenFiles = false,
        )

        assertEquals(2, files.size)
        assertFalse(selection.captured.contains("NOT LIKE"))
        assertArrayEquals(arrayOf("/sdcard/DCIM/%"), selectionArgs.captured)
    }

    private fun fileRow(
        id: Long,
        path: String,
        mime: String? = null,
        mediaType: Int = MediaStore.Files.FileColumns.MEDIA_TYPE_NONE,
    ): Map<String, Any?> = mapOf(
        MediaStore.Files.FileColumns._ID to id,
        MediaStore.Files.FileColumns.DATA to path,
        MediaStore.Files.FileColumns.DISPLAY_NAME to File(path).name,
        MediaStore.Files.FileColumns.SIZE to 0L,
        MediaStore.Files.FileColumns.DATE_MODIFIED to 1_700_000_000L,
        MediaStore.Files.FileColumns.MIME_TYPE to mime,
        MediaStore.Files.FileColumns.MEDIA_TYPE to mediaType,
    )

    @Test
    fun `all-files recursive listing excludes directory rows on disk and directory mime rows`() = runTest {
        val root = kotlin.io.path.createTempDirectory("fms-6037-ms").toFile()
        val subDir = File(root, "grid_names").apply { mkdirs() }
        val realFile = File(subDir, "note.txt").apply { writeText("hello") }
        try {
            val repository = repositoryReturning(
                fileRow(1L, subDir.absolutePath, mime = null),
                fileRow(2L, File(root, "mime_dir").absolutePath, mime = DocumentsContract.Document.MIME_TYPE_DIR),
                fileRow(3L, realFile.absolutePath, mime = "text/plain"),
            )

            val files = repository.getFilesInFolder(
                folderPath = root.absolutePath,
                allowedTypes = MediaType.entries.toSet(),
                recursive = true,
                showHiddenFiles = false,
            )

            assertEquals(listOf(realFile.absolutePath), files.map { it.path })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `all-files getAllFilesByTypes excludes directory rows`() = runTest {
        val root = kotlin.io.path.createTempDirectory("fms-6037-all").toFile()
        val subDir = File(root, "empty_root").apply { mkdirs() }
        val realFile = File(root, "readme").apply { writeText("data") }
        try {
            val rows = listOf(
                fileRow(1L, subDir.absolutePath, mime = null),
                fileRow(2L, File(root, "mime_dir").absolutePath, mime = DocumentsContract.Document.MIME_TYPE_DIR),
                fileRow(3L, realFile.absolutePath, mime = null),
            )
            val resolver = mockk<ContentResolver>()
            every {
                resolver.query(any(), any(), any<Bundle>(), any())
            } answers {
                val columns = secondArg<Array<String>>()
                MatrixCursor(columns).apply { rows.forEach { row -> addRow(columns.map { row[it] }) } }
            }
            val context = mockk<Context> { every { contentResolver } returns resolver }
            val repository = MediaStoreRepositoryImpl(context)

            val files = repository.getAllFilesByTypes(
                allowedTypes = MediaType.entries.toSet(),
                limit = 100,
                showHiddenFiles = false,
            )

            assertEquals(listOf(realFile.absolutePath), files.map { it.path })
        } finally {
            root.deleteRecursively()
        }
    }
}
