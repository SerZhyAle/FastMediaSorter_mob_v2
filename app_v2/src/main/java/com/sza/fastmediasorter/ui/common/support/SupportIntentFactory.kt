package com.sza.fastmediasorter.ui.common.support

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.domain.model.WatchFaceLinks
import timber.log.Timber

/**
 * S0118: Builds Android intents for the three canonical S0118 follow-up channels.
 *
 * Strategic ADR-5 routing:
 * - Help → website (locale-aware URL).
 * - Report a problem → bug-report email destination defined as the [SUPPORT_MAILTO] constant.
 * - Leave feedback → Google Play review.
 *
 * Settings, dialogs, and future error surfaces all call this factory so neither
 * raw URLs nor the bug-report email address need to live next to each call site.
 */
object SupportIntentFactory {

    private const val DOCS_BASE_EN = "https://serzhyale.github.io/FastMediaSorter_mob_v2/documentation/"
    private const val DOCS_BASE_RU = "https://serzhyale.github.io/FastMediaSorter_mob_v2/documentation/index-ru.html"
    private const val DOCS_BASE_UK = "https://serzhyale.github.io/FastMediaSorter_mob_v2/documentation/index-uk.html"

    /**
     * S3392: the product's one declared support address. Bug reports, crash reports, the statistics
     * report and the settings version line all read it; a second literal address anywhere in the
     * app breaks the portfolio feedback contract (one declared channel per product).
     */
    const val SUPPORT_EMAIL = "sza@ukr.net"
    private const val SUPPORT_MAILTO = "mailto:$SUPPORT_EMAIL"

    /** S4948: the About author credit (ABOUT-PAGE rule 3); the name stays in Latin letters in every locale. */
    const val AUTHOR_NAME = "Serhii Zhyhunenko"
    const val AUTHOR_SITE_URL = "https://sza.od.ua"

    /** S4948: this product's own page, its SITE-FAMILY-MAP section 2 row - never a sibling's or the portal. */
    const val PRODUCT_SITE_URL = "https://serzhyale.github.io/FastMediaSorter_mob_v2/"
    private const val PLAY_MARKET_URI_PREFIX = "market://details?id="
    private const val PLAY_WEB_URI_PREFIX = "https://play.google.com/store/apps/details?id="
    private const val COMPANION_PUBLISH_GUIDE_URL =
        "https://serzhyale.github.io/FastMediaSorter_Lite/publish-folders-android.html"
    private const val COMPANION_HOME_URL = "https://serzhyale.github.io/FastMediaSorter_Lite/"
    private const val WEAR_INSTALL_EN =
        "https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/howto/wear-install.html"
    private const val WEAR_INSTALL_RU =
        "https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/howto/wear-install-ru.html"
    private const val WEAR_INSTALL_UK =
        "https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/howto/wear-install-uk.html"
    private const val WEAR_PORTAL_EN =
        "https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/wear/"
    private const val WEAR_PORTAL_RU =
        "https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/wear/index-ru.html"
    private const val WEAR_PORTAL_UK =
        "https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/wear/index-uk.html"
    private const val WATCH_FACE_ANCHOR = "#watch-face"
    private const val BROADCAST_GUIDE_EN =
        "https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/howto/watch-broadcast.html"
    private const val BROADCAST_GUIDE_RU =
        "https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/howto/watch-broadcast-ru.html"
    private const val BROADCAST_GUIDE_UK =
        "https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/howto/watch-broadcast-uk.html"
    private const val LAUNCHER_PORTAL_EN =
        "https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/launcher/"
    private const val LAUNCHER_PORTAL_RU =
        "https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/launcher/index-ru.html"
    private const val LAUNCHER_PORTAL_UK =
        "https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/launcher/index-uk.html"

