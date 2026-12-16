package com.sza.fastmediasorter.core.util

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GmsAvailabilityCheckerRecheckTest {

    private val context: Context = mockk(relaxed = true)

    @Before
    fun setUp() {
        mockkObject(GmsAvailabilityProbe)
        mockkObject(XrDeviceProbe)
        GmsAvailabilityChecker.resetStatusForTest()
    }

    @After
    fun tearDown() {
        unmockkObject(XrDeviceProbe)
        unmockkObject(GmsAvailabilityProbe)
        GmsAvailabilityChecker.resetStatusForTest()
    }

    @Test
    fun `recheckFor on XR device returns UNAVAILABLE without polluting cached status`() {
        every { XrDeviceProbe.isXrDevice(context) } returns true
        every {
            GmsAvailabilityProbe.evaluate(context, GmsAvailabilityChecker.MIN_GMS_VERSION_FOR_CREDENTIAL_MANAGER)
        } returns GmsAvailabilityChecker.Status.UNAVAILABLE

        val live = GmsAvailabilityChecker.recheckFor(
            context,
            GmsAvailabilityChecker.MIN_GMS_VERSION_FOR_CREDENTIAL_MANAGER
        )

        assertEquals(GmsAvailabilityChecker.Status.UNAVAILABLE, live)
        assertEquals(GmsAvailabilityChecker.Status.OK, GmsAvailabilityChecker.status)
        assertTrue(GmsAvailabilityChecker.isOk)
    }

    @Test
    fun `recheckFor on non-XR device updates cached status when Play Services is supported`() {
        every { XrDeviceProbe.isXrDevice(context) } returns false
        every {
            GmsAvailabilityProbe.evaluate(context, GmsAvailabilityChecker.MIN_GMS_VERSION_FOR_CREDENTIAL_MANAGER)
        } returns GmsAvailabilityChecker.Status.UPDATE_REQUIRED

        val live = GmsAvailabilityChecker.recheckFor(
            context,
            GmsAvailabilityChecker.MIN_GMS_VERSION_FOR_CREDENTIAL_MANAGER
        )

        assertEquals(GmsAvailabilityChecker.Status.UPDATE_REQUIRED, live)
        if (GmsAvailabilityProbe.IS_SUPPORTED) {
            assertEquals(GmsAvailabilityChecker.Status.UPDATE_REQUIRED, GmsAvailabilityChecker.status)
        } else {
            assertEquals(GmsAvailabilityChecker.Status.OK, GmsAvailabilityChecker.status)
        }
    }

    @Test
    fun `isPlayServicesPresent reflects live status without mutating cached status`() {
        every { GmsAvailabilityProbe.evaluate(context, 0) } returns GmsAvailabilityChecker.Status.UNAVAILABLE
        assertFalse(GmsAvailabilityChecker.isPlayServicesPresent(context))
        assertEquals(GmsAvailabilityChecker.Status.OK, GmsAvailabilityChecker.status)

        every { GmsAvailabilityProbe.evaluate(context, 0) } returns GmsAvailabilityChecker.Status.UPDATE_REQUIRED
        assertTrue(GmsAvailabilityChecker.isPlayServicesPresent(context))
        assertEquals(GmsAvailabilityChecker.Status.OK, GmsAvailabilityChecker.status)

        every { GmsAvailabilityProbe.evaluate(context, 0) } returns GmsAvailabilityChecker.Status.OK
        assertTrue(GmsAvailabilityChecker.isPlayServicesPresent(context))
    }
}
