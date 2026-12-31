package com.sza.fastmediasorter.data.util

import com.sza.streams.catalog.PlaylistDuplicateKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** Replays USER-PLAYLIST section 11 item 3. */
class PlaylistDuplicateKeyTest {

    @Test
    fun `scheme and host case, the default port and the origin slash fold`() {
        assertSame("HTTP://EXAMPLE.test:80", "http://example.test/")
        assertSame("HTTPS://Example.Test:443?q", "https://example.test/?q")
        assertSame("RTSP://Example.test:554/live", "rtsp://example.test/live")
        assertSame("  http://example.test/live  ", "http://example.test/live")
        assertSame("HTTP://[FE80::1]:80/a", "http://[fe80::1]/a")
    }

    @Test
    fun `every other difference stays distinct`() {
        assertDistinct("https://example.test/", "http://example.test/")
        assertDistinct("http://example.test/live", "http://example.test/live/")
        assertDistinct("http://example.test/Live", "http://example.test/live")
        assertDistinct("http://example.test/?a=1&b=2", "http://example.test/?b=2&a=1")
        assertDistinct("http://example.test/?a=x", "http://example.test/?a=X")
        assertDistinct("http://example.test/#one", "http://example.test/#two")
        assertDistinct("http://example.test/", "http://example.test/?")
        assertDistinct("http://User@example.test/", "http://user@example.test/")
        assertDistinct("http://u:p@example.test/", "http://example.test/")
        assertDistinct("http://example.test:8080/", "http://example.test/")
        assertDistinct("rtsp://example.test", "rtsp://example.test/")
    }

    @Test
    fun `a value without a scheme and host keeps its trimmed spelling`() {
        assertEquals("Not An Address/", PlaylistDuplicateKey.of(" Not An Address/ "))
        assertEquals("HTTP:///no-host/", PlaylistDuplicateKey.of("HTTP:///no-host/"))
    }

    private fun assertSame(first: String, second: String) =
        assertEquals(PlaylistDuplicateKey.of(first), PlaylistDuplicateKey.of(second))

    private fun assertDistinct(first: String, second: String) =
        assertNotEquals(PlaylistDuplicateKey.of(first), PlaylistDuplicateKey.of(second))
}
