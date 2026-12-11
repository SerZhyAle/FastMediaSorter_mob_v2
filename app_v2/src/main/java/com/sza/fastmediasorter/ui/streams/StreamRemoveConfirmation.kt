package com.sza.fastmediasorter.ui.streams

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.util.showBoundToHost

/**
 * S1424 / S5508: the confirmed delete dialog for a user-owned stream channel, raised from
 * wherever a channel can be deleted (Streams screen, launcher desktop, failure dialog).
 *
 * Uses the destructive theme overlay so the confirm button renders in the destructive red slot and
 * default focus lands on the safe negative button (S4051).
 */
object StreamRemoveConfirmation {

    fun show(
        activity: AppCompatActivity,
        title: String,
        onCancel: () -> Unit = {},
        onConfirm: () -> Unit,
    ): AlertDialog? {
        // The dialog outlives the tap that asked for it, so a host already tearing down must not
        // attach a window.
        if (activity.isFinishing || activity.isDestroyed) return null
        val dialog = MaterialAlertDialogBuilder(
            activity,
            R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive,
        )
            .setTitle(R.string.streams_unavailable_delete)
            .setMessage(activity.getString(R.string.streams_delete_confirm_message, title))
            .setPositiveButton(R.string.streams_unavailable_delete) { _, _ -> onConfirm() }
            .setNegativeButton(R.string.cancel) { _, _ -> onCancel() }
            .setOnCancelListener { onCancel() }
            .create()
        DialogKeyboardDelegate.applyTo(dialog) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.performClick()
        }
        return dialog.showBoundToHost(activity)
    }
}
