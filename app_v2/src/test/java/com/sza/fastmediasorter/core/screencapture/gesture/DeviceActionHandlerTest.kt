package com.sza.fastmediasorter.core.screencapture.gesture

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeviceActionHandlerTest {

    private val characteristics = mockk<CameraCharacteristics> {
        every { get(CameraCharacteristics.FLASH_INFO_AVAILABLE) } returns true
    }
    private val cameraManager = mockk<CameraManager>(relaxed = true)
    private val context = mockk<Context> {
        every { getSystemService(Context.CAMERA_SERVICE) } returns cameraManager
    }
    private val handler = DeviceActionHandler()

    @Test
    fun `torch off goes to the unit torch on used even when the camera list is empty`() {
        every { cameraManager.cameraIdList } returns arrayOf("0")
        every { cameraManager.getCameraCharacteristics("0") } returns characteristics
        assertTrue(handler.setTorch(context, true))

        every { cameraManager.cameraIdList } returns emptyArray()

        assertTrue(handler.setTorch(context, false))
        verify { cameraManager.setTorchMode("0", false) }
        assertFalse(handler.isTorchOn)
    }
}
