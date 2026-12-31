package com.sza.fastmediasorter.domain.usecase

import android.app.PendingIntent
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.util.image.MediaStoreWriteConsent
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** The two renames Android carries out itself: a document of a picked folder and another app's media file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalRenameThroughProvidersTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val op = LocalRenameFileOperation(context) { }
    private lateinit var provider: FakeProvider

    @Before
    fun setUp() {
        provider = Robolectric.buildContentProvider(FakeProvider::class.java).create(DOCUMENTS).get()
        mockkObject(MediaStoreWriteConsent)
    }

    @After
    fun tearDown() = unmockkObject(MediaStoreWriteConsent)

    @Test
    fun `a taken name in a picked folder is refused before the provider can number it`() {
        provider.documents += listOf("primary:Pics/a.jpg", "primary:Pics/b.jpg")

        val result = op.execute(FileOperation.Rename(document("primary:Pics/a.jpg"), "b.jpg"))

        assertEquals(R.string.file_already_exists, (result as FileOperationResult.Failure).errorRes)
        assertTrue(provider.renames.isEmpty())
    }

    @Test
    fun `a free name reaches the provider as it is`() {
        provider.documents += "primary:Pics/a.jpg"

        op.execute(FileOperation.Rename(document("primary:Pics/a.jpg"), "c.jpg"))

        assertEquals(listOf("c.jpg"), provider.renames)
    }

    @Test
    fun `a change of letter case goes through a temporary name`() {
        provider.documents += "primary:Pics/a.jpg"

        val result = op.execute(FileOperation.Rename(document("primary:Pics/a.jpg"), "A.jpg"))

        assertTrue(result is FileOperationResult.Success)
        assertEquals(2, provider.renames.size)
        assertTrue(provider.renames.first().let { it.startsWith("rename-") && it.endsWith(".jpg") })
        assertEquals("A.jpg", provider.renames.last())
    }

    @Test
    fun `a failed second step gives the old name back`() {
        provider.documents += "primary:Pics/a.jpg"
        provider.refused += "A.jpg"

        val result = op.execute(FileOperation.Rename(document("primary:Pics/a.jpg"), "A.jpg"))

        assertTrue(result is FileOperationResult.Failure)
        assertEquals("a.jpg", provider.renames.last())
        assertEquals(3, provider.renames.size)
    }

    @Test
    fun `a media file of another app asks for consent once and then gives up`() {
        val row = Uri.parse("content://$DOCUMENTS/video/7")
        every { MediaStoreWriteConsent.findMediaUri(any(), any()) } returns row
        every { MediaStoreWriteConsent.createWriteRequest(any(), any()) } returns mockk<PendingIntent>()
        every { MediaStoreWriteConsent.isWriteGranted(any(), any()) } returnsMany listOf(false, true)
        val foreign = mockk<File>()
        every { foreign.path } returns "/storage/emulated/0/Download/a.mp4"
        every { foreign.absolutePath } returns "/storage/emulated/0/Download/a.mp4"
        every { foreign.parent } returns "/storage/emulated/0/Download"
        every { foreign.name } returns "a.mp4"
        every { foreign.exists() } returns true
        every { foreign.renameTo(any()) } returns false

        val first = op.execute(FileOperation.Rename(foreign, "b.mp4"))
        val second = op.execute(FileOperation.Rename(foreign, "b.mp4"))

        assertTrue((first as FileOperationResult.PermissionRequired).grantOnly)
        assertEquals(listOf(row), first.fileUris)
        assertTrue(second is FileOperationResult.Failure)
    }

    @Test
    fun `both steps failing names the temporary file in the error`() {
        provider.documents += "primary:Pics/a.jpg"
        provider.refused += listOf("A.jpg", "a.jpg")

        val result = op.execute(FileOperation.Rename(document("primary:Pics/a.jpg"), "A.jpg"))

        val failure = result as FileOperationResult.Failure
        assertEquals(R.string.rename_left_temporary_name, failure.errorRes)
        assertEquals(provider.renames.first(), failure.formatArgs.single())
    }

    @Test
    fun `a change of letter case of a media file goes through a temporary name in MediaStore`() {
        val foreign = writableForeignVideo(storedAs = "/storage/emulated/0/Download/A.mp4")

        val result = op.execute(FileOperation.Rename(foreign, "A.mp4"))

        assertTrue(result is FileOperationResult.Success)
        assertEquals(2, provider.updates.size)
        assertEquals("A.mp4", provider.updates.last())
    }

    @Test
    fun `a media rename reports the name MediaStore really gave`() {
        val stored = "/storage/emulated/0/Download/a.webm.mp4"
        val foreign = writableForeignVideo(storedAs = stored)

        val result = op.execute(FileOperation.Rename(foreign, "a.webm"))

        assertEquals(listOf(stored), (result as FileOperationResult.Success).copiedFilePaths)
    }

    private fun writableForeignVideo(storedAs: String): File {
        every { MediaStoreWriteConsent.findMediaUri(any(), any()) } returns Uri.parse("content://$DOCUMENTS/video/7")
        provider.writable = true
        provider.dataPath = storedAs
        return mockk<File> {
            every { path } returns "/storage/emulated/0/Download/a.mp4"
            every { absolutePath } returns "/storage/emulated/0/Download/a.mp4"
            every { parent } returns "/storage/emulated/0/Download"
            every { parentFile } returns File("/storage/emulated/0/Download")
            every { name } returns "a.mp4"
            every { exists() } returns true
            every { renameTo(any()) } returns false
        }
    }

    private fun document(id: String): File {
        val tree = DocumentsContract.buildTreeDocumentUri(DOCUMENTS, "primary:Pics")
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id).toString()
        return object : File(uri) {
            override fun getPath(): String = uri
        }
    }

    class FakeProvider : ContentProvider() {
        val documents = mutableListOf<String>()
        val renames = mutableListOf<String>()
        val refused = mutableSetOf<String>()
        val updates = mutableListOf<String?>()
        var writable = false
        var dataPath: String? = null

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val column = projection?.firstOrNull() ?: DocumentsContract.Document.COLUMN_DOCUMENT_ID
            if (column == MediaStore.MediaColumns.DATA) {
                return MatrixCursor(arrayOf(column)).apply { dataPath?.let { addRow(arrayOf(it)) } }
            }
            val id = DocumentsContract.getDocumentId(uri)
            val isName = column == DocumentsContract.Document.COLUMN_DISPLAY_NAME
            return MatrixCursor(arrayOf(column)).apply {
                if (id in documents) addRow(arrayOf(if (isName) id.substringAfterLast('/') else id))
            }
        }

        override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
            val name = extras?.getString(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            name?.let(renames::add)
            check(name !in refused) { "refused" }
            return Bundle()
        }

        override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?): Int {
            if (!writable) throw SecurityException("not the owner")
            updates.add(values?.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))
            return 1
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    private companion object {
        const val DOCUMENTS = "com.android.externalstorage.documents"
    }
}
