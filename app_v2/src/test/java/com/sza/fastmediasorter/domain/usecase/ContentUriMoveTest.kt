package com.sza.fastmediasorter.domain.usecase

import android.app.PendingIntent
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.util.image.MediaStoreWriteConsent
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** A move off another app's content URI either takes the original along or leaves no copy. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ContentUriMoveTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val useCase = mockk<FileOperationUseCase>()
    private var questions = 0

    @Before
    fun setUp() {
        mockkObject(MediaStoreWriteConsent)
        every { MediaStoreWriteConsent.removalRequest(any(), any(), any()) } returns mockk<PendingIntent>()
    }

    @After
    fun tearDown() = unmockkObject(MediaStoreWriteConsent)

    @Test
    fun `a provider that will not delete leaves no copy and says so`() {
        provider(OTHER).refusal = UnsupportedOperationException("read only")
        val copy = copied()

        val result = move("content://$OTHER/file/7", granted = true)

        assertEquals(R.string.move_source_not_deleted, (result as FileOperationResult.Failure).errorRes)
        assertFalse(copy.exists())
        assertEquals(0, questions)
    }

    @Test
    fun `a no to Android's question removes the copy`() {
        provider(MEDIA).refusal = SecurityException("not the owner")
        val copy = copied()

        val result = move("content://$MEDIA/external/images/media/7", granted = false)

        assertTrue(result is FileOperationResult.Failure)
        assertFalse(copy.exists())
        assertEquals(1, questions)
        verify { MediaStoreWriteConsent.removalRequest(any(), any(), false) }
    }

    @Test
    fun `a yes to Android's question completes the move`() {
        provider(MEDIA).refusal = SecurityException("not the owner")
        val copy = copied()

        val result = move("content://$MEDIA/external/images/media/7", granted = true)

        assertTrue(result is FileOperationResult.Success)
        assertTrue(copy.exists())
        assertEquals(1, questions)
    }

    private fun provider(authority: String): RefusingProvider =
        Robolectric.buildContentProvider(RefusingProvider::class.java).create(authority).get()

    // Stands for the file the copy step writes into the target folder.
    private fun copied(): File {
        val copy = folder.newFile("photo.jpg").apply { writeText("copy") }
        coEvery { useCase.execute(any(), any()) } returns FileOperationResult.Success(
            1,
            FileOperation.Delete(emptyList()),
            listOf(copy.absolutePath),
        )
        return copy
    }

    private fun move(address: String, granted: Boolean): FileOperationResult = runBlocking {
        shadowOf(context.contentResolver).registerInputStream(Uri.parse(address), "original".byteInputStream())
        val source = object : File(address) {
            override fun getPath(): String = address
        }
        val operation = FileOperation.Move(listOf(source), folder.root, overwrite = false)
        useCase.moveContentSource(context, operation) {
            questions++
            granted
        }
    }

    class RefusingProvider : ContentProvider() {
        var refusal: RuntimeException? = null

        override fun onCreate(): Boolean = true

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            refusal?.let { throw it } ?: 1

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?): Int = 0
    }

    private companion object {
        const val MEDIA = "media"
        const val OTHER = "com.example.files"
    }
}
