package com.sza.fastmediasorter.wear.domain.tourist

import timber.log.Timber

/**
 * FMSAND-5669: the hiking snapshot as one stored string, in the format of [WearTripSnapshotCodec]. A
 * snapshot without a fix writes its fix fields empty. An unreadable string or another version decodes to
 * null, so the readings show "no position yet" rather than a guessed one.
 */
object WearHikingSnapshotCodec {

    const val CURRENT_VERSION = 1

    fun encode(snapshot: WearHikingSnapshot): String {
        val fix = snapshot.fix
        return listOf(
            CURRENT_VERSION.toString(),
            fix?.latitude?.toString().orEmpty(),
            fix?.longitude?.toString().orEmpty(),
            fix?.elevationMeters?.toString().orEmpty(),
            fix?.pressureHpa?.toString().orEmpty(),
            fix?.atMillis?.toString().orEmpty(),
            snapshot.pressureSamples.joinToString(RECORD_SEPARATOR, transform = ::encodeSample),
        ).joinToString(FIELD_SEPARATOR)
    }

    private fun encodeSample(sample: WearPressureSample): String =
        "${sample.atMillis}$PART_SEPARATOR${sample.hectopascals}"

    fun decode(raw: String?): WearHikingSnapshot? {
        val fields = raw?.split(FIELD_SEPARATOR)
        val readable = fields != null &&
            fields.size == FIELD_COUNT &&
            fields[FIELD_VERSION].toIntOrNull() == CURRENT_VERSION
        return if (!readable) null else runCatchingFormat { decodeFields(requireNotNull(fields)) }
    }

    private fun decodeFields(fields: List<String>): WearHikingSnapshot {
        val latitude = fields[FIELD_LATITUDE].takeIf { it.isNotEmpty() }?.toDouble()
        val longitude = fields[FIELD_LONGITUDE].takeIf { it.isNotEmpty() }?.toDouble()
        val fixAt = fields[FIELD_FIX_AT].takeIf { it.isNotEmpty() }?.toLong()
        val fix = if (latitude != null && longitude != null && fixAt != null) {
            WearHikingFix(
                latitude = latitude,
                longitude = longitude,
                elevationMeters = fields[FIELD_ELEVATION].takeIf { it.isNotEmpty() }?.toDouble(),
                pressureHpa = fields[FIELD_PRESSURE].takeIf { it.isNotEmpty() }?.toFloat(),
                atMillis = fixAt,
            )
        } else {
            null
        }
        val samples = fields[FIELD_SAMPLES].split(RECORD_SEPARATOR)
            .filter { it.isNotEmpty() }
            .map { record ->
                val parts = record.split(PART_SEPARATOR)
                require(parts.size == SAMPLE_PARTS)
                WearPressureSample(atMillis = parts[0].toLong(), hectopascals = parts[1].toFloat())
            }
        return WearHikingSnapshot(fix = fix, pressureSamples = samples)
    }

    private inline fun runCatchingFormat(block: () -> WearHikingSnapshot): WearHikingSnapshot? = try {
        block()
    } catch (e: IllegalArgumentException) {
        Timber.w(e, "Stored hiking snapshot is unreadable; starting without a position")
        null
    }

    private const val FIELD_SEPARATOR = "\u001F"
    private const val RECORD_SEPARATOR = "\u001E"
    private const val PART_SEPARATOR = ","
    private const val FIELD_COUNT = 7
    private const val SAMPLE_PARTS = 2
    private const val FIELD_VERSION = 0
    private const val FIELD_LATITUDE = 1
    private const val FIELD_LONGITUDE = 2
    private const val FIELD_ELEVATION = 3
    private const val FIELD_PRESSURE = 4
    private const val FIELD_FIX_AT = 5
    private const val FIELD_SAMPLES = 6
}
