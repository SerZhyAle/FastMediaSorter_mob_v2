package com.sza.fastmediasorter.wear.data.exchange

/**
 * The presence rules of contract DEVICE-EXCHANGE 7.3, apart from the sockets: the server answers every keepalive,
 * so three silent intervals mean a dead stream that TCP alone could take many minutes to notice.
 */
object WearExchangeKeepalive {

    const val KEEPALIVE_SECONDS = 30
    const val WINDOW = 3
    const val INITIAL_BACKOFF_MS = 2_000L
    const val MAX_BACKOFF_MS = 120_000L

    /** Minimum stream lifetime before a disconnect resets reconnect backoff to its initial step. */
    const val STABLE_SESSION_MS = 30_000L

    private const val MIN_KEEPALIVE_SECONDS = 10
    private const val MAX_KEEPALIVE_SECONDS = 120
    private const val MILLIS_PER_SECOND = 1_000L

    /** A dead token or a revoked device stays wrong on every retry; the other reasons are transient. */
    val PERMANENT_REFUSALS: Set<String> = setOf("bad-credentials", "device-revoked")

    /** The interval the server echoed, clamped as 7.3 clamps it; the proposal when the server echoed none. */
    fun intervalMs(echoedSeconds: Int?): Long =
        (echoedSeconds ?: KEEPALIVE_SECONDS).coerceIn(MIN_KEEPALIVE_SECONDS, MAX_KEEPALIVE_SECONDS) * MILLIS_PER_SECOND

    fun isDead(silentForMs: Long, intervalMs: Long): Boolean = silentForMs > intervalMs * WINDOW

    fun isStableSession(livedMs: Long, keepaliveSeconds: Int? = null): Boolean =
        livedMs >= stabilityWindowMs(keepaliveSeconds)

    fun stabilityWindowMs(keepaliveSeconds: Int?): Long {
        val keepaliveMs = keepaliveSeconds?.takeIf { it > 0 }?.toLong()?.times(MILLIS_PER_SECOND)
        return if (keepaliveMs != null && keepaliveMs < STABLE_SESSION_MS) keepaliveMs else STABLE_SESSION_MS
    }

    fun nextBackoffMs(currentMs: Long): Long = (currentMs * 2).coerceIn(INITIAL_BACKOFF_MS, MAX_BACKOFF_MS)
}

/**
 * Reconnect backoff policy for Wear DEVICE-EXCHANGE 1.41 control streams (section 65, items IJ/IK/IL).
 */
class WearExchangeReconnectBackoff(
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
        val windowMs = WearExchangeKeepalive.stabilityWindowMs(keepaliveSeconds)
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
