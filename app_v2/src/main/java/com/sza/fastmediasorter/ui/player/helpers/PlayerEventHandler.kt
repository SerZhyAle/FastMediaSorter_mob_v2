package com.sza.fastmediasorter.ui.player.helpers

import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.error.ErrorSeverity
import com.sza.fastmediasorter.core.playback.resilience.StreamPlaybackSurface
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.mutation.Mutation
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.ui.player.MediaUnavailableDialog
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.ui.player.PlayerViewModel
import com.sza.fastmediasorter.ui.streams.StreamUnavailableDialog
import com.sza.fastmediasorter.util.AppErrorNotifier
import com.sza.fastmediasorter.util.showBoundTo
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.UUID

/**
 * Handles player error display and ViewModel event dispatching.
 * Extracted from PlayerActivity to reduce its size.
 */
class PlayerEventHandler(private val activity: PlayerActivity) {

    // Track any open error dialog so we can dismiss it if the Activity is destroyed
    // while the dialog is still showing (prevents WindowLeaked).
    private var activeDialog: androidx.appcompat.app.AlertDialog? = null

    // The loader emits ShowError and FinishActivity back to back; finishing at once used to discard
    // the error before its surface could load the settings it depends on.
    private val finishSequencer = PlayerErrorFinishSequencer {
        activity.finish()
    }

    /** True when an error or recovery dialog managed by this handler is currently on screen. */
    internal fun isErrorDialogShowing(): Boolean = activeDialog?.isShowing == true

    /** Must be called from PlayerActivity.onDestroy() to clean up open dialogs. */
    fun onDestroy() {
        activeDialog?.dismiss()
        activeDialog = null
    }

    fun handleEvent(event: PlayerViewModel.PlayerEvent) {
        when (event) {
            is PlayerViewModel.PlayerEvent.ShowError ->
                showError(event.message)
            is PlayerViewModel.PlayerEvent.ShowMessage ->
                Toast.makeText(activity, event.message, Toast.LENGTH_SHORT).show()
            is PlayerViewModel.PlayerEvent.FileModified ->
                recordDeleteMutation(event.filePath)
            is PlayerViewModel.PlayerEvent.ShowUndoSnackbar ->
                activity.undoOperationManager.showUndoSnackbar(event.operation)
            is PlayerViewModel.PlayerEvent.CloudAuthRequired ->
                showCloudAuthenticationError(event.provider)
            is PlayerViewModel.PlayerEvent.ShowMissingFileInfo -> {
                Toast.makeText(
                    activity,
                    activity.getString(R.string.file_not_found_playing_from_start, event.fileName),
                    Toast.LENGTH_LONG
                ).show()
            }
            PlayerViewModel.PlayerEvent.FinishActivity -> finishSequencer.requestFinish()
            is PlayerViewModel.PlayerEvent.CastStateChanged -> {
                val msg = if (event.isCasting && event.deviceName != null) {
                    activity.getString(com.sza.fastmediasorter.R.string.cast_connected, event.deviceName)
                } else if (!event.isCasting) {
                    activity.getString(com.sza.fastmediasorter.R.string.cast_disconnected)
                } else {
                    null
                }
                if (msg != null) Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
            }
            is PlayerViewModel.PlayerEvent.ShowVrInstallCta -> {
                showVrInstallCtaDialog()
            }
            PlayerViewModel.PlayerEvent.StopPlayback -> {
                activity._videoPlayerManager?.getPlayer()?.pause()
                activity.audioServiceController?.player?.pause()
                Toast.makeText(activity, R.string.playback_order_stopped, Toast.LENGTH_SHORT).show()
            }
            // S0162: rotation sensor toggled from player button
            is PlayerViewModel.PlayerEvent.ShowStreamUnavailable -> showStreamUnavailable(event)
            is PlayerViewModel.PlayerEvent.ShowMediaUnavailable ->
                showMediaUnavailable(event.fileName, event.gone, event.folderUnreachable)
            is PlayerViewModel.PlayerEvent.RotationSensorToggled -> {
                activity.onRotationSensorToggled(event.sensorEnabled)
            }
            // S0581: a list stream failed to play - offer retry / remove-from-list.
        }
    }

