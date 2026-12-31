package com.sza.fastmediasorter.ui.exchange.helpers

import android.content.Context
import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.UnitSystemEntryPoint
import com.sza.fastmediasorter.domain.model.Quantity
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import dagger.hilt.android.EntryPointAccessors
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.util.Locale

/** Remaining validity of an issued one-time pairing code evaluated at a point in time. */
sealed interface PairingCodeExpiry {
    data class ActiveMinutes(val minutesLeft: Int, val expiresAtMs: Long) : PairingCodeExpiry
    data class UnderMinute(val expiresAtMs: Long) : PairingCodeExpiry
    data class Expired(val expiresAtMs: Long) : PairingCodeExpiry
}

/** Calendar bucket for a device's local last-seen timestamp. */
enum class LastSeenBucket {
    TODAY,
    YESTERDAY,
    OTHER_DATE,
}

/** Extra hint attached to a device row so offline and duplicate-named entries can be told apart. */
data class DeviceDisambiguation(
    val isDuplicateName: Boolean,
    val lastSeenLabel: String?,
    val shortIdTag: String?,
) {
    val detailSuffix: String
        get() = listOfNotNull(lastSeenLabel, shortIdTag).joinToString(" ")
}

/**
 * Pure formatting and disambiguation helpers for exchange screens: local-zone pairing code countdown/expiry
 * and device list `lastSeen` / duplicate-name cues.
 */
object ExchangeTimeFormatter {

    private const val MILLIS_PER_MINUTE = 60_000L
    private const val TWELVE_HOURS_MS = 12L * 60L * MILLIS_PER_MINUTE
    private const val TICK_CUSHION_MS = 50L
    private const val MIN_SHORT_ID_LENGTH = 6
    private const val SHORT_HASH_LENGTH = 8
    private const val FALLBACK_DAYS_ONE = 1L

    // S2795: this object is not in the injection graph, so it resolves the format seam the way the
    // project's other out-of-graph surfaces do. The system itself is read per call, so a switched
    // setting shows on the next render.
    @Volatile
    private var cachedSeam: UnitSystemEntryPoint? = null

