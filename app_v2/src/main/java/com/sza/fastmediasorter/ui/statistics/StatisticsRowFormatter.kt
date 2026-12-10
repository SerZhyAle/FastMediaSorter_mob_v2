package com.sza.fastmediasorter.ui.statistics

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.UnitSystemEntryPoint
import com.sza.fastmediasorter.core.util.formatFileSize
import com.sza.fastmediasorter.domain.model.Quantity
import com.sza.fastmediasorter.domain.stats.MediaActionCounts
import com.sza.fastmediasorter.domain.stats.StatsMediaType
import dagger.hilt.android.EntryPointAccessors
import java.math.BigInteger
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Pure presentation formatter for the statistics dashboard (S0473 Phase 04).
 *
 * Maps raw `Long` metric values to display strings: grouped counts, human-readable byte sizes
 * (delegated to the shared [formatFileSize] - no duplicated size table), and `h m` / `m s`
 * durations. Distribution percentages are derived from [MediaActionCounts]. [Context] resolves the
 * unit string resources and the measurement system that decides date order (S2795); numeric grouping
 * follows [Locale.getDefault] to match [formatFileSize] and stay API-23-safe on the legacy flavor.
 * No business logic here.
 */
object StatisticsRowFormatter {

    // S2795: this object is not in the injection graph, so it resolves the seam the way the project's
    // other out-of-graph formatters do. The application-scoped singletons behind it are safe to hold;
    // the system itself is read per call, so a switched setting shows on the next bind.
    @Volatile
    private var cachedSeam: UnitSystemEntryPoint? = null

    private fun seam(context: Context): UnitSystemEntryPoint = cachedSeam ?: EntryPointAccessors
        .fromApplication(context.applicationContext, UnitSystemEntryPoint::class.java)
        .also { cachedSeam = it }

    /** Locale-grouped integer, e.g. 1 248 / 1,248 depending on the device locale. */
    fun formatCount(value: Long): String =
        String.format(Locale.getDefault(), "%,d", value)

    /** Human-readable size via the shared project formatter (KB/MB/GB or exact bytes for small files). */
    fun formatBytes(context: Context, value: Long): String = formatFileSize(context, value)

    /**
     * Compact duration. Above an hour -> "Hh Mm" (e.g. "12h 30m"); above a minute -> "Mm Ss"
     * (e.g. "4m 5s", or "4m" on the exact minute); below -> "Ss", so zero renders "0s" rather than
     * an empty cell.
     */
    fun formatDuration(context: Context, millis: Long): String {
        val totalSeconds = TimeUnit.MILLISECONDS.toSeconds(millis)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        fun part(value: Long, unitRes: Int): String =
            String.format(Locale.getDefault(), "%d%s", value, context.getString(unitRes))
        return when {
            hours > 0 -> part(hours, R.string.statistics_unit_hours_short) + " " +
                part(minutes, R.string.statistics_unit_minutes_short)
            minutes == 0L -> part(seconds, R.string.statistics_unit_seconds_short)
            seconds == 0L -> part(minutes, R.string.statistics_unit_minutes_short)
            else -> part(minutes, R.string.statistics_unit_minutes_short) + " " +
                part(seconds, R.string.statistics_unit_seconds_short)
        }
    }

    /**
     * The always-on first-launch marker, in the field order the user's measurement system sets (S2795).
     * A locale-derived order would put this date in a different shape from the same date in a file row.
     */
    fun formatDate(context: Context, epochMs: Long): String {
        val entryPoint = seam(context)
        return entryPoint.quantityFormatter()
            .format(Quantity.Date(epochMs), entryPoint.unitSystemProvider().value)
    }

    private const val PERCENT_MAX = 100
    private val PERCENT_SCALE_BIG: BigInteger = BigInteger.valueOf(PERCENT_MAX.toLong())

    /**
     * Per-type processed-file totals for the distribution bar. Each entry's weight is
     * copied + moved + deleted; integer percentages use largest-remainder (Hamilton) apportionment
     * so every non-empty distribution sums to 100 %. Zero-weight types are dropped.
     */
    fun buildDistribution(byType: Map<StatsMediaType, MediaActionCounts>): List<DistributionSlice> {
        val weights = byType.mapValues { (_, counts) -> counts.copied + counts.moved + counts.deleted }
            .filterValues { it > 0L }
        val total = weights.values.sum()
        if (total <= 0L) return emptyList()
        val activeTypes = StatsMediaType.entries.filter { weights.containsKey(it) }
        val totalBig = BigInteger.valueOf(total)
        val floors = IntArray(activeTypes.size)
        val remainders = Array(activeTypes.size) { BigInteger.ZERO }
        for (index in activeTypes.indices) {
            val scaled = BigInteger.valueOf(weights.getValue(activeTypes[index])).multiply(PERCENT_SCALE_BIG)
            val (quotient, remainder) = scaled.divideAndRemainder(totalBig)
            floors[index] = quotient.toInt()
            remainders[index] = remainder
        }
        val remaining = (PERCENT_MAX - floors.sum()).coerceIn(0, activeTypes.size)
        val boostOrder = activeTypes.indices.sortedWith(
            compareByDescending<Int> { remainders[it] }
                .thenByDescending { weights.getValue(activeTypes[it]) }
                .thenBy { it }
        )
        for (i in 0 until remaining) {
            floors[boostOrder[i]] += 1
        }
        return activeTypes.mapIndexed { index, type ->
            DistributionSlice(
                type = type,
                value = weights.getValue(type),
                percent = floors[index].coerceIn(0, PERCENT_MAX),
            )
        }
    }
}

/** One segment of the type-distribution bar: which media type, its raw weight and rounded share. */
data class DistributionSlice(
    val type: StatsMediaType,
    val value: Long,
    val percent: Int,
)
