package com.sza.fastmediasorter.ui.browse.transfer

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.FileOperationType

/**
 * Result text of a finished transfer. Uses plural resources so the noun agrees with the count
 * ("1 файл", "2 файла", "5 файлов") across copy, move, and delete operations.
 */
internal object TransferDoneMessage {

    fun format(context: Context, operationType: FileOperationType, count: Int): String = when (operationType) {
        FileOperationType.MOVE -> context.resources.getQuantityString(R.plurals.moved_n_files_plural, count, count)
        FileOperationType.DELETE -> context.resources.getQuantityString(R.plurals.deleted_n_files_plural, count, count)
        else -> context.resources.getQuantityString(R.plurals.copied_n_files_plural, count, count)
    }

    fun format(
        context: Context,
        operationType: FileOperationType,
        count: Int,
        destinationName: String?,
    ): String {
        val dest = destinationName?.takeIf { it.isNotBlank() } ?: return format(context, operationType, count)
        return when (operationType) {
            FileOperationType.COPY -> if (count == 1) {
                context.getString(R.string.msg_copy_success, dest)
            } else {
                context.resources.getQuantityString(R.plurals.msg_copy_success_count_plural, count, count, dest)
            }
            FileOperationType.MOVE -> movedTo(context, count, dest)
            else -> format(context, operationType, count)
        }
    }

    fun movedTo(context: Context, count: Int, destination: String): String =
        context.resources.getQuantityString(R.plurals.msg_move_success_count_plural, count, count, destination)
}
