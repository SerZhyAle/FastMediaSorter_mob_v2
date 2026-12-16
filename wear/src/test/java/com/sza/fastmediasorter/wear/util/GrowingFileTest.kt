package com.sza.fastmediasorter.wear.util

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * FMSAND-4490: a reader of a running copy must never take "not here yet" for the end of the file, and must never take a
 * broken copy for a short one. Real threads, because the loader that reads this in the player is one.
 */
class GrowingFileTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun growing() = GrowingFile(temporaryFolder.newFile())

    @Test
    fun `the first bytes are enough to start`() = runBlocking {
        val file = growing()
        val start = async { file.awaitStart() }
        delay(SETTLE_MS)
        assertFalse("nothing arrived yet", start.isCompleted)

        file.opened(10)
        file.append(4)

        assertTrue(start.await())
        assertEquals(10L, file.awaitLength())
        assertEquals(3L, file.awaitAvailable(1))
    }

    @Test
    fun `a read past the copied part waits for the bytes`() = runBlocking {
        val file = growing()
        file.opened(10)
        file.append(4)

        val ahead = async(Dispatchers.IO) { file.awaitAvailable(6) }
        delay(SETTLE_MS)
        assertFalse("the bytes are not there yet", ahead.isCompleted)
        file.append(6)

        assertEquals(4L, ahead.await())
    }

    @Test
    fun `the end is the end only once the copy is whole`() = runBlocking {
        val file = growing()
        file.opened(null)
        file.append(5)

        val length = async(Dispatchers.IO) { file.awaitLength() }
        val end = async(Dispatchers.IO) { file.awaitAvailable(5) }
        delay(SETTLE_MS)
        assertFalse("no stated length means waiting for the copy", length.isCompleted)
        assertFalse("the last byte so far is not the end", end.isCompleted)
        file.complete()

        assertEquals(5L, length.await())
        assertEquals(0L, end.await())
    }

    @Test
    fun `fewer bytes than stated is a broken copy`() = runBlocking {
        val file = growing()
        file.opened(10)
        file.append(7)

        assertThrows(EOFException::class.java) { file.complete() }
        file.fail(IOException("link lost"))

        assertFalse(file.awaitEnd())
        assertEquals("bytes before the break are still read", 2L, file.awaitAvailable(5))
        val heard = assertThrows(IOException::class.java) { file.awaitAvailable(7) }
        assertEquals("link lost", heard.message)
    }

    @Test
    fun `a copy that broke before its first byte does not start`() = runBlocking {
        val file = growing()

        file.fail(IOException("refused"))

        assertFalse(file.awaitStart())
    }

    @Test
    fun `a cancel after the last byte leaves the file whole`() = runBlocking {
        val file = growing()
        file.opened(3)
        file.append(3)
        file.complete()

        file.fail(IOException("cancelled"))

        assertTrue(file.awaitEnd())
        assertEquals(3L, file.awaitAvailable(0))
    }

    @Test
    fun `an interrupt wakes a waiting reader`() {
        val file = growing()
        file.opened(10)
        val heard = AtomicReference<Throwable>()
        val reader = thread {
            heard.set(runCatching { file.awaitAvailable(0) }.exceptionOrNull())
        }

        Thread.sleep(SETTLE_MS)
        reader.interrupt()
        reader.join(JOIN_LIMIT_MS)

        assertTrue("got ${heard.get()}", heard.get() is InterruptedIOException)
    }

    private companion object {
        /** Long enough for another thread to reach its wait; a slower one only makes the check weaker, never red. */
        const val SETTLE_MS = 50L
        const val JOIN_LIMIT_MS = 5_000L
    }
}
