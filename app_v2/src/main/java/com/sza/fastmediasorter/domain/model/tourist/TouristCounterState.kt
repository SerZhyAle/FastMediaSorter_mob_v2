package com.sza.fastmediasorter.domain.model.tourist

/**
 * S4184: the Tourist tally counter - the running count, the number a reset returns to, and the finished
 * counts kept as dated history.
 *
 * [sessionStartedAtMillis] is null until the first change after a reset, so a reset with nothing counted
 * archives nothing and the history holds only counts the user actually made.
 */
data class TouristCounterState(
    val value: Long = 0L,
    val startValue: Long = 0L,
    val sessionStartedAtMillis: Long? = null,
    val extraStepsVisible: Boolean = false,
    val history: List<TouristCounterRecord> = emptyList(),
) {

    /** False when a reset would change nothing, so the screen does not ask to confirm an empty operation. */
    val canReset: Boolean get() = value != startValue || sessionStartedAtMillis != null

    /** The count never goes below zero: -1 at zero is a no-op rather than a negative tally. */
    fun plus(delta: Long, nowMillis: Long): TouristCounterState {
        val next = (value + delta).coerceIn(0L, MAX_VALUE)
        if (next == value) return this
        return copy(value = next, sessionStartedAtMillis = sessionStartedAtMillis ?: nowMillis)
    }

    fun reset(nowMillis: Long): TouristCounterState {
        val started = sessionStartedAtMillis
        val archived = if (started != null) {
            (listOf(TouristCounterRecord(value, started, nowMillis)) + history).take(HISTORY_LIMIT)
        } else {
            history
        }
        return copy(value = startValue, sessionStartedAtMillis = null, history = archived)
    }

    /**
     * S4184/S5346: a new starting number also becomes the current count; any counted session in progress is
     * archived to [history] first, the same way [reset] archives it, so changing the starting number mid-count
     * never loses counts silently.
     */
    fun withStartValue(start: Long, nowMillis: Long): TouristCounterState {
        val clamped = start.coerceIn(0L, MAX_VALUE)
        val started = sessionStartedAtMillis
        val archived = if (started != null) {
            (listOf(TouristCounterRecord(value, started, nowMillis)) + history).take(HISTORY_LIMIT)
        } else {
            history
        }
        return copy(value = clamped, startValue = clamped, sessionStartedAtMillis = null, history = archived)
    }

    fun clearHistory(): TouristCounterState = copy(history = emptyList())

    companion object {
        const val HISTORY_LIMIT = 100

        /** Nine digits keep the count readable on the tile and safely inside the preferences encoding. */
        const val MAX_VALUE = 999_999_999L

        val EXTRA_STEPS: List<Long> = listOf(3L, 5L, 10L, 50L, 100L, 1000L)
    }
}

data class TouristCounterRecord(
    val value: Long,
    val startedAtMillis: Long,
    val endedAtMillis: Long,
)
