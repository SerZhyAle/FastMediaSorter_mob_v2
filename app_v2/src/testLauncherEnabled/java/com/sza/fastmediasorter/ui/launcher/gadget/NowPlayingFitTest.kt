package com.sza.fastmediasorter.ui.launcher.gadget

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** S5011: what the now-playing cell keeps when the cell cannot hold the artwork, the text and the buttons. */
class NowPlayingFitTest {

    private fun artworkFits(contentWidthPx: Int): Boolean = NowPlayingFit.artworkFits(
        contentWidthPx = contentWidthPx,
        artworkSidePx = ARTWORK_SIDE_PX,
        gapPx = GAP_PX,
        transportWidthPx = TRANSPORT_WIDTH_PX,
    )

    private fun artistFits(contentHeightPx: Int): Boolean = NowPlayingFit.artistFits(
        contentHeightPx = contentHeightPx,
        titlePx = TITLE_PX,
        artistPx = ARTIST_PX,
        transportPx = TRANSPORT_HEIGHT_PX,
    )

    @Test
    fun `artwork fits beside the buttons in a wide cell`() {
        assertTrue(artworkFits(contentWidthPx = 519))
    }

    @Test
    fun `artwork does not fit beside the buttons in a two column phone cell`() {
        assertFalse(artworkFits(contentWidthPx = 339))
    }

    @Test
    fun `artwork that leaves exactly the button row fits`() {
        assertTrue(artworkFits(contentWidthPx = ARTWORK_SIDE_PX + GAP_PX + TRANSPORT_WIDTH_PX))
    }

    @Test
    fun `artist fits above the buttons in a tall cell`() {
        assertTrue(artistFits(contentHeightPx = 339))
    }

    @Test
    fun `artist does not fit above the buttons in a one row phone cell`() {
        assertFalse(artistFits(contentHeightPx = 159))
    }

    @Test
    fun `artist that exactly fills the cell fits`() {
        assertTrue(artistFits(contentHeightPx = TITLE_PX + ARTIST_PX + TRANSPORT_HEIGHT_PX))
    }

    private companion object {
        // Pixel_6 at 2.625: a 2x1 cell is 360 x 180 px, 4dp is 10 px, a 40dp button is 105 px.
        const val ARTWORK_SIDE_PX = 159
        const val GAP_PX = 10
        const val TRANSPORT_WIDTH_PX = 315
        const val TRANSPORT_HEIGHT_PX = 105
        const val TITLE_PX = 40
        const val ARTIST_PX = 34
    }
}
