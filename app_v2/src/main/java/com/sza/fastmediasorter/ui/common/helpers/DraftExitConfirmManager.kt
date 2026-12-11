package com.sza.fastmediasorter.ui.common.helpers

import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.util.showBoundTo

/** S5361: leaving a composer that holds unsent content asks first; an empty form closes at once. */
class DraftExitConfirmManager(
    private val activity: AppCompatActivity,
    private val hasDraft: () -> Boolean,
) {

    /** Routes system back through [leave]; toolbar and Close buttons call [leave] themselves. */
    fun interceptBack() {
        activity.onBackPressedDispatcher.addCallback(activity) { leave() }
    }

    fun leave() {
        if (!hasDraft()) {
            activity.finish()
            return
        }
        MaterialAlertDialogBuilder(activity, R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive)
            .setTitle(R.string.compose_discard_title)
            .setMessage(R.string.compose_discard_message)
            .setPositiveButton(R.string.compose_discard_action) { _, _ -> activity.finish() }
            .setNegativeButton(R.string.compose_discard_keep, null)
            .showBoundTo(activity)
    }
}
