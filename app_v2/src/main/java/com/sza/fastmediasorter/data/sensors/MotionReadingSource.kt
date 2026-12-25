package com.sza.fastmediasorter.data.sensors

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.location.LocationCompat
import androidx.core.location.LocationManagerCompat
import com.sza.fastmediasorter.domain.location.DeviceLocationSource
import com.sza.fastmediasorter.domain.model.map.MapPoint
import com.sza.fastmediasorter.domain.model.sensors.MotionReading
import com.sza.fastmediasorter.domain.model.tourist.TripMotionPolicy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S1179: one position stream feeding the speed tile, the altitude tile and both charts.
 *
 * One source rather than one per tile, so two gadgets reading at the same moment cannot disagree
 * about the same fix (strategic ADR-1). Platform [LocationManager] only, no GMS, mirroring
 * `CameraLocationProvider` (S0766) - the shape that already works on this project's minSdk.
 *
 * Updates are requested when a collector arrives and removed in `awaitClose`. Nothing here runs in
 * the background: strategic §6 item 5 and the §2 non-goals rule that out, because background
 * collection would pull in a background-location permission and a separate Play declaration.
 *
 * The caller guarantees the location grant before collecting, exactly as `CameraLocationProvider`
 * does; every platform call is wrapped so a provider that refuses cannot take the desktop down.
 */
@Singleton
class MotionReadingSource @Inject constructor(
    @ApplicationContext private val context: Context,
    private val deviceLocationSource: DeviceLocationSource,
) {

    fun isLocationEnabled(): Boolean {
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return false
        return runCatching { LocationManagerCompat.isLocationEnabled(manager) }.getOrDefault(false)
    }

    /** FMSAND-5771: last-known indoor fallback point through the platform provider chain. */
    suspend fun lastKnownPoint(): MapPoint? = deviceLocationSource.lastKnownPoint()

    /**
     * FMSAND-5771: emits the system Location toggle state immediately and whenever providers or the
     * location mode change while the screen stays open.
     */
    fun observeLocationEnabled(): Flow<Boolean> = callbackFlow {
        trySend(isLocationEnabled())
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                trySend(isLocationEnabled())
            }
        }
        val filter = IntentFilter().apply {
            addAction(LocationManager.PROVIDERS_CHANGED_ACTION)
            addAction(LocationManager.MODE_CHANGED_ACTION)
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            true
        }.onFailure {
            Timber.w(it, "MotionReadingSource: cannot register location-mode receiver")
        }.getOrDefault(false)

        awaitClose {
            if (registered) {
                runCatching { context.unregisterReceiver(receiver) }
                    .onFailure { Timber.w(it, "MotionReadingSource: failed to detach location-mode receiver") }
            }
        }
    }.distinctUntilChanged()

    @SuppressLint("MissingPermission")
    fun readings(): Flow<MotionReading> {
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (manager == null || !deviceLocationSource.hasPermission() || !isLocationEnabled()) {
            return emptyFlow()
        }

        return callbackFlow {
            var previous: Location? = null

            // The four-method interface is implemented explicitly rather than as a SAM lambda: the
            // default methods only exist from API 30, so on a minSdk-23 device a SAM proxy misses
            // the other callbacks and throws at run time (same reason as CameraLocationProvider).
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    val delta = distanceSince(previous, location)
                    previous = location
                    val hasMsl = LocationCompat.hasMslAltitude(location)
                    val altitude = when {
                        hasMsl -> LocationCompat.getMslAltitudeMeters(location)
                        location.hasAltitude() -> location.altitude
                        else -> null
                    }
                    trySend(
                        MotionReading.fromPlatformSpeed(
                            rawSpeed = location.speed.takeIf { location.hasSpeed() },
                            altitudeMeters = altitude,
                            distanceDeltaMeters = delta,
                            takenAtMillis = System.currentTimeMillis(),
                        ).copy(
                            horizontalAccuracyMeters = location.accuracy.takeIf { location.hasAccuracy() },
                            // LocationCompat answers false below API 26, where the field does not exist.
                            verticalAccuracyMeters = LocationCompat.getVerticalAccuracyMeters(location)
                                .takeIf { LocationCompat.hasVerticalAccuracy(location) },
                            bearingDegrees = location.bearing.takeIf { location.hasBearing() },
                            latitude = location.latitude,
                            longitude = location.longitude,
                            altitudeIsEllipsoid = altitude?.let { !hasMsl },
                        ),
                    )
                }

                @Deprecated("Deprecated in Java")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

                override fun onProviderEnabled(provider: String) = Unit

                override fun onProviderDisabled(provider: String) = Unit
            }

            val fineGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED

            candidateProviders(fineGranted).forEach { provider ->
                if (provider != LocationManager.PASSIVE_PROVIDER &&
                    !runCatching { manager.isProviderEnabled(provider) }.getOrDefault(false)
                ) {
                    return@forEach
                }
                runCatching {
                    manager.requestLocationUpdates(
                        provider,
                        MIN_UPDATE_INTERVAL_MS,
                        MIN_UPDATE_DISTANCE_M,
                        listener,
                        Looper.getMainLooper(),
                    )
                }.onFailure {
                    Timber.w(it, "MotionReadingSource: cannot warm provider %s", provider)
                }
            }

            awaitClose {
                runCatching { manager.removeUpdates(listener) }
                    .onFailure { Timber.w(it, "MotionReadingSource: removeUpdates failed") }
            }
        }.conflate()
    }

    /**
     * Zero for the first fix, and zero for a fix too coarse to trust: a parked phone drifting
     * between cell-tower fixes would otherwise accumulate kilometres of trip distance overnight,
     * which strategic §7 names as the failure that makes the trip meter untrustworthy.
     */
    private fun distanceSince(previous: Location?, current: Location): Double = when {
        previous == null -> 0.0
        current.hasAccuracy() && current.accuracy > TripMotionPolicy.TRUSTED_HORIZONTAL_ACCURACY_M -> 0.0
        else -> previous.distanceTo(current).toDouble()
    }

    private fun candidateProviders(fineGranted: Boolean): List<String> = buildList {
        if (fineGranted) add(LocationManager.GPS_PROVIDER)
        add(LocationManager.NETWORK_PROVIDER)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(LocationManager.FUSED_PROVIDER)
        }
        if (fineGranted) add(LocationManager.PASSIVE_PROVIDER)
    }

    private companion object {
        const val MIN_UPDATE_INTERVAL_MS = 500L
        const val MIN_UPDATE_DISTANCE_M = 0f
    }
}
