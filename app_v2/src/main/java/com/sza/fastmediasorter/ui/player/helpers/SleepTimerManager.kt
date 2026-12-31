package com.sza.fastmediasorter.ui.player.helpers

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.os.CountDownTimer
import android.os.SystemClock
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.media3.common.Player
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.AnimationPolicy
import timber.log.Timber

/**
 * Manages vinyl record playback indicator and sleep timer.
 *
 * Vinyl Indicator:
 * - Small rotating vinyl record in corner during audio playback
 * - ObjectAnimator rotation on ImageView with vinyl drawable
 * - Shows only when music actively playing; stops on pause
 * - Minimal performance impact (single rotation animation)
 *
 * Sleep Timer:
 * - Countdown -> pause playback + optional fade out
 * - Configurable durations (15, 30, 45, 60, 90, 120 min)
 * - UI: remaining time badge, cancel option
 */
class SleepTimerManager(
    private val vinylView: ImageView,
    private val sleepTimerBadge: TextView?,
    private val playerProvider: () -> Player?
) {
    private var rotationAnimator: ObjectAnimator? = null
    private var sleepTimer: CountDownTimer? = null
    private var remainingMillis: Long = 0L
    private var deadlineElapsedMs: Long = 0L
    private var fadeOutAnimator: ValueAnimator? = null

    /** Whether the sleep timer is currently active */
    val isSleepTimerActive: Boolean
        get() = sleepTimer != null

    /** Remaining time in minutes (rounded up) */
    val remainingMinutes: Int
        get() = ((remainingMillis + 59999) / 60000).toInt()

    // ===== Vinyl Record Indicator =====

    /**
     * Start vinyl record rotation animation.
     * Call when audio playback starts/resumes.
     */
    fun startVinylAnimation() {
        vinylView.isVisible = true
        vinylView.setImageResource(R.drawable.ic_vinyl_record)

        if (!AnimationPolicy.isAnimationAllowed) {
            rotationAnimator?.cancel()
            rotationAnimator = null
            vinylView.rotation = 0f
            return
        }

        if (rotationAnimator == null) {
            rotationAnimator = ObjectAnimator.ofFloat(vinylView, View.ROTATION, 0f, 360f).apply {
                duration = VINYL_ROTATION_DURATION_MS
                repeatCount = ObjectAnimator.INFINITE
                repeatMode = ObjectAnimator.RESTART
                interpolator = LinearInterpolator()
            }
        }

        val animator = rotationAnimator ?: return
        if (animator.isPaused) {
            animator.resume()
        } else if (!animator.isRunning) {
            animator.start()
        }
        Timber.d("SleepTimerManager: vinyl animation started")
    }

    /**
     * Pause vinyl record rotation (when audio is paused).
     * Hides the vinyl icon completely when paused.
     */
    fun pauseVinylAnimation() {
        rotationAnimator?.let { animator ->
            if (animator.isRunning) {
                animator.pause()
                Timber.d("SleepTimerManager: vinyl animation paused")
            }
        }
        // Hide the vinyl icon when paused (only show during active playback)
        vinylView.isVisible = false
    }

    /**
     * Stop and hide vinyl record indicator.
     * Call when switching away from audio or stopping playback.
     */
    fun stopVinylAnimation() {
        val wasRunning = rotationAnimator != null
        rotationAnimator?.cancel()
        rotationAnimator = null
        vinylView.isVisible = false
        vinylView.rotation = 0f
        if (wasRunning) Timber.d("SleepTimerManager: vinyl animation stopped")
    }

    /**
     * Update vinyl animation state based on player state.
     * @param isPlaying Whether audio is actively playing
     * @param isAudioFile Whether the current file is an audio file
     */
    fun updateVinylState(isPlaying: Boolean, isAudioFile: Boolean) {
        if (!isAudioFile) {
            stopVinylAnimation()
            return
        }
        if (isPlaying) {
            startVinylAnimation()
        } else {
            pauseVinylAnimation()
        }
    }

    // ===== Sleep Timer =====

    /**
     * Start sleep timer with given duration in minutes.
     * When timer expires: fade out audio and pause.
     */
    fun startSleepTimer(durationMinutes: Int) {
        cancelSleepTimer()
        Timber.d("SleepTimerManager: starting sleep timer for $durationMinutes min")
        startCountdown(durationMinutes * 60 * 1000L)
    }

    /**
     * Moves the running countdown and the vinyl to [next], built over the views of a new layout. The old
     * instance would otherwise count on behind a badge and a cancel row nobody can see.
     */
    fun handOverTo(next: SleepTimerManager) {
        val leftMillis = leftMillis()
        val wasCounting = isSleepTimerActive
        val wasVinylShown = vinylView.isVisible
        release()
        if (wasCounting) next.startCountdown(leftMillis)
        if (wasVinylShown) next.startVinylAnimation()
    }

    /** Leaves the running countdown to [BackgroundSleepTimer]: the screen closes, the music plays on. */
    internal fun parkIn(background: BackgroundSleepTimer) {
        if (isSleepTimerActive) background.park(vinylView.context, leftMillis())
    }

    /** Goes on with a countdown that was parked while no player screen was open. */
    internal fun takeBackFrom(background: BackgroundSleepTimer) {
        background.takeBack()?.let { startCountdown(it) }
    }

    private fun leftMillis(): Long = (deadlineElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)

    private fun startCountdown(durationMillis: Long) {
        remainingMillis = durationMillis
        deadlineElapsedMs = SystemClock.elapsedRealtime() + durationMillis

        sleepTimerBadge?.isVisible = true
        updateBadgeText()

        sleepTimer = object : CountDownTimer(durationMillis, TIMER_TICK_INTERVAL_MS) {
            override fun onTick(millisUntilFinished: Long) {
                remainingMillis = millisUntilFinished
                updateBadgeText()
            }

            override fun onFinish() {
                remainingMillis = 0
                Timber.d("SleepTimerManager: sleep timer expired, fading out")
                fadeOutAndPause()
            }
        }.start()
    }

    /**
     * Cancel the active sleep timer.
     */
    fun cancelSleepTimer() {
        sleepTimer?.cancel()
        sleepTimer = null
        remainingMillis = 0
        sleepTimerBadge?.isVisible = false
        fadeOutAnimator?.cancel()
        fadeOutAnimator = null

        // Restore volume if it was being faded out
        playerProvider()?.volume = 1.0f
        Timber.d("SleepTimerManager: sleep timer cancelled")
    }

    /**
     * Fade out audio volume over FADE_OUT_DURATION_MS, then pause.
     */
    private fun fadeOutAndPause() {
        val player = playerProvider() ?: run {
            sleepTimerBadge?.isVisible = false
            return
        }

        if (!AnimationPolicy.isAnimationAllowed) {
            player.volume = 0f
            player.pause()
            player.volume = 1.0f
            sleepTimerBadge?.isVisible = false
            sleepTimer = null
            return
        }

        fadeOutAnimator = ValueAnimator.ofFloat(1.0f, 0.0f).apply {
            duration = FADE_OUT_DURATION_MS
            addUpdateListener { animator ->
                val volume = animator.animatedValue as Float
                player.volume = volume
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                // Animator.cancel() still delivers onAnimationEnd, so the end must not pause
                // when cancelSleepTimer tore the fade down (volume restore happens there).
                var wasCancelled = false

                override fun onAnimationCancel(animation: android.animation.Animator) {
                    wasCancelled = true
                }

                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (wasCancelled) {
                        return
                    }
                    player.pause()
                    player.volume = 1.0f // Restore for next playback
                    sleepTimerBadge?.isVisible = false
                    sleepTimer = null
                    Timber.d("SleepTimerManager: fade out complete, playback paused")
                }
            })
            start()
        }
    }

    private fun updateBadgeText() {
        val badge = sleepTimerBadge ?: return
        badge.text = formatDuration(badge.context, remainingMinutes)
    }

    /**
     * Release all resources. Call from Activity.onDestroy().
     */
    fun release() {
        stopVinylAnimation()
        cancelSleepTimer()
    }

    companion object {
        /** Duration of one full vinyl rotation (ms) */
        private const val VINYL_ROTATION_DURATION_MS = 4000L

        /** Sleep timer tick interval (ms) - update badge every minute */
        private const val TIMER_TICK_INTERVAL_MS = 60_000L

        /** Fade out duration before pause (ms) */
        private const val FADE_OUT_DURATION_MS = 10_000L

        /** Available sleep timer durations (minutes) */
        val SLEEP_TIMER_OPTIONS = intArrayOf(15, 30, 45, 60, 90, 120)

        private const val MINUTES_PER_HOUR = 60

        /**
         * The single wording for a timer duration, so the badge counts down in the same units as the
         * dialog row the user picked. A whole hour drops the minutes part.
         */
        fun formatDuration(context: Context, totalMinutes: Int): String {
            val hours = totalMinutes / MINUTES_PER_HOUR
            val minutes = totalMinutes % MINUTES_PER_HOUR
            return when {
                hours == 0 -> context.getString(R.string.sleep_timer_minutes, minutes)
                minutes == 0 -> context.getString(R.string.sleep_timer_hours_only, hours)
                else -> context.getString(R.string.sleep_timer_hours, hours, minutes)
            }
        }
    }
}
