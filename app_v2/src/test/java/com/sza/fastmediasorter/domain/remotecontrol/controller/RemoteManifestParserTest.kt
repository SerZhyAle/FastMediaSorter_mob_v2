package com.sza.fastmediasorter.domain.remotecontrol.controller

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.fastmediasorter.domain.exchange.RemoteCommandAnswerManager
import com.sza.fastmediasorter.domain.remotecontrol.RemoteAccessLevel
import com.sza.fastmediasorter.domain.remotecontrol.RemoteArgKind
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbArg
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbManifest
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.domain.remotecontrol.verbs.CommandsRemoteVerb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The controller reads the manifest a target of this product renders, and another program's with extra members. */
class RemoteManifestParserTest {

    private val broadcast = RemoteVerbSpec(
        name = "broadcast-start",
        summary = "Start the prepared broadcast.",
        riskClass = RemoteRiskClass.LEAVES_MACHINE,
        confirm = RemoteConfirm.DEVICE,
        args = listOf(RemoteVerbArg("mode", RemoteArgKind.ENUM, "what to send", true, listOf("audio", "video"))),
    )

    @Test
    fun `the rendered manifest of this product is read back verb for verb`() {
        val verbs = RemoteManifestParser.parse(RemoteVerbManifest.render(listOf(broadcast, CommandsRemoteVerb.SPEC)))

        assertEquals(listOf("broadcast-start", "commands"), verbs.map { it.name })
        val start = verbs.first()
        assertTrue(start.needsConfirm)
        assertEquals(RemoteTargetArg.KIND_ENUM, start.args.single().kind)
        assertTrue(start.args.single().required)
        assertEquals(listOf("audio", "video"), start.args.single().values)
        assertFalse(verbs.last().needsConfirm)
    }

    @Test
    fun `an unknown member is ignored, an entry without remote is skipped, an unknown class asks first`() {
        val data = JsonParser.parseString(
            """{"commands":[
                {"name":"local-only","risk":"safe"},
                {"name":"new-thing","risk":"brand-new","remote":{"confirm":"grant"},"surprise":1},
                {"name":"device lock","risk":"device-power","remote":{"confirm":"grant"}},
                {"risk":"safe","remote":{}}
            ]}""",
        ).asJsonObject

        val verbs = RemoteManifestParser.parse(data)

        assertEquals(listOf("new-thing", "device lock"), verbs.map { it.name })
        assertTrue(verbs.first().needsConfirm)
        assertTrue(verbs.last().needsConfirm)
        assertEquals(RemoteManifestParser.DEFAULT_TIMEOUT_MS, verbs.first().timeoutMs)
        assertEquals(emptyList<RemoteTargetVerb>(), RemoteManifestParser.parse(null))
    }

    @Test
    fun `controller confirmation follows REMOTE-CONTROL 0_13 rule 14 and W8`() {
        fun verb(risk: String) = RemoteTargetVerb(
            name = "v-$risk",
            summary = "Verb",
            risk = risk,
            args = emptyList(),
            timeoutMs = RemoteManifestParser.DEFAULT_TIMEOUT_MS,
        )

        assertFalse(verb(RemoteRiskClass.SAFE.wire).needsConfirm)
        assertFalse(verb(RemoteRiskClass.READS_USER_DATA.wire).needsConfirm)
        assertTrue(verb(RemoteRiskClass.WRITES_USER_DATA.wire).needsConfirm)
        assertTrue(verb(RemoteRiskClass.LEAVES_MACHINE.wire).needsConfirm)
        assertTrue(verb(RemoteRiskClass.DEVICE_POWER.wire).needsConfirm)
        assertTrue(verb(RemoteRiskClass.RUNS_CODE.wire).needsConfirm)
        assertTrue(verb("future-risk").needsConfirm)
    }

    @Test
    fun `a built request is read by this product's target and an answer without status is unreadable`() {
        val args = JsonObject().apply { addProperty("mode", "audio") }
        val payload = RemoteCommandRequestCodec.payload("broadcast-start", args, NOW)

        val request = RemoteCommandAnswerManager.readRequest("r1", "controller", requireNotNull(payload))

        assertNotNull(request)
        assertEquals(NOW, request?.issuedAtMillis)
        assertNull(RemoteCommandRequestCodec.answer(JsonObject()))
    }

    @Test
    fun `the wait is the verb time-out, at most ten minutes, plus the confirmation minute`() {
        assertEquals(90_000L, RemoteCommandRequestCodec.waitMillis(30_000L))
        assertEquals(660_000L, RemoteCommandRequestCodec.waitMillis(3_600_000L))
    }

