package com.sza.fastmediasorter.ui.browse.managers

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.TransferFailureText
import com.sza.fastmediasorter.domain.transfer.TransferFailureDigest
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferTerminalEvent

// The event message repeats the technical blocks, so a parsed failure gets a short title instead;
// any other text keeps the plain dialog under [plainTitle].
internal fun BrowseFileOperationsManager.FileOperationCallbacks.showTransferFailure(
    context: Context,
    event: BrowseFileTransferTerminalEvent.Failure,
    plainTitle: String,
) {
    val technical = event.details.orEmpty()
    val digest = TransferFailureDigest.parse(technical)
    if (digest == null) {
        onShowError(plainTitle, event.details)
    } else {
        onShowReadableError(
            context.getString(TransferFailureText.titleRes(event.operationType)),
            TransferFailureText.build(context, digest, event.destinationName),
            technical,
        )
    }
}

internal fun BrowseFileOperationsManager.FileOperationCallbacks.showPartialTransferFailure(
    context: Context,
    event: BrowseFileTransferTerminalEvent.PartialSuccess,
) {
    val title = context.getString(
        R.string.error_some_operations_failed,
        event.failedCount,
        event.processedCount + event.failedCount
    )
    val technical = event.details.orEmpty()
    val digest = TransferFailureDigest.parse(technical)
    if (digest == null) {
        onShowError(title, event.details)
    } else {
        onShowReadableError(title, TransferFailureText.build(context, digest, event.destinationName), technical)
    }
}
