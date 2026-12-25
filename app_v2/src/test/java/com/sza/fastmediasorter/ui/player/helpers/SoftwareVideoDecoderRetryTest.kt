package com.sza.fastmediasorter.ui.player.helpers

import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@UnstableApi
class SoftwareVideoDecoderRetryTest {

    @Test
    fun `FMSAND-5839 - a failed hardware video decoder with a software one is eligible`() {
        assertTrue(isAvailable())
    }

    @Test
    fun `FMSAND-5839 - another error code is not eligible`() {
        assertFalse(isAvailable(errorCode = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED))
    }

    @Test
    fun `FMSAND-5839 - an audio or missing type is not eligible`() {
        assertFalse(isAvailable(mimeType = "audio/mp4a-latm"))
        assertFalse(isAvailable(mimeType = null))
    }

    @Test
    fun `FMSAND-5839 - a failed software decoder is not eligible`() {
        assertFalse(isAvailable(failedInSoftware = true))
    }

    @Test
    fun `FMSAND-5839 - a device without a software decoder is not eligible`() {
        assertFalse(isAvailable(hasSoftwareDecoder = false))
    }

    private fun isAvailable(
        errorCode: Int = PlaybackException.ERROR_CODE_DECODING_FAILED,
        mimeType: String? = "video/avc",
        failedInSoftware: Boolean = false,
        hasSoftwareDecoder: Boolean = true,
    ): Boolean = SoftwareVideoDecoderRetry.isAvailable(errorCode, mimeType, failedInSoftware) { hasSoftwareDecoder }
}
