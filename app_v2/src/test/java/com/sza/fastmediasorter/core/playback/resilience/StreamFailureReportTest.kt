package com.sza.fastmediasorter.core.playback.resilience

import com.sza.streams.catalog.StreamAudioFailure
import com.sza.streams.catalog.StreamFailureClass
import com.sza.streams.catalog.StreamInlineRetryDecision
import com.sza.streams.catalog.StreamInlineRetryPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S5508, STREAM-BANK 2.17 items AK, AL, AM.6, AM.7: proves ownership classification, strict
 * allowlisted redaction of failure reports, and first-connection reset on Retry.
 */
class StreamFailureReportTest {

    @Test
    fun `ownership distinguishes catalog, user-owned, and unknown origins`() {
        assertEquals(StreamChannelOwnership.CATALOG, StreamChannelOwnership.of("CATALOG"))
        assertEquals(StreamChannelOwnership.USER_OWNED, StreamChannelOwnership.of("MANUAL"))
        assertEquals(StreamChannelOwnership.USER_OWNED, StreamChannelOwnership.of("IMPORTED"))
        assertEquals(StreamChannelOwnership.UNKNOWN, StreamChannelOwnership.of("LIVE_BROADCAST"))
        assertEquals(StreamChannelOwnership.UNKNOWN, StreamChannelOwnership.of(""))
        assertEquals(StreamChannelOwnership.UNKNOWN, StreamChannelOwnership.of(null))
    }

    @Test
    fun `AM6 - report holds only allowlisted fields and redacts credentials, query, token, and private host`() {
        val secretUrl = "https://alice:s3cr3tPass@192.168.1.42:8443/live/chan?token=eyJsecretJwt#frag"
        val report = StreamFailureReport.build(
            productVersion = "2.60.1\ninjected-line",
            surface = StreamPlaybackSurface.FULL_SCREEN,
            url = secretUrl,
            failureCode = StreamFailureCode.HTTP_4XX,
        ).format()

        assertTrue(report.contains("version: 2.60.1"))
        assertTrue(report.contains("surface: full-screen"))
        assertTrue(report.contains("transport: https"))
        assertTrue(report.contains("failure: http_4xx"))

        listOf(
            "alice",
            "s3cr3tPass",
            "192.168.1.42",
            "8443",
            "/live/chan",
            "token=",
            "eyJsecretJwt",
            "frag",
            "injected-line",
            "My Secret Channel",
            "InvalidResponseCodeException",
        ).forEach { forbidden ->
            assertFalse("report must redact '$forbidden'", report.contains(forbidden))
        }
    }

    @Test
    fun `transport category maps schemes safely and omits null failure code`() {
        assertEquals(StreamTransportCategory.HTTP, StreamTransportCategory.fromUrl("http://radio.example/live"))
        assertEquals(StreamTransportCategory.HTTPS, StreamTransportCategory.fromUrl("HTTPS://radio.example/live"))
        assertEquals(StreamTransportCategory.RTSP, StreamTransportCategory.fromUrl("rtsp://10.0.0.5/cam1"))
        assertEquals(StreamTransportCategory.UNKNOWN, StreamTransportCategory.fromUrl("content://media/1"))

        val report = StreamFailureReport.build(
            productVersion = "2.60.1",
            surface = StreamPlaybackSurface.INLINE_AUDIO,
            url = "rtsp://10.0.0.5/cam1",
            failureCode = null,
        ).format()

        assertEquals("version: 2.60.1\nsurface: inline-audio\ntransport: rtsp", report)
        assertFalse(report.contains("failure:"))
    }

    @Test
    fun `AM7 - Retry starts a fresh first-connection budget in stall rule and inline retry policy`() {
        val stallRule = StreamStallRule()
        stallRule.beginPlaybackSession()
        val start = StreamStallObservation(
            positionMs = 0L,
            renderedFrames = 0,
            hasVideo = true,
            isVideoOutputExpected = true,
            bufferedDurationMs = 0L,
            isLoading = false,
            isLive = true,
        )
        // A zero stamp is the rule's "never armed" sentinel; the caller's elapsedRealtime() is never zero.
        stallRule.onBufferingArmed(start, nowMs = FIRST_ARM_MS)
        val firstFailure = stallRule.onBufferingDeadline(
            start,
            nowMs = FIRST_ARM_MS + StreamStallRule.BUFFERING_TIMEOUT_MS,
        )
        assertEquals(StreamStallOutcome.Stalled(StreamStallReason.FIRST_CONNECTION_TIMEOUT), firstFailure)

        // Retry opens a fresh playback session -> behaves as a fresh first connection again.
        stallRule.beginPlaybackSession()
        stallRule.onBufferingArmed(start, nowMs = 20_000L)
        assertEquals(
            StreamStallOutcome.Progressing,
            stallRule.onBufferingDeadline(
                start.copy(bufferedDurationMs = 1_000L, isLoading = true),
                nowMs = 20_000L + StreamStallRule.BUFFERING_TIMEOUT_MS,
            ),
        )

        val inlinePolicy = StreamInlineRetryPolicy()
        inlinePolicy.onStreamStarted(nowMs = 1_000L)
        assertEquals(
            StreamInlineRetryDecision.GiveUp,
            inlinePolicy.onFailure(
                failure = StreamAudioFailure(StreamFailureClass.TRANSIENT_NETWORK, 2001),
                hasEverPlayed = false,
                usingService = false,
                nowMs = 1_000L + StreamInlineRetryPolicy.CONNECT_WINDOW_MS,
            ),
        )
        inlinePolicy.onStreamStarted(nowMs = 25_000L)
        val retryDecision = inlinePolicy.onFailure(
            failure = StreamAudioFailure(StreamFailureClass.TRANSIENT_NETWORK, 2001),
            hasEverPlayed = false,
            usingService = false,
            nowMs = 25_500L,
        )
        assertTrue(retryDecision is StreamInlineRetryDecision.RetryAfter)
    }

    private companion object {
        const val FIRST_ARM_MS = 1_000L
    }
}
