package com.sza.fastmediasorter.wear.util

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * FMSAND-4490: one spared file per call is not enough for a player that reads one track, writes it and fetches the
 * next, so files in use are pinned and the evictor takes the others.
 */
class MediaCacheEvictorPinTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val pinned = mutableListOf<File>()

    /** The set is shared by the process, so a pin left here would follow the next test class. */
    @After
    fun tearDown() = pinned.forEach(MediaCacheEvictor::unpin)

    @Test
    fun `a pinned file survives although it is the oldest`() {
        val playing = file("playing.mp3", age = 1).also(::pin)
        val old = file("old.mp3", age = 2)
        val written = file("written.mp3", age = 3)

        MediaCacheEvictor.evictOldestUntilUnderCap(temporaryFolder.root, keep = written, capBytes = CAP_BYTES)

        assertTrue("the playing file was evicted", playing.exists())
        assertFalse("the unused file had to go", old.exists())
        assertTrue(written.exists())
    }

    @Test
    fun `a file let go can be evicted again`() {
        val played = file("played.mp3", age = 1).also(::pin)
        val written = file("written.mp3", age = 2)
        file("other.mp3", age = 3)

        MediaCacheEvictor.unpin(played)
        MediaCacheEvictor.evictOldestUntilUnderCap(temporaryFolder.root, keep = written, capBytes = CAP_BYTES)

        assertFalse(played.exists())
    }

    private fun pin(file: File) {
        pinned += file
        MediaCacheEvictor.pin(file)
    }

    private fun file(name: String, age: Int): File = temporaryFolder.newFile(name).apply {
        writeBytes(ByteArray(FILE_BYTES))
        setLastModified(age * STAMP_STEP_MILLIS)
    }

    private companion object {
        /** Room for two of three files, so exactly one has to go. */
        const val CAP_BYTES = 1000L
        const val FILE_BYTES = 400
        const val STAMP_STEP_MILLIS = 1_000_000L
    }
}
