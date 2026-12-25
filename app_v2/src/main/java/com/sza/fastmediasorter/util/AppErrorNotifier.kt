package com.sza.fastmediasorter.util

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import androidx.core.content.ContextCompat
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.error.ErrorSeverity
import timber.log.Timber

/**
 * Unified facade for all application error notifications.
 *
 * Replaces direct [android.widget.Toast] calls for error conditions.
 * Uses [Snackbar] on all API levels, anchored to the activity's decor view.
 *
 * Severity routing:
 * - [ErrorSeverity.CRITICAL]: red background, ⚠ prefix, 6 s on screen. Always shown.
 * - [ErrorSeverity.DEBUG_ONLY]: amber background, ● prefix, 4 s on screen.
 *   Completely suppressed in release builds ([BuildConfig.DEBUG] == false).
 */
object AppErrorNotifier {

    private const val DURATION_CRITICAL_MS = 6_000L
    private const val DURATION_DEBUG_MS = 4_000L

    /**
     * Show a styled error notification.
     *
     * @param activity         Host activity. Must not be finishing or destroyed.
     * @param message          User-readable error text.
     * @param severity         [ErrorSeverity.CRITICAL] or [ErrorSeverity.DEBUG_ONLY].
     * @param screenName       Optional label prepended to log output (e.g. "Browse").
     * @param showDetailedErrors Unused here; caller decides whether to show [com.sza.fastmediasorter.ui.dialog.ScrollableTextDialog]
     *                         separately. Passed for symmetry with existing callers.
     * @param onDismissed      Called exactly once when the notification is gone - dismissed, timed out
     *                         or never shown - so a caller that must close its screen can wait for it.
     */
    fun show(
        activity: Activity,
        message: String,
        severity: ErrorSeverity,
        screenName: String? = null,
        showDetailedErrors: Boolean = false,
        onDismissed: (() -> Unit)? = null,
    ) {
        val snackbar = buildSnackbar(activity, message, severity, screenName, onDismissed) ?: return
        snackbar.show()
    }

    /** Shows an error snackbar with a single inline action button (e.g. jump to Downloadable Extensions). */
    fun showWithAction(
        activity: Activity,
        message: String,
        severity: ErrorSeverity,
        actionLabel: String,
        onAction: () -> Unit,
        onDismissed: (() -> Unit)? = null,
    ) {
        val snackbar = buildSnackbar(activity, message, severity, null, onDismissed) ?: return
        if (actionLabel.isNotBlank()) {
            snackbar.setAction(actionLabel) { onAction() }
            snackbar.setActionTextColor(textColorFor(severity))
        }
        snackbar.show()
    }

    private fun buildSnackbar(
        activity: Activity,
        message: String,
        severity: ErrorSeverity,
        screenName: String?,
        onDismissed: (() -> Unit)?,
    ): Snackbar? {
        val skipReason = when {
            severity == ErrorSeverity.DEBUG_ONLY && !BuildConfig.DEBUG -> {
                Timber.d("AppErrorNotifier: suppressed DEBUG_ONLY in release build")
                true
            }
            activity.isFinishing || activity.isDestroyed -> {
                Timber.w("AppErrorNotifier: Activity is finishing/destroyed - skipping notification")
                true
            }
            else -> false
        }
        if (skipReason) {
            onDismissed?.invoke()
            return null
        }

        val durationMs = if (severity == ErrorSeverity.CRITICAL) DURATION_CRITICAL_MS else DURATION_DEBUG_MS
        val bgColorRes = if (severity == ErrorSeverity.CRITICAL) R.color.error_color else R.color.warning_color
        val prefix = if (severity == ErrorSeverity.CRITICAL) "⚠ " else "● "
        val rootView = activity.window.decorView.rootView

        // A custom duration lets SnackbarManager own the dismiss, so nothing outside the snackbar holds
        // the activity once it is gone (a bare Handler dismiss kept it alive for up to 6 s).
        val snackbar = Snackbar.make(rootView, "$prefix$message", durationMs.toInt())
        // backgroundTintList is required on Material3/Android 12+ - setBackgroundColor() only sets
        // the SnackbarLayout outer shell and is overridden by the inner SnackbarContentLayout tint.
        snackbar.view.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(activity, bgColorRes))
        snackbar.setTextColor(textColorFor(severity))
        // Material caps the Snackbar text at two lines (design_snackbar_text_max_lines); a companion
        // guidance runs to several paragraphs and must reach the user whole.
        snackbar.setTextMaxLines(Int.MAX_VALUE)

        // S2394: the only trace a shown error surface leaves in logcat. Maestro logs plain Toasts
        // but never a Snackbar, so without this line the pre-release audit cannot see this path at
        // all. Level carries the severity, so the audit classifies red vs amber without parsing text.
        logShown(severity, screenName, message)

        if (onDismissed != null) {
            snackbar.addCallback(object : Snackbar.Callback() {
                override fun onDismissed(transientBottomBar: Snackbar?, event: Int) {
                    transientBottomBar?.removeCallback(this)
                    onDismissed()
                }
            })
        }
        return snackbar
    }

    private fun textColorFor(severity: ErrorSeverity): Int =
        if (severity == ErrorSeverity.CRITICAL) Color.WHITE else Color.BLACK

    private fun logShown(severity: ErrorSeverity, screenName: String?, message: String) {
        val logLine = "AppErrorNotifier: shown [$severity]${screenName?.let { " ($it)" } ?: ""}: $message"
        if (severity == ErrorSeverity.CRITICAL) Timber.e(logLine) else Timber.w(logLine)
    }
}