    /**
     * Resolve a canonical [SupportDestination] into a launchable [Intent].
     *
     * @param context  Used for locale lookup and the Play Store package id.
     * @param destination  The S0118 follow-up channel.
     * @param emailSubject Optional pre-filled email subject for [SupportDestination.REPORT_PROBLEM].
     */
    fun build(
        context: Context,
        destination: SupportDestination,
        emailSubject: String = "",
    ): Intent = when (destination) {
        SupportDestination.HELP -> openHelp(context)
        SupportDestination.REPORT_PROBLEM -> reportProblem(emailSubject)
        SupportDestination.LEAVE_FEEDBACK -> leaveFeedback(context)
    }

    /** Locale-aware URL for the in-app docs entry page. */
    fun helpUrl(context: Context): String = when (LocaleHelper.getLanguage(context)) {
        "ru" -> DOCS_BASE_RU
        "uk" -> DOCS_BASE_UK
        else -> DOCS_BASE_EN
    }

    /** S0994: single source for the Windows Share Manager publish-folders guide (EN-only page). */
    fun companionPublishGuideUrl(): String = COMPANION_PUBLISH_GUIDE_URL

    /** Landing page of the Windows companion ("Fast Media Sorter & Sharing for Windows"). */
    fun companionHomeUrl(): String = COMPANION_HOME_URL

    /** S1883: locale-aware URL for the "put FastMedia on your watch" guide. */
    fun wearInstallGuideUrl(context: Context): String = when (LocaleHelper.getLanguage(context)) {
        "ru" -> WEAR_INSTALL_RU
        "uk" -> WEAR_INSTALL_UK
        else -> WEAR_INSTALL_EN
    }

    /** S2001: locale-aware URL for the Wear OS Web Portal. */
    fun wearWebPortalUrl(context: Context): String = when (LocaleHelper.getLanguage(context)) {
        "ru" -> WEAR_PORTAL_RU
        "uk" -> WEAR_PORTAL_UK
        else -> WEAR_PORTAL_EN
    }

    /** S3175: locale-aware URL for the "how to watch this broadcast" guide handed to the viewer. */
    fun broadcastGuideUrl(context: Context): String = when (LocaleHelper.getLanguage(context)) {
        "ru" -> BROADCAST_GUIDE_RU
        "uk" -> BROADCAST_GUIDE_UK
        else -> BROADCAST_GUIDE_EN
    }

    /**
     * S4949: where the About watch-version line leads (ABOUT-PAGE rule 7) - the Play listing for a build
     * Google Play installed, the watch app's own page for any other install.
     */
    fun watchAppAboutUrl(context: Context, fromPlay: Boolean): String =
        if (fromPlay) WatchFaceLinks.WATCH_APP_WEB_URL else wearWebPortalUrl(context)

    /** S4949: the same rule for the watch face, whose own page is its section of the watch portal. */
    fun watchFaceAboutUrl(context: Context, fromPlay: Boolean): String =
        if (fromPlay) WatchFaceLinks.WEB_URL else wearWebPortalUrl(context) + WATCH_FACE_ANCHOR

    /** S2002: locale-aware URL for the Launcher Web Portal. */
    fun launcherWebPortalUrl(context: Context): String = when (LocaleHelper.getLanguage(context)) {
        "ru" -> LAUNCHER_PORTAL_RU
        "uk" -> LAUNCHER_PORTAL_UK
        else -> LAUNCHER_PORTAL_EN
    }

    private fun openHelp(context: Context): Intent {
        val url = helpUrl(context)
        return Intent(Intent.ACTION_VIEW, Uri.parse(url))
    }

