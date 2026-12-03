package com.sza.fastmediasorter.ui.player.helpers

import androidx.media3.common.Player
import com.sza.fastmediasorter.domain.model.PrefetchPlan
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.StreamViabilityState
import com.sza.fastmediasorter.domain.playback.PrefetchFormula
import com.sza.fastmediasorter.ui.player.VideoPlayerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Progress of the player's wait for data, sampled from `ExoPlayer.bufferedPosition - currentPosition`
 * and consumed by the player UI overlay. [isBuffering] is true only once the wait is long enough to
 * be worth showing.
 */
data class PrefetchProgress(
    val cachedSec: Int,
    val targetSec: Int,
    val isBuffering: Boolean,
    val sourceLabel: String,
    val viability: StreamViabilityState
) {
    companion object {
        val EMPTY = PrefetchProgress(
            cachedSec = 0,
            targetSec = 0,
            isBuffering = false,
            sourceLabel = "",
            viability = StreamViabilityState.VIABLE
        )
    }
}

/**
 * What one player build waits for before it starts or resumes, and the name of its source.
 * The requirement is read per sample because it differs between start-up and a rebuffer.
 */
class BufferingTarget(
    val sourceLabel: String,
    val requiredBufferMs: () -> Int
)

/**
 * Target of the current network player, or null when there is none: local playback, internet streams
 * and players without a [PauseAwareLoadControl] show no pill.
 */
internal fun VideoPlayerManager.bufferingTarget(): BufferingTarget? {
    val loadControl = activeExtraPlayerListener as? PauseAwareLoadControl
    val label = when (lastResourceType) {
        ResourceType.SMB -> "SMB"
        ResourceType.SFTP -> "SFTP"
        ResourceType.FTP -> "FTP"
        ResourceType.CLOUD -> "Cloud"
        else -> null
    }
    if (loadControl == null || label == null) return null
    return BufferingTarget(label) { loadControl.requiredStartBufferMs }
}

/**
 * Escalation event emitted when stalls during the current session cross a threshold.
 * The caller recomputes the plan with the reported [ratioInflation] added to the
 * derivation's ratio and decides whether the new viability crosses into NOT_VIABLE.
 */
data class EscalationEvent(
    val stallCount: Int,
    val ratioInflation: Double,
    val crossesToNotViable: Boolean
)

/**
 * Counts buffering stalls during the current session and emits escalation events
 * when pre-defined thresholds are crossed. While the attached player waits for data
 * it also samples it at ~4 Hz to feed the buffering overlay; nothing is polled during
 * normal playback.
 *
 * This class is pure Kotlin + coroutines: the [Player.Listener] methods delegate to
 * [markReady] and [recordStall], both of which are public so tests can drive the
 * state machine without instantiating an ExoPlayer.
 */
