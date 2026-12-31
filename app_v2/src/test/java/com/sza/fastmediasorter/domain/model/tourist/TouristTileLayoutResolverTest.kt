package com.sza.fastmediasorter.domain.model.tourist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * FMSAND-5668: unit tests for [TouristTileLayoutResolver] ordering, presets, fallbacks, and
 * forward compatibility.
 */
class TouristTileLayoutResolverTest {

    @Test
    fun `default config returns all offered tiles in declaration order`() {
        val offered = listOf(TouristTileType.SPEED, TouristTileType.ALTITUDE, TouristTileType.COMPASS)
        val result = TouristTileLayoutResolver.visibleOffered(TouristTileConfig(), offered)
        assertEquals(offered, result)
        assertEquals(0, TouristTileLayoutResolver.hiddenOfferedCount(TouristTileConfig(), offered))
        assertEquals(
            TouristTilePreset.ALL_SENSORS,
            TouristTileLayoutResolver.activePresetOrNull(TouristTileConfig(), offered)
        )
    }

    @Test
    fun `day hike preset keeps exact 9 core tiles including the saved place`() {
        val config = TouristTileLayoutResolver.applyPreset(
            TouristTilePreset.DAY_HIKE,
            syncToWatch = true,
            nowMillis = 100L
        )
        val result = TouristTileLayoutResolver.visibleOffered(config, TouristTileType.entries)
        assertEquals(TouristTileLayoutResolver.DAY_HIKE_TILES, result)
        assertEquals(DAY_HIKE_TILE_COUNT, result.size)
        assertEquals(TouristTileType.WAYPOINTS, result[1])
        assertEquals(
            TouristTileType.entries.size - DAY_HIKE_TILE_COUNT,
            TouristTileLayoutResolver.hiddenOfferedCount(config, TouristTileType.entries)
        )
        assertEquals(
            TouristTilePreset.DAY_HIKE,
            TouristTileLayoutResolver.activePresetOrNull(config, TouristTileType.entries)
        )
    }

    @Test
    fun `navigation sensors preset omits absent hardware tiles`() {
        val config = TouristTileLayoutResolver.applyPreset(
            TouristTilePreset.NAVIGATION_SENSORS,
            syncToWatch = false,
            nowMillis = 200L,
        )
        val offeredWithoutBarometerOrGyro = listOf(
            TouristTileType.SPEED,
            TouristTileType.COMPASS,
            TouristTileType.SATELLITES,
            TouristTileType.GPS_ACCURACY,
            TouristTileType.LEVEL,
            TouristTileType.MAGNETIC_FIELD,
        )
        val result = TouristTileLayoutResolver.visibleOffered(config, offeredWithoutBarometerOrGyro)
        assertEquals(
            listOf(
                TouristTileType.COMPASS,
                TouristTileType.SATELLITES,
                TouristTileType.GPS_ACCURACY,
                TouristTileType.LEVEL,
                TouristTileType.MAGNETIC_FIELD,
            ),
            result,
        )
        assertEquals(
            TouristTilePreset.NAVIGATION_SENSORS,
            TouristTileLayoutResolver.activePresetOrNull(config, offeredWithoutBarometerOrGyro)
        )
    }

    @Test
    fun `hiding every tile still leaves one offered tile visible`() {
        val offered = listOf(TouristTileType.ALTITUDE, TouristTileType.COMPASS)
        val config = TouristTileConfig(
            orderedNames = listOf(TouristTileType.COMPASS.name, TouristTileType.ALTITUDE.name),
            hiddenNames = setOf(TouristTileType.ALTITUDE.name, TouristTileType.COMPASS.name),
        )
        assertEquals(listOf(TouristTileType.COMPASS), TouristTileLayoutResolver.visibleOffered(config, offered))
    }

    @Test
    fun `effectiveFocus switches to first visible tile when focused tile is hidden`() {
        val config = TouristTileLayoutResolver.applyPreset(
            TouristTilePreset.DAY_HIKE,
            syncToWatch = true,
            nowMillis = 100L
        )
        val focusWhenStepsHidden = TouristTileLayoutResolver.effectiveFocus(
            focused = TouristTileType.STEPS,
            config = config,
            offered = TouristTileType.entries,
        )
        assertEquals(TouristTileType.COMPASS, focusWhenStepsHidden)
    }

    @Test
    fun `unknown future tile not in saved order is appended at end of visible list`() {
        val olderSubset = listOf(TouristTileType.SPEED, TouristTileType.ALTITUDE)
        val config = TouristTileConfig(
            orderedNames = listOf(TouristTileType.ALTITUDE.name, TouristTileType.SPEED.name),
            hiddenNames = emptySet(),
        )
        val expandedOffered = olderSubset + TouristTileType.SUN_TIME
        assertEquals(
            listOf(TouristTileType.ALTITUDE, TouristTileType.SPEED, TouristTileType.SUN_TIME),
            TouristTileLayoutResolver.visibleOffered(config, expandedOffered),
        )
        assertNull(TouristTileLayoutResolver.activePresetOrNull(config, expandedOffered))
    }

    @Test
    fun `all weather tiles are grouped contiguously right after sun time`() {
        val weatherGroup = listOf(
            TouristTileType.WEATHER,
            TouristTileType.FEELS_LIKE,
            TouristTileType.DEW_POINT,
            TouristTileType.HUMIDITY,
            TouristTileType.WIND,
            TouristTileType.PRECIPITATION_PROBABILITY,
            TouristTileType.UV_INDEX,
            TouristTileType.CLOUD_COVER,
            TouristTileType.VISIBILITY,
        )
        val entries = TouristTileType.entries
        val startIndex = entries.indexOf(TouristTileType.SUN_TIME) + 1
        assertEquals(weatherGroup, entries.subList(startIndex, startIndex + weatherGroup.size))
    }

    private companion object {
        const val DAY_HIKE_TILE_COUNT = 9
    }
}
