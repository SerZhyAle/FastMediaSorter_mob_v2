package com.sza.fastmediasorter.data.remote.sftp.server

import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.FileNotFoundException
import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributes

/**
 * What the served folder costs in provider queries. The provider is a fake `ContentResolver` that records
 * every uri it is asked for; Robolectric because uri building and `MatrixCursor` are framework code.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SafTreeServerNodeTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class Doc(
        val name: String,
        val id: String = name,
        val mimeType: String = "image/jpeg",
        val size: Long? = 10L,
        val flags: Int = Document.FLAG_SUPPORTS_WRITE,
    )

    private val resolver: ContentResolver = mockk()
    private val context: Context = mockk()
    private val folders = mutableMapOf<String, List<Doc>>()

    // Kotlin nests block comments, so the children marker (folder id, slash, star) cannot be spelled out in KDoc.
    /** One entry per provider query: a document id, or a folder id followed by slash-star for its children. */
    private val queried = mutableListOf<String>()
    private var withheldColumn: String? = null
    private var grant = PackageManager.PERMISSION_GRANTED
    private var nowMs = 0L

    private val rootUri: Uri = DocumentsContract.buildDocumentUriUsingTree(
        Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM"),
        ROOT,
    )

    @Before
    fun setUp() {
        folders[ROOT] = listOf(directory("Camera", CAMERA))
        folders[CAMERA] = photos(3)
        every { context.contentResolver } returns resolver
        every { context.checkCallingOrSelfUriPermission(any(), any()) } answers { grant }
        every { resolver.query(any(), any(), any(), any(), any()) } answers {
            answer(firstArg(), secondArg())
        }
    }

    private fun answer(uri: Uri, projection: Array<String>): Cursor? {
        val segments = uri.pathSegments
        val docs = if (segments.last() == "children") {
            val folder = segments[segments.lastIndex - 1]
            queried += "$folder/*"
            folders[folder]
        } else {
            queried += segments.last()
            (folders.values.flatten() + directory("DCIM", ROOT)).filter { it.id == segments.last() }
        }
        val columns = projection.filter { it != withheldColumn }.toTypedArray()
        return docs?.let { rows ->
            MatrixCursor(columns).apply { rows.forEach { doc -> addRow(columns.map { valueOf(doc, it) }) } }
        }
    }

    private fun valueOf(doc: Doc, column: String): Any? = when (column) {
        Document.COLUMN_DOCUMENT_ID -> doc.id
        Document.COLUMN_DISPLAY_NAME -> doc.name
        Document.COLUMN_MIME_TYPE -> doc.mimeType
        Document.COLUMN_SIZE -> doc.size
        Document.COLUMN_LAST_MODIFIED -> MODIFIED_MS
        Document.COLUMN_FLAGS -> doc.flags
        else -> null
    }

    private fun directory(name: String, id: String) =
        Doc(name, id, Document.MIME_TYPE_DIR, size = null, flags = Document.FLAG_DIR_SUPPORTS_CREATE)

    private fun photos(count: Int) = (1..count).map { Doc("IMG_$it.jpg") }

    private fun rootNode() = SafTreeServerNode(SafDocumentTree(context, rootUri, SafListingCache { nowMs }))

    private fun SftpServerNode.camera(): SftpServerNode = checkNotNull(findChild("Camera"))

    private fun queriesToList(count: Int): List<String> {
        folders[CAMERA] = photos(count)
        queried.clear()
        val fileSystem = SftpSafFileSystem(SftpSafFileSystemProvider(SafPathResolver(listOf(rootNode()))))
        val entries = Files.newDirectoryStream(fileSystem.getPath("/DCIM/Camera")).use { it.toList() }
        entries.forEach { entry ->
            val attributes = Files.readAttributes(entry, PosixFileAttributes::class.java)
            assertTrue(attributes.isRegularFile)
            assertEquals(10L, attributes.size())
            assertEquals(MODIFIED_MS, attributes.lastModifiedTime().toMillis())
            assertNotNull(Files.readAttributes(entry, "posix:*")["permissions"])
        }
        assertEquals(count, entries.size)
        return queried.toList()
    }

    @Test
    fun `a folder lists with the same three queries whether it holds 3 files or 300`() {
        val expected = listOf(ROOT, "$ROOT/*", "$CAMERA/*")
        assertEquals(expected, queriesToList(3))
        assertEquals(expected, queriesToList(300))
    }

    @Test
    fun `a file looked up after its folder was listed costs no query`() {
        val root = rootNode()
        root.camera().listChildren()
        queried.clear()

        assertEquals(10L, root.camera().findChild("IMG_2.jpg")?.length)

        assertEquals(emptyList<String>(), queried)
    }

    @Test
    fun `a name missing from a recent listing is asked for once more`() {
        val root = rootNode()
        root.camera().listChildren()
        folders[CAMERA] = photos(4)
        queried.clear()

        assertNotNull(root.camera().findChild("IMG_4.jpg"))

        assertEquals(listOf("$CAMERA/*"), queried)
    }

    @Test
    fun `a listing stops answering once it is too old`() {
        val root = rootNode()
        root.camera().listChildren()
        folders[CAMERA] = listOf(Doc("IMG_1.jpg", size = 77L))
        assertEquals(10L, root.camera().findChild("IMG_1.jpg")?.length)

        nowMs += SafListingCache.TTL_MS

        assertEquals(77L, root.camera().findChild("IMG_1.jpg")?.length)
    }

    @Test
    fun `listing a folder again never repeats the remembered answer`() {
        val camera = rootNode().camera()
        camera.listChildren()
        folders[CAMERA] = photos(5)
        assertEquals(5, camera.listChildren().size)
    }

    @Test
    fun `a file being written shows its current size until the channel closes`() {
        val root = rootNode()
        val photo = checkNotNull(root.camera().findChild("IMG_1.jpg"))
        every { resolver.openFileDescriptor(any(), any()) } returns
            ParcelFileDescriptor.open(temp.newFile(), ParcelFileDescriptor.MODE_READ_WRITE)
        val size = { root.camera().findChild("IMG_1.jpg")?.length }

        val channel = photo.openChannel(SftpServerNode.ChannelMode.WRITE)
        folders[CAMERA] = listOf(Doc("IMG_1.jpg", size = 50L))
        assertEquals(50L, size())
        folders[CAMERA] = listOf(Doc("IMG_1.jpg", size = 90L))
        assertEquals(90L, size())
        channel.close()

        assertEquals(90L, size())
        queried.clear()
        assertEquals(90L, size())
        assertEquals(emptyList<String>(), queried)
    }

    @Test
    fun `write access needs both the grant and a writable document`() {
        folders[CAMERA] = listOf(Doc("rw.jpg"), Doc("ro.jpg", flags = 0), Doc("typeless", mimeType = ""))
        assertEquals(listOf(true, false, false), rootNode().camera().listChildren().map { it.canWrite })
        assertTrue(rootNode().camera().canWrite)

        grant = PackageManager.PERMISSION_DENIED
        assertFalse(rootNode().camera().listChildren().any { it.canWrite })
    }

    @Test
    fun `a column the provider leaves out reads as unknown`() {
        withheldColumn = Document.COLUMN_LAST_MODIFIED
        val photo = rootNode().camera().listChildren().first()
        assertEquals(0L, photo.lastModified)
        assertEquals(10L, photo.length)
    }

    @Test
    fun `a folder the provider cannot list is an error and not an empty folder`() {
        val camera = rootNode().camera()
        folders.remove(CAMERA)
        assertThrows(FileNotFoundException::class.java) { camera.listChildren() }
    }

    @Test
    fun `a tree whose grant is gone is not a directory`() {
        every { resolver.query(any(), any(), any(), any(), any()) } throws SecurityException("no grant")
        assertFalse(rootNode().isDirectory)
    }

    private companion object {
        const val ROOT = "primary:DCIM"
        const val CAMERA = "primary:DCIM/Camera"
        const val MODIFIED_MS = 1_700_000_000_000L
    }
}
