package com.sza.fastmediasorter.ui.settings.ticket.helpers

import android.content.Context
import android.media.MediaRecorder
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class TicketVoiceRecordManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val context: Context = mockk(relaxed = true)

    private fun buildManager(
        cleanupScope: TestScope,
        ioDispatcher: CoroutineDispatcher,
        recorder: MediaRecorder,
    ): TicketVoiceRecordManager = TicketVoiceRecordManager(
        context = context,
        cleanupScope = cleanupScope,
        ioDispatcher = ioDispatcher,
        recorderFactory = { recorder },
        cacheDirProvider = { File(tempFolder.root, "ticket_voice") },
    )

    @Test
    fun `start and stop dispatch onto IO and return non-empty recording`() = runTest(UnconfinedTestDispatcher()) {
        val outputPath = slot<String>()
        val recorder = mockk<MediaRecorder>(relaxed = true)
        every { recorder.setOutputFile(capture(outputPath)) } answers {
            File(outputPath.captured).writeBytes(byteArrayOf(1, 2, 3))
        }
        val io = RecordingDispatcher()
        val manager = buildManager(this, io, recorder)

        assertTrue(manager.start())
        assertTrue(manager.isRecording)
        val recorded = manager.stop()

        assertNotNull(recorded)
        assertFalse(manager.isRecording)
        assertTrue(recorded?.exists() == true)
        assertEquals(TWO_DISPATCHES, io.dispatchCount)
        verify(exactly = 1) { recorder.prepare() }
        verify(exactly = 1) { recorder.start() }
        verify(exactly = 1) { recorder.stop() }
        verify(exactly = 1) { recorder.release() }
    }

    @Test
    fun `stop deletes empty recording file on IO`() = runTest(UnconfinedTestDispatcher()) {
        val outputPath = slot<String>()
        val recorder = mockk<MediaRecorder>(relaxed = true)
        every { recorder.setOutputFile(capture(outputPath)) } answers {
            File(outputPath.captured).createNewFile()
        }
        val io = RecordingDispatcher()
        val manager = buildManager(this, io, recorder)

        assertTrue(manager.start())
        val recorded = manager.stop()

        assertNull(recorded)
        assertFalse(File(outputPath.captured).exists())
        assertEquals(TWO_DISPATCHES, io.dispatchCount)
    }

    @Test
    fun `release detaches state immediately and cleans up on cleanupScope with IO`() =
        runTest(UnconfinedTestDispatcher()) {
            val outputPath = slot<String>()
            val recorder = mockk<MediaRecorder>(relaxed = true)
            every { recorder.setOutputFile(capture(outputPath)) } answers {
                File(outputPath.captured).writeBytes(byteArrayOf(1, 2))
            }
            val io = RecordingDispatcher()
            val manager = buildManager(this, io, recorder)

            assertTrue(manager.start())
            manager.release()

            assertFalse(manager.isRecording)
            assertFalse(File(outputPath.captured).exists())
            assertEquals(TWO_DISPATCHES, io.dispatchCount)
            verify(exactly = 1) { recorder.release() }
        }

    private class RecordingDispatcher : CoroutineDispatcher() {
        var dispatchCount = 0

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatchCount++
            block.run()
        }
    }

    private companion object {
        const val TWO_DISPATCHES = 2
    }
}
