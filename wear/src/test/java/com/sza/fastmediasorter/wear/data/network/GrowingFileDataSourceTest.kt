package com.sza.fastmediasorter.wear.data.network

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import com.sza.fastmediasorter.wear.util.GrowingFile
import io.mockk.mockk
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import kotlin.concurrent.thread

/**
 * FMSAND-4490: what the player hears about a file that is still being copied - its real length at once, its bytes when
 * they come, and a break as an error. Each of the three answered wrongly ends the track early without a word.
 */
@OptIn(UnstableApi::class)
class GrowingFileDataSourceTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val content by lazy { GrowingFile(temporaryFolder.newFile()) }
    private val source by lazy { GrowingFileDataSource(content) }

    private fun arrive(vararg bytes: Byte) {
        content.file.appendBytes(bytes)
        content.append(bytes.size)
    }

    private fun openAt(position: Long): Long =
        source.open(DataSpec.Builder().setUri(mockk<Uri>()).setPosition(position).build())

    private fun readAll(): ByteArray {
        val heard = mutableListOf<Byte>()
        val buffer = ByteArray(BUFFER_BYTES)
        var count = source.read(buffer, 0, buffer.size)
        while (count != C.RESULT_END_OF_INPUT) {
            heard += buffer.take(count)
            count = source.read(buffer, 0, buffer.size)
        }
        return heard.toByteArray()
    }

    @Test
    fun `it reads on across the edge of the copy to the real end`() {
        content.opened(6)
        arrive(1, 2)
        assertEquals("the length is the server's, not the size on disk", 6L, openAt(0))

        val writer = thread {
            Thread.sleep(WRITER_DELAY_MS)
            arrive(3, 4, 5, 6)
            content.complete()
        }

        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), readAll())
        writer.join()
        source.close()
    }

    @Test
    fun `a seek past the copied part waits for its bytes`() {
        content.opened(6)
        arrive(1, 2)
        assertEquals(2L, openAt(4))

        val writer = thread {
            Thread.sleep(WRITER_DELAY_MS)
            arrive(3, 4, 5, 6)
        }

        assertArrayEquals(byteArrayOf(5, 6), readAll())
        writer.join()
        source.close()
    }

    @Test
    fun `a break is an error after the last byte that came`() {
        content.opened(6)
        arrive(1, 2)
        content.fail(IOException("link lost"))
        openAt(0)

        val buffer = ByteArray(BUFFER_BYTES)
        assertEquals(2, source.read(buffer, 0, buffer.size))
        val heard = assertThrows(IOException::class.java) { source.read(buffer, 0, buffer.size) }

        assertEquals("link lost", heard.message)
        source.close()
    }

    @Test
    fun `a position behind the end is refused`() {
        content.opened(6)

        assertThrows(IOException::class.java) { openAt(7) }

        source.close()
        assertTrue("the cache file is let go", content.file.delete())
    }

    private companion object {
        const val BUFFER_BYTES = 4
        const val WRITER_DELAY_MS = 50L
    }
}
