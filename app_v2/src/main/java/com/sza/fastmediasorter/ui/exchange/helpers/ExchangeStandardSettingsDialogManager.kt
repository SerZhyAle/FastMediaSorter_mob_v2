package com.sza.fastmediasorter.ui.exchange.helpers

import android.view.LayoutInflater
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.DialogExchangeStandardSettingsBinding
import com.sza.fastmediasorter.domain.exchange.StandardSettingsSerializer
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeSettingsGetResult
import com.sza.fastmediasorter.domain.model.ExchangeSettingsSaveResult
import com.sza.fastmediasorter.ui.common.dialog.keepActionRowWhole
import com.sza.fastmediasorter.ui.common.help.DialogHelpEntryManager
import com.sza.fastmediasorter.ui.exchange.MyDevicesViewModel
import com.sza.fastmediasorter.util.showBoundTo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Manages the dialog for selecting standard settings groups and performing Save as STANDARD and Read STANDARD.
 */
class ExchangeStandardSettingsDialogManager(
    private val activity: AppCompatActivity,
    private val viewModel: MyDevicesViewModel,
    private val scope: CoroutineScope
) {

    private var dialog: AlertDialog? = null
    private var confirmDialog: AlertDialog? = null
    private var binding: DialogExchangeStandardSettingsBinding? = null

    fun show(entry: DeviceExchangeAccountEntry) {
        dismiss()
        val view = DialogExchangeStandardSettingsBinding.inflate(LayoutInflater.from(activity))
        binding = view

        val built = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.exchange_standard_settings_title)
            .setView(view.root)
            .setPositiveButton(R.string.exchange_standard_settings_save_btn, null)
            .setNeutralButton(R.string.exchange_standard_settings_read_btn, null)
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(activity) ?: return
        built.keepActionRowWhole()
        DialogHelpEntryManager.attach(built, "dialog_exchange_standard_settings")

        dialog = built

        built.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            confirmAction(
                view = view,
                titleRes = R.string.exchange_standard_settings_save_confirm_title,
                messageRes = R.string.exchange_standard_settings_save_confirm_message,
                positiveBtnRes = R.string.exchange_standard_settings_save_btn,
            ) { groups -> performSave(entry, view, built, groups) }
        }
        built.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            confirmAction(
                view = view,
                titleRes = R.string.exchange_standard_settings_read_confirm_title,
                messageRes = R.string.exchange_standard_settings_read_confirm_message,
                positiveBtnRes = R.string.exchange_standard_settings_read_btn,
            ) { groups -> performRead(entry, view, built, groups) }
        }
        showDisclosure(entry, view)
    }

    // Item HB / EN: the text is chosen before the action, so it names what Save will do for this entry.
    private fun showDisclosure(entry: DeviceExchangeAccountEntry, view: DialogExchangeStandardSettingsBinding) {
        scope.launch {
            val sealed = viewModel.standardSettingsSealed(entry)
            view.textStandardSettingsDisclosure.setText(
                if (sealed) {
                    R.string.exchange_standard_settings_disclosure_sealed
                } else {
                    R.string.exchange_standard_settings_disclosure_plain
                }
            )
            view.textStandardSettingsDisclosure.isVisible = true
        }
    }

    private fun confirmAction(
        view: DialogExchangeStandardSettingsBinding,
        @StringRes titleRes: Int,
        @StringRes messageRes: Int,
        @StringRes positiveBtnRes: Int,
        onConfirm: (Set<String>) -> Unit
    ) {
        val groups = getSelectedGroups(view)
        if (groups.isEmpty()) {
            showStatus(view, activity.getString(R.string.exchange_standard_settings_no_groups))
            return
        }
        view.textStandardSettingsStatus.isVisible = false
        val groupLines = getSelectedGroupLabels(view).joinToString("\n") { "- $it" }
        val message = activity.getString(messageRes, groupLines)
        confirmDialog?.dismiss()
        val builtConfirm = MaterialAlertDialogBuilder(activity)
            .setTitle(titleRes)
            .setMessage(message)
            .setPositiveButton(positiveBtnRes) { _, _ -> onConfirm(groups) }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(activity) ?: return
        builtConfirm.keepActionRowWhole()
        confirmDialog = builtConfirm
        builtConfirm.setOnDismissListener {
            if (confirmDialog === builtConfirm) confirmDialog = null
        }
    }

    private fun getSelectedGroups(view: DialogExchangeStandardSettingsBinding): Set<String> {
        val selected = mutableSetOf<String>()
        if (view.cbGroupGeneral.isChecked) selected.add(StandardSettingsSerializer.GROUP_GENERAL)
        if (view.cbGroupAppearance.isChecked) selected.add(StandardSettingsSerializer.GROUP_APPEARANCE)
        if (view.cbGroupPlayback.isChecked) selected.add(StandardSettingsSerializer.GROUP_PLAYBACK)
        if (view.cbGroupShortcuts.isChecked) selected.add(StandardSettingsSerializer.GROUP_SHORTCUTS)
        if (view.cbGroupBehavior.isChecked) selected.add(StandardSettingsSerializer.GROUP_BEHAVIOR)
        return selected
    }

    private fun getSelectedGroupLabels(view: DialogExchangeStandardSettingsBinding): List<String> = buildList {
        if (view.cbGroupGeneral.isChecked) {
            add(activity.getString(R.string.exchange_standard_settings_group_general))
        }
        if (view.cbGroupAppearance.isChecked) {
            add(activity.getString(R.string.exchange_standard_settings_group_appearance))
        }
        if (view.cbGroupPlayback.isChecked) {
            add(activity.getString(R.string.exchange_standard_settings_group_playback))
        }
        if (view.cbGroupShortcuts.isChecked) {
            add(activity.getString(R.string.exchange_standard_settings_group_shortcuts))
        }
        if (view.cbGroupBehavior.isChecked) {
            add(activity.getString(R.string.exchange_standard_settings_group_behavior))
        }
    }

    private fun setBusy(view: DialogExchangeStandardSettingsBinding, dialog: AlertDialog, busy: Boolean) {
        view.progressStandardSettings.isVisible = busy
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = !busy
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = !busy
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = !busy
    }

    private fun performSave(
        entry: DeviceExchangeAccountEntry,
        view: DialogExchangeStandardSettingsBinding,
        dialog: AlertDialog,
        groups: Set<String>
    ) {
        setBusy(view, dialog, true)
        scope.launch {
            val result = viewModel.saveStandardSettings(entry, groups)
            setBusy(view, dialog, false)
            when (result) {
                is ExchangeSettingsSaveResult.Success -> {
                    Toast.makeText(
                        activity,
                        activity.getString(R.string.exchange_standard_settings_save_success),
                        Toast.LENGTH_SHORT
                    ).show()
                    dialog.dismiss()
                }
                is ExchangeSettingsSaveResult.Refused -> {
                    view.textStandardSettingsStatus.isVisible = true
                    view.textStandardSettingsStatus.text = refusalText(result.reason)
                }
                is ExchangeSettingsSaveResult.NotSent -> showStatus(view, messageText(result.message))
                is ExchangeSettingsSaveResult.Error -> {
                    view.textStandardSettingsStatus.isVisible = true
                    view.textStandardSettingsStatus.text = result.cause.message
                }
            }
        }
    }

    private fun performRead(
        entry: DeviceExchangeAccountEntry,
        view: DialogExchangeStandardSettingsBinding,
        dialog: AlertDialog,
        groups: Set<String>
    ) {
        setBusy(view, dialog, true)
        scope.launch {
            val result = viewModel.readStandardSettings(entry, groups)
            setBusy(view, dialog, false)
            when (result) {
                is ExchangeSettingsGetResult.Success -> {
                    Toast.makeText(
                        activity,
                        activity.getString(R.string.exchange_standard_settings_read_success),
                        Toast.LENGTH_SHORT
                    ).show()
                    dialog.dismiss()
                }
                is ExchangeSettingsGetResult.Refused -> {
                    view.textStandardSettingsStatus.isVisible = true
                    view.textStandardSettingsStatus.text = refusalText(result.reason)
                }
                is ExchangeSettingsGetResult.Unreadable -> showStatus(view, messageText(result.message))
                is ExchangeSettingsGetResult.Error -> {
                    view.textStandardSettingsStatus.isVisible = true
                    view.textStandardSettingsStatus.text = result.cause.message
                }
            }
        }
    }

    // Item EO: the server's `message` is diagnostic English and never shown; the row of item EP is.
    private fun refusalText(reason: String): String = messageText(ExchangeMessage.ofSettings(reason))

    private fun messageText(message: ExchangeMessage): String = ExchangeMessageText.twoParts(activity, message)

    private fun showStatus(view: DialogExchangeStandardSettingsBinding, text: String) {
        view.textStandardSettingsStatus.isVisible = true
        view.textStandardSettingsStatus.text = text
    }

    fun dismiss() {
        confirmDialog?.dismiss()
        confirmDialog = null
        dialog?.dismiss()
        dialog = null
        binding = null
    }
}