    @Test
    fun `power verbs widen the server wait budget to effectiveWait plus consent and margin`() {
        assertEquals(15L, RemoteCommandRequestCodec.powerEffectiveWaitSeconds(JsonObject()))
        assertEquals(15L, RemoteCommandRequestCodec.powerEffectiveWaitSeconds(delayArgs(0L)))
        assertEquals(15L, RemoteCommandRequestCodec.powerEffectiveWaitSeconds(delayArgs(-10L)))
        assertEquals(15L, RemoteCommandRequestCodec.powerEffectiveWaitSeconds(delayArgs(10L)))
        assertEquals(120L, RemoteCommandRequestCodec.powerEffectiveWaitSeconds(delayArgs(120L)))
        assertEquals(600L, RemoteCommandRequestCodec.powerEffectiveWaitSeconds(delayArgs(600L)))
        assertEquals(600L, RemoteCommandRequestCodec.powerEffectiveWaitSeconds(delayArgs(900L)))
        val camelArgs = JsonObject().apply { addProperty("delaySeconds", 45L) }
        assertEquals(45L, RemoteCommandRequestCodec.powerEffectiveWaitSeconds(camelArgs))

        assertEquals(105_000L, powerServerWait(JsonObject()))
        assertEquals(105_000L, powerServerWait(delayArgs(0L)))
        assertEquals(210_000L, powerServerWait(delayArgs(120L)))
        assertEquals(690_000L, powerServerWait(delayArgs(600L)))
        assertEquals(690_000L, powerServerWait(delayArgs(900L)))
        assertEquals(
            90_000L,
            RemoteCommandRequestCodec.waitMillis(30_000L, RemoteRiskClass.SAFE, delayArgs(600L)),
        )
    }

    @Test
    fun `power verbs widen the Drive wait budget by effectiveWait and waiting-gd minutes`() {
        assertEquals(1_800_000L, DriveCommandSendManager.waitMillis(900L))
        assertEquals(1_815_000L, powerDriveWait(900L, JsonObject()))
        assertEquals(1_620_000L, powerDriveWait(120L, delayArgs(600L)))
        assertEquals(2_400_000L, powerDriveWait(900L, delayArgs(600L)))
        assertEquals(30L, DriveCommandSendManager.waitMinutes())
        assertEquals(31L, DriveCommandSendManager.waitMinutes(15L))
        assertEquals(40L, DriveCommandSendManager.waitMinutes(600L))
    }

    @Test
    fun `controller timeout records failed with timeout reason and never done`() {
        assertEquals(
            RemoteCommandAnswer.STATUS_FAILED to RemoteSentCommand.REASON_TIMEOUT,
            SendRemoteCommandUseCase.recordOf(RemoteSendOutcome.TimedOut),
        )
    }

    @Test
    fun `returns member is parsed from remote or top level when present`() {
        val data = JsonParser.parseString(
            """{"commands":[
                {"name":"device restart","risk":"device-power","remote":{"confirm":"grant","returns":"after-sign-in"}},
                {"name":"device lock","risk":"device-power","remote":{"confirm":"grant"}}
            ]}""",
        ).asJsonObject

        val verbs = RemoteManifestParser.parse(data)

        assertEquals(RemoteTargetVerb.RETURNS_AFTER_SIGN_IN, verbs.first().returns)
        assertNull(verbs.last().returns)
    }

    @Test
    fun `parseManifest reads cliVersion, supportsLang, remote title, access, arg title, and strips local args`() {
        val data = JsonParser.parseString(
            """{
                "cliVersion":"1.2",
                "commands":[
                    {"name":"commands","risk":"safe","args":[{"name":"lang","kind":"string"}],
                     "remote":{"confirm":"grant","access":"always"}},
                    {"name":"playback-start","risk":"safe",
                     "args":[{"name":"url","kind":"string","title":"Stream address"},{"name":"json","kind":"bool"}],
                     "remote":{"confirm":"grant","title":"Start stream","access":"ask"}}
                ]
            }""",
        ).asJsonObject

        val manifest = RemoteManifestParser.parseManifest(data)

        assertEquals("1.2", manifest.cliVersion)
        assertTrue(manifest.supportsLang)
        val play = manifest.verbs.last()
        assertEquals("Start stream", play.remoteTitle)
        assertEquals(RemoteAccessLevel.ASK, play.access)
        assertEquals(listOf("url"), play.args.map { it.name })
        assertEquals("Stream address", play.args.single().title)
    }

    private fun powerServerWait(args: JsonObject): Long =
        RemoteCommandRequestCodec.waitMillis(5_000L, RemoteRiskClass.DEVICE_POWER, args)

    private fun powerDriveWait(ttlSeconds: Long, args: JsonObject): Long =
        DriveCommandSendManager.waitMillis(ttlSeconds, RemoteCommandRequestCodec.powerEffectiveWaitSeconds(args))

    private fun delayArgs(seconds: Long): JsonObject =
        JsonObject().apply { addProperty("delay-seconds", seconds) }

    private companion object {
        const val NOW = 1_790_000_000_000L
    }
}
