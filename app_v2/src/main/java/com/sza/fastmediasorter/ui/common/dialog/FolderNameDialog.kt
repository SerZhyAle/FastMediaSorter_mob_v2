package com.sza.fastmediasorter.ui.common.dialog

import android.app.Activity
import android.os.Build
import android.text.InputType
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.util.showBoundToHost

private const val FORBIDDEN_FOLDER_NAME_CHARS = "/\\:*?\"<>|"

/**
 * Asks for the name of a new folder, offering [initialName]. OK stays disabled until the name is
 * usable, so [onConfirm] only ever receives a trimmed, valid name.
 */
fun showFolderNameDialog(activity: Activity, initialName: String = "", onConfirm: (String) -> Unit) {
    val inputLayout = TextInputLayout(
        activity,
        null,
        com.google.android.material.R.attr.textInputOutlinedStyle
    ).apply {
        hint = activity.getString(R.string.create_folder_hint)
        boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
        val horizontal = resources.getDimensionPixelSize(R.dimen.token_spacing_24)
        val vertical = resources.getDimensionPixelSize(R.dimen.token_spacing_16)
        setPadding(horizontal, vertical, horizontal, vertical)
    }
    val input = TextInputEditText(inputLayout.context).apply {
        inputType = InputType.TYPE_CLASS_TEXT
        // Suppress system autofill prompts (e.g. "Sign in with Google" on devices without an account):
        // this is a file-name field, so credential autofill is meaningless here.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        setText(initialName)
        selectAll()
    }
    inputLayout.addView(input)

    val dialog = MaterialAlertDialogBuilder(activity)
        .setTitle(R.string.create_folder_title)
        .setView(inputLayout)
        .setPositiveButton(R.string.ok) { _, _ -> onConfirm(input.text.toString().trim()) }
        .setNegativeButton(R.string.cancel, null)
        .showBoundToHost(activity)
    val okButton = dialog?.getButton(AlertDialog.BUTTON_POSITIVE)

    fun validate() {
        val name = input.text.toString().trim()
        val hasForbiddenChar = name.any { it in FORBIDDEN_FOLDER_NAME_CHARS }
        inputLayout.error = if (hasForbiddenChar) activity.getString(R.string.error_invalid_folder_name) else null
        okButton?.isEnabled = name.isNotEmpty() && !hasForbiddenChar
    }
    validate()
    input.doAfterTextChanged { validate() }
}
