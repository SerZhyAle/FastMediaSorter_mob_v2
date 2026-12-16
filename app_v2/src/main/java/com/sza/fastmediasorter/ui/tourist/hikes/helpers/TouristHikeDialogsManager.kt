package com.sza.fastmediasorter.ui.tourist.hikes.helpers

import android.app.Activity
import android.text.InputType
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.util.showBoundToHost

/**
 * FMSAND-5666: rename, delete and clear confirmations of the Hike Log. They only collect the answer;
 * what a rename or a deletion does is the ViewModel's.
 */
class TouristHikeDialogsManager(private val activity: Activity) {

    private var openDialog: AlertDialog? = null

    fun askTitle(currentTitle: String, onConfirm: (String) -> Unit) {
        val field = TextInputEditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 1
            setText(currentTitle)
            setSelection(currentTitle.length)
        }
        val layout = TextInputLayout(activity).apply {
            hint = activity.getString(R.string.tourist_hike_name_hint)
            addView(field)
        }
        val padding = activity.resources.getDimensionPixelSize(R.dimen.padding_normal)
        val container = FrameLayout(activity).apply {
            setPadding(padding, padding, padding, 0)
            val params = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            addView(layout, params)
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.tourist_hike_rename_title)
            .setView(container)
            .setPositiveButton(R.string.ok) { _, _ ->
                val typed = field.text?.toString()?.trim().orEmpty()
                if (typed.isNotEmpty()) onConfirm(typed)
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        show(dialog)
        field.requestFocus()
    }

    fun confirmDelete(title: String, onConfirm: () -> Unit) {
        show(
            MaterialAlertDialogBuilder(activity, DESTRUCTIVE_OVERLAY)
                .setTitle(R.string.tourist_hike_delete_title)
                .setMessage(title)
                .setPositiveButton(R.string.tourist_hike_delete) { _, _ -> onConfirm() }
                .setNegativeButton(R.string.cancel, null)
                .create(),
        )
    }

    fun confirmClear(onConfirm: () -> Unit) {
        show(
            MaterialAlertDialogBuilder(activity, DESTRUCTIVE_OVERLAY)
                .setTitle(R.string.tourist_hike_clear_log_title)
                .setMessage(R.string.tourist_hike_clear_log_message)
                .setPositiveButton(R.string.tourist_hike_clear_log) { _, _ -> onConfirm() }
                .setNegativeButton(R.string.cancel, null)
                .create(),
        )
    }

    fun dismiss() {
        openDialog?.dismiss()
        openDialog = null
    }

    private fun show(dialog: AlertDialog) {
        openDialog?.dismiss()
        openDialog = dialog
        dialog.showBoundToHost(activity)
    }

    private companion object {
        // The destructive overlay gives the positive button the DialogDestructive role (S0538 builder seam).
        val DESTRUCTIVE_OVERLAY = R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive
    }
}