    private fun reportProblem(subject: String): Intent {
        // mailto: is an opaque URI; Uri.Builder.appendQueryParameter drops the opaque address part
        // (producing "mailto:?subject=..") so the recipient is lost. Concatenate the query manually.
        val uriString = if (subject.isNotBlank()) {
            "$SUPPORT_MAILTO?subject=${Uri.encode(subject)}"
        } else {
            SUPPORT_MAILTO
        }
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse(uriString))
        if (subject.isNotBlank()) {
            intent.putExtra(Intent.EXTRA_SUBJECT, subject)
        }
        return intent
    }

    private fun leaveFeedback(context: Context): Intent {
        val pkg = context.packageName
        // Prefer the Play Store app via market://; if it is not installed, the
        // caller can fall back to the web URL via [leaveFeedbackWebFallback].
        val marketUri = Uri.parse("$PLAY_MARKET_URI_PREFIX$pkg")
        return Intent(Intent.ACTION_VIEW, marketUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /** Web fallback for [SupportDestination.LEAVE_FEEDBACK] when the Play Store app is missing. */
    fun leaveFeedbackWebFallback(context: Context): Intent {
        val pkg = context.packageName
        return Intent(Intent.ACTION_VIEW, Uri.parse("$PLAY_WEB_URI_PREFIX$pkg"))
    }

    /** Default subject prefix used when callers do not pass an explicit one. */
    fun defaultBugSubject(): String =
        "FastMediaSorter ${BuildConfig.VERSION_NAME} bug report"

    /** Append the app version so every support email names the build it came from. */
    fun versionedSubject(subject: String): String {
        val version = BuildConfig.VERSION_NAME
        return if (subject.contains(version)) subject else "$subject $version"
    }

    /**
     * Build a crash-report email to the author with an optional log attachment.
     *
     * Uses ACTION_SEND, not ACTION_SENDTO: only ACTION_SEND carries [Intent.EXTRA_STREAM], so a
     * plain mailto:-based intent would silently drop the attachment. The recipient travels in
     * [Intent.EXTRA_EMAIL].
     *
     * A bare ACTION_SEND resolves to the generic share sheet (Drive, Bluetooth, messengers..), which
     * is not what "email the author" means and on some OEM share panels just flickers shut. The
     * mailto: [Intent.setSelector] restricts resolution to email apps while ACTION_SEND still carries
     * the attachment. The selector means the result MUST be launched directly: [Intent.createChooser]
     * strips the selector.
     *
     * Callers should not launch this intent themselves - use [launchCrashReport], which keeps the
     * email-first behavior but falls back to the generic share sheet when no email app is installed.
     */
    fun buildCrashReportEmail(
        subject: String,
        body: String,
        attachmentUri: Uri?,
    ): Intent = Intent(Intent.ACTION_SEND).apply {
        putExtra(Intent.EXTRA_EMAIL, arrayOf(SUPPORT_EMAIL))
        putExtra(Intent.EXTRA_SUBJECT, versionedSubject(subject))
        putExtra(Intent.EXTRA_TEXT, body)
        if (attachmentUri != null) {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, attachmentUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            type = "text/plain"
        }
        selector = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
    }

    /**
     * Launch the crash-report email with a graceful fallback chain so the report is never lost:
     * 1. Direct email app via the mailto: selector - keeps the recipient + subject pre-filled.
     * 2. No email app: strip the selector and open the generic share sheet so the zip can still
     *    reach Drive, messengers, file managers, etc.
     *
     * Returns false only when even the generic share sheet has no target (fully sandboxed/kiosk
     * device); the caller should then tell the user the report stays saved on internal storage.
     */
    fun launchCrashReport(
        context: Context,
        subject: String,
        body: String,
        attachmentUri: Uri?,
    ): Boolean {
        val emailIntent = buildCrashReportEmail(subject, body, attachmentUri)
        if (context !is Activity) emailIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(emailIntent)
            return true
        } catch (e: ActivityNotFoundException) {
            Timber.i(e, "SupportIntentFactory: no email app, falling back to generic share sheet")
        }
        // Drop the mailto selector so any share target (not just email apps) can receive the zip.
        val shareIntent = buildCrashReportEmail(subject, body, attachmentUri).apply { selector = null }
        val chooser = Intent.createChooser(shareIntent, subject)
        if (context !is Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(chooser)
            true
        } catch (e: ActivityNotFoundException) {
            Timber.w(e, "SupportIntentFactory: no share target available for crash report")
            false
        }
    }

    /**
     * Build an `ACTION_VIEW` intent for an arbitrary documentation [url]. Used by
     * surface-specific help (e.g. F1 keyboard shortcut docs) that resolves the URL
     * via its own resolver but still wants to share the factory's intent shape.
     */
    fun openUrl(url: String): Intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
}
