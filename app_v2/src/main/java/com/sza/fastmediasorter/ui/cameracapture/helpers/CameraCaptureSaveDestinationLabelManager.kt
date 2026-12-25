package com.sza.fastmediasorter.ui.cameracapture.helpers

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import androidx.core.widget.TextViewCompat
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.usecase.SaveCapturedMediaUseCase
import com.sza.fastmediasorter.ui.cameracapture.CameraCaptureContract
import com.sza.fastmediasorter.ui.common.widget.OutlinedTextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * S0844: resolves and renders the save-destination and calling-scenario labels overlaid on
 * [com.sza.fastmediasorter.ui.cameracapture.CameraCaptureActivity]'s preview. Extracted from the
 * Activity to shed its detekt `LargeClass`/`TooManyFunctions` findings.
 */
class CameraCaptureSaveDestinationLabelManager(
    private val intent: Intent,
    private val flowManager: CameraCaptureFlowManager,
    private val saveCapturedMedia: SaveCapturedMediaUseCase,
    private val rotationManager: CameraOverlayRotationManager,
    private val destinationLabel: OutlinedTextView,
    private val scenarioLabel: OutlinedTextView,
    private val lifecycleScope: CoroutineScope,
) {

    private var refreshJob: Job? = null

    // The resolve suspends on settings and Room, so an older mode's answer could land after the
    // newer one; only the latest refresh may write the label.
    fun refresh() {
        refreshJob?.cancel()
        refreshJob = lifecycleScope.launch {
            val destinationName = resolveSaveDestinationName()
            if (destinationName.isNullOrBlank()) {
                destinationLabel.visibility = View.GONE
            } else {
                destinationLabel.text = destinationName
                destinationLabel.visibility = View.VISIBLE
                rotationManager.reapply()
            }
        }
    }

    /**
     * Makes the label open the folder picker. Only for a session whose target comes from the settings:
     * a folder named by the caller cannot be changed from here.
     */
    fun bindPicker(onPick: (isVideo: Boolean) -> Unit) {
        if (CameraCaptureContract.readDestinationLabel(intent) != null || !flowManager.multiCapture) return
        destinationLabel.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_folder, 0, 0, 0)
        TextViewCompat.setCompoundDrawableTintList(destinationLabel, ColorStateList.valueOf(Color.WHITE))
        val ripple = TypedValue()
        destinationLabel.context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
        destinationLabel.setBackgroundResource(ripple.resourceId)
        // The 12sp caption alone is too small a tap target.
        destinationLabel.minHeight =
            destinationLabel.resources.getDimensionPixelSize(R.dimen.touch_target_min_height)
        destinationLabel.gravity = Gravity.CENTER_VERTICAL
        destinationLabel.isFocusable = true
        destinationLabel.setOnClickListener { onPick(flowManager.isVideoMode) }
    }

    fun renderScenario() {
        val scenario = CameraCaptureContract.readScenario(intent)
        if (scenario.labelRes == 0) {
            scenarioLabel.visibility = View.GONE
        } else {
            scenarioLabel.text = scenarioLabel.context.getString(scenario.labelRes)
            scenarioLabel.visibility = View.VISIBLE
            rotationManager.reapply()
        }
    }

    // S0754: a caller that already knows the real save target (Browse, quick-capture widget) passes it
    // explicitly - the scratch output file's parent folder name is not the destination (e.g. an
    // app-private "Pictures" staging dir while the shot actually lands in "Downloads").
    private suspend fun resolveSaveDestinationName(): String? =
        CameraCaptureContract.readDestinationLabel(intent) ?: resolveDestinationNameFromFlow()

    // A stay-open session asks the saving chain itself, so the header cannot name a folder the shot
    // will not be written to.
    private suspend fun resolveDestinationNameFromFlow(): String? =
        if (flowManager.multiCapture) {
            saveCapturedMedia.firstTargetName(flowManager.isVideoMode)
        } else {
            flowManager.currentOutputFile()?.parentFile?.name
        }
}
