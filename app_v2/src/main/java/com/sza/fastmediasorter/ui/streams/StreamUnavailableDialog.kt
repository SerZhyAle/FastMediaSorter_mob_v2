package com.sza.fastmediasorter.ui.streams

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.clipboard.copyTextToClipboard
import com.sza.fastmediasorter.core.playback.resilience.StreamChannelOwnership
import com.sza.fastmediasorter.core.playback.resilience.StreamFailureCode
import com.sza.fastmediasorter.core.playback.resilience.StreamFailureDetail
import com.sza.fastmediasorter.core.playback.resilience.StreamFailureReason
import com.sza.fastmediasorter.core.playback.resilience.StreamFailureReport
import com.sza.fastmediasorter.core.playback.resilience.StreamPlaybackSurface
import com.sza.fastmediasorter.databinding.DialogStreamUnavailableBinding
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.util.showBoundToHost

/**
 * S1509 / S5508, STREAM-BANK 2.17 (`06` section 5.4, items AJ-AM): the one terminal
 * "Stream unavailable" dialog shared by the full-screen player and both inline-audio hosts.
 *
 * Offers Retry, Copy report (redacted, on request, leaving the dialog open), Keep (Back, outside
 * tap, and Escape also mean Keep), and at most one ownership action: Hide for catalog channels,
 * confirmed Delete for user-owned channels, or neither when ownership is unknown or the device is
 * offline.
 *
 * S4444: [showEnded] stays here for a broadcast ended by its owner.
 */
object StreamUnavailableDialog {

    /** Fourth-action decision derived from channel ownership and connectivity. */
    enum class OwnershipAction {
        HIDE,
        DELETE,
        NONE,
    }

    /** Inputs for showing the STREAM-BANK 2.17 failure dialog. */
    data class Request(
        val channelTitle: String,
        val url: String,
        val surface: StreamPlaybackSurface,
        val ownership: StreamChannelOwnership,
        val offline: Boolean,
        val detail: StreamFailureDetail? = null,
        val productVersion: String = BuildConfig.VERSION_NAME,
        val onRetry: () -> Unit,
        val onHide: (() -> Unit)? = null,
        val onDeleteConfirmed: (() -> Unit)? = null,
        val onKeep: () -> Unit,
    )

    internal fun resolveOwnershipAction(
        ownership: StreamChannelOwnership,
        offline: Boolean,
    ): OwnershipAction = when {
        offline -> OwnershipAction.NONE
        ownership == StreamChannelOwnership.CATALOG -> OwnershipAction.HIDE
        ownership == StreamChannelOwnership.USER_OWNED -> OwnershipAction.DELETE
        else -> OwnershipAction.NONE
    }

    /** Returns the shown dialog, or null when the host was already tearing down. */
    fun show(
        activity: AppCompatActivity,
        request: Request,
    ): AlertDialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val binding = DialogStreamUnavailableBinding.inflate(activity.layoutInflater)
        val titleRes =
            if (request.offline) R.string.streams_unavailable_offline_title else R.string.streams_unavailable_title
        val messageRes =
            if (request.offline) R.string.streams_unavailable_offline_message else messageFor(request.detail?.reason)
        binding.tvUnavailableMessage.text = activity.getString(messageRes, request.channelTitle)

        var handled = false
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(titleRes)
            .setView(binding.root)
            .setCancelable(true)
            .setOnCancelListener {
                if (!handled) {
                    handled = true
                    request.onKeep()
                }
            }
            .create()
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener {
            if (!handled) {
                handled = true
                request.onKeep()
            }
        }

        binding.btnRetry.setOnClickListener {
            handled = true
            dialog.dismiss()
            request.onRetry()
        }
        binding.btnKeep.setOnClickListener {
            handled = true
            dialog.dismiss()
            request.onKeep()
        }
        binding.btnCopyReport.setOnClickListener {
            val code = if (request.offline) StreamFailureCode.OFFLINE else request.detail?.code
            val report = StreamFailureReport.build(
                productVersion = request.productVersion,
                surface = request.surface,
                url = request.url,
                failureCode = code,
            ).format()
            activity.copyTextToClipboard(
                label = activity.getString(R.string.streams_unavailable_report_label),
                text = report,
            )
        }
        bindOwnershipAction(activity, binding, dialog, request) {
            handled = true
        }

