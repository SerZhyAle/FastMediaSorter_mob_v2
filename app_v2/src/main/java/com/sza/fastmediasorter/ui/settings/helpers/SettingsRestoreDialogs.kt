package com.sza.fastmediasorter.ui.settings.helpers

import androidx.annotation.StringRes
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.SettingsRestoreException
import com.sza.fastmediasorter.domain.model.SettingsRestoreFailure
import com.sza.fastmediasorter.domain.model.SettingsRestoreMode
import com.sza.fastmediasorter.domain.model.SettingsRestorePreview
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeTimeFormatter
import com.sza.fastmediasorter.util.showBoundTo

/** The message for a refused or undone restore, or null when [error] carries no restore reason. */
@StringRes
fun settingsRestoreMessage(error: Throwable): Int? = when ((error as? SettingsRestoreException)?.reason) {
    SettingsRestoreFailure.FILE_TOO_LARGE -> R.string.restore_error_too_large
    SettingsRestoreFailure.FILE_DAMAGED -> R.string.restore_error_damaged
    SettingsRestoreFailure.NEWER_VERSION -> R.string.restore_error_newer_version
    SettingsRestoreFailure.SNAPSHOT_FAILED -> R.string.restore_error_snapshot
    SettingsRestoreFailure.ROLLBACK_FAILED -> R.string.restore_error_rollback
    null -> null
}

/** Shows what a checked backup holds and what each mode does; shared by the file and Drive restores. */
fun Fragment.showSettingsRestorePreview(
    preview: SettingsRestorePreview,
    onCancel: () -> Unit,
    onConfirm: (SettingsRestoreMode) -> Unit,
) {
    val contents = getString(
        R.string.restore_preview_message,
        // The file stores UTC, old ones included; the person reads their own clock.
        ExchangeTimeFormatter.formatLocalDateTime(requireContext(), preview.createdAt).orEmpty(),
        preview.deviceModel,
        preview.resourceCount,
        preview.favoritesCount,
        preview.skippedSettings
    ) + "\n\n" + getString(R.string.restore_preview_secrets_excluded)
    val builder = MaterialAlertDialogBuilder(requireContext())
        .setTitle(R.string.restore_confirm_title)
        .setPositiveButton(R.string.replace) { _, _ -> onConfirm(SettingsRestoreMode.REPLACE) }
        .setNegativeButton(R.string.cancel) { _, _ -> onCancel() }
        .setOnCancelListener { onCancel() }
    if (preview.canMerge) {
        builder.setMessage("$contents\n\n${getString(R.string.restore_preview_merge)}")
            .setNeutralButton(R.string.restore_mode_merge) { _, _ -> onConfirm(SettingsRestoreMode.MERGE) }
    } else {
        builder.setMessage(contents)
    }
    builder.showBoundTo(this)
}
