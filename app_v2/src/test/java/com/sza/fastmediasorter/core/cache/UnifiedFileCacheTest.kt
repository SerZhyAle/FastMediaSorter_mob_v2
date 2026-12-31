package com.sza.fastmediasorter.core.cache

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UnifiedFileCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var cache: UnifiedFileCache

    @Before
    fun setUp() {
        val context = mockk<Context>()
        every { context.cacheDir } returns tempFolder.root
        cache = UnifiedFileCache(context)
    }

    @Test
    fun `getCachedFile returns null without deleting active staging file`() {
        val stagingFile = cache.createStagingFile(SAMPLE_PATH, EXPECTED_SIZE)
        stagingFile.writeBytes(PARTIAL_PAYLOAD)

        val cached = cache.getCachedFile(SAMPLE_PATH, EXPECTED_SIZE)

        assertNull(cached)
        assertTrue(stagingFile.exists())
        assertArrayEquals(PARTIAL_PAYLOAD, stagingFile.readBytes())
    }

    @Test
    fun `commitStagingFile promotes file so getCachedFile hits and staging file is gone`() {
        val payload = ByteArray(EXPECTED_SIZE.toInt()) { it.toByte() }
        val stagingFile = cache.createStagingFile(SAMPLE_PATH, EXPECTED_SIZE)
        stagingFile.writeBytes(payload)

        val committed = cache.commitStagingFile(SAMPLE_PATH, EXPECTED_SIZE, stagingFile)
        val hit = cache.getCachedFile(SAMPLE_PATH, EXPECTED_SIZE)

        assertFalse(stagingFile.exists())
        assertNotNull(hit)
        assertEquals(committed.absolutePath, hit?.absolutePath)
        assertArrayEquals(payload, hit?.readBytes())
    }

    @Test
    fun `concurrent staging files for same key use distinct paths and commit cleanly`() {
        val payload = ByteArray(EXPECTED_SIZE.toInt()) { it.toByte() }
        val firstStaging = cache.createStagingFile(SAMPLE_PATH, EXPECTED_SIZE)
        val secondStaging = cache.createStagingFile(SAMPLE_PATH, EXPECTED_SIZE)
        assertNotEquals(firstStaging.absolutePath, secondStaging.absolutePath)

        firstStaging.writeBytes(payload)
        secondStaging.writeBytes(payload)

        val firstCommitted = cache.commitStagingFile(SAMPLE_PATH, EXPECTED_SIZE, firstStaging)
        val secondCommitted = cache.commitStagingFile(SAMPLE_PATH, EXPECTED_SIZE, secondStaging)

        assertEquals(firstCommitted.absolutePath, secondCommitted.absolutePath)
        assertFalse(firstStaging.exists())
        assertFalse(secondStaging.exists())
        assertNotNull(cache.getCachedFile(SAMPLE_PATH, EXPECTED_SIZE))
    }

    private companion object {
        const val SAMPLE_PATH = "sftp://192.168.1.110:61422/apeflac/A1 - One of These Days.flac"
        const val EXPECTED_SIZE = 128L
        val PARTIAL_PAYLOAD = byteArrayOf(1, 2, 3, 4)
    }
}
