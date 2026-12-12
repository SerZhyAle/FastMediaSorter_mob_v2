package com.sza.fastmediasorter.data.remote.sftp.server

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** When a folder listing may be reused, and when a change must keep it from being reused. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SafListingCacheTest {

    private var nowMs = 0L
    private val cache = SafListingCache { nowMs }
    private val folder = uri("folder")
    private val rows = listOf(SafDocumentRow("id", "a.jpg", false, 1L, 1L, true))

    private fun uri(name: String): Uri = Uri.parse("content://provider/$name")

    @Test
    fun `a listing is recalled until it expires`() {
        cache.refresh(folder) { rows }
        nowMs = SafListingCache.TTL_MS - 1
        assertEquals(rows, cache.recall(folder))
        nowMs = SafListingCache.TTL_MS
        assertNull(cache.recall(folder))
    }

    @Test
    fun `a query overtaken by a change is returned but not kept`() {
        val returned = cache.refresh(folder) {
            cache.forget(folder)
            rows
        }
        assertEquals(rows, returned)
        assertNull(cache.recall(folder))
    }

    @Test
    fun `a folder is not kept until its last writer is done`() {
        cache.writeStarted(folder)
        cache.writeStarted(folder)
        cache.writeEnded(folder)
        cache.refresh(folder) { rows }
        assertNull(cache.recall(folder))

        cache.writeEnded(folder)
        cache.refresh(folder) { rows }
        assertEquals(rows, cache.recall(folder))
    }

    @Test
    fun `a writer in one folder leaves the others usable`() {
        cache.writeStarted(uri("uploads"))
        cache.refresh(folder) { rows }
        assertEquals(rows, cache.recall(folder))
    }

    @Test
    fun `the oldest listing gives way when there are too many`() {
        cache.refresh(folder) { rows }
        repeat(SafListingCache.MAX_LISTINGS) { index -> cache.refresh(uri("other$index")) { rows } }
        assertNull(cache.recall(folder))
        assertEquals(rows, cache.recall(uri("other0")))
    }
}
