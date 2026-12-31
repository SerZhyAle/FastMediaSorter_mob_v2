package com.sza.fastmediasorter.core.capability

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraManager
import timber.log.Timber

/**
 * Whether the device has a camera a session can actually open.
 *
 * FEATURE_CAMERA_ANY can stay declared on a device whose cameras are absent or disabled, so the camera
 * id list is the check that says whether a camera-mode broadcast or capture has anything to open.
 */
object CameraDevicePresence {

    fun hasCameraDevice(context: Context): Boolean {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return false
        return try {
            manager.cameraIdList.isNotEmpty()
        } catch (e: CameraAccessException) {
            Timber.w(e, "CameraDevicePresence: camera id list refused, treating the device as camera-less")
            false
        }
    }
}
