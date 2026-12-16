package com.sza.fastmediasorter.domain.model.tourist

/** FMSAND-5665: why a save did or did not happen; the screen turns each into its own message. */
sealed interface SaveSpotResult {

    data class Saved(val spot: SavedSpot) : SaveSpotResult

    /** No position yet, or one too coarse to walk back to. */
    data object NoFix : SaveSpotResult

    /** Only approximate location is granted; a spot saved from it could be hundreds of metres off. */
    data object ApproximateOnly : SaveSpotResult

    data object Full : SaveSpotResult
}
