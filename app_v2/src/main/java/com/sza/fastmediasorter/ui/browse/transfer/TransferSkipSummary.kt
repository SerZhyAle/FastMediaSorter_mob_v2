package com.sza.fastmediasorter.ui.browse.transfer

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.transfer.DateNotPreservedReason
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import timber.log.Timber
import java.net.URLDecoder

/**
 * Renders the files a Copy/Move left out because the destination already held a same-name file
 * with Overwrite off. The handlers count those skips into a Success result, so without this line
 * the user reads "Copied N files" and cannot tell that other files were not transferred.
 */
internal object TransferSkipSummary {

    const val MAX_LISTED_NAMES = 5

    private const val CONTENT_SCHEME = "content://"

    // Long enough for the Undo snackbar of the same operation to come up and take the date notice.
    private const val UNDO_GRACE_MS = 500L

    private const val DATE_NOTICE_DURATION_MS = 8_000

    private var lastAnnouncedWorkId: String? = null

    private var pendingDateNotice: String? = null

    /** Bare file names of skipped destination paths; SAF paths are document URIs with an encoded tail. */
    fun displayNames(paths: List<String>): List<String> =
        paths.map(::displayName).filter { it.isNotBlank() }

    /** At most [MAX_LISTED_NAMES] names, then `+N` for the rest; null when nothing was skipped. */
    fun listing(skippedCount: Int, names: List<String>): String? {
        if (skippedCount <= 0) return null
        val listed = names.take(MAX_LISTED_NAMES)
        val rest = skippedCount - listed.size
        val head = listed.joinToString(", ")
        return when {
            head.isEmpty() -> "$skippedCount"
            rest > 0 -> "$head +$rest"
            else -> head
        }
    }

    fun format(context: Context, skippedCount: Int, names: List<String>): String? =
        listing(skippedCount, names)?.let { context.getString(R.string.file_already_exists_skip, it) }

    /** The skip line of a transfer that ran in-process; null when it skipped nothing. */
    fun format(context: Context, result: FileOperationResult): String? =
        format(context, skippedCount(result), displayNames(skippedPaths(result)))

    /** The skip line of a finished background transfer; null when it carries no skipped file. */
    fun format(context: Context, event: BrowseFileTransferTerminalEvent): String? = when (event) {
        is BrowseFileTransferTerminalEvent.Success -> format(context, event.skippedCount, event.skippedNames)
        is BrowseFileTransferTerminalEvent.PartialSuccess -> format(context, event.skippedCount, event.skippedNames)
        else -> null
    }

    /** Plain end-of-job notice when file dates could not be preserved; null when all dates were kept. */
    fun dateNotice(context: Context, result: FileOperationResult): String? {
        val reasons = dateNotPreservedReasons(result)
        return formatDateNotice(
            context = context,
            remote = DateNotPreservedReason.REMOTE_SERVER_IGNORED in reasons,
            local = DateNotPreservedReason.LOCAL_STORAGE_FORBADE in reasons,
        )
    }

    /** Plain end-of-job notice for a finished background transfer; null when all dates were kept. */
    fun dateNotice(context: Context, event: BrowseFileTransferTerminalEvent): String? = when (event) {
        is BrowseFileTransferTerminalEvent.Success ->
            formatDateNotice(context, event.dateNotPreservedRemote, event.dateNotPreservedLocal)
        is BrowseFileTransferTerminalEvent.PartialSuccess ->
            formatDateNotice(context, event.dateNotPreservedRemote, event.dateNotPreservedLocal)
        else -> null
    }

    private fun formatDateNotice(context: Context, remote: Boolean, local: Boolean): String? = buildList {
        if (remote) add(context.getString(R.string.transfer_dates_not_kept_remote))
        if (local) add(context.getString(R.string.transfer_dates_not_kept_local))
    }.takeIf { it.isNotEmpty() }?.joinToString("\n")

