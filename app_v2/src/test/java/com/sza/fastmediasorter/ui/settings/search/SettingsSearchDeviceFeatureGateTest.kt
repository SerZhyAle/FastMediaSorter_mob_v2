package com.sza.fastmediasorter.ui.settings.search

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exercises the pure key->signal decision of [SettingsSearchDeviceFeatureGate]. The device-fact
 * acquisition (Context/PackageManager/Build) is thin glue; the logic worth testing is which row is
 * gated by which device signal, and that unknown keys pass.
 */
class SettingsSearchDeviceFeatureGateTest {

    // S2787: both copies of the PiP toggle write the same flag and share one API floor, so a copy
    // left out of the decision table would survive in the index on a device that hides it.
    @Test
    fun `suppresses PiP row when picture-in-picture unsupported`() {
        assertFalse(decide("rowEnablePip", supportsPictureInPicture = false))
        assertFalse(decide("rowStreamsEnablePip", supportsPictureInPicture = false))
    }

    @Test
    fun `keeps PiP row when picture-in-picture supported`() {
        assertTrue(decide("rowEnablePip", supportsPictureInPicture = true))
        assertTrue(decide("rowStreamsEnablePip", supportsPictureInPicture = true))
    }

    @Test
    fun `suppresses rotation rows when accelerometer absent`() {
        assertFalse(decide("rowFollowSystemRotation", hasAccelerometer = false))
        assertFalse(decide("rowFollowSystemRotationPlayer", hasAccelerometer = false))
    }

    @Test
    fun `keeps rotation rows when accelerometer present`() {
        assertTrue(decide("rowFollowSystemRotation", hasAccelerometer = true))
        assertTrue(decide("rowFollowSystemRotationPlayer", hasAccelerometer = true))
    }

    @Test
    fun `suppresses camera-OCR rows when OCR unsupported on device`() {
        assertFalse(decide("rowCameraOcrTranslationEnabled", supportsOcr = false))
        assertFalse(decide("rowCameraOcrOnly", supportsOcr = false))
    }

    @Test
    fun `keeps camera-OCR rows when OCR supported on device`() {
        assertTrue(decide("rowCameraOcrTranslationEnabled", supportsOcr = true))
        assertTrue(decide("rowCameraOcrOnly", supportsOcr = true))
    }

    @Test
    fun `keeps font rows when OCR unsupported on device`() {
        assertTrue(decide("rowOcrFontSize", supportsOcr = false))
        assertTrue(decide("rowOcrFontFamily", supportsOcr = false))
    }

    @Test
    fun `suppresses Drive backup and restore rows when Play Services absent`() {
        assertFalse(decide("btnBackup", hasPlayServices = false))
        assertFalse(decide("btnRestore", hasPlayServices = false))
    }

    @Test
    fun `keeps Drive backup and restore rows when Play Services present`() {
        assertTrue(decide("btnBackup", hasPlayServices = true))
        assertTrue(decide("btnRestore", hasPlayServices = true))
    }

    @Test
    fun `keeps unknown keys regardless of device signals`() {
        assertTrue(
            decide(
                key = "rowSomethingUnrelated",
                supportsPictureInPicture = false,
                hasAccelerometer = false,
                supportsOcr = false,
                hasPlayServices = false
            )
        )
    }

    private fun decide(
        key: String,
        supportsPictureInPicture: Boolean = true,
        hasAccelerometer: Boolean = true,
        supportsOcr: Boolean = true,
        hasPlayServices: Boolean = true
    ): Boolean = SettingsSearchDeviceFeatureGate.decide(
        key = key,
        supportsPictureInPicture = supportsPictureInPicture,
        hasAccelerometer = hasAccelerometer,
        supportsOcr = supportsOcr,
        hasPlayServices = hasPlayServices
    )
}
