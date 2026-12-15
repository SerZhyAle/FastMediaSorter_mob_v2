package com.sza.fastmediasorter.domain.tourist

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * FMSAND-5665: low-pass filter for a compass heading.
 *
 * Smooths the unit vector rather than the angle, so a heading crossing north (359 to 1) settles near 0
 * instead of swinging through 180 as a plain average of the two numbers would.
 */
class CircularHeadingFilter(private val alpha: Float = 0.25f) {

    private var sinAvg = 0.0
    private var cosAvg = 0.0
    private var primed = false

    fun update(degrees: Float): Float {
        val radians = Math.toRadians(degrees.toDouble())
        if (primed) {
            sinAvg += alpha * (sin(radians) - sinAvg)
            cosAvg += alpha * (cos(radians) - cosAvg)
        } else {
            sinAvg = sin(radians)
            cosAvg = cos(radians)
            primed = true
        }
        val result = Math.toDegrees(atan2(sinAvg, cosAvg)).toFloat()
        return (result + FULL_CIRCLE) % FULL_CIRCLE
    }

    fun reset() {
        primed = false
        sinAvg = 0.0
        cosAvg = 0.0
    }

    private companion object {
        const val FULL_CIRCLE = 360f
    }
}
