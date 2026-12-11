package com.sza.fastmediasorter.domain.usecase

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Handler
import android.provider.Settings
import androidx.annotation.StringRes
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.systeminfo.BatteryDetailsCollector
import com.sza.fastmediasorter.core.systeminfo.ExtendedDiagnosticsContributor
import com.sza.fastmediasorter.core.systeminfo.ExtendedDiagnosticsField
import com.sza.fastmediasorter.core.systeminfo.ExtendedDiagnosticsSection
import com.sza.fastmediasorter.core.systeminfo.MediaAudioDiagnosticsCollector
import com.sza.fastmediasorter.core.systeminfo.PlatformDetailsCollector
import com.sza.fastmediasorter.core.systeminfo.REDACTED
import com.sza.fastmediasorter.core.systeminfo.SYSTEM_INFO_UNAVAILABLE
import com.sza.fastmediasorter.core.systeminfo.SensorsDiagnosticsCollector
import com.sza.fastmediasorter.core.systeminfo.SystemInfoGroup
import com.sza.fastmediasorter.core.systeminfo.SystemInfoReport
import com.sza.fastmediasorter.core.systeminfo.SystemInfoSection
import com.sza.fastmediasorter.core.systeminfo.redacted
import com.sza.fastmediasorter.data.capture.CameraHardwareDataSource
import com.sza.fastmediasorter.data.repository.DischargeRateBatteryRuntimeEstimator
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GatherSystemInfoUseCaseTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val useCase = gatherWith(context)

    private fun gatherWith(source: Context) = GatherSystemInfoUseCase(
        source,
        emptySet(),
        GatherCameraDiagnosticsUseCase(source, CameraHardwareDataSource(source)),
        BatteryDetailsCollector(source, DischargeRateBatteryRuntimeEstimator()),
        PlatformDetailsCollector(source),
        SensorsDiagnosticsCollector(source),
        MediaAudioDiagnosticsCollector(source),
    )

    @Test
    fun `invoke returns non-blank summary`() {
        val summary = useCase().maskedText

        assertTrue("summary must not be blank", summary.isNotBlank())
    }

    @Test
    fun `invoke contains localized section headers`() {
        val summary = useCase().maskedText

        listOf(
            R.string.sysinfo_section_device,
            R.string.sysinfo_section_user,
            R.string.sysinfo_section_os,
            R.string.sysinfo_section_app,
            R.string.sysinfo_section_sensors,
            R.string.sysinfo_section_media_audio,
            R.string.sysinfo_section_memory,
            R.string.sysinfo_section_storage,
            R.string.sysinfo_section_display,
            R.string.sysinfo_section_locale,
            R.string.sysinfo_section_time,
        ).forEach { resId ->
            val header = context.getString(resId)
            assertTrue("summary must contain section header '$header'", summary.contains(header))
        }
    }

    @Test
    fun `invoke contains app version name`() {
        val summary = useCase().maskedText

        assertTrue(
            "summary must contain app version name",
            summary.contains(BuildConfig.VERSION_NAME),
        )
    }

    @Test
    fun `invoke with no contributors differs from the full text only by redacted values`() {
        val report = useCase()

        val maskedLines = report.maskedText.lines()
        val fullLines = report.fullText.lines()
        assertEquals(fullLines.size, maskedLines.size)
        val changed = maskedLines.zip(fullLines).filter { (masked, full) -> masked != full }
        assertTrue("only redacted values may differ", changed.all { (masked, _) -> masked.endsWith(REDACTED) })
        assertEquals("hasSensitive must follow what was masked", changed.isNotEmpty(), report.hasSensitive)
    }

    @Test
    fun `invoke redacts a set device name everywhere but the full text`() {
        val deviceName = "Owner Phone 7391"
        Settings.Global.putString(context.contentResolver, Settings.Global.DEVICE_NAME, deviceName)

        val report = useCase()

        assertEquals(REDACTED, report.systemValue(R.string.sysinfo_field_device_name))
        assertFalse("maskedText must not leak the device name", report.maskedText.contains(deviceName))
        assertTrue("fullText must include the device name", report.fullText.contains(deviceName))
        assertTrue("hasSensitive must be true when a base field is masked", report.hasSensitive)
    }

    @Test
    fun `invoke keeps an unset device name readable`() {
        Settings.Global.putString(context.contentResolver, Settings.Global.DEVICE_NAME, null)

        val report = useCase()

        assertEquals("unknown", report.systemValue(R.string.sysinfo_field_device_name))
    }

    @Test
    fun `invoke masks sensitive extended fields in sections and maskedText while keeping fullText unmasked`() {
        val secretValue = "SHA256:sensitive-cert-hash"
        val publicValue = "enabled"
        val contributor = object : ExtendedDiagnosticsContributor {
            override fun sections(): List<ExtendedDiagnosticsSection> = listOf(
                ExtendedDiagnosticsSection(
                    title = "Extended Test",
                    fields = listOf(
                        ExtendedDiagnosticsField(label = "Public Flag", value = publicValue, sensitive = false),
                        ExtendedDiagnosticsField(label = "Signature SHA-256", value = secretValue, sensitive = true),
                    ),
                )
            )
        }
        val extendedUseCase = GatherSystemInfoUseCase(
            context,
            setOf(contributor),
            GatherCameraDiagnosticsUseCase(context, CameraHardwareDataSource(context)),
            BatteryDetailsCollector(context, DischargeRateBatteryRuntimeEstimator()),
            PlatformDetailsCollector(context),
            SensorsDiagnosticsCollector(context),
            MediaAudioDiagnosticsCollector(context),
        )

        val report = extendedUseCase()
        val extendedSection = report.sections.first { it.title == "Extended Test" }
        val fieldsByLabel = extendedSection.fields.toMap()

        assertTrue("hasSensitive must be true when a sensitive field is contributed", report.hasSensitive)
        assertEquals(publicValue, fieldsByLabel["Public Flag"])
        assertEquals(REDACTED, fieldsByLabel["Signature SHA-256"])
        assertTrue("maskedText must contain REDACTED placeholder", report.maskedText.contains(REDACTED))
        assertFalse("maskedText must not leak sensitive value", report.maskedText.contains(secretValue))
        assertTrue("fullText must include unmasked sensitive value", report.fullText.contains(secretValue))
    }

    @Test
    fun `invoke benchmark section formats throughput without stray tilde brackets`() {
        val summary = useCase().maskedText

        assertFalse("summary must not contain stray tilde in brackets '(~)'", summary.contains("(~)"))
    }

    @Test
    fun `invoke contains localized battery detail field headers`() {
        val batteryUseCase = gatherWith(batteryContext(batteryIntent()))
        val summary = batteryUseCase().maskedText

        listOf(
            R.string.sysinfo_field_battery_level,
            R.string.sysinfo_field_battery_status,
            R.string.sysinfo_field_battery_current,
            R.string.sysinfo_field_battery_power,
            R.string.sysinfo_field_battery_saver,
            R.string.sysinfo_field_battery_capacity_estimate,
            R.string.sysinfo_field_battery_charge_time,
            R.string.sysinfo_field_battery_discharge_time,
        ).forEach { resId ->
            val header = context.getString(resId)
            assertTrue("summary must contain battery header '$header'", summary.contains(header))
        }
    }

    @Test
    fun `invoke contains the extended metric field headers of the base sections`() {
        val summary = useCase().maskedText

        listOf(
            R.string.sysinfo_field_brand,
            R.string.sysinfo_field_form_factor,
            R.string.sysinfo_field_package_name,
            R.string.sysinfo_field_hw_features,
            R.string.sysinfo_field_first_day_of_week,
            R.string.sysinfo_field_uptime,
            R.string.sysinfo_field_webview,
            R.string.sysinfo_field_bench_cpu_single,
            R.string.sysinfo_field_bench_cpu_multi,
        ).forEach { resId ->
            val header = context.getString(resId)
            assertTrue("summary must contain extended field header '$header'", summary.contains(header))
        }
    }

    @Test
    fun `invoke contains the sensor and media sections with their key fields`() {
        val summary = useCase().maskedText

        listOf(
            R.string.sysinfo_field_sensors_count,
            R.string.sysinfo_field_sensors_key,
            R.string.sysinfo_field_drm_widevine,
            R.string.sysinfo_field_audio_outputs,
            R.string.sysinfo_field_audio_capabilities,
        ).forEach { resId ->
            val header = context.getString(resId)
            assertTrue("summary must contain field header '$header'", summary.contains(header))
        }
    }

    @Test
    fun `key sensor summary names the step counter by presence without sampling it`() {
        val sensorManager = sensorManagerStub(
            defaultSensors = mapOf(Sensor.TYPE_STEP_COUNTER to sensorStub(Sensor.TYPE_STEP_COUNTER, "Step counter")),
        )

        val fields = collectSensorFields(sensorManager)

        assertEquals("Step counter", fields[context.getString(R.string.sysinfo_field_sensors_key)])
        verify(exactly = 0) {
            sensorManager.registerListener(any<SensorEventListener>(), any<Sensor>(), any<Int>(), any<Handler>())
        }
    }

    @Test
    fun `key sensor summary omits the step counter when the device has none`() {
        val sensorManager = sensorManagerStub(
            defaultSensors = mapOf(Sensor.TYPE_ACCELEROMETER to sensorStub(Sensor.TYPE_ACCELEROMETER, "Accel")),
        )

        val fields = collectSensorFields(sensorManager)

        assertEquals("Accelerometer", fields[context.getString(R.string.sysinfo_field_sensors_key)])
    }

    @Test
    fun `full sensor list keeps the step counter filtered out`() {
        val stepCounter = sensorStub(Sensor.TYPE_STEP_COUNTER, "Step counter")
        val accelerometer = sensorStub(Sensor.TYPE_ACCELEROMETER, "Accelerometer probe")
        val sensorManager = sensorManagerStub(allSensors = listOf(stepCounter, accelerometer))

        val fields = collectSensorFields(sensorManager)

        assertEquals("1", fields[context.getString(R.string.sysinfo_field_sensors_count)])
        val list = fields[context.getString(R.string.sysinfo_field_sensors_list)].orEmpty()
        assertTrue("full list must keep the accelerometer", list.contains("Accelerometer probe"))
        assertFalse("full list must not name the step counter", list.contains("Step counter"))
    }

    @Test
    fun `invoke bounds a hanging base collector and degrades its section to unavailable`() {
        val releaseHang = CountDownLatch(1)
        val hangingMedia = mockk<MediaAudioDiagnosticsCollector>()
        every { hangingMedia.collectSection() } answers {
            releaseHang.await(HANG_WAIT_MS, TimeUnit.MILLISECONDS)
            SystemInfoSection("Media", listOf("Codec" to "ok"), SystemInfoGroup.MEDIA_AUDIO)
        }
        val boundedUseCase = GatherSystemInfoUseCase(
            context = context,
            extendedDiagnosticsContributors = emptySet(),
            cameraDiagnostics = GatherCameraDiagnosticsUseCase(context, CameraHardwareDataSource(context)),
            batteryDetails = BatteryDetailsCollector(context, DischargeRateBatteryRuntimeEstimator()),
            platformDetails = PlatformDetailsCollector(context),
            sensorsDiagnostics = SensorsDiagnosticsCollector(context),
            mediaAudioDiagnostics = hangingMedia,
            collectorTimeoutMs = SHORT_COLLECTOR_TIMEOUT_MS,
        )

        val report = try {
            boundedUseCase()
        } finally {
            releaseHang.countDown()
        }

        val mediaSection = report.sections.first { it.group == SystemInfoGroup.MEDIA_AUDIO }
        val mediaTitle = context.getString(R.string.sysinfo_section_media_audio)
        assertEquals(listOf(mediaTitle to SYSTEM_INFO_UNAVAILABLE), mediaSection.fields)
        assertTrue("remaining sections must still populate", report.maskedText.contains(BuildConfig.VERSION_NAME))
    }

    @Test
    fun `invoke bounds a hanging extended contributor without blocking other contributors`() {
        val releaseHang = CountDownLatch(1)
        val hangingContributor = object : ExtendedDiagnosticsContributor {
            override fun sections(): List<ExtendedDiagnosticsSection> {
                releaseHang.await(HANG_WAIT_MS, TimeUnit.MILLISECONDS)
                return emptyList()
            }
        }
        val fastContributor = object : ExtendedDiagnosticsContributor {
            override fun sections(): List<ExtendedDiagnosticsSection> = listOf(
                ExtendedDiagnosticsSection(
                    title = "Fast Extended",
                    fields = listOf(ExtendedDiagnosticsField(label = "Flag", value = "ok")),
                )
            )
        }
        val boundedUseCase = GatherSystemInfoUseCase(
            context = context,
            extendedDiagnosticsContributors = linkedSetOf(hangingContributor, fastContributor),
            cameraDiagnostics = GatherCameraDiagnosticsUseCase(context, CameraHardwareDataSource(context)),
            batteryDetails = BatteryDetailsCollector(context, DischargeRateBatteryRuntimeEstimator()),
            platformDetails = PlatformDetailsCollector(context),
            sensorsDiagnostics = SensorsDiagnosticsCollector(context),
            mediaAudioDiagnostics = MediaAudioDiagnosticsCollector(context),
            collectorTimeoutMs = SHORT_COLLECTOR_TIMEOUT_MS,
        )

        val report = try {
            boundedUseCase()
        } finally {
            releaseHang.countDown()
        }

        val fastSection = report.sections.first { it.title == "Fast Extended" }
        assertEquals("ok", fastSection.fields.toMap()["Flag"])
        assertTrue(
            "timed-out contributor must degrade to unavailable",
            report.sections.any { section -> section.fields.any { (_, v) -> v == SYSTEM_INFO_UNAVAILABLE } },
        )
    }

    @Test
    fun `redacted leaves unavailable fallback values unmasked`() {
        val section = SystemInfoSection(
            title = "Network",
            fields = listOf("Local IP" to SYSTEM_INFO_UNAVAILABLE),
            group = SystemInfoGroup.NETWORK,
        )

        val redacted = section.redacted(listOf("Local IP"))

        assertEquals(SYSTEM_INFO_UNAVAILABLE, redacted.fields.single().second)
    }

    private fun collectSensorFields(sensorManager: SensorManager): Map<String, String> =
        SensorsDiagnosticsCollector(sensorContext(sensorManager)).collectSection().fields.toMap()

    private fun sensorContext(sensorManager: SensorManager): Context =
        object : ContextWrapper(context) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.SENSOR_SERVICE) sensorManager else super.getSystemService(name)
        }

    private fun sensorManagerStub(
        defaultSensors: Map<Int, Sensor> = emptyMap(),
        allSensors: List<Sensor> = emptyList(),
    ): SensorManager = mockk<SensorManager>().also { manager ->
        every { manager.getDefaultSensor(any()) } returns null
        defaultSensors.forEach { (type, sensor) -> every { manager.getDefaultSensor(type) } returns sensor }
        every { manager.getSensorList(Sensor.TYPE_ALL) } returns allSensors
    }

    private fun sensorStub(sensorType: Int, sensorName: String): Sensor = mockk<Sensor>(relaxed = true) {
        every { type } returns sensorType
        every { name } returns sensorName
    }

    private fun SystemInfoReport.systemValue(@StringRes labelRes: Int): String? =
        sections.first { it.group == SystemInfoGroup.SYSTEM }.fields.toMap()[context.getString(labelRes)]

    /** Answers the sticky battery lookup the way the system does on a device; Robolectric supplies none. */
    private fun batteryContext(battery: Intent): Context = object : ContextWrapper(context) {
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? =
            if (receiver == null && filter?.hasAction(Intent.ACTION_BATTERY_CHANGED) == true) {
                battery
            } else {
                super.registerReceiver(receiver, filter)
            }
    }

    private fun batteryIntent(): Intent = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
        putExtra(BatteryManager.EXTRA_LEVEL, BATTERY_LEVEL)
        putExtra(BatteryManager.EXTRA_SCALE, BATTERY_SCALE)
        putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
        putExtra(BatteryManager.EXTRA_PLUGGED, 0)
        putExtra(BatteryManager.EXTRA_VOLTAGE, BATTERY_VOLTAGE_MV)
    }

    private companion object {
        const val BATTERY_LEVEL = 80
        const val BATTERY_SCALE = 100
        const val BATTERY_VOLTAGE_MV = 4000
        const val SHORT_COLLECTOR_TIMEOUT_MS = 80L
        const val HANG_WAIT_MS = 5_000L
    }
}
