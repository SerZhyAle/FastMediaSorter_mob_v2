package com.sza.fastmediasorter.ui.player.helpers

import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import timber.log.Timber
import java.io.IOException

/** What the player was doing when the audio sink reported an underrun. */
internal enum class UnderrunContext(val logLabel: String) {
    ACTIVE_PLAYBACK("active"),
    BUFFERING("buffering"),
    PAUSED("paused"),
    STOPPED("stopped"),
}

/**
 * Separates an underrun the listener can hear from one the sink reports while it drains after a pause.
 *
 * A pause stops feeding the sink, so the sink reports an underrun shortly after it - on the archived
 * device every one of nine underruns followed `isPlaying=false` by 93-1069 ms. Logging those at warning
 * level made a normal pause indistinguishable from an audible stutter.
 */
internal object AudioDiagnosticClassifier {

    fun classifyUnderrun(playWhenReady: Boolean, playbackState: Int, suppressionReason: Int): UnderrunContext =
        when {
            !playWhenReady || suppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE -> UnderrunContext.PAUSED
            playbackState == Player.STATE_READY -> UnderrunContext.ACTIVE_PLAYBACK
            playbackState == Player.STATE_BUFFERING -> UnderrunContext.BUFFERING
            else -> UnderrunContext.STOPPED
        }

    // Only an underrun during active playback is a possible audible fault; the rest stay in the log at
    // info level so a diagnostic archive still shows them in sequence.
    fun underrunLogPriority(context: UnderrunContext): Int =
        if (context == UnderrunContext.ACTIVE_PLAYBACK) Log.WARN else Log.INFO
}

/**
 * Live-radio stutters leave no trace at state level (playbackState stays READY, no error), so
 * every layer that can interrupt audible output is logged here: sink underruns, decoder churn,
 * mid-stream format changes, silent position jumps, focus-driven suppression/ducking, and every
 * upstream (re)open. Event-driven and cheap - kept permanently, unlike the S1148 telemetry loop.
 */
@UnstableApi
internal class AudioPlaybackDiagnosticsListener(
    private val playerProvider: () -> Player?,
) : AnalyticsListener {
    override fun onAudioUnderrun(
        eventTime: AnalyticsListener.EventTime,
        bufferSize: Int,
        bufferSizeMs: Long,
        elapsedSinceLastFeedMs: Long,
    ) {
        val current = playerProvider()
        val context = AudioDiagnosticClassifier.classifyUnderrun(
            playWhenReady = current?.playWhenReady == true,
            playbackState = current?.playbackState ?: Player.STATE_IDLE,
            suppressionReason = current?.playbackSuppressionReason ?: Player.PLAYBACK_SUPPRESSION_REASON_NONE,
        )
        Timber.log(
            AudioDiagnosticClassifier.underrunLogPriority(context),
            "AudioPlaybackService: audio underrun context=%s bufferSizeMs=%d elapsedSinceLastFeedMs=%d",
            context.logLabel,
            bufferSizeMs,
            elapsedSinceLastFeedMs,
        )
    }

    override fun onAudioDecoderInitialized(
        eventTime: AnalyticsListener.EventTime,
        decoderName: String,
        initializedTimestampMs: Long,
        initializationDurationMs: Long,
    ) {
        Timber.i("Audio diag: decoder initialized name=%s initMs=%d", decoderName, initializationDurationMs)
    }

    override fun onAudioInputFormatChanged(
        eventTime: AnalyticsListener.EventTime,
        format: Format,
        decoderReuseEvaluation: DecoderReuseEvaluation?,
    ) {
        Timber.i(
            "Audio diag: input format mime=%s sampleRate=%d ch=%d bitrate=%d",
            format.sampleMimeType,
            format.sampleRate,
            format.channelCount,
            format.bitrate,
        )
    }

    override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
        Timber.w(audioSinkError, "Audio diag: sink error")
    }

    override fun onAudioCodecError(eventTime: AnalyticsListener.EventTime, audioCodecError: Exception) {
        Timber.w(audioCodecError, "Audio diag: codec error")
    }

    override fun onPositionDiscontinuity(
        eventTime: AnalyticsListener.EventTime,
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        Timber.i(
            "Audio diag: position discontinuity reason=%d old=%d new=%d",
            reason,
            oldPosition.positionMs,
            newPosition.positionMs,
        )
    }

    override fun onPlayWhenReadyChanged(
        eventTime: AnalyticsListener.EventTime,
        playWhenReady: Boolean,
        reason: Int,
    ) {
        // reason 3 = AUDIO_FOCUS_LOSS: something else took audio focus and paused this player.
        Timber.i("Audio diag: playWhenReady=%b reason=%d", playWhenReady, reason)
    }

    override fun onPlaybackSuppressionReasonChanged(
        eventTime: AnalyticsListener.EventTime,
        playbackSuppressionReason: Int,
    ) {
        // reason 1 = TRANSIENT_AUDIO_FOCUS_LOSS: playback silently paused with state still READY.
        Timber.i("Audio diag: suppression reason=%d", playbackSuppressionReason)
    }

    override fun onIsPlayingChanged(eventTime: AnalyticsListener.EventTime, isPlaying: Boolean) {
        Timber.i("Audio diag: isPlaying=%b", isPlaying)
    }

    override fun onVolumeChanged(eventTime: AnalyticsListener.EventTime, volume: Float) {
        // A duck (transient focus loss CAN_DUCK) shows up only here - volume drop, no pause.
        Timber.i("Audio diag: volume=%.2f", volume)
    }

    override fun onLoadStarted(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData,
    ) {
        // For a progressive ICY stream there is exactly ONE media load per connection - a second
        // line for the same station means the socket was silently reopened (upstream drop).
        if (mediaLoadData.dataType == C.DATA_TYPE_MEDIA) {
            Timber.i("Audio diag: media load started uri=%s", loadEventInfo.uri)
        }
    }

    override fun onLoadError(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData,
        error: IOException,
        wasCanceled: Boolean,
    ) {
        Timber.w(error, "Audio diag: load error canceled=%b uri=%s", wasCanceled, loadEventInfo.uri)
    }
}

/** Route flapping is invisible to ExoPlayer - only this callback sees it. */
internal class AudioPlaybackDeviceCallback : AudioDeviceCallback() {
    override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
        Timber.i("Audio diag: output devices added %s", describeDevices(addedDevices))
    }

    override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
        Timber.i("Audio diag: output devices removed %s", describeDevices(removedDevices))
    }

    private fun describeDevices(devices: Array<AudioDeviceInfo>): String =
        devices.filter { it.isSink }
            .joinToString(prefix = "[", postfix = "]") { "type=${it.type} name=${it.productName}" }
}
