package com.sza.fastmediasorter.data.permissions

import android.Manifest
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.PermissionGrantKind
import com.sza.fastmediasorter.domain.model.PermissionGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Unit tests for [PermissionRegistryRepositoryImpl]: SDK-range filtering (minSdk/maxSdk) of the
 * static entry list and group derivation. Robolectric pins Build.VERSION.SDK_INT so the SDK gates
 * are deterministic; flavor gates resolve against the test variant's BuildConfig.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PermissionRegistryRepositoryImplTest {

    private val repo = permissionRegistry()

    @Test
    fun `getEntries excludes entries below or above the SDK window on API 33`() {
        val ids = repo.getEntries().map { it.id }.toSet()
        // READ_EXTERNAL_STORAGE has maxSdk=32 → excluded on 33.
        assertFalse("read_external_storage" in ids)
        // READ_MEDIA_* require minSdk=33 → included on 33.
        assertTrue("read_media_images" in ids)
        assertTrue("read_media_video" in ids)
        // access_local_network needs minSdk=37 → excluded on 33.
        assertFalse("access_local_network" in ids)
    }

    @Test
    fun `getEntries respects minSdk lower bound`() {
        // manage_media needs minSdk=31 → present on 33.
        assertTrue("manage_media" in repo.getEntries().map { it.id })
    }

    @Test
    fun `getGroups covers every group that has applicable entries`() {
        val groups = repo.getGroups().map { it.group }.toSet()
        val entryGroups = repo.getEntries().map { it.group }.toSet()
        // S1454: containment, not equality. getGroups() deliberately keeps the header of a group whose
        // only entry is flavor-gated-out, so the welcome set can render an entry marked
        // shownInWelcomeDespiteGates; BuildPermissionRowsUseCase drops a header that resolves to no
        // entries. Equality only held on flavors where every group happens to keep a gate-passing entry.
        assertTrue(
            "a group with applicable entries must have a header: ${entryGroups - groups}",
            groups.containsAll(entryGroups),
        )
        // STORAGE always has entries on API 33.
        assertTrue(PermissionGroup.STORAGE in groups)
    }

    @Test
    fun `getGroups preserves PermissionGroup declaration order`() {
        val groups = repo.getGroups().map { it.group }
        val declarationOrder = PermissionGroup.entries.filter { it in groups.toSet() }
        assertTrue(groups == declarationOrder)
    }

    @Test
    fun `S0786 registers the opt-in location geotag permission in registry, onboarding and groups`() {
        val location = repo.getEntries().firstOrNull { it.id == "access_fine_location" }
        assertNotNull("location permission must be registered", location)
        assertEquals(PermissionGroup.LOCATION, location!!.group)
        assertTrue("location geotag must be optional (decline = no coordinates)", location.optional)
        // Surfaces in onboarding so the user can grant it at first run, not only via system settings.
        assertTrue("access_fine_location" in repo.getWelcomeEntries().map { it.id })
        assertTrue(PermissionGroup.LOCATION in repo.getGroups().map { it.group })
    }

    @Test
    fun `S2013 the location row names the launcher and monitor uses only on builds that ship them`() {
        // The row said "only geotag" on every flavor, while standard/noLegal also drive the compass,
        // speed, altitude and map gadgets and the Network Monitor's GNSS and Wi-Fi sections from the
        // same grant. Play judges a location declaration against what the app tells the user, so the
        // inaccurate half is the claim, not the permission. Both directions are asserted because a
        // wording that over-discloses on lite is the mirror defect, not a safe default.
        val geotagOnly = locationRow(permissionRegistry(launcherAvailable = false, networkMonitorAvailable = false))
        assertEquals(R.string.perm_title_location, geotagOnly.titleRes)
        assertEquals(R.string.perm_desc_location, geotagOnly.descriptionRes)
        assertEquals(R.string.perm_rationale_location, geotagOnly.rationaleRes)

        val withLauncher = locationRow(permissionRegistry(launcherAvailable = true, networkMonitorAvailable = false))
        assertEquals(R.string.perm_title_location_extended, withLauncher.titleRes)
        assertEquals(R.string.perm_rationale_location_extended, withLauncher.rationaleRes)

        // Either consumer alone is enough - the Network Monitor ships without the launcher in no flavor
        // today, but the wording must not depend on that coincidence.
        val withMonitor = locationRow(permissionRegistry(launcherAvailable = false, networkMonitorAvailable = true))
        assertEquals(R.string.perm_desc_location_extended, withMonitor.descriptionRes)
        assertEquals(R.string.perm_rationale_location_extended, withMonitor.rationaleRes)

        // S4670: the coarse row follows the same split - the geotag paragraph everywhere, the map-gadget
        // wording on builds that place them - because the geotag request shows this row's rationale now.
        val coarseGeotagOnly = permissionRegistry(launcherAvailable = false, networkMonitorAvailable = false)
            .getEntries().first { it.id == "access_coarse_location" }
        assertEquals(R.string.perm_desc_access_coarse_location, coarseGeotagOnly.descriptionRes)
        assertEquals(R.string.perm_rationale_access_coarse_location, coarseGeotagOnly.rationaleRes)
        val coarseWithLauncher = permissionRegistry(launcherAvailable = true, networkMonitorAvailable = false)
            .getEntries().first { it.id == "access_coarse_location" }
        assertEquals(R.string.perm_desc_access_coarse_location_extended, coarseWithLauncher.descriptionRes)
        assertEquals(R.string.perm_rationale_access_coarse_location_extended, coarseWithLauncher.rationaleRes)
    }

    private fun locationRow(registry: PermissionRegistryRepositoryImpl) =
        registry.getEntries().first { it.id == "access_fine_location" }

    @Test
    fun `S1335 registers the read-contacts permission in registry, onboarding and groups`() {
        val contacts = repo.getEntries().firstOrNull { it.id == "read_contacts" }
        // S1454: the row is gated on SUPPORT_LAUNCHER, and a build without the launcher does not compile
        // in the only seam onto ContactsContract - so on those flavors its absence is the correct state,
        // and lite additionally strips the manifest declaration. Assert that direction rather than skip
        // it, so the gate stays covered from both sides.
        // S4030: a second gate - the Play rollback (fms.readContacts=off) strips the permission from the
        // standard manifest while the launcher stays, and the row must disappear with it.
        if (!BuildConfig.SUPPORT_LAUNCHER || !BuildConfig.DECLARES_READ_CONTACTS) {
            assertTrue(
                "read_contacts must not be offered where the launcher is absent or the permission is stripped",
                contacts == null,
            )
            return
        }
        assertNotNull("read_contacts must be registered", contacts)
        assertEquals(PermissionGroup.CONTACTS, contacts!!.group)
        assertTrue("read_contacts must be optional", contacts.optional)
        assertTrue("read_contacts" in repo.getWelcomeEntries().map { it.id })
        assertTrue(PermissionGroup.CONTACTS in repo.getGroups().map { it.group })
    }

    @Test
    fun `S2012 the all-files row is offered only where the flavor declares the permission`() {
        val allFiles = repo.getEntries().firstOrNull { it.id == "manage_external_storage" }
        // Google Play refused two updates over MANAGE_EXTERNAL_STORAGE, so it survives only in
        // src/noLegal. Asserted from both sides like read_contacts above: a row offering a system
        // screen the merged manifest gives the build no standing on is the defect this gate removes.
        if (!BuildConfig.IS_NO_LEGAL_FLAVOR) {
            assertTrue(
                "manage_external_storage must not be offered where the manifest does not declare it",
                allFiles == null,
            )
            return
        }
        assertNotNull("manage_external_storage must be registered on noLegal", allFiles)
        assertEquals(PermissionGroup.STORAGE, allFiles!!.group)
        assertTrue("manage_external_storage" in repo.getWelcomeEntries().map { it.id })
    }

    @Test
    fun `S1436 onboarding is a superset of settings and differs only on welcome-only entries`() {
        val settings = repo.getEntries().map { it.id }.toSet()
        val welcome = repo.getWelcomeEntries()
        val welcomeIds = welcome.map { it.id }.toSet()
        assertTrue("onboarding must never hide a permission Settings shows", settings.all { it in welcomeIds })
        // Anything onboarding adds must say so in the registry - the difference is declared, not coded.
        val extra = welcome.filter { it.id !in settings }
        val undeclared = extra.filterNot { it.shownInWelcomeDespiteGates }.map { it.id }
        assertTrue("onboarding-only entries without the flag: $undeclared", undeclared.isEmpty())
    }

    @Test
    fun `every declared build-gate names an existing boolean BuildConfig field`() {
        // Guards against a typo'd / removed buildGates string silently dropping a permission:
        // such a name resolves on no variant, so this standardDebug run fails fast on it.
        val byName = BuildConfig::class.java.fields.associateBy { it.name }
        repo.declaredBuildGateFields.forEach { fieldName ->
            val field = byName[fieldName]
            assertNotNull("Permission build-gate references unknown BuildConfig field: $fieldName", field)
            assertEquals("Build-gate field $fieldName must be boolean type", java.lang.Boolean.TYPE, field!!.type)
        }
    }

    @Test
    fun `every declared build-gate resolves through a mapped value, not the fallback`() {
        // The BuildConfig-field check above cannot catch a name that exists but has no value in the
        // resolver: such a gate falls through to false on every variant and silently hides its
        // permission. Assert the resolver is total over the declared set instead.
        val unmapped = repo.declaredBuildGateFields - repo.mappedBuildGateFields
        assertTrue("Build-gates with no value in the resolver: $unmapped", unmapped.isEmpty())
    }

    @Test
    fun `S4006 each formerly unexplained permission resolves to its own paragraph`() {
        // Without a rationaleRes the request falls back to the four-word list label, which is the gap
        // docs/SECURITY_POSTURE.md recorded. getRationale reads the raw list, so no build gate hides a row.
        val expected = mapOf(
            android.Manifest.permission.CAMERA to R.string.perm_rationale_camera,
            android.Manifest.permission.READ_PHONE_STATE to R.string.perm_rationale_read_phone_state,
            android.Manifest.permission.BLUETOOTH_CONNECT to R.string.perm_rationale_bluetooth_connect,
            android.Manifest.permission.NEARBY_WIFI_DEVICES to R.string.perm_rationale_nearby_wifi_devices,
            android.Manifest.permission.POST_NOTIFICATIONS to R.string.perm_rationale_post_notifications,
            android.Manifest.permission.MANAGE_MEDIA to R.string.perm_rationale_manage_media,
            android.Manifest.permission.SYSTEM_ALERT_WINDOW to R.string.perm_rationale_system_alert_window,
            android.Manifest.permission.REQUEST_INSTALL_PACKAGES to R.string.perm_rationale_request_install_packages,
            android.Manifest.permission.BIND_NOTIFICATION_LISTENER_SERVICE to
                R.string.perm_rationale_notification_listener,
        )
        expected.forEach { (permission, paragraph) ->
            assertEquals(permission, paragraph, repo.getRationale(permission)?.detailRes)
        }
    }

    @Test
    fun `registers write_settings and access_notification_policy as optional system-screen rows`() {
        val entries = repo.getEntries().associateBy { it.id }
        val welcomeIds = repo.getWelcomeEntries().map { it.id }.toSet()

        if (!BuildConfig.DECLARES_WRITE_SETTINGS || !BuildConfig.DECLARES_NOTIFICATION_POLICY) {
            assertFalse(
                "a permission the manifest strips must not be offered",
                "write_settings" in entries || "access_notification_policy" in entries,
            )
            return
        }

        val writeSettings = entries["write_settings"]
        assertNotNull("write_settings must be registered", writeSettings)
        assertEquals(Manifest.permission.WRITE_SETTINGS, writeSettings!!.manifestName)
        assertEquals(PermissionGroup.SYSTEM, writeSettings.group)
        assertTrue(writeSettings.optional)
        assertEquals(PermissionGrantKind.SYSTEM_SCREEN, writeSettings.grantKind)
        assertEquals(
            R.string.perm_rationale_write_settings,
            repo.getRationale(Manifest.permission.WRITE_SETTINGS)?.detailRes,
        )
        assertTrue("write_settings" in welcomeIds)

        val dnd = entries["access_notification_policy"]
        assertNotNull("access_notification_policy must be registered", dnd)
        assertEquals(Manifest.permission.ACCESS_NOTIFICATION_POLICY, dnd!!.manifestName)
        assertEquals(PermissionGroup.SYSTEM, dnd.group)
        assertTrue(dnd.optional)
        assertEquals(PermissionGrantKind.SYSTEM_SCREEN, dnd.grantKind)
        assertEquals(
            R.string.perm_rationale_access_notification_policy,
            repo.getRationale(Manifest.permission.ACCESS_NOTIFICATION_POLICY)?.detailRes,
        )
        assertTrue("access_notification_policy" in welcomeIds)
    }
}
