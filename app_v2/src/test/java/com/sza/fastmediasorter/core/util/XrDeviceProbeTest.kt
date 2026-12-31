package com.sza.fastmediasorter.core.util

import android.content.Context
import android.content.pm.PackageManager
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies [XrDeviceProbe] classifies standalone XR/VR headsets without flagging
 * Daydream-ready phones that only expose [PackageManager.FEATURE_VR_MODE_HIGH_PERFORMANCE].
 */
class XrDeviceProbeTest {

    private fun contextWithFeatures(vararg features: String): Context {
        val featureSet = features.toSet()
        val pm = mockk<PackageManager>()
        every { pm.hasSystemFeature(any()) } answers { firstArg<String>() in featureSet }
        val context = mockk<Context>()
        every { context.packageManager } returns pm
        return context
    }

    @Test
    fun `isXrDevice returns false when only FEATURE_VR_MODE_HIGH_PERFORMANCE is present`() {
        val context = contextWithFeatures(PackageManager.FEATURE_VR_MODE_HIGH_PERFORMANCE)

        assertFalse(XrDeviceProbe.isXrDevice(context))
    }

    @Test
    fun `isXrDevice returns false when no XR features are present`() {
        val context = contextWithFeatures()

        assertFalse(XrDeviceProbe.isXrDevice(context))
    }

    @Test
    fun `isXrDevice returns true for standalone XR and VR headset features`() {
        val headsetFeatures = listOf(
            "android.software.xr.api.openxr",
            "android.software.xr.api.spatial",
            "android.hardware.vr.headtracking",
            "oculus.hardware.standalone_vr",
            "oculus.software.spatial",
            "oculus.software.xrsp",
        )

        headsetFeatures.forEach { feature ->
            assertTrue("Expected true for $feature", XrDeviceProbe.isXrDevice(contextWithFeatures(feature)))
        }
    }
}
