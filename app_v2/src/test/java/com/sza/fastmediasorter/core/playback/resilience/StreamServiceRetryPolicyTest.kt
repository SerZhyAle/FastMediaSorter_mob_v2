package com.sza.fastmediasorter.core.playback.resilience

import androidx.media3.common.PlaybackException
import com.sza.fastmediasorter.core.playback.RadioStreamBufferConfig
import com.sza.streams.catalog.StreamAudioFailure
import com.sza.streams.catalog.StreamFailureClass
import com.sza.streams.catalog.StreamServiceRetryDecision
import com.sza.streams.catalog.StreamServiceRetryPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Characterization of the foreground-service audio ladder as `AudioPlaybackService.canRetryStream`,
 * `scheduleStreamRetry` and `giveUpStreamRetry` ran it before S1513 moved it. Every window, delay and
 * accepted code below was read out of that file, so a behaviour change during the move fails here
 * rather than on a live station at night.
 *
 * The connection is stamped at a non-zero instant throughout: both windows are differences against a
 * stamp the policy took itself, and a test starting at zero would pass just as well against a policy
 * that read the raw clock.
 */
class StreamServiceRetryPolicyTest {

    @Test
    fun `the two windows, the base delay and the cap survive the move unchanged`() {
        assertEquals(CONNECT_WINDOW_MS, StreamServiceRetryPolicy.CONNECT_WINDOW_MS)
        assertEquals(RECONNECT_WINDOW_MS, StreamServiceRetryPolicy.RECONNECT_WINDOW_MS)
        assertEquals(BASE_RETRY_DELAY_MS, StreamServiceRetryPolicy.BASE_RETRY_DELAY_MS)
        assertEquals(MAX_RETRY_DELAY_MS, StreamServiceRetryPolicy.MAX_RETRY_DELAY_MS)
        // The service read all three of these off RadioStreamBufferConfig, so the policy naming its
        // own must not let the two copies drift apart later.
        assertEquals(RadioStreamBufferConfig.DIALOG_TIMEOUT_MS, CONNECT_WINDOW_MS)
        assertEquals(RadioStreamBufferConfig.BASE_RETRY_DELAY_MS, BASE_RETRY_DELAY_MS)
        assertEquals(RadioStreamBufferConfig.MAX_RETRY_DELAY_MS, MAX_RETRY_DELAY_MS)
    }

    /**
     * The delay is read off the attempt counter and the counter is raised afterwards, so the first
     * failure of a connection waits the base delay and the third one already sits on the plateau -
     * the shift is clamped at 2, not the result.
     */
    @Test
    fun `a fresh connection retries on the doubling ladder and plateaus at 8000`() {
        val policy = startedPolicy()

        assertEquals(retryAfter(DELAY_1_MS), policy.onFailure(ioFailure(), youngConnectionMs()))
        assertEquals(retryAfter(DELAY_2_MS), policy.onFailure(ioFailure(), youngConnectionMs()))
        assertEquals(retryAfter(DELAY_3_MS), policy.onFailure(ioFailure(), youngConnectionMs()))
        assertEquals(retryAfter(DELAY_3_MS), policy.onFailure(ioFailure(), youngConnectionMs()))
    }

    @Test
    fun `a stream that never played is offered no retry once the connect window has closed`() {
        val policy = startedPolicy()

        assertEquals(IGNORE, policy.onFailure(ioFailure(), CONNECT_WINDOW_CLOSES_AT_MS))
    }

    @Test
    fun `a stream that already played is still offered a retry long after that window closed`() {
        val policy = startedPolicy(playedBefore = true)

        assertEquals(retryAfter(DELAY_1_MS), policy.onFailure(ioFailure(), FAR_FUTURE_MS))
    }

    /**
     * The classifier answers `TRANSIENT_NETWORK` for the timeout code because the video site retries
     * it, but this site only ever accepted the flat `IO_UNSPECIFIED..IO_READ_POSITION_OUT_OF_RANGE`
     * range. Accepting the class alone would silently widen the set S1513 §2 freezes.
     */
    @Test
    fun `the timeout code outside the flat IO range is still ignored`() {
        val policy = startedPolicy()

        assertEquals(IGNORE, policy.onFailure(failureOf(StreamFailureClass.ERROR_CODE_TIMEOUT), youngConnectionMs()))
        assertEquals(
            IGNORE,
            policy.onFailure(failureOf(StreamFailureClass.ERROR_CODE_BEHIND_LIVE_WINDOW), youngConnectionMs()),
        )
    }

    /**
     * The trap Phase 01 surfaced. `ERROR_CODE_IO_BAD_HTTP_STATUS` sits inside the range this site
     * accepts, and the site never walked the cause chain for a response code, so it retried the code
     * unconditionally. The shared classifier sends the same failure to its HTTP branch and, with no
     * status to judge, answers `NOT_RETRYABLE` - mapping that to "give up" would stop retrying a
     * failure this site retries today.
     */
    @Test
    fun `a bad HTTP status with no response code observed is retried exactly as before`() {
        val policy = startedPolicy()
        val failure = badHttpStatus(httpStatus = null)

        assertEquals(StreamFailureClass.NOT_RETRYABLE, failure.failureClass)
        assertEquals(retryAfter(DELAY_1_MS), policy.onFailure(failure, youngConnectionMs()))
    }

