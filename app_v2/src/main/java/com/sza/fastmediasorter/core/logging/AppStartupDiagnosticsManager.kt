package com.sza.fastmediasorter.core.logging

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.StrictMode
import android.util.DisplayMetrics
import androidx.core.os.ConfigurationCompat
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.core.debug.StrictModeReportingCanary
import com.sza.fastmediasorter.core.debug.StrictModeViolationFilter
import com.sza.fastmediasorter.core.debug.StrictModeViolationReport
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.SensitiveSetting
import timber.log.Timber
import java.lang.reflect.Modifier
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.lang.reflect.Field as ReflectedField

/**
 * Startup diagnostics extracted from [com.sza.fastmediasorter.FastMediaSorterApp]: debug StrictMode
 * policy wiring, device/environment startup banner, and non-default [AppSettings] reflection dump.
 */
object AppStartupDiagnosticsManager {

    private const val ENABLE_DEBUG_STRICT_MODE = true
    private const val SETTINGS_HASH_INITIAL = 17
    private const val SETTINGS_HASH_MULTIPLIER = 31
    private const val BYTES_PER_MB = 1024L * 1024L
    private const val BYTES_PER_GB = 1024L * 1024L * 1024L

    // Field-name fragments that mark a value as a credential / token.
    // Matched case-insensitively against lowercase AppSettings field names.
    // Extend (don't replace) when AppSettings gains a new credential-like field.
    private val SECRET_FIELD_HINTS = listOf(
        "password",
        "secret",
        "token",
        "apikey",
        "credential",
    )

    fun setupDebugStrictMode(context: Application) {
        if (!BuildConfig.DEBUG || !ENABLE_DEBUG_STRICT_MODE) return

        // Configure StrictMode to detect issues while allowing necessary startup operations
        // Note: Early initialization (attachBaseContext, onCreate) wrapped in StrictModeHelper
        val threadPolicy = StrictMode.ThreadPolicy.Builder()
            .detectDiskReads()
            .detectDiskWrites()
            .detectNetwork()
        val canary = StrictModeReportingCanary()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // S2670: report violations through Timber so the platform's own (Samsung's Toast/Knox
            // disk reads, attributed to this app by Binder propagation) can be dropped before they
            // bury this app's. The listener runs on its own thread, which carries no policy, so
            // logging a violation cannot trigger another one.
            threadPolicy.penaltyListener(Executors.newSingleThreadExecutor()) { violation ->
                if (!canary.consume(violation) && !StrictModeViolationFilter.isPlatformNoise(violation)) {
                    logStrictModeViolation(violation)
                }
            }
        } else {
            // Below API 28 there is no listener to filter with; log everything rather than nothing.
            // penaltyLog() over penaltyDeath() keeps development going while real issues surface.
            threadPolicy.penaltyLog()
        }

