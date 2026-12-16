package com.sza.fastmediasorter.core.util

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.sza.fastmediasorter.core.debug.StrictModeHelper
import timber.log.Timber

/**
 * One-time GMS availability check cached for the process lifetime.
 * Result is used by [com.sza.fastmediasorter.core.ui.BaseActivity] to surface
 * a non-blocking update recommendation to the user.
 *
 * The cached [status] reflects the default GMS version check (`minApkVersion = 0`), which only
 * verifies that the installed GMS is at least as new as the version `play-services-auth` was
 * built against. Specific Google APIs require newer GMS than that baseline - callers that need
 * such a stricter check should use [recheckFor] with the appropriate minimum version constant.
 */
object GmsAvailabilityChecker {

    enum class Status { OK, UPDATE_REQUIRED, UNAVAILABLE }

    /**
     * Minimum Google Play Services version (`com.google.android.gms` versionCode) required by
     * Credential Manager's `credentials-play-services-auth` provider plugin. Devices below this
     * version (e.g. emulators pinned to older system images) fail Credential Manager calls with
     * `GetCredentialProviderConfigurationException: no provider dependencies found` - the generic
     * `isGooglePlayServicesAvailable(context)` returns SUCCESS for them, so a stricter check is
     * needed before invoking `CredentialManager.getCredential()`.
     *
     * Value `230815045` corresponds to GMS `23.08.15` (the first GMS release that exposes the
     * Credential Manager backport provider that `androidx.credentials:credentials-play-services-auth:1.3.0`
     * binds to). Bump this constant when the credentials library is upgraded.
     */
    const val MIN_GMS_VERSION_FOR_CREDENTIAL_MANAGER: Int = 230815045

    private const val PREFS_KEY_WARNING_SEEN = "gms_warning_seen"
    private const val PLAY_SERVICES_MARKET_URI = "market://details?id=com.google.android.gms"
    private const val PLAY_SERVICES_WEB_URI =
        "https://play.google.com/store/apps/details?id=com.google.android.gms"

    @Volatile
    var status: Status = Status.OK
        private set

    fun check(context: Context) {
        // XR / VR headsets (Meta Quest, Android XR devices) do not ship Google Play Services
        // and there is no "update Play Services" CTA the user can actually act on. Skip the
        // check entirely so [status] stays [Status.OK] by default - this naturally suppresses
        // the BaseActivity snackbar and the GeneralSettingsFragment CTA row.
        // S0403: same reasoning for builds that do not link Play Services (!IS_SUPPORTED).
        // [evaluateLive] and [recheckFor] stay honest for callers that branch on the real answer.
        if (!shouldPublishCachedStatus(context)) {
            if (XrDeviceProbe.isXrDevice(context)) {
                Timber.i("GmsAvailabilityChecker: XR device detected, skipping GMS availability check")
            }
            return
        }
        status = evaluate(context, minApkVersion = 0)
    }

    /**
     * Re-runs the availability check against a specific minimum GMS version and updates the cached
     * [status] accordingly on devices/builds that can act on the Play Services update CTA. On XR
     * devices and builds without Play Services, returns the live verdict without mutating [status]
     * so BaseActivity and Settings never surface an unactionable "Update Play Services" prompt.
     */
    fun recheckFor(context: Context, minApkVersion: Int): Status {
        val result = evaluate(context, minApkVersion)
        if (shouldPublishCachedStatus(context)) {
            status = result
        }
        return result
    }

    /**
     * S1644: a live answer that deliberately does NOT write [status].
     *
     * [check] returns early on an XR device and leaves the cache at [Status.OK]; [recheckFor] is live and
     * only publishes its verdict on devices where the Play Services update prompt is actionable. A caller
     * that needs the truth for its own branch, and no side effect on anyone else's prompt, asks here.
     */
    fun evaluateLive(context: Context): Status = evaluate(context, minApkVersion = 0)

    /**
     * Returns true when Google Play Services is installed on this device (either ready or updatable)
     * without mutating the cached [status]. Returns false on headsets/AOSP devices without GMS and
     * on builds that do not link Play Services.
     */
    fun isPlayServicesPresent(context: Context): Boolean = evaluateLive(context) != Status.UNAVAILABLE

    private fun shouldPublishCachedStatus(context: Context): Boolean =
        !XrDeviceProbe.isXrDevice(context) && GmsAvailabilityProbe.IS_SUPPORTED

    // S0403: the GMS call itself lives in GmsAvailabilityProbe, which has one copy per flavor
    // (src/playServicesEnabled, src/playServicesDisabled). That is the only reason this file no
    // longer names com.google.android.gms - it is otherwise unchanged.
    private fun evaluate(context: Context, minApkVersion: Int): Status =
        GmsAvailabilityProbe.evaluate(context, minApkVersion)

    @androidx.annotation.VisibleForTesting
    internal fun resetStatusForTest() {
        status = Status.OK
    }

    // The once-per-installation decision gates the Snackbar, so the file cannot be loaded later; the
    // path is reached only on a non-OK GMS status and once per process (BaseActivity.gmsWarningShown).
    fun isWarningSeen(context: Context): Boolean = StrictModeHelper.allowDiskReads {
        prefs(context).getBoolean(PREFS_KEY_WARNING_SEEN, false)
    }

    fun markWarningSeen(context: Context) = StrictModeHelper.allowDiskReads {
        prefs(context).edit().putBoolean(PREFS_KEY_WARNING_SEEN, true).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(context.packageName + "_preferences", Context.MODE_PRIVATE)

    /**
     * Opens the Play Services page in the store app, falling back to the web page. Returns false
     * when neither intent has a handler - a TV box or kiosk profile with no store and no browser -
     * so a click on the CTA degrades to a no-op instead of an uncaught [ActivityNotFoundException].
     */
    fun openPlayServicesInStore(context: Context): Boolean {
        val opened = startView(context, PLAY_SERVICES_MARKET_URI) ||
            startView(context, PLAY_SERVICES_WEB_URI)
        if (!opened) Timber.e("GmsAvailabilityChecker: no handler for the Play Services store or web page")
        return opened
    }

    private fun startView(context: Context, uri: String): Boolean = try {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    } catch (e: ActivityNotFoundException) {
        Timber.w(e, "GmsAvailabilityChecker: no activity for %s", uri)
        false
    }

    val needsUpdate get() = status == Status.UPDATE_REQUIRED
    val isUnavailable get() = status == Status.UNAVAILABLE
    val isOk get() = status == Status.OK
}