    /** STREAM-BANK 2.10 section 2.5: an observed 4xx other than 429 is hard, so the ladder declines it. */
    @Test
    fun `an observed client-error status is not retried`() {
        val policy = startedPolicy()
        val failure = badHttpStatus(httpStatus = HTTP_NOT_FOUND)

        assertEquals(StreamFailureClass.NOT_RETRYABLE, failure.failureClass)
        assertEquals(StreamServiceRetryDecision.Ignore, policy.onFailure(failure, youngConnectionMs()))
        assertEquals(StreamFailureReason.REFUSED, failure.toReason())
    }

    @Test
    fun `an untrusted certificate is not retried`() {
        val policy = startedPolicy()
        val code = StreamFailureClass.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        val failure = StreamAudioFailure(StreamFailureClass.classify(code, null, untrustedCertificate = true), code)

        assertEquals(StreamServiceRetryDecision.Ignore, policy.onFailure(failure, youngConnectionMs()))
        assertEquals(StreamFailureReason.UNTRUSTED_CERTIFICATE, failure.toReason())
    }

    @Test
    fun `a decoder error is hard and is not the channel's fault`() {
        val code = PlaybackException.ERROR_CODE_DECODING_FAILED
        val failure = StreamAudioFailure(StreamFailureClass.classify(code, null), code)

        assertEquals(StreamFailureClass.NOT_RETRYABLE, failure.failureClass)
        assertEquals(StreamFailureReason.DECODER, failure.toReason())
        assertEquals(false, failure.toReason().isChannelFault)
    }

    @Test
    fun `a retryable HTTP status takes the same ladder`() {
        val policy = startedPolicy()
        val failure = badHttpStatus(httpStatus = HTTP_SERVICE_UNAVAILABLE)

        assertEquals(StreamFailureClass.RETRYABLE_HTTP_STATUS, failure.failureClass)
        assertEquals(retryAfter(DELAY_1_MS), policy.onFailure(failure, youngConnectionMs()))
    }

    @Test
    fun `the fire-time gate gives up 15000 ms after connect while the stream never played`() {
        val policy = startedPolicy()
        policy.onFailure(ioFailure(), youngConnectionMs())

        assertEquals(IGNORE, policy.onRetryDue(CONNECT_WINDOW_CLOSES_AT_MS - 1))
        assertEquals(GIVE_UP, policy.onRetryDue(CONNECT_WINDOW_CLOSES_AT_MS))
    }

    @Test
    fun `the fire-time gate gives up 300000 ms after the first retry once the stream has played`() {
        val policy = startedPolicy(playedBefore = true)
        policy.onFailure(ioFailure(), FIRST_RETRY_AT_MS)

        assertEquals(IGNORE, policy.onRetryDue(RECONNECT_WINDOW_CLOSES_AT_MS - 1))
        assertEquals(GIVE_UP, policy.onRetryDue(RECONNECT_WINDOW_CLOSES_AT_MS))
    }

    /** The stamp is taken on the first schedule since the last reset and never refreshed. */
    @Test
    fun `the reconnect window is stamped by the first retry, not by the latest one`() {
        val policy = startedPolicy(playedBefore = true)
        policy.onFailure(ioFailure(), FIRST_RETRY_AT_MS)
        policy.onFailure(ioFailure(), FIRST_RETRY_AT_MS + LATER_RETRY_OFFSET_MS)

        assertEquals(GIVE_UP, policy.onRetryDue(RECONNECT_WINDOW_CLOSES_AT_MS))
    }

    /**
     * The two life stages are judged by two different stamps. A stream that already played but has
     * scheduled no retry yet is outside both windows, and collapsing the pair into one clock would
     * have it give up the moment the 15 s connect window elapsed.
     */
    @Test
    fun `a played stream with no retry stamped is never judged by the connect window`() {
        val policy = startedPolicy(playedBefore = true)

        assertEquals(IGNORE, policy.onRetryDue(FAR_FUTURE_MS))
    }

    /** S1291: the user paused, so the pending retry is dropped and its window starts over. */
    @Test
    fun `a dropped retry unstamps the reconnect window`() {
        val policy = startedPolicy(playedBefore = true)
        policy.onFailure(ioFailure(), FIRST_RETRY_AT_MS)
        policy.onRetryDropped()

        assertEquals(IGNORE, policy.onRetryDue(RECONNECT_WINDOW_CLOSES_AT_MS))
    }

    @Test
    fun `a ready state refills the delay ladder and unstamps the reconnect window`() {
        val policy = startedPolicy(playedBefore = true)
        repeat(LADDER_LENGTH) { policy.onFailure(ioFailure(), FIRST_RETRY_AT_MS) }
        policy.onStreamReady()

        assertEquals(IGNORE, policy.onRetryDue(RECONNECT_WINDOW_CLOSES_AT_MS))
        assertEquals(retryAfter(DELAY_1_MS), policy.onFailure(ioFailure(), FIRST_RETRY_AT_MS))
    }

