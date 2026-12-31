package com.sza.fastmediasorter.ui.broadcast.helpers

import android.Manifest
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.broadcast.BroadcastMode
import com.sza.fastmediasorter.core.util.PermissionHelper
import timber.log.Timber

/** Says which grant a refused broadcast start was missing and, once final, where to give it. */
object BroadcastPermissionDenialManager {

    fun show(activity: AppCompatActivity, anchor: View, permission: String, mode: BroadcastMode) {
        Timber.w("Broadcast start permission denied: %s", permission)
        val messageRes = when (permission) {
            Manifest.permission.RECORD_AUDIO -> if (mode == BroadcastMode.VIDEO_ONLY) {
                // Camera only asks for the microphone just to stay foreground, it sends no sound (S3154).
                R.string.broadcast_permission_microphone_background_required
            } else {
                R.string.broadcast_permission_microphone_required
            }
            Manifest.permission.CAMERA -> R.string.broadcast_permission_camera_required
            else -> R.string.broadcast_permission_notifications_required
        }
        val snackbar = Snackbar.make(anchor, activity.getString(messageRes), Snackbar.LENGTH_LONG)
        // No rationale right after a refusal means the system will not prompt again.
        if (!ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)) {
            snackbar.setAction(R.string.perm_btn_open_system_settings) {
                PermissionHelper.launchAppDetailsSettings(activity)
            }
        }
        snackbar.show()
    }
}
