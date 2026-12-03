package com.sza.fastmediasorter.ui.launcher.helpers

import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.FragmentActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.common.permissions.canRequestPermission
import com.sza.fastmediasorter.ui.common.permissions.markPermissionRequested
import com.sza.fastmediasorter.ui.common.permissions.permissionRationaleNamed
import com.sza.fastmediasorter.util.showBoundTo

/**
 * S5040, S5067: explains a runtime permission in the app's own words before the platform asks for it.
 *
 * The launcher tray asks for `READ_PHONE_STATE` (SIM indicators) and `BLUETOOTH_CONNECT` (the connected
 * count) by itself the first time it is shown. The platform's own dialogs call them "make and manage phone
 * calls" and "find, connect to, and determine the relative position of nearby devices", which say nothing
 * about signal bars or a badge - so the registry's paragraph comes first, the way `LauncherContactPickManager`
 * does it for the contacts grant.
 *
 * Both asks usually arrive in the same tray pass, and one question at a time is all a person can answer: a
 * request that finds another explanation on screen, or the platform dialog still open, waits its turn.
 *
 * Built in an Activity field initialiser, like `LauncherSensorPermissionManager`: a contract registered
 * after the Activity is STARTED throws. Whether the tray wants a grant stays the tray's decision (Rule 3);
 * this class only decides how the question is put.
 */
class LauncherTrayPermissionManager(private val activity: FragmentActivity) {

    private val waiting = ArrayDeque<String>()
    private var explaining: String? = null

    // The next explanation must not open under the platform dialog that this one just launched.
    private var awaitingPlatform = false

    private val request = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        awaitingPlatform = false
        showNext()
    }

    /**
     * Queues the explanation for [permission] and, once nothing else is on screen, shows it and then the
     * platform dialog on consent. Does nothing when the grant is held, was declined for good, or is already
     * queued - both tray placements ask on the same start.
     */
    fun explainThenAsk(permission: String) {
        val duplicate = permission == explaining || permission in waiting
        val blocked = duplicate || activity.isFinishing || activity.isDestroyed ||
            !activity.canRequestPermission(permission)
        if (blocked) return
        waiting.addLast(permission)
        showNext()
    }

    private fun showNext() {
        if (explaining != null || awaitingPlatform) return
        val permission = nextAskable() ?: return
        explaining = permission
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.permissions_required_title)
            .setMessage(activity.permissionRationaleNamed(permission))
            .setPositiveButton(R.string.grant_permissions) { _, _ ->
                markAsked(permission)
                awaitingPlatform = true
                request.launch(permission)
            }
            .setNegativeButton(R.string.continue_anyway) { _, _ -> markAsked(permission) }
            .setOnCancelListener { markAsked(permission) }
            .setOnDismissListener {
                explaining = null
                showNext()
            }
            .showBoundTo(activity)
    }

    // A queued permission can be granted or ruled out between the queueing and its turn, so askability is
    // judged again here.
    private fun nextAskable(): String? {
        if (activity.isFinishing || activity.isDestroyed) waiting.clear()
        var found: String? = null
        while (found == null && waiting.isNotEmpty()) {
            val candidate = waiting.removeFirst()
            if (activity.canRequestPermission(candidate)) found = candidate
        }
        return found
    }

    // The ask is automatic, not a tap, so a declined or dismissed explanation has to end it - otherwise
    // every launcher start repeats the dialog. The Permissions screen stays the way to grant it later.
    private fun markAsked(permission: String) {
        activity.markPermissionRequested(permission)
    }
}
