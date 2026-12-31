package com.sza.fastmediasorter.wear.ui.apps.sos

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import com.sza.sos.signal.SosMorseCadence
import com.sza.sos.signal.SosSirenWaveform
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S3216: the siren half of the watch's distress signal - one synthesised `... --- ...` cycle played on
 * the alarm channel and looped by the audio hardware.
 *
 * The watch is where the owner discovered the effect this program exists for: the speaker is small and
 * resonant, and a signal in its band is startlingly loud for the size of the device. The waveform comes
 * from [SosSirenWaveform] with the phone half's numbers rather than ones tuned per device - the two are
 * one signal, and a listener has to recognise the same sound from either.
 *
 * One pre-rendered buffer in a STATIC track rather than a timer switching a tone on and off: a loop the
 * hardware owns keeps its cadence while the process is starved, and it makes [start] and [stop] the
 * whole surface, so a mode can engage the sound alone.
 *
 * The alarm channel is turned up to full and put back on [stop]: the channel is what lets the siren
 * sound through a silenced watch, and leaving the owner's alarm volume changed would be its own defect.
 */
@Singleton
class SosSoundGenerator @Inject constructor(
    private val signalClock: SosSignalClock,
) {

    private var track: AudioTrack? = null
    private var restoreAlarmVolume: Int? = null
    private val availableState = MutableStateFlow(true)

    /**
     * S5141: false once an attempt to open the siren failed, true again after one succeeded. Only an
     * attempt can tell, so the arming screen names the failure after the fact and stops offering the
     * sound-only mode.
     */
    val available: StateFlow<Boolean> = availableState.asStateFlow()

    /** Idempotent: a second call while the siren runs is a no-op rather than a second track. */
    @Synchronized
    fun start(context: Context) {
        if (track != null) return
        // Before the baseline is read: a siren cut short by a killed process left the channel raised.
        restoreInterrupted(context)
        raiseAlarmVolume(context)
        runCatching { buildLoopingTrack() }
            .mapCatching { built -> playInPhase(built) }
            .onFailure { failure ->
                Timber.w(failure, "SosSoundGenerator: could not open the alarm track")
                availableState.value = false
                // No siren to stop later, so the raised channel has to be given back now.
                restoreAlarmVolume(context)
            }
            .onSuccess { built ->
                track = built
                availableState.value = true
            }
    }

    /**
     * Seeks the looped buffer to the signal's current phase before it plays, then lends the clock the
     * speaker's position (S5141, research/02).
     *
     * The position is taken as a delta from the head read right after `play()`: a STATIC track reports
     * frames played since reset on current releases and the offset inside the buffer on older ones, and
     * the delta plus the start offset names the same phase under both readings.
     */
    private fun playInPhase(built: AudioTrack): AudioTrack {
        val cycleFrames = (SosMorseCadence.cycleMs * SAMPLE_RATE_HZ / MILLIS_PER_SECOND).toInt()
        val offsetFrames = (signalClock.positionMs() * SAMPLE_RATE_HZ / MILLIS_PER_SECOND).toInt()
            .coerceIn(0, cycleFrames - 1)
        try {
            built.setPlaybackHeadPosition(offsetFrames)
            built.play()
            check(built.playState == AudioTrack.PLAYSTATE_PLAYING) { "alarm track did not start playing" }
        } catch (e: IllegalStateException) {
            built.release()
            throw e
        }
        val headAtStart = built.playbackHeadPosition
        signalClock.attachAudio {
            runCatching {
                val frames = Math.floorMod(offsetFrames + built.playbackHeadPosition - headAtStart, cycleFrames)
                frames * MILLIS_PER_SECOND / SAMPLE_RATE_HZ
            }.getOrNull()
        }
        return built
    }

    /**
     * Gives back the alarm volume of a siren whose process was killed before [stop]. Called at process
     * start; a no-op while a siren runs, and when the owner has moved the volume since.
     */
    @Synchronized
    fun restoreInterrupted(context: Context) {
        val memo = SosAlarmVolumeMemo(context)
        val left = if (track == null && restoreAlarmVolume == null) memo.read() else null
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (left == null || manager == null) return
        if (currentAlarmVolume(manager, left.baseline) == left.raisedTo) {
            restoreAlarmVolume = left.baseline
            restoreAlarmVolume(context)
        } else {
            memo.clear()
        }
    }

    /** Safe to call when nothing is playing, so the caller never has to track state of its own. */
    @Synchronized
    fun stop(context: Context) {
        if (track != null) signalClock.detachAudio()
        track?.let { active ->
            runCatching {
                active.stop()
                active.release()
            }.onFailure { Timber.w(it, "SosSoundGenerator: releasing the alarm track failed") }
        }
        track = null
        restoreAlarmVolume(context)
    }

    private fun buildLoopingTrack(): AudioTrack {
        val samples = SosSirenWaveform.render(SAMPLE_RATE_HZ)
        Timber.i(
            "SosSoundGenerator: watch siren waveform peak %.3f, rms %.3f of full scale",
            SosSirenWaveform.peakRatio(samples),
            SosSirenWaveform.rmsRatio(samples, SAMPLE_RATE_HZ),
        )
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val built = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(samples.size * Short.SIZE_BYTES)
            .build()
        // The native track exists from build() on; a configuration failure must release it here, because
        // the caller never receives it and so cannot.
        try {
            configureLoop(built, samples)
        } catch (e: IllegalStateException) {
            built.release()
            throw e
        }
        return built
    }

    private fun configureLoop(built: AudioTrack, samples: ShortArray) {
        // A STATIC track reads STATE_NO_STATIC_DATA until its buffer is written; only UNINITIALIZED is fatal.
        check(built.state != AudioTrack.STATE_UNINITIALIZED) { "alarm track not initialized" }
        val written = built.write(samples, 0, samples.size)
        check(written == samples.size) { "alarm track took $written of ${samples.size} samples" }
        built.setVolume(AudioTrack.getMaxVolume())
        // -1 loops until stop(); the cadence then survives a starved process.
        val looped = built.setLoopPoints(0, samples.size, INFINITE_LOOP)
        check(looped == AudioTrack.SUCCESS) { "alarm track refused the loop points: $looped" }
    }

    /**
     * Raises the alarm channel and states, in the log, what it actually reached.
     *
     * The reached value is read back rather than assumed (S3333): a watch with Do Not Disturb or theatre
     * mode active accepts [AudioManager.setStreamVolume] and leaves the channel where it was, so the only
     * evidence that the siren is at full volume is the channel answering with its own maximum afterwards.
     */
    private fun raiseAlarmVolume(context: Context) {
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        val baseline = runCatching { manager.getStreamVolume(AudioManager.STREAM_ALARM) }.getOrNull() ?: return
        // S5141, as on the phone (S3333): a start whose track failed to open used to leave the channel
        // raised, so a later start would read the raised value; only the first baseline is the owner's own.
        if (restoreAlarmVolume == null) restoreAlarmVolume = baseline
        runCatching { manager.setStreamVolume(AudioManager.STREAM_ALARM, max, 0) }
            .onFailure { Timber.w(it, "SosSoundGenerator: the watch alarm channel refused a direct set") }
        var reached = currentAlarmVolume(manager, baseline)
        if (reached < max) {
            reached = raiseStepwise(manager, max, reached)
        }
        restoreAlarmVolume?.takeIf { it != reached }?.let { owners ->
            SosAlarmVolumeMemo(context).write(SosAlarmVolumeMemo.Raise(owners, reached))
        }
        if (reached < max) {
            Timber.w(
                "SosSoundGenerator: watch siren below full volume - baseline %d, max %d, reached %d",
                baseline,
                max,
                reached,
            )
        } else {
            Timber.i("SosSoundGenerator: watch siren at full alarm volume - baseline %d, max %d", baseline, max)
        }
    }

    /**
     * Walks the channel up one notch at a time when the direct set did not land.
     *
     * Bounded by the channel's own maximum and stopped as soon as a step fails to move the value: a watch
     * that refuses the raise altogether would otherwise spin here for the life of the siren.
     */
    private fun raiseStepwise(manager: AudioManager, max: Int, from: Int): Int {
        var reached = from
        var attempts = 0
        var stalled = false
        while (!stalled && reached < max && attempts < max) {
            attempts++
            val accepted = runCatching {
                manager.adjustStreamVolume(
                    AudioManager.STREAM_ALARM,
                    AudioManager.ADJUST_RAISE,
                    AudioManager.FLAG_ALLOW_RINGER_MODES,
                )
            }.onFailure { failure ->
                Timber.w(failure, "SosSoundGenerator: the watch alarm channel refused a stepwise raise")
            }.isSuccess
            val next = if (accepted) currentAlarmVolume(manager, reached) else reached
            if (next > reached) reached = next else stalled = true
        }
        return reached
    }

    private fun restoreAlarmVolume(context: Context) {
        val previous = restoreAlarmVolume ?: return
        restoreAlarmVolume = null
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching { manager.setStreamVolume(AudioManager.STREAM_ALARM, previous, 0) }
            .onFailure { Timber.w(it, "SosSoundGenerator: could not restore the alarm volume") }
        SosAlarmVolumeMemo(context).clear()
        val now = currentAlarmVolume(manager, previous)
        if (now == previous) {
            Timber.i("SosSoundGenerator: watch alarm volume back at %d", previous)
        } else {
            Timber.w("SosSoundGenerator: watch alarm volume not restored - expected %d, now %d", previous, now)
        }
    }

    /** [fallback] rather than a thrown read: a channel that cannot be read must not end the siren. */
    private fun currentAlarmVolume(manager: AudioManager, fallback: Int): Int =
        runCatching { manager.getStreamVolume(AudioManager.STREAM_ALARM) }.getOrDefault(fallback)

    private companion object {

        /**
         * 22.05 kHz halves the buffer a whole cycle needs - one cycle is over five seconds long, which on
         * a watch is the difference between a comfortable static track and one near the platform's limit.
         * [SosSirenWaveform] derives its partial ceiling from this rate, so lowering it drops the upper
         * harmonics rather than aliasing them down.
         */
        const val SAMPLE_RATE_HZ = 22_050

        const val INFINITE_LOOP = -1

        const val MILLIS_PER_SECOND = 1_000L
    }
}
