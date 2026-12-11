package com.sza.fastmediasorter.utils

import androidx.core.graphics.Insets
import org.junit.Assert.assertEquals
import org.junit.Test

class TvOverscanInsetsTest {

    @Test
    fun resolveTvOverscanInsets_returnsNoneOnNonTvDevice() {
        val insets = resolveTvOverscanInsets(
            isTv = false,
            horizontalPx = 96,
            verticalPx = 54,
        )

        assertEquals(Insets.NONE, insets)
    }

    @Test
    fun resolveTvOverscanInsets_returnsSymmetricSafeAreaOnTvDevice() {
        val insets = resolveTvOverscanInsets(
            isTv = true,
            horizontalPx = 96,
            verticalPx = 54,
        )

        assertEquals(Insets.of(96, 54, 96, 54), insets)
    }

    @Test
    fun resolveTvOverscanInsets_clampsNegativeInputsToZero() {
        val insets = resolveTvOverscanInsets(
            isTv = true,
            horizontalPx = -10,
            verticalPx = -4,
        )

        assertEquals(Insets.NONE, insets)
    }
}
