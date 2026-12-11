package com.sza.fastmediasorter.domain.lyrics

/**
 * Line-timed lyrics, as read from an LRC file. [lines] are sorted by [Line.timeMs]; word-level
 * timing is not kept, the binding is per line.
 */
data class SyncedLyrics(
    val title: String?,
    val artist: String?,
    val lines: List<Line>,
) {

    data class Line(val timeMs: Long, val text: String)

    /** Index of the line playing at [positionMs], or -1 before the first stamp. */
    fun lineIndexAt(positionMs: Long): Int {
        var low = 0
        var high = lines.size - 1
        var found = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (lines[mid].timeMs <= positionMs) {
                found = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return found
    }
}
