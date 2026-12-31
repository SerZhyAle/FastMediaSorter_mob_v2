package com.sza.fastmediasorter.ui.sos

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import android.media.AudioTrack
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import android.media.AudioAttributes.Builder as AttributesBuilder
import android.media.AudioFormat.Builder as FormatBuilder
import android.media.AudioTrack.Builder as TrackBuilder

/**
 * S3333: the alarm channel is the siren's volume, and the owner heard it below full.
 *
 * The audio track cannot be built in a JVM test, and mostly does not need to be: [SosSoundGenerator]
 * raises the channel before it opens the track, so the raise is reachable through the public surface with
 * the track half failing harmlessly. A failed open gives the channel back at once (S5141), so the restore
 * that [SosSoundGenerator.stop] owns is reachable only through a stand-in track that does open.
 */
class SosSoundGeneratorTest {

    private val audioManager: AudioManager = mockk(relaxed = true)
    private val context: Context = mockk(relaxed = true) {
        every { getSystemService(Context.AUDIO_SERVICE) } returns audioManager
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `raises the alarm channel to its maximum`() {
        givenChannel(max = 7, startingAt = 2)

        SosSoundGenerator(SosSignalClock()).start(context)

        verify { audioManager.setStreamVolume(AudioManager.STREAM_ALARM, 7, 0) }
    }

    @Test
    fun `steps the channel up when the direct set did not land`() {
        val max = 4
        var current = 1
        every { audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM) } returns max
        every { audioManager.getStreamVolume(AudioManager.STREAM_ALARM) } answers { current }
        // The firmware ignores a direct set under Do Not Disturb but honours a stepwise raise.
        every {
            audioManager.adjustStreamVolume(AudioManager.STREAM_ALARM, AudioManager.ADJUST_RAISE, any())
        } answers { current = (current + 1).coerceAtMost(max) }

        SosSoundGenerator(SosSignalClock()).start(context)

        assertEquals(max, current)
    }

    @Test
    fun `stops stepping when the channel refuses to move`() {
        givenChannel(max = 5, startingAt = 1)

        SosSoundGenerator(SosSignalClock()).start(context)

        // Bounded by the channel maximum rather than looping while the value stays put.
        verify(atMost = 5) {
            audioManager.adjustStreamVolume(AudioManager.STREAM_ALARM, AudioManager.ADJUST_RAISE, any())
        }
    }

    @Test
    fun `restores the volume the device had before the siren`() {
        givenChannel(max = 7, startingAt = 3)
        givenAlarmTrackOpens()
        val generator = SosSoundGenerator(SosSignalClock())
        generator.start(context)
        assertTrue(generator.isPlaying)
        val restored = slot<Int>()
        every {
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, capture(restored), any())
        } answers { }

        generator.stop(context)