    /**
     * S0242 Phase 02: FileModified is fired only after a successful delete from
     * PlayerDeleteUndoCoordinator - journal it as Mutation.Delete so the Browse Reconciler picks it up
     * on its next onResume.
     *
     * S2151: lifted out of [handleEvent]'s when so that adding the media-unavailable branch did not
     * push that function past its cyclomatic ceiling.
     */
    private fun recordDeleteMutation(filePath: String) {
        val resourceId = activity.lifecycleManager.currentResourceId() ?: return
        val resourceType = activity.lifecycleManager.currentResourceType() ?: return
        activity.lifecycleManager.recordMutation(
            Mutation.Delete(
                resourceId = resourceId,
                canonicalPath = activity.lifecycleManager
                    .pathNormalizer()
                    .canonical(filePath, resourceType),
                opId = UUID.randomUUID().toString(),
                timestampMs = System.currentTimeMillis(),
            )
        )
    }

    fun showError(message: String, throwable: Throwable? = null) {
        activity.dismissHintOverlayForError()
        val presentationDone = finishSequencer.beginPresentation()
        val isInPip = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N &&
            activity.isInPictureInPictureMode
        if (activity.isFinishing || activity.isDestroyed || isInPip) {
            Timber.w("showError: Activity is finishing/destroyed/in PiP, skipping error dialog")
            presentationDone()
            return
        }

        // The dialog shows only [message], so the cause survives in the log alone.
        throwable?.let { Timber.w(it, "showError: %s", message) }

        activity.lifecycleScope.launch {
            val settings = activity.viewModel.getSettings()
            val isSlideshowActive = activity.viewModel.state.value.isSlideShowActive &&
                !activity.viewModel.state.value.isPaused

            if (settings.showDetailedErrors && !isSlideshowActive) {
                if (activity.isFinishing || activity.isDestroyed) {
                    Timber.w("showError: Activity finished during settings load, skipping dialog")
                    presentationDone()
                    return@launch
                }
                // S0118: keep the richer dialog surface, but do not expose raw stack traces to users.
                val dialog = com.sza.fastmediasorter.ui.dialog.ScrollableTextDialog.show(
                    context = activity,
                    title = activity.getString(R.string.error),
                    message = message
                )
                activeDialog = dialog
                if (dialog == null) presentationDone() else dialog.setOnDismissListener { presentationDone() }
            } else {
                AppErrorNotifier.show(
                    activity = activity,
                    message = message,
                    severity = ErrorSeverity.CRITICAL,
                    onDismissed = presentationDone,
                )
            }
        }
    }

    fun showErrorWithAction(message: String, actionLabel: String, onAction: () -> Unit) {
        activity.dismissHintOverlayForError()
        val presentationDone = finishSequencer.beginPresentation()
        val isInPip = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N &&
            activity.isInPictureInPictureMode
        if (activity.isFinishing || activity.isDestroyed || isInPip) {
            Timber.w("showErrorWithAction: Activity is finishing/destroyed/in PiP, skipping error")
            presentationDone()
            return
        }

        activity.lifecycleScope.launch {
            val settings = activity.viewModel.getSettings()
            val isSlideshowActive = activity.viewModel.state.value.isSlideShowActive &&
                !activity.viewModel.state.value.isPaused

            if (settings.showDetailedErrors && !isSlideshowActive) {
                if (activity.isFinishing || activity.isDestroyed) {
                    presentationDone()
                    return@launch
                }
                val dialog = com.sza.fastmediasorter.ui.dialog.ScrollableTextDialog.show(
                    context = activity,
                    title = activity.getString(R.string.error),
                    message = message,
                    actionButtonText = actionLabel,
                    onActionClick = onAction,
                )
                activeDialog = dialog
                if (dialog == null) presentationDone() else dialog.setOnDismissListener { presentationDone() }
            } else {
                AppErrorNotifier.showWithAction(
                    activity = activity,
                    message = message,
                    severity = ErrorSeverity.CRITICAL,
                    actionLabel = actionLabel,
                    onAction = onAction,
                    onDismissed = presentationDone,
                )
            }
        }
    }

