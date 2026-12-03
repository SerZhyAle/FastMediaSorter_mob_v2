package com.sza.fastmediasorter.domain.model.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QualityFallbackTest {

    private val upTo720 = MediaQualityPreference(maxResolutionPx = 720, audioOnly = false)

    @Test
    fun `video within the ceiling is no fallback`() {
        assertNull(QualityFallback.of(upTo720, 480))
        assertNull(QualityFallback.of(upTo720, 728))
        assertNull(QualityFallback.of(upTo720.copy(maxResolutionPx = Int.MAX_VALUE), 2160))
    }

    @Test
    fun `video above the ceiling is disclosed`() {
        assertEquals(QualityFallback.LargerVideo(1080), QualityFallback.of(upTo720, 1080))
    }

    @Test
    fun `audio only request reports kept video`() {
        val audioOnly = upTo720.copy(audioOnly = true)
        assertEquals(QualityFallback.VideoKept, QualityFallback.of(audioOnly, 480))
        assertNull(QualityFallback.of(audioOnly, null))
    }
}
