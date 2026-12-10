package com.sza.fastmediasorter.ui.cameracapture.helpers

import android.content.Context
import android.provider.Settings
import android.view.Surface
import android.widget.Toast
import com.sza.fastmediasorter.R

/**
 * S5353: the camera host is portrait-locked (S0754). With auto-rotate on, the overlay controls follow
 * the sensor; with the system rotation locked to landscape the screen turns away from the user with no
 * visible reason, so this says why.
 */
object CameraPortraitNoticeManager {

    private const val AUTO_ROTATE_ON = 1

    fun showIfRotationLockedToLandscape(context: Context) {
        val resolver = context.contentResolver
        val autoRotate = Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, AUTO_ROTATE_ON)
        val userRotation = Settings.System.getInt(resolver, Settings.System.USER_ROTATION, Surface.ROTATION_0)
        val lockedToLandscape = autoRotate != AUTO_ROTATE_ON &&
            (userRotation == Surface.ROTATION_90 || userRotation == Surface.ROTATION_270)
        if (lockedToLandscape) {
            Toast.makeText(context.applicationContext, R.string.camera_portrait_lock_notice, Toast.LENGTH_LONG).show()
        }
    }
}
