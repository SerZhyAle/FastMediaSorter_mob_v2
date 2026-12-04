package com.sza.fastmediasorter.ui.diagnostics.helpers

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.common.support.SupportIntentFactory
import com.sza.fastmediasorter.util.queryIntentActivitiesCompat
import timber.log.Timber

/** What the review sends; [attachment] is null when the archive could not be built and only text goes. */
data class LogHandoffRequest(
    val subject: String,
    val body: String,
    val attachment: Uri?,
)

/** [NEEDS_SAVE]: no app took the archive, so the next rung is the user's own save to a document. */
enum class LogHandoffOutcome { OPENED, NEEDS_SAVE }

/**
 * S5133, DIAGNOSTIC-REPORT 0.16 item 3: the one handoff ladder for the log archive - the author's mail through
 * the mailto: selector, then the generic chooser, then a document the user saves. Each rung starts only when
 * the one above has no target.
 *
 * A chooser never throws for a missing target (it opens empty), so rung 2 asks the package manager first;
 * rung 1 can only learn it has no mail app from [ActivityNotFoundException], because the selector is what
 * a query would ignore.
 */
class LogHandoffManager(
    private val context: Context,
    private val launch: (Intent) -> Unit = { intent -> context.startActivity(intent) },
    private val hasHandler: (Intent) -> Boolean = { intent ->
        context.packageManager.queryIntentActivitiesCompat(intent).isNotEmpty()
    },
) {

    fun sendToAuthor(request: LogHandoffRequest): LogHandoffOutcome {
        val email = withTaskFlag(emailIntent(request))
        try {
            launch(email)
            return LogHandoffOutcome.OPENED
        } catch (e: ActivityNotFoundException) {
            Timber.i(e, "LogHandoffManager: no mail app, falling back to the chooser")
        }
        return share(request)
    }

    fun share(request: LogHandoffRequest): LogHandoffOutcome {
        // The selector restricts resolution to mail apps; without it any receiver of the stream qualifies.
        val shareIntent = emailIntent(request).apply { selector = null }
        if (!hasHandler(shareIntent)) return LogHandoffOutcome.NEEDS_SAVE
        val chooser = withTaskFlag(
            Intent.createChooser(shareIntent, context.getString(R.string.title_export_logs_chooser))
        )
        return try {
            launch(chooser)
            LogHandoffOutcome.OPENED
        } catch (e: ActivityNotFoundException) {
            Timber.w(e, "LogHandoffManager: the chooser could not start")
            LogHandoffOutcome.NEEDS_SAVE
        }
    }

    /** Some minimal firmware ships no document picker; then even the last rung is absent. */
    fun canSaveDocument(): Boolean = hasHandler(
        Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = ARCHIVE_MIME
        }
    )

    private fun emailIntent(request: LogHandoffRequest): Intent =
        SupportIntentFactory.buildCrashReportEmail(request.subject, request.body, request.attachment)

    private fun withTaskFlag(intent: Intent): Intent = intent.apply {
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    companion object {
        const val ARCHIVE_MIME = "application/zip"
    }
}
