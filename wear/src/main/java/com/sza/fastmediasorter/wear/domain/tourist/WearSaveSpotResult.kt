package com.sza.fastmediasorter.wear.domain.tourist

/** FMSAND-5665: mirror of the phone's SaveSpotResult; the watch shows each as its own short message. */
sealed interface WearSaveSpotResult {

    data class Saved(val spot: WearSavedSpot) : WearSaveSpotResult

    data object NoFix : WearSaveSpotResult

    data object ApproximateOnly : WearSaveSpotResult

    data object Full : WearSaveSpotResult
}
