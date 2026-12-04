package com.sza.fastmediasorter.wear.data.onboarding

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.sza.fastmediasorter.wear.util.getPackageInfoCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the installed package says about itself: the permissions its merged manifest declares, whether
 * it has ever been updated, and which installer put it there.
 *
 * The manifest is the only honest answer to "which permissions can this edition ask for" without a
 * flavor check in shared code (S3186 ADR-1, same reasoning as S2458 ADR-3). Every value is constant
 * for the life of the process, so each is read once.
 */
@Singleton
class WearInstallInfoReader @Inject constructor(
    @ApplicationContext private val context: Context
) {

    private val packageInfo: PackageInfo? by lazy {
        try {
            context.packageManager.getPackageInfoCompat(context.packageName, PackageManager.GET_PERMISSIONS)
        } catch (e: PackageManager.NameNotFoundException) {
            Timber.w(e, "Own package not found - treating the install as already onboarded")
            null
        }
    }

    val declaredPermissions: Set<String> by lazy {
        packageInfo?.requestedPermissions?.toSet().orEmpty()
    }

    /**
     * True when the package was never updated since it was installed. An update over an existing
     * install reads false, because that user already used the app without the welcome (strategic §6.3).
     */
    val isFreshInstall: Boolean by lazy {
        packageInfo?.let { it.firstInstallTime == it.lastUpdateTime } ?: false
    }

    /**
     * S4949: true when Google Play installed this package. A sideloaded build shares the application id
     * of the Play one, so the installer is the only runtime sign of the store a build came from.
     */
    val isPlayInstall: Boolean by lazy { installingPackageName() in PLAY_STORE_INSTALLERS }

    private fun installingPackageName(): String? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getInstallerPackageName(context.packageName)
        }
    } catch (e: PackageManager.NameNotFoundException) {
        Timber.w(e, "Own package not found - the install source reads as not Google Play")
        null
    } catch (e: IllegalArgumentException) {
        Timber.w(e, "Installer unknown - the install source reads as not Google Play")
        null
    }

    private companion object {
        // The Play Store app and the legacy Play installer id, the pair the phone module accepts too.
        val PLAY_STORE_INSTALLERS = setOf("com.android.vending", "com.google.android.feedback")
    }
}