        assertEquals(3, restored.captured)
    }

    @Test
    fun `keeps the first baseline when a start whose track failed is followed by another`() {
        var current = 2
        every { audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM) } returns 7
        every { audioManager.getStreamVolume(AudioManager.STREAM_ALARM) } answers { current }
        every { audioManager.setStreamVolume(AudioManager.STREAM_ALARM, any(), any()) } answers {
            current = secondArg()
        }
        val generator = SosSoundGenerator(SosSignalClock())
        // The track cannot open in a JVM test, so each start gives the channel back itself and holds no track.
        generator.start(context)
        generator.start(context)

        generator.stop(context)

        assertEquals(2, current)
    }

    @Test
    fun `the next process gives back the volume of a siren that was killed`() {
        val channel = givenLiveChannel(startingAt = 3)
        givenPreferencesOnDisk()
        givenAlarmTrackOpens()
        SosSoundGenerator(SosSignalClock()).start(context)
        assertEquals(LIVE_MAX, channel.volume)

        // A fresh generator stands for the process started after the kill.
        SosSoundGenerator(SosSignalClock()).restoreInterrupted(context)

        assertEquals(3, channel.volume)
    }

    @Test
    fun `a volume the owner moved after the kill stays where it is`() {
        val channel = givenLiveChannel(startingAt = 3)
        givenPreferencesOnDisk()
        givenAlarmTrackOpens()
        SosSoundGenerator(SosSignalClock()).start(context)
        channel.volume = 5

        SosSoundGenerator(SosSignalClock()).restoreInterrupted(context)

        assertEquals(5, channel.volume)
    }

    @Test
    fun `a running siren is not lowered by the recovery`() {
        val channel = givenLiveChannel(startingAt = 3)
        givenPreferencesOnDisk()
        givenAlarmTrackOpens()
        val generator = SosSoundGenerator(SosSignalClock())
        generator.start(context)

        generator.restoreInterrupted(context)
        assertEquals(LIVE_MAX, channel.volume)

        generator.stop(context)
        assertEquals(3, channel.volume)
    }

    private class LiveChannel(var volume: Int)

    private fun givenLiveChannel(startingAt: Int): LiveChannel {
        val channel = LiveChannel(startingAt)
        every { audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM) } returns LIVE_MAX
        every { audioManager.getStreamVolume(AudioManager.STREAM_ALARM) } answers { channel.volume }
        every { audioManager.setStreamVolume(AudioManager.STREAM_ALARM, any(), any()) } answers {
            channel.volume = secondArg()
        }
        return channel
    }

    private fun givenPreferencesOnDisk() {
        val stored = mutableMapOf<String, String?>()
        val editor: SharedPreferences.Editor = mockk(relaxed = true)
        every { editor.putString(any(), any()) } answers {
            stored[firstArg()] = secondArg()
            editor
        }
        val preferences: SharedPreferences = mockk(relaxed = true)
        every { preferences.getString(any(), any()) } answers { stored[firstArg()] }
        every { preferences.edit() } returns editor
        every { context.getSharedPreferences(any(), any()) } returns preferences
    }

    private fun givenChannel(max: Int, startingAt: Int) {
        every { audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM) } returns max
        every { audioManager.getStreamVolume(AudioManager.STREAM_ALARM) } returns startingAt
    }

    /**
     * The android.jar builders answer null on the JVM, so each step of the chain hands its own builder back
     * and the last one a track that takes the whole cycle, loops and plays.
     */
    private fun givenAlarmTrackOpens() {
        val track: AudioTrack = mockk(relaxed = true) {
            every { state } returns AudioTrack.STATE_INITIALIZED
            every { write(any<ShortArray>(), any(), any()) } answers { thirdArg() }
            every { setLoopPoints(any(), any(), any()) } returns AudioTrack.SUCCESS
            every { playState } returns AudioTrack.PLAYSTATE_PLAYING
        }
        mockkConstructor(AttributesBuilder::class, FormatBuilder::class, TrackBuilder::class)
        every { anyConstructed<AttributesBuilder>().setUsage(any()) } answers { self as AttributesBuilder }
        every { anyConstructed<AttributesBuilder>().setContentType(any()) } answers { self as AttributesBuilder }
        every { anyConstructed<AttributesBuilder>().build() } returns mockk(relaxed = true)
        every { anyConstructed<FormatBuilder>().setEncoding(any()) } answers { self as FormatBuilder }
        every { anyConstructed<FormatBuilder>().setSampleRate(any()) } answers { self as FormatBuilder }
        every { anyConstructed<FormatBuilder>().setChannelMask(any()) } answers { self as FormatBuilder }
        every { anyConstructed<FormatBuilder>().build() } returns mockk(relaxed = true)
        every { anyConstructed<TrackBuilder>().setAudioAttributes(any()) } answers { self as TrackBuilder }
        every { anyConstructed<TrackBuilder>().setAudioFormat(any()) } answers { self as TrackBuilder }
        every { anyConstructed<TrackBuilder>().setTransferMode(any()) } answers { self as TrackBuilder }
        every { anyConstructed<TrackBuilder>().setBufferSizeInBytes(any()) } answers { self as TrackBuilder }
        every { anyConstructed<TrackBuilder>().build() } returns track
    }

    private companion object {
        const val LIVE_MAX = 7
    }
}
