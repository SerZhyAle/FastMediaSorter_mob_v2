package com.sza.fastmediasorter.core.logging

import android.content.Context
import android.os.Build
import com.sza.core.diagnostics.DiagnosticEnvironmentFacts
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.core.security.PrivateDiagnosticValues
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import com.sza.core.diagnostics.DiagnosticArchive as CoreDiagnosticArchive

/**
 * Names the diagnostic archive and writes its environment summary (DIAGNOSTIC-REPORT 0.17 section 8 A, rule 2).
 *
 * Delegates formatting and validation to `com.sza.core:core-diagnostics` while keeping variant-specific
 * host facts and local export timestamp behavior in `app_v2`.
 */
object DiagnosticArchive {

    const val ENVIRONMENT_ENTRY = CoreDiagnosticArchive.ENVIRONMENT_ENTRY

    /** The fixed name every build before the pattern name wrote; a cache copy of it is deleted on export. */
    const val LEGACY_FILE_NAME = "fastmediasorter_logs.zip"

    internal const val PRODUCT = "FastMediaSorter"
    private const val UNKNOWN = "unknown"

    /** `<Product>-logs-<version>-yyyyMMdd-HHmmss.zip`; defaults to local time to preserve host naming. */
    fun fileName(
        versionName: String = BuildConfig.VERSION_NAME,
        now: Date = Date(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String = CoreDiagnosticArchive.fileName(
        product = PRODUCT,
        versionName = versionName,
        nowEpochMillis = now.time,
        timeZone = timeZone,
    )

    /** True for a name written by [fileName], so a stale archive in the cache can be found and removed. */
    fun isArchiveName(name: String): Boolean = CoreDiagnosticArchive.isArchiveName(name, PRODUCT)

    /** Collects variant-specific platform and build facts with zero user-authored content. */
    internal fun environmentFacts(context: Context, now: Date = Date()): DiagnosticEnvironmentFacts =
        DiagnosticEnvironmentFacts(
            appId = BuildConfig.APPLICATION_ID,
            appVersion = BuildConfig.VERSION_NAME,
            appBuild = BuildConfig.VERSION_CODE.toString(),
            edition = BuildConfig.FLAVOR.ifEmpty { UNKNOWN },
            buildType = BuildConfig.BUILD_TYPE,
            os = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            arch = Build.SUPPORTED_ABIS.firstOrNull() ?: UNKNOWN,
            dpiScale = context.resources.displayMetrics.density.toDouble(),
            locale = Locale.getDefault().toLanguageTag(),
            generatedUtc = CoreDiagnosticArchive.formatUtcTimestamp(now.time),
        )

    /** `KEY=value` lines, greppable, ending with a newline; `schema_version` is the contract's version key. */
    fun environmentSummary(context: Context, now: Date = Date()): String =
        CoreDiagnosticArchive.environmentSummary(
            facts = environmentFacts(context, now),
            privateValues = PrivateDiagnosticValues.asCoreValues(),
        )
}
