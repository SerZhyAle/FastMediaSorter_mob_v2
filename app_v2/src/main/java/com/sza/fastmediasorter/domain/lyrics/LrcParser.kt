package com.sza.fastmediasorter.domain.lyrics

/**
 * Parses the LRC lyrics format: one or more `[mm:ss]`, `[mm:ss.xx]` or `[mm:ss.xxx]` stamps per line,
 * `[ti:]` / `[ar:]` / `[offset:]` tags, and enhanced word stamps `<mm:ss.xx>` that are dropped.
 */
object LrcParser {

    private val TIME_STAMP = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    private val TAG = Regex("""^\[([a-zA-Z]+):(.*)]$""")
    private val WORD_STAMP = Regex("""<\d{1,3}:\d{1,2}(?:[.:]\d{1,3})?>""")
    private const val BOM = '\uFEFF'
    private const val MS_PER_SECOND = 1000L
    private const val SECONDS_PER_MINUTE = 60L
    private const val CENTIS_DIGITS = 2
    private const val FRACTION_GROUP = 3
    private const val CENTIS_TO_MS = 10L
    private const val DECIS_TO_MS = 100L

    /** Null when the text holds no timed line. */
    fun parse(text: String): SyncedLyrics? {
        var title: String? = null
        var artist: String? = null
        var offsetMs = 0L
        val lines = mutableListOf<SyncedLyrics.Line>()
        text.removePrefix(BOM.toString()).lineSequence().forEach { raw ->
            val line = raw.trim()
            val stamps = leadingStamps(line)
            if (stamps.isEmpty()) {
                TAG.matchEntire(line)?.let { tag ->
                    val value = tag.groupValues[2].trim()
                    when (tag.groupValues[1].lowercase()) {
                        "ti" -> title = value.ifEmpty { null }
                        "ar" -> artist = value.ifEmpty { null }
                        "offset" -> offsetMs = value.toLongOrNull() ?: 0L
                    }
                }
            } else {
                val body = line.substring(stamps.last().range.last + 1)
                val clean = WORD_STAMP.replace(body, "").trim()
                stamps.forEach { lines += SyncedLyrics.Line(toMs(it), clean) }
            }
        }
        if (lines.isEmpty()) return null
        // A positive offset in LRC means the lyrics come sooner.
        val shifted = lines.map { it.copy(timeMs = (it.timeMs - offsetMs).coerceAtLeast(0L)) }
        return SyncedLyrics(title, artist, shifted.sortedBy { it.timeMs })
    }

    private fun leadingStamps(line: String): List<MatchResult> {
        val stamps = mutableListOf<MatchResult>()
        var index = 0
        while (true) {
            val match = TIME_STAMP.matchAt(line, index) ?: break
            stamps += match
            index = match.range.last + 1
        }
        return stamps
    }

    private fun toMs(match: MatchResult): Long {
        val minutes = match.groupValues[1].toLong()
        val seconds = match.groupValues[2].toLong()
        val fraction = match.groupValues[FRACTION_GROUP]
        val fractionMs = when {
            fraction.isEmpty() -> 0L
            fraction.length == 1 -> fraction.toLong() * DECIS_TO_MS
            fraction.length == CENTIS_DIGITS -> fraction.toLong() * CENTIS_TO_MS
            else -> fraction.toLong()
        }
        return (minutes * SECONDS_PER_MINUTE + seconds) * MS_PER_SECOND + fractionMs
    }
}
