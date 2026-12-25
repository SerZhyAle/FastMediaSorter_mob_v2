package com.sza.fastmediasorter.ui.cameracapture.helpers

import android.content.Context
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.dialog.SimpleValueChoiceDialog
import com.sza.fastmediasorter.util.CaptureDestinationPolicy
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Lets the user choose, on the camera screen, where photos or videos are saved. The choice is the
 * same setting the Settings screen edits, so the two never disagree.
 */
class CameraDestinationPickerManager(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val helperFactory: CameraCaptureHelperFactory,
    private val onChanged: () -> Unit,
) {

    private var openJob: Job? = null

    fun show(isVideo: Boolean) {
        // A double tap must not stack two dialogs while the folder list is still loading.
        if (openJob?.isActive == true) return
        openJob = lifecycleOwner.lifecycleScope.launch {
            val currentId = helperFactory.captureDestinationId(isVideo)
            val folders = helperFactory.captureDestinationCandidates()
            val options = listOf(
                SimpleValueChoiceDialog.Option(DEFAULT_KEY, CaptureDestinationPolicy.CAMERA_FOLDER_LABEL),
            ) + folders.map { SimpleValueChoiceDialog.Option(it.id.toString(), it.name) }
            SimpleValueChoiceDialog(
                context = context,
                lifecycleOwner = lifecycleOwner,
                title = context.getString(R.string.widget_camera_quick_capture_pick_target),
                options = options,
                // A stored id whose folder is gone falls back to the camera folder, as saving does.
                currentKey = currentId?.takeIf { id -> options.any { it.key == id } } ?: DEFAULT_KEY,
            ) { key ->
                if (key != null) remember(isVideo, key.takeIf { it != DEFAULT_KEY })
            }.show()
        }
    }

    private fun remember(isVideo: Boolean, resourceId: String?) {
        lifecycleOwner.lifecycleScope.launch {
            helperFactory.rememberCaptureDestination(isVideo, resourceId)
            onChanged()
        }
    }

    private companion object {
        const val DEFAULT_KEY = "camera_folder"
    }
}