    /** Parses an RFC3339/ISO-8601 instant (`Z` or explicit offset) into epoch milliseconds, or null if invalid. */
    fun parseIsoInstantMs(raw: String?): Long? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return try {
            Instant.parse(text).toEpochMilli()
        } catch (_: DateTimeParseException) {
            try {
                OffsetDateTime.parse(text).toInstant().toEpochMilli()
            } catch (_: DateTimeParseException) {
                null
            }
        }
    }

    /**
     * Formats an RFC 3339 / ISO-8601 instant as a local date and time in the app's unit system.
     * Falls back to the trimmed input if it cannot be parsed, or null when [raw] is null or blank.
     */
    fun formatLocalDateTime(context: Context, raw: String?): String? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val epochMs = parseIsoInstantMs(text)
        return if (epochMs == null) {
            text
        } else {
            formatMoment(context, Quantity.DateTime(epochMs))
        }
    }

    /** Short distinguishing mark (`#<prefix>`) derived from an invitation's SHA-256 hash. */
    fun shortHashMark(hash: String?): String? {
        val trimmed = hash?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return "#${trimmed.take(SHORT_HASH_LENGTH)}"
    }

    fun classifyPairingExpiry(expiresAtMs: Long, nowMs: Long): PairingCodeExpiry {
        val remainingMs = expiresAtMs - nowMs
        return when {
            remainingMs <= 0L -> PairingCodeExpiry.Expired(expiresAtMs)
            remainingMs < MILLIS_PER_MINUTE -> PairingCodeExpiry.UnderMinute(expiresAtMs)
            else -> PairingCodeExpiry.ActiveMinutes((remainingMs / MILLIS_PER_MINUTE).toInt(), expiresAtMs)
        }
    }

    /**
     * Delay until the next visible countdown transition (minute drop or expiry), or null once expired.
     * Adds a small cushion so the wall clock has crossed the boundary when the callback runs.
     */
    fun nextPairingTickDelayMs(expiresAtMs: Long, nowMs: Long): Long? {
        val remainingMs = expiresAtMs - nowMs
        if (remainingMs <= 0L) return null
        val step = if (remainingMs < MILLIS_PER_MINUTE) {
            remainingMs
        } else {
            remainingMs % MILLIS_PER_MINUTE
        }
        return step + TICK_CUSHION_MS
    }

    fun classifyLastSeen(lastSeenMs: Long, nowMs: Long, zone: ZoneId): LastSeenBucket {
        val seenDate = Instant.ofEpochMilli(lastSeenMs).atZone(zone).toLocalDate()
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        return when (seenDate) {
            today -> LastSeenBucket.TODAY
            today.minusDays(FALLBACK_DAYS_ONE) -> LastSeenBucket.YESTERDAY
            else -> LastSeenBucket.OTHER_DATE
        }
    }

    fun formatPairingCode(
        context: Context,
        code: String,
        expiresAtMs: Long?,
        rawExpiresAt: String?,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        if (expiresAtMs == null) {
            return if (!rawExpiresAt.isNullOrBlank()) {
                context.getString(R.string.exchange_devices_pairing_code, code, rawExpiresAt)
            } else {
                context.getString(R.string.exchange_devices_pairing_code_no_expiry, code)
            }
        }
        val until = formatExpiryTimestamp(context, expiresAtMs, nowMs, zone)
        return when (val expiry = classifyPairingExpiry(expiresAtMs, nowMs)) {
            is PairingCodeExpiry.ActiveMinutes -> context.resources.getQuantityString(
                R.plurals.exchange_devices_pairing_code_minutes,
                expiry.minutesLeft,
                code,
                expiry.minutesLeft,
                until,
            )
            is PairingCodeExpiry.UnderMinute -> context.getString(
                R.string.exchange_devices_pairing_code_under_minute,
                code,
                until,
            )
            is PairingCodeExpiry.Expired -> context.getString(
                R.string.exchange_devices_pairing_code_expired,
                code,
                until,
            )
        }
    }

    @StringRes
    fun offlinePresenceResId(bucket: LastSeenBucket, supportsCommandV1: Boolean): Int =
        if (supportsCommandV1) {
            when (bucket) {
                LastSeenBucket.TODAY -> R.string.exchange_devices_offline_seen_today
                LastSeenBucket.YESTERDAY -> R.string.exchange_devices_offline_seen_yesterday
                LastSeenBucket.OTHER_DATE -> R.string.exchange_devices_offline_seen_date
            }
        } else {
            when (bucket) {
                LastSeenBucket.TODAY -> R.string.exchange_devices_seen_today
                LastSeenBucket.YESTERDAY -> R.string.exchange_devices_seen_yesterday
                LastSeenBucket.OTHER_DATE -> R.string.exchange_devices_seen_date
            }
        }

    fun formatOfflinePresence(
        context: Context,
        lastSeenMs: Long,
        supportsCommandV1: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val bucket = classifyLastSeen(lastSeenMs, nowMs, zone)
        val resId = offlinePresenceResId(bucket, supportsCommandV1)
        val time = formatMoment(context, Quantity.Instant(lastSeenMs))
        return if (bucket == LastSeenBucket.OTHER_DATE) {
            val date = formatMoment(context, Quantity.Date(lastSeenMs))
            context.getString(resId, date, time)
        } else {
            context.getString(resId, time)
        }
    }

    fun formatLastSeen(
        context: Context,
        lastSeenMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val time = formatMoment(context, Quantity.Instant(lastSeenMs))
        return when (classifyLastSeen(lastSeenMs, nowMs, zone)) {
            LastSeenBucket.TODAY -> context.getString(R.string.exchange_devices_last_seen_today, time)
            LastSeenBucket.YESTERDAY -> context.getString(R.string.exchange_devices_last_seen_yesterday, time)
            LastSeenBucket.OTHER_DATE -> {
                val date = formatMoment(context, Quantity.Date(lastSeenMs))
                context.getString(R.string.exchange_devices_last_seen_date, date, time)
            }
        }
    }

    /**
     * Computes distinguishing hints for each device row. Only offline devices carry `lastSeen`;
     * duplicate-named devices add a short `#id` tag whenever two rows with the same name would
     * otherwise render identically.
     */
    fun disambiguateDevices(
        devices: List<SftpRendezvousDevice>,
        ownDeviceId: String,
        formatSeen: (Long) -> String,
    ): Map<String, DeviceDisambiguation> {
        val nameCounts = devices
            .filterNot { it.deviceId == ownDeviceId }
            .groupingBy { normalizeName(it.deviceName) }
            .eachCount()

        val seenById = devices.associate { device ->
            val isDuplicate = device.deviceId != ownDeviceId &&
                (nameCounts[normalizeName(device.deviceName)] ?: 0) > 1
            // DEVICE-EXCHANGE 1.34 item HN: offline presence text reads lastSeen and never updatedAt.
            val seenMs = device.lastSeenMs?.takeIf { it > 0L }
            // An online device says so in its presence word; "last seen" beside it would contradict that.
            val label = if (seenMs != null && !device.isOnline) {
                formatSeen(seenMs)
            } else {
                null
            }
            device.deviceId to (isDuplicate to label)
        }

        val duplicateGroups = devices
            .filter { seenById[it.deviceId]?.first == true }
            .groupBy { normalizeName(it.deviceName) }

        val shortIdByDevice = mutableMapOf<String, String>()
        duplicateGroups.values.forEach { group ->
            val bySignature = group.groupBy { device ->
                DeviceVisualSignature(
                    product = device.product,
                    online = device.isOnline,
                    sharePaused = device.isSharePaused,
                    lastSeenLabel = seenById[device.deviceId]?.second,
                )
            }
            bySignature.values.filter { it.size > 1 }.forEach { colliding ->
                val prefixLen = uniquePrefixLength(colliding.map { it.deviceId })
                colliding.forEach { device ->
                    shortIdByDevice[device.deviceId] = "#${device.deviceId.take(prefixLen)}"
                }
            }
        }

        return devices.associate { device ->
            val (isDuplicate, label) = seenById[device.deviceId] ?: (false to null)
            device.deviceId to DeviceDisambiguation(
                isDuplicateName = isDuplicate,
                lastSeenLabel = label,
                shortIdTag = shortIdByDevice[device.deviceId],
            )
        }
    }

    private fun formatExpiryTimestamp(
        context: Context,
        expiresAtMs: Long,
        nowMs: Long,
        zone: ZoneId,
    ): String {
        val time = formatMoment(context, Quantity.Instant(expiresAtMs))
        val sameDay = Instant.ofEpochMilli(expiresAtMs).atZone(zone).toLocalDate() ==
            Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val delta = kotlin.math.abs(expiresAtMs - nowMs)
        return if (sameDay || delta <= TWELVE_HOURS_MS) {
            time
        } else {
            val date = formatMoment(context, Quantity.Date(expiresAtMs))
            "$date $time"
        }
    }

    private fun formatMoment(context: Context, moment: Quantity): String {
        val seam = cachedSeam ?: EntryPointAccessors
            .fromApplication(context.applicationContext, UnitSystemEntryPoint::class.java)
            .also { cachedSeam = it }
        return seam.quantityFormatter().format(moment, seam.unitSystemProvider().value)
    }

    private fun normalizeName(name: String): String = name.trim().lowercase(Locale.ROOT)

    private fun uniquePrefixLength(ids: List<String>): Int {
        val maxLen = ids.maxOfOrNull { it.length } ?: MIN_SHORT_ID_LENGTH
        var len = MIN_SHORT_ID_LENGTH
        while (len < maxLen && ids.map { it.take(len) }.distinct().size < ids.size) {
            len++
        }
        return len
    }

    private data class DeviceVisualSignature(
        val product: String,
        val online: Boolean,
        val sharePaused: Boolean,
        val lastSeenLabel: String?,
    )
}
