package com.sza.fastmediasorter.wear.data.wear

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.sza.fastmediasorter.wear.domain.repository.WearPressureSampler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import kotlin.coroutines.resume

/** Long enough for a barometer at `SENSOR_DELAY_UI` to deliver its first event, as the environment sampler. */
private const val SAMPLE_TIMEOUT_MS = 1200L

/**
 * FMSAND-5669: the barometer alone, on the pattern of [AndroidWearEnvironmentDataSource] - one listener,
 * the first event, and the listener torn down in `finally`, so a caller that walks away releases the sensor.
 * The pressure sensor is public; no permission is involved.
 */
class AndroidWearPressureSampler @Inject constructor(
    @ApplicationContext private val context: Context
) : WearPressureSampler {

    override fun hasSensor(): Boolean = pressureSensor() != null

    override suspend fun sampleHectopascals(): Float? {
        val manager = sensorManager()
        val sensor = manager?.getDefaultSensor(Sensor.TYPE_PRESSURE)
        return if (manager == null || sensor == null) null else listenOnce(manager, sensor)
    }

    private suspend fun listenOnce(manager: SensorManager, sensor: Sensor): Float? {
        val gate = AtomicReference<CancellableContinuation<Float>?>(null)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val value = event.values?.firstOrNull() ?: return
                // getAndSet: two deliveries in the same instant must not resume the caller twice.
                gate.getAndSet(null)?.takeIf { it.isActive }?.resume(value)
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        return try {
            withTimeoutOrNull(SAMPLE_TIMEOUT_MS) {
                suspendCancellableCoroutine { continuation ->
                    gate.set(continuation)
                    manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
                }
            }
        } finally {
            manager.unregisterListener(listener)
        }
    }

    private fun pressureSensor(): Sensor? = sensorManager()?.getDefaultSensor(Sensor.TYPE_PRESSURE)

    private fun sensorManager(): SensorManager? =
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
}
