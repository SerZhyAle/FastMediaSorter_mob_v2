package com.sza.fastmediasorter.ui.tourist.helpers

import android.view.View
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.tourist.SaveSpotResult
import com.sza.fastmediasorter.domain.model.tourist.SavedSpot

/**
 * FMSAND-5665: turns a save outcome into one message, each with the single action that resolves it -
 * rename a fresh spot, allow precise location, or open the list to free a place.
 */
class TouristSpotFeedbackManager(
    private val permissionManager: TouristPermissionManager,
    private val onRename: (SavedSpot) -> Unit,
    private val onManage: () -> Unit,
) {

    fun render(result: SaveSpotResult, anchor: View) {
        when (result) {
            is SaveSpotResult.Saved -> snackbar(anchor, R.string.tourist_spot_saved)
                .setAction(R.string.tourist_spot_action_rename) { onRename(result.spot) }
                .show()
            SaveSpotResult.NoFix -> snackbar(anchor, R.string.tourist_spot_error_no_precise_fix).show()
            SaveSpotResult.ApproximateOnly -> snackbar(anchor, R.string.tourist_spot_error_approximate)
                .setAction(R.string.tourist_spot_action_allow_precise) { permissionManager.requestPreciseLocation() }
                .show()
            SaveSpotResult.Full -> snackbar(anchor, R.string.tourist_spot_error_full)
                .setAction(R.string.tourist_spot_action_manage) { onManage() }
                .show()
        }
    }

    private fun snackbar(anchor: View, message: Int): Snackbar = Snackbar.make(anchor, message, Snackbar.LENGTH_LONG)
}
