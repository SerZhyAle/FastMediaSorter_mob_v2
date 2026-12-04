package com.sza.fastmediasorter.ui.launcher.gadget

/**
 * S5011: what the now-playing cell gives up when it is too small to hold everything, kept free of views
 * so the rule can be tested without a layout pass.
 *
 * The order is the transport row first, then the title, then the artist line, then the artwork. The
 * artwork is the S1177 ruling (cover on the left, text and buttons to its right) and it stays wherever the
 * cell has room for it; it is dropped only where keeping it would push the previous and next buttons out
 * of a cell that clips them. The artist line goes before the buttons do for the same reason.
 */
object NowPlayingFit {

    /**
     * True when a square artwork of [artworkSidePx] and the transport row of [transportWidthPx] sit side
     * by side in [contentWidthPx], with [gapPx] between the artwork and the text column.
     *
     * The artwork is assumed square: it is drawn at the cell's content height, and a wider cover would
     * only take more width, so this answer can only be too generous for a non-square one.
     */
    fun artworkFits(contentWidthPx: Int, artworkSidePx: Int, gapPx: Int, transportWidthPx: Int): Boolean =
        contentWidthPx - artworkSidePx - gapPx >= transportWidthPx

    /** True when the title, the artist line and the transport row stack within [contentHeightPx]. */
    fun artistFits(contentHeightPx: Int, titlePx: Int, artistPx: Int, transportPx: Int): Boolean =
        titlePx + artistPx + transportPx <= contentHeightPx
}
