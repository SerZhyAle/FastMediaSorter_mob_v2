package com.sza.fastmediasorter.ui.tourist.helpers

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ActivityTouristInfoBinding
import com.sza.fastmediasorter.domain.model.tourist.TouristDashboardState
import com.sza.fastmediasorter.ui.common.permissions.canRequestPermission
import com.sza.fastmediasorter.ui.common.permissions.markPermissionRequested

/**
 * Explains the first grant the Tourist dashboard is missing and offers its system request, or the app
 * settings once the platform will no longer show that request.
 *
 * The activity owns the result launcher: it must be registered before the activity starts, and this
 * manager is created later, in the deferred setupViews.
 */
class TouristPermissionManager(
    private val activity: ComponentActivity,
    private val binding: ActivityTouristInfoBinding,
    private val launchRequest: (Array<String>) -> Unit,
) {

    /** The banner state the card was last bound for, so a 1 Hz telemetry re-bind skips the binder calls. */
    private var boundBanner: BannerKind? = null

    fun bind(state: TouristDashboardState) {
        val banner = activeBanner(state)
        binding.cardPermission.isVisible = banner != null
        if (banner == null) {
            boundBanner = null
            return
        }
        if (banner == boundBanner) return
        boundBanner = banner
        applyBanner(banner)
    }

    /**
     * FMSAND-5665: asks to upgrade approximate location to precise, for saving a spot. Past the point where
     * the system shows the request, the app settings are the only place left to grant it.
     */
    fun requestPreciseLocation() {
        val permission = Manifest.permission.ACCESS_FINE_LOCATION
        if (activity.canRequestPermission(permission)) {
            val request = requestSet(permission)
            request.forEach { activity.markPermissionRequested(it) }
            launchRequest(request)
        } else {
            openAppSettings()
        }
    }

    /** Whether the request can still be shown changes only outside this screen, and comes back through onResume. */
    fun invalidate() {
        boundBanner = null
    }

    /**
     * FMSAND-5771: checks location permission first, then the system Location toggle so granting
     * permission while device Location is off surfaces a dedicated Location-OFF warning before
     * rotating to physical-activity permission.
     */
    private fun activeBanner(state: TouristDashboardState): BannerKind? = when {
        !state.hasLocationPermission -> BannerKind.LOCATION_PERMISSION
        !state.isLocationEnabled -> BannerKind.LOCATION_OFF
        // stepsAvailable already implies the build declares the permission (S1614), so a build without it
        // never offers a request the system would refuse outright.
        state.stepsAvailable && !state.hasActivityRecognitionPermission &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> BannerKind.ACTIVITY_PERMISSION
        else -> null
    }

    private fun applyBanner(banner: BannerKind) {
        when (banner) {
            BannerKind.LOCATION_PERMISSION -> applyPermissionAction(
                permission = Manifest.permission.ACCESS_FINE_LOCATION,
                messageRes = R.string.tourist_permission_location_message,
            )
            BannerKind.LOCATION_OFF -> {
                binding.tvPermissionTitle.setText(R.string.tourist_status_location_off)
                binding.tvPermissionMessage.setText(R.string.tourist_location_off_message)
                binding.btnPermissionAction.setText(R.string.tourist_permission_open_settings)
                binding.btnPermissionAction.setOnClickListener { openLocationSettings() }
            }
            BannerKind.ACTIVITY_PERMISSION -> applyPermissionAction(
                permission = Manifest.permission.ACTIVITY_RECOGNITION,
                messageRes = R.string.tourist_permission_steps_message,
            )
        }
    }

    private fun applyPermissionAction(permission: String, messageRes: Int) {
        binding.tvPermissionTitle.setText(R.string.tourist_status_permission_required)
        binding.tvPermissionMessage.setText(messageRes)
        binding.btnPermissionAction.setText(
            if (activity.canRequestPermission(permission)) {
                R.string.tourist_permission_grant
            } else {
                R.string.tourist_permission_open_settings
            },
        )
        binding.btnPermissionAction.setOnClickListener {
            if (activity.canRequestPermission(permission)) {
                val request = requestSet(permission)
                request.forEach { activity.markPermissionRequested(it) }
                launchRequest(request)
            } else {
                openAppSettings()
            }
        }
    }

    /**
     * Location is asked as the fine and coarse pair: since API 31 the dialog offers "approximate", and a
     * fine-only request would leave the user no way to grant that choice.
     */
    private fun requestSet(permission: String): Array<String> =
        if (permission == Manifest.permission.ACCESS_FINE_LOCATION) {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        } else {
            arrayOf(permission)
        }

    private fun openAppSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", activity.packageName, null),
        )
        activity.startActivity(intent)
    }

    private fun openLocationSettings() {
        runCatching {
            activity.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        }.onFailure {
            runCatching { activity.startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
    }

    private enum class BannerKind {
        LOCATION_PERMISSION,
        LOCATION_OFF,
        ACTIVITY_PERMISSION,
    }
}
