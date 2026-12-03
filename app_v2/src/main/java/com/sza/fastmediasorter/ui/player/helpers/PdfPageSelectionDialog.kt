package com.sza.fastmediasorter.ui.player.helpers

import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.PdfPageSelection

/** Asks which pages of the open PDF to export, prefilled with the page on screen. */
internal object PdfPageSelectionDialog {

    fun show(
        activity: AppCompatActivity,
        currentPageIndex: Int,
        pageCount: Int,
        onSelected: (pageIndexes: List<Int>) -> Unit,
    ) {
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = activity.getString(R.string.pdf_export_pages_hint)
            setText((currentPageIndex + 1).toString())
            selectAll()
        }
        val confirm = {
            val pages = PdfPageSelection.parse(input.text.toString(), pageCount)
            if (pages == null) {
                val message = activity.getString(R.string.pdf_export_pages_invalid, pageCount)
                Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
            } else {
                onSelected(pages)
            }
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.pdf_export_selected_to_jpg)
            .setView(input)
            .setPositiveButton(R.string.ok) { _, _ -> confirm() }
            .setNegativeButton(R.string.cancel, null)
            .create()
        DialogKeyboardDelegate.applyTo(dialog) {
            confirm()
            dialog.dismiss()
        }
        dialog.showBoundTo(activity)
    }
}
