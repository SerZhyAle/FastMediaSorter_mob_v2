package com.sza.fastmediasorter.ui.player.helpers

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.sza.fastmediasorter.core.playback.MediaControllerRelease
import com.sza.fastmediasorter.ui.player.AudioPlaybackService
import timber.log.Timber
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException

/**
 * Keeps the sleep timer counting while no player screen is open.
 *
 * [SleepTimerManager] lives with the player screen, but music goes on in [AudioPlaybackService] after the
 * screen is closed. The countdown is parked here for that time and taken back by the next player screen.
 */
internal class BackgroundSleepTimer(private val pausePlayback: (Context) -> Unit) {

    private val handler = Handler(Looper.getMainLooper())
    private var deadlineElapsedMs: Long? = null

    fun park(context: Context, leftMillis: Long) {
        val appContext = context.applicationContext
        handler.removeCallbacksAndMessages(null)
        deadlineElapsedMs = SystemClock.elapsedRealtime() + leftMillis
        handler.postDelayed({
            deadlineElapsedMs = null
            pausePlayback(appContext)
        }, leftMillis)
        Timber.d("BackgroundSleepTimer: parked with %d ms left", leftMillis)
    }

    /** Time left on the parked countdown, which ends here; null when none was running. */
    fun takeBack(): Long? {
        val deadline = deadlineElapsedMs ?: return null
        handler.removeCallbacksAndMessages(null)
        deadlineElapsedMs = null
        return (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
    }

    companion object {
        val shared by lazy { BackgroundSleepTimer(::pauseService) }

        private fun pauseService(context: Context) {
            val token = SessionToken(context, ComponentName(context, AudioPlaybackService::class.java))
            val future = MediaController.Builder(context, token).buildAsync()
            future.addListener({
                try {
                    val controller = future.get()
                    controller.pause()
                    // The closing screen may have left a fade half done.
                    controller.volume = 1f
                    Timber.d("BackgroundSleepTimer: time is up, playback paused")
                } catch (e: ExecutionException) {
                    Timber.w(e, "BackgroundSleepTimer: the playback service did not answer")
                } catch (e: CancellationException) {
                    Timber.w(e, "BackgroundSleepTimer: the connection was cancelled")
                } finally {
                    MediaControllerRelease.releaseFuture(future)
                }
            }, ContextCompat.getMainExecutor(context))
        }
    }
}
