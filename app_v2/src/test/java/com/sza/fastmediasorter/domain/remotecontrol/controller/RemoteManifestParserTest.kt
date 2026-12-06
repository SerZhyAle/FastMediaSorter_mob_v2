package com.sza.fastmediasorter.domain.remotecontrol.controller

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.fastmediasorter.domain.exchange.RemoteCommandAnswerManager
import com.sza.fastmediasorter.domain.remotecontrol.RemoteArgKind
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
        assertFalse(verbs.last().needsConfirm)
        assertEquals(RemoteManifestParser.DEFAULT_TIMEOUT_MS, verbs.first().timeoutMs)
        assertEquals(emptyList<RemoteTargetVerb>(), RemoteManifestParser.parse(null))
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

    private companion object {
        const val NOW = 1_790_000_000_000L
    }
}
