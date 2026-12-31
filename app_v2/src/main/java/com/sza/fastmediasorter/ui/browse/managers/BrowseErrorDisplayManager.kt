package com.sza.fastmediasorter.ui.browse.managers

import android.app.Activity
import android.content.Context
import android.view.View
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.error.ErrorSeverity
import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.domain.model.FileOperationType
import com.sza.fastmediasorter.domain.model.UndoOperation
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.ui.browse.BrowseEvent
import com.sza.fastmediasorter.ui.browse.transfer.TransferDoneMessage
import com.sza.fastmediasorter.ui.browse.transfer.TransferSkipSummary
import com.sza.fastmediasorter.ui.common.copy.UiMessageFamily
import com.sza.fastmediasorter.ui.common.copy.UiMessageProjector
import com.sza.fastmediasorter.ui.common.copy.UiMessageSpec
import com.sza.fastmediasorter.ui.common.dialog.AppDialog
import com.sza.fastmediasorter.ui.dialog.ScrollableTextDialog
import com.sza.fastmediasorter.ui.exchange.drive.DriveChannelBrowseDialogFragment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Manages error display, undo snackbar, and non-critical error filtering for BrowseActivity.
 *
 * Extracted from BrowseActivity (Wave 1.5 decomposition - IV.1).
 */
