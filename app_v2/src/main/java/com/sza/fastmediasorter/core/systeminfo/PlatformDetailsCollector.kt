package com.sza.fastmediasorter.core.systeminfo

import android.app.ActivityManager
import android.app.usage.StorageStatsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.nfc.NfcManager
import android.os.Build
import android.os.Debug
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import android.os.UserManager
import android.os.storage.StorageManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.accessibility.AccessibilityManager
import android.webkit.WebView
import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.util.getPackageInfoCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.io.File
import java.net.Inet6Address
import java.net.NetworkInterface
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.math.hypot

/**
 * Supplies extended metrics for the 15 base System info sections (`DEVICE`, `USER`, `OS`, `APP`,
 * `HARDWARE`, `MEMORY`, `STORAGE`, `NETWORK`, `DISPLAY`, `LOCALE`, `TIME`, `SYSTEM`) so
 * `GatherSystemInfoUseCase` stays under detekt's function-count ceiling.
 */
@Suppress("TooManyFunctions", "MagicNumber", "ReturnCount", "TooGenericExceptionCaught")
class PlatformDetailsCollector @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    private val unknown: String get() = context.getString(R.string.sysinfo_value_unknown)

    fun extraDeviceFields(): List<Pair<String, String>> = listOf(
        label(R.string.sysinfo_field_brand) to safe { sanitize(Build.BRAND) },
        label(R.string.sysinfo_field_board) to safe { sanitize(Build.BOARD) },
        label(R.string.sysinfo_field_hardware_name) to safe { sanitize(Build.HARDWARE) },
        label(R.string.sysinfo_field_baseband) to safe { sanitize(Build.getRadioVersion()) },
        label(R.string.sysinfo_field_sku) to safe { skuInfo() },
        label(R.string.sysinfo_field_form_factor) to safe { formFactor() },
    )

    fun extraUserFields(): List<Pair<String, String>> = listOf(
        label(R.string.sysinfo_field_user_system) to safe {
            val um = context.getSystemService(Context.USER_SERVICE) as UserManager
            yesNo(um.isSystemUser)
        },
        label(R.string.sysinfo_field_user_work_profile) to safe {
            val um = context.getSystemService(Context.USER_SERVICE) as UserManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) yesNo(um.isManagedProfile) else unknown
        },
        label(R.string.sysinfo_field_user_unlocked) to safe {
            val um = context.getSystemService(Context.USER_SERVICE) as UserManager
            yesNo(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) um.isUserUnlocked else true)
        },
    )

    fun extraOsFields(): List<Pair<String, String>> = listOf(
        label(R.string.sysinfo_field_os_codename) to safe { sanitize(Build.VERSION.CODENAME) },
        label(R.string.sysinfo_field_os_incremental) to safe { sanitize(Build.VERSION.INCREMENTAL) },
        label(R.string.sysinfo_field_media_perf_class) to safe { mediaPerformanceClass() },
        label(R.string.sysinfo_field_jvm_version) to safe { sanitize(System.getProperty("java.vm.version")) },
        label(R.string.sysinfo_field_play_services) to safe { playServicesVersion() },
        label(R.string.sysinfo_field_vulkan) to safe { vulkanSupport() },
    )

    fun extraAppFields(): List<Pair<String, String>> = listOf(
        label(R.string.sysinfo_field_package_name) to safe { context.packageName },
        label(R.string.sysinfo_field_sdk_target_min) to safe { targetAndMinSdk() },
        label(R.string.sysinfo_field_standby_bucket) to safe { standbyBucket() },
        label(R.string.sysinfo_field_last_exit_reason) to safe { lastExitReason() },
        label(R.string.sysinfo_field_app_storage_size) to safe { appStorageSizes() },
    )

    fun extraHardwareFields(): List<Pair<String, String>> = listOf(
        label(R.string.sysinfo_field_cpu_frequencies) to safe { cpuFrequencies() },
        label(R.string.sysinfo_field_thermal_status) to safe { thermalStatus() },
        label(R.string.sysinfo_field_thermal_headroom) to safe { thermalHeadroom() },
        label(R.string.sysinfo_field_hw_features) to safe { hardwareFeatures() },
    )

    fun extraBatteryFields(details: BatteryDetails?, unavailable: String): List<Pair<String, String>> {
        val currentAvg = details?.averageCurrentMicroamps?.let {
            context.getString(
                R.string.sysinfo_unit_milliamps,
                String.format(Locale.getDefault(), "%.1f", it / MICROAMPS_PER_MILLIAMP),
            )
        } ?: unavailable
        val chargeCounter = details?.chargeCounterMilliampHours?.let {
            context.getString(R.string.sysinfo_unit_milliamp_hours, it.toString())
        } ?: unavailable
        val cycles = details?.cycleCount?.toString() ?: unavailable
        val policy = details?.chargingPolicy ?: unavailable
        return listOf(
            label(R.string.sysinfo_field_battery_current_avg) to currentAvg,
            label(R.string.sysinfo_field_battery_charge_counter) to chargeCounter,
            label(R.string.sysinfo_field_battery_cycles) to cycles,
            label(R.string.sysinfo_field_battery_charging_policy) to policy,
        )
    }

    fun extraMemoryFields(): List<Pair<String, String>> = listOf(
        label(R.string.sysinfo_field_ram_used) to safe { ramUsedAndPercent() },
        label(R.string.sysinfo_field_ram_threshold) to safe { ramThresholdAndLowFlag() },
        label(R.string.sysinfo_field_swap_zram) to safe { swapFromProcMeminfo() },
        label(R.string.sysinfo_field_jvm_heap_used) to safe { jvmHeapUsage() },
        label(R.string.sysinfo_field_native_heap) to safe { formatMegabytes(Debug.getNativeHeapAllocatedSize()) },
        label(R.string.sysinfo_field_memory_class) to safe { memoryClassSummary() },
    )

    fun extraStorageFields(): List<Pair<String, String>> = listOf(
        label(R.string.sysinfo_field_storage_used) to safe { externalStorageUsedAndPercent() },
        label(R.string.sysinfo_field_storage_data_partition) to safe { dataPartitionSummary() },
        label(R.string.sysinfo_field_storage_volumes) to safe { storageVolumesSummary() },
        label(R.string.sysinfo_field_storage_encryption) to safe { fileEncryptionStatus() },
    )

    fun extraNetworkFields(): List<Pair<String, String>> = listOf(
        label(R.string.sysinfo_field_net_ipv6) to safe { localIpv6Addresses() },
        label(R.string.sysinfo_field_net_bandwidth) to safe { linkBandwidth() },
        label(R.string.sysinfo_field_net_validated) to safe { validatedAndPortal() },
        label(R.string.sysinfo_field_net_dns) to safe { dnsSummary() },
        label(R.string.sysinfo_field_net_wifi_details) to safe { wifiLinkSummary() },
        label(R.string.sysinfo_field_net_wifi_capabilities) to safe { wifiRadioCapabilities() },
        label(R.string.sysinfo_field_net_bt_nfc) to safe { bluetoothAndNfcState() },
    )

    fun extraDisplayFields(display: Display, metrics: DisplayMetrics): List<Pair<String, String>> = listOf(
        label(R.string.sysinfo_field_display_diagonal) to safe { physicalDiagonal(metrics) },
        label(R.string.sysinfo_field_refresh_rate_range) to safe { refreshRateRange(display) },
        label(R.string.sysinfo_field_hdr_types) to safe { hdrTypesAndLuminance(display) },
        label(R.string.sysinfo_field_display_cutout) to safe { cutoutSummary(display) },
        label(R.string.sysinfo_field_brightness) to safe { brightnessSummary() },
        label(R.string.sysinfo_field_screen_timeout) to safe { screenTimeoutSummary() },
        label(R.string.sysinfo_field_navigation_mode) to safe { navigationMode() },
    )

    fun extraLocaleFields(): List<Pair<String, String>> = listOf(
        label(R.string.sysinfo_field_first_day_of_week) to safe { firstDayOfWeek() },
        label(R.string.sysinfo_field_measurement_system) to safe { measurementSystem() },
    )

    fun extraTimeFields(): List<Pair<String, String>> = listOf(
        label(R.string.sysinfo_field_uptime) to safe { formatUptime(SystemClock.elapsedRealtime()) },
        label(R.string.sysinfo_field_awake_deep_sleep) to safe { awakeAndDeepSleep() },
        label(R.string.sysinfo_field_auto_time) to safe { autoTimeAndZone() },
    )

    fun extraSystemFields(): List<Pair<String, String>> = listOf(
        label(R.string.sysinfo_field_webview) to safe { webViewSummary() },
        label(R.string.sysinfo_field_accessibility) to safe { accessibilitySummary() },
        label(R.string.sysinfo_field_animation_scales) to safe { animationScales() },
        label(R.string.sysinfo_field_dev_adb) to safe { devOptionsAndAdb() },
    )

    private fun skuInfo(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return unknown
        val parts = listOfNotNull(
            Build.SKU.takeIf { it.isNotBlank() && it != RAW_UNKNOWN },
            Build.ODM_SKU.takeIf { it.isNotBlank() && it != RAW_UNKNOWN && it != Build.SKU },
        )
        return if (parts.isEmpty()) unknown else parts.joinToString(" / ")
    }

    private fun formFactor(): String {
        val pm = context.packageManager
        val config = context.resources.configuration
        return when {
            pm.hasSystemFeature(PackageManager.FEATURE_WATCH) -> label(R.string.sysinfo_value_watch)
            pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION) ||
                pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) -> label(R.string.sysinfo_value_tv)
            pm.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE) -> label(R.string.sysinfo_value_automotive)
            pm.hasSystemFeature(PackageManager.FEATURE_PC) -> label(R.string.sysinfo_value_pc)
            config.smallestScreenWidthDp >= 600 -> label(R.string.sysinfo_value_tablet)
            else -> label(R.string.sysinfo_value_phone)
        }
    }

    private fun mediaPerformanceClass(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return unknown
        val mpc = Build.VERSION.MEDIA_PERFORMANCE_CLASS
        return if (mpc > 0) "API $mpc" else label(R.string.sysinfo_value_none)
    }

    private fun playServicesVersion(): String = try {
        val info = context.packageManager.getPackageInfoCompat("com.google.android.gms")
        sanitize(info.versionName)
    } catch (_: Exception) {
        label(R.string.sysinfo_value_not_installed)
    }

    private fun vulkanSupport(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return unknown
        val features = context.packageManager.systemAvailableFeatures
        val versionFeature = features.firstOrNull { it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION }
        val levelFeature = features.firstOrNull { it.name == PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL }
        if (versionFeature == null) return label(R.string.sysinfo_value_none)
        val v = versionFeature.version
        val major = v ushr 22
        val minor = (v ushr 12) and 0x3ff
        val patch = v and 0xfff
        val version = "$major.$minor.$patch"
        val level = levelFeature?.version ?: return version
        return context.getString(R.string.sysinfo_value_vulkan_level, version, level)
    }

    private fun targetAndMinSdk(): String {
        val appInfo = context.applicationInfo
        val min = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) appInfo.minSdkVersion.toString() else "?"
        return "${appInfo.targetSdkVersion} / $min"
    }

    private fun standbyBucket(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return unknown
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return unknown
        return when (usm.appStandbyBucket) {
            UsageStatsManager.STANDBY_BUCKET_ACTIVE -> label(R.string.sysinfo_value_bucket_active)
            UsageStatsManager.STANDBY_BUCKET_WORKING_SET -> label(R.string.sysinfo_value_bucket_working_set)
            UsageStatsManager.STANDBY_BUCKET_FREQUENT -> label(R.string.sysinfo_value_bucket_frequent)
            UsageStatsManager.STANDBY_BUCKET_RARE -> label(R.string.sysinfo_value_bucket_rare)
            UsageStatsManager.STANDBY_BUCKET_RESTRICTED -> label(R.string.sysinfo_value_bucket_restricted)
            else -> context.getString(R.string.sysinfo_value_bucket_other, usm.appStandbyBucket)
        }
    }

    private fun lastExitReason(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return unknown
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return unknown
        val exit = am.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull()
            ?: return label(R.string.sysinfo_value_none)
        return context.getString(R.string.sysinfo_value_exit_with_status, exitReasonName(exit.reason), exit.status)
    }

    private fun exitReasonName(reason: Int): String = when (reason) {
        1 -> label(R.string.sysinfo_value_exit_self)
        2 -> label(R.string.sysinfo_value_exit_signaled)
        3 -> label(R.string.sysinfo_value_exit_low_memory)
        4 -> label(R.string.sysinfo_value_exit_crash)
        5 -> label(R.string.sysinfo_value_exit_native_crash)
        6 -> "ANR"
        10 -> label(R.string.sysinfo_value_exit_user_requested)
        11 -> label(R.string.sysinfo_value_exit_user_stopped)
        else -> context.getString(R.string.sysinfo_value_exit_reason_code, reason)
    }

    private fun appStorageSizes(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ssm = context.getSystemService(Context.STORAGE_STATS_SERVICE) as? StorageStatsManager
            val stats = ssm?.queryStatsForUid(StorageManager.UUID_DEFAULT, Process.myUid())
            if (stats != null) {
                return "${formatMegabytes(stats.appBytes)} / " +
                    "${formatMegabytes(stats.dataBytes)} / " +
                    formatMegabytes(stats.cacheBytes)
            }
        }
        val apkBytes = runCatching { File(context.applicationInfo.sourceDir).length() }.getOrDefault(0L)
        return "${formatMegabytes(apkBytes)} / $unknown / $unknown"
    }

    private fun cpuFrequencies(): String {
        val cores = Runtime.getRuntime().availableProcessors()
        val ranges = (0 until cores).mapNotNull { core ->
            val base = "/sys/devices/system/cpu/cpu$core/cpufreq"
            val maxKhz = readLongFile("$base/cpuinfo_max_freq") ?: return@mapNotNull null
            val minKhz = readLongFile("$base/cpuinfo_min_freq") ?: 0L
            "${minKhz / 1000}-${maxKhz / 1000} MHz"
        }.distinct()
        return if (ranges.isEmpty()) unknown else ranges.joinToString(", ")
    }

    private fun readLongFile(path: String): Long? =
        runCatching { File(path).takeIf { it.canRead() }?.readText()?.trim()?.toLongOrNull() }.getOrNull()

    private fun thermalStatus(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return unknown
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return unknown
        return when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> label(R.string.sysinfo_value_thermal_none)
            PowerManager.THERMAL_STATUS_LIGHT -> label(R.string.sysinfo_value_thermal_light)
            PowerManager.THERMAL_STATUS_MODERATE -> label(R.string.sysinfo_value_thermal_moderate)
            PowerManager.THERMAL_STATUS_SEVERE -> label(R.string.sysinfo_value_thermal_severe)
            PowerManager.THERMAL_STATUS_CRITICAL -> label(R.string.sysinfo_value_thermal_critical)
            PowerManager.THERMAL_STATUS_EMERGENCY -> label(R.string.sysinfo_value_thermal_emergency)
            PowerManager.THERMAL_STATUS_SHUTDOWN -> label(R.string.sysinfo_value_thermal_shutdown)
            else -> unknown
        }
    }

    private fun thermalHeadroom(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return unknown
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return unknown
        val headroom = pm.getThermalHeadroom(0)
        return if (headroom.isNaN() || headroom <= 0f) unknown else String.format(Locale.getDefault(), "%.2f", headroom)
    }

    private fun hardwareFeatures(): String {
        val pm = context.packageManager
        val checks = listOf(
            "NFC" to PackageManager.FEATURE_NFC,
            "BLE" to PackageManager.FEATURE_BLUETOOTH_LE,
            "USB Host" to PackageManager.FEATURE_USB_HOST,
            "Wi-Fi Direct" to PackageManager.FEATURE_WIFI_DIRECT,
            label(R.string.sysinfo_value_feature_fingerprint) to PackageManager.FEATURE_FINGERPRINT,
            "UWB" to "android.hardware.uwb",
            "StrongBox" to "android.hardware.strongbox_keystore",
        )
        val supported = checks.mapNotNull { (label, feature) ->
            label.takeIf { pm.hasSystemFeature(feature) }
        }
        return if (supported.isEmpty()) label(R.string.sysinfo_value_none) else supported.joinToString(", ")
    }

    private fun ramUsedAndPercent(): String {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo().also(am::getMemoryInfo)
        val used = (info.totalMem - info.availMem).coerceAtLeast(0L)
        val pct = if (info.totalMem > 0L) used * 100L / info.totalMem else 0L
        return "${formatGigabytes(used)} ($pct%)"
    }

    private fun ramThresholdAndLowFlag(): String {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo().also(am::getMemoryInfo)
        val flag = if (info.lowMemory) {
            label(
                R.string.sysinfo_value_memory_low
            )
        } else {
            label(R.string.sysinfo_value_memory_normal)
        }
        return "${formatMegabytes(info.threshold)} ($flag)"
    }

    private fun swapFromProcMeminfo(): String {
        val lines = File("/proc/meminfo").takeIf { it.canRead() }?.readLines().orEmpty()
        val totalKb = parseMeminfoKb(lines, "SwapTotal:") ?: return unknown
        val freeKb = parseMeminfoKb(lines, "SwapFree:") ?: 0L
        if (totalKb <= 0L) return label(R.string.sysinfo_value_none)
        val usedKb = (totalKb - freeKb).coerceAtLeast(0L)
        return "${formatMegabytes(usedKb * 1024L)} / ${formatMegabytes(totalKb * 1024L)}"
    }

    private fun parseMeminfoKb(lines: List<String>, prefix: String): Long? =
        lines.firstOrNull { it.startsWith(prefix) }
            ?.removePrefix(prefix)
            ?.trim()
            ?.split(Regex("\\s+"))
            ?.firstOrNull()
            ?.toLongOrNull()

    private fun jvmHeapUsage(): String {
        val rt = Runtime.getRuntime()
        val used = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
        return "${formatMegabytes(used)} / ${formatMegabytes(rt.maxMemory())}"
    }

    private fun memoryClassSummary(): String {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val summary = context.getString(R.string.sysinfo_value_memory_class, am.memoryClass, am.largeMemoryClass)
        return if (am.isLowRamDevice) "$summary, ${label(R.string.sysinfo_value_low_ram_device)}" else summary
    }

    private fun externalStorageUsedAndPercent(): String {
        val stat = StatFs(Environment.getExternalStorageDirectory().absolutePath)
        val total = stat.blockCountLong * stat.blockSizeLong
        val avail = stat.availableBlocksLong * stat.blockSizeLong
        val used = (total - avail).coerceAtLeast(0L)
        val pct = if (total > 0L) used * 100L / total else 0L
        return "${formatGigabytes(used)} ($pct%)"
    }

    private fun dataPartitionSummary(): String {
        val stat = StatFs(Environment.getDataDirectory().absolutePath)
        val total = stat.blockCountLong * stat.blockSizeLong
        val avail = stat.availableBlocksLong * stat.blockSizeLong
        return context.getString(R.string.sysinfo_value_free_of, formatGigabytes(avail), formatGigabytes(total))
    }

    private fun storageVolumesSummary(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return unknown
        val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager ?: return unknown
        val volumes = sm.storageVolumes.map { vol ->
            val kind = when {
                vol.isPrimary -> label(R.string.sysinfo_value_volume_primary)
                vol.isRemovable -> label(R.string.sysinfo_value_volume_removable)
                else -> label(R.string.sysinfo_value_volume_other)
            }
            val state = if (vol.state == Environment.MEDIA_MOUNTED) {
                label(
                    R.string.sysinfo_value_volume_mounted
                )
            } else {
                vol.state
            }
            "$kind ($state)"
        }
        return if (volumes.isEmpty()) unknown else volumes.joinToString(", ")
    }

    private fun fileEncryptionStatus(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return unknown
        // The static StorageManager.isFileEncrypted() is not a public API; the public probe is the
        // instance isEncrypted(File), available since the same API 24 the guard above enforces.
        val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager ?: return unknown
        return yesNo(sm.isEncrypted(Environment.getDataDirectory()))
    }

    private fun localIpv6Addresses(): String {
        val addresses = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet6Address>()
            .mapNotNull { it.hostAddress?.substringBefore('%') }
            .distinct()
        return if (addresses.isEmpty()) label(R.string.sysinfo_value_none) else addresses.take(2).joinToString(", ")
    }

    private fun linkBandwidth(): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return unknown
        val network = cm.activeNetwork ?: return label(R.string.sysinfo_value_offline)
        val caps = cm.getNetworkCapabilities(network) ?: return unknown
        return "${caps.linkDownstreamBandwidthKbps} / ${caps.linkUpstreamBandwidthKbps} kbps"
    }

    private fun validatedAndPortal(): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return unknown
        val network = cm.activeNetwork ?: return label(R.string.sysinfo_value_offline)
        val caps = cm.getNetworkCapabilities(network) ?: return unknown
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val portal = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        return context.getString(R.string.sysinfo_value_validated_portal, yesNo(validated), yesNo(portal))
    }

    private fun dnsSummary(): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return unknown
        val network = cm.activeNetwork ?: return label(R.string.sysinfo_value_offline)
        val lp = cm.getLinkProperties(network) ?: return unknown
        val servers = lp.dnsServers.mapNotNull { it.hostAddress }.distinct()
        val privateDns = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            if (lp.isPrivateDnsActive) {
                val server = lp.privateDnsServerName ?: label(R.string.sysinfo_value_auto)
                context.getString(R.string.sysinfo_value_dns_private, server)
            } else {
                label(R.string.sysinfo_value_dns_standard)
            }
        } else {
            label(R.string.sysinfo_value_dns_standard)
        }
        val list = if (servers.isEmpty()) label(R.string.sysinfo_value_none) else servers.take(3).joinToString(", ")
        return "$list [$privateDns]"
    }

    @Suppress("DEPRECATION")
    private fun wifiLinkSummary(): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = cm?.activeNetwork?.let(cm::getNetworkCapabilities)
        val transportInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            caps?.transportInfo as? WifiInfo
        } else {
            null
        }
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val info = transportInfo ?: runCatching { wm?.connectionInfo }.getOrNull()
            ?: return label(R.string.sysinfo_value_na)
        val speed = info.linkSpeed
        val freq = info.frequency
        val rssi = info.rssi
        if (speed <= 0 && freq <= 0) return label(R.string.sysinfo_value_not_connected)
        return "$speed Mbps, $freq MHz ($rssi dBm)"
    }

    private fun wifiRadioCapabilities(): String {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return unknown
        val bands = mutableListOf<String>()
        if (wm.is5GHzBandSupported) bands += "5 GHz"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm.is6GHzBandSupported) bands += "6 GHz"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (wm.isWifiStandardSupported(ScanResult.WIFI_STANDARD_11AX)) bands += "Wi-Fi 6"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                wm.isWifiStandardSupported(ScanResult.WIFI_STANDARD_11BE)
            ) {
                bands += "Wi-Fi 7"
            }
        }
        return if (bands.isEmpty()) "2.4 GHz" else (listOf("2.4 GHz") + bands).joinToString(", ")
    }

    private fun bluetoothAndNfcState(): String {
        val pm = context.packageManager
        val btState = when {
            pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) -> label(R.string.sysinfo_value_supported_ble)
            pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH) -> label(R.string.sysinfo_value_supported)
            else -> label(R.string.sysinfo_value_na)
        }
        val nfc = (context.getSystemService(Context.NFC_SERVICE) as? NfcManager)?.defaultAdapter
        val nfcState = when (nfc?.isEnabled) {
            true -> label(R.string.sysinfo_value_on)
            false -> label(R.string.sysinfo_value_off)
            null -> label(R.string.sysinfo_value_na)
        }
        return "BT: $btState, NFC: $nfcState"
    }

    private fun physicalDiagonal(metrics: DisplayMetrics): String {
        if (metrics.xdpi <= 0f || metrics.ydpi <= 0f) return unknown
        val widthIn = metrics.widthPixels / metrics.xdpi.toDouble()
        val heightIn = metrics.heightPixels / metrics.ydpi.toDouble()
        val diag = hypot(widthIn, heightIn)
        return if (diag in 1.0..100.0) String.format(Locale.getDefault(), "%.2f in", diag) else unknown
    }

    private fun refreshRateRange(display: Display): String {
        val rates = display.supportedModes.map { it.refreshRate }
        val min = rates.minOrNull() ?: display.refreshRate
        val max = rates.maxOrNull() ?: display.refreshRate
        return String.format(Locale.getDefault(), "%.0f - %.0f Hz", min, max)
    }

    @Suppress("DEPRECATION")
    private fun hdrTypesAndLuminance(display: Display): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return unknown
        val caps = display.hdrCapabilities ?: return label(R.string.sysinfo_value_none)
        val types = caps.supportedHdrTypes?.map { hdrTypeName(it) }.orEmpty()
        if (types.isEmpty()) return label(R.string.sysinfo_value_none)
        val maxLum = String.format(Locale.getDefault(), "%.0f nits", caps.desiredMaxLuminance)
        return context.getString(R.string.sysinfo_value_hdr_max, types.joinToString(", "), maxLum)
    }

    private fun hdrTypeName(type: Int): String = when (type) {
        Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "Dolby Vision"
        Display.HdrCapabilities.HDR_TYPE_HDR10 -> "HDR10"
        Display.HdrCapabilities.HDR_TYPE_HLG -> "HLG"
        Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> "HDR10+"
        else -> "HDR($type)"
    }

    private fun cutoutSummary(display: Display): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return unknown
        val cutout = display.cutout ?: return label(R.string.sysinfo_value_none)
        return context.getString(R.string.sysinfo_value_rect_count, cutout.boundingRects.size)
    }

    private fun brightnessSummary(): String {
        val cr = context.contentResolver
        val level = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, -1)
        val mode = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, -1)
        val modeText = if (mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC) {
            label(R.string.sysinfo_value_auto)
        } else {
            label(R.string.sysinfo_value_manual)
        }
        return if (level >= 0) "$level / 255 ($modeText)" else modeText
    }

    private fun screenTimeoutSummary(): String {
        val ms = Settings.System.getLong(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, -1L)
        return if (ms > 0L) "${ms / 1000L} s" else unknown
    }

    private fun navigationMode(): String {
        val resId = context.resources.getIdentifier("config_navBarInteractionMode", "integer", "android")
        if (resId == 0) return unknown
        return when (context.resources.getInteger(resId)) {
            0 -> label(R.string.sysinfo_value_nav_three_button)
            1 -> label(R.string.sysinfo_value_nav_two_button)
            2 -> label(R.string.sysinfo_value_nav_gesture)
            else -> unknown
        }
    }

    private fun firstDayOfWeek(): String = when (Calendar.getInstance(Locale.getDefault()).firstDayOfWeek) {
        Calendar.MONDAY -> label(R.string.sysinfo_value_monday)
        Calendar.SUNDAY -> label(R.string.sysinfo_value_sunday)
        Calendar.SATURDAY -> label(R.string.sysinfo_value_saturday)
        else -> unknown
    }

    private fun measurementSystem(): String {
        val country = Locale.getDefault().country.uppercase(Locale.US)
        return when (country) {
            "US" -> label(R.string.sysinfo_value_units_us)
            "LR", "MM" -> label(R.string.sysinfo_value_units_imperial)
            else -> label(R.string.sysinfo_value_units_metric)
        }
    }

    private fun formatUptime(millis: Long): String {
        val days = TimeUnit.MILLISECONDS.toDays(millis)
        val hours = TimeUnit.MILLISECONDS.toHours(millis) % 24
        val mins = TimeUnit.MILLISECONDS.toMinutes(millis) % 60
        return context.getString(R.string.sysinfo_value_uptime, days, hours, mins)
    }

    private fun awakeAndDeepSleep(): String {
        val elapsed = SystemClock.elapsedRealtime().coerceAtLeast(1L)
        val awake = SystemClock.uptimeMillis().coerceAtLeast(0L)
        val sleep = (elapsed - awake).coerceAtLeast(0L)
        val sleepPct = sleep * 100L / elapsed
        return "${formatUptime(awake)} / ${formatUptime(sleep)} ($sleepPct%)"
    }

    private fun autoTimeAndZone(): String {
        val cr = context.contentResolver
        val autoTime = onOff(Settings.Global.getInt(cr, Settings.Global.AUTO_TIME, 0) == 1)
        val autoZone = onOff(Settings.Global.getInt(cr, Settings.Global.AUTO_TIME_ZONE, 0) == 1)
        return "$autoTime / $autoZone"
    }

    private fun webViewSummary(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return unknown
        val pkg = WebView.getCurrentWebViewPackage() ?: return label(R.string.sysinfo_value_none)
        return "${pkg.packageName} (${pkg.versionName})"
    }

    private fun accessibilitySummary(): String {
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager ?: return unknown
        return context.getString(
            R.string.sysinfo_value_accessibility,
            yesNo(am.isEnabled),
            yesNo(am.isTouchExplorationEnabled),
        )
    }

    private fun animationScales(): String {
        val cr = context.contentResolver
        val win = Settings.Global.getFloat(cr, Settings.Global.WINDOW_ANIMATION_SCALE, 1f)
        val trans = Settings.Global.getFloat(cr, Settings.Global.TRANSITION_ANIMATION_SCALE, 1f)
        val anim = Settings.Global.getFloat(cr, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        return String.format(Locale.getDefault(), "%.1fx / %.1fx / %.1fx", win, trans, anim)
    }

    private fun devOptionsAndAdb(): String {
        val cr = context.contentResolver
        val dev = onOff(Settings.Global.getInt(cr, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1)
        val adb = onOff(Settings.Global.getInt(cr, Settings.Global.ADB_ENABLED, 0) == 1)
        return "$dev / $adb"
    }

    private fun formatGigabytes(bytes: Long): String =
        String.format(Locale.getDefault(), "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))

    private fun formatMegabytes(bytes: Long): String =
        String.format(Locale.getDefault(), "%.1f MB", bytes / (1024.0 * 1024.0))

    private fun sanitize(value: String?): String = value?.takeIf { it.isNotBlank() && it != RAW_UNKNOWN } ?: unknown
    private fun yesNo(value: Boolean): String = label(
        if (value) R.string.sysinfo_value_yes else R.string.sysinfo_value_no
    )
    private fun onOff(value: Boolean): String = label(
        if (value) R.string.sysinfo_value_on else R.string.sysinfo_value_off
    )
    private fun label(@StringRes resId: Int): String = context.getString(resId)

    private inline fun safe(block: () -> String): String = try {
        block()
    } catch (e: Exception) {
        if (SystemInfoAccessClassifier.isExpectedAccessDenial(e)) {
            Timber.i("System info: platform field unavailable (${e.javaClass.simpleName})")
        } else {
            Timber.w(e, "System info: failed to read platform field")
        }
        unknown
    }

    private companion object {
        const val RAW_UNKNOWN = "unknown"
        const val MICROAMPS_PER_MILLIAMP = 1_000.0
    }
}
