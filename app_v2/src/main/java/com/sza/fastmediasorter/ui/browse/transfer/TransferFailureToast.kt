package com.sza.fastmediasorter.ui.browse.transfer

import android.content.Context
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.utils.SafHelper
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * Tells the user that a background transfer failed when the result notification cannot: with
 * notifications blocked (the API 33+ default until granted) `notify()` is dropped without an error,
 * and the stored terminal event shows only once a browse screen is opened again. The system shows
 * this toast only while the app is in front, which covers a restart after the process was killed.
 */
internal object TransferFailureToast {

    suspend fun showIfNotificationsBlocked(
        context: Context,
        request: BrowseFileTransferRequest,
        event: BrowseFileTransferTerminalEvent,
        ioDispatcher: CoroutineDispatcher,
    ) {
        if (NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val text = when (event) {
            is BrowseFileTransferTerminalEvent.Failure -> if (event.pinRefused) {
                context.getString(R.string.error_network_pin_refused)
            } else {
                failureText(context, request, ioDispatcher)
            }
            is BrowseFileTransferTerminalEvent.PartialSuccess -> if (event.pinRefused) {
                context.getString(R.string.error_network_pin_refused)
            } else {
                context.getString(
                    R.string.error_some_operations_failed,
                    event.failedCount,
                    event.processedCount + event.failedCount,
                )
            }
            else -> return
        }
        Timber.i("TransferFailureToast: notifications blocked, showing the failure as a toast")
        withContext(Dispatchers.Main) { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
    }

    private suspend fun failureText(
        context: Context,
        request: BrowseFileTransferRequest,
        ioDispatcher: CoroutineDispatcher,
    ): String {
        val first = request.sources.firstOrNull()?.displayName.orEmpty()
        val others = request.sources.size - 1
        val label = if (others > 0) "$first (+$others)" else first
        val textRes = if (isDestinationMissing(context, request.destinationPath, ioDispatcher)) {
            R.string.browse_transfer_failed_destination_unavailable
        } else {
            R.string.browse_transfer_failed_unfinished
        }
        return context.getString(textRes, label)
    }

    /** Remote destinations answer false: probing them would need a network round trip. */
    private suspend fun isDestinationMissing(
        context: Context,
        path: String,
        ioDispatcher: CoroutineDispatcher,
    ): Boolean = withContext(ioDispatcher) {
        when {
            SafHelper.isContentUri(path) ->
                SafHelper.getTreeRoot(context, SafHelper.normalizeContentUri(path)) == null
            path.startsWith("/") -> !File(path).isDirectory
            else -> false
        }
    }
}