    /**
     * S4424: the 2026-10-19 archive shape - a played station times out twice, a couple of minutes
     * apart, and recovers each time. The second outage must start the ladder from the base delay.
     */
    @Test
    fun `two recovered timeouts of a played station each start from the base delay`() {
        val policy = startedPolicy(playedBefore = true)

        assertEquals(retryAfter(DELAY_1_MS), policy.onFailure(ioFailure(), FIRST_RETRY_AT_MS))
        assertEquals(IGNORE, policy.onRetryDue(FIRST_RETRY_AT_MS + DELAY_1_MS))
        policy.onStreamReady()

        val secondOutageAtMs = FIRST_RETRY_AT_MS + SECOND_OUTAGE_OFFSET_MS
        assertEquals(retryAfter(DELAY_1_MS), policy.onFailure(ioFailure(), secondOutageAtMs))
        assertEquals(IGNORE, policy.onRetryDue(secondOutageAtMs + DELAY_1_MS))
    }

    @Test
    fun `a played-before answer about the previous station does not reach the next one`() {
        val policy = StreamServiceRetryPolicy()
        policy.onStreamChanged(CONNECTED_AT_MS, STATION_B)
        policy.onKnownPlayedBefore(true, STATION_A)

        assertEquals(IGNORE, policy.onFailure(ioFailure(), CONNECT_WINDOW_CLOSES_AT_MS))
    }

    @Test
    fun `a catalog answer about the previous station does not open the reconnect window`() {
        val policy = StreamServiceRetryPolicy()
        policy.onStreamChanged(CONNECTED_AT_MS, STATION_B)
        policy.onCatalogStreamPlaying(STATION_A)

        assertEquals(GIVE_UP, policy.onRetryDue(CONNECT_WINDOW_CLOSES_AT_MS))
    }

    @Test
    fun `an answer about the current station still applies`() {
        val policy = StreamServiceRetryPolicy()
        policy.onStreamChanged(CONNECTED_AT_MS, STATION_B)
        policy.onCatalogStreamPlaying(STATION_B)

        assertEquals(retryAfter(DELAY_1_MS), policy.onFailure(ioFailure(), FAR_FUTURE_MS))
    }

    /** The catalog lookup that seeds the played flag lands after the reset, exactly as it does live. */
    private fun startedPolicy(playedBefore: Boolean = false): StreamServiceRetryPolicy {
        val policy = StreamServiceRetryPolicy()
        policy.onStreamChanged(CONNECTED_AT_MS)
        if (playedBefore) {
            policy.onKnownPlayedBefore(true)
        }
        return policy
    }

    private fun youngConnectionMs(): Long = CONNECTED_AT_MS + YOUNG_CONNECTION_AGE_MS

    private fun ioFailure(): StreamAudioFailure =
        failureOf(StreamFailureClass.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)

    private fun badHttpStatus(httpStatus: Int?): StreamAudioFailure =
        failureOf(StreamFailureClass.ERROR_CODE_IO_BAD_HTTP_STATUS, httpStatus)

    private fun failureOf(errorCode: Int, httpStatus: Int? = null): StreamAudioFailure =
        StreamAudioFailure(StreamFailureClass.classify(errorCode, httpStatus), errorCode, httpStatus)

    private fun retryAfter(delayMs: Long): StreamServiceRetryDecision =
        StreamServiceRetryDecision.RetryAfter(delayMs)

    private companion object {
        val IGNORE = StreamServiceRetryDecision.Ignore
        val GIVE_UP = StreamServiceRetryDecision.GiveUp

        const val CONNECT_WINDOW_MS = 15_000L
        const val RECONNECT_WINDOW_MS = 300_000L
        const val BASE_RETRY_DELAY_MS = 2_000L
        const val MAX_RETRY_DELAY_MS = 8_000L

        const val DELAY_1_MS = 2_000L
        const val DELAY_2_MS = 4_000L
        const val DELAY_3_MS = 8_000L
        const val LADDER_LENGTH = 3

        /** Non-zero so a policy reading a raw clock instead of the stamp could not pass. */
        const val CONNECTED_AT_MS = 10_000L
        const val YOUNG_CONNECTION_AGE_MS = 1_000L
        const val CONNECT_WINDOW_CLOSES_AT_MS = CONNECTED_AT_MS + CONNECT_WINDOW_MS
        const val FIRST_RETRY_AT_MS = CONNECTED_AT_MS + 5_000L
        const val LATER_RETRY_OFFSET_MS = 90_000L
        const val RECONNECT_WINDOW_CLOSES_AT_MS = FIRST_RETRY_AT_MS + RECONNECT_WINDOW_MS
        const val FAR_FUTURE_MS = 30L * 24 * 60 * 60 * 1000

        const val SECOND_OUTAGE_OFFSET_MS = 115_000L
        const val STATION_A = "https://radio.example/a.aacp"
        const val STATION_B = "https://radio.example/b.aacp"

        const val HTTP_NOT_FOUND = 404
        const val HTTP_SERVICE_UNAVAILABLE = 503
    }
}
