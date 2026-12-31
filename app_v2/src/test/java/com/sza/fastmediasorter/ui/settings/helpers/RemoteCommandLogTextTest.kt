package com.sza.fastmediasorter.ui.settings.helpers

import android.content.Context
import com.google.gson.JsonParser
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandLogEntry
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbManifestGenerator
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSendOutcome
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSentCommand
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetArg
import com.sza.fastmediasorter.domain.remotecontrol.controller.SendRemoteCommandUseCase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RemoteCommandLogTextTest {

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun `every manifest verb resolves to a capitalized period-free summary`() {
        RemoteVerbManifestGenerator.specs.forEach { spec ->
            val summary = RemoteCommandLogText.summary(context, spec.name, spec.summary)
            assertTrue("blank summary for ${spec.name}", summary.isNotBlank())
            assertTrue("expected uppercase start for ${spec.name}: '$summary'", summary.first().isUpperCase())
            assertFalse("unexpected trailing period for ${spec.name}: '$summary'", summary.endsWith('.'))
            assertFalse(
                "unexpected internal phrase for ${spec.name}: '$summary'",
                summary.contains("nothing ever stands", ignoreCase = true),
            )
        }
    }

    @Test
    fun `broadcast-start uses sentence summary instead of raw label`() {
        assertEquals(
            "Start the prepared broadcast",
            RemoteCommandLogText.summary(context, "broadcast-start", "fallback"),
        )
    }

    @Test
    fun `device power-cancel uses clean summary`() {
        assertEquals(
            "Cancel this device's power countdown",
            RemoteCommandLogText.summary(context, "device power-cancel", "fallback"),
        )
    }

    @Test
    fun `unmapped fallback trims trailing period`() {
        assertEquals(
            "Some future command",
            RemoteCommandLogText.summary(context, "future-verb", "Some future command."),
        )
    }

    @Test
    fun `every manifest verb has a dedicated summary without falling back`() {
        RemoteVerbManifestGenerator.specs.forEach { spec ->
            val summary = RemoteCommandLogText.summary(context, spec.name, "UNKNOWN")
            assertFalse("missing summary mapping for ${spec.name}", summary == "UNKNOWN")
        }
    }

    @Test
    fun `line resolves unticked controller name from knownNames when controllerName is null`() {
        val entry = RemoteCommandLogEntry(
            timeMillis = 1_700_000_000_000L,
            controllerName = null,
            deviceId = "tu8d-ag",
            verified = true,
            verb = "status",
            riskClass = RemoteRiskClass.SAFE,
            status = RemoteCommandAnswer.STATUS_REFUSED,
            reason = RemoteCommandAnswer.REASON_NOT_PERMITTED,
        )
        val line = RemoteCommandLogText.line(context, entry, mapOf("tu8d-ag" to "lab agent"))
        assertTrue("expected directory name in '$line'", line.contains("lab agent"))
        assertFalse("unexpected raw device id in '$line'", line.contains("tu8d-ag"))
    }

    @Test
    fun `windows and common contract verbs resolve to controller words without manifest fallback`() {
        val verbs = listOf(
            "device lock",
            "device screen-off",
            "device sleep",
            "device hibernate",
            "device restart",
            "device shutdown",
            "device exec",
            "show",
            "schedule",
            "schedule open",
            "broadcast",
            "broadcast open",
        )
        verbs.forEach { verb ->
            val summary = RemoteCommandLogText.summary(context, verb, "MANIFEST_FALLBACK")
            assertFalse("missing summary mapping for $verb", summary == "MANIFEST_FALLBACK")
            assertTrue("blank summary for $verb", summary.isNotBlank())
        }
        assertEquals("Restart", RemoteCommandLogText.summary(context, "device restart", "fallback"))
        assertEquals("Shut down", RemoteCommandLogText.summary(context, "device shutdown", "fallback"))
        assertFalse(
            "commands verb should not say phone",
            RemoteCommandLogText.summary(context, "commands", "fallback").contains("phone", ignoreCase = true),
        )
    }

    @Test
    fun `argLabel returns compact localized hint for delay-seconds and avoids long manifest prose`() {
        val delayArg = RemoteTargetArg(
            name = "delay-seconds",
            kind = RemoteTargetArg.KIND_INT,
            required = false,
            default = "0",
            values = emptyList(),
            description = "Wait this many seconds (0 to 600) before the action. The wait is never shorter than 15s.",
        )
        assertEquals("In how many seconds (0-600)", RemoteCommandLogText.argLabel(context, delayArg))

        val unknownLong = RemoteTargetArg(
            name = "custom-flag",
            kind = "string",
            required = false,
            default = null,
            values = emptyList(),
            description = "A very long English manifest description that would overflow a single-line hint on a phone.",
        )
        assertEquals("custom-flag", RemoteCommandLogText.argLabel(context, unknownLong))
    }

    @Test
    fun `sentLine and recordOf translate share add proposal outcomes instead of accepted`() {
        val acceptedWord = context.getString(R.string.external_control_outcome_accepted)
        val proposals = listOf("queued", "duplicate", "already-shared")
        val lines = proposals.map { token ->
            val outcome = RemoteSendOutcome.Answered(
                status = RemoteCommandAnswer.STATUS_ACCEPTED,
                exit = RemoteCommandAnswer.EXIT_OK,
                reason = null,
                data = JsonParser.parseString("""{"proposal":"$token"}""").asJsonObject,
                truncated = false,
            )
            val (status, reason) = SendRemoteCommandUseCase.recordOf(outcome)
            assertEquals(RemoteCommandAnswer.STATUS_ACCEPTED, status)
            val sent = RemoteSentCommand(
                requestId = "req-$token",
                timeMillis = 1_700_000_000_000L,
                targetDeviceId = "pc-1",
                targetName = "SZAMEDIA",
                verb = "share add",
                summary = "Share a folder",
                status = status,
                reason = reason,
            )
            RemoteCommandLogText.sentLine(context, sent)
        }
        assertEquals(proposals.size, lines.toSet().size)
        lines.forEach { line ->
            assertFalse("unexpected '$acceptedWord' in '$line'", line.contains(acceptedWord, ignoreCase = true))
        }
    }

    @Test
    fun `line renders auto-inherited new-devices notice with localized template summary`() {
        val entry = RemoteCommandLogEntry(
            timeMillis = 1_700_000_000_000L,
            controllerName = "Tablet",
            deviceId = "tab-1",
            verified = true,
            verb = RemoteCommandLogEntry.VERB_NEW_DEVICE_INHERITED,
            riskClass = null,
            status = RemoteCommandAnswer.STATUS_DONE,
            reason = RemoteCommandLogEntry.REASON_INHERITED_SAFE,
        )
        val line = RemoteCommandLogText.line(context, entry)
        assertTrue("expected device name in '$line'", line.contains("Tablet"))
        assertTrue("expected new-devices title in '$line'", line.contains("New devices (default)"))
        assertTrue("expected safe summary in '$line'", line.contains("safe only"))
    }

    @Test
    fun `line hides raw device id when unknownDeviceFallback is provided`() {
        val rawId = "5Gs5lkc2_0OPedzssGR7ug"
        val entry = RemoteCommandLogEntry(
            timeMillis = 1_700_000_000_000L,
            controllerName = null,
            deviceId = rawId,
            verified = true,
            verb = "status",
            riskClass = RemoteRiskClass.SAFE,
            status = RemoteCommandAnswer.STATUS_DONE,
            reason = null,
        )
        val line = RemoteCommandLogText.line(
            context = context,
            entry = entry,
            knownNames = emptyMap(),
            unknownDeviceFallback = "Another device",
        )
        assertTrue("expected fallback name in '$line'", line.contains("Another device"))
        assertFalse("unexpected raw device id in '$line'", line.contains(rawId))
    }

    @Test
    fun `line prefers knownNames over controllerName equal to raw device id`() {
        val rawId = "5Gs5lkc2_0OPedzssGR7ug"
        val entry = RemoteCommandLogEntry(
            timeMillis = 1_700_000_000_000L,
            controllerName = rawId,
            deviceId = rawId,
            verified = true,
            verb = "status",
            riskClass = RemoteRiskClass.SAFE,
            status = RemoteCommandAnswer.STATUS_DONE,
            reason = null,
        )
        val resolved = RemoteCommandLogText.line(
            context = context,
            entry = entry,
            knownNames = mapOf(rawId to "SZAMEDIA"),
            unknownDeviceFallback = "Another device",
        )
        assertTrue("expected resolved name in '$resolved'", resolved.contains("SZAMEDIA"))
        assertFalse("unexpected raw device id in '$resolved'", resolved.contains(rawId))

        val fallback = RemoteCommandLogText.line(
            context = context,
            entry = entry,
            knownNames = emptyMap(),
            unknownDeviceFallback = "Another device",
        )
        assertTrue("expected fallback name in '$fallback'", fallback.contains("Another device"))
        assertFalse("unexpected raw device id in '$fallback'", fallback.contains(rawId))
    }

    @Test
    fun `line uses unknownDeviceFallback for sealedFailed entry`() {
        val entry = RemoteCommandLogEntry(
            timeMillis = 1_700_000_000_000L,
            controllerName = null,
            deviceId = "",
            verified = false,
            verb = null,
            riskClass = null,
            status = RemoteCommandLogEntry.STATUS_SEALED_FAILED,
            reason = null,
        )
        val line = RemoteCommandLogText.line(
            context = context,
            entry = entry,
            knownNames = emptyMap(),
            unknownDeviceFallback = "Another device",
        )
        assertTrue("expected fallback name in '$line'", line.contains("Another device"))
    }
}
