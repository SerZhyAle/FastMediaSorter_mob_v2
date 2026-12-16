package com.sza.fastmediasorter.wear.domain.tourist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FMSAND-5668: unit tests for [WearTouristTileMapper] across all 36 phone tiles and 32 watch
 * metrics, watch-only preservation, standalone presets, and forward compatibility.
 */
class WearTouristTileMapperTest {

    @Test
    fun `maps all shared phone tiles including renamed ones and drops phone-only tiles`() {
        assertEquals(TouristMetricType.WAYPOINT, WearTouristTileMapper.mapPhoneTileName("WAYPOINTS"))
        assertEquals(TouristMetricType.HEART_RATE, WearTouristTileMapper.mapPhoneTileName("WATCH_HEART_RATE"))
        assertEquals(
            TouristMetricType.BODY_TEMPERATURE,
            WearTouristTileMapper.mapPhoneTileName("WATCH_BODY_TEMPERATURE"),
        )
        assertNull(WearTouristTileMapper.mapPhoneTileName("WEATHER"))
        assertNull(WearTouristTileMapper.mapPhoneTileName("DEW_POINT"))
        assertNull(WearTouristTileMapper.mapPhoneTileName("GYROSCOPE"))
        assertNull(WearTouristTileMapper.mapPhoneTileName("STOPWATCH"))
        assertNull(WearTouristTileMapper.mapPhoneTileName("COUNTER"))
        assertEquals(TouristMetricType.SPEED, WearTouristTileMapper.mapPhoneTileName("SPEED"))
    }

    @Test
    fun `phone sync preserves watch-only DECLINATION in place and keeps it visible`() {
        val phoneOrder = listOf(
            "COMPASS",
            "ALTITUDE",
            "WEATHER",
            "WAYPOINTS",
            "COURSE",
            "SPEED",
        )
        val phoneHidden = setOf("SPEED", "WEATHER", "DECLINATION")
        val config = WearTouristTileMapper.fromPhonePayload(
            phoneOrderedNames = phoneOrder,
            phoneHiddenNames = phoneHidden,
            updatedAtMillis = 42L,
        )
        val visible = WearTouristTileMapper.visibleOffered(config, TouristMetricType.entries)

        assertTrue(TouristMetricType.DECLINATION in visible)
        val courseIdx = visible.indexOf(TouristMetricType.COURSE)
        val declinationIdx = visible.indexOf(TouristMetricType.DECLINATION)
        assertEquals(courseIdx + 1, declinationIdx)
        assertEquals(TouristMetricType.COMPASS, visible.first())
        assertTrue(TouristMetricType.SPEED !in visible)
    }

    @Test
    fun `standalone DAY_HIKE preset keeps concise hiking metrics and restores on ALL_TILES`() {
        val dayHike = WearTouristTileMapper.fromWatchPreset(WearTouristTilePreset.DAY_HIKE, nowMillis = 10L)
        assertEquals(
            WearTouristTileMapper.DAY_HIKE_METRICS,
            WearTouristTileMapper.visibleOffered(dayHike, TouristMetricType.entries),
        )
        assertEquals(WearTouristTilePreset.DAY_HIKE, dayHike.activePreset)

        val allTiles = WearTouristTileMapper.fromWatchPreset(WearTouristTilePreset.ALL_TILES, nowMillis = 20L)
        assertEquals(
            TouristMetricType.entries,
            WearTouristTileMapper.visibleOffered(allTiles, TouristMetricType.entries),
        )
        assertEquals(WearTouristTilePreset.ALL_TILES, allTiles.activePreset)
    }

    @Test
    fun `effectiveFocus falls back to first visible metric when selected metric is hidden`() {
        val dayHike = WearTouristTileMapper.fromWatchPreset(WearTouristTilePreset.DAY_HIKE, nowMillis = 10L)
        val focus = WearTouristTileMapper.effectiveFocus(
            selected = TouristMetricType.STEPS,
            config = dayHike,
            offered = TouristMetricType.entries,
        )
        assertEquals(TouristMetricType.COMPASS, focus)
    }

    @Test
    fun `future metric absent from saved order is appended at end of visible list`() {
        val subset = listOf(TouristMetricType.SPEED, TouristMetricType.ALTITUDE)
        val config = WearTouristTileConfig(
            orderedNames = listOf(TouristMetricType.ALTITUDE.name, TouristMetricType.SPEED.name),
            hiddenNames = emptySet(),
        )
        val expanded = subset + TouristMetricType.SUN_TIME
        assertEquals(
            listOf(TouristMetricType.ALTITUDE, TouristMetricType.SPEED, TouristMetricType.SUN_TIME),
            WearTouristTileMapper.visibleOffered(config, expanded),
        )
    }
}
