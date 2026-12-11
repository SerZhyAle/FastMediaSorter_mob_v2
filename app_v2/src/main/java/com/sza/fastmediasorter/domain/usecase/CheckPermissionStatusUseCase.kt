package com.sza.fastmediasorter.domain.usecase

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.sza.fastmediasorter.core.util.PermissionHelper
import com.sza.fastmediasorter.domain.model.PermissionEntry
import com.sza.fastmediasorter.domain.model.PermissionGrantKind
import com.sza.fastmediasorter.domain.model.PermissionStatus
import com.sza.fastmediasorter.domain.repository.PermissionRequestMarkerRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CheckPermissionStatusUseCase @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val requestMarker: PermissionRequestMarkerRepository,
) {
    operator fun invoke(context: Context, entry: PermissionEntry): PermissionStatus = when {
        // S1436: a per-use consent has no stored grant to read, so it is answered before the SDK
        // window and before any ContextCompat check - both would report a state that does not exist.
        entry.grantKind == PermissionGrantKind.PER_USE_CONSENT -> PermissionStatus.ASKED_EACH_TIME
        entry.minSdk > Build.VERSION.SDK_INT || entry.maxSdk < Build.VERSION.SDK_INT ->
            PermissionStatus.NOT_APPLICABLE
        else -> resolveGrantedState(context, entry)
    }

    private fun resolveGrantedState(context: Context, entry: PermissionEntry): PermissionStatus =
        resolveSpecialGrantStatus(entry.manifestName) ?: resolveRuntimePermissionStatus(context, entry)

    private fun resolveSpecialGrantStatus(manifestName: String): PermissionStatus? {
        val granted = when (manifestName) {
            Manifest.permission.MANAGE_EXTERNAL_STORAGE ->
                PermissionHelper.hasAllFilesAccessPermission(appContext)
            Manifest.permission.MANAGE_MEDIA ->
                PermissionHelper.hasManageMediaPermission(appContext)
            // S0429: a signature permission the app never holds, so checkSelfPermission below would
            // report DENIED to a user who had granted the access. The enabled-listener list is the only
            // thing that knows. Inlined rather than delegated: the launcher-side helper that answers the
            // same question lives in src/launcherEnabled, which src/main cannot see, and this is one call.
            Manifest.permission.BIND_NOTIFICATION_LISTENER_SERVICE ->
                appContext.packageName in NotificationManagerCompat.getEnabledListenerPackages(appContext)
            // S1436: like the overlay below, an appop the generic arm cannot read. The SDK guard is for
            // lint only - the entry's minSdk already keeps the row off older levels.
            Manifest.permission.REQUEST_INSTALL_PACKAGES ->
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    appContext.packageManager.canRequestPackageInstalls()
            // S1436: an appop, not a runtime permission - checkSelfPermission below always reports
            // DENIED for it, however the user answered on the overlay screen.
            Manifest.permission.SYSTEM_ALERT_WINDOW ->
                Settings.canDrawOverlays(appContext)
            Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS ->
                isIgnoringBatteryOptimizations()
            // Appop rather than a runtime permission - checkSelfPermission always reports DENIED.
            Manifest.permission.WRITE_SETTINGS ->
                Settings.System.canWrite(appContext)
            // Policy access is tracked by NotificationManager rather than checkSelfPermission.
            Manifest.permission.ACCESS_NOTIFICATION_POLICY ->
                isNotificationPolicyAccessGranted()
            else -> return null
        }
        return if (granted) PermissionStatus.GRANTED else PermissionStatus.DENIED
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(appContext.packageName)
    }

    private fun isNotificationPolicyAccessGranted(): Boolean {
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        return nm?.isNotificationPolicyAccessGranted == true
    }

    private fun resolveRuntimePermissionStatus(context: Context, entry: PermissionEntry): PermissionStatus {
        val granted = ContextCompat.checkSelfPermission(
            appContext,
            entry.manifestName,
        ) == PackageManager.PERMISSION_GRANTED
        return when {
            granted -> PermissionStatus.GRANTED
            !requestMarker.wasRequested(entry.id) ->
                // The platform reports "no rationale" both before the first request and after a
                // permanent denial; the request marker is what distinguishes the two.
                PermissionStatus.NOT_YET_REQUESTED
            else -> {
                val activity = context as? Activity
                val permanentlyDenied = activity != null &&
                    !ActivityCompat.shouldShowRequestPermissionRationale(activity, entry.manifestName)
                if (permanentlyDenied) PermissionStatus.PERMANENTLY_DENIED else PermissionStatus.DENIED
            }
        }
    }
}
