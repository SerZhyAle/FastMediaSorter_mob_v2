package com.sza.fastmediasorter.ui.settings.helpers

import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.annotation.StringRes
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.databinding.FragmentSettingsGeneralBinding
import com.sza.fastmediasorter.domain.model.SettingsRestoreMode
import com.sza.fastmediasorter.domain.usecase.ImportSettingsUseCase
import com.sza.fastmediasorter.ui.dialog.SimpleValueChoiceDialog
import com.sza.fastmediasorter.ui.settings.SettingsViewModel
import com.sza.fastmediasorter.util.showBoundTo
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.FileNotFoundException

class GeneralSettingsImportExportHelper(
    private val binding: FragmentSettingsGeneralBinding,
    private val viewModel: SettingsViewModel,
    private val fragment: Fragment,
    private val importSettingsFileLauncher: ActivityResultLauncher<String>,
) {
    private val promptRestore = SettingsImportPromptRestoreManager(fragment.savedStateRegistry)

    /** Shows again the restore prompt a rotation closed. */
    fun restoreImportPrompt() = promptRestore.restore(::prepareImport)

    private fun getImportFailureMessage(error: Throwable): String {
        // Keep the missing-backup guidance specific without surfacing raw exception text.
        val fallback = if (error is FileNotFoundException) R.string.import_file_not_found else R.string.import_failed
        return fragment.getString(settingsRestoreMessage(error) ?: fallback)
    }

    fun showExportSettingsConfirmation() {
        MaterialAlertDialogBuilder(fragment.requireContext())
            .setTitle(R.string.export_settings_confirm_title)
            .setMessage(R.string.export_settings_confirm_message)
            .setPositiveButton(R.string.ok) { _, _ -> exportSettingsAfterReplaceCheck() }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(fragment)
    }

    /** Nothing is written from here: every choice ends in a confirmation that says what will change. */
    fun showImportSettingsChoice() {
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val options = listOfNotNull(
                SimpleValueChoiceDialog.Option(KEY_AUTO, fragment.getString(R.string.import_auto)),
                SimpleValueChoiceDialog.Option(KEY_BROWSE, fragment.getString(R.string.import_browse)),
                SimpleValueChoiceDialog.Option(KEY_PREVIOUS, fragment.getString(R.string.import_previous_settings))
                    .takeIf { viewModel.importSettingsUseCase.hasPreviousSettings() },
            )
            SimpleValueChoiceDialog(
                context = fragment.requireContext(),
                lifecycleOwner = fragment.viewLifecycleOwner,
                title = fragment.getString(R.string.import_method_title),
                options = options,
                currentKey = null,
                allowClear = false,
                onSelected = ::onImportMethodSelected,
            ).show()
        }
    }

    fun importSettingsFromUri(uri: android.net.Uri) = prepareImport(uri.toString())

    private fun onImportMethodSelected(key: String?) {
        when (key) {
            KEY_AUTO -> prepareImport(null)
            KEY_BROWSE -> {
                try {
                    importSettingsFileLauncher.launch("*/*")
                } catch (e: android.content.ActivityNotFoundException) {
                    Timber.w(e, "GeneralSettingsFragment: file picker not available")
                    Toast.makeText(fragment.requireContext(), R.string.save_logs_not_supported, Toast.LENGTH_LONG).show()
                }
            }
            KEY_PREVIOUS -> confirmOverwrite(R.string.import_previous_settings) {
                runImport { viewModel.importSettingsUseCase.restorePreviousSettings() }
            }
        }
    }

    private fun prepareImport(uri: String?) {
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            viewModel.importSettingsUseCase.prepare(uri)
                .onSuccess { confirmImport(uri, it) }
                .onFailure {
                    promptRestore.closed()
                    showImportFailure(it)
                }
        }
    }

    private fun confirmImport(source: String?, prepared: ImportSettingsUseCase.PreparedImport) {
        promptRestore.opened(source)
        val restore = { mode: SettingsRestoreMode ->
            promptRestore.closed()
            runImport { viewModel.importSettingsUseCase.apply(prepared, mode) }
        }
        val preview = prepared.preview
        if (preview == null) {
            confirmOverwrite(R.string.import_settings_confirm_title, onCancel = promptRestore::closed) {
                restore(SettingsRestoreMode.REPLACE)
            }
        } else {
            fragment.showSettingsRestorePreview(
                preview = preview,
                onCancel = promptRestore::closed,
                onConfirm = restore
            )
        }
    }

    private fun confirmOverwrite(@StringRes title: Int, onCancel: () -> Unit = {}, onConfirm: () -> Unit) {
        MaterialAlertDialogBuilder(fragment.requireContext())
            .setTitle(title)
            .setMessage(R.string.import_settings_confirm_message)
            .setPositiveButton(R.string.ok) { _, _ -> onConfirm() }
            .setNegativeButton(R.string.cancel) { _, _ -> onCancel() }
            .setOnCancelListener { onCancel() }
            .showBoundTo(fragment)
    }

    private fun runImport(action: suspend () -> Result<Unit>) {
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            action()
                .onSuccess {
                    Toast.makeText(fragment.requireContext(), R.string.import_success, Toast.LENGTH_LONG).show()
                    showRestartAfterImportDialog()
                }
                .onFailure(::showImportFailure)
        }
    }

    private fun showImportFailure(error: Throwable) {
        com.sza.fastmediasorter.ui.dialog.ScrollableTextDialog.show(
            context = fragment.requireContext(),
            title = fragment.getString(R.string.import_failed_title),
            message = getImportFailureMessage(error),
            showSave = false
        )
    }

    private fun exportSettings() {
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            try {
                val result = viewModel.exportSettingsUseCase()
                result.onSuccess {
                    Toast.makeText(fragment.requireContext(), fragment.getString(R.string.export_success), Toast.LENGTH_LONG).show()
                }.onFailure { error ->
                    Timber.w(error, "Export settings returned a failure result")
                    Toast.makeText(fragment.requireContext(), fragment.getString(R.string.export_failed), Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Export settings failed")
                Toast.makeText(fragment.requireContext(), fragment.getString(R.string.export_failed), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun exportSettingsAfterReplaceCheck() {
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            if (viewModel.exportSettingsUseCase.backupExists()) {
                showReplaceBackupConfirmation()
            } else {
                exportSettings()
            }
        }
    }

    private fun showReplaceBackupConfirmation() {
        MaterialAlertDialogBuilder(
            fragment.requireContext(),
            R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive,
        )
            .setTitle(R.string.export_replace_confirm_title)
            .setMessage(R.string.export_replace_confirm_message)
            .setPositiveButton(R.string.export_replace_confirm_action) { _, _ -> exportSettings() }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(fragment)
    }

    private fun showRestartAfterImportDialog() {
        MaterialAlertDialogBuilder(fragment.requireContext())
            .setTitle(R.string.restart_required_title)
            .setMessage(R.string.restart_required_message)
            .setPositiveButton(R.string.restart_now) { _, _ ->
                LocaleHelper.markReturnToSettings(fragment.requireContext())
                LocaleHelper.restartApp(fragment.requireActivity())
            }
            .setNegativeButton(R.string.restart_later) { dialog, _ -> dialog.dismiss() }
            .setCancelable(false)
            .showBoundTo(fragment)
    }

    private companion object {
        const val KEY_AUTO = "auto"
        const val KEY_BROWSE = "browse"
        const val KEY_PREVIOUS = "previous"
    }
}
