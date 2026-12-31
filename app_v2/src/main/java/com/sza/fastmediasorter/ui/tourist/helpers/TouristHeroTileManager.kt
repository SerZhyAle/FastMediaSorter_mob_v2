package com.sza.fastmediasorter.ui.tourist.helpers

import android.content.Context
import android.view.View
import android.view.ViewPropertyAnimator
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ActivityTouristInfoBinding
import com.sza.fastmediasorter.domain.model.sensors.AttitudeReading
import com.sza.fastmediasorter.domain.model.tourist.TouristDashboardState
import com.sza.fastmediasorter.domain.model.tourist.TouristTileType
import java.util.Locale

/**
 * S2922/S3000: binds the prominent Hero focus card on the Tourist dashboard.
 *
 * S4145: what a tile shows comes from [TouristTileContentManager], the same source the grid reads; this
 * class only decides which of the card's pictures - coordinates, compass rose, arrow, level or 3D box - is shown.
 * S4202: it also owns the STOPWATCH tile's controls row - visibility, the toggle's label and icon - while
 * the actions themselves stay callbacks, so no stopwatch logic lives in the activity.
 * S4560: the GYROSCOPE tile shows the turning 3D box through [bindAttitude].
 */
class TouristHeroTileManager(
    private val binding: ActivityTouristInfoBinding,
    private val contentManager: TouristTileContentManager,
    private val callbacks: Callbacks = Callbacks(),
) {

    data class Callbacks(
        val onStepsResetClicked: () -> Unit = {},
        val onStopwatchToggleClicked: () -> Unit = {},
        val onStopwatchResetClicked: () -> Unit = {},
        val onStopwatchOpenClicked: () -> Unit = {},
        val onWaypointListClicked: () -> Unit = {},
        val onSunLightsClicked: () -> Unit = {},
        val onCopyClicked: () -> Unit = {},
    )

    private var arrowAnimator: ViewPropertyAnimator? = null

    fun bind(state: TouristDashboardState, context: Context) {
        val tile = state.focusedTile
        val content = contentManager.content(tile, state)

        binding.cardHeroTile.setCardBackgroundColor(ContextCompat.getColor(context, content.backgroundRes))
        binding.cardHeroTile.contentDescription = content.spokenDescription
        // The trip has its own labelled button under the card; only the separate steps counter needs this one.
        binding.btnHeroReset.visibility = if (tile == TouristTileType.STEPS) View.VISIBLE else View.GONE
        binding.btnHeroReset.setOnClickListener { callbacks.onStepsResetClicked() }

        // FMSAND-5773: disable and dim the copy button while the focused tile has no reading yet.
        val canCopy = content.hasCopyableValue
        binding.btnHeroCopy.isEnabled = canCopy
        binding.btnHeroCopy.alpha = if (canCopy) ENABLED_ALPHA else DISABLED_ALPHA
        TooltipCompat.setTooltipText(binding.btnHeroCopy, context.getString(R.string.tourist_action_copy_value))
        binding.btnHeroCopy.setOnClickListener { callbacks.onCopyClicked() }

        binding.ivHeroIcon.setImageResource(content.iconRes)
        binding.tvHeroTitle.setText(content.labelRes)
        binding.tvHeroPrimaryValue.text = content.value
        binding.tvHeroPrimaryUnit.text = content.unit
        binding.tvHeroCompassHeading.text = content.value
        binding.tvHeroCompassCardinal.text = content.unit
        binding.tvHeroSecondaryDetail.text = content.detail.orEmpty()

        bindStopwatchControls(state, tile)
        bindWaypointControls(tile)
        bindSunControls(state, tile)

        val isCompass = tile == TouristTileType.COMPASS
        bindVisual(content.visual, isCompass, context, smoothArrow = tile == TouristTileType.WAYPOINTS)
    }

    /**
     * The toggle is one button that changes its label and icon with the running flag, because start and
     * stop are the same control on a primitive single-player stopwatch; the row stays hidden for every
     * other tile so their card height is unchanged.
     */
    private fun bindStopwatchControls(state: TouristDashboardState, tile: TouristTileType) {
        val isStopwatch = tile == TouristTileType.STOPWATCH
        binding.layoutHeroStopwatch.visibility = if (isStopwatch) View.VISIBLE else View.GONE
        if (!isStopwatch) return

        if (state.stopwatchRunning) {
            binding.btnStopwatchToggle.setText(R.string.tourist_stopwatch_action_stop)
            binding.btnStopwatchToggle.setIconResource(R.drawable.ic_stop)
        } else {
            binding.btnStopwatchToggle.setText(R.string.tourist_stopwatch_action_start)
            binding.btnStopwatchToggle.setIconResource(R.drawable.ic_play)
        }
        binding.btnStopwatchToggle.setOnClickListener { callbacks.onStopwatchToggleClicked() }
        binding.btnStopwatchReset.setOnClickListener { callbacks.onStopwatchResetClicked() }
        binding.btnStopwatchOpen.setOnClickListener { callbacks.onStopwatchOpenClicked() }
    }

    /** FMSAND-5665: the Saved spot tile's list button, hidden for every other tile. */
    private fun bindWaypointControls(tile: TouristTileType) {
        val isWaypoints = tile == TouristTileType.WAYPOINTS
        binding.layoutHeroWaypoints.visibility = if (isWaypoints) View.VISIBLE else View.GONE
        if (!isWaypoints) return
        binding.btnWaypointList.setOnClickListener { callbacks.onWaypointListClicked() }
    }

    /** FMSAND-5667: quick Lights shortcut shown on the focused Sun Time card during low-light/night. */
    private fun bindSunControls(state: TouristDashboardState, tile: TouristTileType) {
        val showLights = tile == TouristTileType.SUN_TIME && state.daylight?.showLightsShortcut == true
        binding.layoutHeroSunLights.visibility = if (showLights) View.VISIBLE else View.GONE
        if (showLights) {
            binding.btnSunLights.setOnClickListener { callbacks.onSunLightsClicked() }
        }
    }

    private fun bindVisual(visual: HeroVisual, isCompass: Boolean, context: Context, smoothArrow: Boolean) {
        binding.layoutHeroTextMetrics.visibility =
            if (visual is HeroVisual.Coordinates || isCompass) View.GONE else View.VISIBLE
        binding.layoutHeroCoords.visibility = if (visual is HeroVisual.Coordinates) View.VISIBLE else View.GONE
        binding.layoutHeroCompass.visibility = if (isCompass) View.VISIBLE else View.GONE
        binding.ivHeroCompassRose.rotation = if (visual is HeroVisual.CompassRose) -visual.azimuthDegrees else 0f
        binding.layoutHeroVisual.visibility =
            if (visual is HeroVisual.Arrow || visual is HeroVisual.Level || visual is HeroVisual.Attitude) {
                View.VISIBLE
            } else {
                View.GONE
            }
        binding.ivHeroDirectionArrow.visibility = if (visual is HeroVisual.Arrow) View.VISIBLE else View.GONE
        binding.layoutHeroLevel.visibility = if (visual is HeroVisual.Level) View.VISIBLE else View.GONE
        binding.viewHeroAttitude.visibility = if (visual is HeroVisual.Attitude) View.VISIBLE else View.GONE

        when (visual) {
            is HeroVisual.Coordinates -> bindCoordinates(visual)
            is HeroVisual.CompassRose -> Unit
            is HeroVisual.Arrow -> rotateArrow(visual.rotationDegrees, smoothArrow)
            is HeroVisual.Level -> bindLevel(visual, context)
            HeroVisual.Attitude -> Unit
            HeroVisual.None -> Unit
        }
    }

    /**
     * FMSAND-5665: the return arrow turns the short way, so 359 to 1 is a two-degree turn and never a
     * spin through south; the previous animation is cancelled so turns never queue behind each other.
     */
    private fun rotateArrow(target: Float, smooth: Boolean) {
        val arrow = binding.ivHeroDirectionArrow
        arrowAnimator?.cancel()
        arrowAnimator = null
        if (!smooth) {
            arrow.rotation = target
            return
        }
        val current = arrow.rotation
        val delta = ((target - current) % FULL_CIRCLE + FULL_CIRCLE + HALF_CIRCLE) % FULL_CIRCLE - HALF_CIRCLE
        arrowAnimator = arrow.animate().rotation(current + delta).setDuration(ARROW_TURN_MS).also { it.start() }
    }

    /**
     * S4560: the 3D box is fed from its own sensor-rate stream, not from [bind], so the card and grid are
     * not rebound for every attitude sample. A null reading - the tile left focus - rests the box.
     */
    fun bindAttitude(reading: AttitudeReading?) {
        binding.viewHeroAttitude.setAttitude(reading)
    }

    private fun bindCoordinates(visual: HeroVisual.Coordinates) {
        val lat = visual.latitude
        val lon = visual.longitude
        if (lat != null && lon != null) {
            binding.tvHeroLat.text = String.format(Locale.US, "Lat: %.5f°", lat)
            binding.tvHeroLon.text = String.format(Locale.US, "Lon: %.5f°", lon)
        } else {
            binding.tvHeroLat.text = "Lat: --"
            binding.tvHeroLon.text = "Lon: --"
        }
    }

    /**
     * The bubble floats to the high side, as in a spirit level; [FULL_SCALE_DEGREES] of tilt puts it on
     * the ring, so a phone lying flat reads as centred and a steep slope pins it to the edge.
     */
    private fun bindLevel(visual: HeroVisual.Level, context: Context) {
        val res = context.resources
        val radius = (
            res.getDimension(R.dimen.tourist_level_ring_size) - res.getDimension(R.dimen.tourist_level_bubble_size)
            ) / 2f
        binding.ivHeroLevelBubble.translationX = offset(-visual.rollDegrees, radius)
        binding.ivHeroLevelBubble.translationY = offset(visual.pitchDegrees, radius)
    }

    private fun offset(degrees: Float, radius: Float): Float =
        (degrees / FULL_SCALE_DEGREES).coerceIn(-1f, 1f) * radius

    private companion object {
        const val FULL_SCALE_DEGREES = 30f
        const val FULL_CIRCLE = 360f
        const val HALF_CIRCLE = 180f
        const val ARROW_TURN_MS = 250L
        const val ENABLED_ALPHA = 1f
        const val DISABLED_ALPHA = 0.38f
    }
}
