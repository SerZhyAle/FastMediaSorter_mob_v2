package com.sza.fastmediasorter.ui.player.helpers

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.ConnectionResult
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.notification.NotificationIcons
import com.sza.fastmediasorter.core.playback.NowPlayingMetadata
import com.sza.fastmediasorter.core.playback.RadioStreamBufferConfig
import com.sza.fastmediasorter.core.playback.WearCompanionPackages
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import com.sza.fastmediasorter.domain.stats.ViewKind
import com.sza.fastmediasorter.ui.main.MainActivity
import com.sza.fastmediasorter.ui.player.MediaNotificationManager
import com.sza.fastmediasorter.widget.AudioNowPlayingSnapshotStore
import timber.log.Timber

private const val RESTART_THRESHOLD_MS = 3_000L
private const val LISTEN_BANK_INTERVAL_MS = 30_000L

/**
 * Wrap player to handle next/previous for single-file playback.
 * When ExoPlayer has only 1 item, seekToNext/Previous are no-ops.
 * Seeks to end so STATE_ENDED fires and Activity-side callback advances.
 */
@UnstableApi
internal class AudioPlaybackForwardingPlayer(
    private val exoPlayer: ExoPlayer,
    private val onStop: () -> Unit,
    private val onPreviousNearStart: () -> Unit,
) : ForwardingPlayer(exoPlayer) {
    // S1146: a live/unbounded radio stream (ICY .aacp, HLS/DASH live) has no next/previous
    // track and is not seekable. The single-file seek-to-end trick below only rebuffers the
    // live edge (an audible stutter) - STATE_ENDED never fires for live - so skip is a no-op
    // for it, and skip commands are not advertised. isCurrentMediaItemLive can be false for a
    // plain ICY progressive stream, so a non-seekable current item is treated as live too.
    private fun isLiveStreamItem(): Boolean =
        exoPlayer.isCurrentMediaItemLive || !exoPlayer.isCurrentMediaItemSeekable

    // S4424: stop() leaves playWhenReady set, and on a player already IDLE after the error it
    // raises no listener event, so the pending reconnect would bring the sound back after Stop.
    override fun stop() {
        onStop()
        super.stop()
    }

    override fun seekToNext() {
        if (isLiveStreamItem()) return
        if (exoPlayer.mediaItemCount <= 1) {
            Timber.d("AudioPlaybackService: seekToNext on single file -> seeking to end")
            // Use actual duration when known; fall back to a safe large value so ExoPlayer
            // clamps to end and fires STATE_ENDED (duration may be C.TIME_UNSET early in playback).
            val target = exoPlayer.duration.takeIf { it > 0 } ?: Int.MAX_VALUE.toLong()
            exoPlayer.seekTo(target)
        } else {
            super.seekToNext()
        }
    }

    override fun seekToPrevious() {
        if (isLiveStreamItem()) return
        if (exoPlayer.mediaItemCount <= 1) {
            if (exoPlayer.currentPosition <= RESTART_THRESHOLD_MS) {
                // Near the start: go to previous file - signal Activity via pendingDirection.
                Timber.d("AudioPlaybackService: seekToPrevious near start -> pendingDirection=PREV, seeking to end")
                onPreviousNearStart()
                val target = exoPlayer.duration.takeIf { it > 0 } ?: Int.MAX_VALUE.toLong()
                exoPlayer.seekTo(target)
            } else {
                // Further into track: restart from beginning (standard media-player convention).
                Timber.d("AudioPlaybackService: seekToPrevious mid-track -> restart from beginning")
                exoPlayer.seekTo(0)
            }
        } else {
            super.seekToPrevious()
        }
    }

    // Report SEEK_TO_NEXT / SEEK_TO_PREVIOUS as available for single-file so the notification
    // renders both skip buttons - but NOT for a live radio stream (S1146), where skipping only
    // rebuffers the live edge; there it falls through to ExoPlayer's own (false) availability.
    override fun isCommandAvailable(command: @Player.Command Int): Boolean {
        if (command == COMMAND_SEEK_TO_NEXT || command == COMMAND_SEEK_TO_PREVIOUS) {
            return if (isLiveStreamItem()) super.isCommandAvailable(command) else true
        }
        return super.isCommandAvailable(command)
    }

    override fun getAvailableCommands(): Player.Commands {
        val base = super.getAvailableCommands()
        if (isLiveStreamItem()) return base
        return base.buildUpon()
            .add(COMMAND_SEEK_TO_NEXT)
            .add(COMMAND_SEEK_TO_PREVIOUS)
            .build()
    }
}

