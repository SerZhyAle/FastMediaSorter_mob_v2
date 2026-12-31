package com.sza.fastmediasorter.data.remote.exchange

import android.os.SystemClock
import kotlinx.coroutines.delay

/**
 * Paces the keepalive of a DEVICE-EXCHANGE control stream (7.3) in real time.
 *
 * The server counts its window of three intervals in wall-clock time, while `System.nanoTime` and a coroutine
 * `delay` stand still whenever the CPU is suspended. A phone that sleeps through most of the window therefore sent
 * no keepalive and read its own silence as a few seconds, so the server dropped the stream and the reconnect woke
 * the radio again, about every 96 s for as long as the phone idled. [now] defaults to `elapsedRealtime`, which
 * keeps counting through deep sleep.
 */
internal class ExchangeKeepalivePacer(
    private val intervalMs: Long,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private val startedAt = now()

    @Volatile
    private var heardAt = startedAt

    @Volatile
    private var sentAt = startedAt

    /** Set before [pace] returns, so the read failure after the caller closes the stream is not blamed on the net. */
    @Volatile
    var ended = false
        private set

    /** Any frame from the server counts, not only the answer to a keepalive. */
    fun heard() {
        heardAt = now()
    }

    fun silentForMs(): Long = now() - heardAt

    fun sessionAgeMs(): Long = now() - startedAt

    /** True once the stream has lived long enough that a disconnect resets reconnect backoff. */
    fun isStableSession(keepaliveSeconds: Int? = null): Boolean =
        sessionAgeMs() >= stabilityWindowMs(keepaliveSeconds)

    /** A keepalive is owed once a whole interval of real time has passed since the last one. */
    fun due(): Boolean = now() - sentAt >= intervalMs

    /** The server answers every keepalive, so three silent intervals of real time mean a dead stream. */
    fun windowMissed(): Boolean = silentForMs() > intervalMs * WINDOW

    /**
     * Sends a keepalive through [send] whenever one is due, until the window is missed or [send] fails.
     *
     * The tick runs in awake time only and never wakes the device; what matters is that the first tick after a
     * wake finds the interval already spent in real time and sends at once.
     */
    suspend fun pace(send: () -> Boolean) {
        var alive = true
        while (alive) {
            delay(TICK_MS)
            alive = !due() || sendOwed(send)
        }
        ended = true
    }

    private fun sendOwed(send: () -> Boolean): Boolean {
        if (windowMissed() || !send()) return false
        sentAt = now()
        return true
    }

    companion object {
        /** The longest interval DEVICE-EXCHANGE 7.3 lets a client propose; the server's window is three of them. */
        const val PROPOSED_SECONDS = 120

        /** Shorter keepalive for foreground/active streams so abnormal drops expire in 60 s instead of 360 s. */
        const val FOREGROUND_PROPOSED_SECONDS = 20
        const val WINDOW = 3
        const val TICK_MS = 2_000L

        /** Minimum stream lifetime before a disconnect resets reconnect backoff to its initial step. */
        const val STABLE_SESSION_MS = 30_000L
        const val MILLIS_PER_SECOND = 1_000L

        fun stabilityWindowMs(keepaliveSeconds: Int?): Long {
            val keepaliveMs = keepaliveSeconds?.takeIf { it > 0 }?.toLong()?.times(MILLIS_PER_SECOND)
            return if (keepaliveMs != null && keepaliveMs < STABLE_SESSION_MS) keepaliveMs else STABLE_SESSION_MS
        }
    }
}

/**
 * Reconnect backoff policy for DEVICE-EXCHANGE 1.41 control streams (section 65, items IJ/IK/IL).
 *
 * - Normal schedule: 1, 2, 4, 8, 16, 30 s (with jitter).
 * - Slow schedule: 60, 120, 300 s (with jitter, capped at 300 s) on `session-replaced` or 5 short drops.
 * - Stability window: resets only after a connection stays alive for `min(30 s, keepaliveSeconds)`.
 */
internal class ExchangeReconnectBackoff(
    private val jitterFactor: () -> Double = {
        kotlin.random.Random.nextDouble(JITTER_MIN, JITTER_MAX)
    },
) {
    private var normalStep = 0
    private var slowStep = 0
    private var shortDropCount = 0
    private var slowMode = false

    val isSlowMode: Boolean get() = slowMode
    val consecutiveShortDrops: Int get() = shortDropCount

    fun reset() {
        normalStep = 0
        slowStep = 0
        shortDropCount = 0
        slowMode = false
    }

    fun onSessionReplaced(): Long {
        slowMode = true
        val base = SLOW_STEPS_MS[slowStep]
        if (slowStep < SLOW_STEPS_MS.lastIndex) slowStep++
        return applyJitter(base, MAX_SLOW_BACKOFF_MS)
    }

    fun onDisconnect(livedMs: Long, keepaliveSeconds: Int?): Long {
        val windowMs = ExchangeKeepalivePacer.stabilityWindowMs(keepaliveSeconds)
        return if (livedMs >= windowMs) {
            reset()
            nextNormalDelay()
        } else {
            shortDropCount++
            if (slowMode || shortDropCount >= SHORT_DROP_ESCALATION_COUNT) {
                slowMode = true
                val base = SLOW_STEPS_MS[slowStep]
                if (slowStep < SLOW_STEPS_MS.lastIndex) slowStep++
                applyJitter(base, MAX_SLOW_BACKOFF_MS)
            } else {
                nextNormalDelay()
            }
        }
    }

    private fun nextNormalDelay(): Long {
        val base = NORMAL_STEPS_MS[normalStep]
        if (normalStep < NORMAL_STEPS_MS.lastIndex) normalStep++
        return applyJitter(base, MAX_NORMAL_BACKOFF_MS)
    }

    private fun applyJitter(baseMs: Long, capMs: Long): Long =
        (baseMs * jitterFactor()).toLong().coerceIn(MIN_BACKOFF_MS, capMs)

    companion object {
        const val SHORT_DROP_ESCALATION_COUNT = 5
        const val MIN_BACKOFF_MS = 500L
        const val MAX_NORMAL_BACKOFF_MS = 30_000L
        const val MAX_SLOW_BACKOFF_MS = 300_000L
        private const val JITTER_MIN = 0.8
        private const val JITTER_MAX = 1.2
        val NORMAL_STEPS_MS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L)
        val SLOW_STEPS_MS = longArrayOf(60_000L, 120_000L, 300_000L)
    }
}
