package com.sza.fastmediasorter.ui.streams.helpers

import android.text.format.Formatter
import android.view.Menu
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.core.ui.DialogAccessibilityHelper
import com.sza.fastmediasorter.domain.model.transfer.FavoritesAndPinsSyncReport
import com.sza.fastmediasorter.ui.common.dialog.AppDialog
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.ui.streams.StreamSyncErrorKind
import com.sza.fastmediasorter.ui.streams.StreamSyncUiState
import com.sza.fastmediasorter.ui.streams.StreamsViewModel
import com.sza.fastmediasorter.util.showBoundToHost
import com.sza.fastmediasorter.utils.collectOnLifecycle
import timber.log.Timber

/**
 * FMSAND-5743: owns Streams overflow sync availability gating and progress/preview/result/auth
 * dialogs so [com.sza.fastmediasorter.ui.streams.StreamsActivity] stays a thin host.
 *
 * Confirm/cancel prompts go through [AppDialog] (themed DialogConfirm / DialogCancel action pair,
 * keyboard/D-pad/mouse contract, TalkBack initial focus, and safe window insets).
 */
class StreamSyncManager(
    private val activity: AppCompatActivity,
    private val viewModel: StreamsViewModel,
    private val capabilityAvailability: CapabilityAvailability,
) {

    private var activeDialog: AlertDialog? = null
    private var showingProgress = false
    private val marksText = StreamMarksReportTextFormatter(activity)

    fun isAvailable(): Boolean =
        capabilityAvailability.isStreamsAvailable() && capabilityAvailability.isCloudAvailable()

    fun updateMenuItem(menu: Menu) {
        menu.findItem(R.id.action_streams_sync)?.isVisible = isAvailable()
    }

    fun bind() {
        activity.collectOnLifecycle(viewModel.syncState, block = ::render)
    }

    fun onSyncRequested() {
        Timber.d("FMSAND-5743: streams menu sync tapped")
        if (!isAvailable()) return
        viewModel.onSyncRequested()
    }

    fun dismiss() {
        activeDialog?.dismiss()
        activeDialog = null
        showingProgress = false
    }

    private fun render(state: StreamSyncUiState) {
        when (state) {
            StreamSyncUiState.Idle -> dismiss()
            StreamSyncUiState.Preparing,
            StreamSyncUiState.Committing -> showProgress()
            is StreamSyncUiState.PreviewReady -> showPreview(state)
            StreamSyncUiState.SignInRequired -> showSignInPrompt()
            StreamSyncUiState.ConsentRequired -> showConsentPrompt()
            is StreamSyncUiState.Result -> showResult(state)
            is StreamSyncUiState.Failure -> showFailure(state)
        }
    }

    private fun showProgress() {
        if (showingProgress && activeDialog?.isShowing == true) return
        dismiss()
        activeDialog = AppDialog.progress(
            owner = activity,
            context = activity,
            title = activity.getString(R.string.streams_sync_progress),
            determinate = false,
        )
        showingProgress = true
    }

    private fun showPreview(state: StreamSyncUiState.PreviewReady) {
        dismiss()
        val fav = state.preview.favoritesPreview ?: return
        // With the marks sync on, the pinned half is out of the file run, so the preview must not mention it.
        val message = if (viewModel.hasMarksRun()) {
            activity.getString(
                R.string.stream_marks_preview_message,
                fav.totalInFile,
                fav.willBeAdded,
                fav.alreadyExisting,
            )
        } else {
            activity.getString(
                R.string.streams_sync_preview_message,
                fav.totalInFile,
                fav.willBeAdded,
                fav.alreadyExisting,
                state.preview.pinnedCount,
            )
        }
        showConfirmDialog(
            title = activity.getString(R.string.streams_sync_preview_title),
            message = message,
            confirmLabel = activity.getString(R.string.streams_sync_confirm),
            onConfirm = { viewModel.onSyncPreviewConfirmed(state.preview) },
        )
    }

    private fun showSignInPrompt() {
        dismiss()
        showConfirmDialog(
            title = activity.getString(R.string.streams_sync_preview_title),
            message = activity.getString(R.string.drive_channel_sign_in_required),
            confirmLabel = activity.getString(R.string.sign_in),
            onConfirm = { viewModel.onSyncSignInRequested(activity) },
        )
    }

    private fun showConsentPrompt() {
        dismiss()
        showConfirmDialog(
            title = activity.getString(R.string.streams_sync_preview_title),
            message = activity.getString(R.string.drive_channel_consent_required),
            confirmLabel = activity.getString(R.string.drive_channel_consent_allow),
            onConfirm = { viewModel.onSyncConsentRequested(activity) },
        )
    }

    private fun showConfirmDialog(
        title: CharSequence,
        message: CharSequence,
        confirmLabel: CharSequence,
        onConfirm: () -> Unit,
    ) {
        var confirmed = false
        val dialog = AppDialog.confirm(
            owner = activity,
            context = activity,
            title = title,
            message = message,
            confirmLabel = confirmLabel,
            onConfirm = {
                confirmed = true
                onConfirm()
            },
        )
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener {
            dialog.dismiss()
            viewModel.onSyncDismissed()
        }
        dialog.setOnDismissListener {
            if (activeDialog === dialog) {
                activeDialog = null
                showingProgress = false
            }
            if (!confirmed) viewModel.onSyncDismissed()
        }
        activeDialog = dialog
        showingProgress = false
    }

    private fun showResult(state: StreamSyncUiState.Result) {
        dismiss()
        val message = if (state.marks.isEmpty()) {
            state.report?.let(::formatFilesAndPins).orEmpty()
        } else {
            listOfNotNull(
                marksText.format(state.marks),
                state.report?.let {
                    activity.getString(
                        R.string.stream_marks_files_summary,
                        it.favorites.created,
                        it.favorites.skipped,
                    )
                },
            ).joinToString(separator = "\n\n")
        }
        showInfoDialog(activity.getString(R.string.streams_sync_result_title), message)
    }

    private fun formatFilesAndPins(report: FavoritesAndPinsSyncReport): String {
        val summary = activity.getString(
            R.string.streams_sync_result_summary,
            report.favorites.created,
            report.favorites.skipped,
            report.pinnedStreams.created,
            report.pinnedStreams.updated,
            report.pinnedStreams.skipped,
        )
        return if (report.changed) {
            summary
        } else {
            activity.getString(R.string.streams_sync_result_no_changes) + "\n\n" + summary
        }
    }

    private fun showFailure(state: StreamSyncUiState.Failure) {
        dismiss()
        val message = when (state.kind) {
            StreamSyncErrorKind.CHANNEL_OFF -> activity.getString(R.string.drive_channel_off_hint)
            StreamSyncErrorKind.DAILY_LIMIT -> activity.getString(R.string.drive_channel_daily_limit)
            StreamSyncErrorKind.NOT_ENOUGH_SPACE -> activity.getString(
                R.string.drive_channel_not_enough_space,
                Formatter.formatShortFileSize(activity, state.freeBytes ?: 0L),
            )
            StreamSyncErrorKind.INCOMPATIBLE_FILE -> activity.getString(R.string.data_transfer_error_incompatible)
            StreamSyncErrorKind.SIGN_IN_CANCELLED -> activity.getString(R.string.google_sign_in_cancelled)
            StreamSyncErrorKind.NETWORK_ERROR -> activity.getString(R.string.no_internet_connection)
            StreamSyncErrorKind.PLAY_SERVICES_UNAVAILABLE ->
                activity.getString(R.string.s5596_google_sign_in_unavailable_summary)
            StreamSyncErrorKind.AUTH_FAILED -> activity.getString(R.string.google_drive_authentication_failed)
            StreamSyncErrorKind.DRIVE_UNAVAILABLE -> activity.getString(R.string.data_transfer_error_drive)
        }
        val withMarks = if (state.marks.isEmpty()) message else marksText.format(state.marks) + "\n\n" + message
        showInfoDialog(activity.getString(R.string.streams_sync_preview_title), withMarks)
    }

    private fun showInfoDialog(title: CharSequence, message: CharSequence) {
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.ok) { _, _ -> viewModel.onSyncDismissed() }
            .create()
        dialog.setOnDismissListener {
            if (activeDialog === dialog) {
                activeDialog = null
                showingProgress = false
            }
            viewModel.onSyncDismissed()
        }
        dialog.showBoundToHost(activity)
        DialogKeyboardDelegate.applyTo(dialog, onHelp = null, onConfirm = {
            dialog.dismiss()
            viewModel.onSyncDismissed()
        })
        DialogAccessibilityHelper.applyInitialFocus(dialog)
        activeDialog = dialog
        showingProgress = false
    }
}