    fun showFileNotFound(fileName: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        activity.dismissHintOverlayForError()
        try {
            val dialog = MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.file_not_found_title)
                .setMessage(activity.getString(R.string.player_file_not_found_message, fileName))
                .setPositiveButton(R.string.ok, null)
                .create()
            DialogKeyboardDelegate.applyTo(dialog) {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.performClick()
            }
            dialog.showBoundTo(activity)
        } catch (e: WindowManager.BadTokenException) {
            Timber.e(e, "PlayerEventHandler: showFileNotFound failed - bad window token")
        }
    }

    /**
     * S0581 / S5508: a stream did not respond; surface the STREAM-BANK 2.17 failure dialog with Retry,
     * redacted Copy report, Keep, and ownership-gated Hide or confirmed Delete.
     */
    private fun showStreamUnavailable(event: PlayerViewModel.PlayerEvent.ShowStreamUnavailable) {
        activity.dismissHintOverlayForError()
        val isInPip = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N &&
            activity.isInPictureInPictureMode
        if (isInPip) {
            Timber.w("showStreamUnavailable: in PiP mode - suppressing dialog, pausing player")
            activity._videoPlayerManager?.pause()
            return
        }
        activeDialog?.dismiss()
        activeDialog = StreamUnavailableDialog.show(
            activity = activity,
            request = StreamUnavailableDialog.Request(
                channelTitle = event.title,
                url = event.url,
                surface = StreamPlaybackSurface.FULL_SCREEN,
                ownership = event.ownership,
                offline = event.offline,
                detail = event.detail,
                onRetry = { activity.playVideo(event.url) },
                onHide = event.source?.let { source ->
                    {
                        activity.viewModel.hideStreamSource(source)
                        activity.finish()
                    }
                },
                onDeleteConfirmed = event.source?.let { source ->
                    {
                        activity.viewModel.removeStreamSource(source)
                        activity.finish()
                    }
                },
                onKeep = { activity.finish() },
            ),
        )
    }

    /**
     * S2151: a media file failed to load for a recognised network reason. Unlike
     * [showStreamUnavailable], dismissing this does NOT leave the player: the rest of the list is
     * usually alive, and ejecting the viewer over one unreachable file is a harsh answer to a
     * temporary outage (owner ruling, /ui-clarify 2026-08-27).
     */
    private fun showMediaUnavailable(
        fileName: String,
        gone: Boolean,
        folderUnreachable: Boolean = false,
    ) {
        activity.dismissHintOverlayForError()
        val isInPip = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N &&
            activity.isInPictureInPictureMode
        if (isInPip) {
            Timber.w("showMediaUnavailable: in PiP mode - suppressing dialog")
            return
        }
        if (folderUnreachable) {
            showFolderKnownUnreachable(fileName)
            return
        }
        // Removal is offered only for a file that is final AND actually saved: the host toggle would
        // otherwise add a gone file to favorites on a list where it was never saved.
        val offerRemove = gone && activity.viewModel.state.value.currentFile?.isFavorite == true
        activeDialog?.dismiss()
        activeDialog = MediaUnavailableDialog.show(
            activity = activity,
            fileName = fileName,
            gone = gone,
            offerRemoveFavorite = offerRemove,
            onRetry = {
                val current = activity.viewModel.state.value.currentFile
                if (current?.type == MediaType.VIDEO) {
                    activity.playVideo(current.path)
                } else {
                    activity.reloadCurrentImageInPlace()
                }
            },
            onRemoveFromFavorites = { activity.viewModel.toggleFavorite() },
            onDismiss = { },
        )
    }

    private fun showFolderKnownUnreachable(fileName: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        activeDialog?.dismiss()
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.player_folder_unreachable_title)
            .setMessage(activity.getString(R.string.player_folder_unreachable_message, fileName))
            .setPositiveButton(R.string.retry) { _, _ ->
                activity.viewModel.state.value.currentFile?.let { file ->
                    activity.imageLoadingManager.retryFromNetwork(file.path)
                }
            }
            .setNegativeButton(R.string.back) { _, _ -> activity.finish() }
            .setOnCancelListener { activity.finish() }
            .create()
        DialogKeyboardDelegate.applyTo(dialog) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.performClick()
        }
        dialog.showBoundTo(activity)
        activeDialog = dialog
    }

    fun showCloudAuthenticationError(providerName: String? = null) {
        activity.dialogHelper.showCloudAuthError(providerName) {
            when (providerName?.lowercase()) {
                "dropbox" -> activity.cloudAuthManager.launchDropboxSignIn()
                "google drive", "google_drive" -> activity.cloudAuthManager.launchGoogleSignIn()
                "onedrive" -> activity.cloudAuthManager.launchOneDriveSignIn()
                else -> Timber.w("Unknown provider for auth request: $providerName")
            }
        }
    }

    fun showUnsupportedFormatError(message: String, filePath: String, isLocalFile: Boolean) {
        if (activity.isFinishing || activity.isDestroyed) {
            Timber.w("showUnsupportedFormatError: Activity is finishing/destroyed, skipping dialog")
            return
        }
        activity.dismissHintOverlayForError()

        activity.lifecycleScope.launch {
            val settings = activity.viewModel.getSettings()
            val isSlideshowActive = activity.viewModel.state.value.isSlideShowActive &&
                !activity.viewModel.state.value.isPaused

            if (settings.showDetailedErrors && !isSlideshowActive) {
                if (activity.isFinishing || activity.isDestroyed) {
                    Timber.w("showUnsupportedFormatError: Activity finished during settings load, skipping dialog")
                    return@launch
                }
                if (isLocalFile) {
                    activeDialog = com.sza.fastmediasorter.ui.dialog.ScrollableTextDialog.show(
                        context = activity,
                        title = activity.getString(R.string.error),
                        message = message,
                        actionButtonText = activity.getString(R.string.open_in_external_player),
                        onActionClick = { activity.shareManager.openInExternalPlayer(filePath) }
                    )
                } else {
                    val networkMessage = "$message\n\n${activity.getString(R.string.unsupported_format_network_hint)}"
                    activeDialog = com.sza.fastmediasorter.ui.dialog.ScrollableTextDialog.show(
                        context = activity,
                        title = activity.getString(R.string.error),
                        message = networkMessage
                    )
                }
            } else {
                val toastMessage = if (isLocalFile) {
                    activity.getString(R.string.unsupported_format_use_external_player)
                } else {
                    activity.getString(R.string.unsupported_format_copy_to_local)
                }
                Toast.makeText(activity, toastMessage, Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Show VR install CTA dialog when 3D content is detected in standard flavor.
     *
     * S0232 - Play Store launch is intentionally disabled. The previous target package
     * `com.sza.fastmediasorter.vr` no longer exists (after S0232 the `vr` flavor and
     * `noLegal` share `applicationId = com.sza.fastmediasorter` with standard; S0250
     * 2026-05-19 archived the former `vrUnlicensed` flavor entirely), and the VR
     * edition is not published yet anyway. Quest VR builds, when published, will land on
     * Meta Horizon Store rather than Play Store - Play Store is not the correct target.
     *
     * TODO(S0232 §3 "vr re-suffix on Store publication"): wire the positive button to the
     * actual store listing once the VR edition is published. At that point the action
     * must dispatch to Meta Horizon Store (Quest) or Play Store (Android XR) based on
     * the runtime device profile, not a hard-coded Play Store URL.
     */
    private fun showVrInstallCtaDialog() {
        if (activity.isFinishing || activity.isDestroyed) return

        try {
            com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.vr_install_cta_title)
                .setMessage(R.string.vr_install_cta_message)
                // S0232: positive button removed - store launch is dead until VR edition ships.
                .setNegativeButton(R.string.vr_install_cta_dismiss) { dialog, _ ->
                    dialog.dismiss()
                }
                .setCancelable(true)
                .show()
        } catch (e: android.view.WindowManager.BadTokenException) {
            Timber.e(e, "showVrInstallCtaDialog: bad window token")
        }
    }
}
