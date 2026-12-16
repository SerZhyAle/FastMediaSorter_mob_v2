package com.sza.fastmediasorter.wear.domain.repository

/**
 * FMSAND-5669: one bounded barometer reading for the hiking complications, so a face slot never keeps a
 * sensor session running.
 */
interface WearPressureSampler {

    /** False on a watch without a barometer - the reading then says it is unavailable, never zero. */
    fun hasSensor(): Boolean

    /** One pressure in hectopascals, or null when the sensor is absent or stays silent. */
    suspend fun sampleHectopascals(): Float?
}
