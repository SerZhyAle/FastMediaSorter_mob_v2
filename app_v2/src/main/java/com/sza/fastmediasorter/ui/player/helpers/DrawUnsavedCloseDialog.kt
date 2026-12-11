package com.sza.fastmediasorter.ui.player.helpers

import android.app.Activity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.util.showBoundToHost

/**
 * S5124: the unsaved-close question of IMAGE-EDITOR rule 3. Cancel holds the default focus through the
 * theme's destructive marker, and no "skip confirmations" setting reaches this dialog.
 */
internal object DrawUnsavedCloseDialog {

    fun show(
        activity: Activity,
        deletesFile: Boolean,
        saveBlocked: Boolean = false,
        onSave: () -> Unit,
        onDiscard: () -> Unit,
    ) {
        val message = if (deletesFile) R.string.draw_unsaved_new_message else R.string.draw_unsaved_message
        val positiveLabel = if (saveBlocked) R.string.draw_overflow_save_new else R.string.save
        MaterialAlertDialogBuilder(activity, R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_UnsavedChanges)
            .setTitle(R.string.draw_unsaved_title)
            .setMessage(message)
            .setPositiveButton(positiveLabel) { _, _ -> onSave() }
            .setNeutralButton(R.string.draw_unsaved_discard) { _, _ -> onDiscard() }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(activity)
    }
}