/**
 * MediaSession callback for handling controller requests and media button events.
 * Standard player commands (play, pause, seekToNext, seekToPrevious) are routed
 * directly to the ExoPlayer by Media3 - no override needed.
 */
@UnstableApi
internal class AudioPlaybackSessionCallback(
    private val context: Context,
    private val isWearSuppressionEnabled: () -> Boolean,
) : MediaSession.Callback {

    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): ConnectionResult {
        Timber.d("AudioPlaybackService: MediaSession onConnect from ${controller.packageName}")
        // S2810 / S2941: refuse the Wear OS companion bridge so the watch stops surfacing this
        // service's player. Refused when the owner's setting is on, or when a listen session is
        // live (isLiveSession), so the watch never shows the phone's media controls during
        // listening. Only the bridge packages are refused - the app's own UI (same package), the
        // system `android` (lockscreen/Bluetooth) and every other controller keep the accept path.
        val isWearBridge = WearCompanionPackages.isWearCompanion(controller.packageName)
        val isLive = RadioStreamBufferConfig.isLiveSession(context)
        if (isWearBridge && (isWearSuppressionEnabled() || isLive)) {
            return ConnectionResult.reject()
        }
        // Explicitly include SEEK_TO_NEXT/PREVIOUS so notification always shows skip buttons
        // even for single-file playback (Activity handles the actual advance).
        val playerCommands = ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
            .add(Player.COMMAND_SEEK_TO_NEXT)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS)
            .build()
        return ConnectionResult.AcceptedResultBuilder(session, controller)
            .setAvailablePlayerCommands(playerCommands)
            .setAvailableSessionCommands(ConnectionResult.DEFAULT_SESSION_COMMANDS)
            .build()
    }

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle,
    ): ListenableFuture<SessionResult> {
        Timber.d("AudioPlaybackService: onCustomCommand action=${customCommand.customAction}")
        // S3155: SessionError.ERROR_NOT_SUPPORTED, not SessionResult.RESULT_ERROR_NOT_SUPPORTED.
        // Media3 moved the error codes onto SessionError, and the @SessionResult.Code IntDef this
        // constructor declares no longer admits the old constant - lint named the sixteen it does.
        return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
    }
}

/** Publishes active audio playback state snapshots for home-screen widgets. */
internal object AudioPlaybackWidgetSnapshotPublisher {
    fun publish(
        context: Context,
        player: Player?,
        currentOriginalPath: String,
        currentResourceId: Long,
    ) {
        val p = player ?: run {
            AudioNowPlayingSnapshotStore.clear(context)
            return
        }
        val active = p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_BUFFERING
        if (!active) {
            AudioNowPlayingSnapshotStore.clear(context)
            return
        }

        val item = p.currentMediaItem
        val metadata = p.mediaMetadata
        val itemMetadata = item?.mediaMetadata
        val extras = itemMetadata?.extras ?: metadata.extras
        val sourcePath = extras?.getString(AudioServiceController.EXTRA_SOURCE_PATH).orEmpty()
        val mediaUri = sourcePath.ifBlank {
            currentOriginalPath.ifBlank {
                item?.localConfiguration?.uri?.toString().orEmpty()
            }
        }
        val previous = AudioNowPlayingSnapshotStore.read(context)
        val title = metadata.title?.toString()
            ?: itemMetadata?.title?.toString()
            ?: mediaUri.substringAfterLast('/').substringBeforeLast('.')
        val artist = metadata.artist?.toString()
            ?: itemMetadata?.artist?.toString()
            ?: ""

        AudioNowPlayingSnapshotStore.write(
            context,
            AudioNowPlayingSnapshotStore.Snapshot(
                active = true,
                title = title,
                artist = artist,
                artworkUri = (metadata.artworkUri ?: itemMetadata?.artworkUri)?.toString().orEmpty(),
                isPlaying = p.isPlaying,
                mediaUri = mediaUri,
                resourceId = extras?.getLong(AudioServiceController.EXTRA_RESOURCE_ID, currentResourceId)
                    ?: currentResourceId,
                size = extras?.getLong(AudioServiceController.EXTRA_SIZE, 0L) ?: 0L,
                dateModified = extras?.getLong(AudioServiceController.EXTRA_DATE_MODIFIED, 0L) ?: 0L,
                isFavorite = previous.mediaUri == mediaUri && previous.isFavorite,
            ),
        )
    }
}

