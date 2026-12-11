package com.sza.fastmediasorter.domain.model

import com.sza.fastmediasorter.domain.launcher.LauncherPrimaryWindow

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
