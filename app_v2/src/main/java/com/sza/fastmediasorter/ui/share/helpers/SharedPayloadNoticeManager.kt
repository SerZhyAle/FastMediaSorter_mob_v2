package com.sza.fastmediasorter.ui.share.helpers

import android.app.Activity
import android.content.Context
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.util.showBoundToHost

/** S5123: tells the person what a share did not bring in, and asks about a message sent with files. */
class SharedPayloadNoticeManager(
    private val activity: Activity,
    private val dialogContext: Context,
    private val limits: ShareStagingLimits = ShareStagingLimits(),
) {

    fun reportSkipped(skipped: Map<ShareSkipReason, Int>) {
        if (skipped.isEmpty()) return
        val reasons = skipped.entries.joinToString("\n") { (reason, count) -> describe(reason, count) }
        val notice = dialogContext.getString(R.string.receive_share_skipped, reasons)
        Toast.makeText(activity, notice, Toast.LENGTH_LONG).show()
    }

    /** Back and an outside tap end in [onDeclined]: neither choice is made for the person. */
    fun askAboutMessage(message: String, onSave: () -> Unit, onFilesOnly: () -> Unit, onDeclined: () -> Unit) {
        MaterialAlertDialogBuilder(dialogContext)
            .setTitle(R.string.receive_share_message_title)
            .setMessage(preview(message))
            .setPositiveButton(R.string.receive_share_message_save) { _, _ -> onSave() }
            .setNegativeButton(R.string.receive_share_message_files_only) { _, _ -> onFilesOnly() }
            .setOnCancelListener { onDeclined() }
            .showBoundToHost(activity)
    }

    private fun describe(reason: ShareSkipReason, count: Int): String = when (reason) {
        ShareSkipReason.TOO_LARGE -> dialogContext.getString(R.string.receive_share_skipped_too_large, count)
        ShareSkipReason.TOO_MANY ->
            dialogContext.getString(R.string.receive_share_skipped_too_many, limits.maxItems, count)
        ShareSkipReason.REFUSED_SOURCE -> dialogContext.getString(R.string.receive_share_skipped_refused, count)
        ShareSkipReason.UNREADABLE -> dialogContext.getString(R.string.receive_share_skipped_unreadable, count)
    }

    companion object {
        private const val MAX_PREVIEW_CHARS = 500

        /** A message of any length shown in a dialog; the saved file always carries all of it. */
        fun preview(message: String): String =
            if (message.length <= MAX_PREVIEW_CHARS) message else message.take(MAX_PREVIEW_CHARS) + ".."
    }
}