    /**
     * Shows [notice] whole: Android cuts a text toast after two lines. An Undo snackbar that comes up
     * within [UNDO_GRACE_MS] takes the notice into its own text through [takePendingDateNotice], because a
     * second snackbar would replace the Undo offer or be replaced by it. Main thread only.
     */
    fun showDateNotice(context: Context, notice: String) {
        pendingDateNotice = notice
        Handler(Looper.getMainLooper()).postDelayed(
            { takePendingDateNotice()?.let { showOwnNotice(context, it) } },
            UNDO_GRACE_MS,
        )
    }

    /** The date notice not yet shown, handed to the one caller that will show it. */
    fun takePendingDateNotice(): String? = pendingDateNotice.also { pendingDateNotice = null }

    // A host that has closed by now (compare, share) has nothing to hang a snackbar on.
    private fun showOwnNotice(context: Context, notice: String) {
        val activity = findActivity(context)?.takeUnless { it.isFinishing || it.isDestroyed }
        if (activity == null) {
            Toast.makeText(context.applicationContext, notice, Toast.LENGTH_LONG).show()
        } else {
            Snackbar.make(activity.window.decorView.rootView, notice, DATE_NOTICE_DURATION_MS)
                .setTextMaxLines(Int.MAX_VALUE)
                .show()
        }
    }

    private tailrec fun findActivity(context: Context): Activity? = when (context) {
        is Activity -> context
        is ContextWrapper -> findActivity(context.baseContext)
        else -> null
    }

    /**
     * Reports the skip line and date caveat of [event] once per work id. A player host only ever shows
     * "Copying to .." when it enqueues the transfer, and the coordinator replays its last terminal
     * event to every new collector, so without the work-id guard each later player launch would repeat
     * an old notice. Main thread only: the collectors that call it are lifecycle-bound to an activity.
     */
    fun announce(context: Context, event: BrowseFileTransferTerminalEvent) {
        val skipLine = format(context, event)
        val dateLine = dateNotice(context, event)
        val nothingToSay = skipLine == null && dateLine == null
        if (nothingToSay || event.workId == lastAnnouncedWorkId) return
        lastAnnouncedWorkId = event.workId
        skipLine?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
        dateLine?.let { showDateNotice(context, it) }
    }

    /** [base] followed by the skip line on its own line, or [base] alone when nothing was skipped. */
    fun append(context: Context, base: String, skippedCount: Int, names: List<String>): String =
        format(context, skippedCount, names)?.let { "$base\n$it" } ?: base

    /** The date notice is not appended: a toast would cut it, see [showDateNotice]. */
    fun append(context: Context, base: String, result: FileOperationResult): String =
        append(context, base, skippedCount(result), displayNames(skippedPaths(result)))

    /** A toast that carries a list of skipped names needs the long duration to be readable. */
    fun toastLength(result: FileOperationResult): Int =
        if (skippedCount(result) > 0) Toast.LENGTH_LONG else Toast.LENGTH_SHORT

    fun skippedCount(result: FileOperationResult): Int = when (result) {
        is FileOperationResult.Success -> result.skippedCount
        is FileOperationResult.PartialSuccess -> result.skippedCount
        else -> 0
    }

    private fun dateNotPreservedReasons(result: FileOperationResult): Set<DateNotPreservedReason> = when (result) {
        is FileOperationResult.Success -> result.dateNotPreservedReasons
        is FileOperationResult.PartialSuccess -> result.dateNotPreservedReasons
        else -> emptySet()
    }

    private fun skippedPaths(result: FileOperationResult): List<String> = when (result) {
        is FileOperationResult.Success -> result.skippedPaths
        is FileOperationResult.PartialSuccess -> result.skippedPaths
        else -> emptyList()
    }

    // A SAF document id reads "primary:Folder/name.jpg"; a file at the volume root has no slash after the colon.
    private fun displayName(path: String): String {
        if (!path.startsWith(CONTENT_SCHEME)) return path.trimEnd('/').substringAfterLast('/')
        return decodePercent(path).trimEnd('/').substringAfterLast('/').substringAfterLast(':')
    }

    // URLDecoder treats '+' as a space, which a file name may legitimately contain as a plus sign.
    private fun decodePercent(value: String): String = try {
        URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
    } catch (e: IllegalArgumentException) {
        Timber.w(e, "TransferSkipSummary: undecodable skipped path kept as is")
        value
    }
}
