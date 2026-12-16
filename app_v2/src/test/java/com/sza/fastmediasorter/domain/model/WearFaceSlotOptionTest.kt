package com.sza.fastmediasorter.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WearFaceSlotOptionTest {

    @Test
    fun `every hiking wire id reads back as its option`() {
        assertEquals(WearFaceSlotOption.HIKE_SUN, WearFaceSlotOption.fromWireIdOrNull("hike:SUN"))
        assertEquals(WearFaceSlotOption.HIKE_PRESSURE, WearFaceSlotOption.fromWireIdOrNull("hike:PRESSURE"))
        assertEquals(WearFaceSlotOption.HIKE_ALTITUDE, WearFaceSlotOption.fromWireIdOrNull("hike:ALTITUDE"))
        assertEquals(
            WearFaceSlotOption.HIKE_TRIP_DISTANCE,
            WearFaceSlotOption.fromWireIdOrNull("hike:TRIP_DISTANCE"),
        )
    }

    // The suffixes are the watch's WearHikingReading names; one the watch does not know reads as the default.
    @Test
    fun `every hiking reading option names a watch reading`() {
        val suffixes = hikingOptions().map { it.wireId.removePrefix(HIKING_PREFIX) }

        assertTrue(hikingOptions().all { it.wireId.startsWith(HIKING_PREFIX) })
        assertEquals(WATCH_READING_NAMES, suffixes.toSet())
        assertEquals(WATCH_READING_NAMES.size, suffixes.size)
    }

    @Test
    fun `hiking readings sit between app data and system values`() {
        val groups = WearFaceSlotOptionGroup.entries

        assertEquals(groups.indexOf(WearFaceSlotOptionGroup.APP_DATA) + 1, groups.indexOf(HIKING))
        assertEquals(groups.indexOf(HIKING) + 1, groups.indexOf(WearFaceSlotOptionGroup.SYSTEM))
        val listed = WearFaceSlotOption.entries.map { it.group }
        assertTrue(listed.lastIndexOf(WearFaceSlotOptionGroup.APP_DATA) < listed.indexOf(HIKING))
        assertTrue(listed.lastIndexOf(HIKING) < listed.indexOf(WearFaceSlotOptionGroup.SYSTEM))
    }

    @Test
    fun `no button defaults to a hiking reading`() {
        assertTrue(WearFaceSlot.entries.none { it.defaultOption.group == HIKING })
    }

    private fun hikingOptions() = WearFaceSlotOption.entries.filter { it.group == HIKING }

    private companion object {
        const val HIKING_PREFIX = "hike:"
        val HIKING = WearFaceSlotOptionGroup.HIKING_READINGS
        val WATCH_READING_NAMES = setOf("SUN", "PRESSURE", "ALTITUDE", "TRIP_DISTANCE")
    }
}
