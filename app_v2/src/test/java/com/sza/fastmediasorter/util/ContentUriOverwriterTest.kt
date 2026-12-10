package com.sza.fastmediasorter.util

import android.content.ContentResolver
import android.net.Uri
import com.sza.fastmediasorter.data.transfer.openSyncedOutputStream
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

/** S5124: a failed overwrite of a content URI leaves the old bytes in place or in the staged copy. */
class ContentUriOverwriterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val uri = mockk<Uri>()
    private val resolver = mockk<ContentResolver>()
    private val old = byteArrayOf(1, 2, 3)
    private val new = byteArrayOf(4, 5)

    @Before
    fun mockSyncedStreams() {
        mockkStatic(SYNCED_STREAMS_CLASS)
    }

    @After
    fun releaseSyncedStreams() {
        unmockkStatic(SYNCED_STREAMS_CLASS)
    }

    @Test
    fun `a successful overwrite writes the new bytes and drops the staged copy`() {
        val target = ByteArrayOutputStream()
        every { resolver.openInputStream(uri) } returns ByteArrayInputStream(old)
        every { resolver.openSyncedOutputStream(uri, "wt") } returns target
        val backups = tempFolder.newFolder()

        ContentUriOverwriter.overwrite(resolver, uri, new, backups)

        assertArrayEquals(new, target.toByteArray())
        assertEquals(0, backups.list().orEmpty().size)
    }

    @Test
    fun `a failed write restores the old bytes`() {
        val restored = ByteArrayOutputStream()
        every { resolver.openInputStream(uri) } returns ByteArrayInputStream(old)
        every { resolver.openSyncedOutputStream(uri, "wt") } returnsMany listOf(failingStream(), restored)
        val backups = tempFolder.newFolder()

        assertThrows(IOException::class.java) { ContentUriOverwriter.overwrite(resolver, uri, new, backups) }

        assertArrayEquals(old, restored.toByteArray())
        assertEquals(0, backups.list().orEmpty().size)
    }

    @Test
    fun `a failed restore keeps the staged copy`() {
        every { resolver.openInputStream(uri) } returns ByteArrayInputStream(old)
        every { resolver.openSyncedOutputStream(uri, "wt") } returnsMany listOf(failingStream(), failingStream())
        val backups = tempFolder.newFolder()

        assertThrows(IOException::class.java) { ContentUriOverwriter.overwrite(resolver, uri, new, backups) }

        assertArrayEquals(old, backups.listFiles().orEmpty().single().readBytes())
    }

    private fun failingStream(): OutputStream = object : OutputStream() {
        override fun write(b: Int) = throw IOException("disk full")
    }

    private companion object {
        const val SYNCED_STREAMS_CLASS = "com.sza.fastmediasorter.data.transfer.SyncedOutputStreamsKt"
    }
}
