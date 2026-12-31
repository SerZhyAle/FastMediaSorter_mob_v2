package com.sza.fastmediasorter.domain.streams.facets

import com.sza.streams.catalog.facets.StreamDomainExtractor
import com.sza.streams.catalog.facets.StreamLanguageInference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure JVM tests for [StreamDomainExtractor] and [StreamLanguageInference].
 */
class StreamDomainAndLanguageInferenceTest {

    @Test
    fun `extractTld normalizes standard, port, userinfo and uppercase URLs`() {
        assertEquals(".ua", StreamDomainExtractor.extractTld("https://online-radio.nv.ua/radionv.mp3"))
        assertEquals(".ua", StreamDomainExtractor.extractTld("http://user:pass@SPORTRADIO.COM.UA:8000/stream?x=1"))
        assertEquals(".ua", StreamDomainExtractor.extractTld("https://avers.pp.ua./hls/efir.m3u8"))
        assertEquals(".com", StreamDomainExtractor.extractTld("rtsp://stream.example.com:554/live"))
    }

    @Test
    fun `extractTld rejects IP literals, single-label hosts and malformed URLs`() {
        assertNull(StreamDomainExtractor.extractTld("http://192.168.1.10:8080/live.m3u8"))
        assertNull(StreamDomainExtractor.extractTld("http://[::1]:8080/live.m3u8"))
        assertNull(StreamDomainExtractor.extractTld("http://localhost:8000/stream"))
        assertNull(StreamDomainExtractor.extractTld("not-a-url"))
    }

    @Test
    fun `inferredCountryCode maps national ccTLDs and excludes generic repurposed TLDs`() {
        assertEquals("UA", StreamDomainExtractor.inferredCountryCode("https://api-tv.ipnet.ua/live.m3u8"))
        assertEquals("GB", StreamDomainExtractor.inferredCountryCode("https://bbc.co.uk/stream"))
        assertNull(StreamDomainExtractor.inferredCountryCode("https://stream.example.tv/live"))
        assertNull(StreamDomainExtractor.inferredCountryCode("https://radio.example.fm/mp3"))
        assertNull(StreamDomainExtractor.inferredCountryCode("https://stream.example.io/hls"))
        assertNull(StreamDomainExtractor.inferredCountryCode("https://stream.example.com/hls"))
    }

    @Test
    fun `explicit language always wins over country and URL TLD`() {
        assertEquals(
            listOf("english"),
            StreamLanguageInference.effectiveLanguages(
                language = "english",
                country = "UA",
                url = "https://metal.radio.ua/stream",
            ),
        )
        assertEquals(
            listOf("russian", "ukrainian"),
            StreamLanguageInference.effectiveLanguages(
                language = "russian, ukrainian",
                country = "UA",
                url = "https://hitfm.ua/stream",
            ),
        )
    }

    @Test
    fun `blank language falls back to country first and national ccTLD second`() {
        assertEquals(
            listOf("ukrainian"),
            StreamLanguageInference.effectiveLanguages(
                language = null,
                country = "UA",
                url = "https://cdn.example.com/1plus1.m3u8",
            ),
        )
        assertEquals(
            listOf("ukrainian"),
            StreamLanguageInference.effectiveLanguages(
                language = "",
                country = null,
                url = "http://sportradio.com.ua:8000/stream",
            ),
        )
        assertEquals(
            emptyList<String>(),
            StreamLanguageInference.effectiveLanguages(
                language = null,
                country = null,
                url = "http://example.com/nolang",
            ),
        )
    }
}
