package com.sza.fastmediasorter.ui.player.helpers

import android.view.View
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.UndoOperation
import com.sza.fastmediasorter.ui.browse.transfer.TransferDoneMessage
import com.sza.fastmediasorter.ui.browse.transfer.TransferSkipSummary

class UndoOperationManager(
    private val rootView: View,
    private val callback: Callback
) {
    interface Callback {
        fun isActivityAlive(): Boolean
        fun getUndoActionText(): String
        fun onUndoRequested()
    }

    fun showUndoSnackbar(operation: UndoOperation) {
        if (!callback.isActivityAlive()) {
            return
        }

        val description = getOperationDescription(rootView.context, operation)
        val dateNotice = TransferSkipSummary.takePendingDateNotice()
        val snackbar = Snackbar.make(
            rootView,
            listOfNotNull(description, dateNotice).joinToString("\n"),
            Snackbar.LENGTH_LONG
        )
            .setAction(callback.getUndoActionText()) {
                callback.onUndoRequested()
            }
        // Material caps the text at two lines, which would cut the date notice.
        if (dateNotice != null) snackbar.setTextMaxLines(Int.MAX_VALUE)
        snackbar.show()
    }

    private fun getOperationDescription(context: android.content.Context, operation: UndoOperation): String {
        val count = operation.sourceFiles.size
        
        return when (operation.type) {
            com.sza.fastmediasorter.domain.model.FileOperationType.DELETE -> {
                TransferDoneMessage.format(
                    context,
                    com.sza.fastmediasorter.domain.model.FileOperationType.DELETE,
                    count
                )
            }
            com.sza.fastmediasorter.domain.model.FileOperationType.COPY -> {
                val destination = operation.destinationFolder?.substringAfterLast('/') ?: "destination"
                context.resources.getQuantityString(R.plurals.msg_copy_success_count_plural, count, count, destination)
            }
            com.sza.fastmediasorter.domain.model.FileOperationType.MOVE -> {
                val destination = operation.destinationFolder?.substringAfterLast('/') ?: "destination"
                TransferDoneMessage.movedTo(context, count, destination)
            }
            com.sza.fastmediasorter.domain.model.FileOperationType.RENAME -> {
                context.resources.getQuantityString(R.plurals.renamed_n_files_plural, count, count)
            }
            // ARCHIVE is a destination-picker-only type and never produces an undo record.
            com.sza.fastmediasorter.domain.model.FileOperationType.ARCHIVE -> ""
        }
    }

    companion object {
        fun defaultUndoActionText(rootView: View): String {
            return rootView.context.getString(R.string.undo).uppercase()
        }
    }
}
