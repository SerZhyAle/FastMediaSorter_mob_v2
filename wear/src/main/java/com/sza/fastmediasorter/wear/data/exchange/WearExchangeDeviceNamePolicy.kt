package com.sza.fastmediasorter.wear.data.exchange

import android.content.Context
import android.os.Build
import android.provider.Settings
import timber.log.Timber

/**
 * Default `deviceName` rules for Wear OS watch enrollments
 * (contract DEVICE-EXCHANGE 1.44 section 68 item JA, rules DN-1 and DN-2).
 */
object WearExchangeDeviceNamePolicy {

    /** Ceiling from DEVICE-EXCHANGE item AM. */
    const val MAX_LENGTH = 64

    /** Fixed, untranslated short program token for `fms-wear` (section 68 item JA, DN-1). */
    const val SHORT_PROGRAM_NAME = "FMS"

    /** Fallback host when neither `Settings.Global.DEVICE_NAME` nor `Build.MODEL` is usable (DN-1). */
    const val DEFAULT_WEAR_HOST = "Wear OS"

    private const val UNKNOWN_MODEL = "unknown"
    private val INTERNAL_WHITESPACE = Regex("\\s+")

    /** Computes the default `<host> (FMS)` name for this watch installation (DN-1, DN-2). */
    fun defaultDeviceName(context: Context): String {
        val settingName = readGlobalDeviceName(context)
        val host = resolveAndroidHost(settingName, Build.MODEL)
        return formatDefault(host, DEFAULT_WEAR_HOST, SHORT_PROGRAM_NAME)
    }

    /** Resolves `<host>` from `Settings.Global.DEVICE_NAME` when readable and non-empty, else `Build.MODEL`. */
    fun resolveAndroidHost(deviceNameSetting: String?, buildModel: String?): String? {
        val fromSetting = normalizeHost(deviceNameSetting)
        if (fromSetting != null) return fromSetting
        val fromModel = normalizeHost(buildModel)
        return fromModel?.takeUnless { it.equals(UNKNOWN_MODEL, ignoreCase = true) }
    }

    /**
     * Builds `<host> (<shortProgramName>)` within [MAX_LENGTH] characters, clipping only `<host>` while
     * preserving the trailing suffix and UTF-16 surrogate pairs, and avoiding a duplicate suffix (DN-1, DN-2).
     */
    fun formatDefault(
        rawHost: String?,
        fallbackHost: String = DEFAULT_WEAR_HOST,
        shortProgramName: String = SHORT_PROGRAM_NAME,
    ): String {
        val suffix = " ($shortProgramName)"
        val maxHostChars = (MAX_LENGTH - suffix.length).coerceAtLeast(0)
        val safeFallback = normalizeHost(fallbackHost) ?: DEFAULT_WEAR_HOST
        val initialHost = normalizeHost(rawHost) ?: safeFallback
        val stripped = stripTrailingSuffix(initialHost, suffix)
        val effectiveHost = stripped.ifEmpty { safeFallback }
        val clipped = clipUtf16Safe(effectiveHost, maxHostChars).trimEnd()
            .ifEmpty { clipUtf16Safe(safeFallback, maxHostChars).trimEnd() }
        return "$clipped$suffix"
    }

    /** Clips [text] to at most [maxChars] UTF-16 code units without splitting a surrogate pair (DN-2). */
    fun clipUtf16Safe(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        var end = maxChars
        if (Character.isHighSurrogate(text[end - 1])) {
            end -= 1
        }
        return text.substring(0, end)
    }

    private fun readGlobalDeviceName(context: Context): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            try {
                Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
            } catch (e: SecurityException) {
                Timber.w(e, "WearExchangeDeviceNamePolicy: Settings.Global.DEVICE_NAME unreadable")
                null
            }
        } else {
            null
        }

    private fun normalizeHost(raw: String?): String? {
        if (raw == null) return null
        val cleaned = stripControlChars(raw.replace(INTERNAL_WHITESPACE, " "))
            .replace(INTERNAL_WHITESPACE, " ")
            .trim()
        return cleaned.takeIf { it.isNotEmpty() }
    }

    private fun stripControlChars(text: String): String =
        buildString(text.length) {
            for (ch in text) {
                if (!Character.isISOControl(ch)) {
                    append(ch)
                }
            }
        }

    private fun stripTrailingSuffix(host: String, suffix: String): String {
        var current = host
        while (current.endsWith(suffix, ignoreCase = true)) {
            current = current.dropLast(suffix.length).trimEnd()
        }
        return current
    }
}
