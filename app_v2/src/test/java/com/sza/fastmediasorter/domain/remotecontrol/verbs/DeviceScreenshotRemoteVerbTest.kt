package com.sza.fastmediasorter.domain.remotecontrol.verbs

import com.google.gson.JsonObject
import com.sza.fastmediasorter.core.screencapture.RemoteScreenshotPerformer
import com.sza.fastmediasorter.core.screencapture.RemoteScreenshotResult
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceScreenshotRemoteVerbTest {

    @Test
    fun `available reflects whether a capture performer is bound`() {
        assertFalse(DeviceScreenshotRemoteVerb(emptySet()).available())
        assertTrue(DeviceScreenshotRemoteVerb(setOf(FakePerformer(RemoteScreenshotResult.Idle))).available())
    }

    @Test
    fun `run returns saved path and resets performer`() = runTest {
        val expectedPath = "/storage/emulated/0/Pictures/Screenshots/screenshot_261212_072500.png"
        val performer = FakePerformer(RemoteScreenshotResult.Saved(expectedPath))
        val verb = DeviceScreenshotRemoteVerb(setOf(performer))

        val answer = verb.run(JsonObject())

        assertEquals(RemoteCommandAnswer.STATUS_DONE, answer.status)
        assertEquals(RemoteCommandAnswer.EXIT_OK, answer.exit)
        assertEquals(expectedPath, answer.data?.get("path")?.asString)
        assertEquals(1, performer.resetCalls)
    }

    @Test
    fun `run returns failed on capture failure and resets performer`() = runTest {
        val performer = FakePerformer(RemoteScreenshotResult.Failed("refused"))
        val verb = DeviceScreenshotRemoteVerb(setOf(performer))

        val answer = verb.run(JsonObject())

        assertEquals(RemoteCommandAnswer.STATUS_FAILED, answer.status)
        assertEquals(RemoteCommandAnswer.EXIT_FAILED, answer.exit)
        assertEquals(1, performer.resetCalls)
    }

    @Test
    fun `run returns failed when no performer is bound`() = runTest {
        val answer = DeviceScreenshotRemoteVerb(emptySet()).run(JsonObject())

        assertEquals(RemoteCommandAnswer.STATUS_FAILED, answer.status)
        assertEquals(RemoteCommandAnswer.EXIT_FAILED, answer.exit)
    }

    private class FakePerformer(
        private val outcome: RemoteScreenshotResult,
    ) : RemoteScreenshotPerformer {
        var resetCalls: Int = 0
            private set

        override fun requestCapture(): StateFlow<RemoteScreenshotResult> = MutableStateFlow(outcome)

        override fun reset() {
            resetCalls++
        }
    }
}
