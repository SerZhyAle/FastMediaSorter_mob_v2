package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.domain.launcher.LauncherPrimaryWindow
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.PermissionEntry
import com.sza.fastmediasorter.domain.model.PermissionGrantKind
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Snapshot of the user's onboarding choices and device hardware capabilities used to narrow the
 * Welcome page 5 permission list and Grant All chain to features the user actually chose.
 */
data class WelcomePermissionContext(
    val launcherSelected: Boolean,
    val gesturesEnabled: Boolean,
    val localNetworkEnabled: Boolean,
    val hasCameraFeature: Boolean,
    val hasMicFeature: Boolean,
    val isTvMode: Boolean,
    val isEnableAllFlow: Boolean = false,
) {
    companion object {
        fun from(
            settings: AppSettings,
            isTvMode: Boolean,
            primaryWindow: LauncherPrimaryWindow,
            launcherAvailable: Boolean,
            hasCameraFeature: Boolean,
            hasMicFeature: Boolean,
            isEnableAllFlow: Boolean = false,
        ): WelcomePermissionContext = WelcomePermissionContext(
            launcherSelected = launcherAvailable && primaryWindow != LauncherPrimaryWindow.RESOURCE_MANAGER,
            gesturesEnabled = settings.gestureOverlayEnabled && !isTvMode,
            localNetworkEnabled = settings.smbEnabled || settings.sftpEnabled || settings.ftpEnabled,
            hasCameraFeature = hasCameraFeature && !isTvMode,
            hasMicFeature = hasMicFeature && !isTvMode,
            isTvMode = isTvMode,
            isEnableAllFlow = isEnableAllFlow,
        )
    }
}

/**
 * S5306: narrows the build-wide [PermissionRegistryRepository.getWelcomeEntries] set so Welcome
 * page 5 and Grant All only ask for core media permissions plus optional permissions backed by the
 * user's wizard choices and device hardware (or the Enable All flow).
 */
@Singleton
class FilterWelcomePermissionsUseCase @Inject constructor() {

    operator fun invoke(
        entries: List<PermissionEntry>,
        context: WelcomePermissionContext,
    ): List<PermissionEntry> = entries.filter { isIncluded(it, context) }

    private fun isIncluded(entry: PermissionEntry, ctx: WelcomePermissionContext): Boolean = when {
        !entry.optional -> true
        // Per-use consents (such as screen capture) cannot be pre-granted; keep them in Settings only.
        entry.grantKind == PermissionGrantKind.PER_USE_CONSENT -> false
        else -> isOptionalIncluded(entry.id, ctx)
    }

    private fun isOptionalIncluded(id: String, ctx: WelcomePermissionContext): Boolean = when (id) {
        "post_notifications" -> true
        "access_local_network" -> ctx.localNetworkEnabled || ctx.isEnableAllFlow
        "system_alert_window" -> ctx.gesturesEnabled
        in LAUNCHER_ONLY_IDS -> ctx.launcherSelected && !ctx.isTvMode
        in LAUNCHER_OR_ENABLE_ALL_MOBILE_IDS -> (ctx.launcherSelected || ctx.isEnableAllFlow) && !ctx.isTvMode
        "camera" -> ctx.isEnableAllFlow && ctx.hasCameraFeature
        "record_audio" -> ctx.isEnableAllFlow && ctx.hasMicFeature
        "nearby_wifi_devices",
        "battery_optimization",
        -> ctx.isEnableAllFlow && !ctx.isTvMode
        "request_install_packages" -> ctx.isEnableAllFlow
        else -> ctx.isEnableAllFlow
    }

    private companion object {
        val LAUNCHER_ONLY_IDS = setOf(
            "read_contacts",
            "read_phone_state",
            "notification_listener",
            "activity_recognition",
        )

        val LAUNCHER_OR_ENABLE_ALL_MOBILE_IDS = setOf(
            "access_fine_location",
            "access_coarse_location",
            "bluetooth_connect",
        )
    }
}