        val builtThreadPolicy = threadPolicy.build()
        StrictMode.setThreadPolicy(builtThreadPolicy)
        // Below API 28 no listener exists to deliver the canary, so it would always read as silent.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            canary.arm(context, builtThreadPolicy)
        }

        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder()
                .detectLeakedClosableObjects()
                .detectLeakedSqlLiteObjects()
                .penaltyLog()
                .build(),
        )
    }

    /**
     * S3129: the session file keeps a WARN to one line and drops the stack, so the call site goes into
     * the message. The throwable rides along on the first occurrence only, giving logcat one full stack
     * per site instead of one per touch.
     */
    private fun logStrictModeViolation(violation: Throwable) {
        val kind = violation.javaClass.simpleName
        val site = StrictModeViolationReport.describeSite(violation)
        val occurrence = StrictModeViolationReport.occurrence("$kind $site") ?: return
        val message = "StrictMode $kind $site (x$occurrence)"
        if (occurrence == 1) {
            Timber.w(violation, message)
        } else {
            Timber.w(message)
        }
    }

    fun logAppStartupInfo(context: Context) {
        val sb = StringBuilder()
        sb.append("Startup info:\n==========================================\n")
        sb.append("   FAST MEDIA SORTER V2 - STARTUP INFO\n")
        sb.append("==========================================\n")

        // App Info
        appendLine(sb, "Version Name", BuildConfig.VERSION_NAME)
        appendLine(sb, "Version Code", BuildConfig.VERSION_CODE)
        appendLine(sb, "App ID", BuildConfig.APPLICATION_ID)
        appendLine(sb, "Build Type", BuildConfig.BUILD_TYPE)
        appendLine(sb, "Flavor", BuildConfig.FLAVOR)
        appendLine(sb, "Git Hash", BuildConfig.GIT_HASH)

        // Android & Device Info
        sb.append("------------------------------------------\n")
        appendLine(sb, "Android Version", Build.VERSION.RELEASE)
        appendLine(sb, "SDK / API Level", Build.VERSION.SDK_INT)
        appendLine(sb, "Security Patch", Build.VERSION.SECURITY_PATCH)
        appendLine(sb, "Manufacturer", Build.MANUFACTURER)
        appendLine(sb, "Brand", Build.BRAND)
        appendLine(sb, "Model", Build.MODEL)
        appendLine(sb, "Device", Build.DEVICE)
        appendLine(sb, "Product", Build.PRODUCT)
        appendLine(sb, "Hardware", Build.HARDWARE)
        appendLine(sb, "Board", Build.BOARD)
        appendLine(sb, "Supported ABIs", Build.SUPPORTED_ABIS.joinToString())
        appendLine(sb, "Fingerprint", Build.FINGERPRINT)

        appendScreenMemoryStorageInfo(context, sb)

        // CPU Info
        sb.append("------------------------------------------\n")
        appendLine(sb, "CPU Cores", Runtime.getRuntime().availableProcessors())

        // Locale & Timezone
        sb.append("------------------------------------------\n")
        val currentLocale = ConfigurationCompat.getLocales(context.resources.configuration)[0]
            ?: Locale.getDefault()
        appendLine(sb, "System Locale", currentLocale.toLanguageTag())
        appendLine(sb, "Timezone", TimeZone.getDefault().id)
        sb.append("==========================================")

        Timber.i(sb.toString())
    }

    private fun appendScreenMemoryStorageInfo(context: Context, sb: StringBuilder) {
        sb.append("------------------------------------------\n")
        val dm = context.resources.displayMetrics
        sb.append(
            String.format(Locale.US, "%-20s: %d x %d px\n", "Screen Resolution", dm.widthPixels, dm.heightPixels),
        )
        sb.append(String.format(Locale.US, "%-20s: %.1f\n", "Density", dm.density))
        sb.append(String.format(Locale.US, "%-20s: %d dpi\n", "DPI", dm.densityDpi))
        sb.append(
            String.format(
                Locale.US,
                "%-20s: %.1f x %.1f dp\n",
                "Screen (dp)",
                dm.widthPixels / dm.density,
                dm.heightPixels / dm.density,
            ),
        )
        appendLine(sb, "Density Bucket", densityBucket(dm.densityDpi))

        sb.append("------------------------------------------\n")
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memInfo)
        appendLine(sb, "Total RAM", "${memInfo.totalMem / BYTES_PER_MB} MB")
        appendLine(sb, "Available RAM", "${memInfo.availMem / BYTES_PER_MB} MB")
        appendLine(sb, "Low Memory", if (memInfo.lowMemory) "YES" else "no")
        val rt = Runtime.getRuntime()
        appendLine(sb, "Heap Max", "${rt.maxMemory() / BYTES_PER_MB} MB")
        appendLine(sb, "Heap Total", "${rt.totalMemory() / BYTES_PER_MB} MB")
        appendLine(sb, "Heap Free", "${rt.freeMemory() / BYTES_PER_MB} MB")
        appendLine(sb, "Memory Class", activityManager.memoryClass)
        appendLine(sb, "Large Memory Class", activityManager.largeMemoryClass)

        sb.append("------------------------------------------\n")
        val stat = StatFs(Environment.getDataDirectory().path)
        val internalTotalGb = (stat.blockSizeLong * stat.blockCountLong) / BYTES_PER_GB
        val internalFreeGb = (stat.blockSizeLong * stat.availableBlocksLong) / BYTES_PER_GB
        appendLine(sb, "Internal Total", "$internalTotalGb GB")
        appendLine(sb, "Internal Free", "$internalFreeGb GB")
    }

    private fun densityBucket(dpi: Int): String = when {
        dpi <= DisplayMetrics.DENSITY_LOW -> "ldpi"
        dpi <= DisplayMetrics.DENSITY_MEDIUM -> "mdpi"
        dpi <= DisplayMetrics.DENSITY_HIGH -> "hdpi"
        dpi <= DisplayMetrics.DENSITY_XHIGH -> "xhdpi"
        dpi <= DisplayMetrics.DENSITY_XXHIGH -> "xxhdpi"
        else -> "xxxhdpi"
    }

    private fun appendLine(sb: StringBuilder, label: String, value: Any?) {
        sb.append(String.format(Locale.US, "%-20s: %s\n", label, value))
    }

    fun logSettingsInfo(settings: AppSettings, forceFullDump: Boolean = false) {
        val sb = StringBuilder()
        sb.append("Settings dump:\n==========================================\n")
        sb.append("   FAST MEDIA SORTER V2 - SETTINGS DUMP")
        if (!forceFullDump) sb.append(" (NON-DEFAULT)")
        sb.append("\n==========================================\n")
        sb.append(String.format(Locale.US, "%-36s: %s\n", "Flavor", BuildConfig.FLAVOR))
        sb.append(String.format(Locale.US, "%-36s: %s\n", "Build type", BuildConfig.BUILD_TYPE))
        sb.append("------------------------------------------\n")

        // S4387: print only settings differing from AppSettings defaults on startup.
        // Java reflection avoids the kotlin-reflect runtime (not on classpath).
        val defaultSettings = AppSettings()
        var totalCount = 0
        var diffCount = 0
        var hash = SETTINGS_HASH_INITIAL
        try {
            for (field in settings.javaClass.declaredFields) {
                if (field.isSynthetic || Modifier.isStatic(field.modifiers)) continue
                field.isAccessible = true
                totalCount++
                val raw: Any? = field.get(settings)
                val defaultRaw: Any? = field.get(defaultSettings)
                hash = SETTINGS_HASH_MULTIPLIER * hash + (raw?.hashCode() ?: 0)
                if (raw != defaultRaw || forceFullDump) {
                    diffCount++
                    sb.append(String.format(Locale.US, "%-36s: %s\n", field.name, formatSettingValue(field, raw)))
                }
            }
        } catch (e: ReflectiveOperationException) {
            sb.append("[reflection failed: ").append(e.javaClass.simpleName)
                .append(": ").append(e.message).append("]\n")
        } catch (e: SecurityException) {
            sb.append("[reflection failed: ").append(e.javaClass.simpleName)
                .append(": ").append(e.message).append("]\n")
        }

        val hexHash = String.format(Locale.US, "%08x", hash)
        if (!forceFullDump) {
            val omitted = totalCount - diffCount
            val summary = if (diffCount == 0) {
                String.format(Locale.US, "All %d settings match defaults (hash: %s)\n", totalCount, hexHash)
            } else {
                "------------------------------------------\n" + String.format(
                    Locale.US,
                    "%d of %d settings differ from defaults (%d default settings omitted, hash: %s)\n",
                    diffCount,
                    totalCount,
                    omitted,
                    hexHash,
                )
            }
            sb.append(summary)
        }
        sb.append("==========================================")
        Timber.i(sb.toString())
    }

    /**
     * Renders one AppSettings value for the dump. Masks credential-like fields by field-name pattern
     * and by [SensitiveSetting] presence (rename-proof under R8, S1254).
     */
    internal fun formatSettingValue(field: ReflectedField, value: Any?): String {
        val nameLower = field.name.lowercase(Locale.US)
        val isSecret = field.isAnnotationPresent(SensitiveSetting::class.java) ||
            SECRET_FIELD_HINTS.any { it in nameLower }
        return if (isSecret) {
            when (value) {
                null -> "<null>"
                is CharSequence -> if (value.isEmpty()) "<empty>" else "<set>"
                else -> "<set>"
            }
        } else {
            when (value) {
                null -> "null"
                is CharSequence -> if (value.isEmpty()) "<empty>" else value.toString()
                else -> value.toString()
            }
        }
    }
}
