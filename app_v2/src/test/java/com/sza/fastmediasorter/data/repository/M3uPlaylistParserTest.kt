package com.sza.fastmediasorter.data.repository

import com.sza.streams.catalog.M3uPlaylistParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import java.security.MessageDigest

/**
 * USER-PLAYLIST conformance of [M3uPlaylistParser] on the catalog's Extended M3U8 vectors. The
 * provenance check is named to run first, so a stale vendored copy fails before any row count misleads.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class M3uPlaylistParserTest {

    private val parser = M3uPlaylistParser()

    @Test
    fun `a00 the vendored vectors match their provenance record`() {
        val recorded = String(resource(PROVENANCE).readBytes(), Charsets.UTF_8).lineSequence()
            .map { it.trim().split(Regex("\\s+")) }
            .filter { it.size == PROVENANCE_ROW_FIELDS && it[0] == "sha256" }
            .associate { it[1] to it[2].lowercase() }
        assertEquals(VECTORS, recorded.keys)
        VECTORS.forEach { name ->
            val digest = MessageDigest.getInstance("SHA-256").digest(resource(name).readBytes())
            val actual = digest.joinToString("") { "%02x".format(it) }
            assertEquals("$name differs from PROVENANCE.txt - re-vendor it from the catalog", recorded[name], actual)
        }
    }

    @Test
    fun `b01 an HLS media manifest imports nothing`() {
        assertTrue(parser.parse(vector(HLS_MANIFEST)).isEmpty())
    }

    @Test
    fun `b02 m3u8 entry URLs and a title mentioning the tag import every row`() {
        val entries = parser.parse(vector(HLS_ENTRY))

        assertEquals(
            listOf(
                "https://example.com/news/index.m3u8",
                "https://example.com/sport/master.m3u8",
                "https://example.com/audio/live.mp3"
            ),
            entries.map { it.url }
        )
        assertEquals("Sport Live (mentions #EXT-X-VERSION in its title)", entries[1].title)
    }

    @Test
    fun `b03 the canonical extended playlist imports every row with its display name`() {
        val entries = parser.parse(vector(EXTENDED))

        assertEquals(
            listOf("Radio Paradise (Main Mix)", "Public News Stream", "Local Studio Camera"),
            entries.map { it.title }
        )
        assertEquals("https://example.com/news/live.m3u8", entries[1].url)
    }

    @Test
    fun `b04 the 0_15 rich attributes and headers vector imports all 3 entries with validation`() {
        val entries = parser.parse(vector(RICH_ATTRIBUTES_HEADERS))

        assertEquals(RICH_VECTOR_ENTRY_COUNT, entries.size)

        val first = entries[0]
        assertEquals("World News HD", first.title)
        assertEquals("https://cdn.example.test/news/master.m3u8", first.url)
        assertEquals("news.hd.01", first.tvgId)
        assertEquals("News, Live", first.groupTitle)
        assertEquals("StreamsPlayerTest/1.0 (Desktop)", first.httpUserAgent)
        assertEquals("https://portal.example.test/watch", first.httpReferrer)
        assertEquals(0, first.ignoredHeaderCount)

        val second = entries[1]
        assertEquals("Jazz Radio", second.title)
        assertEquals("https://cdn.example.test/jazz/stream.mp3", second.url)
        assertEquals("music.jazz", second.tvgId)
        assertEquals("Music", second.groupTitle)
        assertNull(second.httpUserAgent)
        assertEquals("https://music.example.test/player", second.httpReferrer)
        assertEquals(1, second.ignoredHeaderCount)

        val third = entries[2]
        assertEquals("Plain Fallback Station", third.title)
        assertEquals("https://cdn.example.test/plain/live.aac", third.url)
        assertNull(third.tvgId)
        assertNull(third.groupTitle)
        assertNull(third.httpUserAgent)
        assertNull(third.httpReferrer)
        assertEquals(0, third.ignoredHeaderCount)
    }

    @Test
    fun `c01 a comma inside a quoted attribute does not start the title`() {
        val text = "#EXTM3U\n#EXTINF:-1 group-title=\"Rock, Pop\",Station Name\nhttp://radio.example/one\n"

        assertEquals("Station Name", parser.parse(text).single().title)
    }

    @Test
    fun `c02 a missing or blank title falls back to the host`() {
        val text = "#EXTINF:-1 group-title=\"A, B\"\nhttp://radio.example/one\n" +
            "#EXTINF:-1,  \nhttp://tv.example:8080/x\n"

        assertEquals(listOf("radio.example", "tv.example"), parser.parse(text).map { it.title })
    }

    @Test
    fun `c03 an indented tag line still marks a manifest`() {
        assertTrue(parser.parse("#EXTM3U\n   #ext-x-targetduration:10\nsegment0.ts\n").isEmpty())
    }

    @Test
    fun `c04 a BOM header is skipped and host fallback excludes credentials and port`() {
        val text = "\uFEFF#EXTM3U\nhttps://user:password@radio.example:8443/live\n"
        val rows = parser.parse(text)
        assertEquals(1, rows.size)
        assertEquals("radio.example", rows.single().title)
    }

    @Test
    fun `c05 extinf attributes are case-insensitive, trimmed, and blank values become null`() {
        val text = "#EXTM3U\n" +
            "#extinf:-1 TVG-ID=\" ch.01 \" GROUP-TITLE=\"  Rock, Pop  \",Station\n" +
            "https://radio.example/one\n" +
            "#EXTINF:-1 tvg-id=\"  \" group-title=\"\",BlankAttrs\n" +
            "https://radio.example/two\n"

        val entries = parser.parse(text)

        assertEquals(2, entries.size)
        assertEquals("ch.01", entries[0].tvgId)
        assertEquals("Rock, Pop", entries[0].groupTitle)
        assertNull(entries[1].tvgId)
        assertNull(entries[1].groupTitle)
    }

    @Test
    fun `c06 header validation enforces length ceilings, control chars, last-valid-wins, and no leak`() {
        val maxUa = "A".repeat(M3uPlaylistParser.MAX_USER_AGENT_LENGTH)
        val overUa = "A".repeat(M3uPlaylistParser.MAX_USER_AGENT_LENGTH + 1)
        val maxRef = "https://r.example/" + "b".repeat(M3uPlaylistParser.MAX_REFERRER_LENGTH - REF_PREFIX_LENGTH)
        val overRef = maxRef + "x"
        val text = listOf(
            "#EXTM3U",
            "#EXTVLCOPT:http-user-agent=  FirstAgent/1.0  ",
            "#EXTVLCOPT:http-user-agent=$maxUa",
            "#EXTVLCOPT:http-user-agent=$overUa",
            "#EXTVLCOPT:http-user-agent=   ",
            "#EXTVLCOPT:http-user-agent=DelChar\u007FAgent",
            "#EXTVLCOPT:http-user-agent=NulChar\u0000Agent",
            "#EXTVLCOPT:http-referrer=$maxRef",
            "#EXTVLCOPT:http-referrer=$overRef",
            "https://radio.example/first",
            "https://radio.example/second",
        ).joinToString("\n")

        val entries = parser.parse(text)

        assertEquals(2, entries.size)
        assertEquals(maxUa, entries[0].httpUserAgent)
        assertEquals(maxRef, entries[0].httpReferrer)
        assertEquals(EXPECTED_IGNORED_DIRECTIVES, entries[0].ignoredHeaderCount)
        assertNull(entries[1].httpUserAgent)
        assertNull(entries[1].httpReferrer)
        assertEquals(0, entries[1].ignoredHeaderCount)
    }

    @Test
    fun `c07 trailing HTAB on an extvlcopt header is rejected rather than trimmed`() {
        val text = "#EXTM3U\n#EXTVLCOPT:http-user-agent=AgentWithTrailingTab\t\nhttps://radio.example/tab\n"

        val entry = parser.parse(text).single()

        assertNull(entry.httpUserAgent)
        assertEquals(1, entry.ignoredHeaderCount)
    }

    private fun vector(name: String) = String(resource(name).readBytes(), Charsets.UTF_8)

    private fun resource(name: String) = requireNotNull(javaClass.classLoader?.getResourceAsStream("$DIR/$name")) {
        "$DIR/$name is missing from the test resources"
    }

    private companion object {
        const val DIR = "user-playlist"
        const val PROVENANCE = "PROVENANCE.txt"
        const val PROVENANCE_ROW_FIELDS = 3
        const val HLS_MANIFEST = "hls-manifest-rejection.m3u8"
        const val HLS_ENTRY = "valid-extended-hls-entry.m3u8"
        const val EXTENDED = "valid-extended.m3u8"
        const val JSON_CARRIER = "valid-playlist.sza-playlist.json"
        const val RICH_ATTRIBUTES_HEADERS = "valid-rich-attributes-headers.m3u8"
        const val RICH_VECTOR_ENTRY_COUNT = 3
        const val REF_PREFIX_LENGTH = 18
        const val EXPECTED_IGNORED_DIRECTIVES = 5
        val VECTORS = setOf(HLS_MANIFEST, HLS_ENTRY, EXTENDED, JSON_CARRIER, RICH_ATTRIBUTES_HEADERS)
    }
}
