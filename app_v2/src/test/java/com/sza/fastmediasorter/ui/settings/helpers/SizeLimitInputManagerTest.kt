package com.sza.fastmediasorter.ui.settings.helpers

import com.sza.fastmediasorter.domain.model.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Test

class SizeLimitInputManagerTest {

    private val defaults = AppSettings()

    companion object {
        private const val KB_TO_BYTES = 1024L
        private const val MB_TO_BYTES = 1024L * 1024L
    }

    @Test
    fun `clearing image max restores default max instead of 1 KB`() {
        val result = SizeLimitInputManager.resolve(
            minText = "1",
            maxText = "",
            defaultMinBytes = defaults.imageSizeMin,
            defaultMaxBytes = defaults.imageSizeMax,
            unitBytes = KB_TO_BYTES,
        )
        assertEquals(
            SizeLimitInputManager.Resolution.Valid(
                minBytes = 1L * KB_TO_BYTES,
                maxBytes = defaults.imageSizeMax,
            ),
            result,
        )
    }

    @Test
    fun `clearing image min restores default min`() {
        val result = SizeLimitInputManager.resolve(
            minText = "   ",
            maxText = "20480",
            defaultMinBytes = defaults.imageSizeMin,
            defaultMaxBytes = defaults.imageSizeMax,
            unitBytes = KB_TO_BYTES,
        )
        assertEquals(
            SizeLimitInputManager.Resolution.Valid(
                minBytes = defaults.imageSizeMin,
                maxBytes = 20480L * KB_TO_BYTES,
            ),
            result,
        )
    }

    @Test
    fun `clearing both image limits restores both defaults`() {
        val result = SizeLimitInputManager.resolve(
            minText = "",
            maxText = "",
            defaultMinBytes = defaults.imageSizeMin,
            defaultMaxBytes = defaults.imageSizeMax,
            unitBytes = KB_TO_BYTES,
        )
        assertEquals(
            SizeLimitInputManager.Resolution.Valid(
                minBytes = defaults.imageSizeMin,
                maxBytes = defaults.imageSizeMax,
            ),
            result,
        )
    }

    @Test
    fun `image max equal to min at 1 KB is rejected`() {
        val result = SizeLimitInputManager.resolve(
            minText = "1",
            maxText = "1",
            defaultMinBytes = defaults.imageSizeMin,
            defaultMaxBytes = defaults.imageSizeMax,
            unitBytes = KB_TO_BYTES,
        )
        assertEquals(SizeLimitInputManager.Resolution.MaxNotGreaterThanMin, result)
    }

    @Test
    fun `image max less than min is rejected`() {
        val result = SizeLimitInputManager.resolve(
            minText = "500",
            maxText = "100",
            defaultMinBytes = defaults.imageSizeMin,
            defaultMaxBytes = defaults.imageSizeMax,
            unitBytes = KB_TO_BYTES,
        )
        assertEquals(SizeLimitInputManager.Resolution.MaxNotGreaterThanMin, result)
    }

    @Test
    fun `video blank max restores default 100 GB`() {
        val result = SizeLimitInputManager.resolve(
            minText = "100",
            maxText = "",
            defaultMinBytes = defaults.videoSizeMin,
            defaultMaxBytes = defaults.videoSizeMax,
            unitBytes = KB_TO_BYTES,
        )
        assertEquals(
            SizeLimitInputManager.Resolution.Valid(
                minBytes = 100L * KB_TO_BYTES,
                maxBytes = defaults.videoSizeMax,
            ),
            result,
        )
    }

    @Test
    fun `audio limits convert MB to bytes and reject zero max`() {
        val valid = SizeLimitInputManager.resolve(
            minText = "0",
            maxText = "512",
            defaultMinBytes = defaults.audioSizeMin,
            defaultMaxBytes = defaults.audioSizeMax,
            unitBytes = MB_TO_BYTES,
        )
        assertEquals(
            SizeLimitInputManager.Resolution.Valid(
                minBytes = 0L,
                maxBytes = 512L * MB_TO_BYTES,
            ),
            valid,
        )

        val zeroMax = SizeLimitInputManager.resolve(
            minText = "0",
            maxText = "0",
            defaultMinBytes = defaults.audioSizeMin,
            defaultMaxBytes = defaults.audioSizeMax,
            unitBytes = MB_TO_BYTES,
        )
        assertEquals(SizeLimitInputManager.Resolution.MaxNotGreaterThanMin, zeroMax)
    }

    @Test
    fun `audio blank max restores default 1 GB`() {
        val result = SizeLimitInputManager.resolve(
            minText = "5",
            maxText = "",
            defaultMinBytes = defaults.audioSizeMin,
            defaultMaxBytes = defaults.audioSizeMax,
            unitBytes = MB_TO_BYTES,
        )
        assertEquals(
            SizeLimitInputManager.Resolution.Valid(
                minBytes = 5L * MB_TO_BYTES,
                maxBytes = defaults.audioSizeMax,
            ),
            result,
        )
    }

    @Test
    fun `overflowing value is rejected as invalid number`() {
        val result = SizeLimitInputManager.resolve(
            minText = "0",
            maxText = "99999999999999999",
            defaultMinBytes = defaults.audioSizeMin,
            defaultMaxBytes = defaults.audioSizeMax,
            unitBytes = MB_TO_BYTES,
        )
        assertEquals(SizeLimitInputManager.Resolution.InvalidNumber, result)
    }
}
