package com.sza.fastmediasorter.domain.usecase.launcher

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.Telephony
import android.telecom.TelecomManager
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.repository.LaunchStats
import com.sza.fastmediasorter.util.getPackageInfoCompat
import com.sza.fastmediasorter.util.queryIntentActivitiesCompat
import com.sza.fastmediasorter.util.resolveActivityCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * FMSAND-5683: resolves the starter apps to pre-pin on the launcher taskbar:
 * default phone, messages, browser, camera, up to three installed messengers
 * (most recently used first), and photo gallery. On devices without telephony,
 * phone and messages are skipped. When resetting a launcher that has no user
 * pins yet, recent-weeks most-launched apps complete the set.
 */
class ResolveStarterTaskbarPinsUseCase @Inject constructor(
    @param:ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    data class MessengerCandidate(
        val packageName: String,
        val lastUpdateTime: Long,
    )

    data class StarterAppSnapshot(
        val hasTelephony: Boolean,
        val dialerPackage: String?,
        val messagesPackage: String?,
        val browserPackage: String?,
        val cameraPackage: String?,
        val galleryPackage: String?,
        val messengers: List<MessengerCandidate>,
        val launchablePackages: Set<String>,
        val ownPackage: String,
    )

    suspend operator fun invoke(
        launchStats: Map<String, LaunchStats> = emptyMap(),
        includeFrequentApps: Boolean = false,
        nowMillis: Long = System.currentTimeMillis(),
    ): List<LauncherCellCommand.App> = withContext(ioDispatcher) {
        val snapshot = captureDeviceSnapshot()
        selectStarterPackages(
            snapshot = snapshot,
            launchStats = launchStats,
            includeFrequentApps = includeFrequentApps,
            nowMillis = nowMillis,
        ).map { LauncherCellCommand.App(it) }
    }

    private fun captureDeviceSnapshot(): StarterAppSnapshot {
        val pm = context.packageManager
        val ownPackage = context.packageName
        val hasTelephony = pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        val launchablePackages = queryLaunchablePackages(pm, ownPackage)

        val dialerPackage = if (hasTelephony) {
            resolveDialerPackage(pm, launchablePackages, ownPackage)
        } else {
            null
        }
        val messagesPackage = if (hasTelephony) {
            resolveMessagesPackage(pm, launchablePackages, ownPackage)
        } else {
            null
        }
        val browserPackage = resolveIntentDefaultOrFirst(
            pm = pm,
            intent = Intent(Intent.ACTION_VIEW, Uri.parse(PROBE_BROWSER_URL))
                .addCategory(Intent.CATEGORY_BROWSABLE),
            launchablePackages = launchablePackages,
            ownPackage = ownPackage,
            preferSystem = false,
        ) ?: resolveIntentDefaultOrFirst(
            pm = pm,
            intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER),
            launchablePackages = launchablePackages,
            ownPackage = ownPackage,
            preferSystem = false,
        )
        val cameraPackage = resolveIntentDefaultOrFirst(
            pm = pm,
            intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE),
            launchablePackages = launchablePackages,
            ownPackage = ownPackage,
            preferSystem = true,
        )
        val galleryPackage = resolveIntentDefaultOrFirst(
            pm = pm,
            intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_GALLERY),
            launchablePackages = launchablePackages,
            ownPackage = ownPackage,
            preferSystem = true,
        ) ?: resolveIntentDefaultOrFirst(
            pm = pm,
            intent = Intent(Intent.ACTION_VIEW).setType(PROBE_IMAGE_MIME),
            launchablePackages = launchablePackages,
            ownPackage = ownPackage,
            preferSystem = true,
        )

        return StarterAppSnapshot(
            hasTelephony = hasTelephony,
            dialerPackage = dialerPackage,
            messagesPackage = messagesPackage,
            browserPackage = browserPackage,
            cameraPackage = cameraPackage,
            galleryPackage = galleryPackage,
            messengers = queryMessengerCandidates(pm, launchablePackages),
            launchablePackages = launchablePackages,
            ownPackage = ownPackage,
        )
    }

    private fun queryLaunchablePackages(pm: PackageManager, ownPackage: String): Set<String> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivitiesCompat(intent)
            .mapNotNullTo(linkedSetOf()) { resolveInfo ->
                resolveInfo.activityInfo?.packageName?.takeIf { it.isNotBlank() && it != ownPackage }
            }
    }

    private fun resolveDialerPackage(
        pm: PackageManager,
        launchablePackages: Set<String>,
        ownPackage: String,
    ): String? {
        val defaultDialer = runCatching {
            context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage
        }.getOrNull()
        if (isUsablePackage(defaultDialer, launchablePackages, ownPackage)) {
            return defaultDialer
        }
        return resolveIntentDefaultOrFirst(
            pm = pm,
            intent = Intent(Intent.ACTION_DIAL, Uri.parse(PROBE_TEL_URI)),
            launchablePackages = launchablePackages,
            ownPackage = ownPackage,
            preferSystem = true,
        )
    }

    private fun resolveMessagesPackage(
        pm: PackageManager,
        launchablePackages: Set<String>,
        ownPackage: String,
    ): String? {
        val defaultSms = runCatching { Telephony.Sms.getDefaultSmsPackage(context) }.getOrNull()
        if (isUsablePackage(defaultSms, launchablePackages, ownPackage)) {
            return defaultSms
        }
        return resolveIntentDefaultOrFirst(
            pm = pm,
            intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING),
            launchablePackages = launchablePackages,
            ownPackage = ownPackage,
            preferSystem = true,
        ) ?: resolveIntentDefaultOrFirst(
            pm = pm,
            intent = Intent(Intent.ACTION_SENDTO, Uri.parse(PROBE_SMS_URI)),
            launchablePackages = launchablePackages,
            ownPackage = ownPackage,
            preferSystem = true,
        )
    }

    private fun resolveIntentDefaultOrFirst(
        pm: PackageManager,
        intent: Intent,
        launchablePackages: Set<String>,
        ownPackage: String,
        preferSystem: Boolean,
    ): String? {
        val resolved = pm.resolveActivityCompat(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo
            ?.packageName
        if (isUsablePackage(resolved, launchablePackages, ownPackage)) {
            return resolved
        }
        val candidates = pm.queryIntentActivitiesCompat(intent, PackageManager.MATCH_DEFAULT_ONLY)
            .mapNotNull { info ->
                val activityInfo = info.activityInfo ?: return@mapNotNull null
                val pkg = activityInfo.packageName
                if (!isUsablePackage(pkg, launchablePackages, ownPackage)) return@mapNotNull null
                val isSystem = (activityInfo.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM != 0
                pkg to isSystem
            }
        return if (preferSystem) {
            candidates.firstOrNull { it.second }?.first ?: candidates.firstOrNull()?.first
        } else {
            candidates.firstOrNull()?.first
        }
    }

    private fun queryMessengerCandidates(
        pm: PackageManager,
        launchablePackages: Set<String>,
    ): List<MessengerCandidate> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return emptyList()
        return launchablePackages.mapNotNull { packageName ->
            if (packageName.startsWith(AOSP_PREFIX)) return@mapNotNull null
            try {
                val info = pm.getPackageInfoCompat(packageName)
                val appInfo = info.applicationInfo ?: return@mapNotNull null
                if (appInfo.category == CATEGORY_SOCIAL) {
                    MessengerCandidate(packageName = packageName, lastUpdateTime = info.lastUpdateTime)
                } else {
                    null
                }
            } catch (e: PackageManager.NameNotFoundException) {
                Timber.i(e, "Starter taskbar pins: package %s vanished during lookup", packageName)
                null
            }
        }
    }

    companion object {
        private const val ANDROID_RESOLVER_PACKAGE = "android"
        private const val AOSP_PREFIX = "com.android."
        private const val CATEGORY_SOCIAL = 4
        private const val MAX_MESSENGERS = 3
        private const val MAX_FREQUENT_COMPLETION_APPS = 3
        private const val RECENT_WEEKS_DAYS = 28L
        private const val MILLIS_PER_DAY = 24L * 60L * 60L * 1000L
        private const val RECENT_WEEKS_WINDOW_MS = RECENT_WEEKS_DAYS * MILLIS_PER_DAY

        private const val PROBE_BROWSER_URL = "https://example.com"
        private const val PROBE_TEL_URI = "tel:"
        private const val PROBE_SMS_URI = "smsto:"
        private const val PROBE_IMAGE_MIME = "image/*"

        private fun isUsablePackage(
            packageName: String?,
            launchablePackages: Set<String>,
            ownPackage: String,
        ): Boolean = !packageName.isNullOrBlank() &&
            packageName != ownPackage &&
            packageName != ANDROID_RESOLVER_PACKAGE &&
            packageName in launchablePackages

        /**
         * Pure selection logic exposed for deterministic JVM unit tests.
         */
        fun selectStarterPackages(
            snapshot: StarterAppSnapshot,
            launchStats: Map<String, LaunchStats> = emptyMap(),
            includeFrequentApps: Boolean = false,
            nowMillis: Long = System.currentTimeMillis(),
        ): List<String> {
            val selected = LinkedHashSet<String>()
            fun addIfUsable(packageName: String?) {
                if (packageName != null &&
                    isUsablePackage(packageName, snapshot.launchablePackages, snapshot.ownPackage)
                ) {
                    selected += packageName
                }
            }

            if (snapshot.hasTelephony) {
                addIfUsable(snapshot.dialerPackage)
                addIfUsable(snapshot.messagesPackage)
            }
            addIfUsable(snapshot.browserPackage)
            addIfUsable(snapshot.cameraPackage)

            snapshot.messengers
                .asSequence()
                .filter { isUsablePackage(it.packageName, snapshot.launchablePackages, snapshot.ownPackage) }
                .filterNot { it.packageName in selected }
                .sortedWith(
                    compareByDescending<MessengerCandidate> {
                        val key = LauncherCellCommand.App(it.packageName).encode()
                        launchStats[key]?.lastLaunchedAt ?: 0L
                    }.thenByDescending {
                        val key = LauncherCellCommand.App(it.packageName).encode()
                        launchStats[key]?.launchCount ?: 0
                    }.thenByDescending { it.lastUpdateTime },
                )
                .take(MAX_MESSENGERS)
                .forEach { selected += it.packageName }

            addIfUsable(snapshot.galleryPackage)

            if (includeFrequentApps) {
                appendFrequentRecentApps(
                    selected = selected,
                    snapshot = snapshot,
                    launchStats = launchStats,
                    nowMillis = nowMillis,
                )
            }
            return selected.toList()
        }

        private fun appendFrequentRecentApps(
            selected: LinkedHashSet<String>,
            snapshot: StarterAppSnapshot,
            launchStats: Map<String, LaunchStats>,
            nowMillis: Long,
        ) {
            launchStats.entries
                .asSequence()
                .mapNotNull { (target, stats) ->
                    val app = LauncherCellCommand.decode(target) as? LauncherCellCommand.App
                        ?: return@mapNotNull null
                    val age = nowMillis - stats.lastLaunchedAt
                    if (stats.launchCount <= 0 || age < 0L || age > RECENT_WEEKS_WINDOW_MS) {
                        return@mapNotNull null
                    }
                    if (!isUsablePackage(app.packageName, snapshot.launchablePackages, snapshot.ownPackage)) {
                        return@mapNotNull null
                    }
                    if (app.packageName in selected) return@mapNotNull null
                    app.packageName to stats
                }
                .sortedWith(
                    compareByDescending<Pair<String, LaunchStats>> { it.second.launchCount }
                        .thenByDescending { it.second.lastLaunchedAt },
                )
                .take(MAX_FREQUENT_COMPLETION_APPS)
                .forEach { selected += it.first }
        }
    }
}
