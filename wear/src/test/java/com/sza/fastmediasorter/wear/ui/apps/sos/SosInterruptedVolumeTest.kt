package com.sza.fastmediasorter.wear.ui.apps.sos

import android.content.Context
import android.media.AudioManager
import com.sza.fastmediasorter.wear.data.repository.InMemorySharedPreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The watch gives back the alarm volume of a siren whose process was killed. */
class SosInterruptedVolumeTest {

    private var volume = RAISED
    private val audioManager: AudioManager = mockk(relaxed = true) {
        every { getStreamVolume(AudioManager.STREAM_ALARM) } answers { volume }
        every { setStreamVolume(AudioManager.STREAM_ALARM, any(), any()) } answers { volume = secondArg() }
    }
    private val preferences = InMemorySharedPreferences()
    private val context: Context = mockk(relaxed = true) {
        every { getSystemService(Context.AUDIO_SERVICE) } returns audioManager
        every { getSharedPreferences(any(), any()) } returns preferences
    }
    private val memo = SosAlarmVolumeMemo(context)

    @Test
    fun `gives back the owner's volume and forgets it`() {
        memo.write(SosAlarmVolumeMemo.Raise(OWNERS, RAISED))

        SosSoundGenerator(SosSignalClock()).restoreInterrupted(context)

        assertEquals(OWNERS, volume)
        assertNull(memo.read())
    }

    @Test
    fun `keeps a volume the owner moved after the kill`() {
        memo.write(SosAlarmVolumeMemo.Raise(OWNERS, RAISED))
        volume = MOVED

        SosSoundGenerator(SosSignalClock()).restoreInterrupted(context)

        assertEquals(MOVED, volume)
        assertNull(memo.read())
    }

    private companion object {
        const val OWNERS = 3
        const val MOVED = 5
        const val RAISED = 7
    }
}