/**
 * S1142: pushes live ICY track updates into the current MediaItem's metadata so the system
 * notification and lock screen reflect it. Skips repeated titles (anti-flicker).
 */
internal class AudioPlaybackIcyMetadataUpdater {
    private var lastIcyTitle: String? = null

    fun reset() {
        lastIcyTitle = null
    }

    fun apply(player: Player?, rawIcyTitle: String) {
        if (rawIcyTitle == lastIcyTitle) return
        val current = player?.currentMediaItem
        val parsed = NowPlayingMetadata.parse(rawIcyTitle)
        // One combined guard instead of a chain of early returns (detekt ReturnCount).
        if (parsed == null || player == null || current == null) return
        val index = player.currentMediaItemIndex
        // Preserve the station across successive updates: after the first replace the item title holds
        // the song, so read the already-stored station field first and fall back to the initial title.
        val station = current.mediaMetadata.station ?: current.mediaMetadata.title
        val updated = current.buildUpon()
            .setMediaMetadata(
                current.mediaMetadata.buildUpon()
                    .setTitle(parsed.title)
                    .setArtist(parsed.artist)
                    .setStation(station)
                    .build(),
            )
            .build()
        try {
            player.replaceMediaItem(index, updated)
            lastIcyTitle = rawIcyTitle
        } catch (e: IllegalStateException) {
            Timber.w(e, "AudioPlaybackService: live ICY metadata update skipped")
        }
    }
}

/**
 * "Player time" accounting: counts only active playback (isPlaying == true), excluding paused,
 * buffering, ended, and idle windows. A periodic bank caps loss to one interval on process kill.
 */
internal class AudioPlaybackListenClock(
    private val handler: Handler,
    private val statsSink: StatsSink,
) {
    private var listenClockStartMs = 0L
    private val bankRunnable = object : Runnable {
        override fun run() {
            bank()
            handler.postDelayed(this, LISTEN_BANK_INTERVAL_MS)
        }
    }

    fun start() {
        if (listenClockStartMs != 0L) return
        listenClockStartMs = SystemClock.elapsedRealtime()
        handler.removeCallbacks(bankRunnable)
        handler.postDelayed(bankRunnable, LISTEN_BANK_INTERVAL_MS)
    }

    fun bank() {
        val start = listenClockStartMs
        if (start == 0L) return
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - start
        if (elapsed <= 0L) return
        listenClockStartMs = now
        statsSink.record(StatsEvent.PlaybackTime(ViewKind.AUDIO, elapsed))
    }

    fun stop() {
        handler.removeCallbacks(bankRunnable)
        bank()
        listenClockStartMs = 0L
    }
}

/** S0172: placeholder notification posted immediately so Android's 5 s FGS deadline never fires. */
internal fun createAudioPlaceholderNotification(context: Context): Notification =
    NotificationCompat
        .Builder(context, MediaNotificationManager.NOTIFICATION_CHANNEL_ID)
        .setSmallIcon(NotificationIcons.STATUS_BAR)
        .setContentTitle(context.getString(R.string.app_name))
        .setContentText("")
        .setSilent(true)
        .build()

/** PendingIntent used by the media notification body to resume PlayerActivity via MainActivity. */
internal fun createAudioResumePendingIntent(context: Context): PendingIntent {
    val resumeIntent = Intent(context, MainActivity::class.java).apply {
        action = MainActivity.ACTION_RESUME_PLAYER
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }
    return PendingIntent.getActivity(
        context,
        0,
        resumeIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}
