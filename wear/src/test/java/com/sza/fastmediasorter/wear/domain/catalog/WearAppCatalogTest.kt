package com.sza.fastmediasorter.wear.domain.catalog

import com.sza.fastmediasorter.wear.domain.capability.WearRestrictedCapabilities
import com.sza.fastmediasorter.wear.domain.model.WearApp
import com.sza.fastmediasorter.wear.domain.model.WearAppId
import com.sza.fastmediasorter.wear.domain.model.WearFaceSlotOption
import com.sza.fastmediasorter.wear.domain.model.WearFaceSlots
import com.sza.fastmediasorter.wear.domain.model.destinationFor
import com.sza.fastmediasorter.wear.ui.navigation.WearLaunchRoutes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private data class FakeCapabilities(
    override val offersCredentialEntry: Boolean = true,
    override val offersBodySensorDiagnostics: Boolean = true,
    override val locksSystemShade: Boolean = true,
    override val offersHealthFeatures: Boolean = true,
    // S3178: the eight store-boundary answers. Defaulted to the offering build so every test written
    // before the boundary keeps asserting the full product; a test about the store variant pins them.
    override val offersMediaAccess: Boolean = true,
    override val offersVoiceRecording: Boolean = true,
    override val startsListeningAutomatically: Boolean = true,
    override val offersRemoteSources: Boolean = true,
    override val offersDeviceDiagnostics: Boolean = true,
    override val offersNearbyDeviceState: Boolean = true,
    override val offersScreenCapture: Boolean = true,
    override val offersContentTransfer: Boolean = true,
    override val offersExternalEntryPoints: Boolean = true,
    // S3362: the ninth answer, defaulted the same way - the offering build keeps the two programs
    // whose screens swallow the dismiss gesture.
    override val offersScreenTakeoverPrograms: Boolean = true,
    override val faceSlotDefaults: List<WearFaceSlotOption> = WearFaceSlots.DEFAULT_OPTIONS,
) : WearRestrictedCapabilities

class WearAppCatalogTest {

    @Test
    fun `catalog returns the first set in declaration order`() {
        val ids = WearAppCatalog.apps(FakeCapabilities()).map { it.id }

        assertEquals(
            listOf(
                WearAppId.CALCULATOR,
                WearAppId.NETWORK_MONITOR,
                WearAppId.GAME,
                WearAppId.VOICE_RECORDER,
                WearAppId.SYSTEM_INFO,
                WearAppId.WATER_FLASHLIGHT,
                WearAppId.MOTION_MONITOR,
                WearAppId.BODY_SENSOR,
                WearAppId.BLOOD_PRESSURE,
                WearAppId.BROADCAST,
                WearAppId.STOPWATCH,
                WearAppId.TOURIST,
                WearAppId.CLIPBOARD,
                WearAppId.SOS
            ),
            ids
        )
    }

    @Test
    fun `every route equals its program canonical key`() {
        // S2751: the record no longer carries the address, so the parity is read where the address now
        // lives - the invariant is unchanged, only the place that answers "what is this program's route".
        WearAppCatalog.apps(FakeCapabilities(), offersDebugTools = true).forEach { app ->
            assertEquals(app.id.canonicalKey, WearLaunchRoutes.routeFor(destinationFor(app.id)))
        }
    }

    /**
     * S2457 / S2995: the two halves of the flavor claim, read in one run.
     *
     * Compiling `standard` proves the code builds there, never that the row is withheld - the answer is a
     * parameter, so the only place both answers can be seen at once is here.
     */
    @Test
    fun `the offering build lists the body sensor and health programs`() {
        val ids = WearAppCatalog.apps(FakeCapabilities()).map { it.id }

        assertTrue(ids.contains(WearAppId.BODY_SENSOR))
        assertTrue(ids.contains(WearAppId.MOTION_MONITOR))
        assertTrue(ids.contains(WearAppId.BLOOD_PRESSURE))
        assertTrue(ids.contains(WearAppId.TOURIST))
    }

    @Test
    fun `the withholding build drops health and body sensor programs`() {
        val offered = WearAppCatalog.apps(FakeCapabilities()).map { it.id }
        val withholdingCaps = FakeCapabilities(
            offersBodySensorDiagnostics = false,
            offersHealthFeatures = false
        )
        val withheld = WearAppCatalog.apps(withholdingCaps).map { it.id }

        assertFalse(withheld.contains(WearAppId.BODY_SENSOR))
        assertFalse(withheld.contains(WearAppId.MOTION_MONITOR))
        assertFalse(withheld.contains(WearAppId.BLOOD_PRESSURE))
        assertFalse(withheld.contains(WearAppId.TOURIST))
        val expectedWithheld = setOf(
            WearAppId.BODY_SENSOR,
            WearAppId.MOTION_MONITOR,
            WearAppId.BLOOD_PRESSURE,
            WearAppId.TOURIST
        )
        assertEquals(offered - expectedWithheld, withheld)
    }

    /**
     * S3362: the two screens a swipe cannot leave answer to one capability, and only to that one.
     *
     * Asserted here rather than only in `StoreBoundaryTest` because the store flavor answers false
     * to every capability at once, so it cannot tell which one withholds which row. Pinning them
     * one answer at a time is what stops a later edit from moving a program to a neighbouring gate
     * and leaving both tests green.
     */
    @Test
    fun `the screen takeover capability alone decides the flashlight and the distress signal`() {
        val withheld = WearAppCatalog.apps(FakeCapabilities(offersScreenTakeoverPrograms = false))
            .map { it.id }
        val offered = WearAppCatalog.apps(FakeCapabilities()).map { it.id }

        assertEquals(
            offered - setOf(WearAppId.WATER_FLASHLIGHT, WearAppId.SOS),
            withheld
        )
    }

    @Test
    fun `the clipboard follows the content transfer capability`() {
        val withheld = WearAppCatalog.apps(FakeCapabilities(offersContentTransfer = false))
            .map { it.id }
        val offered = WearAppCatalog.apps(FakeCapabilities()).map { it.id }

        assertEquals(offered - setOf(WearAppId.CLIPBOARD), withheld)
    }

    @Test
    fun `the debug ticket composer is hidden when debug tools are off and offered when enabled`() {
        val releaseIds = WearAppCatalog.apps(FakeCapabilities(), offersDebugTools = false).map { it.id }
        val debugIds = WearAppCatalog.apps(FakeCapabilities(), offersDebugTools = true).map { it.id }

        assertFalse(releaseIds.contains(WearAppId.TICKET_COMPOSER))
        assertTrue(debugIds.contains(WearAppId.TICKET_COMPOSER))
        assertFalse(
            WearAppCatalog.apps(FakeCapabilities(offersVoiceRecording = false), offersDebugTools = true)
                .map { it.id }
                .contains(WearAppId.TICKET_COMPOSER)
        )
        assertFalse(
            WearAppCatalog.apps(FakeCapabilities(offersContentTransfer = false), offersDebugTools = true)
                .map { it.id }
                .contains(WearAppId.TICKET_COMPOSER)
        )
    }

    @Test
    fun `an unavailable record is absent from the rendered list`() {
        val records = listOf(
            WearApp(WearAppId.CALCULATOR, labelRes = 1),
            WearApp(WearAppId.GAME, labelRes = 2, isAvailable = false)
        )

        val visible = records.filter { it.isAvailable }

        assertEquals(listOf(WearAppId.CALCULATOR), visible.map { it.id })
        assertFalse(visible.any { it.id == WearAppId.GAME })
    }
}
