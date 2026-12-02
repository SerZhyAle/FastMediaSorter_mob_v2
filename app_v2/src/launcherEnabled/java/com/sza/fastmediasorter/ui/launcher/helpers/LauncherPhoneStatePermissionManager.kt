package com.sza.fastmediasorter.ui.launcher.helpers

import android.Manifest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.FragmentActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.common.permissions.canRequestPermission
import com.sza.fastmediasorter.ui.common.permissions.markPermissionRequested
import com.sza.fastmediasorter.ui.common.permissions.permissionRationaleNamed

/**
 * S5040: explains `READ_PHONE_STATE` in the app's own words before the platform asks for it.
 *
 * The SIM indicators of the launcher tray need the grant, and the tray asks for it by itself the first
 * time it is shown. The platform's own dialog calls this permission "make and manage phone calls", which
 * says nothing about signal bars - so the registry's paragraph (calls and messages are not touched)
 * comes first, the way `LauncherContactPickManager` does it for the contacts grant.
 *
 * Built in an Activity field initialiser, like `LauncherSensorPermissionManager`: a contract registered
 * after the Activity is STARTED throws. Whether the tray wants the grant stays the tray's decision
 * (Rule 3); this class only decides how the question is put.
 */
class LauncherPhoneStatePermissionManager(private val activity: FragmentActivity) {

    // Both tray placements (taskbar and top strip) ask on the same start, and one dialog serves them.
    private var explaining = false

    private val request = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /**
     * Shows the explanation and, on consent, the platform dialog. Does nothing when the grant is held,
     * was declined for good, or an explanation is already on screen.
     */
    fun explainThenAsk() {
        val blocked = explaining || activity.isFinishing || activity.isDestroyed ||
            !activity.canRequestPermission(PERMISSION)
        if (blocked) return
        explaining = true
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.permissions_required_title)
            .setMessage(activity.permissionRationaleNamed(PERMISSION))
            .setPositiveButton(R.string.grant_permissions) { _, _ ->
                markAsked()
                request.launch(PERMISSION)
            }
            .setNegativeButton(R.string.continue_anyway) { _, _ -> markAsked() }
            .setOnCancelListener { markAsked() }
            .setOnDismissListener { explaining = false }
            .show()
    }

    // The ask is automatic, not a tap, so a declined or dismissed explanation has to end it - otherwise
    // every launcher start repeats the dialog. The Permissions screen stays the way to grant it later.
    private fun markAsked() {
        activity.markPermissionRequested(PERMISSION)
    }

    private companion object {
        const val PERMISSION = Manifest.permission.READ_PHONE_STATE
    }
}
