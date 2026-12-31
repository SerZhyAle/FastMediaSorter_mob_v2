package com.sza.fastmediasorter.ui.xr.helpers

import android.content.Context
import com.sza.fastmediasorter.R

/**
 * S1271 (Q4): the five values of the immersive settings panel and the texts that show them. They live
 * as long as the immersive screen and are never stored. A null override keeps the per-file detection.
 */
internal class VrPanelSettingsModel(
    private val context: Context,
    private val renderer: HudSettingsRenderer,
) {
    private var layoutOverride: StereoLayout? = null
    private var projectionOverride: ProjectionType? = null

    var scale = 1.0f
        private set
    var distanceM = DEFAULT_DISTANCE_M
        private set

    /** False makes the entered film start from its beginning instead of the position it was left at. */
    var resumesPosition = true
        private set

    init {
        renderer.title = context.getString(R.string.vr_settings_title)
        renderer.footer = context.getString(R.string.vr_settings_footer)
        renderer.layoutCaption = context.getString(R.string.vr_settings_layout)
        renderer.projectionCaption = context.getString(R.string.vr_settings_projection)
        renderer.distanceCaption = context.getString(R.string.vr_settings_distance)
        renderer.sizeCaption = context.getString(R.string.vr_settings_size)
        renderer.subtitlesCaption = context.getString(R.string.vr_settings_subtitles)
        renderer.resumeCaption = context.getString(R.string.vr_settings_resume)
    }

    /** The override shadows the detection for the session and never replaces it. */
    fun effective(detected: RenderConfig): RenderConfig = RenderConfig(
        projection = projectionOverride ?: detected.projection,
        layout = layoutOverride ?: detected.layout,
    )

    fun cycleLayout(step: Int) {
        layoutOverride = cycleRing(LAYOUT_RING, layoutOverride, step)
    }

    fun cycleProjection(step: Int) {
        projectionOverride = cycleRing(PROJECTION_RING, projectionOverride, step)
    }

    fun setDistance(fraction: Float) {
        distanceM = MIN_DISTANCE_M + fraction * (MAX_DISTANCE_M - MIN_DISTANCE_M)
    }

    fun setScale(fraction: Float) {
        scale = MIN_SCALE + fraction * (MAX_SCALE - MIN_SCALE)
    }

    fun toggleResume() {
        resumesPosition = !resumesPosition
    }

    /** Pulls the current values into the renderer before it paints. */
    fun fill(subtitlesLabel: String) {
        val autoLabel = context.getString(R.string.vr_settings_value_auto)
        renderer.layoutValue = layoutOverride?.let(::layoutLabel) ?: autoLabel
        renderer.projectionValue = projectionOverride?.let(::projectionLabel) ?: autoLabel
        renderer.subtitlesValue = subtitlesLabel
        renderer.resumeValue = context.getString(
            if (resumesPosition) R.string.vr_settings_value_on else R.string.vr_settings_value_off,
        )
        renderer.distanceValue = (distanceM - MIN_DISTANCE_M) / (MAX_DISTANCE_M - MIN_DISTANCE_M)
        renderer.sizeValue = (scale - MIN_SCALE) / (MAX_SCALE - MIN_SCALE)
    }

    private fun layoutLabel(layout: StereoLayout): String = when (layout) {
        StereoLayout.MONO -> context.getString(R.string.vr_settings_value_mono)
        StereoLayout.SIDE_BY_SIDE -> context.getString(R.string.vr_settings_value_sbs)
        StereoLayout.TOP_BOTTOM -> context.getString(R.string.vr_settings_value_over_under)
    }

    private fun projectionLabel(projection: ProjectionType): String = when (projection) {
        ProjectionType.FLAT -> context.getString(R.string.vr_settings_value_flat)
        // Degree values are locale-neutral numerals, deliberately not string resources.
        ProjectionType.HEMISPHERE_180 -> "180°"
        ProjectionType.SPHERE_360 -> "360°"
    }

    private fun <T> cycleRing(ring: List<T?>, current: T?, step: Int): T? =
        ring[(ring.indexOf(current) + step).mod(ring.size)]

    companion object {
        const val DEFAULT_DISTANCE_M = 1.5f

        // Mirrors the native clamp in xr_hud_set_quad_distance.
        private const val MIN_DISTANCE_M = 0.8f
        private const val MAX_DISTANCE_M = 3.0f

        // The strip stays readable at either end.
        private const val MIN_SCALE = 0.6f
        private const val MAX_SCALE = 1.6f

        // A null entry is Auto - the per-file detection.
        private val LAYOUT_RING = listOf(
            null,
            StereoLayout.MONO,
            StereoLayout.SIDE_BY_SIDE,
            StereoLayout.TOP_BOTTOM,
        )
        private val PROJECTION_RING = listOf(
            null,
            ProjectionType.FLAT,
            ProjectionType.HEMISPHERE_180,
            ProjectionType.SPHERE_360,
        )
    }
}
