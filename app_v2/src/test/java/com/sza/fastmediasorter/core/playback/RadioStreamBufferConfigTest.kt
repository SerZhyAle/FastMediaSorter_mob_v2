package com.sza.fastmediasorter.core.playback

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.upstream.Allocation
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.cert.CertPathValidatorException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * The loader policy must tell a lost link from the server's verdict: a 404/410 from a dead channel used
 * to count as connectivity and was retried forever, so the player never reached its error path. A
 * verdict (client-error answer, rejected certificate) ends the load at the first attempt in both modes
 * (S4759); a lost link keeps its mode's retry.
 */
@RunWith(RobolectricTestRunner::class)
// A bare Application: the real one's startup copies the stored setting (off) into the same
// SharedPreferences mirror asynchronously, which raced the smart flag this test sets.
@Config(sdk = [34], application = Application::class)
class RadioStreamBufferConfigTest {

    private lateinit var context: Context
    private lateinit var policy: LoadErrorHandlingPolicy
    private val dataSpec = DataSpec(Uri.parse("https://radio.example/stream"))

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        RadioStreamBufferConfig.syncMirror(context, smart = true)
        policy = RadioStreamBufferConfig.createLoadErrorHandlingPolicy(context)
    }

    @Test
    fun `a 403 gives up at the first attempt`() {
        assertGivesUpAtOnce(httpStatus(403))
    }

    @Test
    fun `a 404 gives up at the first attempt`() {
        assertGivesUpAtOnce(httpStatus(404))
    }

    @Test
    fun `a 410 gives up at the first attempt`() {
        assertGivesUpAtOnce(httpStatus(410))
    }

    @Test
    fun `a 4xx wrapped in another exception still gives up at the first attempt`() {
        assertGivesUpAtOnce(IOException("wrapped", httpStatus(404)))
    }

    @Test
    fun `a rejected certificate gives up at the first attempt`() {
        assertGivesUpAtOnce(rejectedCertificate())
    }

    @Test
    fun `a host name the certificate does not cover gives up at the first attempt`() {
        assertGivesUpAtOnce(handshakeFailure(SSLPeerUnverifiedException("Hostname 10.0.2.2 not verified")))
    }

    @Test
    fun `a handshake that broke off keeps the silent reconnect`() {
        assertKeepsReconnecting(handshakeFailure(null))
    }

    @Test
    fun `the stock mode also gives up at once on a verdict and keeps the factory delay otherwise`() {
        RadioStreamBufferConfig.syncMirror(context, smart = false)

        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(errorInfo(httpStatus(403), 1)))
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(errorInfo(rejectedCertificate(), 1)))
        assertNotEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(errorInfo(httpStatus(503), 1)))
        assertNotEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(errorInfo(handshakeFailure(null), 1)))
    }

    @Test
    fun `a 503 keeps the silent reconnect past the stock threshold`() {
        assertKeepsReconnecting(httpStatus(503))
    }

    @Test
    fun `a 408 keeps the silent reconnect`() {
        assertKeepsReconnecting(httpStatus(408))
    }

    @Test
    fun `a 429 keeps the silent reconnect`() {
        assertKeepsReconnecting(httpStatus(429))
    }

    @Test
    fun `a dropped connection keeps the silent reconnect`() {
        val dropped = HttpDataSource.HttpDataSourceException(
            SocketTimeoutException("read timed out"),
            dataSpec,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            HttpDataSource.HttpDataSourceException.TYPE_READ,
        )
        assertKeepsReconnecting(dropped)
    }

    @Test
    fun `the loader may retry indefinitely only in smart mode`() {
        assertEquals(Int.MAX_VALUE, policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA))

        RadioStreamBufferConfig.syncMirror(context, smart = false)

        assertNotEquals(Int.MAX_VALUE, policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA))
    }

    @UnstableApi
    @Test
    fun `stock load control keeps loading when sftp audio buffer hits byte cap with no buffered time`() {
        withFullSftpStockBuffer { loadControl, params ->
            assertTrue(loadControl.shouldContinueLoading(params))
        }
    }

    @UnstableApi
    @Test
    fun `stock load control does not start playback when sftp audio buffer hits byte cap with no buffered time`() {
        withFullSftpStockBuffer { loadControl, params ->
            assertFalse(loadControl.shouldStartPlayback(params))
        }
    }

    @UnstableApi
    private fun withFullSftpStockBuffer(block: (DefaultLoadControl, LoadControl.Parameters) -> Unit) {
        RadioStreamBufferConfig.syncMirror(context, smart = false)
        RadioStreamBufferConfig.syncLiveSessionMirror(context, live = false)
        val loadControl = RadioStreamBufferConfig.createLoadControl(context)
        val timeline = SinglePeriodTimeline(
            C.TIME_UNSET,
            true,
            false,
            false,
            null,
            MediaItem.fromUri(SFTP_AUDIO_URI),
        )
        loadControl.onPrepared(PlayerId.UNSET)
        val allocator = loadControl.getAllocator(PlayerId.UNSET)
        val chunkCount = DefaultLoadControl.DEFAULT_MIN_BUFFER_SIZE / C.DEFAULT_BUFFER_SEGMENT_SIZE
        val allocations: Array<Allocation> = Array(chunkCount) { allocator.allocate() }
        val params = LoadControl.Parameters(
            PlayerId.UNSET,
            timeline,
            MediaPeriodId(timeline.getUidOfPeriod(0)),
            STALLED_POSITION_US,
            ZERO_BUFFERED_US,
            NORMAL_PLAYBACK_SPEED,
            true,
            true,
            C.TIME_UNSET,
            C.TIME_UNSET,
        )
        try {
            block(loadControl, params)
        } finally {
            allocations.forEach(allocator::release)
            loadControl.onReleased(PlayerId.UNSET)
        }
    }

    private fun assertGivesUpAtOnce(error: IOException) {
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(errorInfo(error, 1)))
    }

    // The shape Media3 reports for a refused handshake: an HttpDataSourceException around the TLS
    // exception, whose own cause is the certificate verdict (absent for a handshake that broke off).
    private fun handshakeFailure(verdict: Throwable?): HttpDataSource.HttpDataSourceException =
        HttpDataSource.HttpDataSourceException(
            SSLHandshakeException("handshake failed").also { it.initCause(verdict) },
            dataSpec,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            HttpDataSource.HttpDataSourceException.TYPE_OPEN,
        )

    private fun rejectedCertificate(): HttpDataSource.HttpDataSourceException =
        handshakeFailure(CertPathValidatorException("Trust anchor for certification path not found."))

    private fun assertKeepsReconnecting(error: IOException) {
        assertEquals(
            RadioStreamBufferConfig.BASE_RETRY_DELAY_MS,
            policy.getRetryDelayMsFor(errorInfo(error, 1)),
        )
        assertEquals(
            RadioStreamBufferConfig.MAX_RETRY_DELAY_MS,
            policy.getRetryDelayMsFor(errorInfo(error, FAR_PAST_THRESHOLD)),
        )
    }

    private fun httpStatus(code: Int): HttpDataSource.InvalidResponseCodeException =
        HttpDataSource.InvalidResponseCodeException(code, null, null, emptyMap(), dataSpec, ByteArray(0))

    private fun errorInfo(error: IOException, errorCount: Int) = LoadErrorHandlingPolicy.LoadErrorInfo(
        LoadEventInfo(LoadEventInfo.getNewId(), dataSpec, 0L),
        MediaLoadData(C.DATA_TYPE_MEDIA),
        error,
        errorCount,
    )

    private companion object {
        const val FAR_PAST_THRESHOLD = 50
        const val SFTP_AUDIO_URI = "sftp://192.168.1.110:61422/mp3/track.flac"
        const val STALLED_POSITION_US = 191_210_000L
        const val ZERO_BUFFERED_US = 0L
        const val NORMAL_PLAYBACK_SPEED = 1f
    }
}
