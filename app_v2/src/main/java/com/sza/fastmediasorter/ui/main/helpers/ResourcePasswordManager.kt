package com.sza.fastmediasorter.ui.main.helpers

import android.content.Context
import android.view.LayoutInflater
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.ui.resourceeditor.ResourceEditorActivity
import com.sza.fastmediasorter.util.showBoundToHost
import timber.log.Timber

/**
 * Handles PIN protection dialogs for resource access and editing.
 * Validates entered PINs and triggers appropriate actions on success.
 * 
 * Responsibilities:
 * - Show PIN dialog for Browse/Slideshow access
 * - Show PIN dialog before editing resource
 * - Validate PIN and show error if incorrect
 * - Auto-focus password field and show keyboard
 */
class ResourcePasswordManager(
    private val context: Context,
    private val layoutInflater: LayoutInflater
) {

    /**
     * Check PIN and execute custom action on success.
     *
     * @param resource The protected resource
     * @param onDismissedWithoutPin Callback invoked when the dialog goes away without a correct PIN
     * @param onPasswordValidated Callback invoked when PIN is correct
     */
    fun checkResourcePin(
        resource: MediaResource,
        onDismissedWithoutPin: () -> Unit = {},
        onPasswordValidated: () -> Unit,
    ) {
        showPinDialog(
            title = resource.name,
            correctPin = resource.accessPin ?: "",
            onSuccess = {
                Timber.d("PIN validated for resource action: ${resource.name}")
                onPasswordValidated()
            },
            onDismissedWithoutPin = onDismissedWithoutPin,
        )
    }

    /** Runs [action] at once for an open resource and after the PIN for a protected one. */
    fun runBehindPin(resource: MediaResource, action: () -> Unit) {
        if (resource.isPinProtected) {
            checkResourcePin(resource, onPasswordValidated = action)
        } else {
            action()
        }
    }
    
    /**
     * Check PIN before accessing resource (Browse or Slideshow).
     * 
     * @param resource The resource to access
     * @param forSlideshow True if starting slideshow, false for browse
     * @param onPasswordValidated Callback when PIN is correct, receives resourceId and forSlideshow flag
     */
    fun checkResourcePassword(
        resource: MediaResource,
        forSlideshow: Boolean,
        onPasswordValidated: (resourceId: Long, forSlideshow: Boolean) -> Unit
    ) {
        showPinDialog(
            title = resource.name,
            correctPin = resource.accessPin ?: "",
            onSuccess = {
                Timber.d("PIN validated for resource: ${resource.name}, forSlideshow=$forSlideshow")
                onPasswordValidated(resource.id, forSlideshow)
            }
        )
    }
    
    /**
     * Check PIN before editing resource.
        * Opens ResourceEditorActivity on success.
     * 
     * @param resource The resource to edit
     */
    fun checkResourcePinForEdit(resource: MediaResource) {
        showPinDialog(
            title = resource.name,
            correctPin = resource.accessPin ?: "",
            onSuccess = {
                Timber.d("PIN validated for editing resource: ${resource.name}")
                context.startActivity(ResourceEditorActivity.createEditIntent(context, resource.id))
            }
        )
    }
    
    /**
     * Generic PIN dialog with validation.
     * 
     * @param title Dialog title (usually resource name)
     * @param correctPin Expected PIN
     * @param onSuccess Callback when PIN is correct
     * @param onDismissedWithoutPin Callback when the dialog goes away without a correct PIN
     */
    private fun showPinDialog(
        title: String,
        correctPin: String,
        onSuccess: () -> Unit,
        onDismissedWithoutPin: () -> Unit = {},
    ) {
        // SOURCE-PIN 0.1 rule 3: with no PIN to compare against, an empty entry must not open anything.
        if (correctPin.isBlank()) {
            showPinMissingDialog(title, onDismissedWithoutPin)
            return
        }
        // Inflate dialog layout
        val dialogView = layoutInflater.inflate(R.layout.dialog_access_password, null)
        val etPassword = dialogView.findViewById<TextInputEditText>(R.id.etPassword)
        val tilPassword = dialogView.findViewById<TextInputLayout>(R.id.tilPassword)
        
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setView(dialogView)
            .setPositiveButton(R.string.ok, null) // Set to null to override click
            .setNegativeButton(R.string.cancel, null)
            .create()
        // Enter reuses the OK button's click, so the PIN validation runs from the keyboard too;
        // the focused PIN field consumes Space before the delegate's toggle can fire.
        DialogKeyboardDelegate.applyTo(dialog) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.performClick()
        }

        var validated = false
        // Dismiss rather than cancel: the Cancel button and the keyboard's dismiss key never raise a cancel.
        dialog.setOnDismissListener { if (!validated) onDismissedWithoutPin() }

        dialog.setOnShowListener {
            val okButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            okButton.setOnClickListener {
                val enteredPin = etPassword.text.toString()
                
                if (enteredPin == correctPin) {
                    validated = true
                    dialog.dismiss()
                    onSuccess()
                } else {
                    // PIN incorrect - show error
                    tilPassword.error = context.getString(R.string.pin_incorrect)
                    Timber.w("Incorrect PIN entered for: $title")
                }
            }
            
            // Show keyboard and focus on password field
            etPassword.requestFocus()
            dialog.window?.setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
            )
        }

        dialog.showBoundToHost(context)
    }

    /** Says why a resource whose PIN data is gone stays locked; the requested action is not run. */
    private fun showPinMissingDialog(title: String, onDismissed: () -> Unit) {
        Timber.w("PIN data missing, resource stays locked: $title")
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setMessage(R.string.pin_data_missing_message)
            .setPositiveButton(R.string.ok, null)
            .create()
        DialogKeyboardDelegate.applyTo(dialog) { dialog.dismiss() }
        dialog.setOnDismissListener { onDismissed() }
        dialog.showBoundToHost(context)
    }
}
