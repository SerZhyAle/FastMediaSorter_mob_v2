package com.sza.fastmediasorter.ui.systeminfo.helpers

import org.junit.Assert.assertEquals
import org.junit.Test

class SystemInfoSpanCountTest {

    @Test
    fun `caption floor takes two thirds of a long word and never drops below the minimum`() {
        assertEquals(164, systemInfoCaptionFloorPx(captionMinPx = 147, longestWordPx = 245))
        assertEquals(147, systemInfoCaptionFloorPx(captionMinPx = 147, longestWordPx = 210))
        assertEquals(147, systemInfoCaptionFloorPx(captionMinPx = 147, longestWordPx = 0))
    }

    @Test
    fun `portrait keeps two columns in Russian at 411 dp and 360 dp at default scale`() {
        // 411 dp at 2.625 density (1080 px): 116 dp fixed chrome = 305 px, 56 sp floor = 147 px,
        // longest Russian title word ~93.3 dp = 245 px -> 164 px caption floor -> 469 px min tile.
        assertEquals(
            2,
            resolveSystemInfoSpanCount(
                usableWidthPx = 1080,
                fixedPartsPx = 305,
                captionMinPx = 147,
                longestWordPx = 245,
                isLandscape = false,
            ),
        )

        // 360 dp at 3.0 density (1080 px): 116 dp fixed chrome = 348 px, 56 sp floor = 168 px,
        // longest Russian title word ~93.3 dp = 280 px -> 187 px caption floor -> 535 px min tile.
        assertEquals(
            2,
            resolveSystemInfoSpanCount(
                usableWidthPx = 1080,
                fixedPartsPx = 348,
                captionMinPx = 168,
                longestWordPx = 280,
                isLandscape = false,
            ),
        )
    }

    @Test
    fun `large font scale steps down portrait grid to one column`() {
        // 411 dp at 2.625 density with font scale 2.0: 56 sp floor = 294 px, longest word ~490 px.
        assertEquals(
            1,
            resolveSystemInfoSpanCount(
                usableWidthPx = 1080,
                fixedPartsPx = 305,
                captionMinPx = 294,
                longestWordPx = 490,
                isLandscape = false,
            ),
        )

        // 360 dp at 3.0 density with font scale 2.0: 56 sp floor = 336 px, longest word ~560 px.
        assertEquals(
            1,
            resolveSystemInfoSpanCount(
                usableWidthPx = 1080,
                fixedPartsPx = 348,
                captionMinPx = 336,
                longestWordPx = 560,
                isLandscape = false,
            ),
        )
    }

    @Test
    fun `landscape caps at four columns and steps down when width or text scale cannot fit them`() {
        assertEquals(
            4,
            resolveSystemInfoSpanCount(
                usableWidthPx = 2400,
                fixedPartsPx = 305,
                captionMinPx = 147,
                longestWordPx = 245,
                isLandscape = true,
            ),
        )
        assertEquals(
            3,
            resolveSystemInfoSpanCount(
                usableWidthPx = 1600,
                fixedPartsPx = 305,
                captionMinPx = 147,
                longestWordPx = 245,
                isLandscape = true,
            ),
        )
        assertEquals(
            2,
            resolveSystemInfoSpanCount(
                usableWidthPx = 1200,
                fixedPartsPx = 305,
                captionMinPx = 147,
                longestWordPx = 245,
                isLandscape = true,
            ),
        )
        assertEquals(
            1,
            resolveSystemInfoSpanCount(
                usableWidthPx = 1200,
                fixedPartsPx = 305,
                captionMinPx = 350,
                longestWordPx = 600,
                isLandscape = true,
            ),
        )
    }

    @Test
    fun `non-positive width or tile floor falls back to one column`() {
        assertEquals(
            1,
            resolveSystemInfoSpanCount(
                usableWidthPx = 0,
                fixedPartsPx = 305,
                captionMinPx = 147,
                longestWordPx = 245,
                isLandscape = false,
            ),
        )
        assertEquals(
            1,
            resolveSystemInfoSpanCount(
                usableWidthPx = -10,
                fixedPartsPx = 305,
                captionMinPx = 147,
                longestWordPx = 245,
                isLandscape = true,
            ),
        )
        assertEquals(
            1,
            resolveSystemInfoSpanCount(
                usableWidthPx = 1080,
                fixedPartsPx = 0,
                captionMinPx = 0,
                longestWordPx = 0,
                isLandscape = false,
            ),
        )
    }
}
