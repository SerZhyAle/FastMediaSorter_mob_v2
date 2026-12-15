package com.sza.fastmediasorter.wear.domain.tourist

/**
 * FMSAND-5668: standalone tile preset options in Wear OS Settings.
 */
enum class WearTouristTilePreset {
    ALL_TILES,
    DAY_HIKE,
}

/**
 * FMSAND-5668: origin of the current Wear Tourist dashboard layout.
 */
enum class WearTouristTileSource {
    DEFAULT,
    WATCH_PRESET,
    PHONE_SYNC,
}

/**
 * FMSAND-5668: persisted Wear OS Tourist tile order, hidden set, origin, and update timestamp.
 */
data class WearTouristTileConfig(
    val orderedNames: List<String> = emptyList(),
    val hiddenNames: Set<String> = emptySet(),
    val source: WearTouristTileSource = WearTouristTileSource.DEFAULT,
    val activePreset: WearTouristTilePreset = WearTouristTilePreset.ALL_TILES,
    val updatedAtMillis: Long = 0L,
)

/**
 * FMSAND-5668: maps phone tile names onto watch [TouristMetricType] entries while preserving
 * watch-only metrics (`DECLINATION`), resolves standalone presets, and guarantees at least one
 * visible metric and valid hero focus.
 */
object WearTouristTileMapper {

    val DAY_HIKE_METRICS: List<TouristMetricType> = listOf(
        TouristMetricType.COMPASS,
        TouristMetricType.ALTITUDE,
        TouristMetricType.COORDINATES,
        TouristMetricType.TRIP_DISTANCE,
        TouristMetricType.ELEVATION_GAIN_LOSS,
        TouristMetricType.SUN_TIME,
        TouristMetricType.SPEED,
    )

    val WATCH_ONLY_METRICS: Set<TouristMetricType> = setOf(TouristMetricType.DECLINATION)

    private val phoneOnlyTileNames: Set<String> = setOf(
        "WEATHER",
        "DEW_POINT",
        "GYROSCOPE",
        "STOPWATCH",
        "COUNTER",
    )

    private val byName: Map<String, TouristMetricType> =
        TouristMetricType.entries.associateBy { it.name }

    /**
     * Maps a phone `TouristTileType.name` onto the corresponding watch [TouristMetricType], or
     * returns null for phone-only tiles and unrecognized names.
     */
    fun mapPhoneTileName(phoneName: String): TouristMetricType? = when (phoneName) {
        in phoneOnlyTileNames -> null
        "WAYPOINTS" -> TouristMetricType.WAYPOINT
        "WATCH_HEART_RATE" -> TouristMetricType.HEART_RATE
        "WATCH_BODY_TEMPERATURE" -> TouristMetricType.BODY_TEMPERATURE
        else -> byName[phoneName]
    }

    /**
     * Projects a phone layout snapshot onto the watch metric vocabulary, preserving watch-only
     * metrics ([TouristMetricType.DECLINATION]) in their relative position and always visible.
     */
    fun fromPhonePayload(
        phoneOrderedNames: List<String>,
        phoneHiddenNames: Set<String>,
        updatedAtMillis: Long,
    ): WearTouristTileConfig {
        val mappedOrdered = ArrayList<TouristMetricType>(TouristMetricType.entries.size)
        val seen = HashSet<TouristMetricType>(TouristMetricType.entries.size)
        for (phoneName in phoneOrderedNames) {
            val metric = mapPhoneTileName(phoneName)
            if (metric != null && seen.add(metric)) {
                mappedOrdered.add(metric)
            }
        }
        for (metric in TouristMetricType.entries) {
            if (metric !in WATCH_ONLY_METRICS && seen.add(metric)) {
                mappedOrdered.add(metric)
            }
        }
        insertWatchOnlyMetrics(mappedOrdered)

        val hidden = phoneHiddenNames
            .mapNotNull(::mapPhoneTileName)
            .filter { it !in WATCH_ONLY_METRICS }
            .map { it.name }
            .toSet()

        val visibleWithoutWatchOnly = mappedOrdered.filter { it.name !in hidden && it !in WATCH_ONLY_METRICS }
        val activePreset = if (visibleWithoutWatchOnly == DAY_HIKE_METRICS) {
            WearTouristTilePreset.DAY_HIKE
        } else {
            WearTouristTilePreset.ALL_TILES
        }

        return WearTouristTileConfig(
            orderedNames = mappedOrdered.map { it.name },
            hiddenNames = hidden,
            source = WearTouristTileSource.PHONE_SYNC,
            activePreset = activePreset,
            updatedAtMillis = updatedAtMillis,
        )
    }

