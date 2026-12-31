package com.sza.fastmediasorter.ui.welcome.holders

import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileGridMinHeightTest {

    @Test
    fun `normal font keeps the declared floor`() {
        assertEquals(BASE, profileGridMinHeightPx(BASE, 1f, SCREEN))
    }

    @Test
    fun `floor grows with the font`() {
        assertEquals(BASE * 2, profileGridMinHeightPx(BASE, 2f, SCREEN))
    }

    @Test
    fun `floor stays within a quarter of a short screen`() {
        assertEquals(SHORT_SCREEN / 4, profileGridMinHeightPx(BASE, 2f, SHORT_SCREEN))
    }

    private companion object {
        const val BASE = 252
        const val SCREEN = 2400
        const val SHORT_SCREEN = 1600
    }
}
