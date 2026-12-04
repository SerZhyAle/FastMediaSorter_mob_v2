package com.sza.fastmediasorter.ui.statistics

import android.os.Build
import android.provider.Settings
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.stats.StatsBaselineSnapshot
import com.sza.fastmediasorter.domain.stats.StatsCategory
import com.sza.fastmediasorter.domain.stats.StatsKey
import com.sza.fastmediasorter.domain.stats.StatsSnapshot
import com.sza.fastmediasorter.domain.usecase.GetStatisticsUseCase
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** USAGE-STATISTICS 0.1 section 4: the TXT export carries counts and four build constants, nothing personal. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BuildStatisticsReportUseCaseTest {

    private val context = RuntimeEnvironment.getApplication()
    private val getStatistics = mockk<GetStatisticsUseCase>()
    private val buildReport = BuildStatisticsReportUseCase(context, getStatistics)
    private val originalBuildFields = mutableMapOf<String, String?>()

    @Before
    fun setUp() {
        // The real date formatter reaches into the Hilt graph, which these tests do not build.
        mockkObject(StatisticsRowFormatter)
        every { StatisticsRowFormatter.formatDate(any(), any()) } returns FIRST_LAUNCH_TEXT
    }

    @After
    fun tearDown() {
        originalBuildFields.forEach { (field, value) ->
            ReflectionHelpers.setStaticField(Build::class.java, field, value)
        }
        unmockkObject(StatisticsRowFormatter)
    }

    @Test
    fun `the report ends with exactly the four build and device lines`() = runTest {
        setBuildField("MODEL", MODEL)
        given(snapshot())

        val tail = buildReport().lines().filter { it.isNotBlank() }.takeLast(TECH_BLOCK_LINES)

        val android = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        val expected = listOf(
            context.getString(R.string.statistics_report_section_tech),
            line(R.string.statistics_report_tech_app_version, BuildConfig.VERSION_NAME),
            line(R.string.statistics_report_tech_flavor, BuildConfig.FLAVOR),
            line(R.string.statistics_report_tech_device, MODEL),
            line(R.string.statistics_report_tech_android, android),
        )
        assertEquals(expected, tail)
    }

    @Test
    fun `no device identifier or URL reaches the report`() = runTest {
        IDENTIFIER_FIELDS.forEach { field -> setBuildField(field, "$SECRET-$field") }
        Settings.Global.putString(context.contentResolver, "device_name", "$SECRET-name")
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "$SECRET-id")
        given(snapshot(mapOf(StatsKey.FILES_COPIED to COPIED, StatsKey.SOURCES_CONNECTED to COPIED)))

        val report = buildReport()

        assertFalse(report, report.contains(SECRET))
        assertFalse(report, report.contains("://"))
    }

    @Test
    fun `zero counters are left out while the baseline stays`() = runTest {
        given(snapshot())

        val report = buildReport()

        assertListed(report, R.string.statistics_metric_launch_count, "0")
        assertListed(report, R.string.statistics_metric_first_launch, FIRST_LAUNCH_TEXT)
        assertListed(report, R.string.statistics_metric_install_version, VERSION)
        assertFalse(report, hasMetric(report, R.string.statistics_metric_files_copied))
        assertFalse(report, hasMetric(report, R.string.statistics_metric_sessions))
        assertFalse(report, hasMetric(report, R.string.statistics_metric_active_time))
    }

    @Test
    fun `a recorded metric is listed and an unavailable category is not`() = runTest {
        given(
            snapshot(mapOf(StatsKey.FILES_COPIED to COPIED, StatsKey.PHOTOS_CAPTURED to COPIED)),
            StatsCategory.entries.toSet() - StatsCategory.CAPTURE,
        )

        val report = buildReport()

        assertListed(report, R.string.statistics_metric_files_copied, "$COPIED")
        assertFalse(report, hasMetric(report, R.string.statistics_metric_photos_captured))
    }

    private fun given(snapshot: StatsSnapshot, available: Set<StatsCategory> = StatsCategory.entries.toSet()) {
        coEvery { getStatistics() } returns snapshot
        every { getStatistics.availableCategories() } returns available
    }

    private fun snapshot(counters: Map<StatsKey, Long> = emptyMap()) = StatsSnapshot(
        baseline = StatsBaselineSnapshot(firstLaunchEpochMs = FIRST_LAUNCH_MS, firstInstallVersion = VERSION),
        counters = counters,
        byType = emptyMap(),
    )

    private fun setBuildField(field: String, value: String) {
        originalBuildFields[field] = ReflectionHelpers.getStaticField<String?>(Build::class.java, field)
        ReflectionHelpers.setStaticField(Build::class.java, field, value)
    }

    private fun line(labelRes: Int, value: String) = "  ${context.getString(labelRes)}: $value"

    private fun assertListed(report: String, labelRes: Int, value: String) {
        assertTrue(report, line(labelRes, value) in report.lines())
    }

    private fun hasMetric(report: String, labelRes: Int): Boolean =
        report.lines().any { it.startsWith(line(labelRes, "")) }

    private companion object {
        const val MODEL = "Test Model"
        const val SECRET = "pii-sentinel"
        const val VERSION = "1.2.3"
        const val FIRST_LAUNCH_TEXT = "first-launch-date"
        const val FIRST_LAUNCH_MS = 1_000L
        const val COPIED = 3L
        const val TECH_BLOCK_LINES = 5
        val IDENTIFIER_FIELDS = listOf("FINGERPRINT", "SERIAL", "HOST", "USER", "DEVICE", "BOARD")
    }
}
