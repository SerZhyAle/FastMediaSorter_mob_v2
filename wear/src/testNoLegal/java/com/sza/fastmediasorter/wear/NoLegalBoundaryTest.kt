package com.sza.fastmediasorter.wear

import com.sza.fastmediasorter.wear.capability.NoLegalWearRestrictedCapabilities
import com.sza.fastmediasorter.wear.domain.catalog.HomeSectionCatalog
import com.sza.fastmediasorter.wear.domain.catalog.WearAppCatalog
import com.sza.fastmediasorter.wear.domain.model.HomeSectionId
import com.sza.fastmediasorter.wear.domain.model.HomeSectionVisibility
import com.sza.fastmediasorter.wear.domain.model.WearAppId
import com.sza.fastmediasorter.wear.domain.model.WearFaceSlots
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S3178: the other half of the boundary - the sideload artifact keeps the whole product.
 *
 * Strategic §2 states it as a non-goal: `noLegal` does not change behaviour to make the store variant
 * simpler. This test is what makes that checkable, because the cheapest way to pass `StoreBoundaryTest`
 * would be to delete the capability from both flavors, and that would fail here.
 */
class NoLegalBoundaryTest {

    private val capabilities = NoLegalWearRestrictedCapabilities()

    @Test
    fun `every policy category is offered by the sideload build`() {
        assertTrue("media access", capabilities.offersMediaAccess)
        assertTrue("voice recording", capabilities.offersVoiceRecording)
        assertTrue("remote sources", capabilities.offersRemoteSources)
        assertTrue("device diagnostics", capabilities.offersDeviceDiagnostics)
        assertTrue("nearby device state", capabilities.offersNearbyDeviceState)
        assertTrue("health features", capabilities.offersHealthFeatures)
        assertTrue("body sensor diagnostics", capabilities.offersBodySensorDiagnostics)
        assertTrue("screen capture", capabilities.offersScreenCapture)
        assertTrue("content transfer", capabilities.offersContentTransfer)
        assertTrue("external entry points", capabilities.offersExternalEntryPoints)
        assertTrue("credential entry", capabilities.offersCredentialEntry)
        assertTrue("screen takeover programs", capabilities.offersScreenTakeoverPrograms)
        assertTrue("automatic listening start", capabilities.startsListeningAutomatically)
        assertTrue("system shade lock", capabilities.locksSystemShade)
    }

    @Test
    fun `the face slots keep the app data default`() {
        // S4023: the store build got its own default; the sideload face must not change with it.
        assertEquals(WearFaceSlots.DEFAULT_OPTIONS, capabilities.faceSlotDefaults)
    }

    @Test
    fun `every home origin is still drawn`() {
        val sections = HomeSectionCatalog.sectionsFor(sideloadVisibility(streamsEnabled = true)).map { it.id }

        listOf(
            HomeSectionId.RESOURCES,
            HomeSectionId.PHONE,
            HomeSectionId.LOCAL,
            HomeSectionId.STREAMS,
            HomeSectionId.APPS,
            HomeSectionId.BROADCAST,
            HomeSectionId.PHONE_CAMERA,
            HomeSectionId.FAVOURITES
        ).forEach { id ->
            assertTrue("$id is missing from the sideload home screen", sections.contains(id))
        }
    }

    @Test
    fun `every program the store build withholds is still offered here`() {
        val apps = WearAppCatalog.apps(capabilities).map { it.id }

        listOf(
            WearAppId.NETWORK_MONITOR,
            WearAppId.VOICE_RECORDER,
            WearAppId.SYSTEM_INFO,
            WearAppId.MOTION_MONITOR,
            WearAppId.BODY_SENSOR,
            WearAppId.BLOOD_PRESSURE,
            WearAppId.BROADCAST,
            WearAppId.TOURIST,
            // S3362: the three the store build gave up last. They are the owner's own tools, which
            // is the reason this half of the boundary exists at all - withholding them from Play
            // must cost the sideload build nothing.
            WearAppId.WATER_FLASHLIGHT,
            WearAppId.SOS,
            WearAppId.CLIPBOARD
        ).forEach { id ->
            assertTrue("$id is missing from the sideload apps list", apps.contains(id))
        }
    }

    /**
     * S3362: every program the module declares is offered here, named or not.
     *
     * The membership case above can only catch the programs somebody thought to list. `WearAppId`
     * is the closed set of watch programs and the sideload build is the whole product, so the two
     * must be the same set - which is the S3178 non-goal stated as an assertion rather than as a
     * list that has to be maintained alongside the catalog.
     */
    @Test
    fun `every declared program is offered by the sideload build`() {
        val apps = WearAppCatalog.apps(capabilities).map { it.id }

        assertEquals(WearAppId.entries.filterNot { it.isDebugOnly }.toSet(), apps.toSet())
        assertEquals(
            WearAppId.entries.toSet(),
            WearAppCatalog.apps(capabilities, offersDebugTools = true).map { it.id }.toSet()
        )
    }

    /**
     * S3358: the mirror of the store build's case, and the reason an entry cannot be scoped away.
     *
     * Declaring a row `noLegal`-only passes the store test whether or not the row exists here, so
     * without this half the cheapest repair for a red standard sweep would be to narrow every entry
     * until nothing is walked anywhere. The two cases contradict each other by construction.
     */
    @Test
    fun `the declared walk claims every row this flavor draws`() {
        WearWalkContract.assertScopeMatchesCatalogs(
            flavor = "noLegal",
            sections = HomeSectionCatalog.sectionsFor(sideloadVisibility(streamsEnabled = true)).map { it.id },
            apps = WearAppCatalog.apps(capabilities).map { it.id }
        )
    }

    private fun sideloadVisibility(streamsEnabled: Boolean) = HomeSectionVisibility(
        streamsEnabled = streamsEnabled,
        lastUsedApp = null,
        offersMediaAccess = capabilities.offersMediaAccess,
        offersRemoteSources = capabilities.offersRemoteSources,
        offersContentTransfer = capabilities.offersContentTransfer,
        offersVoiceRecording = capabilities.offersVoiceRecording
    )
}