class BrowseErrorDisplayManager(
    private val activity: Activity,
    private val rootView: View,
    private val anchorView: View,
    private val settingsRepository: SettingsRepository,
    private val coroutineScope: CoroutineScope,
    private val onShowCloudAuthDialog: (CloudProvider) -> Unit,
    private val onUndoRequested: () -> Unit,
    private val getCurrentCloudProvider: () -> CloudProvider?,
    private val recoveryPrompters: BrowseRecoveryPrompters
) {

    /**
     * Show error message respecting showDetailedErrors setting.
     * If showDetailedErrors=true: shows ErrorDialog with copyable text and detailed info.
     * If showDetailedErrors=false: shows Toast (short notification).
     *
     * S4037: a typed SFTP host-key mismatch in [exception]'s chain takes the re-pin confirmation dialog
     * instead, whatever the setting says - it is a security decision, not diagnostics. Cancelling it
     * (or a pin with no owner left) renders the static message below as before.
     */
    fun showError(message: String, details: String?, exception: Throwable? = null) {
        // Check if this is a Google Drive authentication error
        if (message.contains("Google Drive authentication required", ignoreCase = true) ||
            message.contains("Not authenticated", ignoreCase = true)
        ) {
            val provider = getCurrentCloudProvider() ?: CloudProvider.GOOGLE_DRIVE
            onShowCloudAuthDialog(provider)
            return
        }

        if (isNonCriticalNetworkImageError(message, details, exception)) {
            Timber.d("BrowseErrorDisplayManager: Suppressed non-critical network image error: $message")
            return
        }

        val renderStatic = { renderError(message, details, exception) }
        if (!recoveryPrompters.hostKey.offer(activity, coroutineScope, exception, renderStatic)) renderStatic()
    }

    /** Prompts for a renewed resource PIN directly from Browse and runs [onAccepted] when saved. */
    fun offerResourcePin(resourceId: Long, onAccepted: () -> Unit) {
        val offered = recoveryPrompters.resourcePin.offer(
            activity = activity,
            scope = coroutineScope,
            resourceId = resourceId,
            onAccepted = onAccepted,
            onUnavailable = { renderError(activity.getString(R.string.error_network_pin_refused), null, null) },
        )
        if (!offered) {
            renderError(activity.getString(R.string.error_network_pin_refused), null, null)
        }
    }

    /**
     * S4231: the live paths to a resource of another own device all failed - say so and offer the folder
     * via Google Drive, the last channel (DEVICE-EXCHANGE item CO, strategic 3.4). Without a fragment host
     * the plain error is shown instead.
     */
    fun offerDriveChannel(event: BrowseEvent.OfferDriveChannel) {
        val host = activity as? FragmentActivity
        if (host == null) {
            renderError(event.message, null, null)
        } else {
            AppDialog.confirm(
                owner = host,
                context = host,
                title = host.getString(R.string.error),
                message = event.message,
                confirmLabel = host.getString(R.string.drive_channel_browse_open),
                onConfirm = {
                    DriveChannelBrowseDialogFragment.show(
                        host.supportFragmentManager,
                        event.exchangeResourceId,
                        event.resourceUri,
                        event.resourceName
                    )
                }
            )
        }
    }

    private fun renderError(message: String, details: String?, exception: Throwable?) {
        coroutineScope.launch {
            val settings = settingsRepository.getSettings().first()
            Timber.d("showError: showDetailedErrors=${settings.showDetailedErrors}, message=$message")

            if (settings.showDetailedErrors) {
                if (details != null) {
                    ScrollableTextDialog.show(
                        context = activity,
                        title = activity.getString(R.string.error),
                        message = message,
                        details = details,
                        reportableThrowable = exception
                    )
                } else {
                    // S0118: keep the richer dialog surface, but do not expose raw stack traces.
                    ScrollableTextDialog.show(
                        context = activity,
                        title = activity.getString(R.string.error),
                        message = message,
                        reportableThrowable = exception
                    )
                }
            } else {
                // S0118: route the short copy through UiMessageProjector so all error
                // surfaces share the same Snackbar formula and severity defaults.
                UiMessageProjector.showShort(
                    activity = activity,
                    spec = UiMessageSpec(
                        family = UiMessageFamily.ERROR,
                        shortMessage = message,
                    ),
                    severity = ErrorSeverity.CRITICAL,
                )
            }
        }
    }

    fun isNonCriticalNetworkImageError(
        message: String,
        details: String?,
        exception: Throwable?
    ): Boolean {
        val messages = mutableListOf<String>()
        messages.add(message)
        if (!details.isNullOrBlank()) {
            messages.add(details)
        }

        var current = exception
        var depth = 0
        while (current != null && depth < 12) {
            messages.add(current.message ?: "")
            current = current.cause
            depth++
        }

        val hasNetworkContext = messages.any { msg ->
            msg.contains("NetworkFileDataFetcher", ignoreCase = true) ||
                msg.contains("Failed to load network file:", ignoreCase = true) ||
                msg.contains("smb://", ignoreCase = true) ||
                msg.contains("sftp://", ignoreCase = true) ||
                msg.contains("ftp://", ignoreCase = true)
        }

        if (!hasNetworkContext) return false

        return messages.any { msg ->
            msg.contains("Invalid/corrupted image data", ignoreCase = true) ||
                msg.contains("Corrupted image data:", ignoreCase = true) ||
                msg.contains("Request cancelled", ignoreCase = true) ||
                msg.contains("Failed to decode", ignoreCase = true) ||
                msg.contains("DecodeException", ignoreCase = true) ||
                msg.contains("ImageDecoder", ignoreCase = true) ||
                msg.contains("HEIC", ignoreCase = true) ||
                msg.contains("HEIF", ignoreCase = true) ||
                msg.contains("AVIF", ignoreCase = true) ||
                msg.contains("JXL", ignoreCase = true)
        }
    }

    /**
     * Show Snackbar with operation description and Undo button.
     */
    fun showUndoSnackbar(operation: UndoOperation) {
        if (activity.isFinishing || activity.isDestroyed) return

        val description = formatUndoDescription(activity, operation) ?: return
        val dateNotice = TransferSkipSummary.takePendingDateNotice()
        val text = listOfNotNull(description, dateNotice).joinToString("\n")
        val duration = if (dateNotice == null) UNDO_SNACKBAR_DURATION_MS else UNDO_WITH_NOTICE_DURATION_MS

        val snackbar = Snackbar.make(rootView, text, duration)
            .setAction(activity.getString(R.string.undo)) {
                onUndoRequested()
            }
        // Material caps the text at two lines, which would cut the date notice.
        if (dateNotice != null) snackbar.setTextMaxLines(Int.MAX_VALUE)
        if (anchorView.isVisible) {
            snackbar.setAnchorView(anchorView)
        }
        snackbar.show()
    }

    companion object {
        internal const val UNDO_SNACKBAR_DURATION_MS = 5_000

        // Still inside the undo window, so the button never outlives what it can reverse.
        private const val UNDO_WITH_NOTICE_DURATION_MS = 8_000

        internal fun extractDisplayName(rawPath: String): String {
            val trimmed = rawPath.trimEnd('/')
            val afterSlash = trimmed.substringAfterLast('/')
            val decoded = afterSlash.substringAfterLast("%2F").substringAfterLast("%2f")
            return decoded.ifBlank { afterSlash }
        }

        internal fun formatUndoDescription(context: Context, operation: UndoOperation): String? {
            if (operation.type == FileOperationType.ARCHIVE) return null
            val singleItemPath = operation.sourceFiles.singleOrNull()?.takeIf { operation.sourceDirectories.isEmpty() }
                ?: operation.sourceDirectories.singleOrNull()?.takeIf { operation.sourceFiles.isEmpty() }
            val singleName = singleItemPath?.let(::extractDisplayName)?.takeIf { it.isNotBlank() }
            return if (singleName != null) {
                formatSingleItemUndo(context, operation.type, singleName)
            } else {
                formatMultiItemUndo(context, operation)
            }
        }

        private fun formatSingleItemUndo(context: Context, type: FileOperationType, name: String): String? =
            when (type) {
                FileOperationType.COPY -> context.getString(R.string.undo_snackbar_copied_single, name)
                FileOperationType.MOVE -> context.getString(R.string.undo_snackbar_moved_single, name)
                FileOperationType.DELETE -> context.getString(R.string.undo_snackbar_deleted_single, name)
                FileOperationType.RENAME -> context.getString(R.string.undo_snackbar_renamed_single, name)
                FileOperationType.ARCHIVE -> null
            }

        private fun formatMultiItemUndo(context: Context, operation: UndoOperation): String? {
            val count = (operation.sourceFiles.size + operation.sourceDirectories.size).coerceAtLeast(1)
            return when (operation.type) {
                FileOperationType.DELETE ->
                    TransferDoneMessage.format(context, FileOperationType.DELETE, count)
                FileOperationType.COPY -> {
                    val destination = operation.destinationFolder?.substringAfterLast('/') ?: "destination"
                    context.resources.getQuantityString(
                        R.plurals.msg_copy_success_count_plural,
                        count,
                        count,
                        destination
                    )
                }
                FileOperationType.MOVE -> {
                    val destination = operation.destinationFolder?.substringAfterLast('/') ?: "destination"
                    TransferDoneMessage.movedTo(context, count, destination)
                }
                FileOperationType.RENAME ->
                    context.resources.getQuantityString(R.plurals.renamed_n_files_plural, count, count)
                FileOperationType.ARCHIVE -> null
            }
        }
    }
}
