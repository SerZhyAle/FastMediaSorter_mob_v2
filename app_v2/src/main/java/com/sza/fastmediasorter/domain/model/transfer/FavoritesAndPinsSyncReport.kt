package com.sza.fastmediasorter.domain.model.transfer

/**
 * FMSAND-5743: the outcome of one pull-merge-push sync cycle, one report per kind.
 *
 * The result dialog renders both reports side by side, so the orchestration returns them as one
 * typed carrier instead of threading two reports through the UI layer.
 */
data class FavoritesAndPinsSyncReport(
    val favorites: TransferReport,
    val pinnedStreams: TransferReport,
    val changed: Boolean
)
