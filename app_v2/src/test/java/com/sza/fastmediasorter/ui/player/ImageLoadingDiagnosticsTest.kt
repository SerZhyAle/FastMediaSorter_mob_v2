package com.sza.fastmediasorter.ui.player

import com.bumptech.glide.load.engine.GlideException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException

class ImageLoadingDiagnosticsTest {

    @Test
    fun `isDecodeOrCorruptImageError detects corrupted network image and decode failures`() {
        val corrupt = GlideException(
            "Failed to load resource",
            listOf(Exception("Corrupted image data: sftp://host/bad.jpg")),
        )
        val decode = GlideException(
            "Failed to load resource",
            listOf(Exception("Failed to decode image")),
        )
        assertTrue(ImageLoadingDiagnostics.isDecodeOrCorruptImageError(corrupt))
        assertTrue(ImageLoadingDiagnostics.isDecodeOrCorruptImageError(decode))
    }

    @Test
    fun `isDecodeOrCorruptImageError rejects cancellation and network timeout`() {
        val cancelledMsg = GlideException("Load failed", listOf(Exception("Request cancelled")))
        val cancelledEx = GlideException("Load failed", listOf(CancellationException("cancelled")))
        val timeout = GlideException("Load failed", listOf(SocketTimeoutException("timeout")))
        assertFalse(ImageLoadingDiagnostics.isDecodeOrCorruptImageError(cancelledMsg))
        assertFalse(ImageLoadingDiagnostics.isDecodeOrCorruptImageError(cancelledEx))
        assertFalse(ImageLoadingDiagnostics.isDecodeOrCorruptImageError(timeout))
    }

    @Test
    fun `isCancelledImageLoad detects cancellation causes and messages only`() {
        val cancelledMsg = GlideException("Load failed", listOf(Exception("Request cancelled")))
        val cancelledEx = GlideException("Load failed", listOf(CancellationException("cancelled")))
        val corrupt = GlideException(
            "Load failed",
            listOf(Exception("Corrupted image data: sftp://host/bad.jpg")),
        )
        assertTrue(ImageLoadingDiagnostics.isCancelledImageLoad(cancelledMsg))
        assertTrue(ImageLoadingDiagnostics.isCancelledImageLoad(cancelledEx))
        assertFalse(ImageLoadingDiagnostics.isCancelledImageLoad(corrupt))
    }
}
