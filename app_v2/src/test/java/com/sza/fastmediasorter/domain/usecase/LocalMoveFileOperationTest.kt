package com.sza.fastmediasorter.domain.usecase

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.sza.fastmediasorter.data.transfer.openSyncedOutputStream
import com.sza.fastmediasorter.utils.SafHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * JVM coverage for [LocalMoveFileOperation]. Plain-filesystem branches, plus the SAF-source to
 * file-destination and the SAF-tree-destination branches with Uri and SafHelper mocked.
 * Under the unit-test runtime Build.VERSION.SDK_INT is 0, so the
 * shared-storage MediaStore delete path is never taken; moves fall back to File.delete().
 */
class LocalMoveFileOperationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val context = mockk<Context>()
    private val scanned = mutableListOf<String>()
    private val mediaStoreDeleted = mutableListOf<String>()
    private lateinit var op: LocalMoveFileOperation
    private lateinit var treeResolver: ContentResolver
    private lateinit var pendingDoc: DocumentFile
    private lateinit var pendingUri: Uri

    @Before
    fun setup() {
        every { context.getString(any(), *anyVararg()) } returns "all move failed"
        op = LocalMoveFileOperation(
            context = context,
            scanNewFile = { scanned.add(it) },
            deleteViaMediaStore = { path -> mediaStoreDeleted.add(path); true },
            isSharedStorage = { false },
        )
    }

    private fun move(sources: List<File>, dest: File, overwrite: Boolean = false) =
        FileOperation.Move(sources = sources, destination = dest, overwrite = overwrite)

    @Test
    fun `moves file via rename and removes source`() = runTest {
        val src = tempFolder.newFolder("src")
        val dest = tempFolder.newFolder("dest")
        val a = File(src, "a.txt").apply { writeText("aaa") }

        val result = op.execute(move(listOf(a), dest))

        val success = result as FileOperationResult.Success
        assertEquals(1, success.processedCount)
        assertTrue(File(dest, "a.txt").exists())
        assertFalse(a.exists())
        assertEquals(1, scanned.size)
    }

    @Test
    fun `existing destination without overwrite is skipped and source kept`() = runTest {
        val src = tempFolder.newFolder("src")
        val dest = tempFolder.newFolder("dest")
        val a = File(src, "a.txt").apply { writeText("new") }
        File(dest, "a.txt").apply { writeText("old") }

        val result = op.execute(move(listOf(a), dest, overwrite = false))

        val success = result as FileOperationResult.Success
        assertEquals(0, success.processedCount)
        assertEquals(1, success.skippedCount)
        assertTrue(a.exists())
        assertEquals("old", File(dest, "a.txt").readText())
    }

    @Test
    fun `missing source produces total failure`() = runTest {
        val src = tempFolder.newFolder("src")
        val dest = tempFolder.newFolder("dest")

        val result = op.execute(move(listOf(File(src, "ghost.txt")), dest))

        assertTrue(result is FileOperationResult.Failure)
    }

    @Test
    fun `partial success when one source missing`() = runTest {
        val src = tempFolder.newFolder("src")
        val dest = tempFolder.newFolder("dest")
        val ok = File(src, "ok.txt").apply { writeText("x") }
        val missing = File(src, "ghost.txt")

        val result = op.execute(move(listOf(ok, missing), dest))

        val partial = result as FileOperationResult.PartialSuccess
        assertEquals(1, partial.processedCount)
        assertEquals(1, partial.failedCount)
        assertTrue(File(dest, "ok.txt").exists())
    }

    @Test
    fun `move keeps content intact`() = runTest {
        val src = tempFolder.newFolder("src")
        val dest = tempFolder.newFolder("dest")
        val a = File(src, "data.bin").apply { writeBytes(byteArrayOf(1, 2, 3, 4, 5)) }

        op.execute(move(listOf(a), dest))

        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), File(dest, "data.bin").readBytes())
    }

    @Test
    fun `SAF source whose delete fails is an error, not a move`() = runTest {
        val dest = tempFolder.newFolder("dest")
        val resolver = mockk<ContentResolver>()
        every { context.contentResolver } returns resolver
        every { resolver.openInputStream(any()) } answers { ByteArrayInputStream(byteArrayOf(7, 8, 9)) }
        mockUriAndSaf()
        every { SafHelper.deleteContentUri(any(), any(), any()) } returns false

        val result = op.execute(move(listOf(safSource("a.txt")), dest))

        assertTrue(result is FileOperationResult.Failure)
        assertArrayEquals(byteArrayOf(7, 8, 9), File(dest, "a.txt").readBytes())
    }

    @Test
    fun `SAF source that cannot be opened leaves nothing in the destination folder`() = runTest {
        val dest = tempFolder.newFolder("dest")
        val resolver = mockk<ContentResolver>()
        every { context.contentResolver } returns resolver
        every { resolver.openInputStream(any()) } returns null
        mockUriAndSaf()

        val result = op.execute(move(listOf(safSource("a.txt")), dest))

        assertTrue(result is FileOperationResult.Failure)
        assertTrue(dest.list().orEmpty().isEmpty())
        verify(exactly = 0) { SafHelper.deleteContentUri(any(), any(), any()) }
    }

    @Test
    fun `SAF source that breaks midway leaves neither the final name nor a temp file`() = runTest {
        val dest = tempFolder.newFolder("dest")
        val resolver = mockk<ContentResolver>()
        every { context.contentResolver } returns resolver
        every { resolver.openInputStream(any()) } answers { streamBreakingAfter(PARTIAL_BYTES) }
        mockUriAndSaf()

        val result = op.execute(move(listOf(safSource("a.txt")), dest))

        assertTrue(result is FileOperationResult.Failure)
        assertFalse(File(dest, "a.txt").exists())
        assertFalse(File(dest, "a.txt.temp_copy").exists())
        verify(exactly = 0) { SafHelper.deleteContentUri(any(), any(), any()) }
    }

    @Test
    fun `SAF tree destination is committed under its real name before the source is deleted`() = runTest {
        val src = tempFolder.newFolder("src")
        val a = File(src, "a.txt").apply { writeText("aaa") }
        val destination = mockTreeDestination()
        val written = ByteArrayOutputStream()
        every { treeResolver.openSyncedOutputStream(pendingUri, "w") } returns written

        val result = op.execute(move(listOf(a), destination))

        assertEquals(1, (result as FileOperationResult.Success).processedCount)
        assertEquals("aaa", written.toString())
        assertFalse(a.exists())
        verify { SafHelper.commitPendingChildFile(any(), TREE_URI, pendingDoc, "a.txt", false) }
        verify(exactly = 0) { pendingDoc.delete() }
    }

    @Test
    fun `failed write into a SAF tree removes the pending document and keeps the source`() = runTest {
        val src = tempFolder.newFolder("src")
        val a = File(src, "a.txt").apply { writeText("aaa") }
        val destination = mockTreeDestination()
        every { treeResolver.openSyncedOutputStream(pendingUri, "w") } returns object : OutputStream() {
            override fun write(b: Int) {
                throw IOException("disk full")
            }
        }

        val result = op.execute(move(listOf(a), destination))

        assertTrue(result is FileOperationResult.Failure)
        assertTrue(a.exists())
        verify { pendingDoc.delete() }
        verify(exactly = 0) { SafHelper.commitPendingChildFile(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `missing source creates no document in a SAF tree`() = runTest {
        val src = tempFolder.newFolder("src")
        val destination = mockTreeDestination()

        val result = op.execute(move(listOf(File(src, "ghost.txt")), destination))

        assertTrue(result is FileOperationResult.Failure)
        verify(exactly = 0) { SafHelper.createPendingChildFile(any(), any(), any()) }
        verify(exactly = 0) { SafHelper.getOrCreateWritableChildFile(any(), any(), any(), any(), any()) }
    }

    @After
    fun unmockSaf() {
        unmockkObject(SafHelper)
        unmockkStatic(Uri::class)
        unmockkStatic(SYNCED_STREAMS_CLASS)
    }

    private fun mockUriAndSaf() {
        mockkStatic(Uri::class)
        mockkObject(SafHelper)
        every { Uri.parse(any()) } returns mockk()
        every { Uri.decode(any()) } answers { firstArg() }
        every { SafHelper.deleteContentUri(any(), any(), any()) } returns true
    }

    // A mocked File: on Windows File("content://..") would rewrite the separators the operation
    // relies on to recognise a content Uri.
    private fun safSource(name: String): File {
        val source = mockk<File>(relaxed = true)
        every { source.path } returns "content://provider/doc/$name"
        every { source.absolutePath } returns "content://provider/doc/$name"
        every { source.name } returns name
        return source
    }

    // Sets treeResolver, pendingDoc and pendingUri for the test body and returns the mocked destination.
    private fun mockTreeDestination(): File {
        mockUriAndSaf()
        mockkStatic(SYNCED_STREAMS_CLASS)
        treeResolver = mockk()
        every { context.contentResolver } returns treeResolver
        pendingUri = mockk(relaxed = true)
        pendingDoc = mockk(relaxed = true)
        every { pendingDoc.uri } returns pendingUri
        val committed = mockk<DocumentFile>(relaxed = true)
        every { committed.uri } returns mockk<Uri>(relaxed = true)
        every { SafHelper.normalizeContentUri(any()) } returns TREE_URI
        every { SafHelper.findChildInTree(any(), any(), any()) } returns null
        every { SafHelper.createPendingChildFile(any(), TREE_URI, any()) } returns pendingDoc
        every { SafHelper.commitPendingChildFile(any(), any(), any(), any(), any()) } returns committed
        val destination = mockk<File>(relaxed = true)
        every { destination.path } returns TREE_URI
        every { destination.absolutePath } returns TREE_URI
        return destination
    }

    // Serves `bytes` bytes and then fails, the way a source deleted or unmounted mid-transfer does.
    private fun streamBreakingAfter(bytes: Int): InputStream = object : InputStream() {
        private var remaining = bytes

        override fun read(): Int {
            if (remaining <= 0) throw IOException("source vanished")
            remaining--
            return 1
        }
    }

    private fun assertArrayEquals(expected: ByteArray, actual: ByteArray) =
        org.junit.Assert.assertArrayEquals(expected, actual)

    private companion object {
        const val PARTIAL_BYTES = 100
        const val TREE_URI = "content://tree/dest"
        const val SYNCED_STREAMS_CLASS = "com.sza.fastmediasorter.data.transfer.SyncedOutputStreamsKt"
    }
}
