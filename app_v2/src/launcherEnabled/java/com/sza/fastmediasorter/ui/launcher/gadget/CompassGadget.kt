package com.sza.fastmediasorter.ui.launcher.gadget

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.GadgetLauncherCompassBinding
import com.sza.fastmediasorter.domain.model.sensors.CompassReading
import com.sza.fastmediasorter.domain.model.sensors.SensorAccuracy
import com.sza.fastmediasorter.domain.model.sensors.SensorCapability
import com.sza.fastmediasorter.domain.repository.SensorAvailabilityRepository
import com.sza.fastmediasorter.domain.usecase.sensors.ObserveCompassUseCase
import com.sza.fastmediasorter.domain.usecase.sensors.ObserveMotionUseCase
import com.sza.fastmediasorter.util.resolveActivityCompat
import dagger.Lazy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import timber.log.Timber
import javax.inject.Inject
import kotlin.math.roundToInt

/**
 * S1179: heading and altitude on one desktop tile, as the owner asked for them (strategic §3.1.1).
 */
class CompassGadget @Inject constructor(
    private val availability: SensorAvailabilityRepository,
    private val observeCompass: Lazy<ObserveCompassUseCase>,
    private val observeMotion: Lazy<ObserveMotionUseCase>,
) : LauncherGadget {

    override val key: String = LauncherGadgetRegistry.KEY_COMPASS
    override val defaultSpanW: Int = 2
    override val defaultSpanH: Int = 1
    override val minSpanW: Int = 1
    override val minSpanH: Int = 1
    override val labelRes: Int = R.string.launcher_gadget_compass
    override val iconRes: Int = R.drawable.ic_compass
    override val requiresResourceParam: Boolean = false

    override fun isAvailable(): Boolean = availability.isAvailable(SensorCapability.COMPASS)

    override fun createView(container: FrameLayout, host: LauncherGadgetHost, param: String?): View =
        CompassGadgetView(container.context, observeCompass.get(), observeMotion.get())
}

private class CompassGadgetView(
    context: Context,
    private val observeCompass: ObserveCompassUseCase,
    private val observeMotion: ObserveMotionUseCase,
) : LauncherGadgetView(context) {

    private val binding = GadgetLauncherCompassBinding.inflate(LayoutInflater.from(context), this)

    init {
        setOnClickListener { openMapsApp(context) }
        showAwaitingReading()
    }

    /** Without it the tile is a bare needle pointing up until the sensor delivers its first reading. */
    private fun showAwaitingReading() {
        binding.gadgetCompassHeading.text = HEADING_PLACEHOLDER
        binding.gadgetCompassAltitude.setText(
            if (hasLocationPermission()) {
                R.string.launcher_gadget_sensor_no_fix
            } else {
                R.string.launcher_gadget_sensor_no_permission
            },
        )
    }

    /**
     * The heading needs no permission and the altitude does, so the two are collected separately and
     * a refused grant costs only the altitude line. `MotionReadingSource` requires its caller to have
     * checked the grant, which is why the location flow is not even started without one.
     */
    override suspend fun CoroutineScope.onActive() {
        val granted = hasLocationPermission()
        val altitudes: Flow<Double?> = if (granted) {
            observeMotion().map { it.altitudeMeters }.onStart { emit(null) }
        } else {
            flowOf(null)
        }
        observeCompass()
            .combine(altitudes) { compass, altitude -> compass to altitude }
            .collect { (compass, altitude) -> render(compass, altitude, granted) }
    }

    private fun render(reading: CompassReading, altitudeMeters: Double?, locationGranted: Boolean) {
        val azimuthInt = reading.azimuthDegrees.roundToInt()
        val cardinal = context.getString(cardinalRes(reading.azimuthDegrees))
        val spokenHeading = context.getString(
            R.string.launcher_gadget_compass_heading,
            azimuthInt,
            cardinal,
        )
        // Put degrees and cardinal on separate lines so narrow tiles shrink text instead of wrapping mid-word.
        val displayHeading = "$azimuthInt°\n$cardinal"
        val altitude = when {
            !locationGranted -> context.getString(R.string.launcher_gadget_sensor_no_permission)
            altitudeMeters == null -> context.getString(R.string.launcher_gadget_sensor_no_fix)
            else -> context.getString(R.string.launcher_gadget_compass_altitude, altitudeMeters.roundToInt())
        }

        binding.gadgetCompassHeading.text = displayHeading
        binding.gadgetCompassAltitude.text = altitude
        // Negative: the needle turns against the device so it keeps pointing at north.
        binding.gadgetCompassNeedle.rotation = -reading.azimuthDegrees
        binding.gadgetCompassCalibrate.isVisible = reading.accuracy == SensorAccuracy.UNRELIABLE
        contentDescription =
            context.getString(R.string.launcher_gadget_compass_description, spokenHeading, altitude)
    }

    private fun cardinalRes(azimuthDegrees: Float): Int {
        val normalised = (azimuthDegrees % FULL_TURN + FULL_TURN + HALF_SECTOR) / SECTOR
        return CARDINALS[normalised.toInt() % CARDINALS.size]
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Opens whichever map application the device has via a geo: intent. A device without a map app
     * handles this as a silent no-op (matching MapGadget and WeatherGadget contracts).
     */
    private fun openMapsApp(context: Context) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(GEO_URI))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (context.packageManager.resolveActivityCompat(intent) == null) {
            Timber.i("Launcher compass gadget: no map application to open")
            return
        }
        runCatching { context.startActivity(intent) }
            .onFailure { Timber.w(it, "Launcher compass gadget: map application refused to open") }
    }

    private companion object {
        const val GEO_URI = "geo:0,0"
        const val HEADING_PLACEHOLDER = "--\u00B0"
        const val FULL_TURN = 360f
        const val SECTOR = 45f
        const val HALF_SECTOR = 22.5f

        val CARDINALS = intArrayOf(
            R.string.launcher_gadget_compass_cardinal_n,
            R.string.launcher_gadget_compass_cardinal_ne,
            R.string.launcher_gadget_compass_cardinal_e,
            R.string.launcher_gadget_compass_cardinal_se,
            R.string.launcher_gadget_compass_cardinal_s,
            R.string.launcher_gadget_compass_cardinal_sw,
            R.string.launcher_gadget_compass_cardinal_w,
            R.string.launcher_gadget_compass_cardinal_nw,
        )
    }
}
