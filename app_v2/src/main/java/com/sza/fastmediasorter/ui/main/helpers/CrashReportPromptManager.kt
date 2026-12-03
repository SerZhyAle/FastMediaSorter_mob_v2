package com.sza.fastmediasorter.ui.main.helpers

import android.app.Activity
import android.content.Context
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.logging.LoggingHelper
import com.sza.fastmediasorter.ui.diagnostics.LogReviewActivity
import com.sza.fastmediasorter.util.launchBoundToHost
import com.sza.fastmediasorter.util.showBoundToHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * S0490: on the first launch after an uncaught crash, offers to email the crash report (with the app
 * log attached) to the author. Reuses the S0483 send path. Shown once per crash, gated by a
 * SharedPreferences watermark so a dismissed or backgrounded prompt never reappears for the same crash.
 */
class CrashReportPromptManager(private val activity: Activity) {

    /**
     * IO-safe: list the log dir for the newest not-yet-handled crash file and claim it by writing the
     * "handled" watermark up front, so a dismissed or backgrounded prompt never re-offers this crash.
     * Returns the file to prompt for, or null. Split from [showPrompt] (S1153) so the directory
     * listing runs off the main thread; render the result on Main via [showPrompt].
     */
    fun findPendingCrash(): File? {
        val crashFile = LoggingHelper.getLatestCrashFile() ?: return null
        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_LAST_HANDLED, null) == crashFile.name) return null
        prefs.edit().putString(KEY_LAST_HANDLED, crashFile.name).apply()
        return crashFile
    }

    /** Main-thread: show the crash-report prompt for the file claimed by [findPendingCrash]. */
    fun showPrompt(crashFile: File) {
        if (activity.isFinishing) return
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.crash_prompt_title)
            .setMessage(R.string.crash_prompt_message)
            .setPositiveButton(R.string.crash_prompt_send) { _, _ -> sendReport(crashFile) }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(activity)
    }

    /**
     * S5133: the review screen builds the archive and hands it off. The crash text travels as the fallback
     * message, which the review adds only when no archive could be built - the archive already carries it.
     */
    private fun sendReport(crashFile: File) {
        val subject = activity.getString(R.string.crash_report_email_subject)
        val body = activity.getString(R.string.crash_report_email_body_intro)
        // S2358: bound to the host - a destroyed activity has nowhere to start the review from.
        activity.launchBoundToHost {
            val crashText = withContext(Dispatchers.IO) { readCrashTail(crashFile) }
            activity.startActivity(LogReviewActivity.createIntent(activity, subject, body, crashText))
        }
    }

    /** The last [CRASH_TEXT_LIMIT_CHARS] characters at most, so the intent extra stays small. */
    private fun readCrashTail(crashFile: File): String? = try {
        RandomAccessFile(crashFile, "r").use { raf ->
            val start = (raf.length() - CRASH_TEXT_LIMIT_CHARS).coerceAtLeast(0L)
            val bytes = ByteArray((raf.length() - start).toInt())
            raf.seek(start)
            raf.readFully(bytes)
            String(bytes, Charsets.UTF_8).takeLast(CRASH_TEXT_LIMIT_CHARS).ifBlank { null }
        }
    } catch (e: IOException) {
        Timber.w(e, "CrashReportPromptManager: could not read crash file")
        null
    }

    private companion object {
        const val PREFS_NAME = "crash_report_prompt"
        const val KEY_LAST_HANDLED = "last_handled_crash"
        const val CRASH_TEXT_LIMIT_CHARS = 16_000
    }
}
