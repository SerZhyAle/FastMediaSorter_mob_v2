package com.sza.fastmediasorter.data.permissions

import android.Manifest
import android.net.Uri
import android.provider.Settings
import com.sza.fastmediasorter.domain.model.PermissionEntry
import com.sza.fastmediasorter.domain.model.PermissionGrantKind
import com.sza.fastmediasorter.domain.model.PermissionGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PermissionGrantIntentFactoryTest {

    private val app = RuntimeEnvironment.getApplication()
    private val factory = PermissionGrantIntentFactory(app)

    @Test
    fun `write_settings routes to package-scoped ACTION_MANAGE_WRITE_SETTINGS`() {
        val intent = factory.grantIntent(systemScreenEntry("write_settings", Manifest.permission.WRITE_SETTINGS))

        assertEquals(Settings.ACTION_MANAGE_WRITE_SETTINGS, intent.action)
        assertEquals(Uri.parse("package:${app.packageName}"), intent.data)
    }

    @Test
    fun `access_notification_policy routes to unscoped ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS`() {
        val intent = factory.grantIntent(
            systemScreenEntry("access_notification_policy", Manifest.permission.ACCESS_NOTIFICATION_POLICY),
        )

        assertEquals(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS, intent.action)
        assertNull(intent.data)
    }

    private fun systemScreenEntry(id: String, manifestName: String) = PermissionEntry(
        id = id,
        manifestName = manifestName,
        titleRes = 0,
        descriptionRes = 0,
        group = PermissionGroup.SYSTEM,
        optional = true,
        grantKind = PermissionGrantKind.SYSTEM_SCREEN,
    )
}
