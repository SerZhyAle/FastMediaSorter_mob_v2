package com.sza.fastmediasorter.core.playback

import android.content.Context
import android.content.Intent
import com.sza.fastmediasorter.ui.player.AudioPlaybackService
import timber.log.Timber

/**
 * Drives the audio service's widget commands for a caller below the screen layer - a remote command -
 * the same route the audio widget rides, so transport control reaches the player without any UI.
 * Each send is guarded by the running check the stopper uses: a command to a dead service would
 * cold-start playback instead of controlling it, and `playback-*` verbs answer `done` when nothing
 * plays (REMOTE-CONTROL rule 6, the phone's own verb contract).
 */
object BackgroundPlaybackTransport {

    fun playPause(context: Context) = send(context, AudioPlaybackService.WIDGET_COMMAND_PLAY_PAUSE)

    fun next(context: Context) = send(context, AudioPlaybackService.WIDGET_COMMAND_NEXT)

    fun previous(context: Context) = send(context, AudioPlaybackService.WIDGET_COMMAND_PREVIOUS)

    private fun send(context: Context, command: String) {
        Timber.d("S5242: remote transport $command running=${AudioPlaybackService.isRunning}")
        if (!AudioPlaybackService.isRunning) return
        context.startService(
            Intent(context, AudioPlaybackService::class.java).apply {
                action = AudioPlaybackService.ACTION_WIDGET_COMMAND
                putExtra(AudioPlaybackService.EXTRA_WIDGET_COMMAND, command)
            },
        )
    }
}
