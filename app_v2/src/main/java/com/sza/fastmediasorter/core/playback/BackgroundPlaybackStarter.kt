package com.sza.fastmediasorter.core.playback

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import com.sza.fastmediasorter.core.di.MainDispatcher
import com.sza.fastmediasorter.ui.player.AudioPlaybackService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlin.coroutines.resume

/**
 * Starts playback of one URI in the background audio service for a caller below the screen layer -
 * a remote command - so that caller never depends on the UI-layer controller. The MediaItem built
 * here is what `AudioServiceController.playAudioWithMetadata` sends for a plain URI: the request
 * metadata keeps the URI visible to other controllers (S1382), and the optional display title
 * reaches the system media notification without any resource metadata of the app's own.
 */
class BackgroundPlaybackStarter @Inject constructor(
    @ApplicationContext private val context: Context,
    @MainDispatcher private val mainDispatcher: CoroutineDispatcher,
) {

    /**
     * Plays [uri], showing [title] in the media notification when given. True once the player
     * reports readiness; false when the service connection never resolves, the player errors out
     * or the readiness wait runs out - the caller answers for that, and the player keeps whatever
     * state it reached, as the session stays with the service.
     */
    suspend fun start(uri: Uri, title: String?): Boolean =
        // A MediaController refuses calls off its application looper, and remote commands are served
        // on the IO dispatcher: building it on the main thread makes the main looper its own.
        withContext(mainDispatcher) {
            withTimeoutOrNull(START_TIMEOUT_MS.toLong()) {
                val controller = connect() ?: return@withTimeoutOrNull false
                try {
                    awaitReady(controller, uri, title)
                } finally {
                    // Every exit path - success, a player error, a cancellation - returns the controller:
                    // the session is exported, so the service outlives it and playback continues.
                    MediaControllerRelease.release(controller)
                }
            } ?: false
        }

    private suspend fun connect(): MediaController? = suspendCancellableCoroutine { continuation ->
        val sessionToken = SessionToken(context, ComponentName(context, AudioPlaybackService::class.java))
        val future = MediaController.Builder(context, sessionToken).buildAsync()
        // A timeout that cancels while the future is still pending must not leak the controller
        // it was about to produce.
        continuation.invokeOnCancellation { MediaControllerRelease.releaseFuture(future) }
        // One-shot completion notification in the style of AudioServiceController.connect: the future
        // drops this listener once it completes, and get() below only waits for a result that exists.
        future.addListener(
            {
                val controller = try {
                    future.get()
                } catch (e: ExecutionException) {
                    Timber.w(e, "BackgroundPlaybackStarter: no controller for the audio service")
                    null
                } catch (e: CancellationException) {
                    Timber.w(e, "BackgroundPlaybackStarter: the controller connection was cancelled")
                    null
                }
                if (continuation.isActive) continuation.resume(controller)
            },
            MoreExecutors.directExecutor(),
        )
    }

    private suspend fun awaitReady(controller: MediaController, uri: Uri, title: String?): Boolean =
        suspendCancellableCoroutine { continuation ->
            ReadySession(controller, continuation).start(uri, title)
        }

    /**
     * One playback start, settled exactly once: readiness and a player error race each other, and
     * a state change can arrive inside `prepare()` below, before the suspend returns.
     */
    private class ReadySession(
        private val controller: MediaController,
        private val continuation: CancellableContinuation<Boolean>,
    ) {

        private val settled = AtomicBoolean(false)

        private val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) settle(true)
            }

            override fun onPlayerError(error: PlaybackException) {
                Timber.w(error, "BackgroundPlaybackStarter: playback failed before it became ready")
                settle(false)
            }
        }

        fun start(uri: Uri, title: String?) {
            controller.addListener(listener)
            continuation.invokeOnCancellation { controller.removeListener(listener) }
            val metadataBuilder = MediaMetadata.Builder()
            if (title != null) metadataBuilder.setTitle(title)
            controller.setMediaItem(
                MediaItem.Builder()
                    .setUri(uri)
                    .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build())
                    .setMediaMetadata(metadataBuilder.build())
                    .build(),
            )
            controller.repeatMode = Player.REPEAT_MODE_OFF
            controller.prepare()
            controller.play()
            if (controller.playbackState == Player.STATE_READY) settle(true)
        }

        fun settle(outcome: Boolean) {
            if (!settled.compareAndSet(false, true)) return
            controller.removeListener(listener)
            if (continuation.isActive) continuation.resume(outcome)
        }
    }

    companion object {

        /**
         * Generous because a remote stream buffers for seconds over a slow link while the caller
         * shows nothing, mirroring the headless stream play bound. Past it the verb answers failed,
         * which is the caller's own message to explain.
         */
        const val START_TIMEOUT_MS = 15_000
    }
}
