package com.sza.fastmediasorter.domain.compare

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ImagePixelSizeTest {

    @Test
    fun `an upright or upside down picture keeps its stored size`() {
        assertEquals(ImagePixelSize(1600, 1000), ImagePixelSize.displayed(1600, 1000, 0))
        assertEquals(ImagePixelSize(1600, 1000), ImagePixelSize.displayed(1600, 1000, 180))
    }

    @Test
    fun `a quarter turn swaps width and height`() {
        assertEquals(ImagePixelSize(1000, 1600), ImagePixelSize.displayed(1600, 1000, 90))
        assertEquals(ImagePixelSize(1000, 1600), ImagePixelSize.displayed(1600, 1000, 270))
    }

    @Test
    fun `a header without a size gives none`() {
        assertNull(ImagePixelSize.displayed(-1, -1, 0))
        assertNull(ImagePixelSize.displayed(1600, 0, 90))
    }
}
