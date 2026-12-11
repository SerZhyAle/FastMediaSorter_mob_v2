package com.sza.fastmediasorter.core.util

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.FileOperationType
import com.sza.fastmediasorter.domain.transfer.TransferFailureDigest

/**
 * The readable body of a failed-transfer dialog: the reason, the file names and the destination by
 * its resource name. Paths and exception text stay in the dialog's details section.
 */
object TransferFailureText {

    private const val MAX_LISTED_FILES = 5

    fun titleRes(operationType: FileOperationType): Int = when (operationType) {
        FileOperationType.COPY -> R.string.error_operation_title_copy
        FileOperationType.MOVE -> R.string.error_operation_title_move
        FileOperationType.DELETE -> R.string.error_operation_title_delete
        else -> R.string.error_operation_failed
    }

    /** Null when [technicalText] carries no transfer blocks. */
    fun fromBlocks(context: Context, technicalText: String, destinationName: String?): String? =
        TransferFailureDigest.parse(technicalText)?.let { build(context, it, destinationName) }

    fun build(context: Context, digest: TransferFailureDigest, destinationName: String?): String {
        val destination = destinationName?.takeIf { it.isNotBlank() }
        return buildString {
            if (digest.destinationUnavailable && destination != null) {
                append(context.getString(R.string.transfer_failure_folder_unavailable, destination))
            } else {
                append(FileOperationErrorFormatter.plainReason(context, digest.firstError))
            }
            if (digest.fileNames.isNotEmpty()) {
                append("\n\n").append(context.getString(R.string.failed_files)).append(':')
                digest.fileNames.take(MAX_LISTED_FILES).forEach { append("\n• ").append(it) }
                val hidden = digest.fileNames.size - MAX_LISTED_FILES
                if (hidden > 0) append('\n').append(context.getString(R.string.and_more_files, hidden))
            }
            if (destination != null) {
                append("\n\n").append(context.getString(R.string.transfer_failure_destination, destination))
            }
        }
    }
}
