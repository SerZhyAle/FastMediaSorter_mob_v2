package com.sza.fastmediasorter.domain.model.tourist

import com.sza.fastmediasorter.domain.model.sensors.SensorCapability

/**
 * FMSAND-5668: built-in presets for the phone Tourist dashboard tile layout.
 */
enum class TouristTilePreset {
    DAY_HIKE,
    NAVIGATION_SENSORS,
    ALL_SENSORS,
}

/**
 * FMSAND-5668: user-configured order, hidden set, and watch-sync preference for Tourist tiles.
 *
 * Tile names ([TouristTileType.name]) are stored instead of ordinals so upgrades never break saved
 * layouts and newly added tiles appear automatically at the end of the visible list.
 */
data class TouristTileConfig(
    val orderedNames: List<String> = emptyList(),
    val hiddenNames: Set<String> = emptySet(),
    val syncToWatch: Boolean = true,
    val updatedAtMillis: Long = 0L,
)

/**
 * FMSAND-5668: whether [this] tile is offered on hardware carrying [availableCapabilities] and
 * [watchOffered] capability, independent of live sensor state.
 */
fun TouristTileType.isOfferedFor(
    availableCapabilities: Set<SensorCapability>,
    watchOffered: Boolean,
): Boolean = when {
    fromWatch -> watchOffered
    requiredCapability == null -> true
    else -> requiredCapability in availableCapabilities
}

/**
 * FMSAND-5668: pure domain rules resolving Tourist tile ordering, presets, visibility, and hero
 * focus fallback without UI or persistence dependencies.
 */
object TouristTileLayoutResolver {

    val DAY_HIKE_TILES: List<TouristTileType> = listOf(
        TouristTileType.COMPASS,
        TouristTileType.WAYPOINTS,
        TouristTileType.ALTITUDE,
        TouristTileType.COORDINATES,
        TouristTileType.TRIP_DISTANCE,
        TouristTileType.ELEVATION_GAIN_LOSS,
        TouristTileType.SUN_TIME,
        TouristTileType.WEATHER,
        TouristTileType.SPEED,
    )

    val NAVIGATION_SENSORS_TILES: List<TouristTileType> = listOf(
        TouristTileType.COMPASS,
        TouristTileType.SATELLITES,
        TouristTileType.GPS_ACCURACY,
        TouristTileType.PRESSURE,
        TouristTileType.LEVEL,
        TouristTileType.GYROSCOPE,
        TouristTileType.MAGNETIC_FIELD,
    )

    private val byName: Map<String, TouristTileType> = TouristTileType.entries.associateBy { it.name }

    /**
     * Returns every tile in [offered] ordered by [config.orderedNames] first, then any offered
     * tiles missing from [config.orderedNames] (such as newly added tiles) in declaration order.
     */
    fun orderedAllOffered(
        config: TouristTileConfig,
        offered: List<TouristTileType> = TouristTileType.entries,
    ): List<TouristTileType> {
        if (offered.isEmpty()) return emptyList()
        val offeredSet = offered.toSet()
        val seen = HashSet<TouristTileType>(offered.size)
        val result = ArrayList<TouristTileType>(offered.size)

        for (name in config.orderedNames) {
            val tile = byName[name]
            if (tile != null && tile in offeredSet && seen.add(tile)) {
                result.add(tile)
            }
        }
        for (tile in offered) {
            if (seen.add(tile)) {
                result.add(tile)
            }
        }
        return result
    }

    /**
     * Returns visible offered tiles in customized order. Guarantees at least one visible tile
     * whenever [offered] is non-empty so the dashboard can never become blank.
     */
    fun visibleOffered(
        config: TouristTileConfig,
        offered: List<TouristTileType> = TouristTileType.entries,
    ): List<TouristTileType> {
        val ordered = orderedAllOffered(config, offered)
        if (ordered.isEmpty()) return emptyList()
        val visible = ordered.filter { it.name !in config.hiddenNames }
        return visible.ifEmpty { listOf(ordered.first()) }
    }

    /** Count of offered tiles currently hidden by [config]. */
    fun hiddenOfferedCount(
        config: TouristTileConfig,
        offered: List<TouristTileType> = TouristTileType.entries,
    ): Int = (offered.size - visibleOffered(config, offered).size).coerceAtLeast(0)

    /**
     * Returns [focused] if it is offered and visible, otherwise falls back to the first visible
     * offered tile (or [TouristTileType.SPEED] if [offered] is empty).
     */
    fun effectiveFocus(
        focused: TouristTileType,
        config: TouristTileConfig,
        offered: List<TouristTileType> = TouristTileType.entries,
    ): TouristTileType {
        val visible = visibleOffered(config, offered)
        return if (focused in visible) {
            focused
        } else {
            visible.firstOrNull() ?: TouristTileType.SPEED
        }
    }

    /** Builds a [TouristTileConfig] for [preset], preserving [syncToWatch]. */
    fun applyPreset(
        preset: TouristTilePreset,
        syncToWatch: Boolean,
        nowMillis: Long,
    ): TouristTileConfig = when (preset) {
        TouristTilePreset.ALL_SENSORS -> TouristTileConfig(
            orderedNames = emptyList(),
            hiddenNames = emptySet(),
            syncToWatch = syncToWatch,
            updatedAtMillis = nowMillis,
        )
        TouristTilePreset.DAY_HIKE -> presetConfig(DAY_HIKE_TILES, syncToWatch, nowMillis)
        TouristTilePreset.NAVIGATION_SENSORS -> presetConfig(NAVIGATION_SENSORS_TILES, syncToWatch, nowMillis)
    }

    /** Returns the matching built-in preset for [config] under [offered], or null if customized. */
    fun activePresetOrNull(
        config: TouristTileConfig,
        offered: List<TouristTileType> = TouristTileType.entries,
    ): TouristTilePreset? {
        val visible = visibleOffered(config, offered)
        val offeredSet = offered.toSet()
        val dayHikeExpected = DAY_HIKE_TILES.filter { it in offeredSet }
        val navExpected = NAVIGATION_SENSORS_TILES.filter { it in offeredSet }
        return when {
            visible == offered && hiddenOfferedCount(config, offered) == 0 -> TouristTilePreset.ALL_SENSORS
            visible == dayHikeExpected -> TouristTilePreset.DAY_HIKE
            visible == navExpected -> TouristTilePreset.NAVIGATION_SENSORS
            else -> null
        }
    }

    private fun presetConfig(
        presetTiles: List<TouristTileType>,
        syncToWatch: Boolean,
        nowMillis: Long,
    ): TouristTileConfig {
        val presetSet = presetTiles.toSet()
        val ordered = (presetTiles + TouristTileType.entries.filter { it !in presetSet }).map { it.name }
        val hidden = TouristTileType.entries.filter { it !in presetSet }.map { it.name }.toSet()
        return TouristTileConfig(
            orderedNames = ordered,
            hiddenNames = hidden,
            syncToWatch = syncToWatch,
            updatedAtMillis = nowMillis,
        )
    }
}
