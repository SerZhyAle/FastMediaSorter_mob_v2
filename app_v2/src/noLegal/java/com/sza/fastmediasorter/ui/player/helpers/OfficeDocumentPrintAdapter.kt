package com.sza.fastmediasorter.ui.player.helpers

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.webkit.WebView
import com.sza.fastmediasorter.ui.player.print.PrintDispatchActivity
import timber.log.Timber

/**
 * noLegal Office print adapter (S0301 Phase 05).
 *
 * The embedded Office viewer renders documents into a read-only [WebView]; this adapter prints
 * exactly that rendered surface through [PrintDispatchActivity] (plain [Activity] context) +
 * [WebView.createPrintDocumentAdapter]. This keeps Office printing on a real document path
 * instead of pretending every Office file is a PDF, and it never mutates the source file.
 *
 * Kept in `src/noLegal` so no Office-specific print code is linked into market builds; the
 * shared [OfficeDocumentViewerHost] exposes only a flavor-safe `print()` seam.
 */
internal class OfficeDocumentPrintAdapter {

    /**
     * Dispatch a print job for [webView]'s current content through [PrintDispatchActivity].
     *
     * @return true when the print trampoline activity was launched; false when no live [Activity]
     * context is available or dispatch fails. Any failure degrades gracefully without crashing.
     */
    fun print(webView: WebView, jobName: String): Boolean {
        val activity = findLiveActivity(webView.context)
        if (activity == null) {
            Timber.w("OfficeDocumentPrintAdapter: live Activity context unavailable")
            return false
        }
        return runCatching {
            val adapter = webView.createPrintDocumentAdapter(jobName)
            PrintDispatchActivity.startAdapter(
                context = activity,
                jobLabel = jobName,
                adapter = adapter,
            )
        }.getOrElse { error ->
            Timber.w(error, "OfficeDocumentPrintAdapter: failed to dispatch print job")
            false
        }
    }

    private fun findLiveActivity(context: Context): Activity? {
        var current: Context? = context
        while (current is ContextWrapper) {
            if (current is Activity) {
                return current.takeUnless { it.isFinishing || it.isDestroyed }
            }
            current = current.baseContext
        }
        return (current as? Activity)?.takeUnless { it.isFinishing || it.isDestroyed }
    }
}
