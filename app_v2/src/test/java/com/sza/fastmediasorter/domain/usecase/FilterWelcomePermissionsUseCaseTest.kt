package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.domain.launcher.LauncherPrimaryWindow
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.PermissionEntry
import com.sza.fastmediasorter.domain.model.PermissionGrantKind
import com.sza.fastmediasorter.domain.model.PermissionGroup
import com.sza.fastmediasorter.domain.model.WelcomePermissionContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FilterWelcomePermissionsUseCaseTest {

    private val useCase = FilterWelcomePermissionsUseCase()

    private val sampleEntries = listOf(
        entry(id = "read_media_images", optional = false, group = PermissionGroup.STORAGE),
        entry(id = "read_media_video", optional = false, group = PermissionGroup.STORAGE),
        entry(id = "read_media_audio", optional = false, group = PermissionGroup.STORAGE),
        entry(
            id = "manage_media",
            optional = false,
            group = PermissionGroup.STORAGE,
            grantKind = PermissionGrantKind.SYSTEM_SCREEN,
        ),
        entry(id = "access_local_network", optional = true, group = PermissionGroup.NETWORK),
        entry(id = "read_contacts", optional = true, group = PermissionGroup.CONTACTS),
        entry(id = "camera", optional = true, group = PermissionGroup.CAMERA),
        entry(id = "access_fine_location", optional = true, group = PermissionGroup.LOCATION),
        entry(id = "access_coarse_location", optional = true, group = PermissionGroup.LOCATION),
        entry(id = "record_audio", optional = true, group = PermissionGroup.MICROPHONE),
        entry(id = "post_notifications", optional = true, group = PermissionGroup.NOTIFICATION),
        entry(
            id = "battery_optimization",
            optional = true,
            group = PermissionGroup.SYSTEM,
            grantKind = PermissionGrantKind.SYSTEM_SCREEN,
        ),
        entry(
            id = "system_alert_window",
            optional = true,
            group = PermissionGroup.SYSTEM,
            grantKind = PermissionGrantKind.SYSTEM_SCREEN,
        ),
        entry(
            id = "request_install_packages",
            optional = true,
            group = PermissionGroup.SYSTEM,
            grantKind = PermissionGrantKind.SYSTEM_SCREEN,
        ),
        entry(
            id = "screen_capture_consent",
            optional = true,
            group = PermissionGroup.SYSTEM,
            grantKind = PermissionGrantKind.PER_USE_CONSENT,
        ),
        entry(id = "read_phone_state", optional = true, group = PermissionGroup.SYSTEM),
        entry(id = "activity_recognition", optional = true, group = PermissionGroup.SYSTEM),
        entry(
            id = "notification_listener",
            optional = true,
            group = PermissionGroup.SYSTEM,
            grantKind = PermissionGrantKind.SYSTEM_SCREEN,
        ),
        entry(
            id = "write_settings",
            optional = true,
            group = PermissionGroup.SYSTEM,
            grantKind = PermissionGrantKind.SYSTEM_SCREEN,
        ),
        entry(
            id = "access_notification_policy",
            optional = true,
            group = PermissionGroup.SYSTEM,
            grantKind = PermissionGrantKind.SYSTEM_SCREEN,
        ),
        entry(id = "nearby_wifi_devices", optional = true, group = PermissionGroup.NETWORK),
        entry(id = "bluetooth_connect", optional = true, group = PermissionGroup.NETWORK),
    )

    @Test
    fun `resource manager with gestures off and local net on keeps only media, local net and notifications`() {
        val context = WelcomePermissionContext.from(
            settings = AppSettings(smbEnabled = true, gestureOverlayEnabled = false),
            isTvMode = false,
            primaryWindow = LauncherPrimaryWindow.RESOURCE_MANAGER,
            launcherAvailable = true,
            hasCameraFeature = true,
            hasMicFeature = true,
        )

        val ids = useCase(sampleEntries, context).map { it.id }

        assertEquals(
            listOf(
                "read_media_images",
                "read_media_video",
                "read_media_audio",
                "manage_media",
                "access_local_network",
                "post_notifications",
            ),
            ids,
        )
    }

    @Test
    fun `local network permission is hidden when all local network toggles are off`() {
        val context = WelcomePermissionContext.from(
            settings = AppSettings(
                smbEnabled = false,
                sftpEnabled = false,
                ftpEnabled = false,
                gestureOverlayEnabled = false,
            ),
            isTvMode = false,
            primaryWindow = LauncherPrimaryWindow.RESOURCE_MANAGER,
            launcherAvailable = true,
            hasCameraFeature = true,
            hasMicFeature = true,
        )

        val ids = useCase(sampleEntries, context).map { it.id }.toSet()

        assertFalse("access_local_network" in ids)
        assertTrue("post_notifications" in ids)
    }

    @Test
    fun `overlay permission follows gesture toggle on phone or tablet and stays off on tv`() {
        val nonTv = WelcomePermissionContext.from(
            settings = AppSettings(gestureOverlayEnabled = true),
            isTvMode = false,
            primaryWindow = LauncherPrimaryWindow.RESOURCE_MANAGER,
            launcherAvailable = true,
            hasCameraFeature = true,
            hasMicFeature = true,
        )
        val tv = nonTv.copy(gesturesEnabled = false, isTvMode = true)

        assertTrue("system_alert_window" in useCase(sampleEntries, nonTv).map { it.id })
        assertFalse("system_alert_window" in useCase(sampleEntries, tv).map { it.id })
    }

    @Test
    fun `launcher primary window includes launcher entries on non-tv devices`() {
        val context = WelcomePermissionContext.from(
            settings = AppSettings(gestureOverlayEnabled = false),
            isTvMode = false,
            primaryWindow = LauncherPrimaryWindow.HOME_SCREEN,
            launcherAvailable = true,
            hasCameraFeature = true,
            hasMicFeature = true,
        )

        val ids = useCase(sampleEntries, context).map { it.id }.toSet()

        assertTrue("read_contacts" in ids)
        assertTrue("read_phone_state" in ids)
        assertTrue("notification_listener" in ids)
        assertTrue("activity_recognition" in ids)
        assertTrue("access_fine_location" in ids)
        assertTrue("access_coarse_location" in ids)
        assertTrue("bluetooth_connect" in ids)
        assertFalse("camera" in ids)
        assertFalse("record_audio" in ids)
        assertFalse("system_alert_window" in ids)
        assertFalse("screen_capture_consent" in ids)
    }

    @Test
    fun `tv mode excludes camera, mic, overlay, launcher and mobile-only entries`() {
        val context = WelcomePermissionContext.from(
            settings = AppSettings(smbEnabled = true, gestureOverlayEnabled = true),
            isTvMode = true,
            primaryWindow = LauncherPrimaryWindow.HOME_SCREEN,
            launcherAvailable = true,
            hasCameraFeature = true,
            hasMicFeature = true,
        )

        val ids = useCase(sampleEntries, context).map { it.id }.toSet()

        assertTrue("read_media_images" in ids)
        assertTrue("access_local_network" in ids)
        assertTrue("post_notifications" in ids)
        listOf(
            "camera",
            "record_audio",
            "system_alert_window",
            "read_contacts",
            "read_phone_state",
            "notification_listener",
            "activity_recognition",
            "access_fine_location",
            "access_coarse_location",
            "nearby_wifi_devices",
            "bluetooth_connect",
            "battery_optimization",
            "write_settings",
            "access_notification_policy",
            "screen_capture_consent",
        ).forEach { excluded ->
            assertFalse("$excluded must be excluded in TV mode", excluded in ids)
        }
    }

    @Test
    fun `enable-all expands hardware tools without forcing overlay or per-use consent`() {
        val context = WelcomePermissionContext.from(
            settings = AppSettings(gestureOverlayEnabled = false),
            isTvMode = false,
            primaryWindow = LauncherPrimaryWindow.RESOURCE_MANAGER,
            launcherAvailable = true,
            hasCameraFeature = true,
            hasMicFeature = false,
            isEnableAllFlow = true,
        )

        val ids = useCase(sampleEntries, context).map { it.id }.toSet()

        assertTrue("camera" in ids)
        assertFalse("record_audio" in ids)
        assertTrue("nearby_wifi_devices" in ids)
        assertTrue("battery_optimization" in ids)
        assertTrue("write_settings" in ids)
        assertTrue("access_notification_policy" in ids)
        assertTrue("access_fine_location" in ids)
        assertTrue("request_install_packages" in ids)
        assertFalse("system_alert_window" in ids)
        assertFalse("screen_capture_consent" in ids)
    }

    private fun entry(
        id: String,
        optional: Boolean,
        group: PermissionGroup,
        grantKind: PermissionGrantKind = PermissionGrantKind.RUNTIME_DIALOG,
    ) = PermissionEntry(
        id = id,
        manifestName = "test.permission.$id",
        titleRes = 1,
        descriptionRes = 2,
        group = group,
        optional = optional,
        grantKind = grantKind,
    )
}
