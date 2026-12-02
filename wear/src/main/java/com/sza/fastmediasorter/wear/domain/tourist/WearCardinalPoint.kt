package com.sza.fastmediasorter.wear.domain.tourist

private const val FULL_TURN_DEGREES = 360f
private const val SECTOR_WIDTH_DEGREES = 45f
private const val SECTOR_HALF_WIDTH_DEGREES = 22.5f

/**
 * The eight compass points a heading is named by.
 *
 * The domain hands the UI a point, not a finished word: the abbreviation is spelt per language, so the
 * English "NW" must not be built before the screen knows the interface locale (S5035).
 */
enum class WearCardinalPoint {
    N, NE, E, SE, S, SW, W, NW;

    companion object {
        /**
         * North owns the sector centred on 0 degrees, so each point spans 22.5 degrees either side of
         * its bearing. A heading outside 0 until 360 is wrapped first, because the sector index would
         * otherwise run off the end of [entries] or round a small negative angle towards north.
         */
        fun fromDegrees(degrees: Float): WearCardinalPoint {
            val turn = ((degrees % FULL_TURN_DEGREES) + FULL_TURN_DEGREES) % FULL_TURN_DEGREES
            val sector = ((turn + SECTOR_HALF_WIDTH_DEGREES) / SECTOR_WIDTH_DEGREES).toInt() % entries.size
            return entries[sector]
        }
    }
}