class PrefetchProgressTracker(
    private val scope: CoroutineScope
) : Player.Listener {

    private val _stallCount = MutableStateFlow(0)
    val stallCount: StateFlow<Int> = _stallCount.asStateFlow()

    private val _prefetchProgress = MutableStateFlow(PrefetchProgress.EMPTY)
    val prefetchProgress: StateFlow<PrefetchProgress> = _prefetchProgress.asStateFlow()

    private val _escalation = MutableSharedFlow<EscalationEvent>(
        replay = 0,
        extraBufferCapacity = 8
    )
    val escalation: SharedFlow<EscalationEvent> = _escalation.asSharedFlow()

    private var hasReachedReady = false
    private var lastEmittedInflation = 0.0
    private var attachedPlayer: Player? = null
    private var plan: PrefetchPlan? = null
    private var target: BufferingTarget? = null
    private var sampleJob: Job? = null

    /**
     * Start observing [player]. [plan] is the speed verdict when one exists; without it
     * progress is still reported but nothing escalates. Safe to call again with a new
     * player - the previous sampling job is cancelled first.
     */
    fun attach(player: Player, plan: PrefetchPlan?, target: BufferingTarget) {
        detach()
        this.attachedPlayer = player
        this.plan = plan
        this.target = target
        lastEmittedInflation = 0.0
        _stallCount.value = 0
        player.addListener(this)
        // A freshly built player is usually already waiting for its first data, with no callback to come.
        if (player.playbackState == Player.STATE_BUFFERING) startSampling()
    }

    /**
     * A speed verdict that arrived after [attach], or a recomputed one: viability and
     * escalation use it from now on, stall counting is kept.
     */
    fun updatePlan(newPlan: PrefetchPlan) {
        plan = newPlan
    }

    fun detach() {
        stopSampling()
        attachedPlayer?.removeListener(this)
        attachedPlayer = null
        target = null
        hasReachedReady = false
    }

    // ── Public entry points, exposed so unit tests can drive the state machine ──

    /**
     * Called when the player reaches [Player.STATE_READY]. Stalls recorded before the
     * first call are ignored (they are part of startup, not mid-session instability).
     */
    fun markReady() {
        hasReachedReady = true
    }

    /**
     * Record a mid-playback buffering stall and maybe emit an escalation event.
     * No-op until [markReady] has been called at least once.
     */
    fun recordStall() {
        if (!hasReachedReady) return
        val next = _stallCount.value + 1
        _stallCount.value = next
        maybeEscalate(next)
    }

    private fun maybeEscalate(stalls: Int) {
        val inflation = when {
            stalls >= STALL_HARD_THRESHOLD -> HARD_RATIO_INFLATION
            stalls >= STALL_SOFT_THRESHOLD -> SOFT_RATIO_INFLATION
            else -> 0.0
        }
        if (inflation <= lastEmittedInflation) return

        val currentPlan = plan ?: return
        val baseRatio = currentPlan.derivation.ratio
        val newViability = PrefetchFormula.classifyViability(baseRatio + inflation)
        val crosses = currentPlan.viability != StreamViabilityState.NOT_VIABLE &&
            newViability == StreamViabilityState.NOT_VIABLE

        lastEmittedInflation = inflation
        val emitted = _escalation.tryEmit(
            EscalationEvent(
                stallCount = stalls,
                ratioInflation = inflation,
                crossesToNotViable = crosses
            )
        )
        if (!emitted) {
            Timber.w("PrefetchProgressTracker: escalation buffer full - event dropped")
        }
    }

    private fun startSampling() {
        if (sampleJob?.isActive == true) return
        sampleJob = scope.launch {
            var waitedMs = 0L
            var player = attachedPlayer
            // The state check also ends the loop for a released player, which sends no last callback.
            while (player != null && player.playbackState == Player.STATE_BUFFERING) {
                val current = target ?: break
                _prefetchProgress.value = sample(player, current, waitedMs >= SHOW_DELAY_MS)
                delay(POLL_INTERVAL_MS)
                waitedMs = if (player.playWhenReady) waitedMs + POLL_INTERVAL_MS else 0L
                player = attachedPlayer
            }
            _prefetchProgress.value = PrefetchProgress.EMPTY
        }
    }

    private fun stopSampling() {
        sampleJob?.cancel()
        sampleJob = null
        _prefetchProgress.value = PrefetchProgress.EMPTY
    }

    private fun sample(player: Player, target: BufferingTarget, longWait: Boolean): PrefetchProgress {
        val bufferedMs = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0L)
        val requiredSec = (target.requiredBufferMs() / MS_PER_SEC).coerceAtLeast(1)
        return PrefetchProgress(
            cachedSec = (bufferedMs / MS_PER_SEC).toInt().coerceAtMost(requiredSec),
            targetSec = requiredSec,
            // A paused player stops loading, so its wait is the user's choice and is not shown.
            isBuffering = longWait && player.playWhenReady,
            sourceLabel = target.sourceLabel,
            viability = plan?.viability ?: StreamViabilityState.VIABLE
        )
    }

    // ── Player.Listener ──

    override fun onPlaybackStateChanged(playbackState: Int) {
        when (playbackState) {
            Player.STATE_READY -> {
                markReady()
                stopSampling()
            }
            Player.STATE_BUFFERING -> {
                recordStall()
                startSampling()
            }
            else -> stopSampling()
        }
    }

    companion object {
        internal const val STALL_SOFT_THRESHOLD = 2
        internal const val STALL_HARD_THRESHOLD = 4
        internal const val SOFT_RATIO_INFLATION = 0.1
        internal const val HARD_RATIO_INFLATION = 0.2
        internal const val SHOW_DELAY_MS = PlayerLoadingIndicatorCoordinator.DEFAULT_SHOW_DELAY_MS
        private const val POLL_INTERVAL_MS = 250L
        private const val MS_PER_SEC = 1000
    }
}