        DialogKeyboardDelegate.applyTo(dialog) {
            binding.btnRetry.performClick()
        }
        return dialog.showBoundToHost(activity)
    }

    private fun bindOwnershipAction(
        activity: AppCompatActivity,
        binding: DialogStreamUnavailableBinding,
        dialog: AlertDialog,
        request: Request,
        markHandled: () -> Unit,
    ) {
        when (resolveOwnershipAction(request.ownership, request.offline)) {
            OwnershipAction.HIDE -> {
                val onHide = request.onHide ?: return
                binding.btnHide.isVisible = true
                binding.btnHide.setOnClickListener {
                    confirmHide(activity, request.channelTitle) {
                        markHandled()
                        dialog.dismiss()
                        onHide()
                    }
                }
            }
            OwnershipAction.DELETE -> {
                val onDeleteConfirmed = request.onDeleteConfirmed ?: return
                binding.btnDelete.isVisible = true
                binding.btnDelete.setOnClickListener {
                    StreamRemoveConfirmation.show(activity, request.channelTitle) {
                        markHandled()
                        dialog.dismiss()
                        onDeleteConfirmed()
                    }
                }
            }
            OwnershipAction.NONE -> Unit
        }
    }

    // Cancelling returns to the failure dialog, which stays open underneath.
    private fun confirmHide(activity: AppCompatActivity, channelTitle: String, onConfirm: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        val confirm = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.streams_hide_confirm_title)
            .setMessage(activity.getString(R.string.streams_hide_confirm_message, channelTitle))
            .setPositiveButton(R.string.streams_unavailable_hide) { _, _ -> onConfirm() }
            .setNegativeButton(R.string.cancel, null)
            .create()
        DialogKeyboardDelegate.applyTo(confirm) {
            confirm.getButton(AlertDialog.BUTTON_POSITIVE)?.performClick()
        }
        confirm.showBoundToHost(activity)
    }

    /**
     * S4444, LIVE-BROADCAST item T: the broadcast this channel plays was ended by its owner. Nothing failed, so the
     * dialog says so and offers the explicit reconnect the contract asks for instead of retrying on its own.
     * [removable] is false for a broadcast listed by the exchange directory, which is no saved row.
     */
    fun showEnded(
        activity: AppCompatActivity,
        channelTitle: String,
        removable: Boolean,
        onReconnect: () -> Unit,
        onRemove: () -> Unit,
        onDismiss: () -> Unit,
    ): AlertDialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.stream_broadcast_ended_title)
            .setMessage(activity.getString(R.string.stream_broadcast_ended_message, channelTitle))
            .setPositiveButton(R.string.stream_broadcast_reconnect) { _, _ -> onReconnect() }
            .setNegativeButton(R.string.close) { _, _ -> onDismiss() }
            .setOnCancelListener { onDismiss() }
        if (removable) builder.setNeutralButton(R.string.streams_remove) { _, _ -> onRemove() }
        val dialog = builder.create()
        DialogKeyboardDelegate.applyTo(dialog) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.performClick()
        }
        return dialog.showBoundTo(activity)
    }

    /**
     * Plain-word dialog for a final broadcast refusal (viewer limit reached or untrusted connection) without
     * exposing raw server addresses that truncate in a toast.
     */
    fun showBroadcastRefusal(
        activity: AppCompatActivity,
        messageRes: Int,
        onRetry: (() -> Unit)? = null,
        onDismiss: () -> Unit = {},
    ): AlertDialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        var handled = false
        val finish: () -> Unit = {
            if (!handled) {
                handled = true
                onDismiss()
            }
        }
        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.streams_unavailable_title)
            .setMessage(messageRes)
            .setOnCancelListener { finish() }
        if (onRetry != null) {
            builder.setPositiveButton(R.string.retry) { _, _ ->
                handled = true
                onRetry()
            }
            builder.setNegativeButton(R.string.close) { _, _ -> finish() }
        } else {
            builder.setPositiveButton(R.string.close) { _, _ -> finish() }
        }
        val dialog = builder.create()
        dialog.setOnDismissListener { finish() }
        DialogKeyboardDelegate.applyTo(dialog) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.performClick()
        }
        return dialog.showBoundTo(activity)
    }

    // STREAM-BANK 2.10 section 2.5: the message names the failure class in user words; a host that did not
    // answer, and a failure with no class, keep the "not responding" wording.
    private fun messageFor(reason: StreamFailureReason?): Int = when (reason) {
        StreamFailureReason.REFUSED -> R.string.streams_unavailable_refused_message
        StreamFailureReason.UNTRUSTED_CERTIFICATE -> R.string.streams_unavailable_certificate_message
        StreamFailureReason.DECODER -> R.string.streams_unavailable_decoder_message
        StreamFailureReason.UNREACHABLE, null -> R.string.streams_unavailable_message
    }
}
