package com.sza.fastmediasorter.ui.common.widget.dimclock

import com.sza.fastmediasorter.core.util.ElapsedClock
import com.sza.fastmediasorter.core.util.SystemElapsedClock

/**
 * S3256: Pure timing logic provider for the dim clock overlay.
 *
 * Drives:
 * 1) Update cadence: 1 s if seconds are visible, 30 s otherwise (strategic §3.3).
 * 2) Burn-in shift offsets: periodic cycling to prevent OLED burn-in.
 * 3) Auto-fade opacity: drops to floor alpha after idle threshold, restored on user touch.
 *
 * Decoupled from Android views; idle and shift intervals are read from the monotonic [ElapsedClock]
 * (S1411 ADR-8), so a manual or network time change cannot move a fade already in flight.
 */
class DimClockTicker(
    private val clock: ElapsedClock = SystemElapsedClock
) {

    private var lastActivityTimeMs: Long = clock.nowMillis()
    private var lastBurnInShiftMs: Long = clock.nowMillis()
    private var burnInStep: Int = 0

    /**
     * Resolves tick cadence in milliseconds based on seconds visibility.
     */
    fun getCadenceMs(secondsVisible: Boolean): Long =
        if (secondsVisible) CADENCE_SECONDS_MS else CADENCE_NORMAL_MS

    /**
     * Delay until the next tick: the display cadence, cut short when the fade or the burn-in shift falls
     * due sooner, so the 30 s cadence never lands either one a whole tick late. Activity during the
     * sleep only moves the fade deadline later, so a pending delay never has to be restarted.
     */
    fun nextDelayMs(secondsVisible: Boolean, nowMs: Long = clock.nowMillis()): Long {
        val cadence = getCadenceMs(secondsVisible)
        return listOf(lastActivityTimeMs + FADE_DELAY_MS, lastBurnInShiftMs + BURN_IN_PERIOD_MS)
            .map { deadline -> deadline - nowMs }
            .filter { remaining -> remaining in 1 until cadence }
            .minOrNull() ?: cadence
    }

    /**
     * Notifies ticker that user interaction occurred, resetting auto-fade timer.
     */
    fun onUserActivity(nowMs: Long = clock.nowMillis()) {
        lastActivityTimeMs = nowMs
    }

    /**
     * Computes current alpha transparency based on elapsed idle time.
     */
    fun computeAutoFadeAlpha(nowMs: Long = clock.nowMillis()): Float {
        val idleTimeMs = nowMs - lastActivityTimeMs
        return if (idleTimeMs >= FADE_DELAY_MS) FADE_FLOOR_ALPHA else FULL_ALPHA
    }

    /**
     * Advances burn-in position cycle and returns pair of (offsetX, offsetY) in DP.
     */
    fun nextBurnInOffsetDp(): Pair<Float, Float> {
        burnInStep = (burnInStep + 1) % BURN_IN_POSITIONS.size
        return BURN_IN_POSITIONS[burnInStep]
    }

    /**
     * Returns current burn-in offset without advancing cycle.
     */
    fun currentBurnInOffsetDp(): Pair<Float, Float> = BURN_IN_POSITIONS[burnInStep]

    /**
     * Returns the offset to apply at [nowMs], advancing the cycle only once per [BURN_IN_PERIOD_MS]:
     * the view ticks at the display cadence, which is faster than the shift period.
     */
    fun updateBurnInOffset(nowMs: Long = clock.nowMillis()): Pair<Float, Float> {
        if (nowMs - lastBurnInShiftMs >= BURN_IN_PERIOD_MS) {
            lastBurnInShiftMs = nowMs
            nextBurnInOffsetDp()
        }
        return currentBurnInOffsetDp()
    }

    companion object {
        const val CADENCE_SECONDS_MS: Long = 1_000L
        const val CADENCE_NORMAL_MS: Long = 30_000L

        const val BURN_IN_PERIOD_MS: Long = 60_000L
        const val BURN_IN_AMPLITUDE_DP: Float = 4.0f

        const val FADE_DELAY_MS: Long = 60_000L
        const val FADE_FLOOR_ALPHA: Float = 0.2f
        const val FULL_ALPHA: Float = 1.0f

        private val BURN_IN_POSITIONS: List<Pair<Float, Float>> = listOf(
            Pair(0.0f, 0.0f),
            Pair(BURN_IN_AMPLITUDE_DP, 0.0f),
            Pair(BURN_IN_AMPLITUDE_DP, BURN_IN_AMPLITUDE_DP),
            Pair(0.0f, BURN_IN_AMPLITUDE_DP),
            Pair(-BURN_IN_AMPLITUDE_DP, BURN_IN_AMPLITUDE_DP),
            Pair(-BURN_IN_AMPLITUDE_DP, 0.0f),
            Pair(-BURN_IN_AMPLITUDE_DP, -BURN_IN_AMPLITUDE_DP),
            Pair(0.0f, -BURN_IN_AMPLITUDE_DP)
        )
    }
}