    /** Builds a local watch layout for a standalone [preset]. */
    fun fromWatchPreset(
        preset: WearTouristTilePreset,
        nowMillis: Long,
    ): WearTouristTileConfig = when (preset) {
        WearTouristTilePreset.ALL_TILES -> WearTouristTileConfig(
            orderedNames = emptyList(),
            hiddenNames = emptySet(),
            source = WearTouristTileSource.WATCH_PRESET,
            activePreset = WearTouristTilePreset.ALL_TILES,
            updatedAtMillis = nowMillis,
        )
        WearTouristTilePreset.DAY_HIKE -> {
            val dayHikeSet = DAY_HIKE_METRICS.toSet()
            val ordered = (DAY_HIKE_METRICS + TouristMetricType.entries.filter { it !in dayHikeSet }).map { it.name }
            val hidden = TouristMetricType.entries.filter { it !in dayHikeSet }.map { it.name }.toSet()
            WearTouristTileConfig(
                orderedNames = ordered,
                hiddenNames = hidden,
                source = WearTouristTileSource.WATCH_PRESET,
                activePreset = WearTouristTilePreset.DAY_HIKE,
                updatedAtMillis = nowMillis,
            )
        }
    }

    /**
     * Returns visible offered watch metrics in customized order, appending any future metrics not
     * present in [config.orderedNames] at the end. Guarantees at least one visible metric when
     * [offered] is non-empty.
     */
    fun visibleOffered(
        config: WearTouristTileConfig,
        offered: List<TouristMetricType> = TouristMetricType.entries,
    ): List<TouristMetricType> {
        if (offered.isEmpty()) return emptyList()
        val offeredSet = offered.toSet()
        val seen = HashSet<TouristMetricType>(offered.size)
        val ordered = ArrayList<TouristMetricType>(offered.size)

        for (name in config.orderedNames) {
            val metric = byName[name]
            if (metric != null && metric in offeredSet && seen.add(metric)) {
                ordered.add(metric)
            }
        }
        for (metric in offered) {
            if (seen.add(metric)) {
                ordered.add(metric)
            }
        }
        val visible = ordered.filter { it.name !in config.hiddenNames }
        return visible.ifEmpty { listOf(ordered.first()) }
    }

    /** Returns [selected] if offered and visible, otherwise the first visible offered metric. */
    fun effectiveFocus(
        selected: TouristMetricType,
        config: WearTouristTileConfig,
        offered: List<TouristMetricType> = TouristMetricType.entries,
    ): TouristMetricType {
        val visible = visibleOffered(config, offered)
        return if (selected in visible) {
            selected
        } else {
            visible.firstOrNull() ?: TouristMetricType.SPEED
        }
    }

    private fun insertWatchOnlyMetrics(ordered: MutableList<TouristMetricType>) {
        val courseIndex = ordered.indexOf(TouristMetricType.COURSE)
        val targetIndex = if (courseIndex >= 0) {
            courseIndex + 1
        } else {
            TouristMetricType.entries.indexOf(TouristMetricType.DECLINATION).coerceAtMost(ordered.size)
        }
        if (TouristMetricType.DECLINATION !in ordered) {
            ordered.add(targetIndex, TouristMetricType.DECLINATION)
        }
    }
}
